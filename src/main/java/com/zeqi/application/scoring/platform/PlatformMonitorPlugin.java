package com.zeqi.application.scoring.platform;

import com.zeqi.application.scoring.service.MonitorPlanService.Patch;
import com.zeqi.application.scoring.service.MonitorPlanService.Plan;

import java.util.Map;
import java.util.Optional;

/** 巡检的公共入口。登录、风控和页面交互由各自调度器解释。 */
public interface PlatformMonitorPlugin {
    PlatformCapabilities capabilities();
    default String platform() { return capabilities().getPlatform(); }
    Plan readPlan();
    void updatePlan(Patch patch);
    void onPlanUpdated(boolean enabled);
    Map<String, Object> queueStatus();
    Map<String, Object> triggerReadOnlyScan();
    boolean stopCurrentRun(String expectedRunId);
    Optional<String> inspectHealth();
}
