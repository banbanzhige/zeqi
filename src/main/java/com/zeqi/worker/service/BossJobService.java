package com.zeqi.worker.service;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.boss.Boss;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.manager.ReadOnlyBrowserSteps;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.utils.Bot;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import com.microsoft.playwright.Page;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

/**
 * Boss直聘任务服务
 * 管理Boss平台的投递任务、增量监控扫描与单条一键打招呼
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class BossJobService implements JobPlatformService {
    static Map<Long, Integer> allocateTrackDetailBudgets(List<JobTrackEntity> tracks, int totalLimit) {
        int minimum = CollectionLimitPolicy.MIN_DETAIL_CLICK_BOSS;
        if (totalLimit < minimum) return JobTrackService.allocateFairBudgets(tracks, totalLimit);

        Map<Long, Integer> allocation = JobTrackService.allocateFairBudgets(tracks, totalLimit / minimum);
        allocation.replaceAll((id, units) -> units * minimum);
        int remainder = totalLimit % minimum;
        if (remainder > 0) {
            for (var entry : allocation.entrySet()) {
                if (entry.getValue() > 0) {
                    entry.setValue(entry.getValue() + remainder);
                    break;
                }
            }
        }
        return allocation;
    }

    private void markTrackRunCompleted(JobTrackService trackService, JobTrackEntity track) {
        try {
            trackService.markTrackRunCompleted(track.getId());
        } catch (Exception e) {
            log.debug("记录 Boss 轨道 {} 的运行时间失败：{}", track.getId(), e.getMessage());
        }
    }

    private static final String PLATFORM = "boss";
    private static final DateTimeFormatter TIME_FMT = DateTimeFormatter.ofPattern("HH:mm:ss");
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final int MAX_RECENT_RUNS = 20;

    public record RunHistoryItem(
            String mode,
            String triggerSource,
            String status,
            String startedAt,
            String finishedAt,
            long durationSeconds,
            int scannedCount,
            int newJobCount,
            int qualifiedNewJobCount,
            int deliveredCount,
            String summaryMessage
    ) {}

    private final PlaywrightManager playwrightManager;
    private final ConfigService configService;
    private final BossService bossService;
    private final PlatformRiskCooldown platformRiskCooldown;
    private final ObjectProvider<Boss> bossProvider;
    private final ObjectProvider<PreferenceProfileService> preferenceProfileServiceProvider;
    private final ObjectProvider<PreScreenScoringService> preScreenScoringServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private com.zeqi.application.scoring.service.PendingQueueCountService pendingQueueCountService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.JobChangeLogService> jobChangeLogServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.mapper.JobEvaluationMapper> jobEvaluationMapperProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.StarredJobService> starredJobServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.ApplicationTrackerService> applicationTrackerServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.PlatformCommSyncService> platformCommSyncServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.JobTrackService> jobTrackServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.notification.service.NotificationRhythmService> notificationRhythmServiceProvider;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ObjectProvider<com.zeqi.application.scoring.service.PlatformExpectationService> expectationServiceProvider;


    private final PlatformTaskState taskState = new PlatformTaskState();
    // 本次任务的开始时间（毫秒），用于判断任务是不是卡死了
    private volatile long runningSince = 0L;
    private volatile LocalDateTime currentStartedAt = null;
    // 当前运行模式描述
    private volatile String currentTaskMode = "IDLE";
    private volatile String currentTriggerSource = "MANUAL";
    private volatile Long currentActiveTrackId = null;
    private volatile String currentActiveTrackName = null;
    private volatile Integer currentActiveTrackIndex = null;
    private volatile Integer currentTotalActiveTracks = null;
    private volatile List<String> currentPlannedTrackNames = java.util.Collections.emptyList();
    private volatile Consumer<JobProgressMessage> activeProgressCallback = null;
    private volatile String currentProgressMessage = null;
    private volatile Integer currentProgressCurrent = null;
    private volatile Integer currentProgressTotal = null;
    private final Deque<RunHistoryItem> recentRuns = new ArrayDeque<>();
    private com.zeqi.worker.service.ScanHistory scanHistory;

    @org.springframework.beans.factory.annotation.Autowired
    void restoreScanHistory(com.zeqi.worker.service.ScanHistory history) {
        scanHistory = history;
        recentRuns.addAll(history.recent("boss"));
    }

    @Override
    public void executeDelivery(Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(null, progressCallback);
    }

    public void executeDelivery(Long requestedTrackId, Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(requestedTrackId, null, progressCallback);
    }

    public void executeDelivery(Long requestedTrackId, Boolean expectedAutoGreet, Consumer<JobProgressMessage> progressCallback) {
        executeDelivery(requestedTrackId, expectedAutoGreet, false, progressCallback);
    }

    public void executeDelivery(Long requestedTrackId, Boolean expectedAutoGreet, boolean forcePureCollect,
                                Consumer<JobProgressMessage> progressCallback) {
        executeWithMode(Boss.ExecutionMode.FULL_DELIVERY, "MANUAL",
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null,
                expectedAutoGreet, forcePureCollect, progressCallback);
    }

    /**
     * 执行一次增量监控扫描（定时任务或手动“立即扫描”调用）
     */
    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback) {
        return executeMonitorScan(progressCallback, "MANUAL", null);
    }

    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource) {
        return executeMonitorScan(progressCallback, triggerSource, null);
    }

    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource, Long requestedTrackId) {
        return executeMonitorScan(progressCallback, triggerSource, requestedTrackId, null);
    }

    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource,
                                             Long requestedTrackId, Boolean expectedAutoGreet) {
        return executeMonitorScan(progressCallback, triggerSource, requestedTrackId, expectedAutoGreet, false);
    }

    public Boss.RunSummary executeMonitorScan(Consumer<JobProgressMessage> progressCallback, String triggerSource,
                                             Long requestedTrackId, Boolean expectedAutoGreet, boolean forcePureCollect) {
        return executeMonitorScanForTracks(progressCallback, triggerSource,
                requestedTrackId != null && requestedTrackId > 0 ? List.of(requestedTrackId) : null,
                expectedAutoGreet, forcePureCollect);
    }

    public Boss.RunSummary executeMonitorScanForTracks(Consumer<JobProgressMessage> progressCallback, String triggerSource,
                                                      List<Long> requestedTrackIds, Boolean expectedAutoGreet, boolean forcePureCollect) {
        return executeWithMode(Boss.ExecutionMode.MONITOR_SCAN, triggerSource != null ? triggerSource : "MANUAL",
                requestedTrackIds, expectedAutoGreet, forcePureCollect, progressCallback);
    }

    public static final String AUTO_GREETING_CHANGED = "自动打招呼开关已变更，请确认当前模式后重试";

    public boolean autoGreetingModeMatches(Boolean expectedAutoGreet) {
        return expectedAutoGreet == null || autoGreetingModeMatches(expectedAutoGreet, configService.getBossConfig());
    }

    private static boolean autoGreetingModeMatches(Boolean expectedAutoGreet, BossConfig config) {
        return expectedAutoGreet == null || expectedAutoGreet.equals(Boolean.TRUE.equals(config.getAutoGreet()));
    }

    private Boss.RunSummary executeWithMode(
            Boss.ExecutionMode mode,
            String triggerSource,
            List<Long> requestedTrackIds,
            Boolean expectedAutoGreet,
            boolean forcePureCollect,
            Consumer<JobProgressMessage> progressCallback
    ) {
        Consumer<JobProgressMessage> rawCb = progressCallback != null ? progressCallback : pm -> {};
        Consumer<JobProgressMessage> cb = pm -> {
            if (pm != null) {
                currentProgressMessage = pm.getMessage();
                if (pm.getCurrent() != null && pm.getTotal() != null) {
                    currentProgressCurrent = pm.getCurrent();
                    currentProgressTotal = pm.getTotal();
                }
            }
            rawCb.accept(pm);
        };
        if (!taskState.tryStartScan()) {
            rawCb.accept(JobProgressMessage.warning(PLATFORM, "任务已在运行中"));
            return null;
        }
        long scanSession = playwrightManager.sessionGeneration(PLATFORM);
        boolean sharedRead = false;
        boolean outbound = !forcePureCollect;
        String exclusiveReason = null;
        if (monitorCoordinator != null && configService != null) {
            try {
                var config = configService.getBossConfig();
                outbound = !forcePureCollect && Boolean.TRUE.equals(config.getAutoGreet());
                sharedRead = Boss.supportsReadOnlyKeywords(config, mode, forcePureCollect)
                        && (jobTrackServiceProvider != null
                        || Boolean.TRUE.equals(config.getEnableExpectFeed())
                        || (config.getKeywords() != null && !config.getKeywords().isEmpty()));
                if (!sharedRead) {
                    exclusiveReason = Boss.describeExclusiveReadReason(config, mode, forcePureCollect);
                }
            }
            catch (RuntimeException ignored) { /* 读取失败时保持独占，在任务内给出原因。 */ }
        }
        var run = monitorCoordinator == null ? null : monitorCoordinator.awaitScan(PLATFORM,
                sharedRead ? PlatformMonitorCoordinator.Operation.READ_ONLY_STEP
                        : outbound ? PlatformMonitorCoordinator.Operation.SCAN : PlatformMonitorCoordinator.Operation.EXCLUSIVE_READ,
                () -> shouldStop() || scanSession != playwrightManager.sessionGeneration(PLATFORM), Duration.ofSeconds(20));
        if (monitorCoordinator != null && run == null) {
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
            taskState.finish();
            rawCb.accept(JobProgressMessage.warning(PLATFORM,
                    monitorCoordinator.describeBusyMessage(PLATFORM, exclusiveReason)));
            return null;
        }

        LocalDateTime startedAt = null;
        boolean enteredRunning = false;
        Page ephemeralScheduledPage = null;
        boolean keepScheduledPageOpen = false;
        boolean browserFinished = false;
        try {
            currentTaskMode = mode.name();
            currentTriggerSource = triggerSource;
            runningSince = System.currentTimeMillis();
            currentStartedAt = LocalDateTime.now();
            activeProgressCallback = cb;
            cb.accept(JobProgressMessage.info(PLATFORM, "检查浏览器状态..."));
            playwrightManager.ensurePlatformReady(PLATFORM);

            if (scanSession != playwrightManager.sessionGeneration(PLATFORM)) return null;
            boolean isScheduled = "SCHEDULED".equalsIgnoreCase(triggerSource);
            if (isScheduled && !playwrightManager.isLoggedIn(PLATFORM)) {
                cb.accept(JobProgressMessage.error(PLATFORM, "请先登录Boss直聘"));
                return null;
            }
            Page page = playwrightManager.preservePlatformPageIfUserBrowsing(PLATFORM);
            ephemeralScheduledPage = page;
            if (page == null) {
                cb.accept(isScheduled
                        ? JobProgressMessage.warning(PLATFORM, "未能创建不抢焦点的后台标签页，为避免打断当前浏览，本轮定时扫描已顺延")
                        : JobProgressMessage.error(PLATFORM, "Boss页面未初始化"));
                return null;
            }

            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                cb.accept(JobProgressMessage.error(PLATFORM, "请先登录Boss直聘"));
                return null;
            }

            if (shouldStop()) return null;
            enteredRunning = true;
            startedAt = currentStartedAt;
            currentActiveTrackId = null;
            currentActiveTrackName = null;
            currentActiveTrackIndex = null;
            currentTotalActiveTracks = null;
            currentPlannedTrackNames = java.util.Collections.emptyList();
            currentProgressCurrent = null;
            currentProgressTotal = null;

            playwrightManager.pauseBossMonitoring();

            BossConfig baseConfig = configService.getBossConfig();
            if (forcePureCollect) {
                var snapshot = new BossConfig();
                org.springframework.beans.BeanUtils.copyProperties(baseConfig, snapshot);
                baseConfig = snapshot;
                baseConfig.setAutoGreet(false);
            } else if ((!outbound && Boolean.TRUE.equals(baseConfig.getAutoGreet())) || !autoGreetingModeMatches(expectedAutoGreet, baseConfig)) {
                throw new IllegalStateException(AUTO_GREETING_CHANGED);
            }
            cb.accept(JobProgressMessage.info(PLATFORM, "配置加载成功"));

            var trackSvc = jobTrackServiceProvider != null ? jobTrackServiceProvider.getIfAvailable() : null;
            List<com.zeqi.application.scoring.entity.JobTrackEntity> executionTracks = trackSvc != null
                    ? trackSvc.resolveExecutionTracksForIds(PLATFORM, requestedTrackIds)
                    : java.util.Collections.emptyList();
            if (trackSvc != null && executionTracks.isEmpty()) {
                cb.accept(JobProgressMessage.warning(PLATFORM, "Boss直聘当前未选择参与采集的求职岗位，请先在「平台配置」中勾选至少 1 个求职岗位"));
                return null;
            }
            boolean isMonitorMode = mode == Boss.ExecutionMode.MONITOR_SCAN;
            int configuredDailyDetail = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                    baseConfig.getMonitorDailyDetailLimit(), false);
            int configuredMaxScan = isMonitorMode
                    ? com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(baseConfig.getMonitorMaxScan())
                    : com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(baseConfig.getFullMaxScan());
            Map<Long, Integer> scanBudgets = com.zeqi.application.scoring.service.JobTrackService.allocateFairBudgets(executionTracks, configuredMaxScan);
            if (!executionTracks.isEmpty()) {
                executionTracks = executionTracks.stream().filter(t -> scanBudgets.get(t.getId()) > 0).toList();
                if (executionTracks.isEmpty()) {
                    cb.accept(JobProgressMessage.warning(PLATFORM, "本轮扫描额度为 0，已跳过"));
                    return null;
                }
            }
            boolean multiTrackMode = executionTracks.size() > 1;
            if (!executionTracks.isEmpty()) {
                currentTotalActiveTracks = executionTracks.size();
                currentPlannedTrackNames = executionTracks.stream()
                        .map(com.zeqi.application.scoring.entity.JobTrackEntity::getName)
                        .toList();
                currentActiveTrackId = executionTracks.get(0).getId();
                currentActiveTrackName = executionTracks.get(0).getName();
                currentActiveTrackIndex = 1;
            }

            String trackHeading = multiTrackMode
                    ? "（共 " + executionTracks.size() + " 个启用求职岗位串行轮转）"
                    : (executionTracks.size() == 1 ? "（岗位：" + executionTracks.get(0).getName() + "）" : "");
            String startMsg = isMonitorMode
                    ? (Boolean.TRUE.equals(baseConfig.getAutoGreet()) ? "开始增量快扫（自动打招呼已开启）" : "开始增量快扫（纯采集推送，不自动打招呼）") + trackHeading + "..."
                    : (Boolean.TRUE.equals(baseConfig.getAutoGreet()) ? "开始深度采集并投递" : "开始深度建库采集（纯采集模式，默认跳过完整老岗）") + trackHeading + "...";
            cb.accept(JobProgressMessage.info(PLATFORM, startMsg));

            int todayDelivered = bossService.countTodayDeliveredJobs();
            boolean inRiskCooldown = isInRiskCooldown();
            int configuredPerRunDetail = isMonitorMode
                    ? com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                            baseConfig.getMonitorDetailClickLimit(), false, configuredDailyDetail)
                    : com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                            baseConfig.getFullDetailClickLimit(), false, configuredDailyDetail);
            int effectivePerRunDetail = resolveEffectivePerRunDetailLimit(configuredPerRunDetail, inRiskCooldown);
            int configuredCooldownHours = com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(
                    baseConfig.getMonitorDetailCooldownHours());
            List<String> rescanGrades = baseConfig.getMonitorRescanGrades() != null
                    ? baseConfig.getMonitorRescanGrades() : List.of("S", "A");

            Boss.RunSummary summary;
            var securityVerifyHitsInRun = new AtomicInteger();
            Map<Long, List<Long>> trackNewJobs = new java.util.LinkedHashMap<>();
            Map<Long, Boss.ImageResumeOutcome> deliveredImageOutcomes = new java.util.LinkedHashMap<>();
            List<com.zeqi.application.scoring.entity.JobTrackEntity> executedTracks = new ArrayList<>();

            var expectSvc = expectationServiceProvider != null ? expectationServiceProvider.getIfAvailable() : null;
            if (executionTracks.isEmpty()) {
                Boss.ProgressCallback bossCallback = (message, current, total) -> {
                    if (current != null && total != null) {
                        cb.accept(JobProgressMessage.progress(PLATFORM, message, current, total));
                    } else {
                        cb.accept(JobProgressMessage.info(PLATFORM, message));
                    }
                };
                Boss boss = bossProvider.getObject();
                boss.setPage(page);
                boss.setConfig(baseConfig);
                boss.setExecutionMode(mode);
                boss.setInitialTodayDeliveredCount(todayDelivered);
                boss.setPerRunDetailClickLimit(effectivePerRunDetail);
                boss.setDailyDetailClickLimit(configuredDailyDetail);
                boss.setDetailCooldownHours(configuredCooldownHours);
                boss.setJobChangeLogService(jobChangeLogServiceProvider != null ? jobChangeLogServiceProvider.getIfAvailable() : null);
                boss.setHighGradeJobKeys(loadRescanBossJobKeys(rescanGrades, null));
                if (expectSvc != null && Boolean.TRUE.equals(baseConfig.getEnableExpectFeed())) {
                    boss.setActiveExpectations(expectSvc.listActiveBindingsForExecution(PLATFORM, null));
                }
                var prefSvc = preferenceProfileServiceProvider != null ? preferenceProfileServiceProvider.getIfAvailable() : null;
                if (prefSvc != null) {
                    boss.setActiveTrackProfile(prefSvc.getOrCreateActiveProfile());
                }
                boss.setProgressCallback(bossCallback);
                boss.setShouldStopCallback(() -> shouldStop()
                        || (run != null && run.outbound() && !run.maySubmit()));
                boss.prepare();
                summary = executeScanWorker(boss, baseConfig, mode, run, securityVerifyHitsInRun, scanSession);
                deliveredImageOutcomes.putAll(boss.getDeliveredImageOutcomes());
            } else {
                Map<Long, Integer> detailBudgets = allocateTrackDetailBudgets(executionTracks, effectivePerRunDetail);
                List<JobTrackEntity> tracksWithDetailBudget = new ArrayList<>();
                int totalScanned = 0, totalNew = 0, totalQualified = 0, totalDelivered = 0;
                int totalListRefreshed = 0, totalDetailClicked = 0, totalChanges = 0;
                boolean anyRisk = false, anyLoginExpired = false, anyDailyLimit = false, anyResult = false;
                Instant mergedRiskPauseUntil = null;
                String mergedRiskPauseReason = null;
                Boss.DetailBudgetCap detailBudgetCap = Boss.DetailBudgetCap.NONE;
                List<Boss.NewJobDigest> allQualifiedDigests = new ArrayList<>();
                List<Long> allNewIds = new ArrayList<>();
                int runningDelivered = todayDelivered;

                for (int idx = 0; idx < executionTracks.size(); idx++) {
                    if (shouldStop()) break;
                    var track = executionTracks.get(idx);
                    ScoringModels.PreferenceProfileDto trackProfile = trackSvc.getProfileForTrack(track.getId());
                    BossConfig runtimeConfig = trackSvc.buildRuntimeBossConfig(baseConfig, track, trackProfile);
                    int trackDetailLimit = detailBudgets.get(track.getId());
                    int trackScanLimit = scanBudgets.get(track.getId());
                    if (isMonitorMode) {
                        runtimeConfig.setMonitorMaxScan(trackScanLimit);
                        runtimeConfig.setMonitorDetailClickLimit(trackDetailLimit);
                    } else {
                        runtimeConfig.setFullMaxScan(trackScanLimit);
                        runtimeConfig.setFullDetailClickLimit(trackDetailLimit);
                    }
                    currentActiveTrackId = track.getId();
                    currentActiveTrackName = track.getName();
                    currentActiveTrackIndex = idx + 1;
                    if (run != null) run.setTrack(track.getId(), track.getName());
                    String prefix = multiTrackMode ? "[" + track.getName() + "] " : "";
                    if (multiTrackMode) {
                        cb.accept(JobProgressMessage.info(PLATFORM, String.format("轮转至第 %d/%d 个求职岗位「%s」（详情配额 %d，扫描配额 %d）...",
                                idx + 1, executionTracks.size(), track.getName(), trackDetailLimit, trackScanLimit)));
                    }

                    Boss.ProgressCallback bossCallback = (message, current, total) -> {
                        String msg = prefix + (message != null ? message : "");
                        if (current != null && total != null) {
                            cb.accept(JobProgressMessage.progress(PLATFORM, msg, current, total));
                        } else {
                            cb.accept(JobProgressMessage.info(PLATFORM, msg));
                        }
                    };

                    Boss boss = bossProvider.getObject();
                    boss.setPage(page);
                    boss.setConfig(runtimeConfig);
                    boss.setExecutionMode(mode);
                    boss.setActiveTrackId(track.getId());
                    boss.setActiveTrackName(track.getName());
                    boss.setActiveTrackProfile(trackProfile);
                    boss.setInitialTodayDeliveredCount(runningDelivered);
                    boss.setPerRunDetailClickLimit(trackDetailLimit);
                    boss.setDailyDetailClickLimit(configuredDailyDetail);
                    boss.setDetailCooldownHours(configuredCooldownHours);
                    boss.setJobChangeLogService(jobChangeLogServiceProvider != null ? jobChangeLogServiceProvider.getIfAvailable() : null);
                    boss.setHighGradeJobKeys(loadRescanBossJobKeys(rescanGrades, track.getId()));
                    if (expectSvc != null && Boolean.TRUE.equals(runtimeConfig.getEnableExpectFeed())) {
                        boss.setActiveExpectations(expectSvc.listActiveBindingsForExecution(PLATFORM, track.getId()));
                    }
                    boss.setProgressCallback(bossCallback);
                    boss.setShouldStopCallback(() -> shouldStop()
                        || (run != null && run.outbound() && !run.maySubmit()));
                    boss.prepare();

                    Boss.RunSummary sub = executeScanWorker(boss, runtimeConfig, mode,
                            run, securityVerifyHitsInRun, scanSession);
                    deliveredImageOutcomes.putAll(boss.getDeliveredImageOutcomes());
                    executedTracks.add(track);
                    // 无详情配额的轨道仍执行快扫，下轮优先获得完整的首卡点击预算。
                    if (trackDetailLimit == 0) {
                        markTrackRunCompleted(trackSvc, track);
                    } else {
                        tracksWithDetailBudget.add(track);
                    }

                    if (sub != null) {
                        anyResult = true;
                        totalScanned += sub.scannedCount();
                        totalNew += sub.newJobCount();
                        totalQualified += sub.qualifiedNewJobCount();
                        totalDelivered += sub.deliveredCount();
                        runningDelivered += sub.deliveredCount();
                        totalListRefreshed += sub.listRefreshedCount();
                        totalDetailClicked += sub.detailClickedCount();
                        totalChanges += sub.changeDetectedCount();
                        anyRisk |= sub.hitSecurityVerify();
                        anyLoginExpired |= sub.hitLoginExpired();
                        anyDailyLimit |= sub.hitDailyLimit();
                        if (sub.riskPauseUntil() != null
                                && (mergedRiskPauseUntil == null || sub.riskPauseUntil().isAfter(mergedRiskPauseUntil))) {
                            mergedRiskPauseUntil = sub.riskPauseUntil();
                        }
                        if (mergedRiskPauseReason == null && sub.riskPauseReason() != null && !sub.riskPauseReason().isBlank()) {
                            mergedRiskPauseReason = sub.riskPauseReason();
                        }
                        detailBudgetCap = detailBudgetCap.merge(sub.detailBudgetCap());
                        if (sub.qualifiedNewJobs() != null) allQualifiedDigests.addAll(sub.qualifiedNewJobs());
                        if (sub.newJobIds() != null && !sub.newJobIds().isEmpty()) {
                            allNewIds.addAll(sub.newJobIds());
                            trackNewJobs.put(track.getId(), new ArrayList<>(sub.newJobIds()));
                        }
                        if (sub.hitLoginExpired() && !sub.hitSecurityVerify()) {
                            cb.accept(JobProgressMessage.warning(PLATFORM, prefix + "Boss 登录态已失效，立即中止后续岗位轮转"));
                            break;
                        }
                        if (sub.hitSecurityVerify()) {
                            cb.accept(JobProgressMessage.warning(PLATFORM, prefix + "触发安全验证，立即中止后续岗位轮转"));
                            break;
                        }
                    }
                    if (idx + 1 < executionTracks.size() && !shouldStop()) {
                        try {
                            Thread.sleep(2500L);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            break;
                        }
                    }
                }
                for (JobTrackEntity track : tracksWithDetailBudget) {
                    markTrackRunCompleted(trackSvc, track);
                }
                summary = anyResult ? new Boss.RunSummary(
                        mode, totalScanned, totalNew, totalQualified, totalDelivered,
                        anyRisk, anyDailyLimit, allQualifiedDigests,
                        totalListRefreshed, totalDetailClicked, totalChanges, allNewIds, Map.copyOf(trackNewJobs)
                ).withDetailBudgetCap(detailBudgetCap).withLoginExpired(anyLoginExpired)
                        .withRiskPauseDetails(mergedRiskPauseUntil, mergedRiskPauseReason) : null;
            }
            boolean wasStopped = shouldStop();
            if (summary != null && summary.hitSecurityVerify()) {
                keepScheduledPageOpen = true;
                if (summary.riskPauseUntil() != null
                        || (summary.riskPauseReason() != null && !summary.riskPauseReason().isBlank())) {
                    platformRiskCooldown.recordPause(PLATFORM, Instant.now(),
                            summary.riskPauseUntil(), summary.riskPauseReason());
                } else {
                    platformRiskCooldown.recordPause(PLATFORM, Instant.now());
                }
            }

            // 正常纯采集页面收尾后交出浏览器名额，风险页、登录失效和停止现场继续独占保护。
            if (run != null && !Boolean.TRUE.equals(baseConfig.getAutoGreet())
                    && summary != null && summary.deliveredCount() == 0
                    && !summary.hitSecurityVerify() && !summary.hitLoginExpired() && !wasStopped) {
                try {
                    playwrightManager.runOnPlaywrightBounded("boss-scan-cookie-sync", Duration.ofSeconds(10), () -> {
                        if (playwrightManager.sessionGeneration(PLATFORM) == scanSession) {
                            playwrightManager.trySyncRotatedCookies(PLATFORM, "scan completed");
                        }
                    });
                } catch (PlaywrightManager.PlaywrightStalledException stalled) {
                    log.warn("Boss 扫描收尾同步 Cookie 时控制线程响应超时，已跳过同步继续释放运行态: {}", stalled.getMessage());
                }
                finishScanBrowser(ephemeralScheduledPage, keepScheduledPageOpen);
                browserFinished = true;
                run.releaseBrowser();
            } else if (summary != null && !summary.hitSecurityVerify() && !summary.hitLoginExpired()) {
                playwrightManager.trySyncRotatedCookies(PLATFORM, "scan completed");
            }

            if (summary != null && summary.deliveredCount() > 0 && applicationTrackerServiceProvider != null) {
                try {
                    var trackerSvc = applicationTrackerServiceProvider.getIfAvailable();
                    if (trackerSvc != null) {
                        for (Map.Entry<Long, Boss.ImageResumeOutcome> entry : deliveredImageOutcomes.entrySet()) {
                            BossJobDataEntity deliveredRow = bossService.getBossJobById(entry.getKey());
                            if (deliveredRow == null) continue;
                            trackerSvc.ensureAppliedForBossJob(deliveredRow, resolveResumeSentStatusForOutcome(entry.getValue()));
                        }
                        trackerSvc.syncDeliveredBossJobsToTracker();
                    }
                } catch (Exception trackErr) {
                    log.warn("扫描后同步投后跟进失败: {}", trackErr.getMessage());
                }
            }

            // 扫描完成后按执行过的求职岗位分别刷新本地 10 维规则预筛分（纯本地，0 AI 消耗）
            boolean scoreFailed = false;
            if (summary != null) {
                cb.accept(JobProgressMessage.info(PLATFORM, "扫描结束，正在按求职岗位刷新本地规则预筛分..."));
                try {
                    PreferenceProfileService prefSvc = preferenceProfileServiceProvider == null
                            ? null : preferenceProfileServiceProvider.getIfAvailable();
                    PreScreenScoringService scoreSvc = preScreenScoringServiceProvider == null
                            ? null : preScreenScoringServiceProvider.getIfAvailable();
                    if (scoreSvc != null) {
                        if (trackSvc != null && !executedTracks.isEmpty()) {
                            for (var tr : executedTracks) {
                                ScoringModels.PreferenceProfileDto trProfile = trackSvc.getProfileForTrack(tr.getId());
                                if (browserFinished) {
                                    int written = scoreSvc.rescoreAfterScan(PLATFORM, trProfile, tr.getId());
                                    if (written == 0 && !trackNewJobs.getOrDefault(tr.getId(), List.of()).isEmpty()) {
                                        scoreFailed = true;
                                    }
                                } else if (trProfile != null) {
                                    scoreSvc.rescoreAllJobs(PLATFORM, trProfile, tr.getId());
                                }
                            }
                        } else if (prefSvc != null) {
                            ScoringModels.PreferenceProfileDto profile = prefSvc.getOrCreateActiveProfile();
                            if (browserFinished) {
                                scoreFailed = scoreSvc.rescoreAfterScan(PLATFORM, profile, null) == 0
                                        && !summary.newJobIds().isEmpty();
                            } else {
                                scoreSvc.rescoreAllBossJobs(profile);
                            }
                        } else {
                            scoreFailed = true;
                        }
                    } else {
                        scoreFailed = true;
                    }
                } catch (Exception scoreErr) {
                    scoreFailed = true;
                    log.warn("扫描后刷新规则预筛与观测状态失败（不影响扫描结果）: {}", scoreErr.getMessage());
                }
            }

            var rhythmSvc = notificationRhythmServiceProvider != null ? notificationRhythmServiceProvider.getIfAvailable() : null;
            if (scanSession != playwrightManager.sessionGeneration(PLATFORM)) {
                log.debug("本轮账号已变化，跳过旧任务的匹配提醒");
            } else if (scoreFailed && browserFinished) {
                cb.accept(JobProgressMessage.warning(PLATFORM, "本轮评分未完成，岗位已保存，暂不发送匹配提醒"));
            } else if (summary != null && rhythmSvc != null) {
                rhythmSvc.onPlatformScanCompletedAsync(ScoringModels.PLATFORM_BOSS, summary.newJobIdsByTrack(), summary.newJobIds());
            } else if (summary != null && summary.qualifiedNewJobs() != null && !summary.qualifiedNewJobs().isEmpty()) {
                String notifyTag = executedTracks.size() == 1 ? executedTracks.get(0).getName()
                        : (executedTracks.size() > 1 ? "多岗轮转(" + executedTracks.size() + "岗)" : null);
                pushNewJobsSummary(summary, baseConfig, notifyTag);
            }

            LocalDateTime finishedAt = LocalDateTime.now();
            long durationSec = Math.max(0L, Duration.between(startedAt, finishedAt).getSeconds());
            String modeLabel = mode == Boss.ExecutionMode.MONITOR_SCAN
                    ? "增量快扫"
                    : (Boolean.TRUE.equals(baseConfig.getAutoGreet()) ? "深度采集并投递" : "深度建库采集");

            if (summary != null) {
                String runStatus;
                String doneText;
                String trackScopeLabel = executedTracks.isEmpty()
                        ? ""
                        : executedTracks.stream()
                                .map(com.zeqi.application.scoring.entity.JobTrackEntity::getName)
                                .collect(java.util.stream.Collectors.joining(" / "));
                String trackParen = trackScopeLabel.isEmpty() ? "" : "（岗位：" + trackScopeLabel + "）";
                if (summary.hitLoginExpired() && !summary.hitSecurityVerify()) {
                    runStatus = "LOGIN_EXPIRED";
                    doneText = String.format("%s中止%s：Boss 直聘登录态已失效，请重新扫码登录后重试（已扫 %d 条，新发现 %d 条）",
                            modeLabel, trackParen, summary.scannedCount(), summary.newJobCount());
                } else if (summary.hitSecurityVerify()) {
                    runStatus = "RISK_PAUSED";
                    doneText = (summary.riskPauseReason() != null && !summary.riskPauseReason().isBlank())
                            ? summary.riskPauseReason()
                            : String.format("%s遇安全验证暂停%s：已扫 %d 条，新发现 %d 条",
                            modeLabel, trackParen, summary.scannedCount(), summary.newJobCount());
                    cb.accept(JobProgressMessage.warning(PLATFORM, doneText));
                } else if (wasStopped) {
                    runStatus = "STOPPED";
                    String stopMeta = trackScopeLabel.isEmpty() ? modeLabel : ("岗位：" + trackScopeLabel + " · " + modeLabel);
                    doneText = String.format("任务已手动停止（%s）：已扫 %d 条，新发现 %d 条，打招呼 %d 条",
                            stopMeta, summary.scannedCount(), summary.newJobCount(), summary.deliveredCount());
                    cb.accept(JobProgressMessage.warning(PLATFORM, doneText));
                } else {
                    runStatus = "COMPLETED";
                    String detailStat = summary.listRefreshedCount() > 0
                            ? String.format("（零点击刷新 %d，详情点开 %d%s）",
                                    summary.listRefreshedCount(),
                                    summary.detailClickedCount(),
                                    summary.changeDetectedCount() > 0 ? ("，捕获异动 " + summary.changeDetectedCount() + " 条") : "")
                            : (summary.changeDetectedCount() > 0 ? String.format("（捕获异动 %d 条）", summary.changeDetectedCount()) : "");
                    Boss.DetailBudgetCap cap = summary.detailBudgetCap();
                    String budgetCapNote = cap != Boss.DetailBudgetCap.NONE
                            ? String.format("（已达%s并保存断点，%s）", cap.label(), cap.resumeHint(mode))
                            : "";
                    doneText = String.format(
                            "%s完成%s：扫描 %d 条%s，新发现 %d 条（符合条件 %d 条），自动打招呼 %d 条%s%s",
                            modeLabel,
                            trackParen,
                            summary.scannedCount(),
                            detailStat,
                            summary.newJobCount(),
                            summary.qualifiedNewJobCount(),
                            summary.deliveredCount(),
                            summary.hitDailyLimit() ? "（已达今日上限）" : "",
                            budgetCapNote
                    );
                    cb.accept(JobProgressMessage.success(PLATFORM, doneText));
                }
                recordRunHistory(new RunHistoryItem(
                        mode.name(),
                        triggerSource,
                        runStatus,
                        startedAt.format(DT_FMT),
                        finishedAt.format(DT_FMT),
                        durationSec,
                        summary.scannedCount(),
                        summary.newJobCount(),
                        summary.qualifiedNewJobCount(),
                        summary.deliveredCount(),
                        doneText
                ));
                if ("LOGIN_EXPIRED".equals(runStatus)) {
                    cb.accept(JobProgressMessage.loginExpired(PLATFORM, doneText));
                }
            } else {
                String failMsg = modeLabel + "未返回结果（可能未登录或被跳过）";
                recordRunHistory(new RunHistoryItem(
                        mode.name(),
                        triggerSource,
                        "FAILED",
                        startedAt.format(DT_FMT),
                        finishedAt.format(DT_FMT),
                        durationSec,
                        0, 0, 0, 0,
                        failMsg
                ));
            }
            return summary != null && wasStopped ? summary.asStoppedByUser() : summary;
        } catch (Exception e) {
            log.error("Boss任务执行失败 (mode={})", mode, e);
            String errMsg = com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "Boss 任务执行失败");
            cb.accept(JobProgressMessage.error(PLATFORM, errMsg));
            if (enteredRunning && startedAt != null) {
                LocalDateTime finishedAt = LocalDateTime.now();
                recordRunHistory(new RunHistoryItem(
                        mode.name(),
                        triggerSource,
                        "FAILED",
                        startedAt.format(DT_FMT),
                        finishedAt.format(DT_FMT),
                        Math.max(0L, Duration.between(startedAt, finishedAt).getSeconds()),
                        0, 0, 0, 0,
                        errMsg
                ));
            }
            return null;
        } finally {
            activeProgressCallback = null;
            runningSince = 0L;
            currentStartedAt = null;
            currentTaskMode = "IDLE";
            currentTriggerSource = "MANUAL";
            currentActiveTrackId = null;
            currentActiveTrackName = null;
            currentActiveTrackIndex = null;
            currentTotalActiveTracks = null;
            currentPlannedTrackNames = java.util.Collections.emptyList();
            currentProgressCurrent = null;
            currentProgressTotal = null;
            try {
                if (!browserFinished) finishScanBrowser(ephemeralScheduledPage, keepScheduledPageOpen);
                if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
            } finally {
                if (run != null) run.close();
                taskState.finish();
            }
        }
    }

    public static boolean supportsReadSteps(BossConfig config) {
        return Boss.supportsReadOnlyKeywords(config, Boss.ExecutionMode.MONITOR_SCAN, false);
    }

    private Boss.RunSummary executeScanWorker(Boss worker, BossConfig config, Boss.ExecutionMode mode,
                                               PlatformMonitorCoordinator.Run run, AtomicInteger verifyHits, long session) {
        if (playwrightManager.sessionGeneration(PLATFORM) != session) {
            throw new java.util.concurrent.CancellationException("账号已变化，已停止旧巡检");
        }
        if (run != null && run.sharedRead()) {
            if (!Boss.supportsReadOnlyKeywords(config, mode, false)) {
                throw new IllegalStateException("巡检条件已变化，本轮已顺延");
            }
            var steps = new ReadOnlyBrowserSteps(playwrightManager, run, this::shouldStop, session);
            var result = worker.executeReadOnlyMonitor(verifyHits, steps);
            if (result != null && result.hitLoginExpired()) playwrightManager.markLoginExpired(PLATFORM, session);
            return result;
        }
        return playwrightManager.callTrackingLoginExpiry(PLATFORM,
                () -> shouldStop() || (run != null && !run.ownsBrowser())
                        ? null : DeliveryAttempt.automatic(run, () -> worker.executeWithSummary(verifyHits)), Boss.RunSummary::hitLoginExpired);
    }

    private void finishScanBrowser(Page scheduledPage, boolean keepOpen) {
        boolean interrupted = Thread.interrupted();
        try {
            if (scheduledPage != null) {
                playwrightManager.releaseScheduledBackgroundScanPage(PLATFORM, scheduledPage, keepOpen);
            }
        } catch (RuntimeException e) {
            log.warn("Boss 扫描页收尾失败", e);
        } finally {
            try {
                playwrightManager.resumeBossMonitoring();
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    /**
     * 对列表中指定 ID 的已抓取岗位执行单条一键打招呼
     */
    public Map<String, Object> deliverSingleJob(Long jobId) {
        return deliverSingleJob(jobId, null);
    }

    /**
     * 对列表中指定 ID 的已抓取岗位执行单条一键打招呼（传入非空 customGreeting 时直接发送用户审阅后的定制开场白）
     */
    public Map<String, Object> deliverSingleJob(Long jobId, String customGreeting) {
        return deliverSingleJob(jobId, customGreeting, null, null);
    }

    /**
     * 对列表中指定 ID 的已抓取岗位执行单条一键打招呼，支持单次覆盖附带图片简历、重复沟通与指定简历版本。
     */
    public Map<String, Object> deliverSingleJob(
            Long jobId,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat
    ) {
        return deliverSingleJob(jobId, customGreeting, sendImgResume, allowRepeatChat, null);
    }

    public Map<String, Object> deliverSingleJob(
            Long jobId,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat,
            Long resumeId
    ) {
        return deliverSingleJob(jobId, customGreeting, sendImgResume, allowRepeatChat, resumeId, null);
    }

    public Map<String, Object> deliverSingleJob(
            Long jobId,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat,
            Long resumeId,
            Long trackId
    ) {
        return deliverSingleJob(jobId, customGreeting, sendImgResume, allowRepeatChat, resumeId, trackId, null);
    }

    public Map<String, Object> deliverSingleJob(
            Long jobId,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat,
            Long resumeId,
            Long trackId,
            PreviewSelection expectedResume
    ) {
        return deliverSingleJobInternal(jobId, customGreeting, sendImgResume, allowRepeatChat,
                resumeId, trackId, expectedResume, false, () -> false);
    }

    Map<String, Object> deliverSingleJob(Long jobId, String customGreeting, Boolean sendImgResume,
                                         Boolean allowRepeatChat, Long resumeId, Long trackId, PreviewSelection expectedResume,
                                         java.util.function.BooleanSupplier cancelled) {
        return deliverSingleJobInternal(jobId, customGreeting, sendImgResume, allowRepeatChat,
                resumeId, trackId, expectedResume, true, cancelled);
    }

    private Map<String, Object> deliverSingleJobInternal(
            Long jobId,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat,
            Long resumeId,
            Long trackId,
            PreviewSelection expectedResume,
            boolean enforceGlobalBlacklistGuard,
            java.util.function.BooleanSupplier cancelled
    ) {
        Map<String, Object> result = new HashMap<>();
        if (jobId == null) {
            result.put("success", false);
            result.put("message", "缺少岗位 ID");
            return result;
        }
        BossJobDataEntity entity = bossService.getBossJobById(jobId);
        if (entity == null) {
            result.put("success", false);
            result.put("message", "未找到该岗位记录（ID=" + jobId + "）");
            return result;
        }
        if (BossService.isPlatformClosed(entity)) {
            boolean objectiveClosed = BossService.isObjectivePlatformClosed(entity);
            result.put("success", false);
            result.put("skipped", true);
            result.put("jobClosed", true);
            result.put("deliveryStatus", entity.getDeliveryStatus() != null ? entity.getDeliveryStatus() : "未投递");
            result.put("message", objectiveClosed
                    ? "该 Boss 岗位已确认停招或下线，已自动跳过打招呼"
                    : "该 Boss 岗位已标记停招或归档，如需打招呼请先在岗位列表恢复");
            return result;
        }
        if (!taskState.tryStart()) {
            return Map.of("success", false, "message", "当前已有扫描/投递任务在运行中，请稍候或先停止任务");
        }
        if (monitorCoordinator != null && !monitorCoordinator.tryAcquireBrowserSlot(PLATFORM)) {
            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
            taskState.finish();
            return Map.of("success", false, "message", monitorCoordinator.describeBusyMessage(PLATFORM, "需要独占执行打招呼"));
        }
        String sanitizedCustom = (customGreeting != null && !customGreeting.isBlank()) ? customGreeting.trim() : null;
        Page deliveryPage = null;
        try {
            runningSince = System.currentTimeMillis();
            currentStartedAt = LocalDateTime.now();
            currentTaskMode = "SINGLE_DELIVER";
            playwrightManager.ensurePlatformReady(PLATFORM);
            Page page = playwrightManager.acquireDeliveryBackgroundPage(PLATFORM);
            deliveryPage = page;
            if (page == null) {
                result.put("success", false);
                result.put("skipped", true);
                result.put("message", "未能打开后台工作页，已保留原页面，未发送");
                return result;
            }
            if (!playwrightManager.isLoggedIn(PLATFORM)) {
                result.put("success", false);
                result.put("message", "请先在浏览器中登录 Boss直聘");
                result.put("loginExpired", true);
                return result;
            }

            if (shouldStop() || cancelled.getAsBoolean()) return Map.of("success", false, "skipped", true, "message", "已停止打招呼");
            playwrightManager.pauseBossMonitoring();

            BossConfig config = configService.getBossConfig();
            Boss boss = bossProvider.getObject();
            boss.setPage(page);
            boss.setConfig(config);
            boss.setShouldStopCallback(() -> shouldStop() || cancelled.getAsBoolean());
            boss.prepare();

            Boss.SingleDeliverResult delivery = playwrightManager.callTrackingLoginExpiry(PLATFORM,
                    () -> {
                        if (cancelled.getAsBoolean()) {
                            return new Boss.SingleDeliverResult(false, false,
                                    com.zeqi.worker.utils.DeliveryBlock.NONE, "已停止，未发送", true, false,
                                    Boss.ImageResumeOutcome.NOT_REQUESTED);
                        }
                        return enforceGlobalBlacklistGuard
                                ? boss.deliverSingleJobWithResult(entity, sanitizedCustom, sendImgResume, allowRepeatChat,
                                        resumeId, trackId, expectedResume, true)
                                : boss.deliverSingleJobWithResult(entity, sanitizedCustom, sendImgResume, allowRepeatChat,
                                        resumeId, trackId, expectedResume);
                    },
                    resultValue -> resultValue.block().loginExpired());
            boolean ok = delivery.success();
            Boss.ImageResumeOutcome imageOutcome = delivery.imageResumeOutcome() != null
                    ? delivery.imageResumeOutcome() : Boss.ImageResumeOutcome.NOT_REQUESTED;
            boolean imageResumeWarning = ok && (imageOutcome == Boss.ImageResumeOutcome.FAILED
                    || imageOutcome == Boss.ImageResumeOutcome.UNCONFIRMED);
            if (ok && applicationTrackerServiceProvider != null) {
                try {
                    var trackerSvc = applicationTrackerServiceProvider.getIfAvailable();
                    if (trackerSvc != null) {
                        trackerSvc.ensureAppliedForBossJob(entity, resolveResumeSentStatusForOutcome(imageOutcome));
                    }
                } catch (Exception trackErr) {
                    log.debug("自动同步投后漏斗记录失败（不影响打招呼结果）: {}", trackErr.getMessage());
                }
            }
            result.put("success", ok);
            result.put("skipped", delivery.skipped());
            result.put("jobClosed", delivery.jobClosed());
            result.put("loginExpired", delivery.block().loginExpired());
            result.put("riskPaused", delivery.block().riskPaused());
            result.put("unconfirmed", delivery.unconfirmed());
            result.put("usedCustomGreeting", sanitizedCustom != null);
            result.put("imageResumeStatus", imageOutcome.name());
            result.put("imageResumeWarning", imageResumeWarning);
            if (delivery.jobClosed()) {
                boolean localClosedMarked = delivery.message() == null || !delivery.message().contains("回写未完成");
                if (localClosedMarked) {
                    result.put("observationStatus", BossService.OBS_CLOSED_CONFIRMED);
                }
                result.put("localClosedMarked", localClosedMarked);
                result.put("deliveryStatus", entity.getDeliveryStatus() != null ? entity.getDeliveryStatus() : "未投递");
                if (platformCommSyncServiceProvider != null) {
                    try {
                        var commSvc = platformCommSyncServiceProvider.getIfAvailable();
                        if (commSvc != null) {
                            commSvc.syncSnapshotsAvailabilityForLocalJob(
                                    PLATFORM, jobId,
                                    com.zeqi.application.scoring.service.PlatformCommSyncService.AVAIL_CLOSED_CONFIRMED,
                                    delivery.message());
                        }
                    } catch (Exception ex) {
                        log.debug("Boss 单岗停招同步平台动态状态失败: {}", ex.getMessage());
                    }
                }
            } else if (delivery.skipped()) {
                result.put("deliveryStatus", entity.getDeliveryStatus() != null ? entity.getDeliveryStatus() : "未投递");
            } else {
                result.put("deliveryStatus", ok ? "已投递" : delivery.unconfirmed() ? "待核对" : "投递失败");
            }
            String targetLabel = "【" + safe(entity.getCompanyName()) + " - " + safe(entity.getJobName()) + "】";
            String message;
            if (ok) {
                if (imageOutcome == Boss.ImageResumeOutcome.UNCONFIRMED) {
                    message = "招呼语已向" + targetLabel + "发出，图片简历已尝试上传但暂未确认回执，请到 Boss 聊天页核对，避免重复发送";
                } else if (imageOutcome == Boss.ImageResumeOutcome.FAILED) {
                    message = "招呼语已向" + targetLabel + "发出，但图片简历发送失败，请到 Boss 聊天页手动补发图片简历";
                } else if (imageOutcome == Boss.ImageResumeOutcome.SENT) {
                    message = (sanitizedCustom != null
                            ? "已使用确认后的开场白向" + targetLabel + "打招呼（已附带图片简历）"
                            : "已向" + targetLabel + "发送打招呼消息（已附带图片简历）");
                } else if (imageOutcome == Boss.ImageResumeOutcome.NO_IMAGE_CONFIGURED) {
                    message = "已向" + targetLabel + "发送打招呼消息（所选简历未配置图片，仅发送文字）";
                } else {
                    message = sanitizedCustom != null
                            ? "已使用确认后的开场白向" + targetLabel + "打招呼"
                            : "已向" + targetLabel + "发送打招呼消息";
                }
            } else if (delivery.message() != null && !delivery.message().isBlank()) {
                message = delivery.message();
            } else {
                message = "打招呼未成功（可能该 Boss 已沟通过且未勾选允许继续沟通，或页面按钮不可用，请查看日志）";
            }
            result.put("message", message);
            return result;
        } catch (IllegalArgumentException e) {
            result.put("success", false);
            result.put("message", e.getMessage());
            return result;
        } catch (Exception e) {
            log.error("单条一键打招呼失败 (jobId={})", jobId, e);
            result.put("success", false);
            result.put("message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "Boss 打招呼失败"));
            return result;
        } finally {
            if (deliveryPage != null) {
                playwrightManager.releaseDeliveryBackgroundPage(PLATFORM, deliveryPage,
                        Boolean.TRUE.equals(result.get("riskPaused")) || Boolean.TRUE.equals(result.get("unconfirmed")));
            }
            runningSince = 0L;
            currentStartedAt = null;
            currentTaskMode = "IDLE";
            try {
                playwrightManager.resumeBossMonitoring();
            } catch (Exception ignored) {}
            releaseRun();
        }
    }

    private void releaseRun() {
        if (monitorCoordinator != null) monitorCoordinator.releaseBrowserSlot(PLATFORM);
        if (pendingQueueCountService != null) pendingQueueCountService.invalidate(PLATFORM);
        taskState.finish();
    }

    private void pushNewJobsSummary(Boss.RunSummary summary, BossConfig config, String trackTag) {
        List<Boss.NewJobDigest> jobs = summary.qualifiedNewJobs();
        if (jobs == null || jobs.isEmpty()) {
            return;
        }
        StringBuilder md = new StringBuilder();
        md.append("## 🍀 ");
        if (trackTag != null && !trackTag.isBlank()) {
            md.append("[").append(trackTag).append("] ");
        }
        md.append("Boss直聘发现 ").append(jobs.size()).append(" 个新岗位\n");
        md.append("> 时间：").append(LocalDateTime.now().format(TIME_FMT))
                .append(" | 自动打招呼：").append(Boolean.TRUE.equals(config.getAutoGreet()) ? "已开启" : "已关闭")
                .append(" | 本轮已投：").append(summary.deliveredCount()).append("\n");
        if (summary.hitDailyLimit()) {
            md.append("> ⚠️ 已触发今日自动打招呼上限（").append(config.getDailyGreetLimit()).append("），超额新岗需手动投递\n");
        }
        md.append("\n");

        int maxShow = Math.min(jobs.size(), 10);
        for (int i = 0; i < maxShow; i++) {
            Boss.NewJobDigest j = jobs.get(i);
            String tag = j.autoGreeted() ? "✅已打招呼" : "👀待查看";
            String title = safe(j.jobName());
            String linkTitle = (j.jobUrl() != null && !j.jobUrl().isBlank())
                    ? "[" + title + "](" + j.jobUrl() + ")"
                    : title;
            md.append(i + 1).append(". **").append(linkTitle).append("** `")
                    .append(safe(j.salary())).append("` ").append(tag).append("\n");
            md.append("   > ").append(safe(j.companyName()));
            if (j.companyScale() != null && !j.companyScale().isBlank()) {
                md.append(" · ").append(j.companyScale());
            }
            if (j.financingStage() != null && !j.financingStage().isBlank()) {
                md.append(" · ").append(j.financingStage());
            }
            if (j.hrActiveStatus() != null && !j.hrActiveStatus().isBlank()) {
                md.append(" | HR: ").append(j.hrActiveStatus());
            }
            md.append("\n");
        }
        if (jobs.size() > maxShow) {
            md.append("\n> 还有 ").append(jobs.size() - maxShow).append(" 个新岗位，请打开管理后台「投递分析」查看。");
        }
        Bot.sendMarkdownMessage(md.toString());
    }

    static String resolveResumeSentStatusForOutcome(Boss.ImageResumeOutcome outcome) {
        if (outcome == Boss.ImageResumeOutcome.SENT) {
            return com.zeqi.application.scoring.service.ApplicationTrackerService.RESUME_IMAGE_SENT;
        }
        if (outcome == Boss.ImageResumeOutcome.UNCONFIRMED) {
            // 已提交文件但未观察到明确回执：持久化为「图简待核对」（UNCONFIRMED），避免仍显示「未发简历」诱导用户重复补发
            return com.zeqi.application.scoring.service.ApplicationTrackerService.RESUME_UNCONFIRMED;
        }
        return com.zeqi.application.scoring.service.ApplicationTrackerService.RESUME_NOT_SENT;
    }

    private static String safe(String s) {
        return (s == null || s.isBlank()) ? "-" : s.trim();
    }

    @Override
    public void stopDelivery() {
        if (!taskState.requestStop()) return;
        log.info("收到停止Boss任务的请求");
        String stoppingMsg = "收到停止指令，正在安全中止当前扫描...";
        currentProgressMessage = stoppingMsg;
        Consumer<JobProgressMessage> cb = activeProgressCallback;
        if (cb != null) {
            try {
                cb.accept(JobProgressMessage.warning(PLATFORM, stoppingMsg));
            } catch (Exception ignored) {}
        }

    }

    public void recordRunHistory(RunHistoryItem item) {
        if (item == null) return;
        if (scanHistory != null) scanHistory.record("boss", item);
        synchronized (recentRuns) {
            recentRuns.addFirst(item);
            while (recentRuns.size() > MAX_RECENT_RUNS) {
                recentRuns.removeLast();
            }
        }
    }

    public List<RunHistoryItem> getRecentRuns() {
        synchronized (recentRuns) {
            return new ArrayList<>(recentRuns);
        }
    }

    public RunHistoryItem getLastRun() {
        synchronized (recentRuns) {
            return recentRuns.peekFirst();
        }
    }

    public String currentScanId() { return taskState.scanId(); }

    public boolean stopScan(String runId) { return taskState.requestStop(runId); }

    public String getCurrentTaskMode() {
        return currentTaskMode;
    }

    public String getCurrentTriggerSource() {
        return currentTriggerSource;
    }

    public String getCurrentStartedAtFormatted() {
        LocalDateTime ts = currentStartedAt;
        return ts != null ? ts.format(DT_FMT) : null;
    }

    public String getCurrentProgressMessage() {
        return currentProgressMessage;
    }

    public Integer getCurrentProgressCurrent() {
        return currentProgressCurrent;
    }

    public Integer getCurrentProgressTotal() {
        return currentProgressTotal;
    }

    public Long getCurrentActiveTrackId() {
        return currentActiveTrackId;
    }

    public String getCurrentActiveTrackName() {
        return currentActiveTrackName;
    }

    public Integer getCurrentActiveTrackIndex() {
        return currentActiveTrackIndex;
    }

    public Integer getCurrentTotalActiveTracks() {
        return currentTotalActiveTracks;
    }

    public List<String> getCurrentPlannedTrackNames() {
        return currentPlannedTrackNames;
    }

    public boolean isStopping() {
        return taskState.isStopping();
    }


    public long runningForMillis() {
        long since = runningSince;
        return since == 0L ? 0L : System.currentTimeMillis() - since;
    }

    @Override
    public Map<String, Object> getStatus() {
        Map<String, Object> status = new HashMap<>();
        status.put("platform", PLATFORM);
        status.put("isRunning", isRunning());
        status.put("stopping", isStopping());
        status.put("taskMode", currentTaskMode);
        status.put("triggerSource", currentTriggerSource);
        status.put("activeTrackId", currentActiveTrackId);
        status.put("activeTrackName", currentActiveTrackName);
        status.put("activeTrackIndex", currentActiveTrackIndex);
        status.put("totalActiveTracks", currentTotalActiveTracks);
        status.put("plannedTrackNames", currentPlannedTrackNames);
        status.put("startedAt", getCurrentStartedAtFormatted());
        status.put("runningSeconds", isRunning() ? runningForMillis() / 1000L : 0L);
        status.put("progressMessage", currentProgressMessage);
        status.put("progressCurrent", currentProgressCurrent);
        status.put("progressTotal", currentProgressTotal);
        status.put("lastRun", getLastRun());
        status.put("recentRuns", getRecentRuns());
        status.put("isLoggedIn", playwrightManager.isLoggedIn(PLATFORM));
        return status;
    }

    @Override
    public String getPlatformName() {
        return PLATFORM;
    }

    @Override
    public boolean isRunning() {
        return taskState.isRunning();
    }

    /**
     * 当前是否处于风控触发后的冷却期内（默认 24h，命中 Boss 403 账户受限按平台声明恢复时间延长）。
     */
    public boolean isInRiskCooldown() {
        return platformRiskCooldown.isActive(PLATFORM, Instant.now());
    }

    public java.util.Optional<PlatformRiskCooldown.CooldownState> getActiveRiskCooldownState() {
        return platformRiskCooldown.getActiveState(PLATFORM, Instant.now());
    }

    public void clearRiskCooldown() {
        platformRiskCooldown.clear(PLATFORM);
    }

    /**
     * 计算单轮有效详情点击上限：风控触发后的 24h 冷却期内自动降速减半（且不高于用户配置值）。
     */
    public static int resolveEffectivePerRunDetailLimit(int configuredLimit, boolean inRiskCooldown) {
        return com.zeqi.worker.utils.CollectionLimitPolicy.resolveEffectivePerRunDetailLimit(configuredLimit, inRiskCooldown);
    }

    java.util.Set<String> loadRescanBossJobKeys(List<String> grades, Long trackId) {
        java.util.Set<String> keys = new java.util.HashSet<>();
        // 1. 按配置的冷却抽检评级（如 S/A）纳入高优老岗
        if (grades != null && !grades.isEmpty()) {
            com.zeqi.application.scoring.mapper.JobEvaluationMapper mapper =
                    jobEvaluationMapperProvider != null ? jobEvaluationMapperProvider.getIfAvailable() : null;
            if (mapper != null) {
                try {
                    com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<com.zeqi.application.scoring.entity.JobEvaluationEntity> qw =
                            new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<>();
                    qw.eq("platform", ScoringModels.PLATFORM_BOSS)
                            .eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN)
                            .in("grade", grades);
                    if (trackId != null && trackId > 0) {
                        qw.eq("track_id", trackId);
                    }
                    for (var row : mapper.selectList(qw)) {
                        if (row != null && row.getJobKey() != null && !row.getJobKey().isBlank()) {
                            keys.add(row.getJobKey());
                        }
                    }
                } catch (Exception ignored) {
                }
            }
        }
        // 2. 星标关注 / 平台收藏岗位享 VIP 优先盯防（当 StarredJobService 可用时直接取融合集合，自动尊重本地取消关注 ORIGIN_DISMISSED）
        boolean loadedFromStarredService = false;
        try {
            com.zeqi.application.scoring.service.StarredJobService starSvc =
                    starredJobServiceProvider != null ? starredJobServiceProvider.getIfAvailable() : null;
            if (starSvc != null) {
                keys.addAll(starSvc.loadStarredTimeMap(ScoringModels.PLATFORM_BOSS).keySet());
                loadedFromStarredService = true;
            }
        } catch (Exception ignored) {
        }
        if (!loadedFromStarredService) {
            try {
                if (bossService != null) {
                    keys.addAll(bossService.listPlatformFavoriteTimes().keySet());
                }
            } catch (Exception ignored) {
            }
        }
        return keys;
    }

    public boolean shouldStop() {
        return taskState.isStopping()
                || (monitorCoordinator != null && monitorCoordinator.isStopRequested(PLATFORM));
    }
}
