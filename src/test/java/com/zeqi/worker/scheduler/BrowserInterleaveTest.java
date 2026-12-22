package com.zeqi.worker.scheduler;

import com.microsoft.playwright.*;
import com.microsoft.playwright.options.WaitUntilState;
import com.sun.net.httpserver.HttpServer;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.manager.ReadOnlyBrowserSteps;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.TimeUnit;

import static com.zeqi.worker.scheduler.PlatformMonitorCoordinator.Operation.READ_ONLY_STEP;
import static org.junit.jupiter.api.Assertions.*;

/** 仅本机回环 HTTP + 独立无头上下文。放行响应之前要求第二页确实读到内容。 */
@EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
class BrowserInterleaveTest {
    private final PlaywrightManager manager = new PlaywrightManager();
    private Playwright driver;
    private Page a;
    private Page b;

    @ParameterizedTest
    @ValueSource(ints = {0, 50})
    void workDuringSlowBodyAndIdleEventDelivery(int slowMo) throws Exception {
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var bodyStarted = new CountDownLatch(1);
        var sendBody = new CountDownLatch(1);
        var bothStarted = new CountDownLatch(2);
        var sendBoth = new CountDownLatch(1);
        var requests = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(requests);
        server.createContext("/pending/", exchange -> {
            try (exchange) {
                byte[] bytes = exchange.getRequestURI().getPath().getBytes(StandardCharsets.UTF_8);
                bothStarted.countDown();
                try {
                    if (!sendBoth.await(10, TimeUnit.SECONDS)) return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.createContext("/", exchange -> {
            try (exchange) {
                boolean slow = exchange.getRequestURI().getPath().equals("/slow");
                String html = "<button onclick=\"this.textContent='已读';fetch('/slow')\">读取</button>";
                byte[] bytes = (slow ? "OK" : html).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html;charset=utf-8");
                exchange.sendResponseHeaders(200, bytes.length);
                if (slow) {
                    exchange.getResponseBody().write(bytes, 0, 1);
                    exchange.getResponseBody().flush();
                    bodyStarted.countDown();
                    try {
                        if (!sendBody.await(10, TimeUnit.SECONDS)) return;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                    exchange.getResponseBody().write(bytes, 1, 1);
                } else {
                    exchange.getResponseBody().write(bytes);
                }
            }
        });
        server.start();
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        var coordinator = new PlatformMonitorCoordinator(2);
        try (var runA = coordinator.tryAcquire("boss", READ_ONLY_STEP);
             var runB = coordinator.tryAcquire("51job", READ_ONLY_STEP);
             var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            assertNotNull(runA);
            assertNotNull(runB);
            assertNull(coordinator.tryAcquire("job51", READ_ONLY_STEP));
            assertNull(coordinator.getActiveBrowserPlatform());
            assertEquals(2L, coordinator.getCoordinatorSnapshot().get("browserUsed"));
            assertFalse(coordinator.tryAcquireBrowserMaintenanceLock());
            assertFalse(coordinator.tryFreezeMaintenance());
            manager.runOnPlaywright(() -> {
                driver = Playwright.create(new Playwright.CreateOptions()
                        .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
                var browser = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                        .setSlowMo(slowMo).setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))));
                var context = browser.newContext();
                context.route("**/*", route -> {
                    if (route.request().url().startsWith(origin + "/")) route.resume();
                    else route.abort();
                });
                a = context.newPage();
                b = context.newPage();
                a.navigate(origin);
                b.navigate(origin);
                b.evaluate("() => document.body.innerHTML='<p>另一页已就绪</p>'");
            });
            var first = new ReadOnlyBrowserSteps(manager, runA, () -> false);
            var second = new ReadOnlyBrowserSteps(manager, runB, () -> false);
            long start = System.nanoTime();
            var response = tasks.submit(() -> first.readAfterAction(a, url -> url.equals(origin + "/slow"),
                    () -> a.locator("button").click(), Duration.ofSeconds(10)));
            long read;
            try {
                assertTrue(bodyStarted.await(5, TimeUnit.SECONDS));
                assertTrue(manager.hasPendingBrowserEvents());
                var other = tasks.submit(() -> second.call(() -> b.locator("p").innerText()));
                assertEquals("另一页已就绪", other.get(3, TimeUnit.SECONDS));
                read = System.nanoTime();
                assertFalse(response.isDone());
            } finally {
                sendBody.countDown();
            }
            // 不再提交其他页面操作，仍应收到在途响应。
            assertEquals("OK", response.get(3, TimeUnit.SECONDS));
            assertFalse(manager.hasPendingBrowserEvents());
            System.out.printf("slowMo=%d B-read-ms=%d A-complete-ms=%d%n", slowMo,
                    (read - start) / 1_000_000, (System.nanoTime() - start) / 1_000_000);
            assertEquals("已读", first.call(() -> a.locator("button").innerText()));
            var left = tasks.submit(() -> first.readAfterAction(a, url -> url.endsWith("/pending/a"),
                    () -> a.evaluate("() => { fetch('/pending/a') }"), Duration.ofSeconds(8)));
            var right = tasks.submit(() -> second.readAfterAction(b, url -> url.endsWith("/pending/b"),
                    () -> b.evaluate("() => { fetch('/pending/b') }"), Duration.ofSeconds(8)));
            try {
                assertTrue(bothStarted.await(4, TimeUnit.SECONDS));
                assertFalse(left.isDone());
                assertFalse(right.isDone());
            } finally {
                sendBoth.countDown();
            }
            assertEquals("/pending/a", left.get(3, TimeUnit.SECONDS));
            assertEquals("/pending/b", right.get(3, TimeUnit.SECONDS));
            assertFalse(manager.hasPendingBrowserEvents());
            for (var state : new WaitUntilState[]{WaitUntilState.COMMIT, WaitUntilState.DOMCONTENTLOADED}) {
                checkSynchronousNavigation(server, origin, tasks, first, second, state);
            }
        } finally {
            sendBody.countDown();
            sendBoth.countDown();
            server.stop(0);
            requests.close();
            try {
                manager.runOnPlaywright(() -> { if (driver != null) driver.close(); });
            } finally {
                manager.destroy();
            }
        }
    }

    // 反向对照：同步导航的首包等待仍会阻塞共享控制线程，不能据此启用生产多页签。
    private void checkSynchronousNavigation(HttpServer server, String origin, ExecutorService tasks,
                                            ReadOnlyBrowserSteps first, ReadOnlyBrowserSteps second,
                                            WaitUntilState state) throws Exception {
        String path = "/" + state;
        var waiting = new CountDownLatch(1);
        var allowHeaders = new CountDownLatch(1);
        server.createContext(path, exchange -> {
            try (exchange) {
                if (!exchange.getRequestURI().getPath().endsWith("/end")) {
                    exchange.getResponseHeaders().set("Location", path + "/end");
                    exchange.sendResponseHeaders(302, -1);
                    return;
                }
                waiting.countDown();
                try {
                    if (!allowHeaders.await(8, TimeUnit.SECONDS)) return;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return;
                }
                byte[] bytes = "<script>setTimeout(()=>document.body.textContent='ready',100)</script>"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        long start = System.nanoTime();
        var navigation = tasks.submit(() -> first.call(() -> a.navigate(origin + path,
                new Page.NavigateOptions().setWaitUntil(state).setTimeout(6000)).status()));
        try {
            assertTrue(waiting.await(4, TimeUnit.SECONDS));
            long queued = System.nanoTime();
            var other = tasks.submit(() -> second.call(() -> b.locator("p").innerText()));
            assertTimeoutPreemptively(Duration.ofSeconds(2), () -> {
                while (manager.getPlaywrightQueueDepth().get() < 2) Thread.sleep(1);
            });
            assertThrows(java.util.concurrent.TimeoutException.class, () -> other.get(100, TimeUnit.MILLISECONDS));
            allowHeaders.countDown();
            assertEquals(200, navigation.get(3, TimeUnit.SECONDS));
            long returned = System.nanoTime();
            assertEquals("另一页已就绪", other.get(3, TimeUnit.SECONDS));
            long read = System.nanoTime();
            assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                while (!"ready".equals(first.call(() -> a.locator("body").textContent()))) Thread.sleep(15);
            });
            System.out.printf("%s nav-ms=%d B-wait-ms=%d ready-ms=%d%n", state, (returned - start) / 1_000_000,
                    (read - queued) / 1_000_000, (System.nanoTime() - start) / 1_000_000);
        } finally {
            allowHeaders.countDown();
        }
    }
}
