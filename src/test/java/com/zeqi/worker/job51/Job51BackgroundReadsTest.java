package com.zeqi.worker.job51;

import com.microsoft.playwright.*;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.service.Job51Service;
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
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class Job51BackgroundReadsTest {
    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void stopOrAccountChangeAfterLocatingSortCancelsBeforeClick(boolean changeAccount) {
        var generation = new AtomicLong();
        var stopped = new AtomicBoolean();
        var manager = new PlaywrightManager() {
            @Override public long sessionGeneration(String platform) { return generation.get(); }
        };
        try {
            Thread owner = manager.callOnPlaywright(Thread::currentThread);
            var database = mock(Job51Service.class);
            var worker = new Job51(database);
            var page = mock(Page.class);
            var sort = mock(Locator.class);
            when(page.url()).thenReturn("https://we.51job.com/pc/search");
            when(page.locator(".ss")).thenAnswer(inv -> {
                assertSame(owner, Thread.currentThread());
                return sort;
            });
            when(sort.first()).thenReturn(sort);
            when(sort.count()).thenReturn(1);
            when(sort.isVisible()).thenAnswer(inv -> {
                assertSame(owner, Thread.currentThread());
                if (changeAccount) generation.incrementAndGet();
                else stopped.set(true);
                return true;
            });
            worker.setPage(page);
            worker.setConfig(new Job51Config());
            assertThrows(CancellationException.class, () -> manager.callReadOnlyMonitor("job51", stopped::get,
                    () -> {
                        ReflectionTestUtils.invokeMethod(worker, "collectSearchResults", "样本",
                                Job51.ExecutionMode.MONITOR_SCAN, false, true);
                        return true;
                    }, ignored -> false));
            verify(sort, never()).click(any());
            verify(sort, never()).click();
            verify(page).offRequest(any());
            verify(page).offRequestFinished(any());
            verifyNoInteractions(database);
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            manager.destroy();
        }
    }

    @Test
    void delayedGetAndUnrelatedPostCannotPopulateTheNextRound() {
        var manager = new PlaywrightManager();
        try {
            var worker = new Job51(mock(Job51Service.class));
            var page = mock(Page.class);
            worker.setPage(page);
            var start = new ArrayList<Consumer<Request>>();
            var finish = new ArrayList<Consumer<Request>>();
            doAnswer(call -> start.add(call.getArgument(0))).when(page).onRequest(any());
            doAnswer(call -> finish.add(call.getArgument(0))).when(page).onRequestFinished(any());
            var old = mock(Request.class);
            var post = mock(Request.class);
            var current = mock(Request.class);
            for (Request request : List.of(old, post, current)) {
                when(request.url()).thenReturn("https://we.51job.com/api/job/search-pc?requestId=sample");
                when(request.resourceType()).thenReturn("fetch");
                when(request.method()).thenReturn(request == post ? "POST" : "GET");
            }
            var response = mock(Response.class);
            when(current.response()).thenReturn(response);
            when(response.url()).thenReturn("https://we.51job.com/api/job/search-pc?requestId=sample");
            when(response.status()).thenReturn(200);
            when(response.headers()).thenReturn(Map.of("content-type", "application/json"));
            when(response.text()).thenReturn("{\"data\":{\"items\":[{\"jobId\":1031}]}}");
            Supplier<Boolean> first = () -> {
                start.getFirst().accept(old);
                return true;
            };
            Supplier<Boolean> second = () -> {
                start.getLast().accept(post);
                finish.getFirst().accept(old);
                finish.getLast().accept(old);
                finish.getLast().accept(post);
                start.getLast().accept(current);
                finish.getLast().accept(current);
                return true;
            };
            for (var action : List.of(first, second)) {
                manager.callReadOnlyMonitor("51job", () -> false, () ->
                        ReflectionTestUtils.<Boolean>invokeMethod(worker, "captureSearchAction", action, 1), ignored -> false);
            }
            verify(old, never()).response();
            verify(post, never()).response();
            verify(current).response();
            verify(page, times(2)).offRequestFinished(any());
            var rows = (List<?>) ReflectionTestUtils.getField(worker, "lastPageApiEntities");
            assertNotNull(rows);
            assertEquals(1, rows.size());
            assertEquals(1031L, ((Job51Entity) rows.getFirst()).getJobId());
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            manager.destroy();
        }
    }

    /** 所有 Playwright 对象递归检查线程。测试页只由本地拦截器提供，不接触账号。 */
    private static <T> T owned(Class<T> type, T target, Thread owner, AtomicBoolean violation) {
        return type.cast(Proxy.newProxyInstance(type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
            if (Thread.currentThread() != owner) {
                violation.set(true);
                throw new AssertionError("工作线程访问 " + type.getSimpleName() + "." + method.getName());
            }
            try {
                Object result = method.invoke(target, args);
                if (result instanceof Page page) return owned(Page.class, page, owner, violation);
                if (result instanceof Locator locator) return owned(Locator.class, locator, owner, violation);
                if (result instanceof BrowserContext ctx) return owned(BrowserContext.class, ctx, owner, violation);
                return result;
            } catch (InvocationTargetException e) {
                throw e.getCause();
            }
        }));
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void realWorkerReadsTwoPagesAndClosesDetailsOnOwnerThenRecognizesLoginRedirect() throws Exception {
        var manager = new PlaywrightManager();
        var owner = manager.callOnPlaywright(Thread::currentThread);
        var violation = new AtomicBoolean();
        Playwright driver = manager.callOnPlaywright(() -> Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1"))));
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var context = manager.callOnPlaywright(() -> {
                var ctx = driver.chromium().launch(new BrowserType.LaunchOptions()
                        .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true)).newContext();
                ctx.route("**/*", route -> {
                    String url = route.request().url();
                    String html;
                    if (url.contains("/pc/search") && url.contains("keyword=logout")) {
                        route.fulfill(new Route.FulfillOptions().setStatus(302)
                                .setHeaders(Map.of("Location", "https://login.51job.com/login.php")));
                        return;
                    } else if (url.startsWith("https://login.51job.com/")) {
                        html = "<form action='/login'>登录</form>";
                    } else if (url.contains("/pc/search")) {
                        html = """
                                <div class="joblist-item"><a class="jname" id="card" sensorsdata='{"jobId":1001}'>样本甲</a></div>
                                <button class="ss" onclick="fetch('/api/job/search-pc?requestId=sorted')">排序</button>
                                <div class="el-pagination"><ul class="el-pager">
                                  <li class="number active" id="one">1</li>
                                  <li class="number" onclick="next(this)">2</li>
                                </ul></div>
                                <script>
                                  function next(el) {
                                    one.classList.remove('active'); el.classList.add('active');
                                    card.textContent='样本乙'; card.setAttribute('sensorsdata', '{"jobId":1002}');
                                    fetch('/api/job/search-pc?requestId=next');
                                  }
                                </script>
                                """;
                    } else if (url.contains("/api/job/search-pc")) {
                        String content = url.endsWith("sorted")
                                ? "{\"data\":{\"items\":[{\"jobId\":1001,\"jobName\":\"接口甲\"}]}}"
                                : "{\"data\":{\"items\":[]}}";
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(content));
                        return;
                    } else if (url.endsWith("/all/1001.html") || url.endsWith("/pc/jobdetail?jobId=1001")) {
                        html = "<div class='job_msg'>独立详情</div>";
                    } else {
                        route.abort();
                        return;
                    }
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody(html));
                });
                return ctx;
            });
            var page = manager.callOnPlaywright(() -> owned(Page.class, context.newPage(), owner, violation));
            var db = mock(Job51Service.class);
            var observed = new ArrayList<String>();
            when(db.upsertObservedJob(any(), anyString(), anyBoolean())).thenAnswer(inv -> {
                assertTrue(Thread.currentThread().isVirtual());
                assertNotSame(owner, Thread.currentThread());
                Job51Entity job = inv.getArgument(0);
                observed.add(job.getJobId() + "-" + job.getJobTitle());
                return new Job51Service.UpsertObservationResult(job, true, false);
            });
            when(db.reserveDetailAttempt(anyInt())).thenReturn(true);
            var config = new Job51Config();
            config.setKeywords(List.of("sample", "logout"));
            config.setMonitorMaxScan(2);
            config.setMonitorDetailClickLimit(1);
            config.setAutoDeliver(true);
            var worker = new Job51(db);
            worker.setPage(page);
            worker.setConfig(config);
            worker.prepare();
            Job51.RunSummary result = tasks.submit(() -> manager.callReadOnlyMonitor("51job", () -> false,
                    () -> worker.execute(Job51.ExecutionMode.MONITOR_SCAN, false), ignored -> false)).get(35, TimeUnit.SECONDS);
            assertEquals(List.of("1001-接口甲", "1002-样本乙"), observed);
            assertFalse(violation.get());
            assertTrue(result.hitLoginExpired());
            assertEquals(0, result.deliveredCount());
            assertEquals(1, result.detailClickedCount());
            verify(db).updateDetailFields(1001L, "独立详情", null, null, null,
                    "https://jobs.51job.com/all/1001.html", null, null, null, null, null, null, null);
            verify(db, never()).reserveDeliverAttempt(anyLong());
            assertEquals(1, manager.callOnPlaywright(() -> context.pages().size()));
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            try { manager.runOnPlaywright(driver::close); } finally { manager.destroy(); }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void realWorkerCapturesDelayed1300msSearchApiResponseBeforeDetach() throws Exception {
        var manager = new PlaywrightManager();
        var owner = manager.callOnPlaywright(Thread::currentThread);
        var violation = new AtomicBoolean();
        Playwright driver = manager.callOnPlaywright(() -> Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1"))));
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var context = manager.callOnPlaywright(() -> {
                var ctx = driver.chromium().launch(new BrowserType.LaunchOptions()
                        .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true)).newContext();
                ctx.route("**/*", route -> {
                    String url = route.request().url();
                    if (url.contains("/pc/search")) {
                        String html = """
                                <div class="joblist-item"><a class="jname" id="card" sensorsdata='{"jobId":2001}'>慢接口运维岗</a></div>
                                <button class="ss" onclick="setTimeout(() => fetch('/api/job/search-pc?requestId=delayed1300'), 1300)">排序</button>
                                """;
                        route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody(html));
                    } else if (url.contains("/api/job/search-pc")) {
                        String json = """
                                {"status":"1","resultbody":{"job":{"items":[{
                                  "jobId":"2001",
                                  "jobName":"慢接口运维岗",
                                  "jobHref":"//jobs.51job.com/chengdu/2001.html",
                                  "provideSalaryString":"8-12K",
                                  "jobAreaString":"成都-高新区",
                                  "fullCompanyName":"慢响应科技",
                                  "jobDescribe":"负责Linux服务器运维与自动化巡检"
                                }]}}}
                                """;
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json").setBody(json));
                    } else {
                        route.abort();
                    }
                });
                return ctx;
            });
            var page = manager.callOnPlaywright(() -> owned(Page.class, context.newPage(), owner, violation));
            var db = mock(Job51Service.class);
            var captured = new ArrayList<Job51Entity>();
            when(db.upsertObservedJob(any(), anyString(), anyBoolean())).thenAnswer(inv -> {
                Job51Entity job = inv.getArgument(0);
                captured.add(job);
                return new Job51Service.UpsertObservationResult(job, true, false);
            });
            var config = new Job51Config();
            config.setKeywords(List.of("ops"));
            config.setMonitorMaxScan(1);
            config.setMonitorDetailClickLimit(0);
            var worker = new Job51(db);
            worker.setPage(page);
            worker.setConfig(config);
            worker.prepare();
            tasks.submit(() -> manager.callReadOnlyMonitor("51job", () -> false,
                    () -> worker.execute(Job51.ExecutionMode.MONITOR_SCAN, false), ignored -> false)).get(30, TimeUnit.SECONDS);

            assertFalse(violation.get());
            assertEquals(1, captured.size());
            Job51Entity job = captured.getFirst();
            assertEquals(2001L, job.getJobId());
            assertEquals("8-12K", job.getJobSalaryText(), "1300ms 迟到的搜索接口响应必须在解绑监听前被捕获");
            assertEquals("负责Linux服务器运维与自动化巡检", job.getJobDescription());
            assertEquals("https://jobs.51job.com/chengdu/2001.html", job.getJobLink());
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            try { manager.runOnPlaywright(driver::close); } finally { manager.destroy(); }
        }
    }
}
