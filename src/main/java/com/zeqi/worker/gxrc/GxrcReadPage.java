package com.zeqi.worker.gxrc;

import com.microsoft.playwright.Page;
import com.zeqi.worker.manager.BackgroundReads;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;
import com.zeqi.application.gxrc.GxrcJobKey;

import java.net.URI;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 广西人才网（gxrc）同源只读页面访问与在招/下线/风控判定工具。
 * <p>
 * 严格遵循三域隔离（s.gxrc.com / www.gxrc.com / my.gxrc.com）：
 * - 逐次校验目标协议与主机，禁止从搜索标签直接跨源读详情或手工拼接凭据；
 * - 停招核验仅在同源落至 {@code /NoPosition/<数字>} 且命中过期文案、无编号冲突时返回 CLOSED，
 *   绝不把裸 {@code /NoPosition}、登录页、验证码、空壳或正文偶现文本误判为停招。
 */
public record GxrcReadPage(boolean ok, int statusCode, String finalUrl, String title, String body) {

    public static final String HOST_SEARCH = "s.gxrc.com";
    public static final String HOST_WWW = "www.gxrc.com";
    public static final String HOST_MY = "my.gxrc.com";

    public enum AvailabilityVerdict {
        ACTIVE,
        CLOSED,
        NOT_LOGGED_IN,
        RISK_PAUSED,
        UNKNOWN
    }

    private static final Pattern NO_POSITION_WITH_ID_PATH = Pattern.compile("^/NoPosition/(\\d+)/?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern EXPIRY_COPY_PATTERN = Pattern.compile(
            "该职位已过期|职位已过期|该职位已下线|职位已下线|已停止招聘|停止招聘|该职位不存在|职位已失效|职位已关闭|职位已被删除"
    );
    private static final Pattern RISK_CHALLENGE_PATTERN = Pattern.compile(
            "(?i)geetest|gt_slider|nc_1_n1z|aliyun-waf|captcha-verify|安全验证|滑动验证|请完成验证|访问过于频繁|请求过于频繁|人机验证"
    );
    private static final Pattern LOGIN_FORM_PATTERN = Pattern.compile(
            "(?is)<form\\b[^>]*\\saction\\s*=\\s*[\"'][^\"']*(?:/login|/Account/Login)[^\"']*[\"']"
    );
    private static final Pattern ACTIVE_DETAIL_STRUCTURE_PATTERN = Pattern.compile(
            "(?is)id=[\"']examineSensitiveWordsContent[\"']|class=[\"'][^\"']*\\bpos-wrap\\b[^\"']*[\"']|id=[\"']jobDeliveryButton[\"']"
    );

    public static GxrcReadPage navigateSameOrigin(Page page, String url, String expectedHost, int waitMs) {
        if (page == null || !isSameOriginHost(url, expectedHost)) return unavailable();
        try {
            int status = BackgroundReads.active() ? BackgroundReads.navigate(page, url, 25) : BackgroundReads.read(() -> {
                Response resp = page.navigate(url, new Page.NavigateOptions()
                        .setTimeout(25_000).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                return resp == null ? 0 : resp.status();
            });
            if (waitMs > 0) BackgroundReads.pause(page, waitMs);
            return BackgroundReads.read(() -> {
                String landed = safeUrl(page);
                String title = safeTitle(page);
                if (!isAllowedGxrcHost(landed)) return new GxrcReadPage(false, status, landed, title, "");
                return new GxrcReadPage(status >= 200 && status < 300, status, landed, title, safeContent(page));
            });
        } catch (Exception e) {
            return unavailable();
        }
    }

    public static GxrcReadPage fetchHtmlSameOrigin(Page page, String url, String expectedHost) {
        if (page == null || !isSameOriginHost(url, expectedHost)) return unavailable();
        try {
            String currentUrl = BackgroundReads.read(() -> safeUrl(page));
            if (!isSameOriginHost(currentUrl, expectedHost)) {
                return navigateSameOrigin(page, url, expectedHost, 500);
            }
            Object raw = BackgroundReads.evaluate(page, """
                    async (targetUrl) => {
                      const controller = new AbortController();
                      const timer = setTimeout(() => controller.abort(), 15000);
                      try {
                        const resp = await fetch(targetUrl, {
                          method: 'GET',
                          credentials: 'include',
                          mode: 'same-origin',
                          redirect: 'follow',
                          signal: controller.signal,
                          headers: { 'Accept': 'text/html,application/xhtml+xml,*/*;q=0.8' }
                        });
                        const finalUrl = resp.url || targetUrl;
                        if (new URL(finalUrl).origin !== new URL(targetUrl).origin) {
                          return { ok: false, statusCode: resp.status, finalUrl, body: '' };
                        }
                        return { ok: resp.ok, statusCode: resp.status, finalUrl, body: await resp.text() };
                      } catch (e) {
                        return { ok: false, statusCode: 0, finalUrl: '', body: '' };
                      } finally {
                        clearTimeout(timer);
                      }
                    }
                    """, url);
            return parseEvalResult(raw, expectedHost);
        } catch (Exception e) {
            return unavailable();
        }
    }

    public static GxrcReadPage postJsonSameOrigin(Page page, String url, String expectedHost, String jsonBody) {
        if (page == null || !isSameOriginHost(url, expectedHost) || jsonBody == null) return unavailable();
        try {
            String currentUrl = BackgroundReads.read(() -> safeUrl(page));
            if (!isSameOriginHost(currentUrl, expectedHost)) {
                var landed = navigateSameOrigin(page, "https://" + expectedHost + "/", expectedHost, 400);
                if (!isSameOriginHost(landed.finalUrl(), expectedHost)) return landed;
            }
            Object raw = BackgroundReads.evaluate(page, """
                    async ([targetUrl, payload]) => {
                      const controller = new AbortController();
                      const timer = setTimeout(() => controller.abort(), 15000);
                      try {
                        const resp = await fetch(targetUrl, {
                          method: 'POST',
                          credentials: 'include',
                          mode: 'same-origin',
                          redirect: 'follow',
                          signal: controller.signal,
                          headers: {
                            'Content-Type': 'application/json-patch+json',
                            'Accept': 'application/json, text/plain, */*'
                          },
                          body: payload
                        });
                        const finalUrl = resp.url || targetUrl;
                        return { ok: resp.ok, statusCode: resp.status, finalUrl, body: await resp.text() };
                      } catch (e) {
                        return { ok: false, statusCode: 0, finalUrl: '', body: '' };
                      } finally {
                        clearTimeout(timer);
                      }
                    }
                    """, List.of(url, jsonBody));
            return parseEvalResult(raw, expectedHost);
        } catch (Exception e) {
            return unavailable();
        }
    }

    public static GxrcReadPage getJsonSameOrigin(Page page, String url, String expectedHost) {
        if (page == null || !isSameOriginHost(url, expectedHost)) return unavailable();
        try {
            String currentUrl = BackgroundReads.read(() -> safeUrl(page));
            if (!isSameOriginHost(currentUrl, expectedHost)) {
                return unavailable();
            }
            Object raw = BackgroundReads.evaluate(page, """
                    async (targetUrl) => {
                      const controller = new AbortController();
                      const timer = setTimeout(() => controller.abort(), 10000);
                      try {
                        const resp = await fetch(targetUrl, {
                          method: 'GET',
                          credentials: 'include',
                          mode: 'same-origin',
                          redirect: 'follow',
                          signal: controller.signal,
                          headers: { 'Accept': 'application/json, text/plain, */*' }
                        });
                        const finalUrl = resp.url || targetUrl;
                        return { ok: resp.ok, statusCode: resp.status, finalUrl, body: await resp.text() };
                      } catch (e) {
                        return { ok: false, statusCode: 0, finalUrl: '', body: '' };
                      } finally {
                        clearTimeout(timer);
                      }
                    }
                    """, url);
            return parseEvalResult(raw, expectedHost);
        } catch (Exception e) {
            return unavailable();
        }
    }

    public static GxrcReadPage postEmptySameOrigin(Page page, String url, String expectedHost) {
        if (page == null || !isSameOriginHost(url, expectedHost)) return unavailable();
        try {
            String currentUrl = BackgroundReads.read(() -> safeUrl(page));
            if (!isSameOriginHost(currentUrl, expectedHost)) {
                return unavailable();
            }
            Object raw = BackgroundReads.evaluate(page, """
                    async (targetUrl) => {
                      const controller = new AbortController();
                      const timer = setTimeout(() => controller.abort(), 10000);
                      try {
                        const resp = await fetch(targetUrl, {
                          method: 'POST',
                          credentials: 'include',
                          mode: 'same-origin',
                          redirect: 'follow',
                          signal: controller.signal,
                          headers: { 'Accept': 'application/json, text/plain, */*', 'X-Requested-With': 'XMLHttpRequest' }
                        });
                        const finalUrl = resp.url || targetUrl;
                        return { ok: resp.ok, statusCode: resp.status, finalUrl, body: await resp.text() };
                      } catch (e) {
                        return { ok: false, statusCode: 0, finalUrl: '', body: '' };
                      } finally {
                        clearTimeout(timer);
                      }
                    }
                    """, url);
            return parseEvalResult(raw, expectedHost);
        } catch (Exception e) {
            return unavailable();
        }
    }

    /**
     * 严格判定广西人才网单岗详情页的在招/停招/登录/风控状态（M2.5 / 调研 3.4）。
     */
    public static AvailabilityVerdict evaluateDetailAvailability(
            String expectedGuidHex,
            String knownNumericPositionId,
            String finalUrl,
            int statusCode,
            String title,
            String html
    ) {
        String normGuid = GxrcJobKey.extractGuidHex(expectedGuidHex);
        if (normGuid == null) {
            return AvailabilityVerdict.UNKNOWN;
        }
        if (statusCode == 401 || isLoginUrl(finalUrl)
                || (isAllowedGxrcHost(finalUrl) && html != null && LOGIN_FORM_PATTERN.matcher(html).find())) {
            return AvailabilityVerdict.NOT_LOGGED_IN;
        }
        if (statusCode == 403 || statusCode == 429 || isRiskOrChallengePage(finalUrl, title, html)) {
            return AvailabilityVerdict.RISK_PAUSED;
        }
        if (statusCode != 200 || html == null || html.isBlank() || !isSameOriginHost(finalUrl, HOST_WWW)) {
            return AvailabilityVerdict.UNKNOWN;
        }

        String path = safePath(finalUrl);
        if (path == null) {
            return AvailabilityVerdict.UNKNOWN;
        }

        // 1. 停招判定：必须落到同源 /NoPosition/<digits>（裸 /NoPosition 返回 UNKNOWN），有过期文案，且与已知数字 ID 无冲突
        Matcher noPos = NO_POSITION_WITH_ID_PATH.matcher(path);
        if (noPos.matches()) {
            String noPosId = noPos.group(1);
            if (isNonZeroNumeric(knownNumericPositionId) && !knownNumericPositionId.trim().equals(noPosId)) {
                return AvailabilityVerdict.UNKNOWN;
            }
            if (EXPIRY_COPY_PATTERN.matcher(html).find() && !ACTIVE_DETAIL_STRUCTURE_PATTERN.matcher(html).find()) {
                return AvailabilityVerdict.CLOSED;
            }
            return AvailabilityVerdict.UNKNOWN;
        }

        // 2. 在招判定：最终 URL 仍为同岗位 /jobDetail/<matching-guid> 且具备详情结构
        String landedGuid = GxrcJobKey.extractGuidFromDetailUrl(finalUrl);
        if (landedGuid != null && landedGuid.equals(normGuid)
                && ACTIVE_DETAIL_STRUCTURE_PATTERN.matcher(html).find()) {
            return AvailabilityVerdict.ACTIVE;
        }

        return AvailabilityVerdict.UNKNOWN;
    }

    public static boolean isSameOriginHost(String url, String expectedHost) {
        if (url == null || url.isBlank() || expectedHost == null || expectedHost.isBlank()) return false;
        try {
            URI uri = URI.create(url.trim());
            if (!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme())) {
                return false;
            }
            if (uri.getUserInfo() != null) return false;
            String host = uri.getHost();
            return host != null && host.equalsIgnoreCase(expectedHost.trim());
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static boolean isAllowedGxrcHost(String url) {
        if (url == null || url.isBlank()) return false;
        try {
            URI uri = URI.create(url.trim());
            if ((!"https".equalsIgnoreCase(uri.getScheme()) && !"http".equalsIgnoreCase(uri.getScheme()))
                    || uri.getUserInfo() != null || uri.getHost() == null) {
                return false;
            }
            String host = uri.getHost().toLowerCase(Locale.ROOT);
            return host.equals("gxrc.com") || host.endsWith(".gxrc.com");
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    public static boolean isLoginUrl(String url) {
        if (!isAllowedGxrcHost(url)) return false;
        String path = safePath(url);
        if (path == null) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.startsWith("/login") || lower.startsWith("/account/login") || lower.contains("/passport/login");
    }

    public static boolean isRiskOrChallengePage(String url, String title, String body) {
        if (url != null) {
            String lowerUrl = url.toLowerCase(Locale.ROOT);
            if (lowerUrl.contains("captcha") || lowerUrl.contains("geetest") || lowerUrl.contains("verify")) {
                return true;
            }
        }
        if (title != null && RISK_CHALLENGE_PATTERN.matcher(title).find()) {
            return true;
        }
        if (body != null && body.length() < 12000 && RISK_CHALLENGE_PATTERN.matcher(body).find()
                && !ACTIVE_DETAIL_STRUCTURE_PATTERN.matcher(body).find()) {
            return true;
        }
        return false;
    }

    private static GxrcReadPage parseEvalResult(Object raw, String expectedHost) {
        if (!(raw instanceof Map<?, ?> map)) return unavailable();
        int status = map.get("statusCode") instanceof Number n ? n.intValue() : 0;
        String landing = map.get("finalUrl") instanceof String s ? s : "";
        String body = map.get("body") instanceof String s ? s : "";
        boolean sameHost = isSameOriginHost(landing, expectedHost);
        boolean ok = sameHost && Boolean.TRUE.equals(map.get("ok"));
        return new GxrcReadPage(ok, status, landing, "", isAllowedGxrcHost(landing) ? body : "");
    }

    private static String safePath(String url) {
        try {
            URI uri = URI.create(url.trim());
            String path = uri.getPath();
            if (path == null || path.indexOf('\\') >= 0) return null;
            return path;
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isNonZeroNumeric(String s) {
        if (s == null || s.isBlank()) return false;
        String t = s.trim();
        return t.matches("\\d+") && !t.matches("0+");
    }

    private static String safeUrl(Page page) {
        try { return page.url() != null ? page.url() : ""; } catch (Exception e) { return ""; }
    }

    private static String safeTitle(Page page) {
        try { return page.title() != null ? page.title() : ""; } catch (Exception e) { return ""; }
    }

    private static String safeContent(Page page) {
        try { return page.content() != null ? page.content() : ""; } catch (Exception e) { return ""; }
    }

    private static GxrcReadPage unavailable() {
        return new GxrcReadPage(false, 0, "", "", "");
    }
}
