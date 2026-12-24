package com.zeqi.worker.liepin;

import com.zeqi.worker.manager.BackgroundReads;
import com.zeqi.worker.service.DeliveryAttempt;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.LiepinJobKey;
import com.zeqi.application.service.LiepinService;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitForSelectorState;
import com.microsoft.playwright.options.WaitUntilState;
import lombok.Getter;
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
import java.util.function.Consumer;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static com.zeqi.worker.liepin.Locators.*;

/**
 * 猎聘采集与快速沟通执行器（Phase 5-B2 加固版）。
 * <p>
 * 现网 DOM 实测基线：2026-12-15（登录前单栏 vs 登录后左右分栏 40 卡 + 3 个直招/猎头独立详情页交叉核验：
 * https://www.liepin.com/zhaopin/、/job/*.shtml 与 /a/*.shtml）。
 * 2026-12-21 只读分步采集沿用上述页面结构，左右分栏的沟通与回执仍由独占流程负责。
 * <p>
 * 默认采用安全纯采集模式（autoDeliver = false，不自动点击「聊一聊」）：
 * - 拦截 PC 搜索接口（com.liepin.searchfront4c.pc-search-job）提取富元数据（含 JSON 数组标签、融资阶段、商圈与招聘者活跃态）；
 * - 接入观测生命周期 Upsert 与复扫异动记录，按 job_id 主键严格去重；
 * - 支持增量快扫（MONITOR_SCAN）与全量采集（FULL_DELIVERY），在独立临时标签页按预算/冷却轻量补抓详情 JD；
 * - 单岗沟通（deliverSingleJob）与批量自动沟通（兼容登录态左右分栏及旧单栏悬停）共用精确三态回执核验与滚动后停止守卫。
 */
@Slf4j
@Component
@Scope("prototype")
public class Liepin {
    static {
        System.setProperty("log.name", "liepin");
    }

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

    public enum ChatState {
        CONFIRMED_SUCCESS,
        EXPLICIT_FAILURE,
        UNCONFIRMED
    }

    public record ChatOutcome(
            ChatState state,
            String message,
            DeliveryBlock block
    ) {
        public ChatOutcome(ChatState state, String message) {
            this(state, message, DeliveryBlock.NONE);
        }
    }

    public record SingleDeliverResult(
            boolean success,
            String deliveryStatus,
            String message,
            DeliveryBlock block,
            boolean skipped,
            boolean jobClosed
    ) {
        public SingleDeliverResult(
                boolean success,
                String deliveryStatus,
                String message,
                DeliveryBlock block,
                boolean skipped
        ) {
            this(success, deliveryStatus, message, block, skipped, false);
        }

        public SingleDeliverResult(boolean success, String deliveryStatus, String message, DeliveryBlock block) {
            this(success, deliveryStatus, message, block, false, false);
        }

        public SingleDeliverResult(boolean success, String deliveryStatus, String message) {
            this(success, deliveryStatus, message, DeliveryBlock.NONE, false, false);
        }
    }

    private record PageJob(
            int index,
            Long jobId,
            String jobTitle,
            String companyName,
            String deliveryStatus,
            boolean skipAutoDeliver,
            Long verifiedCardJobId,
            LiepinEntity snapshot
    ) {
        PageJob(int index, Long jobId, String jobTitle, String companyName,
                String deliveryStatus, boolean skipAutoDeliver, Long verifiedCardJobId) {
            this(index, jobId, jobTitle, companyName, deliveryStatus, skipAutoDeliver, verifiedCardJobId, null);
        }
    }

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final Pattern JOB_ID_URL_PATTERN = Pattern.compile("/(?:job|a)/(\\d+)");
    private static final Pattern JOB_ID_SCM_PATTERN = Pattern.compile("jobId=(\\d+)");
    private static final Pattern JOB_ID_CID_PATTERN = Pattern.compile("(?:^|[&?])cid=\\d+_(\\d+)(?:&|$)");

    @Setter
    private LiepinConfig config;

    @Getter
    private Date startDate;

    @Setter
    private Page page;

    @org.springframework.beans.factory.annotation.Autowired
    private com.zeqi.worker.manager.PlaywrightManager workPageManager;

    private Page openWorkPage() {
        // 独立构造的离线页面未装配容器。实际运行只允许创建后台页。
        if (workPageManager == null) return page.context().newPage();
        var tab = workPageManager.openBackgroundReadOnlySubTab("liepin", "岗位核对工作页");
        if (tab == null) throw new IllegalStateException("暂时无法打开后台工作页");
        return tab;
    }

    @Setter
    @Autowired
    private LiepinService liepinService;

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

    public interface ProgressCallback {
        void onProgress(String message, Integer current, Integer total);
    }

    @Setter
    private ProgressCallback progressCallback;

    @Setter
    private Long activeTrackId;

    @Setter
    private String activeTrackName;

    @Setter
    private List<PlatformExpectationBindingEntity> activeExpectations = Collections.emptyList();

    private String activeSourceExpectId = null;
    private String activeSourceExpectLabel = null;

    @Setter
    private Supplier<Boolean> shouldStopCallback;

    private int maxPage = 50;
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
    private final List<LiepinEntity> lastPageApiEntities = new CopyOnWriteArrayList<>();
    private final Map<Long, LiepinEntity> interceptedJobsById = new ConcurrentHashMap<>();
    private Set<String> cachedStarredWatchKeys = null;
    private boolean starredWatchKeysLoaded = false;

    public void prepare() {
        this.startDate = new Date();
        this.maxPage = 50;
        this.isLimit = false;
        this.hitSecurityVerify = false;
        this.hitLoginExpired = false;
        this.stoppedByUser = false;
        this.scannedCount = 0;
        this.newJobCount = 0;
        this.deliveredCount = 0;
        this.listRefreshedCount = 0;
        this.detailClickedCount = 0;
        this.changeDetectedCount = 0;
        this.newJobIds.clear();
        this.lastPageApiEntities.clear();
        this.interceptedJobsById.clear();
        this.cachedStarredWatchKeys = null;
        this.starredWatchKeysLoaded = false;
        this.activeSourceExpectId = null;
        this.activeSourceExpectLabel = null;
        this.blacklistSnapshot = com.zeqi.application.service.BossService.BlacklistSnapshot.EMPTY;
        this.loadedBlacklistVersion = -1L;
        this.blacklistUnavailable = false;
        this.blacklistDegradeNotified = false;
        refreshBlacklistOrDegrade();
        if (liepinService != null) {
            try {
                initialBaselineRun = liepinService.countAllJobs() == 0;
                log.info("猎聘今日已沟通={}，沟通尝试={}，详情尝试={}", liepinService.countTodayDeliveredJobs(),
                        liepinService.countTodayDeliverAttempts(), liepinService.countTodayDetailFetches());
            } catch (Exception e) {
                log.debug("初始化猎聘当日统计失败: {}", e.getMessage());
            }
        }
        log.info("猎聘准备工作完成（autoDeliver={}）", config != null && Boolean.TRUE.equals(config.getAutoDeliver()));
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
                log.info("猎聘检测到全局黑名单已更新（版本 v{} -> v{}）：公司({}) 招聘者({}) 职位标题({}) 岗位正文({})",
                        prevVersion, loadedBlacklistVersion,
                        blacklistSnapshot.companies().size(),
                        blacklistSnapshot.recruiters().size(),
                        blacklistSnapshot.jobs().size(),
                        blacklistSnapshot.jobContents().size());
            }
            return blacklistSnapshot;
        } catch (Exception e) {
            blacklistUnavailable = true;
            log.warn("猎聘读取全局黑名单失败，为防止误投已屏蔽对象，本轮已自动降级为纯采集模式（暂停自动沟通）: {}", e.getMessage());
            if (!blacklistDegradeNotified) {
                blacklistDegradeNotified = true;
                sendProgress("读取全局黑名单失败，已自动降级为纯采集模式并暂停自动沟通", 0, 0);
            }
            return null;
        }
    }

    boolean isBlacklistUnavailable() {
        return blacklistUnavailable;
    }

    List<String> evaluateAutoDeliverBlockReasons(LiepinEntity entity) {
        if (entity == null) return List.of();
        com.zeqi.application.service.BossService.BlacklistSnapshot live = refreshBlacklistOrDegrade();
        if (blacklistUnavailable || live == null) {
            return List.of("全局黑名单读取失败，已降级为纯采集并暂停自动沟通");
        }
        com.zeqi.application.scoring.platform.CanonicalJob canonical =
                com.zeqi.application.scoring.platform.LiepinPlatformJobAdapter.toCanonical(entity);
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

    private List<String> recheckAutoDeliverBlocksBeforeClick(LiepinEntity entity) {
        if (entity == null) return List.of();
        com.zeqi.application.service.BossService.BlacklistSnapshot live = refreshBlacklistSnapshotIfChanged();
        if (blacklistUnavailable || live == null) {
            return List.of("全局黑名单读取失败，已降级为纯采集并暂停自动沟通");
        }
        com.zeqi.application.scoring.platform.CanonicalJob canonical =
                com.zeqi.application.scoring.platform.LiepinPlatformJobAdapter.toCanonical(entity);
        if (canonical == null) return List.of();
        return com.zeqi.application.scoring.service.PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                canonical.toScoringView(), activeTrackProfile, live);
    }

    private SingleDeliverResult checkBatchGlobalBlacklistBeforeDeliver(LiepinEntity candidate, LiepinEntity original) {
        if (candidate == null) return null;
        com.zeqi.application.service.BossService.BlacklistSnapshot live = refreshBlacklistOrDegrade();
        if (blacklistUnavailable || live == null) {
            return new SingleDeliverResult(false, safeDeliveryStatus(original),
                    "读取全局黑名单失败，已跳过本次批量沟通（防止误投已屏蔽对象）", DeliveryBlock.NONE, true);
        }
        com.zeqi.application.scoring.platform.CanonicalJob canonical =
                com.zeqi.application.scoring.platform.LiepinPlatformJobAdapter.toCanonical(candidate);
        if (canonical == null) return null;
        com.zeqi.application.entity.BossJobDataEntity view = canonical.toScoringView();
        List<String> hits = com.zeqi.application.scoring.service.BossRecommendationService.liveBlacklistHits(view, live);
        if (!hits.isEmpty()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(original),
                    "补抓岗位详情后命中全局黑名单（" + String.join("；", hits) + "），已自动跳过沟通",
                    DeliveryBlock.NONE, true);
        }
        if (live.hasJobContentRules() && isBlank(view.getJobDescription())) {
            return new SingleDeliverResult(false, safeDeliveryStatus(original),
                    "未获取到完整岗位正文，因已配置正文严查黑名单已自动跳过（请点开岗位单岗核对）",
                    DeliveryBlock.NONE, true);
        }
        return null;
    }

    private static LiepinEntity copyEntityForDetailCheck(LiepinEntity src) {
        LiepinEntity copy = new LiepinEntity();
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
        copy.setJobDescription(src.getJobDescription());
        copy.setJobLabels(src.getJobLabels());
        return copy;
    }

    /** 兼容旧调用，返回本轮确认发起沟通的数量 */
    public int execute() {
        return execute(ExecutionMode.FULL_DELIVERY, null).deliveredCount();
    }

    public RunSummary execute(ExecutionMode mode) {
        return execute(mode, null);
    }

    /**
     * 按指定模式执行猎聘采集/沟通任务并返回完整运行汇总。
     *
     * @param requestedAutoDeliver 可选显式模式覆盖；当为 false 时即使库里开启了自动沟通，也严格执行纯采集（双保险）
     */
    public RunSummary execute(ExecutionMode mode, Boolean requestedAutoDeliver) {
        if (page == null) {
            throw new IllegalStateException("Liepin.page 未设置");
        }
        if (config == null) {
            throw new IllegalStateException("Liepin.config 未设置");
        }

        ExecutionMode effectiveMode = mode != null ? mode : ExecutionMode.FULL_DELIVERY;
        this.activeExecutionMode = effectiveMode;
        boolean effectiveAutoDeliver = resolveEffectiveAutoDeliver(config, requestedAutoDeliver);
        if (BackgroundReads.active() && effectiveAutoDeliver) {
            throw new IllegalStateException("只读巡检禁止自动联系");
        }
        String modeLabel = effectiveMode == ExecutionMode.MONITOR_SCAN
                ? "增量快扫"
                : (effectiveAutoDeliver ? "深度采集并沟通" : "深度建库采集");

        log.info("猎聘 {} 任务开始（configAutoDeliver={}, requested={}, effective={}）...",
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
            info("未配置可用的平台自选期望或搜索关键词，请先在猎聘「平台配置」同步自选方向或填写关键词");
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
                        info("任务已手动停止");
                        break;
                    }
                    if (hitLoginExpired) {
                        info("检测到猎聘登录态已失效，已暂停任务，请重新登录后重试");
                        break;
                    }
                    if (hitSecurityVerify) {
                        info("检测到猎聘安全验证，已暂停任务保护账号");
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        info("今日自动沟通已达上限，剩余自选方向转为安全停止");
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
                    String origCityCode = config.getCityCode();
                    try {
                        String resolvedCity = resolveExpectCityCode(expect);
                        if (resolvedCity != null && !resolvedCity.isBlank()) {
                            config.setCityCode(resolvedCity);
                        }
                        collectByKeyword(queryTerm, effectiveMode, effectiveAutoDeliver);
                    } finally {
                        config.setCityCode(origCityCode);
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
                        info("任务已手动停止");
                        break;
                    }
                    if (hitLoginExpired) {
                        info("检测到猎聘登录态已失效，已暂停任务，请重新登录后重试");
                        break;
                    }
                    if (hitSecurityVerify) {
                        info("检测到猎聘安全验证，已暂停任务保护账号");
                        break;
                    }
                    if (effectiveAutoDeliver && isLimit) {
                        info("今日自动沟通已达上限，剩余关键词转为安全停止");
                        break;
                    }

                    sendProgress(String.format("正在%s关键词 [%d/%d]：%s", modeLabel, kwIdx, keywords.size(), keyword),
                            kwIdx, keywords.size());
                    collectByKeyword(keyword, effectiveMode, effectiveAutoDeliver);
                }
            }

            long duration = System.currentTimeMillis() - startTime;
            String message = String.format(
                    "猎聘%s完成：扫描 %d 岗，新入库 %d 岗，刷新老岗 %d 岗，沟通 %d 岗，用时 %s",
                    modeLabel, scannedCount, newJobCount, listRefreshedCount, deliveredCount, formatDuration(duration)
            );
            log.info(message);
            info(message);
        } catch (CancellationException cancelled) {
            // 只读步骤在两次浏览器操作之间取消，保留已经归档的记录，交给本轮收尾。
            stoppedByUser = true;
        } catch (Exception e) {
            log.error("猎聘任务执行异常", e);
            info(com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "猎聘任务执行失败"));
        } finally {
            try {
                if (!BackgroundReads.active()) page.offResponse(responseListener);
            } catch (Exception ignored) {}
        }

        return buildSummary();
    }

    private String resolveExpectCityCode(PlatformExpectationBindingEntity expect) {
        if (expect == null) return null;
        if (expect.getCityCode() != null && expect.getCityCode().matches("\\d+")) {
            return expect.getCityCode();
        }
        if (liepinService != null && expect.getCityName() != null && !expect.getCityName().isBlank()) {
            String raw = expect.getCityName().trim();
            String code = liepinService.getCodeByTypeAndName("city", raw);
            if ((code == null || code.isBlank()) && raw.endsWith("市") && raw.length() > 1) {
                code = liepinService.getCodeByTypeAndName("city", raw.substring(0, raw.length() - 1));
            }
            if (code != null && !code.isBlank()) return code.trim();
        }
        return null;
    }

    private void applyActiveSourceFields(LiepinEntity entity) {
        if (entity == null) return;
        entity.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        if (activeSourceExpectId != null && !activeSourceExpectId.isBlank()) {
            entity.setSourceExpectId(activeSourceExpectId);
        }
        if (activeSourceExpectLabel != null && !activeSourceExpectLabel.isBlank()) {
            entity.setSourceExpectLabel(activeSourceExpectLabel);
        }
    }


    /** 双保险：只有已保存配置允许且调用方未显式要求纯采集时，才允许自动聊一聊 */
    public static boolean resolveEffectiveAutoDeliver(LiepinConfig cfg, Boolean requestedAutoDeliver) {
        boolean saved = cfg != null && Boolean.TRUE.equals(cfg.getAutoDeliver());
        if (Boolean.FALSE.equals(requestedAutoDeliver)) {
            return false;
        }
        return saved;
    }

    /**
     * 对指定已入库猎聘岗位执行单条「聊一聊」（带滚动后停止守卫 + 精确三态回执核验，不盲判成功）。
     */
    public SingleDeliverResult deliverSingleJob(LiepinEntity entity) {
        return deliverSingleJob(entity, false);
    }

    public SingleDeliverResult deliverSingleJob(LiepinEntity entity, boolean enforceGlobalBlacklistGuard) {
        if (entity == null || entity.getJobId() == null) {
            return new SingleDeliverResult(false, "未投递", "岗位记录不存在");
        }
        if (shouldStop()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已取消本次沟通");
        }
        String url = normalizeJobLink(entity.getJobLink());
        if (url == null || url.isBlank()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "该岗位缺少猎聘详情链接，请先刷新采集或前往官网沟通");
        }
        if ("已投递".equals(entity.getDeliveryStatus()) || Integer.valueOf(1).equals(entity.getDelivered())) {
            return new SingleDeliverResult(true, "已投递", "该岗位已标记为已沟通/已投递");
        }

        ElementHandle clickedHandle = null;
        boolean clickStarted = false;
        try {
            page.navigate(url, new Page.NavigateOptions()
                    .setTimeout(30_000)
                    .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
            // 详情和操作区可能分批加载。只等当前页面，不刷新或重复发送。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            page.waitForTimeout(1_000);
            Locator primaryActionScope;
            Locator chatBtn;
            while (true) {
                SingleDeliverResult interrupted = checkDetailBeforeChat(entity);
                if (interrupted != null) return interrupted;
                primaryActionScope = resolveDetailPrimaryActionScope(page);
                if (isAlreadyChattedButtonVisible(primaryActionScope)) {
                    if (!isDetailPageMatchingJob(safeUrl(page), entity.getJobId())) return changedDetail(entity);
                    if (liepinService != null) liepinService.syncAlreadyDelivered(entity.getJobId());
                    return new SingleDeliverResult(true, "已投递", "猎聘详情页沟通按钮显示「继续聊/已沟通」，已同步为已投递");
                }
                chatBtn = findDetailChatButton(page, primaryActionScope);
                if (chatBtn != null) break;
                if (System.nanoTime() >= deadline) {
                    SingleDeliverResult lastCheck = checkDetailBeforeChat(entity);
                    if (lastCheck != null) return lastCheck;
                    boolean hasActions = primaryActionScope != null;
                    recordDetailResult(hasActions ? "LIEPIN_CHAT_UNAVAILABLE" : "LIEPIN_ACTIONS_MISSING", false);
                    return new SingleDeliverResult(false, safeDeliveryStatus(entity), hasActions
                            ? "猎聘「聊一聊」按钮暂不可用，未发起沟通，请打开原页查看"
                            : "未找到猎聘岗位操作区，未发起沟通，请打开原页查看");
                }
                page.waitForTimeout(400);
            }

            // 顺手补抓一次详情 JD
            LiepinEntity postEnrichCandidate = copyEntityForDetailCheck(entity);
            try {
                enrichDetailFromCurrentPage(page, entity.getJobId(), postEnrichCandidate);
            } catch (Exception ignored) {}

            if (enforceGlobalBlacklistGuard) {
                LiepinEntity dbRefreshed = liepinService != null && entity.getJobId() != null
                        ? liepinService.getLiepinJobById(entity.getJobId()) : null;
                if (dbRefreshed != null && isBlank(postEnrichCandidate.getJobDescription())
                        && !isBlank(dbRefreshed.getJobDescription())) {
                    postEnrichCandidate.setJobDescription(dbRefreshed.getJobDescription());
                }
                SingleDeliverResult blacklisted = checkBatchGlobalBlacklistBeforeDeliver(postEnrichCandidate, entity);
                if (blacklisted != null) {
                    log.info("猎聘批量沟通补抓详情后跳过（{}）：{} - {} (jobId={})",
                            blacklisted.message(), entity.getCompName(), entity.getJobTitle(), entity.getJobId());
                    return blacklisted;
                }
            }

            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消沟通");
            }

            // 点击前先清理遗留聊天窗并记录旧窗状态 + 绑定稳定 DOM 句柄（按钮文案变「继续聊」后原 Locator 会失效）
            closeChatOverlayIfPresent(page);
            boolean chatOverlayPreExisting = isChatOverlayVisible(page);
            clickedHandle = safeElementHandle(chatBtn);

            chatBtn.scrollIntoViewIfNeeded();
            // 滚动定位后、点击前再次检查停止标志，堵住滚动期间停止仍触发点击的竞态窗口
            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在滚动后取消点击");
            }
            SingleDeliverResult interrupted = checkDetailBeforeChat(entity);
            if (interrupted != null) return interrupted;
            if (clickedHandle == null || !isUsableDetailChat(chatBtn)
                    || !Boolean.TRUE.equals(chatBtn.evaluate("(el, original) => el === original", clickedHandle))
                    || !isDetailPageMatchingJob(safeUrl(page), entity.getJobId())) return changedDetail(entity);
            if (shouldStop()) return new SingleDeliverResult(false, safeDeliveryStatus(entity),
                    "已停止，未发起沟通", DeliveryBlock.NONE, true);
            if (enforceGlobalBlacklistGuard) {
                SingleDeliverResult preClickBlocked = checkBatchGlobalBlacklistBeforeDeliver(postEnrichCandidate, entity);
                if (preClickBlocked != null) {
                    log.info("猎聘批量沟通点击前黑名单变更跳过（{}）：{} - {} (jobId={})",
                            preClickBlocked.message(), entity.getCompName(), entity.getJobTitle(), entity.getJobId());
                    return preClickBlocked;
                }
            }
            if (liepinService != null) {
                liepinService.recordDeliverAttempt();
            }
            if (shouldStop()) {
                return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已收到停止请求，已在点击前取消沟通");
            }
            DeliveryAttempt.submit("正在发起沟通");
            clickStarted = true;
            clickedHandle.click(new ElementHandle.ClickOptions().setTimeout(10_000));
            DeliveryAttempt.receipt();
            waitForChatOverlayBriefly(page);

            // 原按钮可能已被替换，不能让同一位置的新按钮或推荐位充当本次回执。
            if (!isDetailPageMatchingJob(safeUrl(page), entity.getJobId())) {
                return new SingleDeliverResult(false, "待核对", "沟通后页面已切换，请在猎聘核对沟通记录，勿重复发送",
                        findDeliveryBlock(page));
            }
            ChatOutcome outcome = evaluateChatOutcome(page, chatBtn, clickedHandle, primaryActionScope, chatOverlayPreExisting);
            if (outcome.state() == ChatState.CONFIRMED_SUCCESS) {
                closeChatOverlayIfPresent(page);
                if (liepinService != null) {
                    liepinService.markDelivered(entity.getJobId());
                }
                return new SingleDeliverResult(true, "已投递",
                        "已向猎聘岗位【" + safeStr(entity.getCompName()) + " - " + safeStr(entity.getJobTitle()) + "】发起聊一聊");
            }
            if (outcome.state() == ChatState.EXPLICIT_FAILURE) {
                return new SingleDeliverResult(false, "投递失败", outcome.message(), outcome.block());
            }
            return new SingleDeliverResult(false, "待核对", outcome.message());
        } catch (Exception e) {
            log.error("猎聘单岗聊一聊失败 (jobId={}): {}", entity.getJobId(), e.getMessage());
            if (clickStarted) return new SingleDeliverResult(false, "待核对",
                    "沟通过程中断，请在猎聘核对沟通记录，勿重复发送", findDeliveryBlock(page));
            return new SingleDeliverResult(false, "投递失败",
                    com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "猎聘单岗沟通失败"),
                    findDeliveryBlock(page));
        } finally {
            if (clickedHandle != null) {
                try { clickedHandle.dispose(); } catch (RuntimeException ignored) {}
            }
        }
    }

    private SingleDeliverResult checkDetailBeforeChat(LiepinEntity entity) {
        if (shouldStop()) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "已停止，未发起沟通", DeliveryBlock.NONE, true);
        }
        DeliveryBlock block = findDeliveryBlock(page);
        if (block != DeliveryBlock.NONE) {
            return new SingleDeliverResult(false, safeDeliveryStatus(entity), "猎聘要求登录或安全验证，本次未沟通", block);
        }
        if (!isDetailPageMatchingJob(safeUrl(page), entity.getJobId())) return changedDetail(entity);
        boolean closed = isClosedOrPausedJobPage(page);
        if (!isDetailPageMatchingJob(safeUrl(page), entity.getJobId())) return changedDetail(entity);
        if (!closed) return null;
        if (liepinService != null) liepinService.markLiepinJobClosedWithoutTouchingUpdatedAt(entity.getJobId());
        recordDetailResult("LIEPIN_CLOSED_SKIP", true);
        return new SingleDeliverResult(false, safeDeliveryStatus(entity),
                "猎聘显示该职位已下线或暂停招聘，已自动标记为停招并跳过", DeliveryBlock.NONE, true, true);
    }

    private SingleDeliverResult changedDetail(LiepinEntity entity) {
        return new SingleDeliverResult(false, safeDeliveryStatus(entity), "猎聘岗位或操作按钮已变化，已取消沟通");
    }

    private void recordDetailResult(String code, boolean skipped) {
        if (diagnosticsService == null || !diagnosticsService.isDetailedEnabled()) return;
        diagnosticsService.record("liepin", BrowserDiagnosticsService.CAT_DELIVER_DIAG,
                skipped ? "INFO" : "WARN", code, "猎聘岗位沟通检查", Map.of());
    }

    /** 兼容 2 参调用（默认无预存聊天窗、无独立句柄）。 */
    ChatOutcome evaluateChatOutcome(Page targetPage, Locator clickedBtn) {
        return evaluateChatOutcome(targetPage, clickedBtn, null, null, false);
    }

    /**
     * 单岗与批量共用的精确三态回执判定：
     * 1. 先检查登录/风控跳转；
     * 2. 再检查本次点击的按钮自身（通过点击前绑定的稳定 DOM 句柄或作用域）是否已变为「继续聊 / 已沟通」；
     * 3. 再仅在弹窗/toast/alert 容器内检查明确失败（防止页面上已打开的旧聊天窗盖过本次失败提示）；
     * 4. 再检查本次新弹出的 IM 聊天窗（非预存旧窗）或明确「沟通成功 / 打招呼成功」回执；
     * 5. 其余归为 UNCONFIRMED，绝不盲判已投。
     */
    ChatOutcome evaluateChatOutcome(
            Page targetPage,
            Locator clickedBtn,
            ElementHandle clickedHandle,
            Locator actionScope,
            boolean chatOverlayPreExisting
    ) {
        DeliveryBlock block = findDeliveryBlock(targetPage);
        if (block != DeliveryBlock.NONE) {
            recordBlock(block);
            return new ChatOutcome(ChatState.EXPLICIT_FAILURE,
                    block.loginExpired() ? "猎聘登录态已失效，请重新登录后重试" : "点击聊一聊后触发猎聘安全验证，未完成沟通", block);
        }

        // 优先检查本次目标按钮自身状态变化（即使按钮文案从「聊一聊」变成「继续聊」也能通过稳定句柄准确捕获）
        if (hasButtonTransitionedToChatted(clickedBtn, clickedHandle, actionScope)) {
            return new ChatOutcome(ChatState.CONFIRMED_SUCCESS, "猎聘沟通按钮已切换为「继续聊/已沟通」");
        }

        // 在检查全局聊天窗前先检测明确失败弹窗/toast，避免旧聊天窗掩盖本次「上限/简历不完整」失败
        String explicitFailure = detectScopedChatFailure(targetPage);
        if (explicitFailure != null) {
            return new ChatOutcome(ChatState.EXPLICIT_FAILURE, explicitFailure,
                    isLimit ? DeliveryBlock.LIMIT_REACHED : DeliveryBlock.NONE);
        }

        if ((!chatOverlayPreExisting && isChatOverlayVisible(targetPage)) || hasExplicitChatSuccessToast(targetPage)) {
            return new ChatOutcome(ChatState.CONFIRMED_SUCCESS, "已确认猎聘聊一聊发起成功");
        }

        return new ChatOutcome(
                ChatState.UNCONFIRMED,
                "已点击猎聘「聊一聊」按钮，但未检测到聊天窗口或「继续聊」状态回执，为防误判暂未标记已投；请前往猎聘原页核对"
        );
    }

    private Locator resolveDetailPrimaryActionScope(Page targetPage) {
        String[] scopeSelectors = {
                "section.job-apply-container",
                ".job-apply-container",
                "[class*='job-apply-content']",
                "[class*='job-detail-header']",
                ".name-job-box",
                ".job-header-box"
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

    private boolean isAlreadyChattedButtonVisible(Locator primaryActionScope) {
        if (primaryActionScope == null) return false;
        String sel = "button:has-text('继续聊'), a:has-text('继续聊'), " +
                "button:has-text('已沟通'), a:has-text('已沟通'), " +
                "button:has-text('已投递'), a:has-text('已投递')";
        try {
            Locator matches = primaryActionScope.locator(sel);
            int count = Math.min(matches.count(), 12);
            for (int i = 0; i < count; i++) {
                Locator button = matches.nth(i);
                if (isVisibleSafe(button) && !isInsideRecommendationSection(button)) return true;
            }
            return false;
        } catch (Exception ignored) {
            return false;
        }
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

    static final String CHAT_ACTIONS = "button:has-text('聊一聊'), a:has-text('聊一聊'), "
            + "button:has-text('立即沟通'), a:has-text('立即沟通'), "
            + "[class*='chat-btn']:has-text('聊'), [class*='apply-btn']:has-text('聊'), button.ant-btn-primary:has-text('聊')";

    private boolean isUsableDetailChat(Locator button) {
        if (!isVisibleSafe(button) || isInsideRecommendationSection(button) || !button.isEnabled()
                || "true".equalsIgnoreCase(button.getAttribute("aria-disabled"))) return false;
        String text = safeStr(button.textContent()).replaceAll("\\s+", "");
        return "聊一聊".equals(text) || "立即沟通".equals(text) || "立即聊".equals(text)
                || "立即聊一聊".equals(text) || "在线聊".equals(text);
    }

    private Locator findDetailChatButton(Page targetPage, Locator primaryActionScope) {
        if (primaryActionScope != null) {
            Locator button = firstUsableChat(primaryActionScope.locator(CHAT_ACTIONS));
            if (button != null) return button;
        }
        return firstUsableChat(targetPage.locator(CHAT_ACTIONS));
    }

    private Locator firstUsableChat(Locator matches) {
        int count = Math.min(matches.count(), 12);
        for (int i = 0; i < count; i++) {
            Locator button = matches.nth(i);
            if (isUsableDetailChat(button)) return button;
        }
        return null;
    }

    private boolean hasButtonTransitionedToChatted(Locator clickedBtn, ElementHandle clickedHandle, Locator actionScope) {
        // 1. 稳定 DOM 句柄优先：即使原按钮文案从「聊一聊」切换成「继续聊」，节点引用仍然有效
        if (clickedHandle != null) {
            try {
                String txt = clickedHandle.textContent();
                if (txt != null && (txt.contains("继续聊") || txt.contains("已沟通") || txt.contains("已投递"))) {
                    return true;
                }
                String cls = clickedHandle.getAttribute("class");
                if (cls != null && (cls.contains("chatted") || cls.contains("is-applied") || cls.contains("delivered"))) {
                    return true;
                }
            } catch (Exception ignored) {}
        }
        // 2. 兼容原 Locator 检查（单测 Mock 或稳定选择器场景）
        if (clickedHandle == null && clickedBtn != null) {
            try {
                if (clickedBtn.count() > 0) {
                    String txt = clickedBtn.textContent();
                    if (txt != null && (txt.contains("继续聊") || txt.contains("已沟通") || txt.contains("已投递"))) {
                        return true;
                    }
                    String cls = clickedBtn.getAttribute("class");
                    if (cls != null && (cls.contains("chatted") || cls.contains("is-applied") || cls.contains("delivered"))) {
                        return true;
                    }
                }
            } catch (Exception ignored) {}
        }
        // 3. 若按钮节点被框架重渲染替换，在当前主操作区或当前卡片作用域内核验「继续聊/已沟通」
        return isAlreadyChattedButtonVisible(actionScope);
    }

    private boolean isChatOverlayVisible(Page targetPage) {
        try {
            Locator chatHeader = targetPage.locator(
                    CHAT_HEADER + ", [class*='__im_basic__'][class*='chat'], [class*='im-chat-window'], [class*='im_basic__contacts']"
            ).first();
            return chatHeader.count() > 0 && isVisibleSafe(chatHeader);
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean hasExplicitChatSuccessToast(Page targetPage) {
        try {
            Locator receipt = targetPage.locator(
                    "[role='dialog']:has-text('沟通成功'), [role='dialog']:has-text('打招呼成功'), [role='dialog']:has-text('投递成功'), " +
                    ".ant-modal:has-text('沟通成功'), .ant-modal:has-text('打招呼成功'), .ant-modal:has-text('投递成功'), " +
                    ".ant-message:has-text('沟通成功'), .ant-message:has-text('打招呼成功'), .ant-message:has-text('投递成功'), " +
                    "[class*='toast']:has-text('沟通成功'), [class*='toast']:has-text('打招呼成功'), [class*='toast']:has-text('投递成功')"
            ).first();
            return receipt.count() > 0 && isVisibleSafe(receipt);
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

    private String detectScopedChatFailure(Page targetPage) {
        try {
            // 严格限定在弹窗 / alert / AntD modal / message / notification / toast 容器内检测失败，绝不扫整页普通 div
            String containerSel = "[role='dialog'], [role='alert'], .ant-modal, .ant-modal-content, " +
                    ".ant-message, .ant-notification, [class*='modal'], [class*='dialog'], [class*='toast']";
            Locator containers = targetPage.locator(containerSel);
            int n = Math.min(containers.count(), 20);
            for (int i = 0; i < n; i++) {
                Locator el = containers.nth(i);
                if (!isVisibleSafe(el)) continue;
                String txt = el.textContent();
                if (txt == null || txt.isBlank()) continue;
                String compact = txt.trim().replaceAll("\\s+", " ");
                if (compact.contains("达到上限") || compact.contains("沟通次数已用完") || compact.contains("今日已达上限")) {
                    isLimit = true;
                    return "猎聘今日沟通次数已达上限";
                }
                if (compact.contains("简历不完整") || compact.contains("完善简历") || compact.contains("创建简历")
                        || compact.contains("无法沟通") || compact.contains("暂无法沟通")
                        || compact.contains("停止招聘") || compact.contains("职位已下线") || compact.contains("职位已关闭")
                        || compact.contains("已暂停招聘") || compact.contains("沟通失败") || compact.contains("投递失败")) {
                    return "猎聘提示未能发起沟通：" + (compact.length() > 60 ? compact.substring(0, 60) : compact);
                }
            }
        } catch (Exception ignored) {}
        return null;
    }

    private void waitForChatOverlayBriefly(Page targetPage) {
        try {
            targetPage.waitForSelector(CHAT_HEADER, new Page.WaitForSelectorOptions().setTimeout(3000));
        } catch (Exception ignored) {
            PlaywrightUtil.sleep(1);
        }
    }

    private void closeChatOverlayIfPresent(Page targetPage) {
        try {
            Locator close = targetPage.locator(CHAT_CLOSE).first();
            if (close.count() > 0 && isVisibleSafe(close)) {
                PlaywrightUtil.sleep(1);
                close.click(new Locator.ClickOptions().setTimeout(3000));
            }
        } catch (Exception e) {
            log.debug("关闭猎聘聊天窗口时出现轻微异常（不影响沟通结果）: {}", e.getMessage());
        }
    }

    private static boolean isSearchApi(String url) {
        return url != null && url.contains("com.liepin.searchfront4c.pc-search-job")
                && !url.contains("pc-search-job-cond-init");
    }

    private void resetSearchPage() {
        lastPageApiEntities.clear();
        interceptedJobsById.clear();
    }

    private void handleSearchText(String url, String text) {
        if (!isSearchApi(url)) return;
        List<LiepinEntity> parsed = parseSearchApiJson(text);
        if (parsed.isEmpty()) return;
        resetSearchPage();
        lastPageApiEntities.addAll(parsed);
        for (LiepinEntity e : parsed) {
            if (e.getJobId() != null) interceptedJobsById.put(e.getJobId(), e);
        }
        log.debug("拦截到猎聘搜索接口 {} 条岗位数据", parsed.size());
    }

    private void handleSearchApiResponse(Response response) {
        try {
            String url = response.url();
            if (isSearchApi(url) && response.status() == 200) {
                String contentType = null;
                try { contentType = response.headers().get("content-type"); } catch (Exception ignored) {}
                if (contentType == null || contentType.contains("application/json")) {
                    handleSearchText(url, response.text());
                }
            }
        } catch (Exception e) {
            log.debug("解析猎聘搜索接口响应异常: {}", e.getMessage());
        }
    }

    /**
     * 纯静态解析猎聘 PC 搜索 JSON（支持 data.data.jobCardList 与 data.jobCardList），
     * 补齐 JSON 数组标签、融资阶段、商圈与招聘者活跃态，便于单测直接覆盖。
     */
    public static List<LiepinEntity> parseSearchApiJson(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        List<LiepinEntity> results = new ArrayList<>();
        try {
            JsonNode root = OBJECT_MAPPER.readTree(json);
            JsonNode cardList = root.path("data").path("data").path("jobCardList");
            if (!cardList.isArray()) {
                cardList = root.path("data").path("jobCardList");
            }
            if (!cardList.isArray()) {
                return results;
            }
            for (JsonNode item : cardList) {
                JsonNode job = item.path("job");
                JsonNode comp = item.path("comp");
                JsonNode recruiter = item.path("recruiter");

                Long jobId = readLong(job.path("jobId"));
                if (jobId == null) continue;

                LiepinEntity entity = new LiepinEntity();
                entity.setJobId(jobId);
                entity.setJobTitle(readText(job.path("title")));
                entity.setJobLink(normalizeJobLink(readText(job.path("link"))));
                entity.setJobSalaryText(readText(job.path("salary")));
                String dq = readText(job.path("dq"));
                entity.setJobArea(dq);
                entity.setBusinessDistrict(extractDistrictFromDq(dq));
                entity.setJobEduReq(readText(job.path("requireEduLevel")));
                entity.setJobExpReq(readText(job.path("requireWorkYears")));
                entity.setJobPublishTime(readText(job.path("refreshTime")));

                // 岗位标签统一序列化为 JSON 数组字符串
                List<String> labelList = new ArrayList<>();
                JsonNode labelsNode = job.path("labels");
                if (labelsNode.isArray()) {
                    for (JsonNode lbl : labelsNode) {
                        String t = readText(lbl);
                        if (t != null && !labelList.contains(t)) {
                            labelList.add(t);
                        }
                    }
                }
                if (!labelList.isEmpty()) {
                    try {
                        entity.setJobLabels(OBJECT_MAPPER.writeValueAsString(labelList));
                    } catch (Exception ignored) {}
                }

                entity.setCompId(readLong(comp.path("compId")));
                entity.setCompName(readText(comp.path("compName")));
                entity.setCompIndustry(readText(comp.path("compIndustry")));
                entity.setCompScale(readText(comp.path("compScale")));
                entity.setFinancingStage(readText(comp.path("compStage")));

                entity.setHrId(readText(recruiter.path("recruiterId")));
                entity.setHrName(readText(recruiter.path("recruiterName")));
                entity.setHrTitle(readText(recruiter.path("recruiterTitle")));
                entity.setHrImId(readText(recruiter.path("imId")));
                String activeText = firstNonBlank(
                        readText(recruiter.path("imShowText")),
                        readText(recruiter.path("activeText")),
                        readText(recruiter.path("activeStatus")),
                        readText(recruiter.path("recruiterActiveText"))
                );
                if (activeText == null && recruiter.path("imStatus").asBoolean(false)) {
                    activeText = "在线";
                }
                if (activeText != null) {
                    entity.setHrActiveStatus(activeText);
                }
                if (recruiter.path("chatted").asBoolean(false)) {
                    entity.setDeliveryStatus("已投递");
                }

                results.add(entity);
            }
        } catch (Exception e) {
            log.debug("解析猎聘搜索 JSON 失败: {}", e.getMessage());
        }
        return results;
    }

    private void collectByKeyword(String keyword, ExecutionMode mode, boolean effectiveAutoDeliver) {
        if (BackgroundReads.active()) {
            if (effectiveAutoDeliver) throw new IllegalStateException("只读巡检禁止自动联系");
            String term = keyword == null ? "" : keyword.replace("\"", "").trim();
            if (term.isEmpty()) return;
            String searchUrl = getSearchUrl() + "&key=" + URLEncoder.encode(term, StandardCharsets.UTF_8);
            BackgroundReads.searchText(page, searchUrl, this::resetSearchPage, Liepin::isSearchApi, this::handleSearchText,
                    () -> collectSearchResults(keyword, mode, effectiveAutoDeliver, true));
        } else {
            collectSearchResults(keyword, mode, effectiveAutoDeliver, false);
        }
    }

    private void collectSearchResults(String keyword, ExecutionMode mode, boolean effectiveAutoDeliver, boolean loaded) {
        String cleanKeyword = keyword == null ? "" : keyword.replace("\"", "").trim();
        if (cleanKeyword.isEmpty()) return;

        int maxScanForKeyword = mode == ExecutionMode.MONITOR_SCAN
                ? Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorScan(),
                        config.getMonitorMaxScan() != null ? config.getMonitorMaxScan() : LiepinConfig.DEFAULT_MONITOR_MAX_SCAN))
                : Math.max(0, Math.min(com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullScan(),
                        config.getFullMaxScan() != null ? config.getFullMaxScan() : LiepinConfig.DEFAULT_FULL_MAX_SCAN));
        int baseModeMaxPages = mode == ExecutionMode.MONITOR_SCAN ? 5 : 20;
        int modeMaxPages = com.zeqi.worker.utils.CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                ? Math.max(baseModeMaxPages, Math.min(500, (maxScanForKeyword + 19) / 20 + 2))
                : baseModeMaxPages;
        int scannedForKeyword = 0;
        int consecutiveEmptyPages = 0;

        try {
            if (!loaded) resetSearchPage();
            maxPage = modeMaxPages;
            String encodedKw = URLEncoder.encode(cleanKeyword, StandardCharsets.UTF_8);
            String targetUrl = getSearchUrl() + "&key=" + encodedKw;
            log.info("开始采集猎聘关键词: {} (mode={}, maxScan={}, autoDeliver={})",
                    cleanKeyword, mode, maxScanForKeyword, effectiveAutoDeliver);
            if (!loaded) {
                page.navigate(targetUrl, new Page.NavigateOptions().setTimeout(30_000)
                        .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                PlaywrightUtil.sleep(2);
            }

            if (checkAndRecordBlock(page)) {
                log.warn("猎聘导航搜索页命中{}", hitLoginExpired ? "登录失效" : "安全验证");
                return;
            }

            try {
                if (awaitSelector(page, PAGINATION_BOX, 8000, true)) {
                    String last = BackgroundReads.read(this::lastPageNumber);
                    int parsed = Integer.parseInt(last.trim());
                    if (parsed >= 1) maxPage = Math.min(parsed, modeMaxPages);
                }
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception ignored) {
                maxPage = Math.min(maxPage, modeMaxPages);
            }

            int pageLimit = Math.min(maxPage, modeMaxPages);
            for (int pageIdx = 0; pageIdx < pageLimit && scannedForKeyword < maxScanForKeyword; pageIdx++) {
                if (shouldStop()) {
                    stoppedByUser = true;
                    return;
                }
                if (isBlocked()) {
                    return;
                }

                var checkClick = BackgroundReads.guard();
                BackgroundReads.read(() -> { closeSubscribePopupIfPresent(checkClick); return null; });

                sendProgress(String.format("正在采集「%s」第 %d 页（已扫 %d 岗）", cleanKeyword, pageIdx + 1, scannedCount),
                        pageIdx + 1, pageLimit);

                int remainingBudget = maxScanForKeyword == Integer.MAX_VALUE
                        ? Integer.MAX_VALUE
                        : Math.max(0, maxScanForKeyword - scannedForKeyword);
                int processed = collectCurrentPage(cleanKeyword, remainingBudget, effectiveAutoDeliver);
                if (processed < 0 || isBlocked() || stoppedByUser) {
                    break;
                }
                consecutiveEmptyPages = processed == 0 ? consecutiveEmptyPages + 1 : 0;
                if (consecutiveEmptyPages >= 2) {
                    log.warn("猎聘关键词【{}】连续两页未采到岗位，停止翻页", cleanKeyword);
                    break;
                }
                scannedForKeyword += processed;
                if (scannedForKeyword >= maxScanForKeyword) {
                    log.info("猎聘关键词【{}】已达本轮上限 {} 岗，结束翻页", cleanKeyword, maxScanForKeyword);
                    break;
                }

                pauseScan(2000);
                if (checkAndRecordBlock(page)) {
                    break;
                }

                if (pageIdx + 1 >= pageLimit) break;
                resetSearchPage();
                if (BackgroundReads.active()) {
                    if (!BackgroundReads.clickText(page, () -> clickNextPageIfAvailable(checkClick), Liepin::isSearchApi,
                            this::handleSearchText, 3000)) break;
                } else if (!clickNextPageIfAvailable(null)) break;
                pauseScan(2000);
                if (checkAndRecordBlock(page)) {
                    log.warn("猎聘翻页后命中{}", hitLoginExpired ? "登录失效" : "安全验证");
                    break;
                }
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception e) {
            log.error("采集猎聘关键词【{}】出现异常", cleanKeyword, e);
        }
    }

    private void pauseScan(int millis) {
        // 固定停顿改随机区间 [millis, millis*1.5]，只慢不快，降频率护账号
        long pause = PlaywrightUtil.randomPauseMs(millis);
        if (BackgroundReads.active()) BackgroundReads.pause(page, (int) pause);
        else PlaywrightUtil.sleepMs(pause);
    }

    /** 仅在控制线程做一次即时查询，等待留给当前巡检线程。 */
    private static boolean awaitSelector(Page target, String selector, int timeout, boolean visible) {
        if (!BackgroundReads.active()) {
            target.waitForSelector(selector, new Page.WaitForSelectorOptions().setTimeout(timeout)
                    .setState(visible ? WaitForSelectorState.VISIBLE : WaitForSelectorState.ATTACHED));
            return true;
        }
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeout);
        do {
            if (BackgroundReads.read(() -> {
                var matches = target.locator(selector);
                return visible ? matches.first().isVisible() : matches.count() > 0;
            })) return true;
            BackgroundReads.pause(target, 100);
        } while (System.nanoTime() < deadline);
        return false;
    }

    // 浏览器只提取标量。卡片 ID 中可能含 URL 编码的 JSON，留在本轮平台线程解析。
    private record CardSnapshot(boolean visible, String chat, String ext, String scm,
                                String href, String title, String company) {
        Long jobId() {
            Long id = extractJobIdFromTlgExt(chat);
            if (id == null) id = extractJobIdFromTlgExt(ext);
            if (id != null) return id;
            for (Pattern pattern : List.of(JOB_ID_SCM_PATTERN, JOB_ID_CID_PATTERN, JOB_ID_URL_PATTERN)) {
                Matcher m = pattern.matcher(safeStr(pattern == JOB_ID_URL_PATTERN ? href : scm));
                if (m.find()) {
                    try { return Long.valueOf(m.group(1)); }
                    catch (NumberFormatException ignored) { /* 无效编号不能作为岗位身份 */ }
                }
            }
            return null;
        }

        LiepinEntity fallback(Long id) {
            var entity = new LiepinEntity();
            entity.setJobId(id);
            entity.setJobLink(normalizeJobLink(href));
            if (!isBlank(title)) entity.setJobTitle(title.trim());
            if (!isBlank(company)) entity.setCompName(company.trim());
            return entity;
        }
    }

    @SuppressWarnings("unchecked")
    private List<CardSnapshot> readCards() {
        var rows = BackgroundReads.read(() -> (List<Map<String, Object>>) page.locator(JOB_CARDS).evaluateAll("""
                cards => cards.map(card => {
                    const chat = card.querySelector("[data-tlg-elem-id='c_pc_search_job_listcard_chat_btn']");
                    const link = card.querySelector("a[href*='/job/'], a[href*='/a/']");
                    const title = card.querySelector("[class*='job-title'], .job-title-box, [data-nick='job-detail-job-info'] [title]");
                    const company = card.querySelector("[class*='company-name'], .company-name");
                    return {
                        visible: card.getClientRects().length > 0 && getComputedStyle(card).visibility === 'visible',
                        chat: chat?.getAttribute('data-tlg-ext'), ext: card.getAttribute('data-tlg-ext'),
                        scm: card.getAttribute('data-tlg-scm'), href: link?.getAttribute('href'),
                        title: link?.textContent?.trim() || title?.getAttribute('title') || title?.textContent,
                        company: company?.textContent
                    };
                })
                """));
        return rows.stream().map(row -> new CardSnapshot(Boolean.TRUE.equals(row.get("visible")),
                (String) row.get("chat"), (String) row.get("ext"), (String) row.get("scm"),
                (String) row.get("href"), (String) row.get("title"), (String) row.get("company"))).toList();
    }

    private int collectCurrentPage(String keyword, int remainingBudget, boolean effectiveAutoDeliver) {
        try {
            // 先检测风控/登录页，再等待卡片挂载
            if (checkAndRecordBlock(page)) {
                return -1;
            }

            boolean cardsMounted = false;
            try {
                cardsMounted = awaitSelector(page, JOB_CARDS, 12_000, false);
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception waitEx) {
                if (checkAndRecordBlock(page)) {
                    return -1;
                }
                if (lastPageApiEntities.isEmpty()) {
                    log.warn("等待猎聘岗位卡片超时且未拦截到搜索接口数据: {}", waitEx.getMessage());
                    return 0;
                }
            }

            // 若接口数据尚未到达，短暂等待最多 3 秒
            if (lastPageApiEntities.isEmpty() && !BackgroundReads.active()) {
                try {
                    page.waitForResponse(r -> {
                        try {
                            return isSearchApi(r.url()) && r.status() == 200;
                        } catch (Exception ignored) { return false; }
                    }, new Page.WaitForResponseOptions().setTimeout(3000), () -> {});
                } catch (Exception ignored) {}
            }

            if (checkAndRecordBlock(page)) {
                return -1;
            }

            int cooldownHours = config.getMonitorDetailCooldownHours() != null
                    ? config.getMonitorDetailCooldownHours() : LiepinConfig.DEFAULT_MONITOR_DETAIL_COOLDOWN_HOURS;
            LocalDateTime cooldownCutoff = LocalDateTime.now().minusHours(Math.max(1, cooldownHours));
            Set<String> starredWatchKeys = loadStarredWatchKeys();

            List<PageJob> pageJobs = new ArrayList<>();
            List<LiepinEntity> detailCandidates = new ArrayList<>();
            int processedCount = 0;

            List<CardSnapshot> snapshots = cardsMounted && BackgroundReads.active() ? readCards() : List.of();
            // 独占沟通流程需要在实际点击前按岗位身份重新定位，纯采集不传递 Locator。
            Locator cards = !BackgroundReads.active() && cardsMounted ? page.locator(JOB_CARDS) : null;
            int cardCount = cards == null ? snapshots.size() : cards.count();
            List<LiepinEntity> apiSnapshot = new ArrayList<>(lastPageApiEntities);

            if (cardCount > 0) {
                int limitCount = Math.min(cardCount, remainingBudget);
                log.info("猎聘当前页检测到 {} 卡片（接口 {} 条），本轮最多处理 {} 岗", cardCount, apiSnapshot.size(), limitCount);

                int visibleCardIndex = 0;
                for (int i = 0; i < cardCount && processedCount < remainingBudget; i++) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }

                    CardSnapshot snapshot = cards == null ? snapshots.get(i) : null;
                    Locator card = cards == null ? null : cards.nth(i);
                    Long cardJobId = snapshot == null ? extractJobIdFromCard(card) : snapshot.jobId();
                    // 2026-12-15 实测基线：登录态 JOB_CARDS 会多命中 2 个隐藏空节点，无 ID 且不可见时直接跳过以免占位
                    if (cardJobId == null && !(snapshot == null ? isVisibleSafe(card) : snapshot.visible())) {
                        continue;
                    }
                    int apiIdx = visibleCardIndex++;
                    boolean ambiguousAlias = cardJobId != null && hasAmbiguousInterceptedAlias(cardJobId);
                    LiepinEntity incoming = (cardJobId != null && !ambiguousAlias) ? resolveInterceptedJobByCardId(cardJobId) : null;
                    if (incoming == null && !ambiguousAlias && apiIdx < apiSnapshot.size()) {
                        LiepinEntity posCandidate = apiSnapshot.get(apiIdx);
                        if (cardJobId == null
                                || cardJobId.equals(posCandidate.getJobId())
                                || (matchesJobIdAlias(cardJobId, posCandidate.getJobId())
                                        && isUniqueAliasInSnapshot(cardJobId, posCandidate.getJobId(), apiSnapshot))) {
                            incoming = posCandidate;
                        }
                    }
                    if (incoming == null && cardJobId != null) {
                        incoming = snapshot == null ? extractFallbackCardEntity(card, cardJobId) : snapshot.fallback(cardJobId);
                    }
                    if (incoming == null || incoming.getJobId() == null) {
                        continue;
                    }

                    if (activeTrackId != null && activeTrackId > 0) {
                        incoming.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                                incoming.getTrackIdsJson(), activeTrackId));
                    }
                    applyActiveSourceFields(incoming);
                    BackgroundReads.checkActive();
                    LiepinService.UpsertObservationResult res =
                            liepinService.upsertObservedJob(incoming, keyword, initialBaselineRun);
                    if (res == null || res.entity() == null) continue;

                    processedCount++;
                    scannedCount++;
                    LiepinEntity saved = res.entity();
                    boolean ignoredOrClosed = Integer.valueOf(1).equals(saved.getUserIgnored())
                            || Integer.valueOf(1).equals(saved.getUserArchived())
                            || "CLOSED_CONFIRMED".equalsIgnoreCase(saved.getObservationStatus());

                    if (res.isNew()) {
                        newJobCount++;
                        if (saved.getJobId() != null) {
                            newJobIds.add(saved.getJobId());
                        }
                    } else {
                        listRefreshedCount++;
                        if (res.changed()) {
                            changeDetectedCount++;
                        }
                    }

                    if (isEligibleForLiepinDetail(saved, res.isNew(), ignoredOrClosed, cooldownCutoff, starredWatchKeys)) {
                        detailCandidates.add(saved);
                    }

                    String effStatus = Integer.valueOf(1).equals(saved.getDelivered())
                            ? "已投递" : (saved.getDeliveryStatus() != null ? saved.getDeliveryStatus() : "未投递");
                    Long verifiedCardJobId = (!ambiguousAlias && cardJobId != null && matchesJobIdAlias(cardJobId, saved.getJobId()))
                            ? cardJobId : null;
                    pageJobs.add(new PageJob(
                            i,
                            saved.getJobId(),
                            saved.getJobTitle(),
                            saved.getCompName(),
                            effStatus,
                            ignoredOrClosed,
                            verifiedCardJobId,
                            saved
                    ));
                }
            } else if (!apiSnapshot.isEmpty()) {
                int limitCount = Math.min(apiSnapshot.size(), remainingBudget);
                log.info("猎聘卡片未挂载但接口返回 {} 条，直接按接口入库 {} 岗", apiSnapshot.size(), limitCount);
                for (int i = 0; i < limitCount; i++) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    LiepinEntity incoming = apiSnapshot.get(i);
                    if (activeTrackId != null && activeTrackId > 0) {
                        incoming.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(
                                incoming.getTrackIdsJson(), activeTrackId));
                    }
                    applyActiveSourceFields(incoming);
                    BackgroundReads.checkActive();
                    LiepinService.UpsertObservationResult res =
                            liepinService.upsertObservedJob(incoming, keyword, initialBaselineRun);
                    if (res == null || res.entity() == null) continue;
                    processedCount++;
                    scannedCount++;
                    LiepinEntity saved = res.entity();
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
                    if (isEligibleForLiepinDetail(saved, res.isNew(), ignoredOrClosed, cooldownCutoff, starredWatchKeys)) {
                        detailCandidates.add(saved);
                    }
                }
            }

            // 低风控受控详情补抓（在独立临时标签页执行），同步回收本轮确认已停招的岗位 ID 以防随后自动沟通误点
            Set<Long> closedThisRound = fetchDetailsWithinBudget(detailCandidates);

            // 若详情补抓期间触发安全验证、登录失效或手动停止，绝不进入当页自动沟通
            if (isBlocked() || stoppedByUser) {
                return -1;
            }

            // 仅当双保险确认开启「自动沟通」时，才执行列表「聊一聊」（跳过已投 / 已忽略 / 已归档 / 已停招 / 无法核实 ID 的卡片）
            if (effectiveAutoDeliver && !pageJobs.isEmpty()) {
                int dailyCap = config.getDailyDeliverLimit() != null
                        ? config.getDailyDeliverLimit()
                        : LiepinConfig.DEFAULT_DAILY_DELIVER_LIMIT;

                for (PageJob pj : pageJobs) {
                    if (shouldStop()) {
                        stoppedByUser = true;
                        return -1;
                    }
                    if (isBlocked() || checkAndRecordBlock(page)) {
                        return -1;
                    }
                    if ("已投递".equals(pj.deliveryStatus()) || pj.skipAutoDeliver()
                            || (pj.jobId() != null && closedThisRound.contains(pj.jobId()))) {
                        continue;
                    }
                    LiepinEntity latestEntity = pj.jobId() != null && liepinService != null
                            ? liepinService.getLiepinJobById(pj.jobId()) : null;
                    if (latestEntity == null) latestEntity = pj.snapshot();
                    List<String> blockReasons = evaluateAutoDeliverBlockReasons(latestEntity);
                    if (!blockReasons.isEmpty()) {
                        log.info("猎聘自动沟通跳过（{}）：{} - {} (jobId={})",
                                String.join("；", blockReasons), pj.companyName(), pj.jobTitle(), pj.jobId());
                        continue;
                    }
                    if (pj.verifiedCardJobId() == null) {
                        log.info("猎聘自动沟通跳过（卡片未核验到一致 jobId）：{} - {} (jobId={})",
                                pj.companyName(), pj.jobTitle(), pj.jobId());
                        continue;
                    }

                    ElementHandle card = safeElementHandle(resolveVerifiedCardForJob(pj.index(), pj.verifiedCardJobId()));
                    if (card == null) {
                        log.info("猎聘自动沟通跳过（沟通前未核对到与 jobId={} 一致的卡片）：{} - {}",
                                pj.jobId(), pj.companyName(), pj.jobTitle());
                        continue;
                    }

                    ElementHandle clickedHandle = null;
                    boolean clickStarted = false;
                    try {
                        // 卡片可能在点击或悬停时重排。标记具体节点，让后续查找始终限于这张卡片。
                        String cardToken = UUID.randomUUID().toString();
                        card.evaluate("(element, token) => element.dataset.zeqiChatCard = token", cardToken);
                        Locator currentJobCard = page.locator("[data-zeqi-chat-card='" + cardToken + "']");
                        if (!matchesJobIdAlias(pj.verifiedCardJobId(), extractJobIdFromCard(currentJobCard))) continue;

                        boolean splitPaneMode = hasVisibleSplitDetailPane(page);
                        Locator actionScope = currentJobCard;
                        Locator button = null;
                        if (splitPaneMode) {
                            // [PIT-05] 猎聘登录前单栏、登录后切换为左右分栏，点击左卡后必须等待右侧 div.search-job-detail-card 切到本岗（2026-12-15 真机实证）
                            Locator detailCard = selectCardAndWaitSplitDetail(currentJobCard, pj.verifiedCardJobId());
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            if (isBlocked()) {
                                return -1;
                            }
                            if (detailCard == null) {
                                log.info("猎聘分栏自动沟通跳过（右侧详情面板未匹配目标岗位）：{} - {} (jobId={})",
                                        pj.companyName(), pj.jobTitle(), pj.jobId());
                                continue;
                            }
                            if (isClosedOrPausedSplitDetailCard(detailCard)) {
                                if (pj.jobId() != null && liepinService != null) {
                                    liepinService.markLiepinJobClosedWithoutTouchingUpdatedAt(pj.jobId());
                                }
                                log.info("猎聘分栏自动沟通跳过（右侧详情面板显示已暂停/停止招聘）：{} - {} (jobId={})",
                                        pj.companyName(), pj.jobTitle(), pj.jobId());
                                continue;
                            }
                            actionScope = detailCard;
                            button = findSplitDetailChatButton(detailCard, pj.verifiedCardJobId());
                        } else {
                            scrollAndHoverCard(currentJobCard);
                            if (shouldStop()) {
                                stoppedByUser = true;
                                return -1;
                            }
                            if (!matchesJobIdAlias(pj.verifiedCardJobId(), extractJobIdFromCard(currentJobCard))) continue;
                            button = findCardChatButton(currentJobCard);
                            if (button == null && hasVisibleSplitDetailPane(page)) {
                                splitPaneMode = true;
                                Locator detailCard = selectCardAndWaitSplitDetail(currentJobCard, pj.verifiedCardJobId());
                                if (shouldStop()) {
                                    stoppedByUser = true;
                                    return -1;
                                }
                                if (isBlocked()) {
                                    return -1;
                                }
                                if (detailCard != null) {
                                    if (isClosedOrPausedSplitDetailCard(detailCard)) {
                                        if (pj.jobId() != null && liepinService != null) {
                                            liepinService.markLiepinJobClosedWithoutTouchingUpdatedAt(pj.jobId());
                                        }
                                        log.info("猎聘分栏自动沟通跳过（右侧详情面板显示已暂停/停止招聘）：{} - {} (jobId={})",
                                                pj.companyName(), pj.jobTitle(), pj.jobId());
                                        continue;
                                    }
                                    actionScope = detailCard;
                                    button = findSplitDetailChatButton(detailCard, pj.verifiedCardJobId());
                                }
                            }
                        }

                        if (button == null) {
                            log.info("猎聘自动沟通跳过（未找到可用「聊一聊」按钮，splitPane={}）：{} - {} (jobId={})",
                                    splitPaneMode, pj.companyName(), pj.jobTitle(), pj.jobId());
                            continue;
                        }
                        String btnText = safeStr(button.textContent()).trim();

                        if (btnText.contains("继续聊") || btnText.contains("已沟通")) {
                            // 仅同步官网已有历史沟通状态，绝不写入今天 delivered_at 以免占用今日新沟通额度
                            if (pj.jobId() != null) {
                                liepinService.syncAlreadyDelivered(pj.jobId());
                            }
                            continue;
                        }
                        if (!btnText.contains("聊一聊") && !btnText.contains("立即沟通")) {
                            continue;
                        }
                        if (button.getAttribute("disabled") != null
                                || "true".equalsIgnoreCase(button.getAttribute("aria-disabled"))) {
                            log.info("猎聘自动沟通跳过（「聊一聊」按钮不可用）：{} - {} (jobId={})",
                                    pj.companyName(), pj.jobTitle(), pj.jobId());
                            continue;
                        }

                        closeChatOverlayIfPresent(page);
                        boolean chatOverlayPreExisting = isChatOverlayVisible(page);
                        clickedHandle = safeElementHandle(button);
                        if (clickedHandle == null) continue;
                        clickedHandle.scrollIntoViewIfNeeded();
                        if (shouldStop()) {
                            stoppedByUser = true;
                            return -1;
                        }
                        if (!isAutoChatTargetStillValid(currentJobCard, splitPaneMode ? actionScope : null, pj.verifiedCardJobId())
                                || !isChatHandleStillActionable(clickedHandle, splitPaneMode, pj.verifiedCardJobId(), pj.jobId())) {
                            continue;
                        }
                        List<String> lateBlocks = recheckAutoDeliverBlocksBeforeClick(latestEntity);
                        if (!lateBlocks.isEmpty()) {
                            log.info("猎聘自动沟通临门跳过（{}）：{} - {} (jobId={})",
                                    String.join("；", lateBlocks), pj.companyName(), pj.jobTitle(), pj.jobId());
                            continue;
                        }
                        if (!liepinService.reserveDeliverAttempt(dailyCap)) {
                            isLimit = true;
                            log.info("猎聘自动沟通尝试已达今日自定义上限 {}", dailyCap);
                            return -1;
                        }
                        if (shouldStop()) {
                            stoppedByUser = true;
                            return -1;
                        }
                        if (!isAutoChatTargetStillValid(currentJobCard, splitPaneMode ? actionScope : null, pj.verifiedCardJobId())
                                || !isChatHandleStillActionable(clickedHandle, splitPaneMode, pj.verifiedCardJobId(), pj.jobId())) {
                            continue;
                        }
                        List<String> finalBlocks = recheckAutoDeliverBlocksBeforeClick(latestEntity);
                        if (!finalBlocks.isEmpty()) {
                            log.info("猎聘自动沟通点击前跳过（{}）：{} - {} (jobId={})",
                                    String.join("；", finalBlocks), pj.companyName(), pj.jobTitle(), pj.jobId());
                            continue;
                        }

                        if (DeliveryAttempt.submissionFrozen()) { stoppedByUser = true; return -1; }
                        clickStarted = true;
                        clickedHandle.click(new ElementHandle.ClickOptions().setTimeout(8000));
                        waitForChatOverlayBriefly(page);

                        boolean sameTargetAfterClick = isAutoChatTargetStillValid(
                                currentJobCard, splitPaneMode ? actionScope : null, pj.verifiedCardJobId());
                        if (!sameTargetAfterClick) {
                            if (checkAndRecordBlock(page)) {
                                return -1;
                            }
                            stoppedByUser = true;
                            log.warn("猎聘自动沟通点击后目标卡片/详情面板身份变化，已暂停本轮避免盲发 ({} - {})",
                                    pj.companyName(), pj.jobTitle());
                            return -1;
                        }

                        ChatOutcome outcome = evaluateChatOutcome(page, null, clickedHandle, actionScope, chatOverlayPreExisting);
                        if (isBlocked() || isLimit) {
                            return -1;
                        }
                        if (outcome.state() == ChatState.UNCONFIRMED) {
                            stoppedByUser = true;
                            log.warn("猎聘自动沟通未确认回执（待核对），已暂停本轮避免连续盲发：{} - {}，原因：{}",
                                    pj.companyName(), pj.jobTitle(), outcome.message());
                            return -1;
                        }
                        if (outcome.state() == ChatState.CONFIRMED_SUCCESS) {
                            closeChatOverlayIfPresent(page);
                            if (pj.jobId() != null) {
                                liepinService.markDelivered(pj.jobId());
                            }
                            deliveredCount++;
                        } else {
                            log.info("猎聘批量沟通未确认成功（state={}，跳过标记已投但已计入当日安全尝试上限）：{} - {}，原因：{}",
                                    outcome.state(), pj.companyName(), pj.jobTitle(), outcome.message());
                        }
                    } catch (Exception clickEx) {
                        if (clickStarted) {
                            checkAndRecordBlock(page);
                            stoppedByUser = true;
                            log.warn("猎聘自动沟通点击后出现异常，已暂停本轮避免盲发 ({}): {}", pj.jobTitle(), clickEx.getMessage());
                            return -1;
                        }
                        log.warn("猎聘自动沟通点击失败，跳过岗位 {}: {}", pj.jobTitle(), clickEx.getMessage());
                    } finally {
                        if (clickedHandle != null) {
                            try { clickedHandle.dispose(); } catch (Exception ignored) {}
                        }
                        try { card.evaluate("element => delete element.dataset.zeqiChatCard"); } catch (Exception ignored) {}
                        try { card.dispose(); } catch (Exception ignored) {}
                    }
                }
            }

            return processedCount;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception e) {
            log.error("采集猎聘当前页失败", e);
            return -1;
        }
    }

    private Set<Long> fetchDetailsWithinBudget(List<LiepinEntity> candidates) {
        Set<Long> closedJobIds = new LinkedHashSet<>();
        if (candidates == null || candidates.isEmpty() || page == null) return closedJobIds;
        int dailyCap = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(
                config.getMonitorDailyDetailLimit(), true);
        int rawRoundCap = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? (config.getMonitorDetailClickLimit() != null ? config.getMonitorDetailClickLimit() : LiepinConfig.DEFAULT_MONITOR_DETAIL_CLICK_LIMIT)
                : (config.getFullDetailClickLimit() != null ? config.getFullDetailClickLimit() : LiepinConfig.DEFAULT_FULL_DETAIL_CLICK_LIMIT);
        int maxAllowedRound = activeExecutionMode == ExecutionMode.MONITOR_SCAN
                ? com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxMonitorDetailClickLimit()
                : com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMaxFullDetailClickLimit();
        int roundCap = Math.max(0, Math.min(rawRoundCap, Math.min(maxAllowedRound, dailyCap)));
        if (roundCap <= 0 || dailyCap <= 0) return closedJobIds;

        for (LiepinEntity job : candidates) {
            if (shouldStop() || isBlocked()) break;
            if (detailClickedCount >= roundCap) break;
            String link = normalizeJobLink(job.getJobLink());
            if (job.getJobId() == null || isBlank(link)) continue;

            if (detailClickedCount > 0) {
                // 详情页补抓保留拟人间隔（2.5~4.0s），避免连续高频新开标签页触发猎聘滑块验证
                pauseScan(2500 + java.util.concurrent.ThreadLocalRandom.current().nextInt(1500));
                if (shouldStop() || isBlocked()) break;
            }
            BackgroundReads.checkActive();
            if (!liepinService.reserveDetailAttempt(dailyCap)) break;
            detailClickedCount++;
            boolean updated = false;
            boolean transientError = false;
            Page detailPage = null;
            try {
                Page target = BackgroundReads.read(this::openWorkPage);
                detailPage = target;
                if (BackgroundReads.active()) BackgroundReads.navigate(target, link, 20);
                else target.navigate(link, new Page.NavigateOptions()
                            .setTimeout(20_000).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                try {
                    if (!awaitSelector(target, "dd[data-selector='job-intro-content'], .job-intro-container dd, .job-description",
                            5000, true)) pauseScan(1000);
                } catch (CancellationException cancelled) {
                    throw cancelled;
                } catch (Exception ignored) {
                    pauseScan(1000);
                }

                if (checkAndRecordBlock(detailPage)) {
                    log.warn("猎聘详情页触发{}，停止本轮详情补抓与自动沟通", hitLoginExpired ? "登录失效" : "安全验证");
                    break;
                }

                String landedUrl = BackgroundReads.read(() -> safeUrl(target));
                if (!isDetailPageMatchingJob(landedUrl, job.getJobId())) {
                    log.warn("猎聘详情页落地 URL 与目标岗位不符，跳过写入与停招判定 (jobId={}, landedUrl={})",
                            job.getJobId(), landedUrl);
                } else if (BackgroundReads.read(() -> isClosedOrPausedJobPage(target))) {
                    if (!BackgroundReads.read(() -> isDetailPageMatchingJob(safeUrl(target), job.getJobId()))) continue;
                    BackgroundReads.checkActive();
                    // 详情页已确认停招后立即加入本轮跳过集合，避免写库遇锁异常时后续列表循环仍触发自动「聊一聊」
                    closedJobIds.add(job.getJobId());
                    liepinService.markLiepinJobClosedWithoutTouchingUpdatedAt(job.getJobId());
                    updated = true;
                    log.info("猎聘详情页显示已暂停/下线，已同步观测态为 CLOSED (jobId={})", job.getJobId());
                } else {
                    updated = enrichDetailFromCurrentPage(detailPage, job.getJobId());
                    if (!updated) {
                        log.warn("猎聘详情页已打开但未提取到有效 JD/简介 (jobId={}, url={})", job.getJobId(), landedUrl);
                    }
                }
            } catch (CancellationException cancelled) {
                transientError = true;
                throw cancelled;
            } catch (Exception e) {
                transientError = true;
                log.warn("补抓猎聘岗位详情失败 (jobId={}): {}", job.getJobId(), e.getMessage());
            } finally {
                if (detailPage != null) {
                    try { BackgroundReads.close(detailPage); } catch (Exception ex) {
                        log.debug("猎聘临时详情页已失效", ex);
                    }
                }
                if (!updated && !transientError && !isBlocked()) {
                    BackgroundReads.checkActive();
                    try { liepinService.touchDetailAttempted(job.getJobId()); } catch (Exception ex) {
                        log.warn("标记猎聘详情补抓尝试时间失败 (jobId={}): {}", job.getJobId(), ex.getMessage());
                    }
                }
            }
        }
        return closedJobIds;
    }

    public record ParsedLiepinDetail(
            String jobDescription,
            String companyAddress,
            String introduce,
            String welfareLabelsJson,
            String compIndustry,
            String compScale,
            String financingStage
    ) {}

    private static final Pattern LIEPIN_LABEL_BOX_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*\\blabel-box\\b[^\"']*[\"'][^>]*>\\s*<span[^>]*class=[\"'][^\"']*\\blabel\\b[^\"']*[\"'][^>]*>(.*?)</span>\\s*<span[^>]*class=[\"'][^\"']*\\btext\\b[^\"']*[\"'][^>]*>(.*?)</span>"
    );
    private static final Pattern LIEPIN_DESC_DD_PATTERN = Pattern.compile(
            "(?is)<dd[^>]*data-selector=[\"']job-intro-content[\"'][^>]*>(.*?)</dd>"
    );
    private static final Pattern LIEPIN_WELFARE_BLOCK_PATTERN = Pattern.compile(
            "(?is)<section[^>]*class=[\"'][^\"']*\\bjob-apply-container-desc\\b[^\"']*[\"'][^>]*>(.*?)</section>"
    );
    private static final Pattern LIEPIN_SPAN_PATTERN = Pattern.compile(
            "(?is)<span[^>]*>(.*?)</span>"
    );
    // 2026-12-15 实测基线：直招详情页公司简介容器节点由 .inner-box 演进为 .inner（同时兼容旧名）
    private static final Pattern LIEPIN_COMP_INTRO_PATTERN = Pattern.compile(
            "(?is)<(?:section|div)[^>]*class=[\"'][^\"']*\\bcompany-intro-container\\b[^\"']*[\"'][^>]*>.*?<div[^>]*class=[\"'][^\"']*\\b(?:inner-box|inner)\\b[^\"']*[\"'][^>]*>(.*?)</div>"
    );

    /**
     * 纯静态解析猎聘 2026 新版详情页 HTML（提取 JD、.company-other 精确职位地址/行业/规模/融资、.register-info 注册信息与福利标签）。
     */
    public static ParsedLiepinDetail parseDetailHtml(String html) {
        if (isBlank(html)) {
            return new ParsedLiepinDetail(null, null, null, null, null, null, null);
        }
        String jd = null;
        Matcher jdMatcher = LIEPIN_DESC_DD_PATTERN.matcher(html);
        if (jdMatcher.find()) {
            jd = cleanJobDescription(stripHtmlTags(jdMatcher.group(1)));
        }

        String address = null;
        String industry = null;
        String scale = null;
        String financing = null;
        String regTime = null;
        String regCapital = null;

        Matcher boxMatcher = LIEPIN_LABEL_BOX_PATTERN.matcher(html);
        while (boxMatcher.find()) {
            String key = stripHtmlTags(boxMatcher.group(1)).replaceAll("[：:\\s]+", "");
            String val = stripHtmlTags(boxMatcher.group(2));
            if (isBlank(key) || isBlank(val)) continue;
            if ((key.contains("职位地址") || key.contains("办公地址") || key.contains("工作地址") || key.contains("公司地址")) && address == null) {
                address = val;
            } else if (key.contains("企业行业") && industry == null) {
                industry = val;
            } else if ((key.contains("人数规模") || key.contains("企业规模") || key.contains("公司规模")) && scale == null) {
                scale = val;
            } else if (key.contains("融资阶段") && financing == null) {
                financing = val;
            } else if (key.contains("注册时间") && regTime == null) {
                regTime = val;
            } else if (key.contains("注册资本") && regCapital == null) {
                regCapital = val;
            }
        }

        String introduce = null;
        Matcher introMatcher = LIEPIN_COMP_INTRO_PATTERN.matcher(html);
        if (introMatcher.find()) {
            introduce = cleanCompanyIntroduce(stripHtmlTags(introMatcher.group(1)));
        }
        introduce = appendRegisterSummary(introduce, regTime, regCapital);

        LinkedHashSet<String> tags = new LinkedHashSet<>();
        Matcher wfBlock = LIEPIN_WELFARE_BLOCK_PATTERN.matcher(html);
        if (wfBlock.find()) {
            Matcher sp = LIEPIN_SPAN_PATTERN.matcher(wfBlock.group(1));
            while (sp.find() && tags.size() < 20) {
                String t = stripHtmlTags(sp.group(1));
                if (!isBlank(t) && t.length() <= 20) {
                    tags.add(t);
                }
            }
        }
        String welfareJson = null;
        if (!tags.isEmpty()) {
            try {
                welfareJson = OBJECT_MAPPER.writeValueAsString(new ArrayList<>(tags));
            } catch (Exception ignored) {}
        }
        return new ParsedLiepinDetail(jd, address, introduce, welfareJson, industry, scale, financing);
    }

    private static String appendRegisterSummary(String introduce, String regTime, String regCapital) {
        List<String> parts = new ArrayList<>();
        if (!isBlank(regTime) && (introduce == null || !introduce.contains(regTime))) {
            parts.add("注册时间：" + regTime.trim());
        }
        if (!isBlank(regCapital) && (introduce == null || !introduce.contains(regCapital))) {
            parts.add("注册资本：" + regCapital.trim());
        }
        if (parts.isEmpty()) return introduce;
        String meta = String.join("｜", parts);
        return isBlank(introduce) ? meta : (introduce + "\n" + meta);
    }

    private static String stripHtmlTags(String raw) {
        if (raw == null) return "";
        return raw.replaceAll("(?is)<br\\s*/?>", "\n")
                .replaceAll("(?is)<[^>]+>", " ")
                .replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replaceAll("[ \\t\\r\\f]+", " ")
                .replaceAll("\\n\\s*\\n+", "\n")
                .trim();
    }

    private boolean enrichDetailFromCurrentPage(Page detailPage, Long jobId) {
        return enrichDetailFromCurrentPage(detailPage, jobId, null);
    }

    private boolean enrichDetailFromCurrentPage(Page detailPage, Long jobId, LiepinEntity enrichedTarget) {
        if (detailPage == null || (jobId == null && enrichedTarget == null)) return false;
        ParsedLiepinDetail htmlParsed = new ParsedLiepinDetail(null, null, null, null, null, null, null);
        try {
            htmlParsed = parseDetailHtml(BackgroundReads.read(detailPage::content));
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception ignored) {}

        String jd = null;
        for (String selector : new String[] {
                "dd[data-selector='job-intro-content']",
                ".job-intro-container dd",
                "[class*='job-intro-content']",
                ".job-description",
                ".paragraph-box",
                "section.job-intro-container"}) {
            jd = cleanJobDescription(extractFirstText(detailPage, selector));
            if (jd != null) break;
        }
        if (isBlank(jd)) jd = htmlParsed.jobDescription();

        var labels = readCompanyLabels(detailPage);
        String address = htmlParsed.companyAddress();
        if (isBlank(address)) {
            address = extractCompanyOtherValue(labels, "职位地址", "办公地址", "工作地址", "公司地址");
        }
        if (isBlank(address)) {
            address = extractFirstText(detailPage,
                    "[class*='company-address']",
                    "[class*='work-addr']",
                    ".company-info-container [class*='address']",
                    "section.company-info-container [class*='address']");
        }

        String introduce = cleanCompanyIntroduce(extractFirstText(detailPage,
                ".company-intro-container .paragraph-box .inner",
                ".company-intro-container .inner",
                ".company-intro-container .inner-box",
                "section.company-intro-container .inner",
                "section.company-intro-container .inner-box",
                "[class*='company-intro'] [class*='desc']",
                ".company-introduction",
                "section.company-intro-container"));
        if (isBlank(introduce)) {
            introduce = htmlParsed.introduce();
        } else {
            String regTime = extractCompanyOtherValue(labels, "注册时间");
            String regCapital = extractCompanyOtherValue(labels, "注册资本");
            introduce = appendRegisterSummary(introduce, regTime, regCapital);
        }

        String welfareLabelsJson = extractWelfareLabelsJson(detailPage);
        if (isBlank(welfareLabelsJson)) welfareLabelsJson = htmlParsed.welfareLabelsJson();

        String industry = firstNonBlank(htmlParsed.compIndustry(), extractCompanyOtherValue(labels, "企业行业"));
        String scale = firstNonBlank(htmlParsed.compScale(), extractCompanyOtherValue(labels, "人数规模", "公司规模"));
        String financing = firstNonBlank(htmlParsed.financingStage(), extractCompanyOtherValue(labels, "融资阶段"));

        if (isBlank(jd) && isBlank(address) && isBlank(introduce) && isBlank(welfareLabelsJson)
                && isBlank(industry) && isBlank(scale) && isBlank(financing)) {
            return false;
        }
        if (BackgroundReads.active() && !BackgroundReads.read(() -> isDetailPageMatchingJob(safeUrl(detailPage), jobId))) return false;
        BackgroundReads.checkActive();
        if (enrichedTarget != null) {
            if (!isBlank(jd)) enrichedTarget.setJobDescription(jd);
            if (!isBlank(address)) enrichedTarget.setCompanyAddress(address);
            if (!isBlank(introduce)) enrichedTarget.setIntroduce(introduce);
            if (!isBlank(welfareLabelsJson)) enrichedTarget.setJobLabels(welfareLabelsJson);
            if (!isBlank(industry)) enrichedTarget.setCompIndustry(industry);
            if (!isBlank(scale)) enrichedTarget.setCompScale(scale);
            if (!isBlank(financing)) enrichedTarget.setFinancingStage(financing);
        }
        if (jobId != null && liepinService != null) {
            if (isBlank(industry) && isBlank(scale) && isBlank(financing)) {
                liepinService.updateDetailFields(jobId, jd, address, introduce, welfareLabelsJson);
            } else {
                liepinService.updateDetailFields(jobId, jd, address, introduce, welfareLabelsJson, industry, scale, financing);
            }
        }
        return true;
    }

    @SuppressWarnings("unchecked")
    private static List<List<String>> readCompanyLabels(Page detailPage) {
        try {
            var labels = BackgroundReads.read(() -> (List<List<String>>) detailPage
                    .locator(".company-other .label-box, .register-info .label-box").evaluateAll("""
                            boxes => boxes.slice(0, 20).map(box => [
                                box.querySelector('.label')?.textContent || '',
                                box.querySelector('.text')?.textContent || ''
                            ])
                            """));
            return labels == null ? List.of() : labels;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (RuntimeException unmounted) {
            return List.of();
        }
    }

    private static String extractCompanyOtherValue(List<List<String>> labels, String... labelKeywords) {
        for (var pair : labels) {
            if (pair.size() != 2 || isBlank(pair.get(1))) continue;
            String cleanLabel = pair.get(0).replaceAll("[：:\\s]+", "");
            for (String kw : labelKeywords) {
                if (cleanLabel.contains(kw)) return pair.get(1).trim();
            }
        }
        return null;
    }

    public static String cleanJobDescription(String raw) {
        if (isBlank(raw)) return null;
        String cleaned = raw.trim().replaceFirst("^(?:(?:职位描述|岗位职责)[\\s：:]*)+", "").trim();
        return cleaned.length() >= 15 ? cleaned : null;
    }

    public static String cleanCompanyIntroduce(String raw) {
        if (isBlank(raw)) return null;
        String cleaned = raw.trim()
                .replaceFirst("^公司简介\\s*", "")
                .replaceFirst("\\s*(查看全部|收起)\\s*$", "")
                .trim();
        return cleaned.isEmpty() ? null : cleaned;
    }

    private String extractWelfareLabelsJson(Page detailPage) {
        LinkedHashSet<String> tags = new LinkedHashSet<>();
        try {
            var items = BackgroundReads.read(() -> detailPage.locator(
                    "section.job-apply-container-desc span, section.job-apply-container-desc li, .job-apply-container-desc span")
                    .allTextContents());
            for (String t : items.stream().limit(20).toList()) {
                if (!isBlank(t) && t.trim().length() <= 20) {
                    tags.add(t.trim());
                }
            }
            if (tags.isEmpty()) {
                String raw = extractFirstText(detailPage, "section.job-apply-container-desc", ".job-apply-container-desc");
                if (!isBlank(raw)) {
                    for (String part : raw.split("[\\s,，、/|]+")) {
                        String trimmed = part.trim();
                        if (!trimmed.isEmpty() && trimmed.length() <= 20) {
                            tags.add(trimmed);
                        }
                    }
                }
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception ignored) {}
        if (tags.isEmpty()) return null;
        try {
            return OBJECT_MAPPER.writeValueAsString(new ArrayList<>(tags));
        } catch (Exception ignored) {
            return null;
        }
    }

    private String extractFirstText(Page targetPage, String... selectors) {
        for (String sel : selectors) {
            try {
                boolean shared = BackgroundReads.active();
                String txt = BackgroundReads.read(() -> {
                    Locator loc = targetPage.locator(sel).first();
                    if (loc.count() == 0) return null;
                    return shared ? loc.textContent(new Locator.TextContentOptions().setTimeout(750)) : loc.textContent();
                });
                if (!isBlank(txt)) return txt.trim();
            } catch (CancellationException cancelled) {
                throw cancelled;
            } catch (Exception ignored) {}
        }
        return null;
    }

    private boolean hasVisibleSplitDetailPane(Page targetPage) {
        if (targetPage == null) return false;
        try {
            Locator pane = targetPage.locator(DETAIL_SPLIT_CARD + ":visible");
            return pane.count() == 1 && isVisibleSafe(pane.first());
        } catch (Exception ignored) {
            return false;
        }
    }

    private Locator selectCardAndWaitSplitDetail(Locator currentJobCard, Long expectedJobId) {
        if (page == null || currentJobCard == null || expectedJobId == null) return null;
        Locator detailCard = page.locator(DETAIL_SPLIT_CARD + ":visible");
        try {
            currentJobCard.scrollIntoViewIfNeeded();
        } catch (Exception ignored) {}
        if (shouldStop()) {
            stoppedByUser = true;
            return null;
        }
        if (!matchesJobIdAlias(expectedJobId, extractJobIdFromCard(currentJobCard))) {
            return null;
        }
        if (matchesSplitDetailCard(detailCard, expectedJobId)) {
            return detailCard;
        }
        currentJobCard.click(new Locator.ClickOptions().setTimeout(8000));
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        for (int poll = 0; poll < 16; poll++) {
            if (shouldStop()) {
                stoppedByUser = true;
                return null;
            }
            if (checkAndRecordBlock(page)) {
                return null;
            }
            if (!matchesJobIdAlias(expectedJobId, extractJobIdFromCard(currentJobCard))) {
                return null;
            }
            if (matchesSplitDetailCard(detailCard, expectedJobId)) {
                return detailCard;
            }
            if (poll + 1 >= 16 || System.nanoTime() >= deadline) {
                break;
            }
            try {
                page.waitForTimeout(250);
            } catch (Exception ignored) {
                PlaywrightUtil.sleepMs(250);
            }
        }
        return null;
    }

    private boolean isChatHandleStillActionable(
            ElementHandle handle, boolean splitPaneMode, Long expectedCardJobId, Long dbJobId
    ) {
        if (handle == null) return false;
        try {
            if (handle.getAttribute("disabled") != null
                    || "true".equalsIgnoreCase(handle.getAttribute("aria-disabled"))) {
                return false;
            }
            String liveText = safeStr(handle.textContent()).trim();
            if (liveText.contains("继续聊") || liveText.contains("已沟通")) {
                if (dbJobId != null && liepinService != null) {
                    liepinService.syncAlreadyDelivered(dbJobId);
                }
                return false;
            }
            if (!liveText.contains("聊一聊") && !liveText.contains("立即沟通")) {
                return false;
            }
            if (splitPaneMode && expectedCardJobId != null) {
                String expected = String.valueOf(expectedCardJobId);
                String attrId = safeStr(handle.getAttribute("data-job-id")).trim();
                if (!attrId.isEmpty() && !LiepinJobKey.matches(expected, attrId)) {
                    return false;
                }
                ScmCheck scmCheck = checkScmAgainstJobId(handle.getAttribute("data-tlg-scm"), expected);
                if (scmCheck.conflicting()) return false;
                Long extId = extractJobIdFromTlgExt(handle.getAttribute("data-tlg-ext"));
                if (extId != null && !LiepinJobKey.matches(expected, String.valueOf(extId))) {
                    return false;
                }
            }
            return true;
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean isAutoChatTargetStillValid(Locator currentJobCard, Locator splitDetailCard, Long expectedJobId) {
        if (expectedJobId == null || !matchesJobIdAlias(expectedJobId, extractJobIdFromCard(currentJobCard))) {
            return false;
        }
        return splitDetailCard == null
                || (matchesSplitDetailCard(splitDetailCard, expectedJobId)
                && !isClosedOrPausedSplitDetailCard(splitDetailCard));
    }

    /**
     * 核验登录态搜索页右侧内嵌详情面板（div.search-job-detail-card）已加载完毕且与目标岗位一致。
     * 2026-12-15 实测基线：面板暴露 data-status="ready"、data-job-id、data-tlg-scm="cid={kind}_{jobId}&..."。
     */
    boolean matchesSplitDetailCard(Locator detailCard, Long expectedJobId) {
        if (detailCard == null || expectedJobId == null) return false;
        try {
            if (detailCard.count() != 1 || !isVisibleSafe(detailCard.first())) return false;
            Locator card = detailCard.first();
            String status = safeStr(card.getAttribute("data-status")).trim();
            if (!status.isEmpty() && !"ready".equalsIgnoreCase(status)) {
                return false;
            }
            String expected = String.valueOf(expectedJobId);
            boolean hasEvidence = false;
            String attrId = safeStr(card.getAttribute("data-job-id")).trim();
            if (!attrId.isEmpty()) {
                if (!LiepinJobKey.matches(expected, attrId)) return false;
                hasEvidence = true;
            }
            String scm = card.getAttribute("data-tlg-scm");
            ScmCheck scmCheck = checkScmAgainstJobId(scm, expected);
            if (scmCheck.conflicting()) return false;
            if (scmCheck.matched()) hasEvidence = true;

            Long extId = extractJobIdFromTlgExt(card.getAttribute("data-tlg-ext"));
            if (extId != null) {
                if (!LiepinJobKey.matches(expected, String.valueOf(extId))) return false;
                hasEvidence = true;
            }
            return hasEvidence;
        } catch (Exception ignored) {
            return false;
        }
    }

    private static final String SPLIT_DETAIL_OTHER_JOBS =
            "aside, [role='complementary'], [class*='recommend' i], [class*='similar' i], "
                    + "[class*='related' i], [class*='other-job' i], [class*='job-card' i], [class*='jobCard' i]";
    private static final String SPLIT_DETAIL_EXCLUDE_OTHER =
            ":not(:is(" + SPLIT_DETAIL_OTHER_JOBS + "), :is(" + SPLIT_DETAIL_OTHER_JOBS + ") *)";
    private static final String SPLIT_DETAIL_PRIMARY_ACTION_SCOPES =
            ".job-apply-container, .job-apply-content, .job-detail-header, .name-box, .job-title-box, "
                    + ".job-header-box, [class*='apply-container' i], [class*='detail-header' i], "
                    + "[class*='job-header' i], [class*='chat-btn-box' i]";

    private enum ButtonIdentity {
        MATCHED,
        CONFLICT,
        UNKNOWN
    }

    private ButtonIdentity checkSplitButtonIdentity(Locator btn, String expected) {
        if (btn == null || isBlank(expected)) return ButtonIdentity.UNKNOWN;
        try {
            boolean matched = false;
            String attrId = safeStr(btn.getAttribute("data-job-id")).trim();
            if (!attrId.isEmpty()) {
                if (!LiepinJobKey.matches(expected, attrId)) return ButtonIdentity.CONFLICT;
                matched = true;
            }
            ScmCheck scmCheck = checkScmAgainstJobId(btn.getAttribute("data-tlg-scm"), expected);
            if (scmCheck.conflicting()) return ButtonIdentity.CONFLICT;
            if (scmCheck.matched()) matched = true;
            Long extId = extractJobIdFromTlgExt(btn.getAttribute("data-tlg-ext"));
            if (extId != null) {
                if (!LiepinJobKey.matches(expected, String.valueOf(extId))) return ButtonIdentity.CONFLICT;
                matched = true;
            }
            return matched ? ButtonIdentity.MATCHED : ButtonIdentity.UNKNOWN;
        } catch (Exception ignored) {
            return ButtonIdentity.CONFLICT;
        }
    }

    /**
     * 在登录态右侧详情面板内定位「聊一聊 / 继续聊」按钮：
     * 1) 若当前分栏面板已显示停招/暂停状态，直接返回 null；
     * 2) 严格排除推荐/相似/相关/其他岗位卡片容器；
     * 3) 找不到专用按钮时仅允许在主岗位头部/操作区容器内查找，且必须核实按钮自身岗位标识（data-tlg-scm / data-tlg-ext / data-job-id）与目标一致。
     */
    Locator findSplitDetailChatButton(Locator detailCard, Long expectedJobId) {
        if (detailCard == null || expectedJobId == null) return null;
        if (isClosedOrPausedSplitDetailCard(detailCard)) return null;
        String expected = String.valueOf(expectedJobId);
        Locator fallbackApplied = null;
        try {
            Locator primary = detailCard.locator(DETAIL_SPLIT_CHAT_BTN + SPLIT_DETAIL_EXCLUDE_OTHER);
            int n = Math.min(primary.count(), 6);
            for (int i = 0; i < n; i++) {
                Locator btn = (i == 0) ? primary.first() : primary.nth(i);
                if (!isVisibleSafe(btn)) continue;
                if (checkSplitButtonIdentity(btn, expected) != ButtonIdentity.MATCHED) continue;
                String text = safeStr(btn.textContent()).trim();
                if (text.contains("聊一聊") || text.contains("立即沟通")) {
                    return btn;
                }
                if ((text.contains("继续聊") || text.contains("已沟通")) && fallbackApplied == null) {
                    fallbackApplied = btn;
                }
            }
        } catch (Exception ignored) {}
        if (fallbackApplied != null) {
            return fallbackApplied;
        }
        try {
            Locator scopes = detailCard.locator(SPLIT_DETAIL_PRIMARY_ACTION_SCOPES + SPLIT_DETAIL_EXCLUDE_OTHER);
            int scopeCount = Math.min(scopes.count(), 6);
            for (int s = 0; s < scopeCount; s++) {
                Locator scope = (s == 0) ? scopes.first() : scopes.nth(s);
                if (!isVisibleSafe(scope)) continue;
                Locator scopedBtns = scope.locator("button" + SPLIT_DETAIL_EXCLUDE_OTHER);
                int btnCount = Math.min(scopedBtns.count(), 8);
                for (int i = 0; i < btnCount; i++) {
                    Locator btn = (i == 0) ? scopedBtns.first() : scopedBtns.nth(i);
                    if (!isVisibleSafe(btn)) continue;
                    String text = safeStr(btn.textContent()).trim();
                    if (text.isEmpty()) continue;
                    boolean isActive = text.contains("聊一聊") || text.contains("立即沟通");
                    boolean isExisting = text.contains("继续聊") || text.contains("已沟通");
                    if (!isActive && !isExisting) continue;
                    if (checkSplitButtonIdentity(btn, expected) != ButtonIdentity.MATCHED) continue;
                    if (isActive) return btn;
                    if (fallbackApplied == null) fallbackApplied = btn;
                }
            }
        } catch (Exception ignored) {}
        return fallbackApplied;
    }

    /**
     * 检查登录态右侧内嵌详情面板（div.search-job-detail-card）是否已显示暂停/停止招聘：
     * 严格排除职位描述正文与推荐/相似岗位区域，避免 JD 文案或其他岗位状态误判。
     */
    boolean isClosedOrPausedSplitDetailCard(Locator detailCard) {
        if (detailCard == null) return false;
        try {
            if (detailCard.count() != 1 || !isVisibleSafe(detailCard.first())) return false;
            Object scoped = detailCard.first().evaluate("""
                (root) => {
                  const description = "dd[data-selector='job-intro-content'], .job-intro-container, .job-description";
                  const other = "aside, [role='complementary'], [class*='recommend' i], [class*='similar' i], "
                    + "[class*='related' i], [class*='other-job' i], [class*='job-card' i], [class*='jobCard' i]";
                  const exclude = other + ', ' + description + ", [hidden], [aria-hidden='true']";
                  const scopes = ".job-status, .job-apply-container, .job-apply-content, .job-detail-header, "
                    + ".name-box, .job-title-box, .job-header-box, .error-content, .error-box, .not-found, .empty-box, "
                    + "[class*='job-status' i], [class*='status-tag' i], [class*='pause' i], [class*='offline' i], [class*='closed' i]";
                  const isInlineText = (node) => {
                    if (node.matches('button, input, select, textarea')) return false;
                    const d = getComputedStyle(node).display || '';
                    return d === 'inline' || d === 'contents' || d === 'inline-block' || d === 'inline-flex';
                  };
                  const nearestBlock = (textNode, container) => {
                    let cur = textNode.parentElement;
                    while (cur && cur !== container && isInlineText(cur)) cur = cur.parentElement;
                    return cur || container;
                  };
                  const collectFrom = (el, parts) => {
                    const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT | NodeFilter.SHOW_ELEMENT);
                    let activeBlock = null;
                    let buf = '';
                    const flush = () => { if (buf) { parts.add(buf); buf = ''; } };
                    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
                      if (node.nodeType === Node.ELEMENT_NODE) {
                        if (node.tagName === 'BR' || node.matches(exclude) || !isInlineText(node)) flush();
                        continue;
                      }
                      const parent = node.parentElement;
                      const text = node.nodeValue.trim();
                      if (!text || text.length > 120 || !parent || parent.closest(exclude) || !parent.getClientRects().length) continue;
                      const style = getComputedStyle(parent);
                      if (style.visibility !== 'visible' || style.opacity === '0') continue;
                      parts.add(text);
                      const block = nearestBlock(node, el);
                      if (block !== activeBlock) { flush(); activeBlock = block; }
                      if (buf.length + text.length <= 120) buf += text;
                    }
                    flush();
                  };
                  const parts = new Set();
                  for (const el of root.querySelectorAll(scopes)) {
                    if (el.closest(exclude) || !el.getClientRects().length || getComputedStyle(el).visibility !== 'visible') continue;
                    collectFrom(el, parts);
                  }
                  for (const child of root.children) {
                    if (child.matches(exclude) || child.matches('button, input, select, textarea')) continue;
                    if (!child.getClientRects().length || getComputedStyle(child).visibility !== 'visible') continue;
                    const txt = (child.innerText || '').trim();
                    if (txt && txt.length <= 80 && !child.querySelector(exclude)) {
                      parts.add(txt);
                    }
                  }
                  return parts.size ? [...parts].join('\\n') : '';
                }
                """);
            return scoped != null && isClosedOrPausedJobText(String.valueOf(scoped));
        } catch (Exception ignored) {
            return false;
        }
    }

    private record ScmCheck(boolean matched, boolean conflicting) {}

    private static ScmCheck checkScmAgainstJobId(String scm, String expectedJobId) {
        if (isBlank(scm) || isBlank(expectedJobId)) return new ScmCheck(false, false);
        boolean matched = false;
        Matcher mJob = JOB_ID_SCM_PATTERN.matcher(scm);
        if (mJob.find()) {
            if (!LiepinJobKey.matches(expectedJobId, mJob.group(1))) {
                return new ScmCheck(false, true);
            }
            matched = true;
        }
        Matcher mCid = JOB_ID_CID_PATTERN.matcher(scm);
        if (mCid.find()) {
            if (!LiepinJobKey.matches(expectedJobId, mCid.group(1))) {
                return new ScmCheck(false, true);
            }
            matched = true;
        }
        return new ScmCheck(matched, false);
    }

    private static Long extractJobIdFromTlgExt(String rawExt) {
        if (isBlank(rawExt)) return null;
        try {
            String decoded = URLDecoder.decode(rawExt, StandardCharsets.UTF_8);
            return readLong(OBJECT_MAPPER.readTree(decoded).path("jobId"));
        } catch (Exception ignored) {
            return null;
        }
    }

    private void scrollAndHoverCard(Locator currentJobCard) {
        try {
            currentJobCard.scrollIntoViewIfNeeded();
        } catch (Exception ignored) {}
        String[] hrSelectors = {
                ".recruiter-info-box",
                ".recruiter-info, .hr-info, .contact-info",
                "[class*='recruiter'], [class*='hr-'], [class*='contact']",
                ".job-card-footer, .card-footer"
        };
        Locator hrArea = null;
        for (String selector : hrSelectors) {
            try {
                Locator temp = currentJobCard.locator(selector);
                if (temp.count() > 0 && isVisibleSafe(temp.first())) {
                    hrArea = temp.first();
                    break;
                }
            } catch (Exception ignored) {}
        }
        if (hrArea == null) hrArea = currentJobCard;
        try {
            if (isVisibleSafe(hrArea)) {
                hrArea.hover(new Locator.HoverOptions().setTimeout(4000));
            }
        } catch (Exception ignored) {}
    }

    private Locator findCardChatButton(Locator currentJobCard) {
        String[] buttonSelectors = {
                "button:has-text('聊一聊')",
                "button:has-text('继续聊')",
                "button.ant-btn.ant-btn-primary.ant-btn-round",
                "button[class*='ant-btn'][class*='primary']",
                "button[class*='chat'], button[class*='talk']",
                "button"
        };
        Locator fallback = null;
        for (String selector : buttonSelectors) {
            try {
                Locator btns = currentJobCard.locator(selector);
                int n = Math.min(btns.count(), 6);
                for (int j = 0; j < n; j++) {
                    Locator btn = btns.nth(j);
                    if (!isVisibleSafe(btn)) continue;
                    String text = btn.textContent();
                    if (text == null || text.trim().isEmpty()) continue;
                    if (text.contains("聊一聊")) return btn;
                    if ((text.contains("继续聊") || text.contains("已沟通")) && fallback == null) {
                        fallback = btn;
                    }
                }
            } catch (Exception ignored) {}
        }
        return fallback;
    }

    LiepinEntity extractFallbackCardEntity(Locator card, Long jobId) {
        LiepinEntity e = new LiepinEntity();
        e.setJobId(jobId);
        try {
            Locator link = card.locator("a[href*='/job/'], a[href*='/a/']").first();
            if (link.count() > 0) {
                e.setJobLink(normalizeJobLink(link.getAttribute("href")));
                String t = link.textContent();
                if (t != null && !t.isBlank()) e.setJobTitle(t.trim());
            }
            if (isBlank(e.getJobTitle())) {
                Locator titleEl = card.locator("[class*='job-title'], .job-title-box, [data-nick='job-detail-job-info'] [title]").first();
                if (titleEl.count() > 0) {
                    String t = firstNonBlank(titleEl.getAttribute("title"), titleEl.textContent());
                    if (!isBlank(t)) e.setJobTitle(t.trim());
                }
            }
            Locator compEl = card.locator("[class*='company-name'], .company-name").first();
            if (compEl.count() > 0) {
                String c = compEl.textContent();
                if (!isBlank(c)) e.setCompName(c.trim());
            }
        } catch (Exception ignored) {}
        return e;
    }

    static boolean matchesJobIdAlias(Long first, Long second) {
        if (first == null || second == null) return false;
        if (first.equals(second)) return true;
        return LiepinJobKey.matches(String.valueOf(first), String.valueOf(second));
    }

    boolean hasAmbiguousInterceptedAlias(Long cardJobId) {
        if (cardJobId == null || cardJobId <= 0) return false;
        if (interceptedJobsById.containsKey(cardJobId)) return false;
        Long firstHitId = null;
        for (Long alias : LiepinJobKey.aliasesOf(cardJobId)) {
            LiepinEntity hit = interceptedJobsById.get(alias);
            if (hit == null || hit.getJobId() == null) continue;
            if (firstHitId != null && !Objects.equals(firstHitId, hit.getJobId())) {
                return true;
            }
            firstHitId = hit.getJobId();
        }
        return false;
    }

    private static boolean isUniqueAliasInSnapshot(Long cardJobId, Long candidateJobId, List<LiepinEntity> snapshot) {
        if (cardJobId == null || candidateJobId == null || snapshot == null) return false;
        for (LiepinEntity item : snapshot) {
            if (item == null || item.getJobId() == null) continue;
            if (cardJobId.equals(item.getJobId()) && !candidateJobId.equals(item.getJobId())) {
                return false; // 快照中存在精确 ID 时禁止选别名
            }
            if (!candidateJobId.equals(item.getJobId()) && matchesJobIdAlias(cardJobId, item.getJobId())) {
                return false; // 存在多个不同别名候选时禁止位置回退
            }
        }
        return true;
    }

    LiepinEntity resolveInterceptedJobByCardId(Long cardJobId) {
        if (cardJobId == null) return null;
        LiepinEntity exact = interceptedJobsById.get(cardJobId);
        if (exact != null || cardJobId <= 0) return exact;
        LiepinEntity unique = null;
        for (Long alias : LiepinJobKey.aliasesOf(cardJobId)) {
            LiepinEntity hit = interceptedJobsById.get(alias);
            if (hit == null) continue;
            if (unique != null && !Objects.equals(unique.getJobId(), hit.getJobId())) {
                return null;
            }
            unique = hit;
        }
        return unique;
    }

    private boolean clickNextPageIfAvailable(Runnable checkClick) {
        try {
            Locator paginationBox = page.locator(PAGINATION_BOX);
            Locator nextLi = paginationBox.locator(NEXT_PAGE);
            if (nextLi.count() > 0) {
                String cls = checkClick != null ? nextLi.first().getAttribute("class", new Locator.GetAttributeOptions().setTimeout(750))
                        : nextLi.first().getAttribute("class");
                boolean disabled = cls != null && cls.contains("ant-pagination-disabled");
                if (!disabled) {
                    Locator btn = nextLi.first().locator("button.ant-pagination-item-link");
                    Locator control = btn.count() > 0 ? btn.first() : nextLi.first();
                    if (checkClick != null) {
                        checkClick.run();
                        clickSearchControl(control);
                    } else control.click();
                    return true;
                }
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception e) {
            log.debug("猎聘翻页失败或已到末页: {}", e.getMessage());
        }
        return false;
    }

    private void closeSubscribePopupIfPresent(Runnable checkClick) {
        try {
            Locator closeBtn = page.locator(SUBSCRIBE_CLOSE_BTN).first();
            if (closeBtn.count() > 0 && isVisibleSafe(closeBtn)) {
                checkClick.run();
                clickSearchControl(closeBtn);
            }
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (Exception ignored) {}
    }

    private String getSearchUrl() {
        StringBuilder sb = new StringBuilder("https://www.liepin.com/zhaopin/?");
        if (config.getCityCode() != null && !config.getCityCode().isBlank()) {
            sb.append("city=").append(config.getCityCode().trim()).append("&");
            sb.append("dq=").append(config.getCityCode().trim()).append("&");
        }
        if (config.getSalary() != null && !config.getSalary().isBlank()) {
            sb.append("salary=").append(URLEncoder.encode(config.getSalary().trim(), StandardCharsets.UTF_8)).append("&");
        }
        sb.append("currentPage=0");
        return sb.toString();
    }

    private String lastPageNumber() {
        Locator lis = page.locator(PAGINATION_BOX).locator("li");
        int count = lis.count();
        return count >= 2 ? lis.nth(count - 2).textContent(new Locator.TextContentOptions().setTimeout(750)) : "";
    }

    private static void clickSearchControl(Locator control) {
        control.click(new Locator.ClickOptions().setTimeout(1000));
    }

    /**
     * 按预期 jobId 核验并定位当前页对应 DOM 卡片：
     * 1. 全页精确 ID 优先（即便原下标恰好命中了一个别名，只要其他位置有精确 ID 仍优先选精确 ID）；
     * 2. 无精确匹配时仅接受全页唯一别名，存在多个别名候选时返回 null 拒绝自动沟通。
     */
    Locator resolveVerifiedCardForJob(int expectedIndex, Long expectedJobId) {
        if (page == null || expectedJobId == null) return null;
        try {
            Locator cards = page.locator(JOB_CARDS);
            int total = cards.count();
            // 第一轮：优先原下标精确匹配，否则全页找精确匹配（精确唯一时返回）
            if (expectedIndex >= 0 && expectedIndex < total) {
                Locator direct = cards.nth(expectedIndex);
                if (expectedJobId.equals(extractJobIdFromCard(direct))) {
                    return direct;
                }
            }
            Locator exactMatch = null;
            Locator aliasMatch = null;
            boolean aliasAmbiguous = false;
            for (int i = 0; i < total; i++) {
                Locator candidate = cards.nth(i);
                Long actualId = extractJobIdFromCard(candidate);
                if (actualId == null) continue;
                if (expectedJobId.equals(actualId)) {
                    if (exactMatch != null) return null;
                    exactMatch = candidate;
                } else if (matchesJobIdAlias(expectedJobId, actualId)) {
                    if (aliasMatch != null) {
                        aliasAmbiguous = true;
                    } else {
                        aliasMatch = candidate;
                    }
                }
            }
            if (exactMatch != null) return exactMatch;
            return aliasAmbiguous ? null : aliasMatch;
        } catch (Exception ignored) {}
        return null;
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
        // 仅检查 host + path，剔除 query 参数（避免搜索关键词包含 verify/login 等词误判为风控）
        String hostAndPath = stripQueryAndFragment(safeUrl(targetPage)).toLowerCase(Locale.ROOT);
        if (hostAndPath.contains("captcha")
                || hostAndPath.contains("sec.liepin.com")
                || hostAndPath.contains("safe.liepin.com")
                || hostAndPath.contains("antispider")
                || hostAndPath.contains("verify")) {
            return DeliveryBlock.VERIFICATION_REQUIRED;
        }
        boolean loginUrl = hostAndPath.contains("passport.liepin.com")
                || hostAndPath.contains("/login")
                || hostAndPath.contains("/signin");
        try {
            Locator block = targetPage.locator(
                    ".geetest_panel, .nc-container, [class*='captcha-modal'], [class*='verify-dialog'], " +
                    "iframe[src*='captcha'], iframe[src*='turing']"
            ).first();
            if (block.count() > 0 && isVisibleSafe(block)) {
                return DeliveryBlock.VERIFICATION_REQUIRED;
            }
            Locator login = targetPage.locator("[class*='login-modal'], [class*='login-dialog']").first();
            if (login.count() > 0 && isVisibleSafe(login)) {
                return DeliveryBlock.LOGIN_REQUIRED;
            }
            Object bodyHead = null;
            try { bodyHead = targetPage.evaluate("() => (document.body?.innerText || '').slice(0, 400)"); } catch (Exception ignored) {}
            if (bodyHead != null) {
                String head = String.valueOf(bodyHead);
                if (head.contains("请完成安全验证") || head.contains("访问频率过高")
                        || head.contains("操作过于频繁") || head.contains("行为验证")) {
                    return DeliveryBlock.VERIFICATION_REQUIRED;
                }
            }
        } catch (Exception ignored) {}
        return loginUrl ? DeliveryBlock.LOGIN_REQUIRED : DeliveryBlock.NONE;
    }

    private static final Pattern LIEPIN_DETAIL_PATH_ID = Pattern.compile("/(?:job|a)/(\\d+)\\.shtml", Pattern.CASE_INSENSITIVE);

    static boolean isDetailPageMatchingJob(String landedUrl, Long expectedJobId) {
        if (expectedJobId == null || isBlank(landedUrl)) return false;
        try {
            URI uri = URI.create(landedUrl.trim());
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            if (!"liepin.com".equals(host) && !host.endsWith(".liepin.com")) return false;
            String path = uri.getPath();
            if (isBlank(path)) return false;
            Matcher m = LIEPIN_DETAIL_PATH_ID.matcher(path);
            if (!m.find()) return false;
            return LiepinJobKey.matches(String.valueOf(expectedJobId), m.group(1));
        } catch (Exception ignored) {
            return false;
        }
    }

    private static final Pattern JOB_CLOSED_TEXT = Pattern.compile(
            "^(?:(?:提示|很抱歉|抱歉)[，,:：！!]?)?(?:(?:该|本)?(?:岗位|职位)(?:已经|已)?(?:暂停招聘|停止招聘|下线|关闭|不存在|结束招聘)"
                    + "|已暂停招聘|已停止招聘|停止招聘|暂停招聘|已下线|招聘已结束)(?:了|啦)?(?:[，,。！!：:、~～].*)?$");

    static boolean isClosedOrPausedJobText(String bodyText) {
        if (bodyText == null || bodyText.isBlank()) return false;
        return bodyText.lines().map(line -> line.replaceAll("\\s+", ""))
                .anyMatch(line -> JOB_CLOSED_TEXT.matcher(line).matches());
    }

    private boolean isClosedOrPausedJobPage(Page targetPage) {
        if (targetPage == null) return false;
        try {
            // 主岗位的明确状态优先于保留的职位描述。推荐区、正文和隐藏模板不能提供停招证据。
            Object scoped = targetPage.evaluate("""
                () => {
                  const description = "dd[data-selector='job-intro-content'], .job-intro-container, .job-description";
                  const other = "aside, [role='complementary'], [class*='recommend' i], [class*='similar' i], "
                    + "[class*='related' i], [class*='other-job' i], [class*='job-card' i], [class*='jobCard' i]";
                  const exclude = other + ', ' + description + ", [hidden], [aria-hidden='true']";
                  const scopes = '.job-status, .job-apply-container, .job-apply-content, .job-detail-header, '
                    + '.name-box, .job-title-box, .job-header-box, .error-content, .error-box, .not-found, .empty-box';
                  const isInlineText = (node) => {
                    if (node.matches('button, input, select, textarea')) return false;
                    const d = getComputedStyle(node).display || '';
                    return d === 'inline' || d === 'contents' || d === 'inline-block' || d === 'inline-flex';
                  };
                  const nearestBlock = (textNode, root) => {
                    let cur = textNode.parentElement;
                    while (cur && cur !== root && isInlineText(cur)) cur = cur.parentElement;
                    return cur || root;
                  };
                  const parts = new Set();
                  for (const el of document.querySelectorAll(scopes)) {
                    if (el.closest(exclude) || !el.getClientRects().length || getComputedStyle(el).visibility !== 'visible') continue;
                    const walker = document.createTreeWalker(el, NodeFilter.SHOW_TEXT | NodeFilter.SHOW_ELEMENT);
                    let activeBlock = null;
                    let buf = '';
                    const flush = () => { if (buf) { parts.add(buf); buf = ''; } };
                    for (let node = walker.nextNode(); node; node = walker.nextNode()) {
                      if (node.nodeType === Node.ELEMENT_NODE) {
                        if (node.tagName === 'BR' || node.matches(exclude) || !isInlineText(node)) flush();
                        continue;
                      }
                      const parent = node.parentElement;
                      const text = node.nodeValue.trim();
                      if (!text || text.length > 120 || !parent || parent.closest(exclude) || !parent.getClientRects().length) continue;
                      const style = getComputedStyle(parent);
                      if (style.visibility !== 'visible' || style.opacity === '0') continue;
                      parts.add(text);
                      const block = nearestBlock(node, el);
                      if (block !== activeBlock) { flush(); activeBlock = block; }
                      if (buf.length + text.length <= 120) buf += text;
                    }
                    flush();
                  }
                  if (parts.size) return [...parts].join('\\n');
                  // 仅无描述、无推荐位的简短错误页才允许使用主区文字。
                  const main = document.querySelector('main, #root, #app');
                  if (!main || main.querySelector(exclude)) return '';
                  const text = (main.innerText || '').trim();
                  return text.length <= 240 ? text : '';
                }
                """);
            return scoped != null && isClosedOrPausedJobText(String.valueOf(scoped));
        } catch (Exception ignored) {
            return false;
        }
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

    private Long extractJobIdFromCard(Locator card) {
        try {
            Locator chatBox = card.locator("[data-tlg-elem-id='c_pc_search_job_listcard_chat_btn']");
            if (chatBox.count() > 0) {
                String chatExt = chatBox.first().getAttribute("data-tlg-ext");
                if (chatExt != null && !chatExt.isEmpty()) {
                    String decoded = URLDecoder.decode(chatExt, StandardCharsets.UTF_8);
                    Long id = readLong(OBJECT_MAPPER.readTree(decoded).path("jobId"));
                    if (id != null) return id;
                }
            }
        } catch (Exception ignored) {}
        try {
            Long extId = extractJobIdFromTlgExt(card.getAttribute("data-tlg-ext"));
            if (extId != null) return extId;
            String scm = card.getAttribute("data-tlg-scm");
            if (scm != null) {
                Matcher m = JOB_ID_SCM_PATTERN.matcher(scm);
                if (m.find()) return Long.parseLong(m.group(1));
                Matcher mc = JOB_ID_CID_PATTERN.matcher(scm);
                if (mc.find()) return Long.parseLong(mc.group(1));
            }
            Locator jobAnchor = card.locator("a[href*='/job/'], a[href*='/a/']").first();
            if (jobAnchor.count() > 0) {
                String href = jobAnchor.getAttribute("href");
                if (href != null) {
                    Matcher m = JOB_ID_URL_PATTERN.matcher(href);
                    if (m.find()) return Long.parseLong(m.group(1));
                }
            }
        } catch (Exception ignored) {}
        return null;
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
                Map.of(),
                hitLoginExpired
        );
    }

    private boolean shouldStop() {
        BackgroundReads.checkActive();
        return shouldStopCallback != null && Boolean.TRUE.equals(shouldStopCallback.get());
    }

    private void info(String msg) {
        sendProgress(msg, null, null);
    }

    private void sendProgress(String msg, Integer current, Integer total) {
        if (progressCallback != null) {
            progressCallback.onProgress(msg, current, total);
        } else {
            log.info(msg);
        }
    }

    private static boolean isVisibleSafe(Locator loc) {
        try {
            return loc != null && loc.isVisible();
        } catch (Exception ignored) {
            return false;
        }
    }

    private static String safeUrl(Page p) {
        try {
            return p != null && p.url() != null ? p.url() : "";
        } catch (Exception ignored) {
            return "";
        }
    }

    private static String safeDeliveryStatus(LiepinEntity entity) {
        if (entity == null) return "未投递";
        if (Integer.valueOf(1).equals(entity.getDelivered())) return "已投递";
        return isBlank(entity.getDeliveryStatus()) ? "未投递" : entity.getDeliveryStatus();
    }

    private static String safeStr(String s) {
        return s == null ? "" : s;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return null;
        for (String v : values) {
            if (!isBlank(v)) return v.trim();
        }
        return null;
    }

    public static String normalizeJobLink(String raw) {
        if (isBlank(raw)) return null;
        String trimmed = raw.trim();
        if (trimmed.startsWith("//")) return "https:" + trimmed;
        if (trimmed.startsWith("/")) return "https://www.liepin.com" + trimmed;
        return trimmed;
    }

    public static String extractDistrictFromDq(String dq) {
        if (isBlank(dq)) return null;
        String[] parts = dq.trim().split("[-·\\s]+");
        if (parts.length >= 2 && !parts[1].isBlank()) {
            return parts[1].trim();
        }
        return null;
    }

    private static String readText(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        String v = node.asText();
        return (v == null || v.trim().isEmpty()) ? null : v.trim();
    }

    private static Long readLong(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) return null;
        try {
            if (node.isNumber()) {
                long v = node.asLong();
                return v == 0 ? null : v;
            }
            if (node.isTextual()) {
                String t = node.asText();
                if (t == null || t.isBlank()) return null;
                long v = Long.parseLong(t.trim());
                return v == 0 ? null : v;
            }
        } catch (Exception ignored) {}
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
                    starredJobService.loadStarredTimeMap(com.zeqi.application.scoring.dto.ScoringModels.PLATFORM_LIEPIN).keySet());
            return cachedStarredWatchKeys;
        } catch (Exception ignored) {
            cachedStarredWatchKeys = null;
            return null;
        }
    }

    public static boolean isEligibleForLiepinDetail(
            LiepinEntity saved,
            boolean isNew,
            boolean ignoredOrClosed,
            LocalDateTime cooldownCutoff,
            Set<String> starredWatchKeys
    ) {
        if (saved == null || ignoredOrClosed || isBlank(saved.getJobLink())) return false;
        boolean cooldownReady = saved.getLastDetailFetchedAt() == null
                || (cooldownCutoff != null && saved.getLastDetailFetchedAt().isBefore(cooldownCutoff));
        boolean missingJd = isBlank(saved.getJobDescription());
        if (missingJd) {
            return isNew || cooldownReady;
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
        String jk = com.zeqi.application.scoring.platform.LiepinPlatformJobAdapter.buildLiepinJobKey(saved);
        return !jk.isBlank() && starredWatchKeys.contains(jk);
    }

    private static String formatDuration(long ms) {
        long sec = Math.max(0L, ms / 1000L);
        long min = sec / 60L;
        long rem = sec % 60L;
        return min > 0 ? String.format("%d分%d秒", min, rem) : String.format("%d秒", rem);
    }
}
