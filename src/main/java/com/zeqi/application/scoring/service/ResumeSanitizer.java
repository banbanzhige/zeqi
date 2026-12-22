package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.dto.ResumeModels.SanitizeSummaryDto;

import java.util.List;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 简历与个人介绍外发前隐私脱敏工具。
 * 在将个人经历文本发送给外部 AI 模型（AI 打招呼、AI 简历结构化识别、AI 深度岗位分析）前，
 * 脱敏常见证件、联系方式、详细住址及完整简历头部个人信息，保留求职画像所需的经历与技能。
 */
public final class ResumeSanitizer {

    // 支持半角/全角数字、常见空格/连字符/点号分隔符
    private static final String D = "[0-9\\uFF10-\\uFF19]";
    private static final String SEP = "[\\s\\u00A0\\u3000\\-—–·.]";

    private static final Pattern ID_CARD_PATTERN = Pattern.compile(
            "(?<!" + D + ")" + D + "{6}" + SEP + "?" + D + "{8}" + SEP + "?" + D + "{3}[0-9\\uFF10-\\uFF19Xx\\uFF38\\uFF58](?!" + D + ")"
    );
    private static final Pattern MOBILE_PATTERN = Pattern.compile(
            "(?<!" + D + ")(?:(?:\\+|\\uFF0B)?[8\\uFF18][6\\uFF16]" + SEP + "*)?"
                    + "[1\\uFF11][3-9\\uFF13-\\uFF19]" + D + SEP + "?" + D + "{4}" + SEP + "?" + D + "{4}(?!" + D + ")"
    );
    private static final Pattern LANDLINE_PAREN_PATTERN = Pattern.compile(
            "(?<!" + D + ")[(（][0\\uFF10]" + D + "{2,3}[)）]" + SEP + "*" + D + "{3,4}" + SEP + "?" + D + "{4}(?!" + D + ")"
    );
    private static final Pattern LANDLINE_SEP_PATTERN = Pattern.compile(
            "(?<!" + D + ")[0\\uFF10]" + D + "{2,3}" + SEP + "+" + D + "{3,4}" + SEP + "?" + D + "{4}(?!" + D + ")"
    );
    private static final String EMAIL_LETTERS = "A-Za-z\uFF21-\uFF3A\uFF41-\uFF5A";
    private static final String EMAIL_ALNUM = EMAIL_LETTERS + "0-9\uFF10-\uFF19";
    private static final Pattern EMAIL_PATTERN = Pattern.compile(
            "[" + EMAIL_ALNUM + "._%+\\-\uFF0E\uFF3F\uFF05\uFF0B\uFF0D]+[@\uFF20]"
                    + "[" + EMAIL_ALNUM + ".\\-\uFF0E\uFF0D]+[.\uFF0E][" + EMAIL_LETTERS + "]{2,}"
    );
    private static final String ADDRESS_LABEL = "(?:家庭地址|现居住址|现居地址|居住地址|通讯地址|通信地址|邮寄地址|联系地址|户籍地址|详细地址|现住址|住址|现居住地|现居地|地址)";
    private static final Pattern LABELED_ADDRESS = Pattern.compile(
            "(?m)((?:^|[;；,，|。])\\h*" + ADDRESS_LABEL + "\\h*[:：]\\h*)(?!\\[已脱敏)[^\\r\\n;；|]+");
    private static final Pattern DETAILED_ADDRESS = Pattern.compile(
            "(?:[\\p{IsHan}\\p{Nd}·]{2,50}(?:大道|街道|胡同|路|巷|弄|街)\\h*" + D + "{1,6}\\h*号"
                    + "|[\\p{IsHan}\\p{Nd}·]{2,50}(?:小区|公寓|花园|家园|大厦|苑)\\h*" + D + "{1,6}\\h*(?:栋|幢|楼|座|单元|室|层))"
                    + "(?:\\h*[-—,，]?\\h*" + D + "{1,6}\\h*(?:栋|幢|楼|座|单元|室|层|房))*");
    private static final Pattern MESSAGING_ID = Pattern.compile(
            "(?iu)(?<![a-z0-9])("
                    + "(?:微信|wechat|vx|v信|qq)(?:\\h*(?:账号|号|id))?(?:\\h*[:：=]\\h*|\\h+)"
                    + "|(?:(?:微信|v信)(?:\\h*(?:账号|号|id))?|(?:wechat|vx|qq)\\h*(?:账号|号|id))(?=[@＠]?[a-z0-9ａ-ｚ０-９_\\-]{5})"
                    + "|(?:wechat|vx|qq)(?=[@＠]?[a-z0-9ａ-ｚ０-９_\\-]{5})(?=[a-zａ-ｚ]*[@＠0-9０-９_\\-])"
                    + ")[@＠]?[a-z0-9ａ-ｚ０-９][a-z0-9ａ-ｚ０-９_\\-]{3,31}(?![a-z0-9ａ-ｚ０-９_\\-])");
    private static final Pattern WECHAT_ACCOUNT = Pattern.compile("(?i)(?<![a-z0-9_\\-])wxid_[a-z0-9_\\-]{4,}");

    // 完整简历增强脱敏：标签型姓名、常见人口学隐私字段、简历顶部孤立中文姓名行
    private static final String NEXT_FIELD_LOOKAHEAD =
            "(?=$|[\\r\\n|；;，,\\t/]|\\h{2,}|\\h+(?:性别|年龄|出生|生日|籍贯|户口|户籍|政治|婚姻|婚育|民族|手机|电话|邮箱|微信|住址|地址|学历|求职|意向|工作|经验))";
    private static final Pattern LABELED_NAME = Pattern.compile(
            "(?im)((?:^|[;；,，|｜。\\t]|\\h{2,})\\h*(?:(?:#{1,6}|[-+])\\h+)?"
                    + "[*_]{0,2}(?:真实姓名|姓名|Name)[*_]{0,2}\\h*(?:[:：]|[|｜]|\\t+)\\h*[*_]{0,2})"
                    + "(?!\\[已脱敏)(?:[\\p{IsHan}·]{2,6}|[A-Za-z][A-Za-z.\\-]{1,20}(?:\\h[A-Za-z][A-Za-z.\\-]{1,20}){0,2})"
                    + "(?:(?=[*_]{1,2}(?:\\h|$)|\\h*[|｜])|" + NEXT_FIELD_LOOKAHEAD + ")"
    );
    private static final Pattern PERSONAL_DEMOGRAPHICS = Pattern.compile(
            "(?m)((?:^|[;；,，|。\\t]|\\h{2,})\\h*"
                    + "(?:出生日期|出生年月|出生时间|生日|籍贯|户口所在地|户口|户籍所在地|户籍|政治面貌|婚姻状况|婚育状况|民族)"
                    + "\\h*[:：]\\h*)(?!\\[已脱敏)[^\\r\\n|；;，,\\t]+?"
                    + NEXT_FIELD_LOOKAHEAD
    );
    private static final Pattern PURE_HAN_NAME_LINE = Pattern.compile("^[\\p{IsHan}]{2,4}$");
    private static final Pattern HEADER_LINE = Pattern.compile("^([\\h|｜]*(?:#{1,6}\\h*)?[\\h|｜*_]*)(.*?)([\\h|｜*_#]*)$");
    private static final Set<String> RESUME_BODY_HEADERS = Set.of(
            "工作经历", "职业经历", "实习经历", "履历", "项目经历", "教育背景", "教育经历", "个人优势", "核心技能");

    private static final String[] NON_NAME_HEADER_KEYWORDS = {
            "简历", "个人", "履历", "资料", "信息", "简介", "概述", "概要", "总结", "评价", "优势", "自我",
            "工程", "开发", "研发", "架构", "经理", "总监", "专家", "主管", "顾问", "专员", "助理", "实习",
            "店长", "合伙", "创始", "负责", "老板", "操盘", "团队", "领队", "组长", "院长", "校长", "主任",
            "运营", "产品", "设计", "测试", "运维", "算法", "数据", "前端", "后端", "全栈", "销售", "市场",
            "电商", "品牌", "旗舰", "店铺", "直播", "跨境", "推广", "投放", "商务", "客服", "采购", "供应",
            "物流", "仓储", "视觉", "美工", "摄影", "剪辑", "编导", "媒介", "公关", "文案", "编辑", "策划",
            "财务", "会计", "审计", "人事", "行政", "法务", "律师", "金融", "投资", "风控", "银行", "保险",
            "教师", "老师", "医生", "护士", "药师", "建筑", "机械", "电气", "电子", "分析",
            "求职", "意向", "目标", "期望", "目录", "技能", "经历", "经验", "项目", "工作", "教育", "校园",
            "荣誉", "获奖", "证书", "作品", "联系", "方式", "基本", "情况", "背景", "特长", "爱好", "备注",
            "本科", "硕士", "博士", "大专", "专科", "学士", "研究", "党员", "团员", "群众", "已婚", "未婚",
            "在职", "离职", "应届", "全职", "兼职", "远程"
    };

    private static final Set<String> KNOWN_CITY_OR_PLACE_WORDS = Set.of(
            "北京", "上海", "广州", "深圳", "杭州", "成都", "武汉", "南京", "苏州", "西安", "重庆",
            "长沙", "合肥", "郑州", "厦门", "青岛", "天津", "福州", "济南", "昆明", "贵阳", "南宁",
            "宁波", "无锡", "东莞", "佛山", "珠海", "大连", "沈阳", "长春", "哈尔滨", "太原", "石家庄",
            "南昌", "海口", "兰州", "银川", "西宁", "拉萨", "乌鲁木齐", "呼和浩特", "香港", "澳门", "台湾", "中国"
    );

    public record SanitizeReport(
            String sanitizedText,
            SanitizeSummaryDto summary
    ) {}

    private record ReplaceCount(String text, int count) {}

    private ResumeSanitizer() {}

    /**
     * 既有通用脱敏接口（保持 8 类核心隐私规则，100% 向后兼容）。
     */
    public static String sanitize(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return "";
        }
        String text = ID_CARD_PATTERN.matcher(rawText).replaceAll("[已脱敏证件号]");
        text = MOBILE_PATTERN.matcher(text).replaceAll("[已脱敏手机号]");
        text = LANDLINE_PAREN_PATTERN.matcher(text).replaceAll("[已脱敏电话]");
        text = LANDLINE_SEP_PATTERN.matcher(text).replaceAll("[已脱敏电话]");
        text = EMAIL_PATTERN.matcher(text).replaceAll("[已脱敏邮箱]");
        text = MESSAGING_ID.matcher(text).replaceAll("$1[已脱敏即时通讯账号]");
        text = WECHAT_ACCOUNT.matcher(text).replaceAll("[已脱敏即时通讯账号]");
        text = LABELED_ADDRESS.matcher(text).replaceAll("$1[已脱敏住址]");
        text = DETAILED_ADDRESS.matcher(text).replaceAll("[已脱敏住址]");
        return text;
    }

    /**
     * 完整简历外发外部 AI 前的增强脱敏便捷入口。
     */
    public static String sanitizeForExternalAi(String rawText) {
        return sanitizeResumeWithReport(rawText).sanitizedText();
    }

    public static String sanitizeField(String value) {
        String text = sanitize(value);
        text = LABELED_NAME.matcher(text).replaceAll("$1[已脱敏姓名]");
        return PERSONAL_DEMOGRAPHICS.matcher(text).replaceAll("$1[已脱敏个人信息]");
    }

    static String joinSanitizedFields(List<String> values, String delimiter) {
        return values == null ? "" : String.join(delimiter, values.stream().map(ResumeSanitizer::sanitizeField).toList());
    }

    static String sanitizeResumeForTailoring(String value, String resumeTitle) {
        return sanitizeResumeWithReportForExternalAi(value, resumeTitle).sanitizedText();
    }

    /**
     * 面向外部 AI / MCP 外发前的完整简历脱敏（先剥离编辑器按档案名自动生成的首行 {@code # <resumeTitle>}，再执行完整增强脱敏）。
     */
    public static SanitizeReport sanitizeResumeWithReportForExternalAi(String value, String resumeTitle) {
        if (value == null || value.isBlank()) {
            return new SanitizeReport("", SanitizeSummaryDto.empty());
        }
        String text = value.strip();
        int lineEnd = text.indexOf('\n');
        String firstLine = (lineEnd < 0 ? text : text.substring(0, lineEnd)).strip();
        // 编辑器按档案名生成的标题只用于本地识别，正文已包含所需事实，避免将含姓名的档案标题外泄。
        if (resumeTitle != null && !resumeTitle.isBlank() && firstLine.equals("# " + resumeTitle.strip())) {
            text = lineEnd < 0 ? "" : text.substring(lineEnd + 1).stripLeading();
        }
        return sanitizeResumeWithReport(text);
    }

    /**
     * 面向完整简历文件的增强脱敏（包含基础 8 类规则 + 姓名 / 出生年月 / 籍贯 / 户籍 / 政治面貌 / 婚姻状况），
     * 并返回按隐私类别统计的明细，供前端透明展示。
     */
    public static SanitizeReport sanitizeResumeWithReport(String rawText) {
        if (rawText == null || rawText.isBlank()) {
            return new SanitizeReport("", SanitizeSummaryDto.empty());
        }

        ReplaceCount idRes = replaceLiteralWithCount(ID_CARD_PATTERN, rawText, "[已脱敏证件号]");
        ReplaceCount mobileRes = replaceLiteralWithCount(MOBILE_PATTERN, idRes.text(), "[已脱敏手机号]");
        ReplaceCount land1Res = replaceLiteralWithCount(LANDLINE_PAREN_PATTERN, mobileRes.text(), "[已脱敏电话]");
        ReplaceCount land2Res = replaceLiteralWithCount(LANDLINE_SEP_PATTERN, land1Res.text(), "[已脱敏电话]");
        ReplaceCount emailRes = replaceLiteralWithCount(EMAIL_PATTERN, land2Res.text(), "[已脱敏邮箱]");
        ReplaceCount msgRes = replaceGroup1WithCount(MESSAGING_ID, emailRes.text(), "[已脱敏即时通讯账号]");
        ReplaceCount wechatRes = replaceLiteralWithCount(WECHAT_ACCOUNT, msgRes.text(), "[已脱敏即时通讯账号]");
        ReplaceCount addr1Res = replaceGroup1WithCount(LABELED_ADDRESS, wechatRes.text(), "[已脱敏住址]");
        ReplaceCount addr2Res = replaceLiteralWithCount(DETAILED_ADDRESS, addr1Res.text(), "[已脱敏住址]");
        ReplaceCount nameLabelRes = replaceGroup1WithCount(LABELED_NAME, addr2Res.text(), "[已脱敏姓名]");
        ReplaceCount demoRes = replaceGroup1WithCount(PERSONAL_DEMOGRAPHICS, nameLabelRes.text(), "[已脱敏个人信息]");
        ReplaceCount topNameRes = maskTopStandaloneChineseName(demoRes.text());

        int idCardCount = idRes.count();
        int phoneCount = mobileRes.count() + land1Res.count() + land2Res.count();
        int emailCount = emailRes.count();
        int messagingCount = msgRes.count() + wechatRes.count();
        int addressCount = addr1Res.count() + addr2Res.count();
        int personalInfoCount = nameLabelRes.count() + demoRes.count() + topNameRes.count();
        int totalMasked = idCardCount + phoneCount + emailCount + messagingCount + addressCount + personalInfoCount;

        SanitizeSummaryDto summary = SanitizeSummaryDto.builder()
                .totalMasked(totalMasked)
                .phoneCount(phoneCount)
                .emailCount(emailCount)
                .idCardCount(idCardCount)
                .messagingCount(messagingCount)
                .addressCount(addressCount)
                .personalInfoCount(personalInfoCount)
                .build();
        return new SanitizeReport(topNameRes.text(), summary);
    }

    private static ReplaceCount replaceLiteralWithCount(Pattern pattern, String input, String literalReplacement) {
        Matcher m = pattern.matcher(input);
        StringBuilder sb = new StringBuilder(input.length());
        int count = 0;
        while (m.find()) {
            count++;
            m.appendReplacement(sb, Matcher.quoteReplacement(literalReplacement));
        }
        if (count == 0) {
            return new ReplaceCount(input, 0);
        }
        m.appendTail(sb);
        return new ReplaceCount(sb.toString(), count);
    }

    private static ReplaceCount replaceGroup1WithCount(Pattern pattern, String input, String suffixReplacement) {
        Matcher m = pattern.matcher(input);
        StringBuilder sb = new StringBuilder(input.length());
        int count = 0;
        while (m.find()) {
            count++;
            String prefix = m.group(1) != null ? m.group(1) : "";
            m.appendReplacement(sb, Matcher.quoteReplacement(prefix + suffixReplacement));
        }
        if (count == 0) {
            return new ReplaceCount(input, 0);
        }
        m.appendTail(sb);
        return new ReplaceCount(sb.toString(), count);
    }

    private static ReplaceCount maskTopStandaloneChineseName(String input) {
        String normalized = input.replace("\r\n", "\n").replace('\r', '\n');
        String[] lines = normalized.split("\n", -1);
        int nonEmptySeen = 0;
        int masked = 0;
        for (int i = 0; i < lines.length && nonEmptySeen < 3; i++) {
            String trimmed = lines[i].trim();
            if (trimmed.isEmpty()) {
                continue;
            }
            nonEmptySeen++;
            Matcher header = HEADER_LINE.matcher(lines[i]);
            if (!header.matches()) continue;
            String candidate = header.group(2);
            if (candidate.contains("[已脱敏姓名]") || RESUME_BODY_HEADERS.contains(candidate)) break;
            if (isStandaloneChineseNameCandidate(candidate)) {
                lines[i] = header.group(1) + "[已脱敏姓名]" + header.group(3);
                masked++;
                break; // 简历顶部孤立姓名最多替换一次，避免误伤后续短标题
            }
        }
        if (masked == 0) {
            return new ReplaceCount(input, 0);
        }
        return new ReplaceCount(String.join("\n", lines), masked);
    }

    private static boolean isStandaloneChineseNameCandidate(String line) {
        if (!PURE_HAN_NAME_LINE.matcher(line).matches()) {
            return false;
        }
        if (KNOWN_CITY_OR_PLACE_WORDS.contains(line)) {
            return false;
        }
        for (String kw : NON_NAME_HEADER_KEYWORDS) {
            if (line.contains(kw)) {
                return false;
            }
        }
        return true;
    }
}
