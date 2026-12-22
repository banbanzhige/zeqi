package com.zeqi.worker.gxrc;

import com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.notification.dto.NotificationModels;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PendingQueueCountService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.dto.MonitorProgress;
import com.zeqi.worker.manager.PlaywrightManager;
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
 * 广西人才网（gxrc）定时巡检与受控串行调度器（M2.4 / M2.6 / M2.8）。
 * <p>
 * 复用 PlatformMonitorCoordinator 单浏览器槽位与 PendingQueueWaterlineGuard 水位闸；
 * 严禁默认自动群投，仅当开启监控且处于定时巡检时才会触发登录失效/安全验证告警。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GxrcMonitorScheduler {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_RECENT_RUNS = 20;

    private final GxrcService gxrcService;
    private final GxrcCollector collector;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private PendingQueueCountService pendingQueueCountService;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private PlaywrightManager playwrightManager;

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
        recentRuns.addAll(history.recent("gxrc"));
    }

    private volatile boolean monitorEnabledSnapshot;
    private volatile boolean pausedByRisk = false;
    private volatile boolean riskStateHydrated = false;
    private volatile boolean accountMismatchWarning = false;
    private volatile String riskVerifyUrl;
    private volatile LocalDateTime startedAt;
    private volatile LocalDateTime lastScanAt;
    private volatile LocalDateTime nextScanAt;
    private volatile int lastScannedCount;
    private volatile int lastNewJobCount;
    private volatile String lastMessage = "广西人才网已就绪（登录后选择广西目标城市即可手动或定时采集）";
    private volatile String currentTaskMode;
    private volatile String currentProgressMessage;
    private volatile int currentProgressCurrent;
    private volatile int currentProgressTotal;
    private volatile Consumer<JobProgressMessage> defaultProgressBroadcaster;

    public void setDefaultProgressBroadcaster(Consumer<JobProgressMessage> broadcaster) {
        this.defaultProgressBroadcaster = broadcaster;
    }

    public void setDependenciesForTesting(
            PlatformMonitorCoordinator monitorCoordinator,
            PendingQueueCountService pendingQueueCountService,
            PlatformRiskCooldown platformRiskCooldown,
            PlaywrightManager playwrightManager,
            NotificationRhythmService notificationRhythmService
    ) {
        this.monitorCoordinator = monitorCoordinator;
        this.pendingQueueCountService = pendingQueueCountService;
        this.platformRiskCooldown = platformRiskCooldown;
        this.playwrightManager = playwrightManager;
        this.notificationRhythmService = notificationRhythmService;
    }

    public String getLastMessageOrDefault(String fallback) {
        return lastMessage != null && !lastMessage.isBlank() ? lastMessage : fallback;
    }

    public boolean isRunning() {
        return scanState.isRunning();
    }

    public void onConfigUpdated(boolean allowClearRisk) {
        if (allowClearRisk) {
            resumeFromRisk();
        }
        try {
            GxrcConfigDto cfg = gxrcService.getConfig();
            monitorEnabledSnapshot = cfg.isMonitorEnabled();
            if (!monitorEnabledSnapshot) {
                nextScanAt = null;
            } else if (!pausedByRisk) {
                nextScanAt = com.zeqi.worker.service.ScanHistory.afterEdit(LocalDateTime.now(), 30,
                        cfg.getMonitorIntervalMinutes(), cfg.getMonitorActiveHours(), recentRuns.peekFirst());
            }
        } catch (Exception ignored) {
        }
    }

    public boolean isRiskPausedForAccountSwitch() { return isRiskPaused(); }

    public void onAccountSwitched() {
        accountMismatchWarning = false;
        nextScanAt = null;
        monitorEnabledSnapshot = false;
        lastMessage = "已切换账号，请重新核对求职方向";
        if (pendingQueueCountService != null) pendingQueueCountService.invalidate(ScoringModels.PLATFORM_GXRC);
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
        lastMessage = "正在安全停止本轮广西人才网采集…";
        return true;
    }

    public synchronized void resumeFromRisk() {
        if (platformRiskCooldown != null) {
            platformRiskCooldown.clear(ScoringModels.PLATFORM_GXRC);
        }
        riskVerifyUrl = null;
        pausedByRisk = false;
        riskStateHydrated = true;
        lastMessage = "已解除广西人才网安全验证暂停，可重新启动采集";
    }

    private synchronized boolean isRiskPaused() {
        if (!pausedByRisk && platformRiskCooldown != null
                && platformRiskCooldown.isActive(ScoringModels.PLATFORM_GXRC, Instant.now())) {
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

    @Scheduled(fixedDelay = 60_000, initialDelay = 80_000)
    public void tick() {
        GxrcConfigDto cfg;
        try {
            cfg = gxrcService.getConfig();
        } catch (Exception e) {
            log.debug("读取广西人才网巡检配置失败: {}", e.getMessage());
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

        if (cfg.getPendingQueueLimit() > 0 && pendingQueueCountService != null) {
            Integer pending = pendingQueueCountService.countPendingForPlatform(ScoringModels.PLATFORM_GXRC);
            var eval = waterlineGuard.evaluate(pending, cfg.getPendingQueueLimit(), cfg.getPendingQueueResumeLimit());
            if (eval.shouldPause()) {
                lastMessage = eval.message();
                nextScanAt = PlatformMonitorCoordinator.computeNextJitteredRun(now, cfg.getMonitorIntervalMinutes());
                return;
            }
        }

        runNowAsync(null, "SCHEDULED", false);
    }

    public boolean runNowAsync(Long explicitTrackId, String trigger) {
        return runNowAsync(explicitTrackId, trigger, false);
    }

    public boolean runNowAsync(Long explicitTrackId, String trigger, boolean fullMode) {
        if (isRiskPaused()) {
            lastMessage = "广西人才网正在等待完成安全验证，完成后请点击继续采集";
            return false;
        }
        if (monitorCoordinator != null && monitorCoordinator.isMaintenanceFrozen()) {
            lastMessage = "系统正在执行维护更新，暂缓采集";
            return false;
        }
        if (playwrightManager != null
                && !playwrightManager.isLoggedIn(ScoringModels.PLATFORM_GXRC)
                && !playwrightManager.hasSavedSession(ScoringModels.PLATFORM_GXRC)) {
            lastMessage = "请先登录广西人才网账号后再启动采集";
            return false;
        }
        if (!scanState.tryStartScan()) {
            return false;
        }


        currentTriggerSource = trigger;
        pausedByRisk = false;
        accountMismatchWarning = false;
        riskVerifyUrl = null;
        startedAt = LocalDateTime.now();
        currentTaskMode = fullMode ? "FULL_SCAN" : ("SCHEDULED".equalsIgnoreCase(trigger) ? "MONITOR_SCAN" : "MANUAL_SCAN");
        currentProgressMessage = fullMode ? "正在初始化广西人才网深度全量采集…" : "正在初始化广西人才网快速增量采集…";
        currentProgressCurrent = 0;
        currentProgressTotal = 0;

        Thread.startVirtualThread(() -> executeRun(explicitTrackId, trigger, fullMode));
        return true;
    }

    void executeRun(Long explicitTrackId, String trigger, boolean fullMode) {
        LocalDateTime runStart = startedAt != null ? startedAt : LocalDateTime.now();
        GxrcCollector.CollectionResult result = null;
        PlatformMonitorCoordinator.Run run = null;
        boolean deferredByBusy = false;
        java.util.function.BooleanSupplier stopSignal = () -> scanState.isStopping()
                || (monitorCoordinator != null && monitorCoordinator.isStopRequested(ScoringModels.PLATFORM_GXRC));
        try {
            if (monitorCoordinator != null) {
                currentProgressMessage = "正在等待后台浏览器名额";
                run = monitorCoordinator.awaitScan(ScoringModels.PLATFORM_GXRC, PlatformMonitorCoordinator.Operation.READ_ONLY_STEP,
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
            GxrcCollector.Collected collected;
            try {
                collected = collector.collectPages(explicitTrackId, fullMode, stopSignal, progress);
            } finally {
                // callWithScanTab 已关闭本轮临时页，评分和通知只保留账号与维护保护。
                if (run != null) run.releaseBrowser();
            }
            result = collected.finish();
            if (result != null) {
                lastScannedCount = result.getScannedCount();
                lastNewJobCount = result.getNewJobCount();
                lastMessage = result.getSummaryMessage();
                accountMismatchWarning = result.isAccountMismatchPaused();
                if (result.isRiskPaused()) {
                    pausedByRisk = true;
                    riskVerifyUrl = result.getRiskVerifyUrl();
                    if ("SCHEDULED".equalsIgnoreCase(trigger) && monitorEnabledSnapshot && notificationRhythmService != null) {
                        notificationRhythmService.onPlatformAlertAsync(
                                ScoringModels.PLATFORM_GXRC,
                                NotificationModels.EVENT_SECURITY_VERIFY,
                                "广西人才网定时监控触发安全验证，已自动暂停保护账号，请打开择栖处理。"
                        );
                    }
                } else if (result.isLoginExpired()) {
                    if ("SCHEDULED".equalsIgnoreCase(trigger) && monitorEnabledSnapshot && notificationRhythmService != null) {
                        notificationRhythmService.onPlatformAlertAsync(
                                ScoringModels.PLATFORM_GXRC,
                                NotificationModels.EVENT_LOGIN_EXPIRED,
                                "广西人才网定时监控检测到登录态已失效，请打开本机择栖重新登录广西人才网。"
                        );
                    }
                }
            }
        } catch (Exception e) {
            log.error("广西人才网采集异常", e);
            lastMessage = "广西人才网采集异常: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
        } finally {
            LocalDateTime finished = LocalDateTime.now();
            if (!deferredByBusy) {
                lastScanAt = finished;
            }
            try {
                GxrcConfigDto cfg = gxrcService.getConfig();
                monitorEnabledSnapshot = cfg.isMonitorEnabled();
                if (deferredByBusy) {
                    nextScanAt = cfg.isMonitorEnabled() && !pausedByRisk ? finished.plusMinutes(2) : null;
                } else {
                    nextScanAt = cfg.isMonitorEnabled() && !pausedByRisk && (result == null || !result.isStoppedByUser())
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
                    if (pendingQueueCountService != null) {
                        pendingQueueCountService.invalidate(ScoringModels.PLATFORM_GXRC);
                    }
                } finally {
                    currentTaskMode = null;
                    currentProgressMessage = null;
                    currentProgress = null;
                    if (run != null) run.close();
                    scanState.finish();
                }
                if (result != null && result.isLoginExpired() && !result.isRiskPaused()) {
                    Consumer<JobProgressMessage> sink = defaultProgressBroadcaster;
                    if (sink != null) {
                        sink.accept(JobProgressMessage.loginExpired(
                                ScoringModels.PLATFORM_GXRC,
                                result.getSummaryMessage()));
                    }
                }
            }
        }
    }

    public Map<String, Object> getStatusSnapshot() {
        return getStatusSnapshot(true);
    }

    public Map<String, Object> getStatusSnapshot(boolean detailed) {
        GxrcConfigDto cfg = detailed ? gxrcService.getConfig() : null;
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("platform", ScoringModels.PLATFORM_GXRC);
        boolean active = scanState.isRunning();
        map.put("running", active);
        map.put("isRunning", active);
        map.put("isLoggedIn", playwrightManager != null && playwrightManager.isLoggedIn(ScoringModels.PLATFORM_GXRC));
        map.put("savedSession", playwrightManager != null && playwrightManager.hasSavedSession(ScoringModels.PLATFORM_GXRC));
        map.put("loginChecked", playwrightManager == null || playwrightManager.isLoginChecked(ScoringModels.PLATFORM_GXRC));
        map.put("stopping", active && scanState.isStopping());
        map.put("lastRun", recentRuns.peekFirst());
        map.put("pausedByRisk", detailed ? isRiskPaused() : readCachedRiskPaused());
        map.put("riskVerifyUrl", riskVerifyUrl);
        map.put("accountMismatchWarning", accountMismatchWarning);
        map.put("lastScanAt", lastScanAt != null ? lastScanAt.format(DT_FMT) : null);
        map.put("nextScanAt", nextScanAt != null ? nextScanAt.format(DT_FMT) : null);
        map.put("lastScannedCount", lastScannedCount);
        map.put("lastNewJobCount", lastNewJobCount);
        map.put("lastMessage", lastMessage);
        map.put("currentTaskMode", currentTaskMode);
        map.put("currentProgressMessage", currentProgressMessage);
        map.put("currentProgressCurrent", currentProgressCurrent);
        map.put("currentProgressTotal", currentProgressTotal);
        map.put("runningSeconds", active && startedAt != null ? Duration.between(startedAt, LocalDateTime.now()).getSeconds() : 0L);

        if (cfg != null && cfg.isMonitorEnabled() && cfg.getPendingQueueLimit() > 0 && pendingQueueCountService != null) {
            pendingQueueCountService.countPendingForPlatform(ScoringModels.PLATFORM_GXRC);
        }
        Integer pending = pendingQueueCountService == null ? null
                : pendingQueueCountService.cachedPendingForPlatform(ScoringModels.PLATFORM_GXRC);
        if (cfg == null) {
            map.putAll(waterlineGuard.cachedSnapshotFields(pending, monitorEnabledSnapshot));
            return map;
        }
        monitorEnabledSnapshot = cfg.isMonitorEnabled();
        map.put("monitorEnabled", cfg.isMonitorEnabled());
        map.put("monitorIntervalMinutes", cfg.getMonitorIntervalMinutes());
        map.put("monitorActiveHours", cfg.getMonitorActiveHours());
        map.put("pauseReason", Boolean.TRUE.equals(map.get("pausedByRisk"))
                ? "广西人才网触发安全验证，定时监控已暂停"
                : (accountMismatchWarning ? "检测到广西人才网登录账号切换，个人同步已暂停" : null));
        map.put("dailyDetailUsed", cfg.getDailyDetailUsed());
        map.put("dailyDetailBudget", cfg.getDailyDetailBudget());
        map.put("todayDetailFetchCount", cfg.getDailyDetailUsed());
        map.put("monitorDailyDetailLimit", cfg.getDailyDetailBudget());
        map.put("todayDeliveredCount", gxrcService.countTodayDeliveredJobs());
        map.put("enableExpectFeed", cfg.isEnableExpectFeed());
        map.put("enableKeywordSearch", cfg.isEnableKeywordSearch());
        map.putAll(waterlineGuard.snapshotFields(pending, cfg.getPendingQueueLimit(), cfg.getPendingQueueResumeLimit(), cfg.isMonitorEnabled()));
        map.put("recentRuns", new ArrayList<>(recentRuns));
        return map;
    }

    private void recordHistory(
            LocalDateTime start,
            LocalDateTime finish,
            String trigger,
            GxrcCollector.CollectionResult result
    ) {
        String mode = "FULL_DELIVERY".equals(trigger) ? "FULL_DELIVERY"
                : ("SCHEDULED".equals(trigger) ? "MONITOR_SCAN" : "MANUAL_SCAN");
        long duration = start != null ? Math.max(1L, Duration.between(start, finish).getSeconds()) : 1L;
        String status = result == null || result.isFailed() ? "FAILED"
                : result.isAccountMismatchPaused() ? "ACCOUNT_MISMATCH"
                : (result.isRiskPaused() ? "RISK_PAUSED"
                : (result.isLoginExpired() ? "LOGIN_EXPIRED"
                : (result.isStoppedByUser() ? "STOPPED" : result.isPartial() ? "PARTIAL" : "COMPLETED")));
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
        if (scanHistory != null) scanHistory.record("gxrc", item);
        recentRuns.addFirst(item);
        while (recentRuns.size() > MAX_RECENT_RUNS) {
            recentRuns.removeLast();
        }
    }
}
