package com.zeqi.worker.job51;

import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.service.Job51Service;
import java.util.concurrent.atomic.AtomicReference;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
class Job51NavigationTest {
    @Test
    void applicationRedirectRequiresExactHistoryRowAndNeverResubmits() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext()) {
            var job = new Job51Entity();
            job.setJobId(123456789L);
            job.setJobLink("https://jobs.51job.com/test/123456789.html");
            job.setDeliveryStatus("未投递");
            String resultUrl = "https://jobs.51job.com/applysuccess.php";
            String row = "<div class='apox'><div class='e'><a href='" + job.getJobLink() + "'>测试岗</a></div></div>";
            var history = new AtomicReference<>(row);
            var historyTarget = new AtomicReference<>("https://i.51job.com/userset/my_apply.php?type=sh&lang=c");
            var clicks = new java.util.concurrent.atomic.AtomicInteger();
            var reads = new java.util.concurrent.atomic.AtomicInteger();
            context.route("**/*", route -> {
                String url = route.request().url();
                String html;
                if (url.equals(job.getJobLink())) {
                    html = "<div class='tHeader'><div class='op'><button class='apply-btn-new' "
                            + "onclick=\"location.href='/applysuccess.php'\">申请职位</button></div></div>";
                } else if (url.equals(resultUrl)) {
                    clicks.incrementAndGet();
                    html = "<a class='uname' href='https://login.51job.com/'>登录</a><div role=dialog>申请成功</div>";
                } else if (url.equals(Job51ApplicationPages.HISTORY_URL)) {
                    reads.incrementAndGet();
                    if (!historyTarget.get().equals(url)) {
                        route.fulfill(new Route.FulfillOptions().setStatus(302).setHeaders(Map.of("Location", historyTarget.get())));
                        return;
                    }
                    html = history.get();
                } else if (url.equals("https://login.51job.com/login.php")) {
                    html = "<form action='/login'>登录</form>";
                } else {
                    route.abort();
                    return;
                }
                route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody(html));
            });
            var page = context.newPage();
            var service = mock(Job51Service.class);
            var worker = new Job51(service);
            worker.setPage(page);
            worker.setConfig(new Job51Config());
            var result = worker.deliverSingleJob(job);
            assertTrue(result.success(), result.message());
            assertEquals("已投递", result.deliveryStatus());
            assertTrue(result.alreadyApplied(), "历史记录不能证明本次才投递，不能重复记入今日额度");
            assertEquals(resultUrl, page.url());
            assertEquals(1, context.pages().size());
            history.set(row.replace("123456789", "1234567890") + "<aside class='recommend'>" + row + "</aside>"
                    + "<div hidden>" + row + "</div>" + row.replace("jobs.51job.com", "jobs.51job.com.example.org"));
            assertEquals("待核对", worker.deliverSingleJob(job).deliveryStatus());
            historyTarget.set("https://login.51job.com/login.php");
            var expired = worker.deliverSingleJob(job);
            assertTrue(expired.block().loginExpired());
            assertEquals("待核对", expired.deliveryStatus());
            // 复现离线 302 跳转登录页且目标页被中止（落入 chrome-error://chromewebdata/）：仍须保留 LOGIN_REQUIRED 信号
            historyTarget.set("https://login.51job.com/login-aborted.php");
            var expiredAborted = worker.deliverSingleJob(job);
            assertTrue(expiredAborted.block().loginExpired(),
                    "302 指向登录页后即使跳转页加载失败落入 chrome-error，也必须识别为登录失效");
            assertEquals("待核对", expiredAborted.deliveryStatus());
            historyTarget.set(Job51ApplicationPages.HISTORY_URL);
            history.set("<div class='captcha-modal'>请完成验证</div>" + row);
            assertTrue(worker.deliverSingleJob(job).block().riskPaused());
            assertEquals(5, clicks.get());
            assertEquals(5, reads.get());
            assertEquals(1, context.pages().size());
            verify(service).syncAlreadyDelivered(job.getJobId());
            verify(service, never()).markDelivered(anyLong());
        }
    }

    @Test
    void changedDocumentsCannotConfirmTheOriginalJobAndCampusIsSkipped() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var page = browser.newPage()) {
            var service = mock(Job51Service.class);
            var worker = new Job51(service);
            var job = new Job51Entity();
            job.setJobId(123456789L);
            job.setJobLink("https://jobs.51job.com/test/123456789.html");
            job.setDeliveryStatus("未投递");
            var action = new AtomicReference<>("location.href='/test/987654321.html'");
            page.route("**/*", route -> {
                String url = route.request().url();
                if (!url.endsWith(".html")) {
                    route.abort();
                    return;
                }
                String button = url.equals(job.getJobLink())
                        ? "<button class='apply-btn-new' onclick=\"" + action.get() + "\">申请职位</button>"
                        : "<button class='apply-btn-new'>已申请</button>";
                route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                        .setBody("<div class='tHeader'><div class='op'>" + button + "</div></div>"));
            });
            worker.setPage(page);
            worker.setConfig(new Job51Config());
            assertEquals("待核对", worker.deliverSingleJob(job).deliveryStatus());
            action.set("location.reload()");
            assertEquals("待核对", worker.deliverSingleJob(job).deliveryStatus());
            action.set("document.body.innerHTML='<div role=dialog>当前投递的是校招网申职位，需前往应届生求职平台进行申请</div>'");
            assertTrue(worker.deliverSingleJob(job).skipped());
            verify(service, never()).markDelivered(anyLong());
            action.set("this.innerText='已投递'");
            assertTrue(worker.deliverSingleJob(job).success());
            verify(service).markDelivered(job.getJobId());
        }
    }

    @Test
    void listCardSwapBlocksConfirmClickAndNoScopeInPlaceAppliedConfirms() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext(new com.microsoft.playwright.Browser.NewContextOptions().setOffline(true))) {
            String searchUrl = "https://we.51job.com/pc/search?&keyword=Java";
            String detailUrl = "https://jobs.51job.com/test/123456790.html";
            context.route("**/*", route -> {
                String url = route.request().url();
                if (url.startsWith("https://we.51job.com/pc/search")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <!doctype html><body>
                            <div class="joblist-item" data-jobid="1001">
                              <a class="jname" href="https://jobs.51job.com/test/1001.html">岗位A</a>
                              <span class="cname">公司A</span>
                              <button class="apply-btn" onclick="swapToJobB()">申请职位</button>
                            </div>
                            <div class="el-dialog" id="dlg" style="display:none">
                              <div class="el-dialog__body">确认投递该职位</div>
                              <div class="el-dialog__footer"><button onclick="window.confirmedB++">确认投递</button></div>
                            </div>
                            <script>
                              window.confirmedB = 0;
                              function swapToJobB() {
                                const card = document.querySelector('.joblist-item');
                                card.setAttribute('data-jobid', '2002');
                                card.querySelector('.jname').href = 'https://jobs.51job.com/test/2002.html';
                                document.querySelector('#dlg').style.display = 'block';
                              }
                            </script></body>"""));
                } else if (url.equals(detailUrl)) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <!doctype html><body>
                            <div class="custom-wrap">
                              <div class="apply-btn-new" onclick="this.className='custom-done';this.innerText='已投递'">立即投递</div>
                            </div></body>"""));
                } else {
                    route.abort();
                }
            });
            var page = context.newPage();
            var service = mock(Job51Service.class);
            when(service.reserveDeliverAttempt(anyLong())).thenReturn(true);
            var jobA = new Job51Entity();
            jobA.setJobId(1001L);
            jobA.setJobTitle("岗位A");
            jobA.setCompName("公司A");
            jobA.setDelivered(0);
            jobA.setDeliveryStatus("未投递");
            when(service.upsertObservedJob(any(), anyString(), anyBoolean()))
                    .thenReturn(new Job51Service.UpsertObservationResult(jobA, true, false));

            var cfg = new Job51Config();
            cfg.setAutoDeliver(true);
            cfg.setKeywords(java.util.List.of("Java"));
            cfg.setFullMaxScan(1);
            var worker = new Job51(service);
            worker.setPage(page);
            worker.setConfig(cfg);
            worker.prepare();
            var summary = worker.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary.stoppedByUser(), "列表卡片刷新换岗后应中止并待核对");
            assertEquals(0, page.evaluate("window.confirmedB"), "卡片被 B 岗替换后绝不能点击确认投递按钮");
            verify(service, never()).markDelivered(anyLong());

            var detailJob = new Job51Entity();
            detailJob.setJobId(123456790L);
            detailJob.setJobLink(detailUrl);
            detailJob.setDeliveryStatus("未投递");
            var res = worker.deliverSingleJob(detailJob);
            assertTrue(res.success(), res.message());
            assertEquals("已投递", res.deliveryStatus());
            verify(service).markDelivered(123456790L);
        }
    }

    @Test
    void partialCardLinkSwapWithStaleAttributeBlocksReceiptAndConfirm() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext(new com.microsoft.playwright.Browser.NewContextOptions().setOffline(true))) {
            context.route("**/*", route -> {
                String url = route.request().url();
                if (url.startsWith("https://we.51job.com/pc/search")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <!doctype html><body>
                            <div class="joblist-item" data-jobid="1001">
                              <a class="jname" href="https://jobs.51job.com/test/1001.html">岗位A</a>
                              <span class="cname">公司A</span>
                              <button class="apply-btn" onclick="partialSwapLinkToJobB()">申请职位</button>
                            </div>
                            <div class="el-message" id="toast" style="display:none">投递成功 1 个</div>
                            <script>
                              function partialSwapLinkToJobB() {
                                const card = document.querySelector('.joblist-item');
                                // 模拟局部 DOM 刷新：卡片 data-jobid 仍残留为 A(1001)，但岗位链接已变为 B(2002)
                                card.querySelector('.jname').href = 'https://jobs.51job.com/test/2002.html';
                                document.querySelector('#toast').style.display = 'block';
                              }
                            </script></body>"""));
                } else {
                    route.abort();
                }
            });
            var page = context.newPage();
            var service = mock(Job51Service.class);
            when(service.reserveDeliverAttempt(anyLong())).thenReturn(true);
            var jobA = new Job51Entity();
            jobA.setJobId(1001L);
            jobA.setJobTitle("岗位A");
            jobA.setCompName("公司A");
            jobA.setDelivered(0);
            jobA.setDeliveryStatus("未投递");
            when(service.upsertObservedJob(any(), anyString(), anyBoolean()))
                    .thenReturn(new Job51Service.UpsertObservationResult(jobA, true, false));

            var cfg = new Job51Config();
            cfg.setAutoDeliver(true);
            cfg.setKeywords(java.util.List.of("Java"));
            cfg.setFullMaxScan(1);
            var worker = new Job51(service);
            worker.setPage(page);
            worker.setConfig(cfg);
            worker.prepare();
            var summary = worker.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary.stoppedByUser(), "卡片属性与岗位链接冲突时绝不能确认成功，应中止待核对");
            verify(service, never()).markDelivered(anyLong());
        }
    }

    @Test
    void listExternalModalIsClosedBeforeNextCardInAutoDelivery() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext(new com.microsoft.playwright.Browser.NewContextOptions().setOffline(true))) {
            context.route("**/*", route -> {
                String url = route.request().url();
                if (url.startsWith("https://we.51job.com/pc/search")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <!doctype html><body>
                            <div class="joblist-item" data-jobid="3001">
                              <a class="jname" href="https://jobs.51job.com/test/3001.html">校招岗1</a>
                              <span class="cname">公司A</span>
                              <button class="apply-btn" onclick="openCampusModal()">申请职位</button>
                            </div>
                            <div class="joblist-item" data-jobid="3002">
                              <a class="jname" href="https://jobs.51job.com/test/3002.html">普通岗2</a>
                              <span class="cname">公司B</span>
                              <button class="apply-btn" onclick="applyNormal(this)">申请职位</button>
                            </div>
                            <div class="el-dialog" id="campusDlg" style="display:none;position:fixed;inset:0;z-index:9999;background:rgba(0,0,0,.5)">
                              <div class="el-dialog__body">当前投递的是校招网申职位，需前往应届生求职平台进行申请</div>
                              <div class="el-dialog__footer"><button onclick="closeCampusModal()">关闭</button></div>
                            </div>
                            <script>
                              window.campusClosed = false;
                              function openCampusModal() { document.querySelector('#campusDlg').style.display = 'block'; }
                              function closeCampusModal() {
                                document.querySelector('#campusDlg').style.display = 'none';
                                window.campusClosed = true;
                              }
                              function applyNormal(btn) { btn.innerText = '已投递'; }
                            </script></body>"""));
                } else {
                    route.abort();
                }
            });
            var page = context.newPage();
            var service = mock(Job51Service.class);
            when(service.reserveDeliverAttempt(anyLong())).thenReturn(true);
            var job1 = new Job51Entity();
            job1.setJobId(3001L);
            job1.setJobTitle("校招岗1");
            job1.setCompName("公司A");
            job1.setDelivered(0);
            job1.setDeliveryStatus("未投递");
            var job2 = new Job51Entity();
            job2.setJobId(3002L);
            job2.setJobTitle("普通岗2");
            job2.setCompName("公司B");
            job2.setDelivered(0);
            job2.setDeliveryStatus("未投递");
            when(service.upsertObservedJob(any(), anyString(), anyBoolean()))
                    .thenReturn(new Job51Service.UpsertObservationResult(job1, true, false))
                    .thenReturn(new Job51Service.UpsertObservationResult(job2, true, false));

            var cfg = new Job51Config();
            cfg.setAutoDeliver(true);
            cfg.setKeywords(java.util.List.of("Java"));
            cfg.setFullMaxScan(2);
            var worker = new Job51(service);
            worker.setPage(page);
            worker.setConfig(cfg);
            worker.prepare();
            var summary = worker.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertEquals(true, page.evaluate("window.campusClosed"), "列表循环遇到校招外部申请弹窗后应关闭遮罩，避免遮挡后续岗位");
            assertFalse(summary.stoppedByUser());
            verify(service, never()).markDelivered(3001L);
            verify(service, times(1)).markDelivered(3002L);
        }
    }
}
