package com.zeqi.application.soe.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.service.*;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.soe.collector.SoeCollector.CollectedSoeItem;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.*;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.mapper.SoeJobMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 央国企公告拆岗与附件岗位表（XLSX / CSV / DOCX / PDF）按简历一键筛岗服务。
 * <p>
 * 核心原则：
 * 1. 0-Key 优先：XLSX / CSV / DOCX 表格 / 公告内嵌 HTML 表格 100% 本地原生解析 + 学历/专业大类/城市/劳务派遣硬筛；
 * 2. 可选 AI 拆岗：对无表格的长公告正文或 PDF 文本，仅在用户勾选且已配置 AI 时触发，个人简历片段外发前必经 ResumeSanitizer 脱敏；
 * 3. 防 SSRF：拉取公告详情页前严格校验公网域名与 DNS 解析结果。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SoeNoticeAttachmentService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String USER_AGENT = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    private static final Pattern HTML_TABLE_PATTERN = Pattern.compile("(?is)<table\\b[^>]*>(.*?)</table>");
    private static final Pattern HTML_TR_PATTERN = Pattern.compile("(?is)<tr\\b[^>]*>(.*?)</tr>");
    private static final Pattern HTML_CELL_PATTERN = Pattern.compile("(?is)<t[hd]\\b[^>]*>(.*?)</t[hd]>");
    private static final Pattern ATTACHMENT_LINK_PATTERN = Pattern.compile(
            "(?i)<a\\b[^>]*?href\\s*=\\s*[\"']([^\"']+\\.(?:xlsx|xls|docx|doc|pdf|csv)(?:\\?[^\"']*)?)[\"'][^>]*>",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern SCRIPT_STYLE_PATTERN = Pattern.compile("(?is)<(script|style|noscript|nav|header|footer)\\b[^>]*>.*?</\\1>");
    private static final Pattern TAG_PATTERN = Pattern.compile("(?is)<[^>]+>");
    private static final Pattern MAJOR_SPLIT = Pattern.compile("[、,，/；;及和或|\\s]+");

    /** 16 大国标常见学科/专业大类同义词簇，用于 0-Key 专业大类硬筛 */
    private static final Map<String, List<String>> MAJOR_FAMILIES = buildMajorFamilies();

    private final SoeJobMapper soeJobMapper;
    private final SoeCollectionService collectionService;

    @Autowired(required = false)
    private ResumeDocumentExtractor resumeDocumentExtractor;

    @Autowired(required = false)
    private ResumeResolutionService resumeResolutionService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private ConfigService configService;

    @Autowired(required = false)
    private AiService aiService;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(12))
            .followRedirects(HttpClient.Redirect.NEVER)
            .build();

    public record UserScreeningContext(
            String degree,
            String declaredMajor,
            String targetCity,
            List<String> skillsAndRoles,
            String resumeText,
            String resumeTitle
    ) {
        public String summaryText() {
            List<String> parts = new ArrayList<>();
            if (degree != null && !degree.isBlank()) parts.add("学历：" + degree);
            if (declaredMajor != null && !declaredMajor.isBlank()) parts.add("专业：" + declaredMajor);
            if (targetCity != null && !targetCity.isBlank()) parts.add("意向城：" + targetCity);
            if (resumeTitle != null && !resumeTitle.isBlank()) parts.add("简历：" + resumeTitle);
            if (parts.isEmpty()) return "暂未填写个人学历与专业（可在上方快捷填入后即时重筛）";
            return String.join(" · ", parts);
        }
    }

    /**
     * 上传官方附件岗位表（.xlsx / .csv / .docx / .pdf）并按当前简历/偏好一键筛岗。
     */
    public NoticeScreenResultDto screenAttachment(
            byte[] fileBytes,
            String originalFilename,
            Long noticeJobId,
            Long trackId,
            boolean useAi,
            String overrideDegree,
            String overrideMajor,
            String overrideCity
    ) throws Exception {
        if (fileBytes == null || fileBytes.length == 0) {
            throw new IllegalArgumentException("请上传官方岗位表附件（支持 .xlsx / .csv / .docx / .pdf）");
        }
        if (fileBytes.length > SoeTableImportService.MAX_UPLOAD_BYTES) {
            throw new IllegalArgumentException("附件体积不能超过 10MB");
        }
        UserScreeningContext ctx = resolveUserContext(trackId, overrideDegree, overrideMajor, overrideCity);

        SoeJobEntity parentNotice = (noticeJobId != null && soeJobMapper != null) ? soeJobMapper.selectById(noticeJobId) : null;
        String sourceTitle = parentNotice != null && parentNotice.getJobName() != null
                ? parentNotice.getJobName()
                : stripExt(originalFilename != null ? originalFilename : "官方招聘附件");
        String sourceUrl = parentNotice != null ? parentNotice.getJobUrl() : null;
        String officialDomain = parentNotice != null ? parentNotice.getOfficialDomain() : "";

        String ext = extractExt(originalFilename);
        List<ExtractedSoeRowDto> extractedRows = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        String mode = "TABLE_NATIVE";
        boolean aiUsed = false;
        boolean aiAvailable = isAiConfigured();

        if ("xlsx".equals(ext) || "csv".equals(ext) || "tsv".equals(ext)) {
            SoeTableImportService.ParsedTable parsed = SoeTableImportService.parseSpreadsheetFile(fileBytes, originalFilename);
            extractedRows.addAll(parsed.rows());
            warnings.addAll(parsed.warnings());
            mode = "TABLE_NATIVE";
        } else if ("docx".equals(ext)) {
            SoeTableImportService.ParsedTable parsed = SoeTableImportService.parseDocxTables(fileBytes, sourceTitle);
            extractedRows.addAll(parsed.rows());
            warnings.addAll(parsed.warnings());
            mode = "DOC_TABLE";
        } else if (!"pdf".equals(ext) && !"txt".equals(ext) && !"md".equals(ext)) {
            if ("xls".equals(ext) || "doc".equals(ext)) {
                throw new IllegalArgumentException("暂不支持旧版 ." + ext + " 二进制格式，请在 Excel / WPS 中「另存为 .xlsx 或 .docx」后再上传");
            }
            throw new IllegalArgumentException("暂不支持 ." + ext + " 格式，请上传 .xlsx、.csv、.docx 或 .pdf 附件");
        }

        if (extractedRows.isEmpty() && Set.of("docx", "pdf", "txt", "md").contains(ext)) {
            String plain = extractDocumentTextViaTemp(fileBytes, originalFilename);
            aiUsed = extractTextRows(extractedRows, warnings, sourceTitle, plain, useAi && aiAvailable);
            mode = aiUsed ? "AI_STRUCTURED" : "TEXT_FALLBACK";
            if (extractedRows.isEmpty()) {
                warnings.add(plain.isBlank() ? "未能从文档中提取到可用文字，请尝试官方 Excel/Word 表格附件。"
                        : "暂未识别出标准岗位行，请尝试官方表格附件"
                                + (aiAvailable && !useAi ? "，或启用 AI 辅助拆岗。" : "。"));
            }
        }

        List<ExtractedSoeRowDto> screened = screenRowsAgainstProfile(extractedRows, ctx);
        return buildScreenResult(sourceTitle, sourceUrl, officialDomain, mode, aiUsed, aiAvailable, ctx, List.of(), warnings, screened);
    }

    /**
     * 拉取已有公告（NOTICE）的公开详情页 HTML，提取内嵌岗位表格与附件链接并按简历筛岗。
     */
    public NoticeScreenResultDto extractFromNoticeJob(
            Long jobId,
            Long trackId,
            boolean useAi,
            String overrideDegree,
            String overrideMajor,
            String overrideCity
    ) throws Exception {
        if (soeJobMapper == null || jobId == null) {
            throw new IllegalArgumentException("公告 ID 不能为空");
        }
        SoeJobEntity notice = soeJobMapper.selectById(jobId);
        if (notice == null) {
            throw new IllegalArgumentException("未找到该招聘公告记录");
        }
        UserScreeningContext ctx = resolveUserContext(trackId, overrideDegree, overrideMajor, overrideCity);
        String url = notice.getJobUrl();
        URI uri = SoeSourceValidator.validatePublicHttpUrl(url, false);

        HttpRequest req = HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(15))
                .header("User-Agent", USER_AGENT)
                .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
                .GET()
                .build();
        HttpResponse<String> resp = SoeSourceValidator.sendPublic(httpClient, req);
        if (resp.statusCode() != 200) {
            throw new IllegalStateException("公告原网页返回 HTTP " + resp.statusCode() + "，请直接点击「前往官网」下载附件后拖入本面板筛岗");
        }

        String html = resp.body() != null ? resp.body() : "";
        List<String> attachments = extractAttachmentLinks(html, resp.uri());
        List<ExtractedSoeRowDto> rows = new ArrayList<>();
        List<String> warnings = new ArrayList<>();
        String mode = "TABLE_NATIVE";
        boolean aiUsed = false;
        boolean aiAvailable = isAiConfigured();

        // 1. 优先 0-Key 提取公告正文中内嵌的 HTML <table> 岗位表
        List<List<List<String>>> htmlTables = parseHtmlTables(html);
        for (List<List<String>> grid : htmlTables) {
            if (grid.size() < 2) continue;
            SoeTableImportService.ParsedTable pt = SoeTableImportService.mapGridToRows(grid, notice.getCompanyName());
            rows.addAll(pt.rows());
        }

        // 2. 若无内嵌表格且用户开启 AI，清洗正文后调用 AI 拆岗
        if (rows.isEmpty()) {
            String plainText = cleanHtmlToText(html);
            aiUsed = extractTextRows(rows, warnings, notice.getJobName(), plainText,
                    useAi && aiAvailable && plainText.length() >= 40);
            mode = aiUsed ? "AI_STRUCTURED" : "TEXT_FALLBACK";
            if (rows.isEmpty()) {
                if (!attachments.isEmpty()) {
                    warnings.add("公告正文中未发现直接排版的岗位表格，但检测到 " + attachments.size()
                            + " 个官方附件链接。请下载附件（.xlsx / .docx）后直接拖入下方区域，0-Key 秒筛全部岗位！");
                } else {
                    warnings.add("公告正文未包含结构化岗位表。"
                            + (aiAvailable ? "可勾选「启用 AI 拆岗」提取文字中的招聘岗位，或直接前往官网下载附件表格。" : "请前往官网查看详情或下载附件表格拖入筛岗。"));
                }
            }
        }

        // 补齐空链接为原公告链接
        for (int i = 0; i < rows.size(); i++) {
            rows.get(i).setRowIndex(i + 1);
            if (rows.get(i).getJobUrl() == null || rows.get(i).getJobUrl().isBlank()) {
                rows.get(i).setJobUrl(url);
            }
        }

        List<ExtractedSoeRowDto> screened = screenRowsAgainstProfile(rows, ctx);
        return buildScreenResult(
                notice.getJobName(), url, notice.getOfficialDomain(),
                mode, aiUsed, aiAvailable, ctx, attachments, warnings, screened
        );
    }

    /**
     * 一键将用户勾选的合格岗位导入 soe_data 并触发 0-Key 规则评分。
     */
    public TableImportResultDto importSelectedRows(NoticeImportSelectedRequest request) {
        if (request == null || request.getRows() == null || request.getRows().isEmpty()) {
            throw new IllegalArgumentException("请至少勾选 1 个需要导入的岗位");
        }
        String label = (request.getSourceTitle() != null && !request.getSourceTitle().isBlank())
                ? request.getSourceTitle().trim() : "公告附件拆岗";

        List<CollectedSoeItem> items = new ArrayList<>();
        List<String> samples = new ArrayList<>();
        int skipped = 0;
        for (ExtractedSoeRowDto row : request.getRows()) {
            CollectedSoeItem item = SoeTableImportService.toCollectedItem(
                    row, label, request.getSourceUrl(), request.getOfficialDomain(), SoeModels.ENGINE_FILE_IMPORT);
            if (item == null) {
                skipped++;
                continue;
            }
            items.add(item);
            if (samples.size() < 5) {
                samples.add(item.getCompanyName() + " · " + item.getJobName());
            }
        }

        int newCount = 0;
        int updatedCount = 0;
        if (!items.isEmpty() && collectionService != null) {
            SoeCollectionService.UpsertOutcome outcome = collectionService.importJobs(items);
            newCount = outcome.newIds().size();
            updatedCount = Math.max(0, items.size() - newCount);
        }

        return TableImportResultDto.builder()
                .sourceName(label)
                .totalRows(request.getRows().size())
                .importedNewCount(newCount)
                .updatedExistingCount(updatedCount)
                .skippedRowCount(skipped)
                .sampleTitles(samples)
                .build();
    }

    // ==================== 0-Key 简历与条件硬筛引擎 ====================

    public static List<ExtractedSoeRowDto> screenRowsAgainstProfile(
            List<ExtractedSoeRowDto> rows,
            UserScreeningContext ctx
    ) {
        if (rows == null || rows.isEmpty()) return List.of();
        String userDegree = ctx != null ? safe(ctx.degree()) : "";
        String userMajor = ctx != null ? safe(ctx.declaredMajor()) : "";
        String targetCity = ctx != null ? safe(ctx.targetCity()) : "";
        String userHaystack = buildUserKnowledgeHaystack(ctx);
        Set<String> userFamilies = detectMajorFamilies(userMajor + " " + userHaystack);

        List<ExtractedSoeRowDto> out = new ArrayList<>(rows.size());
        for (ExtractedSoeRowDto row : rows) {
            List<String> matchReasons = new ArrayList<>();
            List<String> mismatchReasons = new ArrayList<>();
            int score = 60;
            boolean hardFail = false;
            boolean uncertain = false;

            // 1. 学历门槛核查（若结构化留空或标“不限”，同步核查岗位名与备注中的明确硬门槛；有效学历单独透出不覆写原值）
            String jobDeg = PreScreenScoringService.resolveEffectiveDegree(
                    row.getDegree(), row.getJobName(), row.getNotes(), SoeModels.ENTRY_JOB);
            row.setEffectiveDegree(jobDeg.isBlank() ? null : jobDeg);
            if (jobDeg.isBlank() || jobDeg.contains("不限")) {
                matchReasons.add("学历不限");
                score += 6;
            } else if (!userDegree.isBlank()) {
                int gap = PreScreenScoringService.compareJobDegreeToUserDegree(jobDeg, userDegree);
                if (gap > 0) {
                    hardFail = true;
                    mismatchReasons.add("学历门槛高于本人（要求 " + jobDeg + "）");
                    score -= 35;
                } else {
                    matchReasons.add("学历符合（" + jobDeg + "）");
                    score += 12;
                }
            } else {
                uncertain = true;
                matchReasons.add("要求学历：" + jobDeg + "（待核对本人学历）");
            }

            // 2. 专业大类核查（自动放行「不限」）
            String jobMajor = safe(row.getMajorRequirements());
            if (jobMajor.isBlank() || jobMajor.contains("不限")) {
                matchReasons.add("专业不限");
                score += 12;
            } else if (!userMajor.isBlank() || !userHaystack.isBlank()) {
                String hit = matchJobMajor(jobMajor, userMajor, userHaystack, userFamilies);
                if (hit != null) {
                    matchReasons.add("专业命中（" + hit + "）");
                    score += 18;
                } else if (!userMajor.isBlank()) {
                    hardFail = true;
                    mismatchReasons.add("专业不匹配（要求：" + truncate(jobMajor, 26) + "）");
                    score -= 32;
                } else {
                    uncertain = true;
                    mismatchReasons.add("简历未显式命中要求专业（" + truncate(jobMajor, 24) + "）");
                    score -= 10;
                }
            } else {
                uncertain = true;
                matchReasons.add("要求专业：" + truncate(jobMajor, 24) + "（待核对）");
            }

            // 3. 城市匹配（软信号加分/提醒；意向为「全国/不限」时跳过跨城提醒）
            String jobLoc = safe(row.getLocation());
            if (!targetCity.isBlank() && !SoeCityCodes.isNationwide(targetCity) && !jobLoc.isBlank()) {
                String normTarget = normalizeCityName(targetCity);
                if (jobLoc.contains(normTarget) || jobLoc.contains("全国") || jobLoc.contains("多地")) {
                    matchReasons.add("地点命中（" + jobLoc + "）");
                    score += 10;
                } else {
                    mismatchReasons.add("工作地为 " + truncate(jobLoc, 16) + "（非意向城）");
                    score -= 8;
                }
            }

            // 4. 风险标签检查
            List<String> flags = row.getRiskFlags() != null && !row.getRiskFlags().isEmpty()
                    ? row.getRiskFlags()
                    : SoeRiskTagDetector.detect(row.getJobName(), row.getNotes(), null);
            row.setRiskFlags(flags);
            if (!flags.isEmpty()) {
                mismatchReasons.add("用工警示：" + String.join("/", flags));
                score -= 12;
            }

            String eligibility;
            if (hardFail) {
                eligibility = SoeModels.ELIGIBILITY_INELIGIBLE;
            } else if (uncertain) {
                eligibility = SoeModels.ELIGIBILITY_MAYBE;
            } else {
                eligibility = SoeModels.ELIGIBILITY_ELIGIBLE;
            }

            row.setEligibility(eligibility);
            row.setMatchScore(Math.max(5, Math.min(100, score)));
            row.setMatchReasons(matchReasons);
            row.setMismatchReasons(mismatchReasons);
            out.add(row);
        }

        // 排序：ELIGIBLE -> MAYBE -> INELIGIBLE，同类内按 matchScore 降序
        out.sort(Comparator
                .comparingInt((ExtractedSoeRowDto r) -> eligibilityOrder(r.getEligibility()))
                .thenComparing(Comparator.comparingInt(ExtractedSoeRowDto::getMatchScore).reversed())
                .thenComparingInt(ExtractedSoeRowDto::getRowIndex));
        return out;
    }

    private static String matchJobMajor(String jobMajor, String userMajor, String userHaystack, Set<String> userFamilies) {
        String lowerUser = (userMajor + " " + userHaystack).toLowerCase(Locale.ROOT);
        String[] tokens = MAJOR_SPLIT.split(jobMajor);
        for (String rawToken : tokens) {
            String token = rawToken.trim();
            if (token.length() < 2) continue;
            if (token.contains("不限")) return "专业不限";
            String stem = stripMajorSuffix(token);
            if (stem.length() >= 2 && lowerUser.contains(stem.toLowerCase(Locale.ROOT))) {
                return token;
            }
            if (!userMajor.isBlank()) {
                String userStem = stripMajorSuffix(userMajor);
                if (userStem.length() >= 2 && token.toLowerCase(Locale.ROOT).contains(userStem.toLowerCase(Locale.ROOT))) {
                    return token;
                }
            }
        }
        // 大类同义词簇匹配（如「软件工程」命中「计算机类」）
        Set<String> jobFamilies = detectMajorFamilies(jobMajor);
        for (String jf : jobFamilies) {
            if (userFamilies.contains(jf)) {
                return jf;
            }
        }
        return null;
    }

    private static Set<String> detectMajorFamilies(String text) {
        if (text == null || text.isBlank()) return Set.of();
        String lower = text.toLowerCase(Locale.ROOT);
        Set<String> hit = new LinkedHashSet<>();
        for (Map.Entry<String, List<String>> entry : MAJOR_FAMILIES.entrySet()) {
            for (String kw : entry.getValue()) {
                if (lower.contains(kw.toLowerCase(Locale.ROOT))) {
                    hit.add(entry.getKey());
                    break;
                }
            }
        }
        return hit;
    }

    private static String stripMajorSuffix(String token) {
        String s = token.replaceAll("(相关专业|及相关专业|等相关专业|专业|大类|类|方向|及相近)$", "").trim();
        return s.length() >= 2 ? s : token;
    }

    // ==================== 可选 AI 结构化拆岗（严格脱敏 + 零编造） ====================

    private boolean extractTextRows(List<ExtractedSoeRowDto> rows, List<String> warnings,
                                    String title, String text, boolean tryAi) {
        if (text.isBlank()) return false;
        if (tryAi) {
            rows.addAll(extractPositionsWithAi(title, text));
            if (!rows.isEmpty()) return true;
            warnings.add("AI 未返回可用岗位，已尝试本地提取。");
        }
        rows.addAll(extractHeuristicRowsFromText(text, title));
        return false;
    }

    private List<ExtractedSoeRowDto> extractPositionsWithAi(String title, String rawText) {
        if (aiService == null || rawText == null || rawText.isBlank()) return List.of();
        // 外发前同样走本地隐私脱敏清洗（防公告中混有个人联系电话/身份证等）
        String safeText = ResumeSanitizer.sanitize(rawText);
        if (safeText.length() > 12000) {
            safeText = safeText.substring(0, 12000);
        }
        String systemPrompt = """
                你是严谨的央国企招聘公告结构化提取助手。
                请从用户提供的公开招聘公告文本中提取具体招聘岗位列表，严格输出合法 JSON 对象：
                {"positions":[{"companyName":"","jobName":"","positionCode":"","location":"","degree":"","majorRequirements":"","experience":"","salary":"","headCount":"","deadlineText":"","recruitmentType":"CAMPUS|SOCIAL|INTERN|GENERAL","notes":""}]}
                硬性规则：
                1. 严禁编造公告中未提及的岗位代码、薪资、人数、专业或截止日期，未提及的字段必须留空字符串 ""；
                2. 最多提取 60 个岗位；若公告中仅写综合招聘无细分岗位，则提取 1 条汇总岗位；
                3. 仅输出 JSON，不要包含 Markdown 代码块之外的多余解释。
                """;
        String userPrompt = ResumeSanitizer.sanitize("【公告标题】" + safe(title) + "\n\n【公告正文】\n" + safeText);
        try {
            AiService.AiChatResult res = aiService.sendChatCompletion(systemPrompt, userPrompt, true, 60);
            if (res == null || res.content() == null || res.content().isBlank()) return List.of();
            return parseAiPositionsJson(res.content(), title);
        } catch (Exception e) {
            log.warn("AI 拆岗调用失败，回退本地结果: {}", e.getMessage());
            return List.of();
        }
    }

    static List<ExtractedSoeRowDto> parseAiPositionsJson(String content, String fallbackCompany) {
        try {
            String cleaned = content.trim();
            int firstBrace = cleaned.indexOf('{');
            int lastBrace = cleaned.lastIndexOf('}');
            if (firstBrace >= 0 && lastBrace > firstBrace) {
                cleaned = cleaned.substring(firstBrace, lastBrace + 1);
            }
            JsonNode root = MAPPER.readTree(cleaned);
            JsonNode arr = root.path("positions");
            if (!arr.isArray()) return List.of();
            List<ExtractedSoeRowDto> out = new ArrayList<>();
            int idx = 0;
            for (JsonNode n : arr) {
                String jobName = textOrNull(n, "jobName");
                if (jobName == null) continue;
                String company = textOrNull(n, "companyName");
                String notes = textOrNull(n, "notes");
                String rec = textOrNull(n, "recruitmentType");
                idx++;
                out.add(ExtractedSoeRowDto.builder()
                        .rowIndex(idx)
                        .positionCode(textOrNull(n, "positionCode"))
                        .companyName(company != null ? company : fallbackCompany)
                        .jobName(jobName)
                        .location(textOrNull(n, "location"))
                        .degree(textOrNull(n, "degree"))
                        .majorRequirements(textOrNull(n, "majorRequirements"))
                        .experience(textOrNull(n, "experience"))
                        .salary(textOrNull(n, "salary"))
                        .headCount(textOrNull(n, "headCount"))
                        .deadlineText(textOrNull(n, "deadlineText"))
                        .recruitmentType(SoeTableImportService.inferRecruitType(rec, jobName, notes))
                        .notes(notes)
                        .riskFlags(SoeRiskTagDetector.detect(jobName, notes, null))
                        .build());
            }
            return out;
        } catch (Exception e) {
            return List.of();
        }
    }

    // ==================== HTML 表格 & 附件链接提取 ====================

    public static List<List<List<String>>> parseHtmlTables(String html) {
        List<List<List<String>>> tables = new ArrayList<>();
        if (html == null || html.isBlank()) return tables;
        Matcher tm = HTML_TABLE_PATTERN.matcher(html);
        while (tm.find()) {
            String tableBody = tm.group(1);
            List<List<String>> grid = new ArrayList<>();
            Matcher trm = HTML_TR_PATTERN.matcher(tableBody);
            while (trm.find()) {
                List<String> cells = new ArrayList<>();
                Matcher cm = HTML_CELL_PATTERN.matcher(trm.group(1));
                while (cm.find()) {
                    cells.add(cleanHtmlToText(cm.group(1)));
                }
                if (cells.stream().anyMatch(s -> !s.isBlank())) {
                    grid.add(cells);
                }
            }
            if (grid.size() >= 2) {
                tables.add(grid);
            }
        }
        return tables;
    }

    public static List<String> extractAttachmentLinks(String html, URI baseUri) {
        LinkedHashSet<String> links = new LinkedHashSet<>();
        if (html == null || html.isBlank()) return List.of();
        Matcher m = ATTACHMENT_LINK_PATTERN.matcher(html);
        while (m.find() && links.size() < 12) {
            try {
                URI resolved = baseUri.resolve(m.group(1).trim());
                String s = resolved.toString();
                if (s.startsWith("http://") || s.startsWith("https://")) {
                    links.add(s);
                }
            } catch (Exception ignored) {}
        }
        return new ArrayList<>(links);
    }

    private String extractDocumentTextViaTemp(byte[] bytes, String filename) throws Exception {
        if (resumeDocumentExtractor == null) return "";
        String ext = extractExt(filename);
        Path tmp = Files.createTempFile("zeqi-soe-attach-", ext.isEmpty() ? ".tmp" : "." + ext);
        try {
            Files.write(tmp, bytes);
            ResumeDocumentExtractor.ExtractionResult res = resumeDocumentExtractor.validateAndExtract(tmp, filename);
            return res != null && res.rawText() != null ? res.rawText() : "";
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static List<ExtractedSoeRowDto> extractHeuristicRowsFromText(String plain, String sourceTitle) {
        // 针对按制表符或竖线分隔的文本行做轻量 0-Key 解析
        List<List<String>> grid = new ArrayList<>();
        for (String line : plain.split("\\r?\\n")) {
            String trimmed = line.trim();
            if (trimmed.isEmpty()) continue;
            String[] parts = trimmed.contains("\t") ? trimmed.split("\\t+")
                    : (trimmed.contains("|") ? trimmed.split("\\|") : trimmed.split("\\s{2,}"));
            if (parts.length >= 3) {
                List<String> row = new ArrayList<>();
                for (String p : parts) row.add(p.trim());
                grid.add(row);
            }
        }
        if (grid.size() < 2) return List.of();
        return SoeTableImportService.mapGridToRows(grid, sourceTitle).rows();
    }

    private UserScreeningContext resolveUserContext(Long trackId, String overrideDegree, String overrideMajor, String overrideCity) {
        if (trackId != null && (jobTrackService == null || jobTrackService.getTrackEntityById(trackId) == null)) {
            throw new IllegalArgumentException("当前求职方向已不存在，请重新选择后筛岗");
        }
        PreferenceProfileDto prof = trackId != null ? jobTrackService.getProfileForTrack(trackId)
                : (preferenceProfileService != null ? preferenceProfileService.getOrCreateActiveProfile() : null);
        String degree = firstNonBlank(overrideDegree, prof != null ? prof.getUserDegree() : null);
        String targetCity = firstNonBlank(overrideCity, prof != null ? prof.getHomeCity() : null);
        List<String> skills = new ArrayList<>();
        if (prof != null) {
            if (prof.getTargetRoles() != null) skills.addAll(prof.getTargetRoles());
            if (prof.getCoreSkills() != null) skills.addAll(prof.getCoreSkills());
            if (prof.getBonusSkills() != null) skills.addAll(prof.getBonusSkills());
        }
        String resumeText = "";
        String resumeTitle = null;
        if (resumeResolutionService != null) {
            try {
                ResumeResolutionService.ResolvedResumeSnapshot snap = resumeResolutionService.resolve(
                        ResumeResolutionService.ResumeContext.forJobAndTrack(ScoringModels.PLATFORM_SOE, null, trackId, null, null));
                if (snap != null) {
                    resumeText = safe(snap.sanitizedResumeText());
                    resumeTitle = snap.title();
                }
            } catch (Exception e) {
                log.debug("解析央国企筛岗简历快照回退空文本: {}", e.getMessage());
            }
        }
        String major = firstNonBlank(overrideMajor, inferMajorFromResumeText(resumeText));
        return new UserScreeningContext(degree, major, targetCity, skills, resumeText, resumeTitle);
    }

    static String inferMajorFromResumeText(String resumeText) {
        if (resumeText == null || resumeText.isBlank()) return null;
        Matcher m = Pattern.compile("(?:专业|所学专业|主修)[：:\\s]*([\\u4e00-\\u9fa5A-Za-z0-9（()）]{2,18})").matcher(resumeText);
        if (m.find()) {
            return m.group(1).trim();
        }
        return null;
    }

    private NoticeScreenResultDto buildScreenResult(
            String title,
            String url,
            String domain,
            String mode,
            boolean aiUsed,
            boolean aiAvailable,
            UserScreeningContext ctx,
            List<String> attachments,
            List<String> warnings,
            List<ExtractedSoeRowDto> screened
    ) {
        int eligible = 0, maybe = 0, ineligible = 0;
        for (ExtractedSoeRowDto r : screened) {
            if (SoeModels.ELIGIBILITY_ELIGIBLE.equals(r.getEligibility())) eligible++;
            else if (SoeModels.ELIGIBILITY_MAYBE.equals(r.getEligibility())) maybe++;
            else ineligible++;
        }
        return NoticeScreenResultDto.builder()
                .sourceTitle(title)
                .sourceUrl(url)
                .officialDomain(domain)
                .extractionMode(mode)
                .aiUsed(aiUsed)
                .aiAvailable(aiAvailable)
                .totalCount(screened.size())
                .eligibleCount(eligible)
                .maybeCount(maybe)
                .ineligibleCount(ineligible)
                .userProfileSummary(ctx != null ? ctx.summaryText() : "")
                .attachmentLinks(attachments)
                .warnings(warnings)
                .rows(screened)
                .build();
    }

    private boolean isAiConfigured() {
        if (configService == null || aiService == null) return false;
        String baseUrl = configService.getConfigValue("BASE_URL");
        String apiKey = configService.getConfigValue("API_KEY");
        String model = configService.getConfigValue("MODEL");
        return baseUrl != null && !baseUrl.isBlank() && apiKey != null && !apiKey.isBlank() && model != null && !model.isBlank();
    }

    private static String buildUserKnowledgeHaystack(UserScreeningContext ctx) {
        if (ctx == null) return "";
        StringBuilder sb = new StringBuilder();
        if (ctx.skillsAndRoles() != null) sb.append(String.join(" ", ctx.skillsAndRoles())).append(' ');
        if (ctx.resumeText() != null) sb.append(ctx.resumeText());
        return sb.toString();
    }

    private static int eligibilityOrder(String e) {
        if (SoeModels.ELIGIBILITY_ELIGIBLE.equals(e)) return 0;
        if (SoeModels.ELIGIBILITY_MAYBE.equals(e)) return 1;
        return 2;
    }

    private static String normalizeCityName(String city) {
        return city.trim().replaceAll("(市|自治区|省|壮族自治区)$", "");
    }

    private static String cleanHtmlToText(String html) {
        if (html == null || html.isBlank()) return "";
        String noScript = SCRIPT_STYLE_PATTERN.matcher(html).replaceAll(" ");
        String stripped = TAG_PATTERN.matcher(noScript).replaceAll(" ");
        return stripped.replace("&nbsp;", " ")
                .replace("&amp;", "&")
                .replace("&lt;", "<")
                .replace("&gt;", ">")
                .replace("&quot;", "\"")
                .replaceAll("\\s{2,}", " ")
                .trim();
    }

    private static Map<String, List<String>> buildMajorFamilies() {
        Map<String, List<String>> m = new LinkedHashMap<>();
        m.put("计算机类", List.of("计算机", "软件工程", "网络工程", "信息安全", "物联网", "人工智能", "数据科学", "大数据", "网安", "java", "python"));
        m.put("电子信息类", List.of("电子信息", "通信工程", "电子科学", "微电子", "光电", "集成电路", "信号处理", "嵌入式"));
        m.put("电气能源类", List.of("电气工程", "电力系统", "高电压", "继电保护", "新能源", "能源动力", "热能", "核工程", "发电", "输配电"));
        m.put("机械自动化类", List.of("机械", "自动化", "机电", "测控", "仪器", "车辆工程", "工业工程", "智能制造", "机器人"));
        m.put("土木水利建筑类", List.of("土木", "建筑", "水利", "水电", "给排水", "工程管理", "工程造价", "道路桥梁", "测绘", "岩土", "暖通", "城乡规划"));
        m.put("经济金融类", List.of("经济学", "金融学", "金融工程", "国际经济", "贸易", "财政学", "税收", "投资学", "保险学", "信用管理"));
        m.put("财会审计类", List.of("会计", "财务管理", "审计", "资产评估", "cpa", "税务"));
        m.put("法学类", List.of("法学", "法律", "知识产权", "民商法", "经济法", "刑法", "行政法", "法务"));
        m.put("管理类", List.of("工商管理", "行政管理", "人力资源", "市场营销", "物流管理", "供应链", "公共管理", "信息管理", "电子商务", "企业管理"));
        m.put("中文新闻传播类", List.of("汉语言", "中文", "新闻", "传播", "广告", "编辑出版", "广播电视", "文秘", "公关", "马克思主义", "思想政治"));
        m.put("化工材料类", List.of("化学", "化工", "材料", "高分子", "冶金", "制药", "石油工程", "油气储运", "地质", "矿业"));
        m.put("交通运输类", List.of("交通运输", "交通工程", "铁道", "航空", "航海", "轮机", "物流工程", "民航"));
        m.put("数学统计类", List.of("数学", "统计学", "应用统计", "运筹学", "精算"));
        m.put("外语类", List.of("英语", "翻译", "商务英语", "日语", "法语", "小语种", "泰语", "越南语"));
        m.put("医药卫生类", List.of("临床医学", "护理", "药学", "公共卫生", "预防医学", "生物医学", "中药"));
        m.put("农林环境类", List.of("环境工程", "环境科学", "安全工程", "生态", "农学", "林学", "食品科学", "生物工程"));
        return m;
    }

    private static String extractExt(String filename) {
        if (filename == null) return "";
        int dot = filename.lastIndexOf('.');
        return dot >= 0 && dot + 1 < filename.length() ? filename.substring(dot + 1).trim().toLowerCase(Locale.ROOT) : "";
    }

    private static String stripExt(String filename) {
        int dot = filename.lastIndexOf('.');
        return dot > 0 ? filename.substring(0, dot).trim() : filename.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return null;
    }

    private static String textOrNull(JsonNode n, String key) {
        if (n == null || !n.has(key) || n.get(key).isNull()) return null;
        String s = n.get(key).asText("").trim();
        return s.isEmpty() ? null : s;
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return safe(s);
        return s.substring(0, max) + "…";
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }
}
