package com.zeqi.worker.boss;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;
import com.zeqi.application.scoring.dto.PlatformResumeModels;
import com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformResumeProvider;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.manager.PlaywrightManager;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * Boss 直聘「在线简历」只读同步实现：
 * 1. 全程使用 PlaywrightManager.callWithReadOnlyTab 短生命周期只读标签页访问 /web/geek/resume，零写操作；
 * 2. 网络 JSON 响应抓包优先 + 同源只读接口兜底 + 页面 DOM 结构化抽取兜底；
 * 3. 命中登录失效或安全验证立即优雅停止并记录风控冷却，保护账号安全；
 * 4. 返回原始在线简历文本，交由 UserResumeService 统一做本地 ResumeSanitizer 脱敏后再落库或发往 AI。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class BossPlatformResumeProvider implements PlatformResumeProvider {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final String BOSS_RESUME_URL = "https://www.zhipin.com/web/geek/resume";
    private static final int MIN_USABLE_RESUME_CHARS = 30;

    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private PlatformRiskCooldown platformRiskCooldown;

    @Override
    public boolean supportsResumeSync(String platform) {
        return ScoringModels.PLATFORM_BOSS.equals(ScoringModels.normalizePlatform(platform));
    }

    @Override
    public PlatformResumeFetchResult fetchOnlineResume(String platform) {
        if (playwrightManager == null) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_BOSS,
                    PlatformResumeModels.STATUS_ERROR, "浏览器管理器未就绪");
        }
        if (!playwrightManager.isLoggedIn("boss") && !playwrightManager.hasSavedSession("boss")) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_BOSS,
                    PlatformResumeModels.STATUS_NOT_LOGGED_IN, "请先登录 Boss 直聘后再同步在线简历");
        }
        try {
            return playwrightManager.callWithReadOnlyTab("boss", this::fetchBossOnlineResumeInTab);
        } catch (Exception e) {
            log.warn("Boss 只读同步在线简历失败: {}", e.getMessage());
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_BOSS,
                    PlatformResumeModels.STATUS_ERROR, "读取 Boss 在线简历失败，请确认登录状态后重试");
        }
    }

    private PlatformResumeFetchResult fetchBossOnlineResumeInTab(Page page) {
        List<String> capturedResumeBodies = new CopyOnWriteArrayList<>();
        List<String> capturedAttachmentBodies = new CopyOnWriteArrayList<>();

        // 只在请求完成后读取正文，避免等待尚未结束的响应占用共享浏览器线程。
        page.onRequestFinished(request -> {
            try {
                Response resp = request.response();
                if (resp == null || resp.status() != 200) return;
                String url = resp.url();
                if (url == null) return;
                String lower = url.toLowerCase(Locale.ROOT);
                if (isAttachmentCandidateUrl(lower)) {
                    String body = resp.text();
                    if (body != null && body.startsWith("{")) {
                        capturedAttachmentBodies.add(body);
                    }
                } else if (isResumeCandidateUrl(lower)) {
                    String body = resp.text();
                    if (body != null && body.startsWith("{")) {
                        capturedResumeBodies.add(body);
                    }
                }
            } catch (Exception ignored) {}
        });

        page.navigate(BOSS_RESUME_URL, new Page.NavigateOptions()
                .setTimeout(25_000)
                .setWaitUntil(WaitUntilState.DOMCONTENTLOADED));

        waitUntil(page, () -> !capturedResumeBodies.isEmpty()
                || isBossSecurityVerify(page)
                || isBossLoginPage(page)
                || hasResumeDom(page), 8_000);

        if (isBossSecurityVerify(page)) {
            return recordBossResumeRiskPause(page);
        }
        if (isBossLoginPage(page)) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_BOSS,
                    PlatformResumeModels.STATUS_NOT_LOGGED_IN, "Boss 直聘登录态已失效，请重新登录");
        }

        // 1. 优先解析网络抓包中的结构化在线简历 JSON
        ParsedBossResume parsed = pickBestParsedResume(capturedResumeBodies);
        if (parsed == null) {
            List<String> directBodies = fetchCandidateJsonInPage(page, List.of(
                    "/wapi/zpgeek/resume/geek/detail.json",
                    "/wapi/zpgeek/resume/detail.json",
                    "/wapi/zpgeek/pc/resume/detail.json",
                    "/wapi/zpgeek/resume/baseinfo.json"
            ));
            parsed = pickBestParsedResume(directBodies);
        }

        // 探测附件简历名称（仅作提示，不强制下载 PDF，避免触发风控）
        LinkedHashSet<String> attachmentNames = new LinkedHashSet<>();
        if (parsed != null && parsed.attachments() != null) {
            attachmentNames.addAll(parsed.attachments());
        }
        for (String attBody : capturedAttachmentBodies) {
            attachmentNames.addAll(parseAttachmentNames(attBody));
        }
        if (attachmentNames.isEmpty()) {
            List<String> attBodies = fetchCandidateJsonInPage(page, List.of(
                    "/wapi/zpgeek/resume/attachment/list.json",
                    "/wapi/zpgeek/attachment/list.json"
            ));
            for (String attBody : attBodies) {
                attachmentNames.addAll(parseAttachmentNames(attBody));
            }
        }
        attachmentNames.addAll(extractAttachmentNamesFromDom(page));

        if (isBossSecurityVerify(page)) {
            return recordBossResumeRiskPause(page);
        }
        if (isBossLoginPage(page)) {
            return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_BOSS,
                    PlatformResumeModels.STATUS_NOT_LOGGED_IN, "Boss 直聘登录态已失效，请重新登录");
        }

        String markdown = parsed != null ? parsed.markdown() : null;
        if (markdown == null || countEffectiveChars(markdown) < MIN_USABLE_RESUME_CHARS) {
            // 2. DOM 兜底抽取（应对接口改名或 SSR 渲染）
            String domText = extractResumeTextFromDom(page);
            if (domText != null && countEffectiveChars(domText) >= MIN_USABLE_RESUME_CHARS) {
                markdown = domText;
            }
        }

        if (markdown == null || countEffectiveChars(markdown) < MIN_USABLE_RESUME_CHARS) {
            String hint = attachmentNames.isEmpty()
                    ? "未在 Boss 直聘读取到完整的在线简历内容，请先完善 Boss 在线简历或直接拖入本地 PDF / Word 简历"
                    : "Boss 在线简历正文较空（检测到 " + attachmentNames.size() + " 份平台附件），建议直接上传本地 PDF / Word 简历原件";
            return new PlatformResumeFetchResult(
                    ScoringModels.PLATFORM_BOSS,
                    PlatformResumeModels.STATUS_EMPTY,
                    hint,
                    "Boss直聘在线简历",
                    null,
                    PlatformResumeModels.SOURCE_ONLINE_RESUME,
                    new ArrayList<>(attachmentNames)
            );
        }

        String title = parsed != null && parsed.title() != null && !parsed.title().isBlank()
                ? parsed.title()
                : "Boss直聘在线简历";
        log.info("Boss 在线简历只读同步成功：title={}, chars={}, attachments={}",
                title, markdown.length(), attachmentNames.size());
        return PlatformResumeFetchResult.success(
                ScoringModels.PLATFORM_BOSS,
                "已从 Boss 直聘同步在线简历",
                title,
                markdown,
                new ArrayList<>(attachmentNames)
        );
    }

    // ==================== 静态解析方法（便于纯单元测试覆盖） ====================

    public record ParsedBossResume(String title, String markdown, List<String> attachments) {}

    public static ParsedBossResume parseResumeJsonSnapshot(String body) {
        if (body == null || body.isBlank()) return null;
        try {
            JsonNode root = MAPPER.readTree(body);
            if (root == null || !root.isObject()) return null;
            if (root.has("code") && root.path("code").asInt(-1) != 0) return null;
            JsonNode data = root.has("zpData") ? root.path("zpData")
                    : (root.has("data") ? root.path("data") : root);
            if (data == null || !data.isObject()) return null;

            StringBuilder md = new StringBuilder();
            StringBuilder baseLines = new StringBuilder();
            JsonNode baseInfo = firstObject(data, "geekBaseInfo", "userBaseInfo", "baseInfo", "resumeBaseInfo", "geekInfo");
            if (baseInfo != null) {
                List<String> facts = new ArrayList<>();
                addFact(facts, "学历", firstText(baseInfo, "degreeCategory", "degreeName", "degree"));
                addFact(facts, "工作年限", firstText(baseInfo, "workYearsDesc", "workYearDesc", "experienceDesc", "workYears"));
                addFact(facts, "所在城市", firstText(baseInfo, "cityName", "city", "location"));
                addFact(facts, "求职状态", firstText(baseInfo, "applyStatusDesc", "jobStatusDesc"));
                if (!facts.isEmpty()) {
                    baseLines.append(String.join(" | ", facts));
                }
            }

            String advantage = firstText(data, "advantage", "userDesc", "selfEvaluation", "summary", "desc");
            if ((advantage == null || advantage.isBlank()) && baseInfo != null) {
                advantage = firstText(baseInfo, "advantage", "userDesc", "desc", "selfEvaluation");
            }
            if ((advantage == null || advantage.isBlank()) && data.has("resumeAdvantage")) {
                advantage = firstText(data.path("resumeAdvantage"), "advantage", "content", "desc");
            }

            List<String> expectLines = new ArrayList<>();
            JsonNode expects = firstArray(data, "expectPositionList", "expectList", "jobExpectList");
            if (expects != null) {
                for (JsonNode exp : expects) {
                    String pos = firstText(exp, "positionName", "expectPositionName", "name");
                    String city = firstText(exp, "cityName", "locationName", "city");
                    String salary = firstText(exp, "salaryDesc", "salary");
                    if (salary == null || salary.isBlank()) {
                        int lo = exp.path("lowSalary").asInt(0);
                        int hi = exp.path("highSalary").asInt(0);
                        if (lo > 0 && hi > 0) salary = lo + "-" + hi + "K";
                    }
                    List<String> parts = new ArrayList<>();
                    if (pos != null && !pos.isBlank()) parts.add(pos);
                    if (city != null && !city.isBlank()) parts.add(city);
                    if (salary != null && !salary.isBlank()) parts.add(salary);
                    if (!parts.isEmpty()) expectLines.add("- " + String.join(" · ", parts));
                }
            }

            List<String> skillItems = new ArrayList<>();
            JsonNode skills = firstArray(data, "skillList", "skills", "skillTags");
            if (skills != null) {
                for (JsonNode s : skills) {
                    String v = s.isTextual() ? s.asText() : firstText(s, "skillName", "name", "tagName");
                    if (v != null && !v.isBlank()) skillItems.add(v.trim());
                }
            }

            List<String> workBlocks = new ArrayList<>();
            JsonNode works = firstArray(data, "workExpList", "workExperienceList", "workList");
            if (works != null) {
                for (JsonNode w : works) {
                    String company = firstText(w, "company", "companyName", "brandName");
                    String pos = firstText(w, "positionName", "position", "title");
                    String start = firstText(w, "startDate", "startTime", "beginDate");
                    String end = firstText(w, "endDate", "endTime", "finishDate");
                    String period = formatPeriod(start, end);
                    String resp = firstText(w, "responsibility", "workDescription", "workContent", "content", "desc");
                    String perf = firstText(w, "workPerformance", "performance", "achievement");
                    if (isAllBlank(company, pos, resp, perf)) continue;
                    StringBuilder block = new StringBuilder();
                    block.append("### ").append(joinNonBlank(" · ", company, pos));
                    if (!period.isBlank()) block.append("（").append(period).append("）");
                    block.append("\n");
                    if (resp != null && !resp.isBlank()) block.append(resp.trim()).append("\n");
                    if (perf != null && !perf.isBlank()) block.append("业绩亮点：").append(perf.trim()).append("\n");
                    workBlocks.add(block.toString().trim());
                }
            }

            List<String> projectBlocks = new ArrayList<>();
            JsonNode projects = firstArray(data, "projectExpList", "projectExperienceList", "projectList");
            if (projects != null) {
                for (JsonNode p : projects) {
                    String name = firstText(p, "name", "projectName", "title");
                    String role = firstText(p, "roleName", "role", "positionName");
                    String period = formatPeriod(firstText(p, "startDate", "startTime"), firstText(p, "endDate", "endTime"));
                    String desc = firstText(p, "projectDescription", "description", "content", "desc");
                    String perf = firstText(p, "performance", "achievement", "projectPerformance");
                    if (isAllBlank(name, role, desc, perf)) continue;
                    StringBuilder block = new StringBuilder();
                    block.append("### ").append(joinNonBlank(" · ", name, role));
                    if (!period.isBlank()) block.append("（").append(period).append("）");
                    block.append("\n");
                    if (desc != null && !desc.isBlank()) block.append(desc.trim()).append("\n");
                    if (perf != null && !perf.isBlank()) block.append("项目成果：").append(perf.trim()).append("\n");
                    projectBlocks.add(block.toString().trim());
                }
            }

            List<String> eduLines = new ArrayList<>();
            JsonNode edus = firstArray(data, "eduExpList", "educationList", "eduList");
            if (edus != null) {
                for (JsonNode edu : edus) {
                    String school = firstText(edu, "school", "schoolName");
                    String major = firstText(edu, "major", "majorName");
                    String degree = firstText(edu, "degreeName", "degreeCategory", "degree");
                    String period = formatPeriod(firstText(edu, "startDate", "startYear"), firstText(edu, "endDate", "endYear"));
                    String line = joinNonBlank(" · ", school, major, degree, period);
                    if (!line.isBlank()) eduLines.add("- " + line);
                }
            }

            // 必须至少包含实质内容（优势/工作/项目/教育之一），避免把不相关的小接口 JSON 误当成简历
            boolean hasSubstantiveContent = !workBlocks.isEmpty()
                    || !projectBlocks.isEmpty()
                    || (advantage != null && countEffectiveChars(advantage) >= 20)
                    || (!eduLines.isEmpty() && (!expectLines.isEmpty() || !skillItems.isEmpty()));
            if (!hasSubstantiveContent) return null;

            md.append("# Boss直聘在线简历\n\n");
            if (!baseLines.isEmpty()) {
                md.append("## 基本信息\n").append(baseLines).append("\n\n");
            }
            if (advantage != null && !advantage.isBlank()) {
                md.append("## 个人优势\n").append(advantage.trim()).append("\n\n");
            }
            if (!expectLines.isEmpty()) {
                md.append("## 求职期望\n").append(String.join("\n", expectLines)).append("\n\n");
            }
            if (!skillItems.isEmpty()) {
                md.append("## 技能标签\n").append(String.join("、", skillItems)).append("\n\n");
            }
            if (!workBlocks.isEmpty()) {
                md.append("## 工作经历\n\n").append(String.join("\n\n", workBlocks)).append("\n\n");
            }
            if (!projectBlocks.isEmpty()) {
                md.append("## 项目经历\n\n").append(String.join("\n\n", projectBlocks)).append("\n\n");
            }
            if (!eduLines.isEmpty()) {
                md.append("## 教育经历\n").append(String.join("\n", eduLines)).append("\n");
            }

            List<String> attachments = parseAttachmentNames(body);
            return new ParsedBossResume("Boss直聘在线简历", md.toString().trim(), attachments);
        } catch (Exception e) {
            return null;
        }
    }

    public static List<String> parseAttachmentNames(String body) {
        if (body == null || body.isBlank()) return List.of();
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode data = root.has("zpData") ? root.path("zpData") : (root.has("data") ? root.path("data") : root);
            JsonNode arr = data.isArray() ? data : firstArray(data, "attachmentList", "annexList", "list", "resumeList");
            if (arr == null || !arr.isArray()) return List.of();
            LinkedHashSet<String> out = new LinkedHashSet<>();
            for (JsonNode item : arr) {
                String name = firstText(item, "origName", "fileName", "resumeName", "name", "title");
                if (name != null && !name.isBlank() && name.length() <= 120) {
                    out.add(name.trim());
                }
            }
            return new ArrayList<>(out);
        } catch (Exception e) {
            return List.of();
        }
    }

    private static ParsedBossResume pickBestParsedResume(List<String> bodies) {
        ParsedBossResume best = null;
        for (String body : bodies) {
            ParsedBossResume parsed = parseResumeJsonSnapshot(body);
            if (parsed == null) continue;
            if (best == null || parsed.markdown().length() > best.markdown().length()) {
                best = parsed;
            }
        }
        return best;
    }

    // ==================== 页面只读探测与 DOM 兜底 ====================

    private static boolean isResumeCandidateUrl(String lowerUrl) {
        return lowerUrl.contains("/wapi/zpgeek/resume")
                || lowerUrl.contains("/wapi/zpgeek/pc/resume")
                || lowerUrl.contains("/wapi/zpgeek/geek/resume");
    }

    private static boolean isAttachmentCandidateUrl(String lowerUrl) {
        return lowerUrl.contains("/attachment/list")
                || lowerUrl.contains("/annex/list");
    }

    private static boolean hasResumeDom(Page page) {
        try {
            Object hit = page.evaluate("""
                    () => Boolean(
                      document.querySelector('.resume-box, .resume-content, .resume-summary, .resume-history, .geek-resume')
                    )
                    """);
            return Boolean.TRUE.equals(hit);
        } catch (Exception e) {
            return false;
        }
    }

    private static String extractResumeTextFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const root = document.querySelector('.resume-box, .resume-content, .geek-resume, main') || document.body;
                      if (!root) return '';
                      const clone = root.cloneNode(true);
                      clone.querySelectorAll('script, style, button, .btn, .op, .edit-btn, .add-btn, .resume-right, .side-bar, nav, header, footer').forEach(el => el.remove());
                      const text = (clone.innerText || '').replace(/\\r/g, '')
                        .split('\\n')
                        .map(line => line.trim())
                        .filter(line => line && !/^(编辑|添加|删除|预览|预览简历|导出简历|上传简历|在线简历|附件简历|完善度.*)$/.test(line))
                        .join('\\n');
                      return text.slice(0, 14000);
                    }
                    """);
            if (raw instanceof String s && !s.isBlank()) {
                return "# Boss直聘在线简历\n\n" + s.trim();
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static List<String> extractAttachmentNamesFromDom(Page page) {
        try {
            Object raw = page.evaluate("""
                    () => {
                      const items = Array.from(document.querySelectorAll('.annex-list li, .attachment-list li, .resume-annex .name, [class*="annex"] [class*="name"]'));
                      return items
                        .map(el => (el.textContent || '').trim())
                        .filter(t => t && /\\.(pdf|docx?|png|jpe?g)$/i.test(t))
                        .slice(0, 5);
                    }
                    """);
            if (raw instanceof List<?> list) {
                List<String> out = new ArrayList<>();
                for (Object o : list) {
                    if (o != null && !o.toString().isBlank()) out.add(o.toString().trim());
                }
                return out;
            }
        } catch (Exception ignored) {}
        return List.of();
    }

    private static List<String> fetchCandidateJsonInPage(Page page, List<String> paths) {
        List<String> bodies = new ArrayList<>();
        for (String path : paths) {
            try {
                Object result = page.evaluate("""
                        async (url) => {
                          const controller = new AbortController();
                          const timer = setTimeout(() => controller.abort(), 6000);
                          try {
                            const res = await fetch(url, { credentials: 'include', signal: controller.signal });
                            if (!res.ok) return null;
                            return await res.text();
                          } catch (e) {
                            return null;
                          } finally {
                            clearTimeout(timer);
                          }
                        }
                        """, path);
                if (result instanceof String text && text.startsWith("{")) {
                    bodies.add(text);
                }
            } catch (Exception ignored) {}
        }
        return bodies;
    }

    private PlatformResumeFetchResult recordBossResumeRiskPause(Page page) {
        BossRiskDetector.RiskInspection risk = BossRiskDetector.inspectPage(page);
        if (platformRiskCooldown != null) {
            if (risk.accountRestricted()) {
                platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now(), risk.cooldownUntil(), risk.reason());
            } else {
                platformRiskCooldown.recordPause(ScoringModels.PLATFORM_BOSS, Instant.now());
            }
        }
        return PlatformResumeFetchResult.ofError(ScoringModels.PLATFORM_BOSS,
                PlatformResumeModels.STATUS_RISK_PAUSED,
                risk.accountRestricted() && risk.reason() != null ? risk.reason() : "读取 Boss 在线简历时触发安全验证，已暂停保护账号");
    }

    private static boolean isBossSecurityVerify(Page page) {
        try {
            String url = page.url();
            // [PIT-12] 统一经 BossRiskDetector 识别滑块与 403 账户受限页（2026-12-26 真机实证）
            if (BossRiskDetector.isBossRiskUrl(url)) {
                return true;
            }
            if (url != null && (url.contains("verify-slider") || url.contains("safe/verify") || url.contains("security"))) {
                return true;
            }
            Object hasSlider = page.evaluate("() => Boolean(document.querySelector('#nc_1_n1z, .verify-slider, .geetest_widget'))");
            return Boolean.TRUE.equals(hasSlider);
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean isBossLoginPage(Page page) {
        try {
            String url = page.url();
            if (url == null || BossRiskDetector.isBossRiskUrl(url)) return false;
            return url.contains("/web/user") || url.contains("/login");
        } catch (Exception e) {
            return false;
        }
    }

    private static void waitUntil(Page page, java.util.function.BooleanSupplier cond, long maxMs) {
        long deadline = System.currentTimeMillis() + maxMs;
        while (System.currentTimeMillis() < deadline) {
            if (cond.getAsBoolean()) return;
            try {
                page.waitForTimeout(250);
            } catch (Exception e) {
                return;
            }
        }
    }

    private static JsonNode firstObject(JsonNode parent, String... keys) {
        if (parent == null || !parent.isObject()) return null;
        for (String k : keys) {
            JsonNode n = parent.path(k);
            if (n != null && n.isObject() && !n.isEmpty()) return n;
        }
        return null;
    }

    private static JsonNode firstArray(JsonNode parent, String... keys) {
        if (parent == null || !parent.isObject()) return null;
        for (String k : keys) {
            JsonNode n = parent.path(k);
            if (n != null && n.isArray() && !n.isEmpty()) return n;
        }
        return null;
    }

    private static String firstText(JsonNode node, String... keys) {
        if (node == null || !node.isObject()) return null;
        for (String k : keys) {
            JsonNode v = node.path(k);
            if (v != null && !v.isMissingNode() && !v.isNull()) {
                String txt = v.asText("").trim();
                if (!txt.isBlank()) return txt;
            }
        }
        return null;
    }

    private static void addFact(List<String> facts, String label, String val) {
        if (val != null && !val.isBlank()) {
            facts.add(label + "：" + val.trim());
        }
    }

    private static String formatPeriod(String start, String end) {
        String s = start != null ? start.trim() : "";
        String e = end != null ? end.trim() : "";
        if (s.isBlank() && e.isBlank()) return "";
        if (s.isBlank()) return e;
        if (e.isBlank()) return s + " - 至今";
        return s + " - " + e;
    }

    private static String joinNonBlank(String sep, String... items) {
        List<String> nonBlank = new ArrayList<>();
        for (String item : items) {
            if (item != null && !item.isBlank()) nonBlank.add(item.trim());
        }
        return String.join(sep, nonBlank);
    }

    private static boolean isAllBlank(String... items) {
        for (String s : items) {
            if (s != null && !s.isBlank()) return false;
        }
        return true;
    }

    private static int countEffectiveChars(String text) {
        if (text == null) return 0;
        int n = 0;
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (!Character.isWhitespace(c) && c != '#' && c != '-' && c != '*' && c != '·') n++;
        }
        return n;
    }
}
