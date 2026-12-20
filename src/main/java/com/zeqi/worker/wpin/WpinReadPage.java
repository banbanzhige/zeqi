package com.zeqi.worker.wpin;

import com.microsoft.playwright.Page;
import com.zeqi.worker.manager.BackgroundReads;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.WaitUntilState;

import java.net.URI;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public record WpinReadPage(boolean ok, int statusCode, String finalUrl, String title, String html) {
    private static final String HOST = "www.wpinjobs.com";
    private static final Pattern LOGIN_FORM = Pattern.compile(
            "(?is)<form\\b[^>]*\\saction\\s*=\\s*[\"'](?:https://www\\.wpinjobs\\.com)?/members/(?:login|register)[^\"']*[\"']");

    public static WpinReadPage navigate(Page page, String url, int waitMs) {
        if (!isSameOrigin(url)) return unavailable();
        try {
            int status = BackgroundReads.active() ? BackgroundReads.navigate(page, url, 25) : BackgroundReads.read(() -> {
                Response response = page.navigate(url, new Page.NavigateOptions()
                        .setTimeout(25_000).setWaitUntil(WaitUntilState.DOMCONTENTLOADED));
                return response == null ? 0 : response.status();
            });
            if (waitMs > 0) BackgroundReads.pause(page, waitMs);
            return BackgroundReads.read(() -> {
                String landing = page.url();
                if (!isSameOrigin(landing)) return new WpinReadPage(false, status, landing, "", "");
                return new WpinReadPage(status >= 200 && status < 300, status, landing, page.title(), page.content());
            });
        } catch (Exception e) {
            return unavailable();
        }
    }

    public static WpinReadPage fetchInPage(Page page, String url) {
        if (!isSameOrigin(url)) return unavailable();
        try {
            Object raw = BackgroundReads.evaluate(page, """
                    async (url) => {
                      const controller = new AbortController();
                      const timer = setTimeout(() => controller.abort(), 12000);
                      try {
                        const response = await fetch(url, {
                          credentials: 'include',
                          mode: 'same-origin',
                          signal: controller.signal,
                          headers: { 'Accept': 'text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8' }
                        });
                        const finalUrl = response.url;
                        if (!finalUrl || new URL(finalUrl).origin !== new URL(url).origin) {
                          return { ok: false, statusCode: response.status, finalUrl, html: '' };
                        }
                        return { ok: response.ok, statusCode: response.status, finalUrl, html: await response.text() };
                      } catch (e) {
                        return { ok: false, statusCode: 0, finalUrl: '', html: '' };
                      } finally {
                        clearTimeout(timer);
                      }
                    }
                    """, url);
            if (raw instanceof Map<?, ?> response) {
                int status = response.get("statusCode") instanceof Number number ? number.intValue() : 0;
                String landing = response.get("finalUrl") instanceof String value ? value : "";
                boolean sameOrigin = isSameOrigin(landing);
                String html = sameOrigin && response.get("html") instanceof String value ? value : "";
                return new WpinReadPage(sameOrigin && Boolean.TRUE.equals(response.get("ok")), status, landing, "", html);
            }
        } catch (Exception ignored) {
            // The caller can choose to retry this read by navigation.
        }
        return unavailable();
    }

    static WpinReadPage readInPage(Page page, String url) {
        WpinReadPage fetched = fetchInPage(page, url);
        return fetched.statusCode() == 0 ? navigate(page, url, 500) : fetched;
    }

    public boolean isSuccess() {
        return ok && statusCode == 200 && html != null && !html.isBlank();
    }

    public boolean isAtPath(String path) {
        return path != null && path.equals(sameOriginPath(finalUrl));
    }

    public boolean isLoginPage() {
        return isLoginPage(finalUrl, html);
    }

    static boolean isLoginPage(String url, String body) {
        return isLoginUrl(url) || (isSameOrigin(url) && body != null && LOGIN_FORM.matcher(body).find());
    }

    public boolean isRiskPage() {
        return WpinCollector.isAliyunWafOrSliderPage(finalUrl, title, html);
    }

    static boolean isLoginUrl(String url) {
        String path = sameOriginPath(url);
        if (path == null) return false;
        String lower = path.toLowerCase(Locale.ROOT);
        return lower.startsWith("/members/login") || lower.startsWith("/members/register");
    }

    static boolean isSameOrigin(String url) {
        return sameOriginPath(url) != null;
    }

    static String sameOriginPath(String url) {
        if (url == null || url.isBlank()) return null;
        try {
            URI uri = URI.create(url);
            String path = uri.getPath();
            if (!"https".equalsIgnoreCase(uri.getScheme()) || !HOST.equalsIgnoreCase(uri.getHost())
                    || uri.getUserInfo() != null || (uri.getPort() != -1 && uri.getPort() != 443)
                    || path == null || path.indexOf('\\') >= 0 || !path.equals(uri.normalize().getPath())) {
                return null;
            }
            for (String segment : path.split("/")) {
                if (".".equals(segment) || "..".equals(segment)) return null;
            }
            return path;
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static String elementBody(String html, Matcher opening) {
        String tag = Pattern.quote(opening.group(1));
        Matcher tags = Pattern.compile("(?is)<\\s*(/?)" + tag + "(?=\\s|/?>)[^>]*>").matcher(html);
        tags.region(opening.end(), html.length());
        int depth = 1;
        while (tags.find()) {
            depth += tags.group(1).isEmpty() ? 1 : -1;
            if (depth == 0) return html.substring(opening.end(), tags.start());
        }
        return null;
    }

    private static WpinReadPage unavailable() {
        return new WpinReadPage(false, 0, "", "", "");
    }
}
