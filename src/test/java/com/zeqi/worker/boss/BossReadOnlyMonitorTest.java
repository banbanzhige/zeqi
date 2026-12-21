package com.zeqi.worker.boss;

import com.microsoft.playwright.*;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.manager.ReadOnlyBrowserSteps;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 路由全拦截，实际执行 Boss 的关键词循环、卡片点击、详情解析与模拟入库。 */
@EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
class BossReadOnlyMonitorTest {
    private static final String LIST = """
            <ul class="rec-job-list"><li class="job-card-box" style="padding:40px"
              onclick="fetch('/wapi/zpgeek/job/detail.json')">
              <a href="/job_detail/fixture.html" onclick="event.preventDefault()">岗位</a>
            </li></ul>
            <script>fetch('/wapi/zpgeek/search/joblist.json')</script>
            """;
    private static final String DETAIL = """
            {"code":0,"zpData":{"jobInfo":{"encryptId":"fixture","jobName":"样本岗位","postDescription":"样本职责"}}}
            """;

    private final PlaywrightManager manager = new PlaywrightManager();
    private final AtomicInteger detailCalls = new AtomicInteger();
    private final AtomicInteger listeners = new AtomicInteger();
    private final AtomicReference<String> violation = new AtomicReference<>();
    private Playwright driver;

    private Page fixture(boolean expired) {
        Thread owner = Thread.currentThread();
        driver = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
        var browser = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))));
        var page = browser.newPage();
        page.route("**/*", route -> {
            String url = route.request().url();
            if (url.contains("/web/geek/jobs")) {
                route.fulfill(new Route.FulfillOptions().setBody(LIST).setContentType("text/html;charset=utf-8"));
            } else if (url.endsWith("/job/detail.json")) {
                detailCalls.incrementAndGet();
                route.fulfill(new Route.FulfillOptions().setBody(DETAIL).setContentType("application/json"));
            } else if (url.endsWith("/search/joblist.json")) {
                String body = expired ? "{\"code\":7,\"message\":\"请先登录\"}" : "{\"code\":0,\"zpData\":{\"jobList\":[]}}";
                route.fulfill(new Route.FulfillOptions().setBody(body).setContentType("application/json"));
            } else {
                route.abort();
            }
        });
        return (Page) Proxy.newProxyInstance(Page.class.getClassLoader(), new Class<?>[]{Page.class},
                (proxy, method, args) -> {
                    if (Thread.currentThread() != owner) violation.compareAndSet(null, method.getName());
                    if (method.getName().startsWith("on")) listeners.incrementAndGet();
                    if (method.getName().startsWith("off")) listeners.decrementAndGet();
                    try {
                        return method.invoke(page, args);
                    } catch (InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    @ParameterizedTest
    @CsvSource({"MONITOR_SCAN,false", "MONITOR_SCAN,true", "FULL_DELIVERY,false"})
    void keywordScanOwnsThePageAndOnlyWritesAfterValidDetail(Boss.ExecutionMode mode, boolean expired) throws Exception {
        var coordinator = new PlatformMonitorCoordinator();
        try (var run = coordinator.tryAcquire("boss", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var page = manager.callOnPlaywright(() -> fixture(expired));
            var data = mock(BossService.class);
            when(data.reserveDetailAttempt(any(), anyInt())).thenAnswer(call -> {
                if (!Thread.currentThread().isVirtual()) violation.set("reserveDetailAttempt");
                return true;
            });
            when(data.insertBossJob(any())).thenAnswer(call -> {
                if (!Thread.currentThread().isVirtual()) violation.set("insertBossJob");
                BossJobDataEntity row = call.getArgument(0);
                row.setId(41L);
                return true;
            });
            var boss = new Boss(data, null, null);
            var config = new BossConfig();
            config.setKeywords(List.of("测试"));
            config.setAutoGreet(false);
            config.setMonitorMaxScan(1);
            config.setFullMaxScan(1);
            config.setWaitTime("1");
            boss.setPage(page);
            boss.setConfig(config);
            boss.setExecutionMode(mode);
            boss.setProgressCallback((message, current, total) -> {});
            boss.setDailyDetailClickLimit(5);
            boss.setPerRunDetailClickLimit(1);
            var steps = new ReadOnlyBrowserSteps(manager, run, () -> false);
            var result = tasks.submit(() -> boss.executeReadOnlyMonitor(new AtomicInteger(), steps))
                    .get(20, TimeUnit.SECONDS);
            assertNull(violation.get());
            assertEquals(0, listeners.get());
            assertFalse(manager.hasPendingBrowserEvents());
            assertEquals(expired, result.hitLoginExpired());
            assertEquals(0, result.deliveredCount());
            assertEquals(expired ? List.of() : List.of(41L), result.newJobIds());
            assertEquals(expired ? 0 : 1, detailCalls.get());
            verify(data, times(expired ? 0 : 1)).reserveDetailAttempt(any(), anyInt());
            verify(data, times(expired ? 0 : 1)).insertBossJob(any());
        } finally {
            try {
                manager.runOnPlaywright(() -> { if (driver != null) driver.close(); });
            } finally {
                manager.destroy();
            }
        }
    }
}
