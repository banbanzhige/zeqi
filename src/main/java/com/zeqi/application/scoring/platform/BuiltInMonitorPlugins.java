package com.zeqi.application.scoring.platform;

import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.scoring.service.MonitorPlanService.Patch;
import com.zeqi.application.scoring.service.MonitorPlanService.Plan;
import com.zeqi.application.service.*;
import com.zeqi.application.soe.service.SoeMonitorScheduler;
import com.zeqi.application.soe.service.SoeService;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.gxrc.GxrcMonitorScheduler;
import com.zeqi.worker.scheduler.*;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import com.zeqi.worker.wpin.WpinMonitorScheduler;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.annotation.Order;

import java.util.Map;
import java.util.Optional;
import java.util.function.Consumer;
import java.util.function.Predicate;
import java.util.function.Supplier;

/** 将既有调度器绑定为独立 Bean。新平台可以在自己的模块直接提供 PlatformMonitorPlugin。 */
@Configuration(proxyBeanMethods = false)
public class BuiltInMonitorPlugins {

    @Bean
    @Order(10)
    public PlatformMonitorPlugin bossMonitorPlugin(BossService service, BossMonitorScheduler scheduler) {
        return new Binding(BossPlatformJobAdapter.CAPABILITIES, () -> {
            var c = service.loadBossConfig();
            return standard("boss", c.getMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), c.getAutoGreet());
        }, service::updateMonitorPlan, enabled -> scheduler.onConfigUpdated(false),
                scheduler::queueStatus, () -> scheduler.triggerScanNow(null, null, null, true),
                scheduler::stopScan, scheduler::getStatusSnapshot);
    }

    @Bean
    @Order(20)
    public PlatformMonitorPlugin zhilianMonitorPlugin(ZhilianService service, ZhilianMonitorScheduler scheduler) {
        return new Binding(ZhilianPlatformJobAdapter.CAPABILITIES, () -> {
            var c = service.loadZhilianConfig();
            return standard("zhilian", c.getMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), c.getAutoDeliver());
        }, service::updateMonitorPlan, enabled -> scheduler.onConfigUpdated(false),
                scheduler::queueStatus, () -> scheduler.triggerScanNow(null, false),
                scheduler::stopScan, scheduler::getStatusSnapshot);
    }

    @Bean
    @Order(30)
    public PlatformMonitorPlugin liepinMonitorPlugin(LiepinService service, LiepinMonitorScheduler scheduler) {
        return new Binding(LiepinPlatformJobAdapter.CAPABILITIES, () -> {
            var c = service.loadLiepinConfig();
            return standard("liepin", c.getMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), c.getAutoDeliver());
        }, service::updateMonitorPlan, enabled -> scheduler.onConfigUpdated(false),
                scheduler::queueStatus, () -> scheduler.triggerScanNow(null, false),
                scheduler::stopScan, scheduler::getStatusSnapshot);
    }

    @Bean
    @Order(40)
    public PlatformMonitorPlugin job51MonitorPlugin(Job51Service service, Job51MonitorScheduler scheduler) {
        return new Binding(Job51PlatformJobAdapter.CAPABILITIES, () -> {
            var c = service.loadJob51Config();
            return standard("job51", c.getMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), c.getAutoDeliver());
        }, service::updateMonitorPlan, enabled -> scheduler.onConfigUpdated(false),
                scheduler::queueStatus, () -> scheduler.triggerScanNow(null, false),
                scheduler::stopScan, scheduler::getStatusSnapshot);
    }

    @Bean
    @Order(50)
    public PlatformMonitorPlugin wpinMonitorPlugin(WpinService service, WpinMonitorScheduler scheduler) {
        return new Binding(WpinPlatformJobAdapter.CAPABILITIES, () -> {
            var c = service.getConfig();
            return new Plan("wpin", c.isMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), 30, 1440, false);
        }, service::updateMonitorPlan, scheduler::onConfigUpdated,
                scheduler::queueStatus, () -> started(scheduler.runNowAsync(null, "MANUAL")),
                scheduler::stopScan, scheduler::getStatusSnapshot);
    }

    @Bean
    @Order(60)
    public PlatformMonitorPlugin gxrcMonitorPlugin(GxrcService service, GxrcMonitorScheduler scheduler) {
        return new Binding(GxrcPlatformJobAdapter.CAPABILITIES, () -> {
            var c = service.getConfig();
            return new Plan("gxrc", c.isMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), 15, 1440, false);
        }, service::updateMonitorPlan, enabled -> scheduler.onConfigUpdated(false),
                scheduler::queueStatus, () -> started(scheduler.runNowAsync(null, "MANUAL")),
                scheduler::stopScan, scheduler::getStatusSnapshot);
    }

    @Bean
    @Order(70)
    public PlatformMonitorPlugin soeMonitorPlugin(SoeService service, SoeMonitorScheduler scheduler) {
        return new Binding(SoePlatformJobAdapter.CAPABILITIES, () -> {
            var c = service.getConfig();
            return new Plan("soe", c.isMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), 60, 1440, false);
        }, service::updateMonitorPlan, scheduler::onConfigUpdated,
                scheduler::queueStatus, () -> started(scheduler.runNowAsync(null, null, "MANUAL")),
                scheduler::stopScan, scheduler::getStatusSnapshot);
    }

    private static Plan standard(String key, Boolean enabled, Integer interval, String hours, Boolean autoContact) {
        return new Plan(key, Boolean.TRUE.equals(enabled), CollectionLimitPolicy.clampMonitorIntervalMinutes(interval),
                hours, CollectionLimitPolicy.MIN_MONITOR_INTERVAL_MINUTES, CollectionLimitPolicy.MAX_MONITOR_INTERVAL_MINUTES,
                Boolean.TRUE.equals(autoContact));
    }

    private static Map<String, Object> started(boolean started) {
        return Map.of("success", started, "message", started ? "已启动采集" : "暂时无法启动，请查看平台状态");
    }

    @FunctionalInterface
    private interface PlanWriter {
        void write(Integer enabled, Integer minutes, String hours);
    }

    private record Binding(PlatformCapabilities capabilities, Supplier<Plan> plan, PlanWriter writer,
                           Consumer<Boolean> changed, Supplier<Map<String, Object>> status,
                           Supplier<Map<String, Object>> trigger, Predicate<String> stop,
                           Supplier<Map<String, Object>> health) implements PlatformMonitorPlugin {
        public Plan readPlan() { return plan.get(); }
        public void updatePlan(Patch patch) {
            writer.write(patch.enabled() == null ? null : patch.enabled() ? 1 : 0, patch.intervalMinutes(), patch.activeHours());
        }
        public void onPlanUpdated(boolean enabled) { changed.accept(enabled); }
        public Map<String, Object> queueStatus() { return status.get(); }
        public Map<String, Object> triggerReadOnlyScan() { return trigger.get(); }
        public boolean stopCurrentRun(String expectedRunId) { return stop.test(expectedRunId); }

        public Optional<String> inspectHealth() {
            var snap = health.get();
            if (Boolean.TRUE.equals(snap.get("pausedByRisk"))) {
                return Optional.ofNullable((String) snap.get("pauseReason")).or(() -> Optional.of("触发安全验证暂停监控"));
            }
            boolean checked = Boolean.TRUE.equals(snap.get("loginChecked")) || Boolean.TRUE.equals(snap.get("bossLoginChecked"));
            if (capabilities.isRequiresLogin() && checked && Boolean.TRUE.equals(snap.get("monitorEnabled"))
                    && !Boolean.TRUE.equals(snap.get("isLoggedIn")) && !Boolean.TRUE.equals(snap.get("savedSession"))
                    && !Boolean.TRUE.equals(snap.get("bossSavedSession"))) {
                return Optional.of("定时监控已开启但登录态已失效，请重新扫码登录");
            }
            return Optional.empty();
        }
    }
}
