package com.zeqi.worker.wpin;

import com.zeqi.application.notification.dto.NotificationModels;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.PendingQueueCountService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.application.wpin.dto.WpinModels.WpinConfigDto;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.dto.MonitorProgress;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.utils.PendingQueueWaterlineGuard;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import com.zeqi.worker.service.PlatformTaskState;
import java.util.function.Consumer;

/**
 * M6：外聘网（wpin）定时巡检调度器。
 * 复用 PlatformMonitorCoordinator 浏览器槽位，支持阿里云滑块暂停与人工通过后续跑，默认关闭定时监控与水位闸。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WpinMonitorScheduler {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_RECENT_RUNS = 20;

    private final WpinService wpinService;
    private final WpinCollector collector;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private PendingQueueCountService pendingQueueCountService;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private PlatformCommAutoSyncScheduler commAutoSyncScheduler;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private ApplicationTrackerService applicationTrackerService;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.PlatformCommSyncService platformCommSyncService;

    @Autowired(required = false)
    private NotificationRhythmService notificationRhythmService;

    private final PlatformTaskState scanState = new PlatformTaskState();
    private volatile String currentTriggerSource;
    private volatile MonitorProgress currentProgress;
    private final PendingQueueWaterlineGuard waterlineGuard = new PendingQueueWaterlineGuard();
    private final Deque<BossJobService.RunHistoryItem> recentRuns = new ConcurrentLinkedDeque<>();
    private com.zeqi.worker.service.ScanHistory scanHistory;

    @org.springframework.beans.factory.annotation.Autowired
    void restoreScanHistory(com.zeqi.worker.service.ScanHistory history) {
        scanHistory = history;
        recentRuns.addAll(history.recent("wpin"));
    }

    private volatile boolean monitorEnabledSnapshot;
    private volatile boolean pausedByRisk = false;
    private volatile boolean riskStateHydrated = false;
    private volatile String riskVerifyUrl;
    private volatile LocalDateTime startedAt;
    private volatile LocalDateTime lastScanAt;
    private volatile LocalDateTime nextScanAt;
    private volatile int lastScannedCount;
    private volatile int lastNewJobCount;
    private volatile String lastMessage = "外聘网出海源就绪（登录后按需手动或定时采集）";
    private volatile String currentProgressMessage;
    private volatile int currentProgressCurrent;
    private volatile int currentProgressTotal;
    private volatile Consumer<JobProgressMessage> defaultProgressBroadcaster;

    public void setDefaultProgressBroadcaster(Consumer<JobProgressMessage> broadcaster) {
        this.defaultProgressBroadcaster = broadcaster;
    }

    public String getLastMessageOrDefault(String fallback) {
        return lastMessage != null && !lastMessage.isBlank() ? lastMessage : fallback;
    }

    public void onConfigUpdated(boolean enabled) {
        monitorEnabledSnapshot = enabled;
        if (!enabled) nextScanAt = null;
        else if (!pausedByRisk) {
            var cfg = wpinService.getConfig();
            nextScanAt = com.zeqi.worker.service.ScanHistory.afterEdit(LocalDateTime.now(), 30,
                    cfg.getMonitorIntervalMinutes(), cfg.getMonitorActiveHours(), recentRuns.peekFirst());
        }
    }

    public boolean isRunning() {
        return scanState.isRunning();
    }

    public boolean stopScan(String runId) { return scanState.requestStop(runId); }

    public Map<String, Object> queueStatus() {
        var status = getStatusSnapshot(false);
        status.put("runId", scanState.scanId());
        MonitorProgress progress = currentProgress;
        if (progress != null) progress.appendTrack(status);
        status.put("stopping", scanState.isStopping());
        status.put("currentTriggerSource", currentTriggerSource);
        status.put("recentRuns", new ArrayList<>(recentRuns));
        LocalDateTime next = nextScanAt;
        status.put("nextScanAt", pausedByRisk || next == null ? null : next.format(DT_FMT));
        return status;
    }

    public boolean requestStop() {
        if (!scanState.requestStop()) return false;
        lastMessage = "正在安全停止本轮外聘网采集…";
        return true;
    }

    public synchronized void resumeFromRisk() {
        if (platformRiskCooldown != null) {
            platformRiskCooldown.clear(ScoringModels.PLATFORM_WPIN);
        }
        riskVerifyUrl = null;
        pausedByRisk = false;
        riskStateHydrated = true;
        lastMessage = "已解除阿里云滑块验证暂停，可重新启动采集";
    }

    private synchronized boolean isRiskPaused() {
        if (!pausedByRisk && platformRiskCooldown != null
                && platformRiskCooldown.isActive(ScoringModels.PLATFORM_WPIN, Instant.now())) {
            pausedByRisk = true;
        }
        riskStateHydrated = true;
        return pausedByRisk;
    }

    private boolean readCachedRiskPaused() {
        if (!riskStateHydrated && platformRiskCooldown != null) {
            return isRiskPaused();
        }
        return pausedByRisk;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 75_000)
    public void tick() {
        WpinConfigDto cfg;
        try {
            cfg = wpinService.getConfig();
        } catch (Exception e) {
            log.debug("读取外聘网巡检配置失败: {}", e.getMessage());
            return;
        }
        monitorEnabledSnapshot = cfg.isMonitorEnabled();
        if (!monitorEnabledSnapshot) {
            nextScanAt = null;
            return;
        }
        if (isRiskPaused()) return;
        if (monitorCoordinator != null && monitorCoordinator.isMaintenanceFrozen()) return;

        LocalDateTime now = LocalDateTime.now();
        if (!PlatformMonitorCoordinator.isWithinActiveHours(cfg.getMonitorActiveHours(), now.toLocalTime())) {
            nextScanAt = PlatformMonitorCoordinator.nextActiveTime(cfg.getMonitorActiveHours(), now, nextScanAt);
            lastMessage = "当前处于静默时段（允许时段: " + cfg.getMonitorActiveHours() + "）";
            return;
        }
        if (scanState.isRunning()) return;
        if (nextScanAt == null) {
            nextScanAt = com.zeqi.worker.service.ScanHistory.initialDue(now, 30, cfg.getMonitorIntervalMinutes(),
                    recentRuns.peekFirst());
            return;
        }
        if (now.isBefore(nextScanAt)) return;

        // 可选水位闸（外聘网默认关闭 limit=0；仅当用户显式开启时才检查）
        if (cfg.getPendingQueueLimit() > 0 && pendingQueueCountService != null) {
            Integer pending = pendingQueueCountService.countPendingForPlatform(ScoringModels.PLATFORM_WPIN);
            var eval = waterlineGuard.evaluate(pending, cfg.getPendingQueueLimit(), cfg.getPendingQueueResumeLimit());
            if (eval.shouldPause()) {
                lastMessage = eval.message();
                nextScanAt = PlatformMonitorCoordinator.computeNextJitteredRun(now, cfg.getMonitorIntervalMinutes());
                return;
            }
        }

        runNowAsync(null, "SCHEDULED");
    }

    public boolean runNowAsync(Long explicitTrackId, String trigger) {
        return runNowAsync(explicitTrackId, trigger, false);
    }

    public boolean runNowAsync(Long explicitTrackId, String trigger, boolean fullMode) {
        if (isRiskPaused()) {
            lastMessage = "外聘网等待完成验证，请完成后点击继续采集";
            return false;
        }
        if (monitorCoordinator != null && monitorCoordinator.isMaintenanceFrozen()) {
            lastMessage = "系统正在执行维护更新，暂缓采集";
            return false;
        }
        if (playwrightManager != null
                && !playwrightManager.isLoggedIn(ScoringModels.PLATFORM_WPIN)
                && !playwrightManager.hasSavedSession(ScoringModels.PLATFORM_WPIN)) {
            lastMessage = "请先登录外聘网账号后再启动采集";
            return false;
        }
        if (!scanState.tryStartScan()) {
            return false;
        }


        currentTriggerSource = trigger;
        pausedByRisk = false;
        riskVerifyUrl = null;
        startedAt = LocalDateTime.now();
        currentProgressMessage = fullMode ? "正在初始化外聘网深度全量采集…" : "正在初始化外聘网快速采集…";
        currentProgressCurrent = 0;
        currentProgressTotal = 0;

        Thread.startVirtualThread(() -> {
            LocalDateTime runStart = startedAt;
            WpinCollector.CollectionResult result = null;
            PlatformMonitorCoordinator.Run run = null;
            boolean deferredByBusy = false;
            java.util.function.BooleanSupplier stopSignal = () -> scanState.isStopping()
                    || (monitorCoordinator != null && monitorCoordinator.isStopRequested(ScoringModels.PLATFORM_WPIN));
            try {
                if (monitorCoordinator != null) {
                    currentProgressMessage = "正在等待后台浏览器名额";
                    run = monitorCoordinator.awaitScan(ScoringModels.PLATFORM_WPIN, PlatformMonitorCoordinator.Operation.READ_ONLY_STEP,
                            stopSignal, java.time.Duration.ofSeconds(20));
                    if (run == null) {
                        deferredByBusy = !stopSignal.getAsBoolean();
                        lastMessage = deferredByBusy ? "浏览器繁忙，本轮已顺延（2 分钟后重试）" : "本轮已停止";
                        return;
                    }
                }
                var progress = new MonitorProgress(scanState.scanId(), msg -> {
                    currentProgressMessage = msg.getMessage();
                    if (msg.getCurrent() != null) currentProgressCurrent = msg.getCurrent();
                    if (msg.getTotal() != null) currentProgressTotal = msg.getTotal();
                    Consumer<JobProgressMessage> sink = defaultProgressBroadcaster;
                    if (sink != null) sink.accept(msg);
                });
                currentProgress = progress;
                WpinCollector.Collected collected;
                try {
                    collected = collector.collectPages(explicitTrackId, fullMode, stopSignal, progress);
                } finally {
                    // callWithScanTab 已关闭本轮临时页，评分和通知只保留账号与维护保护。
                    if (run != null) run.releaseBrowser();
                }
                result = collected.finish();
                lastScannedCount = result.getScannedCount();
                lastNewJobCount = result.getNewJobCount();
                lastMessage = result.getSummaryMessage();
                if (result.isRiskPaused()) {
                    pausedByRisk = true;
                    riskVerifyUrl = result.getRiskVerifyUrl();
                } else if (result.isLoginExpired()) {
                    if ("SCHEDULED".equalsIgnoreCase(trigger) && notificationRhythmService != null) {
                        notificationRhythmService.onPlatformAlertAsync(
                                ScoringModels.PLATFORM_WPIN,
                                NotificationModels.EVENT_LOGIN_EXPIRED,
                                "外聘网定时监控检测到登录态已失效，请打开本机择栖重新登录外聘网。");
                    }
                } else if (!stopSignal.getAsBoolean() && commAutoSyncScheduler != null) {
                    commAutoSyncScheduler.notifyScanCompleted(ScoringModels.PLATFORM_WPIN);
                }
            } catch (Exception e) {
                log.error("外聘网采集异常", e);
                lastMessage = "外聘网采集异常: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } finally {
                LocalDateTime finished = LocalDateTime.now();
                if (!deferredByBusy) {
                    lastScanAt = finished;
                }
                try {
                    WpinConfigDto cfg = wpinService.getConfig();
                    if (deferredByBusy) {
                        nextScanAt = cfg.isMonitorEnabled() && !pausedByRisk ? finished.plusMinutes(2) : null;
                    } else {
                        nextScanAt = cfg.isMonitorEnabled() && !pausedByRisk
                                ? PlatformMonitorCoordinator.computeNextJitteredRun(finished, cfg.getMonitorIntervalMinutes())
                                : null;
                    }
                } catch (Exception ignored) {
                    nextScanAt = null;
                } finally {
                    try {
                        if (!deferredByBusy) {
                            recordHistory(runStart, finished, fullMode ? "FULL_DELIVERY" : trigger, result);
                        }
                        if (pendingQueueCountService != null) pendingQueueCountService.invalidate(ScoringModels.PLATFORM_WPIN);
                    } finally {
                        currentProgressMessage = null;
                        currentProgress = null;
                        if (run != null) run.close();
                        scanState.finish();
                    }
                    if (result != null && result.isLoginExpired() && !result.isRiskPaused()) {
                        Consumer<JobProgressMessage> sink = defaultProgressBroadcaster;
                        if (sink != null) {
                            sink.accept(JobProgressMessage.loginExpired(
                                    ScoringModels.PLATFORM_WPIN,
                                    result.getSummaryMessage()));
                        }
                    }
                }
            }
        });
        return true;
    }

    /**
     * 外聘网受控单岗一键投递（供岗位列表/抽屉单岗投递与手动确认批量投递共用）。
     */
    public Map<String, Object> deliverSingleJob(Long jobId) {
        return deliverSingleJob(jobId, () -> false);
    }

    public Map<String, Object> deliverSingleJob(Long jobId, java.util.function.BooleanSupplier cancelled) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("unconfirmed", false);
        out.put("loginExpired", false);
        out.put("riskPaused", false);
        if (jobId == null || jobId <= 0) {
            out.put("success", false);
            out.put("message", "岗位 ID 无效");
            return out;
        }
        if (isRiskPaused()) {
            out.put("success", false);
            out.put("riskPaused", true);
            out.put("message", "外聘网正在等待阿里云安全验证，请先完成验证再投递");
            return out;
        }
        if (scanState.isRunning()) {
            out.put("success", false);
            out.put("message", "外聘网当前已有采集任务在运行，请等待完成或停止后再投递");
            return out;
        }
        var job = wpinService.findById(jobId);
        if (job == null) {
            out.put("success", false);
            out.put("message", "未找到对应的外聘网岗位");
            return out;
        }
        var preCheckCanonical = com.zeqi.application.scoring.platform.WpinPlatformJobAdapter.toCanonical(job);
        if (preCheckCanonical != null && com.zeqi.application.service.BossService.isPlatformClosed(preCheckCanonical.toScoringView())) {
            boolean objectiveClosed = com.zeqi.application.service.BossService.isObjectivePlatformClosed(preCheckCanonical.toScoringView());
            out.put("success", false);
            out.put("skipped", true);
            out.put("jobClosed", true);
            out.put("deliveryStatus", job.getDeliveryStatus() != null ? job.getDeliveryStatus() : "未投递");
            out.put("message", objectiveClosed
                    ? "该外聘网岗位已确认停招或下线，已自动跳过投递"
                    : "该外聘网岗位已标记停招或归档，如需投递请先在岗位列表恢复");
            return out;
        }
        if ("已投递".equals(job.getDeliveryStatus())) {
            out.put("success", true);
            out.put("alreadyApplied", true);
            out.put("deliveryStatus", "已投递");
            out.put("message", "该岗位已是已投递状态");
            ensureDeliveryFollowup(job, true, out);
            return out;
        }
        if (monitorCoordinator != null && !monitorCoordinator.tryAcquireBrowserSlot(ScoringModels.PLATFORM_WPIN)) {
            out.put("success", false);
            out.put("message", "另一平台正在使用采集浏览器，请稍后再试");
            return out;
        }
        try {
            WpinCollector.SingleDeliverResult res = collector.deliverSingleJob(job, cancelled);
            out.put("success", res.success());
            out.put("alreadyApplied", res.alreadyApplied());
            out.put("skipped", res.skipped());
            out.put("jobClosed", res.jobClosed());
            out.put("deliveryStatus", res.deliveryStatus());
            out.put("message", res.message());
            out.put("unconfirmed", res.unconfirmed());
            out.put("loginExpired", res.loginExpired());
            out.put("riskPaused", res.riskPaused());
            if (res.jobClosed() && platformCommSyncService != null) {
                try {
                    platformCommSyncService.syncSnapshotsAvailabilityForLocalJob(
                            ScoringModels.PLATFORM_WPIN, jobId,
                            com.zeqi.application.scoring.service.PlatformCommSyncService.AVAIL_CLOSED_CONFIRMED,
                            res.message());
                } catch (Exception ex) {
                    log.debug("外聘网单岗停招同步平台动态状态失败: {}", ex.getMessage());
                }
            }
            if (res.riskPaused()) {
                pausedByRisk = true;
                riskVerifyUrl = job.getSourceUrl();
            }
            if (res.success()) {
                if (pendingQueueCountService != null) pendingQueueCountService.invalidate(ScoringModels.PLATFORM_WPIN);
                ensureDeliveryFollowup(job, res.alreadyApplied(), out);
            }
            return out;
        } finally {
            if (monitorCoordinator != null) {
                monitorCoordinator.releaseBrowserSlot(ScoringModels.PLATFORM_WPIN);
            }
        }
    }

    private void ensureDeliveryFollowup(WpinJobEntity job, boolean alreadyApplied, Map<String, Object> result) {
        if (adapterRegistry == null || applicationTrackerService == null) return;
        try {
            var scoringJob = adapterRegistry.getScoringViewById(ScoringModels.PLATFORM_WPIN, job.getId());
            if (scoringJob == null) return;
            var tracker = alreadyApplied
                    ? applicationTrackerService.ensureAppliedForJob(ScoringModels.PLATFORM_WPIN, scoringJob,
                            Integer.valueOf(1).equals(job.getDeliveredAtUnknown()) ? null : job.getDeliveredAt())
                    : applicationTrackerService.ensureAppliedForJob(ScoringModels.PLATFORM_WPIN, scoringJob);
            result.put("tracker", tracker);
        } catch (RuntimeException e) {
            log.warn("同步外聘网投递跟进失败 (jobId={}): {}", job.getId(), e.getMessage());
            result.put("message", result.get("message") + "，跟进记录暂未同步");
        }
    }

    public Map<String, Object> getStatusSnapshot() {
        return getStatusSnapshot(true);
    }

    public Map<String, Object> getStatusSnapshot(boolean detailed) {
        WpinConfigDto cfg = detailed ? wpinService.getConfig() : null;
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("platform", ScoringModels.PLATFORM_WPIN);
        boolean active = scanState.isRunning();
        map.put("running", active);
        map.put("isRunning", active);
        map.put("isLoggedIn", playwrightManager != null && playwrightManager.isLoggedIn(ScoringModels.PLATFORM_WPIN));
        map.put("savedSession", playwrightManager != null && playwrightManager.hasSavedSession(ScoringModels.PLATFORM_WPIN));
        map.put("loginChecked", playwrightManager == null || playwrightManager.isLoginChecked(ScoringModels.PLATFORM_WPIN));
        map.put("stopping", active && scanState.isStopping());
        map.put("lastRun", recentRuns.peekFirst());
        map.put("pausedByRisk", detailed ? isRiskPaused() : readCachedRiskPaused());
        map.put("riskVerifyUrl", riskVerifyUrl);
        map.put("lastScanAt", lastScanAt != null ? lastScanAt.format(DT_FMT) : null);
        map.put("nextScanAt", nextScanAt != null ? nextScanAt.format(DT_FMT) : null);
        map.put("lastScannedCount", lastScannedCount);
        map.put("lastNewJobCount", lastNewJobCount);
        map.put("lastMessage", lastMessage);
        map.put("currentProgressMessage", currentProgressMessage);
        map.put("currentProgressCurrent", currentProgressCurrent);
        map.put("currentProgressTotal", currentProgressTotal);
        if (cfg != null && cfg.isMonitorEnabled() && cfg.getPendingQueueLimit() > 0 && pendingQueueCountService != null) {
            pendingQueueCountService.countPendingForPlatform(ScoringModels.PLATFORM_WPIN);
        }
        Integer pending = pendingQueueCountService == null ? null
                : pendingQueueCountService.cachedPendingForPlatform(ScoringModels.PLATFORM_WPIN);
        if (cfg == null) {
            map.putAll(waterlineGuard.cachedSnapshotFields(pending, monitorEnabledSnapshot));
            return map;
        }
        monitorEnabledSnapshot = cfg.isMonitorEnabled();
        map.put("monitorEnabled", cfg.isMonitorEnabled());
        map.put("monitorIntervalMinutes", cfg.getMonitorIntervalMinutes());
        map.put("monitorActiveHours", cfg.getMonitorActiveHours());
        map.put("pauseReason", Boolean.TRUE.equals(map.get("pausedByRisk")) ? "外聘网等待完成安全验证" : null);
        map.put("dailyDetailUsed", cfg.getDailyDetailUsed());
        map.put("dailyDetailBudget", cfg.getDailyDetailBudget());
        map.put("todayDetailFetchCount", cfg.getDailyDetailUsed());
        map.put("monitorDailyDetailLimit", cfg.getDailyDetailBudget());
        map.put("todayDeliveredCount", wpinService.countTodayDeliveredJobs());
        map.put("enableExpectFeed", cfg.isEnableExpectFeed());
        map.put("enableKeywordSearch", cfg.isEnableKeywordSearch());
        map.put("manualBatchDeliverLimit", cfg.getManualBatchDeliverLimit());
        map.putAll(waterlineGuard.snapshotFields(pending, cfg.getPendingQueueLimit(), cfg.getPendingQueueResumeLimit(), cfg.isMonitorEnabled()));
        map.put("recentRuns", new ArrayList<>(recentRuns));
        return map;
    }

    private void recordHistory(
            LocalDateTime start,
            LocalDateTime finish,
            String trigger,
            WpinCollector.CollectionResult result
    ) {
        String mode = "FULL_DELIVERY".equals(trigger) ? "FULL_DELIVERY"
                : ("SCHEDULED".equals(trigger) ? "MONITOR_SCAN" : "MANUAL_SCAN");
        long duration = start != null ? Math.max(1L, Duration.between(start, finish).getSeconds()) : 1L;
        String status = result == null ? "FAILED"
                : (result.isRiskPaused() ? "RISK_PAUSED"
                : (result.isLoginExpired() ? "LOGIN_EXPIRED" : "COMPLETED"));
        BossJobService.RunHistoryItem item = new BossJobService.RunHistoryItem(
                mode,
                trigger != null ? trigger : "MANUAL",
                status,
                start != null ? start.format(DT_FMT) : finish.format(DT_FMT),
                finish.format(DT_FMT),
                duration,
                result != null ? result.getScannedCount() : 0,
                result != null ? result.getNewJobCount() : 0,
                0,
                0,
                result != null ? result.getSummaryMessage() : lastMessage
        );
        if (scanHistory != null) scanHistory.record("wpin", item);
        recentRuns.addFirst(item);
        while (recentRuns.size() > MAX_RECENT_RUNS) {
            recentRuns.removeLast();
        }
    }
}
