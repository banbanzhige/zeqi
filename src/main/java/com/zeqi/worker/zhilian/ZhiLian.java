package com.zeqi.worker.zhilian;

import com.zeqi.worker.manager.BackgroundReads;
import com.zeqi.worker.service.DeliveryAttempt;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.JobUtils;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import com.microsoft.playwright.options.WaitUntilState;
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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 智联招聘采集与投递执行器（Phase 5-B1 加固版）。
 * <p>
 * 现网 DOM 实测基线：2026-12-20（登录前/登录后跨直招与代招岗位交叉核验：
 * https://www.zhaopin.com/jobs/ 左右分栏与 https://www.zhaopin.com/jobdetail/*.htm 独立详情页，含图片失效横幅与 .invalid 复合态）。
 * <p>
 * 默认采用安全纯采集模式（autoDeliver = false，不自动点击投递按钮）：
 * - 拦截搜索 JSON API + DOM 卡片双路提取，标签以 JSON 数组存储供 10 维评分直接消费；
 * - 接入观测生命周期与复扫异动记录；
 * - 支持增量快扫（MONITOR_SCAN）与全量采集（FULL_DELIVERY），对新岗及冷却期外缺 JD 老岗按预算轻量回补；
 * - 支持严格停止检查、安全验证前置检测与三态回执核验的单岗申请（deliverSingleJob）。
 */
@Slf4j
@Component
@Scope("prototype")
@RequiredArgsConstructor
public class ZhiLian {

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
                Map<Long, List<Long>> newJobIdsByTrack
        ) {
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, listRefreshedCount, detailClickedCount, changeDetectedCount, hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, newJobIdsByTrack, false);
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
            this(scannedCount, newJobCount, qualifiedNewJobCount, deliveredCount, listRefreshedCount, detailClickedCount, changeDetectedCount, hitSecurityVerify, hitDailyLimit, stoppedByUser, newJobIds, Map.of(), false);
        }
    }

    public enum ApplyState {
        CONFIRMED_SUCCESS,
        EXPLICIT_FAILURE,
        REGISTRATION_CLOSED,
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

        public SingleDeliverResult(boolean success, String deliveryStatus, String message) {
            this(success, deliveryStatus, message, DeliveryBlock.NONE, false, false, false);
        }

        public SingleDeliverResult(boolean success, String deliveryStatus, String message, DeliveryBlock block) {
            this(success, deliveryStatus, message, block, false, false, false);
        }

        public SingleDeliverResult(boolean success, String deliveryStatus, String message, DeliveryBlock block, boolean alreadyApplied) {
            this(success, deliveryStatus, message, block, alreadyApplied, alreadyApplied, false);
        }
    }

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String HOME_URL = "https://www.zhaopin.com/sou/";
    private static final String JOBS_SPLIT_URL = "https://www.zhaopin.com/jobs/";
    private static final String RESUME_SENT_RECEIPT = "已向对方发送简历和打招呼语";
    private static final String MODERN_CARD_SELECTOR = ".job-list-panel > .job-card";
    // 2026-12-15 实测基线：/jobs/ 列表卡片无 data-* 属性与 /jobdetail/ 链接，角标为 <img>，标题/公司名文本纯净；
    // 右栏 .job-detail-summary__title 登录态夹带真实薪资，.job-detail-summary__company 含规模/行业 meta，
    // 故标题与公司名必须按优先级逐选择器读取子节点，避免 CSS 逗号并集按文档序命中父容器。
    private static final String[] MODERN_CARD_TITLE_SELECTORS = {
            ".job-card__title-clamp",
            ".job-card__title-main"
    };
    private static final String[] MODERN_CARD_COMPANY_SELECTORS = {
            "a.job-card__company-name",
            ".job-card__company-name"
    };
    private static final String[] MODERN_DETAIL_TITLE_SELECTORS = {
            ".job-detail-summary__title-text",
            ".job-detail-summary__job-title",
            ".job-detail-summary__job-name",
            ".job-detail-summary__position-name",
            ".job-detail-title",
            "h1",
            ".job-detail-summary__title"
    };
    private static final String[] MODERN_DETAIL_COMPANY_SELECTORS = {
            ".job-detail-summary__company-name",
            ".company-info__name",
            ".company-info__company-name",
            "a[href*='/company/']"
    };
    private static final String MODERN_JOB_LINK_SELECTOR = "a[href*='/jobdetail/'], a[href*='jobs.zhaopin.com/']";
    private static final String[] MODERN_JOB_ID_ATTRIBUTES = {"data-job-id", "data-jobid", "data-position-number"};
    private static final String LEGACY_CARD_SELECTOR = "div.joblist-box__item";

    @Setter
    private Page page;

    @org.springframework.beans.factory.annotation.Autowired
    private com.zeqi.worker.manager.PlaywrightManager workPageManager;

    private Page openWorkPage() {
        // 独立构造的离线页面未装配容器。实际运行只允许创建后台页。
        if (workPageManager == null) return page.context().newPage();
        var tab = workPageManager.openBackgroundReadOnlySubTab("zhilian", "岗位核对工作页");
        if (tab == null) throw new IllegalStateException("暂时无法打开后台工作页");
        return tab;
    }

    @Setter
    private ZhilianConfig config;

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

    private final ZhilianService zhilianService;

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
    private boolean initialBaselineRun = false;
    private final List<Long> newJobIds = new ArrayList<>();
    private final Map<String, ZhilianJobDataEntity> interceptedJobsById = new ConcurrentHashMap<>();
    private final List<ZhilianJobDataEntity> keywordApiBatch = new CopyOnWriteArrayList<>();
    private volatile boolean keywordApiEndPage = false;
    private volatile int keywordApiTotalCount = -1;

    private record PageJob(
            int index,
            Long rowId,
            String jobId,
            String jobTitle,
            String companyName,
            String deliveryStatus,
            boolean skipAutoDeliver,
            ZhilianJobDataEntity snapshot
    ) {
        PageJob(int index, Long rowId, String jobId, String jobTitle, String companyName,
                String deliveryStatus, boolean skipAutoDeliver) {
            this(index, rowId, jobId, jobTitle, companyName, deliveryStatus, skipAutoDeliver, null);
        }
    }

    @FunctionalInterface
    public interface ProgressCallback {
        void accept(String message, Integer current, Integer total);
    }

    public void prepare() {
        log.info("智联招聘准备工作开始...");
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
        newJobIds.clear();
        interceptedJobsById.clear();
        keywordApiBatch.clear();
        keywordApiEndPage = false;
        keywordApiTotalCount = -1;
        activeSourceExpectId = null;
        activeSourceExpectLabel = null;
        cachedStarredWatchKeys = null;
        starredWatchKeysLoaded = false;
        blacklistSnapshot = com.zeqi.application.service.BossService.BlacklistSnapshot.EMPTY;
        loadedBlacklistVersion = -1L;
        blacklistUnavailable = false;
        blacklistDegradeNotified = false;
        refreshBlacklistOrDegrade();
        try {
            initialBaselineRun = zhilianService.countAllJobs() == 0;
            log.info("智联今日已投={}，投递尝试={}，详情尝试={}", zhilianService.countTodayDeliveredJobs(),
                    zhilianService.countTodayDeliverAttempts(), zhilianService.countTodayDetailFetches());
        } catch (Exception e) {
            log.debug("初始化智联当日统计失败: {}", e.getMessage());
        }
        log.info("智联招聘准备工作完成（autoDeliver={}）", isConfigAutoDeliverEnabled());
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
                log.info("智联检测到全局黑名单已更新（版本 v{} -> v{}）：公司({}) 招聘者({}) 职位标题({}) 岗位正文({})",
                        prevVersion, loadedBlacklistVersion,
                        blacklistSnapshot.companies().size(),
                        blacklistSnapshot.recruiters().size(),
                        blacklistSnapshot.jobs().size(),
                        blacklistSnapshot.jobContents().size());
            }
            return blacklistSnapshot;
        } catch (Exception e) {
            blacklistUnavailable = true;
            log.warn("智联读取全局黑名单失败，为防止误投已屏蔽对象，本轮已自动降级为纯采集模式（暂停自动投递）: {}", e.getMessage());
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

    static boolean isSummaryOnlyDescription(ZhilianJobDataEntity entity) {
        if (entity == null) return false;
        if (Integer.valueOf(1).equals(entity.getJdComplete())) return false;
        if (Integer.valueOf(0).equals(entity.getJdComplete())) return true;
        // 兼容迁移前无 jd_complete 值的历史老记录
        if (entity.getLastDetailFetchedAt() != null) return false;
        String clean = com.zeqi.application.util.JobTextSanitizer.cleanRichText(entity.getJobDescription());
        if (isBlank(clean)) return false;
        String trimmed = clean.trim();
        return trimmed.endsWith("...") || trimmed.endsWith("…");
    }

    List<String> evaluateAutoDeliverBlockReasons(ZhilianJobDataEntity entity) {
        if (entity == null) return List.of();
        com.zeqi.application.service.BossService.BlacklistSnapshot live = refreshBlacklistOrDegrade();
        if (blacklistUnavailable || live == null) {
            return List.of("全局黑名单读取失败，已降级为纯采集并暂停自动投递");
        }
        CanonicalJob canonical = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(entity);
        if (canonical == null) return List.of();
        return com.zeqi.application.scoring.service.PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                canonical.toScoringView(), activeTrackProfile, live, !isSummaryOnlyDescription(entity));
    }

    private List<String> recheckAutoDeliverBlocksBeforeClick(ZhilianJobDataEntity entity) {
        if (entity == null) return List.of();
        com.zeqi.application.service.BossService.BlacklistSnapshot live = refreshBlacklistSnapshotIfChanged();
        if (blacklistUnavailable || live == null) {
            return List.of("全局黑名单读取失败，已降级为纯采集并暂停自动投递");
        }
        CanonicalJob canonical = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(entity);
        if (canonical == null) return List.of();
        return com.zeqi.application.scoring.service.PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                canonical.toScoringView(), activeTrackProfile, live, !isSummaryOnlyDescription(entity));
    }

    private SingleDeliverResult checkBatchGlobalBlacklistBeforeDeliver(ZhilianJobDataEntity candidate, ZhilianJobDataEntity original) {
        if (candidate == null) return null;
        com.zeqi.application.service.BossService.BlacklistSnapshot live = refreshBlacklistOrDegrade();
        if (blacklistUnavailable || live == null) {
            return new SingleDeliverResult(false, safeDeliveryStatus(original),
                    "读取全局黑名单失败，已跳过本次批量投递（防止误投已屏蔽对象）", DeliveryBlock.NONE, false, true);
        }
        CanonicalJob canonical = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(candidate);
        if (canonical == null) return null;
        com.zeqi.application.entity.BossJobDataEntity view = canonical.toScoringView();
        List<String> hits = com.zeqi.application.scoring.service.BossRecommendationService.liveBlacklistHits(view, live);
        if (!hits.isEmpty()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(original),
                    "补抓岗位详情后命中全局黑名单（" + String.join("；", hits) + "），已自动跳过投递",
                    DeliveryBlock.NONE, false, true);
        }
        if (live.hasJobContentRules() && (isBlank(view.getJobDescription()) || isSummaryOnlyDescription(candidate))) {
            return new SingleDeliverResult(false, safeDeliveryStatus(original),
                    "未获取到完整岗位正文，因已配置正文严查黑名单已自动跳过（请点开岗位单岗核对）",
                    DeliveryBlock.NONE, false, true);
        }
        return null;
    }

    private static void fillMissingFieldsFromDb(ZhilianJobDataEntity target, ZhilianJobDataEntity dbRow) {
        if (target == null || dbRow == null) return;
        if (isBlank(target.getCompanyName()) && !isBlank(dbRow.getCompanyName())) target.setCompanyName(dbRow.getCompanyName());
        if (isBlank(target.getJobTitle()) && !isBlank(dbRow.getJobTitle())) target.setJobTitle(dbRow.getJobTitle());
        if (isBlank(target.getHrName()) && !isBlank(dbRow.getHrName())) target.setHrName(dbRow.getHrName());
        if (isBlank(target.getHrTitle()) && !isBlank(dbRow.getHrTitle())) target.setHrTitle(dbRow.getHrTitle());
        if (isBlank(target.getJobLabels()) && !isBlank(dbRow.getJobLabels())) target.setJobLabels(dbRow.getJobLabels());
        if (isBlank(target.getCompanyAddress()) && !isBlank(dbRow.getCompanyAddress())) target.setCompanyAddress(dbRow.getCompanyAddress());
        if (isBlank(target.getIntroduce()) && !isBlank(dbRow.getIntroduce())) target.setIntroduce(dbRow.getIntroduce());
        // 本次详情页已核验抓到的完整正文（jdComplete=1）拥有最高优先级，绝不用库里更长的旧摘要反向覆盖
        if (!Integer.valueOf(1).equals(target.getJdComplete()) && !isBlank(dbRow.getJobDescription())) {
            boolean dbComplete = Integer.valueOf(1).equals(dbRow.getJdComplete());
            if (isBlank(target.getJobDescription()) || dbComplete) {
                target.setJobDescription(dbRow.getJobDescription());
                target.setJdComplete(dbRow.getJdComplete());
            }
        }
    }

    private static ZhilianJobDataEntity copyEntityForDetailCheck(ZhilianJobDataEntity src) {
        ZhilianJobDataEntity copy = new ZhilianJobDataEntity();
        if (src == null) return copy;
        copy.setId(src.getId());
        copy.setJobId(src.getJobId());
        copy.setJobTitle(src.getJobTitle());
        copy.setJobLink(src.getJobLink());
        copy.setSalary(src.getSalary());
        copy.setLocation(src.getLocation());
        copy.setCompanyName(src.getCompanyName());
        copy.setIndustry(src.getIndustry());
        copy.setCompanyScale(src.getCompanyScale());
        copy.setFinancingStage(src.getFinancingStage());
        copy.setCompanyAddress(src.getCompanyAddress());
        copy.setIntroduce(src.getIntroduce());
        copy.setHrName(src.getHrName());
        copy.setHrTitle(src.getHrTitle());
        copy.setJobDescription(src.getJobDescription());
        copy.setJobLabels(src.getJobLabels());
        copy.setLastDetailFetchedAt(src.getLastDetailFetchedAt());
        copy.setJdComplete(src.getJdComplete());
        return copy;
    }

    /** 兼容旧调用，返回投递数量 */
    public int execute() {
        return execute(ExecutionMode.FULL_DELIVERY, null).deliveredCount();
    }

    public RunSummary execute(ExecutionMode mode) {
        return execute(mode, null);
    }

    /**
     * 按指定模式执行智联采集/投递任务并返回完整运行汇总。
     *
     * @param requestedAutoDeliver 可选显式模式覆盖；当为 false 时即使库里开启了自动投递，也严格执行纯采集（双保险）
     */
    public RunSummary execute(ExecutionMode mode, Boolean requestedAutoDeliver) {
        ExecutionMode effectiveMode = mode != null ? mode : ExecutionMode.FULL_DELIVERY;
        this.activeExecutionMode = effectiveMode;
        boolean effectiveAutoDeliver = resolveEffectiveAutoDeliver(config, requestedAutoDeliver);
        String modeLabel = effectiveMode == ExecutionMode.MONITOR_SCAN
                ? "增量快扫"
                : (effectiveAutoDeliver ? "深度采集并投递" : "深度建库采集");

        log.info("智联招聘 {} 任务开始（configAutoDeliver={}, requested={}, effective={}）...",
                modeLabel, isConfigAutoDeliverEnabled(), requestedAutoDeliver, effectiveAutoDeliver);
        long startTime = System.currentTimeMillis();

        List<String> keywords = (config != null && config.getKeywords() != null)
                ? config.getKeywords().stream().filter(k -> k != null && !k.isBlank()).toList()
                : Collections.emptyList();
        List<PlatformExpectationBindingEntity> validExpectations = activeExpectations != null
                ? activeExpectations.stream()
                        .filter(e -> e != null && ((e.getPositionName() != null && !e.getPositionName().isBlank())
                                || (e.getExpectLabel() != null && !e.getExpectLabel().isBlank())))
                        .toList()
                : Collections.emptyList();
        boolean runExpectFeed = config != null && Boolean.TRUE.equals(config.getEnableExpectFeed()) && !validExpectations.isEmpty();
        boolean runKeywordSearch = config == null || !Boolean.FALSE.equals(config.getEnableKeywordSearch());
        boolean hasKeywordWork = runKeywordSearch && !keywords.isEmpty();

        if (!runExpectFeed && !hasKeywordWork) {
            sendProgress("未配置可用的平台自选期望或搜索关键词，请先在智联「平台配置」同步自选方向或填写关键词", null, null);
            return buildSummary();
        }

        Consumer<Response> responseListener = this::handleSearchApiResponse;
        if (page != null) {
            if (!BackgroundReads.active()) page.onResponse(responseListener);
        }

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
                        sendProgress("检测到智联登录态已失效，已暂停任务，请重新登录后重试", null, null);
                        break;
                    }
                    if (hitSecurityVerify) {
                        sendProgress("检测到智联安全验证，已暂停任务保护账号", null, null);
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        sendProgress("今日自动投递已达上限，剩余自选方向转为安全停止", null, null);
                        break;
                    }
                    String queryTerm = expect.getPositionName() != null && !expect.getPositionName().isBlank()
                            ? expect.getPositionName().trim()
                            : expect.getExpectLabel().trim();
                    String expectLabel = expect.getExpectLabel() != null && !expect.getExpectLabel().isBlank()
                            ? expect.getExpectLabel().trim() : queryTerm;
                    sendProgress(String.format("正在%s平台自选方向 [%d/%d]：%s", modeLabel, expIdx, validExpectations.size(), expectLabel),
                            expIdx, validExpectations.size());
                    activeSourceExpectId = expect.getExpectId();
                    activeSourceExpectLabel = expectLabel;
                    try {
                        String cityCode = resolveExpectCityCode(expect);
                        String searchUrl = buildSearchUrl(cityCode, config.getSalary(), queryTerm);
                        collectByKeyword(queryTerm, searchUrl, effectiveMode, effectiveAutoDeliver);
                    } finally {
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
                        sendProgress("检测到智联登录态已失效，已暂停任务，请重新登录后重试", null, null);
                        break;
                    }
                    if (hitSecurityVerify) {
                        sendProgress("检测到智联安全验证，已暂停任务保护账号", null, null);
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        sendProgress("今日自动投递已达上限，剩余关键词转为安全停止", null, null);
                        break;
                    }

                    sendProgress(String.format("正在%s关键词 [%d/%d]：%s", modeLabel, kwIdx, keywords.size(), keyword),
                            kwIdx, keywords.size());
                    String searchUrl = buildSearchUrl(keyword);
                    collectByKeyword(keyword, searchUrl, effectiveMode, effectiveAutoDeliver);
                }
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format(
                    "智联招聘%s完成：扫描 %d 岗，新入库 %d 岗，刷新老岗 %d 岗，投递 %d 岗，用时 %s",
                    modeLabel, scannedCount, newJobCount, listRefreshedCount, deliveredCount, formatDuration(duration)
            );
            log.info(message);
            sendProgress(message, null, null);
        } catch (CancellationException cancelled) {
            stoppedByUser = true;
        } catch (Exception e) {
            log.error("智联招聘任务执行异常", e);
            sendProgress(com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "智联招聘任务执行失败"), null, null);
        } finally {
            if (page != null) {
                try {
                    if (!BackgroundReads.active()) page.offResponse(responseListener);
                } catch (Exception ignored) {}
            }
        }

        return buildSummary();
    }

    private String resolveExpectCityCode(PlatformExpectationBindingEntity expect) {
        if (expect != null) {
            if (expect.getCityCode() != null && expect.getCityCode().matches("\\d+")) {
                return expect.getCityCode();
            }
            if (zhilianService != null && expect.getCityName() != null && !expect.getCityName().isBlank()) {
                String raw = expect.getCityName().trim();
                String code = zhilianService.getCodeByTypeAndName("city", raw);
                if ((code == null || code.isBlank()) && raw.endsWith("市") && raw.length() > 1) {
                    code = zhilianService.getCodeByTypeAndName("city", raw.substring(0, raw.length() - 1));
                }
                if (code != null && !code.isBlank()) return code.trim();
            }
        }
        return config.getCityCode() != null ? config.getCityCode() : "489";
    }

    private void applyActiveSourceFields(ZhilianJobDataEntity entity) {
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
    public static boolean resolveEffectiveAutoDeliver(ZhilianConfig cfg, Boolean requestedAutoDeliver) {
        boolean saved = cfg != null && Boolean.TRUE.equals(cfg.getAutoDeliver());
        if (Boolean.FALSE.equals(requestedAutoDeliver)) {
            return false;
        }
        return saved;
    }

    /**
     * 对指定已入库智联岗位执行单条申请（带停止检查 + 温和三态回执核验，不盲判成功）。
     */
    public SingleDeliverResult deliverSingleJob(ZhilianJobDataEntity entity) {
        return deliverSingleJob(entity, false);
    }

    /**
     * 执行智联单岗投递；当 enforceGlobalBlacklistGuard=true（批量投递队列场景）时，
     * 在打开详情页补抓完整正文后与最终点击前均再次执行全局黑名单复检，防止缺正文岗位漏拦。
     */
    public SingleDeliverResult deliverSingleJob(ZhilianJobDataEntity entity, boolean enforceGlobalBlacklistGuard) {
        if (entity == null) {
            return new SingleDeliverResult(false, "未投递", "岗位记录不存在");
        }
        if (shouldStop()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已取消本次投递");
        }
        if ("已投递".equals(entity.getDeliveryStatus())) {
            return new SingleDeliverResult(true, "已投递", "该岗位已标记为已投递", DeliveryBlock.NONE, true);
        }
        String url = entity.getJobLink();
        if (url == null || url.isBlank()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "该岗位缺少智联详情链接，请先刷新采集或前往官网投递");
        }

        ElementHandle clickedHandle = null;
        boolean clickStarted = false;
        try {
            com.microsoft.playwright.Response navResp = page.navigate(url, new Page.NavigateOptions()
                    .setTimeout(30_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            DeliveryBlock block = awaitDetailActions(entity);

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }
            if (block != DeliveryBlock.NONE) {
                recordZhilianApplyDiag(page, entity, "BLOCKED", block);
                return new SingleDeliverResult(false, "未投递", "检测到智联登录跳转或安全验证，请在浏览器核对后重试", block);
            }
            if ((navResp != null && navResp.status() == 404) || isDetailPageNotFound(page)) {
                recordZhilianApplyDiag(page, entity, "NOT_FOUND", DeliveryBlock.NONE);
                return new SingleDeliverResult(false, safeDeliveryStatus(entity),
                        "智联详情页不存在或返回 404（未能确认停招），请打开原页核对");
            }
            if (!matchesRequestedJob(page, entity)) {
                return wrongDetail(entity);
            }
            dismissOverlayGuides(page);

            // 聊天记录可能属于同一位招聘者的其他职位。只凭本岗的明确回执回填历史。
            if (isAlreadyAppliedButtonVisible(page::locator)) {
                return syncApplied(entity, "ALREADY_APPLIED");
            }
            // 必须先判定停招再补抓详情，防止已失效但保留 JD 的岗位被反向刷新为仍在招
            if (isDetailJobClosedOnPage(page)) {
                return markClosedAndSkip(entity, "CLOSED_BEFORE_ENRICH");
            }

            // 确认在招后顺手补抓一次详情 JD（写库前再次核验目标岗位，防止提取期间页面跳转串岗）
            ZhilianJobDataEntity postEnrichCandidate = copyEntityForDetailCheck(entity);
            try {
                enrichDetailFromCurrentPage(page, entity.getId(), postEnrichCandidate);
            } catch (Exception ignored) {}

            if (enforceGlobalBlacklistGuard) {
                ZhilianJobDataEntity dbRefreshed = entity.getId() != null && zhilianService != null
                        ? zhilianService.getZhilianJobById(entity.getId()) : null;
                if (dbRefreshed != null) {
                    fillMissingFieldsFromDb(postEnrichCandidate, dbRefreshed);
                }
                SingleDeliverResult blacklisted = checkBatchGlobalBlacklistBeforeDeliver(postEnrichCandidate, entity);
                if (blacklisted != null) {
                    log.info("智联批量投递补抓详情后跳过（{}）：{} - {} (jobId={})",
                            blacklisted.message(), entity.getCompanyName(), entity.getJobTitle(), entity.getJobId());
                    return blacklisted;
                }
            }

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }

            if (hasResumePicker(page)) {
                return new SingleDeliverResult(false, "待核对", "智联已有待处理的简历选择，请先在原页核对");
            }
            Locator applyBtn = findDetailApplyButton(page::locator);
            if (applyBtn == null) {
                if (isAlreadyAppliedButtonVisible(page::locator)) {
                    return syncApplied(entity, "ALREADY_APPLIED_LATE");
                }
                if (isDetailJobClosedOnPage(page)) {
                    return markClosedAndSkip(entity, "CLOSED_NO_BUTTON");
                }
                if (hasSummaryContinueChatAction(page::locator)) {
                    return skipContinueChat(entity);
                }
                recordZhilianApplyDiag(page, entity, "NO_BUTTON", DeliveryBlock.NONE);
                return new SingleDeliverResult(false, "未投递", "未在智联详情页找到可点击的「立即投递 / 申请职位」按钮（岗位可能已下线或页面结构变化），建议点原页手动投递");
            }

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
            }

            // 后续始终操作同一节点，避免页面重排后 Locator 重新匹配到其他岗位。
            clickedHandle = safeElementHandle(applyBtn);
            if (clickedHandle == null) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "申请按钮已变化，请刷新岗位后重试");
            }

            ApplicationPopup popup = new ApplicationPopup();
            AtomicBoolean navigated = new AtomicBoolean();
            Consumer<com.microsoft.playwright.Frame> onNavigation = frame -> {
                if (frame == page.mainFrame()) navigated.set(true);
            };
            page.onFrameNavigated(onNavigation);
            boolean receiptAbsentBeforeClick;
            ApplyOutcome outcome;
            try {
                clickedHandle.scrollIntoViewIfNeeded(new ElementHandle.ScrollIntoViewIfNeededOptions().setTimeout(8_000));
                // 滚动定位后、点击前再次检查停止标志，彻底堵住滚动期间停止仍触发点击的竞态窗口
                if (shouldStop()) {
                    return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在滚动后取消点击申请");
                }
                block = findDeliveryBlock(page);
                if (block != DeliveryBlock.NONE) {
                    return new SingleDeliverResult(false, "未投递", "智联要求登录或安全验证，本次未投递", block);
                }
                receiptAbsentBeforeClick = resumeSentReceiptMatches(page, false);
                if (navigated.get() || !matchesRequestedJob(page, entity)) return wrongDetail(entity);
                String liveBtnText = safeStr(clickedHandle.textContent()).trim();
                if (isAlreadyAppliedText(liveBtnText)) {
                    return syncApplied(entity, "PRECLICK_ALREADY_APPLIED");
                }
                if (liveBtnText.contains("继续沟通")) {
                    return skipContinueChat(entity);
                }
                if (!isExplicitApplyButtonText(liveBtnText) || !isStillDetailAction(clickedHandle)) {
                    recordZhilianApplyDiag(page, entity, "PRECLICK_CHANGED", DeliveryBlock.NONE);
                    return new SingleDeliverResult(false, "未投递",
                            "智联详情页主按钮状态已变化，已取消点击");
                }
                if (shouldStop()) {
                    return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
                }
                if (enforceGlobalBlacklistGuard) {
                    SingleDeliverResult preClickBlocked = checkBatchGlobalBlacklistBeforeDeliver(postEnrichCandidate, entity);
                    if (preClickBlocked != null) {
                        log.info("智联批量投递点击前黑名单变更跳过（{}）：{} - {} (jobId={})",
                                preClickBlocked.message(), entity.getCompanyName(), entity.getJobTitle(), entity.getJobId());
                        return preClickBlocked;
                    }
                }
                zhilianService.recordDeliverAttempt();
                if (shouldStop()) {
                    return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消投递");
                }
                page.onPopup(popup);
                DeliveryAttempt.submit("正在提交申请");
                clickStarted = true;
                clickedHandle.click(new ElementHandle.ClickOptions().setTimeout(10_000));
                DeliveryAttempt.receipt();
                outcome = awaitApplyReceipt(clickedHandle, popup,
                        receiptAbsentBeforeClick, () -> !navigated.get() && matchesRequestedJob(page, entity));
            } finally {
                page.offFrameNavigated(onNavigation);
                try { page.offPopup(popup); } catch (Exception ignored) {}
            }
            if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                if (navigated.get() || !matchesRequestedJob(page, entity)) {
                    return new SingleDeliverResult(false, "待核对", "点击申请后详情页已变化，请到智联核对本次投递");
                }
                dismissGreetingModalIfVisible(page);
                zhilianService.markDeliveredById(entity.getId());
                recordZhilianApplyDiag(page, entity, "CONFIRMED_SUCCESS", DeliveryBlock.NONE);
                return new SingleDeliverResult(true, "已投递",
                        "已向智联岗位【" + safeStr(entity.getCompanyName()) + " - " + safeStr(entity.getJobTitle()) + "】提交申请");
            }
            if (outcome.state() == ApplyState.REGISTRATION_CLOSED) {
                recordZhilianApplyDiag(page, entity, "REGISTRATION_CLOSED", DeliveryBlock.NONE);
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), outcome.message(),
                        DeliveryBlock.NONE, false, true);
            }
            if (outcome.state() == ApplyState.EXPLICIT_FAILURE) {
                recordZhilianApplyDiag(page, entity, "EXPLICIT_FAILURE", outcome.block());
                return new SingleDeliverResult(false, "投递失败", outcome.message(), outcome.block());
            }
            recordZhilianApplyDiag(page, entity, "UNCONFIRMED", DeliveryBlock.NONE);
            return new SingleDeliverResult(false, "待核对", outcome.message());
        } catch (Exception e) {
            log.error("智联单岗投递失败 (id={}): {}", entity.getId(), e.getMessage());
            DeliveryBlock block = findDeliveryBlock(page);
            recordZhilianApplyDiag(page, entity, "EXCEPTION", block);
            if (clickStarted && block == DeliveryBlock.NONE) {
                return new SingleDeliverResult(false, "待核对", "申请操作中断，请先到智联核对本次投递，避免重复申请");
            }
            return new SingleDeliverResult(false, "投递失败",
                    com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "智联单岗申请失败"), block);
        } finally {
            if (clickedHandle != null) {
                try { clickedHandle.dispose(); } catch (Exception ignored) {}
            }
        }
    }

    /** 慢页面只等当前岗位加载，不刷新或再次请求。等待期间仍响应停止和登录、验证提示。 */
    private DeliveryBlock awaitDetailActions(ZhilianJobDataEntity job) {
        String selector = DETAIL_ACTION_SELECTOR + ":visible:not(:disabled, [disabled], [aria-disabled='true'])"
                + ":is(:has-text('投递'), :has-text('申请')), "
                + CONTINUE_CHAT_SELECTOR + ":visible, " + APPLIED_SELECTOR;
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (!shouldStop()) {
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) break;
            try {
                page.waitForSelector(selector, new Page.WaitForSelectorOptions().setTimeout(Math.min(800, remaining)));
                // 等待按钮完成初始化，再按原有流程核对岗位和实际可点击的控件。
                if (!shouldStop()) pumpPlaywrightBriefly(page, 1_000);
                break;
            } catch (TimeoutError pending) {
                DeliveryBlock block = findDeliveryBlock(page);
                if (block != DeliveryBlock.NONE) return block;
                if (!matchesRequestedJob(page, job) || isDetailJobClosedOnPage(page) || hasResumePicker(page)) break;
            }
        }
        return findDeliveryBlock(page);
    }

    private boolean matchesRequestedJob(Page target, ZhilianJobDataEntity job) {
        try {
            URI current = URI.create(safeUrl(target));
            String host = current.getHost();
            if (!"https".equalsIgnoreCase(current.getScheme()) || host == null
                    || !(host.equalsIgnoreCase("www.zhaopin.com") || host.equalsIgnoreCase("jobs.zhaopin.com")
                    || host.equalsIgnoreCase("zhaopin.com"))) return false;
            String expected = extractJobIdFromLinkStatic(URI.create(job.getJobLink()).getPath());
            String actual = extractJobIdFromLinkStatic(current.getPath());
            return !isBlank(expected) && expected.equalsIgnoreCase(actual)
                    && (isBlank(job.getJobId()) || expected.equalsIgnoreCase(job.getJobId().trim()));
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private SingleDeliverResult wrongDetail(ZhilianJobDataEntity job) {
        recordZhilianApplyDiag(page, job, "DETAIL_MISMATCH", DeliveryBlock.NONE);
        return new SingleDeliverResult(false, safeDeliveryStatus(job), "打开的岗位与所选岗位不一致，已取消投递");
    }

    private SingleDeliverResult syncApplied(ZhilianJobDataEntity job, String branch) {
        if (!matchesRequestedJob(page, job)) return wrongDetail(job);
        recordZhilianApplyDiag(page, job, branch, DeliveryBlock.NONE);
        zhilianService.syncAlreadyDeliveredById(job.getId());
        return new SingleDeliverResult(true, "已投递", "智联详情页已确认本岗位投递记录，已同步为已投递",
                DeliveryBlock.NONE, true);
    }

    private SingleDeliverResult skipContinueChat(ZhilianJobDataEntity job) {
        recordZhilianApplyDiag(page, job, "CONTINUE_CHAT_SKIP", DeliveryBlock.NONE);
        return new SingleDeliverResult(false, safeDeliveryStatus(job),
                "智联显示「继续沟通」，无法确认是否投过这个岗位，本次已跳过并保留原状态",
                DeliveryBlock.NONE, false, true);
    }

    private void recordZhilianApplyDiag(
            Page targetPage,
            ZhilianJobDataEntity entity,
            String branchCode,
            DeliveryBlock block
    ) {
        if (diagnosticsService == null) return;
        if (!diagnosticsService.isDetailedEnabled()) {
            diagnosticsService.recordBasicFailure("zhilian", BrowserDiagnosticsService.CAT_DELIVER_DIAG,
                    "ZHILIAN_APPLY_" + branchCode);
            return;
        }
        try {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("branch", branchCode);
            meta.put("urlPattern", classifyZhilianUrlPattern(safeUrl(targetPage)));
            if (block != null && block != DeliveryBlock.NONE) {
                meta.put("block", block.name());
            }
            if (entity != null) {
                meta.put("dbStatus", safeDeliveryStatus(entity));
                if (zhilianService != null) {
                    var rel = zhilianService.findPeerDeliveredRelation(
                            entity.getId(), entity.getHrName(), entity.getCompanyName());
                    meta.put("sameHrDeliveredInDb", rel.sameHrDelivered());
                    meta.put("sameCompDeliveredInDb", rel.sameCompanyDelivered());
                }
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
                            if (t.includes('同意并投递')) return '同意并投递';
                            if (t.includes('立即投递')) return '立即投递';
                            if (t.includes('申请职位')) return '申请职位';
                            if (t.includes('立即申请')) return '立即申请';
                            if (t.includes('继续沟通')) return '继续沟通';
                            if (t.includes('先聊聊')) return '先聊聊';
                            if (t.includes('立即沟通')) return '立即沟通';
                            if (t.includes('已投递')) return '已投递';
                            if (t.includes('已申请')) return '已申请';
                            if (t.includes('已下线')) return '已下线';
                            if (t.includes('已失效') || t.includes('停止招聘')) return '已失效';
                            if (t.includes('收藏')) return '收藏';
                            return 'OTHER';
                          };
                          const isSticky = (el) => Boolean(el.closest('[class*="fixed"], [class*="sticky"], [class*="affix"]'));
                          const isPrechat = (el) => Boolean(el.closest('.summary-planes__prechat, [class*="prechat"]'));
                          const sels = [
                            '.summary-planes__action button', '.summary-planes__action a', '.summary-planes__action .a-button', '.summary-planes__action [role="button"]',
                            '.summary-plane__action button', '.summary-plane__action a', '.summary-plane__action .a-button',
                            '.summary-planes__prechat', '.summary-planes__prechat button', '.summary-planes__prechat a',
                            '.job-detail-summary button', '.job-detail-summary a',
                            'button.summary-plane__action', 'a.summary-plane__action',
                            'a.a-job-apply-button', 'button.a-job-apply-button', 'button.collect-and-apply__btn'
                          ].join(',');
                          const seen = new Set();
                          const items = [];
                          document.querySelectorAll(sels).forEach(el => {
                            if (seen.has(el) || items.length >= 10) return;
                            seen.add(el);
                            const cls = el.matches('.a-job-apply-button, .collect-and-apply__btn') ? 'apply' : 'control';
                            const flags = (vis(el) ? 'V' : 'H') + (isSticky(el) ? 'S' : '') + (isPrechat(el) ? 'P' : '');
                            items.push((el.tagName || '') + '.' + cls + '[' + flags + ']=' + bucket(el.textContent));
                          });
                          const dialogs = Array.from(document.querySelectorAll('[role="dialog"], .a-dialog, .a-modal, .el-dialog, .deliver-greeting-modal, .a-job-apply-resume-selection-panel, [class*="toast"]'))
                            .filter(vis).slice(0, 5)
                            .map(el => el.matches('[class*="toast"]') ? 'toast' : 'dialog');
                          return {
                            actions: items.join(' | '),
                            dialogs: dialogs.join(' | ')
                          };
                        }
                        """);
                    if (raw instanceof Map<?, ?> m) {
                        Object a = m.get("actions");
                        Object d = m.get("dialogs");
                        if (a != null && !String.valueOf(a).isBlank()) meta.put("actions", String.valueOf(a));
                        if (d != null && !String.valueOf(d).isBlank()) meta.put("dialogs", String.valueOf(d));
                    }
                } catch (Exception ignored) {
                }
                meta.put("closedOnPage", isDetailJobClosedOnPage(targetPage));
            }
            String level = ("CONFIRMED_SUCCESS".equals(branchCode) || "ALREADY_APPLIED".equals(branchCode)
                    || "ALREADY_APPLIED_LATE".equals(branchCode) || "PRECLICK_ALREADY_APPLIED".equals(branchCode))
                    ? "INFO" : "WARN";
            diagnosticsService.record("zhilian", BrowserDiagnosticsService.CAT_DELIVER_DIAG, level,
                    "ZHILIAN_APPLY_" + branchCode,
                    "智联详情页投递诊断: " + branchCode
                            + (meta.containsKey("sameHrDeliveredInDb")
                            ? "（同HR已投=" + meta.get("sameHrDeliveredInDb") + "，同司已投=" + meta.get("sameCompDeliveredInDb") + "）"
                            : ""),
                    meta);
        } catch (Exception ignored) {
        }
    }

    private static String classifyZhilianUrlPattern(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return "EMPTY";
        try {
            URI uri = URI.create(rawUrl.trim());
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
            if (path.startsWith("/jobdetail/")) return host + "/jobdetail/{id}";
            String[] segs = path.split("/");
            for (String s : segs) {
                if (!s.isBlank()) {
                    return host + "/" + s;
                }
            }
            return host;
        } catch (Exception e) {
            return "OTHER";
        }
    }

    private static boolean resumeSentReceiptMatches(Page page, boolean expectedVisible) {
        try {
            boolean exactVisible = page.getByText(RESUME_SENT_RECEIPT, new Page.GetByTextOptions().setExact(true))
                    .and(page.locator("*" + EXCLUDE_OTHER_JOBS))
                    .filter(new Locator.FilterOptions().setVisible(true)).count() > 0;
            boolean modalVisible = false;
            try {
                Locator modalTitle = page.locator(".deliver-greeting-modal__title:has-text('已向对方发送简历')" + EXCLUDE_OTHER_JOBS).first();
                modalVisible = modalTitle.count() > 0 && isVisibleSafeStatic(modalTitle);
            } catch (Exception ignored) {}
            // 页面可复用上一次操作的提示。仅采信点击前不存在、点击后新增的明确成功提示。
            Locator feedback = page.locator(":is([role='status'], [role='alert'], [role='dialog'], "
                    + "[class*='dialog'], [class*='toast'], [class*='message'], .a-attachment-resume-tip)"
                    + EXCLUDE_OTHER_JOBS + ":visible");
            boolean successVisible = feedback.count() > 0
                    && feedback.filter(new Locator.FilterOptions().setHasText(APPLY_SUCCESS_TEXT)).count() > 0;
            return (exactVisible || modalVisible || successVisible) == expectedVisible;
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    private static boolean isVisibleSafeStatic(Locator loc) {
        if (loc == null) return false;
        try {
            return loc.isVisible();
        } catch (Exception ignored) {
            return false;
        }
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

    /** 独立详情页与推荐列表右侧面板共用。只处理本次点击后出现的简历弹窗，绝不改选简历或默认设置。 */
    private ApplyOutcome awaitApplyReceipt(ElementHandle clicked, ApplicationPopup popup, boolean noPriorReceipt,
                                           BooleanSupplier sameJob) {
        AtomicBoolean attempted = new AtomicBoolean();
        int maxPolls = 32;
        // 每轮页面检查本身也会耗时。
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        for (int i = 0; ; i++) {
            pumpPlaywrightBriefly(page, 250);
            if (!sameJob.getAsBoolean()) {
                if (isRegistrationPage(page)) return inspectApplicationPage(page, deadline);
                DeliveryBlock block = findDeliveryBlock(page);
                if (recordBlock(block)) {
                    return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "智联要求登录或安全验证，请先核对投递记录", block);
                }
                return new ApplyOutcome(ApplyState.UNCONFIRMED, "点击申请后页面或岗位已变化，请到智联核对本次投递");
            }
            if (popup.opened()) return inspectApplicationPage(popup.target, deadline);
            ApplyOutcome result = evaluateApplyOutcome(page, clicked, noPriorReceipt);
            if (result.state() == ApplyState.EXPLICIT_FAILURE) return result;
            if (result.state() == ApplyState.CONFIRMED_SUCCESS) {
                // 遮罩下主按钮即使更新，仍不能把等待选简历的中间态当作已发送。
                if (!hasResumePicker(page)) return result;
                result = new ApplyOutcome(ApplyState.UNCONFIRMED, "智联仍在等待选择简历，请先核对投递记录");
            }
            if ((shouldStop() && !DeliveryAttempt.awaitingAutomaticReceipt()) || System.nanoTime() >= deadline) return result;
            if (!attempted.get()) {
                confirmZhilianResumeSelectionIfNeeded(page, attempted,
                        () -> popup.opened() || !sameJob.getAsBoolean() || System.nanoTime() >= deadline);
                // 点击超时也只核对回执，不再提交。
                if (attempted.get()) maxPolls = Math.max(maxPolls, i + 13);
            }
            if (i + 1 >= maxPolls || System.nanoTime() >= deadline) {
                if (!attempted.get() && hasResumePicker(page)) {
                    return new ApplyOutcome(ApplyState.UNCONFIRMED, "智联需要选择简历，请在原页核对后手动确认，勿重复投递");
                }
                return result;
            }
        }
    }

    private static Locator resumePickers(Page target) {
        Locator panel = target.locator(".a-job-apply-resume-selection-panel:visible" + EXCLUDE_OTHER_JOBS);
        if (panel.count() == 0) {
            panel = target.locator(":is([role='dialog'], .a-dialog, .a-modal, .el-dialog):visible"
                    + EXCLUDE_OTHER_JOBS + ":has-text('请选择要投递的简历')");
        }
        return panel;
    }

    private static boolean hasResumePicker(Page target) {
        return resumePickers(target).count() > 0;
    }

    private static Locator visibleResumePicker(Page target) {
        Locator panel = resumePickers(target);
        return panel.count() == 1 && isVisibleSafeStatic(panel) ? panel : null;
    }

    private boolean confirmZhilianResumeSelectionIfNeeded(
            Page targetPage,
            AtomicBoolean attempted,
            java.util.function.BooleanSupplier hasTerminalReceipt
    ) {
        if (targetPage == null || attempted == null || attempted.get() || shouldStop()) return false;
        if (hasTerminalReceipt != null && hasTerminalReceipt.getAsBoolean()) return false;
        try {
            Locator panel = visibleResumePicker(targetPage);
            if (panel == null) return false;
            if (panel.locator(".a-job-apply-resume-selection-panel__incomplete-tip:visible").count() > 0) return false;
            Locator selected = panel.locator("input[type=radio]:checked, [role=radio][aria-checked=true], "
                    + ".a-job-apply-resume-selection-panel__item--selected");
            if (selected.count() != 1) return false;
            Locator submitBtn = panel.locator(
                    ":is(button, [role='button'], .a-button):visible:not(:disabled, [aria-disabled='true'])")
                    .filter(new Locator.FilterOptions().setHasText(RESUME_CONFIRM_TEXT));
            if (submitBtn.count() == 1 && isVisibleSafe(submitBtn)) {
                // 先完成浏览器侧登录/风控查询，再读取实时弹窗回执与停止指令，防止查询期间已到达拦截回执或停止信号仍触发点击
                if (findDeliveryBlock(targetPage) != DeliveryBlock.NONE
                        || (hasTerminalReceipt != null && hasTerminalReceipt.getAsBoolean())
                        || selected.count() != 1 || shouldStop()) {
                    return false;
                }
                // 发出点击前即标记已尝试：即使点击超时或弹窗瞬时关闭抛异常，后续轮询只读核对回执，绝不重复点击
                if (DeliveryAttempt.submissionFrozen()) return false;
                attempted.set(true);
                submitBtn.click(new Locator.ClickOptions().setTimeout(3_000));
                return true;
            }
        } catch (Exception e) {
            log.debug("智联多简历选择弹窗二次确认异常（已标记本次尝试，转为只读核对回执）: {}", e.getMessage());
        }
        return false;
    }

    private void dismissGreetingModalIfVisible(Page targetPage) {
        if (targetPage == null) return;
        try {
            Locator stayBtn = targetPage.locator(
                    ".deliver-greeting-modal__btn--secondary:has-text('留在此页'), .deliver-greeting-modal__close"
            ).first();
            if (stayBtn.count() > 0 && isVisibleSafe(stayBtn)) {
                stayBtn.click(new Locator.ClickOptions().setTimeout(2_000));
            }
        } catch (Exception ignored) {}
    }

    // 回调和点击共用浏览器线程。这里只记下本页打开的窗口，不阻塞加载或自动关页。
    private static final class ApplicationPopup implements Consumer<Page> {
        private Page target;

        @Override
        public void accept(Page opened) {
            if (target == null) target = opened;
        }

        boolean opened() {
            return target != null;
        }
    }

    private boolean isRegistrationPage(Page target) {
        try {
            URI uri = URI.create(safeUrl(target));
            return "https".equalsIgnoreCase(uri.getScheme()) && uri.getHost() != null
                    && uri.getHost().toLowerCase(Locale.ROOT).endsWith(".zhaopin.com")
                    && uri.getPath().startsWith("/zk/");
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    // 只认报名页开头的结束提示，避免将历史记录或其他场次的状态算到当前岗位。
    private static final Pattern REGISTRATION_ENDED = Pattern.compile(
            "\\A\\s*(?:(?:招聘|报名)(?:已经|已)结束(?:啦|了)?[！!。~～]*|站点已经禁用)\\h*(?:\\R|$)");

    private ApplyOutcome inspectApplicationPage(Page target, long deadline) {
        // 报名提示可能延迟渲染。只读核对，不填表、不继续点击、不把说明文字当成回执。
        long until = Math.min(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(4));
        do {
            if (target.isClosed() || shouldStop()) break;
            try {
                DeliveryBlock block = findDeliveryBlock(target);
                if (recordBlock(block)) {
                    return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE,
                            block.loginExpired() ? "智联新页面要求登录" : "智联新页面要求安全验证", block);
                }
                String failure = detectScopedApplyFailure(target);
                if (failure != null) {
                    return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, failure,
                            isLimit ? DeliveryBlock.LIMIT_REACHED : DeliveryBlock.NONE);
                }
                if (isRegistrationPage(target)) {
                    Object visible = target.evaluate("() => (document.body?.innerText || '').slice(0, 500)");
                    if (visible instanceof String text && REGISTRATION_ENDED.matcher(text).find()) {
                        return new ApplyOutcome(ApplyState.REGISTRATION_CLOSED,
                                "智联报名页显示报名已结束或站点已停用，本次已跳过，保留原投递状态");
                    }
                }
            } catch (RuntimeException ignored) {
                // 页面导航中，留到下一轮检查。
            }
            pumpPlaywrightBriefly(page, 200);
        } while (System.nanoTime() < until);
        return new ApplyOutcome(ApplyState.UNCONFIRMED, isRegistrationPage(target)
                ? "智联已打开单独的报名页，请核对报名要求和投递记录，勿重复申请"
                : "智联打开了新页面，暂时无法确认投递结果，请到官网核对，勿重复申请");
    }

    /** 只认当前岗位的明确回执，其他页面的说明文字不能认定本岗已投。 */
    ApplyOutcome evaluateApplyOutcome(Page targetPage, ElementHandle clickedHandle, boolean receiptAbsentBeforeClick) {
        DeliveryBlock block = findDeliveryBlock(targetPage);
        if (block != DeliveryBlock.NONE) {
            recordBlock(block);
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE,
                    block.loginExpired() ? "智联登录态已失效，请重新登录后重试" : "点击申请后触发智联安全验证，未完成投递", block);
        }
        if (checkIsLimit()) {
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, "智联今日投递次数已达上限", DeliveryBlock.LIMIT_REACHED);
        }

        // 先判目标按钮自身状态变化（支持稳定 DOM 句柄跨文案变化捕获）+ 明确的投递成功回执
        if ((receiptAbsentBeforeClick && resumeSentReceiptMatches(targetPage, true))
                || hasScopedApplySuccessReceipt(targetPage, clickedHandle)) {
            return new ApplyOutcome(ApplyState.CONFIRMED_SUCCESS, "已确认智联申请成功");
        }

        // 仅检查弹窗/toast/错误容器内的失败原因
        String explicitFailure = detectScopedApplyFailure(targetPage);
        if (explicitFailure != null) {
            return new ApplyOutcome(ApplyState.EXPLICIT_FAILURE, explicitFailure,
                    isLimit ? DeliveryBlock.LIMIT_REACHED : DeliveryBlock.NONE);
        }

        return new ApplyOutcome(
                ApplyState.UNCONFIRMED,
                "已点击智联申请按钮但未检测到「已申请 / 申请成功」回执，为防误判暂未标记已投；请前往智联原页确认（避免重复点击）"
        );
    }

    private static final Pattern RESUME_CONFIRM_TEXT = Pattern.compile(
            "^\\s*(?:投递简历|确定投递|确认投递|确认申请)\\s*$");
    private static final Pattern APPLY_SUCCESS_TEXT = Pattern.compile(
            "^\\s*(?:申请成功|投递成功|简历投递成功|在线简历已投递)[！!。]?\\s*$");
    // 限定主操作区。即使推荐卡片复用了同款按钮，也不能参与本岗点击、历史同步或成功判定。
    private static final String OTHER_JOBS = "aside, [role='complementary'], [class*='recommend' i], "
            + "[class*='similar' i], [class*='related' i], [class*='other-job' i], .job-card, .joblist-box__item";
    private static final String EXCLUDE_OTHER_JOBS = ":not(:is(" + OTHER_JOBS + "), :is(" + OTHER_JOBS + ") *)";
    // 2026-12-15 实测基线：/jobs/ 分栏右栏唯一 jobId 链接为 a.job-detail-view-more（位于 .job-detail-summary 之外、.job-detail-panel 之内）
    static final String MODERN_DETAIL_LINK_SELECTOR =
            ":is(a[href*='/jobdetail/'], a[href*='jobs.zhaopin.com/'])" + EXCLUDE_OTHER_JOBS;
    private static final String EXCLUDE_CHAT = ":not([class*='prechat' i], [class*='prechat' i] *)";
    private static final String CONTROL = ":is(button, a, .a-button, [role='button'])";
    static final String DETAIL_ACTION_SELECTOR = ":is(.summary-planes__action " + CONTROL
            + ", .summary-plane__action " + CONTROL + ", .job-detail-summary " + CONTROL
            + ", .summary-planes__action" + CONTROL + ", .summary-plane__action" + CONTROL + ", .job-detail-summary__apply, "
            + ".a-job-apply-button, button.collect-and-apply__btn)" + EXCLUDE_OTHER_JOBS + EXCLUDE_CHAT;
    static final String APPLIED_SELECTOR = DETAIL_ACTION_SELECTOR + ":visible:is(:has-text('已投递'), :has-text('已申请')), "
            + ":is(.summary-planes__action--applied, .summary-plane__action--applied, .job-detail-summary__apply--applied)"
            + EXCLUDE_OTHER_JOBS + EXCLUDE_CHAT + ":visible";
    static final String CONTINUE_CHAT_SELECTOR = ":is(.summary-planes__prechat, .summary-plane__prechat, "
            + ".summary-planes__action, .summary-plane__action, .job-detail-summary__apply, .a-job-apply-button, "
            + "button.collect-and-apply__btn, :is(.summary-planes, .summary-plane, .job-detail-summary, "
            + ".summary-planes__action, .summary-plane__action) " + CONTROL + ")"
            + EXCLUDE_OTHER_JOBS + ":has-text('继续沟通')";

    private boolean isAlreadyAppliedButtonVisible(Function<String, Locator> locator) {
        return hasAnyVisibleMatch(locator.apply(APPLIED_SELECTOR), 8);
    }

    private boolean hasSummaryContinueChatAction(Function<String, Locator> locator) {
        return hasAnyVisibleMatch(locator.apply(CONTINUE_CHAT_SELECTOR), 8);
    }

    private SingleDeliverResult markClosedAndSkip(ZhilianJobDataEntity entity, String branchCode) {
        if (!matchesRequestedJob(page, entity)) {
            return wrongDetail(entity);
        }
        boolean marked = false;
        if (zhilianService != null && entity.getId() != null) {
            try {
                marked = zhilianService.markZhilianJobClosedWithoutTouchingUpdatedAt(entity.getId());
            } catch (Exception e) {
                log.warn("回写智联停招状态失败 (id={}): {}", entity.getId(), e.getMessage());
            }
        }
        recordZhilianApplyDiag(page, entity, branchCode, DeliveryBlock.NONE);
        String msg = marked
                ? "智联招聘显示该职位已失效或已下线，已自动标记为停招并跳过"
                : "智联招聘显示该职位已失效或已下线，已跳过本次投递";
        return new SingleDeliverResult(false, safeDeliveryStatus(entity), msg, DeliveryBlock.NONE, false, true, true);
    }

    private boolean isDetailPageNotFound(Page targetPage) {
        if (targetPage == null) return false;
        try {
            Object hit = targetPage.evaluate("""
                () => {
                  const hasTitle = Boolean(document.querySelector('.summary-planes__title, .summary-plane__title, .job-detail-summary__title'));
                  const hasJd = Boolean(document.querySelector('.describtion-card__detail-content, .job-detail-desc__content, .describtion__detail-content, .job-detail__content'));
                  if (hasTitle || hasJd) return false;
                  const bodyHead = (document.body?.innerText || '').slice(0, 600);
                  return /啊哦，页面不小心走丢了|页面不小心走丢了|您访问的页面不存在|404\\s*Not\\s*Found/i.test(bodyHead);
                }
                """);
            return Boolean.TRUE.equals(hit);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static final Pattern JOB_CLOSED_LINE_PATTERN = Pattern.compile(
            "^(?:(?:提示|很抱歉|抱歉)[，,:：！!]?)?(?:(?:该|本)?(?:岗位|职位)(?:已经|已)?(?:暂停招聘|停止招聘|下线|失效|关闭|不存在|结束招聘)"
                    + "|已暂停招聘|已停止招聘|停止招聘|暂停招聘|已下线|已失效|职位已关闭|招聘已结束)"
                    + "(?:[或/、](?:已经|已)?(?:暂停招聘|停止招聘|下线|失效|关闭|不存在|结束招聘))*(?:了|啦)?(?:[，,。！!：:、~～].*)?$");

    static boolean isClosedOrPausedJobText(String rawText) {
        if (rawText == null || rawText.isBlank()) return false;
        return rawText.lines()
                .map(line -> line.replaceFirst("^[\\u24B6-\\u24FF\\u2139\\uFE0F\\s•·]+", "").replaceAll("\\s+", ""))
                .anyMatch(line -> JOB_CLOSED_LINE_PATTERN.matcher(line).matches());
    }

    boolean isDetailJobClosedOnPage(Page targetPage) {
        return BackgroundReads.read(() -> readClosedStatus(targetPage));
    }

    private boolean readClosedStatus(Page targetPage) {
        if (targetPage == null) return false;
        try {
            Locator closedBtn = targetPage.locator(DETAIL_ACTION_SELECTOR
                    + ":is(:has-text('已下线'), :has-text('已失效'), :has-text('停止招聘'), :has-text('已关闭'))");
            if (hasAnyVisibleMatch(closedBtn, 6)) {
                return true;
            }
            // 主操作区仍存在可见且可用的「立即投递 / 申请职位」按钮时，直接排除停招误判（防 JD 中“招满即停止招聘”等条件语句污染）
            if (findDetailApplyButton(targetPage::locator) != null) {
                return false;
            }
            // [PIT-03] 智联失效岗主文档仍返 HTTP 200 且保留 JD 正文，停招提示为无 alt 图片 ic-offline，严禁仅靠状态码或文本正则判活（2026-12-20 真机实证）
            // 仅读取主岗头部/状态/操作区/错误容器信号（含官网无文本图片 img.summary-planes__invalid-text 与 .invalid 复合态），严格排除 JD 正文、推荐区与隐藏节点
            Object scoped = targetPage.evaluate("""
                () => {
                  const description = '.describtion-card__detail-content, .job-detail-desc__content, .job-detail-desc, '
                    + '.describtion__detail-content, .job-detail__content, .pos-ul, [class*="describtion" i], [class*="job-desc" i]';
                  const other = "aside, [role='complementary'], [class*='recommend' i], [class*='similar' i], "
                    + "[class*='related' i], [class*='other-job' i], .job-card, .joblist-box__item, [class*='chat' i]";
                  const exclude = other + ', ' + description + ", [hidden], [aria-hidden='true']";
                  const isVis = (el) => {
                    if (!el || el.closest(exclude) || !el.getClientRects().length) return false;
                    const st = getComputedStyle(el);
                    return st.display !== 'none' && st.visibility !== 'hidden' && st.visibility !== 'collapse' && st.opacity !== '0';
                  };
                  const invalidImgs = document.querySelectorAll(
                    'img.summary-planes__invalid-text, img.summary-plane__invalid-text, '
                    + '[class*="summary-plane" i] img[class*="invalid-text" i], [class*="summary-plane" i] img[src*="ic-offline" i], '
                    + '.job-detail-summary img[class*="invalid-text" i], .job-detail-summary img[src*="ic-offline" i], '
                    + '.job-summary img[class*="invalid-text" i], .job-summary img[src*="ic-offline" i]'
                  );
                  for (const img of invalidImgs) {
                    if (!isVis(img)) continue;
                    const rect = img.getBoundingClientRect();
                    if (rect.width > 0 && rect.height > 0 && img.complete && img.naturalWidth > 0) {
                      return '__ZHILIAN_INVALID_DOM__';
                    }
                  }
                  const hasInvalidSalary = Array.from(document.querySelectorAll('.summary-planes__salary.invalid, .summary-plane__salary.invalid'))
                    .some(isVis);
                  const hasInvalidInfo = Array.from(document.querySelectorAll('.summary-planes__info.invalid, .summary-plane__info.invalid'))
                    .some(isVis);
                  if (hasInvalidSalary && hasInvalidInfo) {
                    return '__ZHILIAN_INVALID_DOM__';
                  }
                  const scopes = '.summary-planes__action, .summary-plane__action, .job-detail-summary__actions, '
                    + '.summary-planes__top, .summary-plane__top, .summary-planes__status, .summary-plane__status, '
                    + '.summary-planes__tip, .summary-plane__tip, .summary-planes, .summary-plane, .job-detail-summary, '
                    + '.job-detail-header, .job-detail-status, .position-status, .job-status, .error-content, .error-box, '
                    + '.not-found, .empty-box, [class*="offline" i], [class*="expired" i], [class*="invalid" i]';
                  const parts = new Set();
                  const collect = (el) => {
                    if (!isVis(el)) return;
                    const t = (el.innerText || '').trim();
                    if (!t || t.length > 260) return;
                    for (const line of t.split(/\\r?\\n/)) {
                      const trimmed = line.trim();
                      if (trimmed && trimmed.length <= 100) parts.add(trimmed);
                    }
                  };
                  for (const el of document.querySelectorAll(scopes)) {
                    collect(el);
                  }
                  if (!parts.size) {
                    for (const el of document.querySelectorAll('main > div, #root > div, #app > div, header, [class*="tip" i], [class*="notice" i]')) {
                      if (el.querySelector(description)) continue;
                      collect(el);
                    }
                  }
                  if (parts.size) return [...parts].join('\\n');
                  const main = document.querySelector('main, #root, #app, body');
                  if (!main || main.querySelector(exclude)) return '';
                  const text = (main.innerText || '').trim();
                  return text.length <= 240 ? text : '';
                }
                """);
            if (scoped == null) return false;
            String scopedText = String.valueOf(scoped);
            return "__ZHILIAN_INVALID_DOM__".equals(scopedText) || isClosedOrPausedJobText(scopedText);
        } catch (Exception ignored) {}
        return false;
    }

    private boolean hasAnyVisibleMatch(Locator locator, int maxInspect) {
        if (locator == null) return false;
        try {
            int count = locator.count();
            if (count <= 0) return false;
            int limit = Math.min(count, Math.max(1, maxInspect));
            for (int i = 0; i < limit; i++) {
                Locator candidate = (i == 0) ? locator.first() : locator.nth(i);
                if (candidate != null && isVisibleSafe(candidate)) {
                    return true;
                }
            }
        } catch (Exception ignored) {}
        return false;
    }

    private static boolean isStillDetailAction(ElementHandle button) {
        return Boolean.TRUE.equals(button.evaluate(
                "(el, selector) => el.isConnected && el.matches(selector) && !el.matches(':disabled, [aria-disabled=true]')",
                DETAIL_ACTION_SELECTOR));
    }

    private boolean hasScopedApplySuccessReceipt(Page targetPage, ElementHandle clickedHandle) {
        try {
            // 1. 最可靠信号：通过稳定 DOM 句柄读取本次被点击的主申请按钮（已投后在现网常从「立即投递」变为「继续沟通 / 已投递 / 已申请」）
            if (clickedHandle != null) {
                try {
                    String txt = clickedHandle.textContent();
                    if (txt != null && (txt.contains("已申请") || txt.contains("已投递") || txt.contains("继续沟通"))) {
                        return true;
                    }
                    String cls = clickedHandle.getAttribute("class");
                    if (cls != null && (cls.contains("--applied") || cls.contains("is-applied") || cls.contains("delivered"))) {
                        return true;
                    }
                } catch (Exception ignored) {}
            }
            // 只认点击过的同一节点变为“继续沟通”。换节点后需明确的投递回执。
            return isAlreadyAppliedButtonVisible(targetPage::locator);
        } catch (Exception ignored) {
            return false;
        }
    }

    private static ElementHandle safeElementHandle(Locator loc) {
        if (loc == null) return null;
        try {
            return loc.elementHandle(new Locator.ElementHandleOptions().setTimeout(1500));
        } catch (Exception ignored) {
            return null;
        }
    }

    private String detectScopedApplyFailure(Page targetPage) {
        try {
            // 严格限定在弹窗 / toast / message / 申请工作流容器中检测失败提示，绝不扫描整页普通 div（避开侧栏常驻「完善简历」提示）
            String containerSel = "[role='dialog'], [role='alert'], [class*='modal'], [class*='dialog'], " +
                    "[class*='toast'], [class*='message'], [class*='notice'], div.a-job-apply-workflow";
            Locator containers = targetPage.locator(containerSel);
            int n = Math.min(containers.count(), 20);
            for (int i = 0; i < n; i++) {
                Locator el = containers.nth(i);
                if (!isVisibleSafe(el)) continue;
                String txt = el.textContent();
                if (txt == null || txt.isBlank()) continue;
                String compact = txt.trim().replaceAll("\\s+", " ");
                if (compact.contains("达到上限")) {
                    isLimit = true;
                    return "智联今日投递次数已达上限";
                }
                if (compact.contains("简历不完整") || compact.contains("完善简历") || compact.contains("无法申请")
                        || compact.contains("该职位已下线") || compact.contains("停止招聘")
                        || compact.contains("暂无法申请") || compact.contains("投递失败") || compact.contains("申请失败")) {
                    return "智联提示未能完成申请：" + (compact.length() > 60 ? compact.substring(0, 60) : compact);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void collectByKeyword(String keyword, String searchUrl, ExecutionMode mode, boolean effectiveAutoDeliver) {
        if (BackgroundReads.active()) {
            if (effectiveAutoDeliver) throw new IllegalStateException("只读巡检禁止自动联系");
            // 独立任务页的卡片可能在 count 与读取之间消失；短定位不应吃满默认 30 秒。
            // 导航、列表渲染和接口等待仍使用各自的完整预算，由平台线程等待。
            BackgroundReads.read(() -> { page.setDefaultTimeout(750); return null; });
            BackgroundReads.searchText(page, searchUrl, this::resetSearchBatch,
                    ZhiLian::matchesSearchResponse, this::acceptSearchBody,
                    () -> collectSearchResults(keyword, searchUrl, mode, effectiveAutoDeliver, true));
        } else {
            collectSearchResults(keyword, searchUrl, mode, effectiveAutoDeliver, false);
        }
    }

    private void collectSearchResults(String keyword, String searchUrl, ExecutionMode mode, boolean effectiveAutoDeliver, boolean loaded) {
        int maxScanForKeyword = mode == ExecutionMode.MONITOR_SCAN
                ? Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorScan(),
                        config.getMonitorMaxScan() != null ? config.getMonitorMaxScan() : ZhilianConfig.DEFAULT_MONITOR_MAX_SCAN))
                : Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullScan(),
                        config.getFullMaxScan() != null ? config.getFullMaxScan() : ZhilianConfig.DEFAULT_FULL_MAX_SCAN));
        int baseMaxPages = mode == ExecutionMode.MONITOR_SCAN ? 5 : 20;
        int maxPages = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                ? Math.max(baseMaxPages, Math.min(500, (maxScanForKeyword + 19) / 20 + 2))
                : baseMaxPages;
        int scannedForKeyword = 0;

        if (!loaded) {
            resetSearchBatch();
        }

        try {
            log.info("开始采集智联关键词: {} (mode={}, maxScan={}, autoDeliver={}, url={})",
                    keyword, mode, maxScanForKeyword, effectiveAutoDeliver, searchUrl);
            if (!loaded) {
                page.navigate(searchUrl, new Page.NavigateOptions().setTimeout(30_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                PlaywrightUtil.sleep(2);
            }

            if (checkAndRecordBlock(page)) {
                log.warn("智联导航搜索页命中{}: {}", hitLoginExpired ? "登录失效" : "安全验证", safeUrl(page));
                return;
            }

            // 清理智联新版首次访问遮罩（im-message-entry-guide__mask），避免拦截点击/滚动
            dismissOverlayGuides(page);

            boolean keywordConfirmed = confirmSearchKeyword(keyword);
            if (checkAndRecordBlock(page)) {
                log.warn("智联关键词搜索命中{}", hitLoginExpired ? "登录失效" : "安全验证");
                return;
            }
            if (!keywordConfirmed) {
                log.warn("未确认智联页面已搜索关键词【{}】，跳过本词", keyword);
                sendProgress("智联未确认已搜索「" + keyword + "」，已跳过", null, null);
                return;
            }
            boolean landedOnModernSplit = safeUrl(page).contains("/jobs/");

            // 等待新版左右分栏卡片（.job-list-panel > .job-card）或旧版卡片（div.joblist-box__item）或空结果态
            String layoutKind = waitForSearchLayoutOrEmpty(12_000);
            if (checkAndRecordBlock(page)) {
                log.warn("智联等待岗位列表期间命中{}: {}", hitLoginExpired ? "登录失效" : "安全验证", safeUrl(page));
                return;
            }
            if ("EMPTY".equals(layoutKind)) {
                log.info("智联关键词【{}】暂无匹配在招岗位", keyword);
                sendProgress("关键词「" + keyword + "」当前无在招岗位", null, null);
                return;
            }
            if ("TIMEOUT".equals(layoutKind)) {
                log.warn("等待智联岗位列表超时（url={}），跳过关键词: {}", safeUrl(page), keyword);
                sendProgress("关键词「" + keyword + "」无岗位列表或加载超时", null, null);
                return;
            }

            if ("MODERN".equals(layoutKind) || landedOnModernSplit) {
                if (isGuestMaskedSearchPage(page)) {
                    hitLoginExpired = true;
                    log.warn("检测到智联搜索页处于未登录脱敏态（薪资隐藏为 **-** 或出现登录门禁），暂停采集以防写入脱敏脏数据");
                    sendProgress("检测到智联登录态已失效，请重新扫码登录后再采集", null, null);
                    return;
                }
                collectModernSplitKeyword(keyword, mode, maxScanForKeyword, effectiveAutoDeliver);
                return;
            }

            // 兼容旧版 /sou/ 翻页布局
            int pageNum = 1;
            while (pageNum <= maxPages && scannedForKeyword < maxScanForKeyword) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                if (isBlocked()) {
                    return;
                }

                sendProgress(String.format("正在采集「%s」第 %d 页（已扫 %d 岗）", keyword, pageNum, scannedCount),
                        pageNum, maxPages);

                int remainingBudget = maxScanForKeyword == Integer.MAX_VALUE
                        ? Integer.MAX_VALUE
                        : Math.max(0, maxScanForKeyword - scannedForKeyword);
                int processed = collectCurrentPage(keyword, remainingBudget, effectiveAutoDeliver);
                if (processed < 0 || isBlocked() || stoppedByUser) {
                    break;
                }
                scannedForKeyword += processed;
                if (scannedForKeyword >= maxScanForKeyword) {
                    log.info("关键词【{}】已达本轮上限 {} 岗，结束翻页", keyword, maxScanForKeyword);
                    break;
                }

                pauseSearch(2000);
                if (checkAndRecordBlock(page)) {
                    break;
                }
                if (BackgroundReads.read(this::isNextDisabled)) {
                    log.info("关键词【{}】已到末页，结束翻页", keyword);
                    break;
                }

                Runnable guard = BackgroundReads.guard();
                if (searchAction(() -> {
                    Locator next = page.locator("a.soupager__btn:has-text(\"下一页\")").first();
                    if (next.count() == 0) return false;
                    guard.run();
                    next.click(new Locator.ClickOptions().setTimeout(1500));
                    return true;
                }, 2000, 2000)) {
                    // 翻页后先检测是否被弹到登录/风控验证页，避免白等卡片超时漏记风控状态
                    if (checkAndRecordBlock(page)) {
                        log.warn("智联翻页后命中{}: {}", hitLoginExpired ? "登录失效" : "安全验证", safeUrl(page));
                        break;
                    }
                    pageNum++;
                } else {
                    break;
                }
            }
        } catch (CancellationException e) {
            throw e;
        } catch (Exception e) {
            log.error("采集智联关键词【{}】出现异常", keyword, e);
        }
    }

    static String searchKeywordFromUrl(String url) {
        if (url == null || url.isBlank()) return null;
        int qIdx = url.indexOf('?');
        if (qIdx < 0 || qIdx + 1 >= url.length()) return null;
        int hashIdx = url.indexOf('#', qIdx + 1);
        String query = hashIdx >= 0 ? url.substring(qIdx + 1, hashIdx) : url.substring(qIdx + 1);
        if (query.isEmpty()) return null;
        for (String param : query.split("&")) {
            if (param.startsWith("kw=")) {
                String rawVal = param.substring(3);
                try {
                    return URLDecoder.decode(rawVal, StandardCharsets.UTF_8).trim();
                } catch (IllegalArgumentException ignored) {
                    return rawVal.trim();
                }
            }
        }
        return null;
    }

    private void resetSearchBatch() {
        interceptedJobsById.clear();
        keywordApiBatch.clear();
        keywordApiEndPage = false;
        keywordApiTotalCount = -1;
    }

    private void pauseSearch(int millis) {
        if (BackgroundReads.active()) BackgroundReads.pause(page, millis);
        else PlaywrightUtil.sleepMs(millis);
    }

    /** 监听只包围本次动作。不能把上一关键词的迟到响应追加到当前批次。 */
    private boolean searchAction(Supplier<Boolean> action, int minimumPause, int waitMillis) {
        if (!BackgroundReads.active()) {
            if (!action.get()) return false;
            PlaywrightUtil.sleepMs(minimumPause);
            return true;
        }
        long started = System.nanoTime();
        boolean acted = BackgroundReads.clickText(page, action, ZhiLian::matchesSearchResponse, this::acceptSearchBody, waitMillis);
        // 接口先于列表渲染时保留原来的最短停顿。
        int remaining = minimumPause
                - (int) TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        if (acted && remaining > 0) BackgroundReads.pause(page, remaining);
        return acted;
    }

    private boolean confirmSearchKeyword(String keyword) {
        String expected = keyword.trim();
        if (expected.equalsIgnoreCase(searchKeywordFromUrl(safeUrl(page)))) return true;
        String previousCard = BackgroundReads.read(this::firstSearchCardText);
        try {
            resetSearchBatch();
            boolean shared = BackgroundReads.active();
            Runnable guard = BackgroundReads.guard();
            if (!searchAction(() -> {
                Locator input = findKeywordInput();
                if (input == null) return false;
                if (shared) {
                    guard.run();
                    input.fill(expected, new Locator.FillOptions().setTimeout(1200));
                    guard.run();
                    input.press("Enter", new Locator.PressOptions().setTimeout(1200));
                } else {
                    input.fill(expected);
                    input.press("Enter");
                }
                return true;
            }, 2000, 2000)) return false;
            String actual = searchKeywordFromUrl(safeUrl(page));
            if (actual != null) return expected.equalsIgnoreCase(actual);
            return BackgroundReads.read(() -> {
                Locator currentInput = findKeywordInput();
                String currentCard = firstSearchCardText();
                if (currentInput == null) return false;
                String value = shared ? currentInput.inputValue(new Locator.InputValueOptions().setTimeout(500))
                        : currentInput.inputValue();
                return expected.equalsIgnoreCase(safeStr(value).trim()) && !currentCard.isBlank() && !currentCard.equals(previousCard);
            });
        } catch (CancellationException e) {
            throw e;
        } catch (Exception e) {
            log.debug("智联搜索框提交失败: {}", e.getMessage());
            return false;
        }
    }

    private String firstSearchCardText() {
        try {
            Locator card = page.locator(MODERN_CARD_SELECTOR + ", " + LEGACY_CARD_SELECTOR).first();
            return card.count() > 0 ? safeStr(card.textContent(new Locator.TextContentOptions().setTimeout(500))).trim() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    /**
     * 采集智联 2026 新版左右分栏搜索页（/jobs/）：
     * - 第 1 页优先提取 SSR 注入的 window.__INITIAL_STATE__.positionList（天然内嵌完整 jobDetailData，零点击拿全 JD 与经纬度）；
     * - 后续页通过窗口平滑滚动触发 POST /c/i/search/positions 拦截流式增量入库；
     * - 仅对少数缺失内嵌 JD 的记录按预算轻量回补详情页。
     */
    private void collectModernSplitKeyword(
            String keyword,
            ExecutionMode mode,
            int maxScanForKeyword,
            boolean effectiveAutoDeliver
    ) {
        int baseScrollRounds = mode == ExecutionMode.MONITOR_SCAN ? 5 : 25;
        int maxScrollRounds = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                ? Math.max(baseScrollRounds, Math.min(500, (maxScanForKeyword + 14) / 15 + 3))
                : baseScrollRounds;
        int cooldownHours = config.getMonitorDetailCooldownHours() != null
                ? config.getMonitorDetailCooldownHours() : ZhilianConfig.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
        LocalDateTime cooldownCutoff = LocalDateTime.now().minusHours(Math.max(1, cooldownHours));
        Set<String> starredWatchKeys = loadStarredWatchKeys();

        // 1. 提取第 1 页 SSR 完整岗位列表（内嵌 jobDetailData）
        List<ZhilianJobDataEntity> ssrBatch = extractSsrPositionList(page);
        if (!ssrBatch.isEmpty()) {
            log.info("智联新版搜索页 SSR 提取到 {} 条岗位元数据（关键词={}）", ssrBatch.size(), keyword);
            for (ZhilianJobDataEntity item : ssrBatch) {
                if (item.getJobId() != null && !item.getJobId().isBlank()) {
                    interceptedJobsById.put(item.getJobId(), item);
                }
            }
        }

        Set<String> processedKeys = new LinkedHashSet<>();
        List<ZhilianJobDataEntity> detailCandidates = new ArrayList<>();
        int scannedForKeyword = 0;
        int scrollRound = 0;
        int noGrowthStreak = 0;
        int domSupplementFrom = -1;

        while (scannedForKeyword < maxScanForKeyword) {
            if (shouldStop()) {
                stoppedByUser = true;
                return;
            }
            if (isBlocked() || checkAndRecordBlock(page)) {
                return;
            }

            // 汇总当前可用候选（SSR 首屏 + 滚动拦截的 search/positions；若两者都为空则兜底读 DOM .job-card）
            List<ZhilianJobDataEntity> pool = new ArrayList<>();
            if (!ssrBatch.isEmpty()) {
                pool.addAll(ssrBatch);
            }
            if (!keywordApiBatch.isEmpty()) {
                pool.addAll(keywordApiBatch);
            }
            if (pool.isEmpty()) {
                pool.addAll(extractModernCardEntitiesFromDom(page, 0));
            } else if (domSupplementFrom >= 0) {
                pool.addAll(extractModernCardEntitiesFromDom(page, domSupplementFrom));
            }
            domSupplementFrom = -1;

            int newlyProcessedInPass = 0;
            for (int idx = 0; idx < pool.size() && scannedForKeyword < maxScanForKeyword; idx++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                ZhilianJobDataEntity entity = pool.get(idx);
                if (entity == null) continue;
                String dedupeKey = modernDedupeKey(entity);
                if (dedupeKey.isBlank() || !processedKeys.add(dedupeKey)) {
                    continue;
                }

                if (entity.getJobId() != null) {
                    ZhilianJobDataEntity apiInfo = interceptedJobsById.get(entity.getJobId());
                    if (apiInfo != null && apiInfo != entity) {
                        mergeEnrichedFields(entity, apiInfo);
                    }
                }
                if (activeTrackId != null && activeTrackId > 0) {
                    entity.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                            entity.getTrackIdsJson(), activeTrackId));
                }
                applyActiveSourceFields(entity);

                BackgroundReads.checkActive();
                ZhilianService.UpsertObservationResult res =
                        zhilianService.upsertObservedJob(entity, keyword, initialBaselineRun);
                if (res == null || res.entity() == null) continue;

                scannedCount++;
                scannedForKeyword++;
                newlyProcessedInPass++;

                ZhilianJobDataEntity saved = res.entity();
                boolean ignoredOrClosed = Integer.valueOf(1).equals(saved.getUserIgnored())
                        || Integer.valueOf(1).equals(saved.getUserArchived())
                        || "CLOSED_CONFIRMED".equalsIgnoreCase(saved.getObservationStatus());

                if (res.isNew()) {
                    newJobCount++;
                    if (saved.getId() != null) {
                        newJobIds.add(saved.getId());
                    }
                } else {
                    listRefreshedCount++;
                    if (res.salaryChanged()) {
                        changeDetectedCount++;
                    }
                }

                // 缺 JD 岗位，或已星标/收藏且冷却到期的未投递老岗，加入详情复扫队列（受单轮与日配额严格保护）
                if (isEligibleForZhilianDetail(saved, res.isNew(), ignoredOrClosed, cooldownCutoff, starredWatchKeys)) {
                    detailCandidates.add(saved);
                }

                // 仅当双保险明确允许自动投递时，才在右侧详情面板执行投递（前置校验全局黑名单与当前方向硬红线）
                if (effectiveAutoDeliver && !ignoredOrClosed && !"已投递".equals(saved.getDeliveryStatus()) && !isLimit) {
                    List<String> blockReasons = evaluateAutoDeliverBlockReasons(saved);
                    if (!blockReasons.isEmpty()) {
                        log.info("智联新版分栏自动投递跳过（{}）：{} - {} (jobId={})",
                                String.join("；", blockReasons), saved.getCompanyName(), saved.getJobTitle(), saved.getJobId());
                    } else {
                        tryDeliverOnModernSplitPane(saved);
                        if (isBlocked() || stoppedByUser || isLimit) {
                            return;
                        }
                    }
                }
            }

            sendProgress(String.format("正在采集「%s」第 %d 批（本词 %d/%d，总扫 %d 岗）",
                    keyword, scrollRound + 1, scannedForKeyword,
                    maxScanForKeyword == Integer.MAX_VALUE ? Math.max(scannedForKeyword, pool.size()) : maxScanForKeyword,
                    scannedCount),
                    scrollRound + 1, Math.max(1, maxScrollRounds));

            if (scannedForKeyword >= maxScanForKeyword) {
                log.info("智联关键词【{}】已达本轮上限 {} 岗，结束滚动", keyword, maxScanForKeyword);
                break;
            }
            if (keywordApiEndPage) {
                log.info("智联关键词【{}】已到达末页（isEndPage=1），共扫 {} 岗", keyword, scannedForKeyword);
                break;
            }
            if (scrollRound >= maxScrollRounds) {
                log.info("智联关键词【{}】已达最大滚动轮次 {}，结束本词采集", keyword, maxScrollRounds);
                break;
            }

            // 触发下一批无限滚动加载
            int prevApiSize = keywordApiBatch.size();
            int prevCardCount = safeLocatorCount(page, MODERN_CARD_SELECTOR);
            dismissOverlayGuides(page);
            try {
                if (BackgroundReads.active()) {
                    searchAction(() -> {
                        page.evaluate("() => window.scrollTo(0, document.documentElement.scrollHeight)");
                        return true;
                    }, 500, 4500);
                } else {
                    page.evaluate("() => window.scrollTo(0, document.documentElement.scrollHeight)");
                }
            } catch (CancellationException e) {
                throw e;
            } catch (Exception ignored) {}

            boolean grew = false;
            for (int w = 0; w < (BackgroundReads.active() ? 1 : 9); w++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                if (!BackgroundReads.active()) PlaywrightUtil.sleepMs(500);
                if (keywordApiBatch.size() > prevApiSize
                        || safeLocatorCount(page, MODERN_CARD_SELECTOR) > prevCardCount
                        || keywordApiEndPage) {
                    grew = true;
                    break;
                }
            }
            scrollRound++;
            if (keywordApiBatch.size() == prevApiSize && safeLocatorCount(page, MODERN_CARD_SELECTOR) > prevCardCount) {
                domSupplementFrom = prevCardCount;
            }

            if (checkAndRecordBlock(page)) {
                log.warn("智联滚动加载期间触发{}: {}", hitLoginExpired ? "登录态失效" : "安全验证", safeUrl(page));
                return;
            }
            if (isGuestMaskedSearchPage(page)) {
                hitLoginExpired = true;
                log.warn("智联滚动加载期间进入未登录脱敏态: {}", safeUrl(page));
                return;
            }
            if (!grew && newlyProcessedInPass == 0) {
                noGrowthStreak++;
                if (noGrowthStreak >= 2) {
                    log.info("智联关键词【{}】连续 {} 轮滚动无新增岗位，判定已加载完毕（本词共扫 {} 岗）",
                            keyword, noGrowthStreak, scannedForKeyword);
                    break;
                }
            } else {
                noGrowthStreak = 0;
            }
        }

        // 仅回补少数缺失内嵌 JD 的记录
        if (!detailCandidates.isEmpty() && !isBlocked() && !stoppedByUser) {
            fetchDetailsWithinBudget(detailCandidates);
        }
    }

    private void tryDeliverOnModernSplitPane(ZhilianJobDataEntity saved) {
        if (saved == null || page == null) return;
        int dailyCap = config.getDailyDeliverLimit() != null
                ? config.getDailyDeliverLimit()
                : ZhilianConfig.DEFAULT_DAILY_DELIVER_LIMIT;
        ElementHandle cardHandle = null;
        ElementHandle clickedHandle = null;
        boolean clickStarted = false;
        try {
            dismissOverlayGuides(page);
            if (hasResumePicker(page)) { stoppedByUser = true; return; }
            Locator card = findModernCardForJob(saved);
            cardHandle = card != null ? safeElementHandle(card) : null;
            if (cardHandle == null) {
                log.info("智联新版分栏自动投递跳过（列表未定位到唯一卡片）：{} - {} (jobId={})",
                        saved.getCompanyName(), saved.getJobTitle(), saved.getJobId());
                return;
            }
            cardHandle.scrollIntoViewIfNeeded(new ElementHandle.ScrollIntoViewIfNeededOptions().setTimeout(8_000));
            if (shouldStop()) { stoppedByUser = true; return; }
            cardHandle.click(new ElementHandle.ClickOptions().setTimeout(8_000));
            PlaywrightUtil.sleep(1);

            Locator panel = waitForMatchingModernDetail(saved);
            if (panel == null) {
                if (!stoppedByUser && !isBlocked()) {
                    log.info("智联新版分栏自动投递跳过（右侧详情面板未匹配目标岗位）：{} - {} (jobId={})",
                            saved.getCompanyName(), saved.getJobTitle(), saved.getJobId());
                }
                return;
            }
            if (isAlreadyAppliedButtonVisible(panel::locator)) {
                if (saved.getId() != null) zhilianService.syncAlreadyDeliveredById(saved.getId());
                return;
            }
            Locator applyBtn = findDetailApplyButton(panel::locator);
            if (applyBtn == null) {
                if (hasSummaryContinueChatAction(panel::locator)) {
                    log.info("智联新版分栏自动投递跳过（主操作区仅显示「继续沟通」）：{} - {} (jobId={})",
                            saved.getCompanyName(), saved.getJobTitle(), saved.getJobId());
                } else {
                    log.info("智联新版分栏自动投递跳过（右侧详情面板未找到「立即投递」按钮）：{} - {} (jobId={})",
                            saved.getCompanyName(), saved.getJobTitle(), saved.getJobId());
                }
                return;
            }

            clickedHandle = safeElementHandle(applyBtn);
            if (clickedHandle == null) return;
            ApplicationPopup popup = new ApplicationPopup();
            AtomicBoolean navigated = new AtomicBoolean();
            Consumer<com.microsoft.playwright.Frame> onNavigation = frame -> {
                if (frame == page.mainFrame()) navigated.set(true);
            };
            BooleanSupplier sameJob = () -> !navigated.get() && matchesModernDetail(panel, saved);
            page.onFrameNavigated(onNavigation);
            ApplyOutcome outcome;
            try {
                clickedHandle.scrollIntoViewIfNeeded(new ElementHandle.ScrollIntoViewIfNeededOptions().setTimeout(8_000));
                if (shouldStop()) { stoppedByUser = true; return; }
                if (!sameJob.getAsBoolean() || hasResumePicker(page)) return;
                if (!isStillDetailAction(clickedHandle) || !isExplicitApplyButtonText(clickedHandle.textContent())) return;
                List<String> lateBlocks = recheckAutoDeliverBlocksBeforeClick(saved);
                if (!lateBlocks.isEmpty()) {
                    log.info("智联新版分栏自动投递临门跳过（{}）：{} - {} (jobId={})",
                            String.join("；", lateBlocks), saved.getCompanyName(), saved.getJobTitle(), saved.getJobId());
                    return;
                }
                boolean receiptAbsentBeforeClick = resumeSentReceiptMatches(page, false);
                if (!zhilianService.reserveDeliverAttempt(dailyCap)) {
                    isLimit = true;
                    log.info("智联自动投递尝试已达今日自定义上限 {}", dailyCap);
                    return;
                }
                if (shouldStop()) { stoppedByUser = true; return; }
                if (!sameJob.getAsBoolean()) return;
                List<String> finalBlocks = recheckAutoDeliverBlocksBeforeClick(saved);
                if (!finalBlocks.isEmpty()) {
                    log.info("智联新版分栏自动投递点击前跳过（{}）：{} - {} (jobId={})",
                            String.join("；", finalBlocks), saved.getCompanyName(), saved.getJobTitle(), saved.getJobId());
                    return;
                }
                if (DeliveryAttempt.submissionFrozen()) { stoppedByUser = true; return; }
                page.onPopup(popup);
                clickStarted = true;
                clickedHandle.click(new ElementHandle.ClickOptions().setTimeout(10_000));
                outcome = awaitApplyReceipt(clickedHandle, popup,
                        receiptAbsentBeforeClick, sameJob);
            } finally {
                page.offFrameNavigated(onNavigation);
                try { page.offPopup(popup); } catch (Exception ignored) {}
            }

            if (isBlocked() || isLimit) return;
            if (outcome.state() == ApplyState.UNCONFIRMED || !sameJob.getAsBoolean()) {
                stoppedByUser = true;
                recordZhilianApplyDiag(page, saved, "UNCONFIRMED", DeliveryBlock.NONE);
                return;
            }
            if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                dismissGreetingModalIfVisible(page);
                if (saved.getId() != null) zhilianService.markDeliveredById(saved.getId());
                else if (!isBlank(saved.getJobId())) zhilianService.markDeliveredByJobId(saved.getJobId());
                deliveredCount++;
            } else {
                log.info("智联新版分栏自动投递未确认成功（state={}，跳过标记已投）：{} - {}，原因：{}",
                        outcome.state(), saved.getCompanyName(), saved.getJobTitle(), outcome.message());
            }
        } catch (Exception e) {
            if (clickStarted) stoppedByUser = true;
            log.warn("智联新版分栏自动投递点击失败，跳过岗位 {}: {}", saved.getJobTitle(), e.getMessage());
        } finally {
            if (clickedHandle != null) {
                try { clickedHandle.dispose(); } catch (Exception ignored) {}
            }
            if (cardHandle != null) {
                try { cardHandle.dispose(); } catch (Exception ignored) {}
            }
        }
    }

    Locator findModernCardForJob(ZhilianJobDataEntity saved) {
        String expectedId = safeStr(saved.getJobId()).trim();
        if (expectedId.matches("[A-Za-z0-9_-]+")) {
            List<String> selectors = new ArrayList<>();
            for (String attr : MODERN_JOB_ID_ATTRIBUTES) {
                selectors.add(MODERN_CARD_SELECTOR + "[" + attr + "='" + expectedId + "']:visible");
            }
            selectors.add(MODERN_CARD_SELECTOR + ":visible:has(a[href*='/" + expectedId + ".htm'])");
            Locator keyed = page.locator(String.join(", ", selectors)).first();
            if (keyed.count() > 0) {
                ModernJobIdentity identity = readModernJobIdentity(keyed, keyed);
                return expectedId.equalsIgnoreCase(identity.id()) ? keyed : null;
            }
        }

        Locator matched = findUniqueModernCardByText(saved);
        if (matched == null || !isVisibleSafe(matched)) return null;
        ModernJobIdentity identity = readModernJobIdentity(matched, matched);
        return !identity.conflicting() && identity.id() == null ? matched : null;
    }

    private Locator waitForMatchingModernDetail(ZhilianJobDataEntity saved) {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        for (int poll = 0; poll < 12; poll++) {
            if (shouldStop()) {
                stoppedByUser = true;
                return null;
            }
            if (checkAndRecordBlock(page)) {
                return null;
            }
            Locator panel = page.locator(".job-detail-panel:visible");
            if (panel.count() == 1 && matchesModernDetail(panel, saved)) {
                return panel;
            }
            if (poll + 1 >= 12 || System.nanoTime() >= deadline) {
                break;
            }
            pumpPlaywrightBriefly(page, 250);
        }
        return null;
    }

    private Locator findUniqueModernCardByText(ZhilianJobDataEntity saved) {
        if (isBlank(saved.getJobTitle()) || isBlank(saved.getCompanyName())) return null;
        Locator cards = page.locator(MODERN_CARD_SELECTOR);
        Locator matched = null;
        for (int i = 0, count = cards.count(); i < count; i++) {
            Locator card = cards.nth(i);
            if (!matchesModernJobText(card, saved, MODERN_CARD_TITLE_SELECTORS, MODERN_CARD_COMPANY_SELECTORS)) continue;
            if (matched != null) return null;
            matched = card;
        }
        return matched;
    }

    boolean matchesModernDetail(Locator panel, ZhilianJobDataEntity saved) {
        if (panel.count() != 1 || "true".equalsIgnoreCase(panel.getAttribute("aria-busy"))) return false;
        String expectedId = safeStr(saved.getJobId()).trim();
        Locator summary = panel.locator(".job-detail-summary").first();
        Locator details = summary.count() > 0 ? summary : panel;
        ModernJobIdentity identity = readModernDetailIdentity(panel, details);
        if (identity.conflicting()) return false;
        if (identity.id() != null && !expectedId.isEmpty()) return expectedId.equalsIgnoreCase(identity.id());
        return matchesModernJobText(panel, saved, MODERN_DETAIL_TITLE_SELECTORS, MODERN_DETAIL_COMPANY_SELECTORS)
                && findUniqueModernCardByText(saved) != null;
    }

    private boolean matchesModernJobText(Locator parent, ZhilianJobDataEntity job,
                                         String[] titleSelectors, String[] companySelectors) {
        if (isBlank(job.getJobTitle()) || isBlank(job.getCompanyName())) return false;
        String expectedTitle = normalizeInlineText(job.getJobTitle());
        String expectedCompany = normalizeInlineText(job.getCompanyName());
        String actualTitle = normalizeInlineText(firstNonBlankText(parent, titleSelectors));
        String actualCompany = normalizeInlineText(firstNonBlankText(parent, companySelectors));
        return expectedTitle.equals(actualTitle) && expectedCompany.equals(actualCompany);
    }

    private static String normalizeInlineText(String raw) {
        if (raw == null) return "";
        return raw.replace('\u00a0', ' ').trim().replaceAll("\\s+", " ");
    }

    private record ModernJobIdentity(String id, String link, boolean conflicting) {}

    private ModernJobIdentity readModernJobIdentity(Locator container, Locator details) {
        return readModernIdentityInternal(container, details, false);
    }

    private ModernJobIdentity readModernDetailIdentity(Locator panel, Locator details) {
        return readModernIdentityInternal(panel, details, true);
    }

    private ModernJobIdentity readModernIdentityInternal(Locator container, Locator details, boolean scanPanelLinksExcludingOtherJobs) {
        String[] state = new String[2]; // [0]=id, [1]=link
        for (Locator source : container == details ? List.of(container) : List.of(container, details)) {
            for (String attr : MODERN_JOB_ID_ATTRIBUTES) {
                String candidate = safeStr(source.getAttribute(attr)).trim();
                if (!candidate.matches("[A-Za-z0-9_-]+")) continue;
                if (state[0] != null && !state[0].equalsIgnoreCase(candidate)) {
                    return new ModernJobIdentity(null, null, true);
                }
                state[0] = candidate;
            }
        }
        if (scanPanelLinksExcludingOtherJobs) {
            // 既兼容摘要区内的岗位链接，也扫描整个右栏（排除推荐/相似/侧栏/左卡）以识别 2026 现网唯一链接 a.job-detail-view-more
            if (details != container && !mergeJobLinks(details.locator(MODERN_JOB_LINK_SELECTOR), state)) {
                return new ModernJobIdentity(null, null, true);
            }
            if (!mergeJobLinks(container.locator(MODERN_DETAIL_LINK_SELECTOR), state)) {
                return new ModernJobIdentity(null, null, true);
            }
        } else {
            if (!mergeJobLinks(details.locator(MODERN_JOB_LINK_SELECTOR), state)) {
                return new ModernJobIdentity(null, null, true);
            }
        }
        if (state[1] == null && state[0] != null) {
            String canonical = com.zeqi.application.scoring.platform.ZhilianJobKey.canonicalDetailUrl(state[0]);
            if (canonical != null) {
                state[1] = canonical;
            }
        }
        return new ModernJobIdentity(state[0], state[1], false);
    }

    private boolean mergeJobLinks(Locator links, String[] state) {
        if (links == null) return true;
        int rawCount = links.count();
        if (rawCount > 200) return false; // 异常海量链接节点直接 fail-closed 拒认，避免截断遗漏冲突
        for (int i = 0; i < rawCount; i++) {
            String href = links.nth(i).getAttribute("href");
            if (isBlank(href)) continue;
            try {
                URI uri = URI.create(JOBS_SPLIT_URL).resolve(href);
                String host = safeStr(uri.getHost()).toLowerCase(Locale.ROOT);
                if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) continue;
                if (!(host.equals("zhaopin.com") || host.endsWith(".zhaopin.com"))) continue;
                String linkedId = extractJobIdFromLinkStatic(uri.getPath());
                if (linkedId == null || !linkedId.matches("[A-Za-z0-9_-]+")) continue;
                if (state[0] != null && !state[0].equalsIgnoreCase(linkedId)) return false;
                state[0] = linkedId;
                if (state[1] == null) state[1] = uri.toString();
            } catch (IllegalArgumentException ignored) {
            }
        }
        return true;
    }

    private String waitForSearchLayoutOrEmpty(long timeoutMs) {
        long deadline = System.currentTimeMillis() + Math.max(2_000L, timeoutMs);
        while (System.currentTimeMillis() < deadline) {
            if (shouldStop()) {
                stoppedByUser = true;
                return "EMPTY";
            }
            if (isSecurityOrLoginPage(page)) {
                return "TIMEOUT";
            }
            if (safeLocatorCount(page, MODERN_CARD_SELECTOR) > 0) {
                return "MODERN";
            }
            if (safeLocatorCount(page, LEGACY_CARD_SELECTOR) > 0) {
                return "LEGACY";
            }
            // 检查新版 SSR 状态是否明确返回空列表
            try {
                Object state = BackgroundReads.read(() -> page.evaluate("""
                    () => {
                      const st = window.__INITIAL_STATE__;
                      if (st && Array.isArray(st.positionList)) {
                        if (st.positionList.length > 0) return 'SSR_HAS_ITEMS';
                        if (st.loadingStatus === 'loaded' || st.loadingStatus === 'empty' || st.listEmptyReason) return 'SSR_EMPTY';
                      }
                      const body = document.body?.innerText || '';
                      if (body.includes('暂未找到符合你要求的职位') || body.includes('换个关键词试试')) return 'DOM_EMPTY';
                      return '';
                    }
                """));
                String s = state != null ? String.valueOf(state) : "";
                if ("SSR_HAS_ITEMS".equals(s)) return "MODERN";
                if ("SSR_EMPTY".equals(s) || "DOM_EMPTY".equals(s)) return "EMPTY";
            } catch (Exception ignored) {}
            pauseSearch(400);
        }
        return "TIMEOUT";
    }

    private List<ZhilianJobDataEntity> extractSsrPositionList(Page targetPage) {
        if (targetPage == null) return Collections.emptyList();
        try {
            Object raw = BackgroundReads.read(() -> targetPage.evaluate("""
                () => {
                  try {
                    const st = window.__INITIAL_STATE__;
                    if (!st || !Array.isArray(st.positionList) || st.positionList.length === 0) return '';
                    return JSON.stringify({
                      data: {
                        list: st.positionList,
                        count: st.positionCount || st.positionList.length,
                        isEndPage: st.hasMore === false ? 1 : 0
                      }
                    });
                  } catch (e) {
                    return '';
                  }
                }
            """));
            String json = raw != null ? String.valueOf(raw) : "";
            if (json.isBlank()) return Collections.emptyList();
            JsonNode root = OBJECT_MAPPER.readTree(json);
            JsonNode data = root.path("data");
            if (data.path("isEndPage").asInt(0) == 1) {
                keywordApiEndPage = true;
            }
            if (data.path("count").isNumber()) {
                keywordApiTotalCount = data.path("count").asInt(-1);
            }
            return new ArrayList<>(parseSearchApiJson(json).values());
        } catch (Exception e) {
            log.debug("读取智联 SSR __INITIAL_STATE__ 失败: {}", e.getMessage());
            return Collections.emptyList();
        }
    }

    static String modernDedupeKey(ZhilianJobDataEntity entity) {
        if (!isBlank(entity.getJobId())) return entity.getJobId().trim();
        return safeStr(entity.getCompanyName()).trim() + "|" + safeStr(entity.getJobTitle()).trim()
                + "|" + safeStr(entity.getLocation()).trim();
    }

    private record ModernCard(String title, String salary, String location, String company,
                              List<String> tags, ModernJobIdentity identity) {}

    private List<ZhilianJobDataEntity> extractModernCardEntitiesFromDom(Page targetPage, int startIndex) {
        List<ZhilianJobDataEntity> out = new ArrayList<>();
        if (targetPage == null) return out;
        try {
            int n = safeLocatorCount(targetPage, MODERN_CARD_SELECTOR);
            for (int i = startIndex; i < n; i++) {
                int index = i;
                ModernCard row = BackgroundReads.read(() -> {
                    Locator card = targetPage.locator(MODERN_CARD_SELECTOR).nth(index);
                    return new ModernCard(firstNonBlankText(card, MODERN_CARD_TITLE_SELECTORS).trim(),
                            safeGetText(card, ".job-card__salary").trim(),
                            safeGetText(card, ".job-card__location").trim(),
                            firstNonBlankText(card, MODERN_CARD_COMPANY_SELECTORS).trim(),
                            collectTexts(card, ".job-card__skill-tags .job-card__skill-tag"),
                            readModernJobIdentity(card, card));
                });
                if (row.title().isEmpty() || row.identity().conflicting()) continue;
                String location = row.location().replaceAll("\\s+", "·");
                List<String> tags = row.tags();
                String degree = null;
                String experience = null;
                List<String> skillLabels = new ArrayList<>();
                for (String t : tags) {
                    if (degree == null && (t.contains("学历") || t.contains("本科") || t.contains("大专")
                            || t.contains("硕士") || t.contains("博士") || t.contains("高中") || t.contains("中专"))) {
                        degree = t;
                    } else if (experience == null && (t.contains("经验") || t.contains("年") || t.contains("应届") || t.contains("在校"))) {
                        experience = t;
                    } else {
                        skillLabels.add(t);
                    }
                }
                ZhilianJobDataEntity entity = new ZhilianJobDataEntity();
                entity.setJobId(row.identity().id());
                entity.setJobLink(row.identity().link());
                entity.setJobTitle(row.title());
                entity.setSalary(row.salary());
                entity.setLocation(location);
                entity.setBusinessDistrict(extractDistrictFromLocation(location));
                entity.setCompanyName(row.company());
                entity.setDegree(degree);
                entity.setExperience(experience);
                String labelsJson = toJsonArray(skillLabels);
                if (!isBlank(labelsJson)) entity.setJobLabels(labelsJson);
                entity.setDeliveryStatus("未投递");
                out.add(entity);
            }
        } catch (Exception e) {
            log.debug("DOM 兜底提取智联新版卡片失败: {}", e.getMessage());
        }
        return out;
    }

    private void dismissOverlayGuides(Page targetPage) {
        if (targetPage == null) return;
        try {
            BackgroundReads.read(() -> targetPage.evaluate("""
                () => {
                  document.querySelectorAll('.im-message-entry-guide, .im-message-entry-guide__mask').forEach(el => {
                    try { el.remove(); } catch (e) {}
                  });
                }
            """));
        } catch (Exception ignored) {}
    }

    private boolean isGuestMaskedSearchPage(Page targetPage) {
        if (targetPage == null) return false;
        try {
            Object res = BackgroundReads.read(() -> targetPage.evaluate("""
                () => {
                  if (document.querySelector('.job-list-login-gate__card, .job-detail-login-gate')) return true;
                  const allMasked = (values) => {
                    const salaries = values.filter(s => typeof s === 'string' && s.trim());
                    return salaries.length > 0 && salaries.every(s => s.includes('**') || s.includes('登录'));
                  };
                  const cardSalaries = [...document.querySelectorAll('.job-card__salary')].slice(0, 5).map(e => e.textContent);
                  const ssr = window.__INITIAL_STATE__?.positionList;
                  const ssrSalaries = Array.isArray(ssr) ? ssr.slice(0, 5).map(item => [
                    item?.salary60, item?.salaryReal, item?.salary,
                    item?.jobDetailData?.position?.base?.salary,
                    item?.jobDetailData?.position?.base?.salaryReal,
                  ].find(s => typeof s === 'string' && s.trim())) : [];
                  return allMasked(cardSalaries) || allMasked(ssrSalaries);
                }
            """));
            return Boolean.TRUE.equals(res);
        } catch (Exception ignored) {
            return false;
        }
    }

    private int safeLocatorCount(Page targetPage, String selector) {
        try {
            return targetPage != null ? BackgroundReads.read(() -> targetPage.locator(selector).count()) : 0;
        } catch (Exception ignored) {
            return 0;
        }
    }

    /**
     * 采集当前页岗位；仅在双保险确认开启自动投递且未触发风控时，才在每日限额内触发投递。
     */
    private int collectCurrentPage(String keyword, int remainingBudget, boolean effectiveAutoDeliver) {
        try {
            // 先检测风控/登录页，再等待卡片渲染
            if (checkAndRecordBlock(page)) {
                return -1;
            }
            try {
                if (BackgroundReads.active()) {
                    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
                    while (safeLocatorCount(page, LEGACY_CARD_SELECTOR) == 0) {
                        if (checkAndRecordBlock(page) || System.nanoTime() >= deadline) return -1;
                        BackgroundReads.pause(page, 150);
                    }
                } else {
                    page.waitForSelector(LEGACY_CARD_SELECTOR, new Page.WaitForSelectorOptions().setTimeout(12_000));
                }
            } catch (Exception waitEx) {
                checkAndRecordBlock(page);
                throw waitEx;
            }

            if (checkAndRecordBlock(page)) {
                return -1;
            }

            int count = safeLocatorCount(page, LEGACY_CARD_SELECTOR);
            int limitCount = Math.min(count, remainingBudget);
            log.info("智联当前页检测到 {} 岗，本轮处理 {} 岗", count, limitCount);

            int cooldownHours = config.getMonitorDetailCooldownHours() != null
                    ? config.getMonitorDetailCooldownHours() : ZhilianConfig.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
            LocalDateTime cooldownCutoff = LocalDateTime.now().minusHours(Math.max(1, cooldownHours));
            Set<String> starredWatchKeys = loadStarredWatchKeys();

            List<PageJob> pageJobs = new ArrayList<>();
            List<ZhilianJobDataEntity> detailCandidates = new ArrayList<>();

            for (int i = 0; i < limitCount; i++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return -1;
                }

                int index = i;
                LegacyCard snapshot = BackgroundReads.read(() ->
                        readLegacyCard(page.locator(LEGACY_CARD_SELECTOR).nth(index)));
                ZhilianJobDataEntity entity = extractCardEntity(snapshot);
                if (entity == null) continue;

                if (entity.getJobId() != null) {
                    ZhilianJobDataEntity apiInfo = interceptedJobsById.get(entity.getJobId());
                    if (apiInfo != null) {
                        mergeEnrichedFields(entity, apiInfo);
                    }
                }

                if (activeTrackId != null && activeTrackId > 0) {
                    entity.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                            entity.getTrackIdsJson(), activeTrackId));
                }
                applyActiveSourceFields(entity);
                BackgroundReads.checkActive();
                ZhilianService.UpsertObservationResult res =
                        zhilianService.upsertObservedJob(entity, keyword, initialBaselineRun);
                if (res == null || res.entity() == null) continue;

                scannedCount++;
                ZhilianJobDataEntity saved = res.entity();
                boolean ignoredOrClosed = Integer.valueOf(1).equals(saved.getUserIgnored())
                        || Integer.valueOf(1).equals(saved.getUserArchived())
                        || "CLOSED_CONFIRMED".equalsIgnoreCase(saved.getObservationStatus());

                if (res.isNew()) {
                    newJobCount++;
                    if (saved.getId() != null) {
                        newJobIds.add(saved.getId());
                    }
                } else {
                    listRefreshedCount++;
                    if (res.salaryChanged()) {
                        changeDetectedCount++;
                    }
                }

                // 新岗以及冷却期外缺 JD / 星标收藏优先盯防的活跃老岗，在预算内统一轻量回补详情
                if (isEligibleForZhilianDetail(saved, res.isNew(), ignoredOrClosed, cooldownCutoff, starredWatchKeys)) {
                    detailCandidates.add(saved);
                }

                pageJobs.add(new PageJob(
                        i,
                        saved.getId(),
                        saved.getJobId(),
                        saved.getJobTitle(),
                        saved.getCompanyName(),
                        saved.getDeliveryStatus(),
                        ignoredOrClosed,
                        saved
                ));
            }

            // 低风控受控详情补抓（在独立临时标签页执行），同步回收本轮确认已停招的行 ID 以防旧版列表继续自动投递
            Set<Long> closedThisRound = fetchDetailsWithinBudget(detailCandidates);

            // 若详情补抓期间触发安全验证、登录失效或手动停止，绝不进入当页自动投递
            if (isBlocked() || stoppedByUser) {
                return -1;
            }

            // 仅当双保险确认开启「自动投递」时，才执行列表投递（跳过已投 / 已忽略 / 已归档 / 本轮及历史已停招）
            if (effectiveAutoDeliver) {
                int dailyCap = config.getDailyDeliverLimit() != null
                        ? config.getDailyDeliverLimit()
                        : ZhilianConfig.DEFAULT_DAILY_DELIVER_LIMIT;

                for (PageJob pj : pageJobs) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    if (isBlocked() || checkAndRecordBlock(page)) {
                        return -1;
                    }
                    if ("已投递".equals(pj.deliveryStatus()) || pj.skipAutoDeliver() || isBlank(pj.jobId())
                            || (pj.rowId() != null && closedThisRound.contains(pj.rowId()))) {
                        continue;
                    }
                    ZhilianJobDataEntity latestEntity = pj.rowId() != null && zhilianService != null
                            ? zhilianService.getZhilianJobById(pj.rowId()) : null;
                    if (latestEntity == null) {
                        latestEntity = pj.snapshot();
                    } else if (latestEntity.getJdComplete() == null
                            && pj.snapshot() != null
                            && pj.snapshot().getJdComplete() != null) {
                        latestEntity.setJdComplete(pj.snapshot().getJdComplete());
                    }
                    List<String> blockReasons = evaluateAutoDeliverBlockReasons(latestEntity);
                    if (!blockReasons.isEmpty()) {
                        log.info("智联自动投递跳过（{}）：{} - {} (jobId={})",
                                String.join("；", blockReasons), pj.companyName(), pj.jobTitle(), pj.jobId());
                        continue;
                    }

                    Locator verifiedCard = resolveVerifiedLegacyCardForJob(pj.index(), pj.jobId());
                    ElementHandle cardHandle = safeElementHandle(verifiedCard);
                    if (cardHandle == null) {
                        log.debug("智联旧版列表自动投递前未核对到与 jobId={} 一致的卡片，安全跳过", pj.jobId());
                        continue;
                    }
                    ElementHandle clickedHandle = null;
                    boolean clickStarted = false;
                    try {
                        // 标记已核验卡片节点，避免滚动或列表重排期间按旧下标误点其他岗位
                        String cardToken = UUID.randomUUID().toString();
                        cardHandle.evaluate("(el, token) => el.dataset.zeqiZhilianCard = token", cardToken);
                        Locator currentCard = page.locator("[data-zeqi-zhilian-card='" + cardToken + "']");
                        if (!pj.jobId().equalsIgnoreCase(extractLegacyCardJobId(currentCard))) {
                            continue;
                        }
                        Locator applyBtn = currentCard.locator("button.collect-and-apply__btn").first();
                        if (applyBtn.count() == 0 || !isVisibleSafe(applyBtn)) {
                            continue;
                        }
                        String btnText = safeStr(applyBtn.textContent()).trim();
                        if (isAlreadyAppliedText(btnText)) {
                            if (pj.rowId() != null) {
                                zhilianService.syncAlreadyDeliveredById(pj.rowId());
                            }
                            continue;
                        }
                        if (!isExplicitApplyButtonText(btnText)
                                || applyBtn.getAttribute("disabled") != null
                                || "true".equals(applyBtn.getAttribute("aria-disabled"))) {
                            continue;
                        }

                        clickedHandle = safeElementHandle(applyBtn);
                        if (clickedHandle == null) {
                            continue;
                        }
                        ApplicationPopup popup = new ApplicationPopup();
                        boolean receiptAbsentBeforeClick;
                        try {
                            clickedHandle.scrollIntoViewIfNeeded(new ElementHandle.ScrollIntoViewIfNeededOptions().setTimeout(8_000));
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            if (!pj.jobId().equalsIgnoreCase(extractLegacyCardJobId(currentCard))
                                    || !isExplicitApplyButtonText(clickedHandle.textContent())
                                    || !Boolean.TRUE.equals(clickedHandle.evaluate(
                                            "el => el.isConnected && !el.matches(':disabled, [aria-disabled=true]')"))) {
                                continue;
                            }
                            receiptAbsentBeforeClick = resumeSentReceiptMatches(page, false);
                            List<String> lateBlocks = recheckAutoDeliverBlocksBeforeClick(latestEntity);
                            if (!lateBlocks.isEmpty()) {
                                log.info("智联自动投递临门跳过（{}）：{} - {} (jobId={})",
                                        String.join("；", lateBlocks), pj.companyName(), pj.jobTitle(), pj.jobId());
                                continue;
                            }
                            if (!zhilianService.reserveDeliverAttempt(dailyCap)) {
                                isLimit = true;
                                log.info("智联自动投递尝试已达今日自定义上限 {}", dailyCap);
                                return -1;
                            }
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            if (!pj.jobId().equalsIgnoreCase(extractLegacyCardJobId(currentCard))
                                    || !isExplicitApplyButtonText(clickedHandle.textContent())) {
                                continue;
                            }
                            List<String> finalBlocks = recheckAutoDeliverBlocksBeforeClick(latestEntity);
                            if (!finalBlocks.isEmpty()) {
                                log.info("智联自动投递点击前跳过（{}）：{} - {} (jobId={})",
                                        String.join("；", finalBlocks), pj.companyName(), pj.jobTitle(), pj.jobId());
                                continue;
                            }
                            if (DeliveryAttempt.submissionFrozen()) { stoppedByUser = true; return -1; }
                            page.onPopup(popup);
                            clickStarted = true;
                            clickedHandle.click(new ElementHandle.ClickOptions().setTimeout(10_000));
                            pumpPlaywrightBriefly(page, 1000);
                        } finally {
                            try { page.offPopup(popup); } catch (Exception ignored) {}
                        }

                        boolean sameCardAfterClick = pj.jobId().equalsIgnoreCase(extractLegacyCardJobId(currentCard));
                        if (!popup.opened() && !sameCardAfterClick) {
                            if (checkAndRecordBlock(page)) {
                                return -1;
                            }
                            stoppedByUser = true;
                            log.warn("智联旧版列表点击后目标卡片身份变化，已暂停本轮避免盲投 ({} - {})",
                                    pj.companyName(), pj.jobTitle());
                            return -1;
                        }

                        // 与单岗共用同一三态回执判定：仅在明确确认成功时写入已投并进入漏斗
                        ApplyOutcome outcome = popup.opened()
                                ? inspectApplicationPage(popup.target, System.nanoTime() + TimeUnit.SECONDS.toNanos(4))
                                : evaluateApplyOutcome(page, clickedHandle, receiptAbsentBeforeClick);
                        if (outcome.state() == ApplyState.UNCONFIRMED) {
                            stoppedByUser = true;
                            return -1;
                        }
                        if (isBlocked() || isLimit) {
                            return -1;
                        }
                        if (outcome.state() == ApplyState.CONFIRMED_SUCCESS) {
                            if (pj.rowId() != null) {
                                zhilianService.markDeliveredById(pj.rowId());
                            } else if (pj.jobId() != null && !pj.jobId().isEmpty()) {
                                zhilianService.markDeliveredByJobId(pj.jobId());
                            }
                            deliveredCount++;
                        } else {
                            log.info("智联批量投递未确认成功（state={}，跳过标记已投）：{} - {}，原因：{}",
                                    outcome.state(), pj.companyName(), pj.jobTitle(), outcome.message());
                        }
                    } catch (Exception clickEx) {
                        if (clickStarted) {
                            checkAndRecordBlock(page);
                            stoppedByUser = true;
                            log.warn("智联自动投递点击后出现异常，已暂停本轮避免盲投 ({}): {}", pj.jobTitle(), clickEx.getMessage());
                            return -1;
                        }
                        log.warn("智联自动投递点击失败，跳过岗位 {}: {}", pj.jobTitle(), clickEx.getMessage());
                    } finally {
                        if (clickedHandle != null) {
                            try { clickedHandle.dispose(); } catch (Exception ignored) {}
                        }
                        try { cardHandle.evaluate("el => delete el.dataset.zeqiZhilianCard"); } catch (Exception ignored) {}
                        try { cardHandle.dispose(); } catch (Exception ignored) {}
                    }
                }
            }

            return limitCount;
        } catch (CancellationException e) {
            throw e;
        } catch (Exception e) {
            log.error("采集智联当前页失败", e);
            return -1;
        }
    }

    String extractLegacyCardJobId(Locator card) {
        if (card == null) return null;
        try {
            String found = null;
            for (String attr : MODERN_JOB_ID_ATTRIBUTES) {
                String candidate = safeStr(card.getAttribute(attr)).trim();
                if (!candidate.matches("[A-Za-z0-9_-]+")) continue;
                if (found != null && !found.equalsIgnoreCase(candidate)) return null;
                found = candidate;
            }
            Locator linkLoc = card.locator("a.jobinfo__name");
            if (linkLoc != null && linkLoc.count() > 0) {
                String href = linkLoc.first().getAttribute("href");
                if (!isBlank(href)) {
                    String linkedId = extractJobIdFromLinkStatic(href);
                    if (!isBlank(linkedId)) {
                        if (found != null && !found.equalsIgnoreCase(linkedId)) return null;
                        found = linkedId;
                    }
                }
            }
            return found;
        } catch (Exception ignored) {
            return null;
        }
    }

    Locator resolveVerifiedLegacyCardForJob(int hintIndex, String expectedJobId) {
        if (page == null || isBlank(expectedJobId)) return null;
        try {
            Locator cards = page.locator("div.joblist-box__item");
            int count = cards.count();
            if (count <= 0) return null;
            Locator matched = null;
            if (hintIndex >= 0 && hintIndex < count) {
                Locator hintCard = cards.nth(hintIndex);
                if (expectedJobId.equalsIgnoreCase(extractLegacyCardJobId(hintCard))) {
                    matched = hintCard;
                }
            }
            for (int i = 0; i < count; i++) {
                if (i == hintIndex) continue;
                Locator candidate = cards.nth(i);
                if (expectedJobId.equalsIgnoreCase(extractLegacyCardJobId(candidate))) {
                    if (matched != null) {
                        return null;
                    }
                    matched = candidate;
                }
            }
            return matched;
        } catch (Exception ignored) {
            return null;
        }
    }

    private Set<Long> fetchDetailsWithinBudget(List<ZhilianJobDataEntity> candidates) {
        Set<Long> closedRowIds = new LinkedHashSet<>();
        if (candidates == null || candidates.isEmpty() || page == null) return closedRowIds;
        int dailyCap = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config.getMonitorDailyDetailLimit(), true);
        int rawRoundCap = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? (config.getMonitorDetailClickLimit() != null ? config.getMonitorDetailClickLimit() : ZhilianConfig.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT)
                : (config.getFullDetailClickLimit() != null ? config.getFullDetailClickLimit() : ZhilianConfig.DEFAULT_FULL_DETAIL_CLICK_LIMIT);
        int maxAllowedRound = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorDetailClickLimit()
                : com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullDetailClickLimit();
        int roundCap = Math.max(0, Math.min(rawRoundCap, Math.min(maxAllowedRound, dailyCap)));
        if (roundCap <= 0 || dailyCap <= 0) return closedRowIds;

        for (ZhilianJobDataEntity job : candidates) {
            if (shouldStop() || isBlocked()) break;
            if (detailClickedCount >= roundCap) break;
            if (job.getId() == null || job.getJobLink() == null || job.getJobLink().isBlank()) continue;

            BackgroundReads.checkActive();
            if (!zhilianService.reserveDetailAttempt(dailyCap)) break;
            detailClickedCount++;
            boolean updated = false;
            Page detailPage = null;
            try {
                boolean shared = BackgroundReads.active();
                detailPage = BackgroundReads.read(() -> {
                    Page detail = openWorkPage();
                    try {
                        if (shared) detail.setDefaultTimeout(750);
                        return detail;
                    } catch (RuntimeException e) {
                        detail.close();
                        throw e;
                    }
                });
                if (BackgroundReads.active()) {
                    BackgroundReads.navigate(detailPage, job.getJobLink(), 20);
                    BackgroundReads.pause(detailPage, 2000);
                } else {
                    detailPage.navigate(job.getJobLink(), new Page.NavigateOptions()
                            .setTimeout(20_000)
                            .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                    PlaywrightUtil.sleep(2);
                }

                if (checkAndRecordBlock(detailPage)) {
                    log.warn("智联详情页触发{}，停止本轮详情补抓与自动投递", hitLoginExpired ? "登录失效" : "安全验证");
                    break;
                }
                if (!matchesRequestedJob(detailPage, job)) {
                    log.warn("智联详情页落地 URL 与目标岗位不符，跳过写入 JD 防止串岗 (id={}, jobId={}, landedUrl={})",
                            job.getId(), job.getJobId(), safeUrl(detailPage));
                    continue;
                }
                if (isDetailJobClosedOnPage(detailPage)) {
                    closedRowIds.add(job.getId());
                    if (matchesRequestedJob(detailPage, job)) {
                        BackgroundReads.checkActive();
                        zhilianService.markZhilianJobClosedWithoutTouchingUpdatedAt(job.getId());
                        updated = true;
                        log.info("智联详情页显示已下线/停招，已同步观测态为 CLOSED (id={}, jobId={})",
                                job.getId(), job.getJobId());
                    }
                    continue;
                }

                updated = enrichDetailFromCurrentPage(detailPage, job.getId(), job);
            } catch (CancellationException e) {
                throw e;
            } catch (Exception e) {
                log.debug("补抓智联岗位详情失败 (id={}): {}", job.getId(), e.getMessage());
            } finally {
                if (detailPage != null) {
                    try { BackgroundReads.close(detailPage); } catch (Exception ignored) {}
                }
                BackgroundReads.checkActive();
                if (!updated && !isBlocked()) {
                    try { zhilianService.touchDetailAttempted(job.getId()); } catch (Exception ignored) {}
                }
            }
        }
        return closedRowIds;
    }

    private boolean enrichDetailFromCurrentPage(Page targetPage, Long rowId) {
        return enrichDetailFromCurrentPage(targetPage, rowId, null);
    }

    private boolean enrichDetailFromCurrentPage(Page targetPage, Long rowId, ZhilianJobDataEntity expectedJob) {
        if (targetPage == null || (rowId == null && expectedJob == null)) return false;
        ZhilianDetailDraft stateDraft = extractDetailInitialState(targetPage);

        String jd = firstNonBlankText(targetPage,
                ".describtion-card__detail-content",
                ".job-detail-panel .job-detail-desc__content",
                "div.describtion__detail-content",
                "div.job-detail__content",
                "div.pos-ul",
                "div[class*='describtion']");
        if (isBlank(jd) && stateDraft != null) jd = stateDraft.jobDescription();
        String addr = firstNonBlankText(targetPage,
                ".address-info__bubble",
                ".address-info__content",
                "span.job-address__content-text",
                "div.job-address__content",
                "p.work-addres");
        if (isBlank(addr) && stateDraft != null) addr = stateDraft.companyAddress();
        String intro = firstNonBlankText(targetPage,
                ".company-info__intro",
                "div.company__description",
                "div.company-desc",
                "div[class*='company__intro']");
        if (isBlank(intro) && stateDraft != null) intro = stateDraft.introduce();
        String hrName = firstNonBlankText(targetPage,
                ".publisher-seo__name",
                ".job-detail-publisher__name",
                "h3.manager__detail-name",
                "div.manager__detail-name",
                "span.manager-name");
        String hrTitle = firstNonBlankText(targetPage,
                ".publisher-seo__job-title",
                ".job-detail-publisher__job-title",
                "div.manager__detail-info",
                "span.manager-title");
        LinkedHashSet<String> mergedLabels = new LinkedHashSet<>(collectPageTexts(targetPage,
                ".describtion-card__skills-item, div.describtion__skills-item, span.describtion__skills-item, div.highlights__content-item"));
        if (stateDraft != null && stateDraft.labels() != null) {
            mergedLabels.addAll(stateDraft.labels());
        }
        String labelsJson = toJsonArray(new ArrayList<>(mergedLabels));
        String financingStage = stateDraft != null ? stateDraft.financingStage() : null;
        String industry = stateDraft != null ? stateDraft.industry() : null;
        String companyScale = stateDraft != null ? stateDraft.companyScale() : null;
        String companyNumber = stateDraft != null ? stateDraft.companyNumber() : null;

        if (isBlank(jd) && isBlank(addr) && isBlank(intro) && isBlank(hrName) && isBlank(hrTitle)
                && isBlank(labelsJson) && isBlank(financingStage) && isBlank(industry) && isBlank(companyScale)
                && isBlank(companyNumber)) {
            return false;
        }
        // 提取完成后落库前再次核验目标岗位，防止提取期间页面重定向或异步跳转导致串岗写错 JD
        if (expectedJob != null && !matchesRequestedJob(targetPage, expectedJob)) {
            log.warn("智联详情提取完成但页面已偏离目标岗位，取消写入 JD (id={}, jobId={}, landedUrl={})",
                    rowId, expectedJob.getJobId(), safeUrl(targetPage));
            return false;
        }
        BackgroundReads.checkActive();
        if (expectedJob != null) {
            if (!isBlank(jd)) {
                expectedJob.setJobDescription(jd);
                expectedJob.setJdComplete(1);
            }
            if (!isBlank(addr)) expectedJob.setCompanyAddress(addr);
            if (!isBlank(intro)) expectedJob.setIntroduce(intro);
            if (!isBlank(hrName)) expectedJob.setHrName(hrName);
            if (!isBlank(hrTitle)) expectedJob.setHrTitle(hrTitle);
            if (!isBlank(labelsJson)) expectedJob.setJobLabels(labelsJson);
            if (!isBlank(financingStage)) expectedJob.setFinancingStage(financingStage);
            if (!isBlank(industry)) expectedJob.setIndustry(industry);
            if (!isBlank(companyScale)) expectedJob.setCompanyScale(companyScale);
            if (!isBlank(companyNumber)) expectedJob.setCompanyNumber(companyNumber);
        }
        if (rowId != null && zhilianService != null) {
            zhilianService.updateDetailFields(rowId, jd, addr, intro, hrName, hrTitle, labelsJson, financingStage, industry, companyScale, companyNumber);
        }
        return true;
    }

    public record ZhilianDetailDraft(
            String jobDescription,
            String companyAddress,
            String introduce,
            String financingStage,
            String companyScale,
            String industry,
            List<String> labels,
            String companyNumber
    ) {
        public ZhilianDetailDraft(
                String jobDescription,
                String companyAddress,
                String introduce,
                String financingStage,
                String companyScale,
                String industry,
                List<String> labels
        ) {
            this(jobDescription, companyAddress, introduce, financingStage, companyScale, industry, labels, null);
        }
    }

    private static final Pattern ZHILIAN_INITIAL_STATE_PATTERN = Pattern.compile(
            "__INITIAL_STATE__\\s*=\\s*(\\{.*?\\})\\s*;?\\s*</script>",
            Pattern.DOTALL
    );

    /**
     * 纯静态解析智联详情页 HTML 或 __INITIAL_STATE__ JSON（提取 detailedPosition 职位分类/福利标签与 detailedCompany 融资阶段）。
     */
    public static ZhilianDetailDraft parseDetailInitialState(String htmlOrJson) {
        if (isBlank(htmlOrJson)) return null;
        String json = htmlOrJson.trim();
        if (!json.startsWith("{")) {
            Matcher m = ZHILIAN_INITIAL_STATE_PATTERN.matcher(htmlOrJson);
            if (!m.find()) return null;
            json = m.group(1);
        }
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json);
            JsonNode jobDetail = root.has("jobDetail") ? root.path("jobDetail") : root;
            JsonNode dp = jobDetail.path("detailedPosition");
            JsonNode dc = jobDetail.path("detailedCompany");
            if (!dp.isObject() && !dc.isObject()) return null;

            String jd = firstText(dp, "description");
            String addr = firstText(dp, "workAddress", "address");
            String intro = firstText(dc, "companyDescription");
            String financing = firstText(dc, "financingStageName", "property", "propertyName");
            String scale = firstText(dc, "companySize");
            String industry = firstText(dc, "industryNameLevel");
            String companyNumber = firstText(dc, "companyNumber", "rootCompanyNumber");
            if (isBlank(companyNumber)) {
                companyNumber = firstText(dp, "companyNumber");
            }
            if (isBlank(companyNumber)) {
                List<String> cands = com.zeqi.application.scoring.service.ZhilianCompanyCardFetcher
                        .candidateCompanyNumbers(firstText(dc, "url", "companyUrl"), null, null);
                if (!cands.isEmpty()) companyNumber = cands.getFirst();
            }

            LinkedHashSet<String> labels = new LinkedHashSet<>();
            collectStringArray(dp.path("welfareTags"), labels);
            collectStringArray(dp.path("labels"), labels);
            String workType = firstText(dp, "workType");
            if (!isBlank(workType) && !workType.contains("全职")) labels.add(workType.trim());
            for (String cat : new String[]{ firstText(dp, "subJobTypeLevelName"), firstText(dp, "jobTypeLevelName") }) {
                if (!isBlank(cat) && cat.trim().length() <= 20) labels.add(cat.trim());
            }
            return new ZhilianDetailDraft(jd, addr, intro, financing, scale, industry, new ArrayList<>(labels), companyNumber);
        } catch (Exception e) {
            log.debug("解析智联详情 __INITIAL_STATE__ 失败: {}", e.getMessage());
            return null;
        }
    }

    private ZhilianDetailDraft extractDetailInitialState(Page targetPage) {
        if (targetPage == null) return null;
        try {
            Object raw = BackgroundReads.read(() -> targetPage.evaluate("""
                () => {
                  const jd = window.__INITIAL_STATE__?.jobDetail;
                  if (!jd) return '';
                  return JSON.stringify({ detailedPosition: jd.detailedPosition || {}, detailedCompany: jd.detailedCompany || {} });
                }
                """));
            if (raw instanceof String s && !s.isBlank()) {
                return parseDetailInitialState(s);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private record LegacyCard(String title, String link, String salary, String location, String experience,
                              String degree, String company, List<String> companyTags, List<String> labels, String hr) {}

    private LegacyCard readLegacyCard(Locator card) {
        String jobTitle = safeGetText(card, "a.jobinfo__name").trim();
        String jobLink = null;
        try {
            jobLink = card.locator("a.jobinfo__name").first().getAttribute("href");
        } catch (Exception ignored) {}
        String salary = safeGetText(card, "p.jobinfo__salary").trim();
        String location = safeGetText(card, "div.jobinfo__other-info div.jobinfo__other-info-item > span").trim();
        if (location.isEmpty()) {
            location = safeGetText(card, "div.jobinfo__other-info-item:nth-child(1)").trim();
        }
        String experience = safeGetText(card, "div.jobinfo__other-info-item:nth-child(2)").trim();
        String degree = safeGetText(card, "div.jobinfo__other-info-item:nth-child(3)").trim();
        String companyName = safeGetText(card, "a.companyinfo__name, div.companyinfo__name").trim();

        return new LegacyCard(jobTitle, jobLink, salary, location, experience, degree, companyName,
                collectTexts(card, "div.companyinfo__tag > div, div.companyinfo__tag > span"),
                collectTexts(card, "div.jobinfo__tag > div, div.jobinfo__tag > span"),
                safeGetText(card, "div.companyinfo__staff, div.jobinfo__hr").trim());
    }

    private ZhilianJobDataEntity extractCardEntity(LegacyCard card) {
        String jobLink = card.link();
        if (jobLink != null && jobLink.startsWith("//")) jobLink = "https:" + jobLink;
        String jobId = extractJobIdFromLink(jobLink);
        if (isBlank(jobId) && isBlank(card.title())) return null;
        String financingStage = null;
        String companyScale = null;
        String industry = null;
        for (String tag : card.companyTags()) {
            if (tag.contains("人") || tag.matches(".*\\d+.*人.*")) {
                if (companyScale == null) companyScale = tag;
            } else if (tag.contains("上市") || tag.contains("国企") || tag.contains("民营") || tag.contains("外商")
                    || tag.contains("股份") || tag.contains("合资") || tag.contains("融资") || tag.contains("轮")) {
                if (financingStage == null) financingStage = tag;
            } else if (industry == null) {
                industry = tag;
            }
        }
        String jobLabelsJson = toJsonArray(card.labels());
        ZhilianJobDataEntity entity = new ZhilianJobDataEntity();
        entity.setJobId(jobId);
        entity.setJobTitle(card.title());
        entity.setJobLink(jobLink);
        entity.setSalary(card.salary());
        entity.setLocation(card.location());
        entity.setExperience(card.experience());
        entity.setDegree(card.degree());
        entity.setCompanyName(card.company());
        entity.setIndustry(industry);
        entity.setCompanyScale(companyScale);
        entity.setFinancingStage(financingStage);
        if (!isBlank(jobLabelsJson)) entity.setJobLabels(jobLabelsJson);
        if (!card.hr().isEmpty()) entity.setHrName(card.hr());
        entity.setBusinessDistrict(extractDistrictFromLocation(card.location()));
        entity.setDeliveryStatus("未投递");
        return entity;
    }

    private void handleSearchApiResponse(Response response) {
        if (response == null) return;
        try {
            String url = response.url();
            if (!matchesSearchResponse(url) || response.status() != 200) return;

            String contentType = response.headers().getOrDefault("content-type", "");
            if (!contentType.toLowerCase(Locale.ROOT).contains("json")) return;

            acceptSearchBody(url, response.text());
        } catch (Exception e) {
            log.debug("忽略非目标智联响应: {}", e.getMessage());
        }
    }

    private static boolean matchesSearchResponse(String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url);
            String host = safeStr(uri.getHost()).toLowerCase(Locale.ROOT);
            String lower = url.toLowerCase(Locale.ROOT);
            return (host.equals("zhaopin.com") || host.endsWith(".zhaopin.com"))
                    && (lower.contains("search") || lower.contains("position"));
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private void acceptSearchBody(String url, String body) {
        BackgroundReads.checkActive();
        try {
            String lower = url.toLowerCase(Locale.ROOT);
            Map<String, ZhilianJobDataEntity> parsed = parseSearchApiJson(body);
            if (!parsed.isEmpty()) {
                interceptedJobsById.putAll(parsed);
                if (lower.contains("search/positions") || lower.contains("search")) {
                    keywordApiBatch.addAll(parsed.values());
                    try {
                        JsonNode root = OBJECT_MAPPER.readTree(body);
                        JsonNode data = root.path("data");
                        if (data.path("isEndPage").asInt(0) == 1) {
                            keywordApiEndPage = true;
                        }
                        if (data.path("count").isNumber()) {
                            keywordApiTotalCount = data.path("count").asInt(-1);
                        }
                    } catch (Exception ignored) {}
                }
                log.debug("拦截到智联搜索 JSON：解析 {} 条岗位元数据（isEndPage={}）", parsed.size(), keywordApiEndPage);
            }
        } catch (Exception e) {
            log.debug("忽略非目标智联响应: {}", e.getMessage());
        }
    }

    /**
     * 解析智联搜索接口（含 2026 新版 /c/i/search/positions 与 SSR __INITIAL_STATE__.positionList）返回的 JSON 岗位列表，
     * 提取内嵌完整 jobDetailData（JD、工作地址、原生经纬度、福利与作息标签、HR 活跃度、历史已投态），供 10 维评分直接消费。
     */
    public static Map<String, ZhilianJobDataEntity> parseSearchApiJson(String json) {
        Map<String, ZhilianJobDataEntity> out = new LinkedHashMap<>();
        if (json == null || json.isBlank()) return out;
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json);
            JsonNode data = root.path("data");
            JsonNode list = data.path("list");
            if (!list.isArray()) list = data.path("positions");
            if (!list.isArray()) list = root.path("list");
            if (!list.isArray()) list = root.path("positionList");
            if (!list.isArray() && root.isArray()) list = root;
            if (!list.isArray()) return out;

            for (JsonNode item : list) {
                if (item == null || !item.isObject()) continue;
                JsonNode detailData = item.path("jobDetailData");
                JsonNode detailPos = detailData.path("position");
                JsonNode detailBase = detailPos.path("base");
                JsonNode detailDesc = detailPos.path("desc");
                JsonNode detailLoc = detailPos.path("workLocation");
                JsonNode detailStaff = detailData.path("staff");
                JsonNode detailCustom = detailData.path("customAttributeInfo");
                JsonNode detailCompanyProxy = detailData.path("companyProxy");

                String jobId = firstText(item, "number", "positionNumber", "jobId");
                if (isBlank(jobId) && detailBase.isObject()) {
                    jobId = firstText(detailBase, "positionNumber", "positionId");
                }
                String jobLink = firstText(item, "positionURL", "positionUrl", "url");
                if (isBlank(jobLink) && detailBase.isObject()) {
                    jobLink = firstText(detailBase, "positionUrl");
                }
                if (isBlank(jobId) && !isBlank(jobLink)) {
                    jobId = extractJobIdFromLinkStatic(jobLink);
                }
                String title = firstText(item, "name", "jobTitle", "positionName");
                if (isBlank(title) && detailBase.isObject()) {
                    title = firstText(detailBase, "positionName");
                }
                if (isBlank(jobId) || isBlank(title)) continue;

                ZhilianJobDataEntity e = new ZhilianJobDataEntity();
                e.setJobId(jobId.trim());
                e.setJobTitle(title.trim());
                if (!isBlank(jobLink)) {
                    String normalizedLink = jobLink.trim();
                    if (normalizedLink.startsWith("//")) {
                        normalizedLink = "https:" + normalizedLink;
                    } else if (normalizedLink.startsWith("http://")) {
                        normalizedLink = "https://" + normalizedLink.substring("http://".length());
                    }
                    e.setJobLink(normalizedLink);
                } else {
                    String canonical = com.zeqi.application.scoring.platform.ZhilianJobKey.canonicalDetailUrl(jobId);
                    if (canonical != null) {
                        e.setJobLink(canonical);
                    }
                }

                String salary = firstText(item, "salary60", "salaryReal", "salary");
                if (isBlank(salary) && detailBase.isObject()) {
                    salary = firstText(detailBase, "salary", "salaryReal");
                }
                e.setSalary(salary);

                String workCity = firstText(item, "workCity", "cityName");
                String district = firstText(item, "cityDistrict", "districtName");
                String street = firstText(item, "streetName", "businessArea");
                String loc = joinNonBlank("·", workCity, district, street);
                if (!loc.isEmpty()) e.setLocation(loc);
                if (!isBlank(district)) e.setBusinessDistrict(district.trim());

                e.setExperience(extractNamedOrText(item, "workingExp", "workExperience"));
                e.setDegree(extractNamedOrText(item, "education", "eduLevel"));
                e.setCompanyName(firstText(item, "companyName", "company.name"));
                String companyNum = firstText(item, "rootCompanyNumber", "companyNumber");
                if (isBlank(companyNum)) {
                    List<String> cands = com.zeqi.application.scoring.service.ZhilianCompanyCardFetcher
                            .candidateCompanyNumbers(firstText(item, "companyUrl"), null, null);
                    if (!cands.isEmpty()) companyNum = cands.getFirst();
                }
                if (!isBlank(companyNum)) e.setCompanyNumber(companyNum.trim());
                e.setIndustry(firstText(item, "industryName", "industry"));
                e.setCompanyScale(extractNamedOrText(item, "companySize", "companyScale"));
                String financing = extractNamedOrText(item, "financingStage", "financingStageName", "property", "propertyName");
                if (isBlank(financing) || "其他".equals(financing.trim())) {
                    String detailFin = firstText(detailCompanyProxy, "financingStageName", "property", "propertyName");
                    if (isBlank(detailFin)) detailFin = firstText(detailData.path("company"), "financingStageName", "property");
                    if (!isBlank(detailFin)) financing = detailFin;
                }
                e.setFinancingStage(financing);

                // 优先取 2026 新版内嵌完整 JD（jobDetailData.position.desc.description），完整正文无条件优先，绝不用更长摘要覆盖；
                // 仅在缺失完整正文时回退保留顶层摘要并标注 descriptionSummaryOnly=true（读取层由 ZhilianPlatformJobAdapter 单点清洗 HTML）
                String fullDesc = detailDesc.isObject() ? firstText(detailDesc, "description") : null;
                String summaryDesc = firstText(item, "jobSummary", "positionDesc", "jobDescription");
                String fullClean = com.zeqi.application.util.JobTextSanitizer.cleanRichText(fullDesc);
                String summaryClean = com.zeqi.application.util.JobTextSanitizer.cleanRichText(summaryDesc);
                if (!isBlank(fullClean)) {
                    e.setJobDescription(fullDesc);
                    e.setJdComplete(1);
                } else if (!isBlank(summaryClean)) {
                    e.setJobDescription(summaryDesc);
                    e.setJdComplete(0);
                }

                // 2026 新版内嵌详细办公地址与原生经纬度
                if (detailLoc.isObject()) {
                    String workAddr = firstText(detailLoc, "workAddress", "address");
                    if (!isBlank(workAddr)) {
                        e.setCompanyAddress(workAddr.replaceFirst("^工作地点[：:]\\s*", "").trim());
                    }
                    Double lng = parseCoord(detailLoc.path("longitude"));
                    Double lat = parseCoord(detailLoc.path("latitude"));
                    if (lng != null && lat != null) {
                        e.setLongitude(lng);
                        e.setLatitude(lat);
                        e.setGeoSource("NATIVE");
                    }
                }
                if (isBlank(e.getCompanyAddress()) && detailCompanyProxy.isObject()) {
                    String proxyAddr = firstText(detailCompanyProxy, "companyAddress");
                    if (!isBlank(proxyAddr)) e.setCompanyAddress(proxyAddr);
                }

                LinkedHashSet<String> labels = new LinkedHashSet<>();
                collectStringArray(item.path("welfareTagList"), labels);
                collectStringArray(item.path("welfareLabel"), labels);
                collectStringArray(item.path("jobSkillTags"), labels);
                collectStringArray(item.path("skillLabel"), labels);
                collectStringArray(item.path("searchTagList"), labels);
                if (detailDesc.isObject()) {
                    collectStringArray(detailDesc.path("labels"), labels);
                    collectStringArray(detailDesc.path("welfareTags"), labels);
                    collectStringArray(detailDesc.path("welfareLabel"), labels);
                }
                if (detailCustom.isObject()) {
                    collectStringArray(detailCustom.path("welfareItems"), labels);
                    collectStringArray(detailCustom.path("workTimeItems"), labels);
                }
                String workType = firstText(item, "workType");
                if (!isBlank(workType) && !workType.contains("全职")) {
                    labels.add(workType);
                }
                for (String cat : new String[]{
                        firstText(item, "subJobTypeLevelName", "jobTypeLevelName"),
                        detailBase.isObject() ? firstText(detailBase, "subJobTypeLevelName", "jobTypeLevelName") : null,
                        detailPos.isObject() ? firstText(detailPos, "subJobTypeLevelName", "jobTypeLevelName") : null
                }) {
                    if (!isBlank(cat) && cat.trim().length() <= 20) {
                        labels.add(cat.trim());
                    }
                }
                if (!labels.isEmpty()) {
                    e.setJobLabels(toJsonArray(labels));
                }

                // HR 姓名、职级与活跃/回复率状态（合并 staffCard 与 jobDetailData.staff）
                JsonNode staff = item.path("staffCard");
                if (staff.isObject()) {
                    e.setHrName(firstText(staff, "staffName", "name"));
                    e.setHrTitle(firstText(staff, "hrJob", "title"));
                    String active = firstText(staff, "hrOnlineState", "lastOnlineTimeText", "hrStateInfo", "activeStatus");
                    if (!isBlank(active)) e.setHrActiveStatus(active);
                }
                if (detailStaff.isObject()) {
                    if (isBlank(e.getHrName())) e.setHrName(firstText(detailStaff, "staffName", "name"));
                    if (isBlank(e.getHrTitle())) e.setHrTitle(firstText(detailStaff, "hrJob", "title"));
                    if (isBlank(e.getHrActiveStatus())) {
                        String active = firstText(detailStaff, "hrOnlineState", "lastOnlineTimeText", "hrStateInfo");
                        if (isBlank(active)) {
                            LinkedHashSet<String> actLevels = new LinkedHashSet<>();
                            collectStringArray(detailStaff.path("activityLevel"), actLevels);
                            if (!actLevels.isEmpty()) active = actLevels.iterator().next();
                        }
                        if (!isBlank(active)) e.setHrActiveStatus(active);
                    }
                }

                int newPosition = item.path("isNewPosition").asInt(-1);
                if (newPosition == 1) {
                    e.setRecruitmentStatus("最新");
                } else if (newPosition == 0) {
                    e.setRecruitmentStatus("招聘中");
                }
                if (item.path("hasAppliedPosition").asBoolean(false)) {
                    e.setDeliveryStatus("已投递");
                } else {
                    e.setDeliveryStatus("未投递");
                }

                out.put(e.getJobId(), e);
            }
        } catch (Exception e) {
            log.debug("解析智联搜索 JSON 失败: {}", e.getMessage());
        }
        return out;
    }

    private static Double parseCoord(JsonNode node) {
        if (node == null || node.isNull() || node.isMissingNode()) return null;
        try {
            double v = node.isNumber() ? node.asDouble() : Double.parseDouble(node.asText("").trim());
            return (Double.isFinite(v) && Math.abs(v) > 0.0001) ? v : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static void mergeEnrichedFields(ZhilianJobDataEntity target, ZhilianJobDataEntity source) {
        if (target == null || source == null) return;
        if (isBlank(target.getSalary()) && !isBlank(source.getSalary())) target.setSalary(source.getSalary());
        if (isBlank(target.getJobLink()) && !isBlank(source.getJobLink())) target.setJobLink(source.getJobLink());
        if (isBlank(target.getLocation()) && !isBlank(source.getLocation())) target.setLocation(source.getLocation());
        if (isBlank(target.getBusinessDistrict()) && !isBlank(source.getBusinessDistrict())) target.setBusinessDistrict(source.getBusinessDistrict());
        if (isBlank(target.getCompanyAddress()) && !isBlank(source.getCompanyAddress())) target.setCompanyAddress(source.getCompanyAddress());
        if (isBlank(target.getExperience()) && !isBlank(source.getExperience())) target.setExperience(source.getExperience());
        if (isBlank(target.getDegree()) && !isBlank(source.getDegree())) target.setDegree(source.getDegree());
        if (isBlank(target.getCompanyName()) && !isBlank(source.getCompanyName())) target.setCompanyName(source.getCompanyName());
        if (isBlank(target.getCompanyNumber()) && !isBlank(source.getCompanyNumber())) target.setCompanyNumber(source.getCompanyNumber());
        if (!isBlank(source.getIndustry())) target.setIndustry(source.getIndustry());
        if (!isBlank(source.getCompanyScale())) target.setCompanyScale(source.getCompanyScale());
        if (!isBlank(source.getFinancingStage())) target.setFinancingStage(source.getFinancingStage());
        if (!isBlank(source.getJobDescription())) {
            boolean sourceIncomplete = Integer.valueOf(0).equals(source.getJdComplete());
            boolean sourceComplete = Integer.valueOf(1).equals(source.getJdComplete());
            boolean targetIncomplete = Integer.valueOf(0).equals(target.getJdComplete());
            boolean targetComplete = Integer.valueOf(1).equals(target.getJdComplete());
            if (isBlank(target.getJobDescription())) {
                target.setJobDescription(source.getJobDescription());
                target.setJdComplete(source.getJdComplete());
            } else if (sourceComplete && (!targetComplete
                    || source.getJobDescription().length() > target.getJobDescription().length())) {
                target.setJobDescription(source.getJobDescription());
                target.setJdComplete(1);
            } else if (!sourceIncomplete && !targetComplete
                    && (targetIncomplete || source.getJobDescription().length() > target.getJobDescription().length())) {
                target.setJobDescription(source.getJobDescription());
                if (source.getJdComplete() != null) target.setJdComplete(source.getJdComplete());
            } else if (sourceIncomplete && targetIncomplete
                    && source.getJobDescription().length() > target.getJobDescription().length()) {
                target.setJobDescription(source.getJobDescription());
                target.setJdComplete(0);
            }
        }
        if (!isBlank(source.getJobLabels())) {
            LinkedHashSet<String> merged = new LinkedHashSet<>();
            merged.addAll(com.zeqi.application.scoring.service.PreScreenScoringService.parseStringList(target.getJobLabels()));
            merged.addAll(com.zeqi.application.scoring.service.PreScreenScoringService.parseStringList(source.getJobLabels()));
            if (!merged.isEmpty()) {
                target.setJobLabels(toJsonArray(merged));
            }
        }
        if (!isBlank(source.getHrName())) target.setHrName(source.getHrName());
        if (!isBlank(source.getHrTitle())) target.setHrTitle(source.getHrTitle());
        if (!isBlank(source.getHrActiveStatus())) target.setHrActiveStatus(source.getHrActiveStatus());
        if (!isBlank(source.getRecruitmentStatus()) && isBlank(target.getRecruitmentStatus())) {
            target.setRecruitmentStatus(source.getRecruitmentStatus());
        }
        if (source.getLongitude() != null && source.getLatitude() != null
                && (target.getLongitude() == null || target.getLatitude() == null)) {
            target.setLongitude(source.getLongitude());
            target.setLatitude(source.getLatitude());
            target.setGeoSource(source.getGeoSource() != null ? source.getGeoSource() : "NATIVE");
        }
        if ("已投递".equals(source.getDeliveryStatus()) && !"已投递".equals(target.getDeliveryStatus())) {
            target.setDeliveryStatus("已投递");
        }
    }

    public static String toJsonArray(Collection<String> items) {
        if (items == null || items.isEmpty()) return null;
        LinkedHashSet<String> clean = new LinkedHashSet<>();
        for (String it : items) {
            if (it != null && !it.trim().isEmpty()) clean.add(it.trim());
        }
        if (clean.isEmpty()) return null;
        try {
            return OBJECT_MAPPER.writeValueAsString(new ArrayList<>(clean));
        } catch (Exception e) {
            return null;
        }
    }

    private Locator findDetailApplyButton(Function<String, Locator> locator) {
        Locator candidates = locator.apply(DETAIL_ACTION_SELECTOR);
        int count = candidates.count();
        for (int i = 0; i < count; i++) {
            Locator el = i == 0 ? candidates.first() : candidates.nth(i);
            if (isVisibleSafe(el) && isExplicitApplyButtonText(el.textContent())
                    && el.getAttribute("disabled") == null && !"true".equals(el.getAttribute("aria-disabled"))) {
                return el;
            }
        }
        return null;
    }

    private static boolean isAlreadyAppliedText(String txt) {
        return txt != null && (txt.contains("已申请") || txt.contains("已投递"));
    }

    private static boolean isExplicitApplyButtonText(String txt) {
        if (txt == null) return false;
        return switch (txt.replaceAll("\\s+", "")) {
            case "立即投递", "同意并投递", "申请职位", "立即申请", "投递简历", "投递", "申请" -> true;
            default -> false;
        };
    }

    private boolean isSecurityOrLoginPage(Page targetPage) {
        return findDeliveryBlock(targetPage) != DeliveryBlock.NONE;
    }

    private boolean isBlocked() {
        return hitSecurityVerify || hitLoginExpired;
    }

    private boolean checkAndRecordBlock(Page targetPage) {
        return recordBlock(findDeliveryBlock(targetPage));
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
        return BackgroundReads.read(() -> findDeliveryBlockOnBrowser(targetPage));
    }

    private DeliveryBlock findDeliveryBlockOnBrowser(Page targetPage) {
        if (targetPage == null) return DeliveryBlock.NONE;
        String rawUrl = safeUrl(targetPage);
        int question = rawUrl.indexOf('?');
        int fragment = rawUrl.indexOf('#');
        int cut = rawUrl.length();
        if (question >= 0) cut = Math.min(cut, question);
        if (fragment >= 0) cut = Math.min(cut, fragment);
        String hostAndPath = rawUrl.substring(0, cut).toLowerCase(Locale.ROOT);
        if (hostAndPath.contains("verify")) return DeliveryBlock.VERIFICATION_REQUIRED;
        try {
            Locator captcha = targetPage.locator("div[class*='captcha'], div[class*='nc_wrapper'], iframe[src*='captcha']").first();
            if (captcha.count() > 0 && isVisibleSafe(captcha)) return DeliveryBlock.VERIFICATION_REQUIRED;
            // 现网智联已接入腾讯云 EdgeOne 人机验证页（URL 仍在 www.zhaopin.com，标题为 Security Verification）
            String title = null;
            try { title = targetPage.title(); } catch (Exception ignored) {}
            if (title != null && title.contains("Security Verification")) {
                return DeliveryBlock.VERIFICATION_REQUIRED;
            }
            Object bodyHead = null;
            try { bodyHead = targetPage.evaluate("() => (document.body?.innerText || '').slice(0, 400)"); } catch (Exception ignored) {}
            if (bodyHead != null) {
                String head = String.valueOf(bodyHead);
                if (head.contains("Protected by Tencent Cloud EdgeOne")
                        || (head.contains("正在验证连接安全性") && head.contains("复选框"))) {
                    return DeliveryBlock.VERIFICATION_REQUIRED;
                }
            }
        } catch (Exception ignored) {}
        if (hostAndPath.contains("passport.zhaopin.com") || hostAndPath.contains("login.zhaopin.com")
                || hostAndPath.contains("/login")) {
            return DeliveryBlock.LOGIN_REQUIRED;
        }
        return DeliveryBlock.NONE;
    }

    private boolean checkIsLimit() {
        try {
            Locator result = page.locator("//div[@class='a-job-apply-workflow']");
            if (result.count() > 0) {
                String text = result.textContent();
                if (text != null && text.contains("达到上限")) {
                    log.info("智联今日投递已达上限！");
                    isLimit = true;
                    return true;
                }
            }
            return false;
        } catch (Exception e) {
            return false;
        }
    }

    private String buildSearchUrl(String keyword) {
        String cityCode = (config != null && !isBlank(config.getCityCode())) ? config.getCityCode().trim() : "0";
        String salary = (config != null && !isBlank(config.getSalary())) ? config.getSalary().trim() : "0";
        return buildSearchUrl(cityCode, salary, keyword);
    }

    /**
     * 构造智联 2026 新版左右分栏搜索直达链接（跳过旧版 /sou/ 重定向与脆弱输入框回车）。
     */
    public static String buildSearchUrl(String cityCode, String salary, String keyword) {
        List<String> params = new ArrayList<>();
        if (!isBlank(cityCode) && !"0".equals(cityCode.trim())) {
            params.add("jl=" + URLEncoder.encode(cityCode.trim(), StandardCharsets.UTF_8));
        }
        if (!isBlank(salary) && !"0".equals(salary.trim())) {
            params.add("sl=" + URLEncoder.encode(salary.trim(), StandardCharsets.UTF_8));
        }
        if (!isBlank(keyword)) {
            params.add("kw=" + URLEncoder.encode(keyword.trim(), StandardCharsets.UTF_8));
        }
        return params.isEmpty() ? JOBS_SPLIT_URL : JOBS_SPLIT_URL + "?" + String.join("&", params);
    }

    private String buildBaseUrl(int pageNum) {
        String cityCode = (config != null && !isBlank(config.getCityCode())) ? config.getCityCode().trim() : "0";
        String salary = (config != null && !isBlank(config.getSalary())) ? config.getSalary().trim() : "0";
        StringBuilder url = new StringBuilder(HOME_URL);
        url.append("jl").append(cityCode).append("/");
        url.append("p").append(pageNum).append("?");
        url.append(JobUtils.appendParam("sl", salary));
        return url.toString();
    }

    private Locator findKeywordInput() {
        String[] candidates = new String[] {
                "input[placeholder*='职位']",
                "input[placeholder*='公司']",
                "input[name='kw']",
                "input[type='text']",
                "input[class*='search'], input[class*='sou'], input[class*='input']"
        };
        for (String sel : candidates) {
            try {
                Locator lc = page.locator(sel);
                if (lc != null && lc.count() > 0) {
                    return lc.first();
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean isNextDisabled() {
        try {
            Locator nextBtn = page.locator("a.soupager__btn:has-text(\"下一页\")");
            if (nextBtn.count() == 0) return true;
            String cls = nextBtn.first().getAttribute("class");
            String disabledAttr = nextBtn.first().getAttribute("disabled");
            if (cls != null && cls.contains("soupager__btn--disable")) return true;
            return disabledAttr != null && ("disabled".equalsIgnoreCase(disabledAttr) || "true".equalsIgnoreCase(disabledAttr));
        } catch (Exception e) {
            return false;
        }
    }

    private String extractJobIdFromLink(String link) {
        return extractJobIdFromLinkStatic(link);
    }

    public static String extractJobIdFromLinkStatic(String link) {
        if (link == null || link.isBlank()) return null;
        try {
            int i = link.indexOf("jobdetail/");
            int j = link.lastIndexOf(".htm");
            if (i >= 0 && j > i) {
                return link.substring(i + "jobdetail/".length(), j).trim();
            }
            int slash = link.lastIndexOf('/');
            int dot = link.lastIndexOf(".htm");
            if (slash >= 0 && dot > slash) {
                return link.substring(slash + 1, dot).trim();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String extractDistrictFromLocation(String location) {
        if (isBlank(location)) return null;
        String[] parts = location.split("[·•・\\-\\s/]+");
        return parts.length >= 2 ? parts[1].trim() : null;
    }

    private static String firstText(JsonNode node, String... paths) {
        for (String p : paths) {
            JsonNode cur = node;
            for (String seg : p.split("\\.")) {
                if (cur == null) break;
                cur = cur.path(seg);
            }
            if (cur != null && cur.isValueNode()) {
                String v = cur.asText("").trim();
                if (!v.isEmpty() && !"null".equalsIgnoreCase(v)) return v;
            }
        }
        return null;
    }

    private static String extractNamedOrText(JsonNode node, String... keys) {
        for (String key : keys) {
            JsonNode child = node.path(key);
            if (child.isObject()) {
                String name = child.path("name").asText("").trim();
                if (!name.isEmpty()) return name;
            } else if (child.isValueNode()) {
                String v = child.asText("").trim();
                if (!v.isEmpty() && !"null".equalsIgnoreCase(v)) return v;
            }
        }
        return null;
    }

    private static void collectStringArray(JsonNode arr, Set<String> out) {
        if (arr == null || !arr.isArray()) return;
        for (JsonNode n : arr) {
            String v = n.isObject() ? n.path("value").asText(n.path("name").asText("")).trim() : n.asText("").trim();
            if (!v.isEmpty() && !"null".equalsIgnoreCase(v)) out.add(v);
        }
    }

    private static String joinNonBlank(String sep, String... parts) {
        List<String> valid = new ArrayList<>();
        for (String p : parts) {
            if (!isBlank(p)) valid.add(p.trim());
        }
        return String.join(sep, valid);
    }

    private String safeGetText(Locator parent, String selector) {
        try {
            Locator element = parent.locator(selector);
            if (element.count() > 0) {
                String t = element.first().textContent();
                return t == null ? "" : t;
            }
        } catch (Exception ignored) {}
        return "";
    }

    private String firstNonBlankText(Locator parent, String... selectors) {
        if (parent == null || selectors == null) return "";
        for (String sel : selectors) {
            String t = safeGetText(parent, sel);
            if (!isBlank(t)) return t.trim();
        }
        return "";
    }

    private List<String> collectTexts(Locator parent, String selector) {
        List<String> out = new ArrayList<>();
        try {
            Locator els = parent.locator(selector);
            int n = Math.min(els.count(), 12);
            for (int i = 0; i < n; i++) {
                String t = els.nth(i).textContent();
                if (t != null && !t.trim().isEmpty()) out.add(t.trim());
            }
        } catch (Exception ignored) {}
        return out;
    }

    private List<String> collectPageTexts(Page targetPage, String selector) {
        return BackgroundReads.read(() -> collectPageTextsOnBrowser(targetPage, selector));
    }

    private List<String> collectPageTextsOnBrowser(Page targetPage, String selector) {
        List<String> out = new ArrayList<>();
        try {
            Locator els = targetPage.locator(selector);
            int n = Math.min(els.count(), 15);
            for (int i = 0; i < n; i++) {
                String t = els.nth(i).textContent();
                if (t != null && !t.trim().isEmpty()) out.add(t.trim());
            }
        } catch (Exception ignored) {}
        return out;
    }

    private String firstNonBlankText(Page targetPage, String... selectors) {
        return BackgroundReads.read(() -> firstNonBlankTextOnBrowser(targetPage, selectors));
    }

    private String firstNonBlankTextOnBrowser(Page targetPage, String... selectors) {
        for (String sel : selectors) {
            try {
                Locator el = targetPage.locator(sel).first();
                if (el.count() > 0) {
                    String txt = el.textContent();
                    if (txt != null && !txt.trim().isEmpty()) {
                        return txt.trim();
                    }
                }
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean isVisibleSafe(Locator loc) {
        try {
            return loc.isVisible();
        } catch (Exception e) {
            return false;
        }
    }

    private String safeUrl(Page p) {
        return BackgroundReads.read(() -> safeUrlOnBrowser(p));
    }

    private String safeUrlOnBrowser(Page p) {
        try {
            return p.url() != null ? p.url() : "";
        } catch (Exception e) {
            return "";
        }
    }

    private boolean isConfigAutoDeliverEnabled() {
        return config != null && Boolean.TRUE.equals(config.getAutoDeliver());
    }

    private static String safeDeliveryStatus(ZhilianJobDataEntity e) {
        return (e != null && e.getDeliveryStatus() != null && !e.getDeliveryStatus().isBlank())
                ? e.getDeliveryStatus() : "未投递";
    }

    private RunSummary buildSummary() {
        return new RunSummary(
                scannedCount,
                newJobCount,
                newJobCount,
                deliveredCount,
                listRefreshedCount,
                detailClickedCount,
                changeDetectedCount,
                hitSecurityVerify,
                isLimit,
                stoppedByUser,
                new ArrayList<>(newJobIds),
                Map.of(),
                hitLoginExpired
        );
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String safeStr(String s) {
        return s == null ? "" : s.trim();
    }

    private String formatDuration(long millis) {
        long seconds = millis / 1000;
        long minutes = seconds / 60;
        long hours = minutes / 60;
        if (hours > 0) return String.format("%d小时%d分钟", hours, minutes % 60);
        if (minutes > 0) return String.format("%d分钟%d秒", minutes, seconds % 60);
        return String.format("%d秒", seconds);
    }

    private void sendProgress(String message, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.accept(message, current, total);
        }
    }

    private Set<String> cachedStarredWatchKeys = null;
    private boolean starredWatchKeysLoaded = false;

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
                    starredJobService.loadStarredTimeMap(com.zeqi.application.scoring.dto.ScoringModels.PLATFORM_ZHILIAN).keySet());
            return cachedStarredWatchKeys;
        } catch (Exception ignored) {
            cachedStarredWatchKeys = null;
            return null;
        }
    }

    public static boolean isEligibleForZhilianDetail(
            ZhilianJobDataEntity saved,
            boolean isNew,
            boolean ignoredOrClosed,
            LocalDateTime cooldownCutoff,
            Set<String> starredWatchKeys
    ) {
        if (saved == null || ignoredOrClosed || isBlank(saved.getJobLink())) return false;
        boolean cooldownReady = saved.getLastDetailFetchedAt() == null
                || (cooldownCutoff != null && saved.getLastDetailFetchedAt().isBefore(cooldownCutoff));
        boolean missingJd = isBlank(saved.getJobDescription()) || Integer.valueOf(0).equals(saved.getJdComplete());
        if (missingJd) {
            return isNew || cooldownReady;
        }
        if (isNew || "已投递".equals(saved.getDeliveryStatus()) || !cooldownReady) {
            return false;
        }
        if (starredWatchKeys == null) {
            return com.zeqi.application.scoring.platform.CanonicalJob.isPlatformFavorite(
                    saved.getIsPlatformFavorite(), saved.getSourceType());
        }
        if (starredWatchKeys.isEmpty()) return false;
        String jk = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.buildZhilianJobKey(saved);
        return !jk.isBlank() && starredWatchKeys.contains(jk);
    }

    private boolean shouldStop() {
        BackgroundReads.checkActive();
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }
}
