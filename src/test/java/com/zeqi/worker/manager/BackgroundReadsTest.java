package com.zeqi.worker.manager;

import com.microsoft.playwright.*;
import com.zeqi.worker.job51.Job51;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.liepin.Liepin;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.zhilian.ZhiLian;
import com.zeqi.worker.zhilian.ZhilianConfig;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.any;
import com.sun.net.httpserver.HttpServer;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

import static com.zeqi.worker.scheduler.PlatformMonitorCoordinator.Operation.READ_ONLY_STEP;
import static org.junit.jupiter.api.Assertions.*;

class BackgroundReadsTest {
    @Test
    void adoptedGuideChatAndDraftAreNeitherNavigatedNorClosed() {
        var manager = new PlaywrightManager();
        try {
            for (String url : List.of("http://127.0.0.1:9527/controlled-browser-guide", "https://www.liepin.com/chat")) {
                var page = mock(Page.class);
                when(page.url()).thenReturn(url);
                assertThrows(CancellationException.class, () -> BackgroundReads.run(manager, "liepin", () -> false, () -> {
                    try { return BackgroundReads.navigate(page, "http://127.0.0.1/", 1); }
                    finally { BackgroundReads.close(page); }
                }));
                verify(page, never()).evaluate(anyString(), any());
                verify(page, never()).close();
            }
            var draft = mock(Page.class);
            when(draft.url()).thenReturn("https://www.liepin.com/job/123.html");
            when(draft.evaluate(anyString())).thenReturn(true);
            BackgroundReads.run(manager, "liepin", () -> false, () -> { BackgroundReads.close(draft); return null; });
            verify(draft, never()).close();
            assertFalse(manager.hasPendingBrowserEvents());
        } finally { manager.destroy(); }
    }

    @Test
    @SuppressWarnings("unchecked")
    void closeStillRecoversTemporaryReadPageAfterControlThreadUnblocks() throws Exception {
        var manager = new PlaywrightManager();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closed = new CountDownLatch(1);

        var page = mock(Page.class);
        when(page.isClosed()).thenReturn(false);
        when(page.url()).thenReturn("https://www.zhipin.com/job_detail/abc.html");
        doAnswer(inv -> {
            closed.countDown();
            return null;
        }).when(page).close();

        var ctx = mock(BrowserContext.class);
        org.springframework.test.util.ReflectionTestUtils.setField(manager, "context", ctx);
        var temporaryReads = (java.util.Set<Page>) org.springframework.test.util.ReflectionTestUtils.getField(manager, "temporaryReads");
        assertNotNull(temporaryReads);
        temporaryReads.add(page);

        Thread blocker = Thread.ofVirtual().start(() -> {
            try {
                manager.runOnPlaywright(() -> {
                    entered.countDown();
                    try {
                        release.await(5, TimeUnit.SECONDS);
                    } catch (InterruptedException ignored) {
                        Thread.currentThread().interrupt();
                    }
                });
            } catch (RuntimeException ignored) {
            }
        });
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            BackgroundReads.run(manager, "boss", () -> false, () -> {
                BackgroundReads.close(page, java.time.Duration.ofMillis(100));
                return null;
            });
            release.countDown();
            assertTrue(closed.await(3, TimeUnit.SECONDS), "控制线程恢复后应自动关闭排队中的临时只读页");
            manager.runOnPlaywright(() -> assertFalse(temporaryReads.contains(page), "临时只读页关闭后应移出 temporaryReads"));
        } finally {
            release.countDown();
            blocker.join(3_000);
            manager.destroy();
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void realLoopbackIgnoresInvalidFirstResponseAndNeverParsesOnControlThread() throws Exception {
        var manager = new PlaywrightManager();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            try (exchange) {
                boolean valid = "/valid".equals(exchange.getRequestURI().getPath());
                if (valid) {
                    try { Thread.sleep(170); }
                    catch (InterruptedException interrupted) { Thread.currentThread().interrupt(); }
                }
                byte[] bytes = (valid ? "{\"count\":1}" : "<main>loading</main>").getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", valid ? "application/json" : "text/html");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var driver = manager.callOnPlaywright(Playwright::create);
        try {
            var page = manager.callOnPlaywright(() -> {
                var tab = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                        .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME")))).newPage();
                tab.navigate("http://127.0.0.1:" + server.getAddress().getPort() + "/");
                return tab;
            });
            Thread worker = Thread.currentThread();
            var received = new java.util.ArrayList<String>();
            BackgroundReads.run(manager, "zhilian", () -> false, () -> BackgroundReads.clickText(page, () -> {
                assertTrue(manager.onPlaywrightThread());
                page.evaluate("() => {fetch('/invalid').then(() => fetch('/valid'))}");
                return true;
            }, url -> true, (url, body) -> {
                assertSame(worker, Thread.currentThread());
                received.add(body);
            }, 3000));
            assertEquals(List.of("{\"count\":1}"), received);
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            server.stop(0);
            try { manager.runOnPlaywright(driver::close); } finally { manager.destroy(); }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void sixPlatformSearchesStartBeforeAnyDocumentReturns() throws Exception {
        var manager = new PlaywrightManager();
        Playwright driver = manager.callOnPlaywright(() -> Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1"))));
        var gate = new java.util.ArrayList<Route>();
        var intercepts = new java.util.concurrent.atomic.AtomicInteger();
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var pages = manager.callOnPlaywright(() -> {
                var ctx = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                        .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME")))).newContext();
                ctx.route("**/*", route -> {
                    if (!route.request().isNavigationRequest()) { route.abort(); return; }
                    intercepts.incrementAndGet();
                    gate.add(route);
                    if (gate.size() == 6) {
                        for (Route held : gate) held.fulfill(new Route.FulfillOptions().setContentType("text/html;charset=utf-8")
                                .setBody("<!doctype html><title>Security Verification</title><div class='captcha captcha-modal' id='nc_1_n1z'>请完成安全验证</div>"));
                    }
                });
                return List.of(ctx.newPage(), ctx.newPage(), ctx.newPage(), ctx.newPage(), ctx.newPage(), ctx.newPage());
            });
            var z = new ZhiLian(mock(com.zeqi.application.service.ZhilianService.class));
            var zConfig = new ZhilianConfig();
            zConfig.setKeywords(List.of("运营"));
            z.setConfig(zConfig);
            z.setPage(pages.get(0));
            z.prepare();
            var l = new Liepin();
            var lConfig = new LiepinConfig();
            lConfig.setKeywords(List.of("运营"));
            l.setConfig(lConfig);
            l.setPage(pages.get(1));
            l.prepare();
            var j = new Job51(mock(com.zeqi.application.service.Job51Service.class));
            var jConfig = new Job51Config();
            jConfig.setKeywords(List.of("运营"));
            j.setConfig(jConfig);
            j.setPage(pages.get(2));
            j.prepare();
            var left = tasks.submit(() -> manager.callReadOnlyMonitor("zhilian", () -> false,
                    () -> z.execute(ZhiLian.ExecutionMode.MONITOR_SCAN, false), ZhiLian.RunSummary::hitLoginExpired));
            var center = tasks.submit(() -> manager.callReadOnlyMonitor("liepin", () -> false,
                    () -> l.execute(Liepin.ExecutionMode.MONITOR_SCAN, false), Liepin.RunSummary::hitLoginExpired));
            var right = tasks.submit(() -> manager.callReadOnlyMonitor("job51", () -> false,
                    () -> j.execute(Job51.ExecutionMode.MONITOR_SCAN, false), Job51.RunSummary::hitLoginExpired));
            var coordinator = new PlatformMonitorCoordinator();
            var boss = tasks.submit(() -> {
                try (var run = coordinator.tryAcquire("boss", READ_ONLY_STEP)) {
                    new ReadOnlyBrowserSteps(manager, run, () -> false).navigate(pages.get(3), "https://www.zhipin.com/web/geek/jobs");
                    return run.ownsBrowser();
                }
            });
            var gxrc = tasks.submit(() -> BackgroundReads.run(manager, "gxrc", () -> false,
                    () -> com.zeqi.worker.gxrc.GxrcReadPage.navigateSameOrigin(pages.get(4), "https://s.gxrc.com/", "s.gxrc.com", 600)));
            var wpin = tasks.submit(() -> BackgroundReads.run(manager, "wpin", () -> false,
                    () -> com.zeqi.worker.wpin.WpinReadPage.navigate(pages.get(5), "https://www.wpinjobs.com/jobs/", 700)));
            assertTrue(boss.get(12, TimeUnit.SECONDS));
            assertEquals(200, gxrc.get(12, TimeUnit.SECONDS).statusCode());
            assertEquals(200, wpin.get(12, TimeUnit.SECONDS).statusCode());
            assertTrue(left.get(12, TimeUnit.SECONDS).hitSecurityVerify(), "智联");
            assertTrue(center.get(12, TimeUnit.SECONDS).hitSecurityVerify(), "猎聘");
            assertTrue(right.get(12, TimeUnit.SECONDS).hitSecurityVerify(), "前程无忧");
            assertEquals(6, intercepts.get());
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            try { manager.runOnPlaywright(driver::close); } finally { manager.destroy(); }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void sixOwnedReadsOverlapAndHttpSourceDoesNotQueue() throws Exception {
        var platforms = List.of("boss", "zhilian", "liepin", "job51", "gxrc", "wpin");
        var manager = new PlaywrightManager();
        var coordinator = new PlatformMonitorCoordinator();
        coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity("ALL", 6));
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var handlers = Executors.newVirtualThreadPerTaskExecutor();
        var started = new CountDownLatch(6);
        var finish = new CountDownLatch(1);
        server.setExecutor(handlers);
        server.createContext("/", exchange -> {
            try (exchange) {
                var path = exchange.getRequestURI().getPath();
                if (path.startsWith("/read/")) {
                    started.countDown();
                    try { finish.await(8, TimeUnit.SECONDS); }
                    catch (InterruptedException e) { Thread.currentThread().interrupt(); }
                }
                byte[] buf = path.getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(200, buf.length);
                exchange.getResponseBody().write(buf);
            }
        });
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        Playwright driver = manager.callOnPlaywright(() -> Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1"))));
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var pages = manager.callOnPlaywright(() -> {
                var ctx = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                        .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME")))).newContext();
                ctx.route("**/*", route -> {
                    if (route.request().url().startsWith(origin + "/")) route.resume();
                    else route.abort();
                });
                return platforms.stream().map(key -> {
                    Page page = ctx.newPage();
                    page.navigate(origin);
                    return page;
                }).toList();
            });
            long begin = System.nanoTime();
            var reads = platforms.stream().map(key -> tasks.submit(() -> {
                try (var run = coordinator.tryAcquire(key, READ_ONLY_STEP)) {
                    assertNotNull(run);
                    return BackgroundReads.run(manager, key, () -> false,
                            () -> BackgroundReads.evaluate(pages.get(platforms.indexOf(key)),
                                    "async url => (await fetch(url)).text()", "/read/" + key));
                }
            })).toList();
            try {
                assertTrue(started.await(6, TimeUnit.SECONDS));
                assertEquals(6L, coordinator.getCoordinatorSnapshot().get("browserUsed"));
                assertNull(coordinator.tryAcquire("51job", READ_ONLY_STEP));
                try (var client = java.net.http.HttpClient.newBuilder().proxy(java.net.http.HttpClient.Builder.NO_PROXY).build()) {
                    var data = client.send(java.net.http.HttpRequest.newBuilder(java.net.URI.create(origin + "/soe"))
                            .timeout(java.time.Duration.ofSeconds(3)).build(), java.net.http.HttpResponse.BodyHandlers.ofString());
                    assertEquals("/soe", data.body());
                }
                assertTrue(reads.stream().noneMatch(Future::isDone));
                System.out.printf("six-started-and-http-read-ms=%d%n", (System.nanoTime() - begin) / 1_000_000);
            } finally { finish.countDown(); }
            for (int i = 0; i < reads.size(); i++) assertEquals("/read/" + platforms.get(i), reads.get(i).get(5, TimeUnit.SECONDS));
            assertFalse(coordinator.hasActiveRuns());
        } finally {
            finish.countDown();
            server.stop(0);
            handlers.close();
            try { manager.runOnPlaywright(driver::close); } finally { manager.destroy(); }
        }
    }
}
