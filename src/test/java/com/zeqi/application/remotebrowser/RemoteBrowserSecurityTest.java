package com.zeqi.application.remotebrowser;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.AccessAuthFilter;
import com.zeqi.application.security.AuthLockService;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServlet;
import jakarta.websocket.server.HandshakeRequest;
import jakarta.websocket.server.ServerEndpointConfig;
import org.apache.tomcat.websocket.server.WsSci;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.web.embedded.tomcat.TomcatServletWebServerFactory;
import org.springframework.boot.web.server.WebServer;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockFilterChain;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.Proxy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 单端口 9527 认证远程扫码画布安全与可靠性闭环单测：
 * - 未登录 / 配置损坏访问 /remote-browser/** 与 /api/remote-browser/ws 一律 401（含编码/分号/双斜杠变体）；
 * - 路径穿越与非规范前缀严格拦截，CSP 收紧 connect-src 'self'；
 * - WebSocket 握手严格同源校验（防 userinfo、路径注入、重复 Origin、TLS 降级与未授信反代头）；
 * - 锁屏 / 改密 / 下线全部设备 / 会话过期时同步断开活跃远程浏览器连接；
 * - x11vnc IPv4 回环参数、并发连接上限、空闲回收防误杀与上行二进制帧严格串行队列。
 */
class RemoteBrowserSecurityTest {

    @Test
    void unauthenticatedRemoteBrowserAssetAndWsHandshakeReturn401(@TempDir Path tempDir) throws Exception {
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        AuthLockService authService = fastAuthService(props, Clock.systemUTC());
        authService.initialize();
        AccessAuthFilter filter = new AccessAuthFilter(authService);

        // 1. 首次待设密状态：访问 /remote-browser/vnc.html 与 /api/remote-browser/ws 均返回 401
        MockHttpServletRequest reqAsset = new MockHttpServletRequest("GET", "/remote-browser/vnc.html");
        MockHttpServletResponse respAsset = new MockHttpServletResponse();
        filter.doFilter(reqAsset, respAsset, new MockFilterChain());
        assertEquals(401, respAsset.getStatus());

        MockHttpServletRequest reqWs = new MockHttpServletRequest("GET", "/api/remote-browser/ws");
        MockHttpServletResponse respWs = new MockHttpServletResponse();
        filter.doFilter(reqWs, respWs, new MockFilterChain());
        assertEquals(401, respWs.getStatus());

        // 2. 完成设密后，未携带 ZEQI_SESSION Cookie 依然全部 401
        String setupToken = Files.readString(props.resolveAuthSetupTokenFile(), StandardCharsets.UTF_8).trim();
        AuthLockService.SetupOutcome setup = authService.setupInitialPassword("StrongPass123!", true, setupToken, "127.0.0.1");
        assertTrue(setup.success());

        MockHttpServletRequest lockedAsset = new MockHttpServletRequest("GET", "/remote-browser/vnc.html");
        MockHttpServletResponse lockedAssetResp = new MockHttpServletResponse();
        filter.doFilter(lockedAsset, lockedAssetResp, new MockFilterChain());
        assertEquals(401, lockedAssetResp.getStatus());

        // 3. 登录后携带有效 ZEQI_SESSION Cookie 放行
        AuthLockService.LoginOutcome login = authService.login("StrongPass123!", true, "127.0.0.1");
        assertTrue(login.success());
        MockHttpServletRequest authedAsset = new MockHttpServletRequest("GET", "/remote-browser/vnc.html");
        authedAsset.setCookies(new jakarta.servlet.http.Cookie(AuthLockService.SESSION_COOKIE_NAME, login.sessionToken()));
        MockHttpServletResponse authedAssetResp = new MockHttpServletResponse();
        AtomicBoolean passedChain = new AtomicBoolean(false);
        filter.doFilter(authedAsset, authedAssetResp, (req, res) -> passedChain.set(true));
        assertTrue(passedChain.get());
        assertEquals(200, authedAssetResp.getStatus());
        assertNotNull(authedAsset.getAttribute(AccessAuthFilter.AUTH_SESSION_HASH_ATTR));
    }

    @Test
    void encodedSemicolonAndDoubleSlashPathsCannotBypassAuthFilterOrFallbackToVncHtml(@TempDir Path tempDir) throws Exception {
        Path novncDir = tempDir.resolve("novnc");
        Files.createDirectories(novncDir);
        Files.writeString(novncDir.resolve("vnc.html"), "<html>ok</html>", StandardCharsets.UTF_8);

        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        props.getRemoteBrowser().setNovncDir(novncDir.toString());
        AuthLockService authService = fastAuthService(props, Clock.systemUTC());
        authService.initialize();
        AccessAuthFilter filter = new AccessAuthFilter(authService);
        RemoteBrowserProcessManager manager = new RemoteBrowserProcessManager(props);
        RemoteBrowserController controller = new RemoteBrowserController(props, manager);

        // 1. 编码、分号矩阵参数、双斜杠与点段变体绝不可绕过 AccessAuthFilter
        for (String bypassUri : new String[]{
                "/%72emote-browser",
                "/%72emote-browser/vnc.html",
                "/remote-browser;a=1",
                "/remote-browser;a=1/vnc.html",
                "//remote-browser/vnc.html",
                "/%61pi/remote-browser/status",
                "/api;x=1/remote-browser/status",
                "/%61pi/remote-browser/ws",
                "/api;x=1/remote-browser/ws",
                "/foo/../api/remote-browser/status"
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", bypassUri);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            AtomicBoolean passed = new AtomicBoolean(false);
            filter.doFilter(req, resp, (r, s) -> passed.set(true));
            assertFalse(passed.get(), "畸形/编码路径绝不可绕过鉴权过滤器: " + bypassUri);
            assertEquals(401, resp.getStatus(), "未登录访问必须返回 401: " + bypassUri);
        }

        // 2. RemoteBrowserController 对非规范前缀严禁静默回退到 vnc.html
        for (String malformedUri : new String[]{
                "/%72emote-browser",
                "/%72emote-browser/vnc.html",
                "/remote-browser;a=1",
                "//remote-browser/vnc.html"
        }) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", malformedUri);
            var resp = controller.serveNovncAsset(req);
            assertEquals(HttpStatus.BAD_REQUEST, resp.getStatusCode(),
                    "非规范前缀必须直接拒绝 400 而非回退 vnc.html: " + malformedUri);
        }
    }

    @Test
    void corruptedAuthConfigFailsClosedAndStopStreamRequiresCsrfHeader(@TempDir Path tempDir) throws Exception {
        // 1. 配置文件损坏 Fail-Closed
        ZeQiRuntimeProperties corruptedProps = serverProps(tempDir.resolve("corrupted"), true);
        Files.createDirectories(corruptedProps.resolveAuthLockFile().getParent());
        Files.writeString(corruptedProps.resolveAuthLockFile(), "{broken-json", StandardCharsets.UTF_8);

        AuthLockService corruptedAuth = fastAuthService(corruptedProps, Clock.systemUTC());
        corruptedAuth.initialize();
        AccessAuthFilter corruptedFilter = new AccessAuthFilter(corruptedAuth);

        for (String uri : new String[]{"/remote-browser/vnc.html", "/api/remote-browser/status", "/api/remote-browser/ws"}) {
            MockHttpServletRequest req = new MockHttpServletRequest("GET", uri);
            MockHttpServletResponse resp = new MockHttpServletResponse();
            corruptedFilter.doFilter(req, resp, new MockFilterChain());
            assertEquals(401, resp.getStatus(), "配置损坏时必须 Fail-Closed 返回 401: " + uri);
            assertTrue(resp.getContentAsString().contains("AUTH_CONFIG_CORRUPTED"));
        }
        assertFalse(corruptedAuth.authenticateCookieHeader(AuthLockService.SESSION_COOKIE_NAME + "=any").authenticated());

        // 2. POST /api/remote-browser/stop-stream 必须校验 X-ZeQi-Request 防 CSRF
        ZeQiRuntimeProperties validProps = serverProps(tempDir.resolve("valid"), true);
        AuthLockService authService = fastAuthService(validProps, Clock.systemUTC());
        authService.initialize();
        String setupToken = Files.readString(validProps.resolveAuthSetupTokenFile(), StandardCharsets.UTF_8).trim();
        assertTrue(authService.setupInitialPassword("StrongPass123!", true, setupToken, "127.0.0.1").success());
        AuthLockService.LoginOutcome login = authService.login("StrongPass123!", true, "127.0.0.1");
        AccessAuthFilter filter = new AccessAuthFilter(authService);

        MockHttpServletRequest noCsrf = new MockHttpServletRequest("POST", "/api/remote-browser/stop-stream");
        noCsrf.setCookies(new jakarta.servlet.http.Cookie(AuthLockService.SESSION_COOKIE_NAME, login.sessionToken()));
        MockHttpServletResponse noCsrfResp = new MockHttpServletResponse();
        filter.doFilter(noCsrf, noCsrfResp, new MockFilterChain());
        assertEquals(403, noCsrfResp.getStatus());
        assertTrue(noCsrfResp.getContentAsString().contains("CSRF_HEADER_MISSING"));

        MockHttpServletRequest withCsrf = new MockHttpServletRequest("POST", "/api/remote-browser/stop-stream");
        withCsrf.setCookies(new jakarta.servlet.http.Cookie(AuthLockService.SESSION_COOKIE_NAME, login.sessionToken()));
        withCsrf.addHeader(AuthLockService.CSRF_HEADER_NAME, AuthLockService.CSRF_HEADER_VALUE);
        MockHttpServletResponse withCsrfResp = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        filter.doFilter(withCsrf, withCsrfResp, (r, s) -> passed.set(true));
        assertTrue(passed.get());
        assertEquals(200, withCsrfResp.getStatus());
    }

    @Test
    void pathTraversalIsBlockedAndValidNovncAssetServedWithStrictCspHeaders(@TempDir Path tempDir) throws Exception {
        Path novncDir = tempDir.resolve("novnc");
        Files.createDirectories(novncDir.resolve("core"));
        Files.writeString(novncDir.resolve("vnc.html"), "<html>ok</html>", StandardCharsets.UTF_8);
        Path outsideSecret = tempDir.resolve("secret.txt");
        Files.writeString(outsideSecret, "top-secret", StandardCharsets.UTF_8);

        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        props.getRemoteBrowser().setNovncDir(novncDir.toString());
        RemoteBrowserProcessManager manager = new RemoteBrowserProcessManager(props);
        RemoteBrowserController controller = new RemoteBrowserController(props, manager);

        // 1. 合法访问：校验完整安全响应头（含 connect-src 'self' 防止 vnc.html?host=evil.com 外连）
        MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/remote-browser/vnc.html");
        var okResp = controller.serveNovncAsset(okReq);
        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        assertEquals("SAMEORIGIN", okResp.getHeaders().getFirst("X-Frame-Options"));
        assertEquals("nosniff", okResp.getHeaders().getFirst("X-Content-Type-Options"));
        String csp = okResp.getHeaders().getFirst("Content-Security-Policy");
        assertNotNull(csp);
        assertTrue(csp.contains("frame-ancestors 'self'"));
        assertTrue(csp.contains("connect-src 'self'"));
        assertTrue(csp.contains("object-src 'none'"));

        // 2. 路径穿越拦截
        for (String badUri : new String[]{
                "/remote-browser/../secret.txt",
                "/remote-browser/%2e%2e/secret.txt",
                "/remote-browser/..\\secret.txt",
                "/remote-browser/core/../../secret.txt",
                "/remote-browser/%2fsecret.txt"
        }) {
            MockHttpServletRequest badReq = new MockHttpServletRequest("GET", badUri);
            var badResp = controller.serveNovncAsset(badReq);
            assertTrue(
                    badResp.getStatusCode() == HttpStatus.BAD_REQUEST || badResp.getStatusCode() == HttpStatus.FORBIDDEN,
                    "路径穿越必须被拦截: " + badUri + ", actual=" + badResp.getStatusCode()
            );
        }

        // 3. 指向目录外的符号链接拦截（若运行环境允许创建符号链接）
        Path symlink = novncDir.resolve("escape.txt");
        try {
            Files.createSymbolicLink(symlink, outsideSecret);
            assertNull(RemoteBrowserController.resolveSafeAssetPath(novncDir, "escape.txt"),
                    "指向 novncRoot 目录外的符号链接必须被拒绝");
        } catch (UnsupportedOperationException | java.nio.file.FileSystemException ignored) {
            // Windows 非管理员权限下跳过符号链接创建
        }

        // 4. 非 SERVER 模式不对外提供静态资源
        props.setRunMode("dev");
        var devResp = controller.serveNovncAsset(okReq);
        assertEquals(HttpStatus.NOT_FOUND, devResp.getStatusCode());
    }

    @Test
    void webSocketSameOriginCheckEnforcesHostTrustProxyAndStrictRfc6454(@TempDir Path tempDir) {
        // 同源直连放行
        assertTrue(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://127.0.0.1:9527", "127.0.0.1:9527", null, false));
        assertTrue(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://nas.example.com", "nas.example.com", null, false));

        // 跨源与缺省 Origin 拒绝
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://evil.example.com", "127.0.0.1:9527", null, false));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                null, "127.0.0.1:9527", null, false));

        // 拒绝 Origin / Host 中的 userinfo、path/query 注入与异常协议
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://user@127.0.0.1:9527", "127.0.0.1:9527", null, false));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://127.0.0.1:9527/evil", "127.0.0.1:9527", null, false));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://127.0.0.1:9527", "evil.com@127.0.0.1:9527", null, false));

        // 未开启 trustProxy 时，忽略伪造的 X-Forwarded-Host / X-Forwarded-Proto
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://nas.example.com", "127.0.0.1:9527", "nas.example.com", "https", false));
        // 开启 trustProxy 时，按 X-Forwarded-Host + X-Forwarded-Proto 放行同源反代并拒绝协议降级或非法值
        assertTrue(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://nas.example.com", "127.0.0.1:9527", "nas.example.com", "https", true));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://nas.example.com", "127.0.0.1:9527", "nas.example.com", "https", true));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://nas.example.com", "127.0.0.1:9527", "nas.example.com", "javascript", true));

        // 直连 HTTPS/WSS 严禁 http:// Origin 协议降级
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://nas.example.com", "nas.example.com", null, null, false, "https"));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://nas.example.com", "nas.example.com", null, null, false, "wss"));

        // 重复 Origin 头必须在 modifyHandshake 被拦截
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        AuthLockService authService = fastAuthService(props, Clock.systemUTC());
        RemoteBrowserProcessManager processManager = new RemoteBrowserProcessManager(props);
        var configurator = new RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator(props, authService, processManager);
        ServerEndpointConfig sec = ServerEndpointConfig.Builder
                .create(RemoteBrowserWebSocketEndpoint.class, RemoteBrowserWebSocketEndpoint.WS_PATH)
                .build();
        HandshakeRequest dupOriginReq = (HandshakeRequest) Proxy.newProxyInstance(
                HandshakeRequest.class.getClassLoader(),
                new Class<?>[]{HandshakeRequest.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "getHeaders" -> Map.of(
                            "Origin", List.of("http://127.0.0.1:9527", "https://evil.example.com"),
                            "Host", List.of("127.0.0.1:9527")
                    );
                    case "getRequestURI" -> URI.create("ws://127.0.0.1:9527/api/remote-browser/ws");
                    default -> null;
                }
        );
        configurator.modifyHandshake(sec, dupOriginReq, null);
        assertNotEquals(Boolean.TRUE, sec.getUserProperties().get(RemoteBrowserWebSocketEndpoint.PROP_AUTHORIZED));
    }

    @Test
    void processManagerEnforcesIpv4LoopbackFlagsConcurrencyLimitAndIdleRaceProtection(@TempDir Path tempDir) {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-20T00:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };

        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        props.getRemoteBrowser().setVncHost("::1");
        props.getRemoteBrowser().setWebsockifyHost("::1");
        props.getRemoteBrowser().setIdleTimeoutMinutes(15);

        RemoteBrowserProcessManager manager = new RemoteBrowserProcessManager(props, mutableClock, 2);

        // 1. 回环地址强制收敛 IPv4 127.0.0.1，x11vnc 强制带 -localhost -no6
        assertEquals("127.0.0.1", RemoteBrowserProcessManager.normalizeLoopbackHost("::1"));
        assertEquals("127.0.0.1", RemoteBrowserProcessManager.normalizeLoopbackHost("0.0.0.0"));
        assertEquals("ws://127.0.0.1:6080", manager.getWebsockifyTargetUri());
        List<String> x11vncCmd = RemoteBrowserProcessManager.buildX11vncCommand(":99", "127.0.0.1", 5900);
        assertTrue(x11vncCmd.contains("-localhost"));
        assertTrue(x11vncCmd.contains("-no6"));
        assertTrue(x11vncCmd.contains("-listen"));
        assertTrue(x11vncCmd.contains("127.0.0.1"));

        // 2. 并发连接槽位上限控制
        assertTrue(manager.tryAcquireConnectionSlot());
        assertTrue(manager.tryAcquireConnectionSlot());
        assertFalse(manager.tryAcquireConnectionSlot(), "超过最大并发连接数时必须拒绝");
        assertEquals(2, manager.getActiveConnectionCount());
        manager.onClientDisconnected();
        assertTrue(manager.tryAcquireConnectionSlot(), "释放槽位后应可重新申请");
        manager.onClientDisconnected();
        manager.onClientDisconnected();
        assertEquals(0, manager.getActiveConnectionCount());

        // 3. 空闲巡检：活动刚刷新时（即使 activeConnections == 0）绝不可误杀刚启动的投屏进程
        FakeProcess fakeX11vnc = new FakeProcess();
        FakeProcess fakeWebsockify = new FakeProcess();
        manager.attachProcessesForTest(fakeX11vnc, fakeWebsockify);
        manager.touchActivity();
        nowRef.set(nowRef.get().plusSeconds(14 * 60L));
        manager.stopStreamingIfIdle();
        assertTrue(fakeX11vnc.isAlive(), "未满空闲阈值不应停止 x11vnc");
        assertTrue(fakeWebsockify.isAlive(), "未满空闲阈值不应停止 websockify");

        // 超过 15 分钟空闲后正确自动停止
        nowRef.set(nowRef.get().plusSeconds(2 * 60L));
        manager.stopStreamingIfIdle();
        assertFalse(fakeX11vnc.isAlive(), "超过空闲阈值必须停止 x11vnc");
        assertFalse(fakeWebsockify.isAlive(), "超过空闲阈值必须停止 websockify");
    }

    @Test
    void outboundClientFramesAreBufferedBeforeUpstreamReadyAndSerializedOneAtATime(@TempDir Path tempDir) {
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        AuthLockService authService = fastAuthService(props, Clock.systemUTC());
        RemoteBrowserProcessManager processManager = new RemoteBrowserProcessManager(props);
        RemoteBrowserWebSocketEndpoint endpoint = new RemoteBrowserWebSocketEndpoint(props, authService, processManager);

        List<String> delivered = new ArrayList<>();
        List<CompletableFuture<WebSocket>> inFlightFutures = new ArrayList<>();
        AtomicInteger concurrentSends = new AtomicInteger(0);
        AtomicInteger maxConcurrentSends = new AtomicInteger(0);

        WebSocket fakeUpstream = (WebSocket) Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(),
                new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isOutputClosed" -> false;
                    case "sendBinary" -> {
                        int active = concurrentSends.incrementAndGet();
                        maxConcurrentSends.accumulateAndGet(active, Math::max);
                        if (active > 1) {
                            throw new IllegalStateException("Send pending");
                        }
                        ByteBuffer buf = (ByteBuffer) args[0];
                        byte[] bytes = new byte[buf.remaining()];
                        buf.get(bytes);
                        delivered.add(new String(bytes, StandardCharsets.UTF_8));
                        CompletableFuture<WebSocket> cf = new CompletableFuture<>();
                        inFlightFutures.add(cf);
                        yield cf.whenComplete((w, e) -> concurrentSends.decrementAndGet());
                    }
                    default -> null;
                }
        );

        // 1. 上游尚未就绪时先收到 2 帧握手数据 -> 缓冲不丢弃
        endpoint.enqueueClientBinary(null, ByteBuffer.wrap("frame-1".getBytes(StandardCharsets.UTF_8)));
        endpoint.enqueueClientBinary(null, ByteBuffer.wrap("frame-2".getBytes(StandardCharsets.UTF_8)));
        assertEquals(0, delivered.size());

        // 2. 上游连接就绪后自动冲刷第 1 帧，且此时再涌入 2 帧突发鼠标事件不会并发触发 sendBinary
        endpoint.attachUpstreamForTest(fakeUpstream, null);
        endpoint.enqueueClientBinary(null, ByteBuffer.wrap("frame-3".getBytes(StandardCharsets.UTF_8)));
        endpoint.enqueueClientBinary(null, ByteBuffer.wrap("frame-4".getBytes(StandardCharsets.UTF_8)));

        assertEquals(1, delivered.size());
        assertEquals(1, maxConcurrentSends.get());

        // 3. 逐个完成发送 future，确认严格按 FIFO 顺序串行送达全部 4 帧且最大并发始终为 1
        for (int i = 0; i < 4; i++) {
            assertEquals(i + 1, inFlightFutures.size());
            inFlightFutures.get(i).complete(fakeUpstream);
        }
        assertEquals(List.of("frame-1", "frame-2", "frame-3", "frame-4"), delivered);
        assertEquals(1, maxConcurrentSends.get(), "对 JDK WebSocket.sendBinary 必须严格串行单发");
    }

    @Test
    void sessionCloseableRevokedOnLogoutPasswordChangeRevokeAllAndExpiry(@TempDir Path tempDir) throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-20T00:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };

        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        AuthLockService authService = fastAuthService(props, mutableClock);
        authService.initialize();
        String setupToken = Files.readString(props.resolveAuthSetupTokenFile(), StandardCharsets.UTF_8).trim();
        assertTrue(authService.setupInitialPassword("InitialPass123!", true, setupToken, "127.0.0.1").success());

        // 1. 登出即刻断开对应 WebSocket
        AuthLockService.LoginOutcome login1 = authService.login("InitialPass123!", false, "127.0.0.1");
        AuthLockService.AuthRequestOutcome out1 = authService.authenticateCookieHeader(
                AuthLockService.SESSION_COOKIE_NAME + "=" + login1.sessionToken());
        assertTrue(out1.authenticated());
        AtomicBoolean ws1Closed = new AtomicBoolean(false);
        authService.registerSessionCloseable(out1.sessionTokenHash(), () -> ws1Closed.set(true));
        assertFalse(ws1Closed.get());

        MockHttpServletRequest logoutReq = new MockHttpServletRequest("POST", "/api/auth/logout");
        logoutReq.setCookies(new jakarta.servlet.http.Cookie(AuthLockService.SESSION_COOKIE_NAME, login1.sessionToken()));
        authService.logoutCurrentSession(logoutReq);
        assertTrue(ws1Closed.get(), "用户主动锁屏/登出时必须同步关闭远程浏览器 WebSocket");

        // 2. 下线全部设备即刻断开
        AuthLockService.LoginOutcome login2 = authService.login("InitialPass123!", true, "127.0.0.1");
        AuthLockService.AuthRequestOutcome out2 = authService.authenticateCookieHeader(
                AuthLockService.SESSION_COOKIE_NAME + "=" + login2.sessionToken());
        AtomicBoolean ws2Closed = new AtomicBoolean(false);
        authService.registerSessionCloseable(out2.sessionTokenHash(), () -> ws2Closed.set(true));
        authService.logoutAllSessions();
        assertTrue(ws2Closed.get(), "下线全部设备时必须同步关闭活跃远程浏览器 WebSocket");

        // 3. 修改密码即刻断开
        AuthLockService.LoginOutcome login3 = authService.login("InitialPass123!", true, "127.0.0.1");
        AuthLockService.AuthRequestOutcome out3 = authService.authenticateCookieHeader(
                AuthLockService.SESSION_COOKIE_NAME + "=" + login3.sessionToken());
        AtomicBoolean ws3Closed = new AtomicBoolean(false);
        authService.registerSessionCloseable(out3.sessionTokenHash(), () -> ws3Closed.set(true));
        authService.changePassword("InitialPass123!", "UpdatedPass456!", true);
        assertTrue(ws3Closed.get(), "修改密码时必须同步关闭活跃远程浏览器 WebSocket");

        // 4. 会话自然过期时定时清理即刻断开
        AuthLockService.LoginOutcome login4 = authService.login("UpdatedPass456!", false, "127.0.0.1");
        AuthLockService.AuthRequestOutcome out4 = authService.authenticateCookieHeader(
                AuthLockService.SESSION_COOKIE_NAME + "=" + login4.sessionToken());
        AtomicBoolean ws4Closed = new AtomicBoolean(false);
        authService.registerSessionCloseable(out4.sessionTokenHash(), () -> ws4Closed.set(true));
        nowRef.set(nowRef.get().plusSeconds(25 * 3600L));
        authService.evictExpiredSessionsAndStreams();
        assertTrue(ws4Closed.get(), "会话过期清理时必须同步关闭活跃远程浏览器 WebSocket");
    }

    @Test
    void embeddedTomcatUpgradesSameOriginAuthedWsAndBlocksUnauthOrCrossOrigin(@TempDir Path tempDir) throws Exception {
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        AuthLockService authService = fastAuthService(props, Clock.systemUTC());
        authService.initialize();
        String setupToken = Files.readString(props.resolveAuthSetupTokenFile(), StandardCharsets.UTF_8).trim();
        assertTrue(authService.setupInitialPassword("TomcatPass123!", true, setupToken, "127.0.0.1").success());
        AuthLockService.LoginOutcome login = authService.login("TomcatPass123!", true, "127.0.0.1");
        assertTrue(login.success());

        RemoteBrowserProcessManager processManager = new RemoteBrowserProcessManager(props);
        RemoteBrowserWebSocketRegistrar registrar = new RemoteBrowserWebSocketRegistrar(props, authService, processManager);
        AccessAuthFilter authFilter = new AccessAuthFilter(authService);

        AtomicReference<ServletContext> ctxRef = new AtomicReference<>();
        TomcatServletWebServerFactory factory = new TomcatServletWebServerFactory(0);
        factory.addContextCustomizers(context -> context.addServletContainerInitializer(new WsSci(), null));
        WebServer server = factory.getWebServer(servletContext -> {
            ctxRef.set(servletContext);
            servletContext.addServlet("dummy", new HttpServlet() {}).addMapping("/");
            var reg = servletContext.addFilter("accessAuthFilter", authFilter);
            reg.addMappingForUrlPatterns(null, false, "/*");
        });
        try {
            server.start();
            // 模拟 SmartInitializingSingleton 在 WsSci 之后执行注册
            registrar.setServletContext(ctxRef.get());
            registrar.afterSingletonsInstantiated();

            int port = server.getPort();
            URI wsUri = URI.create("ws://127.0.0.1:" + port + RemoteBrowserWebSocketEndpoint.WS_PATH);
            URI encodedWsUri = URI.create("ws://127.0.0.1:" + port + "/%61pi/remote-browser/ws");
            HttpClient client = HttpClient.newHttpClient();

            // 1. 未登录握手（含编码路径绕过尝试）必须被 AccessAuthFilter 直接拦截返回 HTTP 401
            for (URI target : new URI[]{wsUri, encodedWsUri}) {
                CompletionException unauthEx = assertThrows(CompletionException.class, () ->
                        client.newWebSocketBuilder()
                                .header("Origin", "http://127.0.0.1:" + port)
                                .subprotocols("binary")
                                .buildAsync(target, new WebSocket.Listener() {})
                                .join()
                );
                assertInstanceOf(WebSocketHandshakeException.class, unauthEx.getCause());
                assertEquals(401, ((WebSocketHandshakeException) unauthEx.getCause()).getResponse().statusCode());
            }

            // 2. 已登录但跨源 Origin 必须在端点内以 1008 VIOLATED_POLICY 拒绝关闭
            CompletableFuture<Integer> evilCloseCode = new CompletableFuture<>();
            WebSocket evilWs = client.newWebSocketBuilder()
                    .header("Origin", "https://evil.example.com")
                    .header("Cookie", AuthLockService.SESSION_COOKIE_NAME + "=" + login.sessionToken())
                    .subprotocols("binary")
                    .buildAsync(wsUri, new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                            evilCloseCode.complete(statusCode);
                            return null;
                        }
                    })
                    .get(5, TimeUnit.SECONDS);
            assertEquals(1008, evilCloseCode.get(5, TimeUnit.SECONDS), "跨源握手必须返回 1008 策略拒绝");
            evilWs.abort();

            // 3. 已登录同源握手必须成功 101 升级并进入端点（测试环境无 x11vnc 时以 1011 预期退出，且槽位归零无泄漏）
            CompletableFuture<Integer> okCloseCode = new CompletableFuture<>();
            WebSocket okWs = client.newWebSocketBuilder()
                    .header("Origin", "http://127.0.0.1:" + port)
                    .header("Cookie", AuthLockService.SESSION_COOKIE_NAME + "=" + login.sessionToken())
                    .subprotocols("binary")
                    .buildAsync(wsUri, new WebSocket.Listener() {
                        @Override
                        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
                            okCloseCode.complete(statusCode);
                            return null;
                        }
                    })
                    .get(5, TimeUnit.SECONDS);
            assertEquals("binary", okWs.getSubprotocol());
            assertEquals(1011, okCloseCode.get(5, TimeUnit.SECONDS), "同源已认证连接应完成 101 升级并尝试启动本地投屏");
            assertEquals(0, processManager.getActiveConnectionCount(), "启动失败退出后必须释放并发连接槽位");
            okWs.abort();
        } finally {
            server.stop();
        }
    }

    private static final class FakeProcess extends Process {
        private final AtomicBoolean alive = new AtomicBoolean(true);

        @Override public java.io.OutputStream getOutputStream() { return java.io.OutputStream.nullOutputStream(); }
        @Override public java.io.InputStream getInputStream() { return java.io.InputStream.nullInputStream(); }
        @Override public java.io.InputStream getErrorStream() { return java.io.InputStream.nullInputStream(); }
        @Override public int waitFor() { alive.set(false); return 0; }
        @Override public boolean waitFor(long timeout, TimeUnit unit) { return !alive.get(); }
        @Override public int exitValue() { return 0; }
        @Override public void destroy() { alive.set(false); }
        @Override public Process destroyForcibly() { alive.set(false); return this; }
        @Override public boolean isAlive() { return alive.get(); }
        @Override public java.util.stream.Stream<ProcessHandle> descendants() { return java.util.stream.Stream.empty(); }
    }

    private static AuthLockService fastAuthService(ZeQiRuntimeProperties props, Clock clock) {
        AuthLockService svc = new AuthLockService(props);
        ReflectionTestUtils.setField(svc, "clock", clock);
        ReflectionTestUtils.setField(svc, "pbkdf2Iterations", 10_000);
        return svc;
    }

    private static ZeQiRuntimeProperties serverProps(Path dataDir, boolean remoteEnabled) {
        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setRunMode("server");
        props.setDataDir(dataDir.toString());
        props.getRemoteBrowser().setEnabled(remoteEnabled);
        return props;
    }
}
