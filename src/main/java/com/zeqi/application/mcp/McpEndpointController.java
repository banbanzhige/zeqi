package com.zeqi.application.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.zeqi.application.security.AuthLockService;
import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.toolfacade.ZeQiToolModels;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;

/**
 * 择栖本地 MCP Server Streamable HTTP 单端点控制器（{@code /api/mcp}）。
 * <p>
 * 纵深安全防线：
 * <ol>
 *     <li>未启用默认 Fail-Closed 返回 404；</li>
 *     <li>Web 密码锁损坏或待设密态同步 Fail-Closed 返回 503；</li>
 *     <li>严格校验 Origin 头防浏览器跨站探测本地端口；</li>
 *     <li>桌面/开发态及默认 SERVER 态强制回环 Host + IP 守卫防 DNS Rebinding；</li>
 *     <li>独立高熵 Bearer Token 恒定时间比对 + 同 IP 失败限流（429），绝不复用 Web Session Cookie。</li>
 * </ol>
 */
@Slf4j
@RestController
@RequestMapping("/api/mcp")
public class McpEndpointController {

    public static final String HEADER_SESSION_ID = "Mcp-Session-Id";
    public static final String HEADER_PROTOCOL_VERSION = "MCP-Protocol-Version";
    private static final int MAX_REQUEST_BODY_BYTES = 256 * 1024;

    private final McpConfigStore configStore;
    private final McpSessionRegistry sessionRegistry;
    private final McpProtocolHandler protocolHandler;
    private final AuthLockService authLockService;

    @Autowired
    public McpEndpointController(
            McpConfigStore configStore,
            McpSessionRegistry sessionRegistry,
            McpProtocolHandler protocolHandler,
            @Autowired(required = false) AuthLockService authLockService
    ) {
        this.configStore = configStore;
        this.sessionRegistry = sessionRegistry;
        this.protocolHandler = protocolHandler;
        this.authLockService = authLockService;
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public ResponseEntity<Object> handlePost(
            HttpServletRequest request,
            @RequestBody(required = false) byte[] rawBody
    ) {
        ResponseEntity<Object> gateFailure = enforceSecurityGate(request);
        if (gateFailure != null) {
            return gateFailure;
        }
        if (rawBody == null || rawBody.length == 0) {
            return jsonRpcHttpError(HttpStatus.BAD_REQUEST, -32700, "Empty JSON-RPC request body");
        }
        if (rawBody.length > MAX_REQUEST_BODY_BYTES) {
            return jsonRpcHttpError(HttpStatus.PAYLOAD_TOO_LARGE, -32600, "MCP request payload exceeds 256 KB limit");
        }

        Map<String, Object> rpcRequest;
        try {
            Object parsed = ZeQiToolModels.JSON.readValue(rawBody, Object.class);
            if (!(parsed instanceof Map<?, ?>)) {
                return jsonRpcHttpError(HttpStatus.BAD_REQUEST, -32600, "Batch or non-object JSON-RPC requests are not supported");
            }
            rpcRequest = ZeQiToolModels.JSON.convertValue(parsed, new TypeReference<>() {});
        } catch (Exception e) {
            return jsonRpcHttpError(HttpStatus.BAD_REQUEST, -32700, "Parse error: invalid JSON");
        }

        String method = rpcRequest.get("method") != null ? String.valueOf(rpcRequest.get("method")) : "";
        String incomingSessionId = trimToNull(request.getHeader(HEADER_SESSION_ID));
        String incomingProtocol = trimToNull(request.getHeader(HEADER_PROTOCOL_VERSION));

        if (!"initialize".equals(method) && incomingSessionId != null) {
            Optional<McpSessionRegistry.McpSession> found = sessionRegistry.findAndTouch(incomingSessionId);
            if (found.isEmpty()) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .header(HttpHeaders.CACHE_CONTROL, "no-store")
                        .contentType(MediaType.APPLICATION_JSON)
                        .body(Map.of("error", "MCP session not found or expired, please re-initialize"));
            }
            if (incomingProtocol == null) {
                incomingProtocol = found.get().protocolVersion();
            }
        }

        McpProtocolHandler.HandleResult outcome = protocolHandler.handle(rpcRequest, incomingSessionId, incomingProtocol);
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CACHE_CONTROL, "no-store");
        if (outcome.protocolVersion() != null) {
            headers.set(HEADER_PROTOCOL_VERSION, outcome.protocolVersion());
        }
        if (outcome.sessionId() != null) {
            headers.set(HEADER_SESSION_ID, outcome.sessionId());
        }
        if (outcome.notification()) {
            return new ResponseEntity<>(headers, HttpStatus.ACCEPTED);
        }
        headers.setContentType(new MediaType(MediaType.APPLICATION_JSON, StandardCharsets.UTF_8));
        return new ResponseEntity<>(outcome.responseBody(), headers, HttpStatus.OK);
    }

    @GetMapping
    public ResponseEntity<Object> handleGet(HttpServletRequest request) {
        ResponseEntity<Object> gateFailure = enforceSecurityGate(request);
        if (gateFailure != null) {
            return gateFailure;
        }
        return ResponseEntity.status(HttpStatus.METHOD_NOT_ALLOWED)
                .header(HttpHeaders.ALLOW, "POST, DELETE")
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.APPLICATION_JSON)
                .body(Map.of("error", "This MCP endpoint is synchronous request-response only; use POST /api/mcp"));
    }

    @DeleteMapping
    public ResponseEntity<Object> handleDelete(HttpServletRequest request) {
        ResponseEntity<Object> gateFailure = enforceSecurityGate(request);
        if (gateFailure != null) {
            return gateFailure;
        }
        String sessionId = trimToNull(request.getHeader(HEADER_SESSION_ID));
        if (sessionId == null || !sessionRegistry.remove(sessionId)) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .build();
        }
        return ResponseEntity.noContent()
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .build();
    }

    private ResponseEntity<Object> enforceSecurityGate(HttpServletRequest request) {
        // 1. 默认物理关闭：返回 404 不暴露端点存在性
        if (!configStore.isEnabled()) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .build();
        }

        // 2. Web 访问密码锁处于异常或首启待设密状态时，同步 Fail-Closed
        if (authLockService != null && (authLockService.isConfigCorrupted() || authLockService.isSetupRequired())) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "ZeQi access lock requires setup or recovery before MCP can accept requests"));
        }

        // 3. 浏览器跨站 Origin 守卫（非浏览器原生客户端通常不带 Origin 头，带则必须为合法回环或同源）
        String origin = trimToNull(request.getHeader(HttpHeaders.ORIGIN));
        if (origin != null && !isAllowedOrigin(origin, request)) {
            log.warn("拒绝非同源/跨站 Origin 访问 MCP 端点: origin={}", origin);
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "Forbidden Origin"));
        }

        // 4. 回环主机与来源守卫（防 DNS Rebinding 与未授权局域网扫描）
        McpConfigStore.McpServerConfig cfg = configStore.snapshot();
        boolean nonLoopbackAllowed = configStore.isServerMode() && cfg.isAllowNonLoopbackInServerMode();
        if (!nonLoopbackAllowed && !LocalAccessGuard.isLoopbackRequest(request)) {
            log.warn("拒绝非本机回环请求访问 MCP 端点: host={}, remote={}",
                    request.getServerName(), request.getRemoteAddr());
            return ResponseEntity.status(HttpStatus.FORBIDDEN)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "MCP endpoint only accepts local loopback requests"));
        }

        // 5. 独立高熵 Bearer Token 鉴权 + 防爆破限流
        String clientIp = resolveClientIp(request);
        String bearer = extractBearerToken(request.getHeader(HttpHeaders.AUTHORIZATION));
        McpConfigStore.TokenVerifyResult verify = configStore.verifyBearerToken(clientIp, bearer);
        return switch (verify) {
            case OK -> null;
            case DISABLED -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .build();
            case RATE_LIMITED -> ResponseEntity.status(HttpStatus.TOO_MANY_REQUESTS)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header(HttpHeaders.RETRY_AFTER, String.valueOf(configStore.getRetryAfterSeconds(clientIp)))
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "Too many failed MCP authentication attempts, please retry later"));
            case UNAUTHORIZED -> ResponseEntity.status(HttpStatus.UNAUTHORIZED)
                    .header(HttpHeaders.CACHE_CONTROL, "no-store")
                    .header(HttpHeaders.WWW_AUTHENTICATE, "Bearer realm=\"ZeQi MCP\"")
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(Map.of("error", "Missing or invalid MCP Bearer token"));
        };
    }

    private static boolean isAllowedOrigin(String origin, HttpServletRequest request) {
        try {
            URI uri = URI.create(origin);
            String scheme = uri.getScheme();
            String host = uri.getHost();
            if (scheme == null || host == null) return false;
            String lowerScheme = scheme.toLowerCase(Locale.ROOT);
            if (!"http".equals(lowerScheme) && !"https".equals(lowerScheme)) {
                return false;
            }
            String lowerHost = host.toLowerCase(Locale.ROOT);
            if ("localhost".equals(lowerHost) || "127.0.0.1".equals(lowerHost) || "::1".equals(lowerHost) || "[::1]".equals(lowerHost)) {
                return true;
            }
            String serverName = request.getServerName();
            return serverName != null && serverName.equalsIgnoreCase(lowerHost);
        } catch (Exception e) {
            return false;
        }
    }

    private String resolveClientIp(HttpServletRequest request) {
        if (authLockService != null && authLockService.isTrustProxyEnabled()) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                int comma = xff.indexOf(',');
                return (comma > 0 ? xff.substring(0, comma) : xff).trim();
            }
        }
        return request.getRemoteAddr();
    }

    private static String extractBearerToken(String authorizationHeader) {
        if (authorizationHeader == null) return null;
        String trimmed = authorizationHeader.trim();
        if (trimmed.length() <= 7) return null;
        if (!trimmed.regionMatches(true, 0, "Bearer ", 0, 7)) return null;
        return trimmed.substring(7).trim();
    }

    private static ResponseEntity<Object> jsonRpcHttpError(HttpStatus status, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("jsonrpc", "2.0");
        body.put("id", null);
        body.put("error", err);
        return ResponseEntity.status(status)
                .header(HttpHeaders.CACHE_CONTROL, "no-store")
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }

    private static String trimToNull(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }
}
