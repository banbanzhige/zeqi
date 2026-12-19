package com.zeqi.worker.gxrc;

import com.microsoft.playwright.Page;
import com.zeqi.application.gxrc.GxrcJobKey;
import com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto;
import com.zeqi.application.gxrc.entity.GxrcJobEntity;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.service.GeoLocationService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PlatformExpectationService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 广西人才网（gxrc）受控浏览器采集与解析器（M2.2 / M2.3 / M2.6 / M2.7 / M2.8）。
 * <p>
 * 严格遵循调研 3.2–3.4 与工程红线：
 * 1. 搜索 POST 严格构造 {@code s.gxrc.com/api/Position/SearchWithPush?districtId=0&from=0} 实测 JSON 结构，
 *    保持组合薪资档（如 {@code "807,808"}）完整不拆散，不硬编码 800/27 上限；
 * 2. 详情解析仅读同源 {@code www.gxrc.com/jobDetail/<guid>} SSR HTML，读取 {@code #mapboxHiddenLongitude/Latitude}
 *    并与列表 {@code positionZoomX/Y} 交叉校准，BD-09 -> GCJ-02 仅转换一次；严禁点击 {@code #checkEntContact} 揭码；
 * 3. {@code hrActiveStatus} 仅在 {@code online==true} 或可信带时效回复标签时写入，严禁写入「不在线」「在线直聊」；
 * 4. 多方向严格按 {@link JobTrackService#allocateFairBudgets} 公平分配扫描与详情额度，仅完成方向记 {@code markTrackRunCompleted}；
 * 5. 首轮空库建基线（{@code is_baseline=1}）不推送，新增非基线岗位按方向分组触发 {@link NotificationRhythmService}。
 */
@Slf4j
@Component
public class GxrcCollector {

    public static final String SEARCH_API_URL = "https://s.gxrc.com/api/Position/SearchWithPush?districtId=0&from=0";
    public static final String IDENTITY_API_URL = "https://s.gxrc.com/api/User/Identity";
    public static final String RECOMMEND_BY_CAREE_API_URL = "https://my.gxrc.com/home/api/Position/RecommendByCaree";
    public static final int RECOMMEND_PAGE_SIZE = 12;
    public static final int LOGGED_IN_PAGE_SIZE = 30;
    private static final int INCREMENTAL_OVERLAP_STOP_COUNT = 12;

    private static final Pattern HTML_TAG_PATTERN = Pattern.compile("<[^>]+>");
    private static final Pattern WHITESPACE_PATTERN = Pattern.compile("[ \\t\\x0B\\f\\r]+");
    private static final Pattern PRE_JD_PATTERN = Pattern.compile(
            "(?is)<pre[^>]*\\bid=[\"']examineSensitiveWordsContent[\"'][^>]*>(.*?)</pre>"
    );
    private static final Pattern PRE_INTRO_PATTERN = Pattern.compile(
            "(?is)<pre[^>]*\\bid=[\"']examineSensitiveWordsContent2[\"'][^>]*>(.*?)</pre>"
    );
    private static final Pattern H1_TITLE_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*\\bpos-wrap\\b[^\"']*[\"'][^>]*>.*?<h1[^>]*>(.*?)</h1>"
    );
    private static final Pattern FALLBACK_H1_PATTERN = Pattern.compile("(?is)<h1[^>]*>(.*?)</h1>");
    private static final Pattern SALARY_DIV_PATTERN = Pattern.compile(
            "(?is)<(?:div|span|p)[^>]*class=[\"'][^\"']*\\bsalary\\b[^\"']*[\"'][^>]*>(.*?)</(?:div|span|p)>"
    );
    private static final Pattern DETAIL_SUMMARY_P_PATTERN = Pattern.compile(
            "(?is)<p[^>]*class=[\"'][^\"']*\\bdetail\\b[^\"']*[\"'][^>]*>(.*?)</p>"
    );
    private static final Pattern WELFARE_CON_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*\\bwelfare-con\\b[^\"']*[\"'][^>]*>.*?<ul[^>]*>(.*?)</ul>"
    );
    private static final Pattern LI_PATTERN = Pattern.compile("(?is)<li[^>]*>(.*?)</li>");
    private static final Pattern KEYWORD_SPAN_PATTERN = Pattern.compile(
            "(?is)class=[\"'][^\"']*\\blayui-keyword-text\\b[^\"']*[\"'][^>]*>(.*?)</"
    );
    private static final Pattern REQUIREMENTS_P_PATTERN = Pattern.compile(
            "(?is)<p[^>]*class=[\"'][^\"']*\\brequirements\\b[^\"']*[\"'][^>]*>(.*?)</p>"
    );
    private static final Pattern CONTACT_CON_PATTERN = Pattern.compile(
            "(?is)<div[^>]*class=[\"'][^\"']*\\bcontact-info-con\\b[^\"']*[\"'][^>]*>(.*?)</div>\\s*(?:</div>|<div[^>]*class=[\"'][^\"']*(?:ent-wrap|pos-details|similar))"
    );
    private static final Pattern CONTACT_P_PATTERN = Pattern.compile("(?is)<p([^>]*)>(.*?)</p>");
    private static final Pattern ENT_NAME_LINK_PATTERN = Pattern.compile(
            "(?is)class=[\"'][^\"']*\\bent-name\\b[^\"']*[\"'][^>]*>.*?<a[^>]*href=[\"']([^\"']*)[\"'][^>]*>(.*?)</a>"
    );
    private static final Pattern ENT_DETAILS_PATTERN = Pattern.compile(
            "(?is)<div[^>]*id=[\"']entDetails[\"'][^>]*>(.*?)</div>"
    );
    private static final Pattern HIDDEN_LNG_PATTERN = Pattern.compile(
            "(?is)<input[^>]*(?:id=[\"']mapboxHiddenLongitude[\"'][^>]*value=[\"']([^\"']*)[\"']|value=[\"']([^\"']*)[\"'][^>]*id=[\"']mapboxHiddenLongitude[\"'])[^>]*>"
    );
    private static final Pattern HIDDEN_LAT_PATTERN = Pattern.compile(
            "(?is)<input[^>]*(?:id=[\"']mapboxHiddenLatitude[\"'][^>]*value=[\"']([^\"']*)[\"']|value=[\"']([^\"']*)[\"'][^>]*id=[\"']mapboxHiddenLatitude[\"'])[^>]*>"
    );
    private static final Pattern GENERIC_HR_PATTERN = Pattern.compile(
            "^(?:人事部?|人力资源部?|招聘部?|行政部?|办公室|综合部|HR|hr|招聘专员|人事专员)$"
    );
    private static final Pattern DEGREE_PATTERN = Pattern.compile(
            "不限学历|学历不限|博士后|博士|硕士|研究生|本科|大专|专科|中专|高中|初中以下|初中"
    );
    private static final Pattern EXP_PATTERN = Pattern.compile(
            "经验不限|不限经验|无经验|应届毕业生|应届生|\\d+\\s*[-~至]\\s*\\d+\\s*年|\\d+\\s*年以上|1年以下|一年以下"
    );

    @Autowired(required = false)
    private PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private GxrcService gxrcService;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private NotificationRhythmService notificationRhythmService;

    @Autowired(required = false)
    private PlatformExpectationService platformExpectationService;

    @Autowired(required = false)
    private PlatformCommAutoSyncScheduler commAutoSyncScheduler;

    /** 断点续扫水位表：(accountFingerprint|trackId|querySig) -> 上轮已完成页码。切换账号或筛选变更时失效。 */
    private final ConcurrentHashMap<String, Integer> resumeCheckpoints = new ConcurrentHashMap<>();

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SearchQueryParams {
        private String keyword;
        private int page;
        @Builder.Default
        private int pageSize = LOGGED_IN_PAGE_SIZE;
        @Builder.Default
        private List<Integer> workPlace = List.of();
        @Builder.Default
        private List<String> businessDistinct = List.of();
        @Builder.Default
        private List<String> payment = List.of();
        private int degreeCode;
        @Builder.Default
        private int orderType = GxrcDictionaries.DEFAULT_ORDER_TYPE;
        private int workProperty;
        private String workAge;
        private String firstPublishDate;
        @Builder.Default
        private List<Integer> enterpriseProperty = List.of();
        @Builder.Default
        private List<Integer> enterpriseEmployeeNumber = List.of();
        @Builder.Default
        private List<Integer> welfare = List.of();
        private boolean online;
        private boolean emergency;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GxrcCardDraft {
        private String jobKey;
        private String externalJobId;
        private String numericPositionId;
        private String numericEnterpriseId;
        private String enterpriseGuid;
        private String jobName;
        private String companyName;
        private String salary;
        private String location;
        private String experience;
        private String degree;
        private String industry;
        private String companyScale;
        private String companyNature;
        private String summaryDescription;
        private String publishedAt;
        private String recruitmentType;
        private String sourceUrl;
        private String hrActiveStatus;
        private boolean zhiliaoSupported;
        private Double rawZoomX;
        private Double rawZoomY;
        private Double longitude;
        private Double latitude;
        private String geoSource;
        @Builder.Default
        private List<String> welfareTags = new ArrayList<>();
        @Builder.Default
        private List<String> jobLabels = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SearchPageResult {
        private boolean validResponse;
        private boolean loginRequired;
        private int pageIndex;
        private int pageSize;
        private int totalCount;
        private int totalPages;
        private boolean hasNextPages;
        private int filteredNonJobCount;
        @Builder.Default
        private List<GxrcCardDraft> items = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class GxrcDetailDraft {
        private String jobName;
        private String companyName;
        private String enterpriseGuid;
        private String salary;
        private String location;
        private String experience;
        private String degree;
        private String industry;
        private String companyScale;
        private String companyNature;
        private String companyAddress;
        private String introduce;
        private String jobDescription;
        private String majorRequirements;
        private String recruitmentType;
        private String publishedAt;
        private String hrName;
        private Double longitude;
        private Double latitude;
        private String geoSource;
        @Builder.Default
        private List<String> welfareTags = new ArrayList<>();
        @Builder.Default
        private List<String> jobLabels = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CollectionResult {
        private int scannedCount;
        private int newJobCount;
        private int detailFetchedCount;
        private boolean stoppedByUser;
        private boolean loginExpired;
        private boolean riskPaused;
        private boolean accountMismatchPaused;
        private String riskVerifyUrl;
        private String summaryMessage;
        @Builder.Default
        private Map<Long, List<Long>> newJobIdsByTrack = new LinkedHashMap<>();
        @Builder.Default
        private List<Long> fallbackNewJobIds = new ArrayList<>();
    }

    public void setDependenciesForTesting(
            PlaywrightManager playwrightManager,
            GxrcService gxrcService,
            PlatformRiskCooldown platformRiskCooldown,
            PlatformMonitorCoordinator monitorCoordinator,
            PreScreenScoringService preScreenScoringService,
            PreferenceProfileService preferenceProfileService,
            JobTrackService jobTrackService,
            NotificationRhythmService notificationRhythmService
    ) {
        this.playwrightManager = playwrightManager;
        this.gxrcService = gxrcService;
        this.platformRiskCooldown = platformRiskCooldown;
        this.monitorCoordinator = monitorCoordinator;
        this.preScreenScoringService = preScreenScoringService;
        this.preferenceProfileService = preferenceProfileService;
        this.jobTrackService = jobTrackService;
        this.notificationRhythmService = notificationRhythmService;
    }

    public void setPlatformExpectationServiceForTesting(PlatformExpectationService platformExpectationService) {
        this.platformExpectationService = platformExpectationService;
    }

    public void setCommAutoSyncSchedulerForTesting(PlatformCommAutoSyncScheduler commAutoSyncScheduler) {
        this.commAutoSyncScheduler = commAutoSyncScheduler;
    }

    public void clearCheckpoints() {
        resumeCheckpoints.clear();
    }

    /**
     * 构造与调研 3.3 实测完全一致的 SearchWithPush POST JSON 请求体。
     */
    public static String buildSearchPayload(SearchQueryParams params) {
        SearchQueryParams p = params != null ? params : SearchQueryParams.builder().page(1).build();
        JSONObject root = new JSONObject();
        root.put("districtID", 0);
        root.put("page", Math.max(1, p.getPage()));
        root.put("pageSize", p.getPageSize() > 0 ? p.getPageSize() : LOGGED_IN_PAGE_SIZE);
        root.put("keyword", p.getKeyword() != null ? p.getKeyword().trim() : "");
        root.put("highlight", 1);

        JSONArray workPropertyArr = new JSONArray();
        if (p.getWorkProperty() != 0) {
            workPropertyArr.put(p.getWorkProperty());
        }
        root.put("workProperty", workPropertyArr);

        root.put("enterpriseProperty", toJsonIntArray(p.getEnterpriseProperty()));
        root.put("welfare", toJsonIntArray(p.getWelfare()));
        root.put("enterpriseEmployeeNumber", toJsonIntArray(p.getEnterpriseEmployeeNumber()));
        root.put("workAge", GxrcDictionaries.normalizeWorkAge(p.getWorkAge()));

        JSONArray degreeArr = new JSONArray();
        if (p.getDegreeCode() > 0) {
            degreeArr.put(p.getDegreeCode());
        }
        root.put("requirementOfEducationDegree", degreeArr);

        root.put("online", p.isOnline());
        root.put("emergency", p.isEmergency());
        root.put("distance", "");
        root.put("location", new JSONArray());

        List<String> bizDistincts = p.getBusinessDistinct() != null ? p.getBusinessDistinct() : List.of();
        List<Integer> workPlaces = bizDistincts.isEmpty() && p.getWorkPlace() != null ? p.getWorkPlace() : List.of();
        root.put("businessDistinct", toJsonStringArray(bizDistincts));
        root.put("payment", toJsonStringArray(GxrcDictionaries.sanitizeSalaryCodes(p.getPayment())));
        root.put("workPlace", toJsonIntArray(workPlaces));

        root.put("positionCaree", new JSONArray());
        root.put("positionIndustry", new JSONArray());
        root.put("firstPublishDate", GxrcDictionaries.normalizeFirstPublishDate(p.getFirstPublishDate()));
        root.put("orderBy", String.valueOf(Math.max(0, Math.min(4, p.getOrderType()))));
        return root.toString();
    }

    /**
     * 构造 my.gxrc.com/home/api/Position/RecommendByCaree 请求体（调研 3.5 / M3.1）：
     * 严格使用小写 pagesize，districtId 固定 "0"，payment 默认空数组。
     */
    public static String buildRecommendPayload(int positionCareeId, int page, int pageSize, List<String> payment) {
        JSONObject root = new JSONObject();
        root.put("districtId", "0");
        root.put("positionCareeID", Math.max(0, positionCareeId));
        root.put("page", Math.max(1, page));
        root.put("pagesize", Math.max(1, pageSize > 0 ? pageSize : RECOMMEND_PAGE_SIZE));
        root.put("payment", toJsonStringArray(payment));
        return root.toString();
    }

    public record RecommendPageResult(
            boolean validResponse,
            boolean loginRequired,
            List<GxrcCardDraft> items
    ) {}

    /**
     * 解析 RecommendByCaree JSON 响应（调研 3.5 / E07）：
     * - data 直接为岗位 JSONArray（无搜索接口的 items 包装）；
     * - 返回条数少于 pagesize（如请求 12 条返回 10 条）不代表末页，由空数组、重复页和预算控制停止；
     * - 独立映射 monthPayPackageFrom/To、distance、recommendType、describe、isDeliver、deliverText、chatStatus。
     */
    public static RecommendPageResult parseRecommendResponse(String jsonBody) {
        if (!isNonBlank(jsonBody)) {
            return new RecommendPageResult(false, false, List.of());
        }
        try {
            JSONObject root = new JSONObject(jsonBody.trim());
            int code = root.optInt("code", 0);
            if (code == 401) {
                return new RecommendPageResult(false, true, List.of());
            }
            Object dataObj = root.opt("data");
            if (code != 1 || !(dataObj instanceof JSONArray arr)) {
                return new RecommendPageResult(false, false, List.of());
            }
            List<GxrcCardDraft> out = new ArrayList<>();
            Set<String> seen = new HashSet<>();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject item = arr.optJSONObject(i);
                if (item == null || isNonJobCard(item)) continue;
                String guidHex = GxrcJobKey.extractGuidHex(firstNonBlank(
                        optText(item, "positionGuid"), optText(item, "positionGUID")));
                if (guidHex == null || !seen.add(guidHex)) continue;
                String jobName = stripHtml(optText(item, "positionName"));
                String companyName = stripHtml(optText(item, "enterpriseName"));
                if (jobName.isEmpty() || companyName.isEmpty()) continue;

                String salary = formatRecommendSalary(item);
                String location = stripHtml(firstNonBlank(optText(item, "workPlace"), optText(item, "workDistrict")));
                String degree = stripHtml(firstNonBlank(optText(item, "degreeName"), optText(item, "degree")));
                String exp = stripHtml(firstNonBlank(optText(item, "workAge"), optText(item, "requirementOfWorkAge")));
                String industry = stripHtml(optText(item, "enterpriseIndustryName"));
                String scale = stripHtml(optText(item, "enterpriseEmployeeNumberName"));
                String nature = stripHtml(optText(item, "enterprisePropertyName"));
                String desc = stripHtml(firstNonBlank(optText(item, "describe"), optText(item, "description")));
                String pubTime = firstNonBlank(optText(item, "publishTime"), optText(item, "publishTimeDescribe"));
                boolean online = item.optBoolean("online", false);
                boolean zhiliao = item.optBoolean("zhiliao", false) || item.optInt("chatStatus", 0) > 0;
                String hrActive = online ? "在线" : null;

                LinkedHashSet<String> welfareSet = new LinkedHashSet<>();
                collectJsonStringList(item.opt("positionWelfareNames"), welfareSet);
                LinkedHashSet<String> labelSet = new LinkedHashSet<>();
                collectJsonStringList(item.opt("positionKeywords"), labelSet);
                if (zhiliao) labelSet.add("支持直聊");
                String recType = stripHtml(optText(item, "recommendType"));
                if (!recType.isEmpty() && !"0".equals(recType) && recType.length() <= 16) {
                    labelSet.add("推荐:" + recType);
                }
                String distText = stripHtml(optText(item, "distance"));
                if (!distText.isEmpty() && distText.length() <= 16) {
                    labelSet.add("距离:" + distText);
                }
                boolean isDeliver = item.optBoolean("isDeliver", false);
                String deliverText = stripHtml(optText(item, "deliverText"));
                if (isDeliver || "已申请".equals(deliverText) || "已投递".equals(deliverText)) {
                    labelSet.add("官网已申请");
                }

                Double zoomX = parsePositiveDouble(item.opt("positionZoomX"));
                Double zoomY = parsePositiveDouble(item.opt("positionZoomY"));
                GeoLocationService.GeoPoint gcj = (zoomX != null && zoomY != null)
                        ? GeoLocationService.convertAndValidateGxrcBd09(zoomX, zoomY, location)
                        : null;

                out.add(GxrcCardDraft.builder()
                        .jobKey(GxrcJobKey.PREFIX + guidHex)
                        .externalJobId(guidHex)
                        .numericPositionId(extractNonZeroNumeric(item.opt("positionID")))
                        .numericEnterpriseId(extractNonZeroNumeric(item.opt("enterpriseID")))
                        .enterpriseGuid(GxrcJobKey.extractGuidHex(optText(item, "enterpriseGuid")))
                        .jobName(jobName)
                        .companyName(companyName)
                        .salary(nonBlankOrNull(salary))
                        .location(nonBlankOrNull(location))
                        .experience(nonBlankOrNull(exp))
                        .degree(nonBlankOrNull(degree))
                        .industry(nonBlankOrNull(industry))
                        .companyScale(nonBlankOrNull(scale))
                        .companyNature(nonBlankOrNull(nature))
                        .summaryDescription(nonBlankOrNull(desc))
                        .publishedAt(nonBlankOrNull(pubTime))
                        .sourceUrl(GxrcJobKey.canonicalDetailUrl(guidHex))
                        .hrActiveStatus(hrActive)
                        .zhiliaoSupported(zhiliao)
                        .rawZoomX(zoomX)
                        .rawZoomY(zoomY)
                        .longitude(gcj != null ? gcj.lng() : null)
                        .latitude(gcj != null ? gcj.lat() : null)
                        .geoSource(gcj != null ? GeoLocationService.SOURCE_GXRC_BD09 : null)
                        .welfareTags(new ArrayList<>(welfareSet))
                        .jobLabels(new ArrayList<>(labelSet))
                        .build());
            }
            return new RecommendPageResult(true, false, out);
        } catch (Exception e) {
            return new RecommendPageResult(false, false, List.of());
        }
    }

    private static String formatRecommendSalary(JSONObject item) {
        String explicit = stripHtml(firstNonBlank(optText(item, "payPackage"), optText(item, "paypackage")));
        if (!explicit.isEmpty()) return explicit;
        Double from = parsePositiveDouble(item.opt("monthPayPackageFrom"));
        Double to = parsePositiveDouble(item.opt("monthPayPackageTo"));
        if (from != null && to != null) {
            long f = Math.round(from);
            long t = Math.round(to);
            if (f >= 1000 && t >= 1000 && f % 1000 == 0 && t % 1000 == 0) {
                return (f / 1000) + "-" + (t / 1000) + "K";
            }
            return f + "-" + t + "元/月";
        }
        if (from != null) {
            return Math.round(from) + "元以上/月";
        }
        return "";
    }

    /**
     * 解析 SearchWithPush JSON 响应（过滤广告/外跳/非法 GUID，清洗高亮标签，不写伪活跃态）。
     */
    public static SearchPageResult parseSearchResponse(String jsonBody, String parentCityHint) {
        if (jsonBody == null || jsonBody.isBlank()) {
            return SearchPageResult.builder().validResponse(false).build();
        }
        try {
            JSONObject root = new JSONObject(jsonBody.trim());
            int code = root.optInt("code", 0);
            if (code == 401) {
                return SearchPageResult.builder().validResponse(false).loginRequired(true).build();
            }
            JSONObject data = root.optJSONObject("data");
            if (code != 1 || data == null || !data.has("items") || !(data.opt("items") instanceof JSONArray itemsArr)) {
                return SearchPageResult.builder().validResponse(false).build();
            }

            List<GxrcCardDraft> parsed = new ArrayList<>();
            int filtered = 0;
            for (int i = 0; i < itemsArr.length(); i++) {
                JSONObject item = itemsArr.optJSONObject(i);
                if (item == null) {
                    filtered++;
                    continue;
                }
                if (isNonJobCard(item)) {
                    filtered++;
                    continue;
                }
                String rawGuid = firstNonBlank(optText(item, "positionGuid"), optText(item, "positionGUID"));
                String guidHex = GxrcJobKey.extractGuidHex(rawGuid);
                if (guidHex == null) {
                    filtered++;
                    continue;
                }

                String jobName = stripHtml(optText(item, "positionName"));
                String companyName = stripHtml(optText(item, "enterpriseName"));
                if (jobName.isEmpty() || companyName.isEmpty()) {
                    filtered++;
                    continue;
                }

                String rawWorkPlace = stripHtml(optText(item, "workPlace"));
                String location = enrichLocationWithParentCity(rawWorkPlace, parentCityHint);

                String salary = stripHtml(optText(item, "payPackage"));
                String degree = stripHtml(optText(item, "degreeName"));
                String exp = firstNonBlank(stripHtml(optText(item, "workAge")), stripHtml(optText(item, "requirementOfWorkAge")));
                String industry = stripHtml(optText(item, "enterpriseIndustryName"));
                String scale = stripHtml(optText(item, "enterpriseEmployeeNumberName"));
                String nature = stripHtml(optText(item, "enterprisePropertyName"));
                String summaryDesc = stripHtml(optText(item, "description"));
                String publishTime = firstNonBlank(optText(item, "publishTime"), optText(item, "publishTimeDescribe"));

                int workPropId = item.optInt("workPropertyID", 0);
                boolean receiveGraduate = item.optBoolean("isReceiveGraduate", false);
                boolean emergency = item.optBoolean("emergencyRrecruitmentFlag", false)
                        || item.optBoolean("emergencyRecruitmentFlag", false);
                boolean online = item.optBoolean("online", false);
                boolean zhiliao = item.optBoolean("zhiliao", false);

                // 关键不变量 #3：仅 online=true 或可信带时效回复标签可入 hrActiveStatus；zhiliao 仅入 jobLabels
                String hrActiveStatus = null;
                if (online) {
                    hrActiveStatus = "在线";
                } else {
                    String lastReplyDesc = stripHtml(optText(item, "lastReplyMessageTimeDesc"));
                    String safeReply = GxrcService.sanitizeHrActiveStatus(lastReplyDesc);
                    if (safeReply != null && JobChangeLogService.hrHeatRank(safeReply) >= 0) {
                        hrActiveStatus = safeReply;
                    }
                }

                LinkedHashSet<String> welfareSet = new LinkedHashSet<>();
                collectJsonStringList(item.opt("positionWelfareNames"), welfareSet);

                LinkedHashSet<String> labelSet = new LinkedHashSet<>();
                collectJsonStringList(item.opt("positionKeywords"), labelSet);
                if (emergency) labelSet.add("急聘");
                if (receiveGraduate || workPropId == -1) labelSet.add("接收毕业生");
                if (zhiliao) labelSet.add("支持直聊");

                String recruitmentType = resolveRecruitmentType(workPropId, receiveGraduate, optText(item, "workProperty"));

                Double zoomX = parsePositiveDouble(item.opt("positionZoomX"));
                Double zoomY = parsePositiveDouble(item.opt("positionZoomY"));
                GeoLocationService.GeoPoint gcj = (zoomX != null && zoomY != null)
                        ? GeoLocationService.convertAndValidateGxrcBd09(zoomX, zoomY, location)
                        : null;

                parsed.add(GxrcCardDraft.builder()
                        .jobKey(GxrcJobKey.PREFIX + guidHex)
                        .externalJobId(guidHex)
                        .numericPositionId(extractNonZeroNumeric(item.opt("positionID")))
                        .numericEnterpriseId(extractNonZeroNumeric(item.opt("enterpriseID")))
                        .enterpriseGuid(GxrcJobKey.extractGuidHex(optText(item, "enterpriseGuid")))
                        .jobName(jobName)
                        .companyName(companyName)
                        .salary(nonBlankOrNull(salary))
                        .location(nonBlankOrNull(location))
                        .experience(nonBlankOrNull(exp))
                        .degree(nonBlankOrNull(degree))
                        .industry(nonBlankOrNull(industry))
                        .companyScale(nonBlankOrNull(scale))
                        .companyNature(nonBlankOrNull(nature))
                        .summaryDescription(nonBlankOrNull(summaryDesc))
                        .publishedAt(nonBlankOrNull(publishTime))
                        .recruitmentType(recruitmentType)
                        .sourceUrl(GxrcJobKey.canonicalDetailUrl(guidHex))
                        .hrActiveStatus(hrActiveStatus)
                        .zhiliaoSupported(zhiliao)
                        .rawZoomX(zoomX)
                        .rawZoomY(zoomY)
                        .longitude(gcj != null ? gcj.lng() : null)
                        .latitude(gcj != null ? gcj.lat() : null)
                        .geoSource(gcj != null ? GeoLocationService.SOURCE_GXRC_BD09 : null)
                        .welfareTags(new ArrayList<>(welfareSet))
                        .jobLabels(new ArrayList<>(labelSet))
                        .build());
            }

            return SearchPageResult.builder()
                    .validResponse(true)
                    .pageIndex(data.optInt("pageIndex", 1))
                    .pageSize(data.optInt("pageSize", LOGGED_IN_PAGE_SIZE))
                    .totalCount(data.optInt("totalCount", parsed.size()))
                    .totalPages(data.optInt("totalPages", 1))
                    .hasNextPages(data.optBoolean("hasNextPages", false))
                    .filteredNonJobCount(filtered)
                    .items(parsed)
                    .build();
        } catch (Exception e) {
            log.debug("解析广西人才网搜索 JSON 失败: {}", e.getMessage());
            return SearchPageResult.builder().validResponse(false).build();
        }
    }

    /**
     * 解析 www.gxrc.com/jobDetail/<guid> SSR HTML（不依赖动态百度地图 <a> 锚点，不揭码电话邮箱）。
     */
    public static GxrcDetailDraft parseDetailPageHtml(
            String html,
            String url,
            Double searchZoomX,
            Double searchZoomY,
            String cityHint
    ) {
        GxrcDetailDraft draft = new GxrcDetailDraft();
        if (html == null || html.isBlank()) return draft;

        String title = stripHtml(firstGroup(H1_TITLE_PATTERN, html));
        if (title.isEmpty()) title = stripHtml(firstGroup(FALLBACK_H1_PATTERN, html));
        draft.setJobName(nonBlankOrNull(title));

        draft.setSalary(nonBlankOrNull(stripHtml(firstGroup(SALARY_DIV_PATTERN, html))));

        // .base-info p.detail 管道分隔摘要（地区 | 学历 | 经验 | 招聘人数）
        String summaryBar = stripHtml(firstGroup(DETAIL_SUMMARY_P_PATTERN, html));
        if (!summaryBar.isEmpty()) {
            String[] tokens = summaryBar.split("[|｜]");
            for (int i = 0; i < tokens.length; i++) {
                String tok = tokens[i].trim();
                if (tok.isEmpty()) continue;
                if (i == 0 && draft.getLocation() == null && !tok.contains("人") && !DEGREE_PATTERN.matcher(tok).find()) {
                    draft.setLocation(enrichLocationWithParentCity(tok, cityHint));
                } else if (draft.getDegree() == null && DEGREE_PATTERN.matcher(tok).find()) {
                    draft.setDegree(tok);
                } else if (draft.getExperience() == null && EXP_PATTERN.matcher(tok).find()) {
                    draft.setExperience(tok);
                }
            }
        }

        // 完整 JD & 公司简介
        String fullJd = stripHtmlPreserveNewlines(firstGroup(PRE_JD_PATTERN, html));
        String intro = stripHtmlPreserveNewlines(firstGroup(PRE_INTRO_PATTERN, html));
        draft.setJobDescription(nonBlankOrNull(fullJd));
        draft.setIntroduce(nonBlankOrNull(intro));

        // 福利标签：.welfare-con.con ul li
        LinkedHashSet<String> welfareTags = new LinkedHashSet<>();
        String welfareUl = firstGroup(WELFARE_CON_PATTERN, html);
        if (!welfareUl.isEmpty()) {
            Matcher lm = LI_PATTERN.matcher(welfareUl);
            while (lm.find()) {
                String tag = stripHtml(lm.group(1));
                if (!tag.isEmpty() && tag.length() <= 24) welfareTags.add(tag);
            }
        }
        draft.setWelfareTags(new ArrayList<>(welfareTags));

        // 职位关键词标签：.layui-keyword-text
        LinkedHashSet<String> labelSet = new LinkedHashSet<>();
        Matcher km = KEYWORD_SPAN_PATTERN.matcher(html);
        while (km.find()) {
            String kw = stripHtml(km.group(1));
            if (!kw.isEmpty() && kw.length() <= 24) labelSet.add(kw);
        }
        draft.setJobLabels(new ArrayList<>(labelSet));

        // 附加要求与更新时间：.contact-info-con.con p.requirements
        Matcher reqMatcher = REQUIREMENTS_P_PATTERN.matcher(html);
        while (reqMatcher.find()) {
            String line = stripHtml(reqMatcher.group(1));
            if (line.isEmpty()) continue;
            extractLabeledField(line, "专业要求", v -> {
                if (draft.getMajorRequirements() == null) draft.setMajorRequirements(v);
            });
            extractLabeledField(line, "工作性质", v -> {
                if (draft.getRecruitmentType() == null) draft.setRecruitmentType(resolveRecruitmentType(0, false, v));
            });
            extractLabeledField(line, "更新时间", v -> {
                if (draft.getPublishedAt() == null) draft.setPublishedAt(v);
            });
            extractLabeledField(line, "发布时间", v -> {
                if (draft.getPublishedAt() == null) draft.setPublishedAt(v);
            });
            extractLabeledField(line, "工作地点", v -> {
                if (draft.getLocation() == null) draft.setLocation(enrichLocationWithParentCity(v, cityHint));
            });
        }

        // 地址与联系人姓氏（不读取掩码电话/邮箱，不把通称当招聘人）
        String contactSection = firstGroup(CONTACT_CON_PATTERN, html);
        String scanScope = !contactSection.isEmpty() ? contactSection : html;
        Matcher pm = CONTACT_P_PATTERN.matcher(scanScope);
        while (pm.find()) {
            String attrs = pm.group(1) != null ? pm.group(1) : "";
            if (attrs.contains("requirements")) continue;
            String inner = pm.group(2) != null ? pm.group(2) : "";
            if (inner.contains("entPhone") || inner.contains("entEmail") || inner.contains("checkEntContact")) {
                continue;
            }
            String line = stripHtml(inner).replace("查看地图", "").trim();
            if (line.isEmpty()) continue;
            extractLabeledField(line, "工作地址", v -> {
                if (draft.getCompanyAddress() == null) draft.setCompanyAddress(v);
            });
            extractLabeledField(line, "上班地址", v -> {
                if (draft.getCompanyAddress() == null) draft.setCompanyAddress(v);
            });
            extractLabeledField(line, "联系地址", v -> {
                if (draft.getCompanyAddress() == null) draft.setCompanyAddress(v);
            });
            extractLabeledField(line, "联系人", v -> {
                String clean = v.replaceAll("[（(].*?[）)]", "").trim();
                if (!clean.isEmpty() && clean.length() <= 16 && !GENERIC_HR_PATTERN.matcher(clean).matches()
                        && !clean.contains("*") && draft.getHrName() == null) {
                    draft.setHrName(clean);
                }
            });
        }

        // 企业侧栏
        Matcher entLink = ENT_NAME_LINK_PATTERN.matcher(html);
        if (entLink.find()) {
            String href = entLink.group(1);
            String entName = stripHtml(entLink.group(2));
            if (!entName.isEmpty()) draft.setCompanyName(entName);
            if (href != null) {
                int idx = href.lastIndexOf('/');
                if (idx >= 0 && idx + 1 < href.length()) {
                    String maybeGuid = href.substring(idx + 1).replaceFirst("\\?.*$", "");
                    draft.setEnterpriseGuid(GxrcJobKey.extractGuidHex(maybeGuid));
                }
            }
        }
        String entDetails = firstGroup(ENT_DETAILS_PATTERN, html);
        if (!entDetails.isEmpty()) {
            Matcher em = CONTACT_P_PATTERN.matcher(entDetails);
            while (em.find()) {
                String line = stripHtml(em.group(2));
                extractLabeledField(line, "行业", v -> { if (draft.getIndustry() == null) draft.setIndustry(v); });
                extractLabeledField(line, "规模", v -> { if (draft.getCompanyScale() == null) draft.setCompanyScale(v); });
                extractLabeledField(line, "性质", v -> { if (draft.getCompanyNature() == null) draft.setCompanyNature(v); });
            }
        }

        // 原始 BD-09 隐藏域坐标（与列表 zoomX/Y 交叉核验后仅做单次 BD-09 -> GCJ-02 转换）
        Double hiddenLng = parseHiddenDouble(HIDDEN_LNG_PATTERN, html);
        Double hiddenLat = parseHiddenDouble(HIDDEN_LAT_PATTERN, html);
        String effectiveCity = firstNonBlank(draft.getLocation(), draft.getCompanyAddress(), cityHint);
        GeoLocationService.GeoPoint calibrated = calibrateAndConvertCoords(
                hiddenLng, hiddenLat, searchZoomX, searchZoomY, effectiveCity);
        if (calibrated != null) {
            draft.setLongitude(calibrated.lng());
            draft.setLatitude(calibrated.lat());
            draft.setGeoSource(GeoLocationService.SOURCE_GXRC_BD09);
        }

        return draft;
    }

    /**
     * 交叉校验详情隐藏域与列表候选 BD-09 坐标，确保只转换一次且剔除异常/冲突点。
     */
    static GeoLocationService.GeoPoint calibrateAndConvertCoords(
            Double detailLng, Double detailLat,
            Double searchLng, Double searchLat,
            String expectedCityHint
    ) {
        GeoLocationService.GeoPoint fromDetail = (detailLng != null && detailLat != null)
                ? GeoLocationService.convertAndValidateGxrcBd09(detailLng, detailLat, expectedCityHint)
                : null;
        GeoLocationService.GeoPoint fromSearch = (searchLng != null && searchLat != null)
                ? GeoLocationService.convertAndValidateGxrcBd09(searchLng, searchLat, expectedCityHint)
                : null;
        if (fromDetail != null && fromSearch != null) {
            // 两处都有效且差异 <= 50km 以详情隐藏域为准；冲突 > 50km 则降级返回 null（退回城市/区县估算）
            double diffKm = GeoLocationService.straightLineKm(
                    fromDetail.lng(), fromDetail.lat(), fromSearch.lng(), fromSearch.lat());
            return diffKm <= 50.0 ? fromDetail : null;
        }
        return fromDetail != null ? fromDetail : fromSearch;
    }

    /**
     * 执行广西人才网单账号串行采集（支持多方向公平配额轮转、指定方向快扫、断点去重续扫、详情按需补齐与通知触发）。
     */
    public CollectionResult executeCollection(
            Long explicitTrackId,
            boolean fullMode,
            BooleanSupplier stopRequested,
            Consumer<JobProgressMessage> progressSink
    ) {
        Consumer<JobProgressMessage> emit = progressSink != null ? progressSink : msg -> {};
        BooleanSupplier shouldStop = stopRequested != null ? stopRequested : () -> false;

        if (playwrightManager == null || gxrcService == null) {
            return CollectionResult.builder()
                    .summaryMessage("广西人才网采集依赖未就绪")
                    .build();
        }
        if (!playwrightManager.ensureLoggedInOrWake(ScoringModels.PLATFORM_GXRC)) {
            return CollectionResult.builder()
                    .loginExpired(true)
                    .summaryMessage("广西人才网未登录或登录态已失效，请重新登录后再采集")
                    .build();
        }

        GxrcConfigDto cfg = gxrcService.getConfig();
        boolean runKeywordSearch = cfg.isEnableKeywordSearch();
        boolean runExpectFeed = cfg.isEnableExpectFeed();
        if (!runKeywordSearch && !runExpectFeed) {
            return CollectionResult.builder()
                    .summaryMessage("已关闭广西人才网关键词搜索与推荐流，跳过本轮采集")
                    .build();
        }

        int totalScanLimit = fullMode ? cfg.getFullMaxScan() : cfg.getMonitorMaxScan();
        int rawDetailBudget = cfg.getDetailBudgetPerRun();
        boolean inCooldown = platformRiskCooldown != null
                && platformRiskCooldown.isActive(ScoringModels.PLATFORM_GXRC, Instant.now());
        int totalDetailBudget = CollectionLimitPolicy.resolveEffectivePerRunDetailLimit(rawDetailBudget, inCooldown);
        boolean isBaselineRun = gxrcService.countTotalJobs() == 0;

        // 1. 解析多方向执行队列（按最久未执行优先）与公平配额；若推荐流与关键词搜索同时开启，共享总预算（推荐流最多占 40%，绝不饿死关键词搜索且总量严控 <= totalScanLimit）
        List<PlatformExpectationBindingEntity> expectBindings = runExpectFeed && platformExpectationService != null
                ? platformExpectationService.listActiveBindingsForExecution(ScoringModels.PLATFORM_GXRC, explicitTrackId)
                : List.of();
        boolean willRunExpectFeed = runExpectFeed && (!expectBindings.isEmpty()
                || (platformExpectationService != null && (explicitTrackId == null || explicitTrackId <= 0)));
        int recommendScanBudget = !willRunExpectFeed ? 0
                : (runKeywordSearch ? Math.max(1, (int) Math.floor(totalScanLimit * 0.4)) : totalScanLimit);
        int recommendDetailBudget = !willRunExpectFeed ? 0
                : (runKeywordSearch ? Math.max(0, (int) Math.floor(totalDetailBudget * 0.4)) : totalDetailBudget);
        int keywordScanBudget = Math.max(0, totalScanLimit - recommendScanBudget);
        int keywordDetailBudget = Math.max(0, totalDetailBudget - recommendDetailBudget);

        List<TrackExecutionPlan> plans = runKeywordSearch
                ? buildExecutionPlans(cfg, explicitTrackId, keywordScanBudget > 0 ? keywordScanBudget : totalScanLimit,
                        keywordDetailBudget > 0 ? keywordDetailBudget : totalDetailBudget)
                : List.of();
        if (plans.isEmpty() && !runExpectFeed) {
            return CollectionResult.builder()
                    .summaryMessage("未配置有效的广西区内目标城市（广西人才网仅扫描广西区内城市/区县，请先在平台配置或求职方向中勾选南宁、桂林等广西城市）")
                    .build();
        }
        if (plans.isEmpty() && runExpectFeed && expectBindings.isEmpty() && explicitTrackId != null && explicitTrackId > 0) {
            return CollectionResult.builder()
                    .summaryMessage("该方向尚未绑定广西人才网自选求职意向且已关闭关键词搜索，跳过本轮采集")
                    .build();
        }
        if (plans.isEmpty() && !runKeywordSearch && runExpectFeed && platformExpectationService == null) {
            return CollectionResult.builder()
                    .summaryMessage("已关闭广西人才网关键词搜索，本轮跳过关键词采集")
                    .build();
        }
        // 若关键词搜索因无有效广西城市计划为空，但推荐流开启，则允许推荐流使用全部预算
        if (plans.isEmpty() && willRunExpectFeed) {
            recommendScanBudget = totalScanLimit;
            recommendDetailBudget = totalDetailBudget;
        }
        final int effectiveRecScanBudget = recommendScanBudget;
        final int effectiveRecDetailBudget = recommendDetailBudget;

        return playwrightManager.callWithReadOnlyTab(ScoringModels.PLATFORM_GXRC, searchPage -> {
            // 2. 在 s.gxrc.com 上核验登录态与轻量切号守卫（不清空旧数据）
            String accountFp = verifySearchOriginIdentity(searchPage);
            if (accountFp == null) {
                playwrightManager.invalidateGxrcLogin();
                return CollectionResult.builder()
                        .loginExpired(true)
                        .summaryMessage("广西人才网登录态已失效，请重新登录后再试")
                        .build();
            }
            if ("ACCOUNT_MISMATCH".equals(accountFp)) {
                resumeCheckpoints.clear();
                return CollectionResult.builder()
                        .accountMismatchPaused(true)
                        .summaryMessage("检测到广西人才网当前登录账号与本地已记录账号不一致，已暂停个人同步以防串号，已有数据已完整保留")
                        .build();
            }

            int totalScanned = 0;
            int totalNew = 0;
            int totalDetailFetched = 0;
            boolean stopped = false;
            boolean loginExpired = false;
            boolean riskPaused = false;
            String riskUrl = null;
            Set<String> seenInRun = new HashSet<>();
            Map<Long, List<Long>> newJobIdsByTrack = new LinkedHashMap<>();
            List<Long> fallbackNewJobIds = new ArrayList<>();
            Map<Long, Set<Long>> rescoreIdsByTrack = new LinkedHashMap<>();

            // 详情页走同域 www.gxrc.com 独立临时页，推荐流走同域 my.gxrc.com 独立临时页，绝不跨源直读
            Page detailPage = null;
            Page recommendPage = null;
            int runDetailUsed = 0;
            try {
                // 2.5 若开启「平台自选期望推荐流」，先在分配的推荐流预算内采集 RecommendByCaree（按意向分流；账号级推荐不重复复制给多方向）
                if (willRunExpectFeed && effectiveRecScanBudget > 0 && !shouldStop.getAsBoolean() && totalScanned < totalScanLimit) {
                    record RecommendSlice(int careerId, String expectId, String expectLabel, Long boundTrackId) {}
                    List<RecommendSlice> recSlices = new ArrayList<>();
                    Set<Integer> seenCareerIds = new LinkedHashSet<>();
                    for (PlatformExpectationBindingEntity b : expectBindings) {
                        if (b == null) continue;
                        int cid = parseNonNegativeIntSafe(b.getPositionCode());
                        if (cid > 0 && seenCareerIds.add(cid)) {
                            recSlices.add(new RecommendSlice(cid, b.getExpectId(), b.getExpectLabel(), b.getTrackId()));
                        }
                    }
                    if (recSlices.isEmpty() && (explicitTrackId == null || explicitTrackId <= 0)) {
                        // 无已绑定细分意向时，仅作为账号级推荐拉取 1 次（不复制为多方向独占）
                        recSlices.add(new RecommendSlice(0, "gxrc:account-recommend", "广西人才网账号推荐", null));
                    }

                    if (!recSlices.isEmpty()) {
                        recommendPage = playwrightManager.openBackgroundReadOnlySubTab(
                                ScoringModels.PLATFORM_GXRC, "广西人才网推荐流只读页");
                        if (recommendPage != null) {
                            GxrcReadPage myNav = GxrcReadPage.navigateSameOrigin(
                                    recommendPage, GxrcPlatformFeedProvider.MY_HOME_URL, GxrcReadPage.HOST_MY, 500);
                            if (myNav.statusCode() == 401 || GxrcReadPage.isLoginUrl(myNav.finalUrl())) {
                                playwrightManager.invalidateGxrcLogin();
                                loginExpired = true;
                            } else if (myNav.statusCode() == 403 || myNav.statusCode() == 429
                                    || GxrcReadPage.isRiskOrChallengePage(myNav.finalUrl(), myNav.title(), myNav.body())) {
                                if (platformRiskCooldown != null) {
                                    platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
                                }
                                riskPaused = true;
                                riskUrl = myNav.finalUrl();
                            } else {
                                int recScannedTotal = 0;
                                int recDetailUsed = 0;
                                int perSliceCap = Math.max(1, effectiveRecScanBudget / recSlices.size());
                                for (RecommendSlice rs : recSlices) {
                                    if (shouldStop.getAsBoolean() || loginExpired || riskPaused
                                            || totalScanned >= totalScanLimit
                                            || recScannedTotal >= effectiveRecScanBudget) {
                                        break;
                                    }
                                    int sliceScanned = 0;
                                    Set<String> seenRecPageSigs = new HashSet<>();
                                    for (int recPageNum = 1; recPageNum <= 5
                                            && !shouldStop.getAsBoolean()
                                            && totalScanned < totalScanLimit
                                            && recScannedTotal < effectiveRecScanBudget
                                            && sliceScanned < perSliceCap; recPageNum++) {
                                        String payload = buildRecommendPayload(
                                                rs.careerId(), recPageNum, RECOMMEND_PAGE_SIZE, cfg.getSalaryCodes());
                                        GxrcReadPage recResp = GxrcReadPage.postJsonSameOrigin(
                                                recommendPage, RECOMMEND_BY_CAREE_API_URL, GxrcReadPage.HOST_MY, payload);
                                        if (recResp.statusCode() == 401 || GxrcReadPage.isLoginUrl(recResp.finalUrl())) {
                                            playwrightManager.invalidateGxrcLogin();
                                            loginExpired = true;
                                            break;
                                        }
                                        if (recResp.statusCode() == 403 || recResp.statusCode() == 429
                                                || GxrcReadPage.isRiskOrChallengePage(recResp.finalUrl(), recResp.title(), recResp.body())) {
                                            if (platformRiskCooldown != null) {
                                                platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
                                            }
                                            riskPaused = true;
                                            riskUrl = recResp.finalUrl();
                                            break;
                                        }
                                        if (!recResp.ok() || recResp.statusCode() != 200) break;
                                        RecommendPageResult recParsed = parseRecommendResponse(recResp.body());
                                        if (recParsed.loginRequired()) {
                                            playwrightManager.invalidateGxrcLogin();
                                            loginExpired = true;
                                            break;
                                        }
                                        // 短页 != 末页（E07），仅空数组、重复页或达到预算时停止
                                        if (!recParsed.validResponse() || recParsed.items().isEmpty()) break;
                                        String recSig = buildPageSignature(recParsed.items());
                                        if (!seenRecPageSigs.add(recSig)) break;

                                        for (GxrcCardDraft card : recParsed.items()) {
                                            if (shouldStop.getAsBoolean() || totalScanned >= totalScanLimit
                                                    || recScannedTotal >= effectiveRecScanBudget
                                                    || sliceScanned >= perSliceCap) {
                                                break;
                                            }
                                            if (!seenInRun.add(card.getJobKey())) continue;

                                            GxrcJobEntity existing = gxrcService.findByJobKey(card.getJobKey());
                                            boolean needsDetail = existing == null
                                                    || !Integer.valueOf(1).equals(existing.getJdComplete())
                                                    || !isNonBlank(existing.getJobDescription());
                                            GxrcDetailDraft detailDraft = null;
                                            boolean detailFetched = false;
                                            boolean verifiedClosed = false;
                                            if (needsDetail && recDetailUsed < effectiveRecDetailBudget
                                                    && runDetailUsed < totalDetailBudget
                                                    && gxrcService.reserveDetailAttempt(cfg.getDailyDetailBudget())) {
                                                recDetailUsed++;
                                                runDetailUsed++;
                                                sleepJitter(650, 1200, shouldStop);
                                                if (shouldStop.getAsBoolean()) {
                                                    stopped = true;
                                                    break;
                                                }
                                                if (detailPage == null || detailPage.isClosed()) {
                                                    detailPage = playwrightManager.openBackgroundReadOnlySubTab(
                                                            ScoringModels.PLATFORM_GXRC, "广西人才网详情只读临时页");
                                                }
                                                if (detailPage != null) {
                                                    GxrcReadPage dResp = GxrcReadPage.fetchHtmlSameOrigin(
                                                            detailPage, card.getSourceUrl(), GxrcReadPage.HOST_WWW);
                                                    GxrcReadPage.AvailabilityVerdict verdict = GxrcReadPage.evaluateDetailAvailability(
                                                            card.getExternalJobId(), card.getNumericPositionId(),
                                                            dResp.finalUrl(), dResp.statusCode(), dResp.title(), dResp.body());
                                                    if (verdict == GxrcReadPage.AvailabilityVerdict.RISK_PAUSED) {
                                                        if (platformRiskCooldown != null) {
                                                            platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
                                                        }
                                                        riskPaused = true;
                                                        riskUrl = dResp.finalUrl();
                                                        break;
                                                    }
                                                    if (verdict == GxrcReadPage.AvailabilityVerdict.NOT_LOGGED_IN) {
                                                        playwrightManager.invalidateGxrcLogin();
                                                        loginExpired = true;
                                                        break;
                                                    }
                                                    if (verdict == GxrcReadPage.AvailabilityVerdict.CLOSED) {
                                                        verifiedClosed = true;
                                                        if (existing != null && existing.getId() != null) {
                                                            gxrcService.markJobClosedWithoutTouchingUpdatedAt(existing.getId());
                                                        }
                                                    } else if (verdict == GxrcReadPage.AvailabilityVerdict.ACTIVE) {
                                                        detailDraft = parseDetailPageHtml(
                                                                dResp.body(), dResp.finalUrl(),
                                                                card.getRawZoomX(), card.getRawZoomY(), card.getLocation());
                                                        detailFetched = isNonBlank(detailDraft.getJobDescription());
                                                        if (detailFetched) totalDetailFetched++;
                                                    } else if (existing != null) {
                                                        gxrcService.touchDetailAttempted(existing.getId());
                                                    }
                                                }
                                            }
                                            if (stopped || loginExpired || riskPaused) break;
                                            if (verifiedClosed) {
                                                totalScanned++;
                                                recScannedTotal++;
                                                sliceScanned++;
                                                continue;
                                            }
                                            GxrcJobEntity entity = toEntity(card, detailDraft);
                                            entity.setSourceType(CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED);
                                            entity.setSourceExpectId(rs.expectId());
                                            entity.setSourceExpectLabel(rs.expectLabel());
                                            List<Long> trackList = rs.boundTrackId() != null && rs.boundTrackId() > 0
                                                    ? List.of(rs.boundTrackId()) : List.of();
                                            GxrcService.UpsertOutcome outcome = gxrcService.upsertJob(
                                                    entity, detailFetched, isBaselineRun, trackList, null);
                                            totalScanned++;
                                            recScannedTotal++;
                                            sliceScanned++;
                                            if (outcome.entity() != null && outcome.entity().getId() != null) {
                                                Long rowId = outcome.entity().getId();
                                                if (outcome.insertedNew()) {
                                                    totalNew++;
                                                    if (!isBaselineRun) {
                                                        if (rs.boundTrackId() != null && rs.boundTrackId() > 0) {
                                                            newJobIdsByTrack.computeIfAbsent(rs.boundTrackId(), k -> new ArrayList<>()).add(rowId);
                                                        } else {
                                                            fallbackNewJobIds.add(rowId);
                                                        }
                                                    }
                                                }
                                                if (outcome.insertedNew() || detailFetched) {
                                                    long scoreKey = rs.boundTrackId() != null && rs.boundTrackId() > 0 ? rs.boundTrackId() : 0L;
                                                    rescoreIdsByTrack.computeIfAbsent(scoreKey, k -> new LinkedHashSet<>()).add(rowId);
                                                }
                                            }
                                        }
                                        if (stopped || loginExpired || riskPaused) break;
                                        sleepJitter(800, 1500, shouldStop);
                                    }
                                }
                            }
                        }
                    }
                }

                for (int planIdx = 0; planIdx < plans.size(); planIdx++) {
                    if (shouldStop.getAsBoolean() || loginExpired || riskPaused || totalScanned >= totalScanLimit) {
                        if (shouldStop.getAsBoolean()) stopped = true;
                        break;
                    }
                    TrackExecutionPlan plan = plans.get(planIdx);
                    if (plan.scanBudget() <= 0) continue;

                    Long activeTrackId = plan.track() != null ? plan.track().getId() : null;
                    String activeTrackName = plan.track() != null ? plan.track().getName() : "平台配置";
                    if (monitorCoordinator != null && activeTrackId != null) {
                        monitorCoordinator.setActiveTrack(ScoringModels.PLATFORM_GXRC, activeTrackId, activeTrackName);
                    }

                    emit.accept(JobProgressMessage.info(ScoringModels.PLATFORM_GXRC,
                            String.format("开始采集 [%s]（扫描上限 %d，详情额度 %d）",
                                    activeTrackName, plan.scanBudget(), plan.detailBudget())));

                    int trackScanned = 0;
                    int trackDetailUsed = 0;
                    boolean trackFailed = false;

                    for (String keyword : plan.keywords()) {
                        if (shouldStop.getAsBoolean() || trackScanned >= plan.scanBudget()
                                || totalScanned >= totalScanLimit) break;
                        int maxForKeyword = Math.max(1, cfg.getMaxJobsPerKeyword());
                        int keywordScanned = 0;

                        for (GxrcDictionaries.LocationQuerySlice slice : plan.location().toQuerySlices()) {
                            if (shouldStop.getAsBoolean() || trackScanned >= plan.scanBudget()
                                    || totalScanned >= totalScanLimit
                                    || keywordScanned >= maxForKeyword) {
                                break;
                            }
                            String querySig = buildQuerySignature(keyword, slice, cfg);
                            String cpKey = accountFp + "|" + (activeTrackId != null ? activeTrackId : 0L) + "|" + querySig;
                            int startPage = Math.max(1, resumeCheckpoints.getOrDefault(cpKey, 1) - 1);
                            if (fullMode) startPage = 1;

                            Set<String> seenPageSignatures = new HashSet<>();
                            int consecutiveExisting = 0;
                            int pageNum = startPage;
                            boolean queryCompletedCleanly = false;

                            while (!shouldStop.getAsBoolean() && trackScanned < plan.scanBudget()
                                    && totalScanned < totalScanLimit
                                    && keywordScanned < maxForKeyword) {
                                SearchQueryParams query = SearchQueryParams.builder()
                                        .keyword(keyword)
                                        .page(pageNum)
                                        .pageSize(LOGGED_IN_PAGE_SIZE)
                                        .workPlace(slice.workPlaceCodes())
                                        .businessDistinct(slice.businessDistinctCodes())
                                        .payment(cfg.getSalaryCodes())
                                        .degreeCode(cfg.getDegreeCode())
                                        .orderType(cfg.getOrderType())
                                        .workProperty(cfg.getWorkProperty())
                                        .workAge(cfg.getWorkAge())
                                        .firstPublishDate(cfg.getFirstDay())
                                        .enterpriseProperty(cfg.getEnterpriseProperties())
                                        .enterpriseEmployeeNumber(cfg.getEmployeeNumbers())
                                        .welfare(cfg.getWelfares())
                                        .online(cfg.getOnlyOnlineHr() != 0)
                                        .emergency(cfg.getEmergencyOnly() != 0)
                                        .build();

                                GxrcReadPage resp = GxrcReadPage.postJsonSameOrigin(
                                        searchPage, SEARCH_API_URL, GxrcReadPage.HOST_SEARCH, buildSearchPayload(query));
                                if (resp.statusCode() == 401 || GxrcReadPage.isLoginUrl(resp.finalUrl())) {
                                    playwrightManager.invalidateGxrcLogin();
                                    loginExpired = true;
                                    trackFailed = true;
                                    break;
                                }
                                if (resp.statusCode() == 403 || resp.statusCode() == 429
                                        || GxrcReadPage.isRiskOrChallengePage(resp.finalUrl(), resp.title(), resp.body())) {
                                    if (platformRiskCooldown != null) {
                                        platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
                                    }
                                    riskPaused = true;
                                    riskUrl = resp.finalUrl();
                                    trackFailed = true;
                                    break;
                                }
                                if (!resp.ok() || resp.statusCode() != 200) {
                                    trackFailed = true;
                                    break;
                                }

                                SearchPageResult parsed = parseSearchResponse(resp.body(), slice.parentCityHint());
                                if (parsed.isLoginRequired()) {
                                    playwrightManager.invalidateGxrcLogin();
                                    loginExpired = true;
                                    trackFailed = true;
                                    break;
                                }
                                if (!parsed.isValidResponse()) {
                                    trackFailed = true;
                                    break;
                                }
                                if (parsed.getItems().isEmpty()) {
                                    queryCompletedCleanly = true;
                                    break;
                                }

                                String pageSig = buildPageSignature(parsed.getItems());
                                if (!seenPageSignatures.add(pageSig)) {
                                    queryCompletedCleanly = true;
                                    break;
                                }

                                for (GxrcCardDraft card : parsed.getItems()) {
                                    if (shouldStop.getAsBoolean() || trackScanned >= plan.scanBudget()
                                            || totalScanned >= totalScanLimit
                                            || keywordScanned >= maxForKeyword) {
                                        break;
                                    }
                                    if (!seenInRun.add(card.getJobKey())) {
                                        // 同轮重复命中：若来自不同方向，仍补挂 trackId
                                        if (activeTrackId != null) {
                                            GxrcJobEntity existingSameRun = gxrcService.findByJobKey(card.getJobKey());
                                            if (existingSameRun != null) {
                                                gxrcService.upsertJob(toEntity(card, null), false, isBaselineRun,
                                                        List.of(activeTrackId), keyword);
                                                rescoreIdsByTrack.computeIfAbsent(activeTrackId, k -> new LinkedHashSet<>())
                                                        .add(existingSameRun.getId());
                                            }
                                        }
                                        continue;
                                    }

                                    GxrcJobEntity existing = gxrcService.findByJobKey(card.getJobKey());
                                    boolean needsDetail = existing == null
                                            || !Integer.valueOf(1).equals(existing.getJdComplete())
                                            || !isNonBlank(existing.getJobDescription());

                                    GxrcDetailDraft detailDraft = null;
                                    boolean detailFetched = false;
                                    boolean verifiedClosed = false;
                                    if (needsDetail && trackDetailUsed < plan.detailBudget()
                                            && runDetailUsed < totalDetailBudget
                                            && gxrcService.reserveDetailAttempt(cfg.getDailyDetailBudget())) {
                                        trackDetailUsed++;
                                        runDetailUsed++;
                                        sleepJitter(650, 1300, shouldStop);
                                        if (shouldStop.getAsBoolean()) {
                                            stopped = true;
                                            break;
                                        }
                                        if (detailPage == null || detailPage.isClosed()) {
                                            detailPage = playwrightManager.openBackgroundReadOnlySubTab(
                                                    ScoringModels.PLATFORM_GXRC, "广西人才网详情只读临时页");
                                        }
                                        if (detailPage != null) {
                                            GxrcReadPage detailResp = GxrcReadPage.fetchHtmlSameOrigin(
                                                    detailPage, card.getSourceUrl(), GxrcReadPage.HOST_WWW);
                                            if (detailResp.statusCode() == 403 || detailResp.statusCode() == 429
                                                    || GxrcReadPage.isRiskOrChallengePage(detailResp.finalUrl(), detailResp.title(), detailResp.body())) {
                                                if (platformRiskCooldown != null) {
                                                    platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
                                                }
                                                riskPaused = true;
                                                riskUrl = detailResp.finalUrl();
                                                trackFailed = true;
                                                break;
                                            }
                                            if (detailResp.statusCode() == 401 || GxrcReadPage.isLoginUrl(detailResp.finalUrl())) {
                                                playwrightManager.invalidateGxrcLogin();
                                                loginExpired = true;
                                                trackFailed = true;
                                                break;
                                            }
                                            GxrcReadPage.AvailabilityVerdict verdict = GxrcReadPage.evaluateDetailAvailability(
                                                    card.getExternalJobId(), card.getNumericPositionId(),
                                                    detailResp.finalUrl(), detailResp.statusCode(),
                                                    detailResp.title(), detailResp.body());
                                            if (verdict == GxrcReadPage.AvailabilityVerdict.CLOSED) {
                                                verifiedClosed = true;
                                                if (existing != null && existing.getId() != null) {
                                                    gxrcService.markJobClosedWithoutTouchingUpdatedAt(existing.getId());
                                                }
                                            } else if (verdict == GxrcReadPage.AvailabilityVerdict.ACTIVE) {
                                                detailDraft = parseDetailPageHtml(
                                                        detailResp.body(), detailResp.finalUrl(),
                                                        card.getRawZoomX(), card.getRawZoomY(), card.getLocation());
                                                detailFetched = isNonBlank(detailDraft.getJobDescription());
                                                if (detailFetched) totalDetailFetched++;
                                            } else if (existing != null) {
                                                gxrcService.touchDetailAttempted(existing.getId());
                                            }
                                        }
                                    }

                                    // 详情实测已停招：跳过新岗入库，不入推送队列
                                    if (verifiedClosed) {
                                        trackScanned++;
                                        keywordScanned++;
                                        totalScanned++;
                                        continue;
                                    }

                                    List<Long> trackList = activeTrackId != null ? List.of(activeTrackId) : List.of();
                                    GxrcService.UpsertOutcome outcome = gxrcService.upsertJob(
                                            toEntity(card, detailDraft), detailFetched, isBaselineRun, trackList, keyword);
                                    trackScanned++;
                                    keywordScanned++;
                                    totalScanned++;

                                    if (outcome.entity() != null && outcome.entity().getId() != null) {
                                        Long rowId = outcome.entity().getId();
                                        if (outcome.insertedNew()) {
                                            totalNew++;
                                            consecutiveExisting = 0;
                                            if (!isBaselineRun) {
                                                if (activeTrackId != null) {
                                                    newJobIdsByTrack.computeIfAbsent(activeTrackId, k -> new ArrayList<>()).add(rowId);
                                                } else {
                                                    fallbackNewJobIds.add(rowId);
                                                }
                                            }
                                        } else {
                                            consecutiveExisting++;
                                        }
                                        if (outcome.insertedNew() || detailFetched) {
                                            long scoreTrackKey = activeTrackId != null ? activeTrackId : 0L;
                                            rescoreIdsByTrack.computeIfAbsent(scoreTrackKey, k -> new LinkedHashSet<>()).add(rowId);
                                        }
                                    }

                                    emit.accept(JobProgressMessage.progress(
                                            ScoringModels.PLATFORM_GXRC,
                                            String.format("[%s] 已采集 %d 岗（新增 %d，补详情 %d）",
                                                    activeTrackName, totalScanned, totalNew, totalDetailFetched),
                                            totalScanned,
                                            totalScanLimit
                                    ));
                                }

                                if (stopped || loginExpired || riskPaused) break;
                                resumeCheckpoints.put(cpKey, pageNum);

                                if (!fullMode && cfg.getOrderType() == 2 && pageNum > 1
                                        && consecutiveExisting >= INCREMENTAL_OVERLAP_STOP_COUNT) {
                                    queryCompletedCleanly = true;
                                    break;
                                }
                                if (!parsed.isHasNextPages() || (parsed.getTotalPages() > 0 && pageNum >= parsed.getTotalPages())) {
                                    queryCompletedCleanly = true;
                                    break;
                                }
                                if (trackScanned >= plan.scanBudget() || totalScanned >= totalScanLimit
                                        || keywordScanned >= maxForKeyword) {
                                    break;
                                }
                                pageNum++;
                                sleepJitter(900, 1800, shouldStop);
                            }

                            if (queryCompletedCleanly) {
                                resumeCheckpoints.remove(cpKey);
                            }
                            if (stopped || loginExpired || riskPaused || trackFailed) break;
                        }
                        if (stopped || loginExpired || riskPaused || trackFailed) break;
                    }

                    // M2.6：仅对真正完成且未中断/未失败的方向调用 markTrackRunCompleted
                    if (activeTrackId != null && !stopped && !loginExpired && !riskPaused && !trackFailed
                            && jobTrackService != null) {
                        try {
                            jobTrackService.markTrackRunCompleted(activeTrackId);
                        } catch (Exception e) {
                            log.debug("更新广西人才网方向完成时间失败 (trackId={}): {}", activeTrackId, e.getMessage());
                        }
                    }

                    if (stopped || loginExpired || riskPaused) break;
                }
            } finally {
                if (recommendPage != null) {
                    try { recommendPage.close(); } catch (Exception ignored) {}
                }
                if (detailPage != null) {
                    try { detailPage.close(); } catch (Exception ignored) {}
                }
                if (monitorCoordinator != null) {
                    monitorCoordinator.setActiveTrack(ScoringModels.PLATFORM_GXRC, null, null);
                }
            }

            // 3. 按方向执行规则评分（0-Key 独立可用）
            rescoreCollectedJobs(rescoreIdsByTrack);

            // 4. 触发高分新岗即时提醒（首轮基线与纯补详情不触发）
            if (!isBaselineRun && (!newJobIdsByTrack.isEmpty() || !fallbackNewJobIds.isEmpty())
                    && notificationRhythmService != null) {
                try {
                    notificationRhythmService.onPlatformScanCompletedAsync(
                            ScoringModels.PLATFORM_GXRC, newJobIdsByTrack, fallbackNewJobIds);
                } catch (Exception e) {
                    log.debug("广西人才网新岗提醒触发失败: {}", e.getMessage());
                }
            }

            // 5. M3.6 采集后异步顺带同步投递与企业访问进展（仅成功完成、未停止、未失活、未触发风控、未切号时按平台通知一次）
            if (!stopped && !loginExpired && !riskPaused && commAutoSyncScheduler != null) {
                try {
                    commAutoSyncScheduler.notifyScanCompleted(ScoringModels.PLATFORM_GXRC);
                } catch (Exception e) {
                    log.debug("通知广西人才网采集后自动同步进展失败（忽略）: {}", e.getMessage());
                }
            }

            String summary;
            if (riskPaused) {
                summary = "广西人才网触发安全验证，已暂停保护账号（已完成验证后可点击继续采集）";
            } else if (loginExpired) {
                summary = "广西人才网登录态已失效，请重新登录后再采集";
            } else if (stopped) {
                summary = String.format("已安全停止广西人才网采集：本次扫描 %d 岗，新增 %d 岗，补详情 %d 岗",
                        totalScanned, totalNew, totalDetailFetched);
            } else {
                summary = String.format("广西人才网采集完成：扫描 %d 岗，新增 %d 岗，补详情 %d 岗%s",
                        totalScanned, totalNew, totalDetailFetched, isBaselineRun ? "（首轮基线静默建库）" : "");
            }

            return CollectionResult.builder()
                    .scannedCount(totalScanned)
                    .newJobCount(totalNew)
                    .detailFetchedCount(totalDetailFetched)
                    .stoppedByUser(stopped)
                    .loginExpired(loginExpired)
                    .riskPaused(riskPaused)
                    .riskVerifyUrl(riskUrl)
                    .summaryMessage(summary)
                    .newJobIdsByTrack(newJobIdsByTrack)
                    .fallbackNewJobIds(fallbackNewJobIds)
                    .build();
        });
    }

    public record TrackExecutionPlan(
            JobTrackEntity track,
            List<String> keywords,
            GxrcDictionaries.LocationResolution location,
            int scanBudget,
            int detailBudget
    ) {}

    /**
     * 按 M2.6 规则构建多方向公平配额执行计划（零份额方向自动留待下轮且不推进 last_run_at）。
     */
    public List<TrackExecutionPlan> buildExecutionPlans(
            GxrcConfigDto cfg,
            Long explicitTrackId,
            int totalScanLimit,
            int totalDetailBudget
    ) {
        if (cfg == null || totalScanLimit <= 0 || !cfg.isEnableKeywordSearch()) return List.of();
        GxrcDictionaries.LocationResolution platformLoc = GxrcDictionaries.resolveSearchLocations(
                cfg.getTargetCities(), cfg.getTargetDistricts());

        List<JobTrackEntity> rawTracks = List.of();
        if (jobTrackService != null) {
            if (explicitTrackId != null && explicitTrackId > 0) {
                JobTrackEntity single = jobTrackService.getTrackEntityById(explicitTrackId);
                if (single != null && Integer.valueOf(1).equals(single.getEnabled())) {
                    rawTracks = List.of(single);
                }
            } else {
                rawTracks = jobTrackService.listEnabledTracksForPlatform(ScoringModels.PLATFORM_GXRC);
            }
        }

        // 若没有启用任何绑定 gxrc 的方向（且非指定方向快扫），按平台配置独立执行
        if (rawTracks.isEmpty()) {
            if (explicitTrackId != null && explicitTrackId > 0) return List.of();
            if (!platformLoc.hasValidTarget()) return List.of();
            List<String> kws = cfg.getKeywords() != null && !cfg.getKeywords().isEmpty()
                    ? cfg.getKeywords() : List.of("");
            return List.of(new TrackExecutionPlan(null, kws, platformLoc, totalScanLimit, Math.max(0, totalDetailBudget)));
        }

        // 过滤无广西有效目标城市的方向（区外城市绝不静默回退全广西）
        record EligibleTrack(JobTrackEntity track, List<String> keywords, GxrcDictionaries.LocationResolution loc) {}
        List<EligibleTrack> eligible = new ArrayList<>();
        for (JobTrackEntity track : rawTracks) {
            ScoringModels.PreferenceProfileDto trackProfile = jobTrackService != null
                    ? jobTrackService.getProfileForTrack(track.getId()) : null;
            GxrcDictionaries.LocationResolution loc = resolveTrackLocation(trackProfile, platformLoc);
            if (!loc.hasValidTarget()) {
                log.info("跳过广西人才网方向「{}」：目标城市未覆盖广西区内范围", track.getName());
                continue;
            }
            List<String> kws = JobTrackService.resolveTrackKeywords(track, trackProfile);
            if (kws.isEmpty()) {
                kws = cfg.getKeywords() != null && !cfg.getKeywords().isEmpty() ? cfg.getKeywords() : List.of("");
            }
            eligible.add(new EligibleTrack(track, kws, loc));
        }
        if (eligible.isEmpty()) return List.of();

        List<JobTrackEntity> eligibleEntities = eligible.stream().map(EligibleTrack::track).toList();
        Map<Long, Integer> scanBudgets = JobTrackService.allocateFairBudgets(eligibleEntities, totalScanLimit);

        List<EligibleTrack> nonZeroScan = eligible.stream()
                .filter(e -> scanBudgets.getOrDefault(e.track().getId(), 0) > 0)
                .toList();
        if (nonZeroScan.isEmpty()) return List.of();

        Map<Long, Integer> detailBudgets = JobTrackService.allocateFairBudgets(
                nonZeroScan.stream().map(EligibleTrack::track).toList(),
                Math.max(0, totalDetailBudget)
        );

        List<TrackExecutionPlan> plans = new ArrayList<>(nonZeroScan.size());
        for (EligibleTrack e : nonZeroScan) {
            Long tid = e.track().getId();
            plans.add(new TrackExecutionPlan(
                    e.track(),
                    e.keywords(),
                    e.loc(),
                    scanBudgets.getOrDefault(tid, 0),
                    detailBudgets.getOrDefault(tid, 0)
            ));
        }
        return plans;
    }

    private GxrcDictionaries.LocationResolution resolveTrackLocation(
            ScoringModels.PreferenceProfileDto trackProfile,
            GxrcDictionaries.LocationResolution platformFallback
    ) {
        if (trackProfile != null && isNonBlank(trackProfile.getHomeCity())) {
            String city = trackProfile.getHomeCity().trim();
            if ("全国".equals(city) || "不限".equals(city)) {
                return platformFallback;
            }
            return GxrcDictionaries.resolveSearchLocations(List.of(city), trackProfile.getPreferredDistricts());
        }
        return platformFallback;
    }

    private String verifySearchOriginIdentity(Page page) {
        if (page == null) return null;
        if (!GxrcReadPage.isSameOriginHost(safeUrl(page), GxrcReadPage.HOST_SEARCH)) {
            GxrcReadPage nav = GxrcReadPage.navigateSameOrigin(page, "https://s.gxrc.com/", GxrcReadPage.HOST_SEARCH, 600);
            if (GxrcReadPage.isLoginUrl(nav.finalUrl())) return null;
        }
        GxrcReadPage idResp = GxrcReadPage.getJsonSameOrigin(page, IDENTITY_API_URL, GxrcReadPage.HOST_SEARCH);
        if (idResp.statusCode() == 401 || !idResp.ok() || idResp.body().isBlank()) {
            return null;
        }
        try {
            JSONObject root = new JSONObject(idResp.body());
            if (root.optInt("code", 0) != 1) return null;
            JSONObject data = root.optJSONObject("data");
            if (data == null) return null;
            Object seekerIdObj = data.opt("jobSeekerID");
            if (seekerIdObj == null || seekerIdObj == JSONObject.NULL) return null;
            String seekerId = String.valueOf(seekerIdObj).trim();
            if (seekerId.isEmpty() || "0".equals(seekerId)) return null;
            GxrcService.AccountGuardResult guard = gxrcService.verifyOrRecordAccountFingerprint(seekerId);
            if (guard.status() == GxrcService.AccountGuardStatus.MISMATCH) {
                return "ACCOUNT_MISMATCH";
            }
            return guard.fingerprint();
        } catch (Exception e) {
            return null;
        }
    }

    private void rescoreCollectedJobs(Map<Long, Set<Long>> rescoreIdsByTrack) {
        if (preScreenScoringService == null || rescoreIdsByTrack.isEmpty()) return;
        for (Map.Entry<Long, Set<Long>> entry : rescoreIdsByTrack.entrySet()) {
            Long trackKey = entry.getKey();
            ScoringModels.PreferenceProfileDto profile = null;
            if (trackKey != null && trackKey > 0 && jobTrackService != null) {
                profile = jobTrackService.getProfileForTrack(trackKey);
            }
            if (profile == null && preferenceProfileService != null) {
                profile = preferenceProfileService.getOrCreateActiveProfile();
            }
            if (profile == null) continue;
            for (Long rowId : entry.getValue()) {
                try {
                    preScreenScoringService.rescoreJob(ScoringModels.PLATFORM_GXRC, rowId, profile);
                } catch (Exception e) {
                    log.debug("广西人才网规则评分失败 (id={}): {}", rowId, e.getMessage());
                }
            }
        }
    }

    private static GxrcJobEntity toEntity(GxrcCardDraft card, GxrcDetailDraft detail) {
        GxrcJobEntity e = new GxrcJobEntity();
        e.setJobKey(card.getJobKey());
        e.setExternalJobId(card.getExternalJobId());
        e.setNumericPositionId(card.getNumericPositionId());
        e.setNumericEnterpriseId(card.getNumericEnterpriseId());
        e.setEnterpriseGuid(firstNonBlank(detail != null ? detail.getEnterpriseGuid() : null, card.getEnterpriseGuid()));
        e.setJobName(firstNonBlank(detail != null ? detail.getJobName() : null, card.getJobName()));
        e.setCompanyName(firstNonBlank(detail != null ? detail.getCompanyName() : null, card.getCompanyName()));
        e.setSalary(firstNonBlank(detail != null ? detail.getSalary() : null, card.getSalary()));
        e.setLocation(firstNonBlank(detail != null ? detail.getLocation() : null, card.getLocation()));
        e.setExperience(firstNonBlank(detail != null ? detail.getExperience() : null, card.getExperience()));
        e.setDegree(firstNonBlank(detail != null ? detail.getDegree() : null, card.getDegree()));
        e.setIndustry(firstNonBlank(detail != null ? detail.getIndustry() : null, card.getIndustry()));
        e.setCompanyScale(firstNonBlank(detail != null ? detail.getCompanyScale() : null, card.getCompanyScale()));
        e.setCompanyNature(firstNonBlank(detail != null ? detail.getCompanyNature() : null, card.getCompanyNature()));
        e.setCompanyAddress(detail != null ? detail.getCompanyAddress() : null);
        e.setIntroduce(detail != null ? detail.getIntroduce() : null);
        e.setJobDescription(firstNonBlank(detail != null ? detail.getJobDescription() : null, card.getSummaryDescription()));
        e.setMajorRequirements(detail != null ? detail.getMajorRequirements() : null);
        e.setRecruitmentType(firstNonBlank(detail != null ? detail.getRecruitmentType() : null, card.getRecruitmentType()));
        e.setSourceUrl(card.getSourceUrl());
        e.setPublishedAt(firstNonBlank(detail != null ? detail.getPublishedAt() : null, card.getPublishedAt()));
        e.setHrName(detail != null ? detail.getHrName() : null);
        e.setHrActiveStatus(GxrcService.sanitizeHrActiveStatus(card.getHrActiveStatus()));
        if (isNonBlank(e.getHrActiveStatus())) {
            e.setHrStatusObservedAt(LocalDateTime.now());
        }

        if (detail != null && detail.getLongitude() != null && detail.getLatitude() != null) {
            e.setLongitude(detail.getLongitude());
            e.setLatitude(detail.getLatitude());
            e.setGeoSource(detail.getGeoSource());
        } else if (card.getLongitude() != null && card.getLatitude() != null) {
            e.setLongitude(card.getLongitude());
            e.setLatitude(card.getLatitude());
            e.setGeoSource(card.getGeoSource());
        }

        LinkedHashSet<String> welfares = new LinkedHashSet<>();
        if (detail != null && detail.getWelfareTags() != null) welfares.addAll(detail.getWelfareTags());
        if (card.getWelfareTags() != null) welfares.addAll(card.getWelfareTags());
        if (!welfares.isEmpty()) e.setWelfareTagsJson(GxrcService.writeJson(new ArrayList<>(welfares)));

        LinkedHashSet<String> labels = new LinkedHashSet<>();
        if (detail != null && detail.getJobLabels() != null) labels.addAll(detail.getJobLabels());
        if (card.getJobLabels() != null) labels.addAll(card.getJobLabels());
        if (!labels.isEmpty()) e.setJobLabels(GxrcService.writeJson(new ArrayList<>(labels)));

        e.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        return e;
    }

    private static boolean isNonJobCard(JSONObject item) {
        if (item.has("recordType") && !item.isNull("recordType") && item.optInt("recordType", 0) != 0) {
            return true;
        }
        String articleId = extractNonZeroNumeric(item.opt("articlePositionID"));
        if (articleId != null) return true;
        String jump = optText(item, "jumpLinkUrl");
        if (isNonBlank(jump) && GxrcJobKey.extractGuidFromDetailUrl(jump) == null) {
            return true;
        }
        return false;
    }

    private static String resolveRecruitmentType(int workPropId, boolean receiveGraduate, String rawWorkPropText) {
        if (workPropId == 1009 || (rawWorkPropText != null && rawWorkPropText.contains("实习"))) return "INTERN";
        if (workPropId == 916 || (rawWorkPropText != null && rawWorkPropText.contains("兼职"))) return "PART_TIME";
        if (workPropId == -1 || receiveGraduate || (rawWorkPropText != null && rawWorkPropText.contains("毕业"))) return "CAMPUS";
        if (workPropId == 915 || (rawWorkPropText != null && rawWorkPropText.contains("全职"))) return "SOCIAL";
        return "GENERAL";
    }

    private static String enrichLocationWithParentCity(String rawWorkPlace, String parentCityHint) {
        String loc = rawWorkPlace != null ? rawWorkPlace.trim() : "";
        if (loc.isEmpty()) return parentCityHint != null ? parentCityHint : "";
        if (parentCityHint != null && !parentCityHint.isBlank()
                && !GxrcDictionaries.ALL_GUANGXI_NAME.equals(parentCityHint)) {
            String normParent = GxrcDictionaries.normalizeRegionToken(parentCityHint);
            if (!loc.contains(normParent) && (loc.endsWith("区") || loc.endsWith("县") || loc.endsWith("镇"))) {
                return parentCityHint + "·" + loc;
            }
        }
        return loc;
    }

    private static String buildQuerySignature(String keyword, GxrcDictionaries.LocationQuerySlice loc, GxrcConfigDto cfg) {
        return (keyword != null ? keyword.trim() : "")
                + "|wp=" + loc.workPlaceCodes()
                + "|bd=" + loc.businessDistinctCodes()
                + "|ord=" + cfg.getOrderType()
                + "|prop=" + cfg.getWorkProperty()
                + "|sal=" + cfg.getSalaryCodes()
                + "|deg=" + cfg.getDegreeCode()
                + "|age=" + cfg.getWorkAge()
                + "|fd=" + cfg.getFirstDay()
                + "|on=" + cfg.getOnlyOnlineHr()
                + "|em=" + cfg.getEmergencyOnly();
    }

    private static String buildPageSignature(List<GxrcCardDraft> items) {
        List<String> keys = items.stream().map(GxrcCardDraft::getExternalJobId).sorted().toList();
        return String.join(",", keys);
    }

    private static void sleepJitter(long minMs, long maxMs, BooleanSupplier stopRequested) {
        long delay = minMs + ThreadLocalRandom.current().nextLong(Math.max(1L, maxMs - minMs + 1));
        long deadline = System.currentTimeMillis() + delay;
        while (System.currentTimeMillis() < deadline && !stopRequested.getAsBoolean()) {
            try {
                Thread.sleep(Math.min(150L, Math.max(1L, deadline - System.currentTimeMillis())));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
    }

    private static void extractLabeledField(String line, String label, Consumer<String> consumer) {
        Pattern p = Pattern.compile(Pattern.quote(label) + "[：:]\\s*([^|｜\\n]+)");
        Matcher m = p.matcher(line);
        if (m.find()) {
            String val = m.group(1).trim();
            if (!val.isEmpty() && !val.equals("无") && !val.equals("暂无")) {
                consumer.accept(val);
            }
        }
    }

    private static Double parseHiddenDouble(Pattern pattern, String html) {
        Matcher m = pattern.matcher(html);
        if (!m.find()) return null;
        String raw = firstNonBlank(m.group(1), m.group(2));
        return parsePositiveDouble(raw);
    }

    private static Double parsePositiveDouble(Object val) {
        if (val == null || val == JSONObject.NULL) return null;
        try {
            double d = val instanceof Number n ? n.doubleValue() : Double.parseDouble(String.valueOf(val).trim());
            return Double.isFinite(d) && d > 0.0 ? d : null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void collectJsonStringList(Object raw, Set<String> out) {
        if (raw == null || raw == JSONObject.NULL) return;
        if (raw instanceof JSONArray arr) {
            for (int i = 0; i < arr.length(); i++) {
                String s = stripHtml(arr.optString(i, ""));
                if (!s.isEmpty() && s.length() <= 24) out.add(s);
            }
        } else if (raw instanceof String s && !s.isBlank()) {
            for (String part : s.split("[,，、|/]")) {
                String clean = stripHtml(part);
                if (!clean.isEmpty() && clean.length() <= 24) out.add(clean);
            }
        }
    }

    private static JSONArray toJsonIntArray(List<Integer> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (Integer v : list) {
                if (v != null) arr.put(v);
            }
        }
        return arr;
    }

    private static JSONArray toJsonStringArray(List<String> list) {
        JSONArray arr = new JSONArray();
        if (list != null) {
            for (String s : list) {
                if (s != null && !s.isBlank()) arr.put(s.trim());
            }
        }
        return arr;
    }

    private static final Pattern BLOCK_HTML_TAG_PATTERN = Pattern.compile("(?i)</?(?:br|p|div|li|tr|td|th|h[1-6])\\b[^>]*>");

    public static String stripHtml(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String spacedBlocks = BLOCK_HTML_TAG_PATTERN.matcher(raw).replaceAll(" ");
        String cleaned = decodeHtmlEntities(HTML_TAG_PATTERN.matcher(spacedBlocks).replaceAll(""));
        return WHITESPACE_PATTERN.matcher(cleaned.replace('\n', ' ')).replaceAll(" ").trim();
    }

    private static String stripHtmlPreserveNewlines(String raw) {
        if (raw == null || raw.isEmpty()) return "";
        String withBr = raw.replaceAll("(?i)<br\\s*/?>", "\n").replaceAll("(?i)</p>", "\n");
        String cleaned = decodeHtmlEntities(HTML_TAG_PATTERN.matcher(withBr).replaceAll(""));
        return cleaned.replace("\r\n", "\n").replace('\r', '\n').replaceAll("\n{3,}", "\n\n").trim();
    }

    private static String decodeHtmlEntities(String s) {
        return s.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replace("&#39;", "'")
                .replace("&#x27;", "'");
    }

    private static String firstGroup(Pattern pattern, String text) {
        if (text == null || text.isEmpty()) return "";
        Matcher m = pattern.matcher(text);
        return m.find() && m.group(1) != null ? m.group(1) : "";
    }

    private static String optText(JSONObject obj, String key) {
        if (obj == null || !obj.has(key) || obj.isNull(key)) return "";
        Object v = obj.opt(key);
        return v != null ? String.valueOf(v).trim() : "";
    }

    private static int parseNonNegativeIntSafe(String raw) {
        if (!isNonBlank(raw)) return 0;
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (Exception e) {
            return 0;
        }
    }

    private static String extractNonZeroNumeric(Object v) {
        if (v == null || v == JSONObject.NULL) return null;
        String s = String.valueOf(v).trim();
        return (s.matches("\\d+") && !s.matches("0+")) ? s : null;
    }

    private static String safeUrl(Page page) {
        try { return page.url() != null ? page.url() : ""; } catch (Exception e) { return ""; }
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (isNonBlank(v)) return v.trim();
        }
        return null;
    }

    private static String nonBlankOrNull(String s) {
        return isNonBlank(s) ? s.trim() : null;
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }
}
