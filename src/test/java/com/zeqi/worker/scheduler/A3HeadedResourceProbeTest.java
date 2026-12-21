package com.zeqi.worker.scheduler;

import com.google.gson.JsonObject;
import com.microsoft.playwright.*;
import com.sun.net.httpserver.HttpServer;
import com.zeqi.application.controller.ControlledBrowserGuideController;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.worker.manager.BackgroundReads;
import com.zeqi.worker.manager.BrowserLauncherResolver;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.service.ManualBatchDeliverService;
import com.zeqi.worker.service.PlatformDeliveryExecutor;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.util.ReflectionTestUtils;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Collectors;

import static com.zeqi.worker.scheduler.PlatformMonitorCoordinator.Operation.READ_ONLY_STEP;
import static org.junit.jupiter.api.Assertions.*;

/** 仅在 Windows 显式启用。每档使用相同的六个本地任务，不访问真实账号。 */
@EnabledIfEnvironmentVariable(named = "ZEQI_A3_HEADED", matches = "true")
class A3HeadedResourceProbeTest {
    private static final List<String> PLATFORMS = List.of("boss", "zhilian", "liepin", "job51", "wpin", "gxrc");
    private static final String FETCH = "async url => (await fetch(url,{cache:'no-store'})).text()";
    private final PlaywrightManager manager = new PlaywrightManager();
    private final PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();
    private final Map<String, Long> starts = new ConcurrentHashMap<>();
    private final Map<String, Long> ends = new ConcurrentHashMap<>();
    private final AtomicInteger guides = new AtomicInteger();
    private final AtomicInteger inFlight = new AtomicInteger();
    private final AtomicInteger peak = new AtomicInteger();
    private String origin;
    private BrowserContext context;
    private Page guide;
    private int windowId;

    @Test
    void headedCapacityAndWindowStatesProduceLocalEvidence(@TempDir Path dir) throws Exception {
        assertTrue(System.getProperty("os.name").startsWith("Windows"));
        var exe = Path.of(Objects.requireNonNull(System.getenv("BOSS_TEST_CHROME"))).toRealPath();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        origin = "http://127.0.0.1:" + server.getAddress().getPort();
        var handlers = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(handlers);
        serve(server);
        server.start();
        try (var os = new HeadedWindowsObserver()) {
            var previous = ProcessHandle.current().descendants().map(ProcessHandle::pid).collect(Collectors.toSet());
            long coldStart = System.nanoTime();
            manager.runOnPlaywright(() -> launch(exe, dir));
            long coldMillis = elapsed(coldStart);
            var children = ProcessHandle.current().descendants().filter(p -> !previous.contains(p.pid()))
                    .filter(p -> p.info().command().map(cmd -> Path.of(cmd).equals(exe)).orElse(false)).toList();
            var roots = children.stream()
                    .filter(p -> p.info().commandLine().map(cl -> !cl.contains("--type=")).orElse(true))
                    .toList();
            if (roots.size() > 1) {
                roots = roots.stream().filter(p -> !children.contains(p.parent().orElse(null))).toList();
            }
            assertEquals(1, roots.size(), "必须能唯一识别测试进程树中的 Chromium 主进程");
            os.bind(roots.getFirst(), exe, previous);
            boolean focusedOnLaunch = manager.callOnPlaywright(() -> Boolean.TRUE.equals(guide.evaluate("() => document.hasFocus()")));
            String coldState = windowState();
            System.out.printf("A3_COLD launchMs=%d windowState=%s focusedOnLaunch=%s processors=%d%n",
                    coldMillis, coldState, focusedOnLaunch, Runtime.getRuntime().availableProcessors());
            assertGuide();
            for (int limit : List.of(1, 2, 3, 6)) capacity(limit, os);
            states(os);
            deliveryAndExitFairness();
            assertGuide();
        } finally {
            try { manager.destroy(); }
            finally { server.stop(0); handlers.close(); }
        }
    }

    private void serve(HttpServer server) {
        var req = new MockHttpServletRequest();
        req.setServerName("127.0.0.1");
        req.setRemoteAddr("127.0.0.1");
        var html = new ControlledBrowserGuideController().controlledBrowserGuide(req);
        assertTrue(html.getStatusCode().is2xxSuccessful());
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                String body = "<!doctype html><title>ZeQi local reader</title><main>sample</main>";
                if (path.equals(ControlledBrowserGuideController.GUIDE_PATH)) {
                    guides.incrementAndGet();
                    body = html.getBody();
                } else if (path.startsWith("/read/")) {
                    if (starts.putIfAbsent(path, System.nanoTime()) != null) {
                        exchange.sendResponseHeaders(409, -1);
                        return;
                    }
                    peak.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    try {
                        // 故意保留独立的在途窗口。没有栅栏强迫请求重叠。
                        Thread.sleep(1100);
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        return;
                    } finally {
                        ends.put(path, System.nanoTime());
                        inFlight.decrementAndGet();
                    }
                    body = path;
                }
                byte[] bytes = Objects.requireNonNull(body).getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                exchange.getResponseHeaders().set("Cache-Control", "no-store");
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
    }

    private void launch(Path exe, Path dir) {
        var candidate = new BrowserLauncherResolver.ResolvedBrowser(
                BrowserLauncherResolver.BrowserSource.BUNDLED_CHROME, exe);
        List<String> args = ReflectionTestUtils.invokeMethod(PlaywrightManager.class,
                "buildBrowserLaunchArgs", BrowserLauncherResolver.BrowserProxyMode.DIRECT, false);
        ReflectionTestUtils.invokeMethod(manager, "prepareControlledBrowserProfileVisualIdentity", dir);
        context = ReflectionTestUtils.invokeMethod(manager, "openPersistentContextCandidate", candidate, dir, args);
        ReflectionTestUtils.setField(manager, "context", context);
        ReflectionTestUtils.invokeMethod(manager, "setLocalGuideUrlOverrideForTest",
                origin + ControlledBrowserGuideController.GUIDE_PATH);
        ReflectionTestUtils.invokeMethod(manager, "openOrReuseControlledGuideTabOnPlaywrightThread", context, context.pages());
        guide = context.pages().getFirst();
        windowId = window(guide);
        guide.evaluate("() => { window.lost=0; document.addEventListener('visibilitychange',()=>{if(document.hidden) window.lost++}) }");
    }

    private int window(Page page) {
        var session = context.newCDPSession(page);
        try { return session.send("Browser.getWindowForTarget").get("windowId").getAsInt(); }
        finally { session.detach(); }
    }

    private void assertGuide() {
        manager.runOnPlaywright(() -> {
            assertEquals(List.of(guide), context.pages(), "临时标签页未全部回收");
            assertFalse(guide.isClosed());
            assertEquals(origin + ControlledBrowserGuideController.GUIDE_PATH, guide.url());
            assertEquals(ControlledBrowserGuideController.GUIDE_TITLE, guide.title());
            assertEquals(1, guides.get(), "提醒页被重新加载");
            assertEquals(windowId, window(guide));
        });
        assertFalse(manager.hasPendingBrowserEvents());
        assertFalse(coordinator.hasActiveRuns());
    }

    private void capacity(int limit, HeadedWindowsObserver os) throws Exception {
        String mode = limit == 6 ? "ALL" : String.valueOf(limit);
        coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity(limit == 6 ? "ALL" : "CUSTOM", limit));
        starts.clear();
        ends.clear();
        peak.set(0);
        var opened = new AtomicInteger();
        var first = new java.util.concurrent.atomic.AtomicLong(Long.MAX_VALUE);
        long start = System.nanoTime();
        var stats = os.measure(() -> {
            try (var jobs = Executors.newVirtualThreadPerTaskExecutor()) {
                var tasks = PLATFORMS.stream().map(platform -> jobs.submit(() -> {
                    try (var run = coordinator.awaitScan(platform, READ_ONLY_STEP, () -> false, Duration.ofSeconds(50))) {
                        assertNotNull(run, platform);
                        assertTrue(run.sharedRead());
                        manager.callReadOnlyMonitor(platform, () -> !run.ownsBrowser(), () -> {
                            Page page = open(platform);
                            opened.incrementAndGet();
                            try {
                                load(page, platform);
                                fetch(page, mode + "/" + platform);
                                first.accumulateAndGet(elapsed(start), Math::min);
                            } finally { BackgroundReads.close(page); }
                            return true;
                        }, value -> false);
                        run.releaseBrowser();
                    }
                })).toList();
                for (var task : tasks) task.get(60, TimeUnit.SECONDS);
            } catch (Exception ex) { throw new IllegalStateException(ex); }
        });
        long duration = elapsed(start);
        assertGuide();
        int lost = manager.callOnPlaywright(() -> ((Number) guide.evaluate("() => window.lost")).intValue());
        assertEquals(PLATFORMS.size(), opened.get());
        assertEquals(PLATFORMS.size(), starts.size());
        assertEquals(starts.keySet(), ends.keySet());
        long overlap = overlapMillis();
        System.out.printf(Locale.ROOT,
                "A3_HEADED capacity=%s jobs=%d peakRequests=%d overlapAtPeakMs=%d firstMs=%d roundMs=%d idleMiB=%.1f peakMiB=%.1f deltaMiB=%.1f cpuMs=%d cpuPct=%.2f samples=%d tabsReclaimed=%d guideLoads=%d guideHidden=%d%n",
                mode, starts.size(), peak.get(), overlap, first.get(), duration, stats.idleMiB(), stats.peakMiB(),
                stats.peakMiB()-stats.idleMiB(), stats.cpuMillis(), stats.cpuPercent(), stats.samples(),
                opened.get(), guides.get(), lost);
        assertEquals(0, lost, "后台工作页抢走提醒页的活动标签");
        assertTrue(stats.peakMiB() > 0 && stats.samples() > 1);
        assertTrue(peak.get() <= limit);
        assertTrue(limit == 1 ? peak.get() == 1 : peak.get() >= 2 && overlap > 0, "多页未实际重叠");
    }

    private long overlapMillis() {
        var events = new TreeMap<Long, Integer>();
        starts.values().forEach(time -> events.merge(time, 1, Integer::sum));
        ends.values().forEach(time -> events.merge(time, -1, Integer::sum));
        int active = 0;
        long last = 0, overlap = 0;
        for (var event : events.entrySet()) {
            if (active == peak.get()) overlap += event.getKey()-last;
            active += event.getValue();
            last = event.getKey();
        }
        return TimeUnit.NANOSECONDS.toMillis(overlap);
    }

    private Page open(String platform) {
        return BackgroundReads.read(() -> {
            var page = manager.openBackgroundReadOnlySubTab(platform, "本地有头测试页");
            assertNotNull(page);
            assertEquals(windowId, window(page), "工作页必须位于受控主窗口");
            return page;
        });
    }

    private void load(Page page, String platform) {
        assertEquals(200, BackgroundReads.navigate(page, origin + "/work/" + platform, 10));
    }

    private static long elapsed(long start) {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
    }

    private void fetch(Page page, String key) {
        String url = "/read/" + key;
        assertEquals(url, BackgroundReads.evaluate(page, FETCH, url), "响应串页或超时");
    }

    private void states(HeadedWindowsObserver os) throws Exception {
        try (var run = coordinator.tryAcquire("boss", READ_ONLY_STEP)) {
            assertNotNull(run);
            manager.callReadOnlyMonitor("boss", () -> !run.ownsBrowser(), () -> {
                var page = open("boss");
                try {
                    load(page, "states");
                    // 后台工作页打开并导航后，提醒页仍保持活动可见（且未触发过 visibilitychange 隐藏）。
                    assertTrue(visible(guide), "后台工作页不得遮盖提醒页");
                    assertEquals(0, guideHiddenCount(), "打开并导航后台工作页时提醒页不得退居后台");
                    state(page, "BACKGROUND", "normal");
                    assertEquals(0, guideHiddenCount(), "后台工作页执行只读请求期间提醒页不得退居后台");
                    // 模拟用户主动切到工作页，随后验证原生遮挡与 CDP OS 级最小化。
                    BackgroundReads.read(() -> { page.bringToFront(); return true; });
                    BackgroundReads.pause(page, 120);
                    assertTrue(visible(page), "切至前景后工作页应可见");
                    state(page, "CURRENT", "normal");
                    JsonObject bounds = windowBounds();
                    String coverStatus;
                    try {
                        coverStatus = os.cover(bounds.get("left").getAsInt(), bounds.get("top").getAsInt(),
                                bounds.get("width").getAsInt(), bounds.get("height").getAsInt());
                    } catch (Exception ex) { throw new IllegalStateException(ex); }
                    assertEquals("COVERED", coverStatus);
                    try { state(page, "COVERED", "normal"); }
                    finally {
                        try { os.uncover(); } catch (Exception ex) { throw new IllegalStateException(ex); }
                    }
                    setWindowState("minimized");
                    BackgroundReads.pause(page, 350);
                    try { state(page, "MINIMIZED", "minimized"); }
                    finally {
                        setWindowState("normal");
                        BackgroundReads.pause(page, 350);
                        assertNotEquals("minimized", windowState());
                    }
                    BackgroundReads.read(() -> { guide.bringToFront(); return true; });
                    freezeAndResume(page);
                } finally { BackgroundReads.close(page); }
                return true;
            }, value -> false);
            run.releaseBrowser();
        }
    }

    private void state(Page page, String label, String expectedWindowState) {
        String before = windowState();
        boolean visBefore = visible(page);
        long start = System.nanoTime();
        fetch(page, label);
        long elapsed = elapsed(start);
        String after = windowState();
        boolean visAfter = visible(page);
        assertEquals(expectedWindowState, before, label + " 请求前窗口状态不符");
        assertEquals(expectedWindowState, after, label + " 请求后窗口状态不符");
        System.out.printf("A3_STATE state=%s before=%s after=%s visible=%s->%s elapsedMs=%d guideLoads=%d%n",
                label, before, after, visBefore, visAfter, elapsed, guides.get());
    }

    private int guideHiddenCount() {
        return manager.callOnPlaywright(() -> ((Number) guide.evaluate("() => window.lost")).intValue());
    }

    private JsonObject windowBounds() {
        return manager.callOnPlaywright(() -> {
            var session = context.newCDPSession(guide);
            try {
                var params = new JsonObject();
                params.addProperty("windowId", windowId);
                return session.send("Browser.getWindowBounds", params).getAsJsonObject("bounds");
            } finally { session.detach(); }
        });
    }

    private String windowState() {
        return windowBounds().get("windowState").getAsString();
    }

    private void setWindowState(String state) {
        manager.callOnPlaywright(() -> {
            var session = context.newCDPSession(guide);
            try {
                var bounds = new JsonObject();
                bounds.addProperty("windowState", state);
                var params = new JsonObject();
                params.addProperty("windowId", windowId);
                params.add("bounds", bounds);
                session.send("Browser.setWindowBounds", params);
                return true;
            } finally { session.detach(); }
        });
    }

    private boolean visible(Page page) {
        return BackgroundReads.read(() -> Boolean.TRUE.equals(page.evaluate("() => !document.hidden")));
    }

    private void freezeAndResume(Page page) {
        var cdp = BackgroundReads.read(() -> {
            page.evaluate("() => { window.events=[]; for(const k of ['freeze','resume']) document.addEventListener(k,()=>window.events.push(k)) }");
            return context.newCDPSession(page);
        });
        try {
            lifecycle(cdp, "frozen");
            BackgroundReads.pause(page, 450);
            lifecycle(cdp, "active");
            long start = System.nanoTime();
            fetch(page, "resumed");
            Object events = BackgroundReads.read(() -> page.evaluate("() => window.events"));
            assertNotNull(events);
            System.out.printf("A3_RESUME frozenMs=450 readMs=%d lifecycleEvents=%s%n", elapsed(start), events);
        } finally { BackgroundReads.read(() -> { cdp.detach(); return true; }); }
    }

    private void lifecycle(CDPSession cdp, String name) {
        var params = new JsonObject();
        params.addProperty("state", name);
        BackgroundReads.read(() -> cdp.send("Page.setWebLifecycleState", params));
    }

    private void deliveryAndExitFairness() throws Exception {
        coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity("CUSTOM", 2));
        var delivered = new AtomicInteger();
        var adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn("zhilian");
        when(adapter.capabilities()).thenReturn(PlatformCapabilities.builder()
                .platform("zhilian").displayName("智联招聘").supportsSingleDeliver(true)
                .deliveryMode(PlatformCapabilities.DELIVERY_ONE_CLICK_APPLY).build());
        when(adapter.getJobById(1L)).thenReturn(CanonicalJob.builder()
                .platform("zhilian").id(1L).jobKey("zl-headed-1").jobName("有头公平样本")
                .companyName("本地样本").deliveryStatus("未投递").build());
        var executor = new PlatformDeliveryExecutor() {
            @Override public String platformKey() { return "zhilian"; }
            @Override public int timeoutSeconds() { return 10; }
            @Override public Integer configuredLimit() { return 10; }
            @Override public Map<String, Object> deliver(ManualBatchDeliverService.BatchDeliverItemRequest item,
                                                         java.util.function.BooleanSupplier cancelled) {
                delivered.incrementAndGet();
                return Map.of("success", true);
            }
        };
        var deliveries = new ManualBatchDeliverService(
                List.of(executor), new PlatformJobAdapterRegistry(List.of(adapter)), mock(ApplicationTrackerService.class));
        ReflectionTestUtils.setField(deliveries, "coordinator", coordinator);
        try {
            try (var boss = coordinator.tryAcquire("boss", READ_ONLY_STEP)) {
                assertNotNull(boss);
                manager.callReadOnlyMonitor("boss", () -> !boss.ownsBrowser(), () -> {
                    var page = open("boss");
                    try {
                        load(page, "fairness");
                        var req = new ManualBatchDeliverService.BatchDeliverItemRequest(
                                1L, "有头公平样本", "本地样本", "15K", null, false, false, null, null, null);
                        deliveries.enqueue("zhilian", "headed-wait", req, true);
                        assertNull(coordinator.tryAcquire("liepin", READ_ONLY_STEP), "已确认等待的投递不得被后续巡检插队");
                        assertEquals(ManualBatchDeliverService.ExitResult.BUSY, deliveries.desktopExit("headed-exit", "prepare"));
                        assertEquals(0, delivered.get());
                        assertEquals(ManualBatchDeliverService.ExitResult.READY, deliveries.desktopExit("headed-exit", "cancel"));
                        fetch(page, "fairness");
                    } finally { BackgroundReads.close(page); }
                    return true;
                }, value -> false);
                boss.releaseBrowser();
            }
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
            while (deliveries.getStatus("zhilian").successCount() < 1 && System.nanoTime() < deadline) Thread.sleep(25);
            assertEquals(1, deliveries.getStatus("zhilian").successCount(), "巡检归还浏览器后已确认等待的单投必须立刻成交");
            assertEquals(1, delivered.get());
            System.out.printf("A3_HEADED_FAIRNESS scanVsDelivery=PASS exitPrepareAndCancel=PASS guideLoads=%d%n", guides.get());
        } finally {
            deliveries.shutdown();
            coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity("AUTO", 1));
        }
    }
}
