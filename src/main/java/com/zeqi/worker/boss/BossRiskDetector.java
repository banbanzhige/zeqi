package com.zeqi.worker.boss;

import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;

import java.net.URI;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Boss直聘风控/安全验证与账户受限（403）统一识别真源。
 * <p>
 * // [PIT-12] Boss 账号异常限制跳转至 /web/passport/zp/403.html（含恢复时间，最长可达 72h），
 * 必须纳入全链路风控识别与冷却保护，严禁误判为已登录或当作普通单入口失败持续重试（2026-12-26 真机实证）。
 */
public final class BossRiskDetector {

    /** 动态解析出的平台恢复时间最大允许冷却天数，防止异常页面文案导致永久锁死 */
    public static final long MAX_DYNAMIC_COOLDOWN_DAYS = 14L;
    /** 到达平台声明恢复时间后的安全缓冲分钟数，避免压秒抢跑再次撞风控 */
    public static final long RECOVERY_BUFFER_MINUTES = 5L;

    private static final double ACCOUNT_RESTRICTED_TEXT_TIMEOUT_MS = 1_500.0;
    private static final int MAX_BODY_INSPECT_CHARS = 1200;
    private static final DateTimeFormatter DISPLAY_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    /** 匹配 403 页面上的恢复时间，如「将于 2026-12-28 20:37 恢复正常」或「2026/12/28 20:37:00 恢复」 */
    private static final Pattern RECOVERY_TIME_PATTERN = Pattern.compile(
            "(?:将于|预计|至)?\\s*(20\\d{2})[-/年.](\\d{1,2})[-/月.](\\d{1,2})日?\\s+(\\d{1,2}):(\\d{2})(?::(\\d{2}))?\\s*(?:恢复|解封|解除)?"
    );

    public record RiskInspection(
            boolean riskHit,
            boolean accountRestricted,
            Instant cooldownUntil,
            String reason
    ) {
        public static final RiskInspection NONE = new RiskInspection(false, false, null, null);
    }

    private BossRiskDetector() {}

    /**
     * 判断是否为 Boss 任一风控/安全验证/账户受限（403）页面 URL（全仓库单一真源）。
     */
    public static boolean isBossRiskUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        String base = stripQueryAndFragment(rawUrl).toLowerCase(Locale.ROOT);
        if (!isBossHostOrRelativePath(rawUrl, base)) {
            return false;
        }
        return base.contains("/web/user/safe/verify-slider")
                || base.contains("/web/passport/zp/verify")
                || base.contains("/web/passport/zp/security")
                || base.contains("/web/passport/zp/403")
                || base.contains("security-check")
                || base.contains("sec.zhipin.com");
    }

    /**
     * 判断是否为 Boss 账户访问受限 403 页面（区别于可通过滑块解除的临时人机验证）。
     */
    public static boolean isBossAccountRestrictedUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank()) {
            return false;
        }
        String base = stripQueryAndFragment(rawUrl).toLowerCase(Locale.ROOT);
        if (!isBossHostOrRelativePath(rawUrl, base)) {
            return false;
        }
        return base.contains("/web/passport/zp/403");
    }

    /**
     * 判断页面可见文案是否明确提示 Boss 账户受限（兜底防护，防止路径改版）。
     */
    public static boolean isBossAccountRestrictedText(String pageText) {
        if (pageText == null || pageText.isBlank()) {
            return false;
        }
        return pageText.contains("您的账户存在异常行为")
                || pageText.contains("已暂时被限制访问")
                || (pageText.contains("访问受限") && pageText.contains("恢复正常"));
    }

    /**
     * 从 Boss 403 页面文案中提取声明的恢复时间，并做合理边界裁剪（晚于 now 且不超过 14 天）。
     */
    public static Optional<Instant> extractAccountRestrictedRecoveryTime(String pageText, Instant now, ZoneId zone) {
        if (pageText == null || pageText.isBlank()) {
            return Optional.empty();
        }
        Instant refNow = now != null ? now : Instant.now();
        ZoneId effectiveZone = zone != null ? zone : ZoneId.systemDefault();
        Matcher matcher = RECOVERY_TIME_PATTERN.matcher(pageText);
        while (matcher.find()) {
            try {
                int year = Integer.parseInt(matcher.group(1));
                int month = Integer.parseInt(matcher.group(2));
                int day = Integer.parseInt(matcher.group(3));
                int hour = Integer.parseInt(matcher.group(4));
                int minute = Integer.parseInt(matcher.group(5));
                int second = matcher.group(6) != null ? Integer.parseInt(matcher.group(6)) : 0;
                LocalDateTime parsed = LocalDateTime.of(year, month, day, hour, minute, second);
                Instant candidate = parsed.atZone(effectiveZone).toInstant();
                if (!candidate.isAfter(refNow)) {
                    continue;
                }
                Instant maxUntil = refNow.plus(Duration.ofDays(MAX_DYNAMIC_COOLDOWN_DAYS));
                Instant buffered = candidate.plus(Duration.ofMinutes(RECOVERY_BUFFER_MINUTES));
                return Optional.of(buffered.isAfter(maxUntil) ? maxUntil : buffered);
            } catch (Exception ignored) {
                // 跳过非法日期数字
            }
        }
        return Optional.empty();
    }

    public static Optional<Instant> extractAccountRestrictedRecoveryTime(String pageText, Instant now) {
        return extractAccountRestrictedRecoveryTime(pageText, now, ZoneId.systemDefault());
    }

    /**
     * 基于页面 URL（及命中 403 时的限时文本读取）生成结构化风控检出结果。
     * <p>
     * 严禁使用无超时的 {@code page.evaluate()}，且仅在已确认命中 403 URL 时才读取有限时长的 body 文本。
     */
    public static RiskInspection inspectPage(Page page) {
        if (page == null) {
            return RiskInspection.NONE;
        }
        String url;
        try {
            if (page.isClosed()) {
                return RiskInspection.NONE;
            }
            url = page.url();
        } catch (Exception e) {
            return RiskInspection.NONE;
        }
        if (!isBossRiskUrl(url)) {
            return RiskInspection.NONE;
        }
        if (!isBossAccountRestrictedUrl(url)) {
            return new RiskInspection(
                    true,
                    false,
                    null,
                    "触发 Boss 安全验证，已自动暂停监控，请完成滑块验证后点击「立即扫描」或重新保存配置恢复"
            );
        }
        Instant now = Instant.now();
        String bodyText = readLimitedBodyText(page);
        Instant cooldownUntil = extractAccountRestrictedRecoveryTime(bodyText, now).orElse(null);
        String reason = buildAccountRestrictedPauseReason(cooldownUntil, ZoneId.systemDefault());
        return new RiskInspection(true, true, cooldownUntil, reason);
    }

    public static String buildAccountRestrictedPauseReason(Instant cooldownUntil, ZoneId zone) {
        if (cooldownUntil != null) {
            ZoneId effectiveZone = zone != null ? zone : ZoneId.systemDefault();
            Instant displayTarget = cooldownUntil.minus(Duration.ofMinutes(RECOVERY_BUFFER_MINUTES));
            String formatted = LocalDateTime.ofInstant(displayTarget, effectiveZone).format(DISPLAY_FMT);
            return "Boss直聘提示账户访问受限（403），预计 " + formatted + " 恢复正常，已自动暂停监控与后台同步，请勿频繁刷新并等待恢复";
        }
        return "Boss直聘提示账户访问受限（403），已自动暂停监控与后台同步，请勿频繁刷新并等待官方恢复";
    }

    private static String readLimitedBodyText(Page page) {
        try {
            Locator body = page.locator("body");
            if (body == null) {
                return "";
            }
            String text = body.first().textContent(
                    new Locator.TextContentOptions().setTimeout(ACCOUNT_RESTRICTED_TEXT_TIMEOUT_MS));
            if (text == null) {
                return "";
            }
            return text.length() <= MAX_BODY_INSPECT_CHARS ? text : text.substring(0, MAX_BODY_INSPECT_CHARS);
        } catch (Exception ignored) {
            return "";
        }
    }

    private static boolean isBossHostOrRelativePath(String rawUrl, String baseLower) {
        if (baseLower.startsWith("/")) {
            return true;
        }
        try {
            URI uri = URI.create(rawUrl.trim());
            String host = uri.getHost();
            if (host != null && !host.isBlank()) {
                String lowerHost = host.toLowerCase(Locale.ROOT);
                return "zhipin.com".equals(lowerHost) || lowerHost.endsWith(".zhipin.com");
            }
        } catch (Exception ignored) {
            // 兜底检查字符串包含 zhipin.com
        }
        return baseLower.contains("zhipin.com");
    }

    private static String stripQueryAndFragment(String rawUrl) {
        String s = rawUrl.trim();
        int q = s.indexOf('?');
        int h = s.indexOf('#');
        int cut = -1;
        if (q >= 0 && h >= 0) cut = Math.min(q, h);
        else if (q >= 0) cut = q;
        else if (h >= 0) cut = h;
        return cut >= 0 ? s.substring(0, cut) : s;
    }
}
