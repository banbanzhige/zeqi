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
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单端口 9527 认证远程浏览器 WebSocket 隧道端点（{@code WS /api/remote-browser/ws}）。
 * <p>
 * 零重依赖：基于内置 Tomcat {@code jakarta.websocket} 与 JDK 21 原生 {@code java.net.http.WebSocket}，
 * 仅在 {@code SERVER} 模式且 {@code ZEQI_REMOTE_BROWSER_ENABLED=true} 时注册。
 * <ul>
 *     <li>握手复用 {@link AuthLockService} 校验 {@code ZEQI_SESSION} Cookie（Fail-Closed）并做严格同源校验；</li>
 *     <li>连接建立后立即向 {@link AuthLockService#registerSessionCloseable} 登记，锁屏/改密/下线全部设备/过期时异步秒级断开；</li>
 *     <li>客户端上行帧通过有界 FIFO 队列严格串行发送至本地 websockify，遵守 JDK 21 {@code WebSocket.sendBinary} 单发约束并缓冲建连首帧；</li>
 *     <li>服务端下行分片直接流式透传，零无界内存积压。</li>
 * </ul>
 */
@Slf4j
public class RemoteBrowserWebSocketEndpoint extends Endpoint {

    public static final String WS_PATH = "/api/remote-browser/ws";
    static final String PROP_AUTHORIZED = "zeqi.ws.authorized";
    static final String PROP_SESSION_HASH = "zeqi.ws.sessionHash";
    static final String PROP_REJECT_REASON = "zeqi.ws.rejectReason";

    private static final int MAX_CLIENT_BINARY_BYTES = 4 * 1024 * 1024;
    private static final int MAX_CLIENT_TEXT_BYTES = 64 * 1024;
    private static final int MAX_OUTBOUND_QUEUE_FRAMES = 256;
    private static final int MAX_OUTBOUND_QUEUE_BYTES = 4 * 1024 * 1024;
    private static final long TOMCAT_BLOCKING_SEND_TIMEOUT_MS = 5_000L;
    private static final long TOMCAT_SESSION_CLOSE_TIMEOUT_MS = 2_000L;

    private static final HttpClient WS_HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final ZeQiRuntimeProperties runtimeProperties;
    private final AuthLockService authLockService;
    private final RemoteBrowserProcessManager processManager;

    private final AtomicReference<WebSocket> upstreamSocketRef = new AtomicReference<>();
    private final AtomicReference<CompletableFuture<WebSocket>> connectFutureRef = new AtomicReference<>();
    private final AtomicReference<AutoCloseable> unregisterAuthHandleRef = new AtomicReference<>(() -> {});
    private final AtomicBoolean closed = new AtomicBoolean(false);
    private final AtomicBoolean countedConnection = new AtomicBoolean(false);

    private final Object outboundLock = new Object();
    private final Deque<ByteBuffer> outboundQueue = new ArrayDeque<>();
    private int outboundQueuedBytes = 0;
    private boolean outboundSending = false;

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

        clientSession.setMaxBinaryMessageBufferSize(MAX_CLIENT_BINARY_BYTES);
        clientSession.setMaxTextMessageBufferSize(MAX_CLIENT_TEXT_BYTES);
        clientSession.setMaxIdleTimeout(TimeUnitMillis.fromMinutes(processManager.getIdleTimeoutMinutes()));
        clientSession.getUserProperties().put("org.apache.tomcat.websocket.BLOCKING_SEND_TIMEOUT", TOMCAT_BLOCKING_SEND_TIMEOUT_MS);
        clientSession.getUserProperties().put("org.apache.tomcat.websocket.SESSION_CLOSE_TIMEOUT", TOMCAT_SESSION_CLOSE_TIMEOUT_MS);

        String sessionHash = props.get(PROP_SESSION_HASH) instanceof String s ? s : null;
        AutoCloseable handle = authLockService.registerSessionCloseable(
                sessionHash,
                () -> teardownAsync(clientSession, CloseReason.CloseCodes.VIOLATED_POLICY, "会话已失效，远程浏览器连接已断开")
        );
        unregisterAuthHandleRef.set(handle);
        if (closed.get() || !clientSession.isOpen()) {
            closeQuietly(unregisterAuthHandleRef.getAndSet(() -> {}));
            return;
        }

        if (!processManager.tryAcquireConnectionSlot()) {
            teardown(clientSession, CloseReason.CloseCodes.TRY_AGAIN_LATER, "远程浏览器同时连接数已达上限，请关闭多余标签页后重试");
            return;
        }
        countedConnection.set(true);
        if (closed.get() || !clientSession.isOpen()) {
            releaseConnectionSlotOnce();
            closeQuietly(unregisterAuthHandleRef.getAndSet(() -> {}));
            return;
        }

        try {
            processManager.ensureStreamingReady();
        } catch (Exception e) {
            log.error("拉起远程浏览器投屏进程失败: {}", e.getMessage());
            teardown(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "远程浏览器投屏服务启动失败");
            return;
        }

        if (closed.get() || !clientSession.isOpen()) {
            teardown(clientSession, CloseReason.CloseCodes.VIOLATED_POLICY, "连接已关闭");
            return;
        }

        // 先挂载上行处理器：建连完成前到达的 RFB 帧进入有界 FIFO 队列，避免丢弃客户端首帧
        clientSession.addMessageHandler(new MessageHandler.Whole<ByteBuffer>() {
            @Override
            public void onMessage(ByteBuffer message) {
                enqueueClientBinary(clientSession, message);
            }
        });

        URI upstreamUri = URI.create(processManager.getWebsockifyTargetUri());
        WebSocket.Builder builder = WS_HTTP_CLIENT.newWebSocketBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .subprotocols("binary");

        CompletableFuture<WebSocket> connectFuture = builder.buildAsync(upstreamUri, new UpstreamListener(clientSession));
        connectFutureRef.set(connectFuture);
        if (closed.get()) {
            connectFuture.cancel(true);
        }

        connectFuture.whenComplete((ws, err) -> {
            connectFutureRef.compareAndSet(connectFuture, null);
            if (err != null) {
                if (!closed.get()) {
                    log.warn("连接本地 websockify 隧道失败: {}", err.getMessage());
                    teardown(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "无法连接本地远程画布隧道");
                }
                return;
            }
            upstreamSocketRef.set(ws);
            if (closed.get() || !clientSession.isOpen()) {
                WebSocket leaked = upstreamSocketRef.getAndSet(null);
                closeUpstreamQuietly(leaked);
                return;
            }
            drainOutboundQueue(clientSession);
        });
    }

    void enqueueClientBinary(Session clientSession, ByteBuffer message) {
        if (closed.get() || message == null || !message.hasRemaining()) {
            return;
        }
        processManager.touchActivity();
        ByteBuffer copy = ByteBuffer.allocate(message.remaining());
        copy.put(message);
        copy.flip();

        boolean overflow = false;
        synchronized (outboundLock) {
            if (closed.get()) {
                return;
            }
            if (outboundQueue.size() >= MAX_OUTBOUND_QUEUE_FRAMES
                    || outboundQueuedBytes + copy.remaining() > MAX_OUTBOUND_QUEUE_BYTES) {
                overflow = true;
            } else {
                outboundQueue.addLast(copy);
                outboundQueuedBytes += copy.remaining();
            }
        }
        if (overflow) {
            log.warn("远程浏览器上行缓冲队列超限，断开连接以保护内存");
            teardown(clientSession, CloseReason.CloseCodes.TRY_AGAIN_LATER, "远程画布发送缓冲拥塞，请重试");
            return;
        }
        drainOutboundQueue(clientSession);
    }

    private void drainOutboundQueue(Session clientSession) {
        ByteBuffer next;
        WebSocket upstream;
        synchronized (outboundLock) {
            if (closed.get() || outboundSending) {
                return;
            }
            upstream = upstreamSocketRef.get();
            if (upstream == null || upstream.isOutputClosed()) {
                return;
            }
            next = outboundQueue.pollFirst();
            if (next == null) {
                return;
            }
            outboundQueuedBytes = Math.max(0, outboundQueuedBytes - next.remaining());
            outboundSending = true;
        }

        try {
            upstream.sendBinary(next, true).whenComplete((ws, err) -> {
                synchronized (outboundLock) {
                    outboundSending = false;
                }
                if (err != null) {
                    if (!closed.get()) {
                        log.debug("转发远程浏览器上行帧失败: {}", err.getMessage());
                        teardown(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "本地远程画布隧道写入失败");
                    }
                    return;
                }
                if (!closed.get()) {
                    drainOutboundQueue(clientSession);
                }
            });
        } catch (Exception e) {
            synchronized (outboundLock) {
                outboundSending = false;
            }
            if (!closed.get()) {
                log.debug("调用上游 WebSocket 发送异常: {}", e.getMessage());
                teardown(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "本地远程画布隧道写入异常");
            }
        }
    }

    void attachUpstreamForTest(WebSocket upstream, Session clientSession) {
        upstreamSocketRef.set(upstream);
        drainOutboundQueue(clientSession);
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

    private void teardownAsync(Session clientSession, CloseReason.CloseCode code, String reason) {
        // 避免慢客户端或半开 TCP 连接阻塞 AuthLockService.logout*/改密/单线程定时过期清理
        Thread.startVirtualThread(() -> teardown(clientSession, code, reason));
    }

    private void teardown(Session clientSession, CloseReason.CloseCode code, String reason) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        closeQuietly(unregisterAuthHandleRef.getAndSet(() -> {}));
        releaseConnectionSlotOnce();
        synchronized (outboundLock) {
            outboundQueue.clear();
            outboundQueuedBytes = 0;
            outboundSending = false;
        }
        CompletableFuture<WebSocket> pending = connectFutureRef.getAndSet(null);
        if (pending != null) {
            pending.cancel(true);
        }
        WebSocket upstream = upstreamSocketRef.getAndSet(null);
        closeUpstreamQuietly(upstream);
        closeClientQuietly(clientSession, code, reason);
    }

    private void releaseConnectionSlotOnce() {
        if (countedConnection.compareAndSet(true, false)) {
            processManager.onClientDisconnected();
        }
    }

    private static void closeQuietly(AutoCloseable closeable) {
        if (closeable == null) {
            return;
        }
        try {
            closeable.close();
        } catch (Exception ignored) {
        }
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
            // 直接流式转发二进制分片，避免无界 ByteArrayOutputStream 缓冲大帧导致堆膨胀
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            if (!sendBinaryFragmentToClient(ByteBuffer.wrap(chunk), last)) {
                webSocket.abort();
                return null;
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

        private boolean sendBinaryFragmentToClient(ByteBuffer payload, boolean isLast) {
            synchronized (clientSession) {
                if (closed.get() || !clientSession.isOpen()) {
                    return false;
                }
                try {
                    clientSession.getBasicRemote().sendBinary(payload, isLast);
                    return true;
                } catch (IOException e) {
                    teardown(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "写入客户端失败");
                    return false;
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
            if (countHeaderValuesIgnoreCase(headers, "Origin") != 1
                    || countHeaderValuesIgnoreCase(headers, "Host") > 1) {
                log.warn("拦截重复或缺失 Origin/Host 头的远程浏览器 WebSocket 握手");
                props.put(PROP_REJECT_REASON, "拒绝非法来源头 WebSocket 连接");
                return;
            }

            String origin = firstHeaderIgnoreCase(headers, "Origin");
            String host = firstHeaderIgnoreCase(headers, "Host");
            String forwardedHost = firstHeaderIgnoreCase(headers, "X-Forwarded-Host");
            String forwardedProto = firstHeaderIgnoreCase(headers, "X-Forwarded-Proto");
            String requestScheme = request.getRequestURI() != null ? request.getRequestURI().getScheme() : null;
            boolean trustProxy = runtimeProperties.getAuth() != null && runtimeProperties.getAuth().isTrustProxy();

            if (!isOriginAllowed(origin, host, forwardedHost, forwardedProto, trustProxy, requestScheme)) {
                log.warn("拦截跨源远程浏览器 WebSocket 握手");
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
            return isOriginAllowed(origin, host, forwardedHost, null, trustProxy, null);
        }

        static boolean isOriginAllowed(
                String origin,
                String host,
                String forwardedHost,
                String forwardedProto,
                boolean trustProxy
        ) {
            return isOriginAllowed(origin, host, forwardedHost, forwardedProto, trustProxy, null);
        }

        static boolean isOriginAllowed(
                String origin,
                String host,
                String forwardedHost,
                String forwardedProto,
                boolean trustProxy,
                String requestScheme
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
                if (!"http".equals(firstProto) && !"https".equals(firstProto)) {
                    return false;
                }
                expectedProto = firstProto;
            } else if ("https".equalsIgnoreCase(requestScheme) || "wss".equalsIgnoreCase(requestScheme)) {
                // 直连 HTTPS/WSS 严禁接受 http:// Origin 协议降级
                expectedProto = "https";
            }
            try {
                URI originUri = URI.create(origin.trim());
                String scheme = originUri.getScheme();
                if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                    return false;
                }
                // RFC 6454 Origin 仅允许 scheme + host + 可选 port，拒绝 userinfo/path/query/fragment
                if (originUri.getRawUserInfo() != null
                        || (originUri.getRawPath() != null && !originUri.getRawPath().isEmpty())
                        || originUri.getRawQuery() != null
                        || originUri.getRawFragment() != null) {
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
                return normalizedHost != null && originHostPort.equalsIgnoreCase(normalizedHost);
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
            if (trimmed.isEmpty() || trimmed.indexOf('@') >= 0 || trimmed.indexOf('/') >= 0
                    || trimmed.indexOf('?') >= 0 || trimmed.indexOf('#') >= 0) {
                return null;
            }
            URI synthetic = URI.create(scheme + "://" + trimmed);
            if (synthetic.getHost() == null || synthetic.getHost().isBlank()
                    || synthetic.getRawUserInfo() != null
                    || (synthetic.getRawPath() != null && !synthetic.getRawPath().isEmpty())
                    || synthetic.getRawQuery() != null
                    || synthetic.getRawFragment() != null) {
                return null;
            }
            return formatHostPort(synthetic.getHost(), synthetic.getPort(), scheme);
        }

        private static int countHeaderValuesIgnoreCase(Map<String, List<String>> headers, String name) {
            if (headers == null) {
                return 0;
            }
            int count = 0;
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name) && entry.getValue() != null) {
                    for (String v : entry.getValue()) {
                        if (v != null && !v.isBlank()) {
                            count++;
                        }
                    }
                }
            }
            return count;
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
