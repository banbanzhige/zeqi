package com.zeqi.worker.job51;

import com.zeqi.worker.manager.BackgroundReads;
import com.zeqi.worker.service.DeliveryAttempt;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.diagnostics.DiagnosticLogSanitizer;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.service.Job51Service;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.JobUtils;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.Getter;
import lombok.RequiredArgsConstructor;
import lombok.Setter;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Scope;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 51job（前程无忧）采集与投递执行器（Phase 5-B3 加固版）。
 * <p>
 * 现网 DOM 实测基线：2026-12-15（登录前/登录后 20 张列表卡 + 3 类独立详情页交叉核验：
 * https://we.51job.com/pc/search 与 https://jobs.51job.com/all/*.html）；
 * 2026-12-24 补充实测详情页「职位招聘官」卡片 DOM（.hr-card .ict .iname / .itag span.at，兼容旧 .hr-name/.hr-title/.hr-active）；
 * 2026-12-25 登录态实测常规/大厂/RPO 代招 3 类详情页 .msg.ltype（叶子文本节点按 ` | ` 拼接防粘连，跳过 RPO 前置「客户公司：...」节点，回填地区/经验/学历/HR 严禁修改 update_time）。
 * <p>
 * 默认采用安全纯采集模式（autoDeliver = false，不自动点击申请按钮）：
 * - 拦截 /api/job/search-pc JSON 提取富元数据（JSON 数组标签、公司性质/融资、商圈、经纬度与 HR 信息）；
 * - 接入观测生命周期 Upsert、复扫异动日志与 PlatformAttemptBudget 持久化日预算；
 * - 支持增量快扫（MONITOR_SCAN）与全量采集（FULL_DELIVERY），在独立临时标签页按预算/冷却轻量补抓详情 JD；
 * - 单岗申请（deliverSingleJob）与批量自动申请共用精确三态回执核验、卡片节点身份绑定与滚动后停止守卫。
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class Job51 {

    public enum ExecutionMode {
        FULL_DELIVERY,
        MONITOR_SCAN
    }

    public record RunSummary(
            int scannedCount,
            int newJobCount,
            int qualifiedNewJobCount,
            int deliveredCount,
            int listRefreshedCount,
            int detailClickedCount,
            int changeDetectedCount,
            boolean hitSecurityVerify,
            boolean hitDailyLimit,
            boolean stoppedByUser,
            List<Long> newJobIds,
            int failedKeywordCount,
            String lastError,
            Map<Long, List<Long>> newJobIdsByTrack,
            boolean hitLoginExpired
    ) {
        public RunSummary(
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                boolean stoppedByUser,
                List<Long> newJobIds,
                int failedKeywordCount,
                String lastError,
                Map<Long, List<Long>> newJobIdsByTrack
        ) {
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, listRefreshedCount, detailClickedCount, changeDetectedCount, hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, failedKeywordCount, lastError, newJobIdsByTrack, false);
        }

        public RunSummary(
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                boolean stoppedByUser,
                List<Long> newJobIds,
                int failedKeywordCount,
                String lastError
        ) {
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, listRefreshedCount, detailClickedCount, changeDetectedCount, hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, failedKeywordCount, lastError, Map.of(), false);
        }

        public RunSummary(
                int scannedCount,
                int newJobCount,
                int qualifiedNewJobCount,
                int deliveredCount,
                int listRefreshedCount,
                int detailClickedCount,
                int changeDetectedCount,
                boolean hitSecurityVerify,
                boolean hitDailyLimit,
                boolean stoppedByUser,
                List<Long> newJobIds
        ) {
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount,
                    listRefreshedCount, detailClickedCount, changeDetectedCount,
                    hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, 0, null);
        }
    }

    public enum ApplyState {
        CONFIRMED_SUCCESS,
        EXPLICIT_FAILURE,
        EXTERNAL_REQUIRED,
        UNCONFIRMED
    }

    public record ApplyOutcome(
            ApplyState state,
            String message,
            DeliveryBlock block
    ) {
        public ApplyOutcome(ApplyState state, String message) {
            this(state, message, DeliveryBlock.NONE);
        }
    }

    public record SingleDeliverResult(
            boolean success,
            String deliveryStatus,
            String message,
            DeliveryBlock block,
            boolean alreadyApplied,
            boolean skipped,
            boolean jobClosed
    ) {
        public SingleDeliverResult(
                boolean success,
                String deliveryStatus,
                String message,
                DeliveryBlock block,
                boolean alreadyApplied,
                boolean skipped
        ) {
            this(success, deliveryStatus, message, block, alreadyApplied, skipped, false);
        }

        public SingleDeliverResult(boolean success, String deliveryStatus, String message, DeliveryBlock block, boolean alreadyApplied) {
            this(success, deliveryStatus, message, block, alreadyApplied, alreadyApplied, false);
        }

        public SingleDeliverResult(boolean success, String deliveryStatus, String message) {
            this(success, deliveryStatus, message, DeliveryBlock.NONE, false, false, false);
        }

        public SingleDeliverResult(boolean success, String deliveryStatus, String message, DeliveryBlock block) {
            this(success, deliveryStatus, message, block, false, false, false);
        }
    }

    private record PageJob(
            int index,
            Long jobId,
            String jobTitle,
            String companyName,
            String deliveryStatus,
            boolean skipAutoDeliver,
            boolean cardIdVerified,
            Job51Entity snapshot
    ) {
        PageJob(int index, Long jobId, String jobTitle, String companyName,
                String deliveryStatus, boolean skipAutoDeliver, boolean cardIdVerified) {
            this(index, jobId, jobTitle, companyName, deliveryStatus, skipAutoDeliver, cardIdVerified, null);
        }
    }

    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final int READ_LOCATOR_TIMEOUT_MS = 750;
    private static final String BASE_URL = "https://we.51job.com/pc/search?";
    private static final String CARD_SELECTORS = "div.joblist-item, div.j_joblist > div.e, div.sensors_exposure";
    private static final String[] CARD_SELECTOR_PRIORITY = {
            "div.joblist-item",
            "div.j_joblist > div.e",
            "div.sensors_exposure"
    };
    private static final Pattern JOB_ID_PARAM_PATTERN = Pattern.compile("[?&]jobId=(\\d+)");
    private static final Pattern JOB_ID_HTML_PATTERN = Pattern.compile("/(\\d+)\\.html");
    private static final String APPLY_SUCCESS_TEXT = "(?<!未)(?<!不)(?<!没有)(?<!未能)(?<!无法)(?:投递成功|申请成功)";
    private static final Pattern APPLY_SUCCESS_PATTERN = Pattern.compile(APPLY_SUCCESS_TEXT);
    private static final Pattern SUCCESS_COUNT_PATTERN = Pattern.compile(
            "(\\d+)\\s*[个份条]?\\s*" + APPLY_SUCCESS_TEXT
                    + "|" + APPLY_SUCCESS_TEXT
                    + "[\\s:：]*(?:了[\\s:：]*)?(?:(?:共计|共|计|岗位数|职位数|数量)[\\s:：]*)?(\\d+)");
    private static final Pattern APPLY_CONFIRMATION_TEXT = Pattern.compile(
            "(?:确认|确定|是否|继续)[^，。！？；\\r\\n]{0,18}"
                    + "(?:(?:投递|申请)(?!设置|记录|历史|偏好)|提交简历|发送简历)"
                    + "|(?:投递|申请)(?:确认|(?:该|此|当前|本)?(?:职位|岗位))"
                    + "|(?:投递|提交|发送)\\s*(?:默认|当前|这份|您的)?\\s*简历");

    @Setter
    private Page page;

    @org.springframework.beans.factory.annotation.Autowired
    private com.zeqi.worker.manager.PlaywrightManager workPageManager;

    private Page openWorkPage() {
        // 独立构造的离线页面未装配容器。实际运行只允许创建后台页。
        if (workPageManager == null) return page.context().newPage();
        var tab = workPageManager.openBackgroundReadOnlySubTab("51job", "岗位核对工作页");
        if (tab == null) throw new IllegalStateException("暂时无法打开后台工作页");
        return tab;
    }

    @Setter
    private Job51Config config;

    @Setter
    private ProgressCallback progressCallback;

    @Setter
    private Supplier<Boolean> shouldStopCallback;

    @Setter
    private Long activeTrackId;

    @Setter
    private String activeTrackName;

    @Setter
    private List<PlatformExpectationBindingEntity> activeExpectations = Collections.emptyList();

    private String activeSourceExpectId = null;
    private String activeSourceExpectLabel = null;

    private final Job51Service job51Service;

    @Autowired(required = false)
    private BrowserDiagnosticsService diagnosticsService;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.StarredJobService starredJobService;

    @Autowired(required = false)
    @Setter
    private com.zeqi.application.service.BossService bossService;

    @Setter
    private com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto activeTrackProfile;

    private com.zeqi.application.service.BossService.BlacklistSnapshot blacklistSnapshot =
            com.zeqi.application.service.BossService.BlacklistSnapshot.EMPTY;
    private long loadedBlacklistVersion = -1L;
    private boolean blacklistUnavailable = false;
    private boolean blacklistDegradeNotified = false;

    void setDiagnosticsServiceForTest(BrowserDiagnosticsService diagnosticsService) {
        this.diagnosticsService = diagnosticsService;
    }

    @Getter
    private int currentPageNum = 0;

    private boolean isLimit = false;
    private boolean hitSecurityVerify = false;
    private boolean hitLoginExpired = false;
    private boolean stoppedByUser = false;
    private int scannedCount = 0;
    private int newJobCount = 0;
    private int deliveredCount = 0;
    private int listRefreshedCount = 0;
    private int detailClickedCount = 0;
    private ExecutionMode activeExecutionMode = ExecutionMode.FULL_DELIVERY;
    private int changeDetectedCount = 0;
    private int failedKeywordCount = 0;
    private String lastScanError = null;
    private boolean initialBaselineRun = false;
    private final List<Long> newJobIds = new ArrayList<>();
    private final Set<String> processedRequestIds = ConcurrentHashMap.newKeySet();
    private final List<Job51Entity> lastPageApiEntities = new CopyOnWriteArrayList<>();
    private final Map<Long, Job51Entity> interceptedJobsById = new ConcurrentHashMap<>();
    private volatile boolean searchApiRespondedOnPage = false;
    private Set<String> cachedStarredWatchKeys = null;
    private boolean starredWatchKeysLoaded = false;

    public void prepare() {
        currentPageNum = 0;
        isLimit = false;
        hitSecurityVerify = false;
        hitLoginExpired = false;
        stoppedByUser = false;
        scannedCount = 0;
        newJobCount = 0;
        deliveredCount = 0;
        listRefreshedCount = 0;
        detailClickedCount = 0;
        changeDetectedCount = 0;
        failedKeywordCount = 0;
        lastScanError = null;
        newJobIds.clear();
        processedRequestIds.clear();
        lastPageApiEntities.clear();
        interceptedJobsById.clear();
        searchApiRespondedOnPage = false;
        cachedStarredWatchKeys = null;
        starredWatchKeysLoaded = false;
        activeSourceExpectId = null;
        activeSourceExpectLabel = null;
        blacklistSnapshot = com.zeqi.application.service.BossService.BlacklistSnapshot.EMPTY;
        loadedBlacklistVersion = -1L;
        blacklistUnavailable = false;
        blacklistDegradeNotified = false;
        refreshBlacklistOrDegrade();
        long todayDelivered = 0L;
        long todayAttempts = 0L;
        long todayDetails = 0L;
        if (job51Service != null) {
            try {
                todayDelivered = job51Service.countTodayDeliveredJobs();
                todayAttempts = job51Service.countTodayDeliverAttempts();
                todayDetails = job51Service.countTodayDetailFetches();
                initialBaselineRun = job51Service.countAllJobs() == 0;
            } catch (Exception e) {
                log.debug("初始化 51job 当日统计失败: {}", e.getMessage());
            }
        }
        log.info("51job 准备工作完成（autoDeliver={}，今日已投={}，今日尝试={}，今日详情={}）",
                config != null && Boolean.TRUE.equals(config.getAutoDeliver()),
                todayDelivered, todayAttempts, todayDetails);
    }

    private com.zeqi.application.service.BossService.BlacklistSnapshot refreshBlacklistOrDegrade() {
        if (blacklistUnavailable) {
            return null;
        }
        if (bossService == null) {
            blacklistSnapshot = com.zeqi.application.service.BossService.BlacklistSnapshot.EMPTY;
            return blacklistSnapshot;
        }
        try {
            com.zeqi.application.service.BossService.BlacklistSnapshot latest =
                    com.zeqi.application.service.BossService.fetchLiveBlacklistSnapshot(bossService);
            long prevVersion = loadedBlacklistVersion;
            blacklistSnapshot = latest != null ? latest : com.zeqi.application.service.BossService.BlacklistSnapshot.EMPTY;
            loadedBlacklistVersion = blacklistSnapshot.version();
            if (prevVersion > 0L && loadedBlacklistVersion > 0L && prevVersion != loadedBlacklistVersion) {
                log.info("51job 检测到全局黑名单已更新（版本 v{} -> v{}）：公司({}) 招聘者({}) 职位标题({}) 岗位正文({})",
                        prevVersion, loadedBlacklistVersion,
                        blacklistSnapshot.companies().size(),
                        blacklistSnapshot.recruiters().size(),
                        blacklistSnapshot.jobs().size(),
                        blacklistSnapshot.jobContents().size());
            }
            return blacklistSnapshot;
        } catch (Exception e) {
            blacklistUnavailable = true;
            log.warn("51job 读取全局黑名单失败，为防止误投已屏蔽对象，本轮已自动降级为纯采集模式（暂停自动投递）: {}", e.getMessage());
            if (!blacklistDegradeNotified) {
                blacklistDegradeNotified = true;
                sendProgress("读取全局黑名单失败，已自动降级为纯采集模式并暂停自动投递", 0, 0);
            }
            return null;
        }
    }

    boolean isBlacklistUnavailable() {
        return blacklistUnavailable;
    }

    List<String> evaluateAutoDeliverBlockReasons(Job51Entity entity) {
        if (entity == null) return List.of();
        com.zeqi.application.service.BossService.BlacklistSnapshot live = refreshBlacklistOrDegrade();
        if (blacklistUnavailable || live == null) {
            return List.of("全局黑名单读取失败，已降级为纯采集并暂停自动投递");
        }
        com.zeqi.application.scoring.platform.CanonicalJob canonical =
                com.zeqi.application.scoring.platform.Job51PlatformJobAdapter.toCanonical(entity);
        if (canonical == null) return List.of();
        return com.zeqi.application.scoring.service.PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                canonical.toScoringView(), activeTrackProfile, live);
    }

    private com.zeqi.application.service.BossService.BlacklistSnapshot refreshBlacklistSnapshotIfChanged() {
        if (blacklistUnavailable) {
            return null;
        }
        if (bossService == null) {
            return blacklistSnapshot != null ? blacklistSnapshot : com.zeqi.application.service.BossService.BlacklistSnapshot.EMPTY;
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

    private List<String> recheckAutoDeliverBlocksBeforeClick(Job51Entity entity) {
        if (entity == null) return List.of();
        com.zeqi.application.service.BossService.BlacklistSnapshot live = refreshBlacklistSnapshotIfChanged();
        if (blacklistUnavailable || live == null) {
            return List.of("全局黑名单读取失败，已降级为纯采集并暂停自动投递");
        }
        com.zeqi.application.scoring.platform.CanonicalJob canonical =
                com.zeqi.application.scoring.platform.Job51PlatformJobAdapter.toCanonical(entity);
        if (canonical == null) return List.of();
        return com.zeqi.application.scoring.service.PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                canonical.toScoringView(), activeTrackProfile, live);
    }

    private SingleDeliverResult checkBatchGlobalBlacklistBeforeDeliver(Job51Entity candidate, Job51Entity original) {
        if (candidate == null) return null;
        com.zeqi.application.service.BossService.BlacklistSnapshot live = refreshBlacklistOrDegrade();
        if (blacklistUnavailable || live == null) {
            return new SingleDeliverResult(false, safeDeliveryStatus(original),
                    "读取全局黑名单失败，已跳过本次批量投递（防止误投已屏蔽对象）", DeliveryBlock.NONE, false, true);
        }
        com.zeqi.application.scoring.platform.CanonicalJob canonical =
                com.zeqi.application.scoring.platform.Job51PlatformJobAdapter.toCanonical(candidate);
        if (canonical == null) return null;
        com.zeqi.application.entity.BossJobDataEntity view = canonical.toScoringView();
        List<String> hits = com.zeqi.application.scoring.service.BossRecommendationService.liveBlacklistHits(view, live);
        if (!hits.isEmpty()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(original),
                    "补抓岗位详情后命中全局黑名单（" + String.join("；", hits) + "），已自动跳过投递",
                    DeliveryBlock.NONE, false, true);
        }
        if (live.hasJobContentRules() && isBlank(view.getJobDescription())) {
            return new SingleDeliverResult(false, safeDeliveryStatus(original),
                    "未获取到完整岗位正文，因已配置正文严查黑名单已自动跳过（请点开岗位单岗核对）",
                    DeliveryBlock.NONE, false, true);
        }
        return null;
    }

    private static Job51Entity copyEntityForDetailCheck(Job51Entity src) {
        Job51Entity copy = new Job51Entity();
        if (src == null) return copy;
        copy.setJobId(src.getJobId());
        copy.setJobTitle(src.getJobTitle());
        copy.setJobLink(src.getJobLink());
        copy.setJobSalaryText(src.getJobSalaryText());
        copy.setJobArea(src.getJobArea());
        copy.setCompName(src.getCompName());
        copy.setCompIndustry(src.getCompIndustry());
        copy.setCompScale(src.getCompScale());
        copy.setFinancingStage(src.getFinancingStage());
        copy.setCompanyAddress(src.getCompanyAddress());
        copy.setIntroduce(src.getIntroduce());
        copy.setHrName(src.getHrName());
        copy.setHrTitle(src.getHrTitle());
        copy.setHrActiveStatus(src.getHrActiveStatus());
        copy.setJobDescription(src.getJobDescription());
        copy.setJobLabels(src.getJobLabels());
        return copy;
    }

    /** 兼容旧调用，返回本轮确认投递数量 */
    public int execute() {
        return execute(ExecutionMode.FULL_DELIVERY, null).deliveredCount();
    }

    public RunSummary execute(ExecutionMode mode) {
        return execute(mode, null);
    }

    /**
     * 按指定模式执行 51job 采集/投递任务并返回完整运行汇总。
     *
     * @param requestedAutoDeliver 可选显式模式覆盖；当为 false 时即使库里开启了自动投递，也严格执行纯采集（双保险）
     */
    public RunSummary execute(ExecutionMode mode, Boolean requestedAutoDeliver) {
        if (page == null) {
            throw new IllegalStateException("Job51.page 未设置");
        }
        if (config == null) {
            throw new IllegalStateException("Job51.config 未设置");
        }

        ExecutionMode effectiveMode = mode != null ? mode : ExecutionMode.FULL_DELIVERY;
        this.activeExecutionMode = effectiveMode;
        this.attemptedDetailJobIds.clear();
        boolean effectiveAutoDeliver = resolveEffectiveAutoDeliver(config, requestedAutoDeliver);
        if (BackgroundReads.active() && effectiveAutoDeliver) throw new IllegalStateException("只读巡检禁止自动联系");
        String modeLabel = effectiveMode == ExecutionMode.MONITOR_SCAN
                ? "增量快扫"
                : (effectiveAutoDeliver ? "深度采集并投递" : "深度建库采集");

        log.info("51job {} 任务开始（configAutoDeliver={}, requested={}, effective={}）...",
                modeLabel, Boolean.TRUE.equals(config.getAutoDeliver()), requestedAutoDeliver, effectiveAutoDeliver);
        long startTime = System.currentTimeMillis();

        List<String> keywords = config.getKeywords() != null
                ? config.getKeywords().stream().filter(k -> k != null && !k.isBlank()).toList()
                : Collections.emptyList();
        List<PlatformExpectationBindingEntity> validExpectations = activeExpectations != null
                ? activeExpectations.stream()
                        .filter(e -> e != null && ((e.getPositionName() != null && !e.getPositionName().isBlank())
                                || (e.getExpectLabel() != null && !e.getExpectLabel().isBlank())))
                        .toList()
                : Collections.emptyList();
        boolean runExpectFeed = Boolean.TRUE.equals(config.getEnableExpectFeed()) && !validExpectations.isEmpty();
        boolean runKeywordSearch = !Boolean.FALSE.equals(config.getEnableKeywordSearch());
        boolean hasKeywordWork = runKeywordSearch && !keywords.isEmpty();

        if (!runExpectFeed && !hasKeywordWork) {
            sendProgress("未配置可用的平台自选期望或搜索关键词，请先在 51job「平台配置」同步自选方向或填写关键词", null, null);
            return buildSummary();
        }

        Consumer<Response> responseListener = this::handleSearchApiResponse;
        if (!BackgroundReads.active()) page.onResponse(responseListener);
        try {
            // 通道 1（优先）：平台自选求职意向推荐流（共享预算与风控熔断）
            if (runExpectFeed) {
                int expIdx = 0;
                for (PlatformExpectationBindingEntity expect : validExpectations) {
                    if (stoppedByUser) {
                        break;
                    }
                    expIdx++;
                    if (shouldStop()) {
                        stoppedByUser = true;
                        sendProgress("任务已手动停止", null, null);
                        break;
                    }
                    if (hitLoginExpired) {
                        sendProgress("检测到 51job 登录态已失效，已暂停任务，请重新登录后重试", null, null);
                        break;
                    }
                    if (hitSecurityVerify) {
                        sendProgress("检测到 51job 访问验证，已暂停任务保护账号", null, null);
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        sendProgress("今日自动投递已达上限，剩余自选方向转为安全停止", null, null);
                        break;
                    }
                    String queryTerm = expect.getPositionName() != null && !expect.getPositionName().isBlank()
                            ? expect.getPositionName().trim() : expect.getExpectLabel().trim();
                    String expectLabel = expect.getExpectLabel() != null && !expect.getExpectLabel().isBlank()
                            ? expect.getExpectLabel().trim() : queryTerm;
                    sendProgress(String.format("正在%s平台自选方向 [%d/%d]：%s", modeLabel, expIdx, validExpectations.size(), expectLabel),
                            expIdx, validExpectations.size());
                    activeSourceExpectId = expect.getExpectId();
                    activeSourceExpectLabel = expectLabel;
                    List<String> origJobArea = config.getJobArea();
                    try {
                        String resolvedArea = resolveExpectJobAreaCode(expect);
                        if (resolvedArea != null && !resolvedArea.isBlank()) {
                            config.setJobArea(List.of(resolvedArea));
                        }
                        collectByKeyword(queryTerm, effectiveMode, effectiveAutoDeliver);
                    } finally {
                        config.setJobArea(origJobArea);
                        activeSourceExpectId = null;
                        activeSourceExpectLabel = null;
                    }
                }
            }

            // 通道 2（辅助）：关键词搜索
            if (hasKeywordWork && !stoppedByUser && !isBlocked() && !(effectiveAutoDeliver && isLimit)) {
                int kwIdx = 0;
                for (String keyword : keywords) {
                    if (stoppedByUser) {
                        break;
                    }
                    kwIdx++;
                    if (shouldStop()) {
                        stoppedByUser = true;
                        sendProgress("任务已手动停止", null, null);
                        break;
                    }
                    if (hitLoginExpired) {
                        sendProgress("检测到 51job 登录态已失效，已暂停任务，请重新登录后重试", null, null);
                        break;
                    }
                    if (hitSecurityVerify) {
                        sendProgress("检测到 51job 访问验证，已暂停任务保护账号", null, null);
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        sendProgress("今日自动投递已达上限，剩余关键词转为安全停止", null, null);
                        break;
                    }

                    sendProgress(String.format("正在%s关键词 [%d/%d]：%s", modeLabel, kwIdx, keywords.size(), keyword),
                            kwIdx, keywords.size());
                    collectByKeyword(keyword, effectiveMode, effectiveAutoDeliver);
                }
            }

            // 本轮扫描正常结束且本轮详情预算仍有余量时，按上限稳健回补库内仍缺 JD 且不在冷却期的历史在招 51job 岗位
            if (!stoppedByUser && !isBlocked() && !(effectiveAutoDeliver && isLimit)) {
                backfillStoredMissingDetailsWithinRemainingBudget();
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format(
                    "51job %s完成：扫描 %d 岗，新入库 %d 岗，刷新老岗 %d 岗，投递 %d 岗，用时 %s",
                    modeLabel, scannedCount, newJobCount, listRefreshedCount, deliveredCount, formatDuration(duration)
            );
            log.info(message);
            sendProgress(message, null, null);
        } catch (CancellationException cancelled) {
            // 只读步骤在两次浏览器操作之间取消，保留已经归档的记录，交给本轮收尾。
            stoppedByUser = true;
        } catch (Exception e) {
            log.error("51job 任务执行异常", e);
            sendProgress(com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "51job 任务执行失败"), null, null);
        } finally {
            try {
                if (!BackgroundReads.active()) page.offResponse(responseListener);
            } catch (Exception ignored) {}
        }

        return buildSummary();
    }

    private String resolveExpectJobAreaCode(PlatformExpectationBindingEntity expect) {
        if (expect == null) return null;
        if (expect.getCityCode() != null && expect.getCityCode().matches("\\d+")) {
            return expect.getCityCode();
        }
        if (job51Service != null && expect.getCityName() != null && !expect.getCityName().isBlank()) {
            String raw = expect.getCityName().trim();
            String trimmed = raw.endsWith("市") && raw.length() > 1 ? raw.substring(0, raw.length() - 1) : raw;
            List<com.zeqi.application.entity.Job51OptionEntity> options = job51Service.getOptionsByType("jobArea");
            if (options != null) {
                for (com.zeqi.application.entity.Job51OptionEntity opt : options) {
                    if (opt != null && opt.getCode() != null && !opt.getCode().isBlank()
                            && (raw.equals(opt.getName()) || trimmed.equals(opt.getName()))) {
                        return opt.getCode().trim();
                    }
                }
            }
        }
        return null;
    }

    private void applyActiveSourceFields(Job51Entity entity) {
        if (entity == null) return;
        entity.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        if (activeSourceExpectId != null && !activeSourceExpectId.isBlank()) {
            entity.setSourceExpectId(activeSourceExpectId);
        }
        if (activeSourceExpectLabel != null && !activeSourceExpectLabel.isBlank()) {
            entity.setSourceExpectLabel(activeSourceExpectLabel);
        }
    }


    /** 双保险：只有已保存配置允许且调用方未显式要求纯采集时，才允许自动投递 */
    public static boolean resolveEffectiveAutoDeliver(Job51Config cfg, Boolean requestedAutoDeliver) {
        boolean saved = cfg != null && Boolean.TRUE.equals(cfg.getAutoDeliver());
        if (Boolean.FALSE.equals(requestedAutoDeliver)) {
            return false;
        }
        return saved;
    }

    /**
     * 对指定已入库 51job 岗位执行单条申请（带滚动后停止守卫、主操作区隔离与三态回执核验）。
     */
    public SingleDeliverResult deliverSingleJob(Job51Entity entity) {
        return deliverSingleJob(entity, false);
    }

    public SingleDeliverResult deliverSingleJob(Job51Entity entity, boolean enforceGlobalBlacklistGuard) {
        if (entity == null || entity.getJobId() == null) {
            return new SingleDeliverResult(false, "未投递", "岗位记录不存在");
        }
        if (shouldStop()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已取消本次投递");
        }
        String url = normalizeJobLink(entity.getJobLink(), entity.getJobId());
        if (url == null || url.isBlank()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "该岗位缺少 51job 详情链接，请先刷新采集或前往官网投递");
        }
        if ("已投递".equals(entity.getDeliveryStatus()) || Integer.valueOf(1).equals(entity.getDelivered())) {
            return new SingleDeliverResult(true, "已投递", "该岗位已标记为已投递", DeliveryBlock.NONE, true);
        }

        ElementHandle clickedHandle = null;
        AtomicBoolean clickStarted = new AtomicBoolean(false);
        AtomicReference<ApplyOutcome> apiOutcome = new AtomicReference<>();
        Consumer<Response> applyApiListener = createLightApplyApiListener(entity.getJobId(), apiOutcome);
        try {
            recordApplyPhase("JOB51_DETAIL_OPEN");
            page.navigate(url, new Page.NavigateOptions()
                    .setTimeout(30_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            try {
                page.waitForSelector(
                        ".tHeader .op .apply-btn-new, .tHeader .op .apply-btn, .apply-btn-new, a#app_ck, .tHeader .op a.but_sq",
                        new Page.WaitForSelectorOptions().setTimeout(5_000)
                );
            } catch (Exception ignored) {}
            PlaywrightUtil.sleep(1);

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }
            DeliveryBlock block = findDeliveryBlock(page);
            if (block != DeliveryBlock.NONE) {
                record51jobApplyDiag(page, "BLOCKED", block, null);
                return new SingleDeliverResult(false, "未投递", "检测到 51job 登录跳转或访问验证，请在浏览器完成验证/登录后重试", block);
            }
            if (!verifyDetailPageMatchesJob(page, entity.getJobId())) {
                record51jobApplyDiag(page, "WRONG_JOB_PAGE", DeliveryBlock.NONE, null);
                return new SingleDeliverResult(false, "未投递",
                        "51job 详情页已跳转至其他岗位（目标岗位 ID " + entity.getJobId() + " 与当前页面主岗位不符），已取消投递");
            }

            // 1. 先检查已投递与停招状态，再补抓详情（防止已停招但保留 JD 的岗位被反向刷回在招）
            Locator primaryActionScope = resolveDetailPrimaryActionScope(page);
            if (isAlreadyAppliedButtonVisible(primaryActionScope)) {
                if (job51Service != null) {
                    job51Service.syncAlreadyDelivered(entity.getJobId());
                }
                record51jobApplyDiag(page, "ALREADY_APPLIED", DeliveryBlock.NONE, null);
                return new SingleDeliverResult(true, "已投递",
                        "51job 详情页申请按钮显示「已申请/已投递」，已同步为已投递", DeliveryBlock.NONE, true);
            }
            if (isDetailJobClosedOnPage(page, primaryActionScope)) {
                return markJob51ClosedAndSkip(entity, "CLOSED_BEFORE_ENRICH");
            }

            // 确认在招后顺手补抓一次详情 JD
            Job51Entity postEnrichCandidate = copyEntityForDetailCheck(entity);
            try {
                enrichDetailFromCurrentPage(page, entity.getJobId(), postEnrichCandidate);
            } catch (Exception ignored) {}

            if (enforceGlobalBlacklistGuard) {
                Job51Entity dbRefreshed = job51Service != null && entity.getJobId() != null
                        ? job51Service.getJob51ById(entity.getJobId()) : null;
                if (dbRefreshed != null && isBlank(postEnrichCandidate.getJobDescription())
                        && !isBlank(dbRefreshed.getJobDescription())) {
                    postEnrichCandidate.setJobDescription(dbRefreshed.getJobDescription());
                }
                SingleDeliverResult blacklisted = checkBatchGlobalBlacklistBeforeDeliver(postEnrichCandidate, entity);
                if (blacklisted != null) {
                    log.info("51job 批量投递补抓详情后跳过（{}）：{} - {} (jobId={})",
                            blacklisted.message(), entity.getCompName(), entity.getJobTitle(), entity.getJobId());
                    return blacklisted;
                }
            }

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }
            if (!verifyDetailPageMatchesJob(page, entity.getJobId())) {
                return new SingleDeliverResult(false, "未投递",
                        "51job 详情页主岗位已变化（目标岗位 ID " + entity.getJobId() + "），已取消投递");
            }

            // 2. 查找可点击的「立即投递 / 申请职位」按钮（兼容 2026 新版 div.apply-btn-new 与旧版 a/button）
            Locator applyBtn = findDetailApplyButton(page, primaryActionScope);
            if (applyBtn == null) {
                if (isDetailJobClosedOnPage(page, primaryActionScope)) {
                    return markJob51ClosedAndSkip(entity, "CLOSED_NO_BUTTON");
                }
                record51jobApplyDiag(page, "NO_BUTTON", DeliveryBlock.NONE, null);
                return new SingleDeliverResult(false, "未投递",
                        "未在 51job 详情页找到可点击的「立即投递 / 申请职位」按钮（岗位可能已下线或需跳转企业官网申请），建议打开原页手动投递");
            }

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }

            clickedHandle = safeElementHandle(applyBtn);
            if (clickedHandle != null) {
                clickedHandle.scrollIntoViewIfNeeded();
            } else {
                applyBtn.scrollIntoViewIfNeeded();
            }
            // 滚动定位后、点击前再次检查停止标志，彻底堵住滚动期间停止仍触发点击的竞态窗口
            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在滚动后取消点击申请");
            }

            block = findDeliveryBlock(page);
            if (block != DeliveryBlock.NONE || !verifyDetailPageMatchesJob(page, entity.getJobId())) {
                return new SingleDeliverResult(false, "未投递", "51job 详情页已变化，已取消投递", block);
            }
            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }
            if (enforceGlobalBlacklistGuard) {
                SingleDeliverResult preClickBlocked = checkBatchGlobalBlacklistBeforeDeliver(postEnrichCandidate, entity);
                if (preClickBlocked != null) {
                    log.info("51job 批量投递点击前黑名单变更跳过（{}）：{} - {} (jobId={})",
                            preClickBlocked.message(), entity.getCompName(), entity.getJobTitle(), entity.getJobId());
                    return preClickBlocked;
                }
            }
            if (job51Service != null) {
                job51Service.recordDeliverAttempt();
            }
            // 点击前可绑定节点。点击后仅在同页同岗未跳转时检查该节点是否原位变为已投递；发生跳转或换岗后绝不再访问旧节点。
            ElementHandle button = clickedHandle;
            AtomicReference<SingleDeliverResult> lateBlacklistSkip = new AtomicReference<>();
            recordApplyPhase("JOB51_APPLY_START");
            ApplyOutcome outcome = clickAndCheck(page, primaryActionScope, button,
                    () -> verifyDetailPageMatchesJob(page, entity.getJobId()),
                    () -> {
                        if (!enforceGlobalBlacklistGuard) return true;
                        SingleDeliverResult blocked = checkBatchGlobalBlacklistBeforeDeliver(postEnrichCandidate, entity);
                        if (blocked != null) {
                            lateBlacklistSkip.set(blocked);
                            return false;
                        }
                        return true;
                    },
                    applyApiListener, apiOutcome, () -> {
                        DeliveryAttempt.submit("正在提交申请");
                        clickStarted.set(true);
                        if (button != null) button.click(new ElementHandle.ClickOptions().setTimeout(10_000));
                        else applyBtn.click(new Locator.ClickOptions().setTimeout(10_000));
                        DeliveryAttempt.receipt();
                    });
            if (lateBlacklistSkip.get() != null) {
                return lateBlacklistSkip.get();
            }
            if (outcome.state() == ApplyState.UNCONFIRMED && !shouldStop()
                    && Job51ApplicationPages.isReceipt(safeUrl(page))) {
                SingleDeliverResult history = checkApplicationHistory(entity.getJobId());
                if (history != null) return history;
            }
            if (outcome.state() == ApplyState.EXTERNAL_REQUIRED) {
                record51jobApplyDiag(page, "EXTERNAL_APPLY", DeliveryBlock.NONE, apiOutcome.get());
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), outcome.message(),
                        DeliveryBlock.NONE, false, true);
            }
            if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                if (job51Service != null) {
                    job51Service.markDelivered(entity.getJobId());
                }
                record51jobApplyDiag(page, "CONFIRMED_SUCCESS", DeliveryBlock.NONE, apiOutcome.get());
                return new SingleDeliverResult(true, "已投递",
                        "已向 51job 岗位【" + safeStr(entity.getCompName()) + " - " + safeStr(entity.getJobTitle()) + "】提交申请");
            }
            if (outcome.state() == ApplyState.EXPLICIT_FAILURE) {
                record51jobApplyDiag(page, "EXPLICIT_FAILURE", outcome.block(), apiOutcome.get());
                return new SingleDeliverResult(false, "投递失败", outcome.message(), outcome.block());
            }
            record51jobApplyDiag(page, "UNCONFIRMED", DeliveryBlock.NONE, apiOutcome.get());
            return new SingleDeliverResult(false, "待核对", outcome.message());
        } catch (Exception e) {
            log.error("51job 单岗投递失败 (jobId={}): {}", entity.getJobId(), e.getMessage());
            DeliveryBlock block = findDeliveryBlock(page);
            record51jobApplyDiag(page, "EXCEPTION", block, apiOutcome.get());
            if (clickStarted.get() && block == DeliveryBlock.NONE) {
                return new SingleDeliverResult(false, "待核对", "申请过程被中断，请先到前程无忧核对投递记录，避免重复申请");
            }
            return new SingleDeliverResult(false, "投递失败",
                    com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "51job 单岗申请失败"),
                    block);
        } finally {
            if (clickedHandle != null) {
                try { clickedHandle.dispose(); } catch (Exception ignored) {}
            }
        }
    }

    /** 结果页可能先于接口正文到达。只查一次投递记录首页，未命中仍待核对，绝不再次申请。 */
    private SingleDeliverResult checkApplicationHistory(Long jobId) {
        if (jobId == null || jobId <= 0 || shouldStop()) return null;
        try (Page history = openWorkPage()) {
            if (shouldStop()) return null;
            AtomicReference<DeliveryBlock> observedNavBlock = new AtomicReference<>(DeliveryBlock.NONE);
            Consumer<Request> navRequestListener = req -> {
                if (req == null) return;
                try {
                    if (req.isNavigationRequest() && req.frame() == history.mainFrame()) {
                        DeliveryBlock b = classifyHistoryUrlBlock(req.url());
                        if (b != DeliveryBlock.NONE) {
                            observedNavBlock.compareAndSet(DeliveryBlock.NONE, b);
                        }
                    }
                } catch (Exception ignored) {}
            };
            Consumer<Response> navResponseListener = resp -> {
                if (resp == null) return;
                try {
                    if (resp.request() != null && resp.request().isNavigationRequest()
                            && resp.frame() == history.mainFrame()) {
                        DeliveryBlock b = classifyHistoryResponseBlock(resp);
                        if (b != DeliveryBlock.NONE) {
                            observedNavBlock.compareAndSet(DeliveryBlock.NONE, b);
                        }
                    }
                } catch (Exception ignored) {}
            };
            history.onRequest(navRequestListener);
            history.onRequestFailed(navRequestListener);
            history.onResponse(navResponseListener);
            Response response = null;
            try {
                response = history.navigate(Job51ApplicationPages.HISTORY_URL, new Page.NavigateOptions()
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED).setTimeout(8_000));
            } catch (RuntimeException navEx) {
                DeliveryBlock navBlock = observedNavBlock.get();
                if (navBlock == DeliveryBlock.NONE) {
                    navBlock = findDeliveryBlock(history);
                }
                if (navBlock != DeliveryBlock.NONE) {
                    recordBlock(navBlock);
                    record51jobApplyDiag(page, "UNCONFIRMED", navBlock, null);
                    return new SingleDeliverResult(false, "待核对", navBlock.loginExpired()
                            ? "查看前程无忧投递记录需要登录，请登录后核对，勿重复申请"
                            : "查看前程无忧投递记录需要验证，请先核对，勿重复申请", navBlock);
                }
                throw navEx;
            } finally {
                try { history.offRequest(navRequestListener); } catch (Exception ignored) {}
                try { history.offRequestFailed(navRequestListener); } catch (Exception ignored) {}
                try { history.offResponse(navResponseListener); } catch (Exception ignored) {}
            }
            DeliveryBlock responseBlock = observedNavBlock.get();
            if (responseBlock == DeliveryBlock.NONE) {
                responseBlock = classifyHistoryResponseBlock(response);
            }
            if (responseBlock != DeliveryBlock.NONE) {
                recordBlock(responseBlock);
                record51jobApplyDiag(page, "UNCONFIRMED", responseBlock, null);
                return new SingleDeliverResult(false, "待核对", responseBlock.loginExpired()
                        ? "查看前程无忧投递记录需要登录，请登录后核对，勿重复申请"
                        : "查看前程无忧投递记录需要验证，请先核对，勿重复申请", responseBlock);
            }
            for (int poll = 0; poll < 12 && !shouldStop(); poll++) {
                DeliveryBlock block = findDeliveryBlock(history);
                if (block != DeliveryBlock.NONE) {
                    recordBlock(block);
                    record51jobApplyDiag(page, "UNCONFIRMED", block, null);
                    return new SingleDeliverResult(false, "待核对", block.loginExpired()
                            ? "查看前程无忧投递记录需要登录，请登录后核对，勿重复申请"
                            : "查看前程无忧投递记录需要验证，请先核对，勿重复申请", block);
                }
                if (response == null || !response.ok() || !Job51ApplicationPages.isReceipt(safeUrl(page))) return null;
                if (Job51ApplicationPages.containsApplication(history, jobId)) {
                    // 历史里有本岗不代表一定是刚投的，保留原时间，不重复计入当日新增。
                    if (job51Service != null) job51Service.syncAlreadyDelivered(jobId);
                    record51jobApplyDiag(page, "HISTORY_CONFIRMED", DeliveryBlock.NONE, null);
                    return new SingleDeliverResult(true, "已投递",
                            "已在前程无忧「我的投递」查到该岗位，已同步为已投递", DeliveryBlock.NONE, true);
                }
                pumpPlaywrightBriefly(history, 250);
            }
        } catch (RuntimeException unavailable) {
            log.debug("未能只读核对前程无忧投递记录，保留待核对状态");
        }
        return null;
    }

    private static DeliveryBlock classifyHistoryResponseBlock(Response response) {
        if (response == null) return DeliveryBlock.NONE;
        List<String> urlsToCheck = new ArrayList<>();
        try {
            if (response.url() != null) urlsToCheck.add(response.url());
        } catch (Exception ignored) {}
        try {
            String loc = response.headerValue("location");
            if (loc != null && !loc.isBlank()) urlsToCheck.add(loc);
        } catch (Exception ignored) {}
        try {
            Map<String, String> headers = response.headers();
            if (headers != null) {
                for (Map.Entry<String, String> e : headers.entrySet()) {
                    if ("location".equalsIgnoreCase(e.getKey()) && e.getValue() != null) {
                        urlsToCheck.add(e.getValue());
                    }
                }
            }
        } catch (Exception ignored) {}
        for (String raw : urlsToCheck) {
            DeliveryBlock block = classifyHistoryUrlBlock(raw);
            if (block != DeliveryBlock.NONE) return block;
        }
        return DeliveryBlock.NONE;
    }

    private static DeliveryBlock classifyHistoryUrlBlock(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return DeliveryBlock.NONE;
        String hostAndPath = stripQueryAndFragment(rawUrl).toLowerCase(Locale.ROOT);
        if (hostAndPath.contains("captcha") || hostAndPath.contains("waf") || hostAndPath.contains("verify")) {
            return DeliveryBlock.VERIFICATION_REQUIRED;
        }
        if (hostAndPath.contains("login.51job.com")
                || hostAndPath.contains("passport.51job.com")
                || hostAndPath.contains("/login")
                || hostAndPath.contains("/signin")) {
            return DeliveryBlock.LOGIN_REQUIRED;
        }
        return DeliveryBlock.NONE;
    }

    private void recordApplyPhase(String code) {
        if (diagnosticsService != null && diagnosticsService.isDetailedEnabled()) {
            diagnosticsService.record("51job", BrowserDiagnosticsService.CAT_DELIVER_DIAG, "INFO",
                    code, "前程无忧申请进度", Map.of());
        }
    }

    ApplyOutcome evaluateApplyOutcome(Page targetPage, Locator actionScope) {
        return evaluateApplyOutcome(targetPage, actionScope, null);
    }

    ApplyOutcome evaluateApplyOutcome(Page targetPage, Locator actionScope, ElementHandle clickedHandle) {
        DeliveryBlock block = findDeliveryBlock(targetPage);
        if (block != DeliveryBlock.NONE) {
            recordBlock(block);
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE,
                    block.loginExpired() ? "51job 登录态已失效，请重新登录后重试" : "点击申请后触发 51job 访问验证，未完成投递", block);
        }

        String explicitFailure = detectScopedApplyFailure(targetPage);
        if (explicitFailure != null) {
            if (EXTERNAL_APPLICATION.equals(explicitFailure)) {
                return new ApplyOutcome(ApplyState.EXTERNAL_REQUIRED, explicitFailure);
            }
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, explicitFailure,
                    isLimit ? DeliveryBlock.LIMIT_REACHED : DeliveryBlock.NONE);
        }

        if (isAlreadyAppliedButtonVisible(actionScope)
                || hasClickedButtonMutatedToApplied(clickedHandle)
                || hasScopedApplySuccessReceipt(targetPage)) {
            return new ApplyOutcome(ApplyState.CONFIRMED_SUCCESS, "已确认 51job 申请提交成功");
        }

        return new ApplyOutcome(
                ApplyState.UNCONFIRMED,
                "已点击 51job 申请按钮但未检测到「已申请 / 投递成功」回执，为防误判暂未标记已投；请前往 51job 原页核对"
        );
    }

    private static final String EXTERNAL_APPLICATION = "此岗位需要前往外部招聘平台单独申请，本次已跳过，请打开原页办理";
    private static final String CHECK_APPLICATION = "申请后页面发生变化，请先核对前程无忧投递记录，避免重复申请";

    /** 同地址刷新或列表局部重排都会使旧元素/旧岗位失效。跨页面或岗位变化后只采用已核实岗位编号的接口回执。 */
    ApplyOutcome clickAndCheck(Page target, Locator scope, ElementHandle clickedHandle,
                               java.util.function.BooleanSupplier sameJob,
                               Consumer<Response> listener, AtomicReference<ApplyOutcome> api,
                               Runnable click) {
        return clickAndCheck(target, scope, clickedHandle, sameJob, null, listener, api, click);
    }

    ApplyOutcome clickAndCheck(Page target, Locator scope, ElementHandle clickedHandle,
                               java.util.function.BooleanSupplier sameJob,
                               java.util.function.BooleanSupplier preClickCheck,
                               Consumer<Response> listener, AtomicReference<ApplyOutcome> api,
                               Runnable click) {
        String original = safeUrl(target);
        // 只允许在原页面、原岗位继续处理简历选择等二次确认。
        if (sameJob != null && !sameJob.getAsBoolean()) {
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "申请前岗位已变化，已取消操作");
        }
        AtomicBoolean navigated = new AtomicBoolean();
        Consumer<com.microsoft.playwright.Frame> onNavigation = frame -> {
            if (frame == target.mainFrame()) navigated.set(true);
        };
        java.util.function.BooleanSupplier changed =
                () -> navigated.get() || !Objects.equals(original, safeUrl(target));
        target.onFrameNavigated(onNavigation);
        try {
            target.onResponse(listener);
            try {
                if (changed.getAsBoolean()
                        || (sameJob != null && !sameJob.getAsBoolean())
                        || (preClickCheck != null && !preClickCheck.getAsBoolean())
                        || DeliveryAttempt.submissionFrozen() || shouldStop()) {
                    return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "任务已停止或页面已变化，未点击申请");
                }
                click.run();
                recordApplyPhase("JOB51_RECEIPT_WAIT");
                ApplyOutcome result = waitForApplyOutcomeWithConfirm(target, scope, clickedHandle, sameJob, api, changed);
                if (result.block() == DeliveryBlock.LIMIT_REACHED) isLimit = true;
                recordBlock(result.block());
                if (!changed.getAsBoolean() && (sameJob == null || sameJob.getAsBoolean())
                        && result.state() != ApplyState.EXTERNAL_REQUIRED
                        && result.block() == DeliveryBlock.NONE && !shouldStop()) {
                    closeAnyModalOverlays();
                }
                return result;
            } finally {
                target.offResponse(listener);
            }
        } finally {
            target.offFrameNavigated(onNavigation);
        }
    }

    private ApplyOutcome waitForApplyOutcomeWithConfirm(Page target, Locator scope, ElementHandle clickedHandle,
            java.util.function.BooleanSupplier sameJob,
            AtomicReference<ApplyOutcome> api, java.util.function.BooleanSupplier changed) {
        AtomicBoolean confirmed = new AtomicBoolean(false);
        ApplyOutcome unknown = new ApplyOutcome(ApplyState.UNCONFIRMED, CHECK_APPLICATION);
        java.util.function.BooleanSupplier pageOrJobChanged =
                () -> changed.getAsBoolean() || (sameJob != null && !sameJob.getAsBoolean());
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        int polls = 16;
        for (int i = 0; i < polls && System.nanoTime() < deadline; i++) {
            pumpPlaywrightBriefly(target, 250);
            DeliveryBlock block = findDeliveryBlock(target);
            if (block != DeliveryBlock.NONE) {
                recordBlock(block);
                return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, block.loginExpired()
                        ? "前程无忧登录已失效，请重新登录" : "前程无忧要求安全验证，请核对页面", block);
            }
            ApplyOutcome receipt = api.get();
            if (receipt != null) {
                return receipt;
            }
            if (shouldStop() && !DeliveryAttempt.awaitingAutomaticReceipt()) return new ApplyOutcome(ApplyState.UNCONFIRMED, "申请后收到停止请求，请核对投递记录");
            if (pageOrJobChanged.getAsBoolean()) {
                recordApplyPhase("JOB51_PAGE_CHANGED");
                // 允许已在途的本岗响应送达，不读取新页面/新卡片上的按钮或回执。
                pumpPlaywrightBriefly(target, 300);
                return api.get() != null ? api.get() : unknown;
            }
            ApplyOutcome outcome = evaluateApplyOutcome(target, scope, clickedHandle);
            if (outcome.block() != DeliveryBlock.NONE) return outcome;
            if (api.get() != null) return api.get();
            if (pageOrJobChanged.getAsBoolean()) return unknown;
            if (outcome.state() != ApplyState.UNCONFIRMED) return outcome;
            unknown = outcome;
            if (!confirmed.get()) {
                confirmPendingApplyDialogIfNeeded(target, confirmed, api, pageOrJobChanged);
                if (confirmed.get()) polls = Math.max(polls, i + 13);
            }
        }
        return api.get() != null ? api.get() : unknown;
    }

    private static void pumpPlaywrightBriefly(Page targetPage, double ms) {
        if (targetPage != null) {
            try {
                targetPage.waitForTimeout(ms);
                return;
            } catch (Exception ignored) {}
        }
        PlaywrightUtil.sleepMs((long) ms);
    }

    private Consumer<Response> createLightApplyApiListener(Long expectedJobId, AtomicReference<ApplyOutcome> sink) {
        return (Response resp) -> {
            try {
                if (resp == null || resp.status() != 200) return;
                String url = resp.url();
                com.microsoft.playwright.Request req = null;
                try { req = resp.request(); } catch (Exception ignored) {}
                String method = null;
                String postData = null;
                if (req != null) {
                    try { method = req.method(); } catch (Exception ignored) {}
                    try { postData = req.postData(); } catch (Exception ignored) {}
                }
                if (!isValidLightApplyEndpoint(url, method)) return;
                boolean requestBoundToJob = expectedJobId == null
                        || isRequestBoundToJobId(url, postData, expectedJobId);
                // 仅信任明确从岗位字段绑定到目标 jobId 的业务失败/限流回执，防止 resumeId 撞号或其他请求串单
                String body;
                try {
                    body = resp.text();
                } catch (RuntimeException unavailable) {
                    recordApplyPhase("JOB51_RESPONSE_UNAVAILABLE");
                    return;
                }
                ApplyOutcome parsed = parseLightApplyApiResponse(body, expectedJobId, requestBoundToJob);
                if (parsed != null) {
                    sink.set(parsed);
                }
            } catch (Exception ignored) {}
        };
    }

    static boolean isValidLightApplyEndpoint(String url, String method) {
        if (url == null || url.isBlank()) return false;
        if (method == null || !"POST".equalsIgnoreCase(method.trim())) {
            return false;
        }
        try {
            URI uri = URI.create(url.trim());
            String scheme = uri.getScheme() != null ? uri.getScheme().toLowerCase(Locale.ROOT) : "";
            if (!"https".equals(scheme)) return false;
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            if (!"51job.com".equals(host) && !host.endsWith(".51job.com")) return false;
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
            return path.contains("/light-apply-job");
        } catch (Exception ignored) {
            return false;
        }
    }

    private static final Set<String> LIGHT_APPLY_JOB_ID_FIELDS = Set.of(
            "jobid", "jobids", "jobidlist", "job_id", "job_ids", "job_id_list"
    );

    static boolean isRequestBoundToJobId(String url, String postData, Long expectedJobId) {
        if (expectedJobId == null) return false;
        String target = String.valueOf(expectedJobId);
        // 1. 检查 URL query 中的明确岗位字段
        if (url != null && !url.isBlank()) {
            try {
                String query = new URI(url.trim()).getRawQuery();
                if (matchFormJobIdField(query, target)) return true;
            } catch (Exception ignored) {}
        }
        if (postData == null || postData.isBlank()) return false;
        String trimmed = postData.trim();
        // 2. JSON 请求体：仅检查明确的岗位 ID 字段（绝不扫 resumeId 等其他数字字段）
        if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
            try {
                JsonNode root = OBJECT_MAPPER.readTree(trimmed);
                return matchJsonJobIdField(root, target);
            } catch (Exception ignored) {
                return false;
            }
        }
        // 3. 表单编码请求体（application/x-www-form-urlencoded）
        return matchFormJobIdField(trimmed, target);
    }

    private static boolean matchFormJobIdField(String encoded, String targetJobId) {
        if (encoded == null || encoded.isBlank()) return false;
        for (String pair : encoded.split("&")) {
            int eq = pair.indexOf('=');
            if (eq <= 0) continue;
            try {
                String key = URLDecoder.decode(pair.substring(0, eq), StandardCharsets.UTF_8).trim().toLowerCase(Locale.ROOT);
                if (!LIGHT_APPLY_JOB_ID_FIELDS.contains(key)) continue;
                String val = URLDecoder.decode(pair.substring(eq + 1), StandardCharsets.UTF_8).trim();
                if (matchesExactDigitToken(val, targetJobId)) return true;
            } catch (Exception ignored) {}
        }
        return false;
    }

    private static boolean matchJsonJobIdField(JsonNode node, String targetJobId) {
        if (node == null || node.isMissingNode() || node.isNull()) return false;
        if (node.isArray()) {
            for (JsonNode child : node) {
                if (matchJsonJobIdField(child, targetJobId)) return true;
            }
            return false;
        }
        if (node.isObject()) {
            for (Map.Entry<String, JsonNode> entry : node.properties()) {
                String key = entry.getKey() != null ? entry.getKey().trim().toLowerCase(Locale.ROOT) : "";
                JsonNode val = entry.getValue();
                if (LIGHT_APPLY_JOB_ID_FIELDS.contains(key) && jsonValueContainsJobId(val, targetJobId)) {
                    return true;
                }
                if ((val.isObject() || val.isArray()) && matchJsonJobIdField(val, targetJobId)) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean jsonValueContainsJobId(JsonNode val, String targetJobId) {
        if (val == null || val.isNull() || val.isMissingNode()) return false;
        if (val.isValueNode()) {
            return matchesExactDigitToken(val.asText(""), targetJobId);
        }
        if (val.isArray()) {
            for (JsonNode item : val) {
                if (item.isValueNode() && matchesExactDigitToken(item.asText(""), targetJobId)) return true;
                if (item.isObject() && matchJsonJobIdField(item, targetJobId)) return true;
            }
        }
        return false;
    }

    private static boolean matchesExactDigitToken(String text, String targetJobId) {
        if (text == null || text.isBlank() || targetJobId == null) return false;
        return Pattern.compile("(?<!\\d)" + Pattern.quote(targetJobId) + "(?!\\d)").matcher(text).find();
    }

    static ApplyOutcome parseLightApplyApiResponse(String json, Long expectedJobId) {
        return parseLightApplyApiResponse(json, expectedJobId, true);
    }

    static ApplyOutcome parseLightApplyApiResponse(String json, Long expectedJobId, boolean requestBoundToJob) {
        if (json == null || json.isBlank()) return null;
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json);
            String status = root.path("status").asText("").trim();
            String message = root.path("message").asText("").trim();
            if ("1".equals(status)) {
                JsonNode successList = root.path("resultbody").path("applyJobResult").path("applySuccessJobList");
                if (successList.isArray() && !successList.isEmpty()) {
                    JsonNode matched = null;
                    for (JsonNode item : successList) {
                        if (expectedJobId == null) {
                            matched = item;
                            break;
                        }
                        String jid = item.path("jobId").asText("").trim();
                        if (String.valueOf(expectedJobId).equals(jid)) {
                            matched = item;
                            break;
                        }
                    }
                    if (matched == null && expectedJobId != null) {
                        return null;
                    }
                    if (matched != null) {
                        String isJump = matched.path("isJump").asText("").trim();
                        String jumpUrl = matched.path("jumpUrl").asText("").trim();
                        if (!jumpUrl.isEmpty() && ("1".equals(isJump) || "2".equals(isJump) || "6".equals(isJump))) {
                            return new ApplyOutcome(ApplyState.EXTERNAL_REQUIRED, EXTERNAL_APPLICATION);
                        }
                    }
                    return new ApplyOutcome(ApplyState.CONFIRMED_SUCCESS, "51job 投递接口已确认申请成功");
                }
                return null;
            }
            // 业务失败回执未带 jobId，必须要求请求本身已绑定当前岗位 ID，避免其他页面/标签请求误判失败或触发上限熔断
            if (expectedJobId != null && !requestBoundToJob) {
                return null;
            }
            // 510003 表示多简历选择弹窗，由 confirmPendingApplyDialogIfNeeded 选中后继续触发正式提交
            if ("510003".equals(status)) return null;
            if ("510000".equals(status)) {
                return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "51job 提示手机号码尚未绑定，请先到官网账号设置完成绑定");
            }
            if ("510001".equals(status)) {
                return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "51job 提示尚未创建在线简历，请先创建简历后再投递");
            }
            if ("510002".equals(status)) {
                return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "51job 提示所选简历的英文基本信息未完善，请完善后再投递");
            }
            if ("510004".equals(status)) {
                return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "51job 提示所选简历关键信息不完整，请完善后再投递");
            }
            if (!status.isEmpty() && !message.isEmpty()) {
                if (message.contains("今日投递太多") || message.contains("达到上限") || message.contains("次数过多")
                        || message.contains("休息一下明天再来")) {
                    return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "51job 今日投递次数已达上限", DeliveryBlock.LIMIT_REACHED);
                }
                return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "51job 提示未能完成申请：" + message);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private Locator resolveDetailPrimaryActionScope(Page targetPage) {
        String[] scopeSelectors = {
                ".tHeader .op",
                ".tHeader .in",
                ".jobapply-wrapper",
                ".job-apply-bar",
                ".job-header-box",
                "[class*='job-detail-header']",
                "div.tHjob"
        };
        for (String sel : scopeSelectors) {
            try {
                Locator scope = targetPage.locator(sel).first();
                if (scope.count() > 0 && !isInsideRecommendationSection(scope)) {
                    return scope;
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean isAlreadyAppliedButtonVisible(Locator primaryActionScope) {
        if (primaryActionScope == null) return false;
        String sel = "div.apply-btn-new:has-text('已投递'), div.apply-btn-new:has-text('已申请'), " +
                ".apply-btn-new:has-text('已投递'), .apply-btn-new:has-text('已申请'), " +
                "div.apply-btn:has-text('已投递'), div.apply-btn:has-text('已申请'), " +
                ".apply-btn-disabled:has-text('已投递'), .apply-btn-disabled:has-text('已申请'), " +
                ".applied-btn:has-text('已投递'), .applied-btn:has-text('已申请'), " +
                "button:has-text('已申请'), a:has-text('已申请'), [role='button']:has-text('已申请'), " +
                "button:has-text('已投递'), a:has-text('已投递'), [role='button']:has-text('已投递'), " +
                "span.apply-btn:has-text('已申请'), span.apply-btn:has-text('已投递'), " +
                "div.but_sq:has-text('已申请'), div.but_sq:has-text('已投递'), " +
                "span.but_sq:has-text('已申请'), span.but_sq:has-text('已投递'), " +
                "#app_ck:has-text('已申请'), #app_ck:has-text('已投递')";
        try {
            Locator matches = primaryActionScope.locator(sel);
            int limit = Math.min(matches.count(), 6);
            for (int i = 0; i < limit; i++) {
                Locator candidate = (i == 0) ? matches.first() : matches.nth(i);
                if (candidate != null && isVisibleSafe(candidate)) {
                    return true;
                }
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 仅在未发生页面跳转且岗位未变化时调用，捕获点击的原按钮原位变更为「已投递 / 已申请」。 */
    private static boolean hasClickedButtonMutatedToApplied(ElementHandle clickedHandle) {
        if (clickedHandle == null) return false;
        try {
            Boolean visible = (Boolean) clickedHandle.evaluate("""
                    el => {
                      if (!el || !el.isConnected) return false;
                      const st = window.getComputedStyle(el);
                      if (!st || st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                      const r = el.getBoundingClientRect();
                      return r.width > 0 && r.height > 0;
                    }""");
            if (!Boolean.TRUE.equals(visible)) return false;
            String txt = clickedHandle.textContent();
            return txt != null && (txt.contains("已投递") || txt.contains("已申请"))
                    && !txt.contains("未投递") && !txt.contains("未申请");
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean matchesTrackedCard(Locator currentCard, Long expectedJobId) {
        if (currentCard == null || expectedJobId == null) return false;
        try {
            if (currentCard.count() != 1) return false;
            return expectedJobId.equals(extractJobIdFromCard(currentCard));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static final Pattern JOB51_CLOSED_LINE_PATTERN = Pattern.compile(
            "^(?:(?:提示|很抱歉|抱歉)[，,:：！!]?)?(?:你选择的职位目前已经暂停招聘"
                    + "|(?:该|本)?(?:岗位|职位)(?:已经|已)?(?:暂停招聘|停止招聘|下线|失效|关闭|过期|不存在|结束招聘)"
                    + "|已暂停招聘|已停止招聘|停止招聘|暂停招聘|已下线|已失效|职位已关闭|招聘已结束)"
                    + "(?:[，,。！!：:、~～].*)?$");

    boolean isDetailJobClosedOnPage(Page targetPage, Locator primaryActionScope) {
        if (targetPage == null) return false;
        try {
            // 互斥守卫：主操作区仍存在可见可用「申请职位/立即投递」按钮时，直接排除停招误判
            if (findDetailApplyButton(targetPage, primaryActionScope) != null) {
                return false;
            }
            Object scoped = targetPage.evaluate("""
                () => {
                  const exclude = '.bmsg, .job_msg, [class*="job-desc" i], [class*="detail-desc" i], '
                    + 'aside, [role="complementary"], [class*="recommend" i], [class*="similar" i], '
                    + '[class*="related" i], [hidden], [aria-hidden="true"]';
                  const scopes = '.op, .cn, .tHeader, .jobapply-wrapper, .research, .job-status, '
                    + '.error-content, .error-box, .not-found, [class*="offline" i], [class*="expired" i]';
                  const parts = new Set();
                  for (const el of document.querySelectorAll(scopes)) {
                    if (el.closest(exclude) || !el.getClientRects().length) continue;
                    const st = getComputedStyle(el);
                    if (st.display === 'none' || st.visibility !== 'visible' || st.opacity === '0') continue;
                    const t = (el.innerText || '').trim();
                    if (!t || t.length > 260) continue;
                    for (const line of t.split(/\\r?\\n/)) {
                      const trimmed = line.trim();
                      if (trimmed && trimmed.length <= 100) parts.add(trimmed);
                    }
                  }
                  return parts.size ? [...parts].join('\\n') : '';
                }
                """);
            if (scoped == null) return false;
            return String.valueOf(scoped).lines()
                    .map(line -> line.replaceFirst("^[\\u24B6-\\u24FF\\u2139\\uFE0F\\s•·]+", "").replaceAll("\\s+", ""))
                    .anyMatch(line -> JOB51_CLOSED_LINE_PATTERN.matcher(line).matches());
        } catch (Exception ignored) {
            return false;
        }
    }

    private SingleDeliverResult markJob51ClosedAndSkip(Job51Entity entity, String branchCode) {
        if (!verifyDetailPageMatchesJob(page, entity.getJobId())) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity),
                    "51job 详情页主岗位已变化（目标岗位 ID " + entity.getJobId() + "），已取消投递");
        }
        boolean marked = false;
        if (job51Service != null && entity.getJobId() != null) {
            try {
                marked = job51Service.markJob51JobClosedWithoutTouchingUpdatedAt(entity.getJobId());
            } catch (Exception e) {
                log.warn("回写 51job 停招状态失败 (jobId={}): {}", entity.getJobId(), e.getMessage());
            }
        }
        record51jobApplyDiag(page, branchCode, DeliveryBlock.NONE, null);
        String msg = marked
                ? "51job 显示该职位已暂停招聘或已下线，已自动标记为停招并跳过"
                : "51job 显示该职位已暂停招聘或已下线，已跳过本次投递";
        return new SingleDeliverResult(false, safeDeliveryStatus(entity), msg, DeliveryBlock.NONE, false, true, true);
    }

    private boolean isInsideRecommendationSection(Locator el) {
        try {
            Locator recAncestor = el.locator(
                    "xpath=ancestor::*[self::aside or @role='complementary' or contains(@class,'recommend') " +
                            "or contains(@class,'similar') or contains(@class,'related') or contains(@class,'other-job')]"
            );
            return recAncestor.count() > 0;
        } catch (Exception ignored) {
            return false;
        }
    }

    private Locator findDetailApplyButton(Page targetPage, Locator primaryActionScope) {
        String[] selectors = {
                ".jobapply-wrapper .apply-btn-new",
                "div.apply-btn-new",
                ".apply-btn-new",
                "div.apply-btn",
                "a#app_ck",
                "button:has-text('立即投递')",
                "a:has-text('立即投递')",
                "button:has-text('申请职位')",
                "a:has-text('申请职位')",
                "button:has-text('立即申请')",
                "a:has-text('立即申请')",
                "button.apply-btn",
                "a.apply-btn"
        };
        if (primaryActionScope != null) {
            for (String sel : selectors) {
                try {
                    Locator btn = primaryActionScope.locator(sel).first();
                    if (btn.count() > 0 && isVisibleSafe(btn) && isActionableApplyCandidate(btn)) {
                        return btn;
                    }
                } catch (Exception ignored) {}
            }
            // 页面已存在主岗位操作区但未找到可点击申请按钮（如已下线/不可申请/结构异常），绝不扩散到整页乱点其他入口
            return null;
        }
        for (String sel : selectors) {
            try {
                Locator btns = targetPage.locator(sel);
                int n = Math.min(btns.count(), 10);
                for (int i = 0; i < n; i++) {
                    Locator btn = btns.nth(i);
                    if (isVisibleSafe(btn) && !isInsideRecommendationSection(btn) && isActionableApplyCandidate(btn)) {
                        return btn;
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean isActionableApplyCandidate(Locator btn) {
        try {
            String txt = btn.textContent();
            if (txt != null && (txt.contains("已申请") || txt.contains("已投递")
                    || txt.contains("已下线") || txt.contains("已暂停")
                    || txt.contains("取消") || txt.contains("撤销"))) {
                return false;
            }
            String cls = btn.getAttribute("class");
            if (cls != null && cls.contains("disabled")) {
                return false;
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 共享成功文案与数量判定（弹窗与 toast 共用）：
     * - 必须包含明确「投递成功 / 申请成功」；
     * - 若带有数量（如「投递成功 0 个」），严格要求数量 > 0，零份绝不误判为已投。
     */
    static boolean isPositiveApplySuccessText(String txt) {
        if (txt == null || txt.isBlank()) return false;
        String compact = txt.trim().replaceAll("\\s+", " ");
        if (!APPLY_SUCCESS_PATTERN.matcher(compact).find()) {
            return false;
        }
        Matcher counts = SUCCESS_COUNT_PATTERN.matcher(compact);
        while (counts.find()) {
            String count = counts.group(1) != null ? counts.group(1) : counts.group(2);
            try {
                if (Integer.parseInt(count) == 0) return false;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return true;
    }

    private boolean hasScopedApplySuccessReceipt(Page targetPage) {
        try {
            // 1. 51job 常见 ElementUI 结果弹窗：「投递成功 N 个」（须确认 N > 0）、.success-popup / .success-popup-2、或已发送在线简历后的附件选择框
            Locator dialogBodies = targetPage.locator(".el-dialog__body, .el-message-box__message, [role='dialog']");
            int dn = Math.min(dialogBodies.count(), 10);
            for (int i = 0; i < dn; i++) {
                Locator body = dialogBodies.nth(i);
                if (!isVisibleSafe(body)) continue;
                String text = body.textContent();
                if (isPositiveApplySuccessText(text)
                        || (text != null && text.contains("选择需要同步发送的附件简历"))) {
                    return true;
                }
            }

            // 2. 明确投递/申请成功 toast（与弹窗共用数量判定，零份如「投递成功 0 个」绝不判成功）
            Locator toasts = targetPage.locator(".el-message, .el-notification, [class*='toast']");
            int tn = Math.min(toasts.count(), 10);
            for (int i = 0; i < tn; i++) {
                Locator toast = toasts.nth(i);
                if (!isVisibleSafe(toast)) continue;
                if (isPositiveApplySuccessText(toast.textContent())) {
                    return true;
                }
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
    }

    private String detectScopedApplyFailure(Page targetPage) {
        try {
            String containerSel = "[role='dialog'], [role='alert'], .el-dialog__body, .el-message-box, " +
                    ".el-message, .el-notification, [class*='modal'], [class*='dialog'], [class*='toast']";
            Locator containers = targetPage.locator(containerSel);
            int n = Math.min(containers.count(), 20);
            for (int i = 0; i < n; i++) {
                Locator el = containers.nth(i);
                if (!isVisibleSafe(el)) continue;
                String txt = el.textContent();
                if (txt == null || txt.isBlank()) continue;
                String compact = txt.trim().replaceAll("\\s+", " ");
                if (compact.contains("今日投递太多") || compact.contains("您今日投递太多")
                        || compact.contains("休息一下明天再来") || compact.contains("达到上限") || compact.contains("次数过多")) {
                    isLimit = true;
                    return "51job 今日投递次数已达上限";
                }
                if (compact.contains("需要到企业招聘平台单独申请")
                        || (compact.contains("校招网申") && compact.contains("应届生求职平台")
                        && (compact.contains("跳转") || compact.contains("需前往")))) {
                    return EXTERNAL_APPLICATION;
                }
                if (compact.contains("简历不完整") || compact.contains("完善简历") || compact.contains("创建简历")
                        || compact.contains("缺失简历信息") || compact.contains("手机号码还未绑定")
                        || compact.contains("无法申请") || compact.contains("暂无法申请")
                        || compact.contains("职位已下线") || compact.contains("停止招聘") || compact.contains("已暂停招聘")
                        || compact.contains("投递失败") || compact.contains("申请失败")) {
                    return "51job 提示未能完成申请：" + (compact.length() > 60 ? compact.substring(0, 60) : compact);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static boolean isSearchRequest(String method, String url) {
        return "GET".equalsIgnoreCase(method) && url != null && url.contains("/api/job/search-pc");
    }

    private void handleSearchApiResponse(Response response) {
        try {
            String url = response.url();
            if (!isSearchRequest(response.request().method(), url)) {
                return;
            }
            Map<String, String> headers = response.headers();
            String ct = headers != null ? headers.getOrDefault("content-type", headers.get("Content-Type")) : null;
            if (response.status() != 200) {
                record51jobSearchDiag("JOB51_SEARCH_HTTP_" + response.status(), response.status(), ct, null);
                return;
            }
            if (ct != null && !ct.toLowerCase(Locale.ROOT).contains("json")) {
                record51jobSearchDiag("JOB51_SEARCH_NON_JSON", 200, ct, "non-json content-type");
                return;
            }
            acceptSearchText(url, response.text(), ct);
        } catch (Exception e) {
            log.debug("解析 51job 搜索接口响应异常: {}", e.getMessage());
        }
    }

    private void acceptSearchText(String url, String text) {
        BackgroundReads.checkActive();
        acceptSearchText(url, text, null);
    }

    private void acceptSearchText(String url, String text, String ct) {
        String requestId = extractQueryParam(url, "requestId");
        if (!isBlank(requestId) && !processedRequestIds.add(requestId)) return;
        searchApiRespondedOnPage = true;
        if (text == null || text.isBlank() || text.trim().startsWith("<")) {
            record51jobSearchDiag("JOB51_SEARCH_HTML_BODY", 200, ct, "startsWithHtml");
            return;
        }
        List<Job51Entity> parsed = parseSearchApiJson(text);
        if (!parsed.isEmpty()) {
            lastPageApiEntities.clear();
            lastPageApiEntities.addAll(parsed);
            for (Job51Entity e : parsed) {
                if (e.getJobId() != null) {
                    interceptedJobsById.put(e.getJobId(), e);
                }
            }
            log.debug("拦截到 51job 搜索接口 {} 条岗位数据", parsed.size());
        } else if (diagnosticsService != null && diagnosticsService.isDetailedEnabled()) {
            record51jobSearchDiag("JOB51_SEARCH_EMPTY_PARSED", 200, ct, summarize51jobSearchJsonSchema(text));
        }
    }

    private void record51jobSearchDiag(String code, int httpStatus, String contentType, String schemaNote) {
        if (diagnosticsService == null || !diagnosticsService.isDetailedEnabled()) return;
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("httpStatus", httpStatus);
            if (contentType != null && !contentType.isBlank()) {
                String type = contentType.toLowerCase(Locale.ROOT);
                meta.put("contentType", type.contains("json") ? "JSON" : type.contains("html") ? "HTML" : "OTHER");
            }
            if (schemaNote != null && !schemaNote.isBlank()) {
                meta.put("schema", schemaNote);
            }
            diagnosticsService.record("51job", BrowserDiagnosticsService.CAT_COLLECT_DIAG, "WARN", code,
                    "51job 搜索接口异常（" + code + "，HTTP " + httpStatus + "）", meta);
        } catch (Exception ignored) {
        }
    }

    private static String summarize51jobSearchJsonSchema(String text) {
        try {
            JsonNode root = OBJECT_MAPPER.readTree(text.trim());
            if (root == null || !root.isObject()) return "non-object";
            String status = DiagnosticLogSanitizer.safeStatusCode(root.path("status").asText(""));
            String code = DiagnosticLogSanitizer.safeStatusCode(root.path("code").asText(""));
            JsonNode rb = root.path("resultbody");
            return "status=" + status + ",code=" + code + ",resultType=" + rb.getNodeType();
        } catch (Exception e) {
            return "parse-error";
        }
    }

    private void record51jobDetailDiag(Page targetPage, String category, String requestedLink) {
        if (diagnosticsService == null || !diagnosticsService.isDetailedEnabled()) return;
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("category", category);
            if (!isBlank(requestedLink)) {
                meta.put("requestedPath", DiagnosticLogSanitizer.stripUrlQuery(requestedLink));
            }
            if (targetPage != null) {
                meta.put("landedPath", DiagnosticLogSanitizer.stripUrlQuery(safeUrl(targetPage)));
            }
            diagnosticsService.record("51job", BrowserDiagnosticsService.CAT_COLLECT_DIAG, "WARN",
                    "JOB51_DETAIL_FAIL", "51job 详情补抓未取得正文（" + category + "）", meta);
        } catch (Exception ignored) {
        }
    }

    private void record51jobApplyDiag(Page targetPage, String outcomeCode, DeliveryBlock block, ApplyOutcome apiOutcome) {
        if (diagnosticsService == null) return;
        if (!diagnosticsService.isDetailedEnabled()) {
            diagnosticsService.recordBasicFailure("51job", BrowserDiagnosticsService.CAT_DELIVER_DIAG,
                    "JOB51_APPLY_" + outcomeCode);
            return;
        }
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("outcome", outcomeCode);
            meta.put("pagePath", DiagnosticLogSanitizer.stripUrlQuery(safeUrl(targetPage)));
            if (block != null && block != DeliveryBlock.NONE) {
                meta.put("block", block.name());
            }
            if (apiOutcome != null) {
                meta.put("apiState", apiOutcome.state().name());
            }
            if (targetPage != null) {
                try {
                    Object raw = targetPage.evaluate("""
                        () => {
                          const vis = (el) => {
                            if (!el) return false;
                            const st = window.getComputedStyle(el);
                            if (!st || st.display === 'none' || st.visibility === 'hidden' || st.opacity === '0') return false;
                            const r = el.getBoundingClientRect();
                            return r.width > 0 && r.height > 0;
                          };
                          const bucket = (txt) => {
                            const t = (txt || '').trim().replace(/\\s+/g, '');
                            if (!t) return 'EMPTY';
                            if (t.includes('已投递')) return '已投递';
                            if (t.includes('已申请')) return '已申请';
                            if (t.includes('立即投递')) return '立即投递';
                            if (t.includes('申请职位')) return '申请职位';
                            if (t.includes('立即申请')) return '立即申请';
                            if (t.includes('已下线') || t.includes('已暂停') || t.includes('停止招聘')) return '已下线';
                            if (t.includes('继续沟通')) return '继续沟通';
                            return 'OTHER';
                          };
                          const btns = Array.from(document.querySelectorAll('.tHeader .op a, .tHeader .op button, .tHeader .op div[class*="apply"], .apply-btn-new, .apply-btn, a#app_ck'))
                            .slice(0, 8)
                            .map(el => el.tagName
                              + (vis(el) ? '[V]' : '[H]') + '=' + bucket(el.textContent));
                          const dialogs = Array.from(document.querySelectorAll('.el-dialog, .el-message-box, .el-message, [role="dialog"], .apply-component-resume-dialog, .success-popup'))
                            .filter(vis).slice(0, 5)
                            .map(el => el.matches('.success-popup') ? 'success' : 'dialog');
                          return { btns: btns.join(' | '), dialogs: dialogs.join(' | ') };
                        }
                        """);
                    if (raw instanceof Map<?, ?> m) {
                        Object b = m.get("btns");
                        Object d = m.get("dialogs");
                        if (b != null && !String.valueOf(b).isBlank()) meta.put("actionButtons", String.valueOf(b));
                        if (d != null && !String.valueOf(d).isBlank()) meta.put("visibleDialogs", String.valueOf(d));
                    }
                } catch (Exception ignored) {
                }
            }
            String level = ("CONFIRMED_SUCCESS".equals(outcomeCode) || "ALREADY_APPLIED".equals(outcomeCode)
                    || "HISTORY_CONFIRMED".equals(outcomeCode)) ? "INFO" : "WARN";
            diagnosticsService.record("51job", BrowserDiagnosticsService.CAT_DELIVER_DIAG, level,
                    "JOB51_APPLY_" + outcomeCode,
                    "51job 单岗投递诊断: " + outcomeCode, meta);
        } catch (Exception ignored) {
        }
    }

    /**
     * 纯静态解析 51job 搜索接口 JSON（兼容 resultbody.job.items / data.items / data.jobList 等结构），
     * 补齐 JSON 数组标签、公司性质/融资、商圈与经纬度坐标，便于单测直接覆盖。
     */
    public static List<Job51Entity> parseSearchApiJson(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        String trimmed = json.trim();
        if (trimmed.startsWith("<")) return Collections.emptyList();
        List<Job51Entity> results = new ArrayList<>();
        try {
            JsonNode root = OBJECT_MAPPER.readTree(trimmed);
            JsonNode list = root.path("resultbody").path("job").path("items");
            if (!list.isArray()) list = root.path("data").path("items");
            if (!list.isArray()) list = root.path("data").path("jobList");
            if (!list.isArray()) list = root.path("data").path("list");
            if (!list.isArray()) list = root.path("data").path("jobs");
            if (!list.isArray()) list = root.path("job").path("items");
            if (!list.isArray()) list = root.path("resultbody").path("items");
            if (!list.isArray()) return results;

            for (JsonNode item : list) {
                Long jobId = readLong(item.path("jobId"));
                if (jobId == null) continue;

                Job51Entity e = new Job51Entity();
                e.setJobId(jobId);
                e.setJobTitle(readText(item, "jobName", "jobTitle", "title"));
                e.setJobSalaryText(readText(item, "provideSalaryString", "salaryDesc", "salary", "salaryText"));
                String area = readText(item, "jobAreaString", "jobArea", "cityName");
                e.setJobArea(area);
                String district = firstNonBlank(
                        readText(item.path("jobAreaLevelDetail"), "districtString", "landMarkString"),
                        extractDistrictFromArea(area)
                );
                e.setBusinessDistrict(district);
                e.setJobEduReq(readText(item, "degreeString", "degree", "requireEduLevel"));
                e.setJobExpReq(readText(item, "workYearString", "workYear", "requireWorkYears"));
                e.setJobPublishTime(readText(item, "issueDateString", "issueDate", "updateDate", "refreshTime"));

                e.setCompId(readLong(item.path("ctmId"), item.path("companyId")));
                e.setCompName(readText(item, "fullCompanyName", "companyName", "ctmName"));
                e.setCompIndustry(readText(item, "industryType1Str", "industry", "compIndustry"));
                e.setCompScale(readText(item, "companySizeString", "companySize", "compScale"));
                e.setFinancingStage(readText(item, "companyTypeString", "companyStage", "financingStage"));

                e.setHrId(readText(item, "hrUid", "recruiterId"));
                e.setHrName(readText(item, "hrName", "recruiterName"));
                e.setHrTitle(readText(item, "hrPosition", "recruiterTitle"));
                String hrActive = firstNonBlank(
                        readText(item, "hrActiveStatusGreen", "hrActiveStatus", "hrActiveText", "activeStatus"),
                        readFirstArrayText(item.path("hrLabels"))
                );
                if (hrActive == null && item.path("hrIsOnline").asBoolean(false)) {
                    hrActive = "在线";
                }
                e.setHrActiveStatus(hrActive);
                e.setJobDescription(readText(item, "jobDescribe", "jobDescription"));

                String detailAddr = composeAddressFromAreaDetail(item);
                if (detailAddr != null) {
                    e.setCompanyAddress(detailAddr);
                }
                if (item.path("isApply").asBoolean(false) || "1".equals(readText(item, "isApply"))) {
                    e.setDeliveryStatus("已投递");
                }

                // 岗位标签统一序列化为 JSON 数组供 10 维评分直接消费（过滤与经验/学历独立字段完全重复的标签，避免前端双显）
                LinkedHashSet<String> labels = new LinkedHashSet<>();
                collectLabels(item.path("jobTags"), labels);
                collectLabels(item.path("jobTagsForOrder"), labels);
                collectLabels(item.path("welfareList"), labels);
                String termStr = readText(item, "termStr");
                if (termStr != null) labels.add(termStr);
                removeRedundantMetaLabels(labels, e.getJobExpReq(), e.getJobEduReq());
                if (!labels.isEmpty()) {
                    try {
                        e.setJobLabels(OBJECT_MAPPER.writeValueAsString(new ArrayList<>(labels)));
                    } catch (Exception ignored) {}
                }

                // 若搜索接口携带有效经纬度，顺手记录供通勤半径评分直接使用
                Double lon = readDouble(item.path("lon"), item.path("longitude"));
                Double lat = readDouble(item.path("lat"), item.path("latitude"));
                if (lon != null && lat != null && Math.abs(lon) > 1.0 && Math.abs(lat) > 1.0) {
                    e.setLongitude(lon);
                    e.setLatitude(lat);
                    e.setGeoSource("PLATFORM_API");
                }

                String jobHref = readText(item, "jobHref");
                e.setJobLink(normalizeJobLink(jobHref, jobId));
                results.add(e);
            }
        } catch (Exception e) {
            log.debug("解析 51job 搜索 JSON 失败: {}", e.getMessage());
        }
        return results;
    }

    private static void collectLabels(JsonNode arr, Set<String> sink) {
        if (arr == null || !arr.isArray()) return;
        for (JsonNode n : arr) {
            String t = safeNodeText(n);
            if (t != null && !t.isBlank()) sink.add(t.trim());
        }
    }

    private static String readFirstArrayText(JsonNode arr) {
        if (arr == null || !arr.isArray()) return null;
        for (JsonNode n : arr) {
            String t = safeNodeText(n);
            if (t != null && !t.isBlank()) return t.trim();
        }
        return null;
    }

    private static String composeAddressFromAreaDetail(JsonNode item) {
        if (item == null || item.isMissingNode() || item.isNull()) return null;
        String direct = readText(item, "workAddress", "companyAddress", "address");
        if (direct != null) return direct;
        JsonNode detail = item.path("jobAreaLevelDetail");
        LinkedHashSet<String> parts = new LinkedHashSet<>();
        String city = readText(detail, "cityString");
        String district = readText(detail, "districtString");
        String landmark = firstNonBlank(readText(detail, "landMarkString"), readText(item, "landmarkString"));
        if (city != null) parts.add(city);
        if (district != null) parts.add(district);
        if (landmark != null) parts.add(landmark);
        if (parts.isEmpty()) return null;
        return String.join("-", parts);
    }

    private void resetSearchResults() {
        lastPageApiEntities.clear();
        interceptedJobsById.clear();
        searchApiRespondedOnPage = false;
    }

    private void collectByKeyword(String keyword, ExecutionMode mode, boolean effectiveAutoDeliver) {
        if (BackgroundReads.active()) {
            if (effectiveAutoDeliver) throw new IllegalStateException("只读巡检禁止自动联系");
            String term = keyword == null ? "" : keyword.replace("\"", "").trim();
            if (term.isEmpty()) return;
            String searchUrl = buildSearchUrl(term);
            // 只设置本轮独占的临时页，DOM 换卡后过期定位不得长时间占住控制线程。
            BackgroundReads.read(() -> { page.setDefaultTimeout(READ_LOCATOR_TIMEOUT_MS); return null; });
            BackgroundReads.searchText(page, searchUrl, this::resetSearchResults, Job51::isSearchRequest, this::acceptSearchText,
                    () -> collectSearchResults(keyword, mode, false, true));
        } else {
            collectSearchResults(keyword, mode, effectiveAutoDeliver, false);
        }
    }

    private void collectSearchResults(String keyword, ExecutionMode mode, boolean effectiveAutoDeliver, boolean loaded) {
        String cleanKeyword = keyword == null ? "" : keyword.replace("\"", "").trim();
        if (cleanKeyword.isEmpty()) return;

        int maxScanForKeyword = mode == ExecutionMode.MONITOR_SCAN
                ? Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorScan(),
                        config.getMonitorMaxScan() != null ? config.getMonitorMaxScan() : Job51Config.DEFAULT_MONITOR_MAX_SCAN))
                : Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullScan(),
                        config.getFullMaxScan() != null ? config.getFullMaxScan() : Job51Config.DEFAULT_FULL_MAX_SCAN));
        int baseMaxPages = mode == ExecutionMode.MONITOR_SCAN ? 5 : 20;
        int maxPages = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                ? Math.max(baseMaxPages, Math.min(500, (maxScanForKeyword + 19) / 20 + 2))
                : baseMaxPages;
        int scannedForKeyword = 0;

        try {
            if (!loaded) {
                lastPageApiEntities.clear();
                searchApiRespondedOnPage = false;
            }
            String searchUrl = buildSearchUrl(cleanKeyword);
            log.info("开始采集 51job 关键词: {} (mode={}, maxScan={}, autoDeliver={})",
                    cleanKeyword, mode, maxScanForKeyword, effectiveAutoDeliver);
            if (!loaded) {
                page.navigate(searchUrl, new Page.NavigateOptions().setTimeout(30_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                PlaywrightUtil.sleep(2);
            }

            if (checkAndRecordBlock(page)) {
                log.warn("51job 导航搜索页命中{}: {}", hitLoginExpired ? "登录失效" : "访问验证", safeUrl(page));
                return;
            }

            // 兼容 51job 默认排序触发一次接口刷新（2026-12-15 实测排序控件为非 div 的 .ss 元素）
            try {
                if (loaded) {
                    Runnable guard = BackgroundReads.guard();
                    boolean sorted = captureSearchAction(() -> clickSortOption(guard), 3000);
                    if (sorted) BackgroundReads.pause(page, 1000);
                } else if (clickSortOption(BackgroundReads.guard())) {
                    PlaywrightUtil.sleep(1);
                }
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception ignored) {}

            for (int pageNum = 1; pageNum <= maxPages && scannedForKeyword < maxScanForKeyword; pageNum++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                if (isBlocked()) {
                    return;
                }

                currentPageNum = pageNum;
                if (pageNum > 1) {
                    Long previousApiFirstId = !lastPageApiEntities.isEmpty()
                            ? lastPageApiEntities.get(0).getJobId() : null;
                    resetSearchResults();
                    if (!jumpToPage(pageNum, previousApiFirstId)) {
                        break;
                    }
                    pauseBetweenReads(2000);
                    if (checkAndRecordBlock(page)) {
                        log.warn("51job 翻页后命中{}: {}", hitLoginExpired ? "登录失效" : "访问验证", safeUrl(page));
                        break;
                    }
                }

                if (BackgroundReads.read(this::detectNoJobs51job)) {
                    sendProgress("关键词「" + cleanKeyword + "」暂无更多符合条件的职位", null, null);
                    break;
                }

                sendProgress(String.format("正在采集「%s」第 %d 页（已扫 %d 岗）", cleanKeyword, pageNum, scannedCount),
                        pageNum, maxPages);

                int remainingBudget = maxScanForKeyword == Integer.MAX_VALUE
                        ? Integer.MAX_VALUE
                        : Math.max(0, maxScanForKeyword - scannedForKeyword);
                int processed = collectCurrentPage(cleanKeyword, remainingBudget, effectiveAutoDeliver);
                if (processed < 0 || isBlocked() || stoppedByUser || isLimit) {
                    break;
                }
                if (processed == 0) {
                    break;
                }
                scannedForKeyword += processed;
                if (scannedForKeyword >= maxScanForKeyword) {
                    log.info("51job 关键词【{}】已达本轮上限 {} 岗，结束翻页", cleanKeyword, maxScanForKeyword);
                    break;
                }
                pauseBetweenReads(2000);
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception e) {
            failedKeywordCount++;
            String detail = e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : e.getClass().getSimpleName();
            lastScanError = "关键词「" + cleanKeyword + "」采集失败：" + detail;
            log.error("采集 51job 关键词【{}】出现异常", cleanKeyword, e);
            sendProgress(lastScanError, null, null);
        }
    }

    private boolean captureSearchAction(Supplier<Boolean> trigger, int timeoutMillis) {
        return BackgroundReads.clickText(page, trigger, Job51::isSearchRequest, this::acceptSearchText, timeoutMillis);
    }

    private void pauseBetweenReads(int millis) {
        if (BackgroundReads.active()) BackgroundReads.pause(page, millis);
        else PlaywrightUtil.sleepMs(millis);
    }

    private boolean clickSortOption(Runnable guard) {
        Locator option = page.locator(".ss").first();
        if (option.count() == 0 || !isVisibleSafe(option) || shouldStop()) return false;
        guard.run();
        option.click(new Locator.ClickOptions().setTimeout(1500));
        return true;
    }

    /** 一次读取整页原始属性快照。ID 冲突核对、埋点 JSON 解析和去重均留在平台线程。 */
    private List<Job51Entity> readCards(int limit) {
        List<Job51Entity> firstVisible = List.of();
        for (String selector : CARD_SELECTOR_PRIORITY) {
            Object result = BackgroundReads.read(() -> page.locator(selector + ":visible").evaluateAll("""
                    (cards, limit) => cards.slice(0, limit).map(card => {
                      const attrs = ['data-jobid','data-analysis-jobid','data-job-id'];
                      const ids = node => attrs.map(attr => node.getAttribute(attr)).filter(Boolean);
                      const nested = [...card.querySelectorAll('[data-jobid],[data-analysis-jobid],[data-job-id]')];
                      const sensors = [card, ...card.querySelectorAll('[sensorsdata]')];
                      const links = [...card.querySelectorAll("a[href*='/pc/jobdetail'],a[href*='jobs.51job.com/'],a.jname[href],a[href*='jobId=']")];
                      if (nested.length > 200 || sensors.length > 201 || links.length > 200) return {};
                      const meta = [...card.querySelectorAll(".d span, .tags span, [class*='tag'], [class*='info'] span")]
                        .map(el => el.textContent?.trim()).filter(Boolean).slice(0, 8);
                      return { ids: [...ids(card), ...nested.flatMap(ids)],
                        sensors: sensors.map(el => el.getAttribute('sensorsdata')).filter(Boolean),
                        links: links.map(el => el.getAttribute('href')).filter(Boolean),
                        title: card.querySelector("[class*='jname'],a.jname")?.textContent?.trim() || '',
                        company: card.querySelector("[class*='cname'],a.cname")?.textContent?.trim() || '',
                        salary: card.querySelector("[class*='sal'],.sal")?.textContent?.trim() || '',
                        area: card.querySelector("[class*='area'],.area,.d.at")?.textContent?.trim() || '',
                        meta };
                    })
                    """, limit));
            if (!(result instanceof List<?> rows) || rows.isEmpty()) continue;
            List<Job51Entity> cards = new ArrayList<>(rows.size());
            for (Object row : rows) {
                var entity = new Job51Entity();
                if (row instanceof Map<?, ?> fields) {
                    Set<Long> ids = new HashSet<>();
                    collectIds(ids, fields.get("ids"), Job51::parseDigitsJobId);
                    collectIds(ids, fields.get("links"), Job51::parseJobIdFromHref);
                    collectIds(ids, fields.get("sensors"), Job51::parseJobIdFromSensorsData);
                    if (ids.size() == 1) {
                        Long resolvedId = ids.iterator().next();
                        entity.setJobId(resolvedId);
                        entity.setJobLink(selectVerifiedCardHref(asStringList(fields.get("links")), resolvedId));
                        entity.setJobTitle(trimToNull(fields.get("title")));
                        entity.setCompName(trimToNull(fields.get("company")));
                        applyDomFallbackMeta(entity, trimToNull(fields.get("salary")),
                                trimToNull(fields.get("area")), asStringList(fields.get("meta")));
                    }
                }
                cards.add(entity);
            }
            if (cards.stream().limit(5).anyMatch(card -> card.getJobId() != null)) return cards;
            if (firstVisible.isEmpty()) firstVisible = cards;
        }
        return firstVisible;
    }

    private static List<String> asStringList(Object raw) {
        if (!(raw instanceof List<?> list) || list.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(list.size());
        for (Object item : list) {
            if (item instanceof String text && !text.isBlank()) out.add(text.trim());
        }
        return out;
    }

    private static String trimToNull(Object raw) {
        if (!(raw instanceof String text)) return null;
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private static void applyDomFallbackMeta(Job51Entity entity, String salary, String area, List<String> meta) {
        if (entity == null) return;
        if (!isBlank(salary)) entity.setJobSalaryText(salary.trim());
        if (!isBlank(area)) {
            DetailMsgMeta parsed = parseDetailMsgMeta(area);
            if (!isBlank(parsed.area())) {
                entity.setJobArea(parsed.area());
                entity.setBusinessDistrict(extractDistrictFromArea(parsed.area()));
            }
            if (!isBlank(parsed.experience()) && isBlank(entity.getJobExpReq())) {
                entity.setJobExpReq(parsed.experience());
            }
            if (!isBlank(parsed.degree()) && isBlank(entity.getJobEduReq())) {
                entity.setJobEduReq(parsed.degree());
            }
        }
        if (meta != null) {
            for (String tag : meta) {
                classifyDomTag(entity, tag);
            }
        }
    }

    private static void removeRedundantMetaLabels(Set<String> labels, String expReq, String eduReq) {
        if (labels == null || labels.isEmpty()) return;
        String expNorm = normalizeMetaToken(expReq);
        String eduNorm = normalizeMetaToken(eduReq);
        labels.removeIf(raw -> {
            String norm = normalizeMetaToken(raw);
            if (norm.isEmpty()) return true;
            return (!expNorm.isEmpty() && norm.equals(expNorm))
                    || (!eduNorm.isEmpty() && norm.equals(eduNorm));
        });
    }

    private static String normalizeMetaToken(String raw) {
        if (raw == null) return "";
        return raw.replace('\u00A0', ' ').replaceAll("\\s+", "").trim().toLowerCase(Locale.ROOT);
    }

    private static final Pattern INLINE_EXP_PATTERN = Pattern.compile(
            "(?:无需经验|无工作经验|经验不限|在校生/应届生|在校/应届|应届毕业生|应届生|在校生|"
                    + "[0-9]+\\s*[-~～至]\\s*[0-9]+\\s*年(?:工作)?(?:经验)?|"
                    + "[0-9]+\\s*年(?:及以上|以上|以下|以内|工作经验|经验)?)"
    );
    private static final Pattern INLINE_EDU_PATTERN = Pattern.compile(
            "(?:中技/中专|中专/中技|中专/高中|高中/中专|"
                    + "大专(?:及以上|以上)?|本科(?:及以上|以上)?|硕士(?:及以上|以上)?|博士(?:及以上|以上)?|"
                    + "中专(?:及以上|以上)?|中技(?:及以上|以上)?|高中(?:及以上|以上)?|初中(?:及以上|以上)?|学历不限)"
    );
    private static final Pattern INLINE_NOISE_PATTERN = Pattern.compile(
            "(?:招(?:若干|[0-9]+)人|(?:[0-9]{2,4}-)?[0-9]{1,2}-[0-9]{1,2}发布|今日发布|刚刚发布)"
    );
    private static final Pattern PURE_EXP_PATTERN = Pattern.compile("^" + INLINE_EXP_PATTERN.pattern() + "$");
    private static final Pattern PURE_EDU_PATTERN = Pattern.compile("^" + INLINE_EDU_PATTERN.pattern() + "$");
    private static final Pattern PURE_NOISE_PATTERN = Pattern.compile("^" + INLINE_NOISE_PATTERN.pattern() + "$");
    // [PIT-11] 51job RPO/代招详情页 .msg.ltype 可能前置「客户公司：XXX」节点，不得误判为工作地点（2026-12-25 真机实证）
    private static final Pattern NON_AREA_META_PATTERN = Pattern.compile(
            "^(?:(?:客户公司|客户企业|入职公司|用工单位|代招企业|代招公司|招聘企业|合作企业|所属公司|公司名称|工作性质|职位类型)\\s*[:：].*"
                    + "|.*[:：].*"
                    + "|.{4,}(?:有限公司|有限责任公司|股份有限公司|集团有限公司)"
                    + "|全职|兼职|实习|校园招聘|社会招聘)$"
    );

    public record DetailMsgMeta(String area, String experience, String degree) {
        public static final DetailMsgMeta EMPTY = new DetailMsgMeta(null, null, null);
    }

    private static boolean isDegreeToken(String t) {
        return t != null && PURE_EDU_PATTERN.matcher(t.trim()).matches();
    }

    private static boolean isExperienceToken(String t) {
        return t != null && PURE_EXP_PATTERN.matcher(t.trim()).matches();
    }

    public static boolean isNonAreaMetaToken(String t) {
        if (isBlank(t)) return false;
        String trimmed = t.trim();
        return PURE_NOISE_PATTERN.matcher(trimmed).matches()
                || NON_AREA_META_PATTERN.matcher(trimmed).matches();
    }

    /** 判断 51job 商圈/区县字段是否混入了竖线、经验/学历、客户公司前缀或其他非地区脏串。 */
    public static boolean isDirtyBusinessDistrict(String rawDistrict) {
        if (isBlank(rawDistrict)) return false;
        String normalized = rawDistrict.replace('\u00A0', ' ').trim();
        if (normalized.matches("^[|｜·•・\\-/,.:：]+$")) return true;
        return isDirtyJobArea(normalized) || isNonAreaMetaToken(normalized);
    }

    /** 判断 51job 地区字段是否混入了换行、竖线、客户公司前缀或拼接的经验/学历/招人元信息。 */
    public static boolean isDirtyJobArea(String rawArea) {
        if (isBlank(rawArea)) return false;
        String normalized = rawArea.replace('\u00A0', ' ').trim();
        if (normalized.contains("\n") || normalized.contains("\r")
                || normalized.contains("|") || normalized.contains("｜")) {
            return true;
        }
        if (NON_AREA_META_PATTERN.matcher(normalized).matches()) {
            return true;
        }
        if (INLINE_EXP_PATTERN.matcher(normalized).find()
                || INLINE_EDU_PATTERN.matcher(normalized).find()
                || INLINE_NOISE_PATTERN.matcher(normalized).find()) {
            return true;
        }
        return false;
    }

    /** 快速预判 JSON 数组标签字符串是否可能包含待过滤的经验/学历词条，避免启动自愈对干净行做无谓 JSON 解析。 */
    public static boolean mayContainRedundantMetaLabel(String rawLabelsJson, String expReq, String eduReq) {
        if (isBlank(rawLabelsJson) || (isBlank(expReq) && isBlank(eduReq))) return false;
        String trimmed = rawLabelsJson.trim();
        if (!trimmed.startsWith("[")) return false;
        if (trimmed.contains("\\u") || trimmed.contains("\\U")) return true;
        String compact = trimmed.replace('\u00A0', ' ').replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
        if (!isBlank(expReq)) {
            String normExp = expReq.replace('\u00A0', ' ').replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            if (!normExp.isEmpty() && compact.contains(normExp)) return true;
        }
        if (!isBlank(eduReq)) {
            String normEdu = eduReq.replace('\u00A0', ' ').replaceAll("\\s+", "").toLowerCase(Locale.ROOT);
            if (!normEdu.isEmpty() && compact.contains(normEdu)) return true;
        }
        return false;
    }

    /** 过滤 JSON 数组格式岗位标签中与独立经验/学历字段重复的项，返回清洗后的 JSON 数组或原值。 */
    public static String stripRedundantMetaLabelsJson(String rawLabelsJson, String expReq, String eduReq) {
        if (isBlank(rawLabelsJson) || (isBlank(expReq) && isBlank(eduReq))) return rawLabelsJson;
        String trimmed = rawLabelsJson.trim();
        if (!trimmed.startsWith("[")) return rawLabelsJson;
        try {
            JsonNode arr = OBJECT_MAPPER.readTree(trimmed);
            if (!arr.isArray()) return rawLabelsJson;
            LinkedHashSet<String> kept = new LinkedHashSet<>();
            int originalCount = 0;
            for (JsonNode n : arr) {
                if (n != null && n.isTextual()) {
                    String s = n.asText().trim();
                    if (!s.isEmpty()) {
                        originalCount++;
                        kept.add(s);
                    }
                }
            }
            removeRedundantMetaLabels(kept, expReq, eduReq);
            if (kept.size() == originalCount) return rawLabelsJson;
            return kept.isEmpty() ? null : OBJECT_MAPPER.writeValueAsString(new ArrayList<>(kept));
        } catch (Exception ignored) {
            return rawLabelsJson;
        }
    }

    /**
     * 解析 51job 详情页 `.msg.ltype` 或卡片区域元信息：
     * 1. 兼容 ASCII `|`、全角 `｜`、换行 `\n`、空白分隔；
     * 2. 兼容单年经验（如 `1年`）、`中技/中专`、`招1人` 尾缀；
     * 3. 兼容旧版 `.textContent` 无空格无缝粘连串（如 `杭州-钱塘区2年及以上本科招1人`）。
     */
    public static DetailMsgMeta parseDetailMsgMeta(String rawMsgLine) {
        if (isBlank(rawMsgLine)) return DetailMsgMeta.EMPTY;
        String normalized = rawMsgLine.replace('\u00A0', ' ').trim();
        if (normalized.isEmpty()) return DetailMsgMeta.EMPTY;
        String[] primarySegments = normalized.split("[|｜\\r\\n]+");
        List<String> tokens = new ArrayList<>();
        for (String seg : primarySegments) {
            if (seg == null) continue;
            String trimmedSeg = seg.trim();
            if (trimmedSeg.isEmpty()) continue;
            if (normalized.contains("|") || normalized.contains("｜")) {
                tokens.add(trimmedSeg);
            } else {
                for (String sub : trimmedSeg.split("\\s+")) {
                    if (!sub.isEmpty()) tokens.add(sub);
                }
            }
        }
        if (tokens.isEmpty()) return DetailMsgMeta.EMPTY;

        String area = null;
        String experience = null;
        String degree = null;
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i).trim();
            if (token.isEmpty() || isNonAreaMetaToken(token)) {
                continue;
            }
            if (isDegreeToken(token)) {
                if (degree == null) degree = token;
                continue;
            }
            if (isExperienceToken(token)) {
                if (experience == null) experience = token;
                continue;
            }
            Matcher expM = INLINE_EXP_PATTERN.matcher(token);
            Matcher eduM = INLINE_EDU_PATTERN.matcher(token);
            Matcher noiseM = INLINE_NOISE_PATTERN.matcher(token);
            boolean hasExp = expM.find();
            boolean hasEdu = eduM.find();
            boolean hasNoise = noiseM.find();
            if (hasExp || hasEdu || hasNoise) {
                int cutAt = token.length();
                if (hasExp) {
                    if (experience == null) experience = expM.group().replaceAll("\\s+", "");
                    cutAt = Math.min(cutAt, expM.start());
                }
                if (hasEdu) {
                    if (degree == null) degree = eduM.group().replaceAll("\\s+", "");
                    cutAt = Math.min(cutAt, eduM.start());
                }
                if (hasNoise) {
                    cutAt = Math.min(cutAt, noiseM.start());
                }
                if (area == null && cutAt > 0) {
                    String prefix = token.substring(0, cutAt).replaceAll("[\\s·•・|/,:：]+$", "").trim();
                    if (!prefix.isEmpty() && prefix.length() <= 32 && !isNonAreaMetaToken(prefix)) {
                        area = prefix;
                    }
                }
                continue;
            }
            // 51job .msg.ltype 中工作地点恒位于经验/学历之前；跳过前置「客户公司：...」后取首个有效地点片段，避免把尾随语言要求（如英语良好）误认作地点
            if (area == null && experience == null && degree == null && token.length() <= 32) {
                area = token;
            }
        }
        return new DetailMsgMeta(area, experience, degree);
    }

    private static void classifyDomTag(Job51Entity entity, String tag) {
        if (isBlank(tag)) return;
        String t = tag.trim();
        if (t.length() > 24) return;
        if (isBlank(entity.getJobEduReq()) && isDegreeToken(t)) {
            entity.setJobEduReq(t);
            return;
        }
        if (isBlank(entity.getJobExpReq()) && isExperienceToken(t)) {
            entity.setJobExpReq(t);
        }
    }

    private static void collectIds(Set<Long> ids, Object raw, java.util.function.Function<String, Long> parse) {
        if (raw instanceof List<?> values) {
            for (Object value : values) {
                if (value instanceof String text) {
                    Long id = parse.apply(text);
                    if (id != null) ids.add(id);
                }
            }
        }
    }

    private Long firstPageId() {
        if (!BackgroundReads.active()) return firstListedJobId(resolveCardLocator());
        return readCards(5).stream().map(Job51Entity::getJobId).filter(Objects::nonNull).findFirst().orElse(null);
    }

    private boolean waitForCards() {
        if (!BackgroundReads.active()) {
            page.waitForSelector(CARD_SELECTORS,
                    new Page.WaitForSelectorOptions().setState(WaitForSelectorState.ATTACHED).setTimeout(10_000));
            return true;
        }
        long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10);
        do {
            if (BackgroundReads.read(() -> page.locator(CARD_SELECTORS).count() > 0)) return true;
            if (checkAndRecordBlock(page)) return false;
            BackgroundReads.pause(page, 125);
        } while (System.nanoTime() < deadline);
        return false;
    }

    private int collectCurrentPage(String keyword, int remainingBudget, boolean effectiveAutoDeliver) {
        try {
            if (checkAndRecordBlock(page)) {
                return -1;
            }

            boolean cardsMounted = false;
            try {
                cardsMounted = waitForCards();
                if (isBlocked()) return -1;
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception waitEx) {
                if (checkAndRecordBlock(page)) {
                    return -1;
                }
                if (lastPageApiEntities.isEmpty()) {
                    log.debug("等待 51job 岗位卡片超时且未拦截到搜索接口数据: {}", waitEx.getMessage());
                    return 0;
                }
            }

            if (!BackgroundReads.active() && lastPageApiEntities.isEmpty()) {
                try {
                    page.waitForResponse(r -> {
                        try {
                            String u = r.url();
                            return u != null && u.contains("/api/job/search-pc") && r.status() == 200;
                        } catch (Exception ignored) { return false; }
                    }, new Page.WaitForResponseOptions().setTimeout(3000), () -> {});
                } catch (Exception ignored) {}
            }

            if (checkAndRecordBlock(page)) {
                return -1;
            }

            int cooldownHours = config.getMonitorDetailCooldownHours() != null
                    ? config.getMonitorDetailCooldownHours() : Job51Config.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
            LocalDateTime cooldownCutoff = LocalDateTime.now().minusHours(Math.max(1, cooldownHours));
            Set<String> starredWatchKeys = loadStarredWatchKeys();

            List<PageJob> pageJobs = new ArrayList<>();
            List<Job51Entity> detailCandidates = new ArrayList<>();
            int processedCount = 0;

            List<Job51Entity> snapshot = cardsMounted && BackgroundReads.active()
                    ? readCards(remainingBudget) : List.of();
            Locator cards = cardsMounted && !BackgroundReads.active() ? resolveCardLocator() : null;
            int cardCount = cards == null ? snapshot.size() : cards.count();
            List<Job51Entity> apiSnapshot = new ArrayList<>(lastPageApiEntities);

            if (cardCount > 0) {
                int limitCount = Math.min(cardCount, remainingBudget);
                log.info("51job 当前页检测到 {} 卡片（接口 {} 条），本轮处理 {} 岗", cardCount, apiSnapshot.size(), limitCount);
                for (int i = 0; i < limitCount; i++) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    Locator card = cards == null ? null : cards.nth(i);
                    Long cardJobId = card == null ? snapshot.get(i).getJobId() : extractJobIdFromCard(card);
                    Job51Entity incoming = cardJobId != null ? interceptedJobsById.get(cardJobId) : null;
                    if (incoming == null && i < apiSnapshot.size()) {
                        Job51Entity posCandidate = apiSnapshot.get(i);
                        if (cardJobId == null || cardJobId.equals(posCandidate.getJobId())) {
                            incoming = posCandidate;
                        }
                    }
                    if (incoming == null && cardJobId != null) {
                        incoming = card == null ? snapshot.get(i) : extractFallbackCardEntity(card, cardJobId);
                    }
                    if (incoming == null || incoming.getJobId() == null) continue;

                    if (activeTrackId != null && activeTrackId > 0) {
                        incoming.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                                incoming.getTrackIdsJson(), activeTrackId));
                    }
                    applyActiveSourceFields(incoming);
                    BackgroundReads.checkActive();
                    Job51Service.UpsertObservationResult res =
                            job51Service.upsertObservedJob(incoming, keyword, initialBaselineRun);
                    if (res == null || res.entity() == null) continue;

                    processedCount++;
                    scannedCount++;
                    Job51Entity saved = res.entity();
                    boolean ignoredOrClosed = Integer.valueOf(1).equals(saved.getUserIgnored())
                            || Integer.valueOf(1).equals(saved.getUserArchived())
                            || "CLOSED_CONFIRMED".equalsIgnoreCase(saved.getObservationStatus());

                    if (res.isNew()) {
                        newJobCount++;
                        if (saved.getJobId() != null) newJobIds.add(saved.getJobId());
                    } else {
                        listRefreshedCount++;
                        if (res.changed()) changeDetectedCount++;
                    }

                    if (isEligibleForJob51Detail(saved, res.isNew(), res.linkRepaired(), ignoredOrClosed, cooldownCutoff, starredWatchKeys)) {
                        detailCandidates.add(saved);
                    }

                    String effStatus = Integer.valueOf(1).equals(saved.getDelivered())
                            ? "已投递" : (saved.getDeliveryStatus() != null ? saved.getDeliveryStatus() : "未投递");
                    boolean cardIdVerified = cardJobId != null && cardJobId.equals(saved.getJobId());
                    pageJobs.add(new PageJob(i, saved.getJobId(), saved.getJobTitle(), saved.getCompName(),
                            effStatus, ignoredOrClosed, cardIdVerified, saved));
                }
            } else if (!apiSnapshot.isEmpty()) {
                int limitCount = Math.min(apiSnapshot.size(), remainingBudget);
                log.info("51job 卡片未挂载但接口返回 {} 条，直接按接口入库 {} 岗", apiSnapshot.size(), limitCount);
                for (int i = 0; i < limitCount; i++) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    Job51Entity incoming = apiSnapshot.get(i);
                    if (activeTrackId != null && activeTrackId > 0) {
                        incoming.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                                incoming.getTrackIdsJson(), activeTrackId));
                    }
                    applyActiveSourceFields(incoming);
                    BackgroundReads.checkActive();
                    Job51Service.UpsertObservationResult res =
                            job51Service.upsertObservedJob(incoming, keyword, initialBaselineRun);
                    if (res == null || res.entity() == null) continue;
                    processedCount++;
                    scannedCount++;
                    Job51Entity saved = res.entity();
                    boolean ignoredOrClosed = Integer.valueOf(1).equals(saved.getUserIgnored())
                            || Integer.valueOf(1).equals(saved.getUserArchived())
                            || "CLOSED_CONFIRMED".equalsIgnoreCase(saved.getObservationStatus());
                    if (res.isNew()) {
                        newJobCount++;
                        if (saved.getJobId() != null) newJobIds.add(saved.getJobId());
                    } else {
                        listRefreshedCount++;
                        if (res.changed()) changeDetectedCount++;
                    }
                    if (isEligibleForJob51Detail(saved, res.isNew(), res.linkRepaired(), ignoredOrClosed, cooldownCutoff, starredWatchKeys)) {
                        detailCandidates.add(saved);
                    }
                }
            }

            // 低风控受控详情补抓（独立临时标签页 + 持久化日预算）
            fetchDetailsWithinBudget(detailCandidates);

            if (isBlocked() || stoppedByUser) {
                return -1;
            }

            // 仅当双保险确认开启「自动投递」时，才逐张核验卡片执行受控申请（跳过已投 / 已忽略 / 已归档 / 已停招 / 缺 ID 卡片）
            if (effectiveAutoDeliver && !pageJobs.isEmpty()) {
                int dailyCap = config.getDailyDeliverLimit() != null
                        ? config.getDailyDeliverLimit()
                        : Job51Config.DEFAULT_DAILY_DELIVER_LIMIT;

                for (PageJob pj : pageJobs) {
                    if (stoppedByUser || shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    if (isBlocked() || checkAndRecordBlock(page)) {
                        return -1;
                    }
                    if ("已投递".equals(pj.deliveryStatus()) || pj.skipAutoDeliver()) {
                        continue;
                    }
                    Job51Entity latestEntity = pj.jobId() != null && job51Service != null
                            ? job51Service.getJob51ById(pj.jobId()) : null;
                    if (latestEntity == null) latestEntity = pj.snapshot();
                    List<String> blockReasons = evaluateAutoDeliverBlockReasons(latestEntity);
                    if (!blockReasons.isEmpty()) {
                        log.info("51job 自动投递跳过（{}）：{} - {} (jobId={})",
                                String.join("；", blockReasons), pj.companyName(), pj.jobTitle(), pj.jobId());
                        continue;
                    }
                    if (!pj.cardIdVerified()) {
                        log.info("51job 自动投递跳过（卡片未核验到与接口一致的 jobId）：{} - {} (jobId={})",
                                pj.companyName(), pj.jobTitle(), pj.jobId());
                        continue;
                    }

                    ElementHandle card = safeElementHandle(resolveVerifiedCardForJob(pj.index(), pj.jobId()));
                    if (card == null) {
                        log.info("51job 自动投递跳过（投递前未核对到与 jobId={} 一致的卡片）：{} - {}",
                                pj.jobId(), pj.companyName(), pj.jobTitle());
                        continue;
                    }

                    ElementHandle clickedHandle = null;
                    AtomicBoolean clickStarted = new AtomicBoolean(false);
                    String cardToken = UUID.randomUUID().toString();
                    try {
                        card.evaluate("(element, token) => element.dataset.zeqiJob51Card = token", cardToken);
                        Locator currentCard = page.locator("[data-zeqi-job51-card='" + cardToken + "']");
                        if (!pj.jobId().equals(extractJobIdFromCard(currentCard))) continue;

                        Locator cardApplyBtn = findCardApplyButton(currentCard);
                        if (cardApplyBtn != null) {
                            String txt = safeStr(cardApplyBtn.textContent()).trim();
                            if (txt.contains("已申请") || txt.contains("已投递")) {
                                job51Service.syncAlreadyDelivered(pj.jobId());
                                continue;
                            }
                            if (cardApplyBtn.getAttribute("disabled") != null
                                    || "true".equalsIgnoreCase(cardApplyBtn.getAttribute("aria-disabled"))) {
                                log.info("51job 自动投递跳过（卡片申请按钮不可用）：{} - {} (jobId={})",
                                        pj.companyName(), pj.jobTitle(), pj.jobId());
                                continue;
                            }
                            clickedHandle = safeElementHandle(cardApplyBtn);
                            if (clickedHandle == null) continue;
                            clickedHandle.scrollIntoViewIfNeeded();
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            if (!pj.jobId().equals(extractJobIdFromCard(currentCard))) continue;
                            if (!isCardApplyHandleStillActionable(clickedHandle, pj.jobId())) {
                                log.info("51job 自动投递跳过（滚动后按钮文案或状态变化）：{} - {} (jobId={})",
                                        pj.companyName(), pj.jobTitle(), pj.jobId());
                                continue;
                            }
                            List<String> lateBlocks = recheckAutoDeliverBlocksBeforeClick(latestEntity);
                            if (!lateBlocks.isEmpty()) {
                                log.info("51job 自动投递临门跳过（{}）：{} - {} (jobId={})",
                                        String.join("；", lateBlocks), pj.companyName(), pj.jobTitle(), pj.jobId());
                                continue;
                            }
                            if (!job51Service.reserveDeliverAttempt(dailyCap)) {
                                isLimit = true;
                                log.info("51job 自动投递尝试已达今日自定义上限 {}", dailyCap);
                                return -1;
                            }
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            if (!pj.jobId().equals(extractJobIdFromCard(currentCard))) continue;
                            List<String> finalBlocks = recheckAutoDeliverBlocksBeforeClick(latestEntity);
                            if (!finalBlocks.isEmpty()) {
                                log.info("51job 自动投递点击前跳过（{}）：{} - {} (jobId={})",
                                        String.join("；", finalBlocks), pj.companyName(), pj.jobTitle(), pj.jobId());
                                continue;
                            }

                            AtomicReference<ApplyOutcome> cardApiOutcome = new AtomicReference<>();
                            Consumer<Response> cardApiListener = createLightApplyApiListener(pj.jobId(), cardApiOutcome);
                            ElementHandle button = clickedHandle;
                            Job51Entity finalCheckEntity = latestEntity;
                            ApplyOutcome outcome = clickAndCheck(page, currentCard, button,
                                    () -> matchesTrackedCard(currentCard, pj.jobId()),
                                    () -> isCardApplyHandleStillActionable(button, pj.jobId())
                                            && recheckAutoDeliverBlocksBeforeClick(finalCheckEntity).isEmpty(),
                                    cardApiListener, cardApiOutcome,
                                    () -> {
                                        clickStarted.set(true);
                                        button.click(new ElementHandle.ClickOptions().setTimeout(8000));
                                    });
                            if (outcome.state() == ApplyState.UNCONFIRMED) {
                                stoppedByUser = true;
                                return -1;
                            }
                            if (isBlocked() || isLimit) return -1;
                            if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                                job51Service.markDelivered(pj.jobId());
                                deliveredCount++;
                            } else {
                                if (outcome.state() == ApplyState.EXTERNAL_REQUIRED && !shouldStop()) {
                                    closeAnyModalOverlays();
                                }
                                log.info("51job 批量投递未确认成功（state={}，跳过标记已投但已计入当日安全尝试上限）：{} - {}，原因：{}",
                                        outcome.state(), pj.companyName(), pj.jobTitle(), outcome.message());
                            }
                        } else if (hasRejectedCardActionButton(currentCard)) {
                            // 卡片已存在可见操作按钮但文案不在投递白名单内（如「取消投递 / 撤销申请」），绝不落入旧版勾选批量投递分支
                            log.info("51job 自动投递跳过（卡片按钮为非投递操作，拒绝回退勾选投递）：{} - {} (jobId={})",
                                    pj.companyName(), pj.jobTitle(), pj.jobId());
                            continue;
                        } else {
                            // 卡片无独立申请按钮时：仅勾选当前已核验的单张卡片并提交单条批量投递，杜绝错标其他岗位
                            if (!applySingleVerifiedCheckboxCard(currentCard, pj, dailyCap)) {
                                if (isBlocked() || stoppedByUser || isLimit) return -1;
                            }
                        }
                    } catch (Exception clickEx) {
                        if (clickStarted.get() || stoppedByUser) {
                            stoppedByUser = true;
                            log.warn("51job 自动投递点击后出现异常，已暂停本轮避免盲投 ({}): {}", pj.jobTitle(), clickEx.getMessage());
                            return -1;
                        }
                        log.warn("51job 自动投递点击失败，跳过岗位 {}: {}", pj.jobTitle(), clickEx.getMessage());
                    } finally {
                        if (clickedHandle != null) {
                            try { clickedHandle.dispose(); } catch (Exception ignored) {}
                        }
                        try {
                            page.locator("[data-zeqi-job51-card='" + cardToken + "']")
                                    .evaluateAll("els => els.forEach(el => delete el.dataset.zeqiJob51Card)");
                        } catch (Exception ignored) {}
                        try { card.dispose(); } catch (Exception ignored) {}
                    }
                }
            }

            return processedCount;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception e) {
            log.error("采集 51job 当前页失败", e);
            return -1;
        }
    }

    private boolean applySingleVerifiedCheckboxCard(Locator currentCard, PageJob pj, int dailyCap) {
        Locator checkbox = currentCard.locator("div.ick").first();
        Locator batchBtn = page.locator("div.tabs_in button.p_but").nth(1);
        if (checkbox.count() == 0 || page.locator("div.tabs_in button.p_but").count() <= 1) {
            log.info("51job 自动投递跳过（卡片未匹配到投递按钮且页面无旧版勾选批量条）：{} - {} (jobId={})",
                    pj.companyName(), pj.jobTitle(), pj.jobId());
            return false;
        }
        try {
            // 先清空页面上其他已勾选框，确保本次只投当前核验通过的一条岗位
            page.evaluate("() => document.querySelectorAll('div.ick.on').forEach(el => el.click())");
        } catch (Exception ignored) {}

        // 若清空旧勾选失败仍有残留选中，立即中止，绝不带多条岗位一起提交全局批量按钮
        if (countCheckedBoxes(page) != 0) {
            log.warn("51job 清空旧勾选失败（仍残留 {} 项已勾选），为防误投多岗已中止单卡投递: jobId={}",
                    countCheckedBoxes(page), pj.jobId());
            return false;
        }

        if (!pj.jobId().equals(extractJobIdFromCard(currentCard))) return false;
        checkbox.scrollIntoViewIfNeeded();
        if (shouldStop()) {
            stoppedByUser = true;
            return false;
        }
        checkbox.evaluate("el => el.click()");

        // 提交前严格核对：全页恰好只勾选了 1 个复选框，且该复选框正位于已核验的目标卡片内
        if (!isOnlySelectedCard(currentCard, pj.jobId())) {
            log.warn("51job 单卡提交前选中集合核验未通过（totalChecked={}, cardChecked={}, jobId={}），已放弃提交并尝试复位",
                    countCheckedBoxes(page), countCheckedBoxes(currentCard), pj.jobId());
            try {
                if (countCheckedBoxes(currentCard) > 0) checkbox.evaluate("el => el.click()");
            } catch (Exception ignored) {}
            return false;
        }

        Job51Entity targetEntity = pj.snapshot() != null ? pj.snapshot()
                : (pj.jobId() != null && job51Service != null ? job51Service.getJob51ById(pj.jobId()) : null);
        List<String> lateCheckboxBlocks = recheckAutoDeliverBlocksBeforeClick(targetEntity);
        if (!lateCheckboxBlocks.isEmpty()) {
            log.info("51job 单卡勾选自动投递临门跳过（{}）：{} - {} (jobId={})",
                    String.join("；", lateCheckboxBlocks), pj.companyName(), pj.jobTitle(), pj.jobId());
            try {
                if (countCheckedBoxes(currentCard) > 0) checkbox.evaluate("el => el.click()");
            } catch (Exception ignored) {}
            return false;
        }
        if (!job51Service.reserveDeliverAttempt(dailyCap)) {
            isLimit = true;
            log.info("51job 自动投递尝试已达今日自定义上限 {}", dailyCap);
            return false;
        }
        if (!isOnlySelectedCard(currentCard, pj.jobId())) {
            log.info("51job 预留投递额度后选中岗位发生变化，取消单卡投递: jobId={}", pj.jobId());
            return false;
        }
        if (shouldStop()) {
            stoppedByUser = true;
            return false;
        }
        List<String> finalCheckboxBlocks = recheckAutoDeliverBlocksBeforeClick(targetEntity);
        if (!finalCheckboxBlocks.isEmpty()) {
            log.info("51job 单卡勾选自动投递点击前跳过（{}）：{} - {} (jobId={})",
                    String.join("；", finalCheckboxBlocks), pj.companyName(), pj.jobTitle(), pj.jobId());
            try {
                if (countCheckedBoxes(currentCard) > 0) checkbox.evaluate("el => el.click()");
            } catch (Exception ignored) {}
            return false;
        }
        AtomicReference<ApplyOutcome> batchApiOutcome = new AtomicReference<>();
        Consumer<Response> batchApiListener = createLightApplyApiListener(pj.jobId(), batchApiOutcome);
        AtomicBoolean batchClickStarted = new AtomicBoolean(false);
        ApplyOutcome outcome;
        try {
            outcome = clickAndCheck(page, currentCard, null,
                    () -> matchesTrackedCard(currentCard, pj.jobId()),
                    () -> isOnlySelectedCard(currentCard, pj.jobId())
                            && recheckAutoDeliverBlocksBeforeClick(targetEntity).isEmpty(),
                    batchApiListener, batchApiOutcome,
                    () -> {
                        batchClickStarted.set(true);
                        batchBtn.click(new Locator.ClickOptions().setTimeout(8000));
                    });
        } catch (Exception e) {
            if (batchClickStarted.get()) stoppedByUser = true;
            throw e;
        }
        if (outcome.state() == ApplyState.UNCONFIRMED) stoppedByUser = true;
        if (outcome.state() == ApplyState.EXTERNAL_REQUIRED && !shouldStop()) {
            closeAnyModalOverlays();
        }
        if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
            job51Service.markDelivered(pj.jobId());
            deliveredCount++;
            return true;
        }
        log.info("51job 单卡勾选投递未确认成功（state={}）：{} - {}，原因：{}",
                outcome.state(), pj.companyName(), pj.jobTitle(), outcome.message());
        return false;
    }

    private boolean isOnlySelectedCard(Locator card, Long jobId) {
        return jobId.equals(extractJobIdFromCard(card))
                && countCheckedBoxes(page) == 1 && countCheckedBoxes(card) == 1;
    }

    private static int countCheckedBoxes(Page targetPage) {
        try {
            return targetPage != null ? targetPage.locator("div.ick.on").count() : -1;
        } catch (Exception ignored) {
            return -1;
        }
    }

    private static int countCheckedBoxes(Locator scope) {
        try {
            return scope != null ? scope.locator("div.ick.on").count() : -1;
        } catch (Exception ignored) {
            return -1;
        }
    }

    /**
     * 预扣额度前与真正 click 前复核已绑定的卡片按钮句柄：
     * 防止滚动/局部刷新期间按钮原地切换为「取消投递 / 已投递 / 禁用」等非可投状态。
     */
    private boolean isCardApplyHandleStillActionable(ElementHandle handle, Long jobId) {
        if (handle == null) return false;
        try {
            if (handle.getAttribute("disabled") != null
                    || "true".equalsIgnoreCase(handle.getAttribute("aria-disabled"))) {
                return false;
            }
            String liveText = handle.textContent();
            if (liveText == null || liveText.isBlank()) return false;
            if (!isAllowedCardApplyButtonText(liveText)) return false;
            String compact = liveText.trim().replaceAll("\\s+", "");
            if (compact.contains("已投递") || compact.contains("已申请")) {
                if (jobId != null && job51Service != null) {
                    job51Service.syncAlreadyDelivered(jobId);
                }
                return false;
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean hasRejectedCardActionButton(Locator card) {
        if (card == null) return false;
        String[] probes = {
                "button.btn.apply",
                "button[trace-name*='申请职位']",
                "button.apply-btn",
                "button:has-text('取消投递')",
                "button:has-text('撤销申请')",
                "button:has-text('投递')",
                "button:has-text('申请')",
                "a:has-text('取消投递')",
                "a:has-text('撤销申请')"
        };
        for (String sel : probes) {
            try {
                Locator matches = card.locator(sel);
                int count = Math.min(matches.count(), 12);
                for (int i = 0; i < count; i++) {
                    Locator btn = (i == 0) ? matches.first() : matches.nth(i);
                    if (btn != null && isVisibleSafe(btn)) {
                        String txt = safeStr(btn.textContent()).trim();
                        if (!txt.isEmpty() && !isAllowedCardApplyButtonText(txt)) {
                            return true;
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return false;
    }

    /**
     * 卡片投递按钮文案严格白名单：
     * 仅允许明确的投递/申请与历史已投状态文案，严禁子串误命中「取消投递 / 撤销申请 / 去聊聊 / 收藏」等未知操作。
     */
    static boolean isAllowedCardApplyButtonText(String rawText) {
        if (rawText == null) return false;
        String compact = rawText.trim().replaceAll("\\s+", "");
        if (compact.isEmpty()) return false;
        if (compact.contains("取消") || compact.contains("撤销")
                || compact.contains("聊聊") || compact.contains("沟通")
                || compact.contains("收藏") || compact.contains("分享")
                || compact.contains("举报") || compact.contains("不感兴趣")
                || compact.contains("删除")) {
            return false;
        }
        return switch (compact) {
            case "投递", "立即投递", "投递简历", "一键投递", "快速投递", "同意并投递",
                 "申请", "立即申请", "申请职位",
                 "已投递", "已申请", "已投递简历" -> true;
            default -> false;
        };
    }

    /**
     * 2026-12-15 实测基线：we.51job.com/pc/search 20/20 卡片投递按钮为
     * {@code <button class="btn apply" trace-name="申请职位-职位下">投递</button>}（同卡另有 {@code .chat}「去聊聊」需排除），
     * 同时兼容历史版本「申请职位 / 申请 / 已申请」按钮；统一采用严格文案白名单防止误点「取消投递」等操作。
     */
    Locator findCardApplyButton(Locator card) {
        if (card == null) return null;
        String[] selectors = {
                "button.btn.apply",
                "button[trace-name*='申请职位']",
                "button:has-text('申请职位')",
                "button:has-text('投递')",
                "button:has-text('已投递')",
                "button:has-text('申请')",
                "button:has-text('已申请')",
                "a:has-text('申请职位')",
                "button.apply-btn"
        };
        for (String sel : selectors) {
            try {
                Locator matches = card.locator(sel);
                int count = Math.min(matches.count(), 12);
                for (int i = 0; i < count; i++) {
                    Locator btn = (i == 0) ? matches.first() : matches.nth(i);
                    if (btn != null && isVisibleSafe(btn)) {
                        String txt = safeStr(btn.textContent()).trim();
                        if (isAllowedCardApplyButtonText(txt)) {
                            return btn;
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private final Set<Long> attemptedDetailJobIds = new HashSet<>();

    private int resolveDetailRoundCap(int dailyCap) {
        int rawRoundCap = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? (config.getMonitorDetailClickLimit() != null ? config.getMonitorDetailClickLimit() : Job51Config.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT)
                : (config.getFullDetailClickLimit() != null ? config.getFullDetailClickLimit() : Job51Config.DEFAULT_FULL_DETAIL_CLICK_LIMIT);
        int maxAllowedRound = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorDetailClickLimit()
                : com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullDetailClickLimit();
        return Math.max(0, Math.min(rawRoundCap, Math.min(maxAllowedRound, dailyCap)));
    }

    private void backfillStoredMissingDetailsWithinRemainingBudget() {
        if (job51Service == null || page == null || config == null || shouldStop() || isBlocked() || stoppedByUser) {
            return;
        }
        int dailyCap = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config.getMonitorDailyDetailLimit(), true);
        int roundCap = resolveDetailRoundCap(dailyCap);
        int remaining = roundCap - detailClickedCount;
        if (remaining <= 0 || dailyCap <= 0) {
            return;
        }
        int cooldownHours = config.getMonitorDetailCooldownHours() != null
                ? config.getMonitorDetailCooldownHours() : Job51Config.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
        LocalDateTime cooldownCutoff = LocalDateTime.now().minusHours(Math.max(1, cooldownHours));
        List<Job51Entity> missing = job51Service.listActiveJobsMissingDetail(cooldownCutoff, remaining + attemptedDetailJobIds.size());
        if (missing == null || missing.isEmpty()) {
            return;
        }
        List<Job51Entity> candidates = missing.stream()
                .filter(j -> j != null && j.getJobId() != null && !attemptedDetailJobIds.contains(j.getJobId()))
                .limit(remaining)
                .toList();
        if (!candidates.isEmpty()) {
            log.info("51job 本轮详情预算余量 {} 条，开始顺手补抓库内历史缺 JD 岗位 {} 条", remaining, candidates.size());
            fetchDetailsWithinBudget(candidates);
        }
    }

    private void fetchDetailsWithinBudget(List<Job51Entity> candidates) {
        if (candidates == null || candidates.isEmpty() || page == null) return;
        int dailyCap = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config.getMonitorDailyDetailLimit(), true);
        int roundCap = resolveDetailRoundCap(dailyCap);
        if (roundCap <= 0 || dailyCap <= 0) return;

        for (Job51Entity job : candidates) {
            if (shouldStop() || isBlocked()) break;
            if (detailClickedCount >= roundCap) break;
            String link = normalizeJobLink(job.getJobLink(), job.getJobId());
            if (job.getJobId() == null || isBlank(link)) continue;
            if (!attemptedDetailJobIds.add(job.getJobId())) continue;
            BackgroundReads.checkActive();
            if (!job51Service.reserveDetailAttempt(dailyCap)) break;

            detailClickedCount++;
            boolean updated = false;
            String failCategory = null;
            Page detailPage = null;
            try {
                detailPage = BackgroundReads.read(this::openWorkPage);
                final Page owned = detailPage;
                if (BackgroundReads.active()) {
                    BackgroundReads.read(() -> { owned.setDefaultTimeout(READ_LOCATOR_TIMEOUT_MS); return null; });
                    BackgroundReads.navigate(owned, link, 20);
                    BackgroundReads.pause(owned, 2000);
                } else {
                    owned.navigate(link, new Page.NavigateOptions().setTimeout(20_000)
                            .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                    PlaywrightUtil.sleep(2);
                }

                if (checkAndRecordBlock(detailPage)) {
                    failCategory = hitLoginExpired ? "LOGIN_EXPIRED" : "SECURITY_VERIFY";
                    log.warn("51job 详情页触发{}，停止本轮详情补抓与自动投递", hitLoginExpired ? "登录失效" : "访问验证");
                    break;
                }
                if (!BackgroundReads.read(() -> verifyDetailPageMatchesJob(owned, job.getJobId()))) {
                    failCategory = "PAGE_MISMATCH";
                    log.warn("51job 详情页已跳转至其他岗位（目标 jobId={}，当前 URL={}），跳过写入 JD 防止串岗",
                            job.getJobId(), safeUrl(detailPage));
                    continue;
                }

                if (BackgroundReads.active() && BackgroundReads.read(() ->
                        isDetailJobClosedOnPage(owned, resolveDetailPrimaryActionScope(owned)))) {
                    if (BackgroundReads.read(() -> verifyDetailPageMatchesJob(owned, job.getJobId()))) {
                        BackgroundReads.checkActive();
                        updated = job51Service.markJob51JobClosedWithoutTouchingUpdatedAt(job.getJobId());
                    }
                    continue;
                }
                updated = enrichDetailFromCurrentPage(owned, job.getJobId());
                if (!updated) {
                    failCategory = "SELECTOR_EMPTY";
                }
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception e) {
                failCategory = "NAV_OR_READ_ERROR";
                log.debug("补抓 51job 岗位详情失败 (jobId={}): {}", job.getJobId(), e.getMessage());
            } finally {
                if (failCategory != null) {
                    record51jobDetailDiag(detailPage, failCategory, link);
                }
                if (detailPage != null) {
                    try { BackgroundReads.close(detailPage); } catch (Exception ignored) {}
                }
                BackgroundReads.checkActive();
                if (!updated && !isBlocked()) {
                    try { job51Service.touchDetailAttempted(job.getJobId()); } catch (Exception ignored) {}
                }
            }
        }
    }

    private boolean enrichDetailFromCurrentPage(Page detailPage, Long jobId) {
        return enrichDetailFromCurrentPage(detailPage, jobId, null);
    }

    private boolean enrichDetailFromCurrentPage(Page detailPage, Long jobId, Job51Entity enrichedTarget) {
        if (detailPage == null || (jobId == null && enrichedTarget == null)) return false;
        String jd = extractFirstText(detailPage,
                ".bmsg.job_msg.inbox",
                ".job_msg",
                "[class*='job-detail-desc']",
                "[class*='job-desc']",
                ".job-description");
        if (isBlank(jd) && !shouldStop()) {
            // 详情页 domcontentloaded 瞬间可能短暂未水合，短等一次再读取正文
            if (BackgroundReads.active()) BackgroundReads.pause(detailPage, 800);
            else PlaywrightUtil.sleepMs(800);
            jd = extractFirstText(detailPage,
                    ".bmsg.job_msg.inbox",
                    ".job_msg",
                    "[class*='job-detail-desc']",
                    "[class*='job-desc']",
                    ".job-description");
        }
        String address = extractFirstText(detailPage,
                ".bmsg.inbox p.fp",
                "[class*='work-address']",
                "[class*='company-address']");
        String introduce = extractFirstText(detailPage,
                ".tmsg.inbox",
                "[class*='company-intro']",
                ".company-introduction");
        String salary = extractFirstText(detailPage, ".cn strong");
        String msgLine = extractDetailMsgLine(detailPage);
        DetailMsgMeta msgMeta = parseDetailMsgMeta(msgLine);
        String area = msgMeta.area();
        String experience = msgMeta.experience();
        String degree = msgMeta.degree();
        DetailHrInfo hrInfo = extractDetailHrInfo(detailPage);
        String hrName = hrInfo.hrName();
        String hrTitle = hrInfo.hrTitle();
        String hrActiveStatus = hrInfo.hrActiveStatus();
        String landedUrl = safeUrl(detailPage);
        String verifiedUrl = (jobId != null && isOfficialDetailUrl(landedUrl, jobId) && !isLegacyPlaceholderDetailUrl(landedUrl))
                ? landedUrl : null;

        if (isBlank(jd) && isBlank(address) && isBlank(introduce)) {
            return false;
        }
        if (BackgroundReads.active() && !BackgroundReads.read(() -> verifyDetailPageMatchesJob(detailPage, jobId))) return false;
        BackgroundReads.checkActive();
        if (enrichedTarget != null) {
            if (!isBlank(jd)) enrichedTarget.setJobDescription(jd);
            if (!isBlank(address)) enrichedTarget.setCompanyAddress(address);
            if (!isBlank(introduce)) enrichedTarget.setIntroduce(introduce);
            if (verifiedUrl != null && isBetterJobLink(verifiedUrl, enrichedTarget.getJobLink(), jobId)) {
                enrichedTarget.setJobLink(verifiedUrl);
            }
            if (!isBlank(salary) && isBlank(enrichedTarget.getJobSalaryText())) enrichedTarget.setJobSalaryText(salary);
            if (!isBlank(area) && (isBlank(enrichedTarget.getJobArea()) || isDirtyJobArea(enrichedTarget.getJobArea()))) {
                enrichedTarget.setJobArea(area);
            }
            if (!isBlank(experience) && isBlank(enrichedTarget.getJobExpReq())) enrichedTarget.setJobExpReq(experience);
            if (!isBlank(degree) && isBlank(enrichedTarget.getJobEduReq())) enrichedTarget.setJobEduReq(degree);
            if (!isBlank(hrName) && isBlank(enrichedTarget.getHrName())) enrichedTarget.setHrName(hrName);
            if (!isBlank(hrTitle) && isBlank(enrichedTarget.getHrTitle())) enrichedTarget.setHrTitle(hrTitle);
            if (!isBlank(hrActiveStatus)) enrichedTarget.setHrActiveStatus(hrActiveStatus);
        }
        if (jobId != null && job51Service != null) {
            job51Service.updateDetailFields(jobId, jd, address, introduce, null,
                    verifiedUrl, salary, area, hrName, hrTitle, hrActiveStatus, experience, degree);
        }
        return !isBlank(jd);
    }

    /** 按叶子文本节点以 ` | ` 拼接读取 `.msg.ltype`（兼容嵌套元素与 RPO 多段），防止相邻 `<span>` 用 `.textContent` 无缝粘连。 */
    private String extractDetailMsgLine(Page detailPage) {
        if (detailPage == null) return null;
        String script = """
                () => {
                  const els = Array.from(document.querySelectorAll('.msg.ltype'));
                  if (!els.length) return '';
                  const parts = [];
                  const titles = [];
                  for (const el of els) {
                    const titleAttr = (el.getAttribute('title') || '').replace(/\\u00a0/g, ' ').trim();
                    if (titleAttr) titles.push(titleAttr);
                    const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT);
                    let node;
                    while ((node = walker.nextNode())) {
                      const t = (node.nodeValue || '').replace(/\\u00a0/g, ' ').trim();
                      if (t && !/^[|｜·•・]+$/.test(t)) parts.push(t);
                    }
                  }
                  if (parts.length > 1) return parts.join(' | ');
                  if (titles.length) return titles.join(' | ');
                  return (els[0].innerText || els[0].textContent || '').replace(/\\u00a0/g, ' ').trim();
                }
                """;
        try {
            Object raw = BackgroundReads.active()
                    ? BackgroundReads.read(() -> detailPage.evaluate(script))
                    : detailPage.evaluate(script);
            if (raw instanceof String s && !s.isBlank()) return s.trim();
        } catch (Exception ignored) {
        }
        return extractFirstText(detailPage, ".msg.ltype");
    }

    public record DetailHrInfo(String hrName, String hrTitle, String hrActiveStatus) {
        public static final DetailHrInfo EMPTY = new DetailHrInfo(null, null, null);
    }

    private static final Pattern DETAIL_HR_EDGE_SEPARATORS = Pattern.compile("^[\\s·•・|/]+|[\\s·•・|/]+$");
    private static final Pattern DETAIL_HR_ACTIVE_STATUS_PATTERN = Pattern.compile(
            "^(?:(?:刚刚|今日|本日|昨日|昨天|本周|本月|当前|近期|最近|近[一二两三四五六七\\d]+(?:日|天|周|月)|\\d+\\s*(?:秒|分钟|小时|天|日|周|个月)前)?(?:活跃|在线)|活跃(?:中|度高)?)$"
    );

    /**
     * 解析 51job 详情页「职位招聘官」卡片 HR 元信息（兼容历史 `.hr-name` / `.hr-title` / `.hr-active`）。
     * // [PIT-11] 51job 详情页登录前后旧 .hr-name/.hr-title/.hr-active 均为 0，现网「职位招聘官」统一为 .hr-card .ict .iname 与 .itag span.at（2026-12-24 真机实证）
     */
    public static DetailHrInfo parseDetailHrInfo(
            String cardName,
            List<String> cardTagParts,
            String rawTagBlock,
            String legacyName,
            String legacyTitle,
            String legacyActive
    ) {
        String resolvedName = firstNonBlankStr(cleanDetailHrToken(cardName), cleanDetailHrToken(legacyName));
        List<String> cleanedTags = new ArrayList<>();
        if (cardTagParts != null) {
            for (String raw : cardTagParts) {
                String clean = cleanDetailHrToken(raw);
                if (clean != null) cleanedTags.add(clean);
            }
        }
        if (cleanedTags.isEmpty() && !isBlank(rawTagBlock)) {
            for (String piece : rawTagBlock.split("[·•・|]")) {
                String clean = cleanDetailHrToken(piece);
                if (clean != null) cleanedTags.add(clean);
            }
        }
        String cardTitle = null;
        String cardActive = null;
        if (cleanedTags.size() >= 2) {
            cardTitle = cleanedTags.get(0);
            cardActive = cleanedTags.get(1);
        } else if (cleanedTags.size() == 1) {
            String only = cleanedTags.get(0);
            if (looksLikeDetailHrActiveStatus(only)) {
                cardActive = only;
            } else {
                cardTitle = only;
            }
        }
        String resolvedTitle = firstNonBlankStr(cardTitle, cleanDetailHrToken(legacyTitle));
        String resolvedActive = firstNonBlankStr(cardActive, cleanDetailHrToken(legacyActive));
        return new DetailHrInfo(resolvedName, resolvedTitle, resolvedActive);
    }

    private static String cleanDetailHrToken(String raw) {
        if (raw == null) return null;
        String cleaned = DETAIL_HR_EDGE_SEPARATORS.matcher(raw).replaceAll("").trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    private static boolean looksLikeDetailHrActiveStatus(String token) {
        if (isBlank(token)) return false;
        return DETAIL_HR_ACTIVE_STATUS_PATTERN.matcher(token.replaceAll("\\s+", "")).matches();
    }

    private static String firstNonBlankStr(String a, String b) {
        return !isBlank(a) ? a : (!isBlank(b) ? b : null);
    }

    @SuppressWarnings("unchecked")
    private DetailHrInfo extractDetailHrInfo(Page detailPage) {
        if (detailPage == null) return DetailHrInfo.EMPTY;
        if (BackgroundReads.active()) {
            try {
                Object raw = BackgroundReads.read(() -> detailPage.evaluate("""
                        () => {
                          const txt = (root, sel) => {
                            const el = root ? root.querySelector(sel) : null;
                            return el ? (el.textContent || '').trim() : '';
                          };
                          const card = document.querySelector('.hr-card');
                          const cardName = txt(card, '.ict .iname') || txt(card, '.iname');
                          let tagNodes = card ? Array.from(card.querySelectorAll('.ict .itag span.at')) : [];
                          if (!tagNodes.length && card) tagNodes = Array.from(card.querySelectorAll('.itag span.at'));
                          const cardTags = tagNodes.slice(0, 4).map(el => (el.textContent || '').trim());
                          const rawTagBlock = cardTags.length ? '' : (txt(card, '.ict .itag') || txt(card, '.itag'));
                          return {
                            cardName,
                            cardTags,
                            rawTagBlock,
                            legacyName: txt(document, '.hr-name'),
                            legacyTitle: txt(document, '.hr-title'),
                            legacyActive: txt(document, '.hr-active')
                          };
                        }
                        """));
                if (raw instanceof Map<?, ?> map) {
                    List<String> tags = new ArrayList<>();
                    Object rawTags = map.get("cardTags");
                    if (rawTags instanceof List<?> list) {
                        for (Object item : list) {
                            if (item != null) tags.add(String.valueOf(item));
                        }
                    }
                    return parseDetailHrInfo(
                            map.get("cardName") != null ? String.valueOf(map.get("cardName")) : null,
                            tags,
                            map.get("rawTagBlock") != null ? String.valueOf(map.get("rawTagBlock")) : null,
                            map.get("legacyName") != null ? String.valueOf(map.get("legacyName")) : null,
                            map.get("legacyTitle") != null ? String.valueOf(map.get("legacyTitle")) : null,
                            map.get("legacyActive") != null ? String.valueOf(map.get("legacyActive")) : null
                    );
                }
            } catch (Exception ignored) {
                return DetailHrInfo.EMPTY;
            }
            return DetailHrInfo.EMPTY;
        }
        String cardName = extractFirstText(detailPage, ".hr-card .ict .iname", ".hr-card .iname");
        List<String> cardTags = extractLocatorTexts(detailPage, ".hr-card .ict .itag span.at", 4);
        if (cardTags.isEmpty()) {
            cardTags = extractLocatorTexts(detailPage, ".hr-card .itag span.at", 4);
        }
        String rawTagBlock = cardTags.isEmpty()
                ? extractFirstText(detailPage, ".hr-card .ict .itag", ".hr-card .itag")
                : null;
        String legacyName = extractFirstText(detailPage, ".hr-name");
        String legacyTitle = extractFirstText(detailPage, ".hr-title");
        String legacyActive = extractFirstText(detailPage, ".hr-active");
        return parseDetailHrInfo(cardName, cardTags, rawTagBlock, legacyName, legacyTitle, legacyActive);
    }

    private List<String> extractLocatorTexts(Page targetPage, String selector, int maxCount) {
        List<String> out = new ArrayList<>();
        try {
            Locator loc = targetPage.locator(selector);
            if (loc == null) return out;
            int count = Math.min(loc.count(), Math.max(0, maxCount));
            for (int i = 0; i < count; i++) {
                Locator nth = loc.nth(i);
                if (nth == null) continue;
                String txt = nth.textContent();
                if (txt != null && !txt.trim().isEmpty()) {
                    out.add(txt.trim());
                }
            }
        } catch (Exception ignored) {}
        return out;
    }

    private String extractFirstText(Page targetPage, String... selectors) {
        if (BackgroundReads.active()) {
            return BackgroundReads.read(() -> (String) targetPage.evaluate("""
                    selectors => selectors.map(sel => document.querySelector(sel)?.textContent?.trim()).find(Boolean) || null
                    """, List.of(selectors)));
        }
        for (String sel : selectors) {
            try {
                Locator loc = targetPage.locator(sel).first();
                if (loc.count() > 0) {
                    String txt = loc.textContent();
                    if (txt != null && !txt.trim().isEmpty()) {
                        return txt.trim();
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private Job51Entity extractFallbackCardEntity(Locator card, Long jobId) {
        Job51Entity e = new Job51Entity();
        e.setJobId(jobId);
        List<String> hrefs = new ArrayList<>();
        try {
            Locator anchors = card.locator("a[href*='jobs.51job.com/'], a[href*='/pc/jobdetail'], a.jname[href], a[href*='jobId=']");
            int anchorCount = Math.min(anchors.count(), 20);
            for (int i = 0; i < anchorCount; i++) {
                String href = anchors.nth(i).getAttribute("href");
                if (!isBlank(href)) hrefs.add(href.trim());
            }
            Locator titleEl = card.locator("[class*='jname'], a.jname").first();
            if (titleEl.count() > 0) e.setJobTitle(trimToNull(titleEl.textContent()));
            Locator compEl = card.locator("[class*='cname'], a.cname").first();
            if (compEl.count() > 0) e.setCompName(trimToNull(compEl.textContent()));
            Locator salEl = card.locator("[class*='sal'], .sal").first();
            String salary = salEl.count() > 0 ? trimToNull(salEl.textContent()) : null;
            Locator areaEl = card.locator("[class*='area'], .area, .d.at").first();
            String area = areaEl.count() > 0 ? trimToNull(areaEl.textContent()) : null;
            List<String> meta = new ArrayList<>();
            Locator tags = card.locator(".d span, .tags span, [class*='tag'], [class*='info'] span");
            int tagCount = Math.min(tags.count(), 8);
            for (int i = 0; i < tagCount; i++) {
                String txt = trimToNull(tags.nth(i).textContent());
                if (txt != null) meta.add(txt);
            }
            applyDomFallbackMeta(e, salary, area, meta);
        } catch (Exception ignored) {}
        e.setJobLink(selectVerifiedCardHref(hrefs, jobId));
        return e;
    }

    Locator resolveCardLocator() {
        Locator firstVisible = null;
        for (String sel : CARD_SELECTOR_PRIORITY) {
            try {
                Locator loc = page.locator(sel + ":visible");
                if (loc.count() > 0) {
                    if (firstListedJobId(loc) != null) return loc;
                    if (firstVisible == null) firstVisible = loc;
                }
            } catch (Exception ignored) {}
        }
        return firstVisible != null ? firstVisible : page.locator(CARD_SELECTOR_PRIORITY[0] + ":visible");
    }

    private Long firstListedJobId(Locator cards) {
        int limit = Math.min(cards.count(), 5);
        for (int i = 0; i < limit; i++) {
            Long id = extractJobIdFromCard(cards.nth(i));
            if (id != null) return id;
        }
        return null;
    }

    Locator resolveVerifiedCardForJob(int expectedIndex, Long expectedJobId) {
        if (page == null || expectedJobId == null) return null;
        try {
            Locator cards = resolveCardLocator();
            int total = cards.count();
            if (expectedIndex >= 0 && expectedIndex < total) {
                Locator direct = cards.nth(expectedIndex);
                if (expectedJobId.equals(extractJobIdFromCard(direct))) {
                    return direct;
                }
            }
            for (int i = 0; i < total; i++) {
                if (i == expectedIndex) continue;
                Locator candidate = cards.nth(i);
                if (expectedJobId.equals(extractJobIdFromCard(candidate))) {
                    return candidate;
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    /**
     * 严格核对卡片自身的岗位属性、sensorsdata 埋点 JSON、内部链接与子元素岗位属性：
     * 任意两处存在不一致即视为局部刷新冲突，返回 null 拒绝操作或记账。
     * <p>
     * 2026-12-15 实测基线：we.51job.com/pc/search 20/20 登录态卡片仅在子元素
     * {@code div.joblist-item-job.sensors_exposure[sensorsdata]} JSON 中携带 {@code jobId}。
     */
    Long extractJobIdFromCard(Locator card) {
        if (card == null) return null;
        try {
            Long resolved = null;
            for (String attr : new String[]{"data-jobid", "data-analysis-jobid", "data-job-id"}) {
                Long id = parseDigitsJobId(card.getAttribute(attr));
                if (id == null) continue;
                if (resolved != null && !resolved.equals(id)) return null;
                resolved = id;
            }
            Long cardSensorsId = parseJobIdFromSensorsData(card.getAttribute("sensorsdata"));
            if (cardSensorsId != null) {
                if (resolved != null && !resolved.equals(cardSensorsId)) return null;
                resolved = cardSensorsId;
            }
            Locator anchors = card.locator(
                    "a[href*='/pc/jobdetail'], a[href*='jobs.51job.com/'], a.jname[href], a[href*='jobId=']"
            );
            if (anchors != null) {
                int anchorCount = anchors.count();
                if (anchorCount > 200) return null;
                for (int i = 0; i < anchorCount; i++) {
                    Locator a = (i == 0) ? anchors.first() : anchors.nth(i);
                    if (a == null) continue;
                    Long id = parseJobIdFromHref(a.getAttribute("href"));
                    if (id == null) continue;
                    if (resolved != null && !resolved.equals(id)) return null;
                    resolved = id;
                }
            }
            Locator innerIdEls = card.locator("[data-jobid], [data-analysis-jobid], [data-job-id]");
            if (innerIdEls != null) {
                int innerCount = innerIdEls.count();
                if (innerCount > 200) return null;
                for (int i = 0; i < innerCount; i++) {
                    Locator el = (i == 0) ? innerIdEls.first() : innerIdEls.nth(i);
                    if (el == null) continue;
                    for (String attr : new String[]{"data-jobid", "data-analysis-jobid", "data-job-id"}) {
                        Long id = parseDigitsJobId(el.getAttribute(attr));
                        if (id == null) continue;
                        if (resolved != null && !resolved.equals(id)) return null;
                        resolved = id;
                    }
                }
            }
            Locator sensorsEls = card.locator("[sensorsdata]");
            if (sensorsEls != null) {
                int sensorsCount = sensorsEls.count();
                if (sensorsCount > 200) return null;
                for (int i = 0; i < sensorsCount; i++) {
                    Locator el = (i == 0) ? sensorsEls.first() : sensorsEls.nth(i);
                    if (el == null) continue;
                    Long id = parseJobIdFromSensorsData(el.getAttribute("sensorsdata"));
                    if (id == null) continue;
                    if (resolved != null && !resolved.equals(id)) return null;
                    resolved = id;
                }
            }
            return resolved;
        } catch (Exception ignored) {}
        return null;
    }

    static Long parseJobIdFromSensorsData(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            JsonNode node = OBJECT_MAPPER.readTree(raw.trim());
            if (node == null || !node.isObject()) return null;
            JsonNode jobIdNode = node.get("jobId");
            if (jobIdNode == null || jobIdNode.isNull()) jobIdNode = node.get("jobid");
            if (jobIdNode == null || jobIdNode.isNull()) jobIdNode = node.get("job_id");
            if (jobIdNode == null || jobIdNode.isNull()) return null;
            String text = jobIdNode.isNumber() ? String.valueOf(jobIdNode.asLong()) : jobIdNode.asText();
            if (text == null || !text.trim().matches("\\d+")) return null;
            long parsed = Long.parseLong(text.trim());
            return parsed > 0 ? parsed : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Long parseDigitsJobId(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String digits = raw.replaceAll("[^0-9]", "");
        if (digits.isEmpty()) return null;
        try {
            long parsed = Long.parseLong(digits);
            return parsed > 0 ? parsed : null;
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private boolean jumpToPage(int pageNum) {
        return jumpToPage(pageNum, null);
    }

    private boolean jumpToPage(int pageNum, Long previousApiFirstId) {
        Long previousFirstId = firstPageId();
        if (previousFirstId == null) {
            previousFirstId = previousApiFirstId;
        }
        for (int retry = 0; retry < 2; retry++) {
            try {
                if (shouldStop()) return false;
                closeAnyModalOverlays();
                Integer activePage = BackgroundReads.read(this::readActiveSearchPage);
                if (Objects.equals(activePage, pageNum)) {
                    return waitForPageChange(pageNum, previousFirstId, false);
                }
                if (BackgroundReads.active()) {
                    Runnable guard = BackgroundReads.guard();
                    boolean triggered = captureSearchAction(() -> clickSearchPage(pageNum, activePage, guard), 6000);
                    if (!triggered) return false;
                    if (waitForPageChange(pageNum, previousFirstId, !lastPageApiEntities.isEmpty())) {
                        BackgroundReads.read(() -> page.evaluate("window.scrollTo(0, 0)"));
                        return true;
                    }
                    continue;
                }
                Runnable clickAction = null;

                // 优先适配新版 Element-UI 分页组件（.el-pagination）
                Locator elPager = page.locator(".el-pagination");
                if (elPager.count() > 0) {
                    try { elPager.first().scrollIntoViewIfNeeded(); } catch (Exception ignored) {}
                    String targetText = String.valueOf(pageNum);
                    Locator pageNums = elPager.first().locator(".el-pager li.number");
                    int numCount = Math.min(pageNums.count(), 15);
                    for (int i = 0; i < numCount; i++) {
                        Locator li = pageNums.nth(i);
                        String txt = safeStr(li.textContent()).trim();
                        if (targetText.equals(txt)) {
                            String cls = safeStr(li.getAttribute("class"));
                            if (!cls.contains("active")) {
                                final Locator targetLi = li;
                                clickAction = targetLi::click;
                            }
                            break;
                        }
                    }
                    if (clickAction == null && (activePage == null || activePage == pageNum - 1)) {
                        Locator nextBtn = elPager.first().locator("button.btn-next").first();
                        if (nextBtn.count() > 0
                                && nextBtn.getAttribute("disabled") == null
                                && !safeStr(nextBtn.getAttribute("class")).contains("disabled")
                                && nextBtn.isEnabled()) {
                            clickAction = nextBtn::click;
                        }
                    }
                    if (clickAction == null) {
                        return false;
                    }
                } else {
                    // 兼容旧版 #jump_page 输入框跳转
                    Locator pageInput = page.locator("#jump_page").first();
                    if (pageInput.count() == 0) return false;
                    clickAction = () -> {
                        pageInput.click();
                        pageInput.fill("");
                        pageInput.fill(String.valueOf(pageNum));
                        Locator jumpBtn = page.locator("span.jumpPage").first();
                        if (jumpBtn.count() > 0) {
                            jumpBtn.click();
                        } else {
                            pageInput.press("Enter");
                        }
                    };
                }

                final Runnable trigger = clickAction;
                boolean[] actionCompleted = {false};
                boolean responseReceived = false;
                try {
                    page.waitForResponse(r -> {
                        try {
                            String u = r.url();
                            return u != null && u.contains("/api/job/search-pc") && r.status() == 200;
                        } catch (Exception ignored) { return false; }
                    }, new Page.WaitForResponseOptions().setTimeout(6_000), () -> {
                        trigger.run();
                        actionCompleted[0] = true;
                    });
                    responseReceived = true;
                } catch (TimeoutError waitEx) {
                    if (!actionCompleted[0]) throw waitEx;
                }
                if (waitForPageChange(pageNum, previousFirstId, responseReceived)) {
                    page.evaluate("window.scrollTo(0, 0)");
                    return true;
                }
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception e) {
                if (checkAndRecordBlock(page)) {
                    return false;
                }
                pauseBetweenReads(1000);
            }
        }
        return false;
    }

    /** 此短动作在监听注册后执行，不把 Locator 或等待响应的工作传给平台线程。 */
    private boolean clickSearchPage(int target, Integer active, Runnable guard) {
        Locator pager = page.locator(".el-pagination").first();
        var click = new Locator.ClickOptions().setTimeout(1500);
        if (pager.count() > 0) {
            Locator number = pager.locator(".el-pager li.number").filter(new Locator.FilterOptions()
                    .setHasText(Pattern.compile("^\\s*" + target + "\\s*$"))).first();
            if (number.count() > 0) {
                if (shouldStop() || safeStr(number.getAttribute("class", new Locator.GetAttributeOptions()
                        .setTimeout(300))).contains("active")) return false;
                guard.run();
                number.click(click);
            } else {
                if (active != null && active != target - 1) return false;
                Locator next = pager.locator("button.btn-next:not([disabled]):not(.disabled)").first();
                if (next.count() == 0 || !next.isEnabled(new Locator.IsEnabledOptions().setTimeout(300)) || shouldStop()) return false;
                guard.run();
                next.click(click);
            }
        } else {
            Locator input = page.locator("#jump_page").first();
            if (input.count() == 0 || shouldStop()) return false;
            guard.run();
            input.fill(String.valueOf(target), new Locator.FillOptions().setTimeout(1000));
            Locator go = page.locator("span.jumpPage").first();
            if (shouldStop()) return false;
            boolean hasButton = go.count() > 0;
            guard.run();
            if (hasButton) go.click(click);
            else input.press("Enter", new Locator.PressOptions().setTimeout(1000));
        }
        return true;
    }

    private Integer readActiveSearchPage() {
        try {
            Locator current = page.locator(".el-pager li.number.is-active:visible, .el-pager li.number.active:visible, "
                    + ".el-pagination [aria-current='page']:visible").first();
            return current.count() > 0 ? Integer.valueOf(safeStr(current.textContent()).trim()) : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private boolean waitForPageChange(int pageNum, Long previousFirstId, boolean responseReceived) {
        for (int check = 0; check < 5; check++) {
            if (shouldStop()) return false;
            if (checkAndRecordBlock(page)) {
                return false;
            }
            Integer activePage = BackgroundReads.read(this::readActiveSearchPage);
            Long currentFirstId = firstPageId();
            if (currentFirstId == null && !lastPageApiEntities.isEmpty()) {
                currentFirstId = lastPageApiEntities.get(0).getJobId();
            }
            if (isConfirmedPageChange(pageNum, activePage, previousFirstId, currentFirstId, responseReceived)) return true;
            if (check < 4) pauseBetweenReads(300);
        }
        return false;
    }

    static boolean isConfirmedPageChange(int targetPage, Integer activePage, Long previousFirstId,
                                         Long currentFirstId, boolean responseReceived) {
        boolean cardChanged = previousFirstId != null && currentFirstId != null && !previousFirstId.equals(currentFirstId);
        if (activePage == null) return cardChanged;
        return activePage == targetPage && (responseReceived || cardChanged || previousFirstId == null);
    }

    /**
     * 核对详情页主岗位身份，防止岗位下线/跳转至其他推荐岗位、外跳第三方域或 DOM 异常后错写 JD 或错投目标岗位。
     * 要求当前页面必须属于 51job 官方域，且至少存在一项可靠的主岗位身份证据（URL jobId、canonical 链接 jobId 或非推荐区主岗位标识）
     * 与目标一致；任何跨域、URL 多源编号冲突、缺失正面证据或 DOM 读取异常均 fail-closed 返回 false。
     */
    boolean verifyDetailPageMatchesJob(Page detailPage, Long expectedJobId) {
        if (detailPage == null || expectedJobId == null) return false;
        String currentUrl = safeUrl(detailPage);
        if (!is51jobUrl(currentUrl)) {
            return false;
        }
        boolean positiveMatch = false;
        ParsedHrefJobId parsedUrl = parseHrefJobIdChecked(currentUrl);
        if (parsedUrl.conflicting()) {
            return false;
        }
        if (parsedUrl.jobId() != null) {
            if (!expectedJobId.equals(parsedUrl.jobId())) {
                return false;
            }
            positiveMatch = true;
        }
        try {
            Locator canonical = detailPage.locator("link[rel='canonical'][href]").first();
            if (canonical.count() > 0) {
                String canonHref = canonical.getAttribute("href");
                ParsedHrefJobId parsedCanon = parseHrefJobIdChecked(canonHref);
                if (parsedCanon.conflicting()) {
                    return false;
                }
                if (parsedCanon.jobId() != null) {
                    if (!expectedJobId.equals(parsedCanon.jobId())) {
                        return false;
                    }
                    if (is51jobUrl(canonHref) || (canonHref != null && canonHref.startsWith("/"))) {
                        positiveMatch = true;
                    }
                }
            }
            Locator primaryIdEls = detailPage.locator(
                    "input[name='jobid'], input[name='jobId'], #hidJobID, " +
                    ".tHeader [data-jobid], .tHeader [data-job-id], .tHjob [data-jobid], .tHjob [data-job-id], " +
                    "[class*='job-detail-header'] [data-jobid], [class*='job-detail-header'] [data-job-id], " +
                    "main [data-jobid], body[data-jobid], [data-main-jobid]"
            );
            int n = Math.min(primaryIdEls.count(), 8);
            for (int i = 0; i < n; i++) {
                Locator el = primaryIdEls.nth(i);
                if (isInsideRecommendationSection(el)) continue;
                for (String attr : new String[]{"data-main-jobid", "data-jobid", "data-job-id", "value"}) {
                    String v = el.getAttribute(attr);
                    if (v != null && !v.isBlank()) {
                        String digits = v.replaceAll("[^0-9]", "");
                        if (!digits.isEmpty() && digits.length() <= 18) {
                            long found = Long.parseLong(digits);
                            if (found > 0) {
                                if (found != expectedJobId) {
                                    return false;
                                }
                                positiveMatch = true;
                            }
                        }
                    }
                }
            }
        } catch (Exception e) {
            return false;
        }
        return positiveMatch;
    }

    private record ParsedHrefJobId(Long jobId, boolean conflicting) {}

    private static ParsedHrefJobId parseHrefJobIdChecked(String href) {
        if (href == null || href.isBlank()) return new ParsedHrefJobId(null, false);
        try {
            Long paramId = null;
            Matcher m = JOB_ID_PARAM_PATTERN.matcher(href);
            while (m.find()) {
                long found = Long.parseLong(m.group(1));
                if (paramId != null && paramId != found) {
                    return new ParsedHrefJobId(null, true);
                }
                paramId = found;
            }
            Long htmlId = null;
            Matcher m2 = JOB_ID_HTML_PATTERN.matcher(href);
            if (m2.find()) {
                htmlId = Long.parseLong(m2.group(1));
            }
            if (paramId != null && htmlId != null && !paramId.equals(htmlId)) {
                return new ParsedHrefJobId(null, true);
            }
            return new ParsedHrefJobId(paramId != null ? paramId : htmlId, false);
        } catch (Exception ignored) {
            return new ParsedHrefJobId(null, false);
        }
    }

    private static boolean is51jobUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return false;
        try {
            URI uri = URI.create(rawUrl.trim());
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) return false;
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return false;
            String lower = host.toLowerCase(Locale.ROOT);
            return "51job.com".equals(lower) || lower.endsWith(".51job.com");
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    /**
     * 若点击申请后页面弹出了多简历选择框或二次确认框（而非结果/失败弹窗），在回执判定前完成确认点击，
     * 避免先被判为待核对再由事后清理意外点掉「确定」导致实际发出申请却漏记。
     */
    private boolean confirmPendingApplyDialogIfNeeded(
            Page targetPage,
            AtomicBoolean attempted,
            AtomicReference<ApplyOutcome> apiOutcome,
            java.util.function.BooleanSupplier changed
    ) {
        if (targetPage == null || attempted == null || attempted.get() || shouldStop()) return false;
        if (apiOutcome != null && apiOutcome.get() != null) return false;
        try {
            // 若已经明确出现成功回执或失败提示，不再尝试点击任何确认按钮
            if (detectScopedApplyFailure(targetPage) != null || hasScopedApplySuccessReceipt(targetPage)) {
                return false;
            }
            // 1. 优先检查 2026 现网独立的多简历选择弹窗（.apply-component-resume-dialog 未必带 .el-dialog / [role='dialog']）
            if (tryConfirmInDialogList(targetPage, targetPage.locator(".apply-component-resume-dialog"), attempted, apiOutcome, changed)) {
                return true;
            }
            // 2. 兼容 ElementUI / 通用二次确认弹窗
            return tryConfirmInDialogList(targetPage, targetPage.locator(".el-dialog, .el-message-box, [role='dialog']"), attempted, apiOutcome, changed);
        } catch (Exception ignored) {}
        return false;
    }

    boolean tryConfirmInDialogList(
            Page targetPage,
            Locator dialogs,
            AtomicBoolean attempted,
            AtomicReference<ApplyOutcome> apiOutcome,
            java.util.function.BooleanSupplier changed
    ) {
        if (dialogs == null) return false;
        int n = Math.min(dialogs.count(), 6);
        for (int i = 0; i < n; i++) {
            Locator dialog = dialogs.nth(i);
            if (!isVisibleSafe(dialog)) continue;
            String txt = safeStr(dialog.textContent()).trim();
            if (txt.isEmpty()) continue;
            // 数量为零的回执同样属于结果弹窗。
            if (APPLY_SUCCESS_PATTERN.matcher(txt).find()) continue;
            Locator confirmBtn = dialog.locator(
                    "a[sensor_elementid='sensor_my_applyButton']:not(.bgGray), " +
                    ".apply-component-resume-dialog-footer a.btn:not(.bgGray), " +
                    "button:text-is('确认申请'), button:text-is('确认投递'), " +
                    "button:text-is('继续投递'), button:text-is('立即投递')"
            ).first();
            if ((confirmBtn.count() == 0 || !isVisibleSafe(confirmBtn)) && APPLY_CONFIRMATION_TEXT.matcher(txt).find()) {
                confirmBtn = dialog.locator(
                        ".el-dialog__footer button:text-is('确定'), .el-message-box__btns button:text-is('确定')"
                ).first();
            }
            if (confirmBtn.count() > 0 && isVisibleSafe(confirmBtn)) {
                // 先完成全部浏览器侧查询（风控/登录态与页面/岗位变化），再读取实时接口回执与停止指令，
                // 避免在浏览器 RPC 期间已收到成功/限流回执或停止信号后仍点击确认按钮
                if (findDeliveryBlock(targetPage) != DeliveryBlock.NONE
                        || changed.getAsBoolean()
                        || (apiOutcome != null && apiOutcome.get() != null)
                        || shouldStop()) {
                    return false;
                }
                if (DeliveryAttempt.submissionFrozen()) return false;
                attempted.set(true);
                confirmBtn.click(new Locator.ClickOptions().setTimeout(3000));
                return true;
            }
        }
        return false;
    }

    private void closeAnyModalOverlays() {
        // 清理遮罩层时只点击安全关闭/取消控件，绝不点击「确定」等可能触发提交的动作按钮
        try {
            for (int t = 0; t < 2; t++) {
                Runnable guard = BackgroundReads.guard();
                if (!BackgroundReads.read(() -> closeOneOverlay(guard))) break;
                pauseBetweenReads(1000);
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception ignored) {}
    }

    private boolean closeOneOverlay(Runnable guard) {
        Locator closeBtn = page.locator(
                ".success-popup img.close-button, " +
                "button.el-dialog__headerbtn, button.el-message-box__headerbtn, " +
                "button[aria-label='Close'], .van-popup__close-icon, " +
                ".el-dialog__footer button:has-text('取消'), .el-dialog__footer button:has-text('关闭'), " +
                ".el-dialog__footer button:has-text('知道了'), .el-message-box__btns button:has-text('取消'), " +
                ".el-message-box__btns button:has-text('关闭'), .el-message-box__btns button:has-text('知道了'), " +
                "[role='dialog'] button:has-text('关闭'), [role='dialog'] button:has-text('取消'), " +
                "[role='dialog'] button:has-text('知道了')"
        ).first();
        if (closeBtn.count() == 0 || !isVisibleSafe(closeBtn) || shouldStop()) return false;
        guard.run();
        closeBtn.click(new Locator.ClickOptions().setForce(true).setTimeout(2000));
        return true;
    }

    boolean isSecurityOrLoginPage(Page targetPage) {
        return findDeliveryBlock(targetPage) != DeliveryBlock.NONE;
    }

    private boolean isBlocked() {
        return hitSecurityVerify || hitLoginExpired;
    }

    private boolean checkAndRecordBlock(Page targetPage) {
        return recordBlock(BackgroundReads.read(() -> findDeliveryBlock(targetPage)));
    }

    private boolean recordBlock(DeliveryBlock block) {
        if (block == DeliveryBlock.LOGIN_REQUIRED) {
            hitLoginExpired = true;
            return true;
        }
        if (block == DeliveryBlock.VERIFICATION_REQUIRED) {
            hitSecurityVerify = true;
            return true;
        }
        return false;
    }

    private DeliveryBlock findDeliveryBlock(Page targetPage) {
        if (targetPage == null) return DeliveryBlock.NONE;
        String liveUrl = safeUrl(targetPage);
        // 仅检查 host + path，剔除 query 参数（避免搜索关键词 verify/login 误报风控）
        String hostAndPath = stripQueryAndFragment(liveUrl).toLowerCase(Locale.ROOT);
        if (hostAndPath.contains("captcha") || hostAndPath.contains("waf") || hostAndPath.contains("verify")) {
            return DeliveryBlock.VERIFICATION_REQUIRED;
        }
        boolean loginUrl = hostAndPath.contains("login.51job.com")
                || hostAndPath.contains("passport.51job.com")
                || hostAndPath.contains("/login")
                || hostAndPath.contains("/signin");
        boolean receiptPage = Job51ApplicationPages.isReceipt(liveUrl);
        try {
            Locator waf = targetPage.locator(
                    "p.waf-nc-title, script[name^='aliyunwaf_'], #nc_1_n1z, " +
                    "[class*='captcha-modal'], iframe[src*='captcha']"
            ).first();
            if (waf.count() > 0 && isVisibleSafe(waf)) {
                return DeliveryBlock.VERIFICATION_REQUIRED;
            }
            // 与 PlaywrightManager.observe51jobLoginDetailed 对齐：申请结果页顶栏可能对已登录用户也渲染登录链接，仅认登录表单。
            if (receiptPage) {
                Locator forms = targetPage.locator(Job51ApplicationPages.LOGIN_FORM_SELECTOR);
                int limit = Math.min(forms.count(), 6);
                for (int i = 0; i < limit; i++) {
                    Locator form = (i == 0) ? forms.first() : forms.nth(i);
                    if (form != null && isVisibleSafe(form)) {
                        return DeliveryBlock.LOGIN_REQUIRED;
                    }
                }
                return DeliveryBlock.NONE;
            }
            Locator loginLink = targetPage.locator("a.uname:has-text('登录')").first();
            if (loginLink.count() > 0 && isVisibleSafe(loginLink)) {
                return DeliveryBlock.LOGIN_REQUIRED;
            }
            Locator loginForms = targetPage.locator(Job51ApplicationPages.LOGIN_FORM_SELECTOR);
            int formLimit = Math.min(loginForms.count(), 6);
            for (int i = 0; i < formLimit; i++) {
                Locator form = (i == 0) ? loginForms.first() : loginForms.nth(i);
                if (form != null && isVisibleSafe(form)) {
                    return DeliveryBlock.LOGIN_REQUIRED;
                }
            }
        } catch (Exception ignored) {}
        return loginUrl ? DeliveryBlock.LOGIN_REQUIRED : DeliveryBlock.NONE;
    }

    private boolean detectNoJobs51job() {
        try {
            String[] kws = {"暂无职位", "没有符合条件的职位", "暂无符合条件职位", "暂无符合职位", "暂无相关职位"};
            Locator empty = page.locator(".el-empty, .empty, .no-result, .no_res");
            int n = Math.min(empty.count(), 5);
            for (int i = 0; i < n; i++) {
                Locator el = empty.nth(i);
                if (!isVisibleSafe(el)) continue;
                String txt = safeStr(el.textContent());
                for (String kw : kws) {
                    if (txt.contains(kw)) return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private String buildSearchUrl(String keyword) {
        StringBuilder url = new StringBuilder(BASE_URL);
        if (config.getJobArea() != null && !config.getJobArea().isEmpty()) {
            url.append(JobUtils.appendListParam("jobArea", config.getJobArea()));
        }
        if (config.getSalary() != null && !config.getSalary().isEmpty()) {
            url.append(JobUtils.appendListParam("salary", config.getSalary()));
        }
        url.append("&keyword=").append(URLEncoder.encode(keyword, StandardCharsets.UTF_8));
        return url.toString();
    }

    private RunSummary buildSummary() {
        return new RunSummary(
                scannedCount,
                newJobCount,
                0,
                deliveredCount,
                listRefreshedCount,
                detailClickedCount,
                changeDetectedCount,
                hitSecurityVerify,
                isLimit,
                stoppedByUser,
                new ArrayList<>(newJobIds),
                failedKeywordCount,
                lastScanError,
                Map.of(),
                hitLoginExpired
        );
    }

    private boolean shouldStop() {
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        } else {
            log.info(message);
        }
    }

    public static Long parseJobIdFromHref(String href) {
        return parseHrefJobIdChecked(href).jobId();
    }

    public static boolean isLegacyPlaceholderDetailUrl(String raw) {
        if (isBlank(raw)) return true;
        String t = raw.trim().toLowerCase(Locale.ROOT);
        return t.contains("/pc/jobdetail");
    }

    private static final Pattern OFFICIAL_JOB51_DETAIL_PATH_PATTERN =
            Pattern.compile("^/[a-zA-Z0-9_-]+/(\\d+)\\.html$");

    private static String canonicalizeRelative51jobUrl(String raw) {
        if (isBlank(raw)) return "";
        String t = raw.trim();
        if (t.startsWith("//")) return "https:" + t;
        if (t.startsWith("/")) return "https://we.51job.com" + t;
        return t;
    }

    /**
     * 严格校验 51job 官方岗位详情链接：
     * 仅接受 http/https、无 userInfo、官方域名（jobs.51job.com 详情路径或 we.51job.com/pc/jobdetail），
     * 且解析出的岗位 ID 无冲突并与 expectedJobId（若提供）一致。
     */
    public static boolean isOfficialDetailUrl(String raw, Long expectedJobId) {
        if (isBlank(raw)) return false;
        String t = canonicalizeRelative51jobUrl(raw);
        ParsedHrefJobId parsed = parseHrefJobIdChecked(t);
        if (parsed.conflicting() || parsed.jobId() == null) return false;
        if (expectedJobId != null && !expectedJobId.equals(parsed.jobId())) return false;
        try {
            URI uri = URI.create(stripQueryAndFragment(t));
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null || uri.getUserInfo() != null) return false;
            if (!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme)) return false;
            String lowerHost = host.toLowerCase(Locale.ROOT);
            String path = uri.getPath();
            if (path == null || path.isBlank()) return false;
            if ("jobs.51job.com".equals(lowerHost)) {
                Matcher m = OFFICIAL_JOB51_DETAIL_PATH_PATTERN.matcher(path);
                if (!m.matches()) return false;
                long pathId = Long.parseLong(m.group(1));
                return pathId == parsed.jobId();
            }
            if ("we.51job.com".equals(lowerHost)) {
                String lowerPath = path.toLowerCase(Locale.ROOT);
                return "/pc/jobdetail".equals(lowerPath) || lowerPath.startsWith("/pc/jobdetail/");
            }
            return false;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean isJobs51AllPath(String raw) {
        if (isBlank(raw)) return false;
        try {
            URI uri = URI.create(stripQueryAndFragment(canonicalizeRelative51jobUrl(raw)));
            String host = uri.getHost();
            String path = uri.getPath();
            return host != null && "jobs.51job.com".equalsIgnoreCase(host)
                    && path != null && path.toLowerCase(Locale.ROOT).startsWith("/all/");
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    /** 仅当 incoming 是更可靠且归属同一岗位的官方 51job 详情页地址时才覆盖已有链接。 */
    public static boolean isBetterJobLink(String incoming, String existing) {
        return isBetterJobLink(incoming, existing, parseJobIdFromHref(existing));
    }

    /** 仅当 incoming 通过官方域名、详情路径与 expectedJobId 一致性校验且优于已有链接时才允许升级。 */
    public static boolean isBetterJobLink(String incoming, String existing, Long expectedJobId) {
        if (isBlank(incoming)) return false;
        String normIn = canonicalizeRelative51jobUrl(incoming);
        Long requiredId = expectedJobId != null ? expectedJobId : parseJobIdFromHref(existing);
        if (!isOfficialDetailUrl(normIn, requiredId)) return false;
        if (isBlank(existing)) return true;
        String normEx = canonicalizeRelative51jobUrl(existing);
        if (normIn.equalsIgnoreCase(normEx)) return false;
        if (!isOfficialDetailUrl(normEx, requiredId) || isLegacyPlaceholderDetailUrl(normEx)) {
            return !isLegacyPlaceholderDetailUrl(normIn);
        }
        return isJobs51AllPath(normEx)
                && !isLegacyPlaceholderDetailUrl(normIn)
                && !isJobs51AllPath(normIn);
    }

    /** 从卡片读取的链接列表中挑选经官方域名与 jobId 双重核验的真实详情链接，优先保留 jobs.51job.com 城市详情页。 */
    public static String selectVerifiedCardHref(Collection<String> rawLinks, Long expectedJobId) {
        String best = null;
        if (rawLinks != null && expectedJobId != null) {
            for (String raw : rawLinks) {
                if (isBlank(raw)) continue;
                String normalizedRaw = canonicalizeRelative51jobUrl(raw);
                if (!isOfficialDetailUrl(normalizedRaw, expectedJobId)) continue;
                String candidate = normalizeJobLink(normalizedRaw, expectedJobId);
                if (isBetterJobLink(candidate, best, expectedJobId)) {
                    best = candidate;
                }
            }
        }
        return best != null ? best : normalizeJobLink(null, expectedJobId);
    }

    public static String normalizeJobLink(String raw, Long jobId) {
        if (!isBlank(raw)) {
            String t = canonicalizeRelative51jobUrl(raw);
            if (isOfficialDetailUrl(t, jobId)) {
                if (isLegacyPlaceholderDetailUrl(t)) {
                    Long effectiveId = jobId != null ? jobId : parseJobIdFromHref(t);
                    if (effectiveId != null && effectiveId > 0) {
                        return "https://jobs.51job.com/all/" + effectiveId + ".html";
                    }
                }
                return t;
            }
        }
        return jobId != null ? "https://jobs.51job.com/all/" + jobId + ".html" : null;
    }

    public static String extractDistrictFromArea(String area) {
        if (isBlank(area)) return null;
        String effectiveArea = area.trim();
        if (isDirtyJobArea(effectiveArea)) {
            effectiveArea = parseDetailMsgMeta(effectiveArea).area();
            if (isBlank(effectiveArea)) return null;
        }
        String[] parts = effectiveArea.split("[-·\\s]+");
        if (parts.length >= 2 && !parts[1].isBlank()) {
            String candidate = parts[1].trim();
            return isDirtyBusinessDistrict(candidate) ? null : candidate;
        }
        return null;
    }

    static String stripQueryAndFragment(String url) {
        if (url == null) return "";
        int q = url.indexOf('?');
        int h = url.indexOf('#');
        int cut = url.length();
        if (q >= 0 && q < cut) cut = q;
        if (h >= 0 && h < cut) cut = h;
        return url.substring(0, cut);
    }

    private static String extractQueryParam(String url, String key) {
        try {
            String q = new URI(url).getQuery();
            if (q == null) return null;
            for (String part : q.split("&")) {
                int i = part.indexOf('=');
                if (i > 0 && key.equals(part.substring(0, i))) {
                    return URLDecoder.decode(part.substring(i + 1), StandardCharsets.UTF_8);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static ElementHandle safeElementHandle(Locator loc) {
        if (loc == null) return null;
        try {
            return loc.elementHandle(new Locator.ElementHandleOptions().setTimeout(1500));
        } catch (Exception ignored) {
            return null;
        }
    }

    private static boolean isVisibleSafe(Locator loc) {
        try { return loc != null && loc.isVisible(); } catch (Exception ignored) { return false; }
    }

    private static String safeUrl(Page p) {
        return BackgroundReads.read(() -> {
            try { return p != null && p.url() != null ? p.url() : ""; } catch (Exception ignored) { return ""; }
        });
    }

    private static String safeDeliveryStatus(Job51Entity entity) {
        if (entity == null) return "未投递";
        if (Integer.valueOf(1).equals(entity.getDelivered())) return "已投递";
        return isBlank(entity.getDeliveryStatus()) ? "未投递" : entity.getDeliveryStatus();
    }

    private static String safeStr(String s) { return s == null ? "" : s; }
    private static boolean isBlank(String s) { return s == null || s.trim().isEmpty(); }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (!isBlank(v)) return v.trim();
        }
        return null;
    }

    private static String readText(JsonNode item, String... keys) {
        if (item == null || item.isMissingNode() || item.isNull()) return null;
        for (String k : keys) {
            String v = safeNodeText(item.path(k));
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static String safeNodeText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String v = node.asText(null);
        return (v == null || "null".equalsIgnoreCase(v) || v.isBlank()) ? null : v.trim();
    }

    private static Long readLong(JsonNode... nodes) {
        for (JsonNode n : nodes) {
            if (n == null || n.isMissingNode() || n.isNull()) continue;
            try {
                if (n.isNumber()) {
                    long v = n.asLong();
                    if (v != 0) return v;
                } else {
                    String s = n.asText(null);
                    if (s != null && !s.isBlank() && !"null".equalsIgnoreCase(s)) {
                        long v = Long.parseLong(s.trim());
                        if (v != 0) return v;
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private static Double readDouble(JsonNode... nodes) {
        for (JsonNode n : nodes) {
            if (n == null || n.isMissingNode() || n.isNull()) continue;
            try {
                if (n.isNumber()) return n.asDouble();
                String s = n.asText(null);
                if (s != null && !s.isBlank() && !"null".equalsIgnoreCase(s)) {
                    return Double.parseDouble(s.trim());
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private Set<String> loadStarredWatchKeys() {
        if (starredWatchKeysLoaded) {
            return cachedStarredWatchKeys;
        }
        starredWatchKeysLoaded = true;
        if (starredJobService == null) {
            cachedStarredWatchKeys = null;
            return null;
        }
        try {
            cachedStarredWatchKeys = new LinkedHashSet<>(
                    starredJobService.loadStarredTimeMap(com.zeqi.application.scoring.dto.ScoringModels.PLATFORM_JOB51).keySet());
            return cachedStarredWatchKeys;
        } catch (Exception ignored) {
            cachedStarredWatchKeys = null;
            return null;
        }
    }

    public static boolean isEligibleForJob51Detail(
            Job51Entity saved,
            boolean isNew,
            boolean ignoredOrClosed,
            LocalDateTime cooldownCutoff,
            Set<String> starredWatchKeys
    ) {
        return isEligibleForJob51Detail(saved, isNew, false, ignoredOrClosed, cooldownCutoff, starredWatchKeys);
    }

    public static boolean isEligibleForJob51Detail(
            Job51Entity saved,
            boolean isNew,
            boolean linkRepaired,
            boolean ignoredOrClosed,
            LocalDateTime cooldownCutoff,
            Set<String> starredWatchKeys
    ) {
        if (saved == null || ignoredOrClosed || isBlank(saved.getJobLink())) return false;
        boolean cooldownReady = saved.getLastDetailFetchedAt() == null
                || (cooldownCutoff != null && saved.getLastDetailFetchedAt().isBefore(cooldownCutoff));
        boolean missingJd = isBlank(saved.getJobDescription());
        if (missingJd) {
            return isNew || linkRepaired || cooldownReady;
        }
        boolean delivered = Integer.valueOf(1).equals(saved.getDelivered()) || "已投递".equals(saved.getDeliveryStatus());
        if (isNew || delivered || !cooldownReady) {
            return false;
        }
        if (starredWatchKeys == null) {
            return com.zeqi.application.scoring.platform.CanonicalJob.isPlatformFavorite(
                    saved.getIsPlatformFavorite(), saved.getSourceType());
        }
        if (starredWatchKeys.isEmpty()) return false;
        String jk = com.zeqi.application.scoring.platform.Job51PlatformJobAdapter.buildJob51JobKey(saved);
        return !jk.isBlank() && starredWatchKeys.contains(jk);
    }

    private static String formatDuration(long millis) {
        long seconds = Math.max(0L, millis / 1000L);
        long minutes = seconds / 60L;
        long rem = seconds % 60L;
        return minutes > 0 ? String.format("%d分%d秒", minutes, rem) : String.format("%d秒", rem);
    }
}
