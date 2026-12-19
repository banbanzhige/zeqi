package com.zeqi.application.gxrc;

import java.net.URI;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 广西人才网（gxrc）规范化岗位键工具。
 * <p>
 * 仅接受标准带连字符 UUID、32 位十六进制串或已规范的 {@code gxrc:<32位hex>}，统一输出 {@code gxrc:<32位小写hex>}；
 * 严格拒绝空值、全零 UUID、纯数字短编号、含追踪参数或畸形输入，绝不凭数字 positionID 造键。
 */
public final class GxrcJobKey {

    public static final String PREFIX = "gxrc:";
    public static final String DETAIL_URL_PREFIX = "https://www.gxrc.com/jobDetail/";
    private static final String ALL_ZERO_HEX = "00000000000000000000000000000000";

    private static final Pattern HEX32 = Pattern.compile("^[0-9a-fA-F]{32}$");
    private static final Pattern UUID_DASHED = Pattern.compile(
            "^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$"
    );
    private static final Pattern DETAIL_PATH = Pattern.compile(
            "^/jobDetail/([0-9a-fA-F]{32}|[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})/?$",
            Pattern.CASE_INSENSITIVE
    );

    private GxrcJobKey() {}

    /**
     * 归一化任意合法输入为 {@code gxrc:<32位小写hex>}；非法输入返回 {@code null}。
     */
    public static String normalize(String raw) {
        String hex = extractGuidHex(raw);
        return hex != null ? PREFIX + hex : null;
    }

    /**
     * 提取规范化的 32 位小写无连字符十六进制 GUID；非法或全零返回 {@code null}。
     */
    public static String extractGuidHex(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        if (trimmed.regionMatches(true, 0, PREFIX, 0, PREFIX.length())) {
            trimmed = trimmed.substring(PREFIX.length()).trim();
        }
        String candidate;
        if (HEX32.matcher(trimmed).matches()) {
            candidate = trimmed.toLowerCase(Locale.ROOT);
        } else if (UUID_DASHED.matcher(trimmed).matches()) {
            candidate = trimmed.replace("-", "").toLowerCase(Locale.ROOT);
        } else {
            return null;
        }
        if (ALL_ZERO_HEX.equals(candidate)) {
            return null;
        }
        return candidate;
    }

    /**
     * 从广西人才网同域详情 URL（自动剔除 trackingGuid 等查询串）提取 32 位小写 GUID；不合法或非详情路径返回 {@code null}。
     */
    public static String extractGuidFromDetailUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) return null;
        String trimmed = rawUrl.trim();
        try {
            URI uri = URI.create(trimmed);
            if (uri.isAbsolute()) {
                String scheme = uri.getScheme();
                String host = uri.getHost();
                if ((!"https".equalsIgnoreCase(scheme) && !"http".equalsIgnoreCase(scheme))
                        || host == null || uri.getUserInfo() != null) {
                    return null;
                }
                String lowerHost = host.toLowerCase(Locale.ROOT);
                if (!lowerHost.equals("gxrc.com") && !lowerHost.endsWith(".gxrc.com")) {
                    return null;
                }
            }
            String path = uri.getPath();
            if (path == null || path.isBlank()) return null;
            Matcher m = DETAIL_PATH.matcher(path);
            if (!m.matches()) return null;
            return extractGuidHex(m.group(1));
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    /**
     * 构造去除追踪参数的规范化详情原链接。
     */
    public static String canonicalDetailUrl(String rawKeyOrGuid) {
        String hex = extractGuidHex(rawKeyOrGuid);
        return hex != null ? DETAIL_URL_PREFIX + hex : null;
    }

    /**
     * 判断两个键或 GUID 是否指向同一广西人才网岗位。
     */
    public static boolean matches(String a, String b) {
        String normA = normalize(a);
        if (normA == null) return false;
        String normB = normalize(b);
        return normA.equals(normB);
    }
}
