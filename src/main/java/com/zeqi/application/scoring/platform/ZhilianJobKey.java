package com.zeqi.application.scoring.platform;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 智联招聘职位编号与详情链接规范化工具。
 * <p>
 * 智联官网详情页链接 {@code https://www.zhaopin.com/jobdetail/<number>.htm} 必须使用带字母前缀的完整职位编号
 * （如 {@code CC123456789J90000000001}、{@code CCL1234567890J90000000001} 等）。
 * 投递反馈接口中偶发的纯 11 位数字 {@code jobId}（如 {@code 90000000001}）直接拼接 {@code /jobdetail/{id}.htm}
 * 会在官网返回 404 并跳回首页，因此必须在全链路中将「完整职位编号」与「纯数字 jobId」严格区分。
 */
public final class ZhilianJobKey {

    private static final Pattern NUMERIC_ONLY = Pattern.compile("^[0-9]{6,18}$");
    private static final Pattern VALID_DETAIL_NUMBER = Pattern.compile("^CC[A-Za-z]?[0-9]{6,12}J[0-9]{2,14}$", Pattern.CASE_INSENSITIVE);
    private static final Pattern FULL_CC_NUMBER = Pattern.compile("^CC(?:[0-9]{9}|L[0-9]{10})J([0-9]{11})$", Pattern.CASE_INSENSITIVE);
    private static final Pattern GENERIC_J_SUFFIX = Pattern.compile("^CC[A-Za-z]?[0-9]{6,12}J([0-9]{6,14})$", Pattern.CASE_INSENSITIVE);
    private static final Pattern DETAIL_PATH = Pattern.compile("^/jobdetail/([A-Za-z0-9_-]+)\\.html?/?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern LEGACY_PATH = Pattern.compile("^/([A-Za-z0-9_-]+)\\.html?/?$", Pattern.CASE_INSENSITIVE);

    private ZhilianJobKey() {}

    public static boolean isNumericOnlyJobId(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        return !s.isEmpty() && NUMERIC_ONLY.matcher(s).matches();
    }

    public static boolean isValidDetailJobNumber(String raw) {
        if (raw == null) return false;
        String s = raw.trim();
        return !s.isEmpty() && VALID_DETAIL_NUMBER.matcher(s).matches();
    }

    /**
     * 提取智联职位编号对应的纯数字后缀（如 {@code CCL1234567890J90000000001 -> 90000000001}；
     * 若入参本身就是纯数字 {@code jobId}，则直接返回自身）。
     */
    public static String extractNumericSuffix(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return null;
        if (NUMERIC_ONLY.matcher(s).matches()) {
            return s;
        }
        Matcher m = FULL_CC_NUMBER.matcher(s);
        if (m.matches()) {
            return m.group(1);
        }
        Matcher generic = GENERIC_J_SUFFIX.matcher(s);
        if (generic.matches()) {
            return generic.group(1);
        }
        return null;
    }

    /**
     * 从智联详情 URL 中提取合法的完整职位编号；对拼错的纯数字 {@code /jobdetail/90000000001.htm} 返回 {@code null}。
     */
    public static String extractDetailNumberFromUrl(String rawUrl) {
        String id = extractRawPathId(rawUrl);
        return isValidDetailJobNumber(id) ? id : null;
    }

    /**
     * 判断 URL 是否为历史遗留的纯数字错误详情链接（如 {@code https://www.zhaopin.com/jobdetail/90000000001.htm}）。
     */
    public static boolean isBrokenNumericDetailUrl(String rawUrl) {
        String id = extractRawPathId(rawUrl);
        return isNumericOnlyJobId(id);
    }

    /**
     * 判断 URL 是否为任意畸形智联详情链接（纯数字、缺少 {@code J} 分隔符的错拼编号或会话号拼接等）。
     */
    public static boolean isBrokenDetailUrl(String rawUrl) {
        String id = extractRawPathId(rawUrl);
        return id != null && !isValidDetailJobNumber(id);
    }

    /**
     * 仅在拥有合法完整职位编号时生成官网详情 URL；纯数字或空值一律返回 {@code null}，杜绝构造必 404 链接。
     */
    public static String canonicalDetailUrl(String rawKey) {
        if (!isValidDetailJobNumber(rawKey)) return null;
        return "https://www.zhaopin.com/jobdetail/" + rawKey.trim() + ".htm";
    }

    /**
     * 优先保留合法完整编号，其次回退非空值（如纯数字 jobId）。
     */
    public static String preferFullKey(String first, String second) {
        if (isValidDetailJobNumber(first)) return first.trim();
        if (isValidDetailJobNumber(second)) return second.trim();
        if (first != null && !first.isBlank()) return first.trim();
        if (second != null && !second.isBlank()) return second.trim();
        return null;
    }

    /**
     * 判断两个智联职位键是否指向同一岗位：
     * - 完整编号之间必须严格一致；
     * - 当且仅当一侧为完整 {@code CC…J<digits>} 编号、另一侧为纯数字 {@code <digits>} 时，按数字后缀匹配。
     */
    public static boolean matchesKey(String a, String b) {
        if (a == null || b == null) return false;
        String ka = a.trim();
        String kb = b.trim();
        if (ka.isEmpty() || kb.isEmpty()) return false;
        if (ka.equals(kb)) return true;
        if (isValidDetailJobNumber(ka) && isNumericOnlyJobId(kb)) {
            return kb.equals(extractNumericSuffix(ka));
        }
        if (isValidDetailJobNumber(kb) && isNumericOnlyJobId(ka)) {
            return ka.equals(extractNumericSuffix(kb));
        }
        return false;
    }

    private static String extractRawPathId(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        String trimmed = rawUrl.trim();
        URI uri;
        try {
            uri = URI.create(trimmed);
        } catch (IllegalArgumentException e) {
            return null;
        }
        String host = uri.getHost() == null ? "" : uri.getHost().toLowerCase(Locale.ROOT);
        if (!host.isEmpty() && !host.equals("zhaopin.com") && !host.endsWith(".zhaopin.com")) {
            return null;
        }
        String path = uri.getPath();
        if (path == null || path.isBlank()) return null;
        Matcher m = "jobs.zhaopin.com".equals(host)
                ? LEGACY_PATH.matcher(path)
                : DETAIL_PATH.matcher(path);
        return m.matches() ? m.group(1).trim() : null;
    }
}
