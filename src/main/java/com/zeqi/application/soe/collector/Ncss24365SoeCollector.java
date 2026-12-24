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
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.*;
import java.util.function.BooleanSupplier;

/**
 * 24365 国家大学生就业服务平台（ncss.cn）纯 HTTP 公开 JSON 采集引擎。
 * 补齐中央部委直属事业单位、本地市属国企（如绿城水务）、高校与科研院所；
 * 默认自动过滤民营企业杂音，支持配置是否保留「其他」属性单位（避免漏掉标成“其他”的本地国企）。
 */
@Slf4j
@Component
public class Ncss24365SoeCollector implements SoeCollector {

    private static final String BASE_API = "https://www.ncss.cn/student/jobs/jobslist/ajax/";
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";
    private static final int PAGE_SIZE = 20;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private static final List<String> SOE_OR_PUBLIC_COMPANY_HINTS = List.of(
            "国有", "国企", "央企", "水务", "城投", "交投", "产投", "建投", "能投", "轨道交通",
            "集团", "银行", "证券", "保险", "电力", "电网", "能源", "石化", "石油", "电信", "移动", "联通",
            "医院", "大学", "学院", "中学", "学校", "研究院", "研究所", "设计院", "局", "委", "中心", "协会"
    );

    private final HttpClient httpClient;

    public Ncss24365SoeCollector() {
        this(HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(12))
                .followRedirects(HttpClient.Redirect.NEVER)
                .build());
    }

    public Ncss24365SoeCollector(HttpClient httpClient) {
        this.httpClient = httpClient;
    }

    @Override
    public boolean supports(String engine) {
        return SoeModels.ENGINE_NCSS_24365.equalsIgnoreCase(engine);
    }

    /**
     * T-44：免登录纯 HTTP 只读定向搜索 24365 国家大学生就业服务平台第 1 页（不占浏览器槽位）。
     */
    public List<CollectedSoeItem> searchFirstPage(String query, String city, int limit) throws Exception {
        Map<String, CollectedSoeItem> dedup = new LinkedHashMap<>();
        String areaCode = "";
        if (city != null && !city.isBlank() && !"全国".equals(city.trim()) && !"不限".equals(city.trim())) {
            List<SoeCityCodes.CityCode> resolved = SoeCityCodes.resolveCollectionCities(List.of(city.trim()));
            if (!resolved.isEmpty()) {
                areaCode = resolved.get(0).cityCode();
            }
        }
        SourceItemView virtualSource = SourceItemView.builder()
                .id("ncss_24365")
                .name("24365 国家大学生就业服务平台")
                .engine(SoeModels.ENGINE_NCSS_24365)
                .build();
        int max = Math.max(1, Math.min(PAGE_SIZE, limit > 0 ? limit : PAGE_SIZE));
        fetchCityPages(virtualSource, areaCode, query != null ? query.trim() : "", max, true, false, null, dedup, () -> false);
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
        boolean includeUnclassified = config == null || config.isNcssIncludeUnclassified();
        boolean includePrivate = config != null && config.isNcssIncludePrivate();
        int maxPerCity = config != null ? Math.max(PAGE_SIZE, config.getNcssMaxScanPerCity()) : 80;

        List<SoeCityCodes.CityCode> cities = SoeCityCodes.resolveCollectionCities(targetCities);
        List<String> allowedTypes = config != null ? config.getRecruitmentTypes() : null;

        if (cities.isEmpty()) {
            fetchCityPages(source, "", "", Math.min(40, maxPerCity), includeUnclassified, includePrivate, allowedTypes, dedup, stopRequested);
        } else {
            for (SoeCityCodes.CityCode city : cities) {
                if (stopRequested.getAsBoolean()) break;
                fetchCityPages(source, city.cityCode(), "", maxPerCity, includeUnclassified, includePrivate, allowedTypes, dedup, stopRequested);
            }
        }

        return new ArrayList<>(dedup.values());
    }

    private void fetchCityPages(
            SourceItemView source,
            String areaCode,
            String keyword,
            int maxItems,
            boolean includeUnclassified,
            boolean includePrivate,
            List<String> allowedTypes,
            Map<String, CollectedSoeItem> dedup,
            BooleanSupplier stopRequested
    ) throws Exception {
        int maxPages = Math.max(1, (int) Math.ceil((double) maxItems / PAGE_SIZE));
        int added = 0;
        String encodedJobName = keyword != null && !keyword.isBlank()
                ? URLEncoder.encode(keyword.trim(), StandardCharsets.UTF_8) : "";
        for (int page = 1; page <= maxPages; page++) {
            if (stopRequested.getAsBoolean()) break;
            if (page > 1) Thread.sleep(850L + (long) (Math.random() * 350L));

            String url = BASE_API + "?jobType=&areaCode=" + URLEncoder.encode(areaCode, StandardCharsets.UTF_8)
                    + "&jobName=" + encodedJobName + "&monthPay=&industrySectors=&property=&categoryCode=&memberLevel=&recruitType="
                    + "&offset=" + page + "&limit=" + PAGE_SIZE + "&keyUnits=&degreeCode=&sourcesName=&sourcesType=";
            HttpRequest req = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(15))
                    .header("Referer", "https://www.ncss.cn/student/jobs/index.html")
                    .header("X-Requested-With", "XMLHttpRequest")
                    .header("Accept", "application/json, text/plain, */*")
                    .header("User-Agent", USER_AGENT)
                    .GET()
                    .build();

            HttpResponse<String> resp = SoeSourceValidator.sendPublic(httpClient, req);
            if (resp.statusCode() != 200) {
                throw new IllegalStateException("24365 接口返回 HTTP " + resp.statusCode());
            }
            List<CollectedSoeItem> rawBatch = parseAjaxResponse(resp.body(), source, includeUnclassified, includePrivate);
            JsonNode root = MAPPER.readTree(resp.body());
            int rawListSize = root.path("data").path("list").isArray() ? root.path("data").path("list").size() : 0;
            for (CollectedSoeItem item : rawBatch) {
                if (allowedTypes != null && !allowedTypes.isEmpty() && !allowedTypes.contains(item.getRecruitmentType())) continue;
                if (dedup.putIfAbsent(item.getJobKey(), item) == null) {
                    added++;
                    if (added >= maxItems) return;
                }
            }
            if (rawListSize < PAGE_SIZE) break;
        }
    }

    public static List<CollectedSoeItem> parseAjaxResponse(
            String json,
            SourceItemView source,
            boolean includeUnclassified,
            boolean includePrivate
    ) throws Exception {
        JsonNode root = MAPPER.readTree(json);
        if (!root.path("flag").asBoolean(false)) {
            throw new IllegalStateException("24365 接口返回异常状态");
        }
        JsonNode list = root.path("data").path("list");
        if (!list.isArray()) return List.of();

        List<CollectedSoeItem> out = new ArrayList<>();
        String sourceId = source != null ? source.getId() : "ncss_24365";
        String subName = source != null && source.getName() != null ? source.getName() : "24365 国家大学生就业服务平台";

        for (JsonNode node : list) {
            String jobId = textOrNull(node, "jobId");
            String jobName = textOrNull(node, "jobName");
            String recName = textOrNull(node, "recName");
            if (jobId == null || jobName == null || recName == null) continue;

            String prop = textOrNull(node, "recProperty");
            if (!shouldAcceptProperty(prop, recName, includeUnclassified, includePrivate)) {
                continue;
            }

            double lo = node.path("lowMonthPay").asDouble(0);
            double hi = node.path("highMonthPay").asDouble(0);
            String salary = (lo > 0 || hi > 0)
                    ? (formatK(lo > 0 ? lo : hi) + "-" + formatK(hi >= lo ? hi : lo) + "K")
                    : null;

            long pubTs = node.path("publishDate").asLong(0L);
            LocalDateTime publishedAt = pubTs > 0
                    ? LocalDateTime.ofInstant(Instant.ofEpochMilli(pubTs), ZoneId.systemDefault())
                    : null;

            String major = textOrNull(node, "major");
            String recType = mapRecruitType(textOrNull(node, "recruitType"), jobName);
            boolean isNotice = IguopinSoeCollector.isRecruitmentNoticeTitle(jobName);

            List<String> labels = new ArrayList<>();
            if (prop != null) labels.add(prop);
            labels.add("24365官方");
            if (major != null && major.contains("不限")) labels.add("专业不限");

            StringBuilder desc = new StringBuilder();
            if (prop != null) desc.append("单位性质：").append(prop).append('\n');
            if (major != null) desc.append("专业要求：").append(major).append('\n');
            int hc = node.path("headCount").asInt(0);
            if (hc > 0) desc.append("招聘人数：").append(hc).append(" 人\n");
            desc.append("数据来自教育部 24365 国家大学生就业服务平台，点击直达官方详情页查看完整岗位说明与报名方式。");

            String entryType = isNotice ? SoeModels.ENTRY_NOTICE : SoeModels.ENTRY_JOB;

            out.add(CollectedSoeItem.builder()
                    .jobKey("ncss:" + jobId)
                    .sourceId(sourceId)
                    .sourceEngine(SoeModels.ENGINE_NCSS_24365)
                    .sourceSubPlatform(subName)
                    .officialDomain("ncss.cn")
                    .entryType(entryType)
                    .companyName(recName)
                    .companyNature(prop != null ? prop : "公开单位")
                    .companyTier(inferTier(prop, recName))
                    .jobName(jobName)
                    .recruitmentType(recType)
                    .salary(isNotice ? null : salary)
                    .location(textOrNull(node, "areaCodeName"))
                    .experience("应届生/不限")
                    .degree(textOrNull(node, "degreeName"))
                    .majorRequirements(major)
                    .jobDescription(desc.toString())
                    .jobLabels(labels)
                    .jobUrl("https://www.ncss.cn/student/jobs/" + jobId + "/detail.html")
                    .companyScale(textOrNull(node, "recScale"))
                    .recruitmentStatus("在招")
                    .publishedAt(publishedAt)
                    .sourceType(CanonicalJob.SOURCE_SUBSCRIPTION)
                    .build());
        }
        return out;
    }

    static boolean shouldAcceptProperty(String prop, String companyName, boolean includeUnclassified, boolean includePrivate) {
        String p = prop != null ? prop.trim() : "";
        if (p.contains("国有") || p.contains("国企") || p.contains("机关") || p.contains("事业")
                || p.contains("高校") || p.contains("科研") || p.contains("部队") || p.contains("医疗")) {
            return true;
        }
        if (p.contains("民营") || p.contains("私营") || p.contains("个体")) {
            return includePrivate;
        }
        if (p.isEmpty() || p.contains("其他") || p.contains("合资") || p.contains("股份")) {
            if (!includeUnclassified) return false;
            String c = companyName != null ? companyName : "";
            for (String hint : SOE_OR_PUBLIC_COMPANY_HINTS) {
                if (c.contains(hint)) return true;
            }
            return includePrivate;
        }
        return includePrivate;
    }

    private static String inferTier(String prop, String companyName) {
        String p = prop != null ? prop : "";
        if (p.contains("机关") || p.contains("事业") || p.contains("高校") || p.contains("科研")) {
            return SoeModels.TIER_PUBLIC_INSTITUTION;
        }
        return IguopinSoeCollector.inferCompanyTier(companyName, p);
    }

    private static String mapRecruitType(String code, String jobName) {
        if (jobName != null && jobName.contains("实习")) return SoeModels.RECRUIT_INTERN;
        if ("2".equals(code) || (jobName != null && jobName.contains("社招"))) return SoeModels.RECRUIT_SOCIAL;
        return SoeModels.RECRUIT_CAMPUS;
    }

    private static String formatK(double v) {
        if (Math.abs(v - Math.rint(v)) < 0.05) {
            return String.valueOf((int) Math.rint(v));
        }
        return String.format(Locale.ROOT, "%.1f", v);
    }

    private static String textOrNull(JsonNode node, String field) {
        if (node == null || !node.has(field) || node.get(field).isNull()) return null;
        String v = node.get(field).asText("").trim();
        return v.isEmpty() ? null : v;
    }
}
