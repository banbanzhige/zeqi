package com.zeqi.application.scoring.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.dto.Phase3Models.EvidenceItemDto;
import com.zeqi.application.scoring.dto.Phase3Models.PlatformCompanyCardDto;
import com.zeqi.application.scoring.dto.Phase3Models.RedFlagDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.util.JobTextSanitizer;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 智联招聘「公司主页 + 职Q职场名片」只读公开信息采集器（零登录、零 Cookie、按需单公司调用）。
 * <p>
 * 2026-12-22 实机公开只读核验基线：
 * 1. 职Q企业主页 {@code https://zq.zhaopin.com/companyDetail/{companyNumber}} 公开 SSR {@code window.__INITIAL_STATE__}
 *    直接包含综合评分（{@code totalScore / 10}）、员工点评数与六维满意度（{@code criterionPercentages}）、匿名点评原文（{@code momentList}）、
 *    面试经验数与难度值（{@code interviewExpInfo.interviewScore / 10}）、真实面试经验原文（{@code interviewExpList}）及岗位上报薪资（{@code salaryList}）；
 * 2. 智联公司主页 {@code https://www.zhaopin.com/companydetail/{companyNumber}.htm} 公开 SSR {@code window.__INITIAL_STATE__}
 *    直接包含靠谱分与芝麻企业信用认证标签（{@code orgReliableDelivery}）、作息与双休标签（{@code workTime}/{@code breakTimeTag}/{@code overTimeWorkTag}）、
 *    入驻时长与累计面邀数、以及工商登记信息（{@code businessInformationData}）。
 * <p>
 * 工程红线：
 * - 严禁在批量扫岗循环中调用；仅在单公司背调/研判按需触发并受 14 天 {@code company_research_cache} 缓存保护；
 * - 全程无 Cookie 只读请求，绝不触碰智联 PC 登录态（规避 [PIT-08] 单会话互踢风险）；
 * - 严格核对目标公司名称一致性，不匹配时宁可舍弃，绝不串用他司评价或面经。
 */
@Slf4j
@Component
public class ZhilianCompanyCardFetcher {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(8);
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(10);
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Pattern INITIAL_STATE_PATTERN = Pattern.compile(
            "__INITIAL_STATE__\\s*=\\s*(\\{.*?\\})\\s*;?\\s*</script>",
            Pattern.DOTALL
    );
    private static final Pattern COMPANY_NUMBER_PATTERN = Pattern.compile("(CZ[A-Z0-9]{6,24})", Pattern.CASE_INSENSITIVE);
    private static final Pattern JOB_ID_PREFIX_PATTERN = Pattern.compile("^CC([A-Z0-9]{5,24})J\\d+", Pattern.CASE_INSENSITIVE);
    private static final Pattern MASKED_PLACEHOLDER_PATTERN = Pattern.compile("^[\\s*·•…\\-—_]+$");

    private static final List<String> ABNORMAL_BIZ_STATUSES = List.of(
            "注销", "吊销", "停业", "清算", "撤销", "迁出"
    );
    private static final List<String> SEVERE_EXPERIENCE_KEYWORDS = List.of(
            "欠薪", "拖欠工资", "不发工资", "跑路", "培训贷", "交钱", "交押金", "骗子", "传销", "皮包公司"
    );
    private static final List<String> CAUTION_EXPERIENCE_KEYWORDS = List.of(
            "外包中的外包", "严重加班", "996", "裁员", "拖欠", "毫无尊重", "压榨", "单休", "画饼", "刷KPI", "刷kpi"
    );

    @FunctionalInterface
    public interface HtmlTransport {
        String get(String url) throws Exception;
    }

    public record FetchResult(
            PlatformCompanyCardDto card,
            String legalEntityName,
            List<EvidenceItemDto> evidences,
            List<RedFlagDto> redFlags
    ) {
        public boolean hasData() {
            return card != null;
        }
    }

    private final HttpClient httpClient;
    private volatile HtmlTransport transport;

    public ZhilianCompanyCardFetcher() {
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(CONNECT_TIMEOUT)
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        this.transport = this::fetchHtmlHttp;
    }

    public void setTransportForTesting(HtmlTransport transport) {
        this.transport = transport != null ? transport : this::fetchHtmlHttp;
    }

    /**
     * 按需拉取智联公司主页与职Q职场名片（只读、无登录、失败静默返回 null 绝不阻断主流程）。
     */
    public FetchResult fetch(String expectedCompanyName, String companyNumberHint, String jobKeyHint, String jobUrlHint) {
        List<String> candidates = candidateCompanyNumbers(companyNumberHint, jobKeyHint, jobUrlHint);
        if (candidates.isEmpty()) {
            return null;
        }

        ZhiQParsed zq = null;
        String resolvedOrgNumber = null;
        String zqUrlUsed = null;
        for (String cand : candidates) {
            String zqUrl = "https://zq.zhaopin.com/companyDetail/" + cand;
            try {
                String html = transport.get(zqUrl);
                ZhiQParsed parsed = parseZhiQHtml(html, expectedCompanyName);
                if (parsed != null) {
                    zq = parsed;
                    resolvedOrgNumber = !isBlank(parsed.canonicalOrgNumber()) ? parsed.canonicalOrgNumber() : cand;
                    zqUrlUsed = "https://zq.zhaopin.com/companyDetail/" + resolvedOrgNumber;
                    break;
                }
            } catch (Exception e) {
                log.debug("拉取智联职Q企业名片失败 (cand={}): {}", cand, e.getMessage());
            }
        }

        // 公司详情页（www.zhaopin.com/companydetail/{CZ...}.htm）优先使用职Q返回的标准主企号或末尾归0候选号
        LinkedHashSet<String> cdCandidates = new LinkedHashSet<>();
        if (!isBlank(resolvedOrgNumber)) {
            cdCandidates.add(resolvedOrgNumber);
        }
        cdCandidates.addAll(candidates);

        CompanyDetailParsed cd = null;
        String cdUrlUsed = null;
        for (String cand : cdCandidates) {
            String cdUrl = "https://www.zhaopin.com/companydetail/" + cand + ".htm";
            try {
                String html = transport.get(cdUrl);
                CompanyDetailParsed parsed = parseCompanyDetailHtml(html, expectedCompanyName);
                if (parsed != null) {
                    cd = parsed;
                    String canon = !isBlank(parsed.companyNumber()) ? parsed.companyNumber() : cand;
                    if (isBlank(resolvedOrgNumber)) {
                        resolvedOrgNumber = canon;
                    }
                    cdUrlUsed = "https://www.zhaopin.com/companydetail/" + canon + ".htm";
                    break;
                }
            } catch (Exception e) {
                log.debug("拉取智联公司主页失败 (cand={}): {}", cand, e.getMessage());
            }
        }

        if (zq == null && cd == null) {
            return null;
        }

        return assembleResult(expectedCompanyName, resolvedOrgNumber, cdUrlUsed, zqUrlUsed, cd, zq);
    }

    /**
     * 从显式 companyNumber、jobUrl 或 jobKey（如 CC120160390J40253045216）推导候选智联企业编号（CZ...）。
     * 实机核验发现分支账号岗位号末位可能非 0（如 CC194746218J... 对应主企号 CZ194746210），故同时保留原始前缀与末位归 0 候选。
     */
    public static List<String> candidateCompanyNumbers(String companyNumberHint, String jobKeyHint, String jobUrlHint) {
        LinkedHashSet<String> out = new LinkedHashSet<>();
        addNormalizedCompanyNumber(out, companyNumberHint);
        if (!isBlank(jobUrlHint)) {
            Matcher cm = COMPANY_NUMBER_PATTERN.matcher(jobUrlHint);
            if (cm.find()) {
                addNormalizedCompanyNumber(out, cm.group(1));
            }
        }
        String effectiveJobKey = !isBlank(jobKeyHint) ? jobKeyHint.trim() : extractJobIdFromUrl(jobUrlHint);
        if (!isBlank(effectiveJobKey)) {
            Matcher jm = JOB_ID_PREFIX_PATTERN.matcher(effectiveJobKey);
            if (jm.find()) {
                String core = jm.group(1).toUpperCase(Locale.ROOT);
                String direct = "CZ" + core;
                if (core.length() >= 6 && Character.isDigit(core.charAt(core.length() - 1)) && core.charAt(core.length() - 1) != '0') {
                    // 优先尝试标准根企业编号（末位归0），再回退精确前缀
                    out.add("CZ" + core.substring(0, core.length() - 1) + "0");
                }
                out.add(direct);
            }
        }
        return new ArrayList<>(out);
    }

    private static void addNormalizedCompanyNumber(Set<String> target, String raw) {
        if (isBlank(raw)) return;
        Matcher m = COMPANY_NUMBER_PATTERN.matcher(raw.trim());
        if (m.find()) {
            target.add(m.group(1).toUpperCase(Locale.ROOT));
        }
    }

    private static String extractJobIdFromUrl(String url) {
        if (isBlank(url)) return "";
        Matcher m = Pattern.compile("(CC[A-Z0-9]+J\\d+)", Pattern.CASE_INSENSITIVE).matcher(url);
        return m.find() ? m.group(1).toUpperCase(Locale.ROOT) : "";
    }

    private String fetchHtmlHttp(String url) throws Exception {
        HttpRequest req = HttpRequest.newBuilder()
                .uri(URI.create(url))
                .timeout(REQUEST_TIMEOUT)
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .header("Accept-Language", "zh-CN,zh;q=0.9")
                .GET()
                .build();
        HttpResponse<String> resp = httpClient.send(req, HttpResponse.BodyHandlers.ofString());
        if (resp.statusCode() != 200 || resp.body() == null || resp.body().isBlank()) {
            return null;
        }
        return resp.body();
    }

    public record CompanyDetailParsed(
            String companyNumber,
            String companyName,
            String legalEntityName,
            String businessStatus,
            String businessType,
            String establishedDate,
            String registeredCapital,
            String reliableScore,
            String creditSummary,
            List<String> creditTags,
            String workTime,
            String breakTimeTag,
            String overTimeWorkTag,
            String locateTime,
            Integer interviewInviteCount,
            List<String> welfareTags,
            List<String> fallbackInterviews,
            int fallbackInterviewTotal,
            int askTotal
    ) {}

    public record ZhiQParsed(
            String canonicalOrgNumber,
            String companyName,
            Double overallRating,
            int reviewCount,
            Map<String, Integer> dimensionRatings,
            int interviewCount,
            Double interviewDifficulty,
            int questionCount,
            int salarySampleCount,
            List<String> reviewSamples,
            List<String> interviewSamples,
            List<String> salarySamples
    ) {}

    /**
     * 解析智联公开公司主页（www.zhaopin.com/companydetail/CZ*.htm）SSR 初始数据。
     */
    public static CompanyDetailParsed parseCompanyDetailHtml(String html, String expectedCompanyName) {
        JsonNode root = extractInitialStateJson(html);
        if (root == null) return null;
        JsonNode cd = root.path("companyDetail");
        if (!cd.isObject()) return null;
        JsonNode cb = cd.path("companyBase");
        if (!cb.isObject()) return null;

        String companyName = text(cb, "companyName");
        String companyNumber = text(cb, "rootCompanyNumber");
        if (isBlank(companyNumber)) companyNumber = text(cb, "companyNumber");

        JsonNode biz = cd.path("businessInformationData").path("businessInformationData");
        String legalEntityName = biz.isObject() ? text(biz, "registeredName") : "";
        if (!companyNameMatches(expectedCompanyName, companyName, legalEntityName)) {
            return null;
        }

        String businessStatus = biz.isObject() ? text(biz, "epStatus") : "";
        String businessType = biz.isObject() ? text(biz, "epType") : "";
        String establishedDate = biz.isObject() ? text(biz, "createDate") : "";
        String registeredCapital = biz.isObject() ? text(biz, "registeredCapital") : "";

        JsonNode reliable = cb.path("orgReliableDelivery");
        String reliableScore = reliable.isObject() ? text(reliable, "source") : "";
        if ("0".equals(reliableScore) || "0.0".equals(reliableScore)) {
            reliableScore = "";
        }
        String creditSummary = reliable.isObject() ? text(reliable, "recommendContent") : "";
        List<String> creditTags = new ArrayList<>();
        if (reliable.isObject() && reliable.path("tagList").isArray()) {
            for (JsonNode t : reliable.path("tagList")) {
                String v = cleanSnippet(t.asText(""), 24);
                if (!v.isBlank() && creditTags.size() < 8) {
                    creditTags.add(v);
                }
            }
        }

        JsonNode wt = cd.path("workTimeTag");
        String workTime = firstNonBlank(text(cb, "workTime"), wt.isObject() ? text(wt, "workTime") : "");
        String breakTimeTag = firstNonBlank(text(cb, "breakTimeTag"), wt.isObject() ? text(wt, "breakTimeTag") : "");
        String overTimeWorkTag = firstNonBlank(text(cb, "overTimeWorkTag"), wt.isObject() ? text(wt, "overTimeWorkTag") : "");
        String locateTime = text(cb, "locateTime");
        Integer inviteCount = cb.path("interviewInviteCount").isNumber() ? cb.path("interviewInviteCount").asInt() : null;
        if (inviteCount != null && inviteCount <= 0) inviteCount = null;

        List<String> welfareTags = new ArrayList<>();
        JsonNode bright = cd.path("tagModule").path("brightSpotLabel");
        if (bright.isArray()) {
            for (JsonNode item : bright) {
                String v = cleanSnippet(item.path("value").asText(""), 20);
                if (!v.isBlank() && welfareTags.size() < 8) welfareTags.add(v);
            }
        }

        List<String> fallbackInterviews = new ArrayList<>();
        JsonNode ci = cd.path("companyInterview");
        int fallbackInterviewTotal = ci.isObject() ? Math.max(0, ci.path("total").asInt(0)) : 0;
        if (ci.isObject() && ci.path("items").isArray()) {
            for (JsonNode item : ci.path("items")) {
                String content = cleanUserExcerpt(text(item, "content"), 120);
                if (content.isBlank()) continue;
                String resName = text(item, "resultName");
                String prefix = !resName.isBlank() ? ("[" + resName + "] ") : "";
                fallbackInterviews.add(prefix + content);
                if (fallbackInterviews.size() >= 3) break;
            }
        }
        int askTotal = cd.path("companyAsks").isObject() ? Math.max(0, cd.path("companyAsks").path("total").asInt(0)) : 0;

        boolean hasAnyUseful = !isBlank(reliableScore) || !creditTags.isEmpty() || !isBlank(workTime)
                || !isBlank(breakTimeTag) || !isBlank(businessStatus) || !isBlank(legalEntityName)
                || !fallbackInterviews.isEmpty() || inviteCount != null;
        if (!hasAnyUseful) {
            return null;
        }

        return new CompanyDetailParsed(
                companyNumber, companyName, legalEntityName, businessStatus, businessType, establishedDate,
                registeredCapital, reliableScore, creditSummary, creditTags, workTime, breakTimeTag,
                overTimeWorkTag, locateTime, inviteCount, welfareTags, fallbackInterviews, fallbackInterviewTotal, askTotal
        );
    }

    /**
     * 解析智联职Q企业主页（zq.zhaopin.com/companyDetail/CZ*）SSR 初始数据。
     */
    public static ZhiQParsed parseZhiQHtml(String html, String expectedCompanyName) {
        JsonNode root = extractInitialStateJson(html);
        if (root == null) return null;
        JsonNode ci = root.path("companyInfo");
        if (!ci.isObject()) return null;

        String companyName = text(ci, "name");
        String orgNumber = firstNonBlank(text(ci, "orgNumber"), text(root, "cid"));
        if (!companyNameMatches(expectedCompanyName, companyName, null)) {
            return null;
        }

        int totalScoreRaw = ci.path("totalScore").asInt(0);
        Double overallRating = totalScoreRaw > 0 ? Math.round(totalScoreRaw) / 10.0 : null;
        int reviewCount = Math.max(0, ci.path("reviewNum").asInt(0));
        int interviewCount = Math.max(0, ci.path("interviewExpNum").asInt(0));
        int questionCount = Math.max(0, ci.path("questionNum").asInt(0));
        int salaryCount = Math.max(0, ci.path("salaryNum").asInt(0));

        Map<String, Integer> dimensionRatings = new LinkedHashMap<>();
        JsonNode crit = ci.path("criterionPercentages");
        if (crit.isObject()) {
            for (Map.Entry<String, JsonNode> entry : crit.properties()) {
                int pct = entry.getValue().asInt(-1);
                if (pct >= 0 && pct <= 100 && !isBlank(entry.getKey())) {
                    dimensionRatings.put(entry.getKey().trim(), pct);
                }
            }
        }

        JsonNode expInfo = root.path("interviewExpInfo");
        int expScoreRaw = expInfo.isObject() ? expInfo.path("interviewScore").asInt(0) : 0;
        Double interviewDifficulty = expScoreRaw > 0 ? Math.round(expScoreRaw) / 10.0 : null;
        if (interviewCount <= 0 && expInfo.isObject()) {
            interviewCount = Math.max(0, expInfo.path("totalCount").asInt(0));
        }

        List<String> reviewSamples = new ArrayList<>();
        JsonNode moments = root.path("momentList");
        if (moments.isArray()) {
            for (JsonNode m : moments) {
                String content = cleanUserExcerpt(text(m, "content"), 140);
                if (content.isBlank()) continue;
                String date = shortDate(text(m, "createdTime"));
                String item = !date.isBlank() ? ("[" + date + "] " + content) : content;
                if (!reviewSamples.contains(item)) {
                    reviewSamples.add(item);
                }
                if (reviewSamples.size() >= 4) break;
            }
        }

        List<String> interviewSamples = new ArrayList<>();
        JsonNode expList = root.path("interviewExpList");
        if (expList.isArray()) {
            for (JsonNode it : expList) {
                String content = cleanUserExcerpt(text(it, "content"), 140);
                if (content.isBlank()) continue;
                int resType = it.path("resultType").asInt(0);
                String resLabel = switch (resType) {
                    case 1 -> "面试通过";
                    case 2 -> "面试未通过";
                    default -> "";
                };
                int diff = it.path("difficulty").asInt(0);
                String diffLabel = switch (diff) {
                    case 1 -> "超简单";
                    case 2 -> "较简单";
                    case 3 -> "难度适中";
                    case 4 -> "较难";
                    case 5 -> "超难";
                    default -> "";
                };
                String date = shortDate(text(it, "createdTime"));
                List<String> meta = new ArrayList<>();
                if (!resLabel.isBlank()) meta.add(resLabel);
                if (!diffLabel.isBlank()) meta.add(diffLabel);
                if (!date.isBlank()) meta.add(date);
                String prefix = meta.isEmpty() ? "" : ("[" + String.join("·", meta) + "] ");
                String entry = prefix + content;
                if (!interviewSamples.contains(entry)) {
                    interviewSamples.add(entry);
                }
                if (interviewSamples.size() >= 4) break;
            }
        }

        List<String> salarySamples = new ArrayList<>();
        JsonNode salaries = root.path("salaryList");
        if (salaries.isArray()) {
            for (JsonNode s : salaries) {
                String jt = cleanSnippet(text(s, "jobType"), 24);
                String range = cleanSnippet(text(s, "salaryRangeShow"), 24);
                int num = s.path("salaryNum").asInt(0);
                if (!jt.isBlank() && !range.isBlank()) {
                    salarySamples.add(jt + " " + range + (num > 0 ? "（" + num + "人分享）" : ""));
                }
                if (salarySamples.size() >= 3) break;
            }
        }

        boolean hasAnyUseful = overallRating != null || reviewCount > 0 || interviewCount > 0
                || !dimensionRatings.isEmpty() || !reviewSamples.isEmpty() || !interviewSamples.isEmpty();
        if (!hasAnyUseful) {
            return null;
        }

        return new ZhiQParsed(
                orgNumber, companyName, overallRating, reviewCount, dimensionRatings,
                interviewCount, interviewDifficulty, questionCount, salaryCount,
                reviewSamples, interviewSamples, salarySamples
        );
    }

    private static FetchResult assembleResult(
            String expectedCompanyName,
            String resolvedOrgNumber,
            String cdUrl,
            String zqUrl,
            CompanyDetailParsed cd,
            ZhiQParsed zq
    ) {
        String legalEntity = cd != null && !isBlank(cd.legalEntityName()) ? cd.legalEntityName() : "";
        String workSchedule = buildWorkScheduleSummary(cd);
        int interviewCount = zq != null && zq.interviewCount() > 0
                ? zq.interviewCount()
                : (cd != null ? cd.fallbackInterviewTotal() : 0);
        int questionCount = zq != null && zq.questionCount() > 0
                ? zq.questionCount()
                : (cd != null ? cd.askTotal() : 0);
        List<String> interviewSamples = (zq != null && !zq.interviewSamples().isEmpty())
                ? new ArrayList<>(zq.interviewSamples())
                : (cd != null ? new ArrayList<>(cd.fallbackInterviews()) : new ArrayList<>());

        PlatformCompanyCardDto card = PlatformCompanyCardDto.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .sourceLabel("智联公司主页与职Q职场名片")
                .companyNumber(resolvedOrgNumber)
                .companyProfileUrl(cdUrl)
                .communityUrl(zqUrl)
                .reliableScore(cd != null && !isBlank(cd.reliableScore()) ? cd.reliableScore() : null)
                .creditSummary(cd != null && !isBlank(cd.creditSummary()) ? cd.creditSummary() : null)
                .creditTags(cd != null ? new ArrayList<>(cd.creditTags()) : new ArrayList<>())
                .workScheduleSummary(!isBlank(workSchedule) ? workSchedule : null)
                .locateTime(cd != null && !isBlank(cd.locateTime()) ? cd.locateTime() : null)
                .interviewInviteCount(cd != null ? cd.interviewInviteCount() : null)
                .businessStatus(cd != null && !isBlank(cd.businessStatus()) ? cd.businessStatus() : null)
                .businessType(cd != null && !isBlank(cd.businessType()) ? cd.businessType() : null)
                .establishedDate(cd != null && !isBlank(cd.establishedDate()) ? cd.establishedDate() : null)
                .registeredCapital(cd != null && !isBlank(cd.registeredCapital()) ? cd.registeredCapital() : null)
                .welfareTags(cd != null ? new ArrayList<>(cd.welfareTags()) : new ArrayList<>())
                .overallRating(zq != null ? zq.overallRating() : null)
                .reviewCount(zq != null && zq.reviewCount() > 0 ? zq.reviewCount() : null)
                .dimensionRatings(zq != null ? new LinkedHashMap<>(zq.dimensionRatings()) : new LinkedHashMap<>())
                .interviewCount(interviewCount > 0 ? interviewCount : null)
                .interviewDifficulty(zq != null ? zq.interviewDifficulty() : null)
                .questionCount(questionCount > 0 ? questionCount : null)
                .salarySampleCount(zq != null && zq.salarySampleCount() > 0 ? zq.salarySampleCount() : null)
                .reviewSamples(zq != null ? new ArrayList<>(zq.reviewSamples()) : new ArrayList<>())
                .interviewSamples(interviewSamples)
                .salarySamples(zq != null ? new ArrayList<>(zq.salarySamples()) : new ArrayList<>())
                .fetchedAt(LocalDate.now().toString())
                .build();

        String today = LocalDate.now().toString();
        List<EvidenceItemDto> evidences = new ArrayList<>();
        if (cd != null && !isBlank(cdUrl)) {
            evidences.add(EvidenceItemDto.builder()
                    .dimension(ScoringModels.DIM_COMPANY_STABILITY)
                    .title("智联公司主页：" + firstNonBlank(cd.companyName(), expectedCompanyName))
                    .url(cdUrl)
                    .snippet(buildCompanyProfileSnippet(card))
                    .publishedDate(today)
                    .sourceName("智联招聘 · 公司主页")
                    .queryTopic("PLATFORM_CARD")
                    .verified(true)
                    .build());
        }
        if (zq != null && !isBlank(zqUrl)) {
            evidences.add(EvidenceItemDto.builder()
                    .dimension(ScoringModels.DIM_COMPANY_STABILITY)
                    .title("职Q职场名片与面试经验：" + firstNonBlank(zq.companyName(), expectedCompanyName))
                    .url(zqUrl)
                    .snippet(buildZhiQSnippet(card))
                    .publishedDate(today)
                    .sourceName("智联职Q · 职场社区")
                    .queryTopic("INTERVIEW_EXPERIENCE")
                    .verified(true)
                    .build());
        }

        List<RedFlagDto> redFlags = extractCardRedFlags(card, cdUrl, zqUrl);
        return new FetchResult(card, legalEntity, evidences, redFlags);
    }

    private static List<RedFlagDto> extractCardRedFlags(PlatformCompanyCardDto card, String cdUrl, String zqUrl) {
        List<RedFlagDto> flags = new ArrayList<>();
        if (card == null) return flags;

        if (!isBlank(card.getBusinessStatus())) {
            for (String abnormal : ABNORMAL_BIZ_STATUSES) {
                if (card.getBusinessStatus().contains(abnormal)) {
                    flags.add(RedFlagDto.builder()
                            .severity("HIGH")
                            .category("稳定性")
                            .title("工商经营状态异常：" + card.getBusinessStatus())
                            .detail("智联公司主页工商信息显示经营状态含「" + abnormal + "」，投递前请务必核实签约主体。")
                            .sourceUrl(cdUrl)
                            .verified(true)
                            .build());
                    break;
                }
            }
        }

        List<String> allUserExcerpts = new ArrayList<>();
        if (card.getReviewSamples() != null) allUserExcerpts.addAll(card.getReviewSamples());
        if (card.getInterviewSamples() != null) allUserExcerpts.addAll(card.getInterviewSamples());

        for (String excerpt : allUserExcerpts) {
            for (String severe : SEVERE_EXPERIENCE_KEYWORDS) {
                if (excerpt.contains(severe)) {
                    flags.add(RedFlagDto.builder()
                            .severity("HIGH")
                            .category("舆情")
                            .title("职Q公开评价/面经提及高危词「" + severe + "」")
                            .detail(truncate(excerpt, 160))
                            .sourceUrl(firstNonBlank(zqUrl, cdUrl))
                            .verified(false)
                            .build());
                    return flags;
                }
            }
        }

        int cautionHits = 0;
        String firstCautionExcerpt = null;
        String firstCautionTerm = null;
        for (String excerpt : allUserExcerpts) {
            for (String term : CAUTION_EXPERIENCE_KEYWORDS) {
                if (excerpt.contains(term)) {
                    cautionHits++;
                    if (firstCautionExcerpt == null) {
                        firstCautionExcerpt = excerpt;
                        firstCautionTerm = term;
                    }
                    break;
                }
            }
        }
        if (cautionHits >= 1 && firstCautionExcerpt != null) {
            flags.add(RedFlagDto.builder()
                    .severity("MEDIUM")
                    .category("作息")
                    .title("职Q匿名评价/面经提示关注点（含「" + firstCautionTerm + "」）")
                    .detail("公开样本中有 " + cautionHits + " 条提及同类吐槽：" + truncate(firstCautionExcerpt, 130))
                    .sourceUrl(firstNonBlank(zqUrl, cdUrl))
                    .verified(false)
                    .build());
        }
        return flags;
    }

    public static String buildCompanyProfileSnippet(PlatformCompanyCardDto card) {
        if (card == null) return "";
        List<String> parts = new ArrayList<>();
        if (!isBlank(card.getReliableScore())) {
            parts.add("靠谱分 " + card.getReliableScore()
                    + (!isBlank(card.getCreditSummary()) ? "（" + card.getCreditSummary() + "）" : ""));
        }
        if (!isBlank(card.getWorkScheduleSummary())) parts.add("作息：" + card.getWorkScheduleSummary());
        if (!isBlank(card.getLocateTime())) parts.add(card.getLocateTime());
        if (card.getInterviewInviteCount() != null && card.getInterviewInviteCount() > 0) {
            parts.add("累计面邀 " + card.getInterviewInviteCount() + " 次");
        }
        if (!isBlank(card.getBusinessStatus()) || !isBlank(card.getEstablishedDate())) {
            List<String> biz = new ArrayList<>();
            if (!isBlank(card.getBusinessStatus())) biz.add(card.getBusinessStatus());
            if (!isBlank(card.getEstablishedDate())) biz.add(card.getEstablishedDate() + "成立");
            if (!isBlank(card.getRegisteredCapital())) biz.add("注册资本" + card.getRegisteredCapital());
            parts.add("工商：" + String.join(" · ", biz));
        }
        if (card.getCreditTags() != null && !card.getCreditTags().isEmpty()) {
            parts.add("信用标签：" + String.join("、", card.getCreditTags().subList(0, Math.min(5, card.getCreditTags().size()))));
        }
        return truncate(String.join("；", parts), 260);
    }

    public static String buildZhiQSnippet(PlatformCompanyCardDto card) {
        if (card == null) return "";
        List<String> parts = new ArrayList<>();
        if (card.getOverallRating() != null) {
            parts.add(String.format(Locale.ROOT, "职Q评分 %.1f/5.0", card.getOverallRating())
                    + (card.getReviewCount() != null ? "（" + card.getReviewCount() + "条点评）" : ""));
        } else if (card.getReviewCount() != null && card.getReviewCount() > 0) {
            parts.add("员工点评 " + card.getReviewCount() + " 条");
        }
        if (card.getInterviewCount() != null && card.getInterviewCount() > 0) {
            String diff = card.getInterviewDifficulty() != null
                    ? String.format(Locale.ROOT, "，难度 %.1f/5.0", card.getInterviewDifficulty())
                    : "";
            parts.add("面试经验 " + card.getInterviewCount() + " 条" + diff);
        }
        if (card.getDimensionRatings() != null && !card.getDimensionRatings().isEmpty()) {
            List<String> dims = new ArrayList<>();
            for (Map.Entry<String, Integer> e : card.getDimensionRatings().entrySet()) {
                dims.add(e.getKey() + e.getValue() + "%");
                if (dims.size() >= 4) break;
            }
            parts.add("满意度：" + String.join("、", dims));
        }
        if (card.getInterviewSamples() != null && !card.getInterviewSamples().isEmpty()) {
            parts.add("面经示例：" + truncate(card.getInterviewSamples().getFirst(), 80));
        }
        return truncate(String.join("；", parts), 280);
    }

    private static String buildWorkScheduleSummary(CompanyDetailParsed cd) {
        if (cd == null) return "";
        List<String> parts = new ArrayList<>();
        if (!isBlank(cd.workTime())) parts.add(cd.workTime());
        if (!isBlank(cd.breakTimeTag())) parts.add(cd.breakTimeTag());
        if (!isBlank(cd.overTimeWorkTag())) parts.add(cd.overTimeWorkTag());
        return String.join(" · ", parts);
    }

    static boolean companyNameMatches(String expected, String actual, String legalActual) {
        if (isBlank(expected)) return !isBlank(actual) || !isBlank(legalActual);
        String expCanon = CompanyResearchService.canonicalEntityNameForCacheShare(expected);
        String expCore = CompanyResearchService.extractBrandCore(expected).toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
        for (String cand : new String[]{actual, legalActual}) {
            if (isBlank(cand)) continue;
            String candCanon = CompanyResearchService.canonicalEntityNameForCacheShare(cand);
            if (!expCanon.isEmpty() && expCanon.equals(candCanon)) {
                return true;
            }
            String candCore = CompanyResearchService.extractBrandCore(cand).toLowerCase(Locale.ROOT).replaceAll("\\s+", "");
            if (expCore.length() >= 3 && candCore.length() >= 3
                    && (candCore.contains(expCore) || expCore.contains(candCore))) {
                return true;
            }
        }
        return false;
    }

    private static JsonNode extractInitialStateJson(String html) {
        if (isBlank(html)) return null;
        String trimmed = html.trim();
        String json = trimmed;
        if (!trimmed.startsWith("{")) {
            Matcher m = INITIAL_STATE_PATTERN.matcher(html);
            if (!m.find()) return null;
            json = m.group(1);
        }
        try {
            return MAPPER.readTree(json);
        } catch (Exception e) {
            return null;
        }
    }

    private static String cleanUserExcerpt(String raw, int maxLen) {
        if (isBlank(raw)) return "";
        String cleaned = JobTextSanitizer.cleanRichText(raw)
                .replaceAll("[\\r\\n]+", " ")
                .replaceAll("\\s{2,}", " ")
                .trim();
        if (cleaned.length() < 4 || MASKED_PLACEHOLDER_PATTERN.matcher(cleaned).matches()) {
            return "";
        }
        // 发往模型与前端前先脱敏可能夹带的个人手机号/邮箱/微信
        cleaned = ResumeSanitizer.sanitizeForExternalAi(cleaned);
        return truncate(cleaned, maxLen);
    }

    private static String cleanSnippet(String raw, int maxLen) {
        if (isBlank(raw)) return "";
        String cleaned = raw.replaceAll("\\s+", " ").trim();
        return truncate(cleaned, maxLen);
    }

    private static String shortDate(String raw) {
        if (isBlank(raw)) return "";
        String s = raw.trim();
        return s.length() >= 10 && s.charAt(4) == '-' && s.charAt(7) == '-' ? s.substring(0, 10) : "";
    }

    private static String text(JsonNode node, String field) {
        if (node == null || !node.isObject()) return "";
        JsonNode v = node.path(field);
        if (v.isMissingNode() || v.isNull()) return "";
        return v.asText("").trim();
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return "";
        for (String v : values) {
            if (!isBlank(v)) return v.trim();
        }
        return "";
    }

    private static boolean isBlank(String s) {
        return s == null || s.isBlank();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}
