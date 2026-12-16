package com.zeqi.application.security;

import com.zeqi.application.config.CorsConfig;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.diagnostics.DiagnosticLogSanitizer;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.FilterChain;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.filter.CorsFilter;
import org.springframework.web.server.ResponseStatusException;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 全端统一 Web 访问密码锁（T-14）核心安全与边界回归测试。
 */
class AuthLockSystemTest {

    private static final int TEST_PBKDF2_ITERATIONS = 10_000;

    @TempDir
    Path tempDir;

    private static final class MutableClock extends Clock {
        private Instant current;

        MutableClock(Instant start) {
            this.current = start;
        }

        void advance(Duration delta) {
            this.current = this.current.plus(delta);
        }

        @Override
        public ZoneId getZone() {
            return ZoneId.of("UTC");
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return current;
        }
    }

    private ZeQiRuntimeProperties runtimeProps(String runMode) {
        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setRunMode(runMode);
        props.setDataDir(tempDir.toAbsolutePath().toString());
        return props;
    }

    private AuthLockService createService(ZeQiRuntimeProperties props, Clock clock) {
        AuthLockService svc = new AuthLockService(props, clock, TEST_PBKDF2_ITERATIONS);
        svc.initialize();
        return svc;
    }

    private String readSetupToken() throws Exception {
        Path tokenFile = tempDir.resolve("setup-token.txt");
        assertTrue(Files.exists(tokenFile), "SERVER 首次设密模式必须生成 setup-token.txt");
        return Files.readString(tokenFile, StandardCharsets.UTF_8).trim();
    }

    @Test
    void desktopModeDefaultsToUnlockedAndKeepsLoopbackGuardStrict() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        AuthLockService svc = createService(runtimeProps("desktop"), clock);
        AccessAuthFilter filter = new AccessAuthFilter(svc);

        assertFalse(svc.isLockActive());
        assertFalse(svc.isSetupRequired());
        assertFalse(svc.isConfigCorrupted());
        assertFalse(Files.exists(tempDir.resolve("setup-token.txt")));

        // 未开锁时，Filter 不拦截普通请求，也不设置 AUTH_VERIFIED_ATTR
        MockHttpServletRequest remoteReq = new MockHttpServletRequest("GET", "/api/scoring/offers/workspace");
        remoteReq.setServerName("192.168.1.100");
        remoteReq.setRemoteAddr("192.168.1.50");
        remoteReq.setAttribute(LocalAccessGuard.AUTH_VERIFIED_ATTR, Boolean.TRUE);
        MockHttpServletResponse resp = new MockHttpServletResponse();
        AtomicBoolean passed = new AtomicBoolean(false);
        FilterChain chain = (req, res) -> {
            passed.set(true);
            assertFalse(LocalAccessGuard.isAuthSessionVerified((HttpServletRequest) req));
            assertThrows(ResponseStatusException.class,
                    () -> LocalAccessGuard.requireLocalAccess((HttpServletRequest) req, "仅限本机"));
        };
        filter.doFilter(remoteReq, resp, chain);
        assertTrue(passed.get());
    }

    @Test
    void serverModeRequiresSetupTokenThenUnlocksLanRequestsAndGuardsCsrf() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        AuthLockService svc = createService(runtimeProps("server"), clock);
        AccessAuthFilter filter = new AccessAuthFilter(svc);
        AuthController controller = new AuthController(svc);

        assertTrue(svc.isLockActive());
        assertTrue(svc.isSetupRequired());
        String setupToken = readSetupToken();
        assertTrue(setupToken.matches("ZEQI-[A-Z2-9]{4}-[A-Z2-9]{4}-[A-Z2-9]{4}"), "口令格式不符: " + setupToken);

        AuthLockService.AuthStatusDto initialStatus = svc.getStatus(new MockHttpServletRequest());
        assertTrue(initialStatus.setupTokenRequired());
        assertEquals("setup-token.txt", initialStatus.setupTokenFileName());

        // 1. 未设密时，普通 API 返回 401 AUTH_SETUP_REQUIRED
        MockHttpServletRequest apiReq = new MockHttpServletRequest("GET", "/api/scoring/offers/workspace");
        apiReq.setServerName("192.168.1.100");
        apiReq.setRemoteAddr("192.168.1.50");
        MockHttpServletResponse apiResp = new MockHttpServletResponse();
        filter.doFilter(apiReq, apiResp, (r, s) -> fail("未设密不应放行业务 API"));
        assertEquals(401, apiResp.getStatus());
        assertTrue(apiResp.getContentAsString().contains("AUTH_SETUP_REQUIRED"));
        assertTrue(apiResp.getContentAsString().contains("\"setupTokenRequired\":true"));

        // 2. 健康检查与桌面壳停机接口始终放行
        MockHttpServletRequest healthReq = new MockHttpServletRequest("GET", "/api/health");
        AtomicBoolean healthPassed = new AtomicBoolean(false);
        filter.doFilter(healthReq, new MockHttpServletResponse(), (r, s) -> healthPassed.set(true));
        assertTrue(healthPassed.get());

        MockHttpServletRequest shutdownReq = new MockHttpServletRequest("POST", "/api/system/shutdown");
        AtomicBoolean shutdownPassed = new AtomicBoolean(false);
        filter.doFilter(shutdownReq, new MockHttpServletResponse(), (r, s) -> shutdownPassed.set(true));
        assertTrue(shutdownPassed.get());

        // 3. echo-headers 仅允许本机回环放行，远端拦截
        MockHttpServletRequest localEcho = new MockHttpServletRequest("GET", "/api/diagnostics/echo-headers");
        localEcho.setServerName("127.0.0.1");
        localEcho.setRemoteAddr("127.0.0.1");
        AtomicBoolean localEchoPassed = new AtomicBoolean(false);
        filter.doFilter(localEcho, new MockHttpServletResponse(), (r, s) -> localEchoPassed.set(true));
        assertTrue(localEchoPassed.get());

        MockHttpServletRequest remoteEcho = new MockHttpServletRequest("GET", "/api/diagnostics/echo-headers");
        remoteEcho.setServerName("192.168.1.100");
        remoteEcho.setRemoteAddr("192.168.1.50");
        MockHttpServletResponse remoteEchoResp = new MockHttpServletResponse();
        filter.doFilter(remoteEcho, remoteEchoResp, (r, s) -> fail("远端 echo-headers 不应放行"));
        assertEquals(401, remoteEchoResp.getStatus());

        // 4. 服务端未提供初始化口令被拒；提供正确口令后校验 8 位密码门槛
        AuthController.SetupRequest noTokenReq = new AuthController.SetupRequest();
        noTokenReq.setPassword("ZeQi2026!");
        assertEquals(HttpStatus.BAD_REQUEST, controller.setup(apiReq, noTokenReq).getStatusCode());

        AuthController.SetupRequest shortReq = new AuthController.SetupRequest();
        shortReq.setSetupToken(setupToken);
        shortReq.setPassword("1234567");
        assertEquals(HttpStatus.BAD_REQUEST, controller.setup(apiReq, shortReq).getStatusCode());

        AuthController.SetupRequest blankReq = new AuthController.SetupRequest();
        blankReq.setSetupToken(setupToken);
        blankReq.setPassword("        ");
        assertEquals(HttpStatus.BAD_REQUEST, controller.setup(apiReq, blankReq).getStatusCode());

        // 5. 首次设密（支持口令大小写与前后空白归一化）成功并签发 HttpOnly + SameSite=Lax + Secure + 7 天 Cookie
        MockHttpServletRequest httpsSetupReq = new MockHttpServletRequest("POST", "/api/auth/setup");
        httpsSetupReq.setServerName("zeqi.example.com");
        httpsSetupReq.setRemoteAddr("10.0.0.2");
        httpsSetupReq.addHeader("X-Forwarded-Proto", "https");
        AuthController.SetupRequest validSetup = new AuthController.SetupRequest();
        validSetup.setSetupToken("  " + setupToken.toLowerCase() + "  ");
        validSetup.setPassword("ZeQi2026!");
        validSetup.setRememberMe(true);
        var setupResp = controller.setup(httpsSetupReq, validSetup);
        assertEquals(HttpStatus.OK, setupResp.getStatusCode());
        assertFalse(Files.exists(tempDir.resolve("setup-token.txt")), "首次设密完成后必须销毁 setup-token.txt");
        String setCookie = setupResp.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertNotNull(setCookie);
        assertTrue(setCookie.contains("ZEQI_SESSION="));
        assertTrue(setCookie.contains("HttpOnly"));
        assertTrue(setCookie.contains("SameSite=Lax"));
        assertTrue(setCookie.contains("Secure"));
        assertTrue(setCookie.contains("Max-Age=604800"));
        String token = extractCookieValue(setCookie);

        // 磁盘中只存哈希，绝不含明文密码或明文 Session Token
        String lockJson = Files.readString(tempDir.resolve("auth-lock.json"), StandardCharsets.UTF_8);
        assertFalse(lockJson.contains("ZeQi2026!"));
        String sessionsJson = Files.readString(tempDir.resolve(".auth-sessions.json"), StandardCharsets.UTF_8);
        assertFalse(sessionsJson.contains(token));

        // 6. 局域网已认证 GET 请求通过 Filter 并解锁 LocalAccessGuard
        MockHttpServletRequest lanOfferReq = new MockHttpServletRequest("GET", "/api/scoring/offers/workspace");
        lanOfferReq.setServerName("192.168.1.100");
        lanOfferReq.setRemoteAddr("192.168.1.50");
        lanOfferReq.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, token));
        AtomicBoolean offerPassed = new AtomicBoolean(false);
        filter.doFilter(lanOfferReq, new MockHttpServletResponse(), (req, res) -> {
            offerPassed.set(true);
            assertDoesNotThrow(() -> LocalAccessGuard.requireLocalAccess((HttpServletRequest) req, "Offer 工作台"));
            assertThrows(ResponseStatusException.class,
                    () -> LocalAccessGuard.requireLoopbackOnly((HttpServletRequest) req, "内部回环"));
        });
        assertTrue(offerPassed.get());

        // 7. 写请求缺少 X-ZeQi-Request: 1 头返回 403 防 CSRF；补上头即放行
        MockHttpServletRequest writeNoHeader = new MockHttpServletRequest("POST", "/api/scoring/offers/compare");
        writeNoHeader.setServerName("192.168.1.100");
        writeNoHeader.setRemoteAddr("192.168.1.50");
        writeNoHeader.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, token));
        MockHttpServletResponse csrfResp = new MockHttpServletResponse();
        filter.doFilter(writeNoHeader, csrfResp, (r, s) -> fail("缺 CSRF 头不应放行"));
        assertEquals(403, csrfResp.getStatus());
        assertTrue(csrfResp.getContentAsString().contains("CSRF_HEADER_MISSING"));

        MockHttpServletRequest writeWithHeader = new MockHttpServletRequest("POST", "/api/scoring/offers/compare");
        writeWithHeader.setServerName("192.168.1.100");
        writeWithHeader.setRemoteAddr("192.168.1.50");
        writeWithHeader.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, token));
        writeWithHeader.addHeader(AuthLockService.CSRF_HEADER_NAME, AuthLockService.CSRF_HEADER_VALUE);
        AtomicBoolean writePassed = new AtomicBoolean(false);
        filter.doFilter(writeWithHeader, new MockHttpServletResponse(), (r, s) -> writePassed.set(true));
        assertTrue(writePassed.get());

        // 8. 重启服务后 7 天登录态仍然有效；超过 7 天自动失效
        AuthLockService restarted = createService(runtimeProps("server"), clock);
        assertTrue(restarted.authenticateRequest(lanOfferReq));

        clock.advance(Duration.ofDays(7).plusMinutes(1));
        assertFalse(restarted.authenticateRequest(lanOfferReq));
    }

    @Test
    void serverSetupTokenIsRateLimitedAgainstBruteForce() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        AuthLockService svc = createService(runtimeProps("server"), clock);
        AuthController controller = new AuthController(svc);
        String validToken = readSetupToken();

        MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/setup");
        req.setRemoteAddr("192.168.1.77");

        for (int i = 1; i <= 4; i++) {
            AuthController.SetupRequest wrong = new AuthController.SetupRequest();
            wrong.setSetupToken("ZEQI-AAAA-BBBB-CCCC");
            wrong.setPassword("ValidPass88");
            var res = controller.setup(req, wrong);
            assertEquals(HttpStatus.FORBIDDEN, res.getStatusCode());
            assertEquals("INVALID_SETUP_TOKEN", res.getBody().get("code"));
        }

        // 第 5 次触发 429 锁定
        AuthController.SetupRequest fifth = new AuthController.SetupRequest();
        fifth.setSetupToken("ZEQI-AAAA-BBBB-CCCC");
        fifth.setPassword("ValidPass88");
        var locked = controller.setup(req, fifth);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, locked.getStatusCode());

        // 锁定期间即使填对口令也应拒绝
        AuthController.SetupRequest right = new AuthController.SetupRequest();
        right.setSetupToken(validToken);
        right.setPassword("ValidPass88");
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, controller.setup(req, right).getStatusCode());

        // 5 分钟后解除锁定，正确口令成功设密
        clock.advance(Duration.ofMinutes(5).plusSeconds(1));
        assertEquals(HttpStatus.OK, controller.setup(req, right).getStatusCode());
        assertFalse(Files.exists(tempDir.resolve("setup-token.txt")));
    }

    @Test
    void rateLimitingLocksAfterFiveFailuresAndIgnoresSpoofedForwardedForByDefault() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        AuthLockService svc = createService(runtimeProps("server"), clock);
        String setupToken = readSetupToken();
        assertTrue(svc.setupInitialPassword("CorrectPass88", true, setupToken, "127.0.0.1").success());

        AuthController controller = new AuthController(svc);
        for (int i = 1; i <= 4; i++) {
            MockHttpServletRequest req = new MockHttpServletRequest("POST", "/api/auth/login");
            req.setRemoteAddr("192.168.1.88");
            req.addHeader("X-Forwarded-For", "203.0.113." + i);
            AuthController.LoginRequest body = new AuthController.LoginRequest();
            body.setPassword("WrongPass99");
            var res = controller.login(req, body);
            assertEquals(HttpStatus.UNAUTHORIZED, res.getStatusCode());
        }

        MockHttpServletRequest fifth = new MockHttpServletRequest("POST", "/api/auth/login");
        fifth.setRemoteAddr("192.168.1.88");
        fifth.addHeader("X-Forwarded-For", "203.0.113.99");
        AuthController.LoginRequest wrongBody = new AuthController.LoginRequest();
        wrongBody.setPassword("WrongPass99");
        var lockedResp = controller.login(fifth, wrongBody);
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, lockedResp.getStatusCode());

        AuthController.LoginRequest rightBody = new AuthController.LoginRequest();
        rightBody.setPassword("CorrectPass88");
        assertEquals(HttpStatus.TOO_MANY_REQUESTS, controller.login(fifth, rightBody).getStatusCode());

        clock.advance(Duration.ofMinutes(5).plusSeconds(1));
        assertEquals(HttpStatus.OK, controller.login(fifth, rightBody).getStatusCode());
    }

    @Test
    void corruptedAuthLockFileFailsClosedOnBothDesktopAndServerAndRecoversViaLocalReset() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        Path lockFile = tempDir.resolve("auth-lock.json");

        // 1. 桌面端正常开启密码锁后，模拟配置文件损坏（截断 JSON）
        AuthLockService deskInit = createService(runtimeProps("desktop"), clock);
        deskInit.enableLock("DesktopPass88", true);
        Files.writeString(lockFile, "{broken-json", StandardCharsets.UTF_8);

        AuthLockService deskCorrupted = createService(runtimeProps("desktop"), clock);
        AccessAuthFilter deskFilter = new AccessAuthFilter(deskCorrupted);
        AuthController deskController = new AuthController(deskCorrupted);

        assertTrue(deskCorrupted.isConfigCorrupted(), "桌面端损坏配置必须进入 Fail-Closed 保护");
        assertTrue(deskCorrupted.isLockActive(), "桌面端损坏配置绝不能自动恢复免密");
        assertFalse(deskCorrupted.isSetupRequired());
        assertFalse(deskCorrupted.getStatus(new MockHttpServletRequest()).authenticated());

        MockHttpServletRequest apiReq = new MockHttpServletRequest("GET", "/api/scoring/offers/workspace");
        apiReq.setRemoteAddr("127.0.0.1");
        apiReq.setServerName("127.0.0.1");
        MockHttpServletResponse apiResp = new MockHttpServletResponse();
        deskFilter.doFilter(apiReq, apiResp, (r, s) -> fail("配置损坏时不得放行业务接口"));
        assertEquals(401, apiResp.getStatus());
        assertTrue(apiResp.getContentAsString().contains("AUTH_CONFIG_CORRUPTED"));

        AuthController.LoginRequest loginReq = new AuthController.LoginRequest();
        loginReq.setPassword("DesktopPass88");
        assertEquals(HttpStatus.SERVICE_UNAVAILABLE, deskController.login(apiReq, loginReq).getStatusCode());

        // 2. 空 JSON 对象 `{}`、仅含版本字段 `{"version":1}`、缺少 sessionEpoch/updatedAt 均必须判为损坏并保持锁定
        for (String badJson : new String[]{
                "{}",
                "{\"version\":1}",
                "{\"version\":1,\"enabled\":false}",
                "{\"version\":1,\"enabled\":true}"
        }) {
            Files.writeString(lockFile, badJson, StandardCharsets.UTF_8);
            AuthLockService deskBad = createService(runtimeProps("desktop"), clock);
            assertTrue(deskBad.isConfigCorrupted(), "畸形配置必须判为损坏: " + badJson);
            assertTrue(deskBad.isLockActive(), "桌面端遇到畸形配置不得静默恢复免密: " + badJson);
            assertFalse(deskBad.isSetupRequired(), "畸形配置不得退回首次设密: " + badJson);
        }

        // 3. 服务端遇到结构缺失的损坏文件（enabled=true 但缺哈希）也不得退回首次设密态
        Files.writeString(lockFile, "{\"version\":1,\"enabled\":true,\"sessionEpoch\":1,\"updatedAt\":\"2026-12-15T10:00:00Z\"}", StandardCharsets.UTF_8);
        AuthLockService serverCorrupted = createService(runtimeProps("server"), clock);
        assertTrue(serverCorrupted.isConfigCorrupted());
        assertFalse(serverCorrupted.isSetupRequired(), "服务端配置损坏不得静默退回首次设密");
        assertFalse(Files.exists(tempDir.resolve("setup-token.txt")));

        // 4. 通过本地 reset-password.txt 恢复后解除损坏锁定，且合法关闭后的配置重启仍可正常识别为免密
        Files.writeString(tempDir.resolve("reset-password.txt"), "RecoveredPass88\n", StandardCharsets.UTF_8);
        AuthLockService recovered = createService(runtimeProps("desktop"), clock);
        assertFalse(recovered.isConfigCorrupted());
        assertTrue(recovered.isLockActive());
        assertTrue(recovered.login("RecoveredPass88", true, "127.0.0.1").success());

        recovered.disableLock("RecoveredPass88");
        AuthLockService legitimatelyDisabled = createService(runtimeProps("desktop"), clock);
        assertFalse(legitimatelyDisabled.isConfigCorrupted(), "合法关闭后写入的 auth-lock.json 必须可正常加载");
        assertFalse(legitimatelyDisabled.isLockActive());
    }

    @Test
    void persistenceFailureLeavesInMemoryStateUnchangedOnEnableDisableChangeAndLogoutAll() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        Path lockFile = tempDir.resolve("auth-lock.json");

        // 1. 开启密码锁写盘失败：内存中必须仍保持未开启状态
        AuthLockService desk1 = createService(runtimeProps("desktop"), clock);
        assertFalse(desk1.isLockActive());
        Files.createDirectory(lockFile); // 制造原子写盘失败（目标被目录占用）
        assertThrows(AuthLockService.AuthStatePersistenceException.class,
                () -> desk1.enableLock("DesktopPass88", true));
        assertFalse(desk1.isLockActive(), "写盘失败后内存不得提前变为已开启");
        assertFalse(desk1.getStatus(new MockHttpServletRequest()).passwordConfigured());
        Files.delete(lockFile);

        // 2. 正常开启后，模拟目录不可写，验证改密 / 全端下线 / 关闭密码锁失败时均保持原状态与原会话有效
        var enabled = desk1.enableLock("DesktopPass88", true);
        MockHttpServletRequest reqWithSession = new MockHttpServletRequest("POST", "/api/auth/logout-all");
        reqWithSession.setRemoteAddr("127.0.0.1");
        reqWithSession.setServerName("127.0.0.1");
        reqWithSession.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, enabled.sessionToken()));
        assertTrue(desk1.authenticateRequest(reqWithSession));

        Files.delete(lockFile);
        Files.createDirectory(lockFile);

        assertThrows(AuthLockService.AuthStatePersistenceException.class,
                () -> desk1.changePassword("DesktopPass88", "NewDesktop99!", true));
        assertTrue(desk1.authenticateRequest(reqWithSession), "改密写盘失败后原会话必须仍有效");
        assertTrue(desk1.login("DesktopPass88", false, "127.0.0.1").success(), "改密写盘失败后原密码必须仍有效");
        assertFalse(desk1.login("NewDesktop99!", false, "127.0.0.1").success());

        AuthController controller = new AuthController(desk1);
        var logoutAllResp = controller.logoutAll(reqWithSession);
        assertEquals(HttpStatus.INTERNAL_SERVER_ERROR, logoutAllResp.getStatusCode());
        assertEquals(Boolean.FALSE, logoutAllResp.getBody().get("success"));
        assertTrue(desk1.authenticateRequest(reqWithSession), "全端下线写盘失败后内存会话不得误清");

        assertThrows(AuthLockService.AuthStatePersistenceException.class,
                () -> desk1.disableLock("DesktopPass88"));
        assertTrue(desk1.isLockActive(), "关闭密码锁写盘失败后内存中必须保持开启状态");
        assertTrue(desk1.authenticateRequest(reqWithSession));

        Files.delete(lockFile);
    }

    @Test
    void localFileResetAndSaltedEnvPasswordFingerprintWorkWithoutOverwritingWebChange() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));

        // 1. 环境变量初始预置密码：校验磁盘使用独立随机盐 PBKDF2，不含未加盐 SHA-256
        ZeQiRuntimeProperties serverProps = runtimeProps("server");
        serverProps.getAuth().setAccessPassword("InitEnvPass88");
        AuthLockService svc1 = createService(serverProps, clock);
        assertFalse(svc1.isSetupRequired());
        assertFalse(Files.exists(tempDir.resolve("setup-token.txt")));
        assertTrue(svc1.login("InitEnvPass88", true, "127.0.0.1").success());

        String lockJson = Files.readString(tempDir.resolve("auth-lock.json"), StandardCharsets.UTF_8);
        assertTrue(lockJson.contains("envSaltBase64"));
        assertTrue(lockJson.contains("envHashBase64"));
        assertFalse(lockJson.contains("lastAppliedEnvHash"));
        assertFalse(lockJson.contains(AuthLockService.sha256Hex("InitEnvPass88")),
                "auth-lock.json 不得保存未加盐 SHA-256 密码指纹");

        // 2. 用户在网页端修改了新密码
        var changed = svc1.changePassword("InitEnvPass88", "WebUpdated99!", true);
        assertNotNull(changed.sessionToken());

        // 3. 容器重启时 compose 里仍残留旧 ZEQI_ACCESS_PASSWORD：不得覆盖网页端新密码
        AuthLockService svc2 = createService(serverProps, clock);
        assertFalse(svc2.login("InitEnvPass88", true, "127.0.0.1").success());
        assertTrue(svc2.login("WebUpdated99!", true, "127.0.0.1").success());

        // 4. 修改环境变量为新值重启：应生效覆盖
        serverProps.getAuth().setAccessPassword("NewEnvOverride88");
        AuthLockService svc3 = createService(serverProps, clock);
        assertTrue(svc3.login("NewEnvOverride88", true, "127.0.0.1").success());

        // 5. 本地放 reset-password.txt 写入新密码重启：生效且自动删除该明文文件
        Path resetFile = tempDir.resolve("reset-password.txt");
        Files.writeString(resetFile, "FileResetPass77\n", StandardCharsets.UTF_8);
        serverProps.getAuth().setAccessPassword("");
        AuthLockService svc4 = createService(serverProps, clock);
        assertFalse(Files.exists(resetFile), "明文 reset-password.txt 必须在启动生效后立即删除");
        assertTrue(svc4.login("FileResetPass77", true, "127.0.0.1").success());

        // 6. 本地放空 reset-password.txt 重启：清空密码并回到首次设密态且生成新一次性口令
        Files.writeString(resetFile, "", StandardCharsets.UTF_8);
        AuthLockService svc5 = createService(serverProps, clock);
        assertFalse(Files.exists(resetFile));
        assertTrue(svc5.isSetupRequired());
        assertTrue(Files.exists(tempDir.resolve("setup-token.txt")));

        // 7. 桌面端直接删除 auth-lock.json 重启：恢复免密，数据零丢失
        ZeQiRuntimeProperties desktopProps = runtimeProps("desktop");
        AuthLockService desk1 = createService(desktopProps, clock);
        desk1.enableLock("DesktopPass88", true);
        assertTrue(desk1.isLockActive());
        Files.deleteIfExists(tempDir.resolve("auth-lock.json"));
        AuthLockService desk2 = createService(desktopProps, clock);
        assertFalse(desk2.isLockActive());
    }

    @Test
    void changePasswordPreservesRememberMePreferenceAndDesktopCanDisable() {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        AuthLockService svc = createService(runtimeProps("desktop"), clock);
        AuthController controller = new AuthController(svc);

        svc.enableLock("MyDeskPass88", true);

        // 1. 以临时会话（rememberMe=false）登录
        MockHttpServletRequest tempLoginReq = new MockHttpServletRequest("POST", "/api/auth/login");
        tempLoginReq.setRemoteAddr("127.0.0.1");
        tempLoginReq.setServerName("127.0.0.1");
        AuthController.LoginRequest loginBody = new AuthController.LoginRequest();
        loginBody.setPassword("MyDeskPass88");
        loginBody.setRememberMe(false);
        var loginResp = controller.login(tempLoginReq, loginBody);
        String tempCookie = loginResp.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertNotNull(tempCookie);
        assertFalse(tempCookie.contains("Max-Age="), "临时登录 Cookie 不应包含持久化 Max-Age");
        String tempToken = extractCookieValue(tempCookie);

        // 2. 修改密码时未显式传 rememberMe：必须沿用临时登录，不得静默升级为 7 天持久登录
        MockHttpServletRequest changeReq = new MockHttpServletRequest("POST", "/api/auth/change-password");
        changeReq.setRemoteAddr("127.0.0.1");
        changeReq.setServerName("127.0.0.1");
        changeReq.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, tempToken));
        AuthController.ChangePasswordRequest changeBody = new AuthController.ChangePasswordRequest();
        changeBody.setCurrentPassword("MyDeskPass88");
        changeBody.setNewPassword("MyDeskPass99!");
        var changeResp = controller.changePassword(changeReq, changeBody);
        assertEquals(HttpStatus.OK, changeResp.getStatusCode());
        String newCookie = changeResp.getHeaders().getFirst(HttpHeaders.SET_COOKIE);
        assertNotNull(newCookie);
        assertFalse(newCookie.contains("Max-Age="), "临时登录改密后不得升级为持久 Cookie");
        assertFalse(Files.exists(tempDir.resolve(".auth-sessions.json")), "临时会话不应写入持久化会话文件");

        String newTempToken = extractCookieValue(newCookie);
        MockHttpServletRequest reqOld = new MockHttpServletRequest();
        reqOld.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, tempToken));
        assertFalse(svc.authenticateRequest(reqOld));
        MockHttpServletRequest reqNew = new MockHttpServletRequest();
        reqNew.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, newTempToken));
        assertTrue(svc.authenticateRequest(reqNew));

        // 3. 下线全部设备 + 桌面端验证密码关闭锁
        svc.logoutAllSessions();
        assertFalse(svc.authenticateRequest(reqNew));
        assertThrows(IllegalArgumentException.class, () -> svc.disableLock("WrongPass88"));
        svc.disableLock("MyDeskPass99!");
        assertFalse(svc.isLockActive());
    }

    @Test
    void slidingRenewalRefreshesBrowserCookieAndRevokesAsyncSseStreamsOnLogoutAndPasswordChange() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        AuthLockService svc = createService(runtimeProps("desktop"), clock);
        AccessAuthFilter filter = new AccessAuthFilter(svc);

        svc.enableLock("StreamPass88", true);
        String tokenA = svc.login("StreamPass88", true, "127.0.0.1").sessionToken();
        String tokenB = svc.login("StreamPass88", true, "127.0.0.1").sessionToken();

        // 1. 滑动续期：推进 31 分钟后通过 Filter 访问，响应必须下发新的 Set-Cookie 延长 Max-Age
        clock.advance(Duration.ofMinutes(31));
        MockHttpServletRequest renewReq = new MockHttpServletRequest("GET", "/api/scoring/analysis/tasks");
        renewReq.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, tokenA));
        MockHttpServletResponse renewResp = new MockHttpServletResponse();
        filter.doFilter(renewReq, renewResp, (r, s) -> {});
        String refreshedCookie = renewResp.getHeader(HttpHeaders.SET_COOKIE);
        assertNotNull(refreshedCookie, "触发滑动续期时必须同步下发刷新后的 Set-Cookie");
        assertTrue(refreshedCookie.contains("ZEQI_SESSION=" + tokenA));
        assertTrue(refreshedCookie.contains("Max-Age=604800"));

        // 5 分钟内再次请求不重复下发 Set-Cookie
        clock.advance(Duration.ofMinutes(5));
        MockHttpServletResponse secondResp = new MockHttpServletResponse();
        filter.doFilter(renewReq, secondResp, (r, s) -> {});
        assertNull(secondResp.getHeader(HttpHeaders.SET_COOKIE));

        // 2. 设备 A 与设备 B 分别建立异步 SSE 流
        AtomicBoolean streamACompleted = new AtomicBoolean(false);
        AtomicBoolean streamBCompleted = new AtomicBoolean(false);

        MockHttpServletRequest sseReqA = new MockHttpServletRequest("GET", "/api/scoring/analysis/tasks/stream");
        sseReqA.setAsyncSupported(true);
        sseReqA.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, tokenA));
        MockHttpServletResponse sseRespA = new MockHttpServletResponse();
        filter.doFilter(sseReqA, sseRespA, (req, res) -> {
            AsyncContext ctx = req.startAsync(req, res);
            ctx.addListener(completionListener(streamACompleted));
        });

        MockHttpServletRequest sseReqB = new MockHttpServletRequest("GET", "/api/boss/stream");
        sseReqB.setAsyncSupported(true);
        sseReqB.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, tokenB));
        MockHttpServletResponse sseRespB = new MockHttpServletResponse();
        filter.doFilter(sseReqB, sseRespB, (req, res) -> {
            AsyncContext ctx = req.startAsync(req, res);
            ctx.addListener(completionListener(streamBCompleted));
        });

        assertFalse(streamACompleted.get());
        assertFalse(streamBCompleted.get());

        // 单设备锁屏：仅撤销设备 A 的 SSE 流，设备 B 保持正常连接
        svc.logoutCurrentSession(sseReqA);
        assertTrue(streamACompleted.get(), "单设备锁屏后必须立即关闭该会话对应的活跃 SSE 长连接");
        assertFalse(streamBCompleted.get(), "其他未注销设备的 SSE 长连接不得受影响");

        // 全端下线：立即撤销剩余设备 B 的 SSE 长连接
        svc.logoutAllSessions();
        assertTrue(streamBCompleted.get(), "下线全部设备后必须立即关闭所有活跃 SSE 长连接");

        // 3. 会话自然过期：定时清理应同步关闭对应 SSE 长连接
        String expiringToken = svc.login("StreamPass88", true, "127.0.0.1").sessionToken();
        AtomicBoolean expiringStreamClosed = new AtomicBoolean(false);
        MockHttpServletRequest expiringSseReq = new MockHttpServletRequest("GET", "/api/scoring/analysis/tasks/stream");
        expiringSseReq.setAsyncSupported(true);
        expiringSseReq.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, expiringToken));
        filter.doFilter(expiringSseReq, new MockHttpServletResponse(), (req, res) -> {
            AsyncContext ctx = req.startAsync(req, res);
            ctx.addListener(completionListener(expiringStreamClosed));
        });
        assertFalse(expiringStreamClosed.get());
        clock.advance(Duration.ofDays(7).plusMinutes(1));
        svc.evictExpiredSessionsAndStreams();
        assertTrue(expiringStreamClosed.get(), "会话自然过期后必须同步关闭对应活跃 SSE 长连接");

        // 4. 超过 32 设备上限被淘汰：最老会话对应的活跃 SSE 长连接必须立即关闭
        String oldestToken = svc.login("StreamPass88", true, "127.0.0.1").sessionToken();
        AtomicBoolean oldestStreamClosed = new AtomicBoolean(false);
        MockHttpServletRequest oldestSseReq = new MockHttpServletRequest("GET", "/api/boss/stream");
        oldestSseReq.setAsyncSupported(true);
        oldestSseReq.setCookies(new Cookie(AuthLockService.SESSION_COOKIE_NAME, oldestToken));
        filter.doFilter(oldestSseReq, new MockHttpServletResponse(), (req, res) -> {
            AsyncContext ctx = req.startAsync(req, res);
            ctx.addListener(completionListener(oldestStreamClosed));
        });
        assertFalse(oldestStreamClosed.get());
        for (int i = 0; i < 32; i++) {
            clock.advance(Duration.ofSeconds(1));
            assertTrue(svc.login("StreamPass88", true, "127.0.0.1").success());
        }
        assertTrue(oldestStreamClosed.get(), "超过最大会话上限被淘汰后，最老会话的 SSE 长连接必须立即关闭");
    }

    @Test
    void authModeOffDevUpdateCorsCredentialsAndSanitizerQuotedPasswordsWork() throws Exception {
        MutableClock clock = new MutableClock(Instant.parse("2026-12-15T10:00:00Z"));
        ZeQiRuntimeProperties serverProps = runtimeProps("server");
        serverProps.getAuth().setMode("off");
        AuthLockService svc = createService(serverProps, clock);
        AccessAuthFilter filter = new AccessAuthFilter(svc);

        MockHttpServletRequest req = new MockHttpServletRequest("GET", "/api/scoring/offers/workspace");
        req.setServerName("192.168.1.100");
        req.setRemoteAddr("192.168.1.50");
        AtomicBoolean passed = new AtomicBoolean(false);
        filter.doFilter(req, new MockHttpServletResponse(), (r, s) -> {
            passed.set(true);
            assertDoesNotThrow(() -> LocalAccessGuard.requireLocalAccess((HttpServletRequest) r, "Offer 工作台"));
        });
        assertTrue(passed.get());

        // 验证 DEV 模式下 /api/system/update/** CORS 响应包含 Access-Control-Allow-Credentials: true
        ZeQiRuntimeProperties devProps = runtimeProps("dev");
        CorsFilter corsFilter = new CorsConfig().corsFilter(devProps);
        MockHttpServletRequest updateReq = new MockHttpServletRequest("GET", "/api/system/update/status");
        updateReq.addHeader("Origin", "http://127.0.0.1:6866");
        MockHttpServletResponse updateResp = new MockHttpServletResponse();
        corsFilter.doFilter(updateReq, updateResp, (r, s) -> {});
        assertEquals("http://127.0.0.1:6866", updateResp.getHeader("Access-Control-Allow-Origin"));
        assertEquals("true", updateResp.getHeader("Access-Control-Allow-Credentials"));

        // 验证诊断脱敏器完整抹除含空格/引号的密码、JSON 转义引号密码与一次性初始化口令
        DiagnosticLogSanitizer sanitizer = new DiagnosticLogSanitizer(serverProps);
        String raw = "Cookie: ZEQI_SESSION=superSecretSessionToken123456\n"
                + "ZEQI_ACCESS_PASSWORD=\"my pass with spaces 123\" status=ok\n"
                + "password='single quoted secret 456' next=1\n"
                + "{\"password\":\"json \\\"escaped\\\" pass 789\",\"setupToken\":\"ZEQI-ABCD-EFGH-2345\"}\n"
                + "Init token: ZEQI-WXYZ-7892-MNKP";
        String sanitized = sanitizer.sanitizeText(raw);
        for (String secret : new String[]{
                "superSecretSessionToken123456",
                "my pass", "spaces", "123",
                "single quoted", "456",
                "escaped", "789",
                "ZEQI-ABCD-EFGH-2345",
                "ZEQI-WXYZ-7892-MNKP"
        }) {
            assertFalse(sanitized.contains(secret), "脱敏后仍泄露敏感片段 [" + secret + "]:\n" + sanitized);
        }
        assertTrue(sanitized.contains("status=ok"), "脱敏不应误删后续正常日志字段:\n" + sanitized);
    }

    private static AsyncListener completionListener(AtomicBoolean flag) {
        return new AsyncListener() {
            @Override
            public void onComplete(AsyncEvent event) {
                flag.set(true);
            }

            @Override
            public void onTimeout(AsyncEvent event) {
            }

            @Override
            public void onError(AsyncEvent event) {
            }

            @Override
            public void onStartAsync(AsyncEvent event) {
            }
        };
    }

    private static String extractCookieValue(String setCookieHeader) {
        String prefix = AuthLockService.SESSION_COOKIE_NAME + "=";
        int start = setCookieHeader.indexOf(prefix);
        assertTrue(start >= 0);
        int valStart = start + prefix.length();
        int end = setCookieHeader.indexOf(';', valStart);
        return end > valStart ? setCookieHeader.substring(valStart, end) : setCookieHeader.substring(valStart);
    }
}
