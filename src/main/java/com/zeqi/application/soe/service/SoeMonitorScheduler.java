package com.zeqi.application.soe.service;

import com.zeqi.application.soe.dto.SoeModels.SoeConfigDto;
import com.zeqi.application.soe.dto.SoeModels.SourceItemView;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.dto.MonitorProgress;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.service.BossJobService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentLinkedDeque;
import com.zeqi.worker.service.PlatformTaskState;
import java.util.function.Consumer;

/**
 * 央国企招聘（soe）独立低频纯 HTTP 巡检调度器。
 * <p>
 * 防漂移红线 #5：严禁调用 PlatformMonitorCoordinator.tryAcquireBrowserSlot，
 * 不启动 Chromium，不抢占 Boss/智联/猎聘/51job 的全局浏览器槽位；仅校验 isMaintenanceFrozen()。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SoeMonitorScheduler {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_RECENT_RUNS = 20;

    private final SoeService soeService;
    private final SoeSourceCatalogService catalogService;
    private final SoeCollectionService collectionService;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    private final PlatformTaskState scanState = new PlatformTaskState();
    private volatile String currentTriggerSource;
    private volatile MonitorProgress currentProgress;
    private final Deque<BossJobService.RunHistoryItem> recentRuns = new ConcurrentLinkedDeque<>();
    private com.zeqi.worker.service.ScanHistory scanHistory;

    @org.springframework.beans.factory.annotation.Autowired
    void restoreScanHistory(com.zeqi.worker.service.ScanHistory history) {
        scanHistory = history;
        recentRuns.addAll(history.recent("soe"));
    }

    private volatile LocalDateTime startedAt;
    private volatile LocalDateTime lastScanAt;
    private volatile LocalDateTime nextScanAt;
    private volatile int lastScannedCount;
    private volatile int lastNewJobCount;
    private volatile String lastMessage = "央国企公开源免登录就绪";
    private volatile String currentProgressMessage;
    private volatile int currentProgressCurrent;
    private volatile int currentProgressTotal;
    private volatile Consumer<JobProgressMessage> defaultProgressBroadcaster;

    public void setDefaultProgressBroadcaster(Consumer<JobProgressMessage> broadcaster) {
        this.defaultProgressBroadcaster = broadcaster;
    }

    public void onConfigUpdated(boolean enabled) {
        if (!enabled) nextScanAt = null;
        else {
            var cfg = soeService.getConfig();
            nextScanAt = com.zeqi.worker.service.ScanHistory.afterEdit(LocalDateTime.now(), 20,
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
        status.put("nextScanAt", next == null ? null : next.format(DT_FMT));
        return status;
    }

    public boolean requestStop() {
        if (!scanState.requestStop()) return false;
        lastMessage = "正在安全停止本轮央国企巡检…";
        return true;
    }

    @Scheduled(fixedDelay = 60_000, initialDelay = 65_000)
    public void tick() {
        SoeConfigDto config;
        try {
            config = soeService.getConfig();
        } catch (Exception e) {
            log.debug("读取央国企巡检配置失败: {}", e.getMessage());
            return;
        }
        if (!config.isMonitorEnabled()) {
            nextScanAt = null;
            return;
        }
        if (monitorCoordinator != null && monitorCoordinator.isMaintenanceFrozen()) {
            return;
        }
        LocalDateTime now = LocalDateTime.now();
        if (!PlatformMonitorCoordinator.isWithinActiveHours(config.getMonitorActiveHours(), now.toLocalTime())) {
            nextScanAt = PlatformMonitorCoordinator.nextActiveTime(config.getMonitorActiveHours(), now, nextScanAt);
            lastMessage = "当前处于静默时段（允许时段: " + config.getMonitorActiveHours() + "）";
            return;
        }
        if (scanState.isRunning()) return;
        if (nextScanAt == null) {
            nextScanAt = com.zeqi.worker.service.ScanHistory.initialDue(now, 20, config.getMonitorIntervalMinutes(),
                    recentRuns.peekFirst());
            lastMessage = "央国企定时巡检已就绪，即将开始首轮拉取";
            return;
        }
        if (now.isBefore(nextScanAt)) return;

        runNowAsync(null, null, "SCHEDULED");
    }

    public boolean runNowAsync(String explicitSourceId, Long explicitTrackId, String trigger) {
        if (monitorCoordinator != null && monitorCoordinator.isMaintenanceFrozen()) {
            lastMessage = "系统正在执行维护更新，暂缓巡检";
            return false;
        }
        collectionService.validateTrackSelection(explicitTrackId);
        if (!scanState.tryStartScan()) {
            return false;
        }
        currentTriggerSource = trigger;
        startedAt = LocalDateTime.now();
        currentProgressMessage = "正在初始化央国企公开数据源巡检…";
        currentProgressCurrent = 0;
        currentProgressTotal = 0;

        CompletableFuture.runAsync(() -> {
            LocalDateTime runStart = startedAt;
            SoeCollectionService.RunResult result = null;
            try {
                var progress = new MonitorProgress(scanState.scanId(), msg -> {
                    currentProgressMessage = msg.getMessage();
                    if (msg.getCurrent() != null) currentProgressCurrent = msg.getCurrent();
                    if (msg.getTotal() != null) currentProgressTotal = msg.getTotal();
                    Consumer<JobProgressMessage> sink = defaultProgressBroadcaster;
                    if (sink != null) sink.accept(msg);
                });
                currentProgress = progress;
                result = collectionService.executeRun(
                        explicitSourceId, explicitTrackId,
                        () -> scanState.isStopping() || (monitorCoordinator != null && monitorCoordinator.isShutdownRequested()),
                        progress);
                lastScannedCount = result.getScannedCount();
                lastNewJobCount = result.getNewJobCount();
                lastMessage = result.getSummaryMessage();
            } catch (Exception e) {
                log.error("央国企巡检执行异常", e);
                lastMessage = "央国企巡检异常: " + (e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName());
            } finally {
                LocalDateTime finished = LocalDateTime.now();
                lastScanAt = finished;
                try {
                    SoeConfigDto cfg = soeService.getConfig();
                    nextScanAt = cfg.isMonitorEnabled()
                            ? PlatformMonitorCoordinator.computeNextJitteredRun(finished, cfg.getMonitorIntervalMinutes())
                            : null;
                } catch (Exception e) {
                    nextScanAt = null;
                    log.warn("央国企巡检结束后读取配置失败: {}", e.getMessage());
                } finally {
                    try {
                        recordHistory(runStart, finished, trigger, result);
                    } finally {
                        currentProgressMessage = null;

                        currentProgress = null;
                        scanState.finish();
                    }
                }
            }
        });
        return true;
    }

    private void recordHistory(
            LocalDateTime start,
            LocalDateTime finish,
            String trigger,
            SoeCollectionService.RunResult result
    ) {
        String mode = "SCHEDULED".equals(trigger) ? "MONITOR_SCAN" : "MANUAL_SCAN";
        String startedAt = start != null ? start.format(DT_FMT) : finish.format(DT_FMT);
        String finishedAt = finish.format(DT_FMT);
        long durationSeconds = start != null ? Math.max(1L, Duration.between(start, finish).getSeconds()) : 1L;
        int scanned = result != null ? result.getScannedCount() : 0;
        int newJobs = result != null ? result.getNewJobCount() : 0;
        String status;
        String summary;
        if (result != null) {
            status = result.isStoppedEarly()
                    ? "STOPPED"
                    : (result.getSourcesFailed() > 0 && result.getSourcesSucceeded() == 0 ? "FAILED" : "SUCCESS");
            summary = result.getSummaryMessage();
        } else {
            status = "FAILED";
            summary = lastMessage;
        }
        BossJobService.RunHistoryItem item = new BossJobService.RunHistoryItem(
                mode,
                trigger != null ? trigger : "MANUAL",
                status,
                startedAt,
                finishedAt,
                durationSeconds,
                scanned,
                newJobs,
                0,
                0,
                summary
        );
        if (scanHistory != null) scanHistory.record("soe", item);
        recentRuns.addFirst(item);
        while (recentRuns.size() > MAX_RECENT_RUNS) {
            recentRuns.removeLast();
        }
    }

    public Map<String, Object> getStatusSnapshot() {
        return getStatusSnapshot(true);
    }

    public Map<String, Object> getStatusSnapshot(boolean detailed) {
        if (!detailed) {
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("isRunning", scanState.isRunning());
            summary.put("lastScanAt", lastScanAt != null ? lastScanAt.format(DT_FMT) : null);
            summary.put("pausedByRisk", false);
            summary.put("lastMessage", lastMessage);
            summary.put("currentProgressMessage", currentProgressMessage);
            summary.put("currentProgressCurrent", currentProgressCurrent);
            summary.put("currentProgressTotal", currentProgressTotal);
            return summary;
        }
        SoeConfigDto cfg = soeService.getConfig();
        List<SourceItemView> sources = catalogService.listAllSources();
        long subscribed = sources.stream().filter(SourceItemView::isEnabled).count();
        long paused = sources.stream().filter(s -> s.isEnabled() && s.isAutoPaused()).count();
        boolean isRun = scanState.isRunning();

        Map<String, Object> snap = new LinkedHashMap<>();
        snap.put("success", true);
        snap.put("platform", "soe");
        snap.put("requiresLogin", false);
        snap.put("isLoggedIn", true);
        snap.put("enabled", cfg.isMonitorEnabled());
        snap.put("monitorEnabled", cfg.isMonitorEnabled());
        snap.put("intervalMinutes", cfg.getMonitorIntervalMinutes());
        snap.put("activeHours", cfg.getMonitorActiveHours());
        snap.put("autoDeliver", false);
        snap.put("autoGreet", false);
        snap.put("isRunning", isRun);
        snap.put("stopping", isRun && scanState.isStopping());
        snap.put("pausedByRisk", false);
        snap.put("pauseReason", null);
        snap.put("todayDeliveredCount", soeService.countTodayDeliveredJobs());
        snap.put("dailyDeliverLimit", 0);
        snap.put("subscribedSourceCount", subscribed);
        snap.put("healthySourceCount", Math.max(0L, subscribed - paused));
        snap.put("pausedSourceCount", paused);
        snap.put("lastScanAt", lastScanAt != null ? lastScanAt.format(DT_FMT) : null);
        snap.put("nextScanAt", nextScanAt != null ? nextScanAt.format(DT_FMT) : null);
        snap.put("lastScannedCount", lastScannedCount);
        snap.put("lastNewJobCount", lastNewJobCount);
        snap.put("lastQualifiedNewJobCount", 0);
        snap.put("lastDeliveredCount", 0);
        snap.put("lastMessage", lastMessage);
        snap.put("currentTaskMode", isRun ? "SOE_HTTP_SCAN" : null);
        snap.put("currentProgressMessage", currentProgressMessage);
        snap.put("currentProgressCurrent", currentProgressCurrent);
        snap.put("currentProgressTotal", currentProgressTotal);
        snap.put("runningSeconds", isRun && startedAt != null ? Math.max(0L, Duration.between(startedAt, LocalDateTime.now()).getSeconds()) : 0L);
        snap.put("lastRun", recentRuns.peekFirst());
        snap.put("recentRuns", new ArrayList<>(recentRuns));
        return snap;
    }
}
