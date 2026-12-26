package com.zeqi.worker.manager;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.PlaywrightException;
import com.microsoft.playwright.options.Cookie;
import com.zeqi.application.controller.ControlledBrowserGuideController;
import com.zeqi.application.controller.CookieController;
import com.zeqi.application.controller.PlaywrightController;
import com.zeqi.application.entity.CookieEntity;
import com.zeqi.application.service.CookieService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.ResponseStatusException;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 回归测试：
 * 1. 受控浏览器打开职位原页的域名白名单与协议安全校验；
 * 2. 扫描运行期间保存 Cookie 非阻塞立即返回，避免阻塞前端配置保存与耗尽连接池；
 * 3. PlaywrightController / CookieController 路由边界校验。
 */
class PlaywrightManagerControlledOpenAndCookieSaveTest {

    @Test
    void validatePlatformJobUrlAllowsFourRecruitmentDomainsAndRejectsUnsafeUrls() {
        var boss = PlaywrightManager.validatePlatformJobUrl("https://www.zhipin.com/job_detail/abc123.html?ka=search");
        assertEquals("boss", boss.platform());
        assertTrue(boss.normalizedUrl().startsWith("https://www.zhipin.com/job_detail/abc123.html"));

        assertEquals("zhilian", PlaywrightManager.validatePlatformJobUrl("https://jobs.zhaopin.com/CC123.htm").platform());
        assertEquals("liepin", PlaywrightManager.validatePlatformJobUrl("https://www.liepin.com/job/1968.shtml").platform());
        assertEquals("51job", PlaywrightManager.validatePlatformJobUrl("https://we.51job.com/pc/search?keyword=test").platform());
        var legacy51 = PlaywrightManager.validatePlatformJobUrl("https://we.51job.com/pc/jobdetail?jobId=174563375");
        assertEquals("51job", legacy51.platform());
        assertEquals("https://jobs.51job.com/all/174563375.html", legacy51.normalizedUrl(),
                "受控浏览器打开历史 51job 占位空白链接时必须自动升级为官方详情链接");
        assertEquals("wpin", PlaywrightManager.validatePlatformJobUrl("https://www.wpinjobs.com/home/jobs/jobs_list.htm").platform());
        assertEquals("gxrc", PlaywrightManager.validatePlatformJobUrl("https://s.gxrc.com/").platform());

        for (String bad : new String[]{
                null,
                "",
                "   ",
                "file:///C:/Windows/System32/calc.exe",
                "javascript:alert(1)",
                "http://127.0.0.1:9527/api/health",
                "https://evil-zhipin.com/job/1",
                "https://zhipin.com.evil.com/job/1",
                "https://user:pass@www.zhipin.com/job/1",
                "https://www.zhipin.com/job/1\r\nInjected: true",
                "https://example.com/job/1",
                "https://www.zhihu.com/search?type=content&q=test",
                "https://www.xiaohongshu.com/search_result?keyword=test",
                "https://maimai.cn/web/search_center?type=feed&query=test",
                "https://www.qcc.com/web/search?key=test"
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> PlaywrightManager.validatePlatformJobUrl(bad),
                    "非法链接应被拒绝: " + bad);
        }
    }

    @Test
    void validateResearchCheckUrlEnforcesExactOriginsPathsAndQueryAllowlist() {
        var zhihu = PlaywrightManager.validateResearchCheckUrl("https://www.zhihu.com/search?type=content&q=%E6%98%9F%E6%BE%9C%20%E9%81%BF%E9%9B%B7");
        assertEquals(PlaywrightManager.RESEARCH_CHECK_PLATFORM, zhihu.platform());
        assertEquals("https://www.zhihu.com/search?type=content&q=%E6%98%9F%E6%BE%9C%20%E9%81%BF%E9%9B%B7", zhihu.normalizedUrl());

        var zhihuRawUnicode = PlaywrightManager.validateResearchCheckUrl("https://www.zhihu.com/search?q=星澜科技");
        assertTrue(zhihuRawUnicode.normalizedUrl().startsWith("https://www.zhihu.com/search?q=%"));

        var xhs = PlaywrightManager.validateResearchCheckUrl("https://www.xiaohongshu.com/search_result?keyword=%E6%98%9F%E6%BE%9C");
        assertEquals(PlaywrightManager.RESEARCH_CHECK_PLATFORM, xhs.platform());

        var maimai = PlaywrightManager.validateResearchCheckUrl("https://maimai.cn/web/search_center?type=feed&query=%E6%98%9F%E6%BE%9C");
        assertEquals(PlaywrightManager.RESEARCH_CHECK_PLATFORM, maimai.platform());

        var qcc = PlaywrightManager.validateResearchCheckUrl("https://www.qcc.com:443/web/search?key=%E6%98%9F%E6%BE%9C");
        assertEquals("https://www.qcc.com/web/search?key=%E6%98%9F%E6%BE%9C", qcc.normalizedUrl());

        String overlong = "https://www.zhihu.com/search?q=" + "a".repeat(2100);
        for (String bad : new String[]{
                null,
                "",
                "http://www.zhihu.com/search?q=test",
                "https://link.zhihu.com/?target=https://evil.com",
                "https://www.zhihu.com.evil.com/search?q=test",
                "https://sub.qcc.com/web/search?key=test",
                "https://www.zhihu.com/people/someone?q=test",
                "https://www.zhihu.com/search/../logout?q=test",
                "https://www.zhihu.com/%2e%2e/search?q=test",
                "https://www.zhihu.com/search?q=test&redirect=https://evil.com",
                "https://www.zhihu.com/search?q=test&q=other",
                "https://www.zhihu.com/search?type=content&type=content&q=test",
                "https://www.zhihu.com/search?type=evil&q=test",
                "https://www.xiaohongshu.com/search_result?keyword=test&next=https://evil.com",
                "https://maimai.cn/web/search_center?type=evil&query=test",
                "https://www.qcc.com/web/search?key=test&url=https://evil.com",
                "https://www.zhihu.com/search?q=",
                "https://www.zhihu.com/search?q=%20%20",
                "https://www.zhihu.com/search?q=%ZZ",
                "https://www.zhihu.com/search",
                "https://www.zhihu.com/search?q=test#frag",
                "https://user:pass@www.zhihu.com/search?q=test",
                "https://www.zhihu.com:8443/search?q=test",
                "https://www.zhipin.com/job_detail/abc.html",
                overlong
        }) {
            assertThrows(IllegalArgumentException.class,
                    () -> PlaywrightManager.validateResearchCheckUrl(bad),
                    "非白名单或越权背调核查链接必须被拒绝: " + bad);
        }
    }

    @Test
    void researchCheckControlledOpenIsReadOnlyZeroCookieAndAllowsExplicitBusyFallback() {
        PlaywrightManager mgr = new PlaywrightManager();
        BrowserContext context = initializeBrowser(mgr);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(mgr, "cookieService", cookieService);
        Page tab = mock(Page.class);
        String zhihuUrl = "https://www.zhihu.com/search?type=content&q=%E6%B5%8B%E8%AF%95";
        when(context.newPage()).thenReturn(tab);

        try {
            PlaywrightController controller = new PlaywrightController(mgr);
            MockHttpServletRequest localReq = new MockHttpServletRequest();

            // 1. 显式走 research_check 通道：正常打开新标签页，且绝不触碰任何招聘 Cookie
            var okResp = controller.openUrlInControlledBrowser(
                    localReq, Map.of("url", zhihuUrl, "platform", PlaywrightManager.RESEARCH_CHECK_PLATFORM));
            assertEquals(HttpStatus.OK, okResp.getStatusCode());
            assertNotNull(okResp.getBody());
            assertEquals(Boolean.TRUE, okResp.getBody().get("success"));
            assertEquals(PlaywrightManager.RESEARCH_CHECK_PLATFORM, okResp.getBody().get("platform"));
            assertEquals("CONTROLLED_TAB", okResp.getBody().get("mode"));
            verify(tab).navigate(eq(zhihuUrl), any(Page.NavigateOptions.class));
            verifyNoInteractions(cookieService);
            verify(context, never()).cookies();
            verify(context, never()).addCookies(anyList());

            // 2. 通道隔离：未显式传 research_check 时拒绝知乎链接；传 research_check 时拒绝招聘链接
            var missingChannel = controller.openUrlInControlledBrowser(localReq, Map.of("url", zhihuUrl));
            assertEquals(HttpStatus.BAD_REQUEST, missingChannel.getStatusCode());
            var wrongPlatformInChannel = controller.openUrlInControlledBrowser(
                    localReq, Map.of("url", "https://www.zhipin.com/job_detail/1.html",
                            "platform", PlaywrightManager.RESEARCH_CHECK_PLATFORM));
            assertEquals(HttpStatus.BAD_REQUEST, wrongPlatformInChannel.getStatusCode());

            // 3. 受控窗口忙碌时，背调核查通道返回 BUSY 且 fallbackToSystemBrowser=true（允许前端提示用户手动改用系统浏览器）
            java.util.concurrent.atomic.AtomicInteger queueDepth =
                    (java.util.concurrent.atomic.AtomicInteger) ReflectionTestUtils.getField(mgr, "playwrightQueueDepth");
            assertNotNull(queueDepth);
            queueDepth.set(1);
            try {
                var busyResp = controller.openUrlInControlledBrowser(
                        localReq, Map.of("url", zhihuUrl, "platform", PlaywrightManager.RESEARCH_CHECK_PLATFORM));
                assertEquals(HttpStatus.OK, busyResp.getStatusCode());
                assertNotNull(busyResp.getBody());
                assertEquals(Boolean.FALSE, busyResp.getBody().get("success"));
                assertEquals("BUSY", busyResp.getBody().get("mode"));
                assertEquals(Boolean.TRUE, busyResp.getBody().get("fallbackToSystemBrowser"));
            } finally {
                queueDepth.set(0);
            }
        } finally {
            mgr.destroy();
        }
    }

    @Test
    void trySaveCookiesToDbReturnsImmediatelyWhenUninitializedOrBusy() throws Exception {
        PlaywrightManager mgr = new PlaywrightManager();
        assertFalse(mgr.trySaveCookiesToDb("boss", "config save"), "浏览器未初始化时应立即返回 false");

        BrowserContext context = initializeBrowser(mgr);
        try (var requests = Executors.newSingleThreadExecutor()) {
            CountDownLatch scanStarted = new CountDownLatch(1);
            CountDownLatch releaseScan = new CountDownLatch(1);
            assertTrue(mgr.tryRunOnPlaywright(() -> {
                scanStarted.countDown();
                try {
                    assertTrue(releaseScan.await(10, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
            }));
            try {
                assertTrue(scanStarted.await(5, TimeUnit.SECONDS));
                assertTrue(mgr.isInitialized());
                assertTrue(mgr.isPlaywrightBusy());
                assertFalse(requests.submit(() -> mgr.trySaveCookiesToDb("boss", "config save"))
                        .get(5, TimeUnit.SECONDS));
                verify(context, never()).cookies();
            } finally {
                releaseScan.countDown();
            }
        } finally {
            mgr.destroy();
        }
    }

    @Test
    void concurrentCookieSaveRequestsSubmitOnlyOneAndReturnBeforePersistenceFinishes() throws Exception {
        PlaywrightManager mgr = new PlaywrightManager();
        BrowserContext context = initializeBrowser(mgr);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(mgr, "cookieService", cookieService);
        CountDownLatch saveStarted = new CountDownLatch(1);
        CountDownLatch releaseSave = new CountDownLatch(1);
        when(context.cookies()).thenAnswer(invocation -> {
            saveStarted.countDown();
            assertTrue(releaseSave.await(10, TimeUnit.SECONDS));
            return List.of();
        });
        var requests = Executors.newFixedThreadPool(2);
        try {
            CyclicBarrier concurrentRequests = new CyclicBarrier(2);
            Callable<Boolean> request = () -> {
                concurrentRequests.await(5, TimeUnit.SECONDS);
                return mgr.trySaveCookiesToDb("boss", "config save");
            };
            var first = requests.submit(request);
            var second = requests.submit(request);
            assertNotEquals(first.get(5, TimeUnit.SECONDS), second.get(5, TimeUnit.SECONDS));
            assertTrue(saveStarted.await(5, TimeUnit.SECONDS));
            assertTrue(mgr.isPlaywrightBusy());
            verifyNoInteractions(cookieService);
            releaseSave.countDown();
            mgr.runOnPlaywright(() -> {});
            verify(context, times(1)).cookies();
            verify(cookieService).saveOrUpdateCookie("boss", "[]", "config save");
        } finally {
            releaseSave.countDown();
            requests.shutdownNow();
            mgr.destroy();
        }
    }

    @Test
    void logoutClearsBackupAfterAnInFlightSaveAndBlocksNewSaves() throws Exception {
        PlaywrightManager mgr = spy(new PlaywrightManager());
        BrowserContext context = initializeBrowser(mgr);
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(mgr, "cookieService", cookieService);
        CountDownLatch saveStarted = new CountDownLatch(1);
        CountDownLatch releaseSave = new CountDownLatch(1);
        CountDownLatch logoutStarted = new CountDownLatch(1);

        mgr.setLoginStatus("boss", true);
        when(context.cookies()).thenReturn(List.of(
                new Cookie("wt2", "save-fixture").setDomain(".zhipin.com").setPath("/")));
        AtomicReference<String> backup = new AtomicReference<>();
        when(cookieService.saveOrUpdateCookie(eq("boss"), anyString(), eq("config save"))).thenAnswer(call -> {
            saveStarted.countDown();
            assertTrue(releaseSave.await(10, TimeUnit.SECONDS));
            backup.set(call.getArgument(1));
            return true;
        });
        when(cookieService.clearCookieByPlatform("boss", "manual logout")).thenAnswer(call -> {
            backup.set("");
            return true;
        });
        doAnswer(call -> {
            if (!mgr.isLoggedIn("boss")) logoutStarted.countDown();
            return call.callRealMethod();
        }).when(mgr).runOnPlaywright(any());

        var requests = Executors.newSingleThreadExecutor();
        try {
            assertTrue(mgr.trySaveCookiesToDb("boss", "config save"));
            assertTrue(saveStarted.await(5, TimeUnit.SECONDS));
            var logout = requests.submit(() -> mgr.logout("boss"));
            assertTrue(logoutStarted.await(5, TimeUnit.SECONDS));
            assertFalse(mgr.isLoggedIn("boss"));
            assertFalse(mgr.trySaveCookiesToDb("boss", "late save"));
            verify(cookieService, never()).clearCookieByPlatform(anyString(), anyString());

            releaseSave.countDown();
            logout.get(5, TimeUnit.SECONDS);

            var order = inOrder(cookieService, context);
            order.verify(cookieService).saveOrUpdateCookie(eq("boss"), contains("save-fixture"), eq("config save"));
            order.verify(context).clearCookies(any(BrowserContext.ClearCookiesOptions.class));
            order.verify(cookieService).clearCookieByPlatform("boss", "manual logout");
            assertEquals("", backup.get());
            assertFalse(mgr.isLoggedIn("boss"));
        } finally {
            releaseSave.countDown();
            requests.shutdownNow();
            mgr.destroy();
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void logoutWithoutABrowserDistinguishesFailedClearFromMissingBackup(boolean backupExists) {
        PlaywrightManager mgr = new PlaywrightManager();
        CookieService cookieService = mock(CookieService.class);
        ReflectionTestUtils.setField(mgr, "cookieService", cookieService);
        if (backupExists) {
            when(cookieService.getCookieByPlatform("boss")).thenReturn(new CookieEntity());
        }

        try {
            if (backupExists) {
                assertThrows(IllegalStateException.class, () -> mgr.logout("boss"));
            } else {
                assertDoesNotThrow(() -> mgr.logout("boss"));
            }
            verify(cookieService).clearCookieByPlatform("boss", "manual logout");
            verify(cookieService).getCookieByPlatform("boss");
            assertFalse(mgr.hasSavedSession("boss"));
        } finally {
            mgr.destroy();
        }
    }

    @Test
    void cookieControllerReturnsDeferredSuccessWhenPlaywrightIsBusy() {
        CookieService cookieService = mock(CookieService.class);
        PlaywrightManager playwrightManager = mock(PlaywrightManager.class);
        when(playwrightManager.trySaveCookiesToDb("boss", "manual save")).thenReturn(false);

        CookieController controller = new CookieController(cookieService, playwrightManager);
        var resp = controller.saveCookie("boss", "manual save");

        assertEquals(HttpStatus.OK, resp.getStatusCode());
        assertNotNull(resp.getBody());
        assertEquals(Boolean.TRUE, resp.getBody().get("success"));
        assertEquals(Boolean.TRUE, resp.getBody().get("deferred"));
        verify(playwrightManager).trySaveCookiesToDb("boss", "manual save");
    }

    @Test
    void playwrightControllerOpenUrlEnforcesLoopbackAndValidatesUrls() {
        PlaywrightManager playwrightManager = mock(PlaywrightManager.class);
        PlaywrightController controller = new PlaywrightController(playwrightManager);

        // 非本机请求拒绝
        MockHttpServletRequest remoteReq = new MockHttpServletRequest();
        remoteReq.setServerName("192.168.1.20");
        remoteReq.setRemoteAddr("192.168.1.50");
        ResponseStatusException forbidden = assertThrows(ResponseStatusException.class,
                () -> controller.openUrlInControlledBrowser(remoteReq, Map.of("url", "https://www.zhipin.com/job/1")));
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());

        // 本机请求 + 非法域名 -> 400
        MockHttpServletRequest localReq = new MockHttpServletRequest();
        localReq.setServerName("127.0.0.1");
        localReq.setRemoteAddr("127.0.0.1");
        when(playwrightManager.openUrlInControlledBrowser("https://evil.com/x", "boss"))
                .thenThrow(new IllegalArgumentException("仅支持四大招聘平台"));
        var badResp = controller.openUrlInControlledBrowser(localReq, Map.of("url", "https://evil.com/x", "platform", "boss"));
        assertEquals(HttpStatus.BAD_REQUEST, badResp.getStatusCode());

        // 本机请求 + 合法 Boss 链接 -> 200
        when(playwrightManager.openUrlInControlledBrowser("https://www.zhipin.com/job_detail/1.html", "boss"))
                .thenReturn(new PlaywrightManager.OpenUrlResult(true, "boss", "CONTROLLED_HANDOFF", "ok"));
        var okResp = controller.openUrlInControlledBrowser(localReq,
                Map.of("url", "https://www.zhipin.com/job_detail/1.html", "platform", "boss"));
        assertEquals(HttpStatus.OK, okResp.getStatusCode());
        assertEquals(Boolean.TRUE, okResp.getBody().get("success"));
        assertEquals("CONTROLLED_HANDOFF", okResp.getBody().get("mode"));
    }

    @Test
    void navigationFailureAndBusyNeverRequestSystemBrowserFallbackForRiskVerify() {
        PlaywrightManager mgr = new PlaywrightManager();
        BrowserContext context = initializeBrowser(mgr);
        Page tab = mock(Page.class);
        String url = "https://www.zhipin.com/job_detail/1.html";
        when(context.newPage()).thenReturn(tab);
        when(tab.navigate(eq(url), any(Page.NavigateOptions.class)))
                .thenThrow(new PlaywrightException("模拟导航失败"));
        try {
            var resp = new PlaywrightController(mgr)
                    .openUrlInControlledBrowser(new MockHttpServletRequest(), Map.of("url", url));
            assertNotNull(resp.getBody());
            assertEquals(Boolean.FALSE, resp.getBody().get("success"));
            assertEquals(Boolean.FALSE, resp.getBody().get("fallbackToSystemBrowser"),
                    "安全验证页打开失败时绝不得引导前端回退系统浏览器");
            verify(tab).close();

            // 模拟受控窗口忙碌：返回 BUSY 且 fallbackToSystemBrowser=false，文案不得声称已回退系统浏览器
            java.util.concurrent.atomic.AtomicInteger queueDepth =
                    (java.util.concurrent.atomic.AtomicInteger) ReflectionTestUtils.getField(mgr, "playwrightQueueDepth");
            assertNotNull(queueDepth);
            queueDepth.set(1);
            try {
                var busyResp = new PlaywrightController(mgr)
                        .openUrlInControlledBrowser(new MockHttpServletRequest(), Map.of("url", url));
                assertNotNull(busyResp.getBody());
                assertEquals(Boolean.FALSE, busyResp.getBody().get("success"));
                assertEquals("BUSY", busyResp.getBody().get("mode"));
                assertEquals(Boolean.FALSE, busyResp.getBody().get("fallbackToSystemBrowser"));
                assertFalse(String.valueOf(busyResp.getBody().get("message")).contains("已回退系统浏览器"));
            } finally {
                queueDepth.set(0);
            }
        } finally {
            mgr.destroy();
        }
    }

    @Test
    void controlledBrowserGuideControllerServesLoopbackOnlyZeroJsGuidePage() {
        ControlledBrowserGuideController controller = new ControlledBrowserGuideController();

        MockHttpServletRequest remoteReq = new MockHttpServletRequest();
        remoteReq.setServerName("192.168.1.20");
        remoteReq.setRemoteAddr("192.168.1.50");
        var forbidden = controller.controlledBrowserGuide(remoteReq);
        assertEquals(HttpStatus.FORBIDDEN, forbidden.getStatusCode());

        MockHttpServletRequest localReq = new MockHttpServletRequest();
        localReq.setServerName("127.0.0.1");
        localReq.setRemoteAddr("127.0.0.1");
        var ok = controller.controlledBrowserGuide(localReq);
        assertEquals(HttpStatus.OK, ok.getStatusCode());
        assertEquals("DENY", ok.getHeaders().getFirst("X-Frame-Options"));
        assertEquals("nosniff", ok.getHeaders().getFirst("X-Content-Type-Options"));
        assertTrue(String.valueOf(ok.getHeaders().getFirst("Content-Security-Policy"))
                .contains("default-src 'none'"));
        String html = ok.getBody();
        assertNotNull(html);
        assertTrue(html.contains("<title>" + ControlledBrowserGuideController.GUIDE_TITLE + "</title>"));
        assertTrue(html.contains("color-scheme"));
        assertTrue(html.contains("勿在另一电脑浏览器重复登录"), "提醒页应明确说明 PC 网页端单会话互踢，避免用户在另一电脑浏览器重复扫码");
        assertTrue(html.contains("手机 APP"), "提醒页应引导日常随时沟通优先使用手机 APP");
        assertFalse(html.contains("独立登录一次"), "R-06 已实证跨浏览器独立登录会顶掉 Boss/智联登录态，严禁再引导在另一电脑浏览器独立登录");
        assertFalse(html.contains("Cookie"), "面向普通求职者的提醒页应避免 Cookie 等技术术语");
        assertFalse(html.contains("WebSocket"), "面向普通求职者的提醒页应避免 WebSocket 等技术术语");
        assertFalse(html.toLowerCase().contains("<script"), "常驻提醒页严禁包含任何脚本");
    }

    @Test
    void prepareControlledBrowserProfileVisualIdentityCreatesAndMergesSafely(@TempDir Path tempDir) throws Exception {
        PlaywrightManager mgr = new PlaywrightManager();
        ObjectMapper mapper = new ObjectMapper();
        try {
            // 1. 全新目录：自动生成宋瓷天青外框色与「择栖专用」配置标识
            Path freshProfile = tempDir.resolve("fresh-profile");
            mgr.prepareControlledBrowserProfileVisualIdentity(freshProfile);

            JsonNode prefs = mapper.readTree(freshProfile.resolve("Default").resolve("Preferences").toFile());
            assertEquals(PlaywrightManager.CONTROLLED_PROFILE_DISPLAY_NAME, prefs.path("profile").path("name").asText());
            assertFalse(prefs.path("profile").path("using_default_name").asBoolean(true));
            assertEquals(PlaywrightManager.CONTROLLED_THEME_CELADON_SKCOLOR,
                    prefs.path("browser").path("theme").path("user_color2").asInt());
            assertFalse(prefs.path("browser").path("theme").path("follows_system_colors").asBoolean(true));
            assertEquals(PlaywrightManager.CONTROLLED_THEME_CELADON_SKCOLOR,
                    prefs.path("autogenerated").path("theme").path("color").asInt());

            JsonNode localState = mapper.readTree(freshProfile.resolve("Local State").toFile());
            JsonNode defaultCache = localState.path("profile").path("info_cache").path("Default");
            assertEquals(PlaywrightManager.CONTROLLED_PROFILE_DISPLAY_NAME, defaultCache.path("name").asText());
            assertFalse(defaultCache.path("is_using_default_name").asBoolean(true));

            // 2. 既有目录且用户自装了主题扩展：保留原配置且不覆盖扩展主题
            Path existingProfile = tempDir.resolve("existing-profile");
            Files.createDirectories(existingProfile.resolve("Default"));
            Files.writeString(existingProfile.resolve("Default").resolve("Preferences"), """
                    {
                      "custom_marker": "keep-me",
                      "extensions": { "theme": { "id": "user-custom-theme" } },
                      "browser": { "window_placement": { "left": 100, "right": 1100, "top": 50, "bottom": 750 } }
                    }
                    """);
            mgr.prepareControlledBrowserProfileVisualIdentity(existingProfile);

            JsonNode merged = mapper.readTree(existingProfile.resolve("Default").resolve("Preferences").toFile());
            assertEquals("keep-me", merged.path("custom_marker").asText());
            assertEquals(1100, merged.path("browser").path("window_placement").path("right").asInt());
            assertEquals(PlaywrightManager.CONTROLLED_PROFILE_DISPLAY_NAME, merged.path("profile").path("name").asText());
            assertTrue(merged.path("browser").path("theme").isMissingNode(), "用户自装主题扩展时不应强写 user_color2");
        } finally {
            mgr.destroy();
        }
    }

    @Test
    void controlledGuideTabReusesLeftmostBlankAndSurvivesStartupBlankCleanup() {
        PlaywrightManager mgr = new PlaywrightManager();
        BrowserContext ctx = initializeBrowser(mgr);
        try {
            assertTrue(PlaywrightManager.isControlledGuideUrl("http://127.0.0.1:9527/controlled-browser-guide"));
            assertTrue(PlaywrightManager.isControlledGuideUrl("http://localhost:19527/controlled-browser-guide"));
            assertFalse(PlaywrightManager.isControlledGuideUrl("https://www.zhipin.com/controlled-browser-guide"));
            assertFalse(PlaywrightManager.isControlledGuideUrl("about:blank"));
            assertFalse(PlaywrightManager.isStartupBlankPageUrl(null), "null URL 不得误判为空白页");
            assertFalse(PlaywrightManager.isStartupBlankPageUrl(""), "空字符串 URL（含读 URL 异常降级）不得误判为空白页");
            assertFalse(PlaywrightManager.isStartupBlankPageUrl("   "), "纯空白字符串不得误判为空白页");
            assertTrue(PlaywrightManager.isStartupBlankPageUrl("about:blank"));
            assertTrue(PlaywrightManager.isStartupBlankPageUrl("chrome://newtab/"));

            String guideUrl = "http://127.0.0.1:9527/controlled-browser-guide";
            mgr.setLocalGuideUrlOverrideForTest(guideUrl);

            // 1. 仅复用真实空白页（about:blank），多余真实空白页回收，且提醒页导航离开后立刻失去提醒页身份
            Page leftmostBlank = mock(Page.class);
            Page extraBlank = mock(Page.class);
            java.util.concurrent.atomic.AtomicReference<String> leftmostUrl =
                    new java.util.concurrent.atomic.AtomicReference<>("about:blank");
            when(leftmostBlank.isClosed()).thenReturn(false);
            when(extraBlank.isClosed()).thenReturn(false);
            when(leftmostBlank.url()).thenAnswer(inv -> leftmostUrl.get());
            when(extraBlank.url()).thenReturn("about:blank");
            doAnswer(inv -> {
                leftmostUrl.set(inv.getArgument(0));
                return null;
            }).when(leftmostBlank).navigate(eq(guideUrl), any(Page.NavigateOptions.class));

            ReflectionTestUtils.invokeMethod(mgr, "openOrReuseControlledGuideTabOnPlaywrightThread",
                    ctx, List.of(leftmostBlank, extraBlank));
            verify(leftmostBlank).navigate(eq(guideUrl), any(Page.NavigateOptions.class));
            assertTrue(mgr.isControlledGuidePage(leftmostBlank));
            assertFalse(mgr.isControlledGuidePage(extraBlank));

            ReflectionTestUtils.invokeMethod(mgr, "closeStartupBlankPagesIfAny");
            verify(leftmostBlank, never()).close();
            verify(extraBlank).close();

            // 用户在提醒页手动导航到招聘网站后，必须按实时 URL 重判为非提醒页
            leftmostUrl.set("https://www.zhipin.com/web/geek/jobs");
            assertFalse(mgr.isControlledGuidePage(leftmostBlank),
                    "提醒页被导航离开本地引导地址后，严禁因旧对象引用继续判为提醒页");

            // 2. 启动页均为非空白业务页时，严禁接管 initialPages.get(0) 或将任何非空白页加入回收列表，应新开标签页承载提醒页
            Page restoredBoss = mock(Page.class);
            Page restoredZhilian = mock(Page.class);
            Page freshGuide = mock(Page.class);
            when(restoredBoss.isClosed()).thenReturn(false);
            when(restoredZhilian.isClosed()).thenReturn(false);
            when(freshGuide.isClosed()).thenReturn(false);
            when(restoredBoss.url()).thenReturn("https://www.zhipin.com/web/geek/jobs");
            when(restoredZhilian.url()).thenReturn("https://www.zhaopin.com/");
            when(freshGuide.url()).thenReturn(guideUrl);
            when(ctx.newPage()).thenReturn(freshGuide);

            ReflectionTestUtils.invokeMethod(mgr, "openOrReuseControlledGuideTabOnPlaywrightThread",
                    ctx, List.of(restoredBoss, restoredZhilian));
            verify(restoredBoss, never()).navigate(anyString(), any(Page.NavigateOptions.class));
            verify(restoredZhilian, never()).navigate(anyString(), any(Page.NavigateOptions.class));
            verify(freshGuide).navigate(eq(guideUrl), any(Page.NavigateOptions.class));

            ReflectionTestUtils.invokeMethod(mgr, "closeStartupBlankPagesIfAny");
            verify(restoredBoss, never()).close();
            verify(restoredZhilian, never()).close();
            verify(freshGuide, never()).close();

            // 3. URL 读取抛异常或暂时返回空字符串的页面，绝不得被当作空白页接管或关闭
            Page unreadableUrlPage = mock(Page.class);
            Page emptyUrlPage = mock(Page.class);
            Page freshGuide2 = mock(Page.class);
            when(unreadableUrlPage.isClosed()).thenReturn(false);
            when(emptyUrlPage.isClosed()).thenReturn(false);
            when(freshGuide2.isClosed()).thenReturn(false);
            when(unreadableUrlPage.url()).thenThrow(new PlaywrightException("transient url read error"));
            when(emptyUrlPage.url()).thenReturn("");
            when(freshGuide2.url()).thenReturn(guideUrl);
            when(ctx.newPage()).thenReturn(freshGuide2);

            ReflectionTestUtils.invokeMethod(mgr, "openOrReuseControlledGuideTabOnPlaywrightThread",
                    ctx, List.of(unreadableUrlPage, emptyUrlPage));
            verify(unreadableUrlPage, never()).navigate(anyString(), any(Page.NavigateOptions.class));
            verify(emptyUrlPage, never()).navigate(anyString(), any(Page.NavigateOptions.class));
            verify(freshGuide2).navigate(eq(guideUrl), any(Page.NavigateOptions.class));

            ReflectionTestUtils.invokeMethod(mgr, "closeStartupBlankPagesIfAny");
            verify(unreadableUrlPage, never()).close();
            verify(emptyUrlPage, never()).close();
            verify(freshGuide2, never()).close();

            // 4. 后台巡检临时页回收绝不误关提醒页
            mgr.getScanPages().put(freshGuide2, "boss");
            ReflectionTestUtils.invokeMethod(mgr, "releaseScheduledBackgroundScanPageOnPlaywrightThread",
                    "boss", freshGuide2);
            verify(freshGuide2, never()).close();
        } finally {
            mgr.destroy();
        }
    }

    @Test
    void writeJsonSafelySkipsOverwriteAndPreservesOriginalFileOnFailure(@TempDir Path tempDir) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Path target = tempDir.resolve("Preferences");
        String originalContent = "{\"profile\":{\"name\":\"original-user\"},\"keep\":true}";
        Files.writeString(target, originalContent);

        // 将临时文件路径占为非空目录，强制触发写入/替换失败
        Path blockingTmpDir = tempDir.resolve("Preferences.zeqi.tmp");
        Files.createDirectories(blockingTmpDir);
        Files.writeString(blockingTmpDir.resolve("sentinel"), "block");

        var replacement = mapper.createObjectNode();
        replacement.put("corrupted", true);
        boolean written = PlaywrightManager.writeJsonSafely(mapper, target, replacement);

        assertFalse(written, "临时文件替换失败时必须返回 false 并跳过外观修改");
        assertEquals(originalContent, Files.readString(target),
                "严禁在临时文件替换失败后直接覆写原配置文件，必须原样保留原文件");
    }

    @Test
    @SuppressWarnings("unchecked")
    void deliveryBackgroundPageClosesJobDetailsWithoutLeakingTabsWhileProtectingUserInteraction() {
        PlaywrightManager mgr = new PlaywrightManager();
        try {
            initializeBrowser(mgr);
            var deliveryWorkPages = (java.util.Set<Page>) ReflectionTestUtils.getField(mgr, "deliveryWorkPages");
            assertNotNull(deliveryWorkPages);

            // 1. 智联 / 猎聘 / 51job（含 jobs.51job.com 城市详情页与旧占位页） / Boss 单岗与批量投递结束后停留在目标详情页：必须自动关闭且清理登记，绝不堆积标签页
            List<Map.Entry<String, String>> deliveryDetailUrls = List.of(
                    Map.entry("zhilian", "https://www.zhaopin.com/jobdetail/CC857441410J40881110501.htm"),
                    Map.entry("liepin", "https://www.liepin.com/job/1968888888.shtml"),
                    Map.entry("51job", "https://we.51job.com/pc/jobdetail?jobid=123456789"),
                    Map.entry("51job", "https://jobs.51job.com/chengdu/174563375.html"),
                    Map.entry("boss", "https://www.zhipin.com/job_detail/abc123def456.html")
            );
            for (var entry : deliveryDetailUrls) {
                Page detailTab = mock(Page.class);
                when(detailTab.isClosed()).thenReturn(false);
                when(detailTab.url()).thenReturn(entry.getValue());
                when(detailTab.evaluate(anyString())).thenReturn(false);
                mgr.getScanPages().put(detailTab, entry.getKey());
                deliveryWorkPages.add(detailTab);

                mgr.releaseDeliveryBackgroundPage(entry.getKey(), detailTab, false);

                verify(detailTab, times(1)).close();
                assertFalse(mgr.getScanPages().containsKey(detailTab),
                        entry.getKey() + " 投递临时页关闭后应清理 scanPages 引用");
                assertFalse(deliveryWorkPages.contains(detailTab),
                        entry.getKey() + " 投递临时页关闭后应清理 deliveryWorkPages 标记");
            }

            // 1b. 定时扫描临时页被用户切往 51job 官方城市详情页时应识别为用户交互页并保留不误关
            Page scanOfficial51Tab = mock(Page.class);
            when(scanOfficial51Tab.isClosed()).thenReturn(false);
            when(scanOfficial51Tab.url()).thenReturn("https://jobs.51job.com/chengdu/174563375.html");
            when(scanOfficial51Tab.evaluate(anyString())).thenReturn(false);
            mgr.getScanPages().put(scanOfficial51Tab, "51job");
            mgr.releaseScheduledBackgroundScanPage("51job", scanOfficial51Tab, false);
            verify(scanOfficial51Tab, never()).close();
            assertFalse(mgr.getScanPages().containsKey(scanOfficial51Tab));

            // 2. 投递触发安全验证或待核对（keepOpenForUserAction=true）：真实业务页保留供用户核对，外层 about:blank 空白页直接关闭不留空标签
            Page unconfirmedTab = mock(Page.class);
            when(unconfirmedTab.isClosed()).thenReturn(false);
            when(unconfirmedTab.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC857441410J40881110501.htm");
            mgr.getScanPages().put(unconfirmedTab, "zhilian");
            deliveryWorkPages.add(unconfirmedTab);
            mgr.releaseDeliveryBackgroundPage("zhilian", unconfirmedTab, true);
            verify(unconfirmedTab, never()).close();
            assertFalse(mgr.getScanPages().containsKey(unconfirmedTab));
            assertFalse(deliveryWorkPages.contains(unconfirmedTab));

            Page blankBossOuterTab = mock(Page.class);
            when(blankBossOuterTab.isClosed()).thenReturn(false);
            when(blankBossOuterTab.url()).thenReturn("about:blank");
            mgr.getScanPages().put(blankBossOuterTab, "boss");
            deliveryWorkPages.add(blankBossOuterTab);
            mgr.releaseDeliveryBackgroundPage("boss", blankBossOuterTab, true);
            verify(blankBossOuterTab, times(1)).close();
            assertFalse(mgr.getScanPages().containsKey(blankBossOuterTab));
            assertFalse(deliveryWorkPages.contains(blankBossOuterTab));

            // 3. 投递临时页被用户切往非详情交互页（使用项目真实聊天/验证路径，含查询串夹带 /jobdetail/ 混淆）或存在活跃草稿：必须保留且清理托管登记
            Map<String, String> interactiveNonDetailUrls = Map.of(
                    "zhilian", "https://i.zhaopin.com/schedule?from=/jobdetail/CC857441410J40881110501.htm",
                    "liepin", "https://c.liepin.com/im/?ref=/job/1968888888.shtml",
                    "51job", "https://we.51job.com/pc/my/myapply?back=/jobdetail",
                    "boss", "https://www.zhipin.com/web/user/safe/verify-slider?callback=/job_detail/abc.html"
            );
            for (var entry : interactiveNonDetailUrls.entrySet()) {
                Page userPage = mock(Page.class);
                when(userPage.isClosed()).thenReturn(false);
                when(userPage.url()).thenReturn(entry.getValue());
                when(userPage.evaluate(anyString())).thenReturn(false);
                mgr.getScanPages().put(userPage, entry.getKey());
                deliveryWorkPages.add(userPage);

                mgr.releaseDeliveryBackgroundPage(entry.getKey(), userPage, false);

                verify(userPage, never()).close();
                assertFalse(mgr.getScanPages().containsKey(userPage),
                        entry.getKey() + " 保留用户交互页后必须同步移出 scanPages");
                assertFalse(deliveryWorkPages.contains(userPage));
            }

            // 补充验证猎聘真实聊天主页与安全验证域同样受保护
            assertTrue(PlaywrightManager.isInteractiveNonDetailUserPageUrl("liepin", "https://c.liepin.com/im/"));
            assertTrue(PlaywrightManager.isInteractiveNonDetailUserPageUrl("liepin", "https://sec.liepin.com/verify"));
            assertFalse(PlaywrightManager.isInteractiveNonDetailUserPageUrl("liepin", "https://www.liepin.com/job/1968888888.shtml"));

            Page draftDetailTab = mock(Page.class);
            when(draftDetailTab.isClosed()).thenReturn(false);
            when(draftDetailTab.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC857441410J40881110501.htm");
            when(draftDetailTab.evaluate(anyString())).thenReturn(true);
            mgr.getScanPages().put(draftDetailTab, "zhilian");
            deliveryWorkPages.add(draftDetailTab);
            mgr.releaseDeliveryBackgroundPage("zhilian", draftDetailTab, false);
            verify(draftDetailTab, never()).close();
            assertFalse(mgr.getScanPages().containsKey(draftDetailTab));
            assertFalse(deliveryWorkPages.contains(draftDetailTab));

            // 4. 定时巡检临时页（非投递）若被用户手动切到详情页：仍按交互页保留不关，且解除 scanPages 托管
            Page scheduledUserDetailTab = mock(Page.class);
            when(scheduledUserDetailTab.isClosed()).thenReturn(false);
            when(scheduledUserDetailTab.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC857441410J40881110501.htm");
            when(scheduledUserDetailTab.evaluate(anyString())).thenReturn(false);
            mgr.getScanPages().put(scheduledUserDetailTab, "zhilian");
            mgr.releaseScheduledBackgroundScanPage("zhilian", scheduledUserDetailTab, false);
            verify(scheduledUserDetailTab, never()).close();
            assertFalse(mgr.getScanPages().containsKey(scheduledUserDetailTab),
                    "定时巡检临时页保留给用户后必须移出 scanPages");

            // 5. 平台主标签页即使误传入投递释放方法也绝不可关闭
            Page primaryZhilianTab = mock(Page.class);
            when(primaryZhilianTab.isClosed()).thenReturn(false);
            when(primaryZhilianTab.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC857441410J40881110501.htm");
            ReflectionTestUtils.setField(mgr, "zhilianPage", primaryZhilianTab);
            mgr.getScanPages().put(primaryZhilianTab, "zhilian");
            deliveryWorkPages.add(primaryZhilianTab);
            mgr.releaseDeliveryBackgroundPage("zhilian", primaryZhilianTab, false);
            verify(primaryZhilianTab, never()).close();
            assertFalse(mgr.getScanPages().containsKey(primaryZhilianTab));
            assertFalse(deliveryWorkPages.contains(primaryZhilianTab));
        } finally {
            mgr.destroy();
        }
    }

    @Test
    void serverModeNormalizesDefaultEnglishBrowserLanguageToZhCnWhileDesktopUntouched(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) throws Exception {
        // 1. SERVER 模式下将默认英文或空 intl.selected_languages 修正为 zh-CN,zh，避免容器发纯英文 Accept-Language
        java.nio.file.Path serverProfile = tempDir.resolve("server-profile");
        java.nio.file.Path serverPrefs = serverProfile.resolve("Default/Preferences");
        java.nio.file.Files.createDirectories(serverPrefs.getParent());
        java.nio.file.Files.writeString(serverPrefs,
                "{\"intl\":{\"selected_languages\":\"en-US,en\",\"accept_languages\":\"en-US,en\"}}");

        com.zeqi.application.config.ZeQiRuntimeProperties serverProps = new com.zeqi.application.config.ZeQiRuntimeProperties();
        serverProps.setRunMode("server");
        PlaywrightManager serverMgr = new PlaywrightManager();
        ReflectionTestUtils.setField(serverMgr, "runtimeProperties", serverProps);
        serverMgr.prepareControlledBrowserProfileVisualIdentity(serverProfile);

        String updatedServerPrefs = java.nio.file.Files.readString(serverPrefs);
        assertTrue(updatedServerPrefs.contains("\"selected_languages\":\"zh-CN,zh\""), updatedServerPrefs);
        assertTrue(updatedServerPrefs.contains("\"accept_languages\":\"zh-CN,zh\""), updatedServerPrefs);

        // 2. DESKTOP 模式下保持零侵入，不改写用户既有语言偏好
        java.nio.file.Path desktopProfile = tempDir.resolve("desktop-profile");
        java.nio.file.Path desktopPrefs = desktopProfile.resolve("Default/Preferences");
        java.nio.file.Files.createDirectories(desktopPrefs.getParent());
        java.nio.file.Files.writeString(desktopPrefs,
                "{\"intl\":{\"selected_languages\":\"en-US,en\"}}");

        com.zeqi.application.config.ZeQiRuntimeProperties desktopProps = new com.zeqi.application.config.ZeQiRuntimeProperties();
        desktopProps.setRunMode("desktop");
        PlaywrightManager desktopMgr = new PlaywrightManager();
        ReflectionTestUtils.setField(desktopMgr, "runtimeProperties", desktopProps);
        desktopMgr.prepareControlledBrowserProfileVisualIdentity(desktopProfile);

        String updatedDesktopPrefs = java.nio.file.Files.readString(desktopPrefs);
        assertTrue(updatedDesktopPrefs.contains("\"selected_languages\":\"en-US,en\""), updatedDesktopPrefs);
    }

    private static BrowserContext initializeBrowser(PlaywrightManager manager) {
        BrowserContext context = mock(BrowserContext.class);
        ReflectionTestUtils.setField(manager, "playwright", mock(Playwright.class));
        ReflectionTestUtils.setField(manager, "context", context);
        ReflectionTestUtils.setField(manager, "browserClosed", false);
        return context;
    }
}
