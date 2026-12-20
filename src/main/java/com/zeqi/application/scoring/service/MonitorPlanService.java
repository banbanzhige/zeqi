package com.zeqi.application.scoring.service;

import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.soe.service.SoeService;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.List;
import java.util.regex.Pattern;

/** 只读写原平台配置中的巡检字段。页面和任务中心没有各自的定时器。 */
@Service
@RequiredArgsConstructor
public class MonitorPlanService {
    public static final List<String> PLATFORMS = List.of("boss", "zhilian", "liepin", "job51", "wpin", "gxrc", "soe");
    private static final String TIME = "(?:[01][0-9]|2[0-3]):[0-5][0-9]";
    private static final Pattern HOURS = Pattern.compile(TIME + "-" + TIME);
    private final BossService boss;
    private final ZhilianService zhilian;
    private final LiepinService liepin;
    private final Job51Service job51;
    private final WpinService wpin;
    private final GxrcService gxrc;
    private final SoeService soe;

    public record Plan(String platform, boolean enabled, int intervalMinutes, String activeHours,
                       int minMinutes, int maxMinutes, boolean autoContact) {}

    // enabled 为空时只调频。保留平台侧当前的暂停状态，包括从别的标签页修改的状态。
    public record Patch(Boolean enabled, Integer intervalMinutes, String activeHours) {}

    public static String platform(String raw) {
        if (raw != null && !raw.isBlank()) {
            String key = ScoringModels.normalizePlatform(raw);
            if (PLATFORMS.contains(key)) return key;
        }
        throw new IllegalArgumentException("请选择有效的招聘平台");
    }

    public Plan read(String raw) {
        String key = platform(raw);
        return switch (key) {
            case "boss" -> {
                var c = boss.loadBossConfig();
                yield standard(key, c.getMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), c.getAutoGreet());
            }
            case "zhilian" -> {
                var c = zhilian.loadZhilianConfig();
                yield standard(key, c.getMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), c.getAutoDeliver());
            }
            case "liepin" -> {
                var c = liepin.loadLiepinConfig();
                yield standard(key, c.getMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), c.getAutoDeliver());
            }
            case "job51" -> {
                var c = job51.loadJob51Config();
                yield standard(key, c.getMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), c.getAutoDeliver());
            }
            case "wpin" -> {
                var c = wpin.getConfig();
                yield new Plan(key, c.isMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), 30, 1440, false);
            }
            case "gxrc" -> {
                var c = gxrc.getConfig();
                yield new Plan(key, c.isMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), 15, 1440, false);
            }
            case "soe" -> {
                var c = soe.getConfig();
                yield new Plan(key, c.isMonitorEnabled(), c.getMonitorIntervalMinutes(), c.getMonitorActiveHours(), 60, 1440, false);
            }
            default -> throw new IllegalArgumentException("平台不支持定时计划");
        };
    }

    private Plan standard(String key, Boolean enabled, Integer interval, String hours, Boolean autoContact) {
        return new Plan(key, Boolean.TRUE.equals(enabled), CollectionLimitPolicy.clampMonitorIntervalMinutes(interval),
                hours, CollectionLimitPolicy.MIN_MONITOR_INTERVAL_MINUTES, CollectionLimitPolicy.MAX_MONITOR_INTERVAL_MINUTES,
                Boolean.TRUE.equals(autoContact));
    }

    public Plan update(String raw, Patch patch) {
        String key = platform(raw);
        if (patch == null || (patch.enabled() == null && patch.intervalMinutes() == null && patch.activeHours() == null)) {
            throw new IllegalArgumentException("请选择要修改的计划内容");
        }
        String hours = patch.activeHours() == null ? null : patch.activeHours().trim();
        if (hours != null && !HOURS.matcher(hours).matches()) {
            throw new IllegalArgumentException("请按 09:00-21:00 的格式填写有效时段，可跨午夜");
        }
        Integer minutes = patch.intervalMinutes();
        ScoringWriteLock.LOCK.lock();
        try {
            Plan current = read(key);
            if (minutes != null && (minutes < current.minMinutes() || minutes > current.maxMinutes())) {
                throw new IllegalArgumentException("巡检间隔须为 " + current.minMinutes() + "～" + current.maxMinutes() + " 分钟");
            }
            if (Boolean.TRUE.equals(patch.enabled()) && !current.enabled() && current.autoContact()) {
                throw new IllegalArgumentException("该平台已配置自动联系招聘方，请前往平台页核对后开启计划");
            }
            Integer flag = patch.enabled() == null ? null : patch.enabled() ? 1 : 0;
            switch (key) {
                case "boss" -> boss.updateMonitorPlan(flag, minutes, hours);
                case "zhilian" -> zhilian.updateMonitorPlan(flag, minutes, hours);
                case "liepin" -> liepin.updateMonitorPlan(flag, minutes, hours);
                case "job51" -> job51.updateMonitorPlan(flag, minutes, hours);
                case "wpin" -> wpin.updateMonitorPlan(flag, minutes, hours);
                case "gxrc" -> gxrc.updateMonitorPlan(flag, minutes, hours);
                case "soe" -> soe.updateMonitorPlan(flag, minutes, hours);
            }
            Plan saved = read(key);
            if ((flag != null && saved.enabled() != patch.enabled())
                    || (minutes != null && saved.intervalMinutes() != minutes)
                    || (hours != null && !hours.equals(saved.activeHours()))) {
                throw new IllegalStateException("计划未保存，请刷新后核对");
            }
            return saved;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }
}
