package com.zeqi.application.util;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 职位描述与公司简介富文本安全纯文本清洗工具。
 * <p>
 * 仅按真实 HTML 标签白名单移除标签并保留段落换行（兼容智联等平台偶发畸形闭合标签如 {@code < /div>}），
 * 严格避免误伤技术 JD 中常见的泛型或比较表达式（如 {@code List<String>}、{@code C++ <T>}、{@code < 50ms}）。
 */
public final class JobTextSanitizer {

    private static final String HTML_ATTRS =
            "(?:\\s+[a-zA-Z_:][a-zA-Z0-9_.:-]*(?:\\s*=\\s*(?:\"[^\"]*\"|'[^']*'|[^\\s\"'=<>`]+))?)*\\s*/?>";

    private static final Pattern SCRIPT_OR_STYLE_BLOCK = Pattern.compile(
            "(?is)<\\s*(script|style)(?:\\s[^>]*)?>.*?<\\s*/\\s*\\1\\s*>"
    );
    private static final Pattern HTML_COMMENT = Pattern.compile("(?s)<!--.*?-->");

    private static final String BLOCK_MULTI_TAGS =
            "div|li|tr|h[1-6]|section|article|header|footer|blockquote|pre|hr|br|dt|dd|ul|ol|table|thead|tbody";
    private static final String BLOCK_ALL_TAGS = BLOCK_MULTI_TAGS + "|p";
    private static final String INLINE_MULTI_TAGS =
            "span|strong|em|del|ins|small|big|sub|sup|font|img|label|code|mark|abbr|cite|time|figure|figcaption|caption|col|colgroup|center|nobr|wbr|o:p";
    private static final String INLINE_ALL_TAGS = INLINE_MULTI_TAGS + "|a|b|i|u|s";
    private static final Pattern TABLE_CELL_OPEN_TAG = Pattern.compile(
            "(?is)<\\s*(?:td|th)(?=[\\s/>])" + HTML_ATTRS
    );
    private static final Pattern TABLE_CELL_CLOSE_TAG = Pattern.compile(
            "(?is)<\\s*/\\s*(?:td|th)\\s*>"
    );

    private static final Pattern BLOCK_OPEN_TAG = Pattern.compile(
            "(?is)(?:<\\s*(?:" + BLOCK_MULTI_TAGS + ")|<p)(?=[\\s/>])" + HTML_ATTRS
    );
    private static final Pattern BLOCK_CLOSE_TAG = Pattern.compile(
            "(?is)<\\s*/\\s*(?:" + BLOCK_ALL_TAGS + ")\\s*>"
    );
    private static final Pattern INLINE_OPEN_TAG = Pattern.compile(
            "(?is)(?:<\\s*(?:" + INLINE_MULTI_TAGS + ")|<[abius])(?=[\\s/>])" + HTML_ATTRS
    );
    private static final Pattern INLINE_CLOSE_TAG = Pattern.compile(
            "(?is)<\\s*/\\s*(?:" + INLINE_ALL_TAGS + ")\\s*>"
    );

    private static final Pattern HTML_ENTITY = Pattern.compile(
            "&(?:#(\\d{1,7})|#[xX]([0-9a-fA-F]{1,6})|([a-zA-Z]{2,10}));"
    );
    private static final Pattern HORIZONTAL_SPACE = Pattern.compile("[ \\t\\u00A0\\u200B\\uFEFF]+");
    private static final Pattern MULTI_BLANK_LINES = Pattern.compile("\\n{3,}");

    private JobTextSanitizer() {}

    /**
     * 将可能含 HTML 富文本标签的职位描述 / 公司简介清洗为可读纯文本（幂等）。
     */
    public static String cleanRichText(String raw) {
        if (raw == null) return null;
        if (raw.isBlank()) return "";

        String text = raw.replace("\r\n", "\n").replace('\r', '\n');
        if (text.indexOf('<') >= 0) {
            text = SCRIPT_OR_STYLE_BLOCK.matcher(text).replaceAll("\n");
            text = HTML_COMMENT.matcher(text).replaceAll("");
            text = BLOCK_CLOSE_TAG.matcher(text).replaceAll("\n");
            text = BLOCK_OPEN_TAG.matcher(text).replaceAll("\n");
            text = TABLE_CELL_CLOSE_TAG.matcher(text).replaceAll(" ");
            text = TABLE_CELL_OPEN_TAG.matcher(text).replaceAll(" ");
            text = INLINE_CLOSE_TAG.matcher(text).replaceAll("");
            text = INLINE_OPEN_TAG.matcher(text).replaceAll("");
        }
        if (text.indexOf('&') >= 0) {
            text = decodeHtmlEntities(text);
        }

        String[] lines = text.split("\n", -1);
        StringBuilder sb = new StringBuilder(text.length());
        for (int i = 0; i < lines.length; i++) {
            String line = HORIZONTAL_SPACE.matcher(lines[i]).replaceAll(" ").trim();
            if (i > 0) sb.append('\n');
            sb.append(line);
        }
        String normalized = MULTI_BLANK_LINES.matcher(sb.toString()).replaceAll("\n\n").trim();
        return normalized;
    }

    /**
     * 单遍解码常见命名与十进制/十六进制数值 HTML 实体（如 {@code &#183;} / {@code &middot;} -> {@code ·}）。
     */
    public static String decodeHtmlEntities(String input) {
        if (input == null || input.indexOf('&') < 0) {
            return input;
        }
        Matcher m = HTML_ENTITY.matcher(input);
        StringBuilder sb = new StringBuilder(input.length());
        while (m.find()) {
            String replacement = null;
            String dec = m.group(1);
            String hex = m.group(2);
            String named = m.group(3);
            if (dec != null) {
                replacement = decodeCodePoint(dec, 10);
            } else if (hex != null) {
                replacement = decodeCodePoint(hex, 16);
            } else if (named != null) {
                replacement = switch (named.toLowerCase(Locale.ROOT)) {
                    case "nbsp" -> " ";
                    case "lt" -> "<";
                    case "gt" -> ">";
                    case "amp" -> "&";
                    case "quot" -> "\"";
                    case "apos" -> "'";
                    case "ldquo" -> "“";
                    case "rdquo" -> "”";
                    case "lsquo" -> "‘";
                    case "rsquo" -> "’";
                    case "mdash" -> "—";
                    case "ndash" -> "–";
                    case "middot" -> "·";
                    case "hellip" -> "…";
                    default -> null;
                };
            }
            if (replacement != null) {
                m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
            } else {
                m.appendReplacement(sb, Matcher.quoteReplacement(m.group(0)));
            }
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String decodeCodePoint(String rawDigits, int radix) {
        try {
            int cp = Integer.parseInt(rawDigits, radix);
            if (cp == 160) return " ";
            if (cp == 10 || cp == 13) return "\n";
            if (cp == 9) return " ";
            if (cp < 32 || cp > Character.MAX_CODE_POINT || (cp >= 0xD800 && cp <= 0xDFFF)) {
                return null;
            }
            return new String(Character.toChars(cp));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }
}
