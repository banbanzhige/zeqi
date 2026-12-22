package com.zeqi.worker.gxrc;

import com.microsoft.playwright.Page;
import com.zeqi.worker.manager.BackgroundReads;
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
import com.zeqi.application.scoring.service.PlatformSyncSession;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PlatformExpectationService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.dto.MonitorProgress;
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
 * 2026-12-21 本地模拟覆盖工作页回收后再按变动行评分，不变更官网选择器基线。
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
    public static final int RECOMMEND_MAX_PAGES = 5;
    public static final int LOGGED_IN_PAGE_SIZE = 30;
    private static final int INCREMENTAL_OVERLAP_STOP_COUNT = 12;
    private static final int MAX_FAST_PAGES_PER_QUERY = 10;
    private static final int MAX_FULL_PAGES_PER_QUERY = 20;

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
            "(?is)<div[^>]*class=[\"'][^\"']*\\bcontact-info-con\\b[^\"']*[\"'][^>]*>(.*?)</div>"
    );
    private static final Pattern CONTACT_P_PATTERN = Pattern.compile("(?is)<p([^>]*)>(.*?)</p>");
    private static final Pattern COMPANY_ANCHOR_PATTERN = Pattern.compile(
            "(?is)<a[^>]*href=[\"']([^\"']*/Company/([0-9a-fA-F-]{32,36})[^\"']*)[\"'][^>]*>(.*?)</a>"
    );
    private static final Pattern COMPANY_HREF_GUID_PATTERN = Pattern.compile(
            "(?i)/Company/([0-9a-fA-F-]{32,36})"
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

    private static final long DEEP_CURSOR_TTL_MILLIS = 30L * 60_000L;

    private record DeepPageCursor(int nextPage, long expiresAtMillis) {}

    private final ConcurrentHashMap<String, DeepPageCursor> deepPageCursors = new ConcurrentHashMap<>();

    private int resolveDeepStartPage(String cursorKey) {
        if (!isNonBlank(cursorKey)) return 1;
        DeepPageCursor cursor = deepPageCursors.get(cursorKey);
        if (cursor == null) return 1;
        if (System.currentTimeMillis() > cursor.expiresAtMillis() || cursor.nextPage() <= 1) {
            deepPageCursors.remove(cursorKey, cursor);
            return 1;
        }
        return cursor.nextPage();
    }

    private void recordDeepNextPage(String cursorKey, int nextPage) {
        if (!isNonBlank(cursorKey) || nextPage <= 1) return;
        if (deepPageCursors.size() > 256) {
            long now = System.currentTimeMillis();
            deepPageCursors.entrySet().removeIf(e -> now > e.getValue().expiresAtMillis());
        }
        deepPageCursors.put(cursorKey, new DeepPageCursor(nextPage, System.currentTimeMillis() + DEEP_CURSOR_TTL_MILLIS));
    }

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
        @Builder.Default
        private List<Integer> positionCaree = List.of();
        private boolean online;
        private boolean emergency;
    }

    public record SearchQuerySpec(
            String keyword,
            List<Integer> positionCaree,
            String queryLabel,
            String sourceExpectId,
            String sourceExpectLabel
    ) {
        public boolean isCategorySearch() {
            return positionCaree != null && !positionCaree.isEmpty();
        }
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
        private String cityCode;
        private String districtCode;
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
        private boolean delivered;
        private boolean favorite;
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
        private String cityCode;
        private String districtCode;
        private String experience;
        private String degree;
        private String industry;
        private String companyScale;
        private String companyNature;
        private String companyAddress;
        private String contactAddress;
        private String introduce;
        private String jobDescription;
        private String majorRequirements;
        private String recruitmentType;
        private String publishedAt;
        private String hrName;
        private boolean coordinateConflict;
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
        private boolean partial;
        private boolean failed;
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

    /** 按官网请求字段序列化搜索条件。 */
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

        root.put("positionCaree", toJsonIntArray(p.getPositionCaree()));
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
            if (code == 1 && dataObj == JSONObject.NULL) return new RecommendPageResult(true, false, List.of());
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
                String rawLocation = stripHtml(firstNonBlank(optText(item, "workPlace"), optText(item, "workDistrict")));
                GxrcDictionaries.NormalizedLocation normLoc = GxrcDictionaries.normalizeLocation(rawLocation, null);
                String location = normLoc.displayLocation() != null ? normLoc.displayLocation() : rawLocation;
                String degree = GxrcService.normalizeDegreeText(stripHtml(firstNonBlank(optText(item, "degreeName"), optText(item, "degree"))));
                String exp = GxrcService.normalizeExperienceText(stripHtml(firstNonBlank(optText(item, "workAge"), optText(item, "requirementOfWorkAge"))));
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
                if (item.optBoolean("isReceiveGraduate", false)) labelSet.add("接收毕业生");
                String recType = stripHtml(optText(item, "recommendType"));
                if (!recType.isEmpty() && !"0".equals(recType) && recType.length() <= 16) {
                    labelSet.add("推荐:" + recType);
                }
                String distText = stripHtml(optText(item, "distance"));
                if (!distText.isEmpty() && distText.length() <= 16) {
                    labelSet.add("距离:" + distText);
                }
                if (hasDeliveryEvidence(item)) {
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
                        .cityCode(normLoc.cityCode())
                        .districtCode(normLoc.districtCode())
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
                        .delivered(hasDeliveryEvidence(item))
                        .favorite(item.optBoolean("isCollection", false))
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
                GxrcDictionaries.NormalizedLocation normLoc = GxrcDictionaries.normalizeLocation(rawWorkPlace, parentCityHint);
                String location = normLoc.displayLocation() != null ? normLoc.displayLocation() : rawWorkPlace;

                String salary = stripHtml(optText(item, "payPackage"));
                String degree = GxrcService.normalizeDegreeText(stripHtml(optText(item, "degreeName")));
                String exp = GxrcService.normalizeExperienceText(firstNonBlank(stripHtml(optText(item, "workAge")), stripHtml(optText(item, "requirementOfWorkAge"))));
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

                String recruitmentType = resolveRecruitmentType(workPropId, optText(item, "workProperty"));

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
                        .cityCode(normLoc.cityCode())
                        .districtCode(normLoc.districtCode())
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
                        .delivered(hasDeliveryEvidence(item))
                        .favorite(item.optBoolean("isCollection", false))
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
                    .pageIndex(data.optInt("pageIndex", -1))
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

    private static void parseContactBlock(String section, GxrcDetailDraft draft) {
        Matcher pm = CONTACT_P_PATTERN.matcher(section);
        while (pm.find()) {
            String attrs = pm.group(1) != null ? pm.group(1) : "";
            if (attrs.contains("requirements")) continue;
            String inner = pm.group(2) != null ? pm.group(2) : "";
            if (inner.contains("entPhone") || inner.contains("entEmail") || inner.contains("checkEntContact")) {
                continue;
            }
            String line = stripHtml(inner).replace("查看地图", "").replace("查看地址", "").trim();
            line = line.replaceFirst("^((?:联系|工作|上班)地址|联系人)\\s*[：:]\\s*", "$1：");
            if (line.isEmpty()) continue;
            extractLabeledField(line, "工作地址", v -> {
                if (draft.getCompanyAddress() == null) draft.setCompanyAddress(v);
            });
            extractLabeledField(line, "上班地址", v -> {
                if (draft.getCompanyAddress() == null) draft.setCompanyAddress(v);
            });
            // 联系地址仅作企业信息，不能当作实际工作地址或通勤终点。
            extractLabeledField(line, "联系地址", v -> {
                if (draft.getContactAddress() == null) draft.setContactAddress(v);
            });
            extractLabeledField(line, "联系人", v -> {
                String clean = v.replaceAll("[（(].*?[）)]", "").trim();
                if (!clean.isEmpty() && clean.length() <= 16 && !GENERIC_HR_PATTERN.matcher(clean).matches()
                        && !clean.contains("*") && draft.getHrName() == null) {
                    draft.setHrName(clean);
                }
            });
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
                    GxrcDictionaries.NormalizedLocation normLoc = GxrcDictionaries.normalizeLocation(tok, cityHint);
                    draft.setLocation(nonBlankOrNull(normLoc.displayLocation()));
                    draft.setCityCode(normLoc.cityCode());
                    draft.setDistrictCode(normLoc.districtCode());
                } else if (draft.getDegree() == null && DEGREE_PATTERN.matcher(tok).find()) {
                    draft.setDegree(GxrcService.normalizeDegreeText(tok));
                } else if (draft.getExperience() == null && (tok.startsWith("经验") || EXP_PATTERN.matcher(tok).find())) {
                    draft.setExperience(GxrcService.normalizeExperienceText(tok));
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
            String line = stripHtml(reqMatcher.group(1)
                    .replaceAll("(?i)</(?:span|label)\\s*>", "|"))
                    .replace('\u00a0', ' ');
            if (line.isEmpty()) continue;
            extractLabeledField(line, "专业要求", v -> {
                String cleanMajor = GxrcService.sanitizeMajorRequirements(v);
                if (draft.getMajorRequirements() == null && cleanMajor != null) {
                    draft.setMajorRequirements(cleanMajor);
                }
            });
            extractLabeledField(line, "工作性质", v -> {
                if (draft.getRecruitmentType() == null) draft.setRecruitmentType(resolveRecruitmentType(0, v));
            });
            extractLabeledField(line, "更新时间", v -> {
                if (draft.getPublishedAt() == null) draft.setPublishedAt(v);
            });
            extractLabeledField(line, "发布时间", v -> {
                if (draft.getPublishedAt() == null) draft.setPublishedAt(v);
            });
            extractLabeledField(line, "工作地点", v -> {
                if (draft.getLocation() == null) {
                    GxrcDictionaries.NormalizedLocation normLoc = GxrcDictionaries.normalizeLocation(v, cityHint);
                    draft.setLocation(nonBlankOrNull(normLoc.displayLocation()));
                    draft.setCityCode(normLoc.cityCode());
                    draft.setDistrictCode(normLoc.districtCode());
                }
            });
        }

        // 地址与联系人姓氏（不读取掩码电话/邮箱，不把通称当招聘人）
        // 官网把“其它要求”和“联系方式”放在两个同名容器中。
        Matcher sections = CONTACT_CON_PATTERN.matcher(html);
        while (sections.find()) parseContactBlock(sections.group(1), draft);

        // [PIT-04] 广西人才网推荐区 .pos-recommend-con 位于 .ent-wrap 之前且复用 a.ent-name，必须做平衡标签容器隔离（2026-12-20 真机实证）
        // 企业侧栏：严格限定在 .ent-wrap 容器内提取 .ent-name 与 /Company/<guid>，
        // 严禁全页扫描 class="ent-name"（推荐区 .pos-recommend-con 存在 20 个同名 a.ent-name，跨标签会误抓推荐岗位标题）。
        String entWrap = extractBalancedElementByClass(html, "div", "ent-wrap");
        if (isNonBlank(entWrap)) {
            String entNameBlock = firstNonBlank(
                    extractBalancedElementByClass(entWrap, "div", "ent-name"),
                    extractBalancedElementByClass(entWrap, "p", "ent-name"),
                    extractBalancedElementByClass(entWrap, "h2", "ent-name"),
                    extractBalancedElementByClass(entWrap, "h3", "ent-name")
            );
            if (isNonBlank(entNameBlock)) {
                Matcher companyAnchor = COMPANY_ANCHOR_PATTERN.matcher(entNameBlock);
                if (companyAnchor.find()) {
                    String guid = GxrcJobKey.extractGuidHex(companyAnchor.group(2));
                    String entName = stripHtml(companyAnchor.group(3));
                    if (!entName.isEmpty()) draft.setCompanyName(entName);
                    if (guid != null) draft.setEnterpriseGuid(guid);
                } else if (!entNameBlock.toLowerCase(Locale.ROOT).contains("/jobdetail/")) {
                    String plainName = stripHtml(entNameBlock);
                    if (!plainName.isEmpty()) draft.setCompanyName(plainName);
                }
            }
            if (draft.getEnterpriseGuid() == null) {
                Matcher headGuid = COMPANY_HREF_GUID_PATTERN.matcher(entWrap);
                if (headGuid.find()) {
                    draft.setEnterpriseGuid(GxrcJobKey.extractGuidHex(headGuid.group(1)));
                }
            }
        }
        String entDetails = firstGroup(ENT_DETAILS_PATTERN, html);
        if (!entDetails.isEmpty()) {
            Matcher em = CONTACT_P_PATTERN.matcher(entDetails);
            while (em.find()) {
                String rawP = em.group(2);
                String line = stripHtml(rawP);
                extractLabeledField(line, "行业", v -> { if (draft.getIndustry() == null) draft.setIndustry(v); });
                extractLabeledField(line, "规模", v -> { if (draft.getCompanyScale() == null) draft.setCompanyScale(v); });
                extractLabeledField(line, "性质", v -> { if (draft.getCompanyNature() == null) draft.setCompanyNature(v); });
                // 现网 #entDetails 使用图标类（icon-building7/icon-people7/icon-detailed3）而非文字前缀
                if (rawP != null && !line.isEmpty() && !line.contains("：") && !line.contains(":")) {
                    if (draft.getCompanyNature() == null && rawP.contains("icon-building")) {
                        draft.setCompanyNature(line);
                    } else if (draft.getCompanyScale() == null && rawP.contains("icon-people")) {
                        draft.setCompanyScale(line);
                    } else if (draft.getIndustry() == null && rawP.contains("icon-detailed")) {
                        draft.setIndustry(line);
                    }
                }
            }
        }

        // 原始 BD-09 隐藏域坐标（与列表 zoomX/Y 交叉核验后仅做单次 BD-09 -> GCJ-02 转换）
        Double hiddenLng = parseHiddenDouble(HIDDEN_LNG_PATTERN, html);
        Double hiddenLat = parseHiddenDouble(HIDDEN_LAT_PATTERN, html);
        String effectiveCity = firstNonBlank(draft.getLocation(), draft.getCompanyAddress(), cityHint);
        GeoLocationService.GeoPoint calibrated = calibrateAndConvertCoords(
                hiddenLng, hiddenLat, searchZoomX, searchZoomY, effectiveCity);
        if (calibrated == null && hiddenLng != null && hiddenLat != null) draft.setCoordinateConflict(true);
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
     * 执行广西人才网单账号串行采集（支持多方向公平配额轮转、指定方向快扫、首页增量去重、详情按需补齐与通知触发）。
     */
    public CollectionResult executeCollection(
            Long explicitTrackId,
            boolean fullMode,
            BooleanSupplier stopRequested,
            Consumer<JobProgressMessage> progressSink
    ) {
        return collectPages(explicitTrackId, fullMode, stopRequested, progressSink).finish();
    }

    /** 由调度器在工作页关闭、归还浏览器名额后执行。这里只保留本轮本地结算数据。 */
    @FunctionalInterface
    public interface Collected {
        CollectionResult finish();
    }

    public Collected collectPages(
            Long explicitTrackId,
            boolean fullMode,
            BooleanSupplier stopRequested,
            Consumer<JobProgressMessage> progressSink
    ) {
        Consumer<JobProgressMessage> emit = progressSink != null ? progressSink : msg -> {};
        BooleanSupplier shouldStop = stopRequested != null ? stopRequested : () -> false;

        if (playwrightManager == null || gxrcService == null) {
            return () -> CollectionResult.builder().failed(true)
                    .summaryMessage("广西人才网采集依赖未就绪")
                    .build();
        }
        if (!playwrightManager.ensureLoggedInOrWake(ScoringModels.PLATFORM_GXRC)) {
            return () -> CollectionResult.builder()
                    .loginExpired(true)
                    .summaryMessage("广西人才网未登录或登录态已失效，请重新登录后再采集")
                    .build();
        }

        GxrcConfigDto cfg = gxrcService.getConfig();
        boolean runKeywordSearch = cfg.isEnableKeywordSearch();
        boolean runExpectFeed = cfg.isEnableExpectFeed();
        if (!runKeywordSearch && !runExpectFeed) {
            return () -> CollectionResult.builder()
                    .summaryMessage("已关闭广西人才网关键词搜索与推荐流，跳过本轮采集")
                    .build();
        }

        int modePerTrackLimit = Math.max(1, fullMode ? cfg.getFullMaxScan() : cfg.getMonitorMaxScan());
        int rawDetailBudget = cfg.getDetailBudgetPerRun();
        boolean inCooldown = platformRiskCooldown != null
                && platformRiskCooldown.isActive(ScoringModels.PLATFORM_GXRC, Instant.now());
        int totalDetailBudget = CollectionLimitPolicy.resolveEffectivePerRunDetailLimit(rawDetailBudget, inCooldown);
        if (explicitTrackId != null && explicitTrackId > 0 && (jobTrackService == null
                || jobTrackService.resolveExecutionTracks(ScoringModels.PLATFORM_GXRC, explicitTrackId).isEmpty())) {
            return () -> CollectionResult.builder().failed(true).summaryMessage("该方向未启用广西人才网，已跳过").build();
        }

        // 1. 拉取当前活跃的广西人才网求职意向绑定（用于 SearchWithPush 官方 positionCaree 分类搜索 + 推荐流）
        List<PlatformExpectationBindingEntity> allActiveBindings = platformExpectationService != null
                ? platformExpectationService.listActiveBindingsForExecution(ScoringModels.PLATFORM_GXRC, explicitTrackId)
                : List.of();
        List<PlatformExpectationBindingEntity> expectBindings = runExpectFeed ? allActiveBindings : List.of();
        boolean willRunExpectFeed = runExpectFeed && (!expectBindings.isEmpty()
                || (platformExpectationService != null && (explicitTrackId == null || explicitTrackId <= 0)));

        // 2. 多轨与双通道预算对齐（R4：严格守住每轨硬上限，绝不因非等权放大突破每轨上限）：
        //    - 主搜索按「最高权重轨道 = modePerTrackLimit、其余轨道按 weight/maxWeight 等比缩放」分配，等权各拿满额，非等权（如 4:1:1）为 60/15/15；
        //    - 推荐流使用独立有界预算（每意向组最多 2 页=24 岗，不挤占主搜索额度）；
        //    - 详情请求额度（totalDetailBudget & dailyDetailBudget）严格保持全轮/每日全局总阀，防高频风控。
        int recommendDetailBudget = !willRunExpectFeed ? 0
                : (runKeywordSearch ? Math.max(0, (int) Math.floor(totalDetailBudget * 0.3)) : totalDetailBudget);
        int keywordDetailBudget = Math.max(0, totalDetailBudget - recommendDetailBudget);

        List<TrackExecutionPlan> plans = runKeywordSearch
                ? buildExecutionPlansWithPerTrackCap(cfg, explicitTrackId, modePerTrackLimit, keywordDetailBudget, allActiveBindings)
                : List.of();
        if (plans.isEmpty() && !runExpectFeed) {
            return () -> CollectionResult.builder()
                    .summaryMessage("未配置有效的广西区内目标城市（广西人才网仅扫描广西区内城市/区县，请先在平台配置或求职方向中勾选南宁、桂林等广西城市）")
                    .build();
        }
        if (plans.isEmpty() && runExpectFeed && expectBindings.isEmpty() && explicitTrackId != null && explicitTrackId > 0) {
            return () -> CollectionResult.builder()
                    .summaryMessage("该方向尚未绑定广西人才网自选求职意向且已关闭关键词搜索，跳过本轮采集")
                    .build();
        }
        if (plans.isEmpty() && !runKeywordSearch && runExpectFeed && platformExpectationService == null) {
            return () -> CollectionResult.builder()
                    .summaryMessage("已关闭广西人才网关键词搜索，本轮跳过关键词采集")
                    .build();
        }
        int recommendGroupCount = willRunExpectFeed ? Math.max(1, countRecommendGroups(expectBindings)) : 0;
        int perRecGroupCap = Math.min(modePerTrackLimit, RECOMMEND_PAGE_SIZE * 2);
        int recommendScanBudget = !willRunExpectFeed ? 0
                : (int) Math.min(CollectionLimitPolicy.UNRESTRICTED_MAX_VALUE,
                (long) (plans.isEmpty() ? modePerTrackLimit : perRecGroupCap) * recommendGroupCount);
        if (plans.isEmpty() && willRunExpectFeed) {
            recommendDetailBudget = totalDetailBudget;
        }
        final int effectiveRecScanBudget = recommendScanBudget;
        final int effectiveRecDetailBudget = recommendDetailBudget;
        int plannedSearchTotal = plans.stream().mapToInt(TrackExecutionPlan::scanBudget).sum();
        int estimatedTotalScan = Math.max(1, plannedSearchTotal + effectiveRecScanBudget);

        var scan = new ScanRun(cfg, shouldStop, emit, estimatedTotalScan, totalDetailBudget);
        try {
            playwrightManager.callWithScanTab(ScoringModels.PLATFORM_GXRC, page -> {
                scan.execute(page, plans, fullMode, expectBindings, effectiveRecScanBudget, effectiveRecDetailBudget);
                return null;
            }, shouldStop);
        } catch (RuntimeException failure) {
            // 仍需结算异常前已落库的行，不能将异常当作完成或推进水位。
            return () -> {
                scan.scoreSavedRows();
                throw failure;
            };
        }
        scan.finishBrowser();
        return scan::finish;
    }

    private enum StopReason { USER, LOGIN, RISK, ACCOUNT, ERROR }

    private static final class ScanInterrupted extends RuntimeException {
        final StopReason reason;
        final String url;

        ScanInterrupted(StopReason reason, String message, String url) {
            super(message);
            this.reason = reason;
            this.url = url;
        }
    }

    /** 只在一次串行采集中持有页签、额度和去重索引。 */
    private final class ScanRun {
        private final GxrcConfigDto cfg;
        private final BooleanSupplier stop;
        private final Consumer<JobProgressMessage> emit;
        private final int scanLimit;
        private final int detailLimit;
        private final PlatformSyncSession session = PlatformSyncSession.capture(ScoringModels.PLATFORM_GXRC);
        private final Map<String, GxrcService.UpsertOutcome> seen = new HashMap<>();
        private final Set<String> closed = new HashSet<>();
        private final Set<String> baselineScopes = new HashSet<>();
        private final Set<Long> rescore = new LinkedHashSet<>();
        private final Set<Long> applied = new HashSet<>();
        private final Map<Long, List<Long>> reminders = new LinkedHashMap<>();
        private final List<Long> fallback = new ArrayList<>();
        private final Set<Long> finishedTracks = new LinkedHashSet<>();
        private String account;
        private Page detailPage;
        private Page recommendPage;
        private int scanned;
        private int added;
        private int fetched;
        private int used;
        private int skippedDetails;
        private int incompleteLists;
        private int truncatedQueries;
        private int scoringFailures;
        private ScanInterrupted failure;
        private PlatformSyncSession scoringSession = session;
        private final long browserGeneration = playwrightManager.sessionGeneration(ScoringModels.PLATFORM_GXRC);

        ScanRun(GxrcConfigDto cfg, BooleanSupplier stop, Consumer<JobProgressMessage> emit, int scanLimit, int detailLimit) {
            this.cfg = cfg;
            this.stop = stop;
            this.emit = emit;
            this.scanLimit = scanLimit;
            this.detailLimit = detailLimit;
        }

        private void checkpoint() {
            if (stop.getAsBoolean()) throw new ScanInterrupted(StopReason.USER, "已安全停止本轮采集", null);
            if (!session.current()) throw new ScanInterrupted(StopReason.ACCOUNT, "账号状态已变化，已停止本轮采集", null);
        }

        private void failed(String message) {
            throw new ScanInterrupted(StopReason.ERROR, message, null);
        }

        private void checkResponse(GxrcReadPage r) {
            checkpoint();
            if (r.statusCode() == 403 || r.statusCode() == 429
                    || GxrcReadPage.isRiskOrChallengePage(r.finalUrl(), r.title(), r.body())) {
                throw new ScanInterrupted(StopReason.RISK, "广西人才网需要安全验证或暂时限制访问，已暂停", r.finalUrl());
            }
            if (r.statusCode() == 401 || GxrcReadPage.isLoginUrl(r.finalUrl())) expired();
            if (!r.ok() || r.statusCode() != 200) failed("广西人才网暂时无法读取，已保留本地记录");
            if (r.body() != null && r.body().stripLeading().startsWith("{")) {
                try {
                    int code = new JSONObject(r.body()).optInt("code", 0);
                    if (code == 401) expired();
                    if (code == 403 || code == 429)
                        throw new ScanInterrupted(StopReason.RISK, "广西人才网暂时限制访问，已暂停", r.finalUrl());
                } catch (org.json.JSONException ignored) {
                    failed("广西人才网返回格式异常，已保留已有数据");
                }
            }
        }

        private void expired() {
            throw new ScanInterrupted(StopReason.LOGIN, "广西人才网登录已失效，请重新登录", null);
        }

        private void identify(Page page) {
            checkpoint();
            if (page == null) failed("浏览器页面不可用");
            if (!GxrcReadPage.isSameOriginHost(BackgroundReads.read(() -> safeUrl(page)), GxrcReadPage.HOST_SEARCH)) {
                checkResponse(GxrcReadPage.navigateSameOrigin(page, "https://s.gxrc.com/", GxrcReadPage.HOST_SEARCH, 600));
            }
            var response = GxrcReadPage.getJsonSameOrigin(page, IDENTITY_API_URL, GxrcReadPage.HOST_SEARCH);
            checkResponse(response);
            try {
                var root = new JSONObject(response.body());
                int code = root.optInt("code", 0);
                JSONObject data = root.optJSONObject("data");
                String id = data == null ? null : extractNonZeroNumeric(data.opt("jobSeekerID"));
                if (code != 1 || !isNonBlank(id)) failed("无法核实广西人才网账号，请稍后重试");
                var guard = gxrcService.verifyOrRecordAccountFingerprint(id);
                if (!guard.isAllowed()) throw new ScanInterrupted(StopReason.ACCOUNT, guard.message(), null);
                account = guard.fingerprint();
            } catch (org.json.JSONException ex) {
                failed("广西人才网身份信息格式发生变化，已暂停本轮采集");
            }
        }

        void execute(Page page, List<TrackExecutionPlan> plans, boolean fullMode,
                     List<PlatformExpectationBindingEntity> bindings, int recLimit, int recDetail) {
            try {
                identify(page);
                if (recLimit > 0) recommendations(bindings, recLimit, recDetail);
                for (int i = 0; i < plans.size(); i++) {
                    checkpoint();
                    TrackExecutionPlan plan = plans.get(i);
                    if (emit instanceof MonitorProgress progress) progress.select(plan.track(), i + 1, plans.size());
                    keywords(page, plan, fullMode);
                }
                checkpoint();
            } catch (ScanInterrupted e) {
                failure = e;
                if (e.reason == StopReason.RISK && platformRiskCooldown != null) {
                    platformRiskCooldown.recordPause(ScoringModels.PLATFORM_GXRC, Instant.now());
                }
            } finally {
                if (recommendPage != null) try { BackgroundReads.close(recommendPage); } catch (Exception ignored) {}
                if (detailPage != null) try { BackgroundReads.close(detailPage); } catch (Exception ignored) {}
                recommendPage = null;
                detailPage = null;
                if (monitorCoordinator != null) monitorCoordinator.setActiveTrack(ScoringModels.PLATFORM_GXRC, null, null);
                if (emit instanceof MonitorProgress progress) progress.clearTrack();
            }
        }

        private void finishBrowser() {
            if (failure != null && failure.reason == StopReason.LOGIN && session.current()
                    && browserGeneration == playwrightManager.sessionGeneration(ScoringModels.PLATFORM_GXRC)) {
                playwrightManager.invalidateGxrcLogin();
                // 登录失效事件会废弃旧会话。只允许补评已落库行，水位及通知仍校验原会话。
                scoringSession = PlatformSyncSession.capture(ScoringModels.PLATFORM_GXRC);
            }
        }

        private CollectionResult finish() {
            scoreSavedRows();
            // 已完成方向独立结算。停止、会话变化和未读完的查询均不得推进未完成的水位。
            if (!session.current()) {
                if (failure == null) failure = new ScanInterrupted(StopReason.ACCOUNT, "登录状态已变化，已停止采集", null);
            } else {
                if (jobTrackService != null) {
                    for (Long id : finishedTracks) jobTrackService.markTrackRunCompleted(id);
                }
                if (failure == null && stop.getAsBoolean()) failure = new ScanInterrupted(StopReason.USER, "已安全停止本轮采集", null);
                if (failure == null && incompleteLists == 0 && scoringFailures == 0) {
                    gxrcService.completeScanBaselines(baselineScopes, session);
                    fallback.removeAll(applied);
                    reminders.values().forEach(ids -> ids.removeAll(applied));
                    reminders.values().removeIf(List::isEmpty);
                    if (!stop.getAsBoolean() && session.current() && notificationRhythmService != null
                            && (!reminders.isEmpty() || !fallback.isEmpty())) {
                        notificationRhythmService.onPlatformScanCompletedAsync(ScoringModels.PLATFORM_GXRC, reminders, fallback);
                    }
                    if (!stop.getAsBoolean() && session.current() && commAutoSyncScheduler != null) {
                        commAutoSyncScheduler.notifyScanCompleted(ScoringModels.PLATFORM_GXRC);
                    }
                }
            }
            StopReason reason = failure == null ? null : failure.reason;
            boolean partial = incompleteLists > 0 || scoringFailures > 0 || skippedDetails > 0 || truncatedQueries > 0;
            String message = failure != null ? failure.getMessage() : partial ? "广西人才网部分完成" : "广西人才网采集完成";
            if (incompleteLists > 0) message += "，" + incompleteLists + " 组列表未读完";
            if (truncatedQueries > 0) message += "，" + truncatedQueries + " 组深度查询已达单轮安全翻页上限（官网仍有后续历史页，再次深度建库将自动续扫）";
            if (skippedDetails > 0) message += "，" + skippedDetails + " 条详情待补";
            if (scoringFailures > 0) message += "，" + scoringFailures + " 岗待补评分";
            return CollectionResult.builder().scannedCount(scanned).newJobCount(added).detailFetchedCount(fetched)
                    .partial(partial).stoppedByUser(reason == StopReason.USER).loginExpired(reason == StopReason.LOGIN)
                    .failed(reason == StopReason.ERROR).riskPaused(reason == StopReason.RISK)
                    .accountMismatchPaused(reason == StopReason.ACCOUNT).riskVerifyUrl(failure == null ? null : failure.url)
                    .summaryMessage(message + "，扫描 " + scanned + " 岗，新增 " + added + " 岗，补详情 " + fetched + " 岗")
                    .newJobIdsByTrack(reminders).fallbackNewJobIds(fallback).build();
        }

        private void scoreSavedRows() {
            if (rescore.isEmpty() || preScreenScoringService == null || !scoringSession.current()) return;
            ScoringModels.PreferenceProfileDto profile;
            try {
                profile = preferenceProfileService == null ? null : preferenceProfileService.getOrCreateActiveProfile();
            } catch (RuntimeException ex) {
                scoringFailures = rescore.size();
                return;
            }
            for (Long id : rescore) {
                if (!scoringSession.current()) break;
                try {
                    preScreenScoringService.rescoreJob(ScoringModels.PLATFORM_GXRC, id, profile);
                } catch (RuntimeException ex) {
                    scoringFailures++;
                    log.warn("广西人才网本地评分未完成，待后续补评：{}", ex.getClass().getSimpleName());
                }
            }
        }

        private boolean baseline(String signature) {
            String scope = account + "|" + signature;
            if (baselineScopes.contains(scope)) return true;
            if (!gxrcService.needsScanBaseline(scope)) return false;
            baselineScopes.add(scope);
            return true;
        }

        private record AcceptOutcome(
                boolean newlyInserted,
                boolean countedInRun,
                boolean newlyAttachedToTrack,
                boolean detailFetchedNow,
                boolean closedOnDetail
        ) {}

        private void keywords(Page page, TrackExecutionPlan plan, boolean fullMode) {
            if (plan.scanBudget() <= 0) return;
            Long track = plan.track() == null ? null : plan.track().getId();
            String name = track == null ? "平台配置" : plan.track().getName();
            if (monitorCoordinator != null) monitorCoordinator.setActiveTrack(ScoringModels.PLATFORM_GXRC, track, name);
            int beforeFailures = incompleteLists;
            int trackLimit = plan.scanBudget();
            int trackProgress = 0;
            int detailEnd = Math.min(detailLimit, used + plan.detailBudget());
            List<Long> tracks = track == null ? List.of() : List.of(track);
            List<SearchQuerySpec> querySpecs = plan.queries() != null && !plan.queries().isEmpty()
                    ? plan.queries()
                    : plan.keywords().stream().map(k -> new SearchQuerySpec(k, List.of(), k, null, null)).toList();

            for (int qIdx = 0; qIdx < querySpecs.size(); qIdx++) {
                SearchQuerySpec spec = querySpecs.get(qIdx);
                if (trackProgress >= trackLimit) break;
                int remainingTrack = trackLimit - trackProgress;
                int remainingQueries = querySpecs.size() - qIdx;
                // R3：单轨内多查询按公平子配额切分（未用满额度自动顺延给后续查询），避免首个分类查询吃光整轨额度导致自定义词长期饿死
                int fairShare = Math.max(1, (remainingTrack + remainingQueries - 1) / remainingQueries);
                // 增量快扫遵循单查询上限（maxJobsPerKeyword）；深度建库直接按每轨额度翻页深挖，不被 maxJobsPerKeyword 夹死
                int queryCap = fullMode
                        ? fairShare
                        : Math.min(fairShare, Math.max(1, cfg.getMaxJobsPerKeyword()));
                int queryProgress = 0;
                int maxPagesForQuery = fullMode
                        ? Math.min(MAX_FULL_PAGES_PER_QUERY, Math.max(6, (queryCap + LOGGED_IN_PAGE_SIZE - 1) / LOGGED_IN_PAGE_SIZE + 4))
                        : Math.min(MAX_FAST_PAGES_PER_QUERY, Math.max(2, (queryCap + LOGGED_IN_PAGE_SIZE - 1) / LOGGED_IN_PAGE_SIZE + 1));

                for (var slice : plan.location().toQuerySlices()) {
                    checkpoint();
                    if (queryProgress >= queryCap || trackProgress >= trackLimit) break;
                    String querySig = buildQuerySignature(spec, slice);
                    boolean initial = baseline("search|" + track + "|" + querySig);
                    String deepCursorKey = account + "|" + track + "|" + querySig;
                    int startPage = fullMode ? resolveDeepStartPage(deepCursorKey) : 1;
                    int endPage = startPage + maxPagesForQuery - 1;
                    boolean queryTruncated = false;
                    Set<String> signatures = new HashSet<>();
                    int overlap = 0;
                    // 监控始终查首页；深度建库按页向后持续翻页并记录 30 分钟内续扫游标，撞安全页数上限时诚实标记 partial=true。
                    for (int n = startPage; n <= endPage && queryProgress < queryCap && trackProgress < trackLimit; n++) {
                        checkpoint();
                        var query = SearchQueryParams.builder()
                                .keyword(spec.keyword() != null ? spec.keyword() : "")
                                .positionCaree(spec.positionCaree() != null ? spec.positionCaree() : List.of())
                                .page(n).pageSize(LOGGED_IN_PAGE_SIZE)
                                .workPlace(slice.workPlaceCodes()).businessDistinct(slice.businessDistinctCodes())
                                .payment(cfg.getSalaryCodes()).degreeCode(cfg.getDegreeCode()).orderType(cfg.getOrderType())
                                .workProperty(cfg.getWorkProperty()).workAge(cfg.getWorkAge()).firstPublishDate(cfg.getFirstDay())
                                .enterpriseProperty(cfg.getEnterpriseProperties()).enterpriseEmployeeNumber(cfg.getEmployeeNumbers())
                                .welfare(cfg.getWelfares()).online(cfg.getOnlyOnlineHr() != 0).emergency(cfg.getEmergencyOnly() != 0).build();
                        var response = GxrcReadPage.postJsonSameOrigin(page, SEARCH_API_URL, GxrcReadPage.HOST_SEARCH, buildSearchPayload(query));
                        checkResponse(response);
                        var parsed = parseSearchResponse(response.body(), slice.parentCityHint());
                        if (parsed.isLoginRequired()) expired();
                        if (!parsed.isValidResponse()) failed("搜索结果格式异常，本轮未完成");
                        if (parsed.getPageIndex() != n) {
                            incompleteLists++;
                            if (fullMode) deepPageCursors.remove(deepCursorKey);
                            break;
                        }
                        if (parsed.getItems().isEmpty()) {
                            if (parsed.isHasNextPages() || (n == 1 && parsed.getTotalCount() > 0)) incompleteLists++;
                            if (fullMode) deepPageCursors.remove(deepCursorKey);
                            break;
                        }
                        if (!signatures.add(buildPageSignature(parsed.getItems()))) {
                            incompleteLists++;
                            if (fullMode) deepPageCursors.remove(deepCursorKey);
                            break;
                        }
                        for (var card : parsed.getItems()) {
                            checkpoint();
                            if (queryProgress >= queryCap || trackProgress >= trackLimit) break;
                            AcceptOutcome outcome = accept(card, tracks, spec.queryLabel(), null, initial, detailEnd);
                            overlap = outcome.newlyInserted() ? 0 : overlap + 1;
                            boolean consumeBudget = !fullMode
                                    || outcome.newlyInserted()
                                    || outcome.newlyAttachedToTrack()
                                    || outcome.detailFetchedNow();
                            if (consumeBudget) {
                                queryProgress++;
                                trackProgress++;
                            }
                        }
                        String pageHint = parsed.getTotalPages() > 0 ? (" 第 " + n + "/" + parsed.getTotalPages() + " 页") : (" 第 " + n + " 页");
                        emit.accept(JobProgressMessage.progress(ScoringModels.PLATFORM_GXRC,
                                "[" + name + "]" + pageHint + " · 已扫描 " + scanned + " 岗，新增 " + added + " 岗",
                                scanned, Math.max(scanned, scanLimit)));
                        boolean hasMoreOnServer = parsed.isHasNextPages()
                                && (parsed.getTotalPages() <= 0 || n < parsed.getTotalPages());
                        if (!fullMode && cfg.getOrderType() == 2 && n > 1 && overlap >= INCREMENTAL_OVERLAP_STOP_COUNT) break;
                        if (!hasMoreOnServer) {
                            if (fullMode) deepPageCursors.remove(deepCursorKey);
                            break;
                        }
                        if (queryProgress >= queryCap || trackProgress >= trackLimit || n >= endPage) {
                            if (fullMode) {
                                recordDeepNextPage(deepCursorKey, n + 1);
                                queryTruncated = true;
                            }
                            break;
                        }
                        sleepJitter(900, 1800, stop);
                    }
                    if (queryTruncated) {
                        truncatedQueries++;
                    }
                }
            }
            checkpoint();
            if (track != null && beforeFailures == incompleteLists) finishedTracks.add(track);
        }

        private void recommendations(List<PlatformExpectationBindingEntity> bindings, int limit, int detailEnd) {
            Map<Integer, List<PlatformExpectationBindingEntity>> groups = new LinkedHashMap<>();
            var orderedTracks = new LinkedHashMap<Long, JobTrackEntity>();
            for (var binding : bindings) {
                if (binding == null || binding.getTrackId() == null || jobTrackService == null) continue;
                var selected = jobTrackService.resolveExecutionTracks(ScoringModels.PLATFORM_GXRC, binding.getTrackId());
                if (selected.isEmpty()) continue;
                int career = parseNonNegativeIntSafe(binding.getPositionCode());
                if (career > 0) {
                    groups.computeIfAbsent(career, k -> new ArrayList<>()).add(binding);
                    orderedTracks.put(binding.getTrackId(), selected.getFirst());
                }
            }
            if (groups.isEmpty()) {
                if (!bindings.isEmpty()) {
                    if (!cfg.isEnableKeywordSearch()) failed("没有可执行的推荐方向，请先检查方向绑定");
                    return;
                }
                groups.put(0, List.of());
            }
            checkpoint();
            recommendPage = BackgroundReads.read(() -> playwrightManager.openBackgroundReadOnlySubTab(ScoringModels.PLATFORM_GXRC, "广西人才网推荐流只读页"));
            if (recommendPage == null) failed("推荐页不可用，已暂停本轮采集");
            var nav = GxrcReadPage.navigateSameOrigin(recommendPage, GxrcPlatformFeedProvider.MY_HOME_URL, GxrcReadPage.HOST_MY, 500);
            checkResponse(nav);
            int recScanned = 0;
            int remainingGroups = groups.size();
            for (var group : groups.entrySet()) {
                int groupEnd = Math.min(limit, recScanned + Math.max(1, (limit - recScanned) / remainingGroups--));
                if (recScanned >= groupEnd) break;
                Set<String> signatures = new HashSet<>();
                var owners = group.getValue();
                if (emit instanceof MonitorProgress progress) {
                    progress.selectOwners(owners.stream().map(PlatformExpectationBindingEntity::getTrackId).distinct().toList(), orderedTracks);
                }
                Map<Long, GxrcDictionaries.LocationResolution> locations = new HashMap<>();
                var configured = GxrcDictionaries.resolvePickerLocations(cfg.getTargetCities(), cfg.getTargetDistricts());
                Map<Long, Boolean> initialByTrack = new HashMap<>();
                for (var binding : owners) {
                    var area = resolveTrackLocation(jobTrackService.getProfileForTrack(binding.getTrackId()), configured);
                    locations.put(binding.getTrackId(), area);
                    initialByTrack.put(binding.getTrackId(), baseline("recommend|" + area.toQuerySlices() + "|" + binding.getTrackId() + "|"
                            + binding.getExpectId()));
                }
                boolean accountInitial = owners.isEmpty() && baseline("account|" + configured.toQuerySlices());
                for (int n = 1; n <= RECOMMEND_MAX_PAGES && recScanned < groupEnd; n++) {
                    checkpoint();
                    var response = GxrcReadPage.postJsonSameOrigin(recommendPage, RECOMMEND_BY_CAREE_API_URL,
                            GxrcReadPage.HOST_MY, buildRecommendPayload(group.getKey(), n, RECOMMEND_PAGE_SIZE, cfg.getSalaryCodes()));
                    checkResponse(response);
                    var parsed = parseRecommendResponse(response.body());
                    if (parsed.loginRequired()) expired();
                    if (!parsed.validResponse()) failed("推荐岗位格式异常，本轮未完成");
                    if (parsed.items().isEmpty()) break;
                    if (!signatures.add(buildPageSignature(parsed.items()))) {
                        incompleteLists++;
                        break;
                    }
                    for (var card : parsed.items()) {
                        checkpoint();
                        if (recScanned >= groupEnd) break;
                        List<PlatformExpectationBindingEntity> matched = owners.stream()
                                .filter(b -> matchesLocation(card.getLocation(), locations.get(b.getTrackId()))).toList();
                        if (!owners.isEmpty() && matched.isEmpty()) continue;
                        List<Long> tracks = matched.stream().map(PlatformExpectationBindingEntity::getTrackId).distinct().toList();
                        boolean initial = tracks.isEmpty() ? accountInitial : tracks.stream().allMatch(initialByTrack::get);
                        AcceptOutcome recOut = accept(card, tracks, null, matched.isEmpty() ? null : matched.getFirst(), initial, detailEnd);
                        if (recOut.countedInRun() || recOut.closedOnDetail()) recScanned++;
                        if (!initial && !tracks.isEmpty()) {
                            var hit = seen.get(card.getJobKey());
                            if (hit != null && hit.insertedNew()) {
                                for (Long track : tracks) {
                                    if (initialByTrack.get(track) && reminders.containsKey(track))
                                        reminders.get(track).remove(hit.entity().getId());
                                }
                            }
                        }
                    }
                    if (recScanned < groupEnd && n < RECOMMEND_MAX_PAGES) sleepJitter(800, 1500, stop);
                }
            }
        }

        private boolean matchesLocation(String raw, GxrcDictionaries.LocationResolution area) {
            if (!area.hasValidTarget() || !isNonBlank(raw)) return false;
            String place = raw.replace("广西壮族自治区", "").replace("广西", "");
            for (String code : area.businessDistinctCodes()) {
                String district = GxrcDictionaries.districtNameByCode(code);
                if (isNonBlank(district) && place.contains(district)) return true;
            }
            for (Integer code : area.workPlaceCodes()) {
                if (code == 1 && GxrcDictionaries.isGuangxiLocation(raw)) return true;
                String city = GxrcDictionaries.cityNameByCode(code.toString());
                if (isNonBlank(city) && place.contains(GxrcDictionaries.normalizeRegionToken(city))) return true;
                var district = GxrcDictionaries.resolveDistrict(place, null);
                if (district != null && code.toString().equals(district.parentCityCode())) return true;
            }
            return false;
        }

        private AcceptOutcome accept(GxrcCardDraft card, List<Long> tracks, String keyword,
                                     PlatformExpectationBindingEntity binding, boolean initial, int detailEnd) {
            String key = card.getJobKey();
            if (closed.contains(key)) return new AcceptOutcome(false, false, false, false, true);
            var hit = seen.get(key);
            boolean detailed = false;
            boolean countedThisRun = false;
            boolean newlyAttached = false;
            if (hit == null) {
                GxrcJobEntity existing = gxrcService.findByJobKey(key);
                Set<Long> existingTracks = existing == null ? Set.of()
                        : new HashSet<>(JobTrackService.parseTrackIds(existing.getTrackIdsJson()));
                newlyAttached = tracks != null && tracks.stream().anyMatch(tid -> !existingTracks.contains(tid));
                GxrcDetailDraft detail = null;
                if (used < detailEnd && needsDetail(existing, card)) {
                    detail = detail(card, existing);
                    if (closed.contains(key)) {
                        scanned++;
                        return new AcceptOutcome(false, false, false, false, true);
                    }
                    detailed = detail != null && isNonBlank(detail.getJobDescription());
                    if (detailed) fetched++;
                }
                checkpoint();
                GxrcJobEntity entity = toEntity(card, detail);
                if (keyword == null) {
                    entity.setSourceType(CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED);
                    entity.setSourceExpectId(binding == null ? "gxrc:account-recommend" : binding.getExpectId());
                    entity.setSourceExpectLabel(binding == null ? "广西人才网账号推荐" : binding.getExpectLabel());
                }
                hit = gxrcService.upsertJob(entity, detailed, initial, tracks, keyword);
                if (hit == null || hit.entity() == null || hit.entity().getId() == null) failed("保存岗位失败，已停止采集");
                seen.put(key, hit);
                scanned++;
                countedThisRun = true;
                if (hit.insertedNew()) added++;
            } else {
                Set<Long> beforeTracks = new LinkedHashSet<>(JobTrackService.parseTrackIds(hit.entity().getTrackIdsJson()));
                newlyAttached = tracks != null && tracks.stream().anyMatch(tid -> !beforeTracks.contains(tid));
                gxrcService.attachScanTracks(hit.entity().getId(), tracks, keyword);
                if (newlyAttached) {
                    beforeTracks.addAll(tracks);
                    hit.entity().setTrackIdsJson(new JSONArray(beforeTracks).toString());
                }
                if (card.isDelivered()) gxrcService.backfillHistoricalDelivery(hit.entity().getId(), null, GxrcService.PRECISION_UNKNOWN);
                if (card.isFavorite()) gxrcService.markJobFavorite(hit.entity().getId(), true);
            }
            Long row = hit.entity().getId();
            if (card.isDelivered() || "已投递".equals(hit.entity().getDeliveryStatus())) applied.add(row);
            // R6：仅新增、补详情、字段变化或首次挂入新轨道时安排重评，杜绝无变化老岗无效重复评分与写库
            if (hit.insertedNew() || detailed || hit.metadataChanged() || newlyAttached) rescore.add(row);
            if (hit.insertedNew() && !initial && !applied.contains(row)) {
                if (Integer.valueOf(1).equals(hit.entity().getIsBaseline())) {
                    gxrcService.promoteNewScanHit(row);
                    hit.entity().setIsBaseline(0);
                }
                if (tracks.isEmpty() && !fallback.contains(row)) fallback.add(row);
                for (Long track : tracks) {
                    var ids = reminders.computeIfAbsent(track, k -> new ArrayList<>());
                    if (!ids.contains(row)) ids.add(row);
                }
            }
            return new AcceptOutcome(hit.insertedNew(), countedThisRun, newlyAttached, detailed, false);
        }

        private GxrcDetailDraft detail(GxrcCardDraft card, GxrcJobEntity existing) {
            sleepJitter(650, 1200, stop);
            checkpoint();
            if (detailPage == null || BackgroundReads.read(() -> detailPage.isClosed())) {
                detailPage = BackgroundReads.read(() -> playwrightManager.openBackgroundReadOnlySubTab(ScoringModels.PLATFORM_GXRC, "广西人才网详情只读临时页"));
            }
            checkpoint();
            if (detailPage == null || BackgroundReads.read(() -> detailPage.isClosed()) || !gxrcService.reserveDetailAttempt(cfg.getDailyDetailBudget())) return null;
            used++;
            var response = GxrcReadPage.fetchHtmlSameOrigin(detailPage, card.getSourceUrl(), GxrcReadPage.HOST_WWW);
            checkpoint();
            var verdict = GxrcReadPage.evaluateDetailAvailability(card.getExternalJobId(), card.getNumericPositionId(),
                    response.finalUrl(), response.statusCode(), response.title(), response.body());
            switch (verdict) {
                case RISK_PAUSED -> throw new ScanInterrupted(StopReason.RISK, "请先完成安全验证", response.finalUrl());
                case NOT_LOGGED_IN -> expired();
                case CLOSED -> {
                    closed.add(card.getJobKey());
                    if (existing != null) gxrcService.markJobClosedWithoutTouchingUpdatedAt(existing.getId());
                }
                case ACTIVE -> {
                    var parsed = parseDetailPageHtml(response.body(), response.finalUrl(),
                            card.getRawZoomX(), card.getRawZoomY(), card.getLocation());
                    if (!isNonBlank(parsed.getJobDescription())) skippedDetails++;
                    return parsed;
                }
                case UNKNOWN -> {
                    if (existing != null) gxrcService.touchDetailAttempted(existing.getId());
                    skippedDetails++;
                    // 详情超时、空壳或标识不符时保留列表证据，不覆盖旧正文，不影响下一岗。
                }
            }
            return null;
        }

    }

    public record TrackExecutionPlan(
            JobTrackEntity track,
            List<String> keywords,
            List<SearchQuerySpec> queries,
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
        List<PlatformExpectationBindingEntity> activeBindings = platformExpectationService != null
                ? platformExpectationService.listActiveBindingsForExecution(ScoringModels.PLATFORM_GXRC, explicitTrackId)
                : List.of();
        return buildExecutionPlans(cfg, explicitTrackId, totalScanLimit, totalDetailBudget, activeBindings);
    }

    public List<TrackExecutionPlan> buildExecutionPlans(
            GxrcConfigDto cfg,
            Long explicitTrackId,
            int totalScanLimit,
            int totalDetailBudget,
            List<PlatformExpectationBindingEntity> activeBindings
    ) {
        return buildExecutionPlansInternal(cfg, explicitTrackId, totalScanLimit, null, totalDetailBudget, activeBindings);
    }

    public List<TrackExecutionPlan> buildExecutionPlansWithPerTrackCap(
            GxrcConfigDto cfg,
            Long explicitTrackId,
            int perTrackCap,
            int totalDetailBudget,
            List<PlatformExpectationBindingEntity> activeBindings
    ) {
        return buildExecutionPlansInternal(cfg, explicitTrackId, perTrackCap, perTrackCap, totalDetailBudget, activeBindings);
    }

    /**
     * R4：按「最高权重轨 = perTrackCap、其余轨按 weight/maxWeight 等比缩放」计算每轨配额，
     * 既保证等权各轨拿满额，也严格守住高权轨绝不突破用户配置的每轨硬上限。
     */
    static Map<Long, Integer> allocatePerTrackCappedBudgets(List<JobTrackEntity> tracks, int perTrackCap) {
        Map<Long, Integer> result = new LinkedHashMap<>();
        if (tracks == null || tracks.isEmpty() || perTrackCap <= 0) return result;
        int maxWeight = 1;
        for (JobTrackEntity t : tracks) {
            if (t == null || t.getId() == null) continue;
            int w = t.getQuotaWeight() != null && t.getQuotaWeight() > 0 ? t.getQuotaWeight() : 1;
            if (w > maxWeight) maxWeight = w;
        }
        for (JobTrackEntity t : tracks) {
            if (t == null || t.getId() == null) continue;
            int w = t.getQuotaWeight() != null && t.getQuotaWeight() > 0 ? t.getQuotaWeight() : 1;
            int scaled = (int) Math.round(perTrackCap * (double) w / maxWeight);
            result.put(t.getId(), Math.max(1, Math.min(perTrackCap, scaled)));
        }
        return result;
    }

    private List<TrackExecutionPlan> buildExecutionPlansInternal(
            GxrcConfigDto cfg,
            Long explicitTrackId,
            int totalScanLimit,
            Integer perTrackCap,
            int totalDetailBudget,
            List<PlatformExpectationBindingEntity> activeBindings
    ) {
        if (cfg == null || totalScanLimit <= 0 || !cfg.isEnableKeywordSearch()) return List.of();
        GxrcDictionaries.LocationResolution platformLoc = GxrcDictionaries.resolvePickerLocations(
                cfg.getTargetCities(), cfg.getTargetDistricts());

        List<JobTrackEntity> rawTracks = List.of();
        if (jobTrackService != null) {
            if (explicitTrackId != null && explicitTrackId > 0) {
                rawTracks = jobTrackService.resolveExecutionTracks(ScoringModels.PLATFORM_GXRC, explicitTrackId);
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
            List<SearchQuerySpec> queries = kws.stream()
                    .map(k -> new SearchQuerySpec(k, List.of(), k, null, null))
                    .toList();
            return List.of(new TrackExecutionPlan(null, kws, queries, platformLoc, totalScanLimit, Math.max(0, totalDetailBudget)));
        }

        Map<Long, List<PlatformExpectationBindingEntity>> bindingsByTrack = new LinkedHashMap<>();
        if (activeBindings != null) {
            for (PlatformExpectationBindingEntity b : activeBindings) {
                if (b == null || b.getTrackId() == null) continue;
                int code = parseNonNegativeIntSafe(b.getPositionCode());
                if (code > 0) {
                    bindingsByTrack.computeIfAbsent(b.getTrackId(), k -> new ArrayList<>()).add(b);
                }
            }
        }

        // 过滤无广西有效目标城市的方向（区外城市绝不静默回退全广西）
        record EligibleTrack(JobTrackEntity track, List<String> keywords, List<SearchQuerySpec> queries, GxrcDictionaries.LocationResolution loc) {}
        List<EligibleTrack> eligible = new ArrayList<>();
        int trackIdx = 0;
        for (JobTrackEntity track : rawTracks) {
            ScoringModels.PreferenceProfileDto trackProfile = jobTrackService != null
                    ? jobTrackService.getProfileForTrack(track.getId()) : null;
            GxrcDictionaries.LocationResolution loc = resolveTrackLocation(trackProfile, platformLoc);
            if (!loc.hasValidTarget()) {
                log.info("跳过广西人才网方向「{}」：目标城市未覆盖广西区内范围", track.getName());
                continue;
            }
            List<String> kws = JobTrackService.resolveTrackKeywords(track, trackProfile);
            List<PlatformExpectationBindingEntity> trackBindings = bindingsByTrack.getOrDefault(track.getId(), List.of());
            // R3：平台自定义关键词纳入首轨（或无绑定无自有词的兜底轨），既保证平台词不被吞，也避免多轨重复搜索同一平台词
            List<String> extraPlatformKeywords = (trackIdx == 0 || (trackBindings.isEmpty() && kws.isEmpty()))
                    ? cfg.getKeywords() : List.of();
            List<SearchQuerySpec> queries = buildTrackSearchQueries(trackBindings, kws, extraPlatformKeywords);
            if (kws.isEmpty()) {
                kws = cfg.getKeywords() != null && !cfg.getKeywords().isEmpty() ? cfg.getKeywords() : List.of("");
            }
            eligible.add(new EligibleTrack(track, kws, queries, loc));
            trackIdx++;
        }
        if (eligible.isEmpty()) return List.of();

        List<JobTrackEntity> eligibleEntities = eligible.stream().map(EligibleTrack::track).toList();
        Map<Long, Integer> scanBudgets = (perTrackCap != null && perTrackCap > 0)
                ? allocatePerTrackCappedBudgets(eligibleEntities, perTrackCap)
                : JobTrackService.allocateFairBudgets(eligibleEntities, totalScanLimit);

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
                    e.queries(),
                    e.loc(),
                    scanBudgets.getOrDefault(tid, 0),
                    detailBudgets.getOrDefault(tid, 0)
            ));
        }
        return plans;
    }

    /**
     * 组合官方职位分类搜索（positionCaree 精准覆盖）与用户自定义关键词搜索（扩展覆盖）：
     * - 方向已绑定官方 positionCode 时，优先按 positionCaree:[code]（空 keyword）精准查询；
     * - 跳过与已绑定分类名完全相同的字面词（防止把含斜杠的分类名如「电商运营经理/主管」当文本硬搜引入跨行业噪音）；
     * - 方向自定义词与平台自定义词去重后均保留为互补查询（由执行器按公平子配额调度，不被首个分类吃光）。
     */
    static List<SearchQuerySpec> buildTrackSearchQueries(
            List<PlatformExpectationBindingEntity> trackBindings,
            List<String> trackKeywords,
            List<String> platformKeywords
    ) {
        List<SearchQuerySpec> queries = new ArrayList<>();
        Set<Integer> seenCareeCodes = new LinkedHashSet<>();
        Set<String> coveredCategoryNames = new HashSet<>();
        if (trackBindings != null) {
            for (PlatformExpectationBindingEntity b : trackBindings) {
                if (b == null) continue;
                int code = parseNonNegativeIntSafe(b.getPositionCode());
                if (code <= 0 || !seenCareeCodes.add(code)) continue;
                String posName = firstNonBlank(b.getPositionName(), b.getExpectLabel());
                if (isNonBlank(posName)) {
                    coveredCategoryNames.add(posName.trim().toLowerCase(Locale.ROOT));
                }
                queries.add(new SearchQuerySpec("", List.of(code), posName, b.getExpectId(), b.getExpectLabel()));
            }
        }
        Set<String> seenKeywords = new LinkedHashSet<>();
        if (trackKeywords != null) {
            for (String kw : trackKeywords) {
                if (!isNonBlank(kw)) continue;
                String clean = kw.trim();
                String norm = clean.toLowerCase(Locale.ROOT);
                if (!queries.isEmpty() && coveredCategoryNames.contains(norm)) {
                    continue;
                }
                if (seenKeywords.add(norm)) {
                    queries.add(new SearchQuerySpec(clean, List.of(), clean, null, null));
                }
            }
        }
        if (platformKeywords != null) {
            for (String kw : platformKeywords) {
                if (!isNonBlank(kw)) continue;
                String clean = kw.trim();
                String norm = clean.toLowerCase(Locale.ROOT);
                if (!queries.isEmpty() && coveredCategoryNames.contains(norm)) {
                    continue;
                }
                if (seenKeywords.add(norm)) {
                    queries.add(new SearchQuerySpec(clean, List.of(), clean, null, null));
                }
            }
        }
        if (queries.isEmpty()) {
            queries.add(new SearchQuerySpec("", List.of(), "", null, null));
        }
        return queries;
    }

    private int countRecommendGroups(List<PlatformExpectationBindingEntity> bindings) {
        if (bindings == null || bindings.isEmpty()) return 1;
        Set<Integer> careers = new LinkedHashSet<>();
        for (var b : bindings) {
            if (b == null || b.getTrackId() == null || jobTrackService == null) continue;
            if (jobTrackService.resolveExecutionTracks(ScoringModels.PLATFORM_GXRC, b.getTrackId()).isEmpty()) continue;
            int career = parseNonNegativeIntSafe(b.getPositionCode());
            if (career > 0) careers.add(career);
        }
        return Math.max(1, careers.size());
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

    private static GxrcJobEntity toEntity(GxrcCardDraft card, GxrcDetailDraft detail) {
        GxrcJobEntity e = new GxrcJobEntity();
        e.setJobKey(card.getJobKey());
        e.setExternalJobId(card.getExternalJobId());
        e.setNumericPositionId(card.getNumericPositionId());
        e.setNumericEnterpriseId(card.getNumericEnterpriseId());
        // 企业身份严格优先采信列表结构化 JSON（card），详情侧栏仅作缺省兜底，杜绝推荐区 DOM 污染公司名/GUID
        e.setEnterpriseGuid(firstNonBlank(card.getEnterpriseGuid(), detail != null ? detail.getEnterpriseGuid() : null));
        e.setJobName(firstNonBlank(detail != null ? detail.getJobName() : null, card.getJobName()));
        e.setCompanyName(firstNonBlank(card.getCompanyName(), detail != null ? detail.getCompanyName() : null));
        e.setSalary(firstNonBlank(detail != null ? detail.getSalary() : null, card.getSalary()));

        GxrcDictionaries.NormalizedLocation detailLoc = detail != null
                ? GxrcDictionaries.normalizeLocation(detail.getLocation(), card.getLocation())
                : null;
        GxrcDictionaries.NormalizedLocation cardLoc = GxrcDictionaries.normalizeLocation(card.getLocation(), null);
        GxrcDictionaries.NormalizedLocation chosenLoc;
        if (detailLoc != null && detailLoc.hasDistrict()) {
            chosenLoc = detailLoc;
        } else if (cardLoc.hasDistrict()) {
            chosenLoc = cardLoc;
        } else if (detailLoc != null && isNonBlank(detailLoc.displayLocation())) {
            chosenLoc = detailLoc;
        } else {
            chosenLoc = cardLoc;
        }
        e.setLocation(nonBlankOrNull(chosenLoc.displayLocation()));
        e.setCityCode(firstNonBlank(chosenLoc.cityCode(), card.getCityCode(), detail != null ? detail.getCityCode() : null));
        e.setDistrictCode(firstNonBlank(chosenLoc.districtCode(), card.getDistrictCode(), detail != null ? detail.getDistrictCode() : null));

        e.setExperience(GxrcService.normalizeExperienceText(firstNonBlank(detail != null ? detail.getExperience() : null, card.getExperience())));
        e.setDegree(GxrcService.normalizeDegreeText(firstNonBlank(detail != null ? detail.getDegree() : null, card.getDegree())));
        e.setIndustry(firstNonBlank(detail != null ? detail.getIndustry() : null, card.getIndustry()));
        e.setCompanyScale(firstNonBlank(detail != null ? detail.getCompanyScale() : null, card.getCompanyScale()));
        e.setCompanyNature(firstNonBlank(detail != null ? detail.getCompanyNature() : null, card.getCompanyNature()));
        e.setCompanyAddress(detail != null ? detail.getCompanyAddress() : null);
        e.setContactAddress(detail != null ? detail.getContactAddress() : null);
        e.setIntroduce(detail != null ? detail.getIntroduce() : null);
        e.setJobDescription(firstNonBlank(detail != null ? detail.getJobDescription() : null, card.getSummaryDescription()));
        e.setMajorRequirements(detail != null ? GxrcService.sanitizeMajorRequirements(detail.getMajorRequirements()) : null);
        e.setRecruitmentType(firstNonBlank(detail != null ? detail.getRecruitmentType() : null, card.getRecruitmentType()));
        e.setSourceUrl(card.getSourceUrl());
        if (card.isDelivered()) {
            e.setDeliveryStatus("已投递");
            e.setDeliveredAtUnknown(1);
            e.setDeliveredAtPrecision(GxrcService.PRECISION_UNKNOWN);
        }
        if (card.isFavorite()) e.setIsPlatformFavorite(1);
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
        } else if (detail != null && detail.isCoordinateConflict()) {
            // 标记冲突，使已有岗位也能撤掉过时的精准点。
            e.setGeoSource(GxrcService.GEO_CONFLICT);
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

    static boolean hasDeliveryEvidence(JSONObject item) {
        String text = stripHtml(optText(item, "deliverText"));
        return item.optBoolean("isDeliver", false) || item.optBoolean("hasDelivered", false)
                || "已申请".equals(text) || "已投递".equals(text);
    }

    private static boolean needsDetail(GxrcJobEntity existing, GxrcCardDraft card) {
        if (existing == null || !Integer.valueOf(1).equals(existing.getJdComplete())
                || !isNonBlank(existing.getJobDescription()) || existing.getClosedAt() != null) return true;
        return changedValue(existing.getSalary(), card.getSalary())
                || changedValue(existing.getDegree(), card.getDegree())
                || changedValue(existing.getExperience(), card.getExperience());
    }

    private static boolean changedValue(String stored, String observed) {
        if (!isNonBlank(stored) || !isNonBlank(observed)) return false;
        return !comparable(stored).equals(comparable(observed));
    }

    private static String comparable(String text) {
        return text.replaceAll("^(学历|经验)", "").replace("工龄", "").replaceAll("\\s+", "");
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

    private static String resolveRecruitmentType(int workPropId, String rawWorkPropText) {
        if (workPropId == 1009 || (rawWorkPropText != null && rawWorkPropText.contains("实习"))) return "INTERN";
        if (workPropId == 916 || (rawWorkPropText != null && rawWorkPropText.contains("兼职"))) return "PART_TIME";
        if (workPropId == -1 || (rawWorkPropText != null && rawWorkPropText.contains("校招"))) return "CAMPUS";
        if (workPropId == 915 || (rawWorkPropText != null && rawWorkPropText.contains("全职"))) return "SOCIAL";
        return "GENERAL";
    }

    // 首轮基线只跟随账号、方向、职位分类/关键词和搜索地域；薪资、福利、排序等只是筛选条件。
    static String buildQuerySignature(SearchQuerySpec spec, GxrcDictionaries.LocationQuerySlice loc) {
        String kw = spec != null && spec.keyword() != null ? spec.keyword().trim() : "";
        List<Integer> cats = spec != null && spec.positionCaree() != null ? spec.positionCaree() : List.of();
        if (cats.isEmpty()) {
            return buildQuerySignature(kw, loc);
        }
        return "cat=" + new TreeSet<>(cats) + "|kw=" + kw + "|wp=" + new TreeSet<>(loc.workPlaceCodes())
                + "|bd=" + new TreeSet<>(loc.businessDistinctCodes());
    }

    static String buildQuerySignature(String keyword, GxrcDictionaries.LocationQuerySlice loc) {
        return (keyword == null ? "" : keyword.trim()) + "|wp=" + new TreeSet<>(loc.workPlaceCodes())
                + "|bd=" + new TreeSet<>(loc.businessDistinctCodes());
    }

    /**
     * 按嵌套标签深度精准截取指定 tag + class 元素的内部 HTML，杜绝跨容器误抓后续推荐区节点。
     */
    static String extractBalancedElementByClass(String html, String tagName, String classToken) {
        if (html == null || html.isEmpty() || tagName == null || classToken == null) return null;
        Pattern openWithClass = Pattern.compile(
                "(?is)<" + Pattern.quote(tagName) + "\\b[^>]*\\bclass\\s*=\\s*[\"'][^\"']*\\b"
                        + Pattern.quote(classToken) + "\\b[^\"']*[\"'][^>]*>"
        );
        Matcher startMatcher = openWithClass.matcher(html);
        if (!startMatcher.find()) return null;
        int contentStart = startMatcher.end();
        Pattern tagBoundary = Pattern.compile("(?is)<(/?)" + Pattern.quote(tagName) + "\\b[^>]*>");
        Matcher tm = tagBoundary.matcher(html);
        tm.region(contentStart, html.length());
        int depth = 1;
        while (tm.find()) {
            boolean closing = "/".equals(tm.group(1));
            if (closing) {
                depth--;
                if (depth == 0) {
                    return html.substring(contentStart, tm.start());
                }
            } else {
                String fullTag = tm.group(0);
                if (!fullTag.endsWith("/>")) {
                    depth++;
                }
            }
        }
        return null;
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
