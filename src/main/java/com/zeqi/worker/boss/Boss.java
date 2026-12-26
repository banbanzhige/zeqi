package com.zeqi.worker.boss;

import com.zeqi.worker.service.DeliveryAttempt;
import com.zeqi.application.entity.AiEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.manager.ReadOnlyBrowserSteps;
import com.zeqi.worker.utils.Bot;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.Job;
import com.zeqi.worker.utils.JobUtils;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.Frame;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.WebSocket;
import com.microsoft.playwright.WebSocketFrame;
import com.microsoft.playwright.options.FilePayload;
import com.microsoft.playwright.options.WaitForSelectorState;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.SneakyThrows;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONObject;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Pattern;

import static com.zeqi.worker.boss.Locators.*;


/**
 * Boss直聘自动投递与采集执行器。
 * 2026-12-21 只读适配：手动及定时关键词纯采集共用分步派发，官网结构沿用下述实测基线。
 * <p>
 * 现网 DOM 实测基线：2026-12-15（登录前/登录后 4 卡 + 期望 Tab + 2 独立详情页交叉核验：
 * https://www.zhipin.com/web/geek/jobs 与 https://www.zhipin.com/job_detail/*.html；
 * 主采集走 joblist.json / job/detail.json 不受列表 DOM 薪资 PUA 自定义字体影响，
 * 独立详情页薪资为纯 ASCII、a.btn.btn-startchat 与 div.job-sec-text 均正常）。
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Boss {

    public enum ImageResumeOutcome {
        NOT_REQUESTED,
        SENT,
        UNCONFIRMED,
        FAILED,
        NO_IMAGE_CONFIGURED
    }

    public record SingleDeliverResult(
            boolean success,
            boolean unconfirmed,
            DeliveryBlock block,
            String message,
            boolean skipped,
            boolean jobClosed,
            ImageResumeOutcome imageResumeOutcome
    ) {
        public SingleDeliverResult(boolean success, boolean unconfirmed, DeliveryBlock block, String message) {
            this(success, unconfirmed, block, message, false, false, ImageResumeOutcome.NOT_REQUESTED);
        }
    }

    private static final SingleDeliverResult NOT_SENT = new SingleDeliverResult(false, false, DeliveryBlock.NONE, null);
    private static final Pattern SEND_LIMIT_NOTICE = Pattern.compile(
            "(?:沟通|打招呼|发送消息|发消息)[^\\n]{0,20}(?:上限|次数已用完|次数已用尽|过于频繁|太频繁)"
                    + "|(?:今日|今天)[^\\n]{0,16}(?:已达上限|达到上限|次数用完)");
    private static final Pattern CLOSED_JOB_NOTICE = Pattern.compile(
            "停止招聘|已停止招聘|已暂停招聘|暂停招聘|职位已关闭|岗位已关闭|该职位已下线|该岗位已下线|职位已下线|岗位已下线|职位不存在|岗位不存在|您访问的页面不存在|页面不存在|职位已失效|岗位已失效|招聘已结束|已关闭");

    @Setter
    private Page page;

    @org.springframework.beans.factory.annotation.Autowired
    private com.zeqi.worker.manager.PlaywrightManager workPageManager;

    private Page openWorkPage() {
        // 独立构造的离线页面未装配容器。实际运行只允许创建后台页。
        if (workPageManager == null) return page.context().newPage();
        var tab = workPageManager.openBackgroundReadOnlySubTab("boss", "岗位核对工作页");
        if (tab == null) throw new IllegalStateException("暂时无法打开后台工作页");
        return tab;
    }
    private ReadOnlyBrowserSteps readSteps;
    @Setter
    private BossConfig config;
    private final BossService bossService;
    private final AiService aiService;
    private final BossResumeImageService bossResumeImageService;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @Setter
    private ResumeResolutionService resumeResolutionService;
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    @Setter
    private com.zeqi.application.diagnostics.BrowserDiagnosticsService diagnosticsService;
    private BossService.BlacklistSnapshot blacklistSnapshot = BossService.BlacklistSnapshot.EMPTY;
    private long loadedBlacklistVersion = -1L;
    private boolean blacklistUnavailable = false;
    private boolean blacklistDegradeNotified = false;
    @Setter
    private com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto activeTrackProfile;
    // 记录 encryptId -> encryptUserId 的映射，用于后续更新投递状态
    private final ConcurrentMap<String, String> encryptIdToUserId = new ConcurrentHashMap<>();
    @Setter
    private ProgressCallback progressCallback;
    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private final List<Job> resultList = new ArrayList<>();

    public enum ExecutionMode {
        /** 手动全量遍历模式 */
        FULL_DELIVERY,
        /** 定时/手动增量监控模式（只抓靠前岗位、跳过库中已有岗位、按开关决定是否打招呼） */
        MONITOR_SCAN
    }

    public record NewJobDigest(
            String encryptId,
            String companyName,
            String jobName,
            String salary,
            String location,
            String companyScale,
            String financingStage,
            String hrName,
            String hrActiveStatus,
            String jobUrl,
            boolean autoGreeted,
            String note
    ) {}

    public enum DetailBudgetCap {
        NONE, RUN, DAILY;

        public DetailBudgetCap merge(DetailBudgetCap other) {
            return this == NONE || other == DAILY ? other : this;
        }

        static DetailBudgetCap forDeferredAttempt(int clicksNeeded, int todayUsed, int dailyLimit) {
            return todayUsed + clicksNeeded > dailyLimit ? DAILY : RUN;
        }

        public String label() {
            return this == DAILY ? "今日详情保护上限" : "本轮详情保护上限";
        }

        public String resumeHint(ExecutionMode mode) {
            String action = mode == ExecutionMode.MONITOR_SCAN ? "用「增量快扫」续采" : "按原深度采集方式续采";
            return (this == DAILY ? "明日可" : "可再次") + action;
        }
    }

    public record RunSummary(
            ExecutionMode mode,
            int scannedCount,
            int newJobCount,
            int qualifiedNewJobCount,
            int deliveredCount,
            boolean hitSecurityVerify,
            boolean hitDailyLimit,
            List<NewJobDigest> qualifiedNewJobs,
            int listRefreshedCount,
            int detailClickedCount,
            int changeDetectedCount,
            List<Long> newJobIds,
            Map<Long, List<Long>> newJobIdsByTrack,
            boolean stoppedByUser,
            DetailBudgetCap detailBudgetCap,
            boolean hitLoginExpired,
            java.time.Instant riskPauseUntil,
            String riskPauseReason
    ) {
        public RunSummary(
                ExecutionMode mode,
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                List<NewJobDigest> qualifiedNewJobs,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                List<Long> newJobIds,
                Map<Long, List<Long>> newJobIdsByTrack,
                boolean stoppedByUser,
                DetailBudgetCap detailBudgetCap,
                boolean hitLoginExpired
        ) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, hitSecurityVerify,
                    hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount, changeDetectedCount,
                    newJobIds, newJobIdsByTrack, stoppedByUser, detailBudgetCap, hitLoginExpired, null, null);
        }

        public RunSummary(
                ExecutionMode mode,
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                List<NewJobDigest> qualifiedNewJobs,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                List<Long> newJobIds,
                Map<Long, List<Long>> newJobIdsByTrack,
                boolean stoppedByUser,
                DetailBudgetCap detailBudgetCap
        ) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, hitSecurityVerify,
                    hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount, changeDetectedCount,
                    newJobIds, newJobIdsByTrack, stoppedByUser, detailBudgetCap, false, null, null);
        }

        public RunSummary(ExecutionMode mode, int scannedCount, int newJobCount, int qualifiedNewJobCount,
                          int deliveredCount, boolean hitSecurityVerify, boolean hitDailyLimit,
                          List<NewJobDigest> qualifiedNewJobs, int listRefreshedCount, int detailClickedCount,
                          int changeDetectedCount, List<Long> newJobIds, Map<Long, List<Long>> newJobIdsByTrack,
                          boolean stoppedByUser) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, hitSecurityVerify,
                    hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount, changeDetectedCount,
                    newJobIds, newJobIdsByTrack, stoppedByUser, DetailBudgetCap.NONE, false, null, null);
        }

        public RunSummary(ExecutionMode mode, int scannedCount, int newJobCount, int qualifiedNewJobCount,
                          int deliveredCount, boolean hitSecurityVerify, boolean hitDailyLimit,
                          List<NewJobDigest> qualifiedNewJobs, int listRefreshedCount, int detailClickedCount,
                          int changeDetectedCount, List<Long> newJobIds, Map<Long, List<Long>> newJobIdsByTrack) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, hitSecurityVerify,
                    hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount, changeDetectedCount,
                    newJobIds, newJobIdsByTrack, false, DetailBudgetCap.NONE, false, null, null);
        }

        public RunSummary asStoppedByUser() {
            return new RunSummary(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount,
                    changeDetectedCount, newJobIds, newJobIdsByTrack, true, detailBudgetCap, hitLoginExpired,
                    riskPauseUntil, riskPauseReason);
        }

        public RunSummary withDetailBudgetCap(DetailBudgetCap cap) {
            return new RunSummary(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount,
                    changeDetectedCount, newJobIds, newJobIdsByTrack, stoppedByUser, cap, hitLoginExpired,
                    riskPauseUntil, riskPauseReason);
        }

        public RunSummary withLoginExpired(boolean loginExpired) {
            return new RunSummary(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount,
                    changeDetectedCount, newJobIds, newJobIdsByTrack, stoppedByUser, detailBudgetCap, loginExpired,
                    riskPauseUntil, riskPauseReason);
        }

        public RunSummary withRiskPauseDetails(java.time.Instant pauseUntil, String pauseReason) {
            return new RunSummary(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount,
                    changeDetectedCount, newJobIds, newJobIdsByTrack, stoppedByUser, detailBudgetCap, hitLoginExpired,
                    pauseUntil, pauseReason);
        }

        public RunSummary(
                ExecutionMode mode,
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                List<NewJobDigest> qualifiedNewJobs,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                List<Long> newJobIds
        ) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, listRefreshedCount, detailClickedCount, changeDetectedCount, newJobIds, Map.of());
        }

        public RunSummary(
                ExecutionMode mode,
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                List<NewJobDigest> qualifiedNewJobs
        ) {
            this(mode, scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    hitSecurityVerify, hitDailyLimit, qualifiedNewJobs, 0, scannedCount, 0, List.of());
        }
    }

    /** 列表层被动抓包快照（零点击即可观测在招状态、标签与薪资/经验/学历变化） */
    public record ListCardSnapshot(
            String encryptId,
            String encryptUserId,
            String jobName,
            String salaryDesc,
            String experienceName,
            String degreeName,
            String businessDistrict,
            Double longitude,
            Double latitude,
            String jobLabelsJson
    ) {
        public ListCardSnapshot(
                String encryptId,
                String encryptUserId,
                String jobName,
                String salaryDesc,
                String experienceName,
                String degreeName,
                String businessDistrict,
                Double longitude,
                Double latitude
        ) {
            this(encryptId, encryptUserId, jobName, salaryDesc, experienceName, degreeName, businessDistrict, longitude, latitude, null);
        }
    }

    public enum CardScanAction {
        /** 列表层 0 点击刷新在招时间与坐标，跳过点击详情页 */
        LIST_ONLY_REFRESH,
        DEFER_DETAIL,
        /** 纯新岗位，点击拉取完整详情 */
        FETCH_DETAIL_NEW,
        /** 列表层检测到薪资/经验/学历变动，点击核对完整详情并记变更日志 */
        FETCH_DETAIL_CHANGED,
        /** 已确认停招岗位再次出现在搜索列表中，点击核实是否重启招聘 */
        FETCH_DETAIL_REOPENED,
        /** 未投递的 S/A 高优老岗已过 24h 详情冷却期，在预算内抽检 JD 与精确 HR 活跃度 */
        FETCH_DETAIL_COOLDOWN_EXPIRED,
        /** 无法在列表层识别唯一 ID 时的兼容回退点击 */
        FETCH_DETAIL_FALLBACK
    }

    public static final int DEFAULT_MONITOR_MAX_DETAIL_CLICKS = BossConfig.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT;
    public static final int DEFAULT_DAILY_DETAIL_LIMIT = BossConfig.DEFAULT_MONITOR_DAILY_DETAIL_LIMIT;
    public static final int DEFAULT_DETAIL_COOLDOWN_HOURS = BossConfig.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;

    private static class SecurityVerifyPausedException extends RuntimeException {
        SecurityVerifyPausedException(String message) {
            super(message);
        }
    }

    /** 继承自 SecurityVerifyPausedException 以保证全部内层 try/catch 原样穿透，外层 executeWithSummary 优先单独捕获为登录失效 */
    private static class LoginExpiredException extends SecurityVerifyPausedException {
        LoginExpiredException(String message) {
            super(message);
        }
    }

    private record ParsedJobDetail(
            BossJobDataEntity entity,
            boolean isNewRecord,
            boolean preFiltered,
            int changesRecorded
    ) {}

    @Setter
    private ExecutionMode executionMode = ExecutionMode.FULL_DELIVERY;
    @Setter
    private int initialTodayDeliveredCount = 0;
    @Setter
    private int perRunDetailClickLimit = DEFAULT_MONITOR_MAX_DETAIL_CLICKS;
    @Setter
    private int dailyDetailClickLimit = DEFAULT_DAILY_DETAIL_LIMIT;
    @Setter
    private int detailCooldownHours = DEFAULT_DETAIL_COOLDOWN_HOURS;
    @Setter
    private Set<String> highGradeJobKeys = Collections.emptySet();
    @Setter
    private com.zeqi.application.scoring.service.JobChangeLogService jobChangeLogService;
    @Setter
    private Long activeTrackId;
    @Setter
    private String activeTrackName;
    @Setter
    private List<com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity> activeExpectations = Collections.emptyList();

    private int scannedCount = 0;
    private int newJobCount = 0;
    private int listRefreshedCount = 0;
    private int detailClickedCount = 0;
    private int changeDetectedCount = 0;
    private AtomicInteger securityVerifyHitsInRun = new AtomicInteger();
    private final Map<Long, ImageResumeOutcome> deliveredImageOutcomes = new ConcurrentHashMap<>();
    private String activeCursorScope = null;

    public Map<Long, ImageResumeOutcome> getDeliveredImageOutcomes() {
        return Collections.unmodifiableMap(deliveredImageOutcomes);
    }
    private int activeCardCursorIndex = 0;
    private boolean hitSecurityVerify = false;
    private volatile boolean hitLoginExpired = false;
    private java.time.Instant riskPauseUntil = null;
    private String riskPauseReason = null;
    private boolean hitDailyLimit = false;
    private DetailBudgetCap detailBudgetCap = DetailBudgetCap.NONE;
    private final List<NewJobDigest> qualifiedNewJobs = new ArrayList<>();
    private final Set<Long> newJobIds = new LinkedHashSet<>();

    /** Boss 首页，UI 搜索的入口 */
    private static final String BOSS_HOME_URL = "https://www.zhipin.com";
    /**
     * true=先回首页、在搜索框里做一次真实 UI 搜索再进列表页；false=直接拼 URL 跳转。
     * <p>
     * 默认关掉。实测 Boss 首页在受控标签页里会一直转圈加载不完，navigate 要 60 秒才返回，
     * 期间 evaluate / locator 全部无限期阻塞（这两个 API 没有默认超时）—— 启动慢、投递卡死、
     * 管理页面按钮没反应都出在这。而岗位列表页在同一个浏览器里是秒开的。
     * 想重新试 UI 搜索路径时再打开。
     */
    private static final boolean USE_UI_SEARCH = false;
    /** 等待页面加载状态的超时（毫秒），绝不能不设 —— 见 waitForPageSettled 的说明 */
    private static final double LOAD_STATE_TIMEOUT = 10_000;
    /** 图片选择完成后，等待聊天区出现本人图片消息的最长时间 */
    private static final int IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS = 45;
    /** 确认图片发送完成前，同一新气泡需连续稳定通过的轮询次数与最小真实持续时长（覆盖 2~3 秒内延迟失败） */
    private static final int IMAGE_STABLE_REQUIRED_POLLS = 4;
    private static final long IMAGE_STABLE_MIN_ELAPSED_NANOS = 3_000_000_000L;

    /**
     * 进度回调接口
     */
    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    // 通过 Lombok @RequiredArgsConstructor 使用构造器注入 bossService 与 aiService

    public void prepare() {
        deliveredImageOutcomes.clear();
        this.blacklistSnapshot = BossService.BlacklistSnapshot.EMPTY;
        this.loadedBlacklistVersion = -1L;
        this.blacklistUnavailable = false;
        this.blacklistDegradeNotified = false;
        // 调整 boss_data 表结构：将 encrypt_id、encrypt_user_id 前置
        try { bossService.ensureBossDataColumnOrder(); } catch (Throwable ignore) {}
        // 从数据库加载黑名单（任意一类读取失败时降级为纯采集，暂停自动打招呼，绝不放行）
        BossService.BlacklistSnapshot loaded = refreshBlacklistOrDegrade();
        if (loaded != null) {
            log.info("黑名单加载完成: 公司({}) 招聘者({}) 职位标题({}) 岗位正文({})",
                    loaded.companies().size(),
                    loaded.recruiters().size(),
                    loaded.jobs().size(),
                    loaded.jobContents().size());
        }
        // 不在页面初始化阶段入库，仅用于后续点击卡片时按需入库
    }

    private BossService.BlacklistSnapshot refreshBlacklistOrDegrade() {
        if (blacklistUnavailable) {
            return null;
        }
        if (bossService == null) {
            blacklistSnapshot = BossService.BlacklistSnapshot.EMPTY;
            return blacklistSnapshot;
        }
        try {
            BossService.BlacklistSnapshot latest = BossService.fetchLiveBlacklistSnapshot(bossService);
            long prevVersion = loadedBlacklistVersion;
            blacklistSnapshot = latest != null ? latest : BossService.BlacklistSnapshot.EMPTY;
            loadedBlacklistVersion = blacklistSnapshot.version();
            if (prevVersion > 0L && loadedBlacklistVersion > 0L && prevVersion != loadedBlacklistVersion) {
                log.info("检测到全局黑名单已更新（版本 v{} -> v{}）：公司({}) 招聘者({}) 职位标题({}) 岗位正文({})",
                        prevVersion, loadedBlacklistVersion,
                        blacklistSnapshot.companies().size(),
                        blacklistSnapshot.recruiters().size(),
                        blacklistSnapshot.jobs().size(),
                        blacklistSnapshot.jobContents().size());
            }
            return blacklistSnapshot;
        } catch (Exception e) {
            blacklistUnavailable = true;
            log.warn("读取全局黑名单失败，为防止误投已屏蔽对象，本轮已自动降级为纯采集模式（暂停自动打招呼）: {}", e.getMessage());
            if (!blacklistDegradeNotified) {
                blacklistDegradeNotified = true;
                if (progressCallback != null) {
                    progressCallback.accept("读取全局黑名单失败，已自动降级为纯采集模式并暂停自动打招呼", 0, 0);
                }
            }
            return null;
        }
    }

    boolean isBlacklistUnavailable() {
        return blacklistUnavailable;
    }

    List<String> evaluateBossBlacklistHits(com.zeqi.application.entity.BossJobDataEntity entity) {
        if (entity == null) return List.of();
        BossService.BlacklistSnapshot live = refreshBlacklistOrDegrade();
        if (live == null) {
            return List.of();
        }
        return com.zeqi.application.scoring.service.BossRecommendationService.liveBlacklistHits(entity, live);
    }

    List<String> evaluateBossAutoGreetBlockReasons(com.zeqi.application.entity.BossJobDataEntity entity) {
        if (entity == null) return List.of();
        BossService.BlacklistSnapshot live = refreshBlacklistOrDegrade();
        if (blacklistUnavailable || live == null) {
            return List.of("全局黑名单读取失败，已降级为纯采集并暂停自动打招呼");
        }
        return com.zeqi.application.scoring.service.PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                entity, activeTrackProfile, live);
    }

    private BossService.BlacklistSnapshot refreshBlacklistSnapshotIfChanged() {
        if (blacklistUnavailable) {
            return null;
        }
        if (bossService == null) {
            return blacklistSnapshot != null ? blacklistSnapshot : BossService.BlacklistSnapshot.EMPTY;
        }
        try {
            long liveVer = bossService.getBlacklistVersion();
            if (liveVer > 0L && loadedBlacklistVersion == liveVer && blacklistSnapshot != null) {
                return blacklistSnapshot;
            }
        } catch (Exception e) {
            return refreshBlacklistOrDegrade();
        }
        return refreshBlacklistOrDegrade();
    }

    List<String> recheckAutoGreetBlocksBeforeClick(com.zeqi.application.entity.BossJobDataEntity entity) {
        if (entity == null) return List.of();
        BossService.BlacklistSnapshot live = refreshBlacklistSnapshotIfChanged();
        if (blacklistUnavailable || live == null) {
            return List.of("全局黑名单读取失败，已降级为纯采集并暂停自动打招呼");
        }
        return com.zeqi.application.scoring.service.PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                entity, activeTrackProfile, live);
    }

    private SingleDeliverResult checkBatchGlobalBlacklistBeforeDeliver(com.zeqi.application.entity.BossJobDataEntity candidate) {
        if (candidate == null) return null;
        BossService.BlacklistSnapshot live = refreshBlacklistOrDegrade();
        if (blacklistUnavailable || live == null) {
            return new SingleDeliverResult(false, false, DeliveryBlock.NONE,
                    "读取全局黑名单失败，已跳过本次批量打招呼（防止误投已屏蔽对象）", true, false,
                    ImageResumeOutcome.NOT_REQUESTED);
        }
        List<String> hits = com.zeqi.application.scoring.service.BossRecommendationService.liveBlacklistHits(candidate, live);
        if (!hits.isEmpty()) {
            return new SingleDeliverResult(false, false, DeliveryBlock.NONE,
                    "补抓岗位详情后命中全局黑名单（" + String.join("；", hits) + "），已自动跳过打招呼", true, false,
                    ImageResumeOutcome.NOT_REQUESTED);
        }
        if (live.hasJobContentRules()
                && (candidate.getJobDescription() == null || candidate.getJobDescription().isBlank())) {
            return new SingleDeliverResult(false, false, DeliveryBlock.NONE,
                    "未获取到完整岗位正文，因已配置正文严查黑名单已自动跳过（请点开岗位单岗核对）", true, false,
                    ImageResumeOutcome.NOT_REQUESTED);
        }
        return null;
    }

    private static com.zeqi.application.entity.BossJobDataEntity copyBossEntityForDetailCheck(
            com.zeqi.application.entity.BossJobDataEntity src, Job job
    ) {
        com.zeqi.application.entity.BossJobDataEntity copy = new com.zeqi.application.entity.BossJobDataEntity();
        if (src != null) {
            copy.setId(src.getId());
            copy.setEncryptId(src.getEncryptId());
            copy.setEncryptUserId(src.getEncryptUserId());
            copy.setCompanyName(src.getCompanyName());
            copy.setJobName(src.getJobName());
            copy.setSalary(src.getSalary());
            copy.setLocation(src.getLocation());
            copy.setHrName(src.getHrName());
            copy.setHrPosition(src.getHrPosition());
            copy.setJobDescription(src.getJobDescription());
            copy.setJobLabels(src.getJobLabels());
        } else if (job != null) {
            copy.setCompanyName(job.getCompanyName());
            copy.setJobName(job.getJobName());
            copy.setSalary(job.getSalary());
            copy.setHrName(job.getRecruiter());
            copy.setJobDescription(job.getJobInfo());
        }
        return copy;
    }

    static boolean mergeBossDetailJsonIntoEntity(
            String body,
            com.zeqi.application.entity.BossJobDataEntity target,
            String expectedEncryptId
    ) {
        if (body == null || body.isBlank() || target == null) return false;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return false;
            JSONObject jobInfo = zpData.optJSONObject("jobInfo");
            String expected = (expectedEncryptId != null && !expectedEncryptId.isBlank())
                    ? expectedEncryptId.trim()
                    : (target.getEncryptId() != null ? target.getEncryptId().trim() : "");
            if (!expected.isBlank()) {
                String respEncryptId = jobInfo != null ? jobInfo.optString("encryptId", "").trim() : "";
                if (respEncryptId.isBlank() || !expected.equals(respEncryptId)) {
                    return false;
                }
            }
            if (jobInfo != null) {
                String desc = jobInfo.optString("postDescription", "");
                if (!desc.isBlank()) target.setJobDescription(desc.trim());
                String title = jobInfo.optString("jobName", "");
                if (!title.isBlank() && (target.getJobName() == null || target.getJobName().isBlank())) {
                    target.setJobName(title.trim());
                }
            }
            JSONObject brandInfo = zpData.optJSONObject("brandComInfo");
            if (brandInfo != null) {
                String comp = brandInfo.optString("brandName", "");
                if (!comp.isBlank() && (target.getCompanyName() == null || target.getCompanyName().isBlank())) {
                    target.setCompanyName(comp.trim());
                }
            }
            JSONObject bossInfo = zpData.optJSONObject("bossInfo");
            if (bossInfo != null) {
                String hrName = bossInfo.optString("name", "");
                if (!hrName.isBlank()) target.setHrName(hrName.trim());
                String hrTitle = bossInfo.optString("title", "");
                if (!hrTitle.isBlank()) target.setHrPosition(hrTitle.trim());
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean matchesBossDetailJsonExpectedEncryptId(String body, String expectedEncryptId) {
        if (expectedEncryptId == null || expectedEncryptId.isBlank()) return true;
        if (body == null || body.isBlank()) return false;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject zpData = root.optJSONObject("zpData");
            JSONObject jobInfo = zpData != null ? zpData.optJSONObject("jobInfo") : null;
            String respEncryptId = jobInfo != null ? jobInfo.optString("encryptId", "").trim() : "";
            return respEncryptId.isBlank() || expectedEncryptId.trim().equals(respEncryptId);
        } catch (Throwable ignored) {
            return true;
        }
    }

    private static com.zeqi.application.entity.BossJobDataEntity buildTempBossFilterEntity(
            String companyName, String jobName, String hrName, String hrPosition, String jobDesc, String salary
    ) {
        com.zeqi.application.entity.BossJobDataEntity temp = new com.zeqi.application.entity.BossJobDataEntity();
        temp.setCompanyName(companyName);
        temp.setJobName(jobName);
        temp.setHrName(hrName);
        temp.setHrPosition(hrPosition);
        temp.setJobDescription(jobDesc);
        temp.setSalary(salary);
        return temp;
    }

    /**
     * 执行投递 / 监控扫描
     */
    public int execute() {
        return executeWithSummary().deliveredCount();
    }

    /**
     * 执行一轮扫描（按 executionMode 与 autoGreet 开关决定是否自动打招呼），返回结构化汇总。
     */
    public RunSummary executeWithSummary() {
        return executeWithSummary(new AtomicInteger());
    }

    /**
     * 所有只读采集通道（关键词搜索、平台求职期望推荐、增量优先最新排序）均已接入独立后台标签页分步交错执行；
     * 仅开启自动打招呼（外发写操作）时保留独占，防止与投递/页面状态产生竞争。
     */
    public static boolean supportsReadOnlyKeywords(BossConfig settings, ExecutionMode mode, boolean forcePureCollect) {
        return settings != null && mode != null
                && (forcePureCollect || !Boolean.TRUE.equals(settings.getAutoGreet()));
    }

    /** 当 Boss 本轮不能走共享只读采集时，返回面向普通用户的中文原因；可并行时返回 null。 */
    public static String describeExclusiveReadReason(BossConfig settings, ExecutionMode mode, boolean forcePureCollect) {
        if (supportsReadOnlyKeywords(settings, mode, forcePureCollect)) return null;
        if (settings == null || mode == null) return "当前采集模式需要独占浏览器";
        if (!forcePureCollect && Boolean.TRUE.equals(settings.getAutoGreet())) {
            return "开启了自动打招呼";
        }
        return "当前采集模式需要独占浏览器";
    }

    /** 仅供独立后台页的关键词纯采集使用。 */
    public RunSummary executeReadOnlyMonitor(AtomicInteger verifyHits, ReadOnlyBrowserSteps steps) {
        if (!supportsReadOnlyKeywords(config, executionMode, false)) {
            throw new IllegalStateException("当前任务不能使用只读采集路径");
        }
        readSteps = Objects.requireNonNull(steps);
        try {
            return executeWithSummary(verifyHits);
        } finally {
            readSteps = null;
        }
    }

    private <T> T browserRead(Supplier<T> action) {
        return readSteps == null ? action.get() : readSteps.call(action);
    }

    private void browserAction(Runnable action) {
        browserRead(() -> {
            action.run();
            return null;
        });
    }

    public RunSummary executeWithSummary(AtomicInteger securityVerifyHitsInRun) {
        scannedCount = 0;
        newJobCount = 0;
        listRefreshedCount = 0;
        detailClickedCount = 0;
        changeDetectedCount = 0;
        this.securityVerifyHitsInRun = securityVerifyHitsInRun;
        activeCursorScope = null;
        activeCardCursorIndex = 0;
        hitSecurityVerify = false;
        hitLoginExpired = false;
        riskPauseUntil = null;
        riskPauseReason = null;
        hitDailyLimit = false;
        detailBudgetCap = DetailBudgetCap.NONE;
        qualifiedNewJobs.clear();
        newJobIds.clear();
        resultList.clear();

        if (!isAutoGreetEnabled()) {
            log.info("自动打招呼开关已关闭，本轮将以【只监控入库】模式运行（不会主动发消息）");
            if (progressCallback != null) {
                progressCallback.accept("自动打招呼已关闭：本次仅扫描新岗位并推送提醒", 0, 0);
            }
        }

        boolean runExpectFeed = Boolean.TRUE.equals(config.getEnableExpectFeed())
                && activeExpectations != null && !activeExpectations.isEmpty();
        boolean runKeywordSearch = !Boolean.FALSE.equals(config.getEnableKeywordSearch());
        List<String> validKeywords = config.getKeywords() != null
                ? config.getKeywords().stream().filter(k -> k != null && !k.isBlank()).toList()
                : Collections.emptyList();
        boolean hasKeywordWork = runKeywordSearch && !validKeywords.isEmpty();

        if (!runExpectFeed && !hasKeywordWork) {
            String warnMsg = Boolean.TRUE.equals(config.getEnableExpectFeed()) && (activeExpectations == null || activeExpectations.isEmpty())
                    ? "当前未绑定已启用的 Boss 自选期望，且未启用关键词搜索；请在平台配置中同步/绑定自选期望或开启关键词搜索"
                    : "当前未开启采集通道或搜索关键词为空，已跳过本轮扫描";
            log.warn(warnMsg);
            if (progressCallback != null) progressCallback.accept(warnMsg, 0, 0);
        }

        try {
            // 优先通道 1：平台自选求职期望推荐流（与关键词通道共享本轮与当日详情预算，自然先到先得）
            if (runExpectFeed) {
                for (com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity expect : activeExpectations) {
                    if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                        if (progressCallback != null) progressCallback.accept("用户取消任务", 0, 0);
                        break;
                    }
                    scanExpectationFeed(expect);
                    if (hitSecurityVerify || hitLoginExpired || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                        break;
                    }
                }
            }

            // 辅助通道 2：关键词精准搜索（沿用本轮剩余详情预算，补足平台推荐盲区）
            if (hasKeywordWork && !hitSecurityVerify && !hitLoginExpired
                    && !(shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                List<String> cities = (config.getCityCode() != null && !config.getCityCode().isEmpty())
                        ? config.getCityCode()
                        : List.of(BossService.NATIONWIDE_CITY_CODE);
                for (String cityCode : cities) {
                    if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                        if (progressCallback != null) progressCallback.accept("用户取消任务", 0, 0);
                        break;
                    }
                    postJobByCity(cityCode);
                    if (hitSecurityVerify || hitLoginExpired || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                        break;
                    }
                }
            }
        } catch (CancellationException e) {
            if (readSteps == null || shouldStopCallback == null || !Boolean.TRUE.equals(shouldStopCallback.get())) throw e;
        } catch (LoginExpiredException e) {
            hitLoginExpired = true;
            log.warn("检测到 Boss 登录态失效，提前结束本轮扫描: {}", e.getMessage());
            if (progressCallback != null) {
                progressCallback.accept("Boss 直聘登录态已失效，本轮已暂停，请重新扫码登录", 0, 0);
            }
        } catch (SecurityVerifyPausedException e) {
            hitSecurityVerify = true;
            log.warn("触发安全验证或风控限制，提前结束本轮扫描: {}", e.getMessage());
            if (progressCallback != null) {
                progressCallback.accept(
                        riskPauseReason != null && !riskPauseReason.isBlank()
                                ? riskPauseReason
                                : "触发Boss安全验证，本轮已暂停，请在浏览器完成验证",
                        0, 0);
            }
        }

        return new RunSummary(
                executionMode,
                scannedCount,
                newJobCount,
                qualifiedNewJobs.size(),
                resultList.size(),
                hitSecurityVerify,
                hitDailyLimit,
                new ArrayList<>(qualifiedNewJobs),
                listRefreshedCount,
                detailClickedCount,
                changeDetectedCount,
                List.copyOf(newJobIds)
        ).withDetailBudgetCap(detailBudgetCap).withLoginExpired(hitLoginExpired)
                .withRiskPauseDetails(riskPauseUntil, riskPauseReason);
    }

    /**
     * 对已入库的单条岗位执行一键打招呼（由用户在管理后台手动点“打招呼”触发，不受 autoGreet 自动开关限制）
     */
    public boolean deliverSingleJob(BossJobDataEntity entity) {
        return deliverSingleJob(entity, null);
    }

    /**
     * 对已入库的单条岗位执行一键打招呼，传入非空 customGreeting 时直接发送用户审阅后的定制开场白（跳过运行时二次 AI 生成）。
     */
    public boolean deliverSingleJob(BossJobDataEntity entity, String customGreeting) {
        return deliverSingleJob(entity, customGreeting, null, null);
    }

    /**
     * 对已入库的单条岗位执行一键打招呼，支持单次覆盖「附带图片简历」「遇继续沟通仍发送」与「指定简历版本」。
     */
    public boolean deliverSingleJob(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride
    ) {
        return deliverSingleJob(entity, customGreeting, sendImgResumeOverride, allowRepeatChatOverride, null);
    }

    public boolean deliverSingleJob(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride
    ) {
        return deliverSingleJob(entity, customGreeting, sendImgResumeOverride, allowRepeatChatOverride, resumeIdOverride, null);
    }

    public boolean deliverSingleJob(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride,
            Long trackIdOverride
    ) {
        return deliverSingleJob(entity, customGreeting, sendImgResumeOverride, allowRepeatChatOverride,
                resumeIdOverride, trackIdOverride, null);
    }

    public boolean deliverSingleJob(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride,
            Long trackIdOverride,
            PreviewSelection expectedResume
    ) {
        return deliverSingleJobWithResult(entity, customGreeting, sendImgResumeOverride, allowRepeatChatOverride,
                resumeIdOverride, trackIdOverride, expectedResume).success();
    }

    public SingleDeliverResult deliverSingleJobWithResult(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride,
            Long trackIdOverride,
            PreviewSelection expectedResume
    ) {
        return deliverSingleJobWithResult(entity, customGreeting, sendImgResumeOverride, allowRepeatChatOverride,
                resumeIdOverride, trackIdOverride, expectedResume, false);
    }

    public SingleDeliverResult deliverSingleJobWithResult(
            BossJobDataEntity entity,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride,
            Long trackIdOverride,
            PreviewSelection expectedResume,
            boolean enforceGlobalBlacklistGuard
    ) {
        if (entity == null) {
            return NOT_SENT;
        }
        String detailUrl = entity.getJobUrl();
        if ((detailUrl == null || detailUrl.isBlank()) && entity.getEncryptId() != null && !entity.getEncryptId().isBlank()) {
            detailUrl = "https://www.zhipin.com/job_detail/" + entity.getEncryptId() + ".html";
        }
        if (detailUrl == null || detailUrl.isBlank()) {
            log.warn("单条投递失败：岗位缺少详情链接，id={}", entity.getId());
            return NOT_SENT;
        }
        if (entity.getEncryptId() != null && entity.getEncryptUserId() != null) {
            encryptIdToUserId.put(entity.getEncryptId(), entity.getEncryptUserId());
        }
        Job job = new Job();
        job.setJobName(entity.getJobName() != null ? entity.getJobName() : "");
        job.setSalary(entity.getSalary() != null ? entity.getSalary() : "");
        job.setJobArea(entity.getLocation() != null ? entity.getLocation() : "");
        job.setCompanyName(entity.getCompanyName() != null ? entity.getCompanyName() : "");
        job.setRecruiter(entity.getHrName() != null ? entity.getHrName() : "");
        job.setJobInfo(entity.getJobDescription() != null ? entity.getJobDescription() : "");

        String keyword = (config != null && config.getKeywords() != null && !config.getKeywords().isEmpty())
                ? config.getKeywords().get(0)
                : job.getJobName();
        return submitByDetailUrl(
                detailUrl,
                keyword,
                job,
                entity.getEncryptId(),
                entity.getEncryptUserId(),
                customGreeting,
                sendImgResumeOverride,
                allowRepeatChatOverride,
                resumeIdOverride,
                entity.getId(),
                trackIdOverride,
                expectedResume,
                entity,
                false,
                enforceGlobalBlacklistGuard
        );
    }

    public static boolean resolveEffectiveFlag(Boolean overrideValue, Boolean configDefault) {
        if (overrideValue != null) {
            return Boolean.TRUE.equals(overrideValue);
        }
        return Boolean.TRUE.equals(configDefault);
    }

    private boolean isAutoGreetEnabled() {
        return config != null
                && Boolean.TRUE.equals(config.getAutoGreet())
                && !Boolean.TRUE.equals(config.getDebugger());
    }

    private int resolveMonitorMaxScan() {
        if (config != null && config.getMonitorMaxScan() != null) {
            return Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorScan(), config.getMonitorMaxScan()));
        }
        return BossConfig.DEFAULT_MONITOR_MAX_SCAN;
    }

    private int resolveFullMaxScan() {
        if (config != null && config.getFullMaxScan() != null) {
            return Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullScan(), config.getFullMaxScan()));
        }
        return BossConfig.DEFAULT_FULL_MAX_SCAN;
    }

    private boolean isFullRefreshExistingEnabled() {
        return config != null && Boolean.TRUE.equals(config.getFullRefreshExisting());
    }

    private int resolveDailyGreetLimit() {
        if (config != null && config.getDailyGreetLimit() != null && config.getDailyGreetLimit() > 0) {
            return config.getDailyGreetLimit();
        }
        return BossConfig.DEFAULT_DAILY_GREET_LIMIT;
    }

    /**
     * 获取结果列表
     */
    public List<Job> getResultList() {
        return new ArrayList<>(resultList);
    }

    /**
     * 更新黑名单（从聊天记录中）
     */
    public Map<String, Set<String>> updateBlacklistFromChats() {
        BossService.BlacklistSnapshot current = refreshBlacklistOrDegrade();
        Set<String> mutableBlackCompanies = new HashSet<>(current != null ? current.companies() : Collections.emptySet());
        Set<String> currentRecruiters = new HashSet<>(current != null ? current.recruiters() : Collections.emptySet());
        Set<String> currentJobs = new HashSet<>(current != null ? current.jobs() : Collections.emptySet());

        page.navigate("https://www.zhipin.com/web/geek/chat");
        PlaywrightUtil.sleep(3);

        int newBlacklistCount = 0;
        boolean shouldBreak = false;
        while (!shouldBreak) {
            try {
                Locator bottomLocator = page.locator(FINISHED_TEXT);
                if (bottomLocator.count() > 0 && "没有更多了".equals(bottomLocator.textContent())) {
                    shouldBreak = true;
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception ignore) {
            }

            Locator items = page.locator(CHAT_LIST_ITEM);
            int itemCount = items.count();

            for (int i = 0; i < itemCount; i++) {
                try {
                    Locator companyElements = page.locator(COMPANY_NAME_IN_CHAT);
                    Locator messageElements = page.locator(LAST_MESSAGE);

                    if (i >= companyElements.count() || i >= messageElements.count()) {
                        break;
                    }

                    String companyName = null;
                    String message = null;
                    int retryCount = 0;

                    while (true) {
                        try {
                            companyName = companyElements.nth(i).textContent();
                            message = messageElements.nth(i).textContent();
                            break;
                        } catch (SecurityVerifyPausedException e) {
                            throw e;
                        } catch (Exception e) {
                            retryCount++;
                            if (retryCount >= 2) {
                                log.info("尝试获取元素文本2次失败，放弃本次获取");
                                break;
                            }
                            log.info("页面元素已变更，正在重试第{}次获取元素文本...", retryCount);
                            PlaywrightUtil.sleep(1);
                        }
                    }

                    if (companyName != null && message != null) {
                        boolean match = message.contains("不") || message.contains("感谢") || message.contains("但")
                                || message.contains("遗憾") || message.contains("需要本") || message.contains("对不");
                        boolean nomatch = message.contains("不是") || message.contains("不生");
                        if (match && !nomatch) {
                            if (mutableBlackCompanies.stream().anyMatch(companyName::contains)) {
                                continue;
                            }
                            companyName = companyName.replaceAll("\\.{3}", "");
                            if (companyName.matches(".*(\\p{IsHan}{2,}|[a-zA-Z]{4,}).*")) {
                                mutableBlackCompanies.add(companyName);
                                // 保存到数据库
                                bossService.addBlacklist("company", companyName);
                                newBlacklistCount++;
                                log.info("黑名单公司：【{}】，信息：【{}】", companyName, message);
                            }
                        }
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Exception e) {
                    log.error("寻找黑名单公司异常...", e);
                }
            }

            try {
                Locator scrollElement = page.locator(SCROLL_LOAD_MORE);
                if (scrollElement.count() > 0) {
                    scrollElement.scrollIntoViewIfNeeded();
                } else {
                    page.evaluate("window.scrollTo(0, document.body.scrollHeight);");
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception e) {
                log.error("滚动元素出错", e);
                break;
            }
        }
        if (newBlacklistCount > 0) {
            refreshBlacklistOrDegrade();
        }
        log.info("黑名单公司数量：{}，本次新增：{}", mutableBlackCompanies.size(), newBlacklistCount);

        Map<String, Set<String>> result = new HashMap<>();
        result.put("blackCompanies", new HashSet<>(mutableBlackCompanies));
        result.put("blackRecruiters", new HashSet<>(currentRecruiters));
        result.put("blackJobs", new HashSet<>(currentJobs));
        return result;
    }

    private static boolean isBossJobListApiUrl(String url) {
        if (url == null) return false;
        return url.contains("/wapi/zpgeek/search/joblist.json")
                || url.contains("/wapi/zpgeek/pc/recommend/job/list");
    }

    /**
     * T-18（P2-A）：按平台自选求职期望采集 Boss 推荐职位流，复用列表抓包、零点击老岗刷新、P1 预算上限与熔断保护。
     */
    private void scanExpectationFeed(com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity expect) {
        if (expect == null || expect.getExpectId() == null || expect.getExpectId().isBlank()) return;
        String expectId = expect.getExpectId().trim();
        String expectLabel = (expect.getExpectLabel() != null && !expect.getExpectLabel().isBlank())
                ? expect.getExpectLabel().trim()
                : (expect.getPositionName() != null ? expect.getPositionName().trim() : expectId);
        String sessionLabel = "自选期望·" + expectLabel;
        // 实机校准：Boss PC 端 /web/geek/job-recommend 会 302 跳转至 /web/geek/jobs 且忽略 ?expectId 参数，
        // 需直达 /web/geek/jobs 后在顶部 .expect-list a.expect-item 切换具体自选期望标签
        String targetUrl = BossPlatformFeedProvider.BOSS_JOBS_URL;
        String cityCode = (expect.getCityCode() != null && !expect.getCityCode().isBlank())
                ? expect.getCityCode().trim() : BossService.NATIONWIDE_CITY_CODE;
        scanJobListSession(
                sessionLabel,
                targetUrl,
                cityCode,
                "expect:" + expectId,
                com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED,
                null,
                expectId,
                expectLabel,
                expect
        );
    }

    private void postJobByCity(String cityCode) {
        String searchUrl = getSearchUrl(cityCode);
        if (config.getKeywords() == null) return;
        for (String keyword : config.getKeywords()) {
            if (keyword == null || keyword.isBlank()) continue;
            // 检查是否需要停止
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                if (progressCallback != null) progressCallback.accept("用户取消投递", 0, 0);
                return;
            }
            // 使用 URLEncoder 对关键词进行编码
            String encodedKeyword = URLEncoder.encode(keyword, StandardCharsets.UTF_8);
            String url = searchUrl + (searchUrl.contains("?") ? "&" : "?") + "query=" + encodedKeyword;
            scanJobListSession(
                    keyword,
                    url,
                    cityCode,
                    cityCode + "|" + keyword,
                    com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH,
                    keyword,
                    null,
                    null,
                    null
            );
            if (hitSecurityVerify || hitLoginExpired || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                return;
            }
        }
    }

    /**
     * 在 Boss /web/geek/jobs 顶部切换至对应自选求职期望标签（实机校准 DOM：.expect-list a.expect-item）。
     *
     * @return 是否成功定位并激活目标期望标签（未找到时返回 false，避免将默认混合推荐流错标为该期望）
     */
    private static final String EXPECTATION_TAB_PROBE_SCRIPT = """
            ([targetId, targetName, targetCity]) => {
              for (const old of document.querySelectorAll('[data-zeqi-expect-target]')) {
                old.removeAttribute('data-zeqi-expect-target');
              }
              const selectors = '.expect-list a.expect-item, .expect-list a, .expect-list li, .expect-item, .recommend-expect-list a, .recommend-expect-list li, [data-expect-id]';
              const items = Array.from(document.querySelectorAll(selectors));
              const ACTIVE_RE = /(^|[\\s_-])(active|selected|current|cur|on)($|[\\s_-])/i;
              let matchedById = null;
              let matchedPosAndCity = null;
              let matchedPosOnly = null;
              for (const el of items) {
                const dataId = (el.getAttribute('data-expect-id') || el.getAttribute('data-id') || '').trim();
                const href = el.getAttribute('href');
                const hrefId = href ? new URL(href, location.href).searchParams.get('expectId') : null;
                const text = (el.innerText || el.textContent || '').replace(/\\s+/g, ' ').trim();
                if (el.getClientRects().length === 0 || !text || text === '推荐') continue;
                if (targetId && !targetId.startsWith('dom:') && !targetId.startsWith('pos:')
                    && (dataId === targetId || hrefId === targetId)) {
                  matchedById = el;
                  break;
                }
                const hasRealTargetId = targetId && !targetId.startsWith('dom:') && !targetId.startsWith('pos:');
                if (hasRealTargetId && (dataId || hrefId)) continue;
                if (targetName && text.includes(targetName)) {
                  if (targetCity && text.includes(targetCity)) {
                    matchedPosAndCity ??= el;
                  } else if (!targetCity) {
                    matchedPosOnly ??= el;
                  }
                }
              }
              const matched = matchedById || matchedPosAndCity || matchedPosOnly;
              if (!matched) return 'NOT_FOUND';
              const active = el => el && (ACTIVE_RE.test(el.className || '')
                  || el.getAttribute('aria-selected') === 'true' || el.getAttribute('aria-current') === 'true');
              if (active(matched) || active(matched.closest('li,[role=tab]'))) {
                return 'ALREADY_ACTIVE';
              }
              matched.setAttribute('data-zeqi-expect-target', '1');
              return 'CLICK';
            }
            """;

    private static final String EXPECTATION_TAB_SELECTORS =
            ".expect-list a, .expect-list li, .expect-item, .recommend-expect-list a, "
                    + ".recommend-expect-list li, [data-expect-id]";

    private boolean pageNeedsAttentionOnPlaywright() {
        return hitLoginExpired || isBossLoginRedirectUrl(page.url()) || isSecurityVerifyUrl(page.url());
    }

    private boolean waitForExpectationTabReady(String label) {
        if (readSteps == null) {
            page.waitForSelector(EXPECTATION_TAB_SELECTORS, new Page.WaitForSelectorOptions().setTimeout(4_000));
            return true;
        }
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(4);
        while (System.nanoTime() < deadline) {
            warnIfSecurityCheck(label);
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                throw new CancellationException("用户取消任务");
            }
            if (browserRead(() -> page.locator(EXPECTATION_TAB_SELECTORS).count() > 0)) {
                return true;
            }
            PlaywrightUtil.sleepMs(100);
        }
        return browserRead(() -> page.locator(EXPECTATION_TAB_SELECTORS).count() > 0);
    }

    private boolean waitForExpectationTabActive(List<String> target, String label) {
        if (readSteps == null) {
            page.waitForCondition(() -> "ALREADY_ACTIVE".equals(page.evaluate(EXPECTATION_TAB_PROBE_SCRIPT, target)),
                    new Page.WaitForConditionOptions().setTimeout(2_000));
            return "ALREADY_ACTIVE".equals(page.evaluate(EXPECTATION_TAB_PROBE_SCRIPT, target));
        }
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(2);
        while (System.nanoTime() < deadline) {
            warnIfSecurityCheck(label);
            if ("ALREADY_ACTIVE".equals(browserRead(() -> page.evaluate(EXPECTATION_TAB_PROBE_SCRIPT, target)))) {
                return true;
            }
            PlaywrightUtil.sleepMs(100);
        }
        return "ALREADY_ACTIVE".equals(browserRead(() -> page.evaluate(EXPECTATION_TAB_PROBE_SCRIPT, target)));
    }

    private boolean trySelectExpectationTab(
            com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity expect,
            Map<String, Map<String, ListCardSnapshot>> listSnapshotsByEncryptId,
            Map<String, String> entryDetails
    ) {
        return trySelectExpectationTab(expect, listSnapshotsByEncryptId, entryDetails, null);
    }

    private boolean trySelectExpectationTab(
            com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity expect,
            Map<String, Map<String, ListCardSnapshot>> listSnapshotsByEncryptId,
            Map<String, String> entryDetails,
            ListEvents events
    ) {
        if (page == null || expect == null) return false;
        String posName = expect.getPositionName() != null ? expect.getPositionName().trim() : "";
        String cityName = expect.getCityName() != null ? expect.getCityName().trim() : "";
        String expectId = expect.getExpectId() != null ? expect.getExpectId().trim() : "";
        String label = expect.getExpectLabel() != null && !expect.getExpectLabel().isBlank()
                ? expect.getExpectLabel().trim() : posName;
        if (posName.isEmpty() && expectId.isEmpty()) return false;

        List<String> target = List.of(expectId, posName, cityName);
        Set<Request> refreshRequests = Collections.newSetFromMap(new IdentityHashMap<>());
        AtomicBoolean clickStarted = new AtomicBoolean();
        Consumer<Request> refreshListener = request -> {
            if (clickStarted.get() && isBossJobListApiUrl(request.url())) refreshRequests.add(request);
        };
        boolean refreshListenerAttached = false;
        try {
            if (!waitForExpectationTabReady(label)) return false;
            Object status = browserRead(() -> page.evaluate(EXPECTATION_TAB_PROBE_SCRIPT, target));
            if ("ALREADY_ACTIVE".equals(status)) return true;
            if (!"CLICK".equals(status)) return false;

            listSnapshotsByEncryptId.clear();
            entryDetails.clear();
            Map<String, Map<String, ListCardSnapshot>> refreshed = new HashMap<>();
            if (readSteps != null) {
                warnIfSecurityCheck(label);
                String body = readSteps.readAfterAction(
                        page,
                        Boss::isBossJobListApiUrl,
                        () -> {
                            if (events != null) events.resetBuffers();
                            page.locator("[data-zeqi-expect-target='1']").first()
                                    .click(new Locator.ClickOptions().setTimeout(4_000));
                        },
                        Duration.ofSeconds(8),
                        this::pageNeedsAttentionOnPlaywright
                );
                warnIfSecurityCheck(label);
                if (body == null) return false;
                inspectBossApiResponseAuthStatus(body, "expect-tab");
                warnIfSecurityCheck(label);
                if (!collectListCardSnapshots(body, refreshed)) return false;
            } else {
                Locator tab = page.locator("[data-zeqi-expect-target='1']").first();
                page.onRequest(refreshListener);
                refreshListenerAttached = true;
                Response response = page.waitForResponse(
                        r -> isBossJobListApiUrl(r.url()) && refreshRequests.contains(r.request())
                                && isSuccessfulHttpResponse(r) && collectListCardSnapshots(r.text(), refreshed),
                        new Page.WaitForResponseOptions().setTimeout(8_000),
                        () -> {
                            warnIfSecurityCheck(label);
                            clickStarted.set(true);
                            tab.click(new Locator.ClickOptions().setTimeout(4_000));
                        }
                );
                warnIfSecurityCheck(label);
                if (response == null) return false;
            }

            if (!waitForExpectationTabActive(target, label)) return false;
            listSnapshotsByEncryptId.clear();
            listSnapshotsByEncryptId.putAll(refreshed);
            return true;
        } catch (CancellationException | SecurityVerifyPausedException e) {
            throw e;
        } catch (TimeoutException e) {
            warnIfSecurityCheck(label);
            log.warn("【自选期望·{}】等待 Boss 期望列表刷新超时，本轮跳过：{}", label, e.getMessage());
            return false;
        } catch (RuntimeException e) {
            if (browserRead(() -> page.isClosed())) return false;
            warnIfSecurityCheck(label);
            log.warn("【自选期望·{}】未确认 Boss 期望标签已激活并刷新列表，本轮跳过：{}", label, e.getMessage());
            return false;
        } finally {
            try {
                if (readSteps != null) {
                    readSteps.cleanup(() -> {
                        if (!page.isClosed()) {
                            page.evaluate("() => document.querySelectorAll('[data-zeqi-expect-target]').forEach(el => el.removeAttribute('data-zeqi-expect-target'))");
                        }
                    });
                } else {
                    if (refreshListenerAttached) page.offRequest(refreshListener);
                    page.evaluate("() => document.querySelectorAll('[data-zeqi-expect-target]').forEach(el => el.removeAttribute('data-zeqi-expect-target'))");
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (RuntimeException e) {
                log.debug("清理期望标签标记失败：{}", e.getMessage());
            }
        }
    }

    private static final String SCAN_CARDS = "//ul[contains(@class, 'rec-job-list')]//li[contains(@class, 'job-card-box')]";
    private record ListBodies(List<String> lists, List<String> details) {}

    /** 每个关键词只接收本次监听期间发起的请求。切换关键词时旧监听和请求集合一同失效。 */
    private final class ListEvents {
        private final Set<Request> requests = Collections.newSetFromMap(new IdentityHashMap<>());
        private final List<String> lists = new ArrayList<>();
        private final List<String> details = new ArrayList<>();
        private boolean active;
        private boolean captureDetails = true;
        private final Consumer<Request> started = request -> {
            if (!active) return;
            try {
                String url = request.url();
                if (isBossJobListApiUrl(url) || (captureDetails && url != null && url.contains("/wapi/zpgeek/job/detail.json"))) {
                    requests.add(request);
                }
            } catch (RuntimeException e) {
                log.debug("已跳过失效的列表请求");
            }
        };
        private final Consumer<Response> received = response -> {
            try {
                if (!active || !requests.remove(response.request()) || !isSuccessfulHttpResponse(response)) return;
                if (isBossJobListApiUrl(response.url())) {
                    String body = response.text();
                    if (!active) return;
                    inspectBossApiResponseAuthStatus(body, response.url());
                    lists.add(body);
                } else if (captureDetails && isJobDetailResponse(response)) {
                    String body = response.text();
                    if (active && captureDetails) details.add(body);
                }
            } catch (RuntimeException e) {
                log.debug("列表响应已失效，保留当前已读取的岗位");
            }
        };

        void attach() {
            active = true;
            page.onRequest(started);
            page.onResponse(received);
        }

        void detach() {
            active = false;
            requests.clear();
            try {
                page.offRequest(started);
            } finally {
                page.offResponse(received);
            }
        }

        void resetBuffers() {
            requests.clear();
            lists.clear();
            details.clear();
        }

        ListBodies swapBuffers(ListBodies replacement) {
            var previous = new ListBodies(List.copyOf(lists), List.copyOf(details));
            requests.clear();
            lists.clear();
            details.clear();
            if (replacement != null) {
                lists.addAll(replacement.lists());
                details.addAll(replacement.details());
            }
            return previous;
        }

        void drain(Map<String, Map<String, ListCardSnapshot>> snapshots, Map<String, String> entryDetails) {
            // 控制线程交出副本后再解析，避免在其他页面的事件栈上做批量处理。
            var bodies = browserRead(() -> {
                captureDetails = false;
                var result = new ListBodies(List.copyOf(lists), List.copyOf(details));
                lists.clear();
                details.clear();
                return result;
            });
            for (var body : bodies.lists()) collectListCardSnapshots(body, snapshots);
            for (var body : bodies.details()) cacheEntryDetailBody(body, entryDetails);
        }
    }

    private void scanJobListSession(
            String keyword,
            String url,
            String cityCode,
            String cursorPrefix,
            String sourceType,
            String sourceKeyword,
            String sourceExpectId,
            String sourceExpectLabel,
            com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity expectToActivate
    ) {
            int postCount = 0;
            // 单个关键词/期望失败不该让整个投递任务中止，下面整段都包在 try 里
            Map<String, Map<String, ListCardSnapshot>> listSnapshotsByEncryptId = new ConcurrentHashMap<>();
            Map<String, String> entryDetails = new HashMap<>();
            Consumer<Response> entryDetailListener = response -> cacheEntryDetail(response, entryDetails);
            Consumer<Response> jobListListener = resp -> {
                try {
                    String rUrl = resp.url();
                    if (isBossJobListApiUrl(rUrl)
                            && isSuccessfulHttpResponse(resp)) {
                        String body = resp.text();
                        inspectBossApiResponseAuthStatus(body, rUrl);
                        collectListCardSnapshots(body, listSnapshotsByEncryptId);
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Throwable ignore) {}
            };
            ListEvents events = readSteps == null ? null : new ListEvents();
            try {
            if (events != null) {
                browserAction(events::attach);
            } else {
                page.onResponse(jobListListener);
                page.onResponse(entryDetailListener);
            }
            // 预加载库内已有岗位映射，支持列表层零点击识别与 Diff
            Map<String, Map<String, BossJobDataEntity>> existingByEncryptId = new HashMap<>();
            try {
                for (BossJobDataEntity existingJob : bossService.listAllBossJobs()) {
                    if (existingJob != null && existingJob.getEncryptId() != null && !existingJob.getEncryptId().isBlank()) {
                        existingByEncryptId.computeIfAbsent(existingJob.getEncryptId().trim(), key -> new HashMap<>())
                                .putIfAbsent(BossService.buildBossJobKey(existingJob), existingJob);
                    }
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception ignore) {}

            // 进列表页 + 等列表渲染，整段带重试
            openJobListWithRetry(keyword, url, cityCode);
            warnIfSecurityCheck(keyword);
            if (expectToActivate != null) {
                if (!trySelectExpectationTab(expectToActivate, listSnapshotsByEncryptId, entryDetails, events)) {
                    return;
                }
            }

            // 监控/增量快扫可选：优先尝试切换网页「最新」排序，无入口时平滑回退默认推荐序
            boolean usingLatestSort = false;
            if (executionMode == ExecutionMode.MONITOR_SCAN
                    && config != null
                    && Boolean.TRUE.equals(config.getMonitorPreferLatestSort())) {
                usingLatestSort = trySwitchToLatestSort(keyword, listSnapshotsByEncryptId, entryDetails::clear, events);
            }

            // 1. 基于 footer 出现滚动到底，确保加载全部岗位
            int lastCount = -1;
            int stableTries = 0;
            int staleHits = 0;
            // 上限 300 轮：原来写的是 5000，而且 stableTries 只触发强制触底、从不退出循环，
            // 一旦 footer 选择器匹配不到就会空转几千轮，每轮一次 evaluate + count，
            // 能把 playwright 线程占死几十分钟 —— 整个应用跟着卡住、投递任务也永远结束不了。
            boolean loadedAll = false;
            for (int i = 0; i < 300; i++) {
                warnIfSecurityCheck(keyword);
                // 停止检查：滚动加载过程中也要及时响应
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    progressCallback.accept("用户取消投递", 0, 0);
                    return;
                }
                // 滚动加载期间 Boss 会频繁增删 frame，Playwright 派发这些事件时可能
                // 引用到已销毁的 frame（Object doesn't exist: frame@...），异常会顺着
                // 当时在飞的那个调用抛出来。这类异常和调用本身无关，跳过这一轮继续滚就行。
                try {
                    // footer 可见不能立刻就当作"加载完了"：窗口最大化时首屏很短，
                    // 第一轮 footer 就是可见的，会导致只拿到首屏 15 个岗位就退出
                    // （实测同样的搜索条件，正常滚完是 300 个）。
                    // 必须先滚一段、并且连着几轮没有新增岗位，footer 才算数。
                    boolean footerVisible = browserRead(() -> {
                        Locator footer = page.locator("div#footer, #footer");
                        return footer.count() > 0 && footer.first().isVisible();
                    });
                    if (footerVisible && stableTries >= 2) {
                        log.info("【{}】已滚动到底部且连续 {} 轮无新增，判定加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                    // 按视口高度渐进滚动，触发懒加载
                    warnIfSecurityCheck(keyword);
                    int currentCount = browserRead(() -> {
                        page.evaluate("() => window.scrollBy(0, Math.floor(window.innerHeight * 1.5))");
                        return page.locator(SCAN_CARDS).count();
                    });
                    int targetMaxScan = executionMode == ExecutionMode.MONITOR_SCAN
                            ? resolveMonitorMaxScan() : resolveFullMaxScan();
                    if (currentCount >= targetMaxScan) {
                        log.info("【{}】{}已加载 {} 个岗位（达到单轮每词上限 {}），停止继续滚动",
                                keyword, executionMode == ExecutionMode.MONITOR_SCAN ? "监控模式" : "深度建库模式",
                                currentCount, targetMaxScan);
                        loadedAll = true;
                        break;
                    }
                    if (currentCount == lastCount) {
                        stableTries++;
                    } else {
                        stableTries = 0;
                    }
                    lastCount = currentCount;

                    if (stableTries >= 3) { // 连续多次无新增，则强制触底一次
                        warnIfSecurityCheck(keyword);
                        browserAction(() -> page.evaluate("() => window.scrollTo(0, document.body.scrollHeight)"));
                        // 触底不再等待，继续检测 footer 出现
                    }
                    // 强制触底之后仍然连着好几轮没有新岗位，就认定加载完了。
                    // 不能只靠 footer —— Boss 有些版式根本没有 #footer，只等它就是死循环。
                    if (stableTries >= 8) {
                        log.info("【{}】连续 {} 轮没有新增岗位，判定已加载完毕", keyword, stableTries);
                        loadedAll = true;
                        break;
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Exception e) {
                    if (!isStaleObjectError(e)) {
                        throw e;
                    }
                    staleHits++;
                    if (staleHits > 20) {
                        log.warn("【{}】滚动期间反复出现失效对象异常({}次)，停止继续加载", keyword, staleHits);
                        break;
                    }
                    PlaywrightUtil.sleep(1);
                }
            }
            if (!loadedAll) {
                log.warn("【{}】滚动到达 300 轮上限仍未确认加载完毕，按当前已加载的岗位继续", keyword);
            }
            // 统计最终岗位数量
            int loadedCount = countJobCards();
            log.info("【{}】岗位已全部加载，总数:{}", keyword, loadedCount);
            progressCallback.accept("岗位加载完成：" + keyword, 0, loadedCount);

            // 2. 回到页面顶部
            warnIfSecurityCheck(keyword);
            browserAction(() -> page.evaluate("window.scrollTo(0, 0);"));
            PlaywrightUtil.sleep(1);

            // 3. 逐个遍历岗位（快扫与深度建库模式均受对应每词上限保护）
            int count = browserRead(() -> page.locator(SCAN_CARDS).count());
            int targetMaxScan = executionMode == ExecutionMode.MONITOR_SCAN
                    ? resolveMonitorMaxScan() : resolveFullMaxScan();
            int scanLimit = Math.min(count, targetMaxScan);

            // 冷启动基线识别：通过抽样当前列表卡片与已有库内记录的重合率，区分“首次建库/新关键词基线” vs “增量复扫新冒出的岗位”
            int probedCards = 0;
            int matchedExisting = 0;
            if (!existingByEncryptId.isEmpty() && scanLimit > 0) {
                int probeLimit = Math.min(scanLimit, 30);
                for (int p = 0; p < probeLimit; p++) {
                    warnIfSecurityCheck(keyword);
                    int probeIndex = p;
                    String pid = browserRead(() -> extractCardEncryptId(page.locator(SCAN_CARDS).nth(probeIndex)));
                    if (pid != null && !pid.isBlank()) {
                        probedCards++;
                        if (existingByEncryptId.containsKey(pid)) {
                            matchedExisting++;
                        }
                    }
                }
            }
            boolean baselineScanForKeyword = isBaselineKeywordScan(existingByEncryptId.size(), probedCards, matchedExisting);
            log.info("【{}】扫描性质判定：{}（库内已有={}，抽样卡片={}，重合={}）",
                    keyword, baselineScanForKeyword ? "首次建库/新词基线" : "增量复扫",
                    existingByEncryptId.size(), probedCards, matchedExisting);

            boolean monitor = executionMode == ExecutionMode.MONITOR_SCAN;
            String modeScopeSuffix = monitor
                    ? (usingLatestSort ? "|latest" : "")
                    : "|full";
            if (events == null) page.offResponse(entryDetailListener);
            else events.drain(listSnapshotsByEncryptId, entryDetails);
            String cursorScope = cursorPrefix + modeScopeSuffix
                    + (activeTrackId == null ? "" : "|track=" + activeTrackId);
            int savedCursor = scanLimit > 0 ? bossService.getDetailCursor(cursorScope) : 0;
            int startIndex = scanLimit > 0 ? Math.floorMod(savedCursor, scanLimit) : 0;
            boolean deferred = false;
            for (int step = 0; step < scanLimit; step++) {
                int i = (startIndex + step) % scanLimit;
                activeCursorScope = cursorScope;
                activeCardCursorIndex = i;
                warnIfSecurityCheck(keyword);
                // 检查是否需要停止
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    if (progressCallback != null) progressCallback.accept("用户取消任务", i, scanLimit);
                    return;
                }

                // 每次重新定位，跨线程只交出岗位标识。
                String cardEncryptId = browserRead(() -> extractCardEncryptId(page.locator(SCAN_CARDS).nth(i)));
                if (events != null) events.drain(listSnapshotsByEncryptId, entryDetails);
                Map<String, ListCardSnapshot> snapshots = cardEncryptId != null
                        ? listSnapshotsByEncryptId.getOrDefault(cardEncryptId, Map.of()) : Map.of();
                ListCardSnapshot listSnap = snapshots.size() == 1 ? snapshots.values().iterator().next() : null;
                Map<String, BossJobDataEntity> existing = cardEncryptId != null
                        ? existingByEncryptId.getOrDefault(cardEncryptId, Map.of()) : Map.of();
                BossJobDataEntity existingJob = snapshots.size() > 1 ? null
                        : matchListObservation(cardEncryptId, listSnap, existing);
                LocalDateTime scanNow = LocalDateTime.now();
                String cachedDetail = i == 0 && snapshots.size() <= 1 ? entryDetails.get(cardEncryptId) : null;
                int clicksNeeded = cachedDetail != null ? 0 : (i == 0 && count > 1 ? 2 : 1);

                BossJobDataEntity legacyJob = cardEncryptId != null ? existing.get(cardEncryptId) : null;
                boolean alreadyDelivered = isDelivered(existingJob) || isDelivered(legacyJob);
                boolean effectiveFullRefresh = isFullRefreshExistingEnabled()
                        || (!monitor && isAutoGreetEnabled() && !alreadyDelivered);
                int todayUsed = bossService.countTodayDetailFetches();
                CardScanAction cardAction = decideCardScanAction(
                        executionMode,
                        existingJob,
                        listSnap,
                        highGradeJobKeys,
                        detailClickedCount,
                        perRunDetailClickLimit,
                        todayUsed,
                        dailyDetailClickLimit,
                        detailCooldownHours,
                        scanNow,
                        effectiveFullRefresh,
                        clicksNeeded
                );

                if (cardAction == CardScanAction.LIST_ONLY_REFRESH && existingJob != null) {
                    boolean observed = bossService.recordBossJobListOnlyObservation(
                            existingJob.getId(),
                            listSnap != null ? listSnap.longitude() : null,
                            listSnap != null ? listSnap.latitude() : null,
                            listSnap != null ? listSnap.businessDistrict() : null,
                            scanNow,
                            sourceKeyword,
                            activeTrackId,
                            listSnap != null ? listSnap.jobLabelsJson() : null
                    );
                    if (sourceExpectId != null && !sourceExpectId.isBlank()) {
                        bossService.backfillBossJobSourceExpectIfMissing(existingJob.getId(), sourceExpectId, sourceExpectLabel);
                    }
                    if (observed && activeTrackId != null
                            && !JobTrackService.parseTrackIds(existingJob.getTrackIdsJson()).contains(activeTrackId)) {
                        existingJob.setTrackIdsJson(JobTrackService.mergeTrackIdsJson(existingJob.getTrackIdsJson(), activeTrackId));
                        newJobIds.add(existingJob.getId());
                    }
                    scannedCount++;
                    listRefreshedCount++;
                    if (progressCallback != null) {
                        progressCallback.accept(
                                "零点击刷新在招：" + (existingJob.getJobName() != null ? existingJob.getJobName() : ""),
                                i + 1, scanLimit);
                    }
                    continue;
                }

                if (cardAction == CardScanAction.DEFER_DETAIL) {
                    DetailBudgetCap cap = DetailBudgetCap.forDeferredAttempt(clicksNeeded, todayUsed, dailyDetailClickLimit);
                    detailBudgetCap = detailBudgetCap.merge(cap);
                    if (!deferred) {
                        bossService.setDetailCursor(cursorScope, i);
                        deferred = true;
                        String capNotice = String.format("已达%s（本轮 %d/%d · 今日 %d/%d），已记录断点 #%d，%s",
                                cap.label(), detailClickedCount, perRunDetailClickLimit, todayUsed, dailyDetailClickLimit,
                                i + 1, cap.resumeHint(executionMode));
                        log.info("【{}】{}", keyword, capNotice);
                        if (progressCallback != null) {
                            progressCallback.accept(capNotice, i + 1, scanLimit);
                        }
                    }
                    continue;
                }

                String detailBody = cachedDetail;
                if (detailBody == null) {
                    try {
                        if (clicksNeeded == 2) {
                            // 首卡默认展开时，切到第二张后再返回首卡，两次点击均计入预算。
                            warnIfSecurityCheck(keyword);
                            reserveDetailClick();
                            browserAction(() -> clickReservedCard(page.locator(SCAN_CARDS).nth(1)));
                            PlaywrightUtil.sleep(1);
                            warnIfSecurityCheck(keyword);
                        }
                        if (readSteps == null) {
                            Locator card = page.locator(SCAN_CARDS).nth(i);
                            Response response = page.waitForResponse(Boss::isJobDetailResponse, () -> {
                                warnIfSecurityCheck(keyword);
                                reserveDetailClick();
                                clickReservedCard(card);
                            });
                            if (isSuccessfulHttpResponse(response)) detailBody = response.text();
                        } else {
                            warnIfSecurityCheck(keyword);
                            reserveDetailClick();
                            detailBody = readSteps.readAfterAction(page,
                                    target -> target.contains("/wapi/zpgeek/job/detail.json"),
                                    () -> clickReservedCard(page.locator(SCAN_CARDS).nth(i)),
                                    Duration.ofSeconds(30), () -> hitLoginExpired
                                            || isBossLoginRedirectUrl(page.url()) || isSecurityVerifyUrl(page.url()));
                        }
                    } catch (CancellationException e) {
                        throw e;
                    } catch (TimeoutException e) {
                        log.debug("等待岗位详情超时");
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (RuntimeException e) {
                        log.debug("未读到卡片详情响应：{}", e.getMessage());
                    }
                    warnIfSecurityCheck(keyword);
                    PlaywrightUtil.sleep(1);
                }
                scannedCount++;

                // 统一从请求返回的 JSON 中获取数据并做过滤
                String jobName = null;
                String jobSalary = null;
                java.util.List<String> tags = new java.util.ArrayList<>();
                String jobDesc = null;
                String bossName = null;
                String bossActive = null;
                String bossCompany = null;
                String bossJobTitle = null;
                ParsedJobDetail parsedDetail = null;

                if (detailBody != null) {
                    try {
                        String body = detailBody;
                        // 从 JSON 构建用于投递与过滤的字段
                        org.json.JSONObject root = new org.json.JSONObject(body);
                        org.json.JSONObject zpData = root.optJSONObject("zpData");
                        org.json.JSONObject jobInfo = zpData != null ? zpData.optJSONObject("jobInfo") : null;
                        org.json.JSONObject brand = zpData != null ? zpData.optJSONObject("brandComInfo") : null;
                        org.json.JSONObject boss = zpData != null ? zpData.optJSONObject("bossInfo") : null;
                        String detailId = jobInfo != null ? jobInfo.optString("encryptId", null) : null;
                        if (root.has("code") && root.optInt("code", -1) != 0) {
                            inspectBossApiResponseAuthStatus(body, "/wapi/zpgeek/job/detail.json");
                            if (hitLoginExpired) {
                                warnIfSecurityCheck(keyword);
                            }
                            continue;
                        }
                        if (jobInfo == null
                                || (cardEncryptId != null && (detailId == null || !cardEncryptId.equals(detailId.trim())))) {
                            continue;
                        }
                        parsedDetail = processJobDetailJsonAndInsert(
                                body, baselineScanForKeyword, sourceKeyword, sourceType, sourceExpectId, sourceExpectLabel);

                        if (jobInfo != null) {
                            jobName = jobInfo.optString("jobName", "");
                            jobSalary = jobInfo.optString("salaryDesc", "");
                            String city = jobInfo.optString("locationName", "");
                            String exp = jobInfo.optString("experienceName", "");
                            String deg = jobInfo.optString("degreeName", "");
                            if (!city.isEmpty()) tags.add(city);
                            if (!exp.isEmpty()) tags.add(exp);
                            if (!deg.isEmpty()) tags.add(deg);
                            jobDesc = jobInfo.optString("postDescription", "");
                        }

                        if (boss != null) {
                            bossName = boss.optString("name", "");
                            bossActive = boss.optString("activeTimeDesc", "");
                            bossJobTitle = boss.optString("title", "");
                        }

                        if (brand != null) {
                            bossCompany = brand.optString("brandName", "");
                        }
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (Throwable e) {
                        log.debug("点击卡片后解析岗位详情用于过滤失败：{}", e.getMessage());
                    }
                }

                boolean isNewRecord = parsedDetail != null && parsedDetail.isNewRecord();
                if (isNewRecord) {
                    newJobCount++;
                    if (parsedDetail.entity().getId() != null) {
                        newJobIds.add(parsedDetail.entity().getId());
                    }
                    if (parsedDetail.entity() != null && parsedDetail.entity().getEncryptId() != null) {
                        existingByEncryptId.computeIfAbsent(parsedDetail.entity().getEncryptId().trim(), key -> new HashMap<>())
                                .put(BossService.buildBossJobKey(parsedDetail.entity()), parsedDetail.entity());
                    }
                }
                if (parsedDetail != null && parsedDetail.changesRecorded() > 0) {
                    changeDetectedCount += parsedDetail.changesRecorded();
                }

                // 监控模式增量去重：已入库的老岗位跳过，不再重复调 AI、重复推送或重复打招呼
                if (executionMode == ExecutionMode.MONITOR_SCAN && parsedDetail != null && !isNewRecord) {
                    log.debug("监控增量跳过已记录岗位 | 公司：{} | 岗位：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "");
                    if (progressCallback != null) {
                        progressCallback.accept("跳过已记录岗位：" + (jobName != null ? jobName : ""), i + 1, scanLimit);
                    }
                    pauseBetweenJobsInScan(true);
                    continue;
                }

                // 过滤（统一黑名单口径：公司名 / 职位标题与标签 / 岗位正文含否定保护 / HR 姓名与职位）
                BossJobDataEntity filterTarget = parsedDetail != null && parsedDetail.entity() != null
                        ? parsedDetail.entity()
                        : buildTempBossFilterEntity(bossCompany, jobName, bossName, bossJobTitle, jobDesc, jobSalary);
                List<String> blacklistHits = evaluateBossBlacklistHits(filterTarget);
                if (!blacklistHits.isEmpty()) {
                    log.info("被过滤：{} | 公司：{} | 岗位：{} | HR：{}({})",
                            String.join("；", blacklistHits),
                            bossCompany != null ? bossCompany : "",
                            jobName != null ? jobName : "",
                            bossName != null ? bossName : "",
                            bossJobTitle != null ? bossJobTitle : "");
                    pauseBetweenJobsInScan(true);
                    continue;
                }
                // HR活跃状态过滤：当开启过滤开关且活跃描述包含“年”时，视为不活跃
                boolean hrInactiveByYear = bossActive != null && bossActive.contains("年");
                if (Boolean.TRUE.equals(config.getFilterDeadHR()) && hrInactiveByYear) {
                    log.info("被过滤：HR活跃状态包含‘年’ | 公司：{} | 岗位：{} | 活跃：{}", bossCompany != null ? bossCompany : "", jobName != null ? jobName : "", bossActive);
                    pauseBetweenJobsInScan(true);
                    continue;
                }

                // 创建Job对象（全部基于 JSON 字段）
                Job job = new Job();
                job.setJobName(jobName != null ? jobName : "");
                job.setSalary(jobSalary != null ? jobSalary : "");
                job.setJobArea(String.join(", ", tags));
                job.setCompanyName(bossCompany != null ? bossCompany : "");
                job.setRecruiter(bossName != null ? bossName : "");
                job.setJobInfo(jobDesc != null ? jobDesc : "");

                BossJobDataEntity detailEntity = parsedDetail != null ? parsedDetail.entity() : null;
                boolean autoGreetEnabled = isAutoGreetEnabled();
                if (!autoGreetEnabled) {
                    // 纯采集/纯监控模式：严格 0 LLM 调用、不打开聊天窗口、不自动打招呼；
                    // 岗位初筛由本地 0-Token 10 维评分引擎完成，AI 深度评估由用户在工作台按需触发。
                    if (isNewRecord || executionMode == ExecutionMode.FULL_DELIVERY) {
                        recordQualifiedNewJob(detailEntity, job, bossActive, false, "仅采集入库，待手动决定");
                    }
                    if (progressCallback != null) {
                        progressCallback.accept("监控记录：" + (jobName != null ? jobName : ""), i + 1, scanLimit);
                    }
                } else if (detailEntity == null || detailEntity.getId() == null) {
                    log.debug("未能确认岗位详情，跳过自动打招呼");
                } else if (alreadyDelivered || isDeliveredInStore(detailEntity.getId())) {
                    log.debug("已投递岗位仅更新详情 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                } else if (initialTodayDeliveredCount + resultList.size() >= resolveDailyGreetLimit()) {
                    hitDailyLimit = true;
                    log.info("已达到今日自动打招呼上限（{}），本条仅记录不自动打招呼 | 公司：{} | 岗位：{}",
                            resolveDailyGreetLimit(), job.getCompanyName(), job.getJobName());
                    if (isNewRecord) {
                        recordQualifiedNewJob(detailEntity, job, bossActive, false, "已达今日自动上限，待手动投");
                    }
                    if (progressCallback != null) {
                        progressCallback.accept("已达今日自动打招呼上限，跳过打招呼：" + jobName, i + 1, scanLimit);
                    }
                } else {
                    List<String> redlineBlocks = evaluateBossAutoGreetBlockReasons(detailEntity);
                    if (!redlineBlocks.isEmpty()) {
                        String reason = String.join("；", redlineBlocks);
                        log.info("自动打招呼跳过（触发红线）：{} | 公司：{} | 岗位：{}",
                                reason, job.getCompanyName(), job.getJobName());
                        if (isNewRecord) {
                            recordQualifiedNewJob(detailEntity, job, bossActive, false, "触发红线已跳过：" + redlineBlocks.get(0));
                        }
                        if (progressCallback != null) {
                            progressCallback.accept("触发红线已跳过自动打招呼：" + jobName, i + 1, scanLimit);
                        }
                    } else {
                        if (progressCallback != null) {
                            progressCallback.accept("正在投递：" + jobName, i + 1, scanLimit);
                        }
                        boolean sent = resumeSubmission(keyword, job, detailEntity);
                        if (sent) {
                            postCount++;
                        }
                        if (isNewRecord) {
                            recordQualifiedNewJob(detailEntity, job, bossActive, sent, sent ? "已自动打招呼" : "未自动打招呼");
                        }
                    }
                }

                // 为避免点击下面的卡片触发页面刷新：在点击5个卡片之后，每次点击后适度下滑
                try {
                    if (i >= 5) {
                        warnIfSecurityCheck(keyword);
                        browserAction(() -> page.evaluate("window.scrollBy(0, 140);"));
                        PlaywrightUtil.sleep(1);
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Throwable ignore) {}

                // 按 wait_time 降速，别把风控刷出来
                pauseBetweenJobs();

                // 停顿期间可能已经被弹到安全验证页或登录页，发现了就立刻中止或等人工过验证
                warnIfSecurityCheck(keyword);
            }
            if (savedCursor != 0 && !deferred) {
                bossService.setDetailCursor(cursorScope, 0);
            }
            log.info("【{}】岗位处理完毕！自动打招呼数量:{}", keyword, postCount);
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (CancellationException | com.zeqi.worker.manager.PlaywrightManager.PlaywrightStalledException e) {
                throw e;
            } catch (Exception e) {
                if (page == null || browserRead(() -> page.isClosed())) throw e;
                log.error("【{}】处理失败，跳过该入口继续下一个：{}", keyword, e.getMessage(), e);
                String friendly = com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "入口[" + keyword + "]抓取失败");
                if (progressCallback != null) {
                    progressCallback.accept("[" + keyword + "]失败已跳过：" + friendly, 0, 0);
                }
            } finally {
                activeCursorScope = null;
                if (events != null) {
                    readSteps.cleanup(events::detach);
                } else {
                    try {
                        page.offResponse(jobListListener);
                    } finally {
                        page.offResponse(entryDetailListener);
                    }
                }
            }
    }

    /**
     * 两级低风控复扫核心决策函数（兼容旧 10 参签名，默认深度建库模式跳过已有完整 JD 的老岗）。
     */
    public static CardScanAction decideCardScanAction(
            ExecutionMode mode,
            BossJobDataEntity existing,
            ListCardSnapshot snap,
            Set<String> highGradeKeys,
            int runDetailClicksUsed,
            int runDetailClickLimit,
            int todayDetailClicksUsed,
            int dailyDetailClickLimit,
            int cooldownHours,
            LocalDateTime now
    ) {
        return decideCardScanAction(
                mode, existing, snap, highGradeKeys,
                runDetailClicksUsed, runDetailClickLimit,
                todayDetailClicksUsed, dailyDetailClickLimit,
                cooldownHours, now, false
        );
    }

    /**
     * 两级低风控复扫核心决策函数（纯函数，便于单元测试覆盖全部分支）：
     * - 快扫与深度建库模式均受单轮详情上限与共享每日详情上限保护；
     * - 纯新岗 -> 预算内点详情，超额记断点顺延；
     * - 列表层捕获薪资/经验/学历变动 -> 点详情核对并写 job_change_log；
     * - 已确认停招岗再次出现在搜索列表 -> 点详情核实是否重启招聘；
     * - 已手动归档 / 已忽略老岗 -> 永远 0 点击仅列表刷新；
     * - 深度建库模式（fullRefreshExisting=false 默认）：已有完整 JD 且无变动的老岗走 0 点击刷新，仅对缺 JD 岗/新岗/变动岗/重开岗点详情；
     * - 监控模式：仅对 S/A 高优在招岗在冷却期满（默认 24h）且预算内抽检详情。
     */
    public static CardScanAction decideCardScanAction(
            ExecutionMode mode,
            BossJobDataEntity existing,
            ListCardSnapshot snap,
            Set<String> highGradeKeys,
            int runDetailClicksUsed,
            int runDetailClickLimit,
            int todayDetailClicksUsed,
            int dailyDetailClickLimit,
            int cooldownHours,
            LocalDateTime now,
            boolean fullRefreshExisting
    ) {
        return decideCardScanAction(mode, existing, snap, highGradeKeys, runDetailClicksUsed, runDetailClickLimit,
                todayDetailClicksUsed, dailyDetailClickLimit, cooldownHours, now, fullRefreshExisting, 1);
    }

    static CardScanAction decideCardScanAction(
            ExecutionMode mode,
            BossJobDataEntity existing,
            ListCardSnapshot snap,
            Set<String> highGradeKeys,
            int runDetailClicksUsed,
            int runDetailClickLimit,
            int todayDetailClicksUsed,
            int dailyDetailClickLimit,
            int cooldownHours,
            LocalDateTime now,
            boolean fullRefreshExisting,
            int clicksNeeded
    ) {
        boolean monitor = mode == ExecutionMode.MONITOR_SCAN;
        boolean exhausted = clicksNeeded > 0 && !hasDetailBudget(clicksNeeded, runDetailClicksUsed, runDetailClickLimit,
                todayDetailClicksUsed, dailyDetailClickLimit);
        if (existing == null) {
            return exhausted ? CardScanAction.DEFER_DETAIL : CardScanAction.FETCH_DETAIL_NEW;
        }
        if (BossService.isHardManualArchived(existing) || BossService.isUserIgnored(existing)) {
            return CardScanAction.LIST_ONLY_REFRESH;
        }

        if (BossService.isPlatformClosed(existing)) {
            return exhausted ? CardScanAction.DEFER_DETAIL : CardScanAction.FETCH_DETAIL_REOPENED;
        }
        if (hasListLayerConditionChanged(existing, snap)) {
            return exhausted ? CardScanAction.DEFER_DETAIL : CardScanAction.FETCH_DETAIL_CHANGED;
        }

        if (monitor) {
            if (exhausted || "已投递".equals(existing.getDeliveryStatus())) {
                return CardScanAction.LIST_ONLY_REFRESH;
            }
            // 3.5 监控模式：用户明确收藏但尚缺 JD 正文的在招岗，在预算内自动顺带补抓详情
            if (Integer.valueOf(1).equals(existing.getIsPlatformFavorite()) && !hasCompleteDetail(existing)) {
                return CardScanAction.FETCH_DETAIL_FALLBACK;
            }
            // 4. 监控模式：仅对 S/A 高优在招岗在冷却期满（默认 24h）且预算内抽检详情
            String jobKey = BossService.buildBossJobKey(existing);
            boolean isHighGrade = highGradeKeys != null && highGradeKeys.contains(jobKey);
            if (!isHighGrade) {
                return CardScanAction.LIST_ONLY_REFRESH;
            }
            LocalDateTime lastDetail = existing.getLastDetailFetchedAt();
            LocalDateTime refNow = now != null ? now : LocalDateTime.now();
            int safeCooldown = Math.max(1, cooldownHours);
            if (lastDetail == null || lastDetail.isBefore(refNow.minusHours(safeCooldown))) {
                return CardScanAction.FETCH_DETAIL_COOLDOWN_EXPIRED;
            }
            return CardScanAction.LIST_ONLY_REFRESH;
        }

        // 深度建库模式（FULL_DELIVERY）
        if ("已投递".equals(existing.getDeliveryStatus()) && !fullRefreshExisting && hasCompleteDetail(existing)) {
            return CardScanAction.LIST_ONLY_REFRESH;
        }
        if (!hasCompleteDetail(existing) || fullRefreshExisting) {
            return exhausted ? CardScanAction.DEFER_DETAIL : CardScanAction.FETCH_DETAIL_FALLBACK;
        }
        return CardScanAction.LIST_ONLY_REFRESH;
    }

    public static boolean hasCompleteDetail(BossJobDataEntity existing) {
        return existing != null
                && existing.getJobDescription() != null
                && !existing.getJobDescription().isBlank();
    }

    public static boolean hasDetailBudget(int attempts, int used, int runLimit, int today, int dayLimit) {
        return used + attempts <= runLimit && today + attempts <= dayLimit;
    }

    /** 配额写入在平台线程上完成。先预留再派发，已取消的排队点击不重试。 */
    private void reserveDetailClick() {
        if (readSteps != null && shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
            throw new CancellationException("本轮采集已停止");
        }
        if (detailClickedCount >= perRunDetailClickLimit
                || !bossService.reserveDetailAttempt(java.time.LocalDate.now(), dailyDetailClickLimit)) {
            throw new IllegalStateException("详情点击额度已用完");
        }
        detailClickedCount++;
    }

    private void clickReservedCard(Locator card) {
        if (readSteps != null) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                throw new CancellationException("本轮采集已停止");
            }
            // 验证页由平台线程等待人工处理，不能在控制线程阻塞其他页签。
            String url = page.url();
            if (hitLoginExpired || isBossLoginRedirectUrl(url) || isSecurityVerifyUrl(url)) {
                throw new IllegalStateException("当前页面需要处理");
            }
            card.click(new Locator.ClickOptions().setTimeout(2_000));
            return;
        }
        card.click();
    }

    private boolean isDeliveredInStore(Long rowId) {
        BossJobDataEntity current = bossService.getBossJobById(rowId);
        return isDelivered(current);
    }

    private static boolean isDelivered(BossJobDataEntity job) {
        return job != null && "已投递".equals(job.getDeliveryStatus());
    }

    private static boolean isJobDetailResponse(Response response) {
        String url = response.url();
        return url != null && url.contains("/wapi/zpgeek/job/detail.json")
                && "GET".equalsIgnoreCase(response.request().method());
    }

    static void cacheEntryDetail(Response response, Map<String, String> entryDetails) {
        try {
            if (!isJobDetailResponse(response) || !isSuccessfulHttpResponse(response)) return;
            cacheEntryDetailBody(response.text(), entryDetails);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (RuntimeException ignored) {
            // 响应所在页面已关闭，仍走常规详情路径。
        }
    }

    private static void cacheEntryDetailBody(String body, Map<String, String> entryDetails) {
        try {
            JSONObject root = new JSONObject(body);
            if (root.has("code") && root.optInt("code", -1) != 0) return;
            JSONObject data = root.optJSONObject("zpData");
            JSONObject job = data != null ? data.optJSONObject("jobInfo") : null;
            if (job == null || (job.optString("postDescription", "").isBlank()
                    && !BossService.isClosedRecruitmentStatus(job.optString("jobStatusDesc", null)))) return;
            String id = job.optString("encryptId", "").trim();
            if (!id.isEmpty()) entryDetails.put(id, body);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (RuntimeException ignored) {
            // 导航时失效的响应和不可解析的正文不能替代正常详情点击。
        }
    }

    public static BossJobDataEntity matchListObservation(
            String encryptId, ListCardSnapshot snapshot, Map<String, BossJobDataEntity> existing) {
        if (encryptId == null || existing.isEmpty()) return null;
        if (snapshot != null && snapshot.encryptUserId() != null && !snapshot.encryptUserId().isBlank()) {
            return existing.get(BossService.buildBossJobKey(encryptId, snapshot.encryptUserId(), null));
        }
        return existing.size() == 1 ? existing.values().iterator().next() : null;
    }

    /**
     * 判定本轮关键词扫描属于“首次建库/新关键词冷启动基线”还是“已有基线的增量复扫”：
     * - 库为空 -> 基线；
     * - 抽样卡片与库内零重合 -> 新关键词/新城市基线；
     * - 抽样 ≥10 张卡片且重合率 <15% -> 视为新检索条件冷启动基线，避免换个词瞬间冒出几十条虚假“新出热岗”；
     * - 其余 -> 增量复扫，期间首次出现的岗位即为真实增量新岗（is_baseline = 0）。
     */
    public static boolean isBaselineKeywordScan(int dbTotalCount, int probedCardCount, int matchedExistingCount) {
        if (dbTotalCount <= 0) return true;
        if (probedCardCount <= 0) return false;
        if (matchedExistingCount <= 0) return true;
        return probedCardCount >= 10 && ((double) matchedExistingCount / probedCardCount) < 0.15;
    }

    public static boolean hasListLayerConditionChanged(BossJobDataEntity existing, ListCardSnapshot snap) {
        if (existing == null || snap == null) return false;
        if (isMeaningfulDiff(existing.getSalary(), snap.salaryDesc())) return true;
        if (isMeaningfulDiff(existing.getExperience(), snap.experienceName())) return true;
        if (isMeaningfulDiff(existing.getDegree(), snap.degreeName())) return true;
        return false;
    }

    private static boolean isMeaningfulDiff(String a, String b) {
        if (a == null || a.isBlank() || b == null || b.isBlank()) return false;
        return !a.trim().equals(b.trim());
    }

    private boolean collectListCardSnapshots(String body, Map<String, Map<String, ListCardSnapshot>> target) {
        if (body == null || body.isBlank() || target == null) return false;
        try {
            JSONObject root = new JSONObject(body);
            if (root.has("code") && root.optInt("code", -1) != 0) {
                return false;
            }
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return false;
            org.json.JSONArray arr = zpData.optJSONArray("jobList");
            if (arr == null) return false;
            int parsedCards = 0;
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null) continue;
                String eid = item.optString("encryptJobId", item.optString("encryptId", null));
                if (eid == null || eid.isBlank()) continue;
                String uid = item.optString("encryptBossId", item.optString("encryptUserId", null));
                String biz = item.optString("businessDistrict", null);
                if (biz == null || biz.isBlank()) biz = item.optString("areaDistrict", null);
                JSONObject gps = item.optJSONObject("gps");
                Double lng = readFiniteDouble(gps != null ? gps : item, "longitude", "lon", "lng");
                Double lat = readFiniteDouble(gps != null ? gps : item, "latitude", "lat");
                if (!com.zeqi.application.scoring.service.GeoLocationService.isValidChinaCoord(lng, lat)) {
                    lng = null;
                    lat = null;
                }
                String listCity = item.optString("cityName", null);
                String listExp = item.optString("jobExperience", null);
                String listDeg = item.optString("jobDegree", null);
                LinkedHashSet<String> listLabels = new LinkedHashSet<>();
                collectJsonStringArray(item.optJSONArray("skills"), listLabels);
                collectJsonStringArray(item.optJSONArray("welfareList"), listLabels);
                collectJsonStringArray(item.optJSONArray("jobLabels"), listLabels);
                List<String> cleanedListLabels = cleanBossJobLabels(listLabels, listCity, listExp, listDeg);
                String listLabelsJson = cleanedListLabels.isEmpty() ? null : new org.json.JSONArray(cleanedListLabels).toString();
                parsedCards++;
                target.computeIfAbsent(eid.trim(), key -> new ConcurrentHashMap<>())
                        .put(BossService.buildBossJobKey(eid, uid, null), new ListCardSnapshot(
                        eid.trim(),
                        uid != null ? uid.trim() : null,
                        item.optString("jobName", null),
                        item.optString("salaryDesc", null),
                        listExp,
                        listDeg,
                        biz != null && !biz.isBlank() ? biz.trim() : null,
                        lng,
                        lat,
                        listLabelsJson
                ));
            }
            return arr.isEmpty() || parsedCards > 0;
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static boolean isSuccessfulHttpResponse(Response resp) {
        if (resp == null) return false;
        try {
            int status = resp.status();
            return status >= 200 && status < 300;
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {
            return false;
        }
    }

    private static int safeResponseStatus(Response resp) {
        if (resp == null) return -1;
        try {
            return resp.status();
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {
            return -1;
        }
    }

    private String extractCardEncryptId(Locator card) {
        if (card == null) return null;
        try {
            Locator link = card.locator("a[href*='/job_detail/']").first();
            if (link.count() > 0) {
                String href = link.getAttribute("href");
                if (href != null) {
                    int idx = href.indexOf("/job_detail/");
                    if (idx >= 0) {
                        String tail = href.substring(idx + "/job_detail/".length());
                        int end = tail.indexOf(".html");
                        if (end > 0) {
                            String eid = tail.substring(0, end).trim();
                            if (!eid.isEmpty()) return eid;
                        }
                    }
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {}
        return null;
    }

    private void recordQualifiedNewJob(BossJobDataEntity entity, Job job, String bossActive, boolean autoGreeted, String note) {
        qualifiedNewJobs.add(new NewJobDigest(
                entity != null ? entity.getEncryptId() : null,
                entity != null && entity.getCompanyName() != null ? entity.getCompanyName() : job.getCompanyName(),
                entity != null && entity.getJobName() != null ? entity.getJobName() : job.getJobName(),
                entity != null && entity.getSalary() != null ? entity.getSalary() : job.getSalary(),
                entity != null && entity.getLocation() != null ? entity.getLocation() : job.getJobArea(),
                entity != null ? entity.getCompanyScale() : null,
                entity != null ? entity.getFinancingStage() : null,
                entity != null && entity.getHrName() != null ? entity.getHrName() : job.getRecruiter(),
                entity != null && entity.getHrActiveStatus() != null ? entity.getHrActiveStatus() : bossActive,
                entity != null ? entity.getJobUrl() : null,
                autoGreeted,
                note
        ));
    }

    private void pauseBetweenJobsInScan(boolean lightPause) {
        if (lightPause) {
            // 人类化非均匀随机停顿（3~7 秒），进一步降低 Boss 详情高频点击风控风险
            int seconds = ThreadLocalRandom.current().nextInt(3, 8);
            PlaywrightUtil.sleep(seconds);
        } else {
            pauseBetweenJobs();
        }
    }

    /**
     * 解析岗位详情 JSON 并进行入库与黑名单处理（只在点击卡片时调用）。
     */
    private ParsedJobDetail processJobDetailJsonAndInsert(String body) {
        return processJobDetailJsonAndInsert(body, false, null);
    }

    private ParsedJobDetail processJobDetailJsonAndInsert(String body, boolean baselineScan) {
        return processJobDetailJsonAndInsert(body, baselineScan, null);
    }

    private ParsedJobDetail processJobDetailJsonAndInsert(String body, boolean baselineScan, String sourceKeyword) {
        return processJobDetailJsonAndInsert(body, baselineScan, sourceKeyword,
                com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH, null, null);
    }

    private ParsedJobDetail processJobDetailJsonAndInsert(
            String body,
            boolean baselineScan,
            String sourceKeyword,
            String sourceType,
            String sourceExpectId,
            String sourceExpectLabel
    ) {
        if (body == null || body.isEmpty()) return null;
        try {
            JSONObject root = new JSONObject(body);
            JSONObject zpData = root.optJSONObject("zpData");
            if (zpData == null) return null;

            JSONObject jobInfo = zpData.optJSONObject("jobInfo");
            JSONObject brand = zpData.optJSONObject("brandComInfo");
            JSONObject bossInfo = zpData.optJSONObject("bossInfo");
            if (jobInfo == null) return null;

            String encryptId = jobInfo.optString("encryptId", null);
            String encryptUserId = jobInfo.optString("encryptUserId", null);
            if (encryptUserId == null && bossInfo != null) {
                // 兼容部分页面字段落在 bossInfo 内
                encryptUserId = bossInfo.optString("encryptUserId", null);
                if (encryptUserId == null) {
                    // 进一步兼容可能的字段命名
                    encryptUserId = bossInfo.optString("encryptBossId", null);
                }
            }
            if (encryptId != null && encryptUserId != null) {
                encryptIdToUserId.put(encryptId, encryptUserId);
            }

            com.zeqi.application.entity.BossJobDataEntity entity = new com.zeqi.application.entity.BossJobDataEntity();
            entity.setJobName(jobInfo.optString("jobName", null));
            entity.setSalary(jobInfo.optString("salaryDesc", null));
            entity.setLocation(jobInfo.optString("locationName", null));
            entity.setExperience(jobInfo.optString("experienceName", null));
            entity.setDegree(jobInfo.optString("degreeName", null));
            entity.setJobDescription(jobInfo.optString("postDescription", null));
            entity.setRecruitmentStatus(jobInfo.optString("jobStatusDesc", null));
            entity.setCompanyAddress(jobInfo.optString("address", null));
            entity.setEncryptId(encryptId);
            entity.setEncryptUserId(encryptUserId);
            extractAndApplyBossGeo(zpData, jobInfo, entity);

            entity.setCompanyName(brand != null ? brand.optString("brandName", null) : null);
            entity.setIndustry(brand != null ? brand.optString("industryName", null) : null);
            entity.setIntroduce(brand != null ? brand.optString("introduce", null) : null);
            entity.setFinancingStage(brand != null ? brand.optString("stageName", null) : null);
            entity.setCompanyScale(brand != null ? brand.optString("scaleName", null) : null);
            entity.setJobLabels(extractJobLabelsJson(jobInfo, brand));
            if (sourceKeyword != null && !sourceKeyword.isBlank()) {
                entity.setSearchKeywords(BossService.mergeSearchKeywordsJson(null, sourceKeyword));
            }
            if (activeTrackId != null && activeTrackId > 0) {
                entity.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(null, activeTrackId));
            }
            entity.setSourceType(com.zeqi.application.scoring.platform.CanonicalJob.normalizeSourceType(sourceType));
            if (sourceExpectId != null && !sourceExpectId.isBlank()) {
                entity.setSourceExpectId(sourceExpectId.trim());
            }
            if (sourceExpectLabel != null && !sourceExpectLabel.isBlank()) {
                entity.setSourceExpectLabel(sourceExpectLabel.trim());
            }

            entity.setHrName(bossInfo != null ? bossInfo.optString("name", null) : null);
            entity.setHrPosition(bossInfo != null ? bossInfo.optString("title", null) : null);
            entity.setHrActiveStatus(bossInfo != null ? bossInfo.optString("activeTimeDesc", null) : null);

            if (encryptId != null && !encryptId.isEmpty()) {
                entity.setJobUrl("https://www.zhipin.com/job_detail/" + encryptId + ".html");
            }

            // 黑名单处理（统一口径：公司名 / 岗位标题与标签 / 岗位正文含否定保护 / HR 姓名与职位）
            boolean filtered = false;
            try {
                if (!evaluateBossBlacklistHits(entity).isEmpty()) {
                    filtered = true;
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable ignore) {}

            // HR活跃状态过滤：开启过滤且活跃描述包含“年”，则标记为已过滤，但仍入库
            if (!filtered && Boolean.TRUE.equals(config.getFilterDeadHR())) {
                String hrActive = entity.getHrActiveStatus();
                if (hrActive != null && hrActive.contains("年")) {
                    filtered = true;
                }
            }

            entity.setDeliveryStatus(filtered ? "已过滤" : "未投递");

            // 入库（若不存在），优先以 encrypt_id + encrypt_user_id 去重；若 userId 缺失，则以 encrypt_id 去重
            boolean isNewRecord = false;
            int changesRecorded = 0;
            if (encryptId != null) {
                try {
                    entity.setIsBaseline(baselineScan ? 1 : 0);
                    isNewRecord = bossService.insertBossJob(entity);
                    if (isNewRecord) {
                        log.debug("岗位入库：{} | 公司：{} | HR：{} | 状态：{}", entity.getJobName(), entity.getCompanyName(), entity.getHrName(), entity.getDeliveryStatus());
                    } else {
                        // 老岗位详情复扫：同步最新招聘条件与坐标 + 记录字段 Diff（涨薪/降薪/放宽门槛/JD改写/停招重启），绝不碰 updated_at
                        var observation = bossService.recordBossJobDetailObservation(entity, jobChangeLogService, LocalDateTime.now());
                        entity.setId(observation.jobId());
                        if (observation.jobId() != null && sourceExpectId != null && !sourceExpectId.isBlank()) {
                            bossService.backfillBossJobSourceExpectIfMissing(observation.jobId(), sourceExpectId, sourceExpectLabel);
                        }
                        newJobIds.addAll(observation.newlyMatchedJobIds());
                        changesRecorded = observation.changes().size();
                        if (changesRecorded > 0) {
                            log.info("复扫捕获岗位异动 {} 条 | 公司：{} | 岗位：{}", changesRecorded, entity.getCompanyName(), entity.getJobName());
                        }
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Exception e) {
                    log.warn("岗位入库或刷新观测失败：{}", e.getMessage());
                }
            }
            return new ParsedJobDetail(entity, isNewRecord, filtered, changesRecorded);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable e) {
            log.debug("解析岗位详情 JSON 失败：{}", e.getMessage());
            return null;
        }
    }

    /**
     * 从 Boss 详情 JSON 中防御性提取原生 GCJ-02 经纬度与商圈名（兼容 gps 对象及顶层字段）。
     */
    private void extractAndApplyBossGeo(
            JSONObject zpData,
            JSONObject jobInfo,
            com.zeqi.application.entity.BossJobDataEntity entity
    ) {
        if (jobInfo == null || entity == null) return;
        String biz = jobInfo.optString("businessDistrict", null);
        if (biz == null || biz.isBlank()) {
            biz = jobInfo.optString("areaDistrict", null);
        }
        if (biz != null && !biz.isBlank()) {
            entity.setBusinessDistrict(biz.trim());
        }

        Double lng = null;
        Double lat = null;
        JSONObject[] gpsCandidates = new JSONObject[]{
                jobInfo.optJSONObject("gps"),
                zpData != null ? zpData.optJSONObject("gps") : null,
                jobInfo
        };
        for (JSONObject obj : gpsCandidates) {
            if (obj == null) continue;
            Double cLng = readFiniteDouble(obj, "longitude", "lon", "lng");
            Double cLat = readFiniteDouble(obj, "latitude", "lat");
            if (com.zeqi.application.scoring.service.GeoLocationService.isValidChinaCoord(cLng, cLat)) {
                lng = cLng;
                lat = cLat;
                break;
            }
        }
        if (lng != null && lat != null) {
            entity.setLongitude(lng);
            entity.setLatitude(lat);
            entity.setGeoSource(com.zeqi.application.scoring.service.GeoLocationService.SOURCE_BOSS_RAW);
        }
    }

    private Double readFiniteDouble(JSONObject obj, String... keys) {
        if (obj == null || keys == null) return null;
        for (String k : keys) {
            if (!obj.has(k) || obj.isNull(k)) continue;
            Object raw = obj.opt(k);
            if (raw == null) continue;
            try {
                double v = (raw instanceof Number n) ? n.doubleValue() : Double.parseDouble(String.valueOf(raw).trim());
                if (Double.isFinite(v) && v != 0.0) {
                    return v;
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception ignore) {}
        }
        return null;
    }

    /**
     * 提取 Boss 岗位详情中的职位标签与公司福利标签，去除与地点/经验/学历字段重复的纯基础项，存为去重 JSON 数组。
     */
    public static String extractJobLabelsJson(JSONObject jobInfo, JSONObject brand) {
        LinkedHashSet<String> raw = new LinkedHashSet<>();
        collectJsonStringArrayStatic(jobInfo != null ? jobInfo.optJSONArray("showSkills") : null, raw);
        collectJsonStringArrayStatic(jobInfo != null ? jobInfo.optJSONArray("skills") : null, raw);
        collectJsonStringArrayStatic(jobInfo != null ? jobInfo.optJSONArray("welfareList") : null, raw);
        collectJsonStringArrayStatic(brand != null ? brand.optJSONArray("welfareList") : null, raw);
        collectJsonStringArrayStatic(jobInfo != null ? jobInfo.optJSONArray("jobLabels") : null, raw);
        String loc = jobInfo != null ? jobInfo.optString("locationName", null) : null;
        String exp = jobInfo != null ? jobInfo.optString("experienceName", null) : null;
        String deg = jobInfo != null ? jobInfo.optString("degreeName", null) : null;
        List<String> cleaned = cleanBossJobLabels(raw, loc, exp, deg);
        if (cleaned.isEmpty()) {
            return null;
        }
        return new org.json.JSONArray(cleaned).toString();
    }

    /**
     * 过滤 Boss 列表卡 jobLabels 中常见的纯基础字段冗余项（如 ["南宁","1-3年","本科"] / "南宁 良庆区 青山路"），
     * 保留技能、福利、作息（周末单休/双休）与办公模式（不接受居家办公/现场办公）等有效标签。
     */
    public static List<String> cleanBossJobLabels(
            Collection<String> rawLabels,
            String location,
            String experience,
            String degree
    ) {
        if (rawLabels == null || rawLabels.isEmpty()) return List.of();
        String normLoc = location != null ? location.trim() : "";
        String normExp = experience != null ? experience.trim() : "";
        String normDeg = degree != null ? degree.trim() : "";
        List<String> out = new ArrayList<>();
        for (String item : rawLabels) {
            if (item == null || item.isBlank()) continue;
            String t = item.trim();
            if (!normLoc.isEmpty() && (t.equals(normLoc) || t.startsWith(normLoc + " ") || t.startsWith(normLoc + "·"))) continue;
            if (!normExp.isEmpty() && (t.equals(normExp)
                    || t.matches("^(?:经验不限|不限经验|无需经验|在校/应届|应届生|1年以内|1年以下|\\d+-\\d+年|\\d+年以上|\\d+年及以上)$"))) continue;
            if (!normDeg.isEmpty() && (t.equals(normDeg)
                    || t.matches("^(?:学历不限|不限学历|初中及以下|中专/中技|高中|大专|专科|本科|统招本科|硕士|博士)$"))) continue;
            if (!out.contains(t)) out.add(t);
        }
        return out;
    }

    private void collectJsonStringArray(org.json.JSONArray arr, Set<String> target) {
        collectJsonStringArrayStatic(arr, target);
    }

    private static void collectJsonStringArrayStatic(org.json.JSONArray arr, Set<String> target) {
        if (arr == null) return;
        for (int i = 0; i < arr.length(); i++) {
            String v = arr.optString(i, null);
            if (v != null && !v.isBlank()) {
                target.add(v.trim());
            }
        }
    }

    public String decodeSalary(String text) {
        Map<Character, Character> fontMap = new HashMap<>();
        fontMap.put('\uE8F0', '0');
        fontMap.put('\uE8F1', '1');
        fontMap.put('\uE8F2', '2');
        fontMap.put('\uE8F3', '3');
        fontMap.put('\uE8F4', '4');
        fontMap.put('\uE8F5', '5');
        fontMap.put('\uE8F6', '6');
        fontMap.put('\uE8F7', '7');
        fontMap.put('\uE8F8', '8');
        fontMap.put('\uE8F9', '9');
        StringBuilder result = new StringBuilder();
        for (char c : text.toCharArray()) {
            result.append(fontMap.getOrDefault(c, c));
        }
        return result.toString();
    }

    // 安全获取单个文本内容
    public String safeText(Locator root, String selector) {
        Locator node = root.locator(selector);
        try {
            if (node.count() > 0 && node.innerText() != null) {
                return node.innerText().trim();
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            // ignore
        }
        return "";
    }

    // 安全获取多个文本内容
    public List<String> safeAllText(Locator root, String selector) {
        try {
            return root.locator(selector).allInnerTexts();
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    // Boss姓名+活跃状态拆分
    public String[] splitBossName(String raw) {
        String[] bossParts = raw.trim().split("\\s+");
        String bossName = bossParts[0];
        String bossActive = bossParts.length > 1 ? String.join(" ", Arrays.copyOfRange(bossParts, 1, bossParts.length)) : "";
        return new String[]{bossName, bossActive};
    }

    // Boss公司+职位拆分
    public String[] splitBossTitle(String raw) {
        String[] parts = raw.trim().split(" · ");
        String company = parts[0];
        String job = parts.length > 1 ? parts[1] : "";
        return new String[]{company, job};
    }

    // 匹配命中词条（用于日志输出过滤原因）
    private String findMatchedTerm(java.util.Collection<String> patterns, String text) {
        if (patterns == null || text == null) return null;
        try {
            for (String p : patterns) {
                if (p != null && !p.isEmpty() && text.contains(p)) {
                    return p;
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception ignore) {
        }
        return null;
    }

    public static String buildSearchUrl(BossConfig config, String cityCode) {
        String baseUrl = "https://www.zhipin.com/web/geek/jobs";
        if (config == null) {
            return baseUrl;
        }
        List<String> params = new ArrayList<>();
        addParam(params, JobUtils.appendParam("city", cityCode));
        addParam(params, JobUtils.appendParam("jobType", config.getJobType()));
        addParam(params, JobUtils.appendListParam("salary", config.getSalary()));
        addParam(params, JobUtils.appendListParam("experience", config.getExperience()));
        addParam(params, JobUtils.appendListParam("degree", config.getDegree()));
        addParam(params, JobUtils.appendListParam("scale", config.getScale()));
        addParam(params, JobUtils.appendListParam("industry", config.getIndustry()));
        addParam(params, JobUtils.appendListParam("stage", config.getStage()));
        if (params.isEmpty()) {
            return baseUrl;
        }
        return baseUrl + "?" + String.join("&", params);
    }

    private static void addParam(List<String> params, String param) {
        if (param == null || param.isEmpty()) {
            return;
        }
        params.add(param.startsWith("&") ? param.substring(1) : param);
    }

    private String getSearchUrl(String cityCode) {
        return buildSearchUrl(config, cityCode);
    }

    /**
     * 进入岗位列表页。
     * <p>
     * 优先模拟真人路径：回首页 -> 在搜索框里逐字输入关键词 -> 点搜索按钮，
     * 而不是冷启动直接把拼好的列表页 URL 丢给浏览器。
     * <p>
     * UI 搜索只能带上关键词和首页当前城市，config 里的城市/薪资/经验等筛选项仍然只能靠 URL，
     * 所以落地之后如果条件对不上，会再做一次同标签页跳转 —— 此时已经是热会话 + 同源 referer，
     * 和冷启动直闯不是一回事。UI 搜索任何一步失败都会退回原来的直接跳转，不影响主流程。
     */
    private void openJobList(String keyword, String targetUrl, String cityCode) {
        boolean uiSearchDone = readSteps == null && USE_UI_SEARCH && searchFromHomePage(keyword);
        if (!uiSearchDone) {
            navigateToJobList(targetUrl);
        } else if (needsUrlFilters(targetUrl, cityCode)) {
            log.info("【{}】UI搜索已落地，补充筛选条件跳转：{}", keyword, targetUrl);
            navigateToJobList(targetUrl);
        }
        warnIfSecurityCheck(keyword);
    }

    /** 探测并标记列表页「最新」排序控件的脚本（严格排除列表卡片与顶/底导航，避免误点岗位标签）。 */
    static final String LATEST_SORT_PROBE_SCRIPT = """
            () => {
              document.querySelectorAll('[data-zeqi-latest-sort-target]').forEach(el => {
                el.removeAttribute('data-zeqi-latest-sort-target');
              });
              const firstCard = document.querySelector(
                'ul.rec-job-list li.job-card-box, ul.job-list-box li.job-card-box, li.job-card-box, li.job-card-wrapper'
              );
              const firstCardTop = firstCard ? firstCard.getBoundingClientRect().top : Infinity;

              const EXCLUDE_ANCESTOR = 'ul.rec-job-list, ul.job-list-box, li.job-card-box, li.job-card-wrapper, .job-detail-box, .job-detail-body, #header, #footer, header, footer, nav, .site-nav';
              const LATEST_LABELS = new Set(['最新', '最新发布']);
              const SIBLING_SORT_LABELS = new Set(['推荐', '综合', '默认', '最热', '智能推荐', '综合排序', '默认排序']);
              const SORT_ATTR_RE = /sort|order|latest|newest/i;
              const ACTIVE_CLASS_RE = /(^|[\\s_-])(active|selected|current|cur|on|checked)($|[\\s_-])/i;

              const normText = (el) => ((el.innerText || el.textContent || '').replace(/\\s+/g, '').trim());
              const isVisible = (el) => {
                if (!el) return false;
                const style = window.getComputedStyle(el);
                if (!style || style.display === 'none' || style.visibility === 'hidden' || style.opacity === '0') {
                  return false;
                }
                const rect = el.getBoundingClientRect();
                return rect.width > 0 && rect.height > 0;
              };
              const hasSortHint = (el) => {
                let cur = el;
                for (let depth = 0; depth < 3 && cur && cur !== document.body; depth++, cur = cur.parentElement) {
                  const cls = typeof cur.className === 'string' ? cur.className : '';
                  const id = cur.id || '';
                  const ka = cur.getAttribute ? (cur.getAttribute('ka') || '') : '';
                  if (SORT_ATTR_RE.test(cls) || SORT_ATTR_RE.test(id) || SORT_ATTR_RE.test(ka)) {
                    return true;
                  }
                }
                return false;
              };
              const hasSortSibling = (el) => {
                let cur = el.parentElement;
                for (let depth = 0; depth < 3 && cur && cur !== document.body; depth++, cur = cur.parentElement) {
                  if (cur.querySelector('ul.rec-job-list, ul.job-list-box, li.job-card-box, li.job-card-wrapper')) {
                    break;
                  }
                  const peers = cur.querySelectorAll('a, button, li, span, div');
                  for (const peer of peers) {
                    if (peer === el || peer.contains(el) || el.contains(peer)) continue;
                    if (!isVisible(peer)) continue;
                    if (SIBLING_SORT_LABELS.has(normText(peer))) {
                      return true;
                    }
                  }
                }
                return false;
              };
              const isMarkedActive = (el) => {
                let cur = el;
                for (let depth = 0; depth < 3 && cur && cur !== document.body; depth++, cur = cur.parentElement) {
                  if (cur.getAttribute && (cur.getAttribute('aria-selected') === 'true' || cur.getAttribute('aria-pressed') === 'true')) {
                    return true;
                  }
                  const cls = typeof cur.className === 'string' ? cur.className : '';
                  if (ACTIVE_CLASS_RE.test(cls)) {
                    return true;
                  }
                  if (cur.tagName && !['SPAN', 'A', 'BUTTON', 'LI'].includes(cur.tagName.toUpperCase())) {
                    break;
                  }
                }
                return false;
              };

              const nodes = Array.from(document.querySelectorAll('a, button, li, span, div'));
              const candidates = [];
              for (const el of nodes) {
                if (!isVisible(el)) continue;
                if (el.closest(EXCLUDE_ANCESTOR)) continue;
                const text = normText(el);
                if (!LATEST_LABELS.has(text)) continue;
                const hasSameChild = Array.from(el.children).some(ch => isVisible(ch) && normText(ch) === text);
                if (hasSameChild) continue;
                const rect = el.getBoundingClientRect();
                if (Number.isFinite(firstCardTop) && rect.bottom > firstCardTop + 40) continue;
                const siblingOk = hasSortSibling(el);
                const attrOk = hasSortHint(el);
                if (!siblingOk && !attrOk) continue;
                const score = (siblingOk ? 10 : 0) + (attrOk ? 5 : 0)
                  + (['A', 'BUTTON', 'LI'].includes(el.tagName.toUpperCase()) ? 2 : 0);
                candidates.push({ el, text, score, top: rect.top });
              }
              if (candidates.length === 0) {
                return JSON.stringify({ status: 'NOT_FOUND' });
              }
              candidates.sort((a, b) => (b.score - a.score) || (a.top - b.top));
              const chosen = candidates[0];
              if (isMarkedActive(chosen.el)) {
                return JSON.stringify({ status: 'ALREADY_ACTIVE', label: chosen.text });
              }
              chosen.el.setAttribute('data-zeqi-latest-sort-target', '1');
              return JSON.stringify({ status: 'FOUND', label: chosen.text });
            }
            """;

    /**
     * 尝试在 Boss 岗位列表页切换为「最新」排序；若当前账号/网页版式无该排序入口，平滑回退默认推荐序。
     */
    boolean trySwitchToLatestSort(String keyword, Map<String, Map<String, ListCardSnapshot>> listSnapshotsByEncryptId) {
        return trySwitchToLatestSort(keyword, listSnapshotsByEncryptId, () -> {}, null);
    }

    private boolean trySwitchToLatestSort(String keyword,
                                          Map<String, Map<String, ListCardSnapshot>> listSnapshotsByEncryptId,
                                          Runnable clearEntryDetails,
                                          ListEvents events) {
        if (page == null) return false;
        try {
            Object raw = browserRead(() -> page.evaluate(LATEST_SORT_PROBE_SCRIPT));
            JSONObject probe = new JSONObject(String.valueOf(raw));
            String status = probe.optString("status", "NOT_FOUND");
            String label = probe.optString("label", "最新");

            if ("ALREADY_ACTIVE".equals(status)) {
                log.info("【{}】列表已处于「{}」排序，直接开始扫描", keyword, label);
                if (progressCallback != null) {
                    progressCallback.accept("【" + keyword + "】已处于「" + label + "」排序", null, null);
                }
                return true;
            }
            if (!"FOUND".equals(status)) {
                log.info("【{}】当前 Boss 网页未发现「最新」排序入口，已自动回退默认推荐排序", keyword);
                if (progressCallback != null) {
                    progressCallback.accept("【" + keyword + "】网页未发现「最新」排序入口，已回退默认推荐排序", null, null);
                }
                return false;
            }

            Map<String, Map<String, ListCardSnapshot>> backupSnapshots =
                    listSnapshotsByEncryptId != null ? new HashMap<>(listSnapshotsByEncryptId) : Map.of();
            if (listSnapshotsByEncryptId != null) {
                listSnapshotsByEncryptId.clear();
            }

            clearEntryDetails.run();
            java.util.concurrent.atomic.AtomicReference<ListBodies> backupEvents =
                    new java.util.concurrent.atomic.AtomicReference<>();
            String sortBody = null;
            Response sortResp = null;
            boolean responseSeen = false;
            boolean httpOk = false;
            int failedHttpStatus = -1;
            if (readSteps != null) {
                warnIfSecurityCheck(keyword);
                try {
                    sortBody = readSteps.readAfterAction(
                            page,
                            Boss::isBossJobListApiUrl,
                            () -> {
                                if (events != null) backupEvents.set(events.swapBuffers(null));
                                page.locator("[data-zeqi-latest-sort-target='1']").first()
                                        .click(new Locator.ClickOptions().setTimeout(5_000));
                            },
                            Duration.ofSeconds(8),
                            this::pageNeedsAttentionOnPlaywright
                    );
                    if (sortBody != null) {
                        responseSeen = true;
                        httpOk = true;
                    }
                } catch (CancellationException | SecurityVerifyPausedException e) {
                    throw e;
                } catch (com.zeqi.worker.manager.ReadOnlyBrowserSteps.ResponseFailedException failedErr) {
                    responseSeen = true;
                    httpOk = false;
                    failedHttpStatus = failedErr.status();
                    log.warn("【{}】点击「{}」排序后列表接口返回异常（status={}，{}），准备回退默认推荐排序",
                            keyword, label, failedHttpStatus, failedErr.getMessage());
                } catch (com.zeqi.worker.manager.ReadOnlyBrowserSteps.RequestTimedOutException timeoutErr) {
                    responseSeen = true;
                    httpOk = false;
                    failedHttpStatus = -1;
                    log.warn("【{}】点击「{}」排序后目标列表接口 8 秒内未返回响应，准备回退默认推荐排序",
                            keyword, label);
                } catch (Throwable clickErr) {
                    log.info("【{}】点击「{}」排序后未在 8 秒内收到新列表响应（{}），检查页面状态",
                            keyword, label, clickErr.getMessage());
                }
            } else {
                Locator target = page.locator("[data-zeqi-latest-sort-target='1']").first();
                try {
                    sortResp = page.waitForResponse(
                            r -> {
                                try {
                                    return isBossJobListApiUrl(r.url());
                                } catch (SecurityVerifyPausedException e) {
                                    throw e;
                                } catch (Throwable ignore) {
                                    return false;
                                }
                            },
                            new Page.WaitForResponseOptions().setTimeout(8_000),
                            () -> {
                                warnIfSecurityCheck(keyword);
                                target.click(new Locator.ClickOptions().setTimeout(5_000));
                            }
                    );
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Throwable clickErr) {
                    log.info("【{}】点击「{}」排序后未在 8 秒内收到新列表响应（{}），检查页面状态",
                            keyword, label, clickErr.getMessage());
                }
                if (sortResp != null) {
                    responseSeen = true;
                    httpOk = isSuccessfulHttpResponse(sortResp);
                    if (httpOk) {
                        try {
                            sortBody = sortResp.text();
                        } catch (SecurityVerifyPausedException e) {
                            throw e;
                        } catch (Throwable ignore) {}
                    }
                }
            }

            if (responseSeen) {
                boolean payloadOk = false;
                if (httpOk && sortBody != null) {
                    try {
                        inspectBossApiResponseAuthStatus(sortBody, "latest-sort");
                        warnIfSecurityCheck(keyword);
                        payloadOk = collectListCardSnapshots(sortBody, listSnapshotsByEncryptId);
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (Throwable ignore) {}
                }
                if (httpOk && payloadOk) {
                    PlaywrightUtil.sleep(1);
                    warnIfSecurityCheck(keyword);
                    log.info("【{}】已切换为「{}」排序并完成列表刷新", keyword, label);
                    if (progressCallback != null) {
                        progressCallback.accept("【" + keyword + "】已切换为「" + label + "」排序", null, null);
                    }
                    return true;
                }
                if (listSnapshotsByEncryptId != null && listSnapshotsByEncryptId.isEmpty() && !backupSnapshots.isEmpty()) {
                    listSnapshotsByEncryptId.putAll(backupSnapshots);
                }
                if (events != null && backupEvents.get() != null) {
                    ListBodies restore = backupEvents.get();
                    browserAction(() -> events.swapBuffers(restore));
                }
                warnIfSecurityCheck(keyword);
                log.warn("【{}】点击「{}」排序后列表接口刷新失败（status={}），已恢复旧快照并回退默认推荐排序",
                        keyword, label, sortResp != null ? safeResponseStatus(sortResp) : (httpOk ? 200 : failedHttpStatus));
                if (progressCallback != null) {
                    progressCallback.accept("【" + keyword + "】切换「最新」排序刷新失败，已回退默认推荐排序", null, null);
                }
                return false;
            }

            warnIfSecurityCheck(keyword);
            // 若接口路径不同但按钮已切换为激活态，也视为成功
            try {
                Object afterRaw = browserRead(() -> page.evaluate(LATEST_SORT_PROBE_SCRIPT));
                JSONObject afterProbe = new JSONObject(String.valueOf(afterRaw));
                if ("ALREADY_ACTIVE".equals(afterProbe.optString("status"))) {
                    PlaywrightUtil.sleep(1);
                    warnIfSecurityCheck(keyword);
                    log.info("【{}】「{}」排序按钮已激活，按最新排序继续扫描", keyword, label);
                    if (progressCallback != null) {
                        progressCallback.accept("【" + keyword + "】已切换为「" + label + "」排序", null, null);
                    }
                    return true;
                }
            } catch (CancellationException | SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable ignore) {}

            if (listSnapshotsByEncryptId != null && listSnapshotsByEncryptId.isEmpty() && !backupSnapshots.isEmpty()) {
                listSnapshotsByEncryptId.putAll(backupSnapshots);
            }
            if (events != null && backupEvents.get() != null) {
                ListBodies restore = backupEvents.get();
                browserAction(() -> events.swapBuffers(restore));
            }
            log.info("【{}】未能确认切换到「{}」排序，已自动回退默认推荐排序", keyword, label);
            if (progressCallback != null) {
                progressCallback.accept("【" + keyword + "】未能确认切换「最新」排序，已回退默认推荐排序", null, null);
            }
            return false;
        } catch (CancellationException | SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable e) {
            log.warn("【{}】尝试切换「最新」排序异常，已自动回退默认推荐排序：{}", keyword, e.getMessage());
            return false;
        } finally {
            try {
                if (readSteps != null) {
                    readSteps.cleanup(() -> {
                        if (!page.isClosed()) {
                            page.evaluate("() => document.querySelectorAll('[data-zeqi-latest-sort-target]').forEach(el => el.removeAttribute('data-zeqi-latest-sort-target'))");
                        }
                    });
                } else {
                    page.evaluate("() => document.querySelectorAll('[data-zeqi-latest-sort-target]').forEach(el => el.removeAttribute('data-zeqi-latest-sort-target'))");
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable ignore) {}
        }
    }

    /**
     * 在 Boss 首页搜索框里做一次真实的 UI 搜索。
     *
     * @return 是否成功落到岗位列表页
     */
    private boolean searchFromHomePage(String keyword) {
        try {
            String current = page.url();
            if (current == null || !current.startsWith(BOSS_HOME_URL) || current.contains("/web/geek/")) {
                navigateTo(BOSS_HOME_URL);
            }
            // 首页落地后还会自己跳一次（/shanghai/?seoRefer=index 之类），
            // 不等它跳完就找搜索框，会卡在 "waiting for navigation to finish" 直到超时
            waitForPageSettled();

            Locator input = page.locator(HOME_SEARCH_INPUT).first();
            input.waitFor(new Locator.WaitForOptions().setTimeout(10_000));
            input.click();
            input.fill("");
            // 逐字输入，模拟真人打字节奏；一次性 fill 在输入行为层面太干净了
            input.pressSequentially(keyword, new Locator.PressSequentiallyOptions().setDelay(140));
            PlaywrightUtil.sleep(1);

            Locator searchBtn = page.locator(HOME_SEARCH_BUTTON).first();
            if (searchBtn.count() > 0) {
                searchBtn.click();
            } else {
                input.press("Enter");
            }
            // 表单提交是当前标签页跳转；若 Boss 改成新开标签页，这里会超时并退回直接跳转
            page.waitForURL("**/web/geek/jobs**", new Page.WaitForURLOptions().setTimeout(15_000));
            log.info("【{}】已通过首页搜索框进入岗位列表：{}", keyword, page.url());
            return true;
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("【{}】首页UI搜索失败，退回直接跳转：{}", keyword, e.getMessage());
            return false;
        }
    }

    /**
     * UI 搜索落地后，判断还需不需要用 URL 把筛选条件补上。
     */
    private boolean needsUrlFilters(String targetUrl, String cityCode) {
        String landed = page.url();
        if (landed == null) {
            return true;
        }
        // 首页搜索用的是首页当前城市，不一定等于配置里的城市
        if (cityCode != null && !cityCode.isEmpty() && !landed.contains("city=" + cityCode)) {
            return true;
        }
        // 除 city/query 外还有别的筛选项（薪资、经验、学历……），UI 搜索带不上
        int queryStart = targetUrl.indexOf('?');
        if (queryStart < 0) {
            return false;
        }
        for (String param : targetUrl.substring(queryStart + 1).split("&")) {
            int eq = param.indexOf('=');
            String name = eq < 0 ? param : param.substring(0, eq);
            String value = eq < 0 ? "" : param.substring(eq + 1);
            if (value.isEmpty() || "city".equals(name) || "query".equals(name)) {
                continue;
            }
            return true;
        }
        return false;
    }

    private void navigateToJobList(String url) {
        navigateTo(url);
    }

    /**
     * 导航并重试一次。
     * <p>
     * Boss 页面自己会做客户端跳转，撞上时 Playwright 报 net::ERR_ABORTED；
     * 这类失败重试一次基本就过了，不该让整个投递任务因此中止。
     */
    private void navigateTo(String url) {
        // Boss 的 SPA 在网络不佳或被限流时，15 秒常常不够，之前实测连着两次都超时
        Page.NavigateOptions options = new Page.NavigateOptions()
                .setWaitUntil(com.microsoft.playwright.options.WaitUntilState.DOMCONTENTLOADED)
                .setTimeout(45_000);
        try {
            if (readSteps != null) readSteps.navigate(page, url);
            else browserAction(() -> page.navigate(url, options));
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception first) {
            // 导航期间页面自己又跳了一次时，Playwright 会抛 "Object doesn't exist: request@/frame@"，
            // 但页面其实已经到位了。先看落地 URL，别白白重试一遍。
            if (landedOn(url)) {
                log.debug("导航报了失效对象异常但页面已到位，忽略：{}", first.getMessage());
                settleAfterNavigation();
                return;
            }
            log.warn("导航失败，1秒后重试一次：{} | {}", url, first.getMessage());
            PlaywrightUtil.sleep(1);
            try {
                if (readSteps != null) readSteps.navigate(page, url);
                else browserAction(() -> page.navigate(url, options));
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception second) {
                if (!landedOn(url)) {
                    throw second;
                }
                log.debug("重试同样报失效对象异常但页面已到位，忽略：{}", second.getMessage());
            }
        }
        settleAfterNavigation();
    }

    /**
     * 判断页面是否已经落在目标地址上（只比较路径，查询参数会被 Boss 改写）。
     */
    private boolean landedOn(String targetUrl) {
        try {
            String current = browserRead(() -> page.url());
            if (current == null) {
                return false;
            }
            String targetPath = targetUrl.split("\\?")[0];
            return current.startsWith(targetPath);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 等页面真正稳定下来再继续。
     * <p>
     * DOMCONTENTLOADED 返回之后 Boss 还会自己做客户端跳转，此时 frame 被替换，
     * 后续任何 locator 调用都会报 "Object doesn't exist: frame@..."。
     */
    private void settleAfterNavigation() {
        waitForPageSettled();
    }

    /**
     * 等页面进入 domcontentloaded，最多等 {@value #LOAD_STATE_TIMEOUT} 毫秒。
     * <p>
     * 两个坑都踩过了：
     * 一是不能等 LOAD/NETWORKIDLE —— Boss 是 SPA + WebSocket 长连接，这两个状态可能永远不到；
     * 二是必须显式给超时 —— 不给超时就是无限期挂起，而"卡住"不是异常，
     * 外面包 try/catch 完全没用（实测把线程挂了两分钟以上还在等）。
     */
    private void waitForPageSettled() {
        if (readSteps != null) {
            // 分步导航本身已等待 DOMContentLoaded。预留 SPA 跳转的稳定时间，不在控制线程再等一次。
            PlaywrightUtil.sleep(2);
            return;
        }
        try {
            browserAction(() -> page.waitForLoadState(com.microsoft.playwright.options.LoadState.DOMCONTENTLOADED,
                    new Page.WaitForLoadStateOptions().setTimeout(LOAD_STATE_TIMEOUT)));
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception ignore) {
            // 等不到就算了，后面的 locator 调用自己有超时
        }
        PlaywrightUtil.sleep(2);
    }

    /**
     * 判断是不是 Playwright 的"对象已失效"异常。
     * <p>
     * 页面频繁增删 frame 时，Playwright Java 在派发事件时会引用到已经销毁的对象，
     * 抛 "Object doesn't exist: frame@..."。这个异常和当时在飞的那个调用没有因果关系，
     * 连接本身仍然可用，重试即可。
     */
    private static boolean isStaleObjectError(Throwable e) {
        String message = e.getMessage();
        if (message == null) {
            return false;
        }
        // 两类都是"页面在动"导致的瞬时异常，跟调用本身没有因果关系，重试就好：
        // - Object doesn't exist: frame@/request@  事件派发时引用到已销毁的对象
        // - Execution context was destroyed         求值期间页面发生了导航
        return message.contains("Object doesn't exist")
                || message.contains("Execution context was destroyed");
    }

    /**
     * 进入岗位列表并等列表渲染出来，整段带重试。
     * Boss 首页/列表页在登录态下会连着跳好几次，一次失败很正常。
     */
    private void openJobListWithRetry(String keyword, String targetUrl, String cityCode) {
        // 只重试一次：每次都要走导航(最长45秒×2) + 等列表(15秒×3)，
        // 试三轮的话一个关键词失败要耗掉好几分钟，界面上看着就是"卡住不动"
        RuntimeException last = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                openJobList(keyword, targetUrl, cityCode);
                waitForJobList(keyword);
                return;
            } catch (SecurityVerifyPausedException | CancellationException | com.zeqi.worker.manager.PlaywrightManager.PlaywrightStalledException e) {
                throw e;
            } catch (RuntimeException e) {
                warnIfSecurityCheck(keyword);
                last = e;
                log.warn("【{}】进入岗位列表失败（第{}/2次）：{}", keyword, attempt,
                        e.getMessage() == null ? e.toString() : e.getMessage().split("\n")[0]);
                if (attempt < 2) {
                    PlaywrightUtil.sleep(3);
                }
            }
        }
        throw last;
    }

    /**
     * 统计当前列表里的岗位卡片数量，对失效对象异常做重试。
     */
    private int countJobCards() {
        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                return browserRead(() -> page.locator(JOB_LIST_SELECTOR).count());
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception e) {
                if (!isStaleObjectError(e) || attempt == 3) {
                    if (isStaleObjectError(e)) {
                        log.warn("统计岗位数量始终失败，按 0 处理：{}", e.getMessage());
                        return 0;
                    }
                    throw e;
                }
                PlaywrightUtil.sleep(1);
            }
        }
        return 0;
    }

    /**
     * 等待岗位列表容器出现，带重试。
     * 页面在这期间可能还在跳转，一次失败不代表真的没有列表。
     */
    private void waitForJobList(String keyword) {
        // Boss 改版频繁，推荐页和搜索结果页的容器类名不一样。
        // 用逗号把候选选择器拼成一个，让 Playwright 一次性等"任意一个先出现"，
        // 不要逐个 8 秒串行试 —— 那样一轮就要 48 秒，页面正常时也慢得像卡死。
        String containers = String.join(", ",
                "ul.rec-job-list",
                "ul.job-list-box",
                ".job-list-box",
                ".search-job-result",
                "li.job-card-box",
                "li.job-card-wrapper");

        for (int attempt = 1; attempt <= 3; attempt++) {
            try {
                if (readSteps == null) {
                    page.waitForSelector(containers, new Page.WaitForSelectorOptions().setTimeout(15_000));
                } else {
                    long deadline = System.nanoTime() + Duration.ofSeconds(15).toNanos();
                    while (!browserRead(() -> page.locator(containers).first().isVisible())) {
                        warnIfSecurityCheck(keyword);
                        if (System.nanoTime() >= deadline) throw new IllegalStateException("等待岗位列表超时");
                        PlaywrightUtil.sleepMs(100);
                    }
                }
                warnIfSecurityCheck(keyword);
                log.info("岗位列表容器已出现（第{}次尝试）", attempt);
                return;
            } catch (SecurityVerifyPausedException | CancellationException | com.zeqi.worker.manager.PlaywrightManager.PlaywrightStalledException e) {
                throw e;
            } catch (Exception e) {
                warnIfSecurityCheck(keyword);
                log.warn("等待岗位列表失败（第{}/3次），当前页面: {}", attempt, safeUrl());
                settleAfterNavigation();
            }
        }
        browserAction(this::dumpListPageStructure);
        throw new IllegalStateException("岗位列表始终未出现，当前页面: " + safeUrl());
    }

    private String safeUrl() {
        try {
            return browserRead(() -> page.url());
        } catch (CancellationException | com.zeqi.worker.manager.PlaywrightManager.PlaywrightStalledException e) {
            throw e;
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            return "(取不到URL)";
        }
    }

    /**
     * 列表容器一个都没命中时，把页面上的候选列表结构打出来，方便修选择器。
     */
    private void dumpListPageStructure() {
        if (diagnosticsService == null || !diagnosticsService.isDetailedEnabled()) return;
        try {
            String curUrl = safePageUrl(page);
            if (curUrl.isBlank()
                    || curUrl.toLowerCase(Locale.ROOT).startsWith("chrome-error://")
                    || isSecurityVerifyUrl(curUrl)
                    || isBossLoginRedirectUrl(curUrl)) {
                return;
            }
            Object info = page.evaluate("""
                    () => {
                      const uls = Array.from(document.querySelectorAll('ul,div'))
                        .filter(el => el.className && typeof el.className === 'string'
                                   && /job|list|rec/i.test(el.className))
                        .slice(0, 15)
                        .map(el => el.tagName.toLowerCase() + '.' + el.className.trim().replace(/\\s+/g, '.')
                                 + ' (children=' + el.childElementCount + ')');
                      return { candidates: uls };
                    }""");
            log.warn("列表页结构快照: {}", info);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception e) {
            log.warn("抓取列表页结构失败: {}", e.getMessage());
        }
    }

    /**
     * 落地后检查是否被弹到风控/验证页或登录失效页，区分安全验证与登录过期。
     */
    private void warnIfSecurityCheck(String keyword) {
        String url = safeUrl();
        if (isSecurityVerifyUrl(url)) {
            log.warn("【{}】进入岗位列表时被跳转到验证页：{}", keyword, url);
            if (progressCallback != null) {
                progressCallback.accept("触发Boss安全校验，请手动完成验证", 0, 0);
            }
            waitForSliderVerify(page);
            url = safeUrl();
        }
        if (hitLoginExpired || isBossLoginRedirectUrl(url)) {
            hitLoginExpired = true;
            persistActiveCursorCheckpoint();
            log.warn("【{}】检测到 Boss 登录态失效（当前页={}），中止本轮扫描", keyword, url);
            throw new LoginExpiredException("Boss 直聘登录态已失效，请重新扫码登录");
        }
    }

    public static boolean isBossLoginRedirectUrl(String url) {
        if (url == null || url.isBlank() || isSecurityVerifyUrl(url)) {
            return false;
        }
        String pathOnly = url.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
        return pathOnly.contains("zhipin.com")
                && (pathOnly.contains("/web/user/") || pathOnly.contains("/web/passport/zp/login"));
    }

    public static boolean isBossApiLoginExpiredMessage(int code, String message) {
        if (code == 0 || message == null || message.isBlank()) {
            return false;
        }
        String msg = message.trim();
        return msg.contains("请先登录") || msg.contains("未登录")
                || msg.contains("登录失效") || msg.contains("登录已失效")
                || msg.contains("重新登录") || msg.contains("登录过期");
    }

    private void inspectBossApiResponseAuthStatus(String body, String apiPath) {
        if (body == null || body.isBlank() || !body.trim().startsWith("{")) {
            return;
        }
        try {
            org.json.JSONObject root = new org.json.JSONObject(body);
            if (!root.has("code")) return;
            int code = root.optInt("code", 0);
            if (code == 0) return;
            String msg = root.optString("message", root.optString("msg", ""));
            if (isBossApiLoginExpiredMessage(code, msg)) {
                hitLoginExpired = true;
                log.warn("Boss 接口返回登录失效信号: path={}, code={}, message={}",
                        apiPath != null ? apiPath.split("[?#]", 2)[0] : "", code, msg);
            } else {
                log.debug("Boss 接口返回非 0 状态: path={}, code={}, message={}",
                        apiPath != null ? apiPath.split("[?#]", 2)[0] : "", code, msg);
            }
        } catch (Throwable ignored) {}
    }

    /**
     * 备注：目前Boss无法通过新标签页打开立即沟通按钮，所以只能点击更多详情，然后从更多详情里打开聊天按钮
     */
    @SneakyThrows
    private boolean resumeSubmission(String keyword, Job job, BossJobDataEntity observedJob) {
        // 若收到停止指令，直接短路返回
        if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
            log.info("停止指令已触发，跳过投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }
        // 调试模式：仅遍历不投递
        if (Boolean.TRUE.equals(config.getDebugger())) {
            log.info("调试模式：仅遍历岗位，不投递 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
            return false;
        }

        // 1. 查找"查看更多信息"按钮（必须存在且新开页）
        Locator moreInfoBtn = page.locator("a.more-job-btn");
        if (moreInfoBtn.count() == 0) {
            log.warn("未找到\"查看更多信息\"按钮，跳过...");
            return false;
        }
        // 强制用js新开tab
        String href = moreInfoBtn.first().getAttribute("href");
        if (href == null || !href.startsWith("/job_detail/")) {
            log.warn("未获取到岗位详情链接，跳过...");
            return false;
        }
        String detailUrl = "https://www.zhipin.com" + href;
        String encryptId = extractEncryptId(detailUrl);
        if (observedJob != null && !Objects.equals(encryptId, observedJob.getEncryptId())) {
            log.warn("详情链接与采集岗位不一致，跳过打招呼");
            return false;
        }
        String encryptUserId = observedJob != null ? observedJob.getEncryptUserId()
                : encryptId != null ? encryptIdToUserId.get(encryptId) : null;
        warnIfSecurityCheck(keyword);
        SingleDeliverResult delivery = submitByDetailUrl(detailUrl, keyword, job, encryptId, encryptUserId,
                null, null, null, null, observedJob != null ? observedJob.getId() : null, activeTrackId, null,
                observedJob, true, false);
        if (delivery.block().loginExpired()) {
            hitLoginExpired = true;
            warnIfSecurityCheck(keyword);
        }
        if (delivery.success() && observedJob != null && observedJob.getId() != null) {
            deliveredImageOutcomes.put(
                    observedJob.getId(),
                    delivery.imageResumeOutcome() != null ? delivery.imageResumeOutcome() : ImageResumeOutcome.NOT_REQUESTED
            );
        }
        return delivery.success();
    }

    /** 打开岗位详情页并执行一次打招呼、可选配图发送和状态落库。 */
    @SneakyThrows
    private SingleDeliverResult submitByDetailUrl(
            String detailUrl,
            String keyword,
            Job job,
            String encryptId,
            String encryptUserId,
            String customGreeting,
            Boolean sendImgResumeOverride,
            Boolean allowRepeatChatOverride,
            Long resumeIdOverride,
            Long jobId,
            Long trackIdOverride,
            PreviewSelection expectedResume,
            BossJobDataEntity guardSourceEntity,
            boolean enforceAutoGreetGuard,
            boolean enforceBatchBlacklistGuard
    ) {
        BossJobDataEntity guardCandidate = (enforceAutoGreetGuard || enforceBatchBlacklistGuard)
                ? copyBossEntityForDetailCheck(guardSourceEntity, job) : null;
        String trimmedCustomGreeting = (customGreeting != null && !customGreeting.isBlank()) ? customGreeting.trim() : null;
        boolean effectiveAllowRepeatChat = resolveEffectiveFlag(allowRepeatChatOverride, config != null ? config.getAllowRepeatChat() : Boolean.FALSE);
        boolean effectiveSendImgResume = resolveEffectiveFlag(sendImgResumeOverride, config != null ? config.getSendImgResume() : Boolean.FALSE);
        // 统一解析本次投递的不可变简历快照（线程隔离，支持单次显式覆盖、求职岗位绑定与平台默认）
        ResumeResolutionService.ResolvedResumeSnapshot resumeSnapshot =
                resolveDeliveryResumeSnapshot(resumeIdOverride, jobId, activeTrackId != null || jobId == null ? keyword : null,
                        job != null ? job.getJobName() : null, trackIdOverride);
        byte[] confirmedImage = null;
        if (expectedResume != null) {
            if (resumeSnapshot == null) throw new IllegalArgumentException("简历预览已失效，请重新确认");
            confirmedImage = resumeSnapshot.confirmPreview(expectedResume, effectiveSendImgResume);
        }
        if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
            return NOT_SENT;
        }
        // 2. 在新窗口打开详情页
        Page detailPage = openWorkPage();
        AtomicBoolean detailJsonClosed = new AtomicBoolean(false);
        try {
            detailPage.onResponse(resp -> {
                try {
                    if (resp == null || resp.status() != 200) return;
                    String url = resp.url();
                    if (url != null && url.contains("/wapi/zpgeek/job/detail.json")) {
                        String body = resp.text();
                        if (matchesBossDetailJsonExpectedEncryptId(body, encryptId) && isBossDetailJsonClosed(body)) {
                            detailJsonClosed.set(true);
                        }
                        if (guardCandidate != null) {
                            mergeBossDetailJsonIntoEntity(body, guardCandidate, encryptId);
                        }
                    }
                } catch (Throwable ignored) {}
            });
        } catch (Throwable ignored) {}
        String deliverStage = "detail_navigate";
        long deliverStartNs = System.nanoTime();
        try (BossChatNavigator navigator = new BossChatNavigator(detailPage);
             BossChatWsTracker wsTracker = effectiveSendImgResume
                     ? new BossChatWsTracker(diagnosticsService != null && diagnosticsService.isDetailedEnabled())
                     : null) {
            if (wsTracker != null) {
                wsTracker.attachPage(detailPage);
                navigator.setPopupCreatedObserver(wsTracker::attachPage);
            }
            if (hitLoginExpired) return blockedDelivery(DeliveryBlock.LOGIN_REQUIRED, false);
            detailPage.navigate(detailUrl);
            PlaywrightUtil.sleep(1);
            DeliveryBlock block = detectDeliveryBlock(detailPage);
            if (block != DeliveryBlock.NONE) return blockedDelivery(block, false, navigator, detailPage);
            if (detailJsonClosed.get() || detectClosedJob(detailPage)) {
                return markJobClosedAndSkip(jobId, detailPage, job);
            }

            // 3. 根据开关（或本次手动确认覆盖项）决定是否允许对已沟通过的Boss再次发送消息
            deliverStage = "find_chat_btn";
            Locator chatBtn = detailPage.locator("a.btn-startchat, a.op-btn-chat");
            Locator chosenChatBtn = null;
            boolean foundChatBtn = false;
            boolean repeatChat = false;
            String repeatMessage = null;
            for (int i = 0; i < 5; i++) {
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    log.info("停止指令已触发，结束查找聊天按钮 | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return NOT_SENT;
                }
                if (detailJsonClosed.get()) {
                    return markJobClosedAndSkip(jobId, detailPage, job);
                }
                Locator visibleChat = findVisibleChatButton(detailPage);
                Locator candidateBtn = visibleChat != null
                        ? visibleChat
                        : (chatBtn != null && chatBtn.count() > 0 ? chatBtn.first() : null);
                if (candidateBtn != null) {
                    String buttonText = candidateBtn.textContent();
                    if (isClosedJobText(buttonText) && (visibleChat != null || isLocatorVisibleSafely(candidateBtn))) {
                        return markJobClosedAndSkip(jobId, detailPage, job);
                    }
                    if (buttonText != null && buttonText.contains("继续沟通")
                            && !effectiveAllowRepeatChat) {
                        log.info("已关闭重复沟通，跳过已沟通Boss | 公司：{} | 岗位：{}", job.getCompanyName(), job.getJobName());
                        try { detailPage.close(); } catch (Exception ignore) {}
                        return new SingleDeliverResult(false, false, DeliveryBlock.NONE,
                                "该 Boss 已沟通过，未开启「遇继续沟通仍发送」，本次已跳过", true, false,
                                ImageResumeOutcome.NOT_REQUESTED);
                    }
                    if (buttonText != null && (buttonText.contains("立即沟通")
                            || (buttonText.contains("继续沟通") && effectiveAllowRepeatChat))) {
                        foundChatBtn = true;
                        chosenChatBtn = candidateBtn;
                        repeatChat = buttonText.contains("继续沟通");
                        break;
                    }
                }
                PlaywrightUtil.sleep(1);
            }
            if (!foundChatBtn) {
                block = detectDeliveryBlock(detailPage);
                if (block != DeliveryBlock.NONE) return blockedDelivery(block, false, navigator, detailPage);
                if (detailJsonClosed.get() || detectClosedJob(detailPage)) {
                    return markJobClosedAndSkip(jobId, detailPage, job);
                }
                log.warn("未找到可用的沟通按钮，跳过岗位: {}", job.getJobName());
                recordBossPreChatFailureDiag(deliverStage, "no_chat_btn", null, deliverStartNs, detailPage);
                try { detailPage.close(); } catch (Exception ignore) {}
                return NOT_SENT;
            }
            if (repeatChat && trimmedCustomGreeting == null) {
                repeatMessage = config.randomRepeatChatMessage();
                if (repeatMessage == null) {
                    log.info("重复沟通消息列表为空，跳过岗位：{}", job.getJobName());
                    try { detailPage.close(); } catch (Exception ignore) {}
                    return NOT_SENT;
                }
            }
            if (guardCandidate != null) {
                if (guardCandidate.getJobDescription() == null || guardCandidate.getJobDescription().isBlank()) {
                    try {
                        Locator jdSec = detailPage.locator("div.job-sec-text").first();
                        if (jdSec.count() > 0) {
                            String domJd = jdSec.textContent();
                            if (domJd != null && !domJd.isBlank()) {
                                guardCandidate.setJobDescription(domJd.trim());
                            }
                        }
                    } catch (Throwable ignored) {}
                }
                if (enforceAutoGreetGuard) {
                    List<String> lateBlocks = recheckAutoGreetBlocksBeforeClick(guardCandidate);
                    if (!lateBlocks.isEmpty()) {
                        log.info("Boss 自动打招呼临门跳过（{}） | 公司：{} | 岗位：{}",
                                String.join("；", lateBlocks), job.getCompanyName(), job.getJobName());
                        try { detailPage.close(); } catch (Exception ignore) {}
                        return NOT_SENT;
                    }
                } else if (enforceBatchBlacklistGuard) {
                    SingleDeliverResult blacklisted = checkBatchGlobalBlacklistBeforeDeliver(guardCandidate);
                    if (blacklisted != null) {
                        log.info("Boss 批量打招呼补抓详情后跳过（{}） | 公司：{} | 岗位：{}",
                                blacklisted.message(), job.getCompanyName(), job.getJobName());
                        try { detailPage.close(); } catch (Exception ignore) {}
                        return blacklisted;
                    }
                }
            }
            deliverStage = "open_chat";
            final Page originDetailPage = detailPage;
            final long[] lastPostClickClosedCheckNs = { System.nanoTime() };
            final AtomicBoolean closedDetectedDuringOpen = new AtomicBoolean(false);
            BossChatNavigator.Chat chat = navigator.open(chosenChatBtn != null ? chosenChatBtn : chatBtn.first(),
                    repeatChat, effectiveAllowRepeatChat,
                    () -> {
                        if (hitLoginExpired || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                            return true;
                        }
                        if (detailJsonClosed.get()) {
                            closedDetectedDuringOpen.set(true);
                            return true;
                        }
                        long nowNs = System.nanoTime();
                        if (nowNs - lastPostClickClosedCheckNs[0] >= 300_000_000L) {
                            lastPostClickClosedCheckNs[0] = nowNs;
                            if (detectClosedJob(originDetailPage)) {
                                closedDetectedDuringOpen.set(true);
                                return true;
                            }
                            for (Page popup : navigator.openedPopups()) {
                                if (detectClosedJob(popup)) {
                                    closedDetectedDuringOpen.set(true);
                                    return true;
                                }
                            }
                        }
                        return false;
                    },
                    20_000);
            if (chat == null) {
                block = detectDeliveryBlock(detailPage);
                if (block != DeliveryBlock.NONE) return blockedDelivery(block, false, navigator, detailPage);
                for (Page popup : navigator.openedPopups()) {
                    block = detectDeliveryBlock(popup);
                    if (block != DeliveryBlock.NONE) return blockedDelivery(block, false, navigator, popup);
                }
                if (closedDetectedDuringOpen.get() || detailJsonClosed.get() || detectClosedJob(detailPage)) {
                    return markJobClosedAndSkip(jobId, detailPage, job);
                }
                for (Page popup : navigator.openedPopups()) {
                    if (detectClosedJob(popup)) {
                        return markJobClosedAndSkip(jobId, detailPage, job);
                    }
                }
                recordBossPreChatFailureDiag(deliverStage, "chat_open_null", null, deliverStartNs, detailPage);
                return NOT_SENT;
            }
            deliverStage = "send_greeting";
            detailPage = chat.page();
            block = detectDeliveryBlock(detailPage);
            if (block != DeliveryBlock.NONE) return blockedDelivery(block, false, navigator, detailPage);
            repeatChat = chat.repeat();
            if (repeatChat && trimmedCustomGreeting == null && repeatMessage == null) {
                repeatMessage = config.randomRepeatChatMessage();
                if (repeatMessage == null) {
                    log.info("重复沟通消息列表为空，跳过岗位：{}", job.getJobName());
                    return NOT_SENT;
                }
            }
            Locator inputLocator = chat.input();

            // 5. 解析最终招呼语：优先使用用户审阅后的定制开场白（跳过二次 AI 生成），否则使用本次解析的简历快照生成
            String effectiveFallbackSayHi = resumeSnapshot != null && resumeSnapshot.directGreetingText() != null
                    ? resumeSnapshot.directGreetingText() : config.getSayHi();
            DeliveryGreetingDecision greetingDecision = resolveDeliveryGreeting(
                    repeatChat,
                    repeatMessage,
                    trimmedCustomGreeting,
                    Boolean.TRUE.equals(config.getEnableAI()) && job.getJobInfo() != null && !job.getJobInfo().isEmpty(),
                    () -> generateAiMessage(keyword, job.getJobName(), job.getJobInfo(), resumeSnapshot, effectiveFallbackSayHi),
                    effectiveFallbackSayHi
            );
            if (greetingDecision.skipCurrentJob()) {
                log.info("AI返回false，跳过当前岗位投递 | 公司：{} | 岗位：{}",
                        job.getCompanyName(), job.getJobName());
                if (progressCallback != null) {
                    progressCallback.accept("AI判断不匹配，跳过当前岗位：" + job.getJobName(), 0, 0);
                }
                try { detailPage.close(); } catch (Exception ignore) {}
                return NOT_SENT;
            }
            String message = greetingDecision.message();

            if (message == null || message.isBlank()
                    || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                return NOT_SENT;
            }
            if (hitLoginExpired) return blockedDelivery(DeliveryBlock.LOGIN_REQUIRED, false);
            // 6. 输入打招呼语
            Locator input = inputLocator.first();
            input.click();
            Object tagObj = input.evaluate("el => el.tagName.toLowerCase()");
            if (hitLoginExpired) return blockedDelivery(DeliveryBlock.LOGIN_REQUIRED, false);
            if (tagObj instanceof String && ((String) tagObj).equals("textarea")) {
                input.fill(message);
            } else {
                input.evaluate("(el, msg) => { el.innerText = msg; el.dispatchEvent(new Event('input')); }", message);
            }

            // 7. 点击发送按钮（div.send-message 或 button.btn-send）
            Locator sendText = detailPage.locator("div.send-message, button[type='send'].btn-send, button.btn-send");
            boolean sendSuccess = false;
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) return NOT_SENT;
            if (sendText.count() > 0) {
                block = detectDeliveryBlock(detailPage);
                if (block != DeliveryBlock.NONE) return blockedDelivery(block, false, navigator, detailPage);
                if (hitLoginExpired) return blockedDelivery(DeliveryBlock.LOGIN_REQUIRED, false);
                var baseline = ownTextReceipt(detailPage, message);
                if (baseline == null) {
                    try { detailPage.close(); } catch (Exception ignored) {}
                    return new SingleDeliverResult(false, false, DeliveryBlock.NONE,
                            "聊天页面暂时无法核对，未发送", true, false, ImageResumeOutcome.NOT_REQUESTED);
                }
                if (guardCandidate != null) {
                    if (enforceAutoGreetGuard) {
                        List<String> finalBlocks = recheckAutoGreetBlocksBeforeClick(guardCandidate);
                        if (!finalBlocks.isEmpty()) {
                            log.info("Boss 自动打招呼发送前跳过（{}） | 公司：{} | 岗位：{}",
                                    String.join("；", finalBlocks), job.getCompanyName(), job.getJobName());
                            return NOT_SENT;
                        }
                    } else if (enforceBatchBlacklistGuard) {
                        SingleDeliverResult preSendBlocked = checkBatchGlobalBlacklistBeforeDeliver(guardCandidate);
                        if (preSendBlocked != null) {
                            log.info("Boss 批量打招呼发送前黑名单变更跳过（{}） | 公司：{} | 岗位：{}",
                                    preSendBlocked.message(), job.getCompanyName(), job.getJobName());
                            return preSendBlocked;
                        }
                    }
                }
                try {
                    if (DeliveryAttempt.submissionFrozen()) return NOT_SENT;
                    DeliveryAttempt.submit("正在发送招呼语");
                    sendText.first().click();
                    DeliveryAttempt.receipt();
                    detailPage.waitForTimeout(1_000);
                } catch (PlaywrightException error) {
                    block = detectDeliveryBlock(detailPage);
                    if (block != DeliveryBlock.NONE) return blockedDelivery(block, true, navigator, detailPage);
                    preservePageForUserAction(navigator, detailPage);
                    return new SingleDeliverResult(false, true, DeliveryBlock.NONE, "发送后页面未能完成检查，请到 Boss 原页核对");
                }
                block = detectDeliveryBlock(detailPage);
                if (block != DeliveryBlock.NONE) return blockedDelivery(block, true, navigator, detailPage);
                if (!awaitTextReceipt(detailPage, message, baseline)) {
                    block = detectDeliveryBlock(detailPage);
                    if (block != DeliveryBlock.NONE) return blockedDelivery(block, true, navigator, detailPage);
                    preservePageForUserAction(navigator, detailPage);
                    return new SingleDeliverResult(false, true, DeliveryBlock.NONE,
                            "未取得本次招呼语的送达回执，请在原会话核对，未继续发送图简");
                }
                sendSuccess = true;
            } else {
                log.warn("未找到发送按钮，自动跳过！岗位：{}", job.getJobName());
            }

            // 8. 发送图片简历（优先使用本次解析简历包自带图片简历，支持单次覆盖与未来多线程隔离）
            ImageResumeOutcome imageOutcome = ImageResumeOutcome.NOT_REQUESTED;
            if (sendSuccess && effectiveSendImgResume && !hitLoginExpired
                    && (shouldStopCallback == null || !Boolean.TRUE.equals(shouldStopCallback.get()))) {
                DeliveryAttempt.imageChat();
                imageOutcome = sendImageResume(detailPage, navigator, resumeSnapshot, confirmedImage, job, wsTracker);
            }

            String imgLogLabel = switch (imageOutcome) {
                case SENT -> "已发送";
                case UNCONFIRMED -> "已提交待核对";
                case FAILED -> "发送失败";
                case NO_IMAGE_CONFIGURED -> "未配置图片";
                case NOT_REQUESTED -> "未启用";
            };
            log.info("投递完成 | 公司：{} | 岗位：{} | 薪资：{} | 招呼语：{} | 图片简历：{}", job.getCompanyName(), job.getJobName(), job.getSalary(), message, imgLogLabel);

            // 9. 关闭新打开的详情页
            try { detailPage.close(); } catch (Exception ignore) {}
            PlaywrightUtil.sleep(1);

            // 10. 更新数据库投递状态 & 成功投递加入结果
            String finalEncryptId = encryptId != null ? encryptId : extractEncryptId(detailUrl);
            String finalUserId = encryptUserId != null ? encryptUserId
                    : (finalEncryptId != null ? encryptIdToUserId.get(finalEncryptId) : null);
            if (sendSuccess) {
                if (finalEncryptId != null) {
                    try {
                        bossService.updateDeliveryStatus(finalEncryptId, finalUserId, "已投递");
                        log.info("投递成功 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}", job.getCompanyName(), job.getJobName(), finalEncryptId, finalUserId);
                    } catch (Exception e) {
                        log.warn("更新投递状态为已投递失败：{}", e.getMessage());
                    }
                } else {
                    log.debug("未能找到 encryptId 用于更新投递状态，detailUrl: {}", detailUrl);
                }
                resultList.add(job);
            } else if (finalEncryptId != null) {
                try {
                    bossService.updateDeliveryStatus(finalEncryptId, finalUserId, "投递失败");
                    log.warn("投递失败 | 公司：{} | 岗位：{} | encryptId：{} | encryptUserId：{}", job.getCompanyName(), job.getJobName(), finalEncryptId, finalUserId);
                } catch (Exception e) {
                    log.warn("更新投递状态为投递失败异常：{}", e.getMessage());
                }
            }
            return sendSuccess
                    ? new SingleDeliverResult(true, false, DeliveryBlock.NONE, null, false, false, imageOutcome)
                    : NOT_SENT;
        } catch (PlaywrightException e) {
            recordBossPreChatFailureDiag(deliverStage, "playwright_exception", e, deliverStartNs, detailPage);
            throw e;
        }
    }

    /** 只比较当前会话内本人消息的数量和状态；正文不回传、不写入日志。 */
    private record TextReceipt(String url, int count, boolean delivered) {}

    private static TextReceipt ownTextReceipt(Page page, String text) {
        try {
            Object raw = page.evaluate("""
                    message => {
                      const normalize = value => (value || '').replace(/\\s+/g, ' ').trim();
                      const root = document.querySelector('.chat-message .im-list, .chat-record, .chat-message');
                      if (!root) return {count: 0, delivered: false};
                      const own = [...root.querySelectorAll('li.message-item.item-myself')];
                      const contentOf = row => row.querySelector('.message-content, .message-text, .text');
                      const matched = own.filter(row => {
                        const node = contentOf(row);
                        if (!node) return false;
                        const copy = node.cloneNode(true);
                        copy.querySelectorAll('.message-status,.status-delivery,.read-status,.status,.message-time,.time').forEach(el => el.remove());
                        return normalize(copy.textContent) === normalize(message);
                      });
                      const last = matched.at(-1);
                      const delivered = last && last === own.at(-1) && last.getClientRects().length > 0
                        && !last.querySelector('.sending,.send-fail,.send-failed,.failed,.retry')
                        && [...last.querySelectorAll('.message-status,.status-delivery,.read-status,.status')]
                          .some(el => el.getClientRects().length > 0 && /^(已?送达|已读|已发送)$/.test(normalize(el.textContent)));
                      return {count: matched.length, delivered: !!delivered};
                    }
                    """, text);
            if (raw instanceof Map<?, ?> state && state.get("count") instanceof Number count) {
                return new TextReceipt(page.url(), count.intValue(), Boolean.TRUE.equals(state.get("delivered")));
            }
        } catch (RuntimeException ignored) { /* 页面已关闭或切换，不能推断送达。 */ }
        return null;
    }

    static boolean awaitTextReceipt(Page page, String message, TextReceipt baseline) {
        for (int check = 0; check < 12; check++) {
            var current = ownTextReceipt(page, message);
            if (current == null || !Objects.equals(current.url(), baseline.url())) return false;
            if (current.count() > baseline.count() && current.delivered()) return true;
            if (check < 11) {
                try { page.waitForTimeout(250); } catch (RuntimeException closed) { return false; }
            }
        }
        return false;
    }

    private void recordBossPreChatFailureDiag(
            String stage,
            String reason,
            Throwable error,
            long startNs,
            Page targetPage
    ) {
        if (diagnosticsService == null) return;
        try {
            long elapsedMs = Math.max(0L, (System.nanoTime() - startNs) / 1_000_000L);
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("stage", stage != null ? stage : "unknown");
            meta.put("reason", reason != null ? reason : "unknown");
            meta.put("elapsedMs", elapsedMs);
            if (error != null) {
                meta.put("errorType", error.getClass().getSimpleName());
            }
            if (diagnosticsService.isDetailedEnabled()) {
                meta.put("pageUrlPath", sanitizePagePathForDiag(targetPage));
                meta.put("otherBossChatTabsOpen", countOtherBossChatTabs(targetPage));
            }
            String summary = String.format("Boss 投递前置阶段未完成（stage=%s, reason=%s, elapsed=%dms）",
                    meta.get("stage"), meta.get("reason"), elapsedMs);
            diagnosticsService.record(
                    "boss",
                    com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_DELIVER_DIAG,
                    "WARN",
                    "BOSS_DELIVER_PRECHAT_FAIL",
                    summary,
                    meta
            );
        } catch (Throwable ignored) {}
    }

    static boolean isClosedJobText(String text) {
        return text != null && !text.isBlank() && CLOSED_JOB_NOTICE.matcher(text).find();
    }

    static boolean isBossDetailJsonClosed(String json) {
        if (json == null || json.isBlank()) return false;
        try {
            JSONObject root = new JSONObject(json);
            if (root.optInt("code", -1) != 0) return false;
            JSONObject jobInfo = root.optJSONObject("zpData") != null
                    ? root.optJSONObject("zpData").optJSONObject("jobInfo") : null;
            if (jobInfo == null) return false;
            return jobInfo.optInt("invalidStatus", 0) == 1 || jobInfo.optInt("jobStatus", 1) == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isLocatorVisibleSafely(Locator node) {
        try {
            return node != null && node.isVisible();
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    static boolean detectClosedJob(Page targetPage) {
        try {
            if (targetPage == null || targetPage.isClosed()) return false;
            // 1. 先检查可见的停招弹窗/提示条/404 错误页（点击“立即沟通”后才弹出的停招提示优先于背景按钮）
            Locator noticeNodes = targetPage.locator(
                    ".error-content, .toast, .dialog-wrap, .boss-dialog, .dialog-con, .boss-popup__content, "
                            + ".el-message, [role='dialog'], [role='alert']"
            );
            if (noticeNodes != null && noticeNodes.count() > 0) {
                int count = Math.min(noticeNodes.count(), 6);
                for (int i = 0; i < count; i++) {
                    Locator node = noticeNodes.nth(i);
                    if (!isLocatorVisibleSafely(node)) continue;
                    String txt = node.textContent();
                    if (isClosedJobText(txt)) {
                        return true;
                    }
                }
            }
            // 2. 检查当前岗位主区域的可见状态节点与沟通按钮；忽略 display:none 等隐藏节点，
            //    且当页面存在可见的“立即沟通 / 继续沟通”按钮时不因残留静态文案误判停招。
            Locator statusNodes = targetPage.locator(
                    ".job-status, .job-op .btn-startchat, .job-banner .status, .job-primary a.btn-startchat, "
                            + "a.btn-startchat, a.op-btn-chat"
            );
            if (statusNodes != null && statusNodes.count() > 0) {
                boolean foundVisibleClosed = false;
                boolean foundVisibleActiveChat = false;
                int count = Math.min(statusNodes.count(), 8);
                for (int i = 0; i < count; i++) {
                    Locator node = statusNodes.nth(i);
                    if (!isLocatorVisibleSafely(node)) continue;
                    String txt = node.textContent();
                    if (isClosedJobText(txt)) {
                        foundVisibleClosed = true;
                    } else if (txt != null && (txt.contains("立即沟通") || txt.contains("继续沟通"))) {
                        foundVisibleActiveChat = true;
                    }
                }
                if (foundVisibleClosed && !foundVisibleActiveChat) {
                    return true;
                }
            }
        } catch (RuntimeException error) {
            log.debug("检查 Boss 岗位停招状态失败：{}", error.getMessage());
        }
        return false;
    }

    private SingleDeliverResult markJobClosedAndSkip(Long jobId, Page detailPage, Job job) {
        boolean markedClosed = false;
        if (jobId != null && bossService != null) {
            try {
                markedClosed = bossService.markBossJobClosedWithoutTouchingUpdatedAt(jobId);
            } catch (Exception e) {
                log.warn("回写 Boss 停招状态失败 (jobId={})：{}", jobId, e.getMessage());
            }
        }
        String closedMsg = markedClosed
                ? "Boss 直聘显示该岗位已停止招聘或已下线，已自动标记为已关闭"
                : "Boss 直聘显示该岗位已停止招聘或已下线，已跳过发送（本地状态回写未完成，请稍后刷新核对）";
        log.info("{} | 公司：{} | 岗位：{}",
                markedClosed ? "Boss 岗位已停止招聘或下线，已自动标记为已关闭" : "Boss 岗位已停止招聘或下线，已跳过发送（本地状态回写未完成）",
                job != null ? job.getCompanyName() : "", job != null ? job.getJobName() : "");
        try { detailPage.close(); } catch (Exception ignore) {}
        return new SingleDeliverResult(
                false,
                false,
                DeliveryBlock.NONE,
                closedMsg,
                true,
                true,
                ImageResumeOutcome.NOT_REQUESTED
        );
    }

    static DeliveryBlock detectDeliveryBlock(Page targetPage) {
        try {
            if (targetPage == null || targetPage.isClosed()) return DeliveryBlock.NONE;
            String url = Objects.toString(targetPage.url(), "").split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            if (isSecurityVerifyUrl(url) || targetPage.locator(
                    ":is(.geetest_panel, .geetest_popup, .nc-container, [class*='verify-dialog'], iframe[src*='captcha']):visible"
            ).count() > 0) {
                return DeliveryBlock.VERIFICATION_REQUIRED;
            }
            if (url.endsWith("/web/user") || url.endsWith("/web/user/") || url.contains("/web/passport/zp/login")
                    || targetPage.locator(":is(.login-dialog, .login-modal, .login-register-dialog):visible").count() > 0) {
                return DeliveryBlock.LOGIN_REQUIRED;
            }
            Locator notices = targetPage.locator(
                    ":is([role='dialog'], [role='alert'], .greet-boss-dialog, .toast, [class*='limit-dialog'], "
                            + "[class*='dialog'], [class*='toast']):visible"
            );
            if (notices.filter(new Locator.FilterOptions().setHasText(SEND_LIMIT_NOTICE)).count() > 0) {
                return DeliveryBlock.LIMIT_REACHED;
            }
        } catch (RuntimeException error) {
            log.debug("检查 Boss 投递页面状态失败：{}", error.getMessage());
        }
        return DeliveryBlock.NONE;
    }

    private void preservePageForUserAction(BossChatNavigator navigator, Page targetPage) {
        if (targetPage == null) return;
        if (navigator != null) {
            navigator.preservePage(targetPage);
        }
        if (workPageManager != null) {
            workPageManager.detachReadOnlySubTab(targetPage);
        }
    }

    private SingleDeliverResult blockedDelivery(
            DeliveryBlock block,
            boolean attemptedSend,
            BossChatNavigator navigator,
            Page targetPage
    ) {
        SingleDeliverResult res = blockedDelivery(block, attemptedSend);
        if (res.block().riskPaused() || res.unconfirmed()) {
            preservePageForUserAction(navigator, targetPage);
        }
        return res;
    }

    private static SingleDeliverResult blockedDelivery(DeliveryBlock block, boolean attemptedSend) {
        String message = switch (block) {
            case LOGIN_REQUIRED -> "Boss 要求重新登录，请到受控浏览器核对";
            case VERIFICATION_REQUIRED -> "Boss 要求安全验证，请到受控浏览器核对";
            case LIMIT_REACHED -> "Boss 提示沟通或发送次数已达上限";
            case NONE -> "Boss 投递未成功";
        };
        boolean unconfirmed = attemptedSend && block != DeliveryBlock.LIMIT_REACHED;
        return new SingleDeliverResult(false, unconfirmed, block, message);
    }

    /**
     * 注册页面响应监听：拦截 /wapi/zpgeek/job/detail.json 请求并解析写库
     */
    private void attachJobDetailResponseListener() {
        if (page == null) return;
        page.onResponse(resp -> {
            try {
                String url = resp.url();
                if (url == null) return;
                // 仅处理 Boss 岗位详情接口（GET）
                if (url.contains("/wapi/zpgeek/job/detail.json") &&
                        "GET".equalsIgnoreCase(resp.request().method())) {
                    String body = null;
                    try {
                        body = resp.text();
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (Throwable ignore) {
                        // 某些情况下可能拿不到文本，忽略
                    }
                    if (body == null || body.isEmpty()) return;

                    // 只提取本次定位所需的标识，不落盘原始响应。

                    // 仅记录映射与原始 JSON；入库逻辑已移动到点击卡片时
                    JSONObject root = new JSONObject(body);
                    JSONObject zpData = root.optJSONObject("zpData");
                    if (zpData == null) return;
                    JSONObject jobInfo = zpData.optJSONObject("jobInfo");
                    if (jobInfo == null) return;
                    String encryptId = jobInfo.optString("encryptId", null);
                    String encryptUserId = jobInfo.optString("encryptUserId", null);
                    if (encryptId != null && encryptUserId != null) {
                        encryptIdToUserId.put(encryptId, encryptUserId);
                    }
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable e) {
                log.debug("监听岗位详情响应处理异常：{}", e.getMessage());
            }
        });
    }


    /**
     * 从详情页 URL 中提取 encrypt_id
     */
    private String extractEncryptId(String detailUrl) {
        try {
            if (detailUrl == null) return null;
            String key = "/job_detail/";
            int idx = detailUrl.indexOf(key);
            if (idx < 0) return null;
            int start = idx + key.length();
            int end = detailUrl.indexOf(".html", start);
            if (end < 0) end = detailUrl.length();
            return detailUrl.substring(start, end);
        } catch (Exception e) {
            return null;
        }
    }

    public boolean isValidString(String str) {
        return str != null && !str.isEmpty();
    }

    private ResumeResolutionService.ResolvedResumeSnapshot resolveDeliveryResumeSnapshot(
            Long explicitResumeId,
            Long jobId,
            String keyword,
            String jobName,
            Long trackIdOverride
    ) {
        if (resumeResolutionService == null) {
            if (explicitResumeId != null) throw new ResumeResolutionService.SelectedResumeMissingException();
            return null;
        }
        Long effectiveTrackId = (trackIdOverride != null && trackIdOverride > 0) ? trackIdOverride : activeTrackId;
        return resumeResolutionService.resolve(new ResumeResolutionService.ResumeContext(
                explicitResumeId, "boss", jobId, keyword, jobName,
                effectiveTrackId != null && effectiveTrackId > 0 ? String.valueOf(effectiveTrackId) : null));
    }

    private record ImageUploadTarget(Page page, Locator input, String locateStage) {}

    /**
     * 轻量级无阻塞 WebSocket 与会话列表就绪追踪器：
     * 仅统计连接数、断开数、收发帧计数与脱敏后的 WebSocket 路径结构，绝不读取消息正文或 URL 查询参数，
     * 也绝不在回调中调用任何会触发驱动 RPC 的阻塞方法。
     */
    private static final class BossChatWsTracker implements AutoCloseable {
        private static final class PageState {
            final Set<WebSocket> openSockets = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<WebSocket> attachedSockets = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<WebSocket> chatSocketsCreated = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<WebSocket> openChatSockets = Collections.newSetFromMap(new IdentityHashMap<>());
            final Map<WebSocket, Integer> chatFramesRecvBySocket = new IdentityHashMap<>();
            final List<String> wsHosts = new ArrayList<>();
            final Set<Request> friendListInFlight = Collections.newSetFromMap(new IdentityHashMap<>());
            final Set<Request> friendListCompleted = Collections.newSetFromMap(new IdentityHashMap<>());
            boolean submitted;
            int wsCreatedBefore;
            int wsCreatedAfter;
            int wsOpenAtSubmit;
            int wsClosedBefore;
            int wsClosedAfter;
            int wsErrorsBefore;
            int wsErrorsAfter;
            int framesSentBefore;
            int framesSentAfter;
            int framesRecvBefore;
            int framesRecvAfter;
            int friendListRespBefore;
            int friendListRespAfter;
            Consumer<WebSocket> wsListener;
            Consumer<Request> reqListener;
            Consumer<Response> respListener;
            Consumer<Request> doneListener;
            final Map<WebSocket, Consumer<WebSocket>> closeListeners = new IdentityHashMap<>();
            final Map<WebSocket, Consumer<String>> errListeners = new IdentityHashMap<>();
            final Map<WebSocket, Consumer<WebSocketFrame>> sentListeners = new IdentityHashMap<>();
            final Map<WebSocket, Consumer<WebSocketFrame>> recvListeners = new IdentityHashMap<>();
        }

        private final boolean captureDetailed;
        private final Map<Page, PageState> states = new IdentityHashMap<>();

        BossChatWsTracker(boolean captureDetailed) {
            this.captureDetailed = captureDetailed;
        }

        synchronized void attachPage(Page page) {
            if (page == null || page.isClosed() || states.containsKey(page)) {
                return;
            }
            PageState st = new PageState();
            st.wsListener = ws -> onWebSocketCreated(st, ws);
            st.reqListener = req -> {
                if (isFriendListRequest(req)) {
                    synchronized (BossChatWsTracker.this) {
                        if (!st.friendListCompleted.contains(req)) {
                            st.friendListInFlight.add(req);
                        }
                    }
                }
            };
            st.respListener = resp -> {
                if (resp == null) return;
                Request req = resp.request();
                if (isFriendListRequest(req)) {
                    synchronized (BossChatWsTracker.this) {
                        st.friendListCompleted.add(req);
                        st.friendListInFlight.remove(req);
                        if (st.submitted) st.friendListRespAfter++;
                        else st.friendListRespBefore++;
                    }
                }
            };
            st.doneListener = req -> {
                if (req != null) {
                    synchronized (BossChatWsTracker.this) {
                        st.friendListCompleted.add(req);
                        st.friendListInFlight.remove(req);
                    }
                }
            };
            states.put(page, st);
            try { page.onWebSocket(st.wsListener); } catch (Throwable ignored) {}
            try { page.onRequest(st.reqListener); } catch (Throwable ignored) {}
            try { page.onResponse(st.respListener); } catch (Throwable ignored) {}
            try { page.onRequestFinished(st.doneListener); } catch (Throwable ignored) {}
            try { page.onRequestFailed(st.doneListener); } catch (Throwable ignored) {}
        }

        private static boolean isFriendListRequest(Request req) {
            if (req == null) return false;
            try {
                String url = req.url();
                return url != null && url.contains("/wapi/zprelation/friend/getGeekFriendList");
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static boolean isChatWebSocket(WebSocket ws) {
            if (ws == null) return false;
            String rawUrl;
            try {
                rawUrl = ws.url();
            } catch (Throwable ignored) {
                return false;
            }
            if (rawUrl == null || rawUrl.isBlank()) {
                return false;
            }
            String urlNoQuery = rawUrl.split("[?#]", 2)[0].toLowerCase(Locale.ROOT);
            String host = extractUrlHost(urlNoQuery);
            String path = extractUrlPath(urlNoQuery);
            if (hasPathSegment(path, "chatws") || hasPathSegment(path, "chat") || hasPathSegment(path, "im")) {
                return true;
            }
            return host.endsWith("zhipin.com") && host.startsWith("ws") && hasPathSegment(path, "ws");
        }

        private static boolean hasPathSegment(String path, String segment) {
            if (path == null || path.isBlank() || segment == null || segment.isBlank()) {
                return false;
            }
            String normalized = path.startsWith("/") ? path : ("/" + path);
            if (!normalized.endsWith("/")) {
                normalized = normalized + "/";
            }
            return normalized.contains("/" + segment + "/");
        }

        private void onWebSocketCreated(PageState st, WebSocket ws) {
            if (ws == null) return;
            final boolean isChatWs = isChatWebSocket(ws);
            synchronized (this) {
                if (!st.attachedSockets.add(ws)) return;
                if (st.submitted) st.wsCreatedAfter++;
                else st.wsCreatedBefore++;
                boolean closedNow = false;
                try { closedNow = ws.isClosed(); } catch (Throwable ignored) {}
                if (!closedNow) {
                    st.openSockets.add(ws);
                }
                if (isChatWs) {
                    st.chatSocketsCreated.add(ws);
                    st.chatFramesRecvBySocket.putIfAbsent(ws, 0);
                    if (!closedNow) {
                        st.openChatSockets.add(ws);
                    }
                }
                if (captureDetailed && st.wsHosts.size() < 4) {
                    try {
                        String raw = Objects.toString(ws.url(), "").split("[?#]", 2)[0];
                        String host = extractUrlHost(raw);
                        String path = sanitizePathStructureForDiag(extractUrlPath(raw));
                        String entry = host + path;
                        if (!host.isBlank() && !st.wsHosts.contains(entry)) {
                            st.wsHosts.add(entry);
                        }
                    } catch (Throwable ignored) {}
                }
                Consumer<WebSocket> onClose = closed -> {
                    synchronized (BossChatWsTracker.this) {
                        st.openSockets.remove(ws);
                        st.openChatSockets.remove(ws);
                        if (st.submitted) st.wsClosedAfter++;
                        else st.wsClosedBefore++;
                    }
                };
                Consumer<String> onErr = err -> {
                    synchronized (BossChatWsTracker.this) {
                        if (st.submitted) st.wsErrorsAfter++;
                        else st.wsErrorsBefore++;
                    }
                };
                Consumer<WebSocketFrame> onSent = frame -> {
                    synchronized (BossChatWsTracker.this) {
                        if (st.submitted) st.framesSentAfter++;
                        else st.framesSentBefore++;
                    }
                };
                Consumer<WebSocketFrame> onRecv = frame -> {
                    synchronized (BossChatWsTracker.this) {
                        if (st.submitted) st.framesRecvAfter++;
                        else st.framesRecvBefore++;
                        if (isChatWs) {
                            st.chatFramesRecvBySocket.merge(ws, 1, Integer::sum);
                        }
                    }
                };
                st.closeListeners.put(ws, onClose);
                st.errListeners.put(ws, onErr);
                st.sentListeners.put(ws, onSent);
                st.recvListeners.put(ws, onRecv);
                try { ws.onClose(onClose); } catch (Throwable ignored) {}
                try { ws.onSocketError(onErr); } catch (Throwable ignored) {}
                try { ws.onFrameSent(onSent); } catch (Throwable ignored) {}
                try { ws.onFrameReceived(onRecv); } catch (Throwable ignored) {}
            }
        }

        synchronized void markSubmitStart(Page page) {
            PageState st = states.get(page);
            if (st == null) return;
            pruneClosedSocketsLocked(st);
            st.wsOpenAtSubmit = st.openSockets.size();
            st.submitted = true;
        }

        private static boolean hasHealthyOpenChatWsLocked(PageState st) {
            for (WebSocket ws : st.openChatSockets) {
                if (ws == null) continue;
                boolean closed = false;
                try { closed = ws.isClosed(); } catch (Throwable ignored) {}
                if (closed) continue;
                if (st.chatFramesRecvBySocket.getOrDefault(ws, 0) > 0) {
                    return true;
                }
            }
            return false;
        }

        synchronized boolean isWaitingForInitialHandshake(Page page) {
            PageState st = states.get(page);
            if (st == null) return false;
            pruneClosedSocketsLocked(st);
            boolean chatWsConnecting = !st.chatSocketsCreated.isEmpty() && !hasHealthyOpenChatWsLocked(st);
            boolean friendListLoading = !st.friendListInFlight.isEmpty();
            return chatWsConnecting || friendListLoading;
        }

        /**
         * 按当前存活聊天连接独立判断是否已收到服务端帧（排除已关闭旧连接和非聊天 WS 的历史累计帧数误放行）。
         * 未创建过任何聊天 WS 的本地/模拟页返回 false，不影响离线单测。
         */
        synchronized boolean isHalfOpenDeadWs(Page page) {
            PageState st = states.get(page);
            if (st == null) return false;
            pruneClosedSocketsLocked(st);
            return !st.chatSocketsCreated.isEmpty() && !hasHealthyOpenChatWsLocked(st);
        }

        synchronized int getWsClosedAfterSubmit(Page page) {
            PageState st = states.get(page);
            return st != null ? st.wsClosedAfter : 0;
        }

        synchronized int getWsFramesSentAfterSubmit(Page page) {
            PageState st = states.get(page);
            return st != null ? st.framesSentAfter : 0;
        }

        synchronized int getWsFramesRecvAfterSubmit(Page page) {
            PageState st = states.get(page);
            return st != null ? st.framesRecvAfter : 0;
        }

        synchronized int getWsOpenCount(Page page) {
            PageState st = states.get(page);
            if (st == null) return 0;
            pruneClosedSocketsLocked(st);
            return st.openSockets.size();
        }

        synchronized Map<String, Object> snapshotDetailed(Page page) {
            Map<String, Object> out = new LinkedHashMap<>();
            PageState st = states.get(page);
            if (st == null) {
                out.put("wsCreatedBefore", 0);
                out.put("wsCreatedAfter", 0);
                out.put("wsOpenAtSubmit", 0);
                out.put("wsOpenAtEnd", 0);
                out.put("wsClosedBefore", 0);
                out.put("wsClosedAfter", 0);
                out.put("wsErrorsAfter", 0);
                out.put("wsFramesSentBefore", 0);
                out.put("wsFramesRecvBefore", 0);
                out.put("wsFramesSentAfter", 0);
                out.put("wsFramesRecvAfter", 0);
                out.put("friendListRespBefore", 0);
                out.put("friendListRespAfter", 0);
                return out;
            }
            pruneClosedSocketsLocked(st);
            out.put("wsCreatedBefore", st.wsCreatedBefore);
            out.put("wsCreatedAfter", st.wsCreatedAfter);
            out.put("wsOpenAtSubmit", st.wsOpenAtSubmit);
            out.put("wsOpenAtEnd", st.openSockets.size());
            out.put("wsClosedBefore", st.wsClosedBefore);
            out.put("wsClosedAfter", st.wsClosedAfter);
            out.put("wsErrorsBefore", st.wsErrorsBefore);
            out.put("wsErrorsAfter", st.wsErrorsAfter);
            out.put("wsFramesSentBefore", st.framesSentBefore);
            out.put("wsFramesRecvBefore", st.framesRecvBefore);
            out.put("wsFramesSentAfter", st.framesSentAfter);
            out.put("wsFramesRecvAfter", st.framesRecvAfter);
            out.put("friendListRespBefore", st.friendListRespBefore);
            out.put("friendListRespAfter", st.friendListRespAfter);
            if (!st.wsHosts.isEmpty()) {
                out.put("wsHosts", String.join(" | ", st.wsHosts));
            }
            return out;
        }

        private void pruneClosedSocketsLocked(PageState st) {
            pruneClosedSet(st.openSockets);
            pruneClosedSet(st.openChatSockets);
        }

        private static void pruneClosedSet(Set<WebSocket> sockets) {
            Iterator<WebSocket> it = sockets.iterator();
            while (it.hasNext()) {
                WebSocket ws = it.next();
                try {
                    if (ws == null || ws.isClosed()) {
                        it.remove();
                    }
                } catch (Throwable ignored) {
                    it.remove();
                }
            }
        }

        @Override
        public synchronized void close() {
            for (Map.Entry<Page, PageState> entry : states.entrySet()) {
                Page page = entry.getKey();
                PageState st = entry.getValue();
                for (Map.Entry<WebSocket, Consumer<WebSocket>> e : st.closeListeners.entrySet()) {
                    try { e.getKey().offClose(e.getValue()); } catch (Throwable ignored) {}
                }
                for (Map.Entry<WebSocket, Consumer<String>> e : st.errListeners.entrySet()) {
                    try { e.getKey().offSocketError(e.getValue()); } catch (Throwable ignored) {}
                }
                for (Map.Entry<WebSocket, Consumer<WebSocketFrame>> e : st.sentListeners.entrySet()) {
                    try { e.getKey().offFrameSent(e.getValue()); } catch (Throwable ignored) {}
                }
                for (Map.Entry<WebSocket, Consumer<WebSocketFrame>> e : st.recvListeners.entrySet()) {
                    try { e.getKey().offFrameReceived(e.getValue()); } catch (Throwable ignored) {}
                }
                try { page.offWebSocket(st.wsListener); } catch (Throwable ignored) {}
                try { page.offRequest(st.reqListener); } catch (Throwable ignored) {}
                try { page.offResponse(st.respListener); } catch (Throwable ignored) {}
                try { page.offRequestFinished(st.doneListener); } catch (Throwable ignored) {}
                try { page.offRequestFailed(st.doneListener); } catch (Throwable ignored) {}
            }
            states.clear();
        }
    }

    private static final class ImageReceiptProbeContext {
        final boolean captureDetailed;
        final List<String> detailedPostSamples = Collections.synchronizedList(new ArrayList<>());
        final List<String> uploadRespSamples = Collections.synchronizedList(new ArrayList<>());
        final List<String> timeline = Collections.synchronizedList(new ArrayList<>());
        final AtomicInteger allPostRespSeen = new AtomicInteger(0);
        final BossChatWsTracker wsTracker;
        String locateStage = "unknown";
        long locateMs;
        long baselineWaitMs;
        long wsWaitMs;
        int otherBossChatTabsOpen = -1;
        String chatHeaderMatch = "not_checked";
        String pageUrlPath = "";
        JSONObject detailedFailureProbe;

        ImageReceiptProbeContext(boolean captureDetailed, BossChatWsTracker wsTracker) {
            this.captureDetailed = captureDetailed;
            this.wsTracker = wsTracker;
        }

        void addTimeline(String token) {
            if (!captureDetailed || token == null || token.isBlank()) return;
            synchronized (timeline) {
                if (timeline.size() < 12) {
                    timeline.add(token);
                }
            }
        }
    }

    private ImageResumeOutcome sendImageResume(
            Page page,
            BossChatNavigator navigator,
            ResumeResolutionService.ResolvedResumeSnapshot snapshot,
            byte[] confirmedImage
    ) {
        return sendImageResume(page, navigator, snapshot, confirmedImage, null, null);
    }

    private ImageResumeOutcome sendImageResume(
            Page page,
            BossChatNavigator navigator,
            ResumeResolutionService.ResolvedResumeSnapshot snapshot,
            byte[] confirmedImage,
            Job expectedJob,
            BossChatWsTracker externalWsTracker
    ) {
        boolean captureDetailed = diagnosticsService != null && diagnosticsService.isDetailedEnabled();
        BossChatWsTracker localWsTracker = externalWsTracker == null ? new BossChatWsTracker(captureDetailed) : null;
        BossChatWsTracker wsTracker = externalWsTracker != null ? externalWsTracker : localWsTracker;
        ImageReceiptProbeContext probeCtx = new ImageReceiptProbeContext(captureDetailed, wsTracker);
        try {
            if (localWsTracker != null) {
                localWsTracker.attachPage(page);
                if (navigator != null) {
                    for (Page popup : navigator.openedPopups()) {
                        localWsTracker.attachPage(popup);
                    }
                    navigator.setPopupCreatedObserver(localWsTracker::attachPage);
                }
            }
            Optional<java.nio.file.Path> resumeImage;
            if (snapshot != null) {
                resumeImage = Optional.ofNullable(snapshot.imagePath());
            } else {
                resumeImage = bossResumeImageService != null ? bossResumeImageService.getCurrentImagePath() : Optional.empty();
            }
            if (resumeImage.isEmpty()) {
                log.warn("当前所选简历未配置图片简历，跳过图片发送；请先在「简历中心」生成或上传图片简历");
                return ImageResumeOutcome.NO_IMAGE_CONFIGURED;
            }
            java.nio.file.Path imagePath = resumeImage.get();

            // 仅在尚未找到上传控件时重试定位一次；一旦调用 setInputFiles 提交文件，绝不自动二次提交，防止向同一 HR 重复发送两份图片简历。
            long locateStartNs = System.nanoTime();
            ImageUploadTarget target = null;
            for (int locateAttempt = 1; locateAttempt <= 2; locateAttempt++) {
                if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                    return ImageResumeOutcome.FAILED;
                }
                target = prepareImageUploadInput(page, navigator);
                if (target != null) break;
                if (locateAttempt == 1) {
                    log.warn("首次未找到图片上传控件，等待 1 秒后重试定位，页面：{}", safePageUrl(page));
                    PlaywrightUtil.sleep(1);
                }
            }
            probeCtx.locateMs = Math.max(0L, (System.nanoTime() - locateStartNs) / 1_000_000L);
            if (target == null) {
                probeCtx.locateStage = "not_found";
                if (captureDetailed) {
                    probeCtx.pageUrlPath = sanitizePagePathForDiag(page);
                    probeCtx.otherBossChatTabsOpen = countOtherBossChatTabs(page);
                    probeCtx.addTimeline("t0:no_upload_input");
                }
                log.error("发送图片简历失败：当前聊天层和重新进入的完整聊天页中均未找到图片上传控件，页面：{}",
                        safePageUrl(page));
                recordBossImageReceiptDiag(ImageResumeOutcome.FAILED, null, null,
                        false, false, false, 0, 0, 0, page, probeCtx);
                return ImageResumeOutcome.FAILED;
            }

            probeCtx.locateStage = target.locateStage();
            Page targetPage = target.page();
            wsTracker.attachPage(targetPage);

            // 必须等待聊天历史容器就绪并稳定后再记录基线；同时在 /web/geek/chat 上等待初始 WebSocket 握手与会话列表请求落定，
            // 避免在 IM 通道尚未建连或会话切换瞬间抢先传图导致 HTTP 秒传成功但 IM 丢包。
            long baselineStartNs = System.nanoTime();
            JSONObject beforeState = waitForChatHistoryBaseline(targetPage);
            long wsWaitStartNs = System.nanoTime();
            if (waitForChatConnectionReady(targetPage, wsTracker)) {
                beforeState = waitForChatHistoryBaseline(targetPage);
            }
            probeCtx.wsWaitMs = Math.max(0L, (System.nanoTime() - wsWaitStartNs) / 1_000_000L);
            probeCtx.baselineWaitMs = Math.max(0L, (System.nanoTime() - baselineStartNs) / 1_000_000L);
            Set<String> beforeImageKeys = extractImageKeys(beforeState);

            if (captureDetailed) {
                probeCtx.pageUrlPath = sanitizePagePathForDiag(targetPage);
                probeCtx.otherBossChatTabsOpen = countOtherBossChatTabs(targetPage);
                probeCtx.chatHeaderMatch = probeSanitizedChatHeaderMatch(targetPage, expectedJob);
                probeCtx.addTimeline(String.format(
                        "t0:stage=%s,otherChat=%d,hdr=%s,wsOpen=%d",
                        probeCtx.locateStage,
                        probeCtx.otherBossChatTabsOpen,
                        probeCtx.chatHeaderMatch,
                        wsTracker.getWsOpenCount(targetPage)
                ));
            }

            // [PIT-02] 若聊天页已发起 IM WebSocket 但在有界等待后仍未收到任何服务端帧（典型如 ws6 半开卡死），
            // 严禁继续调用 setInputFiles 向死连接上传图片（否则 HTTP 200 但图片永久卡加载且浪费 45s 复查），直接安全中止。
            if (wsTracker.isHalfOpenDeadWs(targetPage)) {
                wsTracker.markSubmitStart(targetPage);
                probeCtx.addTimeline("t0:ws_half_open_abort");
                log.warn("Boss 聊天 IM WebSocket 通道未收到任何服务端帧（疑似半开/故障切换中），取消本次自动传图以避免卡死加载态，文件：{}",
                        imagePath.getFileName());
                recordBossImageReceiptDiag(ImageResumeOutcome.FAILED, beforeState, null,
                        false, false, false, 0, 0,
                        (int) Math.max(0L, probeCtx.wsWaitMs / 1000L),
                        targetPage, probeCtx);
                return ImageResumeOutcome.FAILED;
            }

            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                return ImageResumeOutcome.FAILED;
            }
            AtomicBoolean observedUploadSuccess = new AtomicBoolean(false);
            AtomicInteger uploadRespSeen = new AtomicInteger(0);
            Set<Request> inFlightUploads = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
            Set<Request> completedUploads = Collections.synchronizedSet(Collections.newSetFromMap(new IdentityHashMap<>()));
            // [PIT-01] onRequest 回调严禁调用 req.allHeaders() 等阻塞 RPC，且需配合 completedUploads 防 onResponse 乱序重入（2026-12-20 真机实证）
            Consumer<Request> uploadRequestWatcher = req -> {
                if (isLikelyImageUploadRequestSync(req) && !completedUploads.contains(req)) {
                    inFlightUploads.add(req);
                }
            };
            Consumer<Response> uploadResponseWatcher = resp -> {
                if (resp == null) return;
                Request req = resp.request();
                if (req != null) {
                    completedUploads.add(req);
                    inFlightUploads.remove(req);
                }
                if (req != null && ("POST".equalsIgnoreCase(req.method()) || "PUT".equalsIgnoreCase(req.method()))) {
                    probeCtx.allPostRespSeen.incrementAndGet();
                    if (captureDetailed && probeCtx.detailedPostSamples.size() < 8) {
                        String sample = formatSanitizedPostSample(req, resp.status());
                        if (!sample.isBlank()) {
                            probeCtx.detailedPostSamples.add(sample);
                        }
                    }
                }
                boolean matchedUpload = isLikelyImageUploadRequestSync(req) || isLikelyImageUploadRequest(req);
                if (matchedUpload) {
                    uploadRespSeen.incrementAndGet();
                    int status = resp.status();
                    if (captureDetailed && probeCtx.uploadRespSamples.size() < 4) {
                        String sample = formatSanitizedPostSample(req, status);
                        if (!sample.isBlank()) {
                            probeCtx.uploadRespSamples.add(sample);
                        }
                    }
                    if (status >= 200 && status < 400) {
                        observedUploadSuccess.set(true);
                    }
                }
            };
            Consumer<Request> uploadDoneWatcher = req -> {
                if (req != null) {
                    completedUploads.add(req);
                    inFlightUploads.remove(req);
                }
            };
            try {
                targetPage.onRequest(uploadRequestWatcher);
            } catch (Throwable ignored) {}
            try {
                targetPage.onResponse(uploadResponseWatcher);
            } catch (Throwable ignored) {}
            try {
                targetPage.onRequestFinished(uploadDoneWatcher);
            } catch (Throwable ignored) {}
            try {
                targetPage.onRequestFailed(uploadDoneWatcher);
            } catch (Throwable ignored) {}
            wsTracker.markSubmitStart(targetPage);
            try {
                try {
                    if (DeliveryAttempt.submissionFrozen()) return ImageResumeOutcome.FAILED;
                    DeliveryAttempt.upload();
                    if (confirmedImage != null) {
                        String mimeType = Objects.requireNonNullElse(Files.probeContentType(imagePath), "application/octet-stream");
                        target.input().setInputFiles(new FilePayload(imagePath.getFileName().toString(), mimeType, confirmedImage));
                    } else {
                        target.input().setInputFiles(imagePath);
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (java.util.concurrent.CancellationException cancelled) {
                    log.info("上传图片简历前已收到停止请求，未发起图片上传：{}", imagePath.getFileName());
                    return ImageResumeOutcome.FAILED;
                } catch (Throwable uploadErr) {
                    log.warn("提交图片简历后遇到页面切换或控件异常，不自动重试上传以避免重复发送：{}", uploadErr.getMessage());
                    if (!targetPage.isClosed()) {
                        JSONObject afterErr = readOwnImageMessageState(targetPage);
                        boolean hasCandidateAfterErr = isCandidateNewTailImage(
                                beforeState, beforeImageKeys, afterErr,
                                afterErr.optBoolean("sending", false),
                                observedUploadSuccess.get());
                        boolean hasLocalPreviewAfterErr = isNewTailLocalPreviewBubble(beforeState, beforeImageKeys, afterErr);
                        if (hasCandidateAfterErr && afterErr.optBoolean("failed", false)) {
                            log.error("图片简历发送失败，聊天消息显示失败状态，文件：{}，状态：{}",
                                    imagePath.getFileName(), afterErr.optString("status", ""));
                            if (captureDetailed) {
                                probeCtx.detailedFailureProbe = probeDetailedImageBubbleAndToast(targetPage);
                                probeCtx.addTimeline("err:failed_bubble");
                            }
                            recordBossImageReceiptDiag(ImageResumeOutcome.FAILED, beforeState, afterErr,
                                    afterErr.optBoolean("sending", false), observedUploadSuccess.get(),
                                    false, uploadRespSeen.get(), inFlightUploads.size(), 0,
                                    targetPage, probeCtx);
                            return ImageResumeOutcome.FAILED;
                        }
                        if (hasCandidateAfterErr || hasLocalPreviewAfterErr || !inFlightUploads.isEmpty()) {
                            return waitForImageMessageSent(targetPage, beforeState, beforeImageKeys,
                                    observedUploadSuccess, uploadRespSeen, inFlightUploads,
                                    probeCtx, imagePath.getFileName().toString());
                        }
                    }
                    if (captureDetailed) {
                        probeCtx.detailedFailureProbe = probeDetailedImageBubbleAndToast(targetPage);
                        probeCtx.addTimeline("err:submit_exception");
                    }
                    recordBossImageReceiptDiag(ImageResumeOutcome.UNCONFIRMED, beforeState, null,
                            false, observedUploadSuccess.get(), false, uploadRespSeen.get(), inFlightUploads.size(), 0,
                            targetPage, probeCtx);
                    return ImageResumeOutcome.UNCONFIRMED;
                }
                log.info("已选择图片简历，等待 Boss 确认发送：{}", imagePath.getFileName());

                // 必须等到聊天记录中出现新的本人尾部图片消息，并且上传/发送状态已经结束且拿到 IM 送达/已读回执。
                // 这一步完成前不能关闭详情页，否则大图片或网络较慢时上传会被中断。
                DeliveryAttempt.receipt();
                ImageResumeOutcome receipt = waitForImageMessageSent(targetPage, beforeState, beforeImageKeys,
                        observedUploadSuccess, uploadRespSeen, inFlightUploads,
                        probeCtx, imagePath.getFileName().toString());
                if (receipt == ImageResumeOutcome.UNCONFIRMED) {
                    log.warn("图片简历已提交但未在等待窗口内观察到发送回执，不再自动重复上传（避免发重）：{}", imagePath.getFileName());
                }
                return receipt;
            } finally {
                try {
                    targetPage.offRequest(uploadRequestWatcher);
                } catch (Throwable ignored) {}
                try {
                    targetPage.offResponse(uploadResponseWatcher);
                } catch (Throwable ignored) {}
                try {
                    targetPage.offRequestFinished(uploadDoneWatcher);
                } catch (Throwable ignored) {}
                try {
                    targetPage.offRequestFailed(uploadDoneWatcher);
                } catch (Throwable ignored) {}
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable e) {
            log.error("发送图片简历失败：{}", e.getMessage(), e);
            return ImageResumeOutcome.FAILED;
        } finally {
            if (localWsTracker != null) {
                try { localWsTracker.close(); } catch (Throwable ignored) {}
            }
        }
    }

    /**
     * 获取可用的图片上传控件及所在页面。
     * <p>
     * Boss 第一次“立即沟通”有时只打开简化打招呼层，发完文字后该层不会提供图片按钮。
     * 此时关闭简化层并重新点击“继续沟通”，兼容当前页导航、新弹窗标签页与「继续沟通」二次确认弹框，
     * 等待完整聊天 DOM；不等待 URL，避免导航期间 Patchright 持有旧 frame 而出现 Object doesn't exist: frame@...。
     */
    private ImageUploadTarget prepareImageUploadInput(Page page, BossChatNavigator navigator) {
        ImageUploadTarget currentTarget = waitForImageUploadTarget(page, navigator, 4, false, "current_layer");
        if (currentTarget != null) {
            log.info("当前聊天层已找到图片上传控件");
            return currentTarget;
        }

        log.info("当前打招呼层没有图片上传控件，尝试重新进入完整聊天页面");
        closeLightweightChatPanel(page);

        Locator chatButton = null;
        for (int waitSec = 0; waitSec < 3; waitSec++) {
            chatButton = findVisibleChatButton(page);
            if (chatButton != null) break;
            PlaywrightUtil.sleep(1);
        }
        if (chatButton == null) {
            log.warn("重新进入完整聊天失败：未找到【继续沟通/立即沟通】按钮，页面：{}", safePageUrl(page));
            return null;
        }

        if (navigator != null) {
            navigator.trackPopups(page);
        }
        try {
            String buttonText = Optional.ofNullable(chatButton.textContent()).orElse("").trim();
            chatButton.click(new Locator.ClickOptions().setTimeout(10_000));
            log.info("已点击【{}】，等待完整聊天页面的图片控件", buttonText.isEmpty() ? "继续沟通" : buttonText);
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable clickError) {
            // 点击可能已经触发导航，只是旧 frame 在回包时被销毁；继续通过新 Locator 探测 DOM。
            log.debug("点击沟通按钮时页面发生切换，将继续检查新聊天页面：{}", clickError.getMessage());
        }

        ImageUploadTarget reopenedTarget = waitForImageUploadTarget(page, navigator, 15, true, "reopened_chat");
        if (reopenedTarget != null) {
            log.info("重新进入完整聊天页面后已找到图片上传控件");
        }
        return reopenedTarget;
    }

    private ImageUploadTarget waitForImageUploadTarget(
            Page page,
            BossChatNavigator navigator,
            int timeoutSeconds,
            boolean handleConfirmDialog,
            String locateStage
    ) {
        boolean confirmClicked = false;
        long confirmDeadlineNs = System.nanoTime() + 2_500_000_000L;
        for (int second = 0; second < timeoutSeconds; second++) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                return null;
            }
            List<Page> candidates = collectChatCandidatePages(page, navigator);
            if (candidates.isEmpty()) {
                return null;
            }
            for (Page candidate : candidates) {
                if (handleConfirmDialog && !confirmClicked && System.nanoTime() < confirmDeadlineNs) {
                    try {
                        Locator confirmBtn = BossChatNavigator.findConfirmation(candidate);
                        if (confirmBtn != null) {
                            confirmClicked = true;
                            confirmBtn.click(new Locator.ClickOptions().setTimeout(2_000));
                            log.info("重新进入完整聊天时已点击确认框【继续沟通】");
                            continue;
                        }
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (Throwable ignored) {
                    }
                }
                Locator input = findAttachedImageUploadInput(candidate);
                if (input != null) {
                    return new ImageUploadTarget(candidate, input, locateStage);
                }
            }
            // 首次打招呼若明确停留在 /job_detail/ 简化打招呼浮层且无完整聊天容器，1 秒后即可提前切往完整聊天页，避免干等 4 秒。
            if (!handleConfirmDialog && second >= 1 && candidates.size() == 1
                    && isLightweightJobDetailOverlay(candidates.get(0))) {
                break;
            }
            PlaywrightUtil.sleep(1);
        }
        return null;
    }

    private boolean isLightweightJobDetailOverlay(Page candidate) {
        if (candidate == null || candidate.isClosed()) return false;
        try {
            String url = candidate.url();
            if (url == null || !url.contains("/job_detail/")) return false;
            Locator closeBtn = candidate.locator("i.icon-close:visible");
            if (closeBtn == null || closeBtn.count() <= 0) return false;
            Locator chatList = candidate.locator(".chat-message .im-list, .chat-record");
            return chatList == null || chatList.count() == 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private List<Page> collectChatCandidatePages(Page page, BossChatNavigator navigator) {
        List<Page> candidates = new ArrayList<>();
        if (navigator != null) {
            List<Page> popups = navigator.openedPopups();
            for (int i = popups.size() - 1; i >= 0; i--) {
                Page popup = popups.get(i);
                if (popup != null && !popup.isClosed() && !candidates.contains(popup)) {
                    candidates.add(popup);
                }
            }
        }
        if (page != null && !page.isClosed() && !candidates.contains(page)) {
            candidates.add(page);
        }
        return candidates;
    }

    private void closeLightweightChatPanel(Page page) {
        try {
            Locator closeButtons = page.locator("i.icon-close");
            int count = closeButtons.count();
            for (int i = 0; i < count; i++) {
                Locator closeButton = closeButtons.nth(i);
                if (closeButton.isVisible()) {
                    closeButton.click(new Locator.ClickOptions().setTimeout(5_000));
                    PlaywrightUtil.sleep(1);
                    log.debug("已关闭不含图片控件的简化打招呼层");
                    return;
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable closeError) {
            log.debug("关闭简化打招呼层失败，将直接尝试重新进入聊天：{}", closeError.getMessage());
        }
    }

    private Locator findVisibleChatButton(Page page) {
        try {
            Locator buttons = page.locator("a.btn-startchat, a.op-btn-chat");
            int count = buttons.count();
            for (int i = 0; i < count; i++) {
                Locator button = buttons.nth(i);
                if (button.isVisible()) {
                    return button;
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable findError) {
            log.debug("查找沟通按钮失败：{}", findError.getMessage());
        }
        return null;
    }

    private Locator findAttachedImageUploadInput(Page page) {
        List<String> selectors = List.of(
                "div.btn-sendimg[aria-label='发送图片'] input[type='file']",
                "div[aria-label='发送图片'].btn-sendimg input[type='file']",
                "[aria-label='发送图片'] input[type='file']",
                "input[type='file'][accept*='image/gif'][accept*='image/jpeg']"
        );

        try {
            // 完整聊天页在不同版本中可能位于主 frame 或子 frame，因此逐个检查。
            for (Frame frame : page.frames()) {
                if (frame.isDetached()) {
                    continue;
                }
                for (String selector : selectors) {
                    try {
                        Locator candidate = frame.locator(selector).first();
                        if (candidate.count() > 0) {
                            // 文件输入框通常隐藏，只需确认已挂载，不能要求 visible。
                            candidate.waitFor(new Locator.WaitForOptions()
                                    .setState(WaitForSelectorState.ATTACHED)
                                    .setTimeout(1_000));
                            return candidate;
                        }
                    } catch (SecurityVerifyPausedException e) {
                        throw e;
                    } catch (Throwable staleFrame) {
                        // 页面切换中的旧 frame 会失效，下一轮会重新获取 page.frames()。
                    }
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable frameListError) {
            log.debug("检查图片上传控件时页面正在切换：{}", frameListError.getMessage());
        }
        return null;
    }

    private String safePageUrl(Page page) {
        try {
            return page.url();
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable ignore) {
            return "无法读取";
        }
    }

    private static final long IMAGE_BASELINE_POLL_MS = 300L;
    private static final int IMAGE_BASELINE_MAX_POLLS = 8;
    private static final int IMAGE_BASELINE_EMPTY_STABLE_POLLS = 6;

    /**
     * 在选择图片文件前等待聊天记录容器就绪并稳定，避免异步拉取的历史聊天图片在上传之后才渲染、被误判为本次新发成功。
     */
    private JSONObject waitForChatHistoryBaseline(Page page) {
        JSONObject latest = readOwnImageMessageState(page);
        String prevSig = null;
        int stableWithMessages = 0;
        int emptyRootPolls = 0;
        for (int poll = 0; poll < IMAGE_BASELINE_MAX_POLLS; poll++) {
            if (page == null || page.isClosed()
                    || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                break;
            }
            if (poll > 0) {
                PlaywrightUtil.sleepMs(IMAGE_BASELINE_POLL_MS);
                latest = readOwnImageMessageState(page);
            }
            boolean rootFound = latest.optBoolean("rootFound", false);
            int totalMsg = latest.optInt("totalMessageCount", 0);
            int totalOwn = latest.optInt("totalOwnCount", 0);
            int imgCount = latest.optInt("imageCount", 0);
            String lastKey = latest.optString("lastImageKey", "");
            String sig = rootFound + "|" + totalMsg + "|" + totalOwn + "|" + imgCount + "|" + lastKey;
            if (rootFound) {
                if (totalMsg > 0 || totalOwn > 0 || imgCount > 0) {
                    emptyRootPolls = 0;
                    if (sig.equals(prevSig)) {
                        stableWithMessages++;
                        if (stableWithMessages >= 2) {
                            break;
                        }
                    } else {
                        stableWithMessages = 1;
                    }
                } else {
                    stableWithMessages = 0;
                    emptyRootPolls++;
                    // 空列表多等几轮（约 1.5s），把异步历史记录拉取吸收进基线
                    if (emptyRootPolls >= IMAGE_BASELINE_EMPTY_STABLE_POLLS) {
                        break;
                    }
                }
            } else {
                stableWithMessages = 0;
                emptyRootPolls = 0;
            }
            prevSig = sig;
        }
        return latest;
    }

    private static final long CHAT_CONN_READY_SLICE_MS = 50L;
    private static final int CHAT_CONN_READY_MAX_POLLS = 240;
    private static final long CHAT_CONN_READY_MAX_WAIT_NS = 12_000_000_000L;

    /**
     * [PIT-02] 在 /web/geek/chat 上，若页面已发起聊天 WebSocket 连接或正在拉取 getGeekFriendList，
     * 必须通过 Playwright 事件泵（page.waitForTimeout 短切片，严禁纯 Thread.sleep 冻死单线程事件分发）
     * 有界等待（最长 12 秒，覆盖 ws6 -> ws 故障切换窗口）当前存活聊天连接收到首帧且会话列表落定再选图；
     * 通道已就绪或无聊天 WebSocket 的离线模拟页在 0ms 直接返回，不增加额外等待（2026-12-20 真机实证）。
     */
    private boolean waitForChatConnectionReady(Page page, BossChatWsTracker wsTracker) {
        if (page == null || page.isClosed() || wsTracker == null) {
            return false;
        }
        String url;
        try {
            url = page.url();
        } catch (Throwable ignored) {
            return false;
        }
        if (url == null || !url.contains("/web/geek/chat")) {
            return false;
        }
        boolean waited = false;
        long deadlineNs = System.nanoTime() + CHAT_CONN_READY_MAX_WAIT_NS;
        for (int poll = 0; poll < CHAT_CONN_READY_MAX_POLLS && System.nanoTime() < deadlineNs; poll++) {
            if (page.isClosed() || (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get()))) {
                break;
            }
            if (!wsTracker.isWaitingForInitialHandshake(page)) {
                break;
            }
            waited = true;
            long remainingMs = Math.max(1L, (deadlineNs - System.nanoTime()) / 1_000_000L);
            long sliceMs = Math.min(CHAT_CONN_READY_SLICE_MS, remainingMs);
            try {
                page.waitForTimeout(sliceMs);
            } catch (Throwable ignored) {
                break;
            }
        }
        return waited;
    }

    private static String sanitizePagePathForDiag(Page page) {
        if (page == null) return "";
        try {
            String urlNoQuery = Objects.toString(page.url(), "").split("[?#]", 2)[0];
            return sanitizePathStructureForDiag(extractUrlPath(urlNoQuery));
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 仅在详细诊断模式下统计同一浏览器上下文内其他已打开的 Boss /web/geek/chat 页签数（不读标题或参数）。 */
    private static int countOtherBossChatTabs(Page currentPage) {
        if (currentPage == null) return 0;
        try {
            com.microsoft.playwright.BrowserContext ctx = currentPage.context();
            if (ctx == null) return 0;
            int count = 0;
            for (Page p : ctx.pages()) {
                if (p == null || p == currentPage) continue;
                try {
                    if (p.isClosed()) continue;
                    String urlNoQuery = Objects.toString(p.url(), "").split("[?#]", 2)[0];
                    if (urlNoQuery.contains("/web/geek/chat")) {
                        count++;
                    }
                } catch (Throwable ignored) {}
            }
            return count;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * 仅在详细诊断模式下于页面端本地比对当前聊天头部与目标公司/岗位是否一致，
     * 仅返回枚举（matched / company_only / job_only / mismatch / no_header / no_expected），绝不回传原始名称。
     */
    private static String probeSanitizedChatHeaderMatch(Page page, Job expectedJob) {
        if (page == null || page.isClosed()) return "no_header";
        String expectedCompany = expectedJob != null && expectedJob.getCompanyName() != null
                ? expectedJob.getCompanyName().trim() : "";
        String expectedJobName = expectedJob != null && expectedJob.getJobName() != null
                ? expectedJob.getJobName().trim() : "";
        if (expectedCompany.isBlank() && expectedJobName.isBlank()) {
            return "no_expected";
        }
        String script = """
                (arg) => {
                  const norm = (s) => String(s || '').toLowerCase().replace(/[\\s\\-·•()（）【】\\[\\].,，。]+/g, '');
                  const headerSelectors = [
                    '.chat-conversation .top-info',
                    '.chat-conversation .conversation-hd',
                    '.chat-record .top-info',
                    '.message-content-wrap .top-info',
                    '.boss-info',
                    '.position-main',
                    '.chat-position'
                  ];
                  const chunks = [];
                  for (const sel of headerSelectors) {
                    const nodes = document.querySelectorAll(sel);
                    for (const n of Array.from(nodes)) {
                      const txt = (n.textContent || '').trim();
                      if (txt) chunks.push(txt);
                    }
                  }
                  const headerNorm = norm(chunks.join(' '));
                  if (!headerNorm) return 'no_header';
                  const comp = norm(arg.company);
                  const job = norm(arg.job);
                  const matchToken = (needle) => {
                    if (!needle || needle.length < 2) return null;
                    if (headerNorm.includes(needle)) return true;
                    const shortNeedle = needle.length > 6 ? needle.slice(0, 6) : needle;
                    return shortNeedle.length >= 2 && headerNorm.includes(shortNeedle);
                  };
                  const cOk = matchToken(comp);
                  const jOk = matchToken(job);
                  if (cOk === true && jOk === true) return 'matched';
                  if (cOk === true && jOk === null) return 'matched';
                  if (cOk === null && jOk === true) return 'matched';
                  if (cOk === true) return 'company_only';
                  if (jOk === true) return 'job_only';
                  return 'mismatch';
                }
                """;
        try {
            Map<String, String> arg = Map.of("company", expectedCompany, "job", expectedJobName);
            for (Frame frame : page.frames()) {
                if (frame.isDetached()) continue;
                try {
                    Object res = frame.evaluate(script, arg);
                    String val = String.valueOf(res);
                    if (!"no_header".equals(val)) {
                        return val;
                    }
                } catch (Throwable ignored) {}
            }
            return "no_header";
        } catch (Throwable ignored) {
            return "no_header";
        }
    }

    /**
     * 仅在详细诊断模式且未确认/失败时读取最后一条图片气泡的脱敏结构特征与可见页面提示分类：
     * 绝不回传原始提示文案、图片地址或消息内容，只返回图片加载布尔、纯 ASCII 类名令牌和固定枚举。
     */
    private static JSONObject probeDetailedImageBubbleAndToast(Page page) {
        if (page == null || page.isClosed()) return null;
        String script = """
                () => {
                  const isVisible = (el) => {
                    if (!el || !el.isConnected) return false;
                    const cs = window.getComputedStyle ? window.getComputedStyle(el) : null;
                    if (cs && (cs.display === 'none' || cs.visibility === 'hidden' || cs.visibility === 'collapse')) return false;
                    let cur = el;
                    while (cur && cur.nodeType === 1) {
                      if (cur.hidden) return false;
                      const pcs = window.getComputedStyle ? window.getComputedStyle(cur) : null;
                      if (pcs) {
                        if (pcs.display === 'none') return false;
                        const op = parseFloat(pcs.opacity);
                        if (!Number.isNaN(op) && op <= 0.01) return false;
                      }
                      cur = cur.parentElement;
                    }
                    if (typeof el.getBoundingClientRect === 'function') {
                      const r = el.getBoundingClientRect();
                      if (r.width <= 1 || r.height <= 1) return false;
                    }
                    return true;
                  };
                  const root = document.querySelector('.chat-message .im-list') || document.querySelector('.chat-record');
                  let lastImgLoaded = false;
                  let lastImgWidth = 0;
                  let bubbleClasses = '';
                  if (root) {
                    const own = Array.from(root.querySelectorAll('li.message-item.item-myself'));
                    const imgItems = own.filter(li => {
                      const c = li.querySelector('.message-content') || li;
                      return Boolean(c.querySelector('img:not([class*="emoji"]):not([class*="face"]):not([class*="avatar"])'));
                    });
                    const last = imgItems.length > 0 ? imgItems[imgItems.length - 1] : null;
                    if (last) {
                      const img = last.querySelector('.message-content img:not([class*="emoji"]):not([class*="face"]):not([class*="avatar"])')
                        || last.querySelector('img:not([class*="emoji"]):not([class*="face"]):not([class*="avatar"])');
                      if (img) {
                        lastImgWidth = Number(img.naturalWidth || 0);
                        lastImgLoaded = Boolean(img.complete && lastImgWidth > 0);
                      }
                      const tokens = new Set();
                      const nodes = [last, ...Array.from(last.querySelectorAll('*'))].filter(isVisible);
                      for (const el of nodes) {
                        const rawCls = typeof el.className === 'string' ? el.className : '';
                        for (const t of rawCls.split(/\\s+/)) {
                          const clean = t.replace(/[^A-Za-z0-9_-]/g, '');
                          if (clean && clean.length <= 32) {
                            tokens.add(clean);
                            if (tokens.size >= 16) break;
                          }
                        }
                        if (tokens.size >= 16) break;
                      }
                      bubbleClasses = Array.from(tokens).join('|').slice(0, 140);
                    }
                  }
                  const noticeNodes = Array.from(document.querySelectorAll(
                    '.toast, .boss-toast, .el-message, .boss-popup__content, .dialog-con, .boss-dialog, ' +
                    '.chat-tip, .message-tip, [role="alert"], [role="dialog"]'
                  )).filter(isVisible);
                  let toastCategory = 'none';
                  let visibleNoticeCount = 0;
                  for (const n of noticeNodes) {
                    const txt = (n.textContent || '').trim();
                    if (!txt) continue;
                    visibleNoticeCount++;
                    if (/(回复前|未回复|不可发|不能发|暂不支持发|无法发送图片|限制发送)/.test(txt)) {
                      toastCategory = 'img_restricted';
                      break;
                    }
                    if (/(频繁|上限|次数已达|明日再试|稍后再试)/.test(txt)) {
                      toastCategory = 'freq_limit';
                      break;
                    }
                    if (/(发送失败|上传失败|重试|失败)/.test(txt)) {
                      toastCategory = 'send_fail';
                      break;
                    }
                    if (/(网络|断线|重连|超时|连接)/.test(txt)) {
                      toastCategory = 'network_err';
                      break;
                    }
                    if (/(登录|验证|安全)/.test(txt)) {
                      toastCategory = 'login_or_verify';
                      break;
                    }
                    if (toastCategory === 'none') {
                      toastCategory = 'other_visible_notice';
                    }
                  }
                  return JSON.stringify({
                    lastImgLoaded,
                    lastImgWidth,
                    bubbleClasses,
                    visibleNoticeCount,
                    toastCategory
                  });
                }
                """;
        try {
            for (Frame frame : page.frames()) {
                if (frame.isDetached()) continue;
                try {
                    Object res = frame.evaluate(script);
                    JSONObject obj = new JSONObject(String.valueOf(res));
                    if (!obj.optString("bubbleClasses", "").isBlank()
                            || obj.optInt("visibleNoticeCount", 0) > 0
                            || obj.optBoolean("lastImgLoaded", false)) {
                        return obj;
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Set<String> extractImageKeys(JSONObject state) {
        Set<String> keys = new HashSet<>();
        if (state == null) return keys;
        org.json.JSONArray arr = state.optJSONArray("imageKeys");
        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                String k = arr.optString(i, "");
                if (!k.isBlank()) keys.add(k);
            }
        }
        String lastKey = state.optString("lastImageKey", "");
        if (!lastKey.isBlank()) keys.add(lastKey);
        return keys;
    }

    private static boolean isCandidateNewTailImage(
            JSONObject beforeState,
            Set<String> beforeKeys,
            JSONObject currentState,
            boolean observedSendingTransition
    ) {
        return isCandidateNewTailImage(beforeState, beforeKeys, currentState, observedSendingTransition, false);
    }

    private static boolean hasStructuralNewTailImage(
            JSONObject beforeState,
            Set<String> beforeKeys,
            JSONObject currentState
    ) {
        if (currentState == null || !currentState.optBoolean("rootFound", false)) {
            return false;
        }
        int beforeCount = beforeState != null ? beforeState.optInt("imageCount", 0) : 0;
        int currentCount = currentState.optInt("imageCount", 0);
        if (currentCount <= beforeCount) {
            return false;
        }
        // 明确带有历史标记或往日时间戳的图片气泡绝不能算本次新发
        if (currentState.optBoolean("lastImageHistorical", false)) {
            return false;
        }
        // 新发图片必须位于本人消息尾部（若后面已有本人文字消息，说明该图片是更早的历史消息）
        if (currentState.has("lastOwnIsImage") && !currentState.optBoolean("lastOwnIsImage", false)) {
            return false;
        }
        // 若新增图片是顶部翻页插入的历史消息，末尾图片指纹与基线一致 -> 拒判为新发
        String lastKey = currentState.optString("lastImageKey", "");
        if (!lastKey.isBlank() && beforeKeys != null && !beforeKeys.isEmpty() && beforeKeys.contains(lastKey)) {
            return false;
        }
        return true;
    }

    private static boolean isNewTailLocalPreviewBubble(
            JSONObject beforeState,
            Set<String> beforeKeys,
            JSONObject currentState
    ) {
        return hasStructuralNewTailImage(beforeState, beforeKeys, currentState)
                && currentState.optBoolean("lastImageLocalPreview", false);
    }

    private static boolean isCandidateNewTailImage(
            JSONObject beforeState,
            Set<String> beforeKeys,
            JSONObject currentState,
            boolean observedSendingTransition,
            boolean observedUploadSuccess
    ) {
        return isCandidateNewTailImage(
                beforeState, beforeKeys, currentState,
                observedSendingTransition, observedUploadSuccess, false
        );
    }

    static boolean isExplicitDeliveredReceiptStatus(String status) {
        if (status == null) return false;
        String s = status.trim();
        return "送达".equals(s) || "已送达".equals(s);
    }

    // [PIT-02] Boss 图片 HTTP 200 + 乐观气泡不等于 IM 送达，必须观测明确「送达/已读」回执才可判 SENT（2026-12-20 真机实证）
    static boolean isDeliveredOrReadReceiptStatus(String status) {
        if (status == null) return false;
        String s = status.trim();
        return "送达".equals(s) || "已送达".equals(s) || "已读".equals(s);
    }

    static String classifyImageStatusBucket(String status, boolean sending, boolean failed) {
        if (failed) return "failed";
        if (sending) return "sending";
        String s = status != null ? status.trim() : "";
        if ("送达".equals(s) || "已送达".equals(s)) return "delivered";
        if ("已读".equals(s)) return "read";
        if (s.isEmpty()) return "empty";
        return "other";
    }

    private static boolean isCandidateNewTailImage(
            JSONObject beforeState,
            Set<String> beforeKeys,
            JSONObject currentState,
            boolean observedSendingTransition,
            boolean observedUploadSuccess,
            boolean observedPreviewToRemote
    ) {
        if (!hasStructuralNewTailImage(beforeState, beforeKeys, currentState)) {
            return false;
        }
        // 明确标红的失败气泡直接放行，确保立即识别为 FAILED（哪怕本地预览尚未发起上传即失败）。
        if (currentState.optBoolean("failed", false)) {
            return true;
        }
        // 本地 blob:/data: 乐观预览只能证明浏览器已选图，绝不能单独证明已发送成功：
        // 气泡仍为本地预览时必须观察到真实上传请求返回 2xx/3xx 成功响应；
        // 已替换为远端图片地址时必须具备客观发送证据之一（真实上传成功响应、sending -> 完成流转、或同一气泡由本地预览原地切换为远端图片地址），
        // 绝不接受 0 上传/0 预览/0 发送态下仅凭可见「送达」单独判 SENT，杜绝异步加载的历史未读旧图误判。
        boolean hasLocalPreview = currentState.optBoolean("lastImageLocalPreview", false);
        if (hasLocalPreview) {
            return observedUploadSuccess;
        }
        return observedSendingTransition
                || observedUploadSuccess
                || observedPreviewToRemote;
    }

    private static final Pattern NON_UPLOAD_TELEMETRY_URL = Pattern.compile(
            "(?i)(?:/|^|[._-])(heartbeat|ping|beacon|log|logs|metric|metrics|report|track|stat|stats|collect|analytics|trace|telemetry|event|events|monitor|perf|sentry)(?:[/?#._-]|$)"
    );
    private static final Pattern IMAGE_UPLOAD_PATH = Pattern.compile(
            "(?i)(?:^|[/_.-])(?:[a-z0-9]*upload[a-z0-9]*|sendimg|sendimage|send-img|send_img|sendpic|send-pic|send_pic|chatphoto|chat_photo|chat-photo|image|img|picture|media)(?:[/_.-]|$)"
                    + "|/(?:chat|im)/send(?:[/?#._-]|$)"
    );
    private static final Pattern IMAGE_UPLOAD_HOST = Pattern.compile(
            "(?i)^(?:(?:img|up|upload|file|media|c-res|res)[a-z0-9.-]*\\.(?:bosszhipin|zhipin)\\.com"
                    + "|[a-z0-9.-]*upload[a-z0-9.-]*\\.(?:bosszhipin|zhipin)\\.com"
                    + "|[a-z0-9.-]+\\.bosscdn\\.com"
                    + "|[a-z0-9.-]+\\.aliyuncs\\.com"
                    + "|[a-z0-9.-]+\\.qiniup\\.com"
                    + "|[a-z0-9.-]+\\.qbox\\.me"
                    + "|[a-z0-9.-]+\\.myqcloud\\.com"
                    + "|[a-z0-9.-]+\\.myhuaweicloud\\.com"
                    + "|[a-z0-9.-]+\\.ksyun\\.com"
                    + "|[a-z0-9.-]+\\.bcebos\\.com"
                    + "|[a-z0-9.-]+\\.volces\\.com)$"
    );
    private static final Pattern BASE64_IMAGE_PAYLOAD = Pattern.compile(
            "(?i)data:image/(?:png|jpe?g|webp|gif);base64,[A-Za-z0-9+/=]{16,}"
                    + "|(?:\"|%22|=)(?:iVBORw0KGgo|/9j/4AAQ|R0lGODlh|R0lGODdh|UklGR)[A-Za-z0-9+/=%_-]{16,}"
    );
    private static final Pattern MULTIPART_IMAGE_PART_HEADER = Pattern.compile(
            "(?i)content-type\\s*:\\s*image/(?:png|jpe?g|webp|gif|bmp|avif)"
    );

    // [PIT-01] 仅读取本地同步字段（绝不调用会发 RPC 的 req.allHeaders()），供 onRequest 回调安全使用（2026-12-20 真机实证）
    static boolean isLikelyImageUploadRequestSync(com.microsoft.playwright.Request req) {
        return isLikelyImageUploadRequest(req, false);
    }

    static boolean isLikelyImageUploadRequest(com.microsoft.playwright.Request req) {
        return isLikelyImageUploadRequest(req, true);
    }

    private static boolean isLikelyImageUploadRequest(com.microsoft.playwright.Request req, boolean allowAllHeadersRpc) {
        if (req == null) return false;
        try {
            String method = req.method();
            if (!"POST".equalsIgnoreCase(method) && !"PUT".equalsIgnoreCase(method)) {
                return false;
            }
            String url = Objects.toString(req.url(), "");
            String urlNoQuery = url.split("[?#]", 2)[0];
            String host = extractUrlHost(urlNoQuery);
            String pathOnly = extractUrlPath(urlNoQuery);
            if (!pathOnly.isBlank() && NON_UPLOAD_TELEMETRY_URL.matcher(pathOnly).find()) {
                return false;
            }
            // 先使用纯本地同步字段（headers / URL / postDataBuffer）快速判定，避免不必要的驱动 RPC。
            Map<String, String> syncHeaders = readRequestSyncHeadersSafely(req);
            if (hasBinaryUploadContentType(syncHeaders)) {
                return true;
            }
            if (!pathOnly.isBlank() && IMAGE_UPLOAD_PATH.matcher(pathOnly).find()) {
                return true;
            }
            if (!host.isBlank() && IMAGE_UPLOAD_HOST.matcher(host).matches()) {
                return true;
            }
            if (hasImageMagicOrBase64Payload(req)) {
                return true;
            }
            // 仅在 onResponse 等非 onRequest 场景、且前面同步特征均未命中时，才回退读取 allHeaders() 补认隐藏 multipart 头。
            if (allowAllHeadersRpc) {
                Map<String, String> allHeaders = readRequestAllHeadersSafely(req);
                return hasBinaryUploadContentType(allHeaders);
            }
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * 仅在请求体本身具备真实图片二进制魔数（含裸二进制与 multipart/form-data 表单段内偏移魔数）或明确图片 Base64 头时才视为图片上传，
     * 绝不单凭请求字节数大小猜测，彻底防止大体积普通 JSON/业务 POST 误判为图片上传。
     */
    private static boolean hasImageMagicOrBase64Payload(com.microsoft.playwright.Request req) {
        byte[] buf;
        try {
            buf = req.postDataBuffer();
        } catch (Throwable ignored) {
            return false;
        }
        if (buf == null || buf.length < 4) {
            return false;
        }
        if (hasBinaryImageHeader(buf, 0)) {
            return true;
        }
        if (hasMultipartImagePayload(buf)) {
            return true;
        }
        if (buf.length < 128) {
            return false;
        }
        int scanLen = Math.min(buf.length, 2048);
        String head = new String(buf, 0, scanLen, StandardCharsets.ISO_8859_1);
        return BASE64_IMAGE_PAYLOAD.matcher(head).find();
    }

    private static boolean hasMultipartImagePayload(byte[] buf) {
        if (buf.length < 48 || buf[0] != '-' || buf[1] != '-') {
            return false;
        }
        int headerScanLen = Math.min(buf.length, 4096);
        String headerHead = new String(buf, 0, headerScanLen, StandardCharsets.ISO_8859_1);
        if (!headerHead.toLowerCase(Locale.ROOT).contains("content-disposition")) {
            return false;
        }
        if (MULTIPART_IMAGE_PART_HEADER.matcher(headerHead).find()) {
            return true;
        }
        // 在每个 multipart 头部结束标记 \r\n\r\n 之后校验真实图片魔数（PNG/JPEG/GIF/WebP）
        int searchLimit = Math.min(buf.length - 4, 4096);
        for (int i = 0; i < searchLimit; i++) {
            if (buf[i] == '\r' && buf[i + 1] == '\n' && buf[i + 2] == '\r' && buf[i + 3] == '\n') {
                int bodyStart = i + 4;
                if (hasBinaryImageHeader(buf, bodyStart)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean hasBinaryImageHeader(byte[] buf, int offset) {
        int remaining = buf.length - offset;
        if (offset < 0 || remaining < 4) {
            return false;
        }
        // PNG: 89 50 4E 47 0D 0A 1A 0A
        if (remaining >= 8
                && (buf[offset] & 0xFF) == 0x89 && buf[offset + 1] == 0x50 && buf[offset + 2] == 0x4E && buf[offset + 3] == 0x47
                && buf[offset + 4] == 0x0D && buf[offset + 5] == 0x0A && buf[offset + 6] == 0x1A && buf[offset + 7] == 0x0A) {
            return true;
        }
        // JPEG: FF D8 FF + valid marker (>= C0)
        if ((buf[offset] & 0xFF) == 0xFF && (buf[offset + 1] & 0xFF) == 0xD8 && (buf[offset + 2] & 0xFF) == 0xFF
                && (buf[offset + 3] & 0xFF) >= 0xC0) {
            return true;
        }
        // GIF87a / GIF89a
        if (remaining >= 6
                && buf[offset] == 'G' && buf[offset + 1] == 'I' && buf[offset + 2] == 'F' && buf[offset + 3] == '8'
                && (buf[offset + 4] == '7' || buf[offset + 4] == '9') && buf[offset + 5] == 'a') {
            return true;
        }
        // WebP: RIFF....WEBP
        return remaining >= 12
                && buf[offset] == 'R' && buf[offset + 1] == 'I' && buf[offset + 2] == 'F' && buf[offset + 3] == 'F'
                && buf[offset + 8] == 'W' && buf[offset + 9] == 'E' && buf[offset + 10] == 'B' && buf[offset + 11] == 'P';
    }

    static String formatSanitizedPostSample(com.microsoft.playwright.Request req, int status) {
        if (req == null) return "";
        try {
            String urlNoQuery = Objects.toString(req.url(), "").split("[?#]", 2)[0];
            String host = extractUrlHost(urlNoQuery);
            String path = extractUrlPath(urlNoQuery);
            String safePath = sanitizePathStructureForDiag(path);
            Map<String, String> headers = readRequestSyncHeadersSafely(req);
            String ctBucket = resolveContentTypeBucket(headers);
            if ("other".equals(ctBucket)) {
                ctBucket = resolveContentTypeBucket(readRequestAllHeadersSafely(req));
            }
            return req.method().toUpperCase(Locale.ROOT) + " " + status + " " + ctBucket + " " + host + safePath;
        } catch (Throwable ignored) {
            return "";
        }
    }

    private static String resolveContentTypeBucket(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return "other";
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if ("content-type".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                String ct = entry.getValue().toLowerCase(Locale.ROOT);
                if (ct.contains("multipart/form-data")) return "multipart";
                if (ct.contains("image/")) return "image";
                if (ct.contains("octet-stream")) return "bin";
                if (ct.contains("json")) return "json";
                if (ct.contains("form-urlencoded")) return "form";
                if (ct.startsWith("text/")) return "text";
                break;
            }
        }
        return "other";
    }

    private static String sanitizePathStructureForDiag(String path) {
        if (path == null || path.isBlank()) return "/";
        String[] parts = path.split("/");
        StringBuilder sb = new StringBuilder();
        int kept = 0;
        for (String p : parts) {
            if (p == null || p.isBlank()) continue;
            if (++kept > 6) break;
            sb.append('/');
            // 抹除任何包含数字或超长随机标识的路径段，仅保留纯字母/下划线/点后缀的接口结构名
            if (p.length() > 24 || p.matches(".*\\d.*")) {
                sb.append('*');
            } else {
                sb.append(p.replaceAll("[^A-Za-z._-]", "*"));
            }
        }
        return sb.isEmpty() ? "/" : sb.toString();
    }

    private static Map<String, String> readRequestSyncHeadersSafely(com.microsoft.playwright.Request req) {
        try {
            return req.headers();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Map<String, String> readRequestAllHeadersSafely(com.microsoft.playwright.Request req) {
        try {
            Map<String, String> all = req.allHeaders();
            if (all != null && !all.isEmpty()) {
                return all;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean hasBinaryUploadContentType(Map<String, String> headers) {
        if (headers == null || headers.isEmpty()) return false;
        for (Map.Entry<String, String> entry : headers.entrySet()) {
            if ("content-type".equalsIgnoreCase(entry.getKey()) && entry.getValue() != null) {
                String ct = entry.getValue().toLowerCase(Locale.ROOT);
                if (ct.contains("multipart/form-data")
                        || ct.contains("image/")
                        || ct.contains("application/octet-stream")) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String extractUrlHost(String urlNoQuery) {
        if (urlNoQuery == null || urlNoQuery.isBlank()) return "";
        int schemeIdx = urlNoQuery.indexOf("://");
        if (schemeIdx < 0) return "";
        int start = schemeIdx + 3;
        int slashIdx = urlNoQuery.indexOf('/', start);
        String authority = slashIdx >= 0 ? urlNoQuery.substring(start, slashIdx) : urlNoQuery.substring(start);
        int atIdx = authority.lastIndexOf('@');
        if (atIdx >= 0) authority = authority.substring(atIdx + 1);
        int colonIdx = authority.indexOf(':');
        if (colonIdx >= 0) authority = authority.substring(0, colonIdx);
        return authority.trim().toLowerCase(Locale.ROOT);
    }

    private static String extractUrlPath(String urlNoQuery) {
        if (urlNoQuery == null || urlNoQuery.isBlank()) return "";
        int schemeIdx = urlNoQuery.indexOf("://");
        if (schemeIdx >= 0) {
            int slashIdx = urlNoQuery.indexOf('/', schemeIdx + 3);
            return slashIdx >= 0 ? urlNoQuery.substring(slashIdx) : "";
        }
        return urlNoQuery;
    }

    private void recordBossImageReceiptDiag(
            ImageResumeOutcome outcome,
            JSONObject baseline,
            JSONObject lastState,
            boolean observedSending,
            boolean observedUploadOk,
            boolean observedPreviewToRemote,
            int uploadRespSeen,
            int inFlightAtEnd,
            int elapsedSeconds,
            Page targetPage,
            ImageReceiptProbeContext probeCtx
    ) {
        if (diagnosticsService == null || !diagnosticsService.isEnabled()) {
            return;
        }
        try {
            int beforeImg = baseline != null ? baseline.optInt("imageCount", 0) : 0;
            int afterImg = lastState != null ? lastState.optInt("imageCount", 0) : 0;
            boolean rootFound = lastState != null && lastState.optBoolean("rootFound", false);
            boolean localPreview = lastState != null && lastState.optBoolean("lastImageLocalPreview", false);
            String rawStatus = lastState != null ? lastState.optString("status", "") : "";
            boolean statusDelivered = lastState != null && isDeliveredOrReadReceiptStatus(rawStatus);
            boolean stateSending = lastState != null && lastState.optBoolean("sending", false);
            boolean stateFailed = lastState != null && lastState.optBoolean("failed", false);
            String statusBucket = classifyImageStatusBucket(rawStatus, stateSending, stateFailed);
            if (!diagnosticsService.isDetailedEnabled()) {
                if (outcome != ImageResumeOutcome.UNCONFIRMED) {
                    return;
                }
                Map<String, Object> basicMeta = new LinkedHashMap<>();
                basicMeta.put("elapsedMs", Math.max(0L, elapsedSeconds * 1000L));
                basicMeta.put("beforeImgCount", beforeImg);
                basicMeta.put("afterImgCount", afterImg);
                basicMeta.put("rootFound", rootFound ? 1 : 0);
                basicMeta.put("statusDelivered", statusDelivered ? 1 : 0);
                basicMeta.put("uploadRespSeen", Math.max(0, uploadRespSeen));
                basicMeta.put("localPreview", localPreview ? 1 : 0);
                diagnosticsService.record(
                        "boss",
                        com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_DELIVER_DIAG,
                        "WARN",
                        "BOSS_IMAGE_UNCONFIRMED",
                        "操作记录 · BOSS_IMAGE_UNCONFIRMED",
                        basicMeta
                );
                return;
            }
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("outcome", outcome != null ? outcome.name() : "UNKNOWN");
            meta.put("rootFound", rootFound);
            meta.put("beforeImgCount", beforeImg);
            meta.put("afterImgCount", afterImg);
            meta.put("beforeOwnCount", baseline != null ? baseline.optInt("totalOwnCount", 0) : 0);
            meta.put("afterOwnCount", lastState != null ? lastState.optInt("totalOwnCount", 0) : 0);
            meta.put("lastOwnIsImage", lastState != null && lastState.optBoolean("lastOwnIsImage", false));
            meta.put("localPreview", localPreview);
            meta.put("lastImageRemoteUrl", lastState != null && lastState.optBoolean("lastImageRemoteUrl", false));
            meta.put("lastSrcScheme", lastState != null ? lastState.optString("lastSrcScheme", "none") : "none");
            meta.put("statusDelivered", statusDelivered);
            meta.put("statusBucket", statusBucket);
            meta.put("sending", stateSending);
            meta.put("failed", stateFailed);
            meta.put("observedSending", observedSending);
            meta.put("observedUploadOk", observedUploadOk);
            meta.put("observedPreviewToRemote", observedPreviewToRemote);
            meta.put("uploadRespSeen", uploadRespSeen);
            int allPostRespSeen = probeCtx != null ? Math.max(0, probeCtx.allPostRespSeen.get()) : 0;
            meta.put("allPostRespSeen", allPostRespSeen);
            if (probeCtx != null) {
                meta.put("locateStage", probeCtx.locateStage);
                meta.put("locateMs", probeCtx.locateMs);
                meta.put("baselineWaitMs", probeCtx.baselineWaitMs);
                meta.put("wsWaitMs", probeCtx.wsWaitMs);
                if (probeCtx.otherBossChatTabsOpen >= 0) {
                    meta.put("otherBossChatTabsOpen", probeCtx.otherBossChatTabsOpen);
                }
                if (probeCtx.chatHeaderMatch != null && !probeCtx.chatHeaderMatch.isBlank()) {
                    meta.put("chatHeaderMatch", probeCtx.chatHeaderMatch);
                }
                if (probeCtx.pageUrlPath != null && !probeCtx.pageUrlPath.isBlank()) {
                    meta.put("pageUrlPath", probeCtx.pageUrlPath);
                }
                if (probeCtx.wsTracker != null) {
                    meta.putAll(probeCtx.wsTracker.snapshotDetailed(targetPage));
                }
                if (!probeCtx.uploadRespSamples.isEmpty()) {
                    synchronized (probeCtx.uploadRespSamples) {
                        meta.put("uploadSamples", String.join(" | ", probeCtx.uploadRespSamples));
                    }
                }
                if (!probeCtx.detailedPostSamples.isEmpty()) {
                    synchronized (probeCtx.detailedPostSamples) {
                        meta.put("postSamples", String.join(" | ", probeCtx.detailedPostSamples));
                    }
                }
                if (probeCtx.detailedFailureProbe != null) {
                    meta.put("lastImgLoaded", probeCtx.detailedFailureProbe.optBoolean("lastImgLoaded", false));
                    meta.put("lastImgWidth", probeCtx.detailedFailureProbe.optInt("lastImgWidth", 0));
                    String cls = probeCtx.detailedFailureProbe.optString("bubbleClasses", "");
                    if (!cls.isBlank()) {
                        meta.put("lastBubbleClasses", cls);
                    }
                    meta.put("visibleNoticeCount", probeCtx.detailedFailureProbe.optInt("visibleNoticeCount", 0));
                    meta.put("toastCategory", probeCtx.detailedFailureProbe.optString("toastCategory", "none"));
                }
                if (!probeCtx.timeline.isEmpty()) {
                    synchronized (probeCtx.timeline) {
                        meta.put("timeline", String.join(" ; ", probeCtx.timeline));
                    }
                }
            }
            meta.put("inFlightAtEnd", inFlightAtEnd);
            meta.put("elapsedSeconds", elapsedSeconds);
            String level = outcome == ImageResumeOutcome.SENT ? "INFO" : "WARN";
            String summary = String.format(
                    "Boss 图片简历回执=%s（root=%s, img=%d->%d, uploadOk=%s, status=%s, inFlight=%d, wsOpen=%s, otherChat=%s, elapsed=%ds）",
                    meta.get("outcome"), rootFound,
                    beforeImg, afterImg,
                    observedUploadOk, statusBucket, inFlightAtEnd,
                    meta.getOrDefault("wsOpenAtEnd", 0),
                    meta.getOrDefault("otherBossChatTabsOpen", -1),
                    elapsedSeconds
            );
            diagnosticsService.record(
                    "boss",
                    com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_DELIVER_DIAG,
                    level,
                    "BOSS_IMAGE_RECEIPT",
                    summary,
                    meta
            );
        } catch (Throwable ignored) {}
    }

    static String formatSanitizedImageStateForLog(JSONObject state) {
        if (state == null) return "无法读取";
        return String.format(
                "rootFound=%s, imageCount=%d, totalOwnCount=%d, totalMessageCount=%d, sending=%s, failed=%s, lastOwnIsImage=%s, status=%s",
                state.optBoolean("rootFound", false),
                state.optInt("imageCount", 0),
                state.optInt("totalOwnCount", 0),
                state.optInt("totalMessageCount", 0),
                state.optBoolean("sending", false),
                state.optBoolean("failed", false),
                state.optBoolean("lastOwnIsImage", false),
                state.optString("status", "")
        );
    }

    /**
     * 等待图片真正进入本人消息列表尾部，而不是仅确认文件已选择；
     * 统一区分明确成功（SENT）、页面明确标错（FAILED）与超时/关页/无法排除历史记录（UNCONFIRMED）。
     */
    private ImageResumeOutcome waitForImageMessageSent(
            Page page,
            JSONObject initialBaseline,
            Set<String> initialBeforeKeys,
            AtomicBoolean observedUploadSuccess,
            AtomicInteger uploadRespSeen,
            Set<Request> inFlightUploads,
            ImageReceiptProbeContext probeCtx,
            String filename
    ) {
        JSONObject baseline = initialBaseline != null ? initialBaseline : new JSONObject();
        Set<String> beforeKeys = initialBeforeKeys != null ? new HashSet<>(initialBeforeKeys) : new HashSet<>();
        boolean baselineHadRoot = baseline.optBoolean("rootFound", false);
        boolean observedSendingTransition = false;
        boolean observedLocalPreviewBubble = false;
        String localPreviewMsgId = "";
        String localPreviewDomId = "";
        boolean observedPreviewToRemote = false;
        String verifiedRemoteMsgId = "";
        String verifiedRemoteDomId = "";
        String stableImageIdentity = "";
        long stableSinceNs = 0L;
        boolean observedRealClockSleep = false;
        JSONObject lastState = null;
        int stableSeconds = 0;
        String lastTimelineSig = "";
        for (int second = 1; second <= IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS; second++) {
            if (page.isClosed()) {
                log.warn("图片简历发送回执未确认：聊天页面在等待期间关闭，文件：{}", filename);
                if (probeCtx != null) {
                    probeCtx.addTimeline("t" + second + ":page_closed");
                }
                recordBossImageReceiptDiag(ImageResumeOutcome.UNCONFIRMED, baseline, lastState,
                        observedSendingTransition, observedUploadSuccess != null && observedUploadSuccess.get(),
                        observedPreviewToRemote,
                        uploadRespSeen != null ? uploadRespSeen.get() : 0,
                        inFlightUploads != null ? inFlightUploads.size() : 0, second,
                        page, probeCtx);
                return ImageResumeOutcome.UNCONFIRMED;
            }

            try {
                lastState = readOwnImageMessageState(page);
                boolean rootFound = lastState.optBoolean("rootFound", false);
                boolean failed = lastState.optBoolean("failed", false);
                boolean sending = lastState.optBoolean("sending", false);
                String status = lastState.optString("status", "");

                if (sending) {
                    observedSendingTransition = true;
                }
                // 上传前聊天容器尚未挂载，若此时首次挂载就已带非上传中历史图片，无法区分是否为历史记录，将其吸收为基线而非误判成功
                if (!baselineHadRoot && rootFound) {
                    baselineHadRoot = true;
                    boolean alreadyUploaded = observedUploadSuccess != null && observedUploadSuccess.get();
                    if (!sending && !failed && !alreadyUploaded && lastState.optInt("imageCount", 0) > 0) {
                        baseline = lastState;
                        beforeKeys = extractImageKeys(lastState);
                        stableSeconds = 0;
                        stableImageIdentity = "";
                        stableSinceNs = 0L;
                        long sleepStartNs = System.nanoTime();
                        PlaywrightUtil.sleep(1);
                        if (System.nanoTime() - sleepStartNs >= 200_000_000L) {
                            observedRealClockSleep = true;
                        }
                        continue;
                    }
                }

                boolean structuralTail = hasStructuralNewTailImage(baseline, beforeKeys, lastState);
                String currentMsgId = lastState.optString("lastImageMsgId", "");
                String currentDomId = lastState.optString("lastImageDomId", "");
                if (!structuralTail) {
                    // 本地预览或已确认远端气泡一旦消失，立即清空证据与稳定计数，防止后续异步加载出的历史图冒充
                    observedLocalPreviewBubble = false;
                    localPreviewMsgId = "";
                    localPreviewDomId = "";
                    observedPreviewToRemote = false;
                    verifiedRemoteMsgId = "";
                    verifiedRemoteDomId = "";
                    stableSeconds = 0;
                    stableImageIdentity = "";
                    stableSinceNs = 0L;
                } else {
                    if (lastState.optBoolean("lastImageLocalPreview", false)) {
                        if (observedPreviewToRemote) {
                            observedPreviewToRemote = false;
                            verifiedRemoteMsgId = "";
                            verifiedRemoteDomId = "";
                            stableSeconds = 0;
                            stableImageIdentity = "";
                            stableSinceNs = 0L;
                        }
                        observedLocalPreviewBubble = true;
                        localPreviewMsgId = currentMsgId;
                        localPreviewDomId = currentDomId;
                    } else if (observedPreviewToRemote) {
                        boolean stillSameVerifiedMessage = lastState.optBoolean("lastImageRemoteUrl", false)
                                && isSameImageMessageIdentity(verifiedRemoteMsgId, verifiedRemoteDomId, currentMsgId, currentDomId);
                        if (!stillSameVerifiedMessage) {
                            // 已转为远端地址的预览气泡若被其他历史图片接替，立即重置证据与稳定计数
                            observedPreviewToRemote = false;
                            verifiedRemoteMsgId = "";
                            verifiedRemoteDomId = "";
                            observedLocalPreviewBubble = false;
                            localPreviewMsgId = "";
                            localPreviewDomId = "";
                            stableSeconds = 0;
                            stableImageIdentity = "";
                            stableSinceNs = 0L;
                        }
                    } else if (observedLocalPreviewBubble && lastState.optBoolean("lastImageRemoteUrl", false)) {
                        if (isSameImageMessageIdentity(localPreviewMsgId, localPreviewDomId, currentMsgId, currentDomId)) {
                            // 同一条新气泡（优先比对消息 ID，无 ID 时比对同一 DOM 节点）先出现本地预览、后被平台原地替换为有效远端图片地址
                            observedPreviewToRemote = true;
                            verifiedRemoteMsgId = currentMsgId;
                            verifiedRemoteDomId = currentDomId;
                        } else {
                            observedLocalPreviewBubble = false;
                            localPreviewMsgId = "";
                            localPreviewDomId = "";
                            observedPreviewToRemote = false;
                            verifiedRemoteMsgId = "";
                            verifiedRemoteDomId = "";
                            stableSeconds = 0;
                            stableImageIdentity = "";
                            stableSinceNs = 0L;
                        }
                    } else if (observedLocalPreviewBubble) {
                        observedLocalPreviewBubble = false;
                        localPreviewMsgId = "";
                        localPreviewDomId = "";
                        stableSeconds = 0;
                        stableImageIdentity = "";
                        stableSinceNs = 0L;
                    }
                }

                boolean uploadOk = observedUploadSuccess != null && observedUploadSuccess.get();
                boolean hasNewTailImage = isCandidateNewTailImage(
                        baseline,
                        beforeKeys,
                        lastState,
                        observedSendingTransition,
                        uploadOk,
                        observedPreviewToRemote
                );
                int curUploadResp = uploadRespSeen != null ? uploadRespSeen.get() : 0;
                int curInFlight = inFlightUploads != null ? inFlightUploads.size() : 0;
                if (probeCtx != null && probeCtx.captureDetailed) {
                    String stBucket = classifyImageStatusBucket(status, sending, failed);
                    int wsClosed = probeCtx.wsTracker != null ? probeCtx.wsTracker.getWsClosedAfterSubmit(page) : 0;
                    int wsSent = probeCtx.wsTracker != null ? probeCtx.wsTracker.getWsFramesSentAfterSubmit(page) : 0;
                    int wsRecv = probeCtx.wsTracker != null ? probeCtx.wsTracker.getWsFramesRecvAfterSubmit(page) : 0;
                    String sig = lastState.optInt("imageCount", 0) + "|" + stBucket + "|" + curUploadResp
                            + "|" + curInFlight + "|" + wsClosed + "|" + (wsSent > 0 ? 1 : 0) + "|" + (wsRecv > 0 ? 1 : 0);
                    if (!sig.equals(lastTimelineSig)) {
                        lastTimelineSig = sig;
                        probeCtx.addTimeline(String.format(
                                "t%d:img=%d,st=%s,up=%d,inf=%d,ws=%d/%d/%d",
                                second, lastState.optInt("imageCount", 0), stBucket,
                                curUploadResp, curInFlight, wsSent, wsRecv, wsClosed
                        ));
                    }
                }
                if (hasNewTailImage && failed) {
                    log.error("图片简历发送失败，聊天消息显示失败状态，文件：{}，状态：{}", filename, status);
                    if (probeCtx != null && probeCtx.captureDetailed) {
                        probeCtx.detailedFailureProbe = probeDetailedImageBubbleAndToast(page);
                        probeCtx.addTimeline("t" + second + ":FAILED");
                    }
                    recordBossImageReceiptDiag(ImageResumeOutcome.FAILED, baseline, lastState,
                            observedSendingTransition, uploadOk, observedPreviewToRemote,
                            curUploadResp, curInFlight, second, page, probeCtx);
                    return ImageResumeOutcome.FAILED;
                }
                boolean hasInFlightUpload = curInFlight > 0;
                // 真实 Boss 聊天中 HTTP 秒传（quicklyUpload 200）只代表 CDN 拿到了图，不代表 IM 通道把图片送给了 HR；
                // 必须同时具备客观上传证据与明确 IM 送达/已读回执，防止未送达的乐观气泡被误判为 SENT（含图简）。
                boolean hasDeliveryReceipt = isDeliveredOrReadReceiptStatus(status);
                if (hasNewTailImage && hasDeliveryReceipt && !sending && !hasInFlightUpload) {
                    long nowNs = System.nanoTime();
                    String curStableId = !currentMsgId.isBlank()
                            ? currentMsgId
                            : (!currentDomId.isBlank() ? currentDomId : lastState.optString("lastImageKey", ""));
                    if (!curStableId.isBlank() && curStableId.equals(stableImageIdentity)) {
                        stableSeconds++;
                    } else {
                        stableImageIdentity = curStableId;
                        stableSeconds = 1;
                        stableSinceNs = nowNs;
                    }
                    long stableElapsedNs = stableSinceNs > 0L ? (nowNs - stableSinceNs) : 0L;
                    // 同一张新图片消息连续稳定满 3 秒（真实经过时长 >= 3s 且至少 4 次连续观察）后再确认完成，
                    // 覆盖先闪送达、2~3 秒后才变「发送失败」的延迟失败场景。
                    boolean metStableDuration = stableSeconds >= IMAGE_STABLE_REQUIRED_POLLS
                            && (!observedRealClockSleep || stableElapsedNs >= IMAGE_STABLE_MIN_ELAPSED_NANOS);
                    if (metStableDuration) {
                        log.info("图片简历已出现在本人聊天记录尾部，确认发送完成，文件：{}，状态：{}",
                                filename, status);
                        if (probeCtx != null) {
                            probeCtx.addTimeline("t" + second + ":SENT");
                        }
                        recordBossImageReceiptDiag(ImageResumeOutcome.SENT, baseline, lastState,
                                observedSendingTransition, uploadOk, observedPreviewToRemote,
                                curUploadResp, curInFlight, second, page, probeCtx);
                        return ImageResumeOutcome.SENT;
                    }
                } else {
                    stableSeconds = 0;
                    stableImageIdentity = "";
                    stableSinceNs = 0L;
                }
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Throwable probeError) {
                stableSeconds = 0;
                stableImageIdentity = "";
                stableSinceNs = 0L;
                log.debug("等待图片简历发送确认时读取聊天状态失败（第{}秒）：{}", second, probeError.getMessage());
            }
            long sleepStartNs = System.nanoTime();
            PlaywrightUtil.sleep(1);
            if (System.nanoTime() - sleepStartNs >= 200_000_000L) {
                observedRealClockSleep = true;
            }
        }

        log.warn("图片简历已选择，但{}秒内没有确认出现在本人聊天记录尾部，标记为待核对。文件：{}，脱敏状态：{}",
                IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS,
                filename,
                formatSanitizedImageStateForLog(lastState));
        if (probeCtx != null && probeCtx.captureDetailed) {
            probeCtx.detailedFailureProbe = probeDetailedImageBubbleAndToast(page);
            probeCtx.addTimeline("t" + IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS + ":UNCONFIRMED");
        }
        recordBossImageReceiptDiag(ImageResumeOutcome.UNCONFIRMED, baseline, lastState,
                observedSendingTransition, observedUploadSuccess != null && observedUploadSuccess.get(),
                observedPreviewToRemote,
                uploadRespSeen != null ? uploadRespSeen.get() : 0,
                inFlightUploads != null ? inFlightUploads.size() : 0, IMAGE_SEND_CONFIRM_TIMEOUT_SECONDS,
                page, probeCtx);
        return ImageResumeOutcome.UNCONFIRMED;
    }

    /**
     * 读取 Boss 聊天区本人图片消息的数量、页面内不可逆哈希指纹、尾部位置及发送状态。
     * item-myself 是本人消息，item-friend 是招聘者消息；只检查 message-content，避免把头像误判为图片消息。
     * 所有图片地址与消息标识均在页面端哈希，绝不回传原始 URL 或签名参数。
     */
    private JSONObject readOwnImageMessageState(Page page) {
        String probeScript = """
                () => {
                  const root = document.querySelector('.chat-message .im-list')
                    || document.querySelector('.chat-record');
                  if (!root) {
                    return JSON.stringify({
                      imageCount: 0, totalOwnCount: 0, totalMessageCount: 0,
                      sending: false, failed: false, status: '', rootFound: false,
                      lastOwnIsImage: false, lastImageKey: '', lastImageMsgId: '', lastImageDomId: '',
                      lastImageHistorical: false, lastImageLocalPreview: false,
                      lastImageRemoteUrl: false, hasOwnTextBeforeLastImage: false, imageKeys: []
                    });
                  }

                  const domNodeIdOf = (item) => {
                    if (!item) return '';
                    if (!window.__zeqiImgDomMap) {
                      window.__zeqiImgDomMap = new WeakMap();
                      window.__zeqiImgDomSeq = 0;
                    }
                    let tok = window.__zeqiImgDomMap.get(item);
                    if (!tok) {
                      window.__zeqiImgDomSeq = (window.__zeqiImgDomSeq || 0) + 1;
                      tok = 'dom:' + window.__zeqiImgDomSeq;
                      window.__zeqiImgDomMap.set(item, tok);
                    }
                    return tok;
                  };

                  const hashText = (str) => {
                    let h1 = 0x811c9dc5;
                    let h2 = 0x9e3779b9;
                    for (let i = 0; i < str.length; i++) {
                      const c = str.charCodeAt(i);
                      h1 = Math.imul(h1 ^ c, 16777619);
                      h2 = Math.imul(h2 ^ (c + i), 2246822507);
                    }
                    return ((h1 >>> 0).toString(16).padStart(8, '0') + (h2 >>> 0).toString(16).padStart(8, '0'));
                  };
                  const allMessages = Array.from(root.querySelectorAll('li.message-item'));
                  const ownMessages = allMessages.filter(item => item.classList.contains('item-myself'));
                  const findContent = (item) =>
                    item.querySelector('.message-content')
                      || item.querySelector('.text, .message-text, .img-box, .image-box');
                  const findContentImage = (content) => {
                    if (!content) return null;
                    const imgs = Array.from(content.querySelectorAll('img'));
                    return imgs.find(img => {
                      const cls = typeof img.className === 'string' ? img.className.toLowerCase() : '';
                      return !/emoji|face|avatar/.test(cls);
                    }) || null;
                  };
                  const isImageItem = (item) => {
                    const content = findContent(item);
                    if (!content) return false;
                    if (findContentImage(content)) return true;
                    return Boolean(content.querySelector(
                      '[class*="image-content"], [class*="message-image"], [class*="message-img"], ' +
                      '[class*="picture"], [style*="background-image"]'
                    ));
                  };
                  const readImageSrc = (item) => {
                    const img = findContentImage(findContent(item));
                    if (!img) return '';
                    return (img.currentSrc || img.getAttribute('src') || img.src || '').trim();
                  };
                  const msgIdOfItem = (item) => {
                    const id = item.getAttribute('data-mid')
                      || item.getAttribute('data-msg-id')
                      || item.getAttribute('data-id')
                      || (item.dataset ? (item.dataset.mid || item.dataset.msgId || item.dataset.id) : '')
                      || item.id
                      || '';
                    return id ? ('id:' + hashText(String(id).trim())) : '';
                  };
                  const keyOfImage = (item, idx) => {
                    const hashedId = msgIdOfItem(item);
                    if (hashedId) return hashedId;
                    const src = readImageSrc(item);
                    const content = findContent(item);
                    const bgEl = !src && content ? content.querySelector('[style*="background-image"]') : null;
                    const bg = bgEl ? (bgEl.getAttribute('style') || '').trim() : '';
                    if (src) return 'h:' + hashText(src) + ':' + src.length;
                    if (bg) return 'b:' + hashText(bg) + ':' + bg.length;
                    return 'idx:' + idx;
                  };
                  const isHistoricalItem = (item) => {
                    const attrHist = (item.getAttribute('data-history') || '').toLowerCase();
                    if (attrHist === 'true' || attrHist === '1') return true;
                    const cls = typeof item.className === 'string' ? item.className.toLowerCase() : '';
                    if (/\\bhistory\\b|msg-history|old-message/.test(cls)) return true;
                    const timeEl = item.querySelector('.time, .message-time, .msg-time');
                    const timeTxt = timeEl ? (timeEl.textContent || '').trim() : '';
                    if (timeTxt && /(昨天|前天|星期|周[一二三四五六日天]|\\d{4}[-/.年]\\d{1,2}|\\d{1,2}[月\\/-]\\d{1,2})/.test(timeTxt)) {
                      return true;
                    }
                    return false;
                  };

                  const imageMessages = [];
                  const imageKeys = [];
                  let lastImageOwnIdx = -1;
                  ownMessages.forEach((item, idx) => {
                    if (isImageItem(item)) {
                      imageMessages.push(item);
                      imageKeys.push(keyOfImage(item, idx));
                      lastImageOwnIdx = idx;
                    }
                  });

                  const lastOwn = ownMessages.length > 0 ? ownMessages[ownMessages.length - 1] : null;
                  const lastOwnIsImage = Boolean(lastOwn && isImageItem(lastOwn));
                  const last = imageMessages.length > 0 ? imageMessages[imageMessages.length - 1] : null;
                  if (!last) {
                    return JSON.stringify({
                      imageCount: 0,
                      totalOwnCount: ownMessages.length,
                      totalMessageCount: allMessages.length,
                      sending: false,
                      failed: false,
                      status: '',
                      rootFound: true,
                      lastOwnIsImage: false,
                      lastImageKey: '',
                      lastImageMsgId: '',
                      lastImageDomId: '',
                      lastImageHistorical: false,
                      lastImageLocalPreview: false,
                      lastImageRemoteUrl: false,
                      hasOwnTextBeforeLastImage: false,
                      imageKeys: []
                    });
                  }

                  const lastSrc = readImageSrc(last);
                  const lastImageLocalPreview = Boolean(lastSrc && /^(blob:|data:image\\/)/i.test(lastSrc));
                  const lastImageRemoteUrl = Boolean(lastSrc && /^(https?:)?\\/\\//i.test(lastSrc));
                  const lastSrcScheme = !lastSrc ? 'none'
                    : /^https:\\/\\//i.test(lastSrc) ? 'https'
                    : /^http:\\/\\//i.test(lastSrc) ? 'http'
                    : /^\\/\\//.test(lastSrc) ? 'proto-rel'
                    : /^blob:/i.test(lastSrc) ? 'blob'
                    : /^data:image\\//i.test(lastSrc) ? 'data'
                    : 'other';
                  const lastImageMsgId = msgIdOfItem(last);
                  const lastImageDomId = domNodeIdOf(last);
                  let hasOwnTextBeforeLastImage = false;
                  for (let j = 0; j < lastImageOwnIdx; j++) {
                    if (!isImageItem(ownMessages[j])) {
                      hasOwnTextBeforeLastImage = true;
                      break;
                    }
                  }

                  const isVisibleNode = (el) => {
                    if (!el || !el.isConnected) return false;
                    const ownCs = window.getComputedStyle ? window.getComputedStyle(el) : null;
                    if (ownCs && (ownCs.visibility === 'hidden' || ownCs.visibility === 'collapse')) return false;
                    let cur = el;
                    while (cur && cur.nodeType === 1) {
                      if (cur.hidden) return false;
                      const cs = window.getComputedStyle ? window.getComputedStyle(cur) : null;
                      if (cs) {
                        if (cs.display === 'none') return false;
                        const op = parseFloat(cs.opacity);
                        if (!Number.isNaN(op) && op <= 0.01) return false;
                      }
                      cur = cur.parentElement;
                    }
                    if (typeof el.getBoundingClientRect === 'function') {
                      const rect = el.getBoundingClientRect();
                      if (rect.width <= 1 || rect.height <= 1) return false;
                    }
                    return true;
                  };
                  const visibleTextOf = (el) => {
                    if (!isVisibleNode(el)) return '';
                    let out = '';
                    for (const child of Array.from(el.childNodes || [])) {
                      if (child.nodeType === 3) {
                        out += child.nodeValue || '';
                      } else if (child.nodeType === 1) {
                        out += visibleTextOf(child);
                      }
                    }
                    return out.trim();
                  };
                  const STATUS_TEXT_RE = /^(送达|已送达|已读|未读|上传中|发送中|发送失败|上传失败|重新发送|点击重试)$/;
                  const readPseudoStatus = (el) => {
                    if (!isVisibleNode(el) || !window.getComputedStyle) return '';
                    for (const pseudo of ['::before', '::after']) {
                      try {
                        const raw = window.getComputedStyle(el, pseudo).content || '';
                        const cleaned = raw.replace(/^['"]|['"]$/g, '').trim();
                        if (cleaned && STATUS_TEXT_RE.test(cleaned)) return cleaned;
                      } catch (_) {}
                    }
                    return '';
                  };
                  const readStatusText = (item) => {
                    const contentEl = findContent(item);
                    const directNodes = Array.from(item.querySelectorAll('.message-status, .msg-status, .read-status, .status-delivery, .status-read, [class*="status"]'));
                    for (const direct of directNodes) {
                      if (contentEl && (direct === contentEl || direct.contains(contentEl))) continue;
                      const t = visibleTextOf(direct) || readPseudoStatus(direct);
                      if (t && t.length <= 12) return t;
                    }
                    const leafNodes = Array.from(item.querySelectorAll('span, div, em, i, p'));
                    for (const el of leafNodes) {
                      if (contentEl && (el === contentEl || el.contains(contentEl))) continue;
                      if (el.children && el.children.length > 0) continue;
                      if (!isVisibleNode(el)) continue;
                      const t = (el.textContent || '').trim() || readPseudoStatus(el);
                      if (STATUS_TEXT_RE.test(t)) {
                        return t;
                      }
                    }
                    return '';
                  };
                  const status = readStatusText(last);
                  const visibleNodes = [last, ...Array.from(last.querySelectorAll('*'))].filter(isVisibleNode);
                  const classText = visibleNodes
                    .map(el => typeof el.className === 'string' ? el.className : '')
                    .join(' ')
                    .toLowerCase();
                  const messageText = visibleTextOf(last);
                  const sending = /uploading|sending|upload-progress|send-progress|msg-loading|status-loading/.test(classText)
                    || /上传中|发送中/.test(messageText + status);
                  const failed = /upload-fail|upload-error|send-fail|send-error|message-fail|msg-fail|status-fail|icon-fail|fail-icon|icon-error|error-icon|resend|retry/.test(classText)
                    || /上传失败|发送失败|重新发送|点击重试/.test(messageText + status);

                  return JSON.stringify({
                    imageCount: imageMessages.length,
                    totalOwnCount: ownMessages.length,
                    totalMessageCount: allMessages.length,
                    sending,
                    failed,
                    status,
                    rootFound: true,
                    lastOwnIsImage,
                    lastImageKey: imageKeys[imageKeys.length - 1] || '',
                    lastImageMsgId,
                    lastImageDomId,
                    lastImageHistorical: isHistoricalItem(last),
                    lastImageLocalPreview,
                    lastImageRemoteUrl,
                    lastSrcScheme,
                    hasOwnTextBeforeLastImage,
                    imageKeys
                  });
                }
                """;

        try {
            for (Frame frame : page.frames()) {
                if (frame.isDetached()) {
                    continue;
                }
                try {
                    Object stateJson = frame.evaluate(probeScript);
                    JSONObject state = new JSONObject(String.valueOf(stateJson));
                    if (state.optBoolean("rootFound", false)) {
                        return state;
                    }
                } catch (SecurityVerifyPausedException e) {
                    throw e;
                } catch (Throwable staleFrame) {
                    // frame 正在替换时忽略，本轮按未找到聊天记录处理。
                }
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Throwable frameListError) {
            log.debug("读取聊天图片状态时页面正在切换：{}", frameListError.getMessage());
        }
        return new JSONObject()
                .put("imageCount", 0)
                .put("totalOwnCount", 0)
                .put("totalMessageCount", 0)
                .put("sending", false)
                .put("failed", false)
                .put("status", "")
                .put("rootFound", false)
                .put("lastOwnIsImage", false)
                .put("lastImageKey", "")
                .put("lastImageMsgId", "")
                .put("lastImageDomId", "")
                .put("lastImageHistorical", false)
                .put("imageKeys", new org.json.JSONArray());
    }

    static boolean isSameImageMessageIdentity(String prevMsgId, String prevDomId, String curMsgId, String curDomId) {
        boolean prevHasId = prevMsgId != null && !prevMsgId.isBlank();
        boolean curHasId = curMsgId != null && !curMsgId.isBlank();
        if (prevHasId && curHasId) {
            return prevMsgId.equals(curMsgId);
        }
        if (!prevHasId && !curHasId) {
            return prevDomId != null && !prevDomId.isBlank() && prevDomId.equals(curDomId);
        }
        return false;
    }

    /**
     * 检查岗位薪资是否符合预期
     *
     * @return boolean
     * true 不符合预期
     * false 符合预期
     * 期望的最低薪资如果比岗位最高薪资还小，则不符合（薪资给的太少）
     * 期望的最高薪资如果比岗位最低薪资还小，则不符合(要求太高满足不了)
     */
    private boolean isSalaryNotExpected(String salary) {
        try {
            // 1. 如果没有期望薪资范围，直接返回 false，表示"薪资并非不符合预期"
            List<Integer> expectedSalary = config.getExpectedSalary();
            if (!hasExpectedSalary(expectedSalary)) {
                return false;
            }

            // 2. 清理薪资文本（比如去掉 "·15薪"）
            salary = removeYearBonusText(salary);

            // 3. 如果薪资格式不符合预期（如缺少 "K" / "k"），直接返回 true，表示"薪资不符合预期"
            if (!isSalaryInExpectedFormat(salary)) {
                return true;
            }

            // 4. 进一步清理薪资文本，比如去除 "K"、"k"、"·" 等
            salary = cleanSalaryText(salary);

            // 5. 判断是 "月薪" 还是 "日薪"
            String jobType = detectJobType(salary);
            salary = removeDayUnitIfNeeded(salary); // 如果是按天，则去除 "元/天"

            // 6. 解析薪资范围并检查是否超出预期
            Integer[] jobSalaryRange = parseSalaryRange(salary);
            return isSalaryOutOfRange(jobSalaryRange,
                    getMinimumSalary(expectedSalary),
                    getMaximumSalary(expectedSalary),
                    jobType);

        } catch (Exception e) {
            log.error("岗位薪资获取异常！薪资文本【{}】,异常信息【{}】", salary, e.getMessage(), e);
            // 出错时，您可根据业务需求决定返回 true 或 false
            // 这里假设出错时无法判断，视为不满足预期 => 返回 true
            return true;
        }
    }

    /**
     * 是否存在有效的期望薪资范围
     */
    private boolean hasExpectedSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty();
    }

    /**
     * 去掉年终奖信息，如 "·15薪"、"·13薪"。
     */
    private String removeYearBonusText(String salary) {
        if (salary.contains("薪")) {
            // 使用正则去除 "·任意数字薪"
            return salary.replaceAll("·\\d+薪", "");
        }
        return salary;
    }

    /**
     * 判断是否是按天计薪，如发现 "元/天" 则认为是日薪
     */
    private String detectJobType(String salary) {
        if (salary.contains("元/天")) {
            return "day";
        }
        return "mouth";
    }

    /**
     * 如果是日薪，则去除 "元/天"
     */
    private String removeDayUnitIfNeeded(String salary) {
        if (salary.contains("元/天")) {
            return salary.replaceAll("元/天", "");
        }
        return salary;
    }

    private Integer getMinimumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && !expectedSalary.isEmpty() ? expectedSalary.get(0) : null;
    }

    private Integer getMaximumSalary(List<Integer> expectedSalary) {
        return expectedSalary != null && expectedSalary.size() > 1 ? expectedSalary.get(1) : null;
    }

    private boolean isSalaryInExpectedFormat(String salaryText) {
        return salaryText.contains("K") || salaryText.contains("k") || salaryText.contains("元/天");
    }

    private String cleanSalaryText(String salaryText) {
        salaryText = salaryText.replace("K", "").replace("k", "");
        int dotIndex = salaryText.indexOf('·');
        if (dotIndex != -1) {
            salaryText = salaryText.substring(0, dotIndex);
        }
        return salaryText;
    }

    private boolean isSalaryOutOfRange(Integer[] jobSalary, Integer miniSalary, Integer maxSalary,
                                       String jobType) {
        if (jobSalary == null) {
            return true;
        }
        if (miniSalary == null) {
            return false;
        }
        if (Objects.equals("day", jobType)) {
            // 期望薪资转为平均每日的工资
            maxSalary = BigDecimal.valueOf(maxSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
            miniSalary = BigDecimal.valueOf(miniSalary).multiply(BigDecimal.valueOf(1000))
                    .divide(BigDecimal.valueOf(21.75), 0, RoundingMode.HALF_UP).intValue();
        }
        // 如果职位薪资下限低于期望的最低薪资，返回不符合
        if (jobSalary[1] < miniSalary) {
            return true;
        }
        // 如果职位薪资上限高于期望的最高薪资，返回不符合
        return maxSalary != null && jobSalary[0] > maxSalary;
    }

    public boolean containsDeadStatus(String activeTimeText, List<String> deadStatus) {
        for (String status : deadStatus) {
            if (activeTimeText.contains(status)) {
                return true;// 一旦找到包含的值，立即返回 true
            }
        }
        return false;// 如果没有找到，返回 false
    }

    /** AI 生成结果：skipCurrentJob=true 表示只跳过当前岗位，不影响同企业的其他岗位。 */
    public record AiMessageDecision(boolean skipCurrentJob, String message) {}

    /** 最终打招呼文案决策结果（供定制开场白直发与常规打招呼共用，公开便于单测断言优先级）。 */
    public record DeliveryGreetingDecision(boolean skipCurrentJob, String message, boolean usedCustomGreeting) {}

    public static DeliveryGreetingDecision resolveDeliveryGreeting(
            boolean repeatChat,
            String repeatMessage,
            String customGreeting,
            boolean shouldInvokeRuntimeAi,
            java.util.function.Supplier<AiMessageDecision> runtimeAiSupplier,
            String defaultSayHi
    ) {
        if (customGreeting != null && !customGreeting.isBlank()) {
            return new DeliveryGreetingDecision(false, customGreeting.trim(), true);
        }
        if (repeatChat) {
            return new DeliveryGreetingDecision(false, repeatMessage, false);
        }
        if (shouldInvokeRuntimeAi && runtimeAiSupplier != null) {
            AiMessageDecision decision = runtimeAiSupplier.get();
            if (decision != null && decision.skipCurrentJob()) {
                return new DeliveryGreetingDecision(true, null, false);
            }
            if (decision != null && decision.message() != null && !decision.message().isBlank()) {
                return new DeliveryGreetingDecision(false, decision.message(), false);
            }
        }
        return new DeliveryGreetingDecision(false, defaultSayHi, false);
    }

    private static final int MAX_GREETING_INTRODUCE_CHARS = 2400;

    /**
     * 构造发送给外部 AI 模型的打招呼提示词（公开便于单测直接断言外发脱敏结果）。
     */
    public static String buildSanitizedAiGreetingPrompt(
            String rawIntroduce,
            String promptTemplate,
            String keyword,
            String jobName,
            String jd,
            String fallbackSayHi
    ) {
        String sanitizedIntroduce = ResumeSanitizer.sanitizeForExternalAi(rawIntroduce);
        if (sanitizedIntroduce.length() > MAX_GREETING_INTRODUCE_CHARS) {
            sanitizedIntroduce = sanitizedIntroduce.substring(0, MAX_GREETING_INTRODUCE_CHARS) + "…";
        }
        String sanitizedFallback = ResumeSanitizer.sanitizeForExternalAi(fallbackSayHi);
        if (promptTemplate != null && !promptTemplate.isBlank()) {
            return String.format(promptTemplate, sanitizedIntroduce, keyword, jobName, jd, sanitizedFallback);
        }
        return buildDefaultPrompt(sanitizedIntroduce, keyword, jobName, jd, sanitizedFallback);
    }

    private AiMessageDecision generateAiMessage(
            String keyword,
            String jobName,
            String jd,
            ResumeResolutionService.ResolvedResumeSnapshot snapshot,
            String fallbackSayHi
    ) {
        try {
            AiEntity aiConfig = aiService.getAiConfig();
            String rawIntroduce = snapshot != null
                    ? snapshot.aiBackgroundIntroduce()
                    : (aiConfig != null ? aiConfig.getIntroduce() : null);
            String prompt = aiConfig != null ? aiConfig.getPrompt() : null;
            String requestMessage = buildSanitizedAiGreetingPrompt(rawIntroduce, prompt, keyword, jobName, jd, fallbackSayHi);
            String result = aiService.sendRequest(requestMessage);
            if (result == null || result.isBlank()) {
                return new AiMessageDecision(false, fallbackSayHi);
            }
            if (isAiRejectResponse(result)) {
                return new AiMessageDecision(true, null);
            }
            return new AiMessageDecision(false, result);
        } catch (Exception e) {
            log.warn("AI请求失败，使用原有打招呼语: {}", e.getMessage());
            return new AiMessageDecision(false, fallbackSayHi);
        }
    }

    /**
     * 只把独立的 false（允许引号、反引号和常见句末标点）识别为拒绝，
     * 避免正常招呼语中偶然出现 false 字样时误跳过企业。
     */
    public static boolean isAiRejectResponse(String result) {
        return result != null
                && result.trim().matches("(?i)^[*`'\"\\s]*false[*`'\"。.!！\\s]*$");
    }

    private static String buildDefaultPrompt(String introduce, String keyword, String jobName, String jd,
                                             String fallbackSayHi) {
        return "请基于以下信息生成简洁友好的中文打招呼语，不超过60字：\n" +
                "个人介绍：" + introduce + "\n" +
                "关键词：" + keyword + "\n" +
                "职位名称：" + jobName + "\n" +
                "职位描述：" + jd + "\n" +
                "参考语：" + fallbackSayHi;
    }

    private Integer[] parseSalaryRange(String salaryText) {
        try {
            return Arrays.stream(salaryText.split("-")).map(s -> s.replaceAll("[^0-9]", "")) // 去除非数字字符
                    .map(Integer::parseInt) // 转换为Integer
                    .toArray(Integer[]::new); // 转换为Integer数组
        } catch (Exception e) {
            log.error("薪资解析异常！{}", e.getMessage(), e);
        }
        return null;
    }

    /** wait_time 没配或配得不合法时用的秒数 */
    private static final int DEFAULT_WAIT_TIME_SECONDS = 10;

    /**
     * 取配置里的 wait_time（秒），非法值一律退回默认值。
     */
    private int resolveWaitTimeSeconds() {
        try {
            String raw = config == null ? null : config.getWaitTime();
            if (raw != null && !raw.isBlank()) {
                int parsed = Integer.parseInt(raw.trim());
                if (parsed > 0) {
                    return parsed;
                }
            }
        } catch (NumberFormatException ignored) {
            // 配置里塞了非数字，用默认值
        }
        return DEFAULT_WAIT_TIME_SECONDS;
    }

    /**
     * 每处理完一个岗位后的停顿。
     * <p>
     * 上一轮实测 7 分钟连刷 297 个岗位详情，直接把 Boss 风控触发了，
     * 后续关键词全部被弹到安全验证页。这里按 wait_time 降速：
     * 正常模式在 [wait_time/2, wait_time] 之间随机，避免固定节奏本身成为特征；
     * 调试模式固定用最大值 wait_time，方便观察。
     */
    private void pauseBetweenJobs() {
        int waitTime = resolveWaitTimeSeconds();
        int seconds;
        if (Boolean.TRUE.equals(config.getDebugger())) {
            seconds = waitTime;
        } else {
            int min = Math.max(1, waitTime / 2);
            seconds = min >= waitTime ? waitTime
                    : ThreadLocalRandom.current().nextInt(min, waitTime + 1);
        }
        log.debug("岗位间停顿 {} 秒（wait_time={}，debugger={}）", seconds, waitTime, config.getDebugger());
        PlaywrightUtil.sleep(seconds);
    }

    /**
     * 判断是不是 Boss 的安全验证页。
     * <p>
     * 实测密集遍历后会被弹到 /web/passport/zp/verify.html（极验滑块，页面上是
     * div.geetest_success_correct 那一套），而原来的判断只认 verify-slider，
     * 导致真正遇到验证时程序把关键词当失败跳过，人也不知道要去过验证。
     */
    private static boolean isSecurityVerifyUrl(String url) {
        // [PIT-12] 统一经 BossRiskDetector 识别滑块、安全校验与 403 账户受限页（2026-12-26 真机实证）
        return BossRiskDetector.isBossRiskUrl(url);
    }

    /**
     * 判断当前安全验证触发次数是否应立即触发熔断保护：
     * - 增量快扫（MONITOR_SCAN）：第 1 次立即熔断暂停；
     * - 深度建库（FULL_DELIVERY）：第 1 次允许人工过验证，单轮累计第 2 次立即熔断中止以防账号持续撞风控。
     */
    public static boolean shouldTripVerifyCircuitBreaker(ExecutionMode mode, int verifyHitsInRun) {
        if (mode == ExecutionMode.MONITOR_SCAN) {
            return verifyHitsInRun >= 1;
        }
        return verifyHitsInRun >= com.zeqi.worker.utils.CollectionLimitPolicy.FULL_MODE_VERIFY_CIRCUIT_BREAKER_THRESHOLD;
    }

    private void persistActiveCursorCheckpoint() {
        if (activeCursorScope != null && bossService != null) {
            try {
                bossService.setDetailCursor(activeCursorScope, activeCardCursorIndex);
            } catch (Throwable ignore) {}
        }
    }

    private void waitForSliderVerify(Page page) {
        hitSecurityVerify = true;
        int verifyHits = securityVerifyHitsInRun.incrementAndGet();

        String currentUrl = readSteps == null ? safePageUrl(page) : browserRead(page::url);
        if (BossRiskDetector.isBossAccountRestrictedUrl(currentUrl)) {
            BossRiskDetector.RiskInspection risk = readSteps == null
                    ? BossRiskDetector.inspectPage(page)
                    : browserRead(() -> BossRiskDetector.inspectPage(page));
            riskPauseUntil = risk.cooldownUntil();
            riskPauseReason = risk.reason() != null
                    ? risk.reason()
                    : "Boss直聘提示账户访问受限（403），已自动暂停监控与后台同步，请勿频繁刷新并等待官方恢复";
            persistActiveCursorCheckpoint();
            Bot.sendBossSecurityAlert(riskPauseReason);
            throw new SecurityVerifyPausedException(riskPauseReason);
        }

        if (shouldTripVerifyCircuitBreaker(executionMode, verifyHits)) {
            persistActiveCursorCheckpoint();
            if (executionMode == ExecutionMode.MONITOR_SCAN) {
                Bot.sendBossSecurityAlert("请在本机浏览器完成安全验证。本轮增量快扫/定时监控已暂停，验证后可点击「增量快扫」恢复。");
                throw new SecurityVerifyPausedException("监控模式遇到Boss安全校验，自动暂停");
            }
            String reason = "深度建库模式本轮已累计触发 " + verifyHits + " 次Boss安全校验，已自动熔断暂停并保留断点，请在浏览器完成验证后稍后再续采";
            Bot.sendBossSecurityAlert(reason);
            throw new SecurityVerifyPausedException(reason);
        }

        Bot.sendBossSecurityAlert("请在本机浏览器完成安全验证。深度建库任务最多等待 5 分钟，验证后自动继续（若本轮再次触发将自动熔断保护账号）。");

        // 手动深度模式首次验证：轮询检测页面是否已离开验证页（避免 System.in.read() 阻塞后台 Web 线程）
        long start = System.currentTimeMillis();
        if (progressCallback != null) {
            progressCallback.accept("请手动完成Boss直聘滑块验证，通过后将自动继续（若本轮再次触发将自动熔断）...", 0, 0);
        }
        while (true) {
            if (shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get())) {
                persistActiveCursorCheckpoint();
                throw new SecurityVerifyPausedException("用户在滑块验证期间取消任务");
            }
            String url = readSteps == null ? safePageUrl(page) : browserRead(page::url);
            if (!isSecurityVerifyUrl(url)) {
                log.info("检测到已离开安全验证页，继续执行任务，当前页面: {}", url);
                hitSecurityVerify = false;
                PlaywrightUtil.sleep(2);
                return;
            }
            if ((System.currentTimeMillis() - start) > 5 * 60 * 1000) {
                persistActiveCursorCheckpoint();
                throw new SecurityVerifyPausedException("滑块验证超时（超过5分钟）");
            }
            if (readSteps == null) page.waitForTimeout(2_000);
            else PlaywrightUtil.sleep(2);
        }
    }


    private boolean isLoginRequired() {
        try {
            Locator buttonLocator = page.locator(LOGIN_BTNS);
            if (buttonLocator.count() > 0 && buttonLocator.textContent().contains("登录")) {
                return true;
            }
        } catch (SecurityVerifyPausedException e) {
            throw e;
        } catch (Exception loginProbeError) {
            try {
                page.locator(PAGE_HEADER).waitFor();
                Locator errorLoginLocator = page.locator(ERROR_PAGE_LOGIN);
                if (errorLoginLocator.count() > 0) {
                    errorLoginLocator.click();
                }
                return true;
            } catch (SecurityVerifyPausedException e) {
                throw e;
            } catch (Exception ex) {
                log.info("没有出现403访问异常");
            }
            log.info("cookie有效，已登录...");
            return false;
        }
        return false;
    }

}
