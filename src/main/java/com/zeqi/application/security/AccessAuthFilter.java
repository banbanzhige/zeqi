package com.zeqi.application.security;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseCookie;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * 全端统一 Web 访问密码锁 Servlet 过滤器。
 * <p>
 * 职责边界：
 * <ol>
 *     <li>入口强制清空 {@link LocalAccessGuard#AUTH_VERIFIED_ATTR}，杜绝伪造或 forward 串扰；</li>
 *     <li>始终放行前端静态资源、{@code OPTIONS} 预检、{@code GET /api/health}、{@code POST /api/system/shutdown}
 *         （桌面壳随机 Token 停机）、本机回环的 {@code GET /api/diagnostics/echo-headers}（体检指纹探针）
 *         以及登录/首启设密接口；</li>
 *     <li>配置文件损坏时严格 Fail-Closed 返回 401 {@code AUTH_CONFIG_CORRUPTED}；</li>
 *     <li>当密码锁处于启用态时，拦截未认证的 {@code /api/**} 返回 {@code 401}，对已认证写请求校验
 *         {@code X-ZeQi-Request: 1} 防止跨站 CSRF（兼容反代 HTTPS 零误杀），在触发服务端滑动续期时同步写回
 *         最新 {@code Set-Cookie}，并登记异步/SSE 长连接以便会话注销时同步断开；</li>
 *     <li>桌面端默认未开锁时不做拦截、不打标，所有敏感接口维持原有本机回环限制，零行为变更。</li>
 * </ol>
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 50)
public class AccessAuthFilter extends OncePerRequestFilter {

    /** 仅由服务端 {@link AccessAuthFilter} 鉴权通过后写入的当前会话哈希属性键（供 WebSocket 绑定撤销） */
    public static final String AUTH_SESSION_HASH_ATTR = "com.zeqi.security.AUTH_SESSION_HASH";

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Set<String> WRITE_METHODS = Set.of("POST", "PUT", "DELETE", "PATCH");

    private final AuthLockService authLockService;

    public AccessAuthFilter(AuthLockService authLockService) {
        this.authLockService = authLockService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        request.removeAttribute(LocalAccessGuard.AUTH_VERIFIED_ATTR);
        request.removeAttribute(AUTH_SESSION_HASH_ATTR);

        String method = request.getMethod() != null ? request.getMethod().toUpperCase() : "GET";
        if ("OPTIONS".equals(method)) {
            filterChain.doFilter(request, response);
            return;
        }

        String path = normalizePath(request);
        String servletResolved = normalizeServletPath(request);
        boolean protectedPath = isProtectedPath(path) || isProtectedPath(servletResolved);
        if (!protectedPath) {
            filterChain.doFilter(request, response);
            return;
        }
        String effectivePath = isProtectedPath(path) ? path : servletResolved;

        // 显式通过 ZEQI_AUTH_MODE=off 关闭密码锁：SERVER 模式交由前置反代鉴权并解锁 LocalAccessGuard
        if (authLockService.isAuthDisabledByConfig()) {
            if (authLockService.isServerMode()) {
                request.setAttribute(LocalAccessGuard.AUTH_VERIFIED_ATTR, Boolean.TRUE);
            }
            filterChain.doFilter(request, response);
            return;
        }

        // 公共与系统基础设施白名单
        if (isPublicApiEndpoint(method, effectivePath, request)) {
            filterChain.doFilter(request, response);
            return;
        }

        // 密码锁未开启（DEV/DESKTOP 默认态）：保持零干预，交由原有本机回环守卫处理，但仍追踪异步流以便后续开锁时撤销
        if (!authLockService.isLockActive()) {
            filterChain.doFilter(request, response);
            trackAsyncStreamIfStarted(request, null);
            return;
        }

        // 密码配置文件存在但损坏/不可读：Fail-Closed 拒绝一切业务接口
        if (authLockService.isConfigCorrupted()) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "AUTH_CONFIG_CORRUPTED",
                    "访问密码配置文件已损坏或无法读取，已保持锁定保护，请按指引在本地恢复后重启", true, false, false, true);
            return;
        }

        // 首次启动尚未设密
        if (authLockService.isSetupRequired()) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "AUTH_SETUP_REQUIRED",
                    "请先设置访问密码后再使用择栖工作台", true, true, authLockService.isServerMode(), false);
            return;
        }

        boolean csrfValid = !WRITE_METHODS.contains(method)
                || AuthLockService.CSRF_HEADER_VALUE.equals(request.getHeader(AuthLockService.CSRF_HEADER_NAME));

        // 校验会话 Cookie（仅在 CSRF 头有效时执行滑动续期，避免被拒请求提前消耗续期窗口）
        AuthLockService.AuthRequestOutcome authOutcome =
                authLockService.authenticateRequestWithDetails(request, csrfValid);
        if (!authOutcome.authenticated()) {
            writeJsonError(response, HttpServletResponse.SC_UNAUTHORIZED, "AUTH_LOCKED",
                    "请先输入访问密码解锁工作台", true, false, false, false);
            return;
        }

        // 写请求防 CSRF（SameSite=Lax + 自定义头，兼容局域网与反代 HTTPS）
        if (!csrfValid) {
            writeJsonError(response, HttpServletResponse.SC_FORBIDDEN, "CSRF_HEADER_MISSING",
                    "请求缺少安全校验头，请刷新页面后重试", false, false, false, false);
            return;
        }

        // 服务端触发滑动续期时，同步刷新浏览器 Cookie 的 Max-Age
        if (authOutcome.cookieNeedsRefresh() && authOutcome.rawToken() != null) {
            ResponseCookie refreshed = authLockService.buildSessionCookie(
                    authOutcome.rawToken(), authOutcome.rememberMe(), request);
            response.addHeader(HttpHeaders.SET_COOKIE, refreshed.toString());
        }

        request.setAttribute(LocalAccessGuard.AUTH_VERIFIED_ATTR, Boolean.TRUE);
        if (authOutcome.sessionTokenHash() != null) {
            request.setAttribute(AUTH_SESSION_HASH_ATTR, authOutcome.sessionTokenHash());
        }
        filterChain.doFilter(request, response);
        trackAsyncStreamIfStarted(request, authOutcome.sessionTokenHash());
    }

    private void trackAsyncStreamIfStarted(HttpServletRequest request, String sessionTokenHash) {
        if (!request.isAsyncStarted()) {
            return;
        }
        try {
            authLockService.registerAsyncStream(sessionTokenHash, request.getAsyncContext());
        } catch (IllegalStateException ignored) {
            // 异步上下文可能已在其他线程完成
        }
    }

    private boolean isPublicApiEndpoint(String method, String path, HttpServletRequest request) {
        if ("GET".equals(method) && "/api/health".equals(path)) {
            return true;
        }
        // Tauri 桌面壳关闭窗口优雅停机使用独立随机 ZEQI_SHUTDOWN_TOKEN + 本机回环把关，不能被 Web 密码锁阻断
        if ("POST".equals(method) && ("/api/system/shutdown".equals(path)
                || path.matches("/api/system/shutdown/(prepare|cancel|stop|status)"))) {
            return true;
        }
        // 本地 MCP Server 协议端点使用独立高熵 Bearer Token + Origin/回环防线，绝不复用 Web Session Cookie；
        // 注意：/api/mcp/config/** 管理接口仍受本过滤器与 LocalAccessGuard 严格保护，绝不在此放行。
        if ("/api/mcp".equals(path) && ("POST".equals(method) || "GET".equals(method) || "DELETE".equals(method))) {
            return true;
        }
        // 抓岗浏览器指纹体检探针：仅限本机回环放行，仅回显非敏感 UA/Sec-CH-UA 头
        if ("GET".equals(method) && "/api/diagnostics/echo-headers".equals(path)
                && LocalAccessGuard.isLoopbackRequest(request)) {
            return true;
        }
        if ("GET".equals(method) && "/api/auth/status".equals(path)) {
            return true;
        }
        if ("POST".equals(method) && ("/api/auth/setup".equals(path)
                || "/api/auth/login".equals(path)
                || "/api/auth/logout".equals(path))) {
            return true;
        }
        return false;
    }

    private static boolean isProtectedPath(String path) {
        return path != null && (path.startsWith("/api/")
                || "/remote-browser".equals(path)
                || path.startsWith("/remote-browser/"));
    }

    private static String normalizeServletPath(HttpServletRequest request) {
        String servletPath = request.getServletPath();
        String pathInfo = request.getPathInfo();
        if ((servletPath == null || servletPath.isEmpty()) && (pathInfo == null || pathInfo.isEmpty())) {
            return null;
        }
        String combined = (servletPath != null ? servletPath : "") + (pathInfo != null ? pathInfo : "");
        return canonicalizePath(combined);
    }

    private static String normalizePath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null || uri.isEmpty()) {
            return "/";
        }
        String contextPath = request.getContextPath();
        if (contextPath != null && !contextPath.isEmpty() && uri.startsWith(contextPath)) {
            uri = uri.substring(contextPath.length());
        }
        return canonicalizePath(uri);
    }

    /**
     * 对请求路径做与 Spring MVC / Tomcat 对齐的规范化（百分号解码 + 剥离分号矩阵参数 + 合并重复斜杠 + 归约点段），
     * 防止 /%72emote-browser、/remote-browser;a=1、/%61pi/... 或 //api/... 绕过过滤器前缀匹配。
     */
    public static String canonicalizePath(String rawPath) {
        if (rawPath == null || rawPath.isEmpty()) {
            return "/";
        }
        String decoded = decodePercentUtf8(rawPath);
        StringBuilder cleaned = new StringBuilder(decoded.length() + 1);
        java.util.Deque<String> segments = new java.util.ArrayDeque<>();
        int len = decoded.length();
        int i = 0;
        while (i < len) {
            while (i < len && decoded.charAt(i) == '/') {
                i++;
            }
            if (i >= len) {
                break;
            }
            int start = i;
            while (i < len && decoded.charAt(i) != '/') {
                i++;
            }
            String seg = decoded.substring(start, i);
            int semi = seg.indexOf(';');
            if (semi >= 0) {
                seg = seg.substring(0, semi);
            }
            if (seg.isEmpty() || ".".equals(seg)) {
                continue;
            }
            if ("..".equals(seg)) {
                if (!segments.isEmpty()) {
                    segments.removeLast();
                }
                continue;
            }
            segments.addLast(seg);
        }
        if (segments.isEmpty()) {
            return "/";
        }
        for (String seg : segments) {
            cleaned.append('/').append(seg);
        }
        if (decoded.endsWith("/") && cleaned.length() > 1) {
            cleaned.append('/');
        }
        return cleaned.toString();
    }

    private static String decodePercentUtf8(String input) {
        if (input.indexOf('%') < 0) {
            return input;
        }
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(input.length());
        int len = input.length();
        for (int i = 0; i < len; i++) {
            char c = input.charAt(i);
            if (c == '%' && i + 2 < len) {
                int hi = Character.digit(input.charAt(i + 1), 16);
                int lo = Character.digit(input.charAt(i + 2), 16);
                if (hi >= 0 && lo >= 0) {
                    out.write((hi << 4) | lo);
                    i += 2;
                    continue;
                }
            }
            byte[] utf8 = String.valueOf(c).getBytes(StandardCharsets.UTF_8);
            out.write(utf8, 0, utf8.length);
        }
        return out.toString(StandardCharsets.UTF_8);
    }

    private static void writeJsonError(
            HttpServletResponse response,
            int status,
            String code,
            String message,
            boolean locked,
            boolean setupRequired,
            boolean setupTokenRequired,
            boolean configCorrupted
    ) throws IOException {
        response.setStatus(status);
        response.setCharacterEncoding(StandardCharsets.UTF_8.name());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("code", code);
        body.put("locked", locked);
        body.put("setupRequired", setupRequired);
        body.put("setupTokenRequired", setupTokenRequired);
        body.put("configCorrupted", configCorrupted);
        body.put("message", message);
        MAPPER.writeValue(response.getWriter(), body);
    }
}
