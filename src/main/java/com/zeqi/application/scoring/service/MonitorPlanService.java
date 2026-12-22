package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.platform.PlatformMonitorPluginRegistry;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;

import java.util.regex.Pattern;

/** 只读写原平台配置中的巡检字段。页面和任务中心没有各自的定时器。 */
@Service
@RequiredArgsConstructor
public class MonitorPlanService {
    private static final String TIME = "(?:[01][0-9]|2[0-3]):[0-5][0-9]";
    private static final Pattern HOURS = Pattern.compile(TIME + "-" + TIME);
    private final PlatformMonitorPluginRegistry plugins;

    public record Plan(String platform, boolean enabled, int intervalMinutes, String activeHours,
                       int minMinutes, int maxMinutes, boolean autoContact) {}

    // enabled 为空时只调频。保留平台侧当前的暂停状态，包括从别的标签页修改的状态。
    public record Patch(Boolean enabled, Integer intervalMinutes, String activeHours) {}

    public Plan read(String raw) {
        return plugins.require(raw).readPlan();
    }

    public Plan update(String raw, Patch patch) {
        var plugin = plugins.require(raw);
        if (patch == null || (patch.enabled() == null && patch.intervalMinutes() == null && patch.activeHours() == null)) {
            throw new IllegalArgumentException("请选择要修改的计划内容");
        }
        String hours = patch.activeHours() == null ? null : patch.activeHours().trim();
        if (hours != null && !HOURS.matcher(hours).matches()) {
            throw new IllegalArgumentException("请按 09:00-21:00 的格式填写有效时段，可跨午夜");
        }
        if (hours != null && hours.substring(0, 5).equals(hours.substring(6))) {
            throw new IllegalArgumentException("开始时间和结束时间不能相同，全天运行请填写 00:00-23:59");
        }
        Integer minutes = patch.intervalMinutes();
        Plan saved;
        ScoringWriteLock.LOCK.lock();
        try {
            Plan current = plugin.readPlan();
            if (minutes != null && (minutes < current.minMinutes() || minutes > current.maxMinutes())) {
                throw new IllegalArgumentException("巡检间隔须为 " + current.minMinutes() + "～" + current.maxMinutes() + " 分钟");
            }
            if (Boolean.TRUE.equals(patch.enabled()) && !current.enabled() && current.autoContact()) {
                throw new IllegalArgumentException("该平台已配置自动联系招聘方，请前往平台页核对后开启计划");
            }
            plugin.updatePlan(new Patch(patch.enabled(), minutes, hours));
            saved = plugin.readPlan();
            if ((patch.enabled() != null && saved.enabled() != patch.enabled())
                    || (minutes != null && saved.intervalMinutes() != minutes)
                    || (hours != null && !hours.equals(saved.activeHours()))) {
                throw new IllegalStateException("计划未保存，请刷新后核对");
            }
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
        plugin.onPlanUpdated(saved.enabled());
        return saved;
    }
}
