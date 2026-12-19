package com.zeqi.application.scoring.service;

import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.Job51ConfigEntity;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.Phase3Models;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.SqlPlatformTableHelper;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.wpin.dto.WpinModels;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 跨平台（Boss / 智联 / 猎聘 / 51job / 央国企 / 外聘网）岗位软归档清理、4 情况精准预览与批量状态更新服务。
 * <p>
 * 诚实语义与 4 情况兜底：
 * 1. 模式 A（实测核验原页）：由 {@link JobAvailabilityVerifyService} 只读访问原页，确认停招才写 CLOSED_CONFIRMED；
 * 2. 模式 B（本地快速收起）：仅写 user_archived = 2（「久未见已收起」，不冒充已下架），后续扫描再翻出自动恢复在招并记 REOPENED；
 * 3. 情况 3（换搜索词 / 寻岗或收藏来源）：对比各关键词/来源最近扫描时间，区分「复扫未再命中」与「原条件已停扫 / 非定时来源」，后者默认不混入；
 * 4. 情况 4（几天未开软件扫描）：对比平台最近一次扫描时间，最近一轮扫描日仍健在的岗位绝不判为“久未出现”，并阻断盲目整库收起。
 */
@Slf4j
@Service
public class JobLifecycleCleanupService {

    public static final String MODE_IDS = "IDS";
    public static final String MODE_STALE_UNSEEN = "STALE_UNSEEN";
    public static final String MODE_RESTORE_STATES = "RESTORE_STATES";
    public static final String REASON_RESCANNED_MISSED = "RESCANNED_MISSED";
    public static final String REASON_STOPPED_SOURCE = "STOPPED_SOURCE";
    public static final String REASON_NO_RECENT_SCAN = "NO_RECENT_SCAN";

    public static final int DEFAULT_VERIFY_BATCH_LIMIT = 15;
    private static final int MIN_DAYS = 1;
    private static final int MAX_DAYS = 180;
    private static final int MAX_PREVIEW_SAMPLES = 6;
    private static final long RESCAN_CONFIRM_GAP_HOURS = 24L;

    private final PlatformJobAdapterRegistry adapterRegistry;
    private final PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private ApplicationTrackerService applicationTrackerService;

    @Autowired(required = false)
    private StarredJobService starredJobService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private PendingQueueCountService pendingQueueCountService;

    @Autowired(required = false)
    private BossService bossService;

    @Autowired(required = false)
    private ZhilianService zhilianService;

    @Autowired(required = false)
    private LiepinService liepinService;

    @Autowired(required = false)
    private Job51Service job51Service;

    @Autowired(required = false)
    private WpinService wpinService;

    @Autowired(required = false)
    private com.zeqi.application.gxrc.service.GxrcService gxrcService;

    public JobLifecycleCleanupService(
            PlatformJobAdapterRegistry adapterRegistry,
            PreferenceProfileService preferenceProfileService
    ) {
        this.adapterRegistry = adapterRegistry;
        this.preferenceProfileService = preferenceProfileService;
    }

    public void setOptionalDependencies(
            ApplicationTrackerService trackerService,
            StarredJobService starredService,
            JobTrackService trackService,
            JobChangeLogService changeLogService,
            PreScreenScoringService scoringService,
            PendingQueueCountService pendingCountService
    ) {
        this.applicationTrackerService = trackerService;
        this.starredJobService = starredService;
        this.jobTrackService = trackService;
        this.jobChangeLogService = changeLogService;
        this.preScreenScoringService = scoringService;
        this.pendingQueueCountService = pendingCountService;
    }

    void setPlatformQuotaServices(
            BossService bossService,
            ZhilianService zhilianService,
            LiepinService liepinService,
            Job51Service job51Service,
            WpinService wpinService
    ) {
        this.bossService = bossService;
        this.zhilianService = zhilianService;
        this.liepinService = liepinService;
        this.job51Service = job51Service;
        this.wpinService = wpinService;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CleanupSampleJob {
        private Long id;
        private String jobName;
        private String companyName;
        private String salary;
        private String location;
        private LocalDateTime lastSeenAt;
        private long daysUnseen;
        /** RESCANNED_MISSED / STOPPED_SOURCE / NO_RECENT_SCAN */
        private String staleReason;
        private String staleReasonLabel;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CleanupPreviewResponse {
        private boolean success;
        private String platform;
        private int olderThanDays;
        private int unseenWarnDays;
        private int unseenDemoteDays;
        private Long trackId;
        private boolean excludeDelivered;
        private boolean excludeTracked;
        private boolean excludeStarred;
        private boolean includeStoppedSources;
        private int totalActiveCount;
        /** 模式 B（本地软收起）当前条件命中的岗位数（严格排除 NO_RECENT_SCAN，默认不含 STOPPED_SOURCE） */
        private int matchedCount;
        /** 同搜索词/推荐流后续复扫过但未再命中的数量 */
        private int rescannedMissedCount;
        /** 原搜索词已停扫或来自寻岗/收藏等非定时来源的数量 */
        private int stoppedSourceCount;
        /** 最近一轮扫描日仍健在、仅因之后未再扫描而超过 N 天的数量（情况 4 保护数） */
        private int seenOnLatestScanCount;
        /** 模式 A（实测原页核验）可核验候选总数（所有超 N 天且未触发保护跳过的在招岗，按最久未见优先） */
        private int verifiableCount;
        /** 模式 A 单次核验上限与今日剩余详情配额 */
        private int verifyBatchLimit;
        private int verifyDailyLimit;
        private int verifyDailyUsed;
        private int verifyDailyRemaining;
        private boolean unrestrictedLimits;
        private int protectedTotalCount;
        private int protectedDeliveredCount;
        private int protectedTrackedCount;
        private int protectedStarredCount;
        private int alreadyClosedCount;
        private int alreadyStaleArchivedCount;
        private int alreadyIgnoredCount;
        private LocalDateTime latestPlatformSeenAt;
        private Long daysSinceLastScan;
        /** 情况 4 门禁：当平台久未扫描且无「复扫未命中」岗时，阻断模式 B 盲目整库收起 */
        private boolean scanStaleBlocked;
        private String scanStaleWarningMessage;
        /** 模式 B（本地软收起）优先展示的岗位示例（与实际批量收起候选一致） */
        private List<CleanupSampleJob> sampleJobs;
        /** 模式 A（联网实测核验）优先展示的岗位示例（与 selectCandidatesForLiveVerify 候选集合及排序完全一致） */
        private List<CleanupSampleJob> verifySampleJobs;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class BatchObservationStatusRequest {
        /** IDS（勾选批量操作）、STALE_UNSEEN（模式 B 本地软收起久未出现岗）或 RESTORE_STATES（精确撤销回滚） */
        private String mode;
        /** 目标状态：CLOSED_CONFIRMED（手动确认停招 user_archived=1）/ STALE_ARCHIVED（久未见软收起 user_archived=2）/ IGNORED / ACTIVE（恢复） */
        private String status;
        /** mode=IDS 时的目标岗位 ID 列表 */
        private List<Long> ids;
        /** mode=RESTORE_STATES 时的精确变更前状态快照列表 */
        private List<SqlPlatformTableHelper.PriorObservationState> restoreStates;
        /** mode=STALE_UNSEEN 时的未出现天数阈值（1~180，默认取当前偏好 unseenWarnDays） */
        private Integer olderThanDays;
        /** 可选：仅限定某个求职岗位方向 */
        private Long trackId;
        /** 默认 true：自动跳过已投递岗位 */
        private Boolean excludeDelivered;
        /** 默认 true：自动跳过跟进中 / 面试 / Offer 岗位 */
        private Boolean excludeTracked;
        /** 默认 true：自动跳过星标 / 平台收藏岗位 */
        private Boolean excludeStarred;
        /** 默认 false：是否一并包含「原搜索词已停扫 / 寻岗或收藏来源」的久未见岗位（情况 3） */
        private Boolean includeStoppedSources;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BatchObservationStatusResponse {
        private boolean success;
        private String platform;
        private String mode;
        private String status;
        private int affectedCount;
        private List<Long> affectedIds;
        /** 本次实际变更记录的变更前精确状态快照，用于「撤销」按原状态回滚 */
        private List<SqlPlatformTableHelper.PriorObservationState> previousStates;
        private int protectedSkippedCount;
        private String message;
    }

    public record QuotaSnapshot(int batchLimit, int dailyLimit, int dailyUsed, int dailyRemaining, boolean unrestricted) {}

    public QuotaSnapshot resolveVerifyQuota(String rawPlatform) {
        String normPlatform = ScoringModels.normalizePlatform(rawPlatform);
        boolean unrestricted = CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled();
        if (ScoringModels.PLATFORM_SOE.equals(normPlatform)) {
            return new QuotaSnapshot(500, 500, 0, 500, unrestricted);
        }
        int dailyLimit = 150;
        int dailyUsed = 0;
        switch (normPlatform) {
            case ScoringModels.PLATFORM_BOSS -> {
                if (bossService != null) {
                    BossConfigEntity cfg = bossService.getFirstConfig();
                    dailyLimit = CollectionLimitPolicy.clampDailyDetailLimit(
                            cfg != null ? cfg.getMonitorDailyDetailLimit() : null, false);
                    dailyUsed = Math.max(0, bossService.detailAttempts(LocalDate.now()));
                }
            }
            case ScoringModels.PLATFORM_ZHILIAN -> {
                if (zhilianService != null) {
                    ZhilianConfigEntity cfg = zhilianService.getFirstConfig();
                    dailyLimit = CollectionLimitPolicy.clampDailyDetailLimit(
                            cfg != null ? cfg.getMonitorDailyDetailLimit() : null, true);
                    dailyUsed = (int) Math.max(0L, zhilianService.countTodayDetailFetches());
                }
            }
            case ScoringModels.PLATFORM_LIEPIN -> {
                if (liepinService != null) {
                    LiepinConfigEntity cfg = liepinService.getFirstConfig();
                    dailyLimit = CollectionLimitPolicy.clampDailyDetailLimit(
                            cfg != null ? cfg.getMonitorDailyDetailLimit() : null, true);
                    dailyUsed = (int) Math.max(0L, liepinService.countTodayDetailFetches());
                }
            }
            case ScoringModels.PLATFORM_JOB51 -> {
                if (job51Service != null) {
                    Job51ConfigEntity cfg = job51Service.getFirstConfig();
                    dailyLimit = CollectionLimitPolicy.clampDailyDetailLimit(
                            cfg != null ? cfg.getMonitorDailyDetailLimit() : null, true);
                    dailyUsed = (int) Math.max(0L, job51Service.countTodayDetailFetches());
                }
            }
            case ScoringModels.PLATFORM_WPIN -> {
                if (wpinService != null) {
                    WpinModels.WpinConfigDto cfg = wpinService.getConfig();
                    dailyLimit = cfg != null ? Math.max(0, cfg.getDailyDetailBudget()) : 150;
                    dailyUsed = cfg != null ? Math.max(0, cfg.getDailyDetailUsed()) : 0;
                }
            }
            case ScoringModels.PLATFORM_GXRC -> {
                if (gxrcService != null) {
                    com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto cfg = gxrcService.getConfig();
                    dailyLimit = cfg != null ? Math.max(0, cfg.getDailyDetailBudget()) : 150;
                    dailyUsed = cfg != null ? Math.max(0, cfg.getDailyDetailUsed()) : 0;
                }
            }
            default -> {
            }
        }
        int remaining = Math.max(0, dailyLimit - dailyUsed);
        int batchLimit = unrestricted ? Math.max(DEFAULT_VERIFY_BATCH_LIMIT, Math.min(500, Math.max(remaining, DEFAULT_VERIFY_BATCH_LIMIT)))
                : DEFAULT_VERIFY_BATCH_LIMIT;
        return new QuotaSnapshot(batchLimit, dailyLimit, dailyUsed, remaining, unrestricted);
    }

    public boolean reserveVerifyDetailAttempt(String rawPlatform, int dailyLimit) {
        String normPlatform = ScoringModels.normalizePlatform(rawPlatform);
        if (ScoringModels.PLATFORM_SOE.equals(normPlatform)) return true;
        return switch (normPlatform) {
            case ScoringModels.PLATFORM_BOSS -> bossService == null || bossService.reserveDetailAttempt(LocalDate.now(), dailyLimit);
            case ScoringModels.PLATFORM_ZHILIAN -> zhilianService == null || zhilianService.reserveDetailAttempt(dailyLimit);
            case ScoringModels.PLATFORM_LIEPIN -> liepinService == null || liepinService.reserveDetailAttempt(dailyLimit);
            case ScoringModels.PLATFORM_JOB51 -> job51Service == null || job51Service.reserveDetailAttempt(dailyLimit);
            case ScoringModels.PLATFORM_WPIN -> wpinService == null || wpinService.reserveDetailAttempt(dailyLimit);
            case ScoringModels.PLATFORM_GXRC -> gxrcService == null || gxrcService.reserveDetailAttempt(dailyLimit);
            default -> true;
        };
    }

    /**
     * 预览某平台「清理/核验久未出现岗位」的 4 情况精准分布、保护跳过数、配额与示例明细。
     */
    public CleanupPreviewResponse previewStaleCleanup(
            String platform,
            Integer olderThanDays,
            Long trackId,
            boolean excludeDelivered,
            boolean excludeTracked,
            boolean excludeStarred,
            boolean includeStoppedSources
    ) {
        return previewStaleCleanup(
                platform, olderThanDays, trackId, excludeDelivered, excludeTracked, excludeStarred,
                includeStoppedSources, LocalDateTime.now()
        );
    }

    public CleanupPreviewResponse previewStaleCleanup(
            String platform,
            Integer olderThanDays,
            Long trackId,
            boolean excludeDelivered,
            boolean excludeTracked,
            boolean excludeStarred,
            boolean includeStoppedSources,
            LocalDateTime now
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        StaleEvaluation eval = evaluateStaleCandidates(
                normPlatform, olderThanDays, trackId, excludeDelivered, excludeTracked, excludeStarred,
                includeStoppedSources, refNow
        );
        QuotaSnapshot quota = resolveVerifyQuota(normPlatform);

        // 分别复用模式 B（本地收起）与模式 A（联网实测核验）各自的候选集合，保持与真实执行名单完全一致
        List<CleanupSampleJob> foldSamples = buildPreviewSamples(eval.modeBMatchedEntries(), eval.safeDays(), refNow);
        List<CleanupSampleJob> verifySamples = buildPreviewSamples(eval.verifiableEntries(), eval.safeDays(), refNow);

        boolean scanStaleBlocked = false;
        String scanStaleWarningMessage = null;
        if (eval.daysSinceLastScan() != null && eval.daysSinceLastScan() >= eval.safeDays()
                && eval.rescannedMissedCount() == 0 && eval.seenOnLatestScanCount() > 0) {
            scanStaleBlocked = true;
            scanStaleWarningMessage = "该平台最近一次扫描距今已有 " + eval.daysSinceLastScan()
                    + " 天，之后未执行过新扫描，其中 " + eval.seenOnLatestScanCount()
                    + " 个岗位在最近那轮扫描中仍正常出现。建议先跑一次「增量快扫」刷新在招状态，或直接用「实测核验原页」查验。";
        } else if (eval.totalActiveCount() >= 3
                && eval.modeBMatchedEntries().size() == eval.totalActiveCount()
                && eval.protectedTotalCount() == 0) {
            scanStaleWarningMessage = "当前条件将收起范围内全部 " + eval.modeBMatchedEntries().size()
                    + " 个在招岗位；建议先确认近期是否已扫描，或适当调大天数。";
        }

        return CleanupPreviewResponse.builder()
                .success(true)
                .platform(normPlatform)
                .olderThanDays(eval.safeDays())
                .unseenWarnDays(eval.warnDays())
                .unseenDemoteDays(eval.demoteDays())
                .trackId(eval.requestedTrackId())
                .excludeDelivered(excludeDelivered)
                .excludeTracked(excludeTracked)
                .excludeStarred(excludeStarred)
                .includeStoppedSources(includeStoppedSources)
                .totalActiveCount(eval.totalActiveCount())
                .matchedCount(eval.modeBMatchedEntries().size())
                .rescannedMissedCount(eval.rescannedMissedCount())
                .stoppedSourceCount(eval.stoppedSourceCount())
                .seenOnLatestScanCount(eval.seenOnLatestScanCount())
                .verifiableCount(eval.verifiableEntries().size())
                .verifyBatchLimit(quota.batchLimit())
                .verifyDailyLimit(quota.dailyLimit())
                .verifyDailyUsed(quota.dailyUsed())
                .verifyDailyRemaining(quota.dailyRemaining())
                .unrestrictedLimits(quota.unrestricted())
                .protectedTotalCount(eval.protectedTotalCount())
                .protectedDeliveredCount(eval.protectedDeliveredCount())
                .protectedTrackedCount(eval.protectedTrackedCount())
                .protectedStarredCount(eval.protectedStarredCount())
                .alreadyClosedCount(eval.alreadyClosedCount())
                .alreadyStaleArchivedCount(eval.alreadyStaleArchivedCount())
                .alreadyIgnoredCount(eval.alreadyIgnoredCount())
                .latestPlatformSeenAt(eval.latestPlatformSeenAt())
                .daysSinceLastScan(eval.daysSinceLastScan())
                .scanStaleBlocked(scanStaleBlocked)
                .scanStaleWarningMessage(scanStaleWarningMessage)
                .sampleJobs(foldSamples)
                .verifySampleJobs(verifySamples)
                .build();
    }

    private static List<CleanupSampleJob> buildPreviewSamples(
            List<CandidateEntry> source, int safeDays, LocalDateTime refNow
    ) {
        if (source == null || source.isEmpty()) return List.of();
        return source.stream()
                .sorted(Comparator
                        .comparingInt((CandidateEntry c) -> reasonPriority(c.reason()))
                        .thenComparing(CandidateEntry::effectiveSeenAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(MAX_PREVIEW_SAMPLES)
                .map(c -> {
                    BossJobDataEntity j = c.job();
                    long days = c.effectiveSeenAt() != null
                            ? Math.max(1L, Duration.between(c.effectiveSeenAt(), refNow).toDays())
                            : safeDays;
                    return CleanupSampleJob.builder()
                            .id(j.getId())
                            .jobName(j.getJobName())
                            .companyName(j.getCompanyName())
                            .salary(j.getSalary())
                            .location(j.getLocation())
                            .lastSeenAt(c.effectiveSeenAt())
                            .daysUnseen(days)
                            .staleReason(c.reason())
                            .staleReasonLabel(c.reasonLabel())
                            .build();
                })
                .toList();
    }

    /**
     * 供模式 A（实测核验原页）按最久未出现优先挑选候选岗位（优先「复扫未再命中」，再按需包含其他久未见岗位）。
     */
    public List<BossJobDataEntity> selectCandidatesForLiveVerify(
            String platform,
            Integer olderThanDays,
            Long trackId,
            boolean excludeDelivered,
            boolean excludeTracked,
            boolean excludeStarred,
            boolean includeStoppedSources,
            int maxCount,
            LocalDateTime now
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        StaleEvaluation eval = evaluateStaleCandidates(
                normPlatform, olderThanDays, trackId, excludeDelivered, excludeTracked, excludeStarred,
                includeStoppedSources, refNow
        );
        int limit = Math.max(1, maxCount);
        return eval.verifiableEntries().stream()
                .filter(c -> includeStoppedSources || !REASON_STOPPED_SOURCE.equals(c.reason()))
                .sorted(Comparator
                        .comparingInt((CandidateEntry c) -> reasonPriority(c.reason()))
                        .thenComparing(CandidateEntry::effectiveSeenAt, Comparator.nullsLast(Comparator.naturalOrder())))
                .limit(limit)
                .map(CandidateEntry::job)
                .toList();
    }

    private static int reasonPriority(String reason) {
        if (REASON_RESCANNED_MISSED.equals(reason)) return 0;
        if (REASON_NO_RECENT_SCAN.equals(reason)) return 1;
        return 2;
    }

    /**
     * 批量执行岗位软归档（手动确认停招 user_archived=1 / 久未见软收起 user_archived=2）/ 忽略 / 恢复。
     */
    public BatchObservationStatusResponse executeBatchStatusUpdate(
            String platform,
            BatchObservationStatusRequest req
    ) {
        return executeBatchStatusUpdate(platform, req, LocalDateTime.now());
    }

    public BatchObservationStatusResponse executeBatchStatusUpdate(
            String platform,
            BatchObservationStatusRequest req,
            LocalDateTime now
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        String mode = req != null && req.getMode() != null && !req.getMode().isBlank()
                ? req.getMode().trim().toUpperCase(Locale.ROOT)
                : MODE_IDS;
        if (!MODE_IDS.equals(mode) && !MODE_STALE_UNSEEN.equals(mode) && !MODE_RESTORE_STATES.equals(mode)) {
            throw new IllegalArgumentException("不支持的批量操作模式：" + mode);
        }

        PlatformJobAdapter adapter = adapterRegistry.getRequired(normPlatform);

        if (MODE_RESTORE_STATES.equals(mode)) {
            List<SqlPlatformTableHelper.PriorObservationState> restoreStates =
                    req != null && req.getRestoreStates() != null ? req.getRestoreStates() : List.of();
            if (restoreStates.isEmpty()) {
                return BatchObservationStatusResponse.builder()
                        .success(true)
                        .platform(normPlatform)
                        .mode(mode)
                        .status("RESTORED")
                        .affectedCount(0)
                        .affectedIds(List.of())
                        .previousStates(List.of())
                        .protectedSkippedCount(0)
                        .message("没有可撤销的岗位状态记录")
                        .build();
            }
            List<Long> restoredIds = adapter.restoreObservationStates(restoreStates);
            if (!restoredIds.isEmpty()) {
                if (pendingQueueCountService != null) {
                    pendingQueueCountService.invalidate(normPlatform);
                }
                rescoreAffectedCompanies(normPlatform, restoredIds, Map.of());
            }
            return BatchObservationStatusResponse.builder()
                    .success(true)
                    .platform(normPlatform)
                    .mode(mode)
                    .status("RESTORED")
                    .affectedCount(restoredIds.size())
                    .affectedIds(restoredIds)
                    .previousStates(List.of())
                    .protectedSkippedCount(0)
                    .message(restoredIds.isEmpty()
                            ? "未恢复任何岗位状态"
                            : "已按原状态撤销恢复 " + restoredIds.size() + " 个岗位")
                    .build();
        }

        // 模式 B（按天数本地收起）默认强制走诚实的 STALE_ARCHIVED（user_archived=2），绝不冒充平台已停招
        String requestedStatus = MODE_STALE_UNSEEN.equals(mode)
                ? BossService.OBS_STALE_ARCHIVED
                : (req != null && req.getStatus() != null ? req.getStatus().trim().toUpperCase(Locale.ROOT) : "");
        if (!BossService.OBS_ACTIVE.equals(requestedStatus)
                && !BossService.OBS_IGNORED.equals(requestedStatus)
                && !BossService.OBS_CLOSED_CONFIRMED.equals(requestedStatus)
                && !BossService.OBS_STALE_ARCHIVED.equals(requestedStatus)) {
            throw new IllegalArgumentException("无效的目标状态：" + requestedStatus);
        }

        List<Long> targetRowIds;
        int protectedSkippedCount = 0;
        int effectiveDays = 0;
        int logicalMatchedCount = 0;
        Map<Long, BossJobDataEntity> jobById = new LinkedHashMap<>();

        if (MODE_STALE_UNSEEN.equals(mode)) {
            boolean excludeDelivered = req == null || req.getExcludeDelivered() == null || Boolean.TRUE.equals(req.getExcludeDelivered());
            boolean excludeTracked = req == null || req.getExcludeTracked() == null || Boolean.TRUE.equals(req.getExcludeTracked());
            boolean excludeStarred = req == null || req.getExcludeStarred() == null || Boolean.TRUE.equals(req.getExcludeStarred());
            boolean includeStoppedSources = req != null && Boolean.TRUE.equals(req.getIncludeStoppedSources());
            StaleEvaluation eval = evaluateStaleCandidates(
                    normPlatform,
                    req != null ? req.getOlderThanDays() : null,
                    req != null ? req.getTrackId() : null,
                    excludeDelivered,
                    excludeTracked,
                    excludeStarred,
                    includeStoppedSources,
                    refNow
            );
            effectiveDays = eval.safeDays();
            protectedSkippedCount = eval.protectedTotalCount();
            if (eval.daysSinceLastScan() != null && eval.daysSinceLastScan() >= eval.safeDays()
                    && eval.rescannedMissedCount() == 0 && eval.seenOnLatestScanCount() > 0
                    && eval.modeBMatchedEntries().isEmpty()) {
                return BatchObservationStatusResponse.builder()
                        .success(true)
                        .platform(normPlatform)
                        .mode(mode)
                        .status(requestedStatus)
                        .affectedCount(0)
                        .affectedIds(List.of())
                        .protectedSkippedCount(protectedSkippedCount)
                        .message("该平台最近一次扫描距今已有 " + eval.daysSinceLastScan()
                                + " 天，未执行新扫描，已拦截盲目收起；请先快扫刷新在招状态，或使用「实测核验原页」。")
                        .build();
            }
            targetRowIds = eval.modeBMatchedRowIds();
            logicalMatchedCount = eval.modeBMatchedEntries().size();
            for (CandidateEntry entry : eval.modeBMatchedEntries()) {
                if (entry.job().getId() != null) jobById.put(entry.job().getId(), entry.job());
            }
        } else {
            List<Long> rawIds = req != null && req.getIds() != null ? req.getIds() : List.of();
            Set<Long> dedup = new LinkedHashSet<>();
            for (Long id : rawIds) {
                if (id != null && id > 0) dedup.add(id);
            }
            targetRowIds = new ArrayList<>(dedup);
        }

        if (targetRowIds.isEmpty()) {
            String emptyMsg = MODE_STALE_UNSEEN.equals(mode)
                    ? (protectedSkippedCount > 0
                            ? "当前没有需要收起的岗位（已自动保留 " + protectedSkippedCount + " 个已投递/跟进/星标岗位）"
                            : "当前没有符合「超过 " + effectiveDays + " 天未再命中」条件的岗位")
                    : "没有可更新的岗位";
            return BatchObservationStatusResponse.builder()
                    .success(true)
                    .platform(normPlatform)
                    .mode(mode)
                    .status(requestedStatus)
                    .affectedCount(0)
                    .affectedIds(List.of())
                    .protectedSkippedCount(protectedSkippedCount)
                    .message(emptyMsg)
                    .build();
        }

        SqlPlatformTableHelper.BatchObservationResult batchResult =
                adapter.batchUpdateObservationStatusDetailed(targetRowIds, requestedStatus);
        List<Long> updatedIds = batchResult != null && batchResult.updatedIds() != null
                ? batchResult.updatedIds() : List.of();
        List<SqlPlatformTableHelper.PriorObservationState> previousStates =
                batchResult != null && batchResult.previousStates() != null
                        ? batchResult.previousStates() : List.of();
        int displayCount = updatedIds.size();
        if (MODE_STALE_UNSEEN.equals(mode) && logicalMatchedCount > 0 && updatedIds.size() >= logicalMatchedCount) {
            Set<Long> updatedSet = new HashSet<>(updatedIds);
            long distinctLogical = jobById.keySet().stream().filter(updatedSet::contains).count();
            if (distinctLogical > 0) {
                displayCount = (int) distinctLogical;
            }
        }

        if (!updatedIds.isEmpty()) {
            if (pendingQueueCountService != null) {
                pendingQueueCountService.invalidate(normPlatform);
            }
            try {
                List<BossJobDataEntity> affectedJobs = new ArrayList<>();
                for (Long id : updatedIds) {
                    BossJobDataEntity view = jobById.get(id);
                    if (view == null) {
                        view = adapterRegistry.getScoringViewById(normPlatform, id);
                    }
                    if (view != null) {
                        affectedJobs.add(view);
                    }
                }
                // 仅手动确认停招（CLOSED_CONFIRMED / user_archived=1）写停招日志；模式 B 软收起不冒充已停招
                if (BossService.OBS_CLOSED_CONFIRMED.equals(requestedStatus)
                        && jobChangeLogService != null
                        && !affectedJobs.isEmpty()) {
                    jobChangeLogService.recordManualLifecycleChangesBatch(
                            normPlatform,
                            affectedJobs,
                            JobChangeLogService.TYPE_CLOSED,
                            "招聘中",
                            "已停招（手动归档）",
                            "用户批量标记该岗位已停止招聘（手动归档，后续复扫跳过详情点击）"
                    );
                }
                rescoreAffectedCompanies(normPlatform, updatedIds, jobById);
            } catch (Exception e) {
                log.debug("批量更新岗位观测状态后的派生同步失败（忽略）: {}", e.getMessage());
            }
        }

        String message = buildBatchMessage(mode, requestedStatus, displayCount, protectedSkippedCount, effectiveDays);
        return BatchObservationStatusResponse.builder()
                .success(true)
                .platform(normPlatform)
                .mode(mode)
                .status(requestedStatus)
                .affectedCount(displayCount)
                .affectedIds(updatedIds)
                .previousStates(previousStates)
                .protectedSkippedCount(protectedSkippedCount)
                .message(message)
                .build();
    }

    private void rescoreAffectedCompanies(String normPlatform, List<Long> affectedIds, Map<Long, BossJobDataEntity> knownViews) {
        if (preScreenScoringService == null || preferenceProfileService == null || affectedIds == null || affectedIds.isEmpty()) {
            return;
        }
        try {
            Set<String> affectedCompanies = new LinkedHashSet<>();
            for (Long id : affectedIds) {
                BossJobDataEntity view = knownViews != null ? knownViews.get(id) : null;
                if (view == null) {
                    view = adapterRegistry.getScoringViewById(normPlatform, id);
                }
                if (view != null && view.getCompanyName() != null && !view.getCompanyName().isBlank()) {
                    affectedCompanies.add(view.getCompanyName().trim());
                }
            }
            if (affectedCompanies.isEmpty()) return;
            ScoringModels.PreferenceProfileDto profile = preferenceProfileService.getOrCreateActiveProfile();
            preScreenScoringService.rescoreCompaniesJobsAllTracks(normPlatform, affectedCompanies, profile);
        } catch (Exception e) {
            log.debug("批量更新后跨方向重评公司岗位失败（忽略）: {}", e.getMessage());
        }
    }

    private String buildBatchMessage(
            String mode, String status, int affectedCount, int protectedSkippedCount, int effectiveDays
    ) {
        if (affectedCount == 0) {
            if (BossService.OBS_ACTIVE.equals(status)) {
                return "所选岗位均为平台客观停招或当前已在招，无需恢复";
            }
            if (BossService.OBS_CLOSED_CONFIRMED.equals(status)) {
                return "所选岗位均已处于停招或归档状态";
            }
            if (BossService.OBS_STALE_ARCHIVED.equals(status)) {
                return "当前没有需要收起的久未出现岗位";
            }
            return "所选岗位均已忽略或停招";
        }
        if (MODE_STALE_UNSEEN.equals(mode) || BossService.OBS_STALE_ARCHIVED.equals(status)) {
            String base = "已软收起 " + affectedCount + " 个超过 " + effectiveDays
                    + " 天未再出现的岗位（未标为停招，后续扫描再翻出将自动恢复在招）";
            return protectedSkippedCount > 0
                    ? base + "，已自动保留 " + protectedSkippedCount + " 个已投递/跟进/星标岗位"
                    : base;
        }
        if (BossService.OBS_CLOSED_CONFIRMED.equals(status)) {
            return "已手动归档 " + affectedCount + " 个停招岗位，后续扫描仍会识别为老岗不重复打扰";
        }
        if (BossService.OBS_IGNORED.equals(status)) {
            return "已批量忽略 " + affectedCount + " 个岗位";
        }
        return "已恢复 " + affectedCount + " 个岗位到推荐池";
    }

    private record CandidateEntry(
            BossJobDataEntity job,
            LocalDateTime effectiveSeenAt,
            String reason,
            String reasonLabel
    ) {}

    private record StaleEvaluation(
            int safeDays,
            int warnDays,
            int demoteDays,
            Long requestedTrackId,
            int totalActiveCount,
            int alreadyClosedCount,
            int alreadyStaleArchivedCount,
            int alreadyIgnoredCount,
            int protectedTotalCount,
            int protectedDeliveredCount,
            int protectedTrackedCount,
            int protectedStarredCount,
            int rescannedMissedCount,
            int stoppedSourceCount,
            int seenOnLatestScanCount,
            LocalDateTime latestPlatformSeenAt,
            Long daysSinceLastScan,
            List<CandidateEntry> modeBMatchedEntries,
            List<Long> modeBMatchedRowIds,
            List<CandidateEntry> verifiableEntries
    ) {}

    private StaleEvaluation evaluateStaleCandidates(
            String normPlatform,
            Integer olderThanDays,
            Long trackId,
            boolean excludeDelivered,
            boolean excludeTracked,
            boolean excludeStarred,
            boolean includeStoppedSources,
            LocalDateTime refNow
    ) {
        Long requestedTrackId = (trackId != null && trackId > 0) ? trackId : null;
        ScoringModels.PreferenceProfileDto profile = null;
        if (requestedTrackId != null && jobTrackService != null) {
            profile = jobTrackService.getProfileForTrack(requestedTrackId);
        }
        if (profile == null && preferenceProfileService != null) {
            profile = preferenceProfileService.getOrCreateActiveProfile();
        }
        int warnDays = profile != null && profile.getUnseenWarnDays() != null && profile.getUnseenWarnDays() > 0
                ? profile.getUnseenWarnDays() : 7;
        int demoteDays = profile != null && profile.getUnseenDemoteDays() != null && profile.getUnseenDemoteDays() > 0
                ? profile.getUnseenDemoteDays() : 14;
        int rawDays = (olderThanDays != null && olderThanDays > 0) ? olderThanDays : warnDays;
        int safeDays = Math.max(MIN_DAYS, Math.min(MAX_DAYS, rawDays));
        LocalDateTime cutoff = refNow.minusDays(safeDays);

        List<BossJobDataEntity> allRawViews = adapterRegistry.listScoringViews(normPlatform);
        long defaultTrackId = jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : JobTrackModels.DEFAULT_TRACK_ID;
        Map<Long, List<String>> trackKeywords = jobTrackService != null
                ? jobTrackService.trackKeywordsById() : Map.of();

        // 统计全平台、各来源类型、各搜索词的最近扫描时间（精准区分情况 3 与情况 4）
        LocalDateTime latestPlatformSeenAt = null;
        Map<String, LocalDateTime> latestBySourceType = new HashMap<>();
        Map<String, LocalDateTime> latestByKeyword = new HashMap<>();
        Map<String, List<Long>> activeRowIdsByKey = new LinkedHashMap<>();

        for (BossJobDataEntity raw : allRawViews) {
            if (raw == null) continue;
            // 仅使用真实列表扫描时间 last_seen_at 统计平台/来源/关键词的最近复扫时间，绝不受单岗详情核验影响
            LocalDateTime listSeenAt = resolveListScanSeenAt(raw);
            if (listSeenAt != null) {
                if (latestPlatformSeenAt == null || listSeenAt.isAfter(latestPlatformSeenAt)) {
                    latestPlatformSeenAt = listSeenAt;
                }
                String st = CanonicalJob.normalizeSourceType(raw.getSourceType());
                latestBySourceType.merge(st, listSeenAt, (a, b) -> b.isAfter(a) ? b : a);
                for (String kw : BossService.parseSearchKeywords(raw.getSearchKeywords())) {
                    String normKw = kw.trim().toLowerCase(Locale.ROOT);
                    if (!normKw.isEmpty()) {
                        latestByKeyword.merge(normKw, listSeenAt, (a, b) -> b.isAfter(a) ? b : a);
                    }
                }
            }
            if (!BossService.isPlatformClosed(raw) && !BossService.isUserIgnored(raw) && raw.getId() != null) {
                String jk = BossService.buildBossJobKey(raw);
                if (!jk.isBlank()) {
                    activeRowIdsByKey.computeIfAbsent(jk, k -> new ArrayList<>()).add(raw.getId());
                }
            }
        }
        Long daysSinceLastScan = latestPlatformSeenAt != null
                ? Math.max(0L, Duration.between(latestPlatformSeenAt, refNow).toDays())
                : null;

        List<BossJobDataEntity> deduped = MarketInsightService.deduplicateByJobKey(allRawViews);
        List<BossJobDataEntity> scopedJobs = requestedTrackId != null
                ? deduped.stream()
                        .filter(job -> JobTrackService.matchingTrackIds(job, defaultTrackId, trackKeywords)
                                .contains(requestedTrackId))
                        .toList()
                : deduped;

        Map<String, Phase3Models.ApplicationTrackerDto> trackerMap = applicationTrackerService != null
                ? applicationTrackerService.loadTrackerMap(normPlatform) : Collections.emptyMap();
        Map<String, LocalDateTime> starredMap = starredJobService != null
                ? starredJobService.loadStarredTimeMap(normPlatform) : Collections.emptyMap();

        int totalActiveCount = 0;
        int alreadyClosedCount = 0;
        int alreadyStaleArchivedCount = 0;
        int alreadyIgnoredCount = 0;
        int protectedTotalCount = 0;
        int protectedDeliveredCount = 0;
        int protectedTrackedCount = 0;
        int protectedStarredCount = 0;
        int rescannedMissedCount = 0;
        int stoppedSourceCount = 0;
        int seenOnLatestScanCount = 0;

        List<CandidateEntry> modeBMatched = new ArrayList<>();
        Set<Long> modeBRowIds = new LinkedHashSet<>();
        List<CandidateEntry> verifiableEntries = new ArrayList<>();

        for (BossJobDataEntity job : scopedJobs) {
            if (job == null) continue;
            if (BossService.isStaleArchived(job) && !BossService.isObjectivePlatformClosed(job)) {
                alreadyStaleArchivedCount++;
                continue;
            }
            if (BossService.isPlatformClosed(job)) {
                alreadyClosedCount++;
                continue;
            }
            if (BossService.isUserIgnored(job)) {
                alreadyIgnoredCount++;
                continue;
            }
            totalActiveCount++;

            // 判断单个岗位自身是否“久未见”时，同时认列表扫描时间与单岗实测核验时间（max(last_seen_at, last_detail_fetched_at)）
            LocalDateTime effectiveSeenAt = resolveJobFreshnessAt(job);
            if (effectiveSeenAt == null || !effectiveSeenAt.isBefore(cutoff)) {
                continue;
            }

            String jobKey = BossService.buildBossJobKey(job);
            boolean isDelivered = PlatformJobAdapter.isDeliveredStatus(job.getDeliveryStatus());
            boolean isTracked = isProtectedTracker(trackerMap.get(jobKey));
            boolean isStarred = starredJobService != null
                    ? starredMap.containsKey(jobKey)
                    : CanonicalJob.isPlatformFavorite(job.getIsPlatformFavorite(), job.getSourceType());

            boolean skipDelivered = excludeDelivered && isDelivered;
            boolean skipTracked = excludeTracked && isTracked;
            boolean skipStarred = excludeStarred && isStarred;
            if (skipDelivered || skipTracked || skipStarred) {
                protectedTotalCount++;
                if (skipDelivered) protectedDeliveredCount++;
                if (skipTracked) protectedTrackedCount++;
                if (skipStarred) protectedStarredCount++;
                continue;
            }

            ReasonClassification classified = classifyStaleReason(
                    job, effectiveSeenAt, latestPlatformSeenAt, latestBySourceType, latestByKeyword
            );
            CandidateEntry entry = new CandidateEntry(job, effectiveSeenAt, classified.reason(), classified.label());
            if (includeStoppedSources || !REASON_STOPPED_SOURCE.equals(classified.reason())) {
                verifiableEntries.add(entry);
            }

            if (REASON_NO_RECENT_SCAN.equals(classified.reason())) {
                seenOnLatestScanCount++;
                continue;
            }
            if (REASON_RESCANNED_MISSED.equals(classified.reason())) {
                rescannedMissedCount++;
                modeBMatched.add(entry);
                collectRowIds(modeBRowIds, jobKey, job, activeRowIdsByKey);
            } else {
                stoppedSourceCount++;
                if (includeStoppedSources) {
                    modeBMatched.add(entry);
                    collectRowIds(modeBRowIds, jobKey, job, activeRowIdsByKey);
                }
            }
        }

        return new StaleEvaluation(
                safeDays,
                warnDays,
                demoteDays,
                requestedTrackId,
                totalActiveCount,
                alreadyClosedCount,
                alreadyStaleArchivedCount,
                alreadyIgnoredCount,
                protectedTotalCount,
                protectedDeliveredCount,
                protectedTrackedCount,
                protectedStarredCount,
                rescannedMissedCount,
                stoppedSourceCount,
                seenOnLatestScanCount,
                latestPlatformSeenAt,
                daysSinceLastScan,
                modeBMatched,
                new ArrayList<>(modeBRowIds),
                verifiableEntries
        );
    }

    private record ReasonClassification(String reason, String label) {}

    private static ReasonClassification classifyStaleReason(
            BossJobDataEntity job,
            LocalDateTime effectiveSeenAt,
            LocalDateTime latestPlatformSeenAt,
            Map<String, LocalDateTime> latestBySourceType,
            Map<String, LocalDateTime> latestByKeyword
    ) {
        String sourceType = CanonicalJob.normalizeSourceType(job.getSourceType());
        // 情况 3a（优先于平台扫描窗口）：主动寻岗与平台收藏天然不参与定时复扫，即便落盘当天碰巧有平台扫描也应归类为非定时来源
        if (CanonicalJob.SOURCE_TARGETED_SEARCH.equals(sourceType)) {
            return new ReasonClassification(REASON_STOPPED_SOURCE, "来自主动寻岗（非定时复扫来源）");
        }
        if (CanonicalJob.SOURCE_PLATFORM_FAVORITE.equals(sourceType)) {
            return new ReasonClassification(REASON_STOPPED_SOURCE, "来自平台收藏（非定时复扫来源）");
        }

        // 情况 4：该岗位在平台最近一次扫描日（24 小时窗口内）仍正常出现，只是之后用户没再开软件扫描
        if (latestPlatformSeenAt != null && !effectiveSeenAt.isBefore(latestPlatformSeenAt.minusHours(RESCAN_CONFIRM_GAP_HOURS))) {
            return new ReasonClassification(REASON_NO_RECENT_SCAN, "最近一次扫描仍出现（之后未再扫）");
        }

        LocalDateTime confirmAfter = effectiveSeenAt.plusHours(RESCAN_CONFIRM_GAP_HOURS);

        // 情况 3b：平台自选期望推荐流 — 检查推荐流本身之后有没有再次被扫描过
        if (CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED.equals(sourceType)) {
            LocalDateTime latestExpect = latestBySourceType.get(CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED);
            if (latestExpect != null && latestExpect.isAfter(confirmAfter)) {
                return new ReasonClassification(REASON_RESCANNED_MISSED, "期望推荐流复扫未再命中");
            }
            return new ReasonClassification(REASON_STOPPED_SOURCE, "期望推荐流近期未再复扫");
        }

        // 情况 3c：关键词搜索 — 检查该岗位所属的任意搜索词之后是否再次被扫描过
        List<String> keywords = BossService.parseSearchKeywords(job.getSearchKeywords());
        if (!keywords.isEmpty()) {
            for (String kw : keywords) {
                LocalDateTime latestKw = latestByKeyword.get(kw.trim().toLowerCase(Locale.ROOT));
                if (latestKw != null && latestKw.isAfter(confirmAfter)) {
                    return new ReasonClassification(REASON_RESCANNED_MISSED, "同搜索词复扫未再命中");
                }
            }
            return new ReasonClassification(REASON_STOPPED_SOURCE, "原搜索词近期未再扫（可能已换词）");
        }

        // 无关键词标签（如央国企公告或早期历史记录）：平台后续确有新扫描且未命中
        if (latestPlatformSeenAt != null && latestPlatformSeenAt.isAfter(confirmAfter)) {
            return new ReasonClassification(REASON_RESCANNED_MISSED, "后续扫描未再命中");
        }
        return new ReasonClassification(REASON_NO_RECENT_SCAN, "最近一次扫描仍出现（之后未再扫）");
    }

    private static void collectRowIds(
            Set<Long> out, String jobKey, BossJobDataEntity job, Map<String, List<Long>> activeRowIdsByKey
    ) {
        List<Long> siblingIds = !jobKey.isBlank() ? activeRowIdsByKey.get(jobKey) : null;
        if (siblingIds != null && !siblingIds.isEmpty()) {
            out.addAll(siblingIds);
        } else if (job.getId() != null) {
            out.add(job.getId());
        }
    }

    private static LocalDateTime resolveListScanSeenAt(BossJobDataEntity job) {
        if (job == null) return null;
        if (job.getLastSeenAt() != null) return job.getLastSeenAt();
        if (job.getFirstSeenAt() != null) return job.getFirstSeenAt();
        return job.getCreatedAt();
    }

    private static LocalDateTime resolveJobFreshnessAt(BossJobDataEntity job) {
        if (job == null) return null;
        LocalDateTime latest = BossService.effectiveLatestObservationAt(job);
        if (latest != null) return latest;
        if (job.getFirstSeenAt() != null) return job.getFirstSeenAt();
        return job.getCreatedAt();
    }

    private static boolean isProtectedTracker(Phase3Models.ApplicationTrackerDto tracker) {
        if (tracker == null || tracker.getStage() == null || tracker.getStage().isBlank()) return false;
        String stage = tracker.getStage().trim().toUpperCase(Locale.ROOT);
        return !ApplicationTrackerService.STAGE_REJECTED.equals(stage)
                && !ApplicationTrackerService.STAGE_WITHDRAWN.equals(stage);
    }
}
