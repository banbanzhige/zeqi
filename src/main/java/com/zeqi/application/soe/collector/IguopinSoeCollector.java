package com.zeqi.application.soe.collector;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.SoeConfigDto;
import com.zeqi.application.soe.dto.SoeModels.SourceItemView;
import com.zeqi.application.soe.service.SoeCityCodes;
import com.zeqi.application.soe.service.SoeSourceValidator;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;

/**
 * 国聘网（央国企促就业专场 Subsite: cujiuye）纯 HTTP JSON 采集引擎。
 * <p>
 * 采用“宽进严选”双模式：
 * 1. 主模式（默认开启）：按目标城市国标行政区划编码（如南宁 000000.450000.450100）宽拉全城央国企岗位；
 * 2. 辅模式（可选开启）：按 JobTrack 关键词定向补拉跨城或专项岗位。
 */
@Slf4j
@Component
public class IguopinSoeCollector implements SoeCollector {

    static final String LIST_API = "https://gp-api.iguopin.com/api/jobs/v1/list";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int PAGE_SIZE = 20;
    private static final DateTimeFormatter SPACE_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern RECRUITMENT_NOTICE_PATTERN = Pattern.compile(
            "(?:招聘|招录|招考|招募|选调|选聘|竞聘|引才|录用|补录|纳贤|诚聘|校招|社招|人才引进|博士后招收).{0,16}(?:公告|启事|简章)");
    private static final Pattern NON_NOTICE_ROLE_TITLE = Pattern.compile(
            "公告披露|信息披露|公告管理|公告专员|公告岗|发布公告|撰写公告");

    private final HttpClient httpClient;

    public IguopinSoeCollector() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(12))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    public IguopinSoeCollector(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Override
    public boolean supports(String engine) {
        return SoeModels.ENGINE_IGUOPIN.equalsIgnoreCase(engine);
    }

    /**
     * T-44：免登录纯 HTTP 只读定向搜索国聘网第 1 页（不占浏览器槽位，0 风控）。
     */
    public List<CollectedSoeItem> searchFirstPage(String query, String city, int limit) throws Exception {
        Map<String, CollectedSoeItem> dedup = new LinkedHashMap<>();
        List<String> districtCodes = List.of();
        if (city != null && !city.isBlank() && !"全国".equals(city.trim()) && !"不限".equals(city.trim())) {
            List<SoeCityCodes.CityCode> resolved = SoeCityCodes.resolveCollectionCities(List.of(city.trim()));
            districtCodes = resolved.stream().map(SoeCityCodes.CityCode::iguopinDistrictCode).toList();
        }
        SourceItemView virtualSource = SourceItemView.builder()
                .id("iguopin_cujiuye")
                .name("国聘网 · 央国企专场")
                .engine(SoeModels.ENGINE_IGUOPIN)
                .build();
        int max = Math.max(1, Math.min(PAGE_SIZE, limit > 0 ? limit : PAGE_SIZE));
        fetchPages(virtualSource, districtCodes, query != null ? query.trim() : "", max, Set.of(), dedup, () -> false, true);
        return new ArrayList<>(dedup.values());
    }

    @Override
    public List<CollectedSoeItem> collect(
            SourceItemView source,
            SoeConfigDto config,
            List<String> targetCities,
            List<String> trackKeywords,
            BooleanSupplier stopRequested
    ) throws Exception {
        Map<String, CollectedSoeItem> dedup = new LinkedHashMap<>();
        boolean cityWide = config == null || config.isIguopinCityWideFetch();
        boolean kwFetch = config != null && config.isIguopinKeywordFetch();
        int maxPerCity = config != null ? Math.max(PAGE_SIZE, config.getIguopinMaxScanPerCity()) : 120;
        int maxPerKw = config != null ? Math.max(PAGE_SIZE, config.getIguopinMaxScanPerKeyword()) : 60;

        Set<String> allowedRecruitTypes = resolveAllowedRecruitTypes(config);
        List<SoeCityCodes.CityCode> resolvedCities = SoeCityCodes.resolveCollectionCities(targetCities);

        if (cityWide) {
            if (resolvedCities.isEmpty()) {
                // 未配置城市时拉取全国最新 2 页兜底
                fetchPages(source, List.of(), null, Math.min(40, maxPerCity), allowedRecruitTypes, dedup, stopRequested);
            } else {
                for (SoeCityCodes.CityCode city : resolvedCities) {
                    if (stopRequested.getAsBoolean()) break;
                    fetchPages(source, List.of(city.iguopinDistrictCode()), null, maxPerCity, allowedRecruitTypes, dedup, stopRequested);
                }
            }
        }

        if (kwFetch && trackKeywords != null && !trackKeywords.isEmpty()) {
            List<String> districtCodes = resolvedCities.stream().map(SoeCityCodes.CityCode::iguopinDistrictCode).toList();
            int kwLimit = Math.min(trackKeywords.size(), 6);
            for (int i = 0; i < kwLimit; i++) {
                if (stopRequested.getAsBoolean()) break;
                String kw = trackKeywords.get(i);
                if (kw == null || kw.isBlank()) continue;
                fetchPages(source, districtCodes, kw.trim(), maxPerKw, allowedRecruitTypes, dedup, stopRequested);
            }
        }

        return new ArrayList<>(dedup.values());
    }

    private void fetchPages(
            SourceItemView source,
            List<String> districtCodes,
            String keyword,
            int maxItems,
            Set<String> allowedRecruitTypes,
            Map<String, CollectedSoeItem> dedup,
            BooleanSupplier stopRequested
    ) throws Exception {
        fetchPages(source, districtCodes, keyword, maxItems, allowedRecruitTypes, dedup, stopRequested, false);
    }

    private void fetchPages(
            SourceItemView source,
            List<String> districtCodes,
            String keyword,
            int maxItems,
            Set<String> allowedRecruitTypes,
            Map<String, CollectedSoeItem> dedup,
            BooleanSupplier stopRequested,
            boolean skipExpired
    ) throws Exception {
        int maxPages = Math.max(1, (int) Math.ceil((double) maxItems / PAGE_SIZE));
        int fetched = 0;
        LocalDateTime now = skipExpired ? LocalDateTime.now() : null;
        for (int page = 1; page <= maxPages; page++) {
            if (stopRequested.getAsBoolean()) break;
            if (page > 1) politeSleep();

            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("page", page);
            payload.put("page_size", PAGE_SIZE);
            payload.put("keyword", keyword != null ? keyword : "");
            if (!districtCodes.isEmpty()) {
                payload.put("district", districtCodes);
            }
            String jsonBody = MAPPER.writeValueAsString(payload);
            HttpRequest req = HttpRequest.newBuilder(URI.create(LIST_API))
                    .timeout(Duration.ofSeconds(15))
                    .header("Content-Type", "application/json;charset=UTF-8")
                    .header("Accept", "application/json, text/plain, */*")
                    .header("Device", "pc")
                    .header("Subsite", "cujiuye")
                    .header("Version", "5.0.0")
                    .header("Origin", "https://www.iguopin.com")
                    .header("Referer", "https://www.iguopin.com/")
                    .header("User-Agent", USER_AGENT)
                    .POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> resp = SoeSourceValidator.sendPublic(httpClient, req);
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("国聘接口返回 HTTP " + resp.statusCode());
            }
            JsonNode rawItems = readList(resp.body());
            List<CollectedSoeItem> pageItems = parseListItems(rawItems, source, keyword, allowedRecruitTypes);
            for (CollectedSoeItem item : pageItems) {
                if (skipExpired && item.getDeadlineAt() != null && item.getDeadlineAt().isBefore(now)) {
                    continue;
                }
                if (dedup.putIfAbsent(item.getJobKey(), item) == null) {
                    fetched++;
                    if (fetched >= maxItems) return;
                }
            }
            if (rawItems.size() < PAGE_SIZE) break;
        }
    }

    public static boolean isRecruitmentNoticeTitle(String jobName) {
        if (jobName == null || jobName.isBlank()) return false;
        String t = jobName.trim();
        if (NON_NOTICE_ROLE_TITLE.matcher(t).find()) return false;
        return RECRUITMENT_NOTICE_PATTERN.matcher(t).find();
    }

    /**
     * 纯解析入口（便于离线单元测试直接验证真实 JSON 样本）。
     */
    public static List<CollectedSoeItem> parseListResponse(
            String json,
            SourceItemView source,
            String matchedKeyword,
            Set<String> allowedRecruitTypes
    ) throws Exception {
        return parseListItems(readList(json), source, matchedKeyword, allowedRecruitTypes);
    }

    private static JsonNode readList(String json) throws Exception {
        JsonNode root = MAPPER.readTree(json);
        if (root.path("code").asInt(-1) != 200) {
            throw new IllegalStateException("国聘接口业务错误: " + root.path("msg").asText("unknown"));
        }
        return root.path("data").path("list");
    }

    private static List<CollectedSoeItem> parseListItems(
            JsonNode list, SourceItemView source, String matchedKeyword, Set<String> allowedRecruitTypes
    ) {
        if (!list.isArray()) return List.of();

        List<CollectedSoeItem> out = new ArrayList<>();
        String sourceId = source != null ? source.getId() : "iguopin_cujiuye";
        String subName = source != null && source.getName() != null ? source.getName() : "国聘网 · 央国企专场";

        for (JsonNode node : list) {
            String jobId = textOrNull(node, "job_id");
            String jobName = textOrNull(node, "job_name");
            String companyName = textOrNull(node, "company_name");
            if (jobId == null || jobName == null || companyName == null) continue;

            String recType = mapRecruitmentType(
                    node.path("is_graduates").asBoolean(false),
                    textOrNull(node, "nature_cn"),
                    textOrNull(node, "recruitment_type_cn"),
                    jobName
            );
            if (allowedRecruitTypes != null && !allowedRecruitTypes.isEmpty() && !allowedRecruitTypes.contains(recType)) {
                continue;
            }

            JsonNode companyInfo = node.path("company_info");
            String companyNature = firstNonBlank(textOrNull(companyInfo, "nature_cn"), "国企");
            String industry = textOrNull(companyInfo, "industry_cn");
            String scale = textOrNull(companyInfo, "scale_cn");

            String salary = formatWage(node);
            String location = joinDistricts(node.path("district_list"));
            String majors = joinStringArray(node.path("major_cn"));
            List<String> labels = new ArrayList<>();
            labels.add(companyNature);
            String natCn = firstNonBlank(textOrNull(node, "nature_cn"), textOrNull(node, "recruitment_type_cn"));
            if (natCn != null) labels.add(natCn);
            JsonNode customTags = node.path("job_custom_tags_cn");
            if (customTags.isArray()) {
                for (JsonNode t : customTags) {
                    String s = t.asText("").trim();
                    if (!s.isEmpty() && !labels.contains(s)) labels.add(s);
                }
            }

            String jobDescription = textOrNull(node, "contents");
            boolean isNotice = isRecruitmentNoticeTitle(jobName);
            String entryType = isNotice ? SoeModels.ENTRY_NOTICE : SoeModels.ENTRY_JOB;

            out.add(CollectedSoeItem.builder()
                    .jobKey("iguopin:" + jobId)
                    .sourceId(sourceId)
                    .sourceEngine(SoeModels.ENGINE_IGUOPIN)
                    .sourceSubPlatform(subName)
                    .officialDomain("iguopin.com")
                    .entryType(entryType)
                    .companyName(companyName)
                    .groupName(textOrNull(node, "department_cn"))
                    .companyNature(companyNature)
                    .companyTier(inferCompanyTier(companyName, companyNature))
                    .jobName(jobName)
                    .recruitmentType(recType)
                    .salary(salary)
                    .location(location)
                    .experience(textOrNull(node, "experience_cn"))
                    .degree(textOrNull(node, "education_cn"))
                    .majorRequirements(majors)
                    .jobDescription(jobDescription)
                    .jobLabels(labels)
                    .jobUrl("https://www.iguopin.com/job/detail?id=" + jobId)
                    .industry(industry)
                    .companyScale(scale)
                    .recruitmentStatus("在招")
                    .publishedAt(parseDateTime(firstNonBlank(textOrNull(node, "refresh_time"), textOrNull(node, "start_time"))))
                    .deadlineAt(parseDateTime(textOrNull(node, "end_time")))
                    .matchedKeyword(matchedKeyword)
                    .sourceType(matchedKeyword != null && !matchedKeyword.isBlank()
                            ? CanonicalJob.SOURCE_KEYWORD_SEARCH
                            : CanonicalJob.SOURCE_SUBSCRIPTION)
                    .build());
        }
        return out;
    }

    static String formatWage(JsonNode node) {
        if (node.path("is_negotiable").asBoolean(false)) return null;
        int min = node.path("min_wage").asInt(0);
        int max = node.path("max_wage").asInt(0);
        if (min <= 0 && max <= 0) return null;
        String unit = node.path("wage_unit_cn").asText("");
        if (unit.contains("年")) {
            int loK = Math.max(1, Math.round(min / 12000f));
            int hiK = Math.max(loK, Math.round(max / 12000f));
            return loK + "-" + hiK + "K";
        }
        if (min >= 1000 || max >= 1000) {
            int loK = Math.max(1, Math.round(min / 1000f));
            int hiK = Math.max(loK, Math.round(max / 1000f));
            int months = node.path("months").asInt(12);
            return months > 12 ? (loK + "-" + hiK + "K·" + months + "薪") : (loK + "-" + hiK + "K");
        }
        return min + "-" + max + unit;
    }

    static String mapRecruitmentType(boolean isGraduates, String natureCn, String recTypeCn, String jobName) {
        String combined = (natureCn != null ? natureCn : "") + " " + (recTypeCn != null ? recTypeCn : "") + " " + (jobName != null ? jobName : "");
        if (combined.contains("实习")) return SoeModels.RECRUIT_INTERN;
        if (isGraduates || combined.contains("校招") || combined.contains("校园") || combined.contains("应届") || combined.contains("培训生")) {
            return SoeModels.RECRUIT_CAMPUS;
        }
        if (combined.contains("社招") || combined.contains("社会")) return SoeModels.RECRUIT_SOCIAL;
        return SoeModels.RECRUIT_GENERAL;
    }

    static String inferCompanyTier(String companyName, String nature) {
        String c = companyName != null ? companyName : "";
        String n = nature != null ? nature : "";
        if (n.contains("机关") || n.contains("事业") || c.contains("研究院") || c.contains("学院") || c.contains("大学") || c.contains("医院")) {
            return SoeModels.TIER_PUBLIC_INSTITUTION;
        }
        if (c.contains("银行") || c.contains("人保") || c.contains("人寿") || c.contains("证券") || c.contains("保险")) {
            return SoeModels.TIER_STATE_BANK;
        }
        if (c.startsWith("中国") || c.startsWith("中核") || c.startsWith("中建") || c.startsWith("中铁")
                || c.startsWith("中交") || c.startsWith("中能建") || c.startsWith("中广核") || c.startsWith("中储粮")
                || c.startsWith("国家") || c.startsWith("航天") || c.startsWith("航空工业") || c.startsWith("华润")
                || c.startsWith("招商局") || c.startsWith("保利") || c.startsWith("中粮")) {
            return SoeModels.TIER_CENTRAL_SOE;
        }
        if (n.contains("国企") || n.contains("国有")) {
            return SoeModels.TIER_PROVINCIAL_SOE;
        }
        return SoeModels.TIER_OTHER;
    }

    private static Set<String> resolveAllowedRecruitTypes(SoeConfigDto config) {
        if (config == null || config.getRecruitmentTypes() == null || config.getRecruitmentTypes().isEmpty()) {
            return Set.of();
        }
        return new HashSet<>(config.getRecruitmentTypes());
    }

    private static String joinDistricts(JsonNode arr) {
        if (!arr.isArray()) return null;
        List<String> locs = new ArrayList<>();
        for (JsonNode d : arr) {
            String area = textOrNull(d, "area_cn");
            if (area != null && !locs.contains(area)) locs.add(area);
        }
        return locs.isEmpty() ? null : String.join("、", locs);
    }

    private static String joinStringArray(JsonNode arr) {
        if (!arr.isArray()) return null;
        List<String> out = new ArrayList<>();
        for (JsonNode n : arr) {
            String s = n.asText("").trim();
            if (!s.isEmpty() && !out.contains(s)) out.add(s);
        }
        return out.isEmpty() ? null : String.join(" / ", out);
    }

    static LocalDateTime parseDateTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        if (s.startsWith("0001-01-01")) return null;
        try {
            if (s.length() >= 19) {
                return LocalDateTime.parse(s.substring(0, 19).replace('T', ' '), SPACE_DT);
            }
            if (s.length() == 10) {
                return LocalDateTime.parse(s + " 23:59:59", SPACE_DT);
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) return null;
        String v = node.get(field).asText("").trim();
        return v.isEmpty() ? null : v;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static void politeSleep() throws InterruptedException {
        Thread.sleep(900L + (long) (Math.random() * 400L));
    }
}
