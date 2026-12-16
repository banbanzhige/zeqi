package com.zeqi.application.security;

import com.zeqi.application.controller.SystemLifecycleController;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

/**
 * 敏感管理与工作台接口访问守卫。
 * <p>
 * <ul>
 *     <li>未启用访问密码锁时：仅允许本机回环地址且 Host 为本机回环名访问，防止局域网/公网无鉴权暴露敏感接口；</li>
 *     <li>启用访问密码锁并通过 {@link AccessAuthFilter} 校验后（或在 SERVER 模式显式关闭内置密码锁交由前置反代鉴权时）：
 *         由 Filter 写入不可伪造的请求属性 {@link #AUTH_VERIFIED_ATTR}，本守卫单点放行，使桌面端与 NAS 端功能完全同步、零阉割。</li>
 * </ul>
 */
@Slf4j
public final class LocalAccessGuard {

    /** 仅由服务端 {@link AccessAuthFilter} 鉴权通过后写入的请求属性键 */
    public static final String AUTH_VERIFIED_ATTR = "com.zeqi.security.AUTH_VERIFIED";

    private LocalAccessGuard() {
    }

    public static boolean isLoopbackRequest(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        String host = request.getServerName();
        boolean localHost = "localhost".equalsIgnoreCase(host)
                || "127.0.0.1".equals(host)
                || "::1".equals(host)
                || "[::1]".equals(host);
        return localHost && SystemLifecycleController.isLoopbackAddress(request.getRemoteAddr());
    }

    public static boolean isAuthSessionVerified(HttpServletRequest request) {
        return request != null && Boolean.TRUE.equals(request.getAttribute(AUTH_VERIFIED_ATTR));
    }

    public static boolean isAuthorized(HttpServletRequest request) {
        return isAuthSessionVerified(request) || isLoopbackRequest(request);
    }

    public static void requireLocalAccess(HttpServletRequest request, String forbiddenMessage) {
        if (!isAuthorized(request)) {
            String remote = request != null ? request.getRemoteAddr() : "null";
            String host = request != null ? request.getServerName() : "null";
            log.warn("拒绝未授权非本机请求访问敏感接口: host={}, remoteAddr={}", host, remote);
            String msg = (forbiddenMessage != null && !forbiddenMessage.isBlank())
                    ? forbiddenMessage
                    : "出于安全考虑，该功能仅允许本机或已通过访问密码锁解锁的会话访问";
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, msg);
        }
    }

    /**
     * 严格限制仅本机回环调用（不受远端会话放行影响），用于本机探针等内部接口。
     */
    public static void requireLoopbackOnly(HttpServletRequest request, String forbiddenMessage) {
        if (!isLoopbackRequest(request)) {
            String remote = request != null ? request.getRemoteAddr() : "null";
            String host = request != null ? request.getServerName() : "null";
            log.warn("拒绝非本机回环请求访问内部回环接口: host={}, remoteAddr={}", host, remote);
            String msg = (forbiddenMessage != null && !forbiddenMessage.isBlank())
                    ? forbiddenMessage
                    : "该内部接口仅允许本机回环调用";
            throw new ResponseStatusException(HttpStatus.FORBIDDEN, msg);
        }
    }
}
