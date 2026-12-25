package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeDraftDto;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeProjectDto;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.YearMonth;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 简历双轨结构化识别引擎：
 * - Level 2（AI_STRUCTURED）：仅发送本地脱敏后文本给外部大模型，输出严格契约 JSON，带 1 次 JSON 修复重试、枚举强校验与二次脱敏兜底；
 * - Level 1（LOCAL_RULE）：0-Key 或 AI 不可用/用户选择仅本地提取时，通过跨行业技能字典与正则稳定提取基础求职画像。
 */
@Slf4j
@Service
public class ResumeParserService {

    @FunctionalInterface
    public interface LlmCaller {
        AiService.AiChatResult call(String systemPrompt, String userPrompt, boolean expectJson, int timeoutSeconds);
    }

    public record ParseResult(
            String parseMode,
            String modelUsed,
            ParsedResumeDraftDto draft,
            List<String> warnings,
            boolean aiFailed
    ) {}

    private static final int MAX_AI_INPUT_CHARS = 12000;
    private static final int AI_PARSE_TIMEOUT_SECONDS = 90;
    private static final int AI_REPAIR_TIMEOUT_SECONDS = 45;
    /** 简历结构化提取版本：含 0-Key 学历/年限/项目块增强提取，版本落后时平台重同步将触发重新提取。 */
    public static final int CURRENT_PARSER_VERSION = 2;

    public static final Set<String> ALLOWED_DEGREES = Set.of("大专", "本科", "硕士", "博士");
    public static final Set<String> ALLOWED_TARGET_LEVELS = Set.of("JUNIOR", "MID", "SENIOR", "STAFF_EXPERT", "MANAGER");

    // 简历本地提取已统一收口至 CrossIndustrySkillCatalog（含用户自建/微调与停用状态实时联动）

    private static final List<String> KNOWN_CITIES = List.of(
            "南宁", "上海", "北京", "深圳", "广州", "杭州", "成都", "武汉", "南京", "苏州", "西安", "重庆",
            "长沙", "合肥", "郑州", "厦门", "青岛", "天津", "福州", "济南", "昆明", "贵阳", "宁波", "无锡",
            "东莞", "佛山", "珠海", "大连", "沈阳", "长春", "哈尔滨", "太原", "石家庄", "南昌", "海口", "兰州",
            "银川", "西宁", "拉萨", "乌鲁木齐", "呼和浩特"
    );

    private static final Pattern EXPLICIT_YEARS_PATTERN = Pattern.compile(
            "(?i)(?:工作经验|工作年限|从业经验|从业年限|经验)?\\h*[:：]?\\h*(?<!\\d)(\\d{1,2})\\h*(?:\\+|余|多)?\\h*年(?:以上)?[\\p{IsHan}A-Za-z/、&\\h]{0,18}?(?:工作|研发|开发|产品|运营|设计|财务|销售|行业|实战|从业|相关|管理|分析)?经验"
    );
    private static final Pattern LABELED_YEARS_PATTERN = Pattern.compile(
            "(?i)(?:工作经验|工作年限|从业经验|从业年限|经验)\\h*[:：]\\h*(?<!\\d)(\\d{1,2})\\h*(?:\\+|余|多)?\\h*年(?:以上)?"
    );
    private static final Pattern PERIOD_IN_PARENS_PATTERN = Pattern.compile(
            "[（(]\\s*((?:19|20)\\d{2}(?:[./年-]\\h*(?:0?[1-9]|1[0-2])\\h*月?)?\\h*(?:[-—–~～]+|至|到)\\h*(?:至今|现在|今|(?:19|20)\\d{2}(?:[./年-]\\h*(?:0?[1-9]|1[0-2])\\h*月?)?))\\s*[）)]"
    );
    private static final Pattern MARKDOWN_SECTION_HEADING = Pattern.compile("^#{1,2}\\s+(.+)$");
    private static final Pattern MARKDOWN_ITEM_HEADING = Pattern.compile("^###\\s+(.+)$");
    private static final String DATE_MONTH = "(?:[./年-]\\h*(0?[1-9]|1[0-2])(?!\\d)\\h*月?|年)?";
    private static final Pattern WORK_DATE_RANGE = Pattern.compile(
            "(?<!\\d)((?:19|20)\\d{2})\\h*" + DATE_MONTH
                    + "\\h*(?:[-—–~～]+|至(?!今)|到|(?=至今))\\h*"
                    + "(至今|现在|今|(?:19|20)\\d{2})\\h*" + DATE_MONTH
    );
    private static final Pattern FRESH_GRAD_PATTERN = Pattern.compile("(?:应届|202[4-9]届|在校生|实习生|毕业时间)");
    private static final Pattern TARGET_ROLE_LINE_PATTERN = Pattern.compile(
            "(?m)(?:求职意向|期望职位|期望岗位|应聘职位|应聘岗位|目标岗位|意向岗位)\\h*[:：]\\h*([^\\r\\n|；;]{2,45})"
    );
    private static final Pattern EXPLICIT_CITY_PATTERN = Pattern.compile(
            "(?m)(?:期望城市|意向城市|意向地点|工作地点|工作城市|现居城市|常住城市|所在城市)\\h*[:：]\\h*([^\\r\\n|；;，,]{2,16})"
    );
    private static final Pattern EXPECTED_SALARY_PATTERN = Pattern.compile(
            "(?i)(?:期望薪资|期望月薪|目标薪资)\\h*[:：]\\h*(\\d{1,3})\\s*[kK千]?\\s*[-—–~至]\\s*(\\d{1,3})\\s*[kK千]"
    );

    private static final String AI_PARSE_SYSTEM_PROMPT = """
            你是「择栖 ZeQi」本地求职决策工作台的简历结构化解析助手。
            你的任务是将用户已本地脱敏后的简历正文，准确提取为严格合法的 JSON 对象，用于辅助填写求职偏好画像。

            【必须严格遵守的硬约束】
            1. 严格零编造原则：只提取简历正文中明确出现的事实、技能、经历与量化数据；未提及的字段必须返回空字符串 ""、空数组 [] 或 null，绝不猜测或虚构。
            2. 隐私保护原则：保留正文中的 [已脱敏xxx] 占位符，严禁尝试还原或臆测用户姓名、手机号、邮箱、微信号或家庭住址。
            3. 枚举字典严格对齐：
               - userDegree 只能是以下 5 个值之一：""、"大专"、"本科"、"硕士"、"博士"（取最高实际学历；未提及填空字符串 ""）。
               - suggestedTargetLevels 数组元素只能从以下 5 个枚举中挑选：["JUNIOR", "MID", "SENIOR", "STAFF_EXPERT", "MANAGER"]。
            4. 跨行业普适：简历可能来自互联网、软件、产品、运营、设计、财务、人力、制造、教育、医疗、应届毕业生等任意行业，请忠实保留其所属行业的专业术语与技能词。
            5. structuredMarkdown 要求：按「## 个人概要 / ## 核心技能 / ## 工作经历 / ## 核心项目 / ## 教育背景」规整为清晰的脱敏 Markdown（跳过空模块），修复 PDF 双栏提取可能带来的局部错行，保留真实量化指标，总字数不超过 5200 字。
            6. summaryText 要求：提炼 180~320 字高密度第一人称求职亮点摘要（仅基于简历事实、不含任何联系方式与姓名）。
            7. 仅输出纯 JSON 对象，不要包含 Markdown 代码块之外的解释文字。
            """;

    private static final String AI_REPAIR_SYSTEM_PROMPT = """
            你是严格的 JSON 修复器。请将用户提供的损坏或包含多余文本的模型输出，修复为单个严格合法的 JSON 对象。
            不要编造新内容，保留原有字段名与信息，仅输出纯 JSON 对象。
            """;

    private final ConfigService configService;
    private volatile LlmCaller llmCaller;
    private volatile boolean customCallerInjected;

    @Autowired
    public ResumeParserService(AiService aiService, ConfigService configService) {
        this.configService = configService;
        this.llmCaller = aiService != null ? aiService::sendChatCompletion : null;
        this.customCallerInjected = false;
    }

    /** 便于单元测试注入自定义 LLM 桩 */
    public void setLlmCallerForTesting(LlmCaller caller) {
        this.llmCaller = caller;
        this.customCallerInjected = (caller != null);
    }

    public boolean isAiConfigured() {
        if (customCallerInjected && llmCaller != null) {
            return true;
        }
        if (configService == null || llmCaller == null) {
            return false;
        }
        return isNonBlank(configService.getConfigValue("BASE_URL"))
                && isNonBlank(configService.getConfigValue("API_KEY"))
                && isNonBlank(configService.getConfigValue("MODEL"));
    }

    /**
     * 执行简历双轨解析（输入必须是已经过本地脱敏的正文）。
     */
    public ParseResult parse(String sanitizedText, boolean useAi) {
        if (sanitizedText == null || sanitizedText.isBlank()) {
            return new ParseResult(
                    ResumeModels.PARSE_RAW_ONLY,
                    null,
                    ParsedResumeDraftDto.builder().structuredMarkdown("").summaryText("").build(),
                    List.of("未提取到有效正文内容，无法执行字段识别"),
                    false
            );
        }

        if (!useAi) {
            return parseWithLocalRules(
                    sanitizedText,
                    "已按你的选择使用本地规则提取（0 Token，未发送至外部 AI）；如需自动整理结构化履历与亮点摘要，可随时点击「重新识别」"
            );
        }

        if (!isAiConfigured()) {
            return parseWithLocalRules(
                    sanitizedText,
                    "当前未配置 AI 模型，已使用本地规则完成基础提取；前往「环境配置」配置模型后，可点击「重新识别」获得更完整的结构化整理"
            );
        }

        try {
            return parseWithAi(sanitizedText);
        } catch (Exception e) {
            log.warn("AI 简历结构化解析失败，自动降级为本地规则提取: {}", e.getMessage());
            String reason = summarizeShort(e.getMessage());
            ParseResult local = parseWithLocalRules(
                    sanitizedText,
                    "AI 识别暂时不可用（" + reason + "），已自动降级为本地规则提取；你可以先使用基础识别结果，或稍后点击「重新识别」"
            );
            return new ParseResult(local.parseMode(), local.modelUsed(), local.draft(), local.warnings(), true);
        }
    }

    private ParseResult parseWithAi(String sanitizedText) {
        String clipped = truncate(sanitizedText, MAX_AI_INPUT_CHARS);
        String userPrompt = buildAiUserPrompt(clipped);

        AiService.AiChatResult result = llmCaller.call(AI_PARSE_SYSTEM_PROMPT, userPrompt, true, AI_PARSE_TIMEOUT_SECONDS);
        if (result == null || result.content() == null || result.content().isBlank()) {
            throw new IllegalStateException("AI 返回内容为空");
        }

        JSONObject root;
        try {
            root = AiService.extractJsonObject(result.content());
        } catch (Exception firstErr) {
            log.info("AI 简历解析首次 JSON 解析失败，尝试 1 次 JSON 修复重试: {}", firstErr.getMessage());
            String repairPrompt = "以下输出无法直接作为合法 JSON 解析，请修复为纯 JSON 对象：\n\n" + truncate(result.content(), 8000);
            AiService.AiChatResult repaired = llmCaller.call(AI_REPAIR_SYSTEM_PROMPT, repairPrompt, true, AI_REPAIR_TIMEOUT_SECONDS);
            if (repaired == null || repaired.content() == null || repaired.content().isBlank()) {
                throw new IllegalStateException("JSON 修复返回为空");
            }
            root = AiService.extractJsonObject(repaired.content());
        }

        ParsedResumeDraftDto draft = sanitizeAndValidateAiDraft(root, sanitizedText);
        List<String> warnings = new ArrayList<>();
        if (sanitizedText.length() > MAX_AI_INPUT_CHARS) {
            warnings.add("简历正文较长，已截取前 " + MAX_AI_INPUT_CHARS + " 字用于 AI 结构化识别");
        }
        return new ParseResult(
                ResumeModels.PARSE_AI_STRUCTURED,
                result.modelUsed(),
                draft,
                warnings,
                false
        );
    }

    private static String buildAiUserPrompt(String sanitizedText) {
        return """
                请从下面这份已脱敏的简历正文中提取结构化信息，并严格返回如下 JSON 结构：
                {
                  "userDegree": "大专|本科|硕士|博士|空字符串（按最高实际学历填，未提及留空）",
                  "yearsOfExperience": 5,
                  "suggestedTargetLevels": ["MID", "SENIOR"],
                  "suggestedTargetRoles": ["目标岗位方向1", "目标岗位方向2"],
                  "coreSkills": ["核心技能1", "核心技能2"],
                  "bonusSkills": ["加分技能1", "加分技能2"],
                  "homeCity": "仅在简历明确提及期望城市或现居城市时填写城市名如南宁/上海，否则空字符串",
                  "expectedSalaryMinK": null,
                  "expectedSalaryMaxK": null,
                  "summaryText": "180~320字第一人称求职亮点摘要（零编造、不含联系方式和姓名）",
                  "structuredMarkdown": "按「个人概要 / 核心技能 / 工作经历 / 核心项目 / 教育背景」规整好的完整脱敏 Markdown 履历（<= 5200字）",
                  "projects": [
                    {
                      "name": "项目名称",
                      "period": "时间段（可选）",
                      "role": "担任角色（可选）",
                      "techStack": ["技能或工具1", "技能或工具2"],
                      "highlights": ["核心成果或职责要点1", "要点2"]
                    }
                  ]
                }

                【已脱敏简历正文】
                """ + sanitizedText;
    }

    private ParsedResumeDraftDto sanitizeAndValidateAiDraft(JSONObject root, String fallbackSanitizedText) {
        String userDegree = normalizeDegree(root.optString("userDegree", ""));
        if (userDegree.isEmpty() && isNonBlank(fallbackSanitizedText)) {
            userDegree = extractDegreeLocal(fallbackSanitizedText);
        }
        Integer years = parseBoundedInt(root.opt("yearsOfExperience"), 0, 50);
        if (years == null && isNonBlank(fallbackSanitizedText)) {
            years = extractYearsLocal(fallbackSanitizedText);
        }

        List<String> levels = normalizeTargetLevels(readStringList(root.optJSONArray("suggestedTargetLevels")));
        if (levels.isEmpty() && years != null) {
            levels = mapYearsToLevels(years);
        }

        List<String> roles = cleanTagList(readStringList(root.optJSONArray("suggestedTargetRoles")), 8, 30);
        List<String> coreSkills = cleanTagList(readStringList(root.optJSONArray("coreSkills")), 20, 32);
        List<String> rawBonus = cleanTagList(readStringList(root.optJSONArray("bonusSkills")), 20, 32);
        List<String> bonusSkills = excludeCaseInsensitive(rawBonus, coreSkills);

        String homeCity = normalizeCity(root.optString("homeCity", ""));
        Integer salMin = parseBoundedInt(root.opt("expectedSalaryMinK"), 1, 500);
        Integer salMax = parseBoundedInt(root.opt("expectedSalaryMaxK"), 1, 500);
        if (salMin != null && salMax != null && salMax < salMin) {
            int tmp = salMin;
            salMin = salMax;
            salMax = tmp;
        }

        // 二次脱敏兜底，确保 AI 输出绝不出现漏网隐私
        String rawSummary = root.optString("summaryText", "").trim();
        String summaryText = truncate(ResumeSanitizer.sanitizeForExternalAi(rawSummary), 500).trim();

        String rawMarkdown = root.optString("structuredMarkdown", "").trim();
        if (rawMarkdown.isBlank()) {
            rawMarkdown = fallbackSanitizedText;
        }
        String structuredMarkdown = truncate(
                ResumeSanitizer.sanitizeForExternalAi(rawMarkdown),
                ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN
        ).trim();

        List<ParsedResumeProjectDto> projects = parseProjects(root.optJSONArray("projects"));
        if (projects.isEmpty() && isNonBlank(fallbackSanitizedText)) {
            projects = extractStructuredProjectsLocal(fallbackSanitizedText);
        }

        return ParsedResumeDraftDto.builder()
                .userDegree(userDegree)
                .yearsOfExperience(years)
                .suggestedTargetLevels(levels)
                .suggestedTargetRoles(roles)
                .coreSkills(coreSkills)
                .bonusSkills(bonusSkills)
                .homeCity(homeCity)
                .expectedSalaryMinK(salMin)
                .expectedSalaryMaxK(salMax)
                .summaryText(summaryText)
                .structuredMarkdown(structuredMarkdown)
                .projects(projects)
                .build();
    }

    /**
     * Level 1：0-Key 本地规则兜底解析引擎。
     */
    public ParseResult parseWithLocalRules(String sanitizedText, String warningMessage) {
        String cleanMarkdown = truncate(
                ResumeSanitizer.sanitizeForExternalAi(sanitizedText),
                ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN
        ).trim();

        String degree = extractDegreeLocal(sanitizedText);
        Integer years = extractYearsLocal(sanitizedText);
        List<String> levels = years != null
                ? mapYearsToLevels(years)
                : (FRESH_GRAD_PATTERN.matcher(sanitizedText).find() ? List.of("JUNIOR") : Collections.emptyList());

        List<String> matchedSkills = extractSkillsLocal(sanitizedText);
        List<String> coreSkills = matchedSkills.size() <= 12
                ? new ArrayList<>(matchedSkills)
                : new ArrayList<>(matchedSkills.subList(0, 12));
        List<String> bonusSkills = matchedSkills.size() <= 12
                ? new ArrayList<>()
                : new ArrayList<>(matchedSkills.subList(12, Math.min(matchedSkills.size(), 24)));

        List<String> roles = extractTargetRolesLocal(sanitizedText);
        String homeCity = extractCityLocal(sanitizedText);
        int[] salaryPair = extractSalaryLocal(sanitizedText);
        List<ParsedResumeProjectDto> projects = extractStructuredProjectsLocal(sanitizedText);
        String summaryText = buildLocalSummary(sanitizedText, degree, years, coreSkills);

        ParsedResumeDraftDto draft = ParsedResumeDraftDto.builder()
                .userDegree(degree)
                .yearsOfExperience(years)
                .suggestedTargetLevels(new ArrayList<>(levels))
                .suggestedTargetRoles(roles)
                .coreSkills(coreSkills)
                .bonusSkills(bonusSkills)
                .homeCity(homeCity)
                .expectedSalaryMinK(salaryPair != null ? salaryPair[0] : null)
                .expectedSalaryMaxK(salaryPair != null ? salaryPair[1] : null)
                .summaryText(summaryText)
                .structuredMarkdown(cleanMarkdown)
                .projects(projects)
                .build();

        List<String> warnings = new ArrayList<>();
        if (isNonBlank(warningMessage)) {
            warnings.add(warningMessage);
        }
        return new ParseResult(ResumeModels.PARSE_LOCAL_RULE, null, draft, warnings, false);
    }

    public static String normalizeDegree(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String s = raw.trim();
        if (ALLOWED_DEGREES.contains(s)) {
            return s;
        }
        if (s.contains("博士")) return "博士";
        if (s.contains("硕士") || s.contains("研究生") || s.equalsIgnoreCase("master")) return "硕士";
        if (s.contains("本科") || s.contains("学士") || s.equalsIgnoreCase("bachelor")) return "本科";
        if (s.contains("大专") || s.contains("专科")) return "大专";
        return "";
    }

    public static List<String> normalizeTargetLevels(List<String> raw) {
        if (raw == null || raw.isEmpty()) {
            return new ArrayList<>();
        }
        LinkedHashSet<String> valid = new LinkedHashSet<>();
        for (String item : raw) {
            if (item == null || item.isBlank()) continue;
            String upper = item.trim().toUpperCase(Locale.ROOT);
            if (ALLOWED_TARGET_LEVELS.contains(upper)) {
                valid.add(upper);
            }
        }
        return new ArrayList<>(valid);
    }

    public static List<String> mapYearsToLevels(int years) {
        if (years <= 2) return List.of("JUNIOR");
        if (years <= 5) return List.of("MID");
        if (years <= 10) return List.of("SENIOR");
        return List.of("SENIOR", "STAFF_EXPERT");
    }

    private static String extractDegreeLocal(String text) {
        if (text.contains("博士")) return "博士";
        if (text.contains("硕士") || text.contains("研究生")) return "硕士";
        if (text.contains("本科") || text.contains("学士")) return "本科";
        if (text.contains("大专") || text.contains("专科")) return "大专";
        return "";
    }

    private static Integer extractYearsLocal(String text) {
        Matcher m = EXPLICIT_YEARS_PATTERN.matcher(text);
        if (m.find()) {
            try {
                int y = Integer.parseInt(m.group(1));
                if (y >= 0 && y <= 45) {
                    return y;
                }
            } catch (NumberFormatException ignore) {
            }
        }
        Matcher labeled = LABELED_YEARS_PATTERN.matcher(text);
        if (labeled.find()) {
            try {
                int y = Integer.parseInt(labeled.group(1));
                if (y >= 0 && y <= 45) {
                    return y;
                }
            } catch (NumberFormatException ignore) {
            }
        }
        // 回退：从经历时间段估算（仅统计明显工作时间段，避免把 4 年本科当作工作经验）
        int workIdx = indexOfAny(text, "工作经历", "工作经验", "实习经历", "职业经历");
        if (workIdx < 0) return null;
        String slice = text.substring(workIdx);
        int sectionEnd = indexOfAny(slice, "教育背景", "教育经历", "教育情况", "项目经历", "项目经验");
        if (sectionEnd > 0) slice = slice.substring(0, sectionEnd);

        Matcher dates = WORK_DATE_RANGE.matcher(slice);
        YearMonth current = YearMonth.now();
        int currentMonth = current.getYear() * 12 + current.getMonthValue() - 1;
        List<int[]> intervals = new ArrayList<>();
        while (dates.find()) {
            int start = monthIndex(dates.group(1), dates.group(2));
            String endToken = dates.group(3);
            int end = endToken.length() == 4 ? monthIndex(endToken, dates.group(4)) : currentMonth;
            if (start <= currentMonth && end >= start && end <= currentMonth) {
                intervals.add(new int[]{start, end});
            }
        }
        if (intervals.isEmpty()) return null;
        intervals.sort(Comparator.comparingInt(interval -> interval[0]));
        int months = 0;
        int end = intervals.getFirst()[0];
        for (int[] interval : intervals) {
            months += Math.max(0, interval[1] - Math.max(end, interval[0]));
            end = Math.max(end, interval[1]);
        }
        return Math.min(30, months / 12);
    }

    private static int monthIndex(String year, String month) {
        return Integer.parseInt(year) * 12 + (month == null ? 0 : Integer.parseInt(month) - 1);
    }

    private static List<String> extractSkillsLocal(String text) {
        return CrossIndustrySkillCatalog.extractResumeTermsFromText(text, 24);
    }

    private static List<String> extractTargetRolesLocal(String text) {
        LinkedHashSet<String> roles = new LinkedHashSet<>();
        Matcher m = TARGET_ROLE_LINE_PATTERN.matcher(text);
        while (m.find() && roles.size() < 6) {
            String raw = m.group(1).trim();
            for (String part : raw.split("[/、,，\\s]+")) {
                String t = part.trim();
                if (t.length() >= 2 && t.length() <= 24 && !t.startsWith("[已脱敏")) {
                    roles.add(t);
                }
            }
        }
        return new ArrayList<>(roles);
    }

    private static String extractCityLocal(String text) {
        Matcher m = EXPLICIT_CITY_PATTERN.matcher(text);
        if (m.find()) {
            String candidate = normalizeCity(m.group(1));
            if (!candidate.isEmpty()) {
                return candidate;
            }
        }
        // 回退：在简历前 600 字（通常是头部基本信息/求职意向区域）优先匹配已知城市
        String head = text.length() > 600 ? text.substring(0, 600) : text;
        for (String city : KNOWN_CITIES) {
            if (head.contains(city)) {
                return city;
            }
        }
        return "";
    }

    private static int[] extractSalaryLocal(String text) {
        Matcher m = EXPECTED_SALARY_PATTERN.matcher(text);
        if (m.find()) {
            try {
                int min = Integer.parseInt(m.group(1));
                int max = Integer.parseInt(m.group(2));
                if (min >= 1 && max >= min && max <= 500) {
                    return new int[]{min, max};
                }
            } catch (NumberFormatException ignore) {
            }
        }
        return null;
    }

    private static String buildLocalSummary(String sanitizedText, String degree, Integer years, List<String> coreSkills) {
        StringBuilder sb = new StringBuilder();
        if (isNonBlank(degree)) {
            sb.append(degree).append("学历");
        }
        if (years != null && years > 0) {
            if (sb.length() > 0) sb.append("，");
            sb.append(years).append("年工作经验");
        }
        if (coreSkills != null && !coreSkills.isEmpty()) {
            if (sb.length() > 0) sb.append("；");
            sb.append("核心技能覆盖 ").append(String.join("、", coreSkills.subList(0, Math.min(coreSkills.size(), 8))));
        }
        if (sb.length() > 0) {
            sb.append("。");
        }
        String singleLinePreview = sanitizedText.replaceAll("\\s+", " ").trim();
        if (sb.length() < 120 && !singleLinePreview.isEmpty()) {
            sb.append(truncate(singleLinePreview, Math.max(80, 260 - sb.length())));
        }
        return truncate(ResumeSanitizer.sanitizeForExternalAi(sb.toString()), 320);
    }

    private static String normalizeCity(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        String cleaned = raw.trim().replaceAll("[\\s·,，、/|].*$", "");
        if (cleaned.endsWith("市") && cleaned.length() >= 3) {
            cleaned = cleaned.substring(0, cleaned.length() - 1);
        }
        for (String city : KNOWN_CITIES) {
            if (cleaned.equals(city) || raw.contains(city)) {
                return city;
            }
        }
        if (cleaned.length() >= 2 && cleaned.length() <= 6 && containsHan(cleaned) && !cleaned.contains("脱敏")) {
            return cleaned;
        }
        return "";
    }

    private static List<ParsedResumeProjectDto> extractStructuredProjectsLocal(String sanitizedText) {
        List<ParsedResumeProjectDto> out = new ArrayList<>();
        if (!isNonBlank(sanitizedText)) {
            return out;
        }
        String[] lines = sanitizedText.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        String currentSection = "";
        boolean inExperienceSection = false;
        String currentHeader = null;
        List<String> currentBody = new ArrayList<>();

        for (String rawLine : lines) {
            String trimmed = rawLine != null ? rawLine.trim() : "";
            Matcher itemMatcher = MARKDOWN_ITEM_HEADING.matcher(trimmed);
            if (itemMatcher.matches()) {
                if (inExperienceSection && currentHeader != null) {
                    addLocalExperienceBlock(out, currentHeader, currentBody);
                }
                currentHeader = itemMatcher.group(1).trim();
                currentBody = new ArrayList<>();
                continue;
            }
            Matcher secMatcher = MARKDOWN_SECTION_HEADING.matcher(trimmed);
            if (secMatcher.matches()) {
                if (inExperienceSection && currentHeader != null) {
                    addLocalExperienceBlock(out, currentHeader, currentBody);
                }
                currentHeader = null;
                currentBody = new ArrayList<>();
                currentSection = secMatcher.group(1).trim();
                inExperienceSection = isLocalExperienceSectionHeading(currentSection);
                continue;
            }
            if (inExperienceSection && currentHeader != null && !trimmed.isEmpty()) {
                currentBody.add(trimmed);
            }
        }
        if (inExperienceSection && currentHeader != null) {
            addLocalExperienceBlock(out, currentHeader, currentBody);
        }
        return out;
    }

    private static boolean isLocalExperienceSectionHeading(String heading) {
        if (!isNonBlank(heading)) return false;
        return heading.contains("项目经历")
                || heading.contains("项目经验")
                || heading.contains("核心项目")
                || heading.contains("工作经历")
                || heading.contains("工作经验")
                || heading.contains("实习经历")
                || heading.contains("核心项目与工作经历");
    }

    private static void addLocalExperienceBlock(
            List<ParsedResumeProjectDto> out,
            String rawHeader,
            List<String> bodyLines
    ) {
        if (out.size() >= 12 || !isNonBlank(rawHeader)) return;
        String header = rawHeader.trim();
        String period = "";
        Matcher pm = PERIOD_IN_PARENS_PATTERN.matcher(header);
        if (pm.find()) {
            period = pm.group(1).trim();
            header = (header.substring(0, pm.start()) + header.substring(pm.end())).trim();
        }
        // 拆分 “公司/项目名 · 角色 · 部门” 结构
        String[] parts = header.split("\\s*[·•|｜]\\s*");
        String name = "";
        String role = "";
        if (parts.length >= 2) {
            name = parts[0].trim();
            role = parts[1].trim();
        } else {
            name = header;
        }
        name = ResumeSanitizer.sanitizeField(name);
        role = sanitizeProjectRole(ResumeSanitizer.sanitizeField(role));
        period = ResumeSanitizer.sanitizeField(period);
        if (name.isBlank()) return;

        List<String> explicitSkills = new ArrayList<>();
        List<String> highlights = new ArrayList<>();
        StringBuilder skillScanBuf = new StringBuilder(name).append(' ').append(role).append(' ');
        for (String line : bodyLines) {
            String clean = line.replaceFirst("^[-*•·]\\s*", "").trim();
            if (clean.isEmpty()) continue;
            if (clean.startsWith("技能标签：") || clean.startsWith("技能标签:")) {
                String tagVal = clean.substring(clean.indexOf('：') >= 0 ? clean.indexOf('：') + 1 : clean.indexOf(':') + 1).trim();
                for (String t : tagVal.split("[、,，/]+")) {
                    if (isNonBlank(t)) explicitSkills.add(t.trim());
                }
                continue;
            }
            if (clean.startsWith("行业与岗位属性：") || clean.startsWith("行业与岗位属性:")) {
                continue;
            }
            skillScanBuf.append(clean).append(' ');
            if (highlights.size() < 6) {
                highlights.add(truncate(ResumeSanitizer.sanitizeField(clean), 260));
            }
        }
        List<String> extractedSkills = new ArrayList<>(explicitSkills);
        extractedSkills.addAll(CrossIndustrySkillCatalog.extractResumeTermsFromText(skillScanBuf.toString(), 8));
        List<String> techStack = cleanTagList(extractedSkills, 8, 32);

        out.add(ParsedResumeProjectDto.builder()
                .name(truncate(name, 80))
                .period(truncate(period, 40))
                .role(truncate(role, 40))
                .techStack(techStack)
                .highlights(highlights)
                .build());
    }

    private static List<ParsedResumeProjectDto> parseProjects(JSONArray arr) {
        List<ParsedResumeProjectDto> res = new ArrayList<>();
        if (arr == null) {
            return res;
        }
        int limit = Math.min(arr.length(), 12);
        for (int i = 0; i < limit; i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String name = ResumeSanitizer.sanitizeField(obj.optString("name", "").trim());
            if (name.isBlank()) continue;
            String period = ResumeSanitizer.sanitizeField(obj.optString("period", "").trim());
            String role = sanitizeProjectRole(ResumeSanitizer.sanitizeField(obj.optString("role", "").trim()));
            List<String> techStack = cleanTagList(readStringList(obj.optJSONArray("techStack")), 12, 32);
            List<String> rawHighlights = readStringList(obj.optJSONArray("highlights"));
            List<String> highlights = new ArrayList<>();
            for (String h : rawHighlights) {
                if (h != null && !h.isBlank() && highlights.size() < 6) {
                    highlights.add(truncate(ResumeSanitizer.sanitizeField(h.trim()), 260));
                }
            }
            res.add(ParsedResumeProjectDto.builder()
                    .name(truncate(name, 80))
                    .period(truncate(period, 40))
                    .role(truncate(role, 40))
                    .techStack(techStack)
                    .highlights(highlights)
                    .build());
        }
        return res;
    }

    /**
     * 过滤历史误脱敏遗留或模型误填到项目职位字段的「[已脱敏姓名]」占位符，避免简历展示页显示为「某店 · [已脱敏姓名]」。
     */
    public static String sanitizeProjectRole(String role) {
        if (role == null) return "";
        String cleaned = role.replace("[已脱敏姓名]", "").trim();
        cleaned = cleaned.replaceAll("^[·•/|,，\\-\\s]+|[·•/|,，\\-\\s]+$", "").trim();
        return cleaned;
    }

    private static List<String> readStringList(JSONArray arr) {
        List<String> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            Object el = arr.opt(i);
            if (el != null) {
                String s = String.valueOf(el).trim();
                if (!s.isEmpty() && !"null".equalsIgnoreCase(s)) {
                    out.add(s);
                }
            }
        }
        return out;
    }

    private static List<String> cleanTagList(List<String> items, int maxCount, int maxLen) {
        if (items == null || items.isEmpty()) return new ArrayList<>();
        Map<String, String> dedup = new LinkedHashMap<>();
        for (String item : items) {
            if (item == null) continue;
            String cleaned = ResumeSanitizer.sanitizeField(item.trim());
            if (cleaned.isEmpty() || cleaned.contains("[已脱敏")) continue;
            if (cleaned.length() > maxLen) {
                cleaned = cleaned.substring(0, maxLen).trim();
            }
            String key = cleaned.toLowerCase(Locale.ROOT);
            dedup.putIfAbsent(key, cleaned);
            if (dedup.size() >= maxCount) break;
        }
        return new ArrayList<>(dedup.values());
    }

    private static List<String> excludeCaseInsensitive(List<String> source, List<String> excluded) {
        Set<String> excludedLower = new LinkedHashSet<>();
        for (String item : excluded) {
            excludedLower.add(item.toLowerCase(Locale.ROOT));
        }
        List<String> out = new ArrayList<>();
        for (String item : source) {
            if (!excludedLower.contains(item.toLowerCase(Locale.ROOT))) {
                out.add(item);
            }
        }
        return out;
    }

    private static Integer parseBoundedInt(Object raw, int min, int max) {
        if (raw == null || raw == JSONObject.NULL) {
            return null;
        }
        int val;
        if (raw instanceof Number n) {
            val = (int) Math.round(n.doubleValue());
        } else {
            String s = String.valueOf(raw).trim();
            if (s.isEmpty() || "null".equalsIgnoreCase(s)) return null;
            try {
                val = (int) Math.round(Double.parseDouble(s.replaceAll("[^0-9.]", "")));
            } catch (NumberFormatException e) {
                return null;
            }
        }
        if (val < min || val > max) {
            return null;
        }
        return val;
    }

    private static boolean containsHan(String s) {
        for (int i = 0; i < s.length(); i++) {
            if (Character.UnicodeScript.of(s.charAt(i)) == Character.UnicodeScript.HAN) {
                return true;
            }
        }
        return false;
    }

    private static int indexOfAny(String text, String... needles) {
        int best = -1;
        for (String n : needles) {
            int idx = text.indexOf(n);
            if (idx >= 0 && (best < 0 || idx < best)) {
                best = idx;
            }
        }
        return best;
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }

    private static String summarizeShort(String msg) {
        if (msg == null || msg.isBlank()) return "连接或格式异常";
        String clean = msg.replaceAll("\\s+", " ").trim();
        return clean.length() <= 80 ? clean : clean.substring(0, 80) + "...";
    }
}
