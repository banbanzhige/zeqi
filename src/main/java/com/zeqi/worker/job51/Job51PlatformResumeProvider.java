package com.zeqi.worker.job51;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.application.scoring.dto.PlatformResumeModels;
import com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformResumeProvider;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.utils.PlatformWebReadUtils;
import com.zeqi.worker.utils.PlatformWebReadUtils.CapturedJson;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeParseException;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/** 51job 在线简历只读同步。经典入口也可能重定向到新版简历中心。 */
@Slf4j
@Component
@RequiredArgsConstructor
public class Job51PlatformResumeProvider implements PlatformResumeProvider {

    private static final String DOMAIN = "51job.com";
    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final String JOB51_MODERN_RESUME_URL = "https://www.51job.com/resume/center";
    public static final String JOB51_RESUME_URL = "https://i.51job.com/resume/standard_resume.php?lang=c";

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private BrowserDiagnosticsService diagnosticsService;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Override
    public boolean supportsResumeSync(String platform) {
        return ScoringModels.PLATFORM_JOB51.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public PlatformResumeFetchResult fetchOnlineResume(String platform) {
        if (playwrightManager == null) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_JOB51,
                    PlatformResumeModels.STATUS_ERROR, "浏览器管理器未就绪");
        }
        String key = PlatformWebReadUtils.toManagerPlatformKey(ScoringModels.PLATFORM_JOB51);
        if (!playwrightManager.isLoggedIn(key) && !playwrightManager.hasSavedSession(key)) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_JOB51,
                    PlatformResumeModels.STATUS_NOT_LOGGED_IN, "请先登录 51job 后再同步在线简历");
        }
        try {
            return playwrightManager.callWithReadOnlyTab(key, this::fetchJob51OnlineResumeInTab);
        } catch (Exception e) {
            log.warn("51job 只读同步在线简历失败: {}", e.getMessage());
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_JOB51,
                    PlatformResumeModels.STATUS_ERROR, "读取 51job 在线简历失败，请确认登录状态后重试");
        }
    }

    private PlatformResumeFetchResult fetchJob51OnlineResumeInTab(Page page) {
        List<CapturedJson> capturedBodies = new CopyOnWriteArrayList<>();
        page.onRequestFinished(req -> {
            try {
                Response resp = req.response();
                if (resp != null && PlatformWebReadUtils.isResumeApiUrl(resp.url(), DOMAIN)) {
                    PlatformWebReadUtils.captureJsonBodySafe(resp, capturedBodies);
                }
            } catch (Exception ignored) {}
        });

        Set<String> attachments = new LinkedHashSet<>();
        int responseCount = 0;
        for (String url : List.of(JOB51_MODERN_RESUME_URL, JOB51_RESUME_URL)) {
            capturedBodies.clear();
            boolean opened = false;
            try {
                page.navigate(url, new Page.NavigateOptions().setTimeout(25_000).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                opened = true;
            } catch (com.microsoft.playwright.PlaywrightException ignored) {
                // 超时也可能已经跳转到登录或验证页，先检查再决定是否回退。
            }
            for (int step = 0; step < 2; step++) {
                if (opened) {
                    PlatformWebReadUtils.waitUntil(page, () -> pickBestResume(capturedBodies) != null
                            || isVerify(page) || isLogin(page), step == 0 ? 9_000 : 7_000);
                }
                if (isVerify(page)) {
                    if (platformRiskCooldown != null) platformRiskCooldown.recordPause(ScoringModels.PLATFORM_JOB51, Instant.now());
                    return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_JOB51,
                            PlatformResumeModels.STATUS_RISK_PAUSED, "读取 51job 在线简历时触发安全验证，已暂停保护账号");
                }
                if (isLogin(page)) {
                    return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_JOB51,
                            PlatformResumeModels.STATUS_NOT_LOGGED_IN, "51job 登录态已失效，请重新登录");
                }
                if (!opened || !PlatformWebReadUtils.isAllowedHost(PlatformWebReadUtils.safePageUrl(page), List.of(DOMAIN))) break;

                ParsedJob51Resume parsed = pickBestResume(capturedBodies);
                attachments.addAll(extractAttachmentsFromCapturedJson(capturedBodies));
                attachments.addAll(PlatformWebReadUtils.extractAttachmentNamesFromDom(page));
                if (parsed != null) attachments.addAll(parsed.attachments());
                String markdown = parsed != null ? parsed.markdown() : Job51ResumePage.readText(page);
                if (PlatformWebReadUtils.countEffectiveChars(markdown) >= PlatformWebReadUtils.MIN_USABLE_RESUME_CHARS) {
                    recordReadResult(parsed != null ? "API" : "DOM", responseCount + capturedBodies.size(), markdown);
                    return PlatformResumeFetchResult.success(ScoringModels.PLATFORM_JOB51, "已从 51job 同步在线简历",
                            "51job在线简历", markdown, new ArrayList<>(attachments));
                }
                if (step > 0 || !JOB51_MODERN_RESUME_URL.equals(url)) break;
                opened = openResumeDetail(page);
            }
            responseCount += capturedBodies.size();
        }
        recordReadResult("EMPTY", responseCount, null);
        String hint = attachments.isEmpty()
                ? "暂时没能读取 51job 在线简历正文，请打开简历中心确认页面加载完整后重试，或导入本地 PDF / Word 简历"
                : "未读到 51job 在线简历正文（检测到 " + attachments.size() + " 份平台附件），可直接导入本地 PDF / Word 简历";
        return new PlatformResumeFetchResult(ScoringModels.PLATFORM_JOB51, PlatformResumeModels.STATUS_EMPTY, hint,
                "51job在线简历", null, PlatformResumeModels.SOURCE_ONLINE_RESUME, new ArrayList<>(attachments));
    }

    private static boolean openResumeDetail(Page page) {
        String detail = PlatformWebReadUtils.discoverNavUrl(page,
                List.of("standard", "resume/edit", "resume/detail", "preview"), List.of(DOMAIN));
        try {
            if (detail != null && !detail.equalsIgnoreCase(PlatformWebReadUtils.safePageUrl(page))) {
                page.navigate(detail, new Page.NavigateOptions().setTimeout(20_000).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                return true;
            }
            var button = page.locator("button:text-is('编辑简历'), a:text-is('编辑简历'), "
                    + "[class*='resume'] :text-is('预览'), [class*='resume'] :text-is('编辑')").first();
            if (button.count() == 0 || !button.isVisible()) return false;
            button.click(new com.microsoft.playwright.Locator.ClickOptions().setTimeout(4_000));
            return true;
        } catch (com.microsoft.playwright.PlaywrightException ignored) {
            return false;
        }
    }

    private void recordReadResult(String source, int responseCount, String markdown) {
        if (diagnosticsService == null || !diagnosticsService.isDetailedEnabled()) return;
        diagnosticsService.record("51job", BrowserDiagnosticsService.CAT_COLLECT_DIAG, "INFO",
                "JOB51_RESUME_" + source, "在线简历读取结果", Map.of("responseCount", responseCount,
                        "characterCount", PlatformWebReadUtils.countEffectiveChars(markdown)));
    }

    // ==================== 纯函数静态解析（支持单测） ====================

    public record ParsedJob51Resume(String title, String markdown, List<String> attachments,
                                    String resumeId, boolean preferred, long updatedAt) {}

    private static final Comparator<ParsedJob51Resume> RESUME_PRIORITY = Comparator
            .comparing(ParsedJob51Resume::preferred)
            .thenComparing(resume -> resume.resumeId() != null)
            .thenComparingLong(ParsedJob51Resume::updatedAt)
            .thenComparingInt(resume -> PlatformWebReadUtils.countEffectiveChars(resume.markdown()))
            .thenComparing(ParsedJob51Resume::resumeId, Comparator.nullsFirst(Comparator.naturalOrder()));

    static ParsedJob51Resume pickBestResume(List<CapturedJson> bodies) {
        if (bodies == null) return null;
        return bodies.stream().map(Job51PlatformResumeProvider::parseResumeResponse)
                .filter(candidate -> candidate != null && PlatformWebReadUtils.countEffectiveChars(candidate.markdown())
                        >= PlatformWebReadUtils.MIN_USABLE_RESUME_CHARS)
                .max(RESUME_PRIORITY).orElse(null);
    }

    public static ParsedJob51Resume parseResumeResponse(CapturedJson snapshot) {
        return PlatformWebReadUtils.isResumeApiUrl(snapshot.url(), DOMAIN) ? parseResumeJsonSnapshot(snapshot.body()) : null;
    }

    public static ParsedJob51Resume parseResumeJsonSnapshot(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(body);
            if (!validResumeEnvelope(root)) return null;
            JsonNode unwrappedBody = Job51ResumeFields.unwrapJob51Body(root);
            if (unwrappedBody == null || (unwrappedBody.isObject() && !validResumeEnvelope(unwrappedBody))) return null;
            String preferredId = preferredId(root, unwrappedBody);
            JsonNode rows = resumeRows(unwrappedBody);
            if (rows != null) {
                ResumeEntry entry = pickBestResumeNode(rows, preferredId, false);
                if (entry != null) return entry.parsed();
            }
            JsonNode data = unwrapResumeNode(unwrappedBody, 0);
            return parseSingleResumeObject(data, unwrappedBody, preferredId);
        } catch (Exception e) {
            return null;
        }
    }

    private static String preferredId(JsonNode root, JsonNode body) {
        return PlatformWebReadUtils.firstNonBlank(
                PlatformWebReadUtils.firstText(body, "defaultResumeId", "defaultProfileId"),
                PlatformWebReadUtils.firstText(root, "defaultResumeId", "defaultProfileId"));
    }

    private static JsonNode resumeRows(JsonNode body) {
        return body.isArray() ? body : PlatformWebReadUtils.firstArray(body, "resumes", "resumeList", "profiles", "list", "items");
    }

    private record ResumeEntry(JsonNode sections, ParsedJob51Resume parsed) {}

    /** 只读取选中简历内的意向。外层 items 的分页和总数描述的是简历，不能用于对账删除意向。 */
    static JsonNode selectedResumeSections(JsonNode root, JsonNode body) {
        JsonNode rows = resumeRows(body);
        if (rows == null) return null;
        ResumeEntry entry = pickBestResumeNode(rows, preferredId(root, body), true);
        return entry == null ? null : entry.sections();
    }

    private static ResumeEntry pickBestResumeNode(JsonNode rows, String preferredId, boolean forIntentions) {
        ResumeEntry best = null;
        for (JsonNode item : rows) {
            if (!validResumeEnvelope(item)) continue;
            JsonNode sections = unwrapResumeNode(item, 0);
            ParsedJob51Resume candidate = parseSingleResumeObject(sections, item, preferredId);
            if (candidate == null && forIntentions) {
                // 意向同步允许简历尚未填写经历。空的默认简历也不能串用其他简历的意向。
                candidate = resumeWithMetadata(sections, item, preferredId, "", List.of());
            }
            if (candidate != null && (best == null || RESUME_PRIORITY.compare(candidate, best.parsed()) > 0)) {
                best = new ResumeEntry(sections, candidate);
            }
        }
        return best;
    }

    private static ParsedJob51Resume parseSingleResumeObject(JsonNode data, JsonNode metadata, String preferredId) {
        if (data == null || !data.isObject()) return null;
        try {

            JsonNode base = PlatformWebReadUtils.firstObject(data,
                    "accountInfo", "baseInfo", "basicInfo", "userInfo", "personalInfo", "baseinfo", "userinfo");
            List<String> baseFacts = new ArrayList<>();
            if (base != null) {
                addFact(baseFacts, "学历", PlatformWebReadUtils.firstText(base, "topDegreeString", "degreeString", "degreeName", "education", "degree", "topDegree"));
                addFact(baseFacts, "工作年限", PlatformWebReadUtils.firstText(base, "workYearString", "workExperienceYearsDesc", "workYearName", "workYear", "workExperience", "workyear"));
                addFact(baseFacts, "所在城市", PlatformWebReadUtils.firstText(base, "areaString", "cityName", "areaName", "livingAreaString", "city", "liveArea", "currentArea"));
                addFact(baseFacts, "求职状态", PlatformWebReadUtils.firstText(base, "currentSituationString", "jobStatusName", "situation", "currentStatus"));
            }

            String explicitAdvantage = PlatformWebReadUtils.firstNonBlank(
                    PlatformWebReadUtils.firstText(data.path("selfIntroduction"), "selfIntroduction"),
                    PlatformWebReadUtils.firstText(data, "selfIntroduction", "selfEvaluation", "selfIntro", "advantage", "selfAssessment"),
                    PlatformWebReadUtils.firstText(base, "selfEvaluation", "advantage"));
            String advantage = PlatformWebReadUtils.firstNonBlank(explicitAdvantage,
                    PlatformWebReadUtils.firstText(data, "summary", "introduce", "comment"),
                    PlatformWebReadUtils.firstText(base, "introduce"));

            List<String> expectLines = new ArrayList<>();
            JsonNode intents = PlatformWebReadUtils.firstArray(data, "intentionList", "expectList", "jobIntentionList", "intentions");
            if (intents != null) {
                for (JsonNode it : intents) addIntention(expectLines, it);
            } else {
                addIntention(expectLines, PlatformWebReadUtils.firstObject(data, "jobIntention", "intention", "expectInfo", "jobintent"));
            }

            Set<String> skills = new LinkedHashSet<>();
            for (String field : List.of("skillList", "skills", "itSkills", "skillTags", "skill")) {
                skills.addAll(PlatformWebReadUtils.extractStringList(PlatformWebReadUtils.firstArray(data, field),
                        "skillName", "skillTypeString", "name", "tagName"));
            }

            List<String> workBlocks = new ArrayList<>();
            JsonNode works = PlatformWebReadUtils.firstArray(data,
                    "works", "workList", "workExpList", "workExperiences", "workExperienceList", "work");
            if (works != null) {
                for (JsonNode w : works) {
                    String comp = PlatformWebReadUtils.firstText(w, "companyName", "company", "coname", "companyFullName");
                    String role = PlatformWebReadUtils.firstText(w, "positionName", "jobTitle", "position", "workFunctionString", "title");
                    String period = buildPeriod(w);
                    String desc = PlatformWebReadUtils.firstText(w, "workDescription", "jobDescription", "workDesc", "description", "content", "workdesc");
                    if (comp == null && role == null && desc == null) continue;
                    StringBuilder wb = new StringBuilder("### ");
                    wb.append(PlatformWebReadUtils.firstNonBlank(comp, "企业经历"));
                    if (role != null) wb.append(" · ").append(role);
                    if (!period.isBlank()) wb.append("（").append(period).append("）");
                    if (desc != null) wb.append("\n").append(desc);
                    workBlocks.add(wb.toString());
                }
            }

            List<String> projectBlocks = new ArrayList<>();
            JsonNode projects = PlatformWebReadUtils.firstArray(data,
                    "projects", "projectList", "projectExpList", "projectExperiences", "project");
            if (projects != null) {
                for (JsonNode p : projects) {
                    String name = PlatformWebReadUtils.firstText(p, "projectName", "name", "title");
                    String role = PlatformWebReadUtils.firstText(p, "role", "projectRole");
                    String period = buildPeriod(p);
                    String desc = PlatformWebReadUtils.firstText(p, "projectDescription", "projectDesc", "description", "responsibility", "content");
                    if (name == null && desc == null) continue;
                    StringBuilder pb = new StringBuilder("### ");
                    pb.append(PlatformWebReadUtils.firstNonBlank(name, "项目经历"));
                    if (role != null) pb.append(" · ").append(role);
                    if (!period.isBlank()) pb.append("（").append(period).append("）");
                    if (desc != null) pb.append("\n").append(desc);
                    projectBlocks.add(pb.toString());
                }
            }

            List<String> eduBlocks = new ArrayList<>();
            JsonNode edus = PlatformWebReadUtils.firstArray(data,
                    "educations", "educationList", "eduList", "eduExpList", "educationExperiences", "education");
            if (edus != null) {
                for (JsonNode e : edus) {
                    String school = PlatformWebReadUtils.firstText(e, "schoolName", "school");
                    String major = PlatformWebReadUtils.firstText(e, "majorString", "majorName", "major");
                    String degree = PlatformWebReadUtils.firstText(e, "degreeString", "degreeName", "degree", "education");
                    String period = buildPeriod(e);
                    String line = String.join(" · ", Arrays.asList(school, major, degree).stream()
                            .filter(s -> s != null && !s.isBlank()).toList());
                    if (!line.isBlank()) {
                        eduBlocks.add("- " + line + (!period.isBlank() ? "（" + period + "）" : ""));
                    }
                }
            }

            List<String> attachments = PlatformWebReadUtils.extractStringList(
                    PlatformWebReadUtils.firstArray(data, "attachmentList", "attachments", "attachList"),
                    "fileName", "attachName", "name", "title"
            );

            boolean hasHistory = !workBlocks.isEmpty() || !eduBlocks.isEmpty() || !projectBlocks.isEmpty();
            boolean hasProfile = explicitAdvantage != null && (!baseFacts.isEmpty() || !expectLines.isEmpty() || !skills.isEmpty());
            if (!hasHistory && !hasProfile) return null;

            String md = PlatformWebReadUtils.buildResumeMarkdown(
                    "51job在线简历",
                    String.join("；", baseFacts),
                    advantage, expectLines, List.copyOf(skills), workBlocks, projectBlocks, eduBlocks
            );
            return resumeWithMetadata(data, metadata, preferredId, md, attachments);
        } catch (Exception e) {
            return null;
        }
    }

    private static void addIntention(List<String> lines, JsonNode node) {
        var item = Job51ResumeFields.parseIntention(node);
        if (item != null) lines.add("- " + item.expectLabel());
    }

    private static ParsedJob51Resume resumeWithMetadata(JsonNode data, JsonNode metadata, String preferredId,
                                                        String md, List<String> attachments) {
        String id = PlatformWebReadUtils.firstNonBlank(readResumeId(metadata), readResumeId(data));
        boolean preferred = isDefaultResume(metadata) || isDefaultResume(data) || (id != null && id.equals(preferredId));
        long updatedAt = Math.max(readResumeUpdatedAt(metadata), readResumeUpdatedAt(data));
        return new ParsedJob51Resume("51job在线简历", md, attachments, id, preferred, updatedAt);
    }

    private static boolean validResumeEnvelope(JsonNode root) {
        return PlatformWebReadUtils.validBusinessEnvelope(root, Set.of("0", "1", "200"), "status", Set.of("1", "200", "ok"), false);
    }

    private static String readResumeId(JsonNode node) {
        String id = PlatformWebReadUtils.firstText(node, "resumeId", "profileId", "resumeGuid", "resumeNo", "id");
        return "0".equals(id) ? null : id;
    }

    private static boolean isDefaultResume(JsonNode node) {
        for (String key : List.of("isDefault", "defaultFlag")) {
            JsonNode value = PlatformWebReadUtils.getFieldIgnoreCase(node, key);
            if (value != null && ("true".equalsIgnoreCase(value.asText()) || "1".equals(value.asText()))) return true;
        }
        return false;
    }

    private static long readResumeUpdatedAt(JsonNode node) {
        String value = PlatformWebReadUtils.firstText(node, "updatedAt", "updateTime", "lastUpdateTime", "modifyTime", "lastModified");
        if (value == null) return 0L;
        if (value.matches("\\d{10}|\\d{13}")) {
            long timestamp = Long.parseLong(value);
            return value.length() == 10 ? timestamp * 1000 : timestamp;
        }
        try {
            return Instant.parse(value).toEpochMilli();
        } catch (DateTimeParseException ignored) {}
        try {
            return LocalDateTime.parse(value.replace(' ', 'T')).toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException ignored) {}
        try {
            return LocalDate.parse(value).atStartOfDay().toInstant(ZoneOffset.UTC).toEpochMilli();
        } catch (DateTimeParseException ignored) {
            return 0L;
        }
    }

    private static JsonNode unwrapResumeNode(JsonNode node, int depth) {
        if (node == null || !node.isObject() || depth > 4) return node;
        for (String key : List.of("resume", "resumeDetail", "resumeInfo", "detail", "data", "resultbody")) {
            JsonNode child = PlatformWebReadUtils.getFieldIgnoreCase(node, key);
            if (validResumeEnvelope(child)) {
                JsonNode unwrapped = unwrapResumeNode(child, depth + 1);
                if (unwrapped != null && hasResumeSectionKeys(unwrapped)) return unwrapped;
            }
        }
        return node;
    }

    private static boolean hasResumeSectionKeys(JsonNode n) {
        return PlatformWebReadUtils.firstArray(n,
                "works", "workList", "workExpList", "workExperiences", "work",
                "educations", "educationList", "eduList", "eduExpList", "education",
                "projects", "projectList", "projectExpList", "projectExperiences", "project",
                "skillList", "skills", "skill", "intentions", "intentionList", "jobIntentionList") != null
                || PlatformWebReadUtils.firstText(n, "selfEvaluation", "selfIntro", "advantage", "selfIntroduction") != null
                || PlatformWebReadUtils.firstObject(n, "selfIntroduction") != null;
    }

    private static void addFact(List<String> out, String label, String val) {
        if (val != null && !val.isBlank() && !val.matches("\\d+")) out.add(label + "：" + val.trim());
    }

    private static List<String> extractAttachmentsFromCapturedJson(List<CapturedJson> bodies) {
        if (bodies == null || bodies.isEmpty()) return List.of();
        LinkedHashSet<String> out = new LinkedHashSet<>();
        for (CapturedJson capture : bodies) {
            String body = capture.body();
            if (body == null || body.isBlank()) continue;
            try {
                JsonNode root = MAPPER.readTree(body);
                if (!validResumeEnvelope(root)) continue;
                JsonNode data = Job51ResumeFields.unwrapJob51Body(root);
                if (data == null) continue;
                JsonNode arr = data.isArray() ? data : PlatformWebReadUtils.firstArray(data,
                        "attachmentList", "attachments", "attachList", "attachResumes", "resumes", "list", "items");
                if (arr == null) continue;
                for (JsonNode item : arr) {
                    if (item == null || !item.isObject()) continue;
                    String fn = PlatformWebReadUtils.firstText(item, "fileName", "attachName", "attachmentName", "resumeFileName");
                    if (fn != null && fn.matches("(?i).*\\.(pdf|docx?)$")) {
                        out.add(fn);
                    }
                }
            } catch (Exception ignored) {}
        }
        return new ArrayList<>(out);
    }

    private static String buildPeriod(JsonNode block) {
        String start = PlatformWebReadUtils.firstText(block, "startTimeString", "startDate", "beginDate", "startTime", "dateFrom", "timefrom");
        String end = PlatformWebReadUtils.firstText(block, "endTimeString", "endDate", "endTime", "dateTo", "timeto");
        return PlatformWebReadUtils.formatResumePeriod(start, end);
    }

    private static boolean isVerify(Page page) {
        String url = PlatformWebReadUtils.safePageUrl(page);
        if (PlatformWebReadUtils.isCommonVerificationUrl(url)) return true;
        try {
            return page.locator("p.waf-nc-title:visible, #nc_1_n1z:visible, .nc-container:visible, iframe[src*='captcha']:visible").count() > 0;
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isLogin(Page page) {
        String url = PlatformWebReadUtils.safePageUrl(page);
        if (url.isBlank()) return false;
        try {
            URI uri = URI.create(url);
            String host = uri.getHost() != null ? uri.getHost().toLowerCase(Locale.ROOT) : "";
            String path = uri.getPath() != null ? uri.getPath().toLowerCase(Locale.ROOT) : "";
            return "login.51job.com".equals(host) || "passport.51job.com".equals(host)
                    || path.contains("/login") || path.contains("/signin");
        } catch (Exception e) {
            return false;
        }
    }
}
