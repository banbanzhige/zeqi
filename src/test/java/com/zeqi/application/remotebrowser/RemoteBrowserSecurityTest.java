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

        // 1. 编码、分号矩阵参数、%3b 编码分号、双斜杠、精确 /api 与点段变体绝不可绕过 AccessAuthFilter
        for (String bypassUri : new String[]{
                "/api",
                "/api/config/..%3b",
                "/api/x/..%3b/health",
                "/remote-browser/..%3b",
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
            if ("/api/config/..%3b".equals(bypassUri)) {
                // 模拟 Tomcat 已将 %3b 解码为字面 ';' 后写入 servletPath，验证不会二次剥离成 /api
                req.setServletPath("/api/config/..;");
            } else if ("/api/x/..%3b/health".equals(bypassUri)) {
                req.setServletPath("/api/x/..;/health");
            }
            MockHttpServletResponse resp = new MockHttpServletResponse();
            AtomicBoolean passed = new AtomicBoolean(false);
            filter.doFilter(req, resp, (r, s) -> passed.set(true));
            assertFalse(passed.get(), "畸形/编码路径绝不可绕过鉴权过滤器: " + bypassUri);
            assertEquals(401, resp.getStatus(), "未登录访问必须返回 401: " + bypassUri);
        }

        // 验证 canonicalizePath 严格对齐 Tomcat：先剥离未编码 ';' 再解码 %3b，保留字面 '..;' 绝不误弹段
        assertEquals("/api/config/..;", AccessAuthFilter.canonicalizePath("/api/config/..%3b"));
        assertEquals("/api/x/..;/health", AccessAuthFilter.canonicalizePath("/api/x/..%3b/health"));
        assertEquals("/api/health", AccessAuthFilter.canonicalizePath("/api;v=1/health;foo=bar"));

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
        // 开启 trustProxy 时，按 X-Forwarded-Host + X-Forwarded-Proto（兼容 ws/wss 归一）放行同源反代并拒绝协议降级或非法值
        assertTrue(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://nas.example.com", "127.0.0.1:9527", "nas.example.com", "https", true));
        assertTrue(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://nas.example.com", "127.0.0.1:9527", "nas.example.com", "wss", true));
        assertTrue(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://nas.example.com", "127.0.0.1:9527", "nas.example.com", "ws", true));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://nas.example.com", "127.0.0.1:9527", "nas.example.com", "wss", true));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://nas.example.com", "127.0.0.1:9527", "nas.example.com", "https", true));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://nas.example.com", "127.0.0.1:9527", "nas.example.com", "javascript", true));
        // trustProxy=true 时拒绝重复 X-Forwarded-Host / X-Forwarded-Proto 头
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.validateHandshakeOrigin(
                List.of("https://nas.example.com"),
                List.of("127.0.0.1:9527"),
                List.of("nas.example.com", "evil.example.com"),
                List.of("https"),
                true,
                "http"
        ));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.validateHandshakeOrigin(
                List.of("https://nas.example.com"),
                List.of("127.0.0.1:9527"),
                List.of("nas.example.com"),
                List.of("https", "http"),
                true,
                "http"
        ));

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
        assertTrue(x11vncCmd.contains("-noipv6"));
        assertTrue(x11vncCmd.contains("-listen"));
        assertTrue(x11vncCmd.contains("127.0.0.1"));
        assertTrue(RemoteBrowserProcessManager.STREAMING_PROCESS_START_TIMEOUT_MS >= 15_000L,
                "x11vnc/websockify 端口等待超时须覆盖冷启动 Chromium 时的并发争抢");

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

        // 4. Xvfb 未就绪时优先拦截；就绪且端口已被非受管进程占用时必须快速失败（绝不静默复用未知服务）
        RemoteBrowserProcessManager noDisplayMgr = new RemoteBrowserProcessManager(props, mutableClock, 2, () -> false);
        java.io.IOException xvfbEx = assertThrows(java.io.IOException.class, noDisplayMgr::ensureStreamingReady);
        assertTrue(xvfbEx.getMessage().contains("Xvfb"), "虚拟显示未就绪时必须明确提示 Xvfb 异常: " + xvfbEx.getMessage());

        try (java.net.ServerSocket occupied = new java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1"))) {
            ZeQiRuntimeProperties portConflictProps = serverProps(tempDir.resolve("port-conflict"), true);
            portConflictProps.getRemoteBrowser().setVncPort(occupied.getLocalPort());
            RemoteBrowserProcessManager conflictMgr = new RemoteBrowserProcessManager(portConflictProps, mutableClock, 2, () -> true);
            java.io.IOException ex = assertThrows(java.io.IOException.class, conflictMgr::ensureStreamingReady);
            assertTrue(ex.getMessage().contains("已被其他进程占用"),
                    "端口占用必须明确失败而不静默复用: " + ex.getMessage());
        } catch (java.io.IOException e) {
            fail("分配临时端口失败: " + e.getMessage());
        }

        // 5. shutdown 后禁止再申请连接槽或重启投屏进程
        manager.shutdown();
        assertFalse(manager.tryAcquireConnectionSlot(), "shutdown 后不得再分配连接槽位");
        assertThrows(IllegalStateException.class, manager::ensureStreamingReady, "shutdown 后不得复活投屏进程");
    }

    @Test
    void processManagerAvailabilityRequiresReadableVncHtmlAndReadyDisplay(@TempDir Path tempDir) throws Exception {
        Path novncDir = tempDir.resolve("novnc");
        Files.createDirectories(novncDir);
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        props.getRemoteBrowser().setNovncDir(novncDir.toString());

        AtomicBoolean displayReady = new AtomicBoolean(true);
        RemoteBrowserProcessManager manager = new RemoteBrowserProcessManager(
                props, Clock.systemUTC(), 2, displayReady::get);

        // 1. 仅有目录但缺少 vnc.html 时不可用
        assertFalse(manager.isViewerReady());
        assertTrue(manager.isDisplayReady());
        assertFalse(manager.isAvailable());
        Map<String, Object> snapNoHtml = manager.getStatusSnapshot();
        assertEquals(false, snapNoHtml.get("available"));
        assertEquals(false, snapNoHtml.get("viewerReady"));
        assertEquals(true, snapNoHtml.get("displayReady"));
        assertNull(snapNoHtml.get("viewerUrl"));
        assertNull(snapNoHtml.get("wsPath"));

        // 2. 存在 vnc.html 但 Xvfb Socket 未就绪时同样不可用
        Files.writeString(novncDir.resolve("vnc.html"), "<html>ok</html>", StandardCharsets.UTF_8);
        displayReady.set(false);
        assertTrue(manager.isViewerReady());
        assertFalse(manager.isDisplayReady());
        assertFalse(manager.isAvailable());
        Map<String, Object> snapNoDisplay = manager.getStatusSnapshot();
        assertEquals(false, snapNoDisplay.get("available"));
        assertEquals(true, snapNoDisplay.get("viewerReady"));
        assertEquals(false, snapNoDisplay.get("displayReady"));
        assertNull(snapNoDisplay.get("viewerUrl"));
        assertNull(snapNoDisplay.get("wsPath"));

        // 3. 两者同时就绪时对外可用
        displayReady.set(true);
        assertTrue(manager.isAvailable());
        Map<String, Object> snapReady = manager.getStatusSnapshot();
        assertEquals(true, snapReady.get("available"));
        assertEquals(true, snapReady.get("viewerReady"));
        assertEquals(true, snapReady.get("displayReady"));
        assertNotNull(snapReady.get("viewerUrl"));
        assertEquals(RemoteBrowserWebSocketEndpoint.WS_PATH, snapReady.get("wsPath"));

        // 4. RemoteBrowserController status 接口透出 browserRunning 字段，且未启用远程画布时 launch-browser 返回 404
        RemoteBrowserController readyCtrl = new RemoteBrowserController(props, manager);
        var statusResp = readyCtrl.status();
        assertEquals(HttpStatus.OK, statusResp.getStatusCode());
        assertEquals(false, statusResp.getBody().get("browserRunning"));

        ZeQiRuntimeProperties disabledProps = serverProps(tempDir.resolve("disabled"), false);
        RemoteBrowserController disabledCtrl = new RemoteBrowserController(
                disabledProps, new RemoteBrowserProcessManager(disabledProps, Clock.systemUTC(), 2, () -> true));
        MockHttpServletRequest launchReq = new MockHttpServletRequest("POST", "/api/remote-browser/launch-browser");
        launchReq.setRemoteAddr("127.0.0.1");
        assertEquals(HttpStatus.NOT_FOUND, disabledCtrl.launchBrowser(launchReq).getStatusCode());
    }

    @Test
    void rfbIdleActivityTracksOnlyUserInteractionFrames(@TempDir Path tempDir) {
        // 1. 静态 RFB 帧分类判定：仅真实键鼠/触屏/剪贴板/缩放输入算用户交互
        assertFalse(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(null));
        assertFalse(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.allocate(0)));
        assertFalse(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[10]))); // SetPixelFormat (0)
        assertFalse(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[]{3, 1, 0, 0, 0, 0, 0, 10, 0, 10}))); // FramebufferUpdateRequest (3)
        assertFalse(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[]{(byte) 248, 0, 0, 0, 0, 0, 0, 0}))); // Fence (248)
        assertFalse(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[]{4, 1, 0, 0}))); // 截断 KeyEvent
        assertFalse(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[]{5, 1, 0}))); // 截断 PointerEvent

        assertTrue(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[]{4, 1, 0, 0, 0, 0, 0, 65}))); // KeyEvent (4)
        assertTrue(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[]{5, 1, 0, 10, 0, 20}))); // PointerEvent (5)
        assertTrue(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[]{6, 0, 0, 0, 0, 0, 0, 0}))); // ClientCutText (6)
        assertTrue(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[]{(byte) 251, 0, 0, 0, 0, 0, 0, 0}))); // SetDesktopSize (251)
        assertTrue(RemoteBrowserWebSocketEndpoint.isUserInteractionRfbFrame(ByteBuffer.wrap(new byte[]{(byte) 255, 0}))); // QEMU ExtendedKeyEvent (255)

        // 2. 端到端空闲回收验证：仅收 FramebufferUpdateRequest / Fence 不得续命，真实 PointerEvent 必须刷新空闲计时
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-20T00:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        props.getRemoteBrowser().setIdleTimeoutMinutes(15);
        AuthLockService authService = fastAuthService(props, mutableClock);
        RemoteBrowserProcessManager manager = new RemoteBrowserProcessManager(props, mutableClock, 2, () -> true);
        RemoteBrowserWebSocketEndpoint endpoint = new RemoteBrowserWebSocketEndpoint(props, authService, manager);

        FakeProcess vnc1 = new FakeProcess();
        FakeProcess ws1 = new FakeProcess();
        manager.attachProcessesForTest(vnc1, ws1);
        manager.touchActivity();

        nowRef.set(nowRef.get().plusSeconds(10 * 60L));
        endpoint.enqueueClientBinary(null, ByteBuffer.wrap(new byte[]{3, 1, 0, 0, 0, 0, 0, 10, 0, 10}));
        endpoint.enqueueClientBinary(null, ByteBuffer.wrap(new byte[]{(byte) 248, 0, 0, 0, 0, 0, 0, 0}));

        nowRef.set(nowRef.get().plusSeconds(6 * 60L));
        manager.stopStreamingIfIdle();
        assertFalse(vnc1.isAlive(), "非交互 RFB 帧不应阻止闲置自动停流 (x11vnc)");
        assertFalse(ws1.isAlive(), "非交互 RFB 帧不应阻止闲置自动停流 (websockify)");

        // 发送真实 PointerEvent 鼠标/触屏交互帧应刷新空闲计时
        FakeProcess vnc2 = new FakeProcess();
        FakeProcess ws2 = new FakeProcess();
        manager.attachProcessesForTest(vnc2, ws2);
        manager.touchActivity();

        nowRef.set(nowRef.get().plusSeconds(10 * 60L));
        endpoint.enqueueClientBinary(null, ByteBuffer.wrap(new byte[]{5, 1, 0, 10, 0, 20}));

        nowRef.set(nowRef.get().plusSeconds(10 * 60L));
        manager.stopStreamingIfIdle();
        assertTrue(vnc2.isAlive(), "真实键鼠/触屏交互应刷新空闲计时 (x11vnc)");
        assertTrue(ws2.isAlive(), "真实键鼠/触屏交互应刷新空闲计时 (websockify)");
    }

    @Test
    void pingKeepaliveTracksPongAndReclaimsHalfOpenClientWithoutRefreshingIdle(@TempDir Path tempDir) throws Exception {
        AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-20T00:00:00Z"));
        Clock mutableClock = new Clock() {
            @Override public ZoneOffset getZone() { return ZoneOffset.UTC; }
            @Override public Clock withZone(java.time.ZoneId zone) { return this; }
            @Override public Instant instant() { return nowRef.get(); }
        };
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        props.getRemoteBrowser().setIdleTimeoutMinutes(15);
        AuthLockService authService = fastAuthService(props, mutableClock);
        RemoteBrowserProcessManager manager = new RemoteBrowserProcessManager(props, mutableClock, 2, () -> true);
        RemoteBrowserWebSocketEndpoint endpoint = new RemoteBrowserWebSocketEndpoint(props, authService, manager);

        AtomicBoolean sessionOpen = new AtomicBoolean(true);
        AtomicInteger pingsSent = new AtomicInteger(0);
        CompletableFuture<Boolean> closedSignal = new CompletableFuture<>();

        jakarta.websocket.RemoteEndpoint.Basic fakeBasic = (jakarta.websocket.RemoteEndpoint.Basic) Proxy.newProxyInstance(
                jakarta.websocket.RemoteEndpoint.Basic.class.getClassLoader(),
                new Class<?>[]{jakarta.websocket.RemoteEndpoint.Basic.class},
                (proxy, method, args) -> {
                    if ("sendPing".equals(method.getName())) {
                        pingsSent.incrementAndGet();
                    }
                    return null;
                }
        );
        jakarta.websocket.Session fakeSession = (jakarta.websocket.Session) Proxy.newProxyInstance(
                jakarta.websocket.Session.class.getClassLoader(),
                new Class<?>[]{jakarta.websocket.Session.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isOpen" -> sessionOpen.get();
                    case "getBasicRemote" -> fakeBasic;
                    case "close" -> {
                        sessionOpen.set(false);
                        closedSignal.complete(true);
                        yield null;
                    }
                    default -> null;
                }
        );

        // 1. 收到 Pong 应重置失联计数，且不得延长空闲自动停流计时
        FakeProcess vnc = new FakeProcess();
        FakeProcess ws = new FakeProcess();
        manager.attachProcessesForTest(vnc, ws);
        manager.touchActivity();

        endpoint.sendClientPing(fakeSession);
        endpoint.sendClientPing(fakeSession);
        assertEquals(2, pingsSent.get());
        assertTrue(sessionOpen.get());

        nowRef.set(nowRef.get().plusSeconds(10 * 60L));
        endpoint.onClientPongReceived();
        nowRef.set(nowRef.get().plusSeconds(6 * 60L));
        manager.stopStreamingIfIdle();
        assertFalse(vnc.isAlive(), "收到保活 Pong 不应延长 15 分钟无操作停流计时 (x11vnc)");
        assertFalse(ws.isAlive(), "收到保活 Pong 不应延长 15 分钟无操作停流计时 (websockify)");

        // 2. 重置后再次连续 2 次 Ping 无回应，第 3 次触发半开超时回收关闭客户端会话
        endpoint.sendClientPing(fakeSession);
        endpoint.sendClientPing(fakeSession);
        assertEquals(4, pingsSent.get());
        assertTrue(sessionOpen.get());

        endpoint.sendClientPing(fakeSession);
        assertTrue(closedSignal.get(3, TimeUnit.SECONDS), "连续 2 次 Ping 无 Pong 回应必须回收半开客户端会话");
        assertFalse(sessionOpen.get());
    }

    @Test
    void authLockRegisterAndRemoveSessionCloseableNeverDropsConcurrentBucket(@TempDir Path tempDir) throws Exception {
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        AuthLockService authService = fastAuthService(props, Clock.systemUTC());
        authService.initialize();
        String setupToken = Files.readString(props.resolveAuthSetupTokenFile(), StandardCharsets.UTF_8).trim();
        assertTrue(authService.setupInitialPassword("ConcurrentPass123!", true, setupToken, "127.0.0.1").success());
        AuthLockService.LoginOutcome login = authService.login("ConcurrentPass123!", true, "127.0.0.1");
        AuthLockService.AuthRequestOutcome out = authService.authenticateCookieHeader(
                AuthLockService.SESSION_COOKIE_NAME + "=" + login.sessionToken());
        assertTrue(out.authenticated());
        String hash = out.sessionTokenHash();

        // 模拟多轮「重连画布」：并发注销旧句柄 + 登记新句柄，最后保留的活跃连接在 logoutAll 时必须 100% 被断开
        List<AtomicBoolean> survivors = new ArrayList<>();
        for (int round = 0; round < 50; round++) {
            AutoCloseable oldHandle = authService.registerSessionCloseable(hash, () -> {});
            AtomicBoolean survivorClosed = new AtomicBoolean(false);
            survivors.add(survivorClosed);

            CompletableFuture<Void> removeOld = CompletableFuture.runAsync(() -> {
                try {
                    oldHandle.close();
                } catch (Exception ignored) {
                }
            });
            CompletableFuture<AutoCloseable> addNew = CompletableFuture.supplyAsync(
                    () -> authService.registerSessionCloseable(hash, () -> survivorClosed.set(true))
            );
            CompletableFuture.allOf(removeOld, addNew).join();
        }

        authService.logoutAllSessions();
        for (int i = 0; i < survivors.size(); i++) {
            assertTrue(survivors.get(i).get(), "第 " + i + " 轮重连后的活跃连接不得因并发丢桶而脱离撤销");
        }
    }

    @Test
    void outboundQueueHandlesSyncCompletedBurstWithoutStackOverflow(@TempDir Path tempDir) {
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        AuthLockService authService = fastAuthService(props, Clock.systemUTC());
        RemoteBrowserProcessManager processManager = new RemoteBrowserProcessManager(props);
        RemoteBrowserWebSocketEndpoint endpoint = new RemoteBrowserWebSocketEndpoint(props, authService, processManager);

        AtomicInteger sentCount = new AtomicInteger(0);
        AtomicInteger maxStackDepth = new AtomicInteger(0);
        AtomicInteger currentDepth = new AtomicInteger(0);
        WebSocket syncUpstream = (WebSocket) Proxy.newProxyInstance(
                WebSocket.class.getClassLoader(),
                new Class<?>[]{WebSocket.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "isOutputClosed" -> false;
                    case "sendBinary" -> {
                        int depth = currentDepth.incrementAndGet();
                        maxStackDepth.accumulateAndGet(depth, Math::max);
                        sentCount.incrementAndGet();
                        currentDepth.decrementAndGet();
                        yield CompletableFuture.completedFuture((WebSocket) proxy);
                    }
                    default -> null;
                }
        );

        // 预先积压 256 帧（满队列），再挂载同步完成的回环上游，验证迭代蹦床冲刷栈深为 1（O(1)）
        for (int i = 0; i < 256; i++) {
            endpoint.enqueueClientBinary(null, ByteBuffer.wrap(new byte[]{(byte) i}));
        }
        endpoint.attachUpstreamForTest(syncUpstream, null);
        assertEquals(256, sentCount.get());
        assertEquals(1, maxStackDepth.get(), "同步完成的上游 sendBinary 必须以 O(1) 迭代冲刷而非递归调用栈");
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
    void contextClosedEventReleasesActiveSseAndWsWhileKeepingPersistedLoginSession(@TempDir Path tempDir) throws Exception {
        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        AuthLockService authService = fastAuthService(props, Clock.systemUTC());
        authService.initialize();
        String setupToken = Files.readString(props.resolveAuthSetupTokenFile(), StandardCharsets.UTF_8).trim();
        assertTrue(authService.setupInitialPassword("ShutdownPass123!", true, setupToken, "127.0.0.1").success());

        AuthLockService.LoginOutcome login = authService.login("ShutdownPass123!", true, "127.0.0.1");
        String cookieHeader = AuthLockService.SESSION_COOKIE_NAME + "=" + login.sessionToken();
        AuthLockService.AuthRequestOutcome out = authService.authenticateCookieHeader(cookieHeader);
        assertTrue(out.authenticated());

        AtomicBoolean sseCompleted = new AtomicBoolean(false);
        jakarta.servlet.AsyncContext fakeSse = (jakarta.servlet.AsyncContext) Proxy.newProxyInstance(
                jakarta.servlet.AsyncContext.class.getClassLoader(),
                new Class<?>[]{jakarta.servlet.AsyncContext.class},
                (proxy, method, args) -> switch (method.getName()) {
                    case "complete" -> {
                        sseCompleted.set(true);
                        yield null;
                    }
                    case "hashCode" -> System.identityHashCode(proxy);
                    case "equals" -> proxy == args[0];
                    case "toString" -> "fakeSse";
                    default -> null;
                }
        );
        AtomicBoolean wsClosed = new AtomicBoolean(false);
        authService.registerAsyncStream(out.sessionTokenHash(), fakeSse);
        authService.registerSessionCloseable(out.sessionTokenHash(), () -> wsClosed.set(true));

        // 触发 Spring 停机最早事件 ContextClosedEvent：立即释放内存 SSE/WS，但绝不销毁持久化登录会话
        authService.onApplicationContextClosed();
        assertTrue(sseCompleted.get(), "ContextClosedEvent 必须立即完成所有活跃 SSE 异步流，防止阻塞 Tomcat 优雅停机");
        assertTrue(wsClosed.get(), "ContextClosedEvent 必须立即关闭活跃远程画布 WebSocket");
        assertTrue(authService.authenticateCookieHeader(cookieHeader).authenticated(),
                "容器重启/优雅停机不得清除磁盘持久化登录会话");

        // 停机阶段后续闯入的新流必须立即结束
        AtomicBoolean lateWsClosed = new AtomicBoolean(false);
        authService.registerSessionCloseable(out.sessionTokenHash(), () -> lateWsClosed.set(true));
        assertTrue(lateWsClosed.get(), "停机期间新登记的长连接必须立即释放");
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

            // 2. 已登录但跨源 Origin 必须在 AccessAuthFilter 前置以 HTTP 403 拒绝（不再先完成 101 升级）
            CompletionException evilEx = assertThrows(CompletionException.class, () ->
                    client.newWebSocketBuilder()
                            .header("Origin", "https://evil.example.com")
                            .header("Cookie", AuthLockService.SESSION_COOKIE_NAME + "=" + login.sessionToken())
                            .subprotocols("binary")
                            .buildAsync(wsUri, new WebSocket.Listener() {})
                            .join()
            );
            assertInstanceOf(WebSocketHandshakeException.class, evilEx.getCause());
            assertEquals(403, ((WebSocketHandshakeException) evilEx.getCause()).getResponse().statusCode(),
                    "跨源 WebSocket 握手必须在 101 升级前直接返回 HTTP 403");

            // 3. ZEQI_AUTH_MODE=off 下跨源 WebSocket 握手（含逗号多值 Upgrade 头）依然必须在 Filter 层被 HTTP 403 拦截
            ZeQiRuntimeProperties offProps = serverProps(tempDir.resolve("auth-off"), true);
            offProps.getAuth().setMode("off");
            AuthLockService offAuth = fastAuthService(offProps, Clock.systemUTC());
            offAuth.initialize();
            AccessAuthFilter offFilter = new AccessAuthFilter(offAuth);
            MockHttpServletRequest offCrossOriginWs = new MockHttpServletRequest("GET", RemoteBrowserWebSocketEndpoint.WS_PATH);
            offCrossOriginWs.addHeader("Upgrade", "h2c, websocket");
            offCrossOriginWs.addHeader("Origin", "https://evil.example.com");
            offCrossOriginWs.addHeader("Host", "127.0.0.1:9527");
            MockHttpServletResponse offResp = new MockHttpServletResponse();
            offFilter.doFilter(offCrossOriginWs, offResp, new MockFilterChain());
            assertEquals(403, offResp.getStatus(), "ZEQI_AUTH_MODE=off 下仍必须拦截跨源 WebSocket 握手（含多值 Upgrade 头）");

            // 4. 已登录同源握手必须成功 101 升级并进入端点（测试环境无 x11vnc 时以 1011 预期退出，且槽位归零无泄漏）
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
