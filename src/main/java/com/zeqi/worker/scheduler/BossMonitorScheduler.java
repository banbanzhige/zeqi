package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.service.AiAdvisorService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.worker.boss.Boss;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.dto.MonitorProgress;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.utils.Bot;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.Consumer;

/**
 * Boss直聘定时增量监控调度器。
 * 架构保持平台解耦，后续扩展猎聘等平台时可按同样约定实现对应 Scheduler。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BossMonitorScheduler {

    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final long OFFLINE_ALERT_COOLDOWN_MS = 60L * 60L * 1000L; // 掉线告警冷却 60 分钟

    private final ConfigService configService;
    private final BossService bossService;
    private final BossJobService bossJobService;
    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private AiAdvisorService aiAdvisorService;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.JobTrackService jobTrackService;

    @Autowired(required = false)
    private com.zeqi.application.notification.service.NotificationRhythmService notificationRhythmService;

    @Autowired(required = false)
    private PlatformCommAutoSyncScheduler commAutoSyncScheduler;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.PendingQueueCountService pendingQueueCountService;

    private final AtomicBoolean scanClaimed = new AtomicBoolean();
    private volatile boolean monitorEnabledSnapshot;

    private final com.zeqi.worker.utils.PendingQueueWaterlineGuard waterlineGuard =
            new com.zeqi.worker.utils.PendingQueueWaterlineGuard();

    private volatile boolean pausedByRisk = false;
    private volatile boolean pausedByPersistedCooldown = false;
    private volatile String pauseReason = null;
    private volatile LocalDateTime lastScanAt = null;
    private volatile LocalDateTime nextScanAt = null;
    private volatile int lastScannedCount = 0;
    private volatile int lastNewJobCount = 0;
    private volatile int lastQualifiedNewJobCount = 0;
    private volatile int lastDeliveredCount = 0;
    private volatile String lastMessage = "尚未执行监控扫描";
    private volatile long lastOfflineAlertMs = 0L;
    private volatile Consumer<JobProgressMessage> defaultProgressBroadcaster;

    public void setDefaultProgressBroadcaster(Consumer<JobProgressMessage> broadcaster) {
        this.defaultProgressBroadcaster = broadcaster;
    }

    void setNextScanAtForTest(LocalDateTime nextScanAt) {
        this.nextScanAt = nextScanAt;
    }

    void setPendingQueueCountServiceForTest(com.zeqi.application.scoring.service.PendingQueueCountService service) {
        this.pendingQueueCountService = service;
    }

    /**
     * 每分钟巡检一次是否到达监控执行窗口（真正执行间隔由 boss_config.monitor_interval_minutes + 随机抖动控制）
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 20_000)
    public void tick() {
        dispatchTick();
    }

    Thread dispatchTick() {
        if (!scanClaimed.compareAndSet(false, true)) return null;
        return dispatchClaimed(this::checkSchedule);
    }

    private Thread dispatchClaimed(Runnable operation) {
        try {
            return Thread.ofVirtual().name("boss-monitor").start(() -> {
                try {
                    operation.run();
                } catch (Exception e) {
                    log.warn("Boss 监控任务执行异常", e);
                    lastMessage = "本次扫描未完成，请稍后重试";
                } finally {
                    scanClaimed.set(false);
                }
            });
        } catch (RuntimeException | Error failure) {
            scanClaimed.set(false);
            throw failure;
        }
    }

    private void syncRiskPauseFromCooldown() {
        java.util.Optional<com.zeqi.application.service.PlatformRiskCooldown.CooldownState> state =
                bossJobService.getActiveRiskCooldownState();
        if (state != null && state.isPresent()) {
            if (!pausedByRisk) {
                pausedByRisk = true;
                pausedByPersistedCooldown = true;
            }
            String persistedReason = state.get().pauseReason();
            if (persistedReason != null && !persistedReason.isBlank()) {
                pauseReason = persistedReason;
                if ("尚未执行监控扫描".equals(lastMessage) || "监控已就绪，即将开始首轮扫描".equals(lastMessage)) {
                    lastMessage = persistedReason;
                }
            } else if (pauseReason == null || pauseReason.isBlank()) {
                pauseReason = "触发 Boss 安全验证或风控保护，定时监控正处于冷却暂停期";
            }
            nextScanAt = null;
        } else if (pausedByPersistedCooldown) {
            pausedByRisk = false;
            pausedByPersistedCooldown = false;
            pauseReason = null;
        }
    }

    private void checkSchedule() {
        BossConfig config;
        try {
            config = configService.getBossConfig();
        } catch (Exception e) {
            log.debug("定时监控读取Boss配置失败: {}", e.getMessage());
            return;
        }

        monitorEnabledSnapshot = config != null && Boolean.TRUE.equals(config.getMonitorEnabled());
        if (!monitorEnabledSnapshot) {
            nextScanAt = null;
            return;
        }

        syncRiskPauseFromCooldown();
        if (pausedByRisk || bossJobService.isInRiskCooldown()) {
            return;
        }

        LocalDateTime now = LocalDateTime.now();
        if (!isWithinActiveHours(config.getMonitorActiveHours(), now.toLocalTime())) {
            nextScanAt = PlatformMonitorCoordinator.nextActiveTime(config.getMonitorActiveHours(), now, nextScanAt);
            lastMessage = "当前处于静默时段（允许时段: " + config.getMonitorActiveHours() + "）";
            return;
        }

        if (bossJobService.isRunning() || (monitorCoordinator != null && monitorCoordinator.isAccountBusy("boss"))) {
            return;
        }
        refreshCachedExclusiveReason(config);
        if (monitorCoordinator != null && monitorCoordinator.isAnotherPlatformRunning("boss")
                && (!monitorCoordinator.canJoinReadOnlyScan("boss") || !BossJobService.supportsReadSteps(config))) {
            String exclusiveReason = Boss.describeExclusiveReadReason(config, Boss.ExecutionMode.MONITOR_SCAN, false);
            lastMessage = monitorCoordinator.describeMonitorWaitMessage("boss", exclusiveReason);
            return;
        }

        if (nextScanAt == null) {
            // 首次开启监控后安排 15 秒内执行第一轮，便于即时看到效果
            nextScanAt = com.zeqi.worker.service.ScanHistory.initialDue(now, 15, config.getMonitorIntervalMinutes(),
                    bossJobService.getLastRun());
            lastMessage = "监控已就绪，即将开始首轮扫描";
            return;
        }

        if (now.isBefore(nextScanAt)) {
            return;
        }

        if (jobTrackService != null && !jobTrackService.hasExecutableTrack("boss", null)) {
            lastMessage = "当前平台未勾选参与采集的求职岗位，跳过本轮定时监控";
            scheduleNext(config.getMonitorIntervalMinutes());
            return;
        }

        if (pendingQueueCountService != null) {
            Integer pendingCount = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(config.getPendingQueueLimit()) > 0
                    ? pendingQueueCountService.countPendingForPlatform("boss") : null;
            var wl = waterlineGuard.evaluate(pendingCount, config.getPendingQueueLimit(), config.getPendingQueueResumeLimit());
            if (wl.shouldPause()) {
                lastMessage = wl.message();
                scheduleNext(config.getMonitorIntervalMinutes());
                return;
            }
        }

        if (playwrightManager != null && playwrightManager.isUserActiveInControlledBrowser()) {
            lastMessage = "检测到你正在招聘浏览器中操作，已顺延本轮定时监控（2 分钟后重试）";
            nextScanAt = now.plusMinutes(2);
            log.debug("Boss 定时监控避让活跃浏览器操作，顺延至 {}", nextScanAt.format(DT_FMT));
            return;
        }

        boolean bossReady;
        try {
            bossReady = playwrightManager.ensureLoggedInOrWake("boss");
        } catch (Exception e) {
            log.warn("定时监控唤醒 Boss 抓岗浏览器校验登录态失败: {}", e.getMessage());
            lastMessage = "Boss抓岗浏览器唤醒失败，跳过本轮定时监控";
            scheduleNext(config.getMonitorIntervalMinutes());
            return;
        }
        if (!bossReady) {
            lastMessage = "Boss直聘未登录，跳过本轮定时监控";
            maybeSendOfflineAlert();
            scheduleNext(config.getMonitorIntervalMinutes());
            return;
        }

        runScan(null, "SCHEDULED", null, null, false);
    }

    /**
     * 手动触发一次增量监控扫描（会清除风控暂停标记）
     */
    public Map<String, Object> triggerScanNow(Consumer<JobProgressMessage> progressListener) {
        return triggerScanNow(progressListener, null);
    }

    public Map<String, Object> triggerScanNow(Consumer<JobProgressMessage> progressListener, Long requestedTrackId) {
        return triggerScanNow(progressListener, requestedTrackId, null);
    }

    public Map<String, Object> triggerScanNow(Consumer<JobProgressMessage> progressListener,
                                                            Long requestedTrackId, Boolean expectedAutoGreet) {
        return triggerScanNow(progressListener, requestedTrackId, expectedAutoGreet, false);
    }

    public Map<String, Object> triggerScanNow(Consumer<JobProgressMessage> progressListener,
                                                            Long requestedTrackId, Boolean expectedAutoGreet,
                                                            boolean forcePureCollect) {
        return triggerScanNowForTracks(progressListener,
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null,
                expectedAutoGreet, forcePureCollect);
    }

    public Map<String, Object> triggerScanNowForTracks(Consumer<JobProgressMessage> progressListener,
                                                                     List<Long> requestedTrackIds, Boolean expectedAutoGreet,
                                                                     boolean forcePureCollect) {
        if (!forcePureCollect && expectedAutoGreet != null && !bossJobService.autoGreetingModeMatches(expectedAutoGreet)) {
            return Map.of("success", false, "message", BossJobService.AUTO_GREETING_CHANGED);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        Long singleTrackId = (requestedTrackIds != null && requestedTrackIds.size() == 1) ? requestedTrackIds.get(0) : null;
        boolean hasMultiIds = requestedTrackIds != null && requestedTrackIds.size() > 1;
        if (jobTrackService != null && !(hasMultiIds
                ? jobTrackService.hasExecutableTracks("boss", requestedTrackIds)
                : jobTrackService.hasExecutableTrack("boss", singleTrackId))) {
            resp.put("success", false);
            resp.put("message", "请先在「采集方向设置」为 Boss直聘启用要采集的方向");
            return resp;
        }
        if (bossJobService.isRunning() || (monitorCoordinator != null && monitorCoordinator.isAccountBusy("boss"))) {
            resp.put("success", false);
            resp.put("message", "Boss任务正在运行中，请稍候或先停止当前任务");
            return resp;
        }
        BossConfig bossConfig = configService != null ? configService.getBossConfig() : null;
        refreshCachedExclusiveReason(bossConfig);
        if (monitorCoordinator != null && monitorCoordinator.isAnotherPlatformRunning("boss")
                && (!monitorCoordinator.canJoinReadOnlyScan("boss") || bossConfig == null
                || !Boss.supportsReadOnlyKeywords(bossConfig, Boss.ExecutionMode.MONITOR_SCAN, forcePureCollect))) {
            String exclusiveReason = Boss.describeExclusiveReadReason(bossConfig, Boss.ExecutionMode.MONITOR_SCAN, forcePureCollect);
            resp.put("success", false);
            resp.put("message", monitorCoordinator.describeBusyMessage("boss", exclusiveReason));
            return resp;
        }
        if (!scanClaimed.compareAndSet(false, true)) {
            return Map.of("success", false, "message", "Boss任务正在运行中，请稍候或先停止当前任务");
        }
        boolean dispatched = false;
        try {
            if (!playwrightManager.ensureLoggedInOrWake("boss")) {
                resp.put("success", false);
                resp.put("message", playwrightManager.isPlatformReady("boss")
                        ? "Boss 登录已失效，请点击「去登录 Boss」，扫码后重试"
                        : "请先点击「去登录 Boss」扫码登录");
                return resp;
            }
            pausedByRisk = false;
            pausedByPersistedCooldown = false;
            pauseReason = null;
            List<Long> ids = requestedTrackIds == null ? null : List.copyOf(requestedTrackIds);
            dispatched = true;
            dispatchClaimed(() -> runScan(progressListener, "MANUAL", ids, expectedAutoGreet, forcePureCollect));
        } finally {
            if (!dispatched) scanClaimed.set(false);
        }
        resp.put("success", true);
        resp.put("message", hasMultiIds
                ? "已启动 Boss 指定 " + requestedTrackIds.size() + " 个方向增量快扫"
                : singleTrackId != null ? "已启动 Boss 单岗位增量快扫" : "已启动 Boss 增量快扫");
        return resp;
    }

    /**
     * 配置更新后刷新排期（用户重新保存监控配置时清除风控挂起状态）
     */
    public void onConfigUpdated() {
        onConfigUpdated(true);
    }

    /**
     * 配置更新后刷新排期；套用偏好等仅修改搜索筛选条件的入口应传 resetRiskPause=false，
     * 避免意外解除风控暂停。
     */
    public void onConfigUpdated(boolean resetRiskPause) {
        try {
            BossConfig config = configService.getBossConfig();
            refreshCachedExclusiveReason(config);
            if (!Boolean.TRUE.equals(config.getMonitorEnabled())) {
                nextScanAt = null;
                if (resetRiskPause) {
                    pausedByRisk = false;
                    pausedByPersistedCooldown = false;
                    pauseReason = null;
                    lastMessage = "定时监控已关闭";
                } else if (!pausedByRisk) {
                    lastMessage = "定时监控已关闭";
                }
            } else {
                if (resetRiskPause) {
                    pausedByRisk = false;
                    pausedByPersistedCooldown = false;
                    pauseReason = null;
                }
                if (!pausedByRisk) {
                    nextScanAt = com.zeqi.worker.service.ScanHistory.afterEdit(LocalDateTime.now(), 15,
                            config.getMonitorIntervalMinutes(), config.getMonitorActiveHours(), bossJobService.getLastRun());
                    lastMessage = "已按最新巡检计划排期";
                }
            }
        } catch (Exception e) {
            log.debug("刷新监控排期异常: {}", e.getMessage());
        }
    }

    /**
     * 返回监控面板状态快照
     */
    public Map<String, Object> getStatusSnapshot() {
        return getStatusSnapshot(true);
    }

    public Map<String, Object> getStatusSnapshot(boolean detailed) {
        if (!detailed) return getCachedStatus();
        Map<String, Object> status = new LinkedHashMap<>();
        BossConfig config = null;
        try {
            config = configService.getBossConfig();
        } catch (Exception ignore) {}

        boolean monitorEnabled = config != null && Boolean.TRUE.equals(config.getMonitorEnabled());
        monitorEnabledSnapshot = monitorEnabled;
        boolean autoGreet = config != null && Boolean.TRUE.equals(config.getAutoGreet());
        int dailyLimit = config != null && config.getDailyGreetLimit() != null
                ? config.getDailyGreetLimit() : BossConfig.DEFAULT_DAILY_GREET_LIMIT;
        int monitorMaxScan = com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(
                config != null ? config.getMonitorMaxScan() : null);
        int fullMaxScan = com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(
                config != null ? config.getFullMaxScan() : null);
        int monitorDailyDetailLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config != null ? config.getMonitorDailyDetailLimit() : null, false);
        int monitorDetailClickLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                config != null ? config.getMonitorDetailClickLimit() : null, false, monitorDailyDetailLimit);
        int fullDetailClickLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                config != null ? config.getFullDetailClickLimit() : null, false, monitorDailyDetailLimit);
        boolean fullRefreshExisting = config != null && Boolean.TRUE.equals(config.getFullRefreshExisting());
        int monitorDetailCooldownHours = com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(
                config != null ? config.getMonitorDetailCooldownHours() : null);
        syncRiskPauseFromCooldown();
        boolean inRiskCooldown = bossJobService.isInRiskCooldown();
        int todayDetailFetchCount = bossService.countTodayDetailFetches();
        int todayDetailRemaining = Math.max(0, monitorDailyDetailLimit - todayDetailFetchCount);
        java.util.List<String> monitorRescanGrades = config != null && config.getMonitorRescanGrades() != null
                ? config.getMonitorRescanGrades() : java.util.List.of("S", "A");
        boolean monitorPreferLatestSort = config != null && Boolean.TRUE.equals(config.getMonitorPreferLatestSort());

        BossJobService.RunHistoryItem lastRun = bossJobService.getLastRun();
        boolean running = bossJobService.isRunning();
        String effectiveLastScanAt = lastScanAt != null ? lastScanAt.format(DT_FMT) : null;
        String effectiveLastMessage = lastMessage;
        int effectiveScanned = lastScannedCount;
        int effectiveNew = lastNewJobCount;
        int effectiveQualified = lastQualifiedNewJobCount;
        int effectiveDelivered = lastDeliveredCount;

        if (lastRun != null && (effectiveLastScanAt == null
                || (lastRun.finishedAt() != null && lastRun.finishedAt().compareTo(effectiveLastScanAt) >= 0))) {
            effectiveLastScanAt = lastRun.finishedAt();
            effectiveScanned = lastRun.scannedCount();
            effectiveNew = lastRun.newJobCount();
            effectiveQualified = lastRun.qualifiedNewJobCount();
            effectiveDelivered = lastRun.deliveredCount();
            if (!pausedByRisk && lastRun.summaryMessage() != null && !lastRun.summaryMessage().isBlank()) {
                effectiveLastMessage = lastRun.summaryMessage();
            }
        }

        status.put("monitorEnabled", monitorEnabled);
        status.put("autoGreet", autoGreet);
        status.put("isRunning", running);
        status.put("stopping", bossJobService.isStopping());
        status.put("currentTaskMode", bossJobService.getCurrentTaskMode());
        status.put("currentTriggerSource", bossJobService.getCurrentTriggerSource());
        status.put("activeTrackId", bossJobService.getCurrentActiveTrackId());
        status.put("activeTrackName", bossJobService.getCurrentActiveTrackName());
        status.put("activeTrackIndex", bossJobService.getCurrentActiveTrackIndex());
        status.put("totalActiveTracks", bossJobService.getCurrentTotalActiveTracks());
        status.put("plannedTrackNames", bossJobService.getCurrentPlannedTrackNames());
        status.put("currentStartedAt", bossJobService.getCurrentStartedAtFormatted());
        status.put("runningSeconds", running ? bossJobService.runningForMillis() / 1000L : 0L);
        status.put("currentProgressMessage", bossJobService.getCurrentProgressMessage());
        status.put("currentProgressCurrent", bossJobService.getCurrentProgressCurrent());
        status.put("currentProgressTotal", bossJobService.getCurrentProgressTotal());
        status.put("isLoggedIn", playwrightManager.isLoggedIn("boss"));
        status.put("bossLoginChecked", playwrightManager.isLoginChecked("boss"));
        status.put("bossSavedSession", playwrightManager.hasSavedSession("boss"));
        status.put("browserRunning", playwrightManager.isInitialized());
        status.put("pausedByRisk", pausedByRisk);
        status.put("pauseReason", pauseReason);
        Integer pending = null;
        if (pendingQueueCountService != null) {
            if (monitorEnabled && com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(
                    config.getPendingQueueLimit()) > 0) {
                pendingQueueCountService.countPendingForPlatform("boss");
            }
            pending = pendingQueueCountService.cachedPendingForPlatform("boss");
        }
        Map<String, Object> wlSnap = waterlineGuard.snapshotFields(
                pending,
                config != null ? config.getPendingQueueLimit() : null,
                config != null ? config.getPendingQueueResumeLimit() : null,
                monitorEnabled);
        status.putAll(wlSnap);
        if (!pausedByRisk && Boolean.TRUE.equals(wlSnap.get("pausedByWaterline"))
                && wlSnap.get("pendingQueueCount") instanceof Integer count) {
            effectiveLastMessage = com.zeqi.worker.utils.PendingQueueWaterlineGuard.buildPauseMessage(
                    count, (Integer) wlSnap.get("waterlineLimit"), (Integer) wlSnap.get("waterlineResumeAt"));
        }
        status.put("lastScanAt", effectiveLastScanAt);
        status.put("nextScanAt", (monitorEnabled && !pausedByRisk && nextScanAt != null) ? nextScanAt.format(DT_FMT) : null);
        status.put("lastScannedCount", effectiveScanned);
        status.put("lastNewJobCount", effectiveNew);
        status.put("lastQualifiedNewJobCount", effectiveQualified);
        status.put("lastDeliveredCount", effectiveDelivered);
        status.put("lastMessage", effectiveLastMessage);
        status.put("lastRun", lastRun);
        status.put("recentRuns", bossJobService.getRecentRuns());
        status.put("todayDeliveredCount", bossService.countTodayDeliveredJobs());
        status.put("todayDetailFetchCount", todayDetailFetchCount);
        status.put("todayDetailRemaining", todayDetailRemaining);
        status.put("inRiskCooldown", inRiskCooldown);
        status.put("dailyGreetLimit", dailyLimit);
        status.put("monitorMaxScan", monitorMaxScan);
        status.put("fullMaxScan", fullMaxScan);
        status.put("monitorDetailClickLimit", monitorDetailClickLimit);
        status.put("fullDetailClickLimit", fullDetailClickLimit);
        status.put("effectiveMonitorDetailClickLimit",
                com.zeqi.worker.utils.CollectionLimitPolicy.resolveEffectivePerRunDetailLimit(monitorDetailClickLimit, inRiskCooldown));
        status.put("effectiveFullDetailClickLimit",
                com.zeqi.worker.utils.CollectionLimitPolicy.resolveEffectivePerRunDetailLimit(fullDetailClickLimit, inRiskCooldown));
        status.put("fullRefreshExisting", fullRefreshExisting);
        status.put("monitorDailyDetailLimit", monitorDailyDetailLimit);
        status.put("monitorDetailCooldownHours", monitorDetailCooldownHours);
        status.put("monitorRescanGrades", monitorRescanGrades);
        status.put("monitorPreferLatestSort", monitorPreferLatestSort);
        status.put("activeHours", config != null ? config.getMonitorActiveHours() : BossConfig.DEFAULT_MONITOR_ACTIVE_HOURS);
        status.put("intervalMinutes", config != null ? config.getMonitorIntervalMinutes() : BossConfig.DEFAULT_MONITOR_INTERVAL_MINUTES);
        return status;
    }

    public boolean stopScan(String runId) { return bossJobService.stopScan(runId); }

    private volatile String cachedExclusiveReadReason;
    private volatile long exclusiveReasonUpdatedAtNs;

    private void refreshCachedExclusiveReason(BossConfig config) {
        cachedExclusiveReadReason = Boss.describeExclusiveReadReason(config, Boss.ExecutionMode.MONITOR_SCAN, false);
        exclusiveReasonUpdatedAtNs = System.nanoTime();
    }

    private String resolveCachedExclusiveReason() {
        long now = System.nanoTime();
        if (exclusiveReasonUpdatedAtNs == 0L || now - exclusiveReasonUpdatedAtNs > java.util.concurrent.TimeUnit.SECONDS.toNanos(15)) {
            if (configService != null) {
                try {
                    refreshCachedExclusiveReason(configService.getBossConfig());
                } catch (Exception ignored) {}
            }
        }
        return cachedExclusiveReadReason;
    }

    public Map<String, Object> queueStatus() {
        var status = getCachedStatus();
        String id = bossJobService.currentScanId();
        status.put("runId", id);
        status.put("isRunning", id != null);
        status.put("stopping", id != null && bossJobService.isStopping());
        status.put("currentTriggerSource", bossJobService.getCurrentTriggerSource());
        status.put("currentTaskMode", bossJobService.getCurrentTaskMode());
        MonitorProgress.putTrack(status, bossJobService.getCurrentActiveTrackId(),
                bossJobService.getCurrentActiveTrackName(), bossJobService.getCurrentActiveTrackIndex(),
                bossJobService.getCurrentTotalActiveTracks());
        status.put("recentRuns", bossJobService.getRecentRuns());
        LocalDateTime next = nextScanAt;
        status.put("nextScanAt", pausedByRisk || next == null ? null : next.format(DT_FMT));
        String exclusiveReason = resolveCachedExclusiveReason();
        if (exclusiveReason != null && !exclusiveReason.isBlank()) {
            status.put("exclusiveReadReason", exclusiveReason);
        }
        return status;
    }

    private Map<String, Object> getCachedStatus() {
        syncRiskPauseFromCooldown();
        Map<String, Object> status = new LinkedHashMap<>();
        BossJobService.RunHistoryItem lastRun = bossJobService.getLastRun();
        String effectiveLastScanAt = lastScanAt != null ? lastScanAt.format(DT_FMT) : null;
        String effectiveLastMessage = lastMessage;
        if (lastRun != null && lastRun.finishedAt() != null
                && (effectiveLastScanAt == null || lastRun.finishedAt().compareTo(effectiveLastScanAt) >= 0)) {
            effectiveLastScanAt = lastRun.finishedAt();
            if (!pausedByRisk && lastRun.summaryMessage() != null && !lastRun.summaryMessage().isBlank()) {
                effectiveLastMessage = lastRun.summaryMessage();
            }
        }
        status.put("isRunning", bossJobService.isRunning());
        status.put("lastScanAt", effectiveLastScanAt);
        status.put("pausedByRisk", pausedByRisk);
        status.put("lastMessage", effectiveLastMessage);
        status.put("currentProgressMessage", bossJobService.getCurrentProgressMessage());
        status.put("currentProgressCurrent", bossJobService.getCurrentProgressCurrent());
        status.put("currentProgressTotal", bossJobService.getCurrentProgressTotal());
        Integer pending = pendingQueueCountService == null ? null : pendingQueueCountService.cachedPendingForPlatform("boss");
        status.putAll(waterlineGuard.cachedSnapshotFields(pending, monitorEnabledSnapshot));
        return status;
    }

    private void runScan(Consumer<JobProgressMessage> progressListener, String triggerSource,
                         List<Long> requestedTrackIds, Boolean expectedAutoGreet, boolean forcePureCollect) {
        BossConfig config = configService.getBossConfig();
        // 唤醒浏览器可能耗时，用户在此期间关闭了计划时不再启动本轮。
        if ("SCHEDULED".equals(triggerSource) && !Boolean.TRUE.equals(config.getMonitorEnabled())) {
            nextScanAt = null;
            lastMessage = "定时监控已关闭";
            return;
        }
        lastMessage = "正在执行增量快扫...";
        java.util.concurrent.atomic.AtomicReference<String> deferredSkipMsg = new java.util.concurrent.atomic.AtomicReference<>();
        Consumer<JobProgressMessage> callback = pm -> {
            if (pm != null && pm.getMessage() != null && pm.getMessage().contains("顺延")) {
                deferredSkipMsg.set(pm.getMessage());
            }
            if (progressListener != null) {
                progressListener.accept(pm);
            } else if (defaultProgressBroadcaster != null) {
                defaultProgressBroadcaster.accept(pm);
            }
            log.info("[boss-monitor] {}", pm.getMessage());
        };
        Long singleTrackId = (requestedTrackIds != null && requestedTrackIds.size() == 1) ? requestedTrackIds.get(0) : null;
        boolean hasMultiIds = requestedTrackIds != null && requestedTrackIds.size() > 1;
        Boss.RunSummary summary = hasMultiIds
                ? bossJobService.executeMonitorScanForTracks(callback, triggerSource, requestedTrackIds, expectedAutoGreet, forcePureCollect)
                : forcePureCollect
                ? bossJobService.executeMonitorScan(callback, triggerSource, singleTrackId, expectedAutoGreet, true)
                : expectedAutoGreet != null
                ? bossJobService.executeMonitorScan(callback, triggerSource, singleTrackId, expectedAutoGreet)
                : singleTrackId != null ? bossJobService.executeMonitorScan(callback, triggerSource, singleTrackId)
                : bossJobService.executeMonitorScan(callback, triggerSource);
        lastScanAt = LocalDateTime.now();
        if (summary != null) {
            lastScannedCount = summary.scannedCount();
            lastNewJobCount = summary.newJobCount();
            lastQualifiedNewJobCount = summary.qualifiedNewJobCount();
            lastDeliveredCount = summary.deliveredCount();
            if (summary.hitSecurityVerify()) {
                boolean isAccountRestricted = summary.riskPauseUntil() != null
                        || (summary.riskPauseReason() != null && summary.riskPauseReason().contains("403"));
                pausedByRisk = true;
                // 命中带冷却期的 403 账户受限时交由持久化冷却到期自动解除；普通滑块验证仍需人工确认后恢复。
                pausedByPersistedCooldown = isAccountRestricted && bossJobService.isInRiskCooldown();
                pauseReason = (summary.riskPauseReason() != null && !summary.riskPauseReason().isBlank())
                        ? summary.riskPauseReason()
                        : "触发 Boss 安全验证，已自动暂停监控，请完成滑块验证后点击「立即扫描」或重新保存配置恢复";
                lastMessage = pauseReason;
                nextScanAt = null;
                return;
            }
            if ("MANUAL".equalsIgnoreCase(triggerSource) && !summary.stoppedByUser() && !summary.hitLoginExpired()
                    && summary.scannedCount() > 0 && bossJobService.getActiveRiskCooldownState()
                    .map(st -> st.pauseReason() != null && st.pauseReason().contains("403")).orElse(false)) {
                // 用户在 403 账户受限后手动发起扫描且确认真实扫出岗位，说明官方已提前解封，自动清理 403 暂停态
                bossJobService.clearRiskCooldown();
                pausedByRisk = false;
                pausedByPersistedCooldown = false;
                pauseReason = null;
            }
            if (summary.hitLoginExpired()) {
                lastMessage = "Boss直聘登录态已失效，请重新扫码登录";
                if ("SCHEDULED".equalsIgnoreCase(triggerSource)) {
                    maybeSendOfflineAlert();
                }
                if (Boolean.TRUE.equals(config.getMonitorEnabled())) {
                    scheduleNext(config.getMonitorIntervalMinutes());
                } else {
                    nextScanAt = null;
                }
                return;
            }
            lastMessage = String.format("扫描 %d 条，新发现 %d 条（符合 %d 条），打招呼 %d 条",
                    summary.scannedCount(), summary.newJobCount(),
                    summary.qualifiedNewJobCount(), summary.deliveredCount());
            // 自动研判接收本轮新入库或首次命中该求职方向的岗位。
            if (aiAdvisorService != null && !summary.newJobIds().isEmpty()) {
                try {
                    Map<Long, java.util.List<Long>> byTrack = summary.newJobIdsByTrack();
                    if (byTrack != null && !byTrack.isEmpty()) {
                        for (var entry : byTrack.entrySet()) {
                            if (entry.getValue() != null && !entry.getValue().isEmpty()) {
                                aiAdvisorService.enqueueNewJobsFromScan("boss", entry.getValue(), entry.getKey());
                            }
                        }
                    } else {
                        aiAdvisorService.enqueueNewJobsFromScan(summary.newJobIds());
                    }
                } catch (Exception ex) {
                    log.warn("扫描结束后触发 AI 参谋自动入池异常（不影响主监控流程）: {}", ex.getMessage());
                }
            }
            if (commAutoSyncScheduler != null && !summary.stoppedByUser()) {
                commAutoSyncScheduler.notifyScanCompleted("boss");
            }
        } else {
            String deferred = deferredSkipMsg.get();
            lastMessage = deferred != null ? deferred : "本轮扫描未返回结果（可能未登录或被跳过）";
        }

        if (Boolean.TRUE.equals(config.getMonitorEnabled())) {
            scheduleNext(config.getMonitorIntervalMinutes());
        } else {
            nextScanAt = null;
        }
    }

    private void scheduleNext(Integer intervalMinutes) {
        int base = (intervalMinutes != null && intervalMinutes >= 10)
                ? intervalMinutes : BossConfig.DEFAULT_MONITOR_INTERVAL_MINUTES;
        long delaySeconds = computeNextDelaySeconds(base, ThreadLocalRandom.current().nextDouble());
        nextScanAt = LocalDateTime.now().plusSeconds(delaySeconds);
    }

    private void maybeSendOfflineAlert() {
        if (notificationRhythmService != null) {
            notificationRhythmService.onPlatformAlertAsync(
                    com.zeqi.application.scoring.dto.ScoringModels.PLATFORM_BOSS,
                    com.zeqi.application.notification.dto.NotificationModels.EVENT_LOGIN_EXPIRED,
                    "定时监控无法继续扫描，请打开本机择栖重新扫码登录 Boss直聘。");
            return;
        }
        long nowMs = System.currentTimeMillis();
        if (nowMs - lastOfflineAlertMs < OFFLINE_ALERT_COOLDOWN_MS) {
            return;
        }
        lastOfflineAlertMs = nowMs;
        Bot.sendMarkdownMessage("## ⚠️ BOSS直聘登录状态已失效\n"
                + "> 时间：" + LocalDateTime.now().format(DT_FMT) + "\n"
                + "> 定时监控无法继续扫描，请打开本机 Chrome 窗口重新扫码登录。");
    }

    public static boolean isWithinActiveHours(String activeHours, LocalTime now) {
        return PlatformMonitorCoordinator.isWithinActiveHours(activeHours, now);
    }

    /**
     * 计算带 ±15% 随机抖动的下次调度秒数，避免机械固定周期成为风控特征。
     */
    public static long computeNextDelaySeconds(int intervalMinutes, double randomZeroToOne) {
        int safeMinutes = Math.max(10, intervalMinutes);
        double clamped = Math.max(0.0, Math.min(1.0, randomZeroToOne));
        double factor = 0.85 + clamped * 0.30; // [0.85, 1.15]
        return Math.max(60L, Math.round(safeMinutes * 60.0 * factor));
    }
}
