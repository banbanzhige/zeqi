package com.zeqi.worker.manager;

import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.options.Cookie;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import org.springframework.test.util.ReflectionTestUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.List;
import java.util.function.Consumer;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 51job 3 态只读登录检测与会话过期回写回归测试。
 */
class PlaywrightManagerJob51LoginTest {

    @Test
    void cookieDomainPatternWorksInTheNodeDriverAndKeepsUnrelatedDomains() {
        Pattern pattern = PlaywrightManager.platformCookieDomainPattern("liepin.com");
        assertEquals("(^|\\.)liepin\\.com$", pattern.pattern());
        assertEquals(Pattern.CASE_INSENSITIVE, pattern.flags());
        assertFalse(pattern.pattern().contains("\\Q"));
        assertFalse(pattern.pattern().contains("\\E"));
        assertTrue(pattern.matcher("liepin.com").find());
        assertTrue(pattern.matcher(".liepin.com").find());
        assertTrue(pattern.matcher("passport.LIEPIN.com").find());
        assertFalse(pattern.matcher("evil-liepin.com").find());
        assertFalse(pattern.matcher("liepin.com.example.test").find());
        assertFalse(pattern.matcher("liepinXcom").find());
        assertFalse(pattern.matcher("51job.com").find());
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void detectsBrowserNavigationWhileTheJavaPageUrlIsStillCached() throws InterruptedException {
        try (var playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                     .setHeadless(true).setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))));
             var page = browser.newPage()) {
            String loginUrl = "https://www.51job.com/login";
            page.route("**/*", route -> {
                if (loginUrl.equals(route.request().url())) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                            .setBody("<html><body>登录页</body></html>"));
                } else {
                    route.abort();
                }
            });
            page.navigate(loginUrl);
            PlaywrightManager manager = new PlaywrightManager();
            assertEquals(PlaywrightManager.Job51LoginState.SIGNED_OUT, manager.observe51jobLogin(page));
            page.evaluate("""
                    () => { setTimeout(() => {
                      history.replaceState(null, '', '/');
                      document.body.innerHTML = '<div class="user-info">测试用户</div>';
                    }, 100); }
                    """);
            // 轮询期间没有其他平台任务与浏览器通信，模拟扫码后只等待择栖更新。
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            var observed = PlaywrightManager.Job51LoginState.SIGNED_OUT;
            while (observed != PlaywrightManager.Job51LoginState.SIGNED_IN && System.nanoTime() < deadline) {
                Thread.sleep(50);
                observed = manager.observe51jobLogin(page);
            }
            assertEquals(PlaywrightManager.Job51LoginState.SIGNED_IN, observed);
        }
    }

    private static Locator emptyLocator() {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(0);
        when(loc.isVisible(any())).thenReturn(false);
        return loc;
    }

    private static Page mockLoginPage() {
        Page page = mock(Page.class);
        when(page.evaluate("() => window.location.href")).thenAnswer(invocation -> page.url());
        return page;
    }

    private static Locator visibleLocator(String text) {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(1);
        when(loc.isVisible(any())).thenReturn(true);
        when(loc.textContent()).thenReturn(text);
        when(loc.textContent(any())).thenReturn(text);
        return loc;
    }

    @Test
    void loginPageBlankAndUnknownPagesAreNeverReportedAsLoggedIn() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        mgr.setJob51PageForTest(page);

        when(page.url()).thenReturn("https://login.51job.com/login.php");
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_OUT, mgr.observe51jobLogin(page));
        assertFalse(mgr.checkIf51jobLoggedIn());

        when(page.url()).thenReturn("about:blank");
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_OUT, mgr.observe51jobLogin(page));
        assertFalse(mgr.checkIf51jobLoggedIn());

        when(page.url()).thenReturn("https://we.51job.com/pc/search");
        assertEquals(PlaywrightManager.Job51LoginState.UNKNOWN, mgr.observe51jobLogin(page));
        assertFalse(mgr.checkIf51jobLoggedIn());
        verify(page, never()).navigate(anyString());
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void sessionExpirationClearsCachedLoggedInStateWithoutSideEffects() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        Locator userEl = visibleLocator("张三");
        Locator loginBtn = visibleLocator("登录 / 注册");
        mgr.setJob51PageForTest(page);

        // 已登录态
        when(page.url()).thenReturn("https://we.51job.com/pc/search?keyword=Java");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("a.uname.e_icon.at")).thenReturn(userEl);
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_IN, mgr.observe51jobLogin(page));
        mgr.setLoginStatus("51job", true);
        assertTrue(mgr.isLoggedIn("51job"));

        // 会话过期：出现登录按钮 -> 后台轮询必须把登录状态退回 false
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator(argThat(s -> s != null && s.contains("span.login.loginBtnClick")))).thenReturn(loginBtn);
        mgr.check51jobLoginStatus(page);
        assertFalse(mgr.isLoggedIn("51job"), "检测到 51job 掉线后必须将缓存登录状态退回未登录");
        verify(page, never()).navigate(anyString());
        verify(page, never()).navigate(anyString(), any());
    }

    @Test
    void triggerLoginThrowsWhenNavigationFailsAndStaysOnSearchPage() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://we.51job.com/pc/search?keyword=Java");
        when(page.navigate(anyString(), any())).thenThrow(new RuntimeException("net::ERR_CONNECTION_TIMED_OUT"));
        mgr.setJob51PageForTest(page);

        RuntimeException ex = assertThrows(RuntimeException.class, () -> mgr.trigger51jobLoginOnPage(page));
        assertTrue(ex.getMessage().contains("打开 51job 登录页失败"));

        // 即使 navigate 未抛异常但仍停留在非登录页且无登录控件，也不得误报已打开登录页
        Page stuckPage = mockLoginPage();
        when(stuckPage.locator(anyString())).thenReturn(empty);
        when(stuckPage.url()).thenReturn("https://we.51job.com/pc/search?keyword=Java");
        RuntimeException stuckEx = assertThrows(RuntimeException.class, () -> mgr.trigger51jobLoginOnPage(stuckPage));
        assertTrue(stuckEx.getMessage().contains("未能到达 51job 登录页"));

        // 真正到达 login.51job.com 登录页时返回 false（等待用户扫码）而不抛异常
        Page loginPage = mockLoginPage();
        when(loginPage.locator(anyString())).thenReturn(empty);
        when(loginPage.url()).thenReturn("https://login.51job.com/login.php");
        assertFalse(mgr.trigger51jobLoginOnPage(loginPage));
    }

    @Test
    void detectsLoggedInHomepageWhenHiddenIeFallbackPrecedesVisibleUserInfo() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.51job.com/");
        when(page.locator(anyString())).thenReturn(empty);

        // 模拟新版 51job 首页：第 1 个 .user-info 是隐藏的 IE 兼容节点，第 2 个才是 Chrome 可见的用户名容器
        Locator hiddenIeNode = mock(Locator.class);
        when(hiddenIeNode.isVisible(any())).thenReturn(false);
        Locator visibleChromeNode = mock(Locator.class);
        when(visibleChromeNode.isVisible(any())).thenReturn(true);
        when(visibleChromeNode.textContent()).thenReturn("测试用户");
        when(visibleChromeNode.textContent(any())).thenReturn("测试用户");

        Locator dualUserInfo = mock(Locator.class);
        when(dualUserInfo.count()).thenReturn(2);
        when(dualUserInfo.first()).thenReturn(hiddenIeNode);
        when(dualUserInfo.nth(1)).thenReturn(visibleChromeNode);
        when(page.locator(".user-info, .username")).thenReturn(dualUserInfo);

        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_IN, mgr.observe51jobLogin(page));
    }

    @Test
    void queryStringContainingLoginDoesNotTriggerSignedOutAndOAuthReturnsUnknown() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        mgr.setJob51PageForTest(page);

        when(page.url()).thenReturn("https://we.51job.com/pc/my/myjob?from=login.51job.com");
        assertFalse(PlaywrightManager.is51jobLoginUrl(page.url()));
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_IN, mgr.observe51jobLogin(page));

        when(page.url()).thenReturn("https://open.weixin.qq.com/connect/qrconnect?appid=wx51");
        assertEquals(PlaywrightManager.Job51LoginState.UNKNOWN, mgr.observe51jobLogin(page));
    }

    @Test
    void triggerLoginRespectsExistingLoginUiAndDoesNotAutoClickWechatScan() {
        PlaywrightManager mgr = new PlaywrightManager();
        Page modalPage = mockLoginPage();
        Locator empty = emptyLocator();
        Locator loginForm = visibleLocator("");
        when(modalPage.url()).thenReturn("https://www.51job.com/");
        when(modalPage.locator(anyString())).thenReturn(empty);
        when(modalPage.locator(argThat(s -> s != null && s.contains("input#loginname")))).thenReturn(loginForm);

        assertFalse(mgr.trigger51jobLoginOnPage(modalPage));
        verify(modalPage, never()).navigate(anyString(), any());

        Page loginPage = mockLoginPage();
        Locator wechatBtn = visibleLocator("微信扫码");
        when(loginPage.url()).thenReturn("https://login.51job.com/login.php");
        when(loginPage.locator(anyString())).thenReturn(empty);
        when(loginPage.locator(argThat(s -> s != null && s.contains("sensor_login_wechatScan")))).thenReturn(wechatBtn);

        assertFalse(mgr.trigger51jobLoginOnPage(loginPage));
        verify(loginPage, never()).navigate(anyString(), any());
        verify(wechatBtn, never()).click(any());

        Page wechatPage = mockLoginPage();
        when(wechatPage.url()).thenReturn("https://open.weixin.qq.com/connect/qrconnect?appid=wx51");
        when(wechatPage.locator(anyString())).thenReturn(empty);
        assertFalse(mgr.trigger51jobLoginOnPage(wechatPage));
        verify(wechatPage, never()).navigate(anyString(), any());
    }

    @Test
    void clear51jobCookiesOnlyTargets51jobDomain() {
        PlaywrightManager pm = spy(new PlaywrightManager());
        doReturn(true).when(pm).isInitialized();
        doAnswer(inv -> {
            inv.<Runnable>getArgument(0).run();
            return null;
        }).when(pm).runOnPlaywright(any());

        BrowserContext ctx = mock(BrowserContext.class);
        pm.setContextForTest(ctx);
        pm.logout("51job");

        ArgumentCaptor<BrowserContext.ClearCookiesOptions> captor =
                ArgumentCaptor.forClass(BrowserContext.ClearCookiesOptions.class);
        verify(ctx).clearCookies(captor.capture());
        verify(ctx, never()).clearCookies();
        Pattern pattern = (Pattern) captor.getValue().domain;
        assertNotNull(pattern);
        assertTrue(pattern.matcher("51job.com").find());
        assertTrue(pattern.matcher(".51job.com").find());
        assertTrue(pattern.matcher("we.51job.com").find());
        assertFalse(pattern.matcher("liepin.com").find());
        assertFalse(pattern.matcher("zhaopin.com").find());
    }

    @Test
    void sessionLostRejectsStale51jobCookiesAndClearsDomainBeforeRelogin() {
        PlaywrightManager mgr = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        mgr.setContextForTest(ctx);
        Page page = mockLoginPage();
        Locator empty = emptyLocator();
        Locator loginBtn = visibleLocator("登录 / 注册");
        mgr.setJob51PageForTest(page);

        long future = (System.currentTimeMillis() / 1000L) + 3600L;
        var staleAuth = new com.microsoft.playwright.options.Cookie("ps", "stale-51job-token");
        staleAuth.domain = ".51job.com";
        staleAuth.path = "/";
        staleAuth.expires = (double) future;
        var staleWaf = new com.microsoft.playwright.options.Cookie("acw_sc__v2", "stale-waf-token");
        staleWaf.domain = ".51job.com";
        staleWaf.path = "/";
        staleWaf.expires = (double) future;

        var liveCookies = new java.util.concurrent.atomic.AtomicReference<>(java.util.List.of(staleAuth, staleWaf));
        when(ctx.cookies()).thenAnswer(inv -> liveCookies.get());
        doAnswer(inv -> {
            liveCookies.set(java.util.List.of());
            return null;
        }).when(ctx).clearCookies(any(BrowserContext.ClearCookiesOptions.class));

        // 1. 初始在线
        when(page.url()).thenReturn("https://www.51job.com/");
        when(page.locator(anyString())).thenReturn(empty);
        mgr.check51jobLoginStatus(page);
        assertTrue(mgr.isLoggedIn("51job"));

        // 2. 页面出现登录按钮 -> 触发掉线并登记旧凭证失效
        when(page.locator(argThat(s -> s != null && s.contains("span.login.loginBtnClick")))).thenReturn(loginBtn);
        mgr.check51jobLoginStatus(page);
        assertFalse(mgr.isLoggedIn("51job"));

        // 3. 页面瞬时切回无登录按钮的加载过渡态时，残留旧 ps Cookie 不得再触发假在线回弹
        when(page.locator(anyString())).thenReturn(empty);
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_OUT, mgr.observe51jobLogin(page));
        mgr.check51jobLoginStatus(page);
        assertFalse(mgr.isLoggedIn("51job"), "掉线后残留旧 51job Cookie 不应反弹回已登录");

        // 4. 主动点击登录 -> 清空 51job.com 全部残留会话与 WAF Cookie，并干净重载登录页
        when(page.url()).thenReturn("https://login.51job.com/login.php");
        assertFalse(mgr.trigger51jobLoginOnPage(page));
        verify(ctx).clearCookies(any(BrowserContext.ClearCookiesOptions.class));
        verify(page).navigate(eq("https://login.51job.com/login.php"), any(Page.NavigateOptions.class));
        assertTrue(liveCookies.get().isEmpty());

        // 5. 登录成功后拿到新 Cookie -> 正常恢复在线
        var freshAuth = new com.microsoft.playwright.options.Cookie("ps", "fresh-51job-token");
        freshAuth.domain = ".51job.com";
        freshAuth.path = "/";
        freshAuth.expires = (double) future;
        liveCookies.set(java.util.List.of(freshAuth));
        when(page.url()).thenReturn("https://www.51job.com/");
        mgr.check51jobLoginStatus(page);
        assertTrue(mgr.isLoggedIn("51job"), "重新登录获得新 51job 凭证后应恢复在线");
    }

    @Test
    void pollingLoginBeforeRedirectDoesNotRejectFreshCookie() {
        PlaywrightManager manager = new PlaywrightManager();
        BrowserContext ctx = mock(BrowserContext.class);
        manager.setContextForTest(ctx);
        Page page = mockLoginPage();
        manager.setJob51PageForTest(page);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(ctx.cookies()).thenReturn(List.of(new Cookie("ps", "new-session").setDomain(".51job.com").setPath("/")));
        when(page.url()).thenReturn("https://login.51job.com/login.php");
        manager.check51jobLoginStatus(page);
        assertFalse(manager.isLoggedIn("51job"));
        when(page.url()).thenReturn("https://www.51job.com/");
        Locator username = visibleLocator("测试用户");
        when(page.locator(".user-info, .username")).thenReturn(username);
        manager.check51jobLoginStatus(page);
        assertTrue(manager.isLoggedIn("51job"));
        verify(ctx, never()).clearCookies(any(BrowserContext.ClearCookiesOptions.class));

        Locator login = visibleLocator("登录 / 注册");
        when(page.locator("a.uname.e_icon.at")).thenReturn(login);
        manager.check51jobLoginStatus(page);
        assertFalse(manager.isLoggedIn("51job"));
        when(page.locator(anyString())).thenReturn(empty);
        assertFalse(manager.checkIf51jobLoggedIn(), "业务页已明确掉线，不能凭失效的旧会话恢复在线");
    }

    @Test
    void loginListenersOnlyStoreCategorizedErrorsAndShortCodes() {
        PlaywrightManager manager = new PlaywrightManager();
        BrowserDiagnosticsService diagnostics = new BrowserDiagnosticsService();
        ReflectionTestUtils.setField(manager, "diagnosticsService", diagnostics);
        Page page = mockLoginPage();
        when(page.url()).thenReturn("https://login.51job.com/private-marker?phone=13800138000");
        ReflectionTestUtils.invokeMethod(manager, "attachDiagnosticResponseListener", "51job", page);
        ArgumentCaptor<Consumer<String>> script = ArgumentCaptor.captor();
        ArgumentCaptor<Consumer<Response>> api = ArgumentCaptor.captor();
        verify(page).onPageError(script.capture());
        verify(page).onResponse(api.capture());
        script.getValue().accept("短信验证码 631924 已失效 private-marker");
        Request request = mock(Request.class);
        when(request.resourceType()).thenReturn("fetch");
        when(request.method()).thenReturn("POST");
        Response response = mock(Response.class);
        when(response.request()).thenReturn(request);
        when(response.url()).thenReturn("https://login.51job.com/private-marker?xyz=private-marker");
        when(response.status()).thenReturn(200);
        when(response.headers()).thenReturn(Map.of("content-type", "application/json"));
        when(response.text()).thenReturn("""
                {"result":"private-marker","status":"private-marker","code":"631924","message":"网络异常","private-marker":true}
                """, """
                {"status":false,"code":429,"msg":"发送过于频繁"}
                """);
        api.getValue().accept(response);
        api.getValue().accept(response);
        var events = diagnostics.getRecentEvents(5);
        assertEquals(3, events.size());
        String all = events.toString();
        assertTrue(all.contains("NETWORK_ERR") && all.contains("FREQ_LIMIT") && all.contains("JOB51_PAGE_ERROR"));
        assertEquals("429", events.getFirst().meta().get("apiCode"));
        assertFalse(all.contains("631924") || all.contains("private-marker") || all.contains("13800138000"));
    }

    @Test
    void classifies51jobLoginErrorMessagesIntoSafeBucketsAndReportsObservationReason() {
        assertEquals("NETWORK_ERR", PlaywrightManager.classify51jobLoginMsgBucket("网络异常，请稍后重试"));
        assertEquals("CAPTCHA_OR_RISK", PlaywrightManager.classify51jobLoginMsgBucket("请先完成安全滑块验证"));
        assertEquals("FREQ_LIMIT", PlaywrightManager.classify51jobLoginMsgBucket("发送过于频繁，请稍后再试"));
        assertEquals("ACCOUNT_OR_INPUT", PlaywrightManager.classify51jobLoginMsgBucket("手机号 13800138000 格式不正确"));
        assertEquals("EMPTY", PlaywrightManager.classify51jobLoginMsgBucket(""));

        PlaywrightManager mgr = new PlaywrightManager();
        Page page = mockLoginPage();
        when(page.url()).thenReturn("https://login.51job.com/login.php?phone=13800138000");
        var obs = mgr.observe51jobLoginDetailed(page);
        assertEquals(PlaywrightManager.Job51LoginState.SIGNED_OUT, obs.state());
        assertEquals("LOGIN_URL", obs.reason());
        assertEquals("https://login.51job.com/login.php", obs.pagePath());
    }
}
