package com.zeqi.application.remotebrowser;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.AuthLockService;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.Session;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 单端口 9527 认证远程浏览器 WebSocket 隧道端点（{@code WS /api/remote-browser/ws}）。
 * <p>
 * 零重依赖：基于内置 Tomcat {@code jakarta.websocket} 与 JDK 21 原生 {@code java.net.http.WebSocket}，
 * 仅在 {@code SERVER} 模式且 {@code ZEQI_REMOTE_BROWSER_ENABLED=true} 时注册。
 * <ul>
 *     <li>握手复用 {@link AuthLockService} 校验 {@code ZEQI_SESSION} Cookie（Fail-Closed）并做严格同源校验；</li>
 *     <li>连接建立后立即向 {@link AuthLockService#registerSessionCloseable} 登记，锁屏/改密/下线全部设备/过期时秒级断开；</li>
 *     <li>按需拉起回环 x11vnc + websockify 并转发二进制 RFB 帧，不暴露 5900/6080 端口。</li>
 * </ul>
 */
@Slf4j
public class RemoteBrowserWebSocketEndpoint extends Endpoint {

    public static final String WS_PATH = "/api/remote-browser/ws";
    static final String PROP_AUTHORIZED = "zeqi.ws.authorized";
    static final String PROP_SESSION_HASH = "zeqi.ws.sessionHash";
    static final String PROP_REJECT_REASON = "zeqi.ws.rejectReason";

    private static final HttpClient WS_HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final ZeQiRuntimeProperties runtimeProperties;
    private final AuthLockService authLockService;
    private final RemoteBrowserProcessManager processManager;

    private volatile WebSocket upstreamSocket;
    private volatile AutoCloseable unregisterAuthHandle = () -> {};
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean countedConnection = new AtomicBoolean(false);

    public RemoteBrowserWebSocketEndpoint(
            ZeQiRuntimeProperties runtimeProperties,
            AuthLockService authLockService,
            RemoteBrowserProcessManager processManager
    ) {
        this.runtimeProperties = runtimeProperties;
        this.authLockService = authLockService;
        this.processManager = processManager;
    }

    @Override
    public void onOpen(Session clientSession, EndpointConfig config) {
        Map<String, Object> props = config.getUserProperties();
        boolean authorized = Boolean.TRUE.equals(props.get(PROP_AUTHORIZED));
        if (!authorized || !runtimeProperties.isRemoteBrowserActive()) {
            String reason = props.get(PROP_REJECT_REASON) instanceof String s && !s.isBlank()
                    ? s
                    : "未通过认证或来源校验";
            closeClientQuietly(clientSession, CloseReason.CloseCodes.VIOLATED_POLICY, reason);
            return;
        }

        clientSession.setMaxBinaryMessageBufferSize(4 * 1024 * 1024);
        clientSession.setMaxIdleTimeout(TimeUnitMillis.fromMinutes(processManager.getIdleTimeoutMinutes()));

        String sessionHash = props.get(PROP_SESSION_HASH) instanceof String s ? s : null;
        this.unregisterAuthHandle = authLockService.registerSessionCloseable(
                sessionHash,
                () -> teardown(clientSession, CloseReason.CloseCodes.VIOLATED_POLICY, "会话已失效，远程浏览器连接已断开")
        );

        if (!clientSession.isOpen() || closed.get()) {
            return;
        }

        try {
            processManager.ensureStreamingReady();
            if (countedConnection.compareAndSet(false, true)) {
                processManager.onClientConnected();
            }
        } catch (Exception e) {
            log.error("拉起远程浏览器投屏进程失败: {}", e.getMessage());
            teardown(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "远程浏览器投屏服务启动失败");
            return;
        }

        URI upstreamUri = URI.create(processManager.getWebsockifyTargetUri());
        WebSocket.Builder builder = WS_HTTP_CLIENT.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .subprotocols("binary");

        builder.buildAsync(upstreamUri, new UpstreamListener(clientSession))
                .whenComplete((ws, err) -> {
                    if (err != null) {
                        log.warn("连接本地 websockify 隧道失败: {}", err.getMessage());
                        teardown(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "无法连接本地远程画布隧道");
                        return;
                    }
                    if (closed.get() || !clientSession.isOpen()) {
                        closeUpstreamQuietly(ws);
                        return;
                    }
                    this.upstreamSocket = ws;
                });

        clientSession.addMessageHandler(new MessageHandler.Whole<ByteBuffer>() {
            @Override
            public void onMessage(ByteBuffer message) {
                if (closed.get()) {
                    return;
                }
                processManager.touchActivity();
                WebSocket upstream = upstreamSocket;
                if (upstream != null && !upstream.isOutputClosed()) {
                    ByteBuffer copy = ByteBuffer.allocate(message.remaining());
                    copy.put(message);
                    copy.flip();
                    upstream.sendBinary(copy, true);
                }
            }
        });
    }

    @Override
    public void onClose(Session session, CloseReason closeReason) {
        teardown(session, closeReason != null ? closeReason.getCloseCode() : CloseReason.CloseCodes.NORMAL_CLOSURE, "连接已关闭");
    }

    @Override
    public void onError(Session session, Throwable thr) {
        log.debug("远程浏览器 WebSocket 异常: {}", thr != null ? thr.getMessage() : "unknown");
        teardown(session, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "连接异常");
    }

    private void teardown(Session clientSession, CloseReason.CloseCode code, String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        try {
            unregisterAuthHandle.close();
        } catch (Exception ignored) {
        }
        if (countedConnection.compareAndSet(true, false)) {
            processManager.onClientDisconnected();
        }
        WebSocket upstream = this.upstreamSocket;
        this.upstreamSocket = null;
        closeUpstreamQuietly(upstream);
        closeClientQuietly(clientSession, code, reason);
    }

    private static void closeUpstreamQuietly(WebSocket ws) {
        if (ws == null) {
            return;
        }
        try {
            ws.sendClose(WebSocket.NORMAL_CLOSURE, "closed");
        } catch (Exception ignored) {
            try {
                ws.abort();
            } catch (Exception ignored2) {
            }
        }
    }

    private static void closeClientQuietly(Session session, CloseReason.CloseCode code, String reason) {
        if (session == null || !session.isOpen()) {
            return;
        }
        try {
            session.close(new CloseReason(code, reason != null ? reason : ""));
        } catch (IOException ignored) {
        }
    }

    private final class UpstreamListener implements WebSocket.Listener {
        private final Session clientSession;
        private final java.io.ByteArrayOutputStream binaryBuffer = new java.io.ByteArrayOutputStream();

        UpstreamListener(Session clientSession) {
            this.clientSession = clientSession;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            if (closed.get() || !clientSession.isOpen()) {
                webSocket.abort();
                return null;
            }
            processManager.touchActivity();
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            if (last && binaryBuffer.size() == 0) {
                sendBinaryToClient(ByteBuffer.wrap(chunk));
            } else {
                binaryBuffer.write(chunk, 0, chunk.length);
                if (last) {
                    byte[] full = binaryBuffer.toByteArray();
                    binaryBuffer.reset();
                    sendBinaryToClient(ByteBuffer.wrap(full));
                }
            }
            webSocket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            teardown(clientSession, CloseReason.CloseCodes.NORMAL_CLOSURE, "远程画布流已结束");
            return null;
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            teardown(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "本地隧道中断");
        }

        private void sendBinaryToClient(ByteBuffer payload) {
            synchronized (clientSession) {
                if (closed.get() || !clientSession.isOpen()) {
                    return;
                }
                try {
                    clientSession.getBasicRemote().sendBinary(payload);
                } catch (IOException e) {
                    teardown(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "写入客户端失败");
                }
            }
        }
    }

    private static final class TimeUnitMillis {
        static long fromMinutes(int minutes) {
            return Math.max(1, minutes) * 60_000L;
        }
    }

    /**
     * 握手鉴权 + 同源校验 + 实例化配置器。
     */
    public static class AuthHandshakeConfigurator extends ServerEndpointConfig.Configurator {

        private final ZeQiRuntimeProperties runtimeProperties;
        private final AuthLockService authLockService;
        private final RemoteBrowserProcessManager processManager;

        public AuthHandshakeConfigurator(
                ZeQiRuntimeProperties runtimeProperties,
                AuthLockService authLockService,
                RemoteBrowserProcessManager processManager
        ) {
            this.runtimeProperties = runtimeProperties;
            this.authLockService = authLockService;
            this.processManager = processManager;
        }

        @Override
        public <T> T getEndpointInstance(Class<T> endpointClass) {
            return endpointClass.cast(
                    new RemoteBrowserWebSocketEndpoint(runtimeProperties, authLockService, processManager)
            );
        }

        @Override
        public String getNegotiatedSubprotocol(List<String> supported, List<String> requested) {
            if (requested != null && requested.contains("binary")) {
                return "binary";
            }
            return super.getNegotiatedSubprotocol(supported, requested);
        }

        @Override
        public void modifyHandshake(ServerEndpointConfig sec, HandshakeRequest request, HandshakeResponse response) {
            Map<String, Object> props = sec.getUserProperties();
            props.remove(PROP_AUTHORIZED);
            props.remove(PROP_SESSION_HASH);
            props.remove(PROP_REJECT_REASON);

            if (!runtimeProperties.isRemoteBrowserActive()) {
                props.put(PROP_REJECT_REASON, "远程浏览器画布未启用");
                return;
            }

            Map<String, List<String>> headers = request.getHeaders();
            String origin = firstHeaderIgnoreCase(headers, "Origin");
            String host = firstHeaderIgnoreCase(headers, "Host");
            String forwardedHost = firstHeaderIgnoreCase(headers, "X-Forwarded-Host");
            String forwardedProto = firstHeaderIgnoreCase(headers, "X-Forwarded-Proto");
            boolean trustProxy = runtimeProperties.getAuth() != null && runtimeProperties.getAuth().isTrustProxy();

            if (!isOriginAllowed(origin, host, forwardedHost, forwardedProto, trustProxy)) {
                log.warn("拦截跨源远程浏览器 WebSocket 握手: origin={}, host={}", origin, host);
                props.put(PROP_REJECT_REASON, "拒绝跨源 WebSocket 连接");
                return;
            }

            String cookieHeader = joinHeadersIgnoreCase(headers, "Cookie");
            AuthLockService.AuthRequestOutcome outcome = authLockService.authenticateCookieHeader(cookieHeader);
            if (!outcome.authenticated()) {
                props.put(PROP_REJECT_REASON, "未登录或访问会话已失效");
                return;
            }

            props.put(PROP_AUTHORIZED, Boolean.TRUE);
            if (outcome.sessionTokenHash() != null) {
                props.put(PROP_SESSION_HASH, outcome.sessionTokenHash());
            }
        }

        /**
         * 校验 WebSocket 握手 Origin 与当前 Host / 反代 Host（含 X-Forwarded-Proto）同源，防范跨站 WebSocket 劫持（CSWSH）。
         */
        static boolean isOriginAllowed(String origin, String host, String forwardedHost, boolean trustProxy) {
            return isOriginAllowed(origin, host, forwardedHost, null, trustProxy);
        }

        static boolean isOriginAllowed(
                String origin,
                String host,
                String forwardedHost,
                String forwardedProto,
                boolean trustProxy
        ) {
            if (origin == null || origin.isBlank()) {
                return false;
            }
            String effectiveHost = (trustProxy && forwardedHost != null && !forwardedHost.isBlank())
                    ? forwardedHost.split(",")[0].trim()
                    : (host != null ? host.trim() : "");
            if (effectiveHost.isBlank()) {
                return false;
            }
            String expectedProto = null;
            if (trustProxy && forwardedProto != null && !forwardedProto.isBlank()) {
                String firstProto = forwardedProto.split(",")[0].trim().toLowerCase(Locale.ROOT);
                if ("http".equals(firstProto) || "https".equals(firstProto)) {
                    expectedProto = firstProto;
                }
            }
            try {
                URI originUri = URI.create(origin.trim());
                String scheme = originUri.getScheme();
                if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                    return false;
                }
                if (expectedProto != null && !expectedProto.equalsIgnoreCase(scheme)) {
                    return false;
                }
                String originHost = originUri.getHost();
                if (originHost == null || originHost.isBlank()) {
                    return false;
                }
                String originHostPort = formatHostPort(originHost, originUri.getPort(), scheme);
                String normalizedHost = normalizeHostHeader(effectiveHost, scheme);
                return originHostPort.equalsIgnoreCase(normalizedHost);
            } catch (IllegalArgumentException e) {
                return false;
            }
        }

        private static String formatHostPort(String host, int port, String scheme) {
            int effectivePort = port > 0 ? port : ("https".equalsIgnoreCase(scheme) ? 443 : 80);
            String cleanHost = host.contains(":") && !host.startsWith("[") ? "[" + host + "]" : host;
            return cleanHost.toLowerCase(Locale.ROOT) + ":" + effectivePort;
        }

        private static String normalizeHostHeader(String hostHeader, String scheme) {
            String trimmed = hostHeader.trim();
            URI synthetic = URI.create(scheme + "://" + trimmed);
            if (synthetic.getHost() == null) {
                return trimmed.toLowerCase(Locale.ROOT);
            }
            return formatHostPort(synthetic.getHost(), synthetic.getPort(), scheme);
        }

        private static String firstHeaderIgnoreCase(Map<String, List<String>> headers, String name) {
            if (headers == null) {
                return null;
            }
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name)) {
                    List<String> values = entry.getValue();
                    if (values != null && !values.isEmpty()) {
                        return values.get(0);
                    }
                }
            }
            return null;
        }

        private static String joinHeadersIgnoreCase(Map<String, List<String>> headers, String name) {
            if (headers == null) {
                return null;
            }
            StringBuilder sb = new StringBuilder();
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name) && entry.getValue() != null) {
                    for (String val : entry.getValue()) {
                        if (val != null && !val.isBlank()) {
                            if (sb.length() > 0) {
                                sb.append("; ");
                            }
                            sb.append(val.trim());
                        }
                    }
                }
            }
            return sb.length() > 0 ? sb.toString() : null;
        }
    }
}
