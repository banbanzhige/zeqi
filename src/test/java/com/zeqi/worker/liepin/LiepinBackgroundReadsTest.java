package com.zeqi.worker.liepin;

import com.microsoft.playwright.*;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.service.LiepinService;
import com.zeqi.worker.manager.BackgroundReads;
import com.zeqi.worker.manager.PlaywrightManager;
import org.junit.jupiter.api.AfterEach;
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
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LiepinBackgroundReadsTest {
    private final PlaywrightManager manager = new PlaywrightManager();
    private final Thread owner = manager.callOnPlaywright(Thread::currentThread);

    @AfterEach
    void shutdown() {
        manager.destroy();
    }

    /** 连临时详情页、派生 Locator 和关闭操作都只允许在实际控制线程触达。 */
    private <T> T checked(Class<T> type, T target) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            assertSame(owner, Thread.currentThread(), method.getName());
            try {
                Object value = method.invoke(target, args);
                if (value instanceof Locator locator) return checked(Locator.class, locator);
                if (value instanceof BrowserContext context) return checked(BrowserContext.class, context);
                if (value instanceof Page page) return checked(Page.class, page);
                return value;
            } catch (InvocationTargetException ex) {
                throw ex.getCause();
            }
        }));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void expectationTwoPagesAndDetailUseOwnedCommandsAndWorkerSideWrites() throws Exception {
        Playwright driver = manager.callOnPlaywright(() -> Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1"))));
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var context = manager.callOnPlaywright(() -> {
                var browser = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                        .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))));
                var ctx = browser.newContext(new Browser.NewContextOptions().setOffline(true));
                ctx.route("**/*", route -> {
                    String url = route.request().url();
                    String html;
                    if (url.contains("/zhaopin/")) {
                        html = """
                            <div class="jobCardPcContainer" data-tlg-scm="jobId=710001" id="card">
                              <a href="/job/710001.shtml">首屏</a>
                            </div>
                            <div class="search-job-detail-card" data-status="ready" data-job-id="810003">职位已下线</div>
                            <div class="list-pagination-box"><ul><li>1</li><li>2</li>
                            <li class="ant-pagination-next"><button class="ant-pagination-item-link" onclick="turn()">下一页</button></li></ul></div>
                            <script>
                              function load(id) { fetch('/com.liepin.searchfront4c.pc-search-job?id=' + id); }
                              function turn() {
                                card.setAttribute('data-tlg-scm', 'jobId=710002');
                                card.innerHTML='<a href="/job/710002.shtml">次页</a>';
                                load(710002);
                              }
                              load(710001);
                            </script>
                            """;
                    } else if (url.contains("pc-search-job?id=")) {
                        String id = url.endsWith("710002") ? "710002" : "710001";
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json;charset=utf-8")
                                .setBody("""
                                    {"data":{"jobCardList":[{"job":{"jobId":%s,"title":"接口%s","link":"/job/%s.shtml"}}]}}
                                    """.formatted(id, id, id)));
                        return;
                    } else if (url.contains("/job/710001.shtml")) {
                        html = "<div class='job-description'>负责展馆日常客户接待和会议安排以及材料准备</div>";
                    } else {
                        route.abort();
                        return;
                    }
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html;charset=utf-8").setBody(html));
                });
                return ctx;
            });
            var worker = new Liepin();
            worker.setPage(manager.callOnPlaywright(() -> checked(Page.class, context.newPage())));
            var settings = new LiepinConfig();
            settings.setAutoDeliver(true);
            settings.setEnableExpectFeed(true);
            settings.setEnableKeywordSearch(false);
            settings.setMonitorMaxScan(2);
            settings.setMonitorDetailClickLimit(1);
            var expectation = new PlatformExpectationBindingEntity();
            expectation.setPositionName("接待");
            expectation.setExpectId("sample");
            worker.setActiveExpectations(List.of(expectation));
            worker.setConfig(settings);
            var db = mock(LiepinService.class);
            List<String> titles = new ArrayList<>();
            when(db.upsertObservedJob(any(), eq("接待"), anyBoolean())).thenAnswer(call -> {
                assertTrue(Thread.currentThread().isVirtual());
                assertNotSame(owner, Thread.currentThread());
                LiepinEntity job = call.getArgument(0);
                assertEquals("sample", job.getSourceExpectId());
                titles.add(job.getJobTitle());
                return new LiepinService.UpsertObservationResult(job, true, false);
            });
            when(db.reserveDetailAttempt(anyInt())).thenReturn(true);
            doAnswer(call -> {
                assertTrue(Thread.currentThread().isVirtual());
                return null;
            }).when(db).updateDetailFields(eq(710001L), contains("客户接待"), any(), any(), any());
            worker.setLiepinService(db);
            worker.prepare();
            var summary = tasks.submit(() -> manager.callReadOnlyMonitor("liepin", () -> false,
                    () -> worker.execute(Liepin.ExecutionMode.MONITOR_SCAN, false), Liepin.RunSummary::hitLoginExpired))
                    .get(30, TimeUnit.SECONDS);
            assertEquals(List.of("接口710001", "接口710002"), titles);
            assertEquals(2, summary.scannedCount());
            assertEquals(0, summary.deliveredCount());
            verify(db).updateDetailFields(eq(710001L), contains("客户接待"), any(), any(), any());
            verify(db, never()).markLiepinJobClosedWithoutTouchingUpdatedAt(anyLong());
            verify(db, never()).markDelivered(anyLong());
            assertEquals(1, manager.callOnPlaywright(() -> context.pages().size()).intValue());
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            manager.runOnPlaywright(driver::close);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    @SuppressWarnings("unchecked")
    void stopOrSessionSwitchDuringNextButtonLookupPreventsClick(boolean switched) {
        var stopped = new AtomicBoolean();
        var generations = (Map<String, Long>) ReflectionTestUtils.getField(manager, "sessionGenerations");
        var worker = new Liepin();
        Page page = mock(Page.class);
        Locator next = mock(Locator.class);
        Locator button = mock(Locator.class);
        when(page.locator(Locators.PAGINATION_BOX)).thenReturn(next);
        when(next.locator(Locators.NEXT_PAGE)).thenReturn(next);
        when(next.first()).thenReturn(next);
        when(next.count()).thenReturn(1);
        when(next.locator("button.ant-pagination-item-link")).thenReturn(button);
        when(button.first()).thenReturn(button);
        when(button.count()).thenAnswer(call -> {
            assertSame(owner, Thread.currentThread());
            if (switched) generations.put("liepin", 1L);
            else stopped.set(true);
            return 1;
        });
        worker.setPage(checked(Page.class, page));
        assertThrows(CancellationException.class, () -> manager.callReadOnlyMonitor("liepin", stopped::get, () -> {
            Runnable guard = BackgroundReads.guard();
            return BackgroundReads.clickText(page, () ->
                    ReflectionTestUtils.invokeMethod(worker, "clickNextPageIfAvailable", guard),
                    url -> true, (url, text) -> fail("旧请求不得消费响应"), 100);
        }, ignored -> false));
        verify(button, never()).click(any());
        verify(page).offRequestFinished(any());
        assertFalse(manager.hasPendingBrowserEvents());
    }

    @Test
    void lateResponseAndOldClickAreRejectedEvenWhenAccountDidNotChange() {
        var page = mock(Page.class);
        var request = mock(Request.class);
        when(request.resourceType()).thenReturn("fetch");
        when(request.url()).thenReturn("https://www.liepin.com/com.liepin.searchfront4c.pc-search-job");
        var starts = new ArrayList<Consumer<Request>>();
        var finishes = new ArrayList<Consumer<Request>>();
        doAnswer(call -> starts.add(call.getArgument(0))).when(page).onRequest(any());
        doAnswer(call -> finishes.add(call.getArgument(0))).when(page).onRequestFinished(any());
        Runnable old = manager.callReadOnlyMonitor("liepin", () -> false, () -> {
            var guard = BackgroundReads.guard();
            assertTrue(BackgroundReads.clickText(page, () -> {
                starts.getFirst().accept(request);
                return true;
            }, url -> true, (url, text) -> fail("在途请求尚未完成"), 1));
            return guard;
        }, ignored -> false);
        boolean nextRan = manager.callReadOnlyMonitor("liepin", () -> false, () ->
                BackgroundReads.clickText(page, () -> {
                    assertThrows(CancellationException.class, old::run);
                    finishes.getFirst().accept(request);
                    finishes.getLast().accept(request);
                    return true;
                }, url -> true, (url, text) -> fail("迟到的响应不能污染下一页"), 1), ignored -> false);
        assertTrue(nextRan);
        verify(request, never()).response();
        verify(page, times(2)).offRequestFinished(any());
        assertFalse(manager.hasPendingBrowserEvents());
    }
}
