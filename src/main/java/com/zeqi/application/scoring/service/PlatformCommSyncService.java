package com.zeqi.application.scoring.service;

import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.dto.M3DecisionModels.BatchDismissCommRequest;
import com.zeqi.application.scoring.dto.M3DecisionModels.CommAutoSyncConfigDto;
import com.zeqi.application.scoring.dto.M3DecisionModels.CommAutoSyncConfigPatch;
import com.zeqi.application.scoring.dto.M3DecisionModels.OffersBadgeSummaryDto;
import com.zeqi.application.scoring.dto.M3DecisionModels.PlatformCommSnapshotDto;
import com.zeqi.application.scoring.dto.M3DecisionModels.PlatformCommSyncResultDto;
import com.zeqi.application.scoring.dto.M3DecisionModels.PlatformCommSyncStateDto;
import com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.PlatformCommSnapshotEntity;
import com.zeqi.application.scoring.entity.PlatformCommSyncStateEntity;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.mapper.PlatformCommSnapshotMapper;
import com.zeqi.application.scoring.mapper.PlatformCommSyncStateMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.ZhilianJobKey;
import com.zeqi.application.scoring.entity.CommReplyDraftEntity;
import com.zeqi.application.scoring.mapper.CommReplyDraftMapper;
import com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommBatch;
import com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem;
import com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedJobDetail;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.gxrc.GxrcJobKey;
import com.zeqi.application.gxrc.entity.GxrcJobEntity;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.service.WpinService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.net.URI;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * T-16：跨平台只读沟通与投递进展同步服务。
 * <p>
 * 核心原则：
 * 1. 全程平台无关（boss / zhilian / liepin / job51），基于 (platform, job_key) 精准对齐本地库；
 * 2. 严格单向推进：有回复/邀面试命中本地库时自动进入或推进「面试与 Offer」，绝不降级已人工推进的阶段；
 * 3. 防杂乱收件箱：仅已投递/仅查看未回复的未跟进岗，以及手机端直投/直聊的库外岗，统一进入「待认领动态」由用户一键认领或忽略；
 * 4. 冷却与并发守卫：单平台默认 3 分钟冷却，同时只允许一轮同步，严禁后台高频轮询；
 * 5. 本地优先与零外发：仅存本地 SQLite，绝不自动发往外部大模型。
 */
@Slf4j
@Service
@DependsOn("scoringSchemaInitializer")
public class PlatformCommSyncService {

    public static final String COMM_APPLIED = "APPLIED";
    public static final String COMM_VIEWED = "VIEWED";
    public static final String COMM_INTERESTED = "INTERESTED";
    public static final String COMM_REPLIED = "REPLIED";
    public static final String COMM_INTERVIEW_INVITED = "INTERVIEW_INVITED";
    public static final String COMM_REJECTED = "REJECTED";

    public static final String CLAIM_AUTO_LINKED = "AUTO_LINKED";
    public static final String CLAIM_CLAIMED = "CLAIMED";
    public static final String CLAIM_PENDING = "PENDING";
    public static final String CLAIM_DISMISSED = "DISMISSED";

    public static final String CARD_NONE = "NONE";
    public static final String CARD_EXCHANGE_CONTACT = "EXCHANGE_CONTACT";
    public static final String CARD_RESUME_REQUEST = "RESUME_REQUEST";
    public static final String CARD_INTERVIEW_CARD = "INTERVIEW_CARD";

    public static final String EVIDENCE_STRUCTURED_CARD = "STRUCTURED_CARD";
    public static final String EVIDENCE_OFFICIAL_LABEL = "OFFICIAL_LABEL";

    public static final int INVITE_ACK_INITIAL = 0;
    public static final int INVITE_ACK_CONFIRMED = 1;
    public static final int INVITE_ACK_RETRIGGERED = -1;

    public static final String FOLLOWUP_NONE = "NONE";
    public static final String FOLLOWUP_AWAITING_YOU = "AWAITING_YOU";
    public static final String FOLLOWUP_AWAITING_HR = "AWAITING_HR";
    public static final String FOLLOWUP_FOLLOWUP_DUE = "FOLLOWUP_DUE";
    public static final String FOLLOWUP_NEEDS_HUMAN = "NEEDS_HUMAN";
    public static final String FOLLOWUP_DONE = "DONE";

    public static final String AVAIL_UNKNOWN = "UNKNOWN";
    public static final String AVAIL_ACTIVE = "ACTIVE";
    public static final String AVAIL_CLOSED_CONFIRMED = "CLOSED_CONFIRMED";
    public static final String AVAIL_MANUAL_CLOSED = "MANUAL_CLOSED";
    public static final String AVAIL_LINK_INVALID = "LINK_INVALID";

    public static final String STATUS_SKIPPED_COOLDOWN = "SKIPPED_COOLDOWN";

    public static final List<String> ALL_PLATFORMS = List.of(
            ScoringModels.PLATFORM_BOSS,
            ScoringModels.PLATFORM_ZHILIAN,
            ScoringModels.PLATFORM_LIEPIN,
            ScoringModels.PLATFORM_JOB51,
            ScoringModels.PLATFORM_WPIN,
            ScoringModels.PLATFORM_GXRC
    );

    public static final long DEFAULT_COOLDOWN_SECONDS = 180L;
    private static final long FAILED_ATTEMPT_COOLDOWN_SECONDS = 30L;
    private static final long[] AUTO_TRANSIENT_FAILURE_BACKOFF_SECONDS = {
            FAILED_ATTEMPT_COOLDOWN_SECONDS,
            180L,
            600L
    };
    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    public static final String CFG_AUTO_SYNC_AFTER_SCAN = "OFFERS_AUTO_SYNC_AFTER_SCAN";
    public static final String CFG_AUTO_SYNC_ON_PAGE_OPEN = "OFFERS_AUTO_SYNC_ON_PAGE_OPEN";
    public static final String CFG_AUTO_SYNC_PERIODIC = "OFFERS_AUTO_SYNC_PERIODIC";
    public static final String CFG_AUTO_SYNC_INTERVAL_MIN = "OFFERS_AUTO_SYNC_INTERVAL_MIN";
    public static final String CFG_AUTO_SYNC_ACTIVE_HOURS = "OFFERS_AUTO_SYNC_ACTIVE_HOURS";
    public static final String CFG_AUTO_SYNC_AVOID_INTERRUPT = "OFFERS_AUTO_SYNC_AVOID_INTERRUPT";

    private static final Pattern STRONG_SPAM_OUTREACH_PATTERN = Pattern.compile(
            "不露脸.{0,12}主播|兼职日结|日结兼职|刷单.{0,8}(?:返利|佣金|日结)|零基础.{0,10}包吃住.{0,6}培训"
    );
    private static final Pattern WEAK_OUTREACH_PATTERN = Pattern.compile(
            "语音主播|男主播|女主播|聊天员|陪玩|招生老师|保险代理|电销|电话销售|贷款专员|催收|网约车司机|带车加盟"
    );
    private static final Pattern GENERIC_COLD_GREETING_PATTERN = Pattern.compile(
            "在考虑新的?工作机会吗|近期在看新的?工作机会|最近在看机会吗|考虑换工作吗|考虑看机会吗|了解一下吗|方便发份?简历吗|有兴趣聊聊吗"
    );

    private final PlatformCommSnapshotMapper snapshotMapper;
    private final PlatformCommSyncStateMapper syncStateMapper;
    private final ApplicationTrackerService trackerService;
    private final BossService bossService;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private PlatformCommFetcher commFetcher;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private javax.sql.DataSource dataSource;

    private javax.sql.DataSource resolveDataSource() {
        if (dataSource != null) return dataSource;
        if (transactionManager instanceof org.springframework.jdbc.datasource.DataSourceTransactionManager dtm) {
            return dtm.getDataSource();
        }
        return null;
    }

    public void recordLocalJobLinkInvalid(String rawPlatform, Long sourceRowId, String note) {
        if (sourceRowId == null || isBlank(rawPlatform)) return;
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        com.zeqi.application.scoring.platform.SqlPlatformTableHelper.upsertJobLinkInvalid(
                resolveDataSource(), platform, sourceRowId, note);
        syncSnapshotsAvailabilityForLocalJob(platform, sourceRowId, AVAIL_LINK_INVALID, note);
    }

    public void clearLocalJobLinkInvalid(String rawPlatform, Long sourceRowId) {
        if (sourceRowId == null || isBlank(rawPlatform)) return;
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        com.zeqi.application.scoring.platform.SqlPlatformTableHelper.clearJobLinkInvalid(
                resolveDataSource(), platform, sourceRowId);
    }

    @Autowired(required = false)
    private ZhilianService zhilianService;

    @Autowired(required = false)
    private LiepinService liepinService;

    @Autowired(required = false)
    private Job51Service job51Service;

    @Autowired(required = false)
    private WpinService wpinService;

    @Autowired(required = false)
    private GxrcService gxrcService;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private BossRecommendationService bossRecommendationService;

    @Autowired(required = false)
    private ConfigService configService;

    @Autowired(required = false)
    private JobTrackMapper jobTrackMapper;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private com.zeqi.worker.scheduler.PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private PlatformExpectationService platformExpectationService;

    @Autowired(required = false)
    private com.zeqi.application.diagnostics.BrowserDiagnosticsService diagnosticsService;

    @Autowired(required = false)
    private CommReplyDraftMapper commReplyDraftMapper;

    public void setGxrcServiceForTesting(GxrcService gxrcService) {
        this.gxrcService = gxrcService;
    }

    private final Map<String, LocalDateTime> lastAutoAttemptAt = new ConcurrentHashMap<>();
    private final AtomicBoolean syncRunning = new AtomicBoolean(false);
    private final AtomicBoolean detailFetchRunning = new AtomicBoolean(false);
    private final Map<String, LocalDateTime> lastFailedAttempt = new ConcurrentHashMap<>();
    private final Map<String, Integer> consecutiveAutoTransientFailures = new ConcurrentHashMap<>();
    private final Map<String, Long> recentAutoTransientRetryDelaySeconds = new ConcurrentHashMap<>();
    private volatile long cooldownSeconds = DEFAULT_COOLDOWN_SECONDS;
    private volatile LocalDateTime lastAutoSyncAt;
    private volatile String lastAutoSyncMessage;
    private volatile CommAutoSyncConfigDto inMemoryAutoConfigFallback = CommAutoSyncConfigDto.builder().build();

    @Autowired
    public PlatformCommSyncService(
            @Autowired(required = false) PlatformCommSnapshotMapper snapshotMapper,
            @Autowired(required = false) PlatformCommSyncStateMapper syncStateMapper,
            @Autowired(required = false) ApplicationTrackerService trackerService,
            @Autowired(required = false) BossService bossService
    ) {
        this.snapshotMapper = snapshotMapper;
        this.syncStateMapper = syncStateMapper;
        this.trackerService = trackerService;
        this.bossService = bossService;
        if (trackerService != null && snapshotMapper != null) {
            trackerService.setSnapshotMapper(snapshotMapper);
        }
    }

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    public void setCommFetcher(PlatformCommFetcher commFetcher) {
        this.commFetcher = commFetcher;
    }

    public void setCooldownSecondsForTest(long seconds) {
        this.cooldownSeconds = Math.max(0L, seconds);
    }

    public boolean isSyncRunning() {
        return syncRunning.get();
    }

    public boolean isDetailFetchRunning() {
        return detailFetchRunning.get();
    }

    /**
     * 读取自动拉取配置（持久化于 config 表；无 ConfigService 时回退内存配置供单测使用）。
     */
    public CommAutoSyncConfigDto loadAutoSyncConfig() {
        if (configService == null) {
            CommAutoSyncConfigDto c = inMemoryAutoConfigFallback;
            return CommAutoSyncConfigDto.builder()
                    .syncAfterScan(c.isSyncAfterScan())
                    .syncOnPageOpen(c.isSyncOnPageOpen())
                    .periodicEnabled(c.isPeriodicEnabled())
                    .intervalMinutes(clampIntervalMinutes(c.getIntervalMinutes()))
                    .activeHours(firstNonBlank(c.getActiveHours(), "08:00-23:00"))
                    .avoidInterruptingUser(c.isAvoidInterruptingUser())
                    .lastAutoSyncAt(lastAutoSyncAt != null ? lastAutoSyncAt.format(TS_FMT) : null)
                    .lastAutoSyncMessage(lastAutoSyncMessage)
                    .build();
        }
        boolean afterScan = parseBoolConfig(configService.getConfigValue(CFG_AUTO_SYNC_AFTER_SCAN), true);
        boolean onOpen = parseBoolConfig(configService.getConfigValue(CFG_AUTO_SYNC_ON_PAGE_OPEN), true);
        boolean periodic = parseBoolConfig(configService.getConfigValue(CFG_AUTO_SYNC_PERIODIC), true);
        int intervalMin = clampIntervalMinutes(parseIntConfig(configService.getConfigValue(CFG_AUTO_SYNC_INTERVAL_MIN), 60));
        String activeHours = firstNonBlank(configService.getConfigValue(CFG_AUTO_SYNC_ACTIVE_HOURS), "08:00-23:00");
        boolean avoidInterrupt = parseBoolConfig(configService.getConfigValue(CFG_AUTO_SYNC_AVOID_INTERRUPT), true);
        return CommAutoSyncConfigDto.builder()
                .syncAfterScan(afterScan)
                .syncOnPageOpen(onOpen)
                .periodicEnabled(periodic)
                .intervalMinutes(intervalMin)
                .activeHours(activeHours)
                .avoidInterruptingUser(avoidInterrupt)
                .lastAutoSyncAt(lastAutoSyncAt != null ? lastAutoSyncAt.format(TS_FMT) : null)
                .lastAutoSyncMessage(lastAutoSyncMessage)
                .build();
    }

    /**
     * 保存自动拉取配置（区间强制约束在 15~240 分钟，守住防风控底线）。
     */
    public CommAutoSyncConfigDto saveAutoSyncConfig(CommAutoSyncConfigDto req) {
        return patchAutoSyncConfig(req == null ? null : new CommAutoSyncConfigPatch(req.isSyncAfterScan(),
                req.isSyncOnPageOpen(), req.isPeriodicEnabled(), req.getIntervalMinutes(), req.getActiveHours(),
                req.isAvoidInterruptingUser()));
    }

    public synchronized CommAutoSyncConfigDto patchAutoSyncConfig(CommAutoSyncConfigPatch req) {
        CommAutoSyncConfigDto current = loadAutoSyncConfig();
        if (req == null) return current;
        boolean afterScan = req.syncAfterScan() != null ? req.syncAfterScan() : current.isSyncAfterScan();
        boolean onOpen = req.syncOnPageOpen() != null ? req.syncOnPageOpen() : current.isSyncOnPageOpen();
        boolean periodic = req.periodicEnabled() != null ? req.periodicEnabled() : current.isPeriodicEnabled();
        int intervalMin = clampIntervalMinutes(req.intervalMinutes() != null && req.intervalMinutes() > 0
                ? req.intervalMinutes() : current.getIntervalMinutes());
        String activeHours = normalizeActiveHours(firstNonBlank(req.activeHours(), current.getActiveHours(), "08:00-23:00"));
        boolean avoidInterrupt = req.avoidInterruptingUser() != null
                ? req.avoidInterruptingUser() : current.isAvoidInterruptingUser();

        if (configService != null) {
            if (req.syncAfterScan() != null) configService.updateConfig(CFG_AUTO_SYNC_AFTER_SCAN, String.valueOf(afterScan));
            if (req.syncOnPageOpen() != null) configService.updateConfig(CFG_AUTO_SYNC_ON_PAGE_OPEN, String.valueOf(onOpen));
            if (req.periodicEnabled() != null) configService.updateConfig(CFG_AUTO_SYNC_PERIODIC, String.valueOf(periodic));
            if (req.intervalMinutes() != null) configService.updateConfig(CFG_AUTO_SYNC_INTERVAL_MIN, String.valueOf(intervalMin));
            if (req.activeHours() != null) configService.updateConfig(CFG_AUTO_SYNC_ACTIVE_HOURS, activeHours);
            if (req.avoidInterruptingUser() != null) configService.updateConfig(CFG_AUTO_SYNC_AVOID_INTERRUPT, String.valueOf(avoidInterrupt));
        } else {
            inMemoryAutoConfigFallback = CommAutoSyncConfigDto.builder()
                    .syncAfterScan(afterScan)
                    .syncOnPageOpen(onOpen)
                    .periodicEnabled(periodic)
                    .intervalMinutes(intervalMin)
                    .activeHours(activeHours)
                    .avoidInterruptingUser(avoidInterrupt)
                    .build();
        }
        return loadAutoSyncConfig();
    }

    public record AutoSyncEligibilityReport(
            List<String> eligiblePlatforms,
            Map<String, String> skippedReasons
    ) {}

    /**
     * 筛选当前满足「后台静默自动拉取」条件的平台：
     * 1. 仅限当前已在线热态平台。
     * 2. 跳过沟通同步暂停或共享风控冷却中的平台。
     * 3. 自动尝试之间至少间隔 minIntervalMinutes 分钟，成功的手动同步也计入间隔。
     */
    public List<String> findEligibleAutoSyncPlatforms(List<String> candidates, int minIntervalMinutes) {
        return inspectAutoSyncEligibility(candidates, minIntervalMinutes).eligiblePlatforms();
    }

    /**
     * 诊断化评估各平台自动拉取准入状态：返回可执行平台及被跳过平台的明确归因码，便于前端和诊断日志定位问题。
     */
    public AutoSyncEligibilityReport inspectAutoSyncEligibility(List<String> candidates, int minIntervalMinutes) {
        if (commFetcher == null || syncStateMapper == null) {
            return new AutoSyncEligibilityReport(List.of(), Map.of("system", "SERVICE_NOT_READY"));
        }
        List<String> targets = resolveTargetPlatforms(candidates);
        LocalDateTime now = LocalDateTime.now();
        long minSeconds = Math.max(cooldownSeconds, Math.max(5, minIntervalMinutes) * 60L);
        List<String> eligible = new ArrayList<>();
        Map<String, String> skipped = new LinkedHashMap<>();
        for (String platform : targets) {
            String skipReason = evaluateAutoSyncSkipReason(platform, now, minSeconds, true);
            if (skipReason != null) {
                skipped.put(platform, skipReason);
                continue;
            }
            eligible.add(platform);
        }
        return new AutoSyncEligibilityReport(List.copyOf(eligible), Map.copyOf(skipped));
    }

    /**
     * 判断当前正在初始化/占用浏览器的平台在热态就绪后是否具备自动同步资格（不受风控冷却与间隔约束阻拦），
     * 用于进页触发撞上平台懒初始化瞬间时正常登记顺延排队而不误丢请求。
     */
    public boolean hasPlatformEligibleAfterInit(String rawPlatform, int minIntervalMinutes) {
        if (commFetcher == null || syncStateMapper == null || isBlank(rawPlatform)) return false;
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (!ALL_PLATFORMS.contains(platform)) return false;
        if (!commFetcher.isPlatformLoggedIn(platform) && !commFetcher.hasPlatformPersistedSession(platform)) {
            return false;
        }
        LocalDateTime now = LocalDateTime.now();
        long minSeconds = Math.max(cooldownSeconds, Math.max(5, minIntervalMinutes) * 60L);
        return evaluateAutoSyncSkipReason(platform, now, minSeconds, false) == null;
    }

    private String evaluateAutoSyncSkipReason(String platform, LocalDateTime now, long minSeconds, boolean requireHot) {
        if (requireHot) {
            if (!commFetcher.isPlatformHot(platform)) {
                return commFetcher.isPlatformLoggedIn(platform) ? "BROWSER_NOT_READY" : "NOT_LOGGED_IN";
            }
        }
        if (platformRiskCooldown != null && platformRiskCooldown.isActive(platform, Instant.now())) {
            return "RISK_COOLDOWN";
        }
        LocalDateTime failedAt = lastFailedAttempt.get(platform);
        if (failedAt != null) {
            long retryWaitSeconds = resolveAutoFailureBackoffSeconds(platform, minSeconds);
            if (Math.max(0L, Duration.between(failedAt, now).getSeconds()) < retryWaitSeconds) {
                return "FAILURE_BACKOFF";
            }
        }
        LocalDateTime lastAttempt = lastAutoAttemptAt.get(platform);
        if (lastAttempt != null && Math.max(0L, Duration.between(lastAttempt, now).getSeconds()) < minSeconds) {
            return "WITHIN_INTERVAL";
        }
        PlatformCommSyncStateEntity prev = syncStateMapper.selectById(platform);
        if (prev != null && PlatformCommFetcher.STATUS_RISK_PAUSED.equals(prev.getLastStatus())) {
            return "STATUS_RISK_PAUSED";
        }
        if (computeCooldownRemainingSeconds(prev, now) > 0) {
            return "COOLDOWN";
        }
        if (prev != null && PlatformCommFetcher.STATUS_SUCCESS.equals(prev.getLastStatus())
                && prev.getLastSyncedAt() != null) {
            long elapsed = Math.max(0L, Duration.between(prev.getLastSyncedAt(), now).getSeconds());
            if (elapsed < minSeconds) {
                return "WITHIN_INTERVAL";
            }
        }
        return null;
    }

    private boolean isAutoSyncPlatformAvailable(String platform) {
        return commFetcher.isPlatformHot(platform)
                && (platformRiskCooldown == null || !platformRiskCooldown.isActive(platform, Instant.now()));
    }

    /** 读取并清除某平台刚发生的瞬时自动同步失败退避秒数（0 表示无待退避重试）。 */
    public long consumeRecentTransientRetryDelaySeconds(String rawPlatform) {
        if (isBlank(rawPlatform)) return 0L;
        Long delay = recentAutoTransientRetryDelaySeconds.remove(ScoringModels.normalizePlatform(rawPlatform));
        return delay != null && delay > 0L ? delay : 0L;
    }

    /** 给扫岗回调、定时任务和进页补拉使用的非唤醒同步入口。 */
    public PlatformCommSyncResultDto syncPlatformsQuietAuto(List<String> requestedPlatforms, int minIntervalMinutes, String triggerLabel) {
        if (snapshotMapper == null || syncStateMapper == null || commFetcher == null) return null;
        List<String> eligible = findEligibleAutoSyncPlatforms(requestedPlatforms, minIntervalMinutes);
        if (eligible.isEmpty()) return null;
        if (!syncRunning.compareAndSet(false, true)) return null;
        long minSeconds = Math.max(cooldownSeconds, Math.max(5, minIntervalMinutes) * 60L);
        String resolvedTrigger = firstNonBlank(triggerLabel, "AUTO");
        try {
            int syncedCount = 0;
            int totalFetched = 0;
            int totalAutoAdvanced = 0;
            int totalNewPending = 0;
            List<String> notes = new ArrayList<>();

            for (String platform : eligible) {
                if (!isAutoSyncPlatformAvailable(platform)) continue;
                recentAutoTransientRetryDelaySeconds.remove(platform);
                LocalDateTime now = LocalDateTime.now();
                var session = PlatformSyncSession.capture(platform);
                PlatformCommSyncStateEntity prevState = syncStateMapper.selectById(platform);
                FetchedCommBatch batch;
                try {
                    batch = commFetcher.fetchPlatformCommHot(platform);
                } catch (Exception ex) {
                    // 瞬时网络/休眠唤醒重建异常按指数退避冷却：首次 30 秒快速重试（避免休眠唤醒锁死整周期），连败后逐步拉长至完整间隔防高频轰炸。
                    log.debug("自动只读同步 {} 进展异常（静默跳过）: {}", platform, ex.getMessage());
                    recordAutoTransientFailure(platform, LocalDateTime.now(), minSeconds);
                    continue;
                }
                if (batch == null) {
                    recordAutoTransientFailure(platform, LocalDateTime.now(), minSeconds);
                    continue;
                }
                if (!session.current()) continue;
                if (!PlatformCommFetcher.STATUS_SUCCESS.equals(batch.status())) {
                    if (ScoringModels.PLATFORM_GXRC.equals(platform) && batch.items() != null && !batch.items().isEmpty()) {
                        ingestPlatformBatch(platform, batch, now, session, resolvedTrigger);
                    }
                    LocalDateTime completedAt = LocalDateTime.now();
                    boolean transientFailure = PlatformCommFetcher.STATUS_ERROR.equals(batch.status())
                            || PlatformCommFetcher.STATUS_BROWSER_BUSY.equals(batch.status());
                    if (transientFailure) {
                        recordAutoTransientFailure(platform, completedAt, minSeconds);
                    } else {
                        consecutiveAutoTransientFailures.remove(platform);
                        recentAutoTransientRetryDelaySeconds.remove(platform);
                        if (!PlatformCommFetcher.STATUS_NOT_LOGGED_IN.equals(batch.status())) {
                            lastFailedAttempt.put(platform, completedAt);
                        }
                        lastAutoAttemptAt.put(platform, completedAt);
                    }
                    if (PlatformCommFetcher.STATUS_RISK_PAUSED.equals(batch.status())
                            && platformRiskCooldown != null
                            && !platformRiskCooldown.isActive(platform, Instant.now())) {
                        platformRiskCooldown.recordPause(platform, Instant.now());
                    }
                    int keptFetched = prevState != null && prevState.getFetchedCount() != null ? prevState.getFetchedCount() : 0;
                    int keptUnread = prevState != null && prevState.getUnreadTotal() != null ? prevState.getUnreadTotal() : 0;
                    saveSyncState(session, platform, prevState, batch.status(), batch.message(),
                            keptFetched, keptUnread, 0, countPendingByPlatform(platform), completedAt, false);
                    continue;
                }

                IngestStats stats = ingestPlatformBatch(platform, batch, now, session, resolvedTrigger);
                LocalDateTime completedAt = LocalDateTime.now();
                lastAutoAttemptAt.put(platform, completedAt);
                lastFailedAttempt.remove(platform);
                consecutiveAutoTransientFailures.remove(platform);
                recentAutoTransientRetryDelaySeconds.remove(platform);
                syncedCount++;
                totalFetched += stats.fetchedCount();
                totalAutoAdvanced += stats.autoAdvancedCount();
                totalNewPending += stats.newPendingCount();

                String msg = ScoringModels.PLATFORM_GXRC.equals(platform) && !isBlank(batch.message())
                        ? batch.message() : buildPlatformSuccessMessage(stats);
                saveSyncState(session, platform, prevState, PlatformCommFetcher.STATUS_SUCCESS, msg,
                        stats.fetchedCount(), stats.unreadTotal(), stats.autoAdvancedCount(),
                        countPendingByPlatform(platform), completedAt, true);
                notes.add(ScoringModels.platformLabel(platform) + "：" + msg);
            }

            if (syncedCount > 0) {
                lastAutoSyncAt = LocalDateTime.now();
                String summary = buildOverallSummary(syncedCount, totalFetched, totalAutoAdvanced, totalNewPending, notes);
                lastAutoSyncMessage = (triggerLabel != null && !triggerLabel.isBlank() ? "[" + triggerLabel + "] " : "") + summary;
                List<PlatformCommSyncStateDto> states = loadSyncStates();
                int unreadTotal = states.stream().mapToInt(PlatformCommSyncStateDto::getUnreadTotal).sum();
                return PlatformCommSyncResultDto.builder()
                        .syncedPlatformsCount(syncedCount)
                        .totalFetchedCount(totalFetched)
                        .totalAutoAdvancedCount(totalAutoAdvanced)
                        .totalNewPendingCount(totalNewPending)
                        .totalUnreadCount(unreadTotal)
                        .summaryMessage(summary)
                        .platformStates(states)
                        .build();
            }
            return null;
        } finally {
            syncRunning.set(false);
        }
    }

    private void recordAutoTransientFailure(String platform, LocalDateTime at, long minIntervalSeconds) {
        if (platform == null || platform.isBlank()) return;
        lastFailedAttempt.put(platform, at != null ? at : LocalDateTime.now());
        consecutiveAutoTransientFailures.merge(platform, 1, Integer::sum);
        recentAutoTransientRetryDelaySeconds.put(platform, resolveAutoFailureBackoffSeconds(platform, minIntervalSeconds));
    }

    private long resolveAutoFailureBackoffSeconds(String platform, long minIntervalSeconds) {
        int failures = consecutiveAutoTransientFailures.getOrDefault(platform, 0);
        if (failures <= 0) {
            return FAILED_ATTEMPT_COOLDOWN_SECONDS;
        }
        long stepSeconds = failures <= AUTO_TRANSIENT_FAILURE_BACKOFF_SECONDS.length
                ? AUTO_TRANSIENT_FAILURE_BACKOFF_SECONDS[failures - 1]
                : minIntervalSeconds;
        return Math.min(Math.max(FAILED_ATTEMPT_COOLDOWN_SECONDS, stepSeconds), Math.max(FAILED_ATTEMPT_COOLDOWN_SECONDS, minIntervalSeconds));
    }

    private static int clampIntervalMinutes(int raw) {
        if (raw <= 0) return 60;
        return Math.max(15, Math.min(240, raw));
    }

    private static String normalizeActiveHours(String raw) {
        if (isBlank(raw)) return "08:00-23:00";
        String clean = raw.trim().replace('：', ':').replace('～', '-').replace('~', '-');
        return clean.matches("^([01]?\\d|2[0-3]):[0-5]\\d-([01]?\\d|2[0-3]):[0-5]\\d$") ? clean : "08:00-23:00";
    }

    private static boolean parseBoolConfig(String raw, boolean defaultVal) {
        if (raw == null || raw.isBlank()) return defaultVal;
        return "true".equalsIgnoreCase(raw.trim()) || "1".equals(raw.trim());
    }

    private static int parseIntConfig(String raw, int defaultVal) {
        if (raw == null || raw.isBlank()) return defaultVal;
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return defaultVal;
        }
    }

    public static final class SyncInProgressException extends IllegalStateException {
        public SyncInProgressException() {
            super("正在同步平台进展中，请稍候片刻再试");
        }
    }

    public static final class PlatformAccessBlockedException extends IllegalStateException {
        private final String status;

        public PlatformAccessBlockedException(String status, String message) {
            super(message);
            this.status = status;
        }

        public String status() {
            return status;
        }
    }

    /**
     * 手动触发跨平台只读进展同步（严格串行、单平台带冷却保护）。
     */
    public PlatformCommSyncResultDto syncPlatforms(List<String> requestedPlatforms) {
        if (snapshotMapper == null || syncStateMapper == null) {
            throw new IllegalStateException("跨平台进展同步存储未初始化");
        }
        if (commFetcher == null) {
            throw new IllegalStateException("未注册跨平台只读拉取器");
        }
        if (!syncRunning.compareAndSet(false, true)) {
            throw new SyncInProgressException();
        }
        try {
            List<String> targets = resolveTargetPlatforms(requestedPlatforms);
            int syncedCount = 0;
            int totalFetched = 0;
            int totalAutoAdvanced = 0;
            int totalNewPending = 0;
            List<String> notes = new ArrayList<>();

            for (String platform : targets) {
                LocalDateTime now = LocalDateTime.now();
                var session = PlatformSyncSession.capture(platform);
                PlatformCommSyncStateEntity prevState = syncStateMapper.selectById(platform);
                long remain = computeCooldownRemainingSeconds(prevState, now);
                if (remain > 0) {
                    notes.add(ScoringModels.platformLabel(platform) + "冷却中（余 " + remain + " 秒）");
                    continue;
                }
                if (!commFetcher.isPlatformLoggedIn(platform) && !commFetcher.hasPlatformSavedSession(platform)) {
                    lastFailedAttempt.remove(platform);
                    consecutiveAutoTransientFailures.remove(platform);
                    saveSyncState(session, platform, prevState, PlatformCommFetcher.STATUS_NOT_LOGGED_IN,
                            "未登录，已跳过", 0, prevState != null && prevState.getUnreadTotal() != null ? prevState.getUnreadTotal() : 0,
                            0, countPendingByPlatform(platform), now, false);
                    continue;
                }

                FetchedCommBatch batch;
                try {
                    batch = commFetcher.fetchPlatformComm(platform);
                } catch (Exception ex) {
                    log.warn("只读同步 {} 沟通进展异常: {}", platform, ex.getMessage());
                    batch = FetchedCommBatch.error(platform,
                            com.zeqi.application.util.UserFriendlyErrorTranslator.translate(ex,
                                    "同步" + ScoringModels.platformLabel(platform) + "进展失败"));
                }
                if (batch == null) {
                    batch = FetchedCommBatch.error(platform, "拉取结果为空");
                }

                if (!session.current()) continue;
                if (!PlatformCommFetcher.STATUS_SUCCESS.equals(batch.status())) {
                    if (ScoringModels.PLATFORM_GXRC.equals(platform) && batch.items() != null && !batch.items().isEmpty()) {
                        ingestPlatformBatch(platform, batch, now, session);
                    }
                    LocalDateTime completedAt = LocalDateTime.now();
                    if (PlatformCommFetcher.STATUS_NOT_LOGGED_IN.equals(batch.status())) {
                        lastFailedAttempt.remove(platform);
                    } else {
                        lastFailedAttempt.put(platform, completedAt);
                    }
                    if (PlatformCommFetcher.STATUS_RISK_PAUSED.equals(batch.status())
                            && platformRiskCooldown != null
                            && !platformRiskCooldown.isActive(platform, Instant.now())) {
                        platformRiskCooldown.recordPause(platform, Instant.now());
                    }
                    int keptFetched = prevState != null && prevState.getFetchedCount() != null ? prevState.getFetchedCount() : 0;
                    int keptUnread = prevState != null && prevState.getUnreadTotal() != null ? prevState.getUnreadTotal() : 0;
                    saveSyncState(session, platform, prevState, batch.status(), batch.message(),
                            keptFetched, keptUnread, 0, countPendingByPlatform(platform), completedAt, false);
                    notes.add(ScoringModels.platformLabel(platform) + "：" + batch.message());
                    continue;
                }

                IngestStats stats = ingestPlatformBatch(platform, batch, now, session, "MANUAL");
                lastFailedAttempt.remove(platform);
                consecutiveAutoTransientFailures.remove(platform);
                recentAutoTransientRetryDelaySeconds.remove(platform);
                syncedCount++;
                totalFetched += stats.fetchedCount();
                totalAutoAdvanced += stats.autoAdvancedCount();
                totalNewPending += stats.newPendingCount();

                String msg = buildPlatformSuccessMessage(stats);
                saveSyncState(session, platform, prevState, PlatformCommFetcher.STATUS_SUCCESS, msg,
                        stats.fetchedCount(), stats.unreadTotal(), stats.autoAdvancedCount(),
                        countPendingByPlatform(platform), LocalDateTime.now(), true);
                notes.add(ScoringModels.platformLabel(platform) + "：" + msg);
            }

            List<PlatformCommSyncStateDto> states = loadSyncStates();
            int unreadTotal = states.stream().mapToInt(PlatformCommSyncStateDto::getUnreadTotal).sum();
            String summary = buildOverallSummary(syncedCount, totalFetched, totalAutoAdvanced, totalNewPending, notes);

            return PlatformCommSyncResultDto.builder()
                    .syncedPlatformsCount(syncedCount)
                    .totalFetchedCount(totalFetched)
                    .totalAutoAdvancedCount(totalAutoAdvanced)
                    .totalNewPendingCount(totalNewPending)
                    .totalUnreadCount(unreadTotal)
                    .summaryMessage(summary)
                    .platformStates(states)
                    .build();
        } finally {
            syncRunning.set(false);
        }
    }

    public record IngestStats(int fetchedCount, int autoAdvancedCount, int newPendingCount, int unreadTotal) {}

    /**
     * 将单平台拉取到的规范化只读条目入库、匹配本地岗位、执行单向推进并分拣待认领收件箱。
     */
    public IngestStats ingestPlatformBatch(String rawPlatform, FetchedCommBatch batch, LocalDateTime now) {
        return ingestPlatformBatch(rawPlatform, batch, now, PlatformSyncSession.capture(rawPlatform), "MANUAL");
    }

    private IngestStats ingestPlatformBatch(String rawPlatform, FetchedCommBatch batch, LocalDateTime now, PlatformSyncSession session) {
        return ingestPlatformBatch(rawPlatform, batch, now, session, "MANUAL");
    }

    private IngestStats ingestPlatformBatch(String rawPlatform, FetchedCommBatch batch, LocalDateTime now, PlatformSyncSession session, String triggerSource) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        List<FetchedCommItem> items = batch != null && batch.items() != null ? batch.items() : List.of();
        boolean authoritativeInterviewSet = batch != null && batch.authoritativeInterviewSet();
        LocalDateTime ts = now != null ? now : LocalDateTime.now();
        LocalJobIndex jobIndex = buildLocalJobIndex(platform);
        Set<String> ambiguousZhilianSuffixes = ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                ? collectAmbiguousZhilianSuffixes(items, jobIndex)
                : Set.of();
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
            items = expandAmbiguousZhilianReconciledItems(items, jobIndex, ambiguousZhilianSuffixes);
        }
        int autoAdvanced = 0;
        int newPending = 0;
        int unreadSum = 0;
        int matchedCount = 0;
        int unmatchedCount = 0;
        int deliveryBackfilledCount = 0;

        for (FetchedCommItem item : items) {
            if (item == null || isBlank(item.externalThreadKey())) continue;
            IngestedItem result = ScoringWriteLock.executeInWriteTransaction(transactionManager,
                    this::primeSnapshotWriteLock, () -> {
                        session.check();
                        return ingestItem(platform, jobIndex, ambiguousZhilianSuffixes, item, ts, authoritativeInterviewSet);
                    });
            if (result.advanced()) autoAdvanced++;
            if (result.newPending()) newPending++;
            if (result.matched()) matchedCount++; else unmatchedCount++;
            if (result.deliveryBackfilled()) deliveryBackfilledCount++;
            unreadSum += Math.max(0, item.unreadCount());
        }

        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform) && snapshotMapper != null) {
            ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeSnapshotWriteLock, () -> {
                session.check();
                reconcileLegacyZhilianSnapshots(jobIndex, ambiguousZhilianSuffixes, ts);
                return 0;
            });
        }

        if (diagnosticsService != null && diagnosticsService.isEnabled()
                && (ScoringModels.PLATFORM_BOSS.equals(platform)
                || ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                || ScoringModels.PLATFORM_JOB51.equals(platform))) {
            try {
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("fetched", items.size());
                meta.put("matchedLocal", matchedCount);
                meta.put("unmatchedLocal", unmatchedCount);
                meta.put("deliveryBackfilled", deliveryBackfilledCount);
                meta.put("autoAdvanced", autoAdvanced);
                meta.put("newPending", newPending);
                if (!isBlank(triggerSource)) {
                    meta.put("triggerSource", triggerSource.trim());
                }
                String diagPlatform = ScoringModels.PLATFORM_JOB51.equals(platform) ? "51job" : platform;
                diagnosticsService.record(diagPlatform,
                        com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_COMM_SYNC_DIAG,
                        "INFO", "COMM_INGEST_SUMMARY",
                        diagPlatform + " 进展入库匹配汇总（拉取=" + items.size()
                                + "，命中本地=" + matchedCount + "，回写已投=" + deliveryBackfilledCount
                                + (!isBlank(triggerSource) ? "，来源=" + triggerSource.trim() : "") + "）",
                        meta);
            } catch (Exception ignored) {
            }
        }

        int finalUnread = batch != null ? Math.max(0, batch.unreadTotal()) : unreadSum;
        return new IngestStats(items.size(), autoAdvanced, newPending, finalUnread);
    }

    private record IngestedItem(boolean advanced, boolean newPending, boolean matched, boolean deliveryBackfilled) {}

    private IngestedItem ingestItem(
            String platform,
            LocalJobIndex jobIndex,
            Set<String> ambiguousZhilianSuffixes,
            FetchedCommItem item,
            LocalDateTime now,
            boolean authoritativeInterviewSet
    ) {
        String rawThreadKey = item.externalThreadKey().trim();
        String rawExternalJobKey = trimNullable(item.externalJobKey());
        String commStatus = normalizeCommStatus(item.commStatus());
        String statusLabel = firstNonBlank(item.commStatusLabel(), commStatusLabel(commStatus));
        int unread = Math.max(0, item.unreadCount());

        BossJobDataEntity matched = matchLocalJob(
                platform, jobIndex, ambiguousZhilianSuffixes, rawThreadKey, rawExternalJobKey, item);
        String threadKey = rawThreadKey;
        String externalJobKey = rawExternalJobKey;
        PlatformCommSnapshotEntity existing;
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
            ZhilianSnapshotAnchor anchor = resolveZhilianSnapshotAnchor(
                    rawThreadKey, rawExternalJobKey, matched, ambiguousZhilianSuffixes, item, now);
            threadKey = anchor.threadKey();
            externalJobKey = anchor.externalJobKey();
            existing = anchor.existing();
            if (matched == null && !isBlank(externalJobKey) && !externalJobKey.equals(rawExternalJobKey)) {
                matched = matchLocalJob(
                        platform, jobIndex, ambiguousZhilianSuffixes, threadKey, externalJobKey, item);
            }
        } else {
            existing = findSnapshot(platform, threadKey);
        }

        boolean newApplication = existing != null && isGxrcDeliveryHistory(item.rawSource())
                && !isBlank(item.deliveryEventId()) && !isBlank(existing.getDeliveryEventId())
                && !item.deliveryEventId().equals(existing.getDeliveryEventId());
        // 旧版快照没有批次编号，仅在投递日期明确不同时允许跨批次更新。
        if (existing != null && isGxrcDeliveryHistory(item.rawSource()) && isBlank(existing.getDeliveryEventId())
                && !isBlank(item.deliveryEventId())) {
            String priorDate = extractGxrcDeliverTimeFromActivityLabel(existing.getLastActivityLabel())[0];
            String currentDate = extractGxrcDeliverTimeFromActivityLabel(item.lastActivityLabel())[0];
            if (priorDate != null && currentDate != null) {
                int order = currentDate.substring(0, 10).compareTo(priorDate.substring(0, 10));
                if (order < 0) return new IngestedItem(false, false, existing.getMatchedJobKey() != null, false);
                newApplication = order > 0;
            }
        }
        if (newApplication && !isBlank(existing.getDeliveryEventId()) && PlaywrightPlatformCommFetcher.compareGxrcBatches(
                item.lastActivityLabel(), item.lastActivityAt(), item.deliveryEventId(),
                existing.getLastActivityLabel(), existing.getLastActivityAt(), existing.getDeliveryEventId()) < 0) {
            return new IngestedItem(false, false, existing.getMatchedJobKey() != null, false);
        }
        String previousClaim = existing != null ? existing.getClaimStatus() : null;
        String previousStatus = existing != null ? existing.getCommStatus() : null;
        String existingEvidence = existing != null ? normalizeInterviewEvidence(existing.getInterviewEvidence()) : null;
        boolean olderActivity = existing != null && !newApplication && isOlderActivity(item, existing);
        // 仅允许对未拿到结构化面试卡片证据（STRUCTURED_CARD）的 Boss 记录执行权威非面试纠偏；
        // 避免 HR 刚发出 type=8 正式面试卡片、尚未进 labelId=4 时，求职者回一句普通消息就把真实面试误降级。
        boolean bossAuthoritativeNonInterview = !olderActivity
                && ScoringModels.PLATFORM_BOSS.equals(platform)
                && authoritativeInterviewSet
                && !COMM_INTERVIEW_INVITED.equals(commStatus)
                && !EVIDENCE_STRUCTURED_CARD.equals(existingEvidence);
        // 猎聘历史上无官方结构化面试接口，仅在存量记录无结构化证据（interview_evidence 为空）且新解析非面试时安全纠偏旧版文本误判。
        boolean liepinLegacyUnverifiedHeal = !olderActivity
                && ScoringModels.PLATFORM_LIEPIN.equals(platform)
                && !COMM_INTERVIEW_INVITED.equals(commStatus)
                && existing != null
                && COMM_INTERVIEW_INVITED.equals(previousStatus)
                && existingEvidence == null
                && ("LIEPIN_IM".equals(existing.getRawSource()) || "LIEPIN_IM_DOM".equals(existing.getRawSource()));
        boolean allowInterviewHeal = bossAuthoritativeNonInterview || liepinLegacyUnverifiedHeal;
        boolean dedicatedInterviewEvent = COMM_INTERVIEW_INVITED.equals(commStatus)
                && isDedicatedInterviewEventKey(item.interviewEventKey());
        boolean olderDedicatedInterview = dedicatedInterviewEvent
                && existing != null
                && existing.getInterviewEventAt() != null
                && item.interviewEventAt() != null
                && item.interviewEventAt().isBefore(existing.getInterviewEventAt());
        // 乱序防回退与显式反馈优先（M3.4）：旧记录不得覆盖较新状态；已拒绝/邀面试等显式反馈不被被动查看覆写；
        // 当 Boss 官方「有面试」标签集合未权威返回，或记录已有明确结构化面试卡片证据时，普通消息不得降级既有面试邀约；
        // 专有面试列表（智联/51job/外聘网）携带独立面试事件时不受聊天时间轴 olderActivity 屏蔽。
        if (existing != null && !newApplication && !isBlank(previousStatus)) {
            if (olderActivity && (!dedicatedInterviewEvent || olderDedicatedInterview || COMM_REJECTED.equals(previousStatus))) {
                commStatus = normalizeCommStatus(previousStatus);
                statusLabel = firstNonBlank(existing.getCommStatusLabel(), commStatusLabel(commStatus));
            } else if (COMM_REJECTED.equals(previousStatus) && (COMM_APPLIED.equals(commStatus) || COMM_VIEWED.equals(commStatus))) {
                commStatus = COMM_REJECTED;
                statusLabel = firstNonBlank(existing.getCommStatusLabel(), commStatusLabel(commStatus));
            } else if (COMM_INTERVIEW_INVITED.equals(previousStatus)
                    && !allowInterviewHeal
                    && !COMM_REJECTED.equals(commStatus)) {
                commStatus = COMM_INTERVIEW_INVITED;
                statusLabel = firstNonBlank(existing.getCommStatusLabel(), commStatusLabel(commStatus));
            }
        }
        int previousUnread = existing != null && existing.getUnreadCount() != null ? existing.getUnreadCount() : 0;
        externalJobKey = ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                ? ZhilianJobKey.preferFullKey(externalJobKey, existing != null ? existing.getExternalJobKey() : null)
                : firstNonBlank(externalJobKey, existing != null ? existing.getExternalJobKey() : null);
        boolean strongProgress = isStrongProgress(commStatus);
        boolean upgraded = commStatusRank(commStatus) > commStatusRank(previousStatus)
                || (strongProgress && (unread > previousUnread || hasNewHrMessage(item, existing)));

        if (matched == null && !isBlank(externalJobKey)) {
            matched = matchLocalJob(platform, jobIndex, ambiguousZhilianSuffixes, threadKey, externalJobKey, item);
        }
        // 若此前库外已同步并核实过投递凭证（同平台且平台岗位 ID 明确一致且无后缀冲突），后来该岗位采入本地时复用已保留凭证回写已投递
        boolean sameConfirmedJobKey = existing != null
                && !isBlank(existing.getExternalJobKey())
                && !isBlank(rawExternalJobKey)
                && (existing.getExternalJobKey().trim().equals(rawExternalJobKey.trim())
                || (ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                && !isBlank(externalJobKey)
                && ZhilianJobKey.matchesKey(existing.getExternalJobKey(), externalJobKey)
                && !isAmbiguousZhilianKeyPair(existing.getExternalJobKey(), externalJobKey, ambiguousZhilianSuffixes)));
        String preservedSource = (existing != null
                && platform.equals(ScoringModels.normalizePlatform(existing.getPlatform()))
                && sameConfirmedJobKey)
                ? existing.getRawSource()
                : null;
        boolean deliveryBackfilled = syncLocalDeliveryFromHistory(
                platform, item, externalJobKey, ambiguousZhilianSuffixes,
                mergeSnapshotRawSource(preservedSource, item.rawSource()), matched, newApplication);
        // 仅凭公司+岗位名弱匹配（无平台原始岗位 ID 且线程键未直接命中本地 jobKey）的记录，
        // 在用户手动点「纳入跟进」确认身份前仅作待认领候选展示，绝不自动创建/推进跟进轨，避免批量投递误跳过。
        boolean hasDirectJobId = !isBlank(rawExternalJobKey)
                || jobIndex.byJobKey().get(rawThreadKey) != null;
        String matchedKey = matched != null ? BossService.buildBossJobKey(matched) : null;
        Long matchedRowId = matched != null ? matched.getId() : null;
        String previousKey = existing != null ? existing.getMatchedJobKey() : null;
        if (trackerService != null && matched != null && hasDirectJobId
                && !isBlank(previousKey) && previousKey.startsWith("comm:")) {
            String bindCompany = firstNonBlank(item.companyName(), matched.getCompanyName(), existing.getCompanyName(), "未知公司");
            String bindTitle = firstNonBlank(item.jobName(), matched.getJobName(), existing.getJobName(), "平台沟通岗位");
            trackerService.bindCommTrackerToLocalJob(platform, previousKey, matchedKey, matched.getId(), bindCompany, bindTitle);
            previousKey = matchedKey;
        }
        boolean keepClaimKey = !isBlank(previousKey)
                && (previousKey.startsWith("comm:")
                || (CLAIM_CLAIMED.equals(previousClaim) && (matched == null || !hasDirectJobId)));
        if (keepClaimKey) {
            matchedKey = previousKey;
            matchedRowId = existing.getMatchedSourceRowId();
        }

        boolean keepDismissed = CLAIM_DISMISSED.equals(previousClaim) && !upgraded;
        boolean passiveOrInviteOnly = isGxrcEnterpriseVisit(item.rawSource()) || isGxrcInviteOnlySource(item.rawSource());
        String targetStage = passiveOrInviteOnly ? null : mapCommStatusToTrackerStage(commStatus);
        var outcome = ApplicationTrackerService.OneWayAdvanceOutcome.NOT_TRACKED;
        if (trackerService != null && !keepDismissed && !passiveOrInviteOnly) {
            // 仅对来源不明的历史旧版存量误判（interview_evidence 为空）同步回正跟进阶段，绝不降级已获结构化/官方标签证实的真实面试
            if (allowInterviewHeal && existing != null
                    && COMM_INTERVIEW_INVITED.equals(previousStatus)
                    && existingEvidence == null) {
                String healJobKey = firstNonBlank(
                        keepClaimKey ? matchedKey : (matched != null && hasDirectJobId ? matchedKey : null),
                        previousKey);
                if (!isBlank(healJobKey)) {
                    String healStage = COMM_REJECTED.equals(commStatus)
                            ? ApplicationTrackerService.STAGE_REPLIED
                            : targetStage;
                    trackerService.healAutoFalseInterviewStage(
                            platform, healJobKey, healStage, existing.getLastActivityAt(), item.lastActivityAt());
                }
            }
            if (keepClaimKey) {
                outcome = trackerService.advanceExistingTrackerOneWay(platform, matchedKey, targetStage, item.lastActivityAt());
            } else if (matched != null && hasDirectJobId) {
                outcome = trackerService.advanceTrackerOneWay(platform, matched, targetStage, strongProgress, item.lastActivityAt());
            }
        }

        String nextClaim = switch (outcome) {
            case CREATED, ADVANCED, ALREADY_TRACKED_UNCHANGED ->
                    CLAIM_CLAIMED.equals(previousClaim) ? CLAIM_CLAIMED : CLAIM_AUTO_LINKED;
            case REMOVED_BY_USER -> (upgraded && strongProgress) || CLAIM_PENDING.equals(previousClaim)
                    ? CLAIM_PENDING : CLAIM_DISMISSED;
            case NOT_TRACKED -> keepDismissed ? CLAIM_DISMISSED : CLAIM_PENDING;
        };
        String company = firstNonBlank(item.companyName(), matched != null ? matched.getCompanyName() : null,
                existing != null ? existing.getCompanyName() : null);
        String title = firstNonBlank(item.jobName(), matched != null ? matched.getJobName() : null,
                existing != null ? existing.getJobName() : null);
        String salary = firstNonBlank(item.salaryText(), matched != null ? matched.getSalary() : null,
                existing != null ? existing.getSalaryText() : null);

        upsertSnapshot(existing, platform, threadKey, externalJobKey, item, matchedKey, matchedRowId,
                company, title, salary, previousStatus, commStatus, statusLabel, unread, nextClaim,
                allowInterviewHeal, olderActivity, now);
        boolean advanced = outcome == ApplicationTrackerService.OneWayAdvanceOutcome.CREATED
                || outcome == ApplicationTrackerService.OneWayAdvanceOutcome.ADVANCED;
        return new IngestedItem(advanced, CLAIM_PENDING.equals(nextClaim) && !CLAIM_PENDING.equals(previousClaim),
                matched != null, deliveryBackfilled);
    }

    private record ZhilianSnapshotAnchor(String threadKey, String externalJobKey, PlatformCommSnapshotEntity existing) {}

    private ZhilianSnapshotAnchor resolveZhilianSnapshotAnchor(
            String rawThreadKey,
            String rawExternalJobKey,
            BossJobDataEntity matched,
            Set<String> ambiguousZhilianSuffixes,
            FetchedCommItem item,
            LocalDateTime now
    ) {
        // 平台原始记录未携带岗位 ID 时，绝不把合成线程键或本地弱匹配岗位编号当成外部岗位 ID 或投递凭证
        if (isBlank(rawExternalJobKey)) {
            return new ZhilianSnapshotAnchor(rawThreadKey, null, findSnapshot(ScoringModels.PLATFORM_ZHILIAN, rawThreadKey));
        }
        String fullKey = ZhilianJobKey.isValidDetailJobNumber(rawExternalJobKey) ? rawExternalJobKey.trim() : null;
        // 仅当平台原始记录本身明确携带纯数字 jobId 时，才允许按唯一数字后缀反查完整编号；
        // 缺少平台岗位 ID 的弱匹配记录绝不可借用本地岗位编号作为外部 ID 或投递凭证。
        String rawNumericId = ZhilianJobKey.isNumericOnlyJobId(rawExternalJobKey) ? rawExternalJobKey.trim() : null;
        String suffix = ZhilianJobKey.extractNumericSuffix(firstNonBlank(fullKey, rawNumericId));
        boolean suffixAmbiguous = suffix != null && ambiguousZhilianSuffixes.contains(suffix);

        String effectiveJobName = firstNonBlank(item.jobName(), matched != null ? matched.getJobName() : null);
        String effectiveCompanyName = firstNonBlank(item.companyName(), matched != null ? matched.getCompanyName() : null);

        if (fullKey == null && rawNumericId != null && !suffixAmbiguous && matched != null) {
            String localKey = BossService.buildBossJobKey(matched);
            if (ZhilianJobKey.isValidDetailJobNumber(localKey)
                    && rawNumericId.equals(ZhilianJobKey.extractNumericSuffix(localKey))) {
                fullKey = localKey;
            }
        }
        if (fullKey == null && rawNumericId != null && !suffixAmbiguous && snapshotMapper != null) {
            PlatformCommSnapshotEntity matchedFull = findUniqueZhilianFullSnapshotBySuffix(
                    rawNumericId, effectiveJobName, effectiveCompanyName);
            if (matchedFull != null) {
                fullKey = matchedFull.getExternalThreadKey();
            }
        }
        String effectiveThreadKey = firstNonBlank(fullKey, rawThreadKey);
        String effectiveJobKey = ZhilianJobKey.preferFullKey(fullKey, rawExternalJobKey);
        PlatformCommSnapshotEntity primary = findSnapshot(ScoringModels.PLATFORM_ZHILIAN, effectiveThreadKey);
        String anchorJobName = firstNonBlank(effectiveJobName, primary != null ? primary.getJobName() : null);
        String anchorCompanyName = firstNonBlank(effectiveCompanyName, primary != null ? primary.getCompanyName() : null);
        PlatformCommSnapshotEntity legacyNumeric = null;
        if (suffix != null && !suffixAmbiguous && !suffix.equals(effectiveThreadKey)) {
            PlatformCommSnapshotEntity candidate = findSnapshot(ScoringModels.PLATFORM_ZHILIAN, suffix);
            if (candidate != null && isCompatibleZhilianSnapshot(candidate, anchorJobName, anchorCompanyName)) {
                legacyNumeric = candidate;
            }
        }
        if (primary != null && legacyNumeric != null && !Objects.equals(primary.getId(), legacyNumeric.getId())) {
            mergeLegacyDuplicateSnapshot(primary, legacyNumeric, matched, now);
            primary = snapshotMapper.selectById(primary.getId());
        } else if (primary == null && legacyNumeric != null) {
            primary = legacyNumeric;
        }
        return new ZhilianSnapshotAnchor(effectiveThreadKey, effectiveJobKey, primary);
    }

    private Set<String> collectAmbiguousZhilianSuffixes(List<FetchedCommItem> items, LocalJobIndex jobIndex) {
        Map<String, Set<String>> fullKeysBySuffix = new HashMap<>();
        java.util.function.Consumer<String> register = raw -> {
            if (isBlank(raw)) return;
            String trimmed = raw.trim();
            String full = ZhilianJobKey.isValidDetailJobNumber(trimmed)
                    ? trimmed
                    : ZhilianJobKey.extractDetailNumberFromUrl(trimmed);
            if (full == null) return;
            String suffix = ZhilianJobKey.extractNumericSuffix(full);
            if (suffix != null) {
                fullKeysBySuffix.computeIfAbsent(suffix, k -> new HashSet<>())
                        .add(full.toUpperCase(Locale.ROOT));
            }
        };
        if (items != null) {
            for (FetchedCommItem item : items) {
                if (item == null) continue;
                register.accept(item.externalThreadKey());
                register.accept(item.externalJobKey());
                register.accept(item.externalUrl());
            }
        }
        if (jobIndex != null && jobIndex.byJobKey() != null) {
            for (String localKey : jobIndex.byJobKey().keySet()) {
                register.accept(localKey);
            }
        }
        if (snapshotMapper != null) {
            List<PlatformCommSnapshotEntity> existingRows = snapshotMapper.selectList(
                    new QueryWrapper<PlatformCommSnapshotEntity>()
                            .eq("platform", ScoringModels.PLATFORM_ZHILIAN));
            if (existingRows != null) {
                for (PlatformCommSnapshotEntity row : existingRows) {
                    if (row == null) continue;
                    register.accept(row.getExternalThreadKey());
                    register.accept(row.getExternalJobKey());
                    register.accept(row.getMatchedJobKey());
                    register.accept(row.getExternalUrl());
                }
            }
        }
        Set<String> ambiguous = new HashSet<>();
        for (Map.Entry<String, Set<String>> entry : fullKeysBySuffix.entrySet()) {
            if (entry.getValue().size() >= 2) {
                ambiguous.add(entry.getKey());
            }
        }
        return ambiguous;
    }

    /**
     * 抓取层仅看本批时可能把纯数字反馈提前并入同后缀唯一 IM；入库前结合本地岗位库与历史快照若发现：
     * 1) 该数字后缀存在多候选冲突；或
     * 2) 原始纯数字反馈携带的公司名/岗位名与命中的本地岗位存在明确冲突；
     * 必须无损拆回原始反馈与原始 IM 两条独立记录，防止 IM 错误继承 ZHILIAN_FEEDBACK 并误标已投递。
     */
    private static List<FetchedCommItem> expandAmbiguousZhilianReconciledItems(
            List<FetchedCommItem> items,
            LocalJobIndex jobIndex,
            Set<String> ambiguousZhilianSuffixes
    ) {
        if (items == null || items.isEmpty()) {
            return items;
        }
        List<FetchedCommItem> expanded = new ArrayList<>(items.size());
        for (FetchedCommItem item : items) {
            if (item != null && item.numericReconcileOrigin() != null) {
                var origin = item.numericReconcileOrigin();
                String suffix = ZhilianJobKey.extractNumericSuffix(firstNonBlank(
                        origin.originalFeedback() != null ? origin.originalFeedback().externalJobKey() : null,
                        item.externalJobKey()));
                boolean suffixAmbiguous = suffix != null && ambiguousZhilianSuffixes != null
                        && ambiguousZhilianSuffixes.contains(suffix);
                BossJobDataEntity localTarget = (jobIndex != null && !isBlank(item.externalJobKey()))
                        ? jobIndex.byJobKey().get(item.externalJobKey().trim())
                        : null;
                boolean identityConflict = conflictsWithOriginalFeedback(origin.originalFeedback(), localTarget);
                if (suffixAmbiguous || identityConflict) {
                    if (origin.originalFeedback() != null) expanded.add(origin.originalFeedback());
                    if (origin.originalFull() != null) expanded.add(origin.originalFull());
                    continue;
                }
            }
            expanded.add(item);
        }
        return expanded;
    }

    private static boolean conflictsWithOriginalFeedback(FetchedCommItem originalFeedback, BossJobDataEntity local) {
        if (originalFeedback == null || local == null) return false;
        if (!isBlank(originalFeedback.companyName()) && !isBlank(local.getCompanyName())
                && !originalFeedback.companyName().trim().equalsIgnoreCase(local.getCompanyName().trim())) {
            return true;
        }
        if (!isBlank(originalFeedback.jobName()) && !isBlank(local.getJobName())
                && !originalFeedback.jobName().trim().equalsIgnoreCase(local.getJobName().trim())) {
            return true;
        }
        return false;
    }

    private static boolean isAmbiguousZhilianKeyPair(String a, String b, Set<String> ambiguousZhilianSuffixes) {
        if (ambiguousZhilianSuffixes == null || ambiguousZhilianSuffixes.isEmpty()) return false;
        if (a != null && b != null && a.trim().equalsIgnoreCase(b.trim())) return false;
        String suffix = ZhilianJobKey.extractNumericSuffix(firstNonBlank(a, b));
        return suffix != null && ambiguousZhilianSuffixes.contains(suffix);
    }

    private PlatformCommSnapshotEntity findUniqueZhilianFullSnapshotBySuffix(
            String suffix, String jobName, String companyName
    ) {
        if (snapshotMapper == null || !ZhilianJobKey.isNumericOnlyJobId(suffix)) return null;
        List<PlatformCommSnapshotEntity> rows = snapshotMapper.selectList(
                new QueryWrapper<PlatformCommSnapshotEntity>()
                        .eq("platform", ScoringModels.PLATFORM_ZHILIAN)
                        .likeLeft("external_thread_key", "J" + suffix));
        List<PlatformCommSnapshotEntity> hits = new ArrayList<>();
        for (PlatformCommSnapshotEntity row : rows) {
            if (row == null || !ZhilianJobKey.isValidDetailJobNumber(row.getExternalThreadKey())) continue;
            if (!suffix.equals(ZhilianJobKey.extractNumericSuffix(row.getExternalThreadKey()))) continue;
            if (isCompatibleZhilianSnapshot(row, jobName, companyName)) {
                hits.add(row);
            }
        }
        return hits.size() == 1 ? hits.get(0) : null;
    }

    private static boolean isCompatibleZhilianSnapshot(
            PlatformCommSnapshotEntity candidate, String jobName, String companyName
    ) {
        if (candidate == null) return false;
        if (!isBlank(jobName) && !isBlank(candidate.getJobName())
                && !jobName.trim().equalsIgnoreCase(candidate.getJobName().trim())) {
            return false;
        }
        if (!isBlank(companyName) && !isBlank(candidate.getCompanyName())
                && !companyName.trim().equalsIgnoreCase(candidate.getCompanyName().trim())) {
            return false;
        }
        return true;
    }

    private void mergeLegacyDuplicateSnapshot(
            PlatformCommSnapshotEntity primary,
            PlatformCommSnapshotEntity legacy,
            BossJobDataEntity matched,
            LocalDateTime now
    ) {
        if (snapshotMapper == null || primary == null || legacy == null
                || Objects.equals(primary.getId(), legacy.getId())) {
            return;
        }
        String mergedStatus = commStatusRank(legacy.getCommStatus()) > commStatusRank(primary.getCommStatus())
                ? legacy.getCommStatus() : primary.getCommStatus();
        String mergedStatusLabel = commStatusRank(legacy.getCommStatus()) > commStatusRank(primary.getCommStatus())
                ? firstNonBlank(legacy.getCommStatusLabel(), commStatusLabel(mergedStatus))
                : firstNonBlank(primary.getCommStatusLabel(), legacy.getCommStatusLabel(), commStatusLabel(mergedStatus));
        int mergedUnread = Math.max(
                primary.getUnreadCount() != null ? primary.getUnreadCount() : 0,
                legacy.getUnreadCount() != null ? legacy.getUnreadCount() : 0);
        String mergedClaim = claimStatusRank(legacy.getClaimStatus()) > claimStatusRank(primary.getClaimStatus())
                ? legacy.getClaimStatus() : primary.getClaimStatus();
        String mergedSource = mergeSnapshotRawSource(primary.getRawSource(), legacy.getRawSource());
        boolean mergedHasImChat = hasRealZhilianImChat(primary) || hasRealZhilianImChat(legacy);
        String mergedCard = pickHigherPriorityCardType(primary.getCardType(), legacy.getCardType());
        boolean primaryInvite = COMM_INTERVIEW_INVITED.equals(primary.getCommStatus());
        boolean legacyInvite = COMM_INTERVIEW_INVITED.equals(legacy.getCommStatus());
        int pAck = primary.getInviteAcked() != null ? primary.getInviteAcked() : INVITE_ACK_INITIAL;
        int lAck = legacy.getInviteAcked() != null ? legacy.getInviteAcked() : INVITE_ACK_INITIAL;
        int mergedInviteAcked;
        if (!COMM_INTERVIEW_INVITED.equals(mergedStatus)) {
            mergedInviteAcked = INVITE_ACK_INITIAL;
        } else if ((primaryInvite && pAck == INVITE_ACK_RETRIGGERED)
                || (legacyInvite && lAck == INVITE_ACK_RETRIGGERED)) {
            mergedInviteAcked = INVITE_ACK_RETRIGGERED;
        } else if ((!primaryInvite || pAck == INVITE_ACK_CONFIRMED)
                && (!legacyInvite || lAck == INVITE_ACK_CONFIRMED)) {
            mergedInviteAcked = INVITE_ACK_CONFIRMED;
        } else {
            mergedInviteAcked = INVITE_ACK_INITIAL;
        }
        String mergedInterviewEvidence = COMM_INTERVIEW_INVITED.equals(mergedStatus)
                ? pickHigherInterviewEvidence(primary.getInterviewEvidence(), legacy.getInterviewEvidence())
                : null;
        String mergedInterviewEventKey = null;
        LocalDateTime mergedInterviewEventAt = null;
        if (COMM_INTERVIEW_INVITED.equals(mergedStatus)) {
            String pEvKey = trimNullable(primary.getInterviewEventKey());
            String lEvKey = trimNullable(legacy.getInterviewEventKey());
            if (pEvKey != null && lEvKey == null) {
                mergedInterviewEventKey = pEvKey;
                mergedInterviewEventAt = primary.getInterviewEventAt();
            } else if (pEvKey == null && lEvKey != null) {
                mergedInterviewEventKey = lEvKey;
                mergedInterviewEventAt = legacy.getInterviewEventAt();
            } else if (pEvKey != null) {
                boolean preferLegacy = legacy.getInterviewEventAt() != null
                        && (primary.getInterviewEventAt() == null || legacy.getInterviewEventAt().isAfter(primary.getInterviewEventAt()));
                mergedInterviewEventKey = preferLegacy ? lEvKey : pEvKey;
                mergedInterviewEventAt = preferLegacy ? legacy.getInterviewEventAt() : primary.getInterviewEventAt();
            }
        }
        boolean legacyLocked = Integer.valueOf(1).equals(legacy.getManualFollowupLocked());
        boolean primaryLocked = Integer.valueOf(1).equals(primary.getManualFollowupLocked());
        int mergedLocked = (primaryLocked || legacyLocked) ? 1 : 0;
        String mergedFollowup = primaryLocked ? normalizeFollowupState(primary.getFollowupState())
                : legacyLocked ? normalizeFollowupState(legacy.getFollowupState())
                : firstNonBlank(
                        FOLLOWUP_NONE.equals(normalizeFollowupState(primary.getFollowupState())) ? null : primary.getFollowupState(),
                        FOLLOWUP_NONE.equals(normalizeFollowupState(legacy.getFollowupState())) ? null : legacy.getFollowupState(),
                        FOLLOWUP_NONE);
        String mergedMatchedKey = firstNonBlank(primary.getMatchedJobKey(), legacy.getMatchedJobKey());
        Long mergedMatchedRowId = primary.getMatchedSourceRowId() != null
                ? primary.getMatchedSourceRowId() : legacy.getMatchedSourceRowId();
        String targetLocalKey = matched != null ? BossService.buildBossJobKey(matched) : null;
        if (trackerService != null && !isBlank(legacy.getMatchedJobKey()) && legacy.getMatchedJobKey().startsWith("comm:")) {
            if (matched != null && !isBlank(targetLocalKey)) {
                trackerService.bindCommTrackerToLocalJob(
                        ScoringModels.PLATFORM_ZHILIAN,
                        legacy.getMatchedJobKey(),
                        targetLocalKey,
                        matched.getId(),
                        firstNonBlank(primary.getCompanyName(), matched.getCompanyName(), legacy.getCompanyName(), "未知公司"),
                        firstNonBlank(primary.getJobName(), matched.getJobName(), legacy.getJobName(), "平台沟通岗位"));
                mergedMatchedKey = targetLocalKey;
                mergedMatchedRowId = matched.getId();
            } else if (isBlank(primary.getMatchedJobKey())) {
                mergedMatchedKey = legacy.getMatchedJobKey();
            }
        }
        boolean legacyOnlyBrokenNumericInvalid = AVAIL_LINK_INVALID.equals(normalizeAvailabilityStatus(legacy.getJobAvailabilityStatus()))
                && ZhilianJobKey.isNumericOnlyJobId(legacy.getExternalThreadKey())
                && ZhilianJobKey.isValidDetailJobNumber(primary.getExternalThreadKey());
        String mergedAvail = legacyOnlyBrokenNumericInvalid
                ? normalizeAvailabilityStatus(primary.getJobAvailabilityStatus())
                : pickHigherAvailabilityStatus(primary.getJobAvailabilityStatus(), legacy.getJobAvailabilityStatus());
        String mergedAvailNote = AVAIL_CLOSED_CONFIRMED.equals(mergedAvail)
                ? firstNonBlank(
                        AVAIL_CLOSED_CONFIRMED.equals(primary.getJobAvailabilityStatus()) ? primary.getJobAvailabilityNote() : null,
                        AVAIL_CLOSED_CONFIRMED.equals(legacy.getJobAvailabilityStatus()) ? legacy.getJobAvailabilityNote() : null)
                : firstNonBlank(primary.getJobAvailabilityNote(), legacy.getJobAvailabilityNote());
        LocalDateTime mergedAvailAt = primary.getJobAvailabilityCheckedAt() != null
                ? primary.getJobAvailabilityCheckedAt() : legacy.getJobAvailabilityCheckedAt();

        if (commReplyDraftMapper != null && legacy.getId() != null && primary.getId() != null) {
            try {
                commReplyDraftMapper.update(null, new UpdateWrapper<CommReplyDraftEntity>()
                        .eq("snapshot_id", legacy.getId())
                        .set("snapshot_id", primary.getId())
                        .set("external_thread_key", primary.getExternalThreadKey()));
            } catch (Exception ignored) {}
        }

        snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                .eq("id", primary.getId())
                .set("comm_status", mergedStatus)
                .set("comm_status_label", mergedStatusLabel)
                .set("unread_count", mergedUnread)
                .set("claim_status", mergedClaim)
                .set(!isBlank(mergedSource), "raw_source", clamp(mergedSource, 40))
                .set(mergedHasImChat, "has_im_chat", 1)
                .set("card_type", mergedCard)
                .set("invite_acked", mergedInviteAcked)
                .set("interview_evidence", mergedInterviewEvidence)
                .set("interview_event_key", mergedInterviewEventKey)
                .set("interview_event_at", mergedInterviewEventAt)
                .set("followup_state", mergedFollowup)
                .set("manual_followup_locked", mergedLocked)
                .set(!isBlank(mergedMatchedKey), "matched_job_key", mergedMatchedKey)
                .set(mergedMatchedRowId != null, "matched_source_row_id", mergedMatchedRowId)
                .set(isBlank(primary.getCompanyName()) && !isBlank(legacy.getCompanyName()), "company_name", clamp(legacy.getCompanyName(), 160))
                .set(isBlank(primary.getJobName()) && !isBlank(legacy.getJobName()), "job_name", clamp(legacy.getJobName(), 160))
                .set(isBlank(primary.getSalaryText()) && !isBlank(legacy.getSalaryText()), "salary_text", clamp(legacy.getSalaryText(), 60))
                .set(isBlank(primary.getHrName()) && !isBlank(legacy.getHrName()), "hr_name", clamp(legacy.getHrName(), 60))
                .set(isBlank(primary.getHrTitle()) && !isBlank(legacy.getHrTitle()), "hr_title", clamp(legacy.getHrTitle(), 80))
                .set(isBlank(primary.getLastMessagePreview()) && !isBlank(legacy.getLastMessagePreview()),
                        "last_message_preview", legacy.getLastMessagePreview())
                .set(primary.getLastActivityAt() == null && legacy.getLastActivityAt() != null,
                        "last_activity_at", legacy.getLastActivityAt())
                .set(isBlank(primary.getLastActivityLabel()) && !isBlank(legacy.getLastActivityLabel()),
                        "last_activity_label", legacy.getLastActivityLabel())
                .set("job_availability_status", mergedAvail)
                .set("job_availability_note", mergedAvailNote)
                .set(mergedAvailAt != null, "job_availability_checked_at", mergedAvailAt)
                .set("updated_at", now != null ? now : LocalDateTime.now()));
        snapshotMapper.deleteById(legacy.getId());
    }

    private void reconcileLegacyZhilianSnapshots(
            LocalJobIndex jobIndex,
            Set<String> ambiguousZhilianSuffixes,
            LocalDateTime now
    ) {
        if (snapshotMapper == null) return;
        List<PlatformCommSnapshotEntity> rows = snapshotMapper.selectList(
                new QueryWrapper<PlatformCommSnapshotEntity>()
                        .eq("platform", ScoringModels.PLATFORM_ZHILIAN));
        if (rows == null || rows.isEmpty()) return;

        Map<String, List<PlatformCommSnapshotEntity>> fullBySuffix = new HashMap<>();
        List<PlatformCommSnapshotEntity> numericRows = new ArrayList<>();
        for (PlatformCommSnapshotEntity row : rows) {
            if (row == null || isBlank(row.getExternalThreadKey())) continue;
            String tk = row.getExternalThreadKey().trim();
            if (ZhilianJobKey.isNumericOnlyJobId(tk)) {
                numericRows.add(row);
            } else if (ZhilianJobKey.isValidDetailJobNumber(tk)) {
                String suffix = ZhilianJobKey.extractNumericSuffix(tk);
                if (suffix != null) {
                    fullBySuffix.computeIfAbsent(suffix, k -> new ArrayList<>()).add(row);
                }
            }
        }
        for (PlatformCommSnapshotEntity numeric : numericRows) {
            String digits = numeric.getExternalThreadKey().trim();
            boolean suffixAmbiguous = ambiguousZhilianSuffixes != null && ambiguousZhilianSuffixes.contains(digits);
            if (!suffixAmbiguous) {
                List<PlatformCommSnapshotEntity> fullCandidates = fullBySuffix.getOrDefault(digits, List.of()).stream()
                        .filter(c -> isCompatibleZhilianSnapshot(c, numeric.getJobName(), numeric.getCompanyName()))
                        .toList();
                if (fullCandidates.size() == 1) {
                    PlatformCommSnapshotEntity primary = fullCandidates.get(0);
                    BossJobDataEntity local = jobIndex != null ? jobIndex.byJobKey().get(primary.getExternalThreadKey()) : null;
                    mergeLegacyDuplicateSnapshot(primary, numeric, local, now);
                    continue;
                }
                if (jobIndex != null) {
                    BossJobDataEntity matched = matchZhilianLocalByNumericSuffix(
                            jobIndex, digits, numeric.getJobName(), numeric.getCompanyName());
                    if (matched != null) {
                        String fullKey = BossService.buildBossJobKey(matched);
                        if (ZhilianJobKey.isValidDetailJobNumber(fullKey)
                                && findSnapshot(ScoringModels.PLATFORM_ZHILIAN, fullKey) == null) {
                            String canonicalUrl = firstNonBlank(
                                    ZhilianJobKey.canonicalDetailUrl(fullKey), matched.getJobUrl(), "https://i.zhaopin.com/schedule");
                            String nextMatchedKey = numeric.getMatchedJobKey();
                            if (trackerService != null && !isBlank(nextMatchedKey) && nextMatchedKey.startsWith("comm:")) {
                                trackerService.bindCommTrackerToLocalJob(
                                        ScoringModels.PLATFORM_ZHILIAN,
                                        nextMatchedKey,
                                        fullKey,
                                        matched.getId(),
                                        firstNonBlank(numeric.getCompanyName(), matched.getCompanyName(), "未知公司"),
                                        firstNonBlank(numeric.getJobName(), matched.getJobName(), "平台沟通岗位"));
                            }
                            boolean wasNumericInvalid = AVAIL_LINK_INVALID.equals(numeric.getJobAvailabilityStatus());
                            snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                                    .eq("id", numeric.getId())
                                    .set("external_thread_key", fullKey)
                                    .set("external_job_key", fullKey)
                                    .set("external_url", canonicalUrl)
                                    .set("matched_job_key", fullKey)
                                    .set("matched_source_row_id", matched.getId())
                                    .set(isBlank(numeric.getCompanyName()) && !isBlank(matched.getCompanyName()),
                                            "company_name", clamp(matched.getCompanyName(), 160))
                                    .set(isBlank(numeric.getSalaryText()) && !isBlank(matched.getSalary()),
                                            "salary_text", clamp(matched.getSalary(), 60))
                                    .set(wasNumericInvalid,
                                            "job_availability_status", AVAIL_UNKNOWN)
                                    .set(wasNumericInvalid,
                                            "job_availability_note", null)
                                    .set("updated_at", now));
                            if (wasNumericInvalid && matched.getId() != null) {
                                clearLocalJobLinkInvalid(ScoringModels.PLATFORM_ZHILIAN, matched.getId());
                            }
                            fullBySuffix.computeIfAbsent(digits, k -> new ArrayList<>()).add(
                                    snapshotMapper.selectById(numeric.getId()));
                            continue;
                        }
                    }
                }
            }
            // 仍无法补齐完整编号的历史脏数字链接：原地清洗为求职进展列表页，杜绝继续展示必 404 链接
            if (ZhilianJobKey.isBrokenNumericDetailUrl(numeric.getExternalUrl())) {
                snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                        .eq("id", numeric.getId())
                        .set("external_url", "https://i.zhaopin.com/schedule")
                        .set("updated_at", now));
            }
        }
    }

    private static int claimStatusRank(String claimStatus) {
        if (CLAIM_CLAIMED.equals(claimStatus)) return 4;
        if (CLAIM_AUTO_LINKED.equals(claimStatus)) return 3;
        if (CLAIM_PENDING.equals(claimStatus)) return 2;
        if (CLAIM_DISMISSED.equals(claimStatus)) return 1;
        return 0;
    }

    private static String pickHigherAvailabilityStatus(String a, String b) {
        int ra = availabilityRank(a);
        int rb = availabilityRank(b);
        return rb > ra ? normalizeAvailabilityStatus(b) : normalizeAvailabilityStatus(a);
    }

    private static int availabilityRank(String status) {
        String s = normalizeAvailabilityStatus(status);
        return switch (s) {
            case AVAIL_CLOSED_CONFIRMED -> 4;
            case AVAIL_ACTIVE -> 3;
            case AVAIL_LINK_INVALID -> 2;
            default -> 1;
        };
    }

    public static String normalizeAvailabilityStatus(String raw) {
        if (isBlank(raw)) return AVAIL_UNKNOWN;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case AVAIL_ACTIVE -> AVAIL_ACTIVE;
            case AVAIL_CLOSED_CONFIRMED -> AVAIL_CLOSED_CONFIRMED;
            case AVAIL_MANUAL_CLOSED -> AVAIL_MANUAL_CLOSED;
            case AVAIL_LINK_INVALID -> AVAIL_LINK_INVALID;
            default -> AVAIL_UNKNOWN;
        };
    }

    public static String availabilityLabel(String status) {
        return switch (normalizeAvailabilityStatus(status)) {
            case AVAIL_CLOSED_CONFIRMED -> "原岗已停招";
            case AVAIL_MANUAL_CLOSED -> "已标停招";
            case AVAIL_LINK_INVALID -> "原链接失效";
            default -> null;
        };
    }

    private boolean syncLocalDeliveryFromHistory(
            String platform,
            FetchedCommItem item,
            String resolvedExternalJobKey,
            Set<String> ambiguousZhilianSuffixes,
            String effectiveRawSource,
            BossJobDataEntity matched,
            boolean newApplication
    ) {
        String rawItemJobKey = trimNullable(item.externalJobKey());
        // 同名岗位可用于展示待认领动态，投递状态只接受本次平台记录明确携带的岗位 ID（严禁将无 ID 弱匹配当成投递凭证）。
        if (matched == null || matched.getId() == null || !platform.equals(item.platform())
                || isBlank(rawItemJobKey)
                || (!ScoringModels.PLATFORM_GXRC.equals(platform) && PlatformJobAdapter.isDeliveredStatus(matched.getDeliveryStatus()))) {
            return false;
        }
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform) && zhilianService != null
                && isZhilianApplicationHistory(effectiveRawSource)) {
            // 智联回写已投递严格要求：平台原记录自带完整职位编号且与本地岗位一致，
            // 或自带唯一无冲突的 11 位数字后缀并经本地岗位精确补齐。
            String localKey = BossService.buildBossJobKey(matched);
            if (item.numericReconcileOrigin() != null
                    && conflictsWithOriginalFeedback(item.numericReconcileOrigin().originalFeedback(), matched)) {
                return false;
            }
            if (ZhilianJobKey.isValidDetailJobNumber(rawItemJobKey)) {
                if (!ZhilianJobKey.matchesKey(rawItemJobKey, localKey)) {
                    return false;
                }
            } else if (ZhilianJobKey.isNumericOnlyJobId(rawItemJobKey)) {
                String digits = rawItemJobKey.trim();
                if ((ambiguousZhilianSuffixes != null && ambiguousZhilianSuffixes.contains(digits))
                        || !ZhilianJobKey.isValidDetailJobNumber(resolvedExternalJobKey)
                        || !digits.equals(ZhilianJobKey.extractNumericSuffix(resolvedExternalJobKey))
                        || !ZhilianJobKey.matchesKey(resolvedExternalJobKey, localKey)) {
                    return false;
                }
            } else {
                return false;
            }
            zhilianService.syncAlreadyDeliveredById(matched.getId());
            return true;
        } else if (ScoringModels.PLATFORM_JOB51.equals(platform) && job51Service != null
                && isJob51ApplicationHistory(effectiveRawSource)) {
            job51Service.syncAlreadyDelivered(matched.getId());
            return true;
        } else if (ScoringModels.PLATFORM_GXRC.equals(platform) && gxrcService != null
                && isGxrcDeliveryHistory(effectiveRawSource)) {
            // M3.4：仅使用历史回填路径（不改 updated_at、保留 deliverTime 日期精度，缺失时标 delivered_at_unknown=1）
            String[] timeAndPrecision = extractGxrcDeliverTimeFromActivityLabel(item.lastActivityLabel());
            return newApplication
                    ? gxrcService.backfillHistoricalDelivery(matched.getId(), timeAndPrecision[0], timeAndPrecision[1], true)
                    : gxrcService.backfillHistoricalDelivery(matched.getId(), timeAndPrecision[0], timeAndPrecision[1]);
        }
        return false;
    }

    private static final Pattern BASIC_HTML_ENTITY =
            Pattern.compile("&(quot|apos|amp|lt|gt|nbsp|#39|#x27);", Pattern.CASE_INSENSITIVE);

    private static boolean hasNewHrMessage(FetchedCommItem item, PlatformCommSnapshotEntity existing) {
        if (!item.lastMessageFromHr() || isPassiveWpinSource(item.rawSource())
                || existing == null || isOlderActivity(item, existing)) return false;
        LocalDateTime activityAt = item.lastActivityAt();
        if (activityAt != null && (existing.getLastActivityAt() == null
                || activityAt.isAfter(existing.getLastActivityAt()))) return true;
        String preview = clampPreview(item.lastMessagePreview(), 140);
        String existingPreview = clampPreview(existing.getLastMessagePreview(), 140);
        return preview != null && !preview.equals(existingPreview);
    }

    private static boolean isOlderActivity(FetchedCommItem item, PlatformCommSnapshotEntity existing) {
        return item.lastActivityAt() != null && existing.getLastActivityAt() != null
                && item.lastActivityAt().isBefore(existing.getLastActivityAt());
    }

    /**
     * 将待认领动态一键纳入「面试与 Offer」主跟进列表（支持本地已采岗与手机库外岗）。
     */
    public ApplicationTrackerDto claimSnapshot(Long snapshotId) {
        if (snapshotMapper == null || trackerService == null || snapshotId == null) {
            throw new IllegalArgumentException("无效的待认领动态 ID");
        }
        return ScoringWriteLock.executeInWriteTransaction(transactionManager,
                this::primeSnapshotWriteLock, () -> claimSnapshotInTransaction(snapshotId));
    }

    private ApplicationTrackerDto claimSnapshotInTransaction(Long snapshotId) {
        PlatformCommSnapshotEntity snap = snapshotMapper.selectById(snapshotId);
        if (snap == null) {
            throw new IllegalArgumentException("未找到该条平台动态");
        }
        String platform = ScoringModels.normalizePlatform(snap.getPlatform());
        String targetStage = mapCommStatusToTrackerStage(snap.getCommStatus());
        if (targetStage == null) targetStage = ApplicationTrackerService.STAGE_APPLIED;

        ApplicationTrackerDto tracker = null;
        String boundJobKey = snap.getMatchedJobKey();
        boolean clearedStaleLocalRow = false;
        if (snap.getMatchedSourceRowId() != null && (boundJobKey == null || !boundJobKey.startsWith("comm:"))) {
            BossJobDataEntity job = loadLocalJob(platform, snap.getMatchedSourceRowId());
            if (job != null && matchesSnapshotIdentity(platform, snap, job)) {
                tracker = trackerService.claimLocalTracker(platform, job.getId(), targetStage);
                boundJobKey = tracker.getJobKey();
            } else {
                boundJobKey = null;
                clearedStaleLocalRow = true;
            }
        }
        if (tracker == null) {
            String offDbKey = !isBlank(boundJobKey) ? boundJobKey : ("comm:" + snap.getExternalThreadKey());
            tracker = trackerService.upsertOffDbTracker(platform, offDbKey,
                    snap.getCompanyName(), snap.getJobName(), targetStage);
            boundJobKey = offDbKey;
        }

        snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                .eq("id", snapshotId)
                .set("matched_job_key", boundJobKey)
                .set(clearedStaleLocalRow, "matched_source_row_id", null)
                .set("claim_status", CLAIM_CLAIMED)
                .set("updated_at", LocalDateTime.now()));
        return tracker;
    }

    /**
     * 忽略一条待认领动态（后续若无更强回复/邀面试升级，不再弹出打扰）。
     */
    public boolean dismissSnapshot(Long snapshotId) {
        if (snapshotMapper == null || snapshotId == null) return false;
        LocalDateTime now = LocalDateTime.now();
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeSnapshotWriteLock,
                () -> snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                        .eq("id", snapshotId)
                        .set("claim_status", CLAIM_DISMISSED)
                        .set("updated_at", now)) > 0
        );
    }

    /**
     * 将误忽略（DISMISSED）的平台动态恢复回「待认领（PENDING）」，便于重新筛选。
     */
    public boolean restoreSnapshot(Long snapshotId) {
        if (snapshotMapper == null || snapshotId == null) return false;
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeSnapshotWriteLock,
                () -> {
                    PlatformCommSnapshotEntity current = snapshotMapper.selectById(snapshotId);
                    if (current == null) return false;
                    boolean linked = CLAIM_CLAIMED.equals(current.getClaimStatus())
                            || CLAIM_AUTO_LINKED.equals(current.getClaimStatus());
                    boolean removedLink = linked && trackerService != null
                            && trackerService.getTrackerByJobKey(current.getPlatform(), current.getMatchedJobKey()) == null;
                    if (!CLAIM_DISMISSED.equals(current.getClaimStatus()) && !removedLink) return false;
                    return snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                            .eq("id", snapshotId)
                            .set("claim_status", CLAIM_PENDING)
                            .set("updated_at", LocalDateTime.now())) > 0;
                }
        );
    }

    /**
     * M4：人工切换跟进状态（标记 NEEDS_HUMAN / DONE 时自动上锁防同步降级；重置其他状态时解锁）。
     */
    public PlatformCommSnapshotDto updateFollowupState(Long snapshotId, String rawState) {
        if (snapshotMapper == null || snapshotId == null) {
            throw new IllegalArgumentException("无效的沟通记录 ID");
        }
        String target = normalizeFollowupState(rawState);
        boolean lock = FOLLOWUP_NEEDS_HUMAN.equals(target) || FOLLOWUP_DONE.equals(target);
        LocalDateTime now = LocalDateTime.now();
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeSnapshotWriteLock,
                () -> {
                    PlatformCommSnapshotEntity existing = snapshotMapper.selectById(snapshotId);
                    if (existing == null) {
                        throw new IllegalArgumentException("未找到该条平台沟通动态");
                    }
                    snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                            .eq("id", snapshotId)
                            .set("followup_state", target)
                            .set("manual_followup_locked", lock ? 1 : 0)
                            .set("updated_at", now));
                    existing.setFollowupState(target);
                    existing.setManualFollowupLocked(lock ? 1 : 0);
                    existing.setUpdatedAt(now);
                    return toDto(existing);
                }
        );
    }

    public record EnrichedSnapshotResult(
            PlatformCommSnapshotDto snapshot,
            Long sourceRowId,
            ScoringModels.RecommendationItemDto item,
            boolean fetchedFromPlatform,
            int rescoredCount,
            boolean jobClosed,
            boolean linkInvalid,
            String statusMessage
    ) {
        public EnrichedSnapshotResult(
                PlatformCommSnapshotDto snapshot,
                Long sourceRowId,
                ScoringModels.RecommendationItemDto item,
                boolean fetchedFromPlatform,
                int rescoredCount
        ) {
            this(snapshot, sourceRowId, item, fetchedFromPlatform, rescoredCount, false, false, null);
        }
    }

    /**
     * 按需只读补抓库外沟通动态的原岗 JD 并入库跑 10 维初筛（供「平台动态」右侧 JD 抽屉原地升级）。
     */
    public EnrichedSnapshotResult enrichSnapshotJobDetail(Long snapshotId) {
        return enrichSnapshotJobDetail(snapshotId, false);
    }

    public EnrichedSnapshotResult enrichSnapshotJobDetail(Long snapshotId, boolean forceRefresh) {
        if (snapshotMapper == null || snapshotId == null) {
            throw new IllegalArgumentException("无效的平台动态 ID");
        }
        PlatformCommSnapshotEntity snap = snapshotMapper.selectById(snapshotId);
        if (snap == null) {
            throw new IllegalArgumentException("未找到该条平台动态");
        }
        String platform = ScoringModels.normalizePlatform(snap.getPlatform());

        // 若已关联本地有效岗位且 JD 完整，直接返回，避免无意义拉起浏览器
        BossJobDataEntity matchedExistingLocal = null;
        if (snap.getMatchedSourceRowId() != null) {
            BossJobDataEntity existingLocal = loadLocalJob(platform, snap.getMatchedSourceRowId());
            if (existingLocal != null && matchesSnapshotIdentity(platform, snap, existingLocal)) {
                matchedExistingLocal = existingLocal;
                String cleanLocalJd = com.zeqi.application.util.JobTextSanitizer.cleanRichText(existingLocal.getJobDescription());
                if (!forceRefresh && !isBlank(cleanLocalJd)) {
                    String localKey = BossService.buildBossJobKey(existingLocal);
                    if (!localKey.equals(snap.getMatchedJobKey())) {
                        bindSnapshotToJob(snap, new PersistedJobRef(existingLocal.getId(), localKey),
                                snap.getExternalJobKey(), existingLocal.getJobName(), existingLocal.getCompanyName(),
                                existingLocal.getSalary(), existingLocal.getJobUrl());
                    }
                    ScoringModels.RecommendationItemDto item = bossRecommendationService != null
                            ? bossRecommendationService.getRecommendationById(platform, snap.getMatchedSourceRowId(), null) : null;
                    PlatformCommSnapshotEntity latest = snapshotMapper.selectById(snapshotId);
                    PlatformCommSnapshotDto dto = toDtoWithLocalMeta(latest != null ? latest : snap, existingLocal);
                    return new EnrichedSnapshotResult(dto, snap.getMatchedSourceRowId(), item, false, 0);
                }
                if (!forceRefresh && BossService.isObjectivePlatformClosed(existingLocal)) {
                    String msg = "原平台已确认该岗位停招或下线，无法拉取 JD";
                    updateSnapshotAvailability(snapshotId, AVAIL_CLOSED_CONFIRMED, msg, LocalDateTime.now());
                    PlatformCommSnapshotEntity latest = snapshotMapper.selectById(snapshotId);
                    return new EnrichedSnapshotResult(
                            toDtoWithLocalMeta(latest != null ? latest : snap, existingLocal),
                            snap.getMatchedSourceRowId(), null, false, 0, true, false, msg);
                }
            }
        }

        // 已明确实测确认原岗停招且未要求强制复测时，直接返回已持久化结果，杜绝重复打开浏览器请求
        if (!forceRefresh && AVAIL_CLOSED_CONFIRMED.equals(normalizeAvailabilityStatus(snap.getJobAvailabilityStatus()))) {
            String msg = firstNonBlank(snap.getJobAvailabilityNote(), "该岗位此前已实测确认在原平台停招或下线，无法拉取 JD");
            return new EnrichedSnapshotResult(
                    toDtoWithLocalMeta(snap, null), snap.getMatchedSourceRowId(), null, false, 0, true, false, msg);
        }

        if (commFetcher == null) {
            throw new IllegalStateException("未注册跨平台只读拉取器");
        }
        if (!detailFetchRunning.compareAndSet(false, true)) {
            throw new SyncInProgressException();
        }
        try {
            FetchedJobDetail detail = commFetcher.fetchSingleJobDetail(
                    platform, snap.getExternalUrl(), snap.getExternalJobKey());
            if (detail == null) {
                throw new IllegalStateException("未能读取到原岗详情");
            }
            if (PlatformCommFetcher.STATUS_CLOSED.equals(detail.status())) {
                String closedMsg = firstNonBlank(detail.message(), "该岗位在原平台已关闭或下线，无法拉取 JD");
                updateSnapshotAvailability(snapshotId, AVAIL_CLOSED_CONFIRMED, closedMsg, LocalDateTime.now());
                if (snap.getMatchedSourceRowId() != null) {
                    BossJobDataEntity existingLocal = loadLocalJob(platform, snap.getMatchedSourceRowId());
                    if (existingLocal != null && matchesSnapshotIdentity(platform, snap, existingLocal)) {
                        markExistingLocalJobClosed(platform, snap.getMatchedSourceRowId());
                        syncSnapshotsAvailabilityForLocalJob(platform, snap.getMatchedSourceRowId(), AVAIL_CLOSED_CONFIRMED, closedMsg);
                        clearLocalJobLinkInvalid(platform, snap.getMatchedSourceRowId());
                    }
                }
                PlatformCommSnapshotEntity refreshed = snapshotMapper.selectById(snapshotId);
                BossJobDataEntity refreshedLocal = refreshed != null && refreshed.getMatchedSourceRowId() != null
                        ? loadLocalJob(platform, refreshed.getMatchedSourceRowId()) : null;
                return new EnrichedSnapshotResult(
                        toDtoWithLocalMeta(refreshed != null ? refreshed : snap, refreshedLocal),
                        snap.getMatchedSourceRowId(), null, true, 0, true, false, closedMsg);
            }
            if (PlatformCommFetcher.STATUS_LINK_INVALID.equals(detail.status())) {
                String invalidMsg = firstNonBlank(detail.message(),
                        "原平台岗位链接已失效或页面不存在（404），请前往原平台投递记录核对");
                updateSnapshotAvailability(snapshotId, AVAIL_LINK_INVALID, invalidMsg, LocalDateTime.now());
                if (snap.getMatchedSourceRowId() != null) {
                    BossJobDataEntity existingLocal = loadLocalJob(platform, snap.getMatchedSourceRowId());
                    if (existingLocal != null && matchesSnapshotIdentity(platform, snap, existingLocal)) {
                        // 仅当本次确实核验了与本地岗位一致的有效详情链（而非快照独有的残缺数字键）时，才向 job_link_status 与兄弟快照写入失效态
                        boolean snapshotOnlyBrokenZhilian = ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                                && ZhilianJobKey.extractDetailNumberFromUrl(snap.getExternalUrl()) == null
                                && !ZhilianJobKey.isValidDetailJobNumber(snap.getExternalJobKey())
                                && ZhilianJobKey.extractDetailNumberFromUrl(existingLocal.getJobUrl()) != null;
                        if (!snapshotOnlyBrokenZhilian) {
                            recordLocalJobLinkInvalid(platform, snap.getMatchedSourceRowId(), invalidMsg);
                        }
                    }
                }
                PlatformCommSnapshotEntity refreshed = snapshotMapper.selectById(snapshotId);
                BossJobDataEntity refreshedLocal = refreshed != null && refreshed.getMatchedSourceRowId() != null
                        ? loadLocalJob(platform, refreshed.getMatchedSourceRowId()) : null;
                return new EnrichedSnapshotResult(
                        toDtoWithLocalMeta(refreshed != null ? refreshed : snap, refreshedLocal),
                        snap.getMatchedSourceRowId(), null, true, 0, false, true, invalidMsg);
            }
            if (PlatformCommFetcher.STATUS_RISK_PAUSED.equals(detail.status())) {
                throw new PlatformAccessBlockedException(
                        detail.status(),
                        firstNonBlank(detail.message(), "平台详情页需要安全验证，已暂停保护账号")
                );
            }
            if (PlatformCommFetcher.STATUS_NOT_LOGGED_IN.equals(detail.status())) {
                throw new PlatformAccessBlockedException(
                        detail.status(),
                        firstNonBlank(detail.message(), "平台登录态已失效，请重新登录后再试")
                );
            }
            if (!PlatformCommFetcher.STATUS_SUCCESS.equals(detail.status())) {
                throw new IllegalStateException(firstNonBlank(detail.message(), "拉取原岗详情失败"));
            }
            if (isBlank(detail.jobDescription())) throw new IllegalStateException("原岗页面暂未提供 JD 正文");
            String detailKey = trimNullable(detail.externalJobKey());
            String snapshotKey = trimNullable(snap.getExternalJobKey());
            if (detailKey == null || (snapshotKey != null
                    && !PlaywrightPlatformCommFetcher.isMatchingPlatformDetailKey(platform, snapshotKey, detailKey))) {
                throw new IllegalArgumentException("原岗详情与这条平台动态不一致，已停止补抓");
            }

            PersistedJobRef persisted;
            if (matchedExistingLocal != null && matchedExistingLocal.getId() != null) {
                // 已关联本地岗位强制核验/补全详情时，仅走纯详情更新通道，严禁走采集 upsert 篡改 seen_count/last_seen_at 或把已撤销投递翻回「已投递」
                if (ScoringModels.PLATFORM_BOSS.equals(platform)) {
                    String expectedRecruiter = bossRecruiterFromThread(snap.getExternalThreadKey(), firstNonBlank(detailKey, snapshotKey));
                    if (expectedRecruiter != null && !isBlank(detail.encryptUserId())
                            && !expectedRecruiter.equals(detail.encryptUserId().trim())) {
                        throw new IllegalArgumentException("原岗招聘者与这条平台动态不一致，已停止补抓");
                    }
                }
                applyDetailToExistingLocalJob(platform, matchedExistingLocal.getId(), firstNonBlank(detailKey, snapshotKey), detail);
                persisted = new PersistedJobRef(matchedExistingLocal.getId(), BossService.buildBossJobKey(matchedExistingLocal));
            } else {
                persisted = persistFetchedJobDetail(platform, snap, detail);
            }
            if (persisted == null || persisted.rowId() == null) {
                throw new IllegalStateException("原岗详情已读取，但写入本地库失败");
            }

            String effectiveKey = ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                    ? ZhilianJobKey.preferFullKey(detailKey, snapshotKey)
                    : firstNonBlank(snapshotKey, detailKey);
            bindSnapshotToJob(snap, persisted, effectiveKey, detail.jobName(), detail.companyName(),
                    detail.salary(), detail.jobUrl());
            updateSnapshotAvailability(snapshotId, AVAIL_ACTIVE, null, LocalDateTime.now());
            syncSnapshotsAvailabilityForLocalJob(platform, persisted.rowId(), AVAIL_ACTIVE, null);
            clearLocalJobLinkInvalid(platform, persisted.rowId());

            int rescoredCount = 0;
            if (preScreenScoringService != null && preferenceProfileService != null) {
                try {
                    var profile = preferenceProfileService.getOrCreateActiveProfile();
                    rescoredCount = preScreenScoringService.rescoreJob(platform, persisted.rowId(), profile);
                } catch (Exception e) {
                    log.warn("单岗补抓后触发本地初筛失败（忽略）: platform={}, rowId={}, err={}",
                            platform, persisted.rowId(), e.getMessage());
                }
            }

            PlatformCommSnapshotEntity refreshed = snapshotMapper.selectById(snapshotId);
            BossJobDataEntity persistedLocal = loadLocalJob(platform, persisted.rowId());
            ScoringModels.RecommendationItemDto item = bossRecommendationService != null
                    ? bossRecommendationService.getRecommendationById(platform, persisted.rowId(), null) : null;
            return new EnrichedSnapshotResult(
                    toDtoWithLocalMeta(refreshed != null ? refreshed : snap, persistedLocal),
                    persisted.rowId(),
                    item,
                    true,
                    rescoredCount
            );
        } finally {
            detailFetchRunning.set(false);
        }
    }

    private void updateSnapshotAvailability(Long snapshotId, String status, String note, LocalDateTime checkedAt) {
        if (snapshotMapper == null || snapshotId == null) return;
        String normStatus = normalizeAvailabilityStatus(status);
        LocalDateTime now = checkedAt != null ? checkedAt : LocalDateTime.now();
        ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeSnapshotWriteLock, () ->
                snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                        .eq("id", snapshotId)
                        .set("job_availability_status", normStatus)
                        .set("job_availability_note", clamp(note, 200))
                        .set("job_availability_checked_at", now)
                        .set("updated_at", now)));
    }

    public void clearManualClosedAvailabilityForLocalJob(String rawPlatform, Long sourceRowId) {
        if (snapshotMapper == null || sourceRowId == null) return;
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeSnapshotWriteLock, () ->
                snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                        .eq("platform", platform)
                        .eq("matched_source_row_id", sourceRowId)
                        .eq("job_availability_status", AVAIL_MANUAL_CLOSED)
                        .set("job_availability_status", AVAIL_UNKNOWN)
                        .set("job_availability_note", null)
                        .set("updated_at", now)));
    }

    public void markSnapshotsManualClosedForLocalJob(String rawPlatform, Long sourceRowId, String note) {
        if (snapshotMapper == null || sourceRowId == null) return;
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeSnapshotWriteLock, () ->
                snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                        .eq("platform", platform)
                        .eq("matched_source_row_id", sourceRowId)
                        .and(w -> w.isNull("job_availability_status")
                                .or()
                                .notIn("job_availability_status", List.of(AVAIL_LINK_INVALID, AVAIL_CLOSED_CONFIRMED)))
                        .set("job_availability_status", AVAIL_MANUAL_CLOSED)
                        .set("job_availability_note", clamp(note, 200))
                        .set("job_availability_checked_at", now)
                        .set("updated_at", now)));
    }

    public void syncSnapshotsAvailabilityForLocalJob(String rawPlatform, Long sourceRowId, String status, String note) {
        if (snapshotMapper == null || sourceRowId == null) return;
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        String normStatus = normalizeAvailabilityStatus(status);
        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeSnapshotWriteLock, () ->
                snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                        .eq("platform", platform)
                        .eq("matched_source_row_id", sourceRowId)
                        .set("job_availability_status", normStatus)
                        .set("job_availability_note", clamp(note, 200))
                        .set("job_availability_checked_at", now)
                        .set("updated_at", now)));
    }

    private record PersistedJobRef(Long rowId, String jobKey) {}

    private void bindSnapshotToJob(PlatformCommSnapshotEntity snap, PersistedJobRef job, String externalJobKey,
                                   String jobName, String company, String salary, String url) {
        ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeSnapshotWriteLock, () -> {
            PlatformCommSnapshotEntity current = snapshotMapper.selectById(snap.getId());
            if (current == null || (!isBlank(current.getExternalJobKey())
                    && !Objects.equals(externalJobKey, current.getExternalJobKey().trim()))) {
                throw new IllegalStateException("这条平台动态已更新，请重新打开后再试");
            }
            String currentKey = current.getMatchedJobKey();
            String nextCompany = firstNonBlank(company, current.getCompanyName(), "未知公司");
            String nextTitle = firstNonBlank(jobName, current.getJobName(), "平台沟通岗位");
            if (trackerService != null && currentKey != null && currentKey.startsWith("comm:")) {
                trackerService.bindCommTrackerToLocalJob(current.getPlatform(), currentKey, job.jobKey(), job.rowId(),
                        nextCompany, nextTitle);
            }
            return snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                    .eq("id", current.getId())
                    .set(!isBlank(externalJobKey), "external_job_key", externalJobKey)
                    .set("matched_source_row_id", job.rowId())
                    .set("matched_job_key", job.jobKey())
                    .set("job_name", clamp(nextTitle, 160))
                    .set("company_name", clamp(nextCompany, 160))
                    .set(!isBlank(salary), "salary_text", clamp(salary, 60))
                    .set(!isBlank(url), "external_url", url)
                    .set("updated_at", LocalDateTime.now()));
        });
    }

    private PersistedJobRef persistFetchedJobDetail(
            String platform,
            PlatformCommSnapshotEntity snap,
            FetchedJobDetail detail
    ) {
        String jobName = firstNonBlank(detail.jobName(), snap.getJobName(), "平台沟通岗位");
        String companyName = firstNonBlank(detail.companyName(), snap.getCompanyName(), "未知公司");
        String salary = firstNonBlank(detail.salary(), snap.getSalaryText());
        String hrName = firstNonBlank(detail.hrName(), snap.getHrName());
        String hrTitle = firstNonBlank(detail.hrPosition(), snap.getHrTitle());
        String extKey = firstNonBlank(detail.externalJobKey(), snap.getExternalJobKey());

        if (ScoringModels.PLATFORM_BOSS.equals(platform)) {
            if (bossService == null) return null;
            String expectedRecruiter = bossRecruiterFromThread(snap.getExternalThreadKey(), extKey);
            if (expectedRecruiter != null && !isBlank(detail.encryptUserId())
                    && !expectedRecruiter.equals(detail.encryptUserId().trim())) {
                throw new IllegalArgumentException("原岗招聘者与这条平台动态不一致，已停止补抓");
            }
            String encryptUserId = firstNonBlank(detail.encryptUserId(), expectedRecruiter);
            LocalJobIndex idx = buildLocalJobIndex(platform);
            String detailThread = BossService.buildBossJobKey(extKey, encryptUserId, null);
            BossJobDataEntity existing = findBossExisting(idx, detailThread, extKey);
            if (existing != null && existing.getId() != null) {
                bossService.fillMissingJobDescription(existing.getId(), detail.jobDescription());
                return new PersistedJobRef(existing.getId(), BossService.buildBossJobKey(existing));
            }
            BossJobDataEntity entity = new BossJobDataEntity();
            entity.setEncryptId(extKey);
            entity.setEncryptUserId(encryptUserId);
            entity.setJobName(jobName);
            entity.setCompanyName(companyName);
            entity.setSalary(salary);
            entity.setLocation(detail.location());
            entity.setExperience(detail.experience());
            entity.setDegree(detail.degree());
            entity.setIndustry(detail.industry());
            entity.setCompanyScale(detail.companyScale());
            entity.setFinancingStage(detail.financingStage());
            entity.setCompanyAddress(detail.companyAddress());
            entity.setHrName(hrName);
            entity.setHrPosition(hrTitle);
            entity.setHrActiveStatus(detail.hrActiveStatus());
            entity.setJobDescription(detail.jobDescription());
            entity.setJobLabels(detail.jobLabels());
            entity.setJobUrl(firstNonBlank(detail.jobUrl(), snap.getExternalUrl()));
            entity.setDeliveryStatus("未投递");
            entity.setObservationStatus(BossService.OBS_ACTIVE);
            bossService.insertBossJob(entity);
            return entity.getId() != null ? new PersistedJobRef(entity.getId(), BossService.buildBossJobKey(entity)) : null;
        }

        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
            if (zhilianService == null) return null;
            ZhilianJobDataEntity entity = new ZhilianJobDataEntity();
            entity.setJobId(extKey);
            entity.setJobTitle(jobName);
            entity.setCompanyName(companyName);
            entity.setSalary(salary);
            entity.setLocation(detail.location());
            entity.setExperience(detail.experience());
            entity.setDegree(detail.degree());
            entity.setIndustry(detail.industry());
            entity.setCompanyScale(detail.companyScale());
            entity.setFinancingStage(detail.financingStage());
            entity.setCompanyAddress(detail.companyAddress());
            entity.setHrName(hrName);
            entity.setHrTitle(hrTitle);
            entity.setHrActiveStatus(detail.hrActiveStatus());
            entity.setJobDescription(detail.jobDescription());
            entity.setJdComplete(1);
            entity.setJobLabels(detail.jobLabels());
            entity.setJobLink(firstNonBlank(detail.jobUrl(), snap.getExternalUrl()));
            entity.setDeliveryStatus(isZhilianApplicationHistory(snap.getRawSource()) ? "已投递" : "未投递");
            var res = zhilianService.upsertObservedJob(entity, null, false);
            if (res == null || res.entity() == null || res.entity().getId() == null) return null;
            String jk = !isBlank(res.entity().getJobId()) ? res.entity().getJobId().trim() : ("row:" + res.entity().getId());
            return new PersistedJobRef(res.entity().getId(), jk);
        }

        if (ScoringModels.PLATFORM_LIEPIN.equals(platform)) {
            if (liepinService == null) return null;
            Long numericId = parseLongId(firstNonBlank(snap.getExternalJobKey(), extKey));
            if (numericId == null) return null;
            LiepinEntity entity = new LiepinEntity();
            entity.setJobId(numericId);
            entity.setJobTitle(jobName);
            entity.setCompName(companyName);
            entity.setJobSalaryText(salary);
            entity.setJobArea(detail.location());
            entity.setJobExpReq(detail.experience());
            entity.setJobEduReq(detail.degree());
            entity.setCompIndustry(detail.industry());
            entity.setCompScale(detail.companyScale());
            entity.setFinancingStage(detail.financingStage());
            entity.setCompanyAddress(detail.companyAddress());
            entity.setHrName(hrName);
            entity.setHrTitle(hrTitle);
            entity.setHrActiveStatus(detail.hrActiveStatus());
            entity.setJobDescription(detail.jobDescription());
            entity.setJobLabels(detail.jobLabels());
            entity.setJobLink(firstNonBlank(detail.jobUrl(), snap.getExternalUrl()));
            entity.setDeliveryStatus("未投递");
            var res = liepinService.upsertObservedJob(entity, null, false);
            return res != null && res.entity() != null && res.entity().getJobId() != null
                    ? new PersistedJobRef(res.entity().getJobId(), String.valueOf(res.entity().getJobId())) : null;
        }

        if (ScoringModels.PLATFORM_JOB51.equals(platform)) {
            if (job51Service == null) return null;
            Long numericId = parseLongId(extKey);
            if (numericId == null) return null;
            Job51Entity entity = new Job51Entity();
            entity.setJobId(numericId);
            entity.setJobTitle(jobName);
            entity.setCompName(companyName);
            entity.setJobSalaryText(salary);
            entity.setJobArea(detail.location());
            entity.setJobExpReq(detail.experience());
            entity.setJobEduReq(detail.degree());
            entity.setCompIndustry(detail.industry());
            entity.setCompScale(detail.companyScale());
            entity.setCompanyAddress(detail.companyAddress());
            entity.setHrName(hrName);
            entity.setHrTitle(hrTitle);
            entity.setHrActiveStatus(detail.hrActiveStatus());
            entity.setJobDescription(detail.jobDescription());
            entity.setJobLabels(detail.jobLabels());
            entity.setJobLink(firstNonBlank(detail.jobUrl(), snap.getExternalUrl()));
            entity.setDeliveryStatus(isJob51ApplicationHistory(snap.getRawSource()) ? "已投递" : "未投递");
            var res = job51Service.upsertObservedJob(entity, null, false);
            return res != null && res.entity() != null && res.entity().getJobId() != null
                    ? new PersistedJobRef(res.entity().getJobId(), String.valueOf(res.entity().getJobId())) : null;
        }

        if (ScoringModels.PLATFORM_WPIN.equals(platform)) {
            if (wpinService == null) return null;
            String cleanExtId = wpinExternalJobId(extKey);
            if (cleanExtId == null) return null;
            WpinJobEntity entity = new WpinJobEntity();
            entity.setExternalJobId(cleanExtId);
            entity.setJobKey("wpin:" + cleanExtId);
            entity.setJobName(jobName);
            entity.setCompanyName(companyName);
            entity.setSalary(salary);
            entity.setLocation(detail.location());
            entity.setExperience(detail.experience());
            entity.setDegree(detail.degree());
            entity.setIndustry(detail.industry());
            entity.setCompanyScale(detail.companyScale());
            entity.setCompanyAddress(detail.companyAddress());
            entity.setHrActiveStatus(detail.hrActiveStatus());
            entity.setJobDescription(detail.jobDescription());
            entity.setJobLabels(detail.jobLabels());
            entity.setSourceUrl(firstNonBlank(detail.jobUrl(), snap.getExternalUrl(),
                    "https://www.wpinjobs.com/jobs/jobs-show-" + cleanExtId + "-.htm"));
            entity.setDeliveryStatus(("WPIN_APPLY".equals(snap.getRawSource()) || "WPIN_INTERVIEW".equals(snap.getRawSource()))
                    ? "已投递" : "未投递");
            var res = wpinService.upsertJob(entity, true, List.of(), null);
            return res != null && res.entity() != null && res.entity().getId() != null
                    ? new PersistedJobRef(res.entity().getId(), "wpin:" + cleanExtId) : null;
        }

        if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
            if (gxrcService == null) return null;
            String guidHex = GxrcJobKey.extractGuidHex(extKey);
            if (guidHex == null) return null;
            GxrcJobEntity entity = new GxrcJobEntity();
            entity.setExternalJobId(guidHex);
            entity.setJobKey(GxrcJobKey.PREFIX + guidHex);
            entity.setJobName(jobName);
            entity.setCompanyName(companyName);
            entity.setSalary(salary);
            entity.setLocation(detail.location());
            entity.setExperience(detail.experience());
            entity.setDegree(detail.degree());
            entity.setIndustry(detail.industry());
            entity.setCompanyScale(detail.companyScale());
            entity.setCompanyNature(detail.financingStage());
            entity.setCompanyAddress(detail.companyAddress());
            entity.setHrName(hrName);
            entity.setHrActiveStatus(GxrcService.sanitizeHrActiveStatus(detail.hrActiveStatus()));
            entity.setJobDescription(detail.jobDescription());
            entity.setJobLabels(detail.jobLabels());
            entity.setSourceUrl(GxrcJobKey.canonicalDetailUrl(guidHex));
            entity.setDeliveryStatus("未投递");
            var res = gxrcService.upsertJob(entity, true, List.of(), null);
            if (res != null && res.entity() != null && res.entity().getId() != null) {
                if (isGxrcDeliveryHistory(snap.getRawSource())) {
                    String[] timeAndPrecision = extractGxrcDeliverTimeFromActivityLabel(snap.getLastActivityLabel());
                    gxrcService.backfillHistoricalDelivery(res.entity().getId(), timeAndPrecision[0], timeAndPrecision[1]);
                }
                return new PersistedJobRef(res.entity().getId(), GxrcJobKey.PREFIX + guidHex);
            }
            return null;
        }
        return null;
    }

    public record LocalJobJdFetchResult(
            boolean closed,
            boolean fetched,
            int rescoredCount,
            String message,
            ScoringModels.RecommendationItemDto item,
            boolean autoSkipped,
            String skipReason,
            boolean linkInvalid
    ) {
        public LocalJobJdFetchResult(
                boolean closed,
                boolean fetched,
                int rescoredCount,
                String message,
                ScoringModels.RecommendationItemDto item
        ) {
            this(closed, fetched, rescoredCount, message, item, false, null, false);
        }

        public LocalJobJdFetchResult(
                boolean closed,
                boolean fetched,
                int rescoredCount,
                String message,
                ScoringModels.RecommendationItemDto item,
                boolean autoSkipped,
                String skipReason
        ) {
            this(closed, fetched, rescoredCount, message, item, autoSkipped, skipReason, false);
        }

        public static LocalJobJdFetchResult skippedAuto(String reason, String message) {
            return new LocalJobJdFetchResult(false, false, 0, message, null, true, reason, false);
        }

        public static LocalJobJdFetchResult linkInvalid(String message, ScoringModels.RecommendationItemDto item) {
            return new LocalJobJdFetchResult(false, false, 0, message, item, false, null, true);
        }
    }

    /**
     * 按需只读补拉单个本地已采岗位的原页完整 JD（默认手动触发模式）。
     */
    public LocalJobJdFetchResult fetchLocalJobOriginalJd(String rawPlatform, Long rowId, Long trackId) {
        return fetchLocalJobOriginalJd(rawPlatform, rowId, trackId, false);
    }

    /**
     * 按需只读补拉单个本地已采岗位的原页完整 JD（不污染 update_time，拉回后立即重算初筛分；若原页已暂停/下线则同步标为 CLOSED）。
     * 当 {@code autoTriggered=true}（如打开缺 JD 收藏岗抽屉自动补拉）时，在触碰浏览器前统一校验风控冷却、
     * 浏览器空闲、平台在线态与每日/收藏保底配额，不满足时静默跳过保护账号。
     */
    public LocalJobJdFetchResult fetchLocalJobOriginalJd(String rawPlatform, Long rowId, Long trackId, boolean autoTriggered) {
        if (rowId == null) {
            throw new IllegalArgumentException("无效的岗位 ID");
        }
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (adapterRegistry == null) {
            throw new IllegalStateException("未注册平台适配器");
        }
        var adapter = adapterRegistry.getRequired(platform);
        var job = adapter.getJobById(rowId);
        if (job == null) {
            throw new IllegalArgumentException("未找到该岗位记录");
        }
        if (commFetcher == null) {
            throw new IllegalStateException("未注册跨平台只读拉取器");
        }
        if (autoTriggered) {
            var priorLink = com.zeqi.application.scoring.platform.SqlPlatformTableHelper
                    .loadJobLinkStatusForJob(resolveDataSource(), platform, rowId);
            if (priorLink.linkInvalid()) {
                recordFavoriteJdAutoSkip(platform, "LINK_INVALID");
                return LocalJobJdFetchResult.skippedAuto("LINK_INVALID",
                        firstNonBlank(priorLink.note(), "该岗位原链接已记录失效（404），已自动跳过补拉"));
            }
            if (platformRiskCooldown != null && platformRiskCooldown.isActive(platform, Instant.now())) {
                recordFavoriteJdAutoSkip(platform, "RISK_COOLDOWN");
                return LocalJobJdFetchResult.skippedAuto("RISK_COOLDOWN", "平台正处于风控冷却保护期，已自动跳过补拉");
            }
            if (!commFetcher.isPlatformHot(platform)) {
                recordFavoriteJdAutoSkip(platform, "NOT_ONLINE");
                return LocalJobJdFetchResult.skippedAuto("NOT_ONLINE", "平台当前未在线，已自动跳过补拉");
            }
            if (syncRunning.get()) {
                recordFavoriteJdAutoSkip(platform, "SYNC_RUNNING");
                return LocalJobJdFetchResult.skippedAuto("SYNC_RUNNING", "同步或拉取任务进行中，已自动跳过补拉");
            }
        }
        String externalKey = firstNonBlank(job.getEncryptId(), job.getJobKey(), String.valueOf(rowId));
        if (ScoringModels.PLATFORM_WPIN.equals(platform)) {
            externalKey = firstNonBlank(wpinExternalJobId(job.getJobKey()), externalKey);
        } else if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
            externalKey = firstNonBlank(GxrcJobKey.extractGuidHex(job.getJobKey()), GxrcJobKey.extractGuidHex(externalKey), externalKey);
        }
        if (!detailFetchRunning.compareAndSet(false, true)) {
            if (autoTriggered) {
                recordFavoriteJdAutoSkip(platform, "SYNC_RUNNING");
                return LocalJobJdFetchResult.skippedAuto("SYNC_RUNNING", "同步或拉取任务进行中，已自动跳过补拉");
            }
            throw new SyncInProgressException();
        }
        boolean acquiredBrowserSlot = false;
        try {
            if (autoTriggered && monitorCoordinator != null) {
                if (!monitorCoordinator.tryAcquireBrowserSlot(platform)) {
                    recordFavoriteJdAutoSkip(platform, "BROWSER_BUSY");
                    return LocalJobJdFetchResult.skippedAuto("BROWSER_BUSY", "浏览器当前正在执行其他任务或维护操作，已自动跳过补拉");
                }
                acquiredBrowserSlot = true;
            }
            FetchedJobDetail detail = autoTriggered
                    ? commFetcher.fetchSingleJobDetailHot(
                            platform,
                            job.getJobUrl(),
                            externalKey,
                            () -> platformExpectationService == null
                                    || platformExpectationService.reserveDetailAttemptForAutoFavoriteJd(platform))
                    : commFetcher.fetchSingleJobDetail(platform, job.getJobUrl(), externalKey);
            if (detail == null) {
                throw new IllegalStateException("未能读取到原岗详情");
            }
            if (autoTriggered && PlatformCommFetcher.STATUS_QUOTA_EXHAUSTED.equals(detail.status())) {
                recordFavoriteJdAutoSkip(platform, "QUOTA_EXHAUSTED");
                return LocalJobJdFetchResult.skippedAuto("QUOTA_EXHAUSTED",
                        firstNonBlank(detail.message(), "今日详情与收藏保底配额已用完，已自动跳过补拉"));
            }
            if (autoTriggered && PlatformCommFetcher.STATUS_BROWSER_BUSY.equals(detail.status())) {
                recordFavoriteJdAutoSkip(platform, "BROWSER_BUSY");
                return LocalJobJdFetchResult.skippedAuto("BROWSER_BUSY",
                        firstNonBlank(detail.message(), "后台只读页暂不可用，已自动跳过补拉"));
            }
            if (PlatformCommFetcher.STATUS_CLOSED.equals(detail.status())) {
                if (!markExistingLocalJobClosed(platform, rowId)) {
                    throw new IllegalStateException("原平台显示该岗位已停招，但未能保存本地停招状态，请稍后重试");
                }
                String closedMsg = firstNonBlank(detail.message(), "原平台显示该岗位已暂停或下线，已为您标记为已下线");
                syncSnapshotsAvailabilityForLocalJob(platform, rowId, AVAIL_CLOSED_CONFIRMED, closedMsg);
                clearLocalJobLinkInvalid(platform, rowId);
                ScoringModels.RecommendationItemDto closedItem = bossRecommendationService != null
                        ? bossRecommendationService.getRecommendationById(platform, rowId, trackId) : null;
                return new LocalJobJdFetchResult(
                        true,
                        false,
                        0,
                        closedMsg,
                        closedItem
                );
            }
            if (PlatformCommFetcher.STATUS_LINK_INVALID.equals(detail.status())) {
                String invalidMsg = firstNonBlank(detail.message(),
                        "原平台链接已失效或页面不存在（404），未能确认停招，请前往原平台核对");
                recordLocalJobLinkInvalid(platform, rowId, invalidMsg);
                ScoringModels.RecommendationItemDto invalidItem = bossRecommendationService != null
                        ? bossRecommendationService.getRecommendationById(platform, rowId, trackId) : null;
                return LocalJobJdFetchResult.linkInvalid(invalidMsg, invalidItem);
            }
            if (PlatformCommFetcher.STATUS_RISK_PAUSED.equals(detail.status())) {
                if (platformRiskCooldown != null) {
                    platformRiskCooldown.recordPause(platform, Instant.now());
                }
                throw new PlatformAccessBlockedException(
                        detail.status(),
                        firstNonBlank(detail.message(), "平台详情页需要安全验证，已暂停保护账号")
                );
            }
            if (PlatformCommFetcher.STATUS_NOT_LOGGED_IN.equals(detail.status())) {
                throw new PlatformAccessBlockedException(
                        detail.status(),
                        firstNonBlank(detail.message(), "平台登录态已失效，请重新登录后再试")
                );
            }
            if (!PlatformCommFetcher.STATUS_SUCCESS.equals(detail.status())) {
                throw new IllegalStateException(firstNonBlank(detail.message(), "拉取原岗详情失败"));
            }
            if (isBlank(detail.jobDescription())) {
                throw new IllegalStateException("原岗页面暂未提供 JD 正文");
            }
            String detailKey = trimNullable(detail.externalJobKey());
            if (detailKey != null && !isBlank(externalKey)
                    && !PlaywrightPlatformCommFetcher.isMatchingPlatformDetailKey(platform, externalKey, detailKey)) {
                throw new IllegalArgumentException("原岗详情与当前岗位不一致，已停止补抓");
            }

            applyDetailToExistingLocalJob(platform, rowId, externalKey, detail);
            syncSnapshotsAvailabilityForLocalJob(platform, rowId, AVAIL_ACTIVE, null);
            clearLocalJobLinkInvalid(platform, rowId);

            int rescoredCount = 0;
            if (preScreenScoringService != null && preferenceProfileService != null) {
                try {
                    var profile = preferenceProfileService.getOrCreateActiveProfile();
                    rescoredCount = preScreenScoringService.rescoreJob(platform, rowId, profile);
                } catch (Exception e) {
                    log.warn("本地岗位补拉 JD 后重算初筛失败（忽略）: platform={}, rowId={}, err={}",
                            platform, rowId, e.getMessage());
                }
            }
            ScoringModels.RecommendationItemDto refreshed = bossRecommendationService != null
                    ? bossRecommendationService.getRecommendationById(platform, rowId, trackId) : null;
            return new LocalJobJdFetchResult(false, true, rescoredCount, "已补拉原岗完整 JD 并更新评分", refreshed);
        } finally {
            if (acquiredBrowserSlot && monitorCoordinator != null) {
                monitorCoordinator.releaseBrowserSlot(platform);
            }
            detailFetchRunning.set(false);
        }
    }

    private void recordFavoriteJdAutoSkip(String platform, String reason) {
        if (diagnosticsService == null || !diagnosticsService.isEnabled()) return;
        try {
            String diagPlatform = ScoringModels.PLATFORM_JOB51.equals(platform) ? "51job" : platform;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("skipped", 1);
            meta.put("reasonCode", switch (reason) {
                case "RISK_COOLDOWN" -> 1;
                case "NOT_ONLINE" -> 2;
                case "BROWSER_BUSY" -> 3;
                case "SYNC_RUNNING" -> 4;
                case "QUOTA_EXHAUSTED" -> 5;
                default -> 0;
            });
            diagnosticsService.record(
                    diagPlatform,
                    com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_COMM_SYNC_DIAG,
                    "INFO",
                    "FAVORITE_JD_AUTO_SKIP",
                    diagPlatform + " 收藏/星标自动补拉已跳过（" + reason + "）",
                    meta
            );
        } catch (Exception ignored) {
        }
    }

    private void applyDetailToExistingLocalJob(String platform, Long rowId, String externalKey, FetchedJobDetail detail) {
        if (ScoringModels.PLATFORM_BOSS.equals(platform) && bossService != null) {
            bossService.fillMissingJobDescription(rowId, detail.jobDescription());
            return;
        }
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform) && zhilianService != null) {
            zhilianService.updateDetailFields(rowId, detail.jobDescription(), detail.companyAddress(), null,
                    detail.hrName(), detail.hrPosition(), detail.jobLabels(),
                    detail.financingStage(), detail.industry(), detail.companyScale());
            return;
        }
        if (ScoringModels.PLATFORM_LIEPIN.equals(platform) && liepinService != null) {
            liepinService.updateDetailFields(rowId, detail.jobDescription(), detail.companyAddress(), null,
                    detail.jobLabels(), detail.industry(), detail.companyScale(), detail.financingStage());
            return;
        }
        if (ScoringModels.PLATFORM_JOB51.equals(platform) && job51Service != null) {
            job51Service.updateDetailFields(rowId, detail.jobDescription(), detail.companyAddress(), null,
                    detail.jobLabels(), detail.jobUrl(), detail.salary(), detail.location(),
                    detail.hrName(), detail.hrPosition(), detail.hrActiveStatus(),
                    detail.experience(), detail.degree());
            return;
        }
        if (ScoringModels.PLATFORM_WPIN.equals(platform) && wpinService != null) {
            wpinService.fillMissingFavoriteJobDetail(rowId, detail);
            return;
        }
        if (ScoringModels.PLATFORM_GXRC.equals(platform) && gxrcService != null) {
            gxrcService.fillMissingFavoriteJobDetail(rowId, detail);
        }
    }

    private boolean markExistingLocalJobClosed(String platform, Long rowId) {
        if (rowId == null) return false;
        if (ScoringModels.PLATFORM_BOSS.equals(platform) && bossService != null) {
            return bossService.markBossJobClosedWithoutTouchingUpdatedAt(rowId);
        }
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform) && zhilianService != null) {
            return zhilianService.markZhilianJobClosedWithoutTouchingUpdatedAt(rowId);
        }
        if (ScoringModels.PLATFORM_LIEPIN.equals(platform) && liepinService != null) {
            return liepinService.markLiepinJobClosedWithoutTouchingUpdatedAt(rowId);
        }
        if (ScoringModels.PLATFORM_JOB51.equals(platform) && job51Service != null) {
            return job51Service.markJob51JobClosedWithoutTouchingUpdatedAt(rowId);
        }
        if (ScoringModels.PLATFORM_WPIN.equals(platform) && wpinService != null) {
            return wpinService.markJobClosedWithoutTouchingUpdatedAt(rowId);
        }
        if (ScoringModels.PLATFORM_GXRC.equals(platform) && gxrcService != null) {
            return gxrcService.markJobClosedWithoutTouchingUpdatedAt(rowId);
        }
        return false;
    }

    private static boolean isJob51ApplicationHistory(String source) {
        return "JOB51_APPLY".equals(source) || "JOB51_INTERVIEW".equals(source);
    }

    private static boolean isGxrcDeliveryHistory(String source) {
        return "GXRC_DELIVERY".equals(source);
    }

    private static boolean isGxrcEnterpriseVisit(String source) {
        return "GXRC_VISIT".equals(source);
    }

    private static boolean isGxrcInviteOnlySource(String source) {
        return "GXRC_CHAT_INVITE".equals(source);
    }

    /**
     * 解析随 lastActivityLabel 携带的广西人才网历史投递日期（如 "投递日期 2026-11-15"），
     * 缺失有效日期时返回 UNKNOWN 精度以免污染今日投递统计。
     */
    private static String[] extractGxrcDeliverTimeFromActivityLabel(String label) {
        if (!isBlank(label)) {
            java.util.regex.Matcher dt = java.util.regex.Pattern.compile("(\\d{4}-\\d{2}-\\d{2}[ T]\\d{2}:\\d{2}(?::\\d{2})?)").matcher(label);
            if (dt.find()) {
                return new String[]{dt.group(1), GxrcService.PRECISION_DATETIME};
            }
            java.util.regex.Matcher d = java.util.regex.Pattern.compile("(\\d{4}-\\d{2}-\\d{2})").matcher(label);
            if (d.find()) {
                return new String[]{d.group(1), GxrcService.PRECISION_DATE};
            }
        }
        return new String[]{null, GxrcService.PRECISION_UNKNOWN};
    }

    private static boolean isZhilianApplicationHistory(String source) {
        return "ZHILIAN_FEEDBACK".equals(source)
                || "ZHILIAN_INTERVIEW".equals(source)
                || "ZHILIAN_IM_DELIVERED".equals(source);
    }

    private static String mergeSnapshotRawSource(String existingSource, String incomingSource) {
        if (isBlank(incomingSource)) return existingSource;
        if (isBlank(existingSource)) return incomingSource;
        if (isZhilianApplicationHistory(existingSource) && !isZhilianApplicationHistory(incomingSource)) {
            return existingSource;
        }
        if (isJob51ApplicationHistory(existingSource) && !isJob51ApplicationHistory(incomingSource)) {
            return existingSource;
        }
        if (isGxrcDeliveryHistory(existingSource) && !isGxrcDeliveryHistory(incomingSource)) {
            return existingSource;
        }
        if (isZhilianApplicationHistory(existingSource) && isZhilianApplicationHistory(incomingSource)) {
            return zhilianSourceRank(existingSource) >= zhilianSourceRank(incomingSource) ? existingSource : incomingSource;
        }
        return incomingSource;
    }

    private static int zhilianSourceRank(String source) {
        if ("ZHILIAN_INTERVIEW".equals(source)) return 3;
        if ("ZHILIAN_FEEDBACK".equals(source)) return 2;
        if ("ZHILIAN_IM_DELIVERED".equals(source)) return 1;
        return 0;
    }

    private static BossJobDataEntity findBossExisting(LocalJobIndex index, String threadKey, String externalJobKey) {
        if (!isBlank(threadKey)) {
            BossJobDataEntity byThread = index.byJobKey().get(threadKey.trim());
            if (byThread != null && matchesJobIdentity(ScoringModels.PLATFORM_BOSS, threadKey, externalJobKey, byThread)) {
                return byThread;
            }
        }
        if (!isBlank(externalJobKey)) {
            String key = externalJobKey.trim();
            List<BossJobDataEntity> byPrefix = index.byEncryptId().get(key);
            if (byPrefix != null && byPrefix.size() == 1
                    && matchesJobIdentity(ScoringModels.PLATFORM_BOSS, threadKey, key, byPrefix.get(0))) {
                return byPrefix.get(0);
            }
        }
        return null;
    }

    private static Long parseLongId(String raw) {
        if (isBlank(raw)) return null;
        String digits = raw.trim();
        if (!digits.matches("[0-9]{1,18}")) return null;
        try {
            return Long.parseLong(digits);
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    public record SnapshotFeedResult(
            List<PlatformCommSnapshotDto> items,
            Map<String, Integer> statusCounts,
            Map<String, Integer> platformCounts
    ) {}

    /**
     * 批量忽略待认领动态（支持勾选 IDs / 一键忽略疑似群发 / 忽略超 N 天久远动态 / 清空当前平台待认领）。
     */
    public int batchDismissSnapshots(BatchDismissCommRequest req) {
        if (snapshotMapper == null || req == null) return 0;
        String mode = isBlank(req.getMode()) ? "IDS" : req.getMode().trim().toUpperCase(Locale.ROOT);
        String platformFilter = isBlank(req.getPlatform()) || "ALL".equalsIgnoreCase(req.getPlatform().trim())
                ? null : ScoringModels.normalizePlatform(req.getPlatform());
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeSnapshotWriteLock, () -> {
            LocalDateTime now = LocalDateTime.now();
            List<Long> targetIds;
            if ("IDS".equals(mode)) {
                targetIds = req.getIds() == null ? List.of() : req.getIds().stream()
                        .filter(id -> id != null && id > 0).distinct().toList();
            } else {
                List<PlatformCommSnapshotEntity> rows = snapshotMapper.selectList(
                        new QueryWrapper<PlatformCommSnapshotEntity>()
                                .eq("claim_status", CLAIM_PENDING)
                                .eq(platformFilter != null, "platform", platformFilter));
                TriageContext triage = "SUSPECTED_NOISE".equals(mode) ? loadTriageContext() : null;
                int staleDays = req.getOlderThanDays() != null && req.getOlderThanDays() > 0 ? req.getOlderThanDays() : 14;
                LocalDateTime staleCutoff = now.minusDays(staleDays);
                targetIds = new ArrayList<>();
                for (PlatformCommSnapshotEntity row : rows) {
                    if (row == null || row.getId() == null) continue;
                    if ("ALL_PENDING".equals(mode)) {
                        targetIds.add(row.getId());
                    } else if ("SUSPECTED_NOISE".equals(mode)) {
                        PlatformCommSnapshotDto dto = toDto(row);
                        annotateTriage(dto, row, triage, now);
                        if (dto.isSuspectedNoise()) targetIds.add(row.getId());
                    } else if ("STALE_PENDING".equals(mode)) {
                        LocalDateTime activity = row.getLastActivityAt() != null ? row.getLastActivityAt() : row.getLastSyncedAt();
                        int unread = row.getUnreadCount() != null ? row.getUnreadCount() : 0;
                        if (!COMM_INTERVIEW_INVITED.equals(row.getCommStatus()) && unread == 0
                                && activity != null && activity.isBefore(staleCutoff)) {
                            targetIds.add(row.getId());
                        }
                    }
                }
            }
            int dismissed = 0;
            for (int offset = 0; offset < targetIds.size(); offset += 500) {
                dismissed += snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                        .in("id", targetIds.subList(offset, Math.min(offset + 500, targetIds.size())))
                        .eq("claim_status", CLAIM_PENDING)
                        .eq(platformFilter != null, "platform", platformFilter)
                        .set("claim_status", CLAIM_DISMISSED)
                        .set("updated_at", now));
            }
            return dismissed;
        });
    }

    private record ActiveCommCounts(
            int unreadThreads,
            int unreadMessages,
            int interviewInvites,
            int urgentSnapshots,
            int pendingCount,
            int suspectedNoiseCount,
            int awaitingReplyCount,
            Map<String, Integer> unreadThreadsByPlatform,
            Map<String, Integer> pendingByPlatform
    ) {}

    private ActiveCommCounts computeActiveCommCounts() {
        int unreadThreads = 0;
        int unreadMessages = 0;
        int interviewInvites = 0;
        int urgentSnapshots = 0;
        int pendingCount = 0;
        int suspectedNoiseCount = 0;
        int awaitingReplyCount = 0;
        Map<String, Integer> unreadByPlatform = new LinkedHashMap<>();
        Map<String, Integer> pendingByPlatform = new LinkedHashMap<>();
        for (String p : ALL_PLATFORMS) {
            unreadByPlatform.put(p, 0);
            pendingByPlatform.put(p, 0);
        }

        if (snapshotMapper != null) {
            LocalDateTime now = LocalDateTime.now();
            TriageContext triage = loadTriageContext();
            Set<String> activeTrackerKeys = trackerService != null
                    ? trackerService.listActiveCompositeKeys() : Collections.emptySet();
            Map<String, ApplicationTrackerService.InterviewHandleMarker> handledInviteMarkers = trackerService != null
                    ? trackerService.listHandledInterviewMarkers() : Collections.emptyMap();
            List<PlatformCommSnapshotEntity> rows = snapshotMapper.selectList(
                    new QueryWrapper<PlatformCommSnapshotEntity>()
                            .ne("claim_status", CLAIM_DISMISSED)
            );
            for (PlatformCommSnapshotEntity row : rows) {
                if (row == null) continue;
                String p = ScoringModels.normalizePlatform(row.getPlatform());
                PlatformCommSnapshotDto dto = toDto(row);
                boolean linked = CLAIM_AUTO_LINKED.equals(dto.getClaimStatus()) || CLAIM_CLAIMED.equals(dto.getClaimStatus());
                String ck = !isBlank(dto.getMatchedJobKey()) ? (p + ":" + dto.getMatchedJobKey().trim()) : null;
                if (linked && trackerService != null) {
                    if (ck == null || !activeTrackerKeys.contains(ck)) {
                        continue; // 已手动移出跟进，不再计入活跃提醒
                    }
                }
                annotateTriage(dto, row, triage, now);

                boolean isPending = CLAIM_PENDING.equals(dto.getClaimStatus());
                if (isPending) {
                    pendingCount++;
                    pendingByPlatform.merge(p, 1, Integer::sum);
                    if (dto.isSuspectedNoise()) suspectedNoiseCount++;
                }

                boolean hasUnread = dto.getUnreadCount() > 0 && !dto.isSuspectedNoise();
                int ackState = row.getInviteAcked() != null ? row.getInviteAcked() : INVITE_ACK_INITIAL;
                ApplicationTrackerService.InterviewHandleMarker marker = ck != null ? handledInviteMarkers.get(ck) : null;
                boolean suppressedByTracker = false;
                if (marker != null) {
                    if (marker.terminal()) {
                        suppressedByTracker = true;
                    } else if (ackState != INVITE_ACK_RETRIGGERED) {
                        LocalDateTime inviteAt = row.getLastActivityAt();
                        LocalDateTime handledAt = marker.handledAt();
                        suppressedByTracker = handledAt == null || inviteAt == null || !inviteAt.isAfter(handledAt);
                    }
                }
                boolean isInvite = COMM_INTERVIEW_INVITED.equals(dto.getCommStatus())
                        && ackState != INVITE_ACK_CONFIRMED
                        && !suppressedByTracker;
                boolean isAwaitingYou = (FOLLOWUP_AWAITING_YOU.equals(dto.getFollowupState())
                        || FOLLOWUP_NEEDS_HUMAN.equals(dto.getFollowupState()))
                        && !dto.isSuspectedNoise()
                        && !COMM_REJECTED.equals(dto.getCommStatus());
                if (isAwaitingYou) {
                    awaitingReplyCount++;
                }
                if (hasUnread) {
                    unreadThreads++;
                    unreadByPlatform.merge(p, 1, Integer::sum);
                    unreadMessages += dto.getUnreadCount();
                }
                if (isInvite) {
                    interviewInvites++;
                }
                if (hasUnread || isInvite) {
                    urgentSnapshots++;
                }
            }
        }
        return new ActiveCommCounts(
                unreadThreads, unreadMessages, interviewInvites, urgentSnapshots,
                pendingCount, suspectedNoiseCount, awaitingReplyCount,
                unreadByPlatform, pendingByPlatform
        );
    }

    /**
     * 侧边栏「面试与 Offer」双色分级气泡汇总（纯本地 SQLite 聚合，0 浏览器开销）：
     * - urgent（朱砂/玫瑰红）：存在未读 HR 动态、面试邀请或未来 72 小时内已排期面试；
     * - normal（天青/琥珀柔色）：无高优未读，但存在待认领动态；
     * - none：全部已清空。
     */
    public OffersBadgeSummaryDto getBadgeSummary() {
        ActiveCommCounts counts = computeActiveCommCounts();
        int unreadThreads = counts.unreadThreads();
        int unreadMessages = counts.unreadMessages();
        int interviewInvites = counts.interviewInvites();
        int urgentSnapshots = counts.urgentSnapshots();
        int pendingCount = counts.pendingCount();
        int suspectedNoiseCount = counts.suspectedNoiseCount();
        int awaitingReplyCount = counts.awaitingReplyCount();

        int upcomingInterviews = trackerService != null ? trackerService.countUpcomingInterviews(72) : 0;
        int highPriority = urgentSnapshots + upcomingInterviews;
        int actionablePending = Math.max(0, pendingCount - suspectedNoiseCount);
        String tone = highPriority > 0 ? "urgent" : (pendingCount > 0 || awaitingReplyCount > 0 ? "normal" : "none");
        int badgeNum = highPriority > 0 ? highPriority : Math.max(pendingCount, awaitingReplyCount);

        List<String> tipParts = new ArrayList<>();
        if (interviewInvites > 0) tipParts.add(interviewInvites + " 条面试邀请");
        if (unreadThreads > 0) tipParts.add(unreadThreads + " 条 HR 未读");
        if (awaitingReplyCount > 0) tipParts.add(awaitingReplyCount + " 条待我回复");
        if (upcomingInterviews > 0) tipParts.add(upcomingInterviews + " 场 72h 内面试");
        if (pendingCount > 0) {
            tipParts.add(suspectedNoiseCount > 0
                    ? pendingCount + " 条待认领（含 " + suspectedNoiseCount + " 条疑似群发）"
                    : pendingCount + " 条待认领动态");
        }
        String tooltip = tipParts.isEmpty() ? "面试与 Offer（暂无待处理动态）" : String.join(" · ", tipParts);

        return OffersBadgeSummaryDto.builder()
                .unreadThreadCount(unreadThreads)
                .unreadMessageCount(unreadMessages)
                .interviewInviteCount(interviewInvites)
                .upcomingInterviewCount(upcomingInterviews)
                .highPriorityCount(highPriority)
                .pendingCount(pendingCount)
                .actionablePendingCount(actionablePending)
                .suspectedNoiseCount(suspectedNoiseCount)
                .awaitingReplyCount(awaitingReplyCount)
                .badgeTone(tone)
                .badgeNumber(badgeNum)
                .tooltipSummary(tooltip)
                .syncRunning(syncRunning.get())
                .lastAutoSyncAt(lastAutoSyncAt != null ? lastAutoSyncAt.format(TS_FMT) : null)
                .build();
    }

    /**
     * 面向「平台动态」独立视图的全量动态查询（支持按平台与认领分类筛选，并实时核对活跃跟进状态与 0-Key 轻度降噪）。
     */
    public SnapshotFeedResult loadSnapshotFeed(String rawPlatformFilter, String rawClaimFilter) {
        Map<String, Integer> statusCounts = new LinkedHashMap<>();
        statusCounts.put("PENDING", 0);
        statusCounts.put("LINKED", 0);
        statusCounts.put("DISMISSED", 0);
        statusCounts.put("ALL", 0);

        Map<String, Integer> platformCounts = new LinkedHashMap<>();
        for (String p : ALL_PLATFORMS) {
            platformCounts.put(p, 0);
        }

        if (snapshotMapper == null) {
            return new SnapshotFeedResult(Collections.emptyList(), statusCounts, platformCounts);
        }

        String platformFilter = null;
        if (!isBlank(rawPlatformFilter) && !"ALL".equalsIgnoreCase(rawPlatformFilter.trim())) {
            String norm = ScoringModels.normalizePlatform(rawPlatformFilter);
            if (ALL_PLATFORMS.contains(norm)) {
                platformFilter = norm;
            }
        }
        String claimFilter = isBlank(rawClaimFilter) ? "PENDING" : rawClaimFilter.trim().toUpperCase(Locale.ROOT);
        Set<String> activeTrackerKeys = trackerService != null ? trackerService.listActiveCompositeKeys() : Collections.emptySet();
        TriageContext triage = loadTriageContext();
        LocalDateTime now = LocalDateTime.now();

        List<PlatformCommSnapshotEntity> rows = snapshotMapper.selectList(
                new QueryWrapper<PlatformCommSnapshotEntity>()
                        .orderByDesc("unread_count", "last_activity_at", "last_synced_at", "id"));

        Map<String, LocalJobVisualMeta> localMetaMap = loadLocalJobVisualMeta(rows);
        List<PlatformCommSnapshotDto> filtered = new ArrayList<>();
        for (PlatformCommSnapshotEntity row : rows) {
            if (row == null) continue;
            String p = ScoringModels.normalizePlatform(row.getPlatform());
            PlatformCommSnapshotDto dto = toDto(row, resolveLocalMetaForRow(row, localMetaMap));

            // 若快照标记为已入轨但用户随后在跟进页手动移出，则实诚视为已归档/可重新纳入，避免出现失效跳转
            boolean linked = CLAIM_AUTO_LINKED.equals(dto.getClaimStatus()) || CLAIM_CLAIMED.equals(dto.getClaimStatus());
            if (linked && trackerService != null) {
                String ck = !isBlank(dto.getMatchedJobKey()) ? (p + ":" + dto.getMatchedJobKey().trim()) : null;
                if (ck == null || !activeTrackerKeys.contains(ck)) {
                    dto.setClaimStatus(CLAIM_DISMISSED);
                    linked = false;
                }
            }

            annotateTriage(dto, row, triage, now);

            String bucket = linked ? "LINKED"
                    : CLAIM_PENDING.equals(dto.getClaimStatus()) ? "PENDING" : "DISMISSED";

            if (platformFilter == null || platformFilter.equals(p)) {
                statusCounts.merge(bucket, 1, Integer::sum);
                statusCounts.merge("ALL", 1, Integer::sum);
            }
            if ("ALL".equals(claimFilter) || claimFilter.equals(bucket)) {
                platformCounts.merge(p, 1, Integer::sum);
            }

            boolean matchPlatform = platformFilter == null || platformFilter.equals(p);
            boolean matchClaim = "ALL".equals(claimFilter) || claimFilter.equals(bucket);
            if (matchPlatform && matchClaim) {
                filtered.add(dto);
            }
        }

        // 0-Key 智能排序：真机会（非群发 > 面试邀请/未读 > 匹配求职方向/本地 JD > 强进展 > 最新）置顶，疑似群发沉底
        filtered.sort(Comparator
                .comparingInt((PlatformCommSnapshotDto d) -> d.isSuspectedNoise() ? 1 : 0)
                .thenComparingInt(d -> COMM_INTERVIEW_INVITED.equals(d.getCommStatus()) ? 0 : 1)
                .thenComparingInt(d -> -d.getUnreadCount())
                .thenComparingInt(d -> (d.isMatchesTrackKeyword() || d.isMatchedLocalJob()) ? 0 : 1)
                .thenComparingInt(d -> -commStatusRank(d.getCommStatus()))
                .thenComparing(d -> d.getLastActivityAt() != null ? d.getLastActivityAt() : "", Comparator.reverseOrder())
                .thenComparing(d -> d.getLastSyncedAt() != null ? d.getLastSyncedAt() : "", Comparator.reverseOrder()));

        return new SnapshotFeedResult(filtered, statusCounts, platformCounts);
    }

    /**
     * 批量加载所有已关联（AUTO_LINKED / CLAIMED）的最新平台动态，按 platform:jobKey 索引供「面试与 Offer」卡片展示。
     */
    public Map<String, PlatformCommSnapshotDto> loadLatestCommByCompositeKey() {
        if (snapshotMapper == null) return Collections.emptyMap();
        List<PlatformCommSnapshotEntity> rows = snapshotMapper.selectList(
                new QueryWrapper<PlatformCommSnapshotEntity>()
                        .isNotNull("matched_job_key")
                        .ne("matched_job_key", "")
                        .ne("claim_status", CLAIM_DISMISSED)
                        .orderByDesc("last_activity_at", "last_synced_at", "id"));
        Map<String, LocalJobVisualMeta> localMetaMap = loadLocalJobVisualMeta(rows);
        Map<String, PlatformCommSnapshotDto> out = new LinkedHashMap<>();
        for (PlatformCommSnapshotEntity row : rows) {
            if (row == null || isBlank(row.getMatchedJobKey())) continue;
            String ck = ScoringModels.normalizePlatform(row.getPlatform()) + ":" + row.getMatchedJobKey().trim();
            out.putIfAbsent(ck, toDto(row, resolveLocalMetaForRow(row, localMetaMap)));
        }
        return out;
    }

    /**
     * 查询所有「待认领动态（PENDING）」，非噪音高相关机会置顶，疑似群发沉底。
     */
    public List<PlatformCommSnapshotDto> loadPendingInboxItems() {
        if (snapshotMapper == null) return Collections.emptyList();
        TriageContext triage = loadTriageContext();
        LocalDateTime now = LocalDateTime.now();
        List<PlatformCommSnapshotEntity> rows = snapshotMapper.selectList(
                new QueryWrapper<PlatformCommSnapshotEntity>()
                        .eq("claim_status", CLAIM_PENDING)
                        .orderByDesc("unread_count", "last_activity_at", "updated_at", "id"));
        Map<String, LocalJobVisualMeta> localMetaMap = loadLocalJobVisualMeta(rows);
        List<PlatformCommSnapshotDto> list = new ArrayList<>();
        for (PlatformCommSnapshotEntity row : rows) {
            PlatformCommSnapshotDto dto = toDto(row, resolveLocalMetaForRow(row, localMetaMap));
            annotateTriage(dto, row, triage, now);
            list.add(dto);
        }
        list.sort(Comparator
                .comparingInt((PlatformCommSnapshotDto d) -> d.isSuspectedNoise() ? 1 : 0)
                .thenComparingInt(d -> -commStatusRank(d.getCommStatus()))
                .thenComparingInt(d -> -d.getUnreadCount())
                .thenComparingInt(d -> (d.isMatchesTrackKeyword() || d.isMatchedLocalJob()) ? 0 : 1)
                .thenComparing(d -> d.getLastActivityAt() != null ? d.getLastActivityAt() : "", Comparator.reverseOrder()));
        return list;
    }

    private record TrackKeywordGroup(String trackName, String colorTag, List<String> keywords) {}
    private record TriageContext(List<TrackKeywordGroup> tracks, List<String> excludeKeywords) {}

    private TriageContext loadTriageContext() {
        List<TrackKeywordGroup> trackGroups = new ArrayList<>();
        if (jobTrackMapper != null) {
            try {
                List<JobTrackEntity> entities = jobTrackMapper.selectList(
                        new QueryWrapper<JobTrackEntity>().eq("enabled", 1)
                );
                if (entities != null) {
                    for (JobTrackEntity t : entities) {
                        if (t == null) continue;
                        LinkedHashSet<String> kws = new LinkedHashSet<>();
                        if (!isBlank(t.getName())) kws.add(t.getName().trim());
                        kws.addAll(JobTrackService.parseStringList(t.getSearchKeywordsJson()));
                        if (!kws.isEmpty()) {
                            trackGroups.add(new TrackKeywordGroup(
                                    firstNonBlank(t.getName(), kws.iterator().next()),
                                    t.getColorTag(),
                                    new ArrayList<>(kws)
                            ));
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        List<String> excludes = new ArrayList<>();
        if (preferenceProfileService != null) {
            try {
                var prof = preferenceProfileService.getOrCreateActiveProfile();
                if (prof != null && prof.getExcludeKeywords() != null) {
                    for (String kw : prof.getExcludeKeywords()) {
                        if (!isBlank(kw) && kw.trim().length() >= 2) {
                            excludes.add(kw.trim());
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return new TriageContext(trackGroups, excludes);
    }

    private static void annotateTriage(
            PlatformCommSnapshotDto dto,
            PlatformCommSnapshotEntity row,
            TriageContext ctx,
            LocalDateTime now
    ) {
        if (dto == null || ctx == null) return;
        String preview = dto.getLastMessagePreview() != null ? dto.getLastMessagePreview().trim() : "";
        String combined = ((dto.getJobName() != null ? dto.getJobName() : "") + " "
                + preview + " " + (dto.getCompanyName() != null ? dto.getCompanyName() : "")).toLowerCase(Locale.ROOT);

        // 1. 正向匹配用户求职方向关键词
        for (TrackKeywordGroup group : ctx.tracks()) {
            for (String kw : group.keywords()) {
                if (matchesKeywordSmart(combined, kw)) {
                    dto.setMatchesTrackKeyword(true);
                    dto.setMatchedTrackName(group.trackName());
                    dto.setMatchedTrackColor(group.colorTag());
                    break;
                }
            }
            if (dto.isMatchesTrackKeyword()) break;
        }

        // 2. 保护：本地已采岗、面试邀请、已关联跟进绝不误标噪音
        boolean explicitSpam = STRONG_SPAM_OUTREACH_PATTERN.matcher(preview).find();
        boolean recentProgress = row != null && row.getLastActivityAt() != null
                && !row.getLastActivityAt().isBefore(now.minusDays(7))
                && isStrongProgress(dto.getCommStatus()) && !explicitSpam;
        boolean protectedItem = (dto.getUnreadCount() > 0 && !explicitSpam) || recentProgress
                || dto.isMatchedLocalJob()
                || COMM_INTERVIEW_INVITED.equals(dto.getCommStatus())
                || CLAIM_AUTO_LINKED.equals(dto.getClaimStatus())
                || CLAIM_CLAIMED.equals(dto.getClaimStatus());
        if (protectedItem) return;

        // 3. 命中用户自定义排除词
        for (String ex : ctx.excludeKeywords()) {
            if (matchesKeywordSmart(combined, ex)) {
                dto.setSuspectedNoise(true);
                dto.setNoiseReason("命中排除词：" + ex);
                return;
            }
        }

        // 4. 若已命中用户求职方向，不再按通用群发规则折叠
        if (dto.isMatchesTrackKeyword()) return;

        // 5. 职业词只用于低优先级消息归类，未读回复继续受保护
        if (explicitSpam || WEAK_OUTREACH_PATTERN.matcher(preview).find()) {
            dto.setSuspectedNoise(true);
            dto.setNoiseReason("疑似群发推广");
            return;
        }

        LocalDateTime act = row != null ? row.getLastActivityAt() : null;
        boolean olderThan7d = act != null && act.isBefore(now.minusDays(7));
        boolean olderThan14d = act != null && act.isBefore(now.minusDays(14));
        boolean olderThan21d = act != null && act.isBefore(now.minusDays(21));

        // 6. 通用模板冷问候（如「在考虑新的工作机会吗？」）
        if (!preview.isEmpty() && preview.length() <= 80
                && GENERIC_COLD_GREETING_PATTERN.matcher(preview).find()
                && (olderThan7d || isBlank(dto.getJobName()))) {
            dto.setSuspectedNoise(true);
            dto.setNoiseReason(olderThan14d ? "超 14 天模板问候" : "疑似通用群发");
            return;
        }

        // 7. 超 21 天未互动的库外久远消息
        if (dto.getUnreadCount() == 0 && olderThan21d) {
            dto.setSuspectedNoise(true);
            dto.setNoiseReason("超 21 天久远动态");
        }
    }

    private static boolean matchesKeywordSmart(String haystackLower, String rawKw) {
        if (isBlank(haystackLower) || isBlank(rawKw)) return false;
        String kw = rawKw.trim().toLowerCase(Locale.ROOT);
        if (kw.length() < 2) return false;
        boolean pureAsciiShort = kw.length() <= 3 && kw.chars().allMatch(c -> c < 128);
        if (pureAsciiShort) {
            return Pattern.compile("(?<![a-z0-9])" + Pattern.quote(kw) + "(?![a-z0-9])")
                    .matcher(haystackLower).find();
        }
        return haystackLower.contains(kw);
    }

    /**
     * 读取四平台只读同步状态汇总（绝不拉起浏览器）。
     */
    public List<PlatformCommSyncStateDto> loadSyncStates() {
        Map<String, PlatformCommSyncStateEntity> stored = new HashMap<>();
        if (syncStateMapper != null) {
            for (PlatformCommSyncStateEntity row : syncStateMapper.selectList(null)) {
                if (row != null && !isBlank(row.getPlatform())) {
                    stored.put(ScoringModels.normalizePlatform(row.getPlatform()), row);
                }
            }
        }
        ActiveCommCounts liveCounts = snapshotMapper != null ? computeActiveCommCounts() : null;
        LocalDateTime now = LocalDateTime.now();
        List<PlatformCommSyncStateDto> list = new ArrayList<>();
        for (String p : ALL_PLATFORMS) {
            PlatformCommSyncStateEntity s = stored.get(p);
            boolean loggedIn = commFetcher != null && commFetcher.isPlatformLoggedIn(p);
            boolean savedSession = commFetcher != null && commFetcher.hasPlatformSavedSession(p);
            long remain = computeCooldownRemainingSeconds(s, now);
            int liveUnreadThreads = liveCounts != null
                    ? liveCounts.unreadThreadsByPlatform().getOrDefault(p, 0)
                    : 0;
            int livePending = liveCounts != null
                    ? liveCounts.pendingByPlatform().getOrDefault(p, 0)
                    : countPendingByPlatform(p);
            list.add(PlatformCommSyncStateDto.builder()
                    .platform(p)
                    .platformLabel(ScoringModels.platformLabel(p))
                    .loggedIn(loggedIn)
                    .savedSession(savedSession)
                    .lastSyncedAt(s != null && s.getLastSyncedAt() != null ? s.getLastSyncedAt().format(TS_FMT) : null)
                    .lastStatus(s != null ? s.getLastStatus() : null)
                    .lastMessage(s != null ? s.getLastMessage() : null)
                    .fetchedCount(s != null && s.getFetchedCount() != null ? s.getFetchedCount() : 0)
                    .unreadTotal(s != null && s.getUnreadTotal() != null ? s.getUnreadTotal() : 0)
                    .unreadThreadCount(liveUnreadThreads)
                    .autoAdvancedCount(s != null && s.getAutoAdvancedCount() != null ? s.getAutoAdvancedCount() : 0)
                    .pendingInboxCount(livePending)
                    .cooldownRemainingSeconds(remain)
                    .build());
        }
        return list;
    }

    // ==================== 内部工具 ====================

    private void upsertSnapshot(
            PlatformCommSnapshotEntity existing,
            String platform,
            String threadKey,
            String externalJobKey,
            FetchedCommItem item,
            String matchedJobKey,
            Long matchedRowId,
            String companyName,
            String jobName,
            String salaryText,
            String previousStatus,
            String commStatus,
            String commStatusLabel,
            int unread,
            String claimStatus,
            boolean clearStaleInterviewCard,
            boolean olderActivity,
            LocalDateTime now
    ) {
        String preview = clampPreview(item.lastMessagePreview(), 140);
        boolean hasZhilianIm = ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                && (hasRealZhilianImChat(existing) || item.hasImChat() || isZhilianImSource(item.rawSource()));
        String extUrl = resolveUpsertExternalUrl(platform, externalJobKey, item.externalUrl(), existing, hasZhilianIm);
        int sender = lastMessageSender(item);
        boolean incomingFromHr = sender == MESSAGE_FROM_HR;
        String incomingEvidence = normalizeInterviewEvidence(item.interviewEvidence());
        String incomingEventKey = clamp(item.interviewEventKey(), 200);
        LocalDateTime incomingEventAt = item.interviewEventAt();
        if (incomingEventKey == null && EVIDENCE_STRUCTURED_CARD.equals(incomingEvidence)
                && !olderActivity && sender != MESSAGE_FROM_USER) {
            incomingEventKey = buildInterviewEventKey("card",
                    item.lastActivityAt() != null ? item.lastActivityAt().toString() : item.lastActivityLabel(),
                    preview);
            incomingEventAt = item.lastActivityAt();
        }
        // [PIT-09] 列表级只读摘要不点进聊天窗，仅发件人为 HR 的消息可标索要简历/换联系方式卡片（2026-12-21 真机实证）
        String incomingCard = normalizeCardType(item.cardType());
        if (!incomingFromHr && (CARD_RESUME_REQUEST.equals(incomingCard) || CARD_EXCHANGE_CONTACT.equals(incomingCard))) {
            incomingCard = CARD_NONE;
        }
        if (CARD_NONE.equals(incomingCard)) {
            incomingCard = PlaywrightPlatformCommFetcher.detectReadOnlyCardType(
                    preview, 0, COMM_INTERVIEW_INVITED.equals(commStatus), incomingFromHr);
        }
        FollowupResolution followup = resolveFollowupOnSync(existing, item, commStatus, now);
        if (existing == null) {
            PlatformCommSnapshotEntity entity = new PlatformCommSnapshotEntity();
            entity.setPlatform(platform);
            entity.setExternalThreadKey(threadKey);
            entity.setExternalJobKey(trimNullable(externalJobKey));
            entity.setMatchedJobKey(matchedJobKey);
            entity.setMatchedSourceRowId(matchedRowId);
            entity.setCompanyName(clamp(companyName, 160));
            entity.setJobName(clamp(jobName, 160));
            entity.setSalaryText(clamp(salaryText, 60));
            entity.setHrName(clamp(item.hrName(), 60));
            entity.setHrTitle(clamp(item.hrTitle(), 80));
            entity.setCommStatus(commStatus);
            entity.setCommStatusLabel(commStatusLabel);
            entity.setUnreadCount(unread);
            entity.setLastMessagePreview(preview);
            entity.setLastMessageFromHr(sender);
            entity.setLastActivityAt(item.lastActivityAt());
            entity.setLastActivityLabel(clamp(item.lastActivityLabel(), 40));
            entity.setExternalUrl(extUrl);
            entity.setClaimStatus(claimStatus);
            entity.setRawSource(clamp(item.rawSource(), 40));
            entity.setHasImChat((item.hasImChat() || isZhilianImSource(item.rawSource())
                    || (extUrl != null && extUrl.contains("/im"))) ? 1 : 0);
            entity.setDeliveryEventId(item.deliveryEventId());
            entity.setCardType(incomingCard);
            entity.setInviteAcked(INVITE_ACK_INITIAL);
            entity.setInterviewEvidence(COMM_INTERVIEW_INVITED.equals(commStatus) ? incomingEvidence : null);
            entity.setInterviewEventKey(COMM_INTERVIEW_INVITED.equals(commStatus) ? incomingEventKey : null);
            entity.setInterviewEventAt(COMM_INTERVIEW_INVITED.equals(commStatus) ? incomingEventAt : null);
            entity.setFollowupState(followup.followupState());
            entity.setManualFollowupLocked(followup.manualLocked() ? 1 : 0);
            entity.setJobAvailabilityStatus(AVAIL_UNKNOWN);
            entity.setLastSyncedAt(now);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            snapshotMapper.insert(entity);
            return;
        }
        boolean updateMessage = !olderActivity
                && ((!isBlank(item.deliveryEventId()) && !item.deliveryEventId().equals(existing.getDeliveryEventId()))
                || acceptsMessage(existing, item, preview));
        String source = mergeSnapshotRawSource(existing.getRawSource(), item.rawSource());
        String existingCard = normalizeCardType(existing.getCardType());
        String mergedCard;
        if (olderActivity && !(COMM_INTERVIEW_INVITED.equals(commStatus) && isDedicatedInterviewEventKey(incomingEventKey))) {
            mergedCard = existingCard;
        } else if (COMM_INTERVIEW_INVITED.equals(commStatus) && !clearStaleInterviewCard) {
            mergedCard = CARD_INTERVIEW_CARD.equals(existingCard) || CARD_INTERVIEW_CARD.equals(incomingCard)
                    ? CARD_INTERVIEW_CARD
                    : (updateMessage ? incomingCard : existingCard);
        } else if (updateMessage) {
            mergedCard = incomingCard;
        } else if (clearStaleInterviewCard && CARD_INTERVIEW_CARD.equals(existingCard)) {
            mergedCard = incomingCard;
        } else {
            mergedCard = existingCard;
        }

        String existingEventKey = trimNullable(existing.getInterviewEventKey());
        LocalDateTime existingEventAt = existing.getInterviewEventAt();
        int existingAck = existing.getInviteAcked() != null ? existing.getInviteAcked() : INVITE_ACK_INITIAL;

        String nextInterviewEvidence;
        String nextEventKey;
        LocalDateTime nextEventAt;
        int nextInviteAcked;
        if (!COMM_INTERVIEW_INVITED.equals(commStatus)) {
            nextInterviewEvidence = null;
            nextEventKey = null;
            nextEventAt = null;
            nextInviteAcked = INVITE_ACK_INITIAL;
        } else if (!COMM_INTERVIEW_INVITED.equals(previousStatus)) {
            nextInterviewEvidence = incomingEvidence;
            nextEventKey = incomingEventKey;
            nextEventAt = incomingEventAt;
            nextInviteAcked = INVITE_ACK_INITIAL;
        } else {
            nextInterviewEvidence = pickHigherInterviewEvidence(existing.getInterviewEvidence(), incomingEvidence);
            if (incomingEventKey == null) {
                // 普通聊天/常驻面试标签（Boss labelId=4、智联 showInterviewInviteStatus）不携带独立新事件指纹，
                // 保持原有面试事件与确认态不变，彻底杜绝普通回复反复误亮或覆盖事件。
                nextEventKey = existingEventKey;
                nextEventAt = existingEventAt;
                nextInviteAcked = existingAck;
            } else {
                boolean dedicatedEvent = isDedicatedInterviewEventKey(incomingEventKey);
                boolean olderInterviewEvent = (existingEventAt != null && incomingEventAt != null
                        && incomingEventAt.isBefore(existingEventAt))
                        || (!dedicatedEvent && olderActivity);
                if (olderInterviewEvent) {
                    nextEventKey = existingEventKey;
                    nextEventAt = existingEventAt;
                    nextInviteAcked = existingAck;
                } else if (incomingEventKey.equals(existingEventKey)) {
                    nextEventKey = existingEventKey;
                    nextEventAt = incomingEventAt != null ? incomingEventAt : existingEventAt;
                    nextInviteAcked = existingAck;
                } else {
                    // 1. 老库迁移已冻结历史确认基准到 existingEventAt，彻底免疫后续普通聊天对 last_activity_at 的改写；
                    boolean legacyAckedBackfillSameEvent = existingEventKey == null
                            && existingAck == INVITE_ACK_CONFIRMED
                            && existingEventAt != null
                            && incomingEventAt != null
                            && !incomingEventAt.isAfter(existingEventAt);
                    // 2. 同一场已确认面试在 10 分钟窗口内跨来源回显（聊天卡片 <-> 专有面试列表）不重复提醒，并优先保留专有指纹
                    boolean crossSourceSameInterview = existingEventKey != null
                            && existingAck == INVITE_ACK_CONFIRMED
                            && (dedicatedEvent != isDedicatedInterviewEventKey(existingEventKey))
                            && existingEventAt != null
                            && incomingEventAt != null
                            && Math.abs(Duration.between(existingEventAt, incomingEventAt).toMinutes()) <= 10;
                    if (crossSourceSameInterview) {
                        nextEventKey = dedicatedEvent ? incomingEventKey : existingEventKey;
                        nextEventAt = dedicatedEvent ? incomingEventAt : existingEventAt;
                        nextInviteAcked = existingAck;
                    } else {
                        nextEventKey = incomingEventKey;
                        nextEventAt = incomingEventAt != null ? incomingEventAt : existingEventAt;
                        nextInviteAcked = legacyAckedBackfillSameEvent ? existingAck : INVITE_ACK_RETRIGGERED;
                    }
                }
            }
        }

        boolean upgradeThreadKey = !isBlank(threadKey) && !threadKey.equals(existing.getExternalThreadKey());
        String prevUrl = existing.getExternalUrl() != null ? existing.getExternalUrl().trim() : "";
        String prevFullNum = ZhilianJobKey.extractDetailNumberFromUrl(prevUrl);
        String nextFullNum = ZhilianJobKey.extractDetailNumberFromUrl(extUrl);
        boolean urlActuallyChanged = !extUrl.equalsIgnoreCase(prevUrl)
                && (prevFullNum == null || nextFullNum == null || !prevFullNum.equalsIgnoreCase(nextFullNum));
        boolean clearInvalidAfterUpgrade = AVAIL_LINK_INVALID.equals(normalizeAvailabilityStatus(existing.getJobAvailabilityStatus()))
                && ScoringModels.PLATFORM_ZHILIAN.equals(platform)
                && nextFullNum != null
                && urlActuallyChanged;
        snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                .eq("id", existing.getId())
                .set(upgradeThreadKey, "external_thread_key", threadKey)
                .set(!isBlank(externalJobKey), "external_job_key", trimNullable(externalJobKey))
                .set("matched_job_key", matchedJobKey)
                .set("matched_source_row_id", matchedRowId)
                .set(!isBlank(companyName), "company_name", clamp(companyName, 160))
                .set(!isBlank(jobName), "job_name", clamp(jobName, 160))
                .set(!isBlank(salaryText), "salary_text", clamp(salaryText, 60))
                .set(!isBlank(item.hrName()), "hr_name", clamp(item.hrName(), 60))
                .set(!isBlank(item.hrTitle()), "hr_title", clamp(item.hrTitle(), 80))
                .set("comm_status", commStatus)
                .set("comm_status_label", commStatusLabel)
                .set("unread_count", unread)
                .set(updateMessage, "last_message_preview", preview)
                .set(updateMessage, "last_message_from_hr", sender)
                .set(updateMessage && item.lastActivityAt() != null, "last_activity_at", item.lastActivityAt())
                .set(updateMessage, "last_activity_label", clamp(item.lastActivityLabel(), 40))
                .set("external_url", extUrl)
                .set("claim_status", claimStatus)
                .set(!isBlank(source), "raw_source", clamp(source, 40))
                .set(hasRealZhilianImChat(existing) || item.hasImChat() || isZhilianImSource(item.rawSource())
                        || (extUrl != null && extUrl.contains("/im")), "has_im_chat", 1)
                .set(!isBlank(item.deliveryEventId()), "delivery_event_id", item.deliveryEventId())
                .set("card_type", mergedCard)
                .set("invite_acked", nextInviteAcked)
                .set("interview_evidence", nextInterviewEvidence)
                .set("interview_event_key", nextEventKey)
                .set("interview_event_at", nextEventAt)
                .set("followup_state", followup.followupState())
                .set("manual_followup_locked", followup.manualLocked() ? 1 : 0)
                .set(clearInvalidAfterUpgrade, "job_availability_status", AVAIL_UNKNOWN)
                .set(clearInvalidAfterUpgrade, "job_availability_note", null)
                .set("last_synced_at", now)
                .set("updated_at", now));
        if (clearInvalidAfterUpgrade && matchedRowId != null) {
            clearLocalJobLinkInvalid(platform, matchedRowId);
        }
    }

    private static String resolveUpsertExternalUrl(
            String platform,
            String externalJobKey,
            String rawIncomingUrl,
            PlatformCommSnapshotEntity existing,
            boolean hasZhilianIm
    ) {
        String incoming = !isBlank(rawIncomingUrl) ? rawIncomingUrl.trim() : "";
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
            if (ZhilianJobKey.extractDetailNumberFromUrl(incoming) != null) {
                return incoming;
            }
            String canonical = ZhilianJobKey.canonicalDetailUrl(externalJobKey);
            if (canonical != null) {
                return canonical;
            }
            String existingUrl = existing != null && !isBlank(existing.getExternalUrl()) ? existing.getExternalUrl().trim() : "";
            if (ZhilianJobKey.extractDetailNumberFromUrl(existingUrl) != null) {
                return existingUrl;
            }
            if (!incoming.isEmpty() && !ZhilianJobKey.isBrokenDetailUrl(incoming)) {
                return incoming;
            }
            return hasZhilianIm ? "https://i.zhaopin.com/im" : defaultPlatformCommUrl(platform);
        }
        return !incoming.isEmpty() ? incoming : defaultPlatformCommUrl(platform);
    }

    private void saveSyncState(
            PlatformSyncSession session,
            String platform,
            PlatformCommSyncStateEntity prev,
            String status,
            String message,
            int fetchedCount,
            int unreadTotal,
            int autoAdvancedCount,
            int pendingInboxCount,
            LocalDateTime now,
            boolean updateLastSyncedAt
    ) {
        if (syncStateMapper == null) return;
        ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeSnapshotWriteLock,
                () -> {
                    // 可能在最后一条记录入库与统计写回之间换号。
                    if (!session.current()) return 0;
                    PlatformCommSyncStateEntity entity = prev != null ? prev : new PlatformCommSyncStateEntity();
                    entity.setPlatform(platform);
                    if (updateLastSyncedAt) {
                        entity.setLastSyncedAt(now);
                    }
                    entity.setLastStatus(status);
                    entity.setLastMessage(clamp(message, 240));
                    entity.setFetchedCount(fetchedCount);
                    entity.setUnreadTotal(unreadTotal);
                    entity.setAutoAdvancedCount(autoAdvancedCount);
                    entity.setPendingInboxCount(pendingInboxCount);
                    entity.setUpdatedAt(now);
                    if (prev == null) {
                        syncStateMapper.insert(entity);
                    } else {
                        syncStateMapper.updateById(entity);
                    }
                    return 1;
                }
        );
    }

    private PlatformCommSnapshotEntity findSnapshot(String platform, String externalThreadKey) {
        return snapshotMapper.selectOne(new QueryWrapper<PlatformCommSnapshotEntity>()
                .eq("platform", platform)
                .eq("external_thread_key", externalThreadKey));
    }

    private int countPendingByPlatform(String platform) {
        if (snapshotMapper == null) return 0;
        Long cnt = snapshotMapper.selectCount(new QueryWrapper<PlatformCommSnapshotEntity>()
                .eq("platform", platform)
                .eq("claim_status", CLAIM_PENDING));
        return cnt != null ? cnt.intValue() : 0;
    }

    private long computeCooldownRemainingSeconds(PlatformCommSyncStateEntity state, LocalDateTime now) {
        if (state == null || PlatformCommFetcher.STATUS_NOT_LOGGED_IN.equals(state.getLastStatus())) return 0L;
        boolean succeeded = PlatformCommFetcher.STATUS_SUCCESS.equals(state.getLastStatus());
        LocalDateTime attemptedAt = succeeded ? state.getLastSyncedAt() : lastFailedAttempt.get(state.getPlatform());
        if (attemptedAt == null) return 0L;
        long window = succeeded ? cooldownSeconds : FAILED_ATTEMPT_COOLDOWN_SECONDS;
        long elapsed = Math.max(0L, Duration.between(attemptedAt, now).getSeconds());
        return Math.max(0L, window - elapsed);
    }

    private List<String> resolveTargetPlatforms(List<String> requested) {
        if (requested == null || requested.isEmpty()) return ALL_PLATFORMS;
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String r : requested) {
            if (isBlank(r)) continue;
            String norm = ScoringModels.normalizePlatform(r);
            if (ALL_PLATFORMS.contains(norm)) set.add(norm);
        }
        return set.isEmpty() ? ALL_PLATFORMS : new ArrayList<>(set);
    }

    private record LocalJobIndex(
            Map<String, BossJobDataEntity> byJobKey,
            Map<String, List<BossJobDataEntity>> byEncryptId,
            Map<String, List<BossJobDataEntity>> byCompanyTitle,
            Map<String, List<BossJobDataEntity>> zhilianByNumericSuffix
    ) {}

    private LocalJobIndex buildLocalJobIndex(String platform) {
        List<BossJobDataEntity> jobs = loadPlatformJobs(platform);
        Map<String, BossJobDataEntity> byKey = new HashMap<>();
        Map<String, List<BossJobDataEntity>> byEncryptId = new HashMap<>();
        Map<String, List<BossJobDataEntity>> byCompTitle = new HashMap<>();
        Map<String, List<BossJobDataEntity>> zhilianBySuffix = new HashMap<>();
        boolean isZhilian = ScoringModels.PLATFORM_ZHILIAN.equals(ScoringModels.normalizePlatform(platform));
        for (BossJobDataEntity j : MarketInsightService.deduplicateByJobKey(jobs)) {
            if (j == null) continue;
            String jk = BossService.buildBossJobKey(j);
            if (!jk.isBlank()) {
                byKey.put(jk, j);
                if (isZhilian && ZhilianJobKey.isValidDetailJobNumber(jk)) {
                    String suffix = ZhilianJobKey.extractNumericSuffix(jk);
                    if (suffix != null) {
                        zhilianBySuffix.computeIfAbsent(suffix, k -> new ArrayList<>()).add(j);
                    }
                }
            }
            if (!isBlank(j.getEncryptId())) {
                byEncryptId.computeIfAbsent(j.getEncryptId().trim(), k -> new ArrayList<>()).add(j);
            }
            String ctKey = companyTitleKey(j.getCompanyName(), j.getJobName());
            if (ctKey != null) {
                byCompTitle.computeIfAbsent(ctKey, k -> new ArrayList<>()).add(j);
            }
        }
        return new LocalJobIndex(byKey, byEncryptId, byCompTitle, zhilianBySuffix);
    }

    private BossJobDataEntity matchZhilianLocalByNumericSuffix(
            LocalJobIndex index, String digits, String jobName, String companyName
    ) {
        if (index == null || !ZhilianJobKey.isNumericOnlyJobId(digits) || isBlank(jobName)) return null;
        List<BossJobDataEntity> candidates = index.zhilianByNumericSuffix().get(digits.trim());
        if (candidates == null || candidates.isEmpty()) return null;
        String targetTitle = jobName.trim();
        String targetCompany = !isBlank(companyName) ? companyName.trim() : null;
        List<BossJobDataEntity> verified = new ArrayList<>();
        for (BossJobDataEntity c : candidates) {
            if (c == null || isBlank(c.getJobName())) continue;
            if (!targetTitle.equalsIgnoreCase(c.getJobName().trim())) continue;
            if (targetCompany != null && !isBlank(c.getCompanyName())
                    && !targetCompany.equalsIgnoreCase(c.getCompanyName().trim())) {
                continue;
            }
            verified.add(c);
        }
        return verified.size() == 1 ? verified.get(0) : null;
    }

    private BossJobDataEntity matchLocalJob(
            String platform,
            LocalJobIndex index,
            Set<String> ambiguousZhilianSuffixes,
            String threadKey,
            String externalJobKey,
            FetchedCommItem item
    ) {
        if (!isBlank(externalJobKey)) {
            if (ScoringModels.PLATFORM_BOSS.equals(platform)) {
                return findBossExisting(index, threadKey, externalJobKey);
            }
            if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
                BossJobDataEntity exact = index.byJobKey().get(externalJobKey.trim());
                if (exact != null) return exact;
                if (ZhilianJobKey.isNumericOnlyJobId(externalJobKey)) {
                    if (ambiguousZhilianSuffixes != null && ambiguousZhilianSuffixes.contains(externalJobKey.trim())) {
                        return null;
                    }
                    return matchZhilianLocalByNumericSuffix(index, externalJobKey, item.jobName(), item.companyName());
                }
                return null;
            }
            if (ScoringModels.PLATFORM_WPIN.equals(platform)) {
                String jid = wpinExternalJobId(externalJobKey);
                if (jid == null) return null;
                return index.byJobKey().getOrDefault("wpin:" + jid, index.byJobKey().get(jid));
            }
            if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
                String normKey = GxrcJobKey.normalize(externalJobKey);
                if (normKey == null) return null;
                String hex = GxrcJobKey.extractGuidHex(normKey);
                return index.byJobKey().getOrDefault(normKey, hex != null ? index.byJobKey().get(hex) : null);
            }
            return index.byJobKey().get(externalJobKey);
        }
        // M3.4 / E09：广西人才网无有效 positionGuid 时（企业访问、弱匹配直聊）绝不凭公司+岗位名自动挂接本地投递阶段
        if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
            return null;
        }
        BossJobDataEntity byThread = index.byJobKey().get(threadKey);
        if (byThread != null) return byThread;
        String ctKey = companyTitleKey(item.companyName(), item.jobName());
        if (ctKey != null) {
            List<BossJobDataEntity> matches = index.byCompanyTitle().get(ctKey);
            if (matches != null && matches.size() == 1) {
                return matches.get(0);
            }
        }
        return null;
    }

    private static boolean matchesSnapshotIdentity(String platform, PlatformCommSnapshotEntity snap, BossJobDataEntity job) {
        return matchesJobIdentity(platform, snap.getExternalThreadKey(), snap.getExternalJobKey(), job);
    }

    private static boolean matchesJobIdentity(String platform, String threadKey, String externalKey, BossJobDataEntity job) {
        if (isBlank(externalKey)) return true;
        String key = externalKey.trim();
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
            return ZhilianJobKey.matchesKey(key, BossService.buildBossJobKey(job))
                    || (!isBlank(job.getEncryptId()) && ZhilianJobKey.matchesKey(key, job.getEncryptId()));
        }
        if (ScoringModels.PLATFORM_WPIN.equals(platform)) {
            String jid = wpinExternalJobId(key);
            return jid != null && jid.equals(wpinExternalJobId(BossService.buildBossJobKey(job)));
        }
        if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
            return GxrcJobKey.matches(key, BossService.buildBossJobKey(job));
        }
        if (!key.equals(job.getEncryptId()) && !key.equals(BossService.buildBossJobKey(job))) return false;
        if (!ScoringModels.PLATFORM_BOSS.equals(platform)) return true;
        String expectedRecruiter = bossRecruiterFromThread(threadKey, key);
        return expectedRecruiter == null || isBlank(job.getEncryptUserId()) || expectedRecruiter.equals(job.getEncryptUserId().trim());
    }

    public static String wpinExternalJobId(String jobKey) {
        if (isBlank(jobKey)) return null;
        String jid = jobKey.trim().replaceFirst("^wpin:", "");
        return jid.matches("[0-9]{1,18}") ? jid : null;
    }

    private static String bossRecruiterFromThread(String threadKey, String externalJobKey) {
        if (isBlank(threadKey) || isBlank(externalJobKey)) return null;
        String prefix = externalJobKey.trim() + ":";
        return threadKey.startsWith(prefix) ? trimNullable(threadKey.substring(prefix.length())) : null;
    }

    private BossJobDataEntity loadLocalJob(String platform, Long rowId) {
        if (rowId == null) return null;
        if (adapterRegistry != null && adapterRegistry.find(platform).isPresent()) {
            return adapterRegistry.getScoringViewById(platform, rowId);
        }
        return ScoringModels.PLATFORM_BOSS.equals(platform) && bossService != null
                ? bossService.getBossJobById(rowId) : null;
    }

    private List<BossJobDataEntity> loadPlatformJobs(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.listScoringViews(p);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.listAllBossJobs() : Collections.emptyList();
    }

    private void primeSnapshotWriteLock() {
        if (snapshotMapper != null) {
            snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>().setSql("id = id").apply("1 = 0"));
        }
    }

    public static String normalizeCommStatus(String raw) {
        if (raw == null || raw.isBlank()) return COMM_APPLIED;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case COMM_VIEWED -> COMM_VIEWED;
            case COMM_INTERESTED -> COMM_INTERESTED;
            case COMM_REPLIED -> COMM_REPLIED;
            case COMM_INTERVIEW_INVITED -> COMM_INTERVIEW_INVITED;
            case COMM_REJECTED -> COMM_REJECTED;
            default -> COMM_APPLIED;
        };
    }

    public static String commStatusLabel(String status) {
        return switch (normalizeCommStatus(status)) {
            case COMM_VIEWED -> "HR已查看";
            case COMM_INTERESTED -> "对方有意向";
            case COMM_REPLIED -> "HR已回复";
            case COMM_INTERVIEW_INVITED -> "邀面试";
            case COMM_REJECTED -> "不合适";
            default -> "已投递";
        };
    }

    public static int commStatusRank(String status) {
        if (status == null || status.isBlank()) return 0;
        return switch (normalizeCommStatus(status)) {
            case COMM_APPLIED -> 1;
            case COMM_VIEWED -> 2;
            case COMM_INTERESTED -> 3;
            case COMM_REPLIED -> 4;
            case COMM_INTERVIEW_INVITED -> 5;
            case COMM_REJECTED -> 1;
            default -> 0;
        };
    }

    public static boolean isStrongProgress(String commStatus) {
        String norm = normalizeCommStatus(commStatus);
        return COMM_REPLIED.equals(norm) || COMM_INTERESTED.equals(norm) || COMM_INTERVIEW_INVITED.equals(norm);
    }

    public static String mapCommStatusToTrackerStage(String commStatus) {
        return switch (normalizeCommStatus(commStatus)) {
            case COMM_INTERVIEW_INVITED -> ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED;
            case COMM_REPLIED, COMM_INTERESTED -> ApplicationTrackerService.STAGE_REPLIED;
            case COMM_APPLIED, COMM_VIEWED -> ApplicationTrackerService.STAGE_APPLIED;
            case COMM_REJECTED -> null;
            default -> ApplicationTrackerService.STAGE_APPLIED;
        };
    }

    public static String defaultPlatformCommUrl(String platform) {
        return switch (ScoringModels.normalizePlatform(platform)) {
            case ScoringModels.PLATFORM_BOSS -> "https://www.zhipin.com/web/geek/chat";
            case ScoringModels.PLATFORM_ZHILIAN -> "https://i.zhaopin.com/schedule";
            case ScoringModels.PLATFORM_LIEPIN -> "https://c.liepin.com/im/";
            case ScoringModels.PLATFORM_JOB51 -> "https://i.51job.com/userset/my_apply.php?lang=c";
            case ScoringModels.PLATFORM_WPIN -> "https://www.wpinjobs.com/personal/jobs_apply.htm";
            case ScoringModels.PLATFORM_GXRC -> "https://my.gxrc.com/Delivery";
            default -> "";
        };
    }

    public static boolean isZhilianImSource(String rawSource) {
        if (rawSource == null) return false;
        String norm = rawSource.trim();
        return "ZHILIAN_IM".equalsIgnoreCase(norm) || "ZHILIAN_IM_DELIVERED".equalsIgnoreCase(norm);
    }

    /** 智联记录是否已核实存在真实聊天会话（独立保留 hasImChat，避免被投递凭证来源覆盖）。 */
    public static boolean hasRealZhilianImChat(PlatformCommSnapshotEntity e) {
        if (e == null) return false;
        if (Integer.valueOf(1).equals(e.getHasImChat())) return true;
        if (isZhilianImSource(e.getRawSource())) return true;
        return !isBlank(e.getExternalUrl()) && e.getExternalUrl().contains("/im");
    }

    private static final Pattern BOSS_ENCRYPT_ID_PATTERN = Pattern.compile("^(?=.*[A-Za-z])[A-Za-z0-9._~+/=-]{6,128}$");
    private static final Pattern BOSS_THREAD_JOB_PREFIX_PATTERN = Pattern.compile("^(?=.*[A-Za-z])[A-Za-z0-9._~-]{6,128}$");
    private static final Set<String> BOSS_DISALLOWED_THREAD_PREFIXES = Set.of(
            "row", "id", "job", "thread", "msg", "chat", "item", "key", "snapshot", "unknown", "record", "user"
    );

    // [PIT-10] Boss `/web/geek/chat` 仅认 `?id=<encryptBossId>` 深链（无需 securityId），严禁把 encryptJobId 拼入 `?id=`（2026-12-24 真机实证）
    public static boolean isBossChatDeepLinkUrl(String rawUrl) {
        return isBossChatDeepLinkUrl(rawUrl, null);
    }

    public static boolean isBossChatDeepLinkUrl(String rawUrl, String externalJobKey) {
        if (isBlank(rawUrl)) return false;
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (Exception ignored) {
            return false;
        }
        String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
        if (!"https".equals(scheme) && !"http".equals(scheme)) return false;
        if (uri.getRawUserInfo() != null) return false;
        String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
        if (!"www.zhipin.com".equals(host) && !"zhipin.com".equals(host)) return false;
        String path = uri.getPath() != null ? uri.getPath() : "";
        if (!"/web/geek/chat".equals(path) && !"/web/geek/chat/".equals(path)) return false;
        String query = uri.getRawQuery();
        if (isBlank(query)) return false;
        String cleanJobKey = (!isBlank(externalJobKey) && !externalJobKey.contains(":")) ? externalJobKey.trim() : null;
        for (String pair : query.split("&")) {
            int eq = pair.indexOf('=');
            if (eq > 0 && "id".equals(pair.substring(0, eq).trim())) {
                String rawVal = pair.substring(eq + 1).trim();
                if (rawVal.isEmpty()) continue;
                String decoded;
                try {
                    decoded = java.net.URLDecoder.decode(rawVal, StandardCharsets.UTF_8).trim();
                } catch (Exception ignored) {
                    return false;
                }
                if (!BOSS_ENCRYPT_ID_PATTERN.matcher(decoded).matches()) return false;
                if (cleanJobKey != null && decoded.equals(cleanJobKey)) return false;
                return true;
            }
        }
        return false;
    }

    public static String buildBossChatUrl(String encryptBossId) {
        if (isBlank(encryptBossId)) return defaultPlatformCommUrl(ScoringModels.PLATFORM_BOSS);
        String trimmed = encryptBossId.trim();
        if (!BOSS_ENCRYPT_ID_PATTERN.matcher(trimmed).matches()) {
            return defaultPlatformCommUrl(ScoringModels.PLATFORM_BOSS);
        }
        String encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8).replace("%7E", "~");
        return defaultPlatformCommUrl(ScoringModels.PLATFORM_BOSS) + "?id=" + encoded;
    }

    /**
     * 仅从合法 Boss 线程键（`boss:<encryptBossId>` 或 `<encryptJobId>:<encryptBossId>`）提取招聘者加密 ID；
     * 拒绝任意伪前缀（如 `row:12345`）、纯数字或与 `externalJobKey` 相同的岗位编号，严防触发官网「该boss不在好友列表」。
     */
    public static String extractBossEncryptBossId(PlatformCommSnapshotEntity e) {
        if (e == null) return null;
        String jobKey = !isBlank(e.getExternalJobKey()) ? e.getExternalJobKey().trim() : null;
        String fromThread = extractBossEncryptIdFromCompositeKey(e.getExternalThreadKey(), jobKey);
        if (fromThread != null) return fromThread;
        return extractBossEncryptIdFromCompositeKey(e.getMatchedJobKey(), jobKey);
    }

    private static String extractBossEncryptIdFromCompositeKey(String compositeKey, String externalJobKey) {
        if (isBlank(compositeKey)) return null;
        String trimmed = compositeKey.trim();
        int firstColon = trimmed.indexOf(':');
        if (firstColon <= 0 || firstColon != trimmed.lastIndexOf(':') || firstColon >= trimmed.length() - 1) {
            return null;
        }
        String prefix = trimmed.substring(0, firstColon).trim();
        String candidate = trimmed.substring(firstColon + 1).trim();
        if (!BOSS_ENCRYPT_ID_PATTERN.matcher(candidate).matches()) return null;
        String cleanJobKey = (!isBlank(externalJobKey) && !externalJobKey.contains(":")) ? externalJobKey.trim() : null;
        if (cleanJobKey != null && candidate.equals(cleanJobKey)) {
            return null;
        }
        boolean validPrefix = "boss".equalsIgnoreCase(prefix)
                || (cleanJobKey != null && prefix.equals(cleanJobKey))
                || (BOSS_THREAD_JOB_PREFIX_PATTERN.matcher(prefix).matches()
                && !BOSS_DISALLOWED_THREAD_PREFIXES.contains(prefix.toLowerCase(Locale.ROOT)));
        return validPrefix ? candidate : null;
    }

    /** 智联详情链接失效/畸形时的统一回退地址（与每日简报、沟通中心共用）：有真实 IM 退聊天页，否则退求职进展。 */
    public static String resolveInvalidZhilianFallbackUrl(PlatformCommSnapshotEntity e) {
        return hasRealZhilianImChat(e)
                ? "https://i.zhaopin.com/im"
                : defaultPlatformCommUrl(ScoringModels.PLATFORM_ZHILIAN);
    }

    public static String resolveChatUrl(PlatformCommSnapshotEntity e) {
        if (e == null) return "";
        String platform = ScoringModels.normalizePlatform(e.getPlatform());
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform) && hasRealZhilianImChat(e)) {
            return "https://i.zhaopin.com/im";
        }
        String url = !isBlank(e.getExternalUrl()) ? e.getExternalUrl().trim() : "";
        if (ScoringModels.PLATFORM_WPIN.equals(platform)) {
            return switch (Objects.toString(e.getRawSource(), "")) {
                case "WPIN_INTERVIEW" -> "https://www.wpinjobs.com/personal/jobs_interview.htm";
                case "WPIN_ATTENTION" -> "https://www.wpinjobs.com/personal/attention_me.htm";
                default -> defaultPlatformCommUrl(platform);
            };
        }
        if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
            return switch (Objects.toString(e.getRawSource(), "")) {
                case "GXRC_VISIT" -> "https://my.gxrc.com/WhoViewedMe";
                case "GXRC_CHAT", "GXRC_CHAT_INVITE" -> "https://my.gxrc.com/Chat";
                default -> defaultPlatformCommUrl(platform);
            };
        }
        if (ScoringModels.PLATFORM_BOSS.equals(platform)) {
            if (isBossChatDeepLinkUrl(url, e.getExternalJobKey())) {
                return url;
            }
            String bossId = extractBossEncryptBossId(e);
            if (!isBlank(bossId)) {
                return buildBossChatUrl(bossId);
            }
            return defaultPlatformCommUrl(platform);
        }
        if (ScoringModels.PLATFORM_LIEPIN.equals(platform) && url.contains("/im")) {
            return url;
        }
        if (ScoringModels.PLATFORM_ZHILIAN.equals(platform) && url.contains("/im")) {
            return url;
        }
        return defaultPlatformCommUrl(platform);
    }

    private static String resolvePreferredExternalUrl(PlatformCommSnapshotEntity e) {
        String p = ScoringModels.normalizePlatform(e.getPlatform());
        String url = !isBlank(e.getExternalUrl()) ? e.getExternalUrl().trim() : "";
        String key = !isBlank(e.getExternalJobKey()) ? e.getExternalJobKey().trim() : "";
        if (ScoringModels.PLATFORM_BOSS.equals(p)) {
            if (!key.isEmpty() && (url.isEmpty() || url.contains("/web/geek/chat"))) {
                return "https://www.zhipin.com/job_detail/" + key + ".html";
            }
            if (url.isEmpty() || (url.contains("/web/geek/chat") && !isBossChatDeepLinkUrl(url, key))) {
                return resolveChatUrl(e);
            }
        }
        if (ScoringModels.PLATFORM_LIEPIN.equals(p) && !key.isEmpty() && (url.isEmpty() || url.contains("/im"))) {
            return "https://www.liepin.com/job/" + key + ".shtml";
        }
        if (ScoringModels.PLATFORM_ZHILIAN.equals(p)) {
            boolean brokenDetailUrl = ZhilianJobKey.isBrokenDetailUrl(url);
            if (ZhilianJobKey.extractDetailNumberFromUrl(url) != null) {
                return url;
            }
            String canonical = ZhilianJobKey.canonicalDetailUrl(key);
            if (canonical != null && (url.isEmpty() || brokenDetailUrl
                    || url.contains("/schedule") || url.contains("/im") || url.contains("/interview"))) {
                return canonical;
            }
            if (brokenDetailUrl || (url.contains("/schedule") && hasRealZhilianImChat(e))) {
                return hasRealZhilianImChat(e) ? "https://i.zhaopin.com/im" : defaultPlatformCommUrl(p);
            }
        }
        if (ScoringModels.PLATFORM_WPIN.equals(p) && !key.isEmpty()) {
            String cleanKey = wpinExternalJobId(key);
            if (cleanKey != null && (url.isEmpty() || url.contains("/personal/"))) {
                return "https://www.wpinjobs.com/jobs/jobs-show-" + cleanKey + "-.htm";
            }
        }
        if (ScoringModels.PLATFORM_GXRC.equals(p) && !key.isEmpty()) {
            String canonical = GxrcJobKey.canonicalDetailUrl(key);
            if (canonical != null && (url.isEmpty() || url.contains("my.gxrc.com"))) {
                return canonical;
            }
        }
        return !url.isEmpty() ? url : defaultPlatformCommUrl(p);
    }

    private static final int MESSAGE_FROM_HR = 1;
    private static final int MESSAGE_FROM_USER = 0;
    private static final int MESSAGE_SENDER_UNKNOWN = -1;

    private static boolean isPassiveWpinSource(String source) {
        return "WPIN_APPLY".equals(source)
                || "WPIN_ATTENTION".equals(source)
                || "GXRC_DELIVERY".equals(source)
                || "GXRC_VISIT".equals(source)
                || "GXRC_CHAT_INVITE".equals(source)
                || "GXRC_CHAT".equals(source);
    }

    private static int lastMessageSender(FetchedCommItem item) {
        if (isPassiveWpinSource(item.rawSource())) return MESSAGE_SENDER_UNKNOWN;
        if ("LIEPIN_IM_DOM".equals(item.rawSource()) && item.unreadCount() == 0) return MESSAGE_SENDER_UNKNOWN;
        return item.lastMessageFromHr() ? MESSAGE_FROM_HR : MESSAGE_FROM_USER;
    }

    public static boolean isConfirmedIncoming(PlatformCommSnapshotEntity row) {
        return row != null && !isPassiveWpinSource(row.getRawSource())
                && Integer.valueOf(MESSAGE_FROM_HR).equals(row.getLastMessageFromHr());
    }

    public static boolean isConfirmedOutgoing(PlatformCommSnapshotEntity row) {
        return row != null && !isPassiveWpinSource(row.getRawSource())
                && Integer.valueOf(MESSAGE_FROM_USER).equals(row.getLastMessageFromHr())
                && !("LIEPIN_IM_DOM".equals(row.getRawSource())
                && (row.getUnreadCount() == null || row.getUnreadCount() == 0));
    }

    private static boolean acceptsMessage(PlatformCommSnapshotEntity existing, FetchedCommItem item, String preview) {
        return existing == null || (!isOlderActivity(item, existing)
                && (preview != null || existing.getLastMessagePreview() == null));
    }

    public record FollowupResolution(String followupState, boolean manualLocked) {}

    public static FollowupResolution resolveFollowupOnSync(
            PlatformCommSnapshotEntity existing,
            FetchedCommItem item,
            String commStatus,
            LocalDateTime now
    ) {
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        boolean locked = existing != null && Integer.valueOf(1).equals(existing.getManualFollowupLocked());
        if (!acceptsMessage(existing, item, clampPreview(item.lastMessagePreview(), 140))) {
            return new FollowupResolution(normalizeFollowupState(existing.getFollowupState()), locked);
        }
        if (locked) {
            String prevState = normalizeFollowupState(existing.getFollowupState());
            // 若原为人工已收尾，但检测到更新的 HR 新消息且未结束，则自动解锁并提醒「待我回复」
            if (FOLLOWUP_DONE.equals(prevState)
                    && hasNewHrMessage(item, existing)
                    && !COMM_REJECTED.equals(commStatus)) {
                return new FollowupResolution(FOLLOWUP_AWAITING_YOU, false);
            }
            return new FollowupResolution(prevState, true);
        }
        if (COMM_REJECTED.equals(commStatus)) {
            return new FollowupResolution(FOLLOWUP_DONE, false);
        }
        // 不依赖平台未读数：只要最近一条来自 HR 且未终态，即标记「待我回复」
        int sender = lastMessageSender(item);
        if (sender == MESSAGE_FROM_HR) {
            return new FollowupResolution(FOLLOWUP_AWAITING_YOU, false);
        }
        if (sender == MESSAGE_SENDER_UNKNOWN) {
            return new FollowupResolution(FOLLOWUP_NONE, false);
        }
        if (item.lastActivityAt() != null && !item.lastActivityAt().isAfter(refNow.minusDays(3))) {
            return new FollowupResolution(FOLLOWUP_FOLLOWUP_DUE, false);
        }
        return new FollowupResolution(FOLLOWUP_AWAITING_HR, false);
    }

    public static String normalizeCardType(String raw) {
        if (isBlank(raw)) return CARD_NONE;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case CARD_INTERVIEW_CARD -> CARD_INTERVIEW_CARD;
            case CARD_EXCHANGE_CONTACT -> CARD_EXCHANGE_CONTACT;
            case CARD_RESUME_REQUEST -> CARD_RESUME_REQUEST;
            default -> CARD_NONE;
        };
    }

    public static String cardTypeLabel(String cardType) {
        return switch (normalizeCardType(cardType)) {
            case CARD_INTERVIEW_CARD -> "面试邀请卡片";
            case CARD_EXCHANGE_CONTACT -> "请求换微信/电话";
            case CARD_RESUME_REQUEST -> "索要简历";
            default -> null;
        };
    }

    public static String pickHigherPriorityCardType(String a, String b) {
        String na = normalizeCardType(a);
        String nb = normalizeCardType(b);
        return cardTypeRank(nb) >= cardTypeRank(na) ? nb : na;
    }

    private static int cardTypeRank(String cardType) {
        return switch (normalizeCardType(cardType)) {
            case CARD_INTERVIEW_CARD -> 3;
            case CARD_EXCHANGE_CONTACT -> 2;
            case CARD_RESUME_REQUEST -> 1;
            default -> 0;
        };
    }

    public static String normalizeFollowupState(String raw) {
        if (isBlank(raw)) return FOLLOWUP_NONE;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case FOLLOWUP_AWAITING_YOU -> FOLLOWUP_AWAITING_YOU;
            case FOLLOWUP_AWAITING_HR -> FOLLOWUP_AWAITING_HR;
            case FOLLOWUP_FOLLOWUP_DUE -> FOLLOWUP_FOLLOWUP_DUE;
            case FOLLOWUP_NEEDS_HUMAN -> FOLLOWUP_NEEDS_HUMAN;
            case FOLLOWUP_DONE -> FOLLOWUP_DONE;
            default -> FOLLOWUP_NONE;
        };
    }

    public static String followupStateLabel(String state) {
        return switch (normalizeFollowupState(state)) {
            case FOLLOWUP_AWAITING_YOU -> "待我回复";
            case FOLLOWUP_AWAITING_HR -> "等待对方回复";
            case FOLLOWUP_FOLLOWUP_DUE -> "对方沉默待跟进";
            case FOLLOWUP_NEEDS_HUMAN -> "需本人处理";
            case FOLLOWUP_DONE -> "已收尾";
            default -> "";
        };
    }

    private record LocalJobVisualMeta(
            boolean hasJd,
            boolean objectiveClosed,
            boolean manualClosed,
            String jobUrl,
            boolean linkInvalid,
            String linkInvalidNote
    ) {}

    private Map<String, LocalJobVisualMeta> loadLocalJobVisualMeta(List<PlatformCommSnapshotEntity> rows) {
        if (rows == null || rows.isEmpty()) return Collections.emptyMap();
        Map<String, Set<Long>> rowIdsByPlatform = new HashMap<>();
        for (PlatformCommSnapshotEntity row : rows) {
            if (row == null || row.getMatchedSourceRowId() == null) continue;
            String p = ScoringModels.normalizePlatform(row.getPlatform());
            rowIdsByPlatform.computeIfAbsent(p, k -> new HashSet<>()).add(row.getMatchedSourceRowId());
        }
        if (rowIdsByPlatform.isEmpty()) return Collections.emptyMap();
        javax.sql.DataSource ds = resolveDataSource();
        Map<String, LocalJobVisualMeta> out = new HashMap<>();
        for (Map.Entry<String, Set<Long>> entry : rowIdsByPlatform.entrySet()) {
            String p = entry.getKey();
            Set<Long> wantedIds = entry.getValue();
            Map<Long, com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView> linkMap =
                    ds != null ? com.zeqi.application.scoring.platform.SqlPlatformTableHelper.loadJobLinkStatusMap(ds, p) : Map.of();
            List<BossJobDataEntity> platformJobs = loadPlatformJobs(p);
            for (BossJobDataEntity job : platformJobs) {
                if (job == null || job.getId() == null || !wantedIds.contains(job.getId())) continue;
                var linkView = linkMap.getOrDefault(job.getId(),
                        com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView.NONE);
                out.put(p + ":" + job.getId(), buildLocalJobVisualMeta(job, linkView));
            }
        }
        return out;
    }

    private static LocalJobVisualMeta buildLocalJobVisualMeta(
            BossJobDataEntity job,
            com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView linkView
    ) {
        if (job == null) return null;
        boolean hasJd = !isBlank(com.zeqi.application.util.JobTextSanitizer.cleanRichText(job.getJobDescription()));
        boolean objectiveClosed = BossService.isObjectivePlatformClosed(job);
        // 严格仅将 user_archived == 1 视作手动标停招，绝不把 user_archived == 2（近期未见暂收起）误判为停招
        boolean manualClosed = !objectiveClosed && Integer.valueOf(BossService.ARCHIVE_MANUAL_CLOSED).equals(job.getUserArchived());
        boolean linkInvalid = !objectiveClosed && linkView != null && linkView.linkInvalid();
        String linkNote = linkInvalid ? linkView.note() : null;
        return new LocalJobVisualMeta(hasJd, objectiveClosed, manualClosed, trimNullable(job.getJobUrl()), linkInvalid, linkNote);
    }

    private static LocalJobVisualMeta resolveLocalMetaForRow(
            PlatformCommSnapshotEntity row,
            Map<String, LocalJobVisualMeta> map
    ) {
        if (row == null || row.getMatchedSourceRowId() == null || map == null || map.isEmpty()) return null;
        return map.get(ScoringModels.normalizePlatform(row.getPlatform()) + ":" + row.getMatchedSourceRowId());
    }

    private PlatformCommSnapshotDto toDtoWithLocalMeta(PlatformCommSnapshotEntity e, BossJobDataEntity localJob) {
        com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView linkView =
                com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView.NONE;
        if (e != null && localJob != null && localJob.getId() != null) {
            linkView = com.zeqi.application.scoring.platform.SqlPlatformTableHelper.loadJobLinkStatusForJob(
                    resolveDataSource(), e.getPlatform(), localJob.getId());
        }
        return toDto(e, buildLocalJobVisualMeta(localJob, linkView));
    }

    private static PlatformCommSnapshotDto toDto(PlatformCommSnapshotEntity e) {
        return toDto(e, null);
    }

    public static String normalizeInterviewEvidence(String raw) {
        if (isBlank(raw)) return null;
        return switch (raw.trim().toUpperCase(Locale.ROOT)) {
            case EVIDENCE_STRUCTURED_CARD -> EVIDENCE_STRUCTURED_CARD;
            case EVIDENCE_OFFICIAL_LABEL -> EVIDENCE_OFFICIAL_LABEL;
            default -> null;
        };
    }

    public static String pickHigherInterviewEvidence(String a, String b) {
        String na = normalizeInterviewEvidence(a);
        String nb = normalizeInterviewEvidence(b);
        if (EVIDENCE_STRUCTURED_CARD.equals(na) || EVIDENCE_STRUCTURED_CARD.equals(nb)) {
            return EVIDENCE_STRUCTURED_CARD;
        }
        if (EVIDENCE_OFFICIAL_LABEL.equals(na) || EVIDENCE_OFFICIAL_LABEL.equals(nb)) {
            return EVIDENCE_OFFICIAL_LABEL;
        }
        return null;
    }

    public static String buildInterviewEventKey(String prefix, String... parts) {
        if (isBlank(prefix)) return null;
        StringBuilder sb = new StringBuilder(prefix.trim());
        boolean hasDetail = false;
        if (parts != null) {
            for (String part : parts) {
                String clean = clamp(part, 80);
                if (clean != null) {
                    sb.append('|').append(clean);
                    hasDetail = true;
                }
            }
        }
        return hasDetail ? clamp(sb.toString(), 200) : null;
    }

    public static boolean isDedicatedInterviewEventKey(String eventKey) {
        if (isBlank(eventKey)) return false;
        String s = eventKey.trim();
        return s.startsWith("zl-iv|") || s.startsWith("j51-iv|") || s.startsWith("wpin-iv|");
    }

    /**
     * 读取视图与回复参谋统一使用的有效卡片类型：
     * 过滤掉求职者本人发出的招呼语（或未知/被动来源）在历史库中残留的索要简历/换联系方式误标。
     */
    public static String effectiveCardType(PlatformCommSnapshotEntity e) {
        if (e == null) return CARD_NONE;
        boolean incomingHr = isConfirmedIncoming(e);
        boolean directionKnownNonHr = !incomingHr && (e.getLastMessageFromHr() != null || isPassiveWpinSource(e.getRawSource()));
        String cardType = normalizeCardType(e.getCardType());
        if (directionKnownNonHr && (CARD_RESUME_REQUEST.equals(cardType) || CARD_EXCHANGE_CONTACT.equals(cardType))) {
            cardType = CARD_NONE;
        }
        if (CARD_NONE.equals(cardType) && incomingHr) {
            cardType = PlaywrightPlatformCommFetcher.detectReadOnlyCardType(
                    e.getLastMessagePreview(), 0, false, true);
        }
        return cardType;
    }

    private static PlatformCommSnapshotDto toDto(PlatformCommSnapshotEntity e, LocalJobVisualMeta localMeta) {
        String cardType = effectiveCardType(e);
        boolean locked = Integer.valueOf(1).equals(e.getManualFollowupLocked());
        String followupState = normalizeFollowupState(e.getFollowupState());
        boolean passiveWpin = isPassiveWpinSource(e.getRawSource());
        if (!locked) {
            if (COMM_REJECTED.equals(e.getCommStatus())) {
                followupState = FOLLOWUP_DONE;
            } else if (passiveWpin) {
                followupState = FOLLOWUP_NONE;
            } else if (FOLLOWUP_NONE.equals(followupState)) {
                if (isConfirmedIncoming(e)) {
                    followupState = FOLLOWUP_AWAITING_YOU;
                } else if (isConfirmedOutgoing(e)) {
                    followupState = e.getLastActivityAt() != null && !e.getLastActivityAt().isAfter(LocalDateTime.now().minusDays(3))
                            ? FOLLOWUP_FOLLOWUP_DUE : FOLLOWUP_AWAITING_HR;
                }
            } else if ((FOLLOWUP_AWAITING_HR.equals(followupState) || FOLLOWUP_FOLLOWUP_DUE.equals(followupState))
                    && !isConfirmedOutgoing(e)) {
                followupState = FOLLOWUP_NONE;
            } else if (FOLLOWUP_AWAITING_HR.equals(followupState)
                    && e.getLastActivityAt() != null
                    && !e.getLastActivityAt().isAfter(LocalDateTime.now().minusDays(3))) {
                followupState = FOLLOWUP_FOLLOWUP_DUE;
            }
        }
        String normPlatform = ScoringModels.normalizePlatform(e.getPlatform());
        String storedAvail = normalizeAvailabilityStatus(e.getJobAvailabilityStatus());
        boolean localLinkInvalid = localMeta != null && localMeta.linkInvalid();
        String resolvedUrl = resolvePreferredExternalUrl(e);
        if (ScoringModels.PLATFORM_ZHILIAN.equals(normPlatform)
                && !AVAIL_LINK_INVALID.equals(storedAvail)
                && !localLinkInvalid
                && ZhilianJobKey.extractDetailNumberFromUrl(resolvedUrl) == null
                && localMeta != null && ZhilianJobKey.extractDetailNumberFromUrl(localMeta.jobUrl()) != null) {
            resolvedUrl = localMeta.jobUrl();
        }
        boolean hasDirectDetailUrl = isDirectDetailUrl(normPlatform, resolvedUrl);
        boolean hasLocalJd = localMeta != null && localMeta.hasJd();

        String availStatus;
        String availNote = trimNullable(e.getJobAvailabilityNote());
        if ((localMeta != null && localMeta.objectiveClosed()) || AVAIL_CLOSED_CONFIRMED.equals(storedAvail)) {
            availStatus = AVAIL_CLOSED_CONFIRMED;
            if (isBlank(availNote)) {
                availNote = "原平台已确认该岗位停招或下线";
            }
        } else if (localMeta != null && localMeta.manualClosed()) {
            availStatus = AVAIL_MANUAL_CLOSED;
            availNote = "您已手动将该岗位标记为停招（如需重投可在岗位列表恢复）";
        } else if (AVAIL_LINK_INVALID.equals(storedAvail)
                || localLinkInvalid
                || (ScoringModels.PLATFORM_ZHILIAN.equals(normPlatform) && !hasDirectDetailUrl && !hasLocalJd
                && (ZhilianJobKey.isNumericOnlyJobId(e.getExternalJobKey())
                || ZhilianJobKey.isBrokenDetailUrl(e.getExternalUrl())
                || (!isBlank(e.getExternalJobKey()) && !ZhilianJobKey.isValidDetailJobNumber(e.getExternalJobKey()))))) {
            availStatus = AVAIL_LINK_INVALID;
            if (isBlank(availNote) && localMeta != null && !isBlank(localMeta.linkInvalidNote())) {
                availNote = localMeta.linkInvalidNote();
            }
            if (isBlank(availNote)) {
                availNote = hasRealZhilianImChat(e)
                        ? "该智联原岗链接暂不可访问，已回退到智联聊天页核对（也可点「同步进展」尝试刷新）"
                        : "该智联记录缺少完整职位编号或原链接暂不可访问，已回退到智联求职进展核对";
            }
        } else if (hasLocalJd || AVAIL_ACTIVE.equals(storedAvail)) {
            availStatus = AVAIL_ACTIVE;
        } else {
            availStatus = AVAIL_UNKNOWN;
        }

        if (ScoringModels.PLATFORM_ZHILIAN.equals(normPlatform)
                && (AVAIL_LINK_INVALID.equals(storedAvail)
                || localLinkInvalid
                || AVAIL_LINK_INVALID.equals(availStatus)
                || AVAIL_CLOSED_CONFIRMED.equals(availStatus)
                || AVAIL_MANUAL_CLOSED.equals(availStatus))) {
            // 统一简报与沟通中心出口：智联链接已确认失效（如 404）、编号畸形或已停招/手标停招时，严禁继续输出失效 jobdetail 与 hasDirectDetailUrl=true
            resolvedUrl = resolveInvalidZhilianFallbackUrl(e);
            hasDirectDetailUrl = false;
        }

        return PlatformCommSnapshotDto.builder()
                .id(e.getId())
                .platform(e.getPlatform())
                .platformLabel(ScoringModels.platformLabel(e.getPlatform()))
                .externalThreadKey(e.getExternalThreadKey())
                .externalJobKey(e.getExternalJobKey())
                .matchedJobKey(e.getMatchedJobKey())
                .matchedSourceRowId(e.getMatchedSourceRowId())
                .matchedLocalJob(e.getMatchedSourceRowId() != null)
                .hasLocalJd(hasLocalJd)
                .jobAvailabilityStatus(availStatus)
                .jobAvailabilityLabel(availabilityLabel(availStatus))
                .jobAvailabilityNote(availNote)
                .hasDirectDetailUrl(hasDirectDetailUrl)
                .companyName(e.getCompanyName())
                .jobName(e.getJobName())
                .salaryText(e.getSalaryText())
                .hrName(e.getHrName())
                .hrTitle(e.getHrTitle())
                .commStatus(e.getCommStatus())
                .commStatusLabel(!isBlank(e.getCommStatusLabel()) ? e.getCommStatusLabel() : commStatusLabel(e.getCommStatus()))
                .unreadCount(!passiveWpin && e.getUnreadCount() != null ? e.getUnreadCount() : 0)
                .lastMessagePreview(decodeBasicHtmlEntities(e.getLastMessagePreview()))
                .lastMessageFromHr(isConfirmedIncoming(e))
                .lastActivityAt(e.getLastActivityAt() != null ? e.getLastActivityAt().format(TS_FMT) : null)
                .lastActivityLabel(!isBlank(e.getLastActivityLabel())
                        ? e.getLastActivityLabel()
                        : (e.getLastActivityAt() != null ? e.getLastActivityAt().format(TS_FMT) : null))
                .externalUrl(resolvedUrl)
                .chatUrl(resolveChatUrl(e))
                .claimStatus(e.getClaimStatus())
                .rawSource(e.getRawSource())
                .cardType(cardType)
                .cardTypeLabel(cardTypeLabel(cardType))
                .followupState(followupState)
                .followupStateLabel(followupStateLabel(followupState))
                .manualFollowupLocked(locked)
                .lastSyncedAt(e.getLastSyncedAt() != null ? e.getLastSyncedAt().format(TS_FMT) : null)
                .build();
    }

    private static boolean isDirectDetailUrl(String normPlatform, String url) {
        if (isBlank(url)) return false;
        String u = url.trim();
        return switch (normPlatform) {
            case ScoringModels.PLATFORM_ZHILIAN -> ZhilianJobKey.extractDetailNumberFromUrl(u) != null;
            case ScoringModels.PLATFORM_BOSS -> u.contains("/job_detail/");
            case ScoringModels.PLATFORM_LIEPIN -> u.contains("/job/");
            case ScoringModels.PLATFORM_JOB51 -> u.contains("jobs.51job.com/") || u.contains("/pc/jobdetail");
            case ScoringModels.PLATFORM_WPIN -> u.contains("/jobs/jobs-show-");
            case ScoringModels.PLATFORM_GXRC -> GxrcJobKey.extractGuidFromDetailUrl(u) != null;
            default -> false;
        };
    }

    private static String buildPlatformSuccessMessage(IngestStats stats) {
        if (stats.fetchedCount() == 0) {
            return "暂无沟通或投递记录";
        }
        List<String> parts = new ArrayList<>();
        parts.add("读取 " + stats.fetchedCount() + " 条");
        if (stats.autoAdvancedCount() > 0) parts.add("自动推进 " + stats.autoAdvancedCount() + " 岗");
        if (stats.newPendingCount() > 0) parts.add("新增待认领 " + stats.newPendingCount() + " 条");
        if (stats.unreadTotal() > 0) parts.add("未读 " + stats.unreadTotal());
        return String.join("，", parts);
    }

    private static String buildOverallSummary(
            int syncedPlatforms,
            int totalFetched,
            int totalAutoAdvanced,
            int totalNewPending,
            List<String> notes
    ) {
        if (syncedPlatforms == 0) {
            return notes.isEmpty()
                    ? "暂无已登录的可同步平台，请先登录至少一个招聘平台后再试"
                    : "本轮未执行新拉取：" + String.join("；", notes);
        }
        StringBuilder sb = new StringBuilder();
        sb.append("已同步 ").append(syncedPlatforms).append(" 个平台（共读取 ").append(totalFetched).append(" 条");
        if (totalAutoAdvanced > 0) sb.append("，自动推进 ").append(totalAutoAdvanced).append(" 个跟进岗");
        if (totalNewPending > 0) sb.append("，发现 ").append(totalNewPending).append(" 条待认领动态");
        sb.append("）");
        return sb.toString();
    }

    private static String companyTitleKey(String company, String title) {
        if (isBlank(company) || isBlank(title)) return null;
        return company.trim().toLowerCase(Locale.ROOT) + "|" + title.trim().toLowerCase(Locale.ROOT);
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (!isBlank(v)) return v.trim();
        }
        return null;
    }

    private static String trimNullable(String s) {
        return isBlank(s) ? null : s.trim();
    }

    private static String clampPreview(String s, int maxLen) {
        return clamp(decodeBasicHtmlEntities(s), maxLen);
    }

    /** 单遍解码平台接口偶发返回的常见 HTML 实体（如 &quot; / &#39; / &amp;），不做二次解码。 */
    public static String decodeBasicHtmlEntities(String s) {
        if (s == null || s.indexOf('&') < 0) return s;
        Matcher m = BASIC_HTML_ENTITY.matcher(s);
        if (!m.find()) return s;
        StringBuilder sb = new StringBuilder(s.length());
        do {
            String key = m.group(1).toLowerCase(Locale.ROOT);
            String replacement = switch (key) {
                case "quot" -> "\"";
                case "apos", "#39", "#x27" -> "'";
                case "lt" -> "<";
                case "gt" -> ">";
                case "nbsp" -> " ";
                case "amp" -> "&";
                default -> m.group(0);
            };
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        } while (m.find());
        m.appendTail(sb);
        return sb.toString();
    }

    private static String clamp(String s, int maxLen) {
        if (isBlank(s)) return null;
        String clean = s.trim().replaceAll("\\s+", " ");
        return clean.length() <= maxLen ? clean : clean.substring(0, maxLen - 1) + "…";
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }
}
