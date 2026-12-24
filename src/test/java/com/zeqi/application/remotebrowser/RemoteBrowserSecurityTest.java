package com.zeqi.application.remotebrowser;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.AccessAuthFilter;
import com.zeqi.application.security.AuthLockService;
import jakarta.servlet.ServletContext;
import jakarta.servlet.http.HttpServlet;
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

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.net.http.WebSocketHandshakeException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 单端口 9527 认证远程扫码画布安全闭环单测：
 * - 未登录 / 配置损坏访问 /remote-browser/** 与 /api/remote-browser/ws 一律 401；
 * - 路径穿越严格拦截；
 * - WebSocket 握手严格同源校验（含反代 X-Forwarded-Host）；
 * - 锁屏 / 改密 / 下线全部设备 / 会话过期时同步断开活跃远程浏览器连接。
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
    void pathTraversalIsBlockedAndValidNovncAssetServedWithFrameHeaders(@TempDir Path tempDir) throws Exception {
        Path novncDir = tempDir.resolve("novnc");
        Files.createDirectories(novncDir.resolve("core"));
        Files.writeString(novncDir.resolve("vnc.html"), "<html>ok</html>", StandardCharsets.UTF_8);
        Files.writeString(tempDir.resolve("secret.txt"), "top-secret", StandardCharsets.UTF_8);

        ZeQiRuntimeProperties props = serverProps(tempDir, true);
        props.getRemoteBrowser().setNovncDir(novncDir.toString());
        RemoteBrowserProcessManager manager = new RemoteBrowserProcessManager(props);
        RemoteBrowserController controller = new RemoteBrowserController(props, manager);

        // 1. 合法访问
        MockHttpServletRequest okReq = new MockHttpServletRequest("GET", "/remote-browser/vnc.html");
        var okResp = controller.serveNovncAsset(okReq);
        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        assertEquals("SAMEORIGIN", okResp.getHeaders().getFirst("X-Frame-Options"));
        assertEquals("frame-ancestors 'self'", okResp.getHeaders().getFirst("Content-Security-Policy"));

        // 2. 路径穿越拦截
        for (String badUri : new String[]{
                "/remote-browser/../secret.txt",
                "/remote-browser/%2e%2e/secret.txt",
                "/remote-browser/..\\secret.txt",
                "/remote-browser/core/../../secret.txt"
        }) {
            MockHttpServletRequest badReq = new MockHttpServletRequest("GET", badUri);
            var badResp = controller.serveNovncAsset(badReq);
            assertTrue(
                    badResp.getStatusCode() == HttpStatus.BAD_REQUEST || badResp.getStatusCode() == HttpStatus.FORBIDDEN,
                    "路径穿越必须被拦截: " + badUri + ", actual=" + badResp.getStatusCode()
            );
        }

        // 3. 非 SERVER 模式不对外提供静态资源
        props.setRunMode("dev");
        var devResp = controller.serveNovncAsset(okReq);
        assertEquals(HttpStatus.NOT_FOUND, devResp.getStatusCode());
    }

    @Test
    void webSocketSameOriginCheckEnforcesHostAndTrustProxy() {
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

        // 未开启 trustProxy 时，忽略伪造的 X-Forwarded-Host / X-Forwarded-Proto
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://nas.example.com", "127.0.0.1:9527", "nas.example.com", "https", false));
        // 开启 trustProxy 时，按 X-Forwarded-Host + X-Forwarded-Proto 放行同源反代并拒绝协议降级
        assertTrue(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "https://nas.example.com", "127.0.0.1:9527", "nas.example.com", "https", true));
        assertFalse(RemoteBrowserWebSocketEndpoint.AuthHandshakeConfigurator.isOriginAllowed(
                "http://nas.example.com", "127.0.0.1:9527", "nas.example.com", "https", true));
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
            HttpClient client = HttpClient.newHttpClient();

            // 1. 未登录握手必须被 AccessAuthFilter 直接拦截返回 HTTP 401
            CompletionException unauthEx = assertThrows(CompletionException.class, () ->
                    client.newWebSocketBuilder()
                            .header("Origin", "http://127.0.0.1:" + port)
                            .subprotocols("binary")
                            .buildAsync(wsUri, new WebSocket.Listener() {})
                            .join()
            );
            assertInstanceOf(WebSocketHandshakeException.class, unauthEx.getCause());
            assertEquals(401, ((WebSocketHandshakeException) unauthEx.getCause()).getResponse().statusCode());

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

            // 3. 已登录同源握手必须成功 101 升级并进入端点（测试环境无 x11vnc 时以 1011 预期退出，证明已通过鉴权与同源门禁而非 404/1008）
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
            okWs.abort();
        } finally {
            server.stop();
        }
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
