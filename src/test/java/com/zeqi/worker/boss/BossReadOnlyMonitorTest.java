package com.zeqi.worker.boss;

import com.microsoft.playwright.*;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.manager.ReadOnlyBrowserSteps;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import org.junit.jupiter.api.Test;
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

    @org.junit.jupiter.api.Test
    void expectationFeedAndLatestSortRunInterleavedWithoutOffThreadCallsOrStaleLeak() throws Exception {
        String expectHtml = """
                <div class="expect-list">
                  <a class="expect-item active" data-expect-id="exp_default">默认期望</a>
                  <a class="expect-item" data-expect-id="exp_ops" href="javascript:void(0)" onclick="switchExpect(this)">运维工程师 成都</a>
                </div>
                <div class="sort-bar">
                  <a class="sort-item active" onclick="return false">推荐</a>
                  <a class="sort-item" onclick="switchLatest(this)">最新</a>
                </div>
                <ul class="rec-job-list" id="jobList">
                  <li class="job-card-box" style="padding:40px" onclick="fetch('/wapi/zpgeek/job/detail.json?id=stale_job')">
                    <a href="/job_detail/stale_job.html" onclick="event.preventDefault()">旧默认岗</a>
                  </li>
                </ul>
                <div id="footer">到底了</div>
                <script>
                  fetch('/wapi/zpgeek/pc/recommend/job/list.json?stage=init');
                  function switchExpect(el) {
                    document.querySelectorAll('.expect-item').forEach(x => x.classList.remove('active'));
                    el.classList.add('active');
                    document.getElementById('jobList').innerHTML =
                      '<li class="job-card-box" style="padding:40px" onclick="fetch(\\'/wapi/zpgeek/job/detail.json?id=expect_job\\')">'
                      + '<a href="/job_detail/expect_job.html" onclick="event.preventDefault()">期望岗</a></li>';
                    fetch('/wapi/zpgeek/pc/recommend/job/list.json?stage=expect');
                  }
                  function switchLatest(el) {
                    document.querySelectorAll('.sort-item').forEach(x => x.classList.remove('active'));
                    el.classList.add('active');
                    document.getElementById('jobList').innerHTML =
                      '<li class="job-card-box" style="padding:40px" onclick="fetch(\\'/wapi/zpgeek/job/detail.json?id=latest_job\\')">'
                      + '<a href="/job_detail/latest_job.html" onclick="event.preventDefault()">最新运维岗</a></li>';
                    fetch('/wapi/zpgeek/pc/recommend/job/list.json?stage=latest');
                  }
                </script>
                """;
        var coordinator = new PlatformMonitorCoordinator();
        coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity("CUSTOM", 3));
        try (var zhilian = coordinator.tryAcquire("zhilian", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var job51 = coordinator.tryAcquire("job51", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var run = coordinator.tryAcquire("boss", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            assertNotNull(zhilian);
            assertNotNull(job51);
            assertNotNull(run);
            var page = manager.callOnPlaywright(() -> {
                Thread owner = Thread.currentThread();
                driver = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
                var browser = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                        .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))));
                var rawPage = browser.newPage();
                rawPage.route("**/*", route -> {
                    String url = route.request().url();
                    if (url.contains("/web/geek/jobs")) {
                        route.fulfill(new Route.FulfillOptions().setBody(expectHtml).setContentType("text/html;charset=utf-8"));
                    } else if (url.contains("/recommend/job/list.json?stage=init")) {
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                                .setBody("{\"code\":0,\"zpData\":{\"jobList\":[{\"encryptJobId\":\"stale_job\",\"encryptBossId\":\"b0\",\"jobName\":\"旧默认岗\",\"salaryDesc\":\"5-6K\"}]}}"));
                    } else if (url.contains("/recommend/job/list.json?stage=expect")) {
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                                .setBody("{\"code\":0,\"zpData\":{\"jobList\":[{\"encryptJobId\":\"expect_job\",\"encryptBossId\":\"b1\",\"jobName\":\"期望岗\",\"salaryDesc\":\"10-12K\"}]}}"));
                    } else if (url.contains("/recommend/job/list.json?stage=latest")) {
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                                .setBody("{\"code\":0,\"zpData\":{\"jobList\":[{\"encryptJobId\":\"latest_job\",\"encryptBossId\":\"b2\",\"jobName\":\"最新运维岗\",\"salaryDesc\":\"15-20K\"}]}}"));
                    } else if (url.contains("/job/detail.json?id=latest_job")) {
                        detailCalls.incrementAndGet();
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                                .setBody("{\"code\":0,\"zpData\":{\"jobInfo\":{\"encryptId\":\"latest_job\",\"jobName\":\"最新运维岗\",\"salaryDesc\":\"15-20K\",\"postDescription\":\"负责Linux与K8s运维\"}}}"));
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
                                return method.invoke(rawPage, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            });

            var inserted = new java.util.concurrent.CopyOnWriteArrayList<BossJobDataEntity>();
            var data = mock(BossService.class);
            when(data.reserveDetailAttempt(any(), anyInt())).thenReturn(true);
            when(data.insertBossJob(any())).thenAnswer(call -> {
                if (!Thread.currentThread().isVirtual()) violation.set("insertBossJob");
                BossJobDataEntity row = call.getArgument(0);
                row.setId(99L);
                inserted.add(row);
                return true;
            });

            var expectBinding = new com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity();
            expectBinding.setExpectId("exp_ops");
            expectBinding.setPositionName("运维工程师");
            expectBinding.setCityName("成都");
            expectBinding.setExpectLabel("运维工程师 · 成都");

            var boss = new Boss(data, null, null);
            var config = new BossConfig();
            config.setAutoGreet(false);
            config.setEnableKeywordSearch(false);
            config.setEnableExpectFeed(true);
            config.setMonitorPreferLatestSort(true);
            config.setMonitorMaxScan(1);
            config.setWaitTime("1");
            boss.setPage(page);
            boss.setConfig(config);
            boss.setActiveExpectations(List.of(expectBinding));
            boss.setExecutionMode(Boss.ExecutionMode.MONITOR_SCAN);
            boss.setProgressCallback((message, current, total) -> {});
            boss.setDailyDetailClickLimit(5);
            boss.setPerRunDetailClickLimit(1);

            var steps = new ReadOnlyBrowserSteps(manager, run, () -> false);
            var result = tasks.submit(() -> boss.executeReadOnlyMonitor(new AtomicInteger(), steps))
                    .get(25, TimeUnit.SECONDS);

            assertNull(violation.get(), "只读并行采集全程严禁跨线程直接调用 Page");
            assertEquals(0, listeners.get(), "所有请求与响应监听必须在退出前完整解绑");
            assertFalse(manager.hasPendingBrowserEvents());
            assertFalse(result.hitLoginExpired());
            assertEquals(1, detailCalls.get());
            assertEquals(1, inserted.size());
            assertEquals("latest_job", inserted.get(0).getEncryptId());
            assertEquals("exp_ops", inserted.get(0).getSourceExpectId());
            assertEquals("15-20K", inserted.get(0).getSalary());
        } finally {
            try {
                manager.runOnPlaywright(() -> { if (driver != null) driver.close(); });
            } finally {
                manager.destroy();
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void latestSortHttp500RestoresBackupCacheAndFallsBackInReadOnlyMode() throws Exception {
        String html = """
                <div class="job-recommend-search">
                  <a class="sort-item active" href="javascript:;">推荐</a>
                  <a class="sort-item" href="javascript:;" onclick="switchLatest(this)">最新</a>
                </div>
                <ul class="rec-job-list" id="jobList">
                  <li class="job-card-box" style="padding:40px" onclick="fetch('/wapi/zpgeek/job/detail.json?id=init_job')">
                    <a href="/job_detail/init_job.html" onclick="event.preventDefault()">原推荐岗</a>
                  </li>
                </ul>
                <script>
                  setTimeout(() => fetch('/wapi/zpgeek/pc/recommend/job/list.json?stage=init'), 30);
                  function switchLatest(el) {
                    document.querySelectorAll('.sort-item').forEach(x => x.classList.remove('active'));
                    el.classList.add('active');
                    fetch('/wapi/zpgeek/pc/recommend/job/list.json?stage=latest');
                  }
                </script>
                """;
        var coordinator = new PlatformMonitorCoordinator();
        coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity("CUSTOM", 2));
        try (var run = coordinator.tryAcquire("boss", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            assertNotNull(run);
            var page = manager.callOnPlaywright(() -> {
                Thread owner = Thread.currentThread();
                driver = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
                var browser = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                        .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))));
                var rawPage = browser.newPage();
                rawPage.route("**/*", route -> {
                    String url = route.request().url();
                    if (url.contains("/web/geek/jobs")) {
                        route.fulfill(new Route.FulfillOptions().setBody(html).setContentType("text/html;charset=utf-8"));
                    } else if (url.contains("/recommend/job/list.json?stage=init")) {
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                                .setBody("{\"code\":0,\"zpData\":{\"jobList\":[{\"encryptJobId\":\"init_job\",\"encryptBossId\":\"b0\",\"jobName\":\"原推荐岗\",\"salaryDesc\":\"10-12K\"}]}}"));
                    } else if (url.contains("/recommend/job/list.json?stage=latest")) {
                        route.fulfill(new Route.FulfillOptions().setStatus(500)
                                .setContentType("application/json").setBody("{\"code\":500,\"message\":\"internal error\"}"));
                    } else {
                        route.abort();
                    }
                });
                rawPage.navigate("https://www.zhipin.com/web/geek/jobs");
                rawPage.waitForTimeout(150);
                return (Page) Proxy.newProxyInstance(Page.class.getClassLoader(), new Class<?>[]{Page.class},
                        (proxy, method, args) -> {
                            if (Thread.currentThread() != owner) violation.compareAndSet(null, method.getName());
                            try {
                                return method.invoke(rawPage, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            });

            var boss = new Boss(mock(BossService.class), null, null);
            boss.setPage(page);
            boss.setConfig(new BossConfig());
            boss.setExecutionMode(Boss.ExecutionMode.MONITOR_SCAN);
            boss.setProgressCallback((message, current, total) -> {});
            var steps = new ReadOnlyBrowserSteps(manager, run, () -> false);
            org.springframework.test.util.ReflectionTestUtils.setField(boss, "readSteps", steps);

            Map<String, Map<String, Object>> snapshots = new java.util.HashMap<>();
            @SuppressWarnings("unchecked")
            Map<String, Object> fakeBucket = new java.util.HashMap<>();
            fakeBucket.put("b0", "snapshot_backup");
            snapshots.put("init_job", fakeBucket);

            Boolean switched = tasks.submit(() -> {
                @SuppressWarnings({"rawtypes", "unchecked"})
                boolean ok = boss.trySwitchToLatestSort("运维", (Map) snapshots);
                return ok;
            }).get(20, TimeUnit.SECONDS);

            assertNull(violation.get());
            assertFalse(switched, "最新排序接口返回 HTTP 500 时即使按钮已激活也必须判定失败并回退");
            assertTrue(snapshots.containsKey("init_job"), "失败回退后必须恢复原有列表快照缓存，不得为空");
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            try {
                manager.runOnPlaywright(() -> { if (driver != null) driver.close(); });
            } finally {
                manager.destroy();
            }
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void latestSortRequestTimeoutRestoresBackupCacheAndFallsBackInReadOnlyMode() throws Exception {
        String html = """
                <div class="job-recommend-search">
                  <a class="sort-item active" href="javascript:;">推荐</a>
                  <a class="sort-item" href="javascript:;" onclick="switchLatest(this)">最新</a>
                </div>
                <ul class="rec-job-list" id="jobList">
                  <li class="job-card-box" style="padding:40px">
                    <a href="/job_detail/init_job.html" onclick="event.preventDefault()">原推荐岗</a>
                  </li>
                </ul>
                <script>
                  setTimeout(() => fetch('/wapi/zpgeek/pc/recommend/job/list.json?stage=init'), 30);
                  function switchLatest(el) {
                    document.querySelectorAll('.sort-item').forEach(x => x.classList.remove('active'));
                    el.classList.add('active');
                    fetch('/wapi/zpgeek/pc/recommend/job/list.json?stage=latest');
                  }
                </script>
                """;
        var coordinator = new PlatformMonitorCoordinator();
        coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity("CUSTOM", 2));
        var pendingLatestRoute = new AtomicReference<Route>();
        try (var run = coordinator.tryAcquire("boss", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            assertNotNull(run);
            var page = manager.callOnPlaywright(() -> {
                Thread owner = Thread.currentThread();
                driver = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
                var browser = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                        .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))));
                var rawPage = browser.newPage();
                rawPage.route("**/*", route -> {
                    String url = route.request().url();
                    if (url.contains("/web/geek/jobs")) {
                        route.fulfill(new Route.FulfillOptions().setBody(html).setContentType("text/html;charset=utf-8"));
                    } else if (url.contains("/recommend/job/list.json?stage=init")) {
                        route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                                .setBody("{\"code\":0,\"zpData\":{\"jobList\":[{\"encryptJobId\":\"init_job\",\"encryptBossId\":\"b0\",\"jobName\":\"原推荐岗\",\"salaryDesc\":\"10-12K\"}]}}"));
                    } else if (url.contains("/recommend/job/list.json?stage=latest")) {
                        // 故意挂起不返回响应，验证已捕获目标请求但 8 秒超时必须回退而非穿透 ALREADY_ACTIVE
                        pendingLatestRoute.set(route);
                    } else {
                        route.abort();
                    }
                });
                rawPage.navigate("https://www.zhipin.com/web/geek/jobs");
                rawPage.waitForTimeout(150);
                return (Page) Proxy.newProxyInstance(Page.class.getClassLoader(), new Class<?>[]{Page.class},
                        (proxy, method, args) -> {
                            if (Thread.currentThread() != owner) violation.compareAndSet(null, method.getName());
                            try {
                                return method.invoke(rawPage, args);
                            } catch (InvocationTargetException e) {
                                throw e.getCause();
                            }
                        });
            });

            var boss = new Boss(mock(BossService.class), null, null);
            boss.setPage(page);
            boss.setConfig(new BossConfig());
            boss.setExecutionMode(Boss.ExecutionMode.MONITOR_SCAN);
            boss.setProgressCallback((message, current, total) -> {});
            var steps = new ReadOnlyBrowserSteps(manager, run, () -> false);
            org.springframework.test.util.ReflectionTestUtils.setField(boss, "readSteps", steps);

            Map<String, Map<String, Object>> snapshots = new java.util.HashMap<>();
            Map<String, Object> fakeBucket = new java.util.HashMap<>();
            fakeBucket.put("b0", "snapshot_backup");
            snapshots.put("init_job", fakeBucket);

            Boolean switched = tasks.submit(() -> {
                @SuppressWarnings({"rawtypes", "unchecked"})
                boolean ok = boss.trySwitchToLatestSort("运维", (Map) snapshots);
                return ok;
            }).get(20, TimeUnit.SECONDS);

            assertNull(violation.get());
            assertNotNull(pendingLatestRoute.get(), "测试页必须实际发出了 latest 列表请求");
            assertFalse(switched, "已捕获最新排序请求但 8 秒无响应时必须判定失败并回退");
            assertTrue(snapshots.containsKey("init_job"), "超时回退后必须恢复原有列表快照缓存");
            assertFalse(manager.hasPendingBrowserEvents());
        } finally {
            try {
                manager.runOnPlaywright(() -> {
                    Route r = pendingLatestRoute.get();
                    if (r != null) {
                        try { r.abort(); } catch (Exception ignored) {}
                    }
                    if (driver != null) driver.close();
                });
            } finally {
                manager.destroy();
            }
        }
    }
}
