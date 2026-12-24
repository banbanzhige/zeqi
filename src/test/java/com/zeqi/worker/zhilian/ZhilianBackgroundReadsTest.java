package com.zeqi.worker.zhilian;

import com.microsoft.playwright.*;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.manager.PlaywrightManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 浏览器控制线程持有 Page/Locator，只有平台线程能入库。全部请求由本地页面代答。 */
class ZhilianBackgroundReadsTest {
    private static ZhiLian collector(Page page, ZhilianService service) {
        var worker = new ZhiLian(service);
        var config = new ZhilianConfig();
        config.setKeywords(List.of("测试"));
        config.setMonitorMaxScan(2);
        config.setMonitorDetailClickLimit(1);
        config.setAutoDeliver(true);
        worker.setConfig(config);
        worker.setPage(page);
        worker.prepare();
        return worker;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("unchecked")
    void stopOrAccountChangeBeforeNavigationDropsLateCallbacks(boolean changeAccount) {
        var manager = new PlaywrightManager();
        var service = mock(ZhilianService.class);
        var stopped = new AtomicBoolean();
        var listener = new AtomicReference<Consumer<Request>>();
        var generations = (Map<String, Long>) ReflectionTestUtils.getField(manager, "sessionGenerations");
        var page = mock(Page.class);
        doAnswer(i -> { listener.set(i.getArgument(0)); return null; }).when(page).onRequestFinished(any());
        doAnswer(i -> {
            if (changeAccount) generations.put("zhilian", 1L);
            else stopped.set(true);
            return null;
        }).when(page).onDOMContentLoaded(any());
        var worker = collector(page, service);
        try {
            var result = manager.callReadOnlyMonitor("zhilian", stopped::get,
                    () -> worker.execute(ZhiLian.ExecutionMode.MONITOR_SCAN, false), ZhiLian.RunSummary::hitLoginExpired);
            assertTrue(result.stoppedByUser());
            assertNotNull(listener.get());
            verify(page).offRequestFinished(listener.get());
            verify(page, never()).evaluate(anyString(), any());
            assertFalse(manager.hasPendingBrowserEvents());
            worker.prepare();
            Request late = mock(Request.class);
            manager.runOnPlaywright(() -> listener.get().accept(late));
            verifyNoInteractions(late);
            verify(service, never()).upsertObservedJob(any(), any(), anyBoolean());
        } finally { manager.destroy(); }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void modernDomScrollAndOfflineImageUseOwnerWhileDatabaseUsesWorker() throws Exception {
        var manager = new PlaywrightManager();
        var owner = manager.callOnPlaywright(Thread::currentThread);
        var service = mock(ZhilianService.class);
        var writes = new ArrayList<String>();
        var scrolls = new AtomicInteger();
        var driver = manager.callOnPlaywright(Playwright::create);
        var context = manager.callOnPlaywright(() -> driver.chromium().launch(new BrowserType.LaunchOptions()
                .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true)).newContext());
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var page = manager.callOnPlaywright(() -> {
                context.route("**/*", route -> {
                    String path = java.net.URI.create(route.request().url()).getPath();
                    if (path.equals("/c/i/search/positions")) {
                        scrolls.incrementAndGet();
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                                .setBody("{\"data\":{\"list\":[{\"number\":\"CC202000002J90000000202\",\"name\":\"岗位二\"}],\"isEndPage\":1}}"));
                    } else if (path.equals("/jobs/")) {
                        route.fulfill(new Route.FulfillOptions().setContentType("text/html;charset=utf-8").setBody("""
                                <!doctype html><div class="job-list-panel"><div class="job-card" data-job-id="CC101000001J90000000101">
                                <div class="job-card__title-main">岗位一</div><div class="job-card__company-name">企业甲</div>
                                </div></div><script>window.scrollTo=()=>{void fetch('/c/i/search/positions')}</script>
                                """));
                    } else if (path.equals("/jobdetail/CC101000001J90000000101.htm")) {
                        route.fulfill(new Route.FulfillOptions().setContentType("text/html;charset=utf-8").setBody("""
                                <!doctype html><div class="summary-planes">
                                <img class="summary-planes__invalid-text" width="30" height="15"
                                src="data:image/gif;base64,R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw=="></div>
                                <div class="describtion-card__detail-content">仍保留原岗位正文</div>
                                """));
                    } else route.abort();
                });
                return owned(Page.class, context.newPage(), owner);
            });
            var worker = collector(page, service);
            var platform = new AtomicReference<Thread>();
            when(service.upsertObservedJob(any(), anyString(), anyBoolean())).thenAnswer(i -> {
                assertSame(platform.get(), Thread.currentThread());
                ZhilianJobDataEntity job = i.getArgument(0);
                writes.add(job.getJobId());
                job.setId((long) writes.size());
                return new ZhilianService.UpsertObservationResult(job, true, false, null);
            });
            when(service.reserveDetailAttempt(anyInt())).thenReturn(true);
            var summary = executor.submit(() -> {
                platform.set(Thread.currentThread());
                return manager.callReadOnlyMonitor("zhilian", () -> false,
                        () -> worker.execute(ZhiLian.ExecutionMode.MONITOR_SCAN, false), ZhiLian.RunSummary::hitLoginExpired);
            }).get(25, TimeUnit.SECONDS);
            assertEquals(2, summary.scannedCount());
            assertEquals(0, summary.deliveredCount());
            assertEquals(List.of("CC101000001J90000000101", "CC202000002J90000000202"), writes);
            assertEquals(1, scrolls.get());
            verify(service).markZhilianJobClosedWithoutTouchingUpdatedAt(1L);
            verify(service, never()).reserveDeliverAttempt(anyLong());
            assertEquals(1, manager.callOnPlaywright(() -> context.pages().size()));
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            try { manager.runOnPlaywright(driver::close); } finally { manager.destroy(); }
        }
    }

    private static <T> T owned(Class<T> type, T current, Thread owner) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{ type }, (proxy, method, args) -> {
            assertSame(owner, Thread.currentThread(), method.getName());
            try {
                Object value = method.invoke(current, args);
                if (value instanceof Locator locator) return owned(Locator.class, locator, owner);
                if (value instanceof BrowserContext ctx) return owned(BrowserContext.class, ctx, owner);
                if (value instanceof Page tab) return owned(Page.class, tab, owner);
                return value;
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }));
    }
}
