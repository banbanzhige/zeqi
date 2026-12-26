package com.zeqi.application.remotebrowser;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.AuthLockService;
import jakarta.websocket.CloseReason;
import jakarta.websocket.Endpoint;
import jakarta.websocket.EndpointConfig;
import jakarta.websocket.HandshakeResponse;
import jakarta.websocket.MessageHandler;
import jakarta.websocket.PongMessage;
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
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 单端口 9527 认证远程浏览器 WebSocket 隧道端点（{@code WS /api/remote-browser/ws}）。
 * <p>
 * 零重依赖：基于内置 Tomcat {@code jakarta.websocket} 与 JDK 21 原生 {@code java.net.http.WebSocket}，
 * 仅在 {@code SERVER} 模式且 {@code ZEQI_REMOTE_BROWSER_ENABLED=true} 时注册。
 * <ul>
 *     <li>握手与前置过滤器共享严格同源校验（防 CSWSH、userinfo/path 注入、重复头、TLS 降级与未授信反代头）；</li>
 *     <li>连接建立后向 {@link AuthLockService#registerSessionCloseable} 原子登记，撤销时同步置位 {@code closed} 并卸载阻塞关闭至虚拟线程；</li>
 *     <li>客户端上行帧经有界 FIFO 迭代蹦床队列严格串行发送（O(1) 栈深），缓冲建连首帧；</li>
 *     <li>服务端下行分片卸载至虚拟线程流式透传（绝不阻塞 {@code HttpClient} 共享 {@code SelectorManager}），保留单分片背压；</li>
 *     <li>30 秒轻量 Ping 保活探测半开僵尸连接（不刷新空闲计时），避免手机切后台耗尽并发槽位。</li>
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
    private static final long CLIENT_PING_INTERVAL_SECONDS = 30L;
    private static final int MAX_MISSED_PONGS = 2;

    private static final Executor VIRTUAL_EXECUTOR = Thread::startVirtualThread;

    private static final ScheduledExecutorService PING_SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "remote-browser-ws-ping");
        t.setDaemon(true);
        return t;
    });

    private static final HttpClient WS_HTTP_CLIENT = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(5))
            .build();

    private final ZeQiRuntimeProperties runtimeProperties;
    private final AuthLockService authLockService;
    private final RemoteBrowserProcessManager processManager;

    private final AtomicReference<WebSocket> upstreamSocketRef = new AtomicReference<>();
    private final AtomicReference<CompletableFuture<WebSocket>> connectFutureRef = new AtomicReference<>();
    private final AtomicReference<AutoCloseable> unregisterAuthHandleRef = new AtomicReference<>(() -> {});
    private final AtomicReference<ScheduledFuture<?>> pingTaskRef = new AtomicReference<>();
    private final AtomicInteger missedPongs = new AtomicInteger(0);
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

        // 追踪对端 Pong 响应（绝不刷新空闲停流计时），识别 TCP 黑洞半开断连并及时回收槽位
        clientSession.addMessageHandler(new MessageHandler.Whole<PongMessage>() {
            @Override
            public void onMessage(PongMessage message) {
                onClientPongReceived();
            }
        });

        // 启动 30 秒轻量 Ping 保活（不刷新 processManager 空闲计时），快速回收手机半开僵尸连接
        startClientPingKeepalive(clientSession);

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
                    teardownAsync(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "无法连接本地远程画布隧道");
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

    private void startClientPingKeepalive(Session clientSession) {
        ScheduledFuture<?> task = PING_SCHEDULER.scheduleAtFixedRate(
                () -> VIRTUAL_EXECUTOR.execute(() -> sendClientPing(clientSession)),
                CLIENT_PING_INTERVAL_SECONDS,
                CLIENT_PING_INTERVAL_SECONDS,
                TimeUnit.SECONDS
        );
        ScheduledFuture<?> prev = pingTaskRef.getAndSet(task);
        if (prev != null) {
            prev.cancel(false);
        }
        if (closed.get() || !clientSession.isOpen()) {
            cancelPingTask();
        }
    }

    void onClientPongReceived() {
        missedPongs.set(0);
    }

    void sendClientPing(Session clientSession) {
        if (closed.get() || clientSession == null || !clientSession.isOpen()) {
            return;
        }
        if (missedPongs.incrementAndGet() > MAX_MISSED_PONGS) {
            log.debug("远程浏览器客户端连续 {} 次 Ping 无 Pong 回应，判定为半开连接并回收槽位", MAX_MISSED_PONGS);
            teardownAsync(clientSession, CloseReason.CloseCodes.GOING_AWAY, "客户端连接超时无响应");
            return;
        }
        synchronized (clientSession) {
            if (closed.get() || !clientSession.isOpen()) {
                return;
            }
            try {
                clientSession.getBasicRemote().sendPing(ByteBuffer.wrap(new byte[]{1}));
            } catch (IOException | IllegalStateException e) {
                log.debug("远程浏览器客户端保活探测失败，回收连接: {}", e.getMessage());
                teardownAsync(clientSession, CloseReason.CloseCodes.GOING_AWAY, "客户端连接已断开");
            }
        }
    }

    private void cancelPingTask() {
        ScheduledFuture<?> task = pingTaskRef.getAndSet(null);
        if (task != null) {
            task.cancel(false);
        }
    }

    void enqueueClientBinary(Session clientSession, ByteBuffer message) {
        if (closed.get() || message == null || !message.hasRemaining()) {
            return;
        }
        missedPongs.set(0);
        ByteBuffer copy = ByteBuffer.allocate(message.remaining());
        copy.put(message);
        copy.flip();
        if (isUserInteractionRfbFrame(copy)) {
            processManager.touchActivity();
        }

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
            teardownAsync(clientSession, CloseReason.CloseCodes.TRY_AGAIN_LATER, "远程画布发送缓冲拥塞，请重试");
            return;
        }
        drainOutboundQueue(clientSession);
    }

    /**
     * 迭代蹦床方式冲刷有界上行队列：对本机回环同步完成的 {@code sendBinary} 保持 O(1) 栈深，
     * 防止连续鼠标/滑块输入在调用栈上深度递归导致 {@link StackOverflowError}。
     */
    private void drainOutboundQueue(Session clientSession) {
        while (true) {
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

            AtomicBoolean syncCompleted = new AtomicBoolean(false);
            try {
                CompletableFuture<WebSocket> cf = upstream.sendBinary(next, true);
                cf.whenComplete((ws, err) -> {
                    synchronized (outboundLock) {
                        outboundSending = false;
                    }
                    if (err != null) {
                        if (!closed.get()) {
                            log.debug("转发远程浏览器上行帧失败: {}", err.getMessage());
                            teardownAsync(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "本地远程画布隧道写入失败");
                        }
                        return;
                    }
                    // 仅当调用方已经退出循环（真正异步完成）时由回调继续拉起下一轮；同步完成时由外层 while 迭代
                    if (!syncCompleted.compareAndSet(false, true) && !closed.get()) {
                        drainOutboundQueue(clientSession);
                    }
                });
                if (!syncCompleted.compareAndSet(false, true)) {
                    // whenComplete 已同步触发 -> 在当前循环中迭代发送下一帧
                    if (closed.get()) {
                        return;
                    }
                    continue;
                }
                return;
            } catch (Throwable t) {
                synchronized (outboundLock) {
                    outboundSending = false;
                }
                if (!closed.get()) {
                    log.debug("调用上游 WebSocket 发送异常: {}", t.getMessage());
                    teardownAsync(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "本地远程画布隧道写入异常");
                }
                if (t instanceof Error err) {
                    throw err;
                }
                return;
            }
        }
    }

    /**
     * 仅在识别到客户端真实键鼠/触屏/剪贴板/窗口缩放等 RFB 交互帧时刷新空闲计时，
     * 忽略 noVNC 自动响应画面变化发出的 FramebufferUpdateRequest (3) / Fence (248) 等非交互帧。
     */
    static boolean isUserInteractionRfbFrame(ByteBuffer frame) {
        if (frame == null || !frame.hasRemaining()) {
            return false;
        }
        int len = frame.remaining();
        int msgType = Byte.toUnsignedInt(frame.get(frame.position()));
        return switch (msgType) {
            case 4 -> len >= 8;      // KeyEvent
            case 5 -> len >= 6;      // PointerEvent (mouse / touch)
            case 6 -> len >= 8;      // ClientCutText (clipboard)
            case 251 -> len >= 8;    // SetDesktopSize
            case 255 -> len >= 2;    // QEMU ExtendedKeyEvent
            default -> false;
        };
    }

    void attachUpstreamForTest(WebSocket upstream, Session clientSession) {
        upstreamSocketRef.set(upstream);
        drainOutboundQueue(clientSession);
    }

    @Override
    public void onClose(Session session, CloseReason closeReason) {
        teardownAsync(session, closeReason != null ? closeReason.getCloseCode() : CloseReason.CloseCodes.NORMAL_CLOSURE, "连接已关闭");
    }

    @Override
    public void onError(Session session, Throwable thr) {
        log.debug("远程浏览器 WebSocket 异常: {}", thr != null ? thr.getMessage() : "unknown");
        teardownAsync(session, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "连接异常");
    }

    private void teardownAsync(Session clientSession, CloseReason.CloseCode code, String reason) {
        teardown(clientSession, code, reason, true);
    }

    private void teardown(Session clientSession, CloseReason.CloseCode code, String reason) {
        teardown(clientSession, code, reason, false);
    }

    /**
     * 同步翻转 {@code closed} 状态并完成全部非阻塞清理（反注册、释槽、停 Ping、清队列、取消建连、摘除上游引用），
     * 防止已撤销会话在虚拟线程调度前继续闯过 {@code onOpen} 或转发帧；阻塞式网络关闭按需卸载至虚拟线程。
     */
    private void teardown(Session clientSession, CloseReason.CloseCode code, String reason, boolean asyncIo) {
        if (!closed.compareAndSet(false, true)) {
            return;
        }
        cancelPingTask();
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

        Runnable closeIo = () -> {
            closeUpstreamQuietly(upstream);
            closeClientQuietly(clientSession, code, reason);
        };
        if (asyncIo) {
            VIRTUAL_EXECUTOR.execute(closeIo);
        } else {
            closeIo.run();
        }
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

    private static void abortUpstreamQuietly(WebSocket ws) {
        if (ws == null) {
            return;
        }
        try {
            ws.abort();
        } catch (Exception ignored) {
        }
    }

    private static void closeUpstreamQuietly(WebSocket ws) {
        if (ws == null) {
            return;
        }
        try {
            CompletableFuture<WebSocket> closeFuture = ws.sendClose(WebSocket.NORMAL_CLOSURE, "closed");
            if (closeFuture != null) {
                closeFuture.orTimeout(1, TimeUnit.SECONDS)
                        .whenComplete((ignored, err) -> abortUpstreamQuietly(ws));
            } else {
                abortUpstreamQuietly(ws);
            }
        } catch (Exception ignored) {
            abortUpstreamQuietly(ws);
        }
    }

    private static void closeClientQuietly(Session session, CloseReason.CloseCode code, String reason) {
        if (session == null || !session.isOpen()) {
            return;
        }
        try {
            session.close(new CloseReason(code, reason != null ? reason : ""));
        } catch (IOException | IllegalStateException ignored) {
        }
    }

    private final class UpstreamListener implements WebSocket.Listener {
        private final Session clientSession;

        UpstreamListener(Session clientSession) {
            this.clientSession = clientSession;
        }

        @Override
        public void onOpen(WebSocket webSocket) {
            if (closed.get() || !clientSession.isOpen()) {
                abortUpstreamQuietly(webSocket);
                return;
            }
            webSocket.request(1);
        }

        @Override
        public CompletionStage<?> onBinary(WebSocket webSocket, ByteBuffer data, boolean last) {
            if (closed.get() || !clientSession.isOpen()) {
                abortUpstreamQuietly(webSocket);
                return CompletableFuture.completedFuture(null);
            }
            // 不因服务端下行画面更新刷新空闲计时，避免后台采集或页面动画令无人值守投屏永不自动停止；
            // 立即复制分片并将阻塞发送卸载到虚拟线程，绝不在 HttpClient 共享 SelectorManager 线程上阻塞写客户端；
            // 通过返回 CompletableFuture 并在写完后再 request(1)，完整保留单分片背压与 RFB 字节流顺序。
            byte[] chunk = new byte[data.remaining()];
            data.get(chunk);
            return CompletableFuture.runAsync(() -> {
                if (closed.get() || !clientSession.isOpen()) {
                    abortUpstreamQuietly(webSocket);
                    return;
                }
                if (!sendBinaryFragmentToClient(ByteBuffer.wrap(chunk), last)) {
                    abortUpstreamQuietly(webSocket);
                    return;
                }
                if (!closed.get()) {
                    webSocket.request(1);
                }
            }, VIRTUAL_EXECUTOR);
        }

        @Override
        public CompletionStage<?> onClose(WebSocket webSocket, int statusCode, String reason) {
            teardownAsync(clientSession, CloseReason.CloseCodes.NORMAL_CLOSURE, "远程画布流已结束");
            return CompletableFuture.completedFuture(null);
        }

        @Override
        public void onError(WebSocket webSocket, Throwable error) {
            teardownAsync(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "本地隧道中断");
        }

        private boolean sendBinaryFragmentToClient(ByteBuffer payload, boolean isLast) {
            synchronized (clientSession) {
                if (closed.get() || !clientSession.isOpen()) {
                    return false;
                }
                try {
                    clientSession.getBasicRemote().sendBinary(payload, isLast);
                    return true;
                } catch (IOException | IllegalStateException e) {
                    teardownAsync(clientSession, CloseReason.CloseCodes.UNEXPECTED_CONDITION, "写入客户端失败");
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
            String requestScheme = request.getRequestURI() != null ? request.getRequestURI().getScheme() : null;
            boolean trustProxy = runtimeProperties.getAuth() != null && runtimeProperties.getAuth().isTrustProxy();

            if (!validateHandshakeOrigin(
                    allHeaderValuesIgnoreCase(headers, "Origin"),
                    allHeaderValuesIgnoreCase(headers, "Host"),
                    allHeaderValuesIgnoreCase(headers, "X-Forwarded-Host"),
                    allHeaderValuesIgnoreCase(headers, "X-Forwarded-Proto"),
                    trustProxy,
                    requestScheme
            )) {
                log.warn("拦截跨源或非法来源头的远程浏览器 WebSocket 握手");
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
         * 统一校验 WebSocket 握手来源头集合（供 {@code AccessAuthFilter} 前置 403 拦截与本端点纵深防御复用）。
         */
        public static boolean validateHandshakeOrigin(
                List<String> originHeaders,
                List<String> hostHeaders,
                List<String> forwardedHostHeaders,
                List<String> forwardedProtoHeaders,
                boolean trustProxy,
                String requestScheme
        ) {
            List<String> origins = nonBlankValues(originHeaders);
            List<String> hosts = nonBlankValues(hostHeaders);
            if (origins.size() != 1 || hosts.size() > 1) {
                return false;
            }
            List<String> fwdHosts = nonBlankValues(forwardedHostHeaders);
            List<String> fwdProtos = nonBlankValues(forwardedProtoHeaders);
            if (trustProxy && (fwdHosts.size() > 1 || fwdProtos.size() > 1)) {
                return false;
            }
            return isOriginAllowed(
                    origins.get(0),
                    hosts.isEmpty() ? null : hosts.get(0),
                    fwdHosts.isEmpty() ? null : fwdHosts.get(0),
                    fwdProtos.isEmpty() ? null : fwdProtos.get(0),
                    trustProxy,
                    requestScheme
            );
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
                String normalizedProto = normalizeForwardedProto(forwardedProto.split(",")[0].trim());
                if (normalizedProto == null) {
                    return false;
                }
                expectedProto = normalizedProto;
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

        private static String normalizeForwardedProto(String rawProto) {
            if (rawProto == null || rawProto.isBlank()) {
                return null;
            }
            String lower = rawProto.trim().toLowerCase(Locale.ROOT);
            return switch (lower) {
                case "http", "ws" -> "http";
                case "https", "wss" -> "https";
                default -> null;
            };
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

        private static List<String> nonBlankValues(List<String> values) {
            if (values == null || values.isEmpty()) {
                return List.of();
            }
            List<String> out = new ArrayList<>(values.size());
            for (String v : values) {
                if (v != null && !v.isBlank()) {
                    out.add(v.trim());
                }
            }
            return out;
        }

        private static List<String> allHeaderValuesIgnoreCase(Map<String, List<String>> headers, String name) {
            if (headers == null || headers.isEmpty()) {
                return List.of();
            }
            List<String> out = new ArrayList<>();
            for (Map.Entry<String, List<String>> entry : headers.entrySet()) {
                if (entry.getKey() != null && entry.getKey().equalsIgnoreCase(name) && entry.getValue() != null) {
                    out.addAll(entry.getValue());
                }
            }
            return out;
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
