package com.zeqi.worker.zhilian;

import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.PlaywrightUtil;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 在隔离上下文中拦截全部请求，校验浏览器实际命中的按钮和回执。 */
@EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
class ZhilianDeliveryDomTest {
    @Test
    void singleButtonRecruitmentPortalDoesNotDisappearOrCountAsDelivered() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext()) {
            String url = "https://www.zhaopin.com/jobdetail/CC123.htm";
            String portal = "https://example.zhaopin.com/zk/";
            var portalHtml = new AtomicReference<String>();
            var openAction = new AtomicReference<>("window.open('" + portal + "')");
            context.route("**/*", route -> {
                String target = route.request().url();
                String body = target.equals(url) ? """
                        <div class="summary-planes__right"><div class="summary-planes__action">
                          <button type="button" class="a-button a--bordered a--filled"
                            onclick="window.clicks++;%s">立即投递</button>
                        </div></div>
                        <script>window.clicks=0</script>
                        """.formatted(openAction.get()) : target.equals(portal) ? portalHtml.get() : null;
                if (body == null) route.abort();
                else route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                        .setBody("<!DOCTYPE html><body>" + body));
            });
            var page = context.newPage();
            var service = mock(ZhilianService.class);
            var worker = new ZhiLian(service);
            worker.setPage(page);
            worker.setConfig(new ZhilianConfig());
            var job = new ZhilianJobDataEntity();
            job.setId(123L);
            job.setJobLink(url);
            job.setJobId("CC123");
            job.setDeliveryStatus("未投递");
            String ended = "<script>setTimeout(()=>document.body.innerText='招聘已经结束啦~\\n查看历史报名记录', 750)</script>";
            // 登录后首次查看详情的消息引导可能罩住主按钮。只关闭引导，不能点击「消息」入口。
            var guide = """
                    <div class="im-message-entry-guide" style="position:fixed;inset:0;z-index:500">
                      <div class="im-message-entry-guide__mask" style="position:absolute;inset:0;background:#0008"></div>
                      <div style="position:relative;float:right">
                        <button onclick="window.clicks+=100">消息</button>点击消息，可以直接跟招聘方聊天啦~
                        <button onclick="this.closest('.im-message-entry-guide').remove()">我知道了</button>
                      </div>
                    </div>
                    """;
            openAction.set("window.open('" + portal + "#/pages/position-detail/index')");
            var withGuide = "<!doctype html><body>" + guide + """
                    <div class="summary-planes__action"><button class="a-button a--bordered a--filled"
                      onclick="window.clicks++;%s">立即投递</button></div>
                    <script>window.clicks=0</script>
                    """.formatted(openAction.get());
            page.route(url, route -> route.fulfill(new Route.FulfillOptions()
                    .setContentType("text/html; charset=utf-8").setBody(withGuide)));
            portalHtml.set(ended);
            var guided = worker.deliverSingleJob(job);
            assertTrue(guided.skipped(), guided.message());
            assertEquals(1, page.evaluate("window.clicks"));
            assertEquals("未投递", guided.deliveryStatus());
            context.pages().getLast().close();
            page.unroute(url);
            for (String content : new String[]{ended, "请填写报名表<div>历史场次</div><div>报名已结束</div>",
                    "如何查看投递成功的历史记录？"}) {
                portalHtml.set(content);
                var result = worker.deliverSingleJob(job);
                assertEquals(1, page.evaluate("window.clicks"));
                assertFalse(result.success());
                assertEquals(ended.equals(content), result.skipped());
                assertEquals(ended.equals(content) ? "未投递" : "待核对", result.deliveryStatus());
                if (result.skipped()) assertTrue(result.message().contains("报名已结束"));
                assertEquals(2, context.pages().size(), "不能自动关闭需要用户查看的报名页，当前结果为 " + result.message());
                assertTrue(result.message().contains("报名") || result.message().contains("新页面"));
                context.pages().getLast().close();
            }
            openAction.set("location.href='" + portal + "'");
            portalHtml.set("站点已经禁用");
            var sameTab = worker.deliverSingleJob(job);
            assertTrue(sameTab.skipped(), sameTab.message());
            assertEquals("未投递", sameTab.deliveryStatus());
            assertEquals(portal, page.url());

            openAction.set("window.open('" + portal + "')");
            portalHtml.set("报名已结束<div role='alert'>今日投递次数达到上限</div>");
            var limited = worker.deliverSingleJob(job);
            assertEquals(DeliveryBlock.LIMIT_REACHED, limited.block());
            assertFalse(limited.skipped());
            context.pages().getLast().close();

            portalHtml.set("<title>Security Verification</title>报名已结束");
            var blocked = worker.deliverSingleJob(job);
            assertEquals(DeliveryBlock.VERIFICATION_REQUIRED, blocked.block());
            assertFalse(blocked.skipped());
            verify(service, never()).markDeliveredById(anyLong());
        }
    }

    @Test
    void resumeChoiceAndGreetingReceiptStayWithTheOriginalJob() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext()) {
            String url = "https://www.zhaopin.com/jobdetail/CC123.htm";
            String list = "https://www.zhaopin.com/jobs/?pageMode=recommend";
            String html = """
                    <!DOCTYPE html><body>
                    <div class="job-list-panel"><div class="job-card" data-job-id="CC123">示例岗位</div></div>
                    <div class="job-detail-panel" data-job-id="CC123">
                      <div class="job-detail-summary">
                        <button>先聊聊</button>
                        <button id="apply" onclick="window.actions.push('apply'); openPicker()">立即投递</button>
                      </div>
                    </div>
                    <div role="dialog" hidden id="picker">
                      <h3>请选择要投递的简历</h3>
                      <label><input name="cv" type="radio" checked>在线简历</label>
                      <label><input name="cv" type="radio">附件简历</label>
                      <label><input type="checkbox">每次投递默认发送该简历</label>
                      <button onclick="window.actions.push('wrong')">取消</button>
                      <button onclick="submitOnce()"><span>投递简历</span></button>
                    </div>
                    <div class="deliver-greeting-modal" hidden id="receipt">
                      <h3>已向对方发送简历和打招呼语</h3>
                      <button class="deliver-greeting-modal__btn--secondary"
                              onclick="window.actions.push('stay');receipt.hidden=true">留在此页</button>
                      <button onclick="window.actions.push('chat')">继续沟通</button>
                    </div>
                    <script>
                      window.actions=[];
                      function openPicker() { picker.hidden=false; }
                      function submitOnce() {
                        window.actions.push('submit');
                        picker.hidden=true;
                        document.querySelector('#apply').outerHTML='<button>继续沟通</button>';
                        setTimeout(()=>receipt.hidden=false,400);
                      }
                    </script>
                    """;
            var body = new AtomicReference<>(html);
            context.route("**/*", route -> {
                String target = route.request().url();
                if (target.equals(url) || target.equals(list)) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                            .setBody(body.get()));
                } else route.abort();
            });
            var page = context.newPage();
            var service = mock(ZhilianService.class);
            when(service.reserveDeliverAttempt(anyLong())).thenReturn(true);
            var worker = new ZhiLian(service);
            worker.setPage(page);
            worker.setConfig(new ZhilianConfig());
            var job = new ZhilianJobDataEntity();
            job.setId(123L);
            job.setJobLink(url);
            job.setJobId("CC123");
            job.setDeliveryStatus("未投递");
            var first = worker.deliverSingleJob(job);
            assertTrue(first.success(), first.message());
            assertEquals("apply,submit,stay", page.evaluate("actions.join(',')"));
            assertFalse(page.locator("input[type=checkbox]").isChecked());
            assertTrue(page.locator("input[type=radio]").first().isChecked());

            page.navigate(list);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker, "tryDeliverOnModernSplitPane", job);
            assertEquals("apply,submit,stay", page.evaluate("actions.join(',')"));
            assertFalse(page.locator("input[type=checkbox]").isChecked());
            verify(service, times(2)).markDeliveredById(123L);

            body.set(html.replace("picker.hidden=false;", "picker.hidden=false;"
                    + "document.querySelector('.job-detail-panel').dataset.jobId='CC987';"));
            page.navigate(list);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker, "tryDeliverOnModernSplitPane", job);
            assertEquals("apply", page.evaluate("actions.join(',')"));

            body.set(html.replace("type=\"radio\" checked", "type=\"radio\"")
                    .replace("picker.hidden=false;", "picker.hidden=false;document.querySelector('#apply').innerText='继续沟通';"));
            var pending = worker.deliverSingleJob(job);
            assertEquals("待核对", pending.deliveryStatus());
            assertTrue(pending.message().contains("选择简历"));
            assertEquals("apply", page.evaluate("actions.join(',')"));
            verify(service, times(2)).markDeliveredById(123L);
        }
    }

    @Test
    void delayedControlsAndScopedReceipts() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext()) {
            String url = "https://jobs.zhaopin.com/CC123.htm";
            var body = new AtomicReference<String>();
            context.route("**/*", route -> {
                if (url.equals(route.request().url())) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                            .setBody("<!DOCTYPE html><body><script>window.clicks=0</script>" + body.get()));
                } else route.abort();
            });
            var page = context.newPage();
            var service = mock(ZhilianService.class);
            var worker = new ZhiLian(service);
            worker.setPage(page);
            worker.setConfig(new ZhilianConfig());
            var job = new ZhilianJobDataEntity();
            job.setId(123L);
            job.setJobLink(url);
            job.setJobId("CC123");
            job.setDeliveryStatus("未投递");
            String action = """
                    <div class="summary-planes__right">
                      <button class="summary-planes__prechat">先聊聊</button>
                      <div class="summary-planes__action"><button>收藏</button>
                        <button id="submit" class="a-button a--bordered a--filled"
                          onclick="window.clicks++; %s">立即投递</button>
                      </div>
                    </div>
                    """;
            String hidden = "<div class='summary-planes__action' hidden><button>立即投递</button></div>".repeat(9);
            String success = action.formatted("this.innerText='已申请'");
            assertAll(
                    () -> {
                        body.set(hidden + success);
                        assertTrue(worker.deliverSingleJob(job).success(), "隐藏操作栏不应挤掉当前按钮");
                        assertEquals(1, page.evaluate("window.clicks"));
                    },
                    () -> {
                        body.set(success.replace("id=\"submit\"", "id=\"submit\" disabled")
                                + "<script>setTimeout(()=>document.querySelector('#submit').disabled=false,1800)</script>");
                        assertTrue(worker.deliverSingleJob(job).success(), "收藏先出现时仍需等申请按钮可用");
                        assertEquals(1, page.evaluate("window.clicks"));
                    },
                    () -> {
                        body.set("<div id='loading'>正在加载</div><template id='actions'>" + success
                                + "</template><script>setTimeout(()=>loading.replaceWith(actions.content.cloneNode(true)),8000)</script>");
                        var slow = worker.deliverSingleJob(job);
                        assertTrue(slow.success(), slow.message());
                        assertEquals(1, page.evaluate("window.clicks"), "第 8 秒才出现的主按钮只能点击一次");
                    },
                    () -> {
                        body.set("<script>setTimeout(()=>document.title='Security Verification',1200)</script>");
                        var blocked = worker.deliverSingleJob(job);
                        assertEquals(DeliveryBlock.VERIFICATION_REQUIRED, blocked.block());
                        assertEquals(0, page.evaluate("window.clicks"));
                    },
                    () -> {
                        body.set(action.formatted("setTimeout(()=>document.querySelector('[role=status]').innerText='投递成功',5200)")
                                + "<div role='status'></div>");
                        assertTrue(worker.deliverSingleJob(job).success(), "延迟到达的明确回执");
                        assertEquals(1, page.evaluate("window.clicks"));
                    },
                    () -> {
                        body.set("<div class='toast'>投递成功</div>" + action.formatted(
                                "this.outerHTML='<button>继续沟通</button>'")
                                + "<aside><div role='status'>投递成功</div></aside>");
                        assertEquals("待核对", worker.deliverSingleJob(job).deliveryStatus(), "旧提示与替换后的继续沟通不是本次回执");
                        assertEquals(1, page.evaluate("window.clicks"));
                    });
        }
    }

    @Test
    void recommendationsAndConversationsCannotClaimAnApplication() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext();
             var delays = mockStatic(PlaywrightUtil.class)) {
            String url = "https://www.zhaopin.com/jobdetail/CC123.htm";
            String sidebar = """
                    <aside class="recommend">
                      <button>已投递</button><button class="summary-plane__action">已申请</button>
                      <a class="a-job-apply-button" onclick="document.body.id='wrong'">立即投递</a>
                    </aside>
                    """;
            var body = new AtomicReference<String>();
            context.route("**/*", route -> {
                if (url.equals(route.request().url())) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                            .setBody("<!DOCTYPE html><body>" + sidebar + body.get()));
                } else route.abort();
            });
            var page = context.newPage();
            var service = mock(ZhilianService.class);
            var worker = new ZhiLian(service);
            worker.setPage(page);
            worker.setConfig(new ZhilianConfig());
            var job = new ZhilianJobDataEntity();
            job.setId(123L);
            job.setJobLink(url);
            job.setJobId("CC123");
            job.setDeliveryStatus("未投递");
            for (String chat : new String[]{"<div class='summary-planes__prechat'>继续沟通</div>",
                    "<div class='summary-planes__action'><a>继续沟通</a></div>"}) {
                body.set(chat);
                var result = worker.deliverSingleJob(job);
                assertTrue(result.skipped());
                assertFalse(result.alreadyApplied());
                assertEquals("未投递", result.deliveryStatus());
                assertNull(page.locator("body").getAttribute("id"));
            }
            verify(service, never()).recordDeliverAttempt();
            verify(service, never()).markDeliveredById(anyLong());
            verify(service, never()).syncAlreadyDeliveredById(anyLong());
            body.set("""
                    <div class="summary-planes__action">
                      <button class="summary-planes__prechat">继续沟通</button>
                      <button onclick="document.body.id='right';this.innerText='已投递'">立即投递</button>
                    </div>
                    """);
            assertTrue(worker.deliverSingleJob(job).success());
            assertEquals("right", page.locator("body").getAttribute("id"));
            verify(service).recordDeliverAttempt();
            verify(service).markDeliveredById(123L);

            job.setJobId("CC987");
            assertFalse(worker.deliverSingleJob(job).success());
            assertNull(page.locator("body").getAttribute("id"));
            verify(service, times(1)).recordDeliverAttempt();
        }
    }

    @Test
    void live2026SplitPaneDomUsesViewMoreLinkAndIgnoresSidebarRecommendations() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext();
             var delays = mockStatic(PlaywrightUtil.class)) {
            String listUrl = "https://www.zhaopin.com/jobs/?jl=530&kw=Java";
            String html = """
                    <!DOCTYPE html><body>
                    <div class="job-list-panel">
                      <div class="job-card" onclick="selectTarget()">
                        <div class="job-card__title-clamp">Java后端工程师</div>
                        <a class="job-card__company-name">某人力代招公司</a>
                      </div>
                    </div>
                    <div class="job-detail-panel">
                      <div class="job-detail-summary">
                        <div class="job-detail-summary__title">
                          <span class="job-detail-summary__title-text">Java后端工程师</span>
                          <span class="job-detail-summary__salary">1.5-2.5万</span>
                        </div>
                        <div class="job-detail-summary__company">
                          <span class="job-detail-summary__company-name">客户公司：真实雇主科技</span>
                          <span class="job-detail-summary__company-meta">/20-99人 · 互联网</span>
                        </div>
                        <div class="job-detail-summary__actions">
                          <button class="job-detail-summary__prechat">先聊聊</button>
                          <button id="applyBtn" class="a-button job-detail-summary__apply a--bordered a--filled"
                                  onclick="window.applied=true;this.innerText='继续沟通'">立即投递</button>
                        </div>
                      </div>
                      <div class="job-detail-modules__body">
                        <a id="viewMore" class="job-detail-view-more job-detail-modules__last"
                           href="https://www.zhaopin.com/jobdetail/CC_INIT_OTHER.htm">查看更多职位信息</a>
                      </div>
                      <aside class="recommend">
                        <a href="https://www.zhaopin.com/jobdetail/CC_RECOMMEND_NOISE.htm">相似推荐岗位</a>
                      </aside>
                    </div>
                    <script>
                      window.applied = false;
                      function selectTarget() {
                        setTimeout(() => {
                          document.querySelector('#viewMore').setAttribute(
                            'href', 'https://www.zhaopin.com/jobdetail/CCL20261215J99.htm?refcode=4019');
                        }, 200);
                      }
                    </script>
                    """;
            context.route("**/*", route -> {
                if (listUrl.equals(route.request().url())) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody(html));
                } else route.abort();
            });
            var page = context.newPage();
            page.navigate(listUrl);
            var service = mock(ZhilianService.class);
            when(service.reserveDeliverAttempt(anyLong())).thenReturn(true);
            var worker = new ZhiLian(service);
            worker.setPage(page);
            worker.setConfig(new ZhilianConfig());

            var job = new ZhilianJobDataEntity();
            job.setId(202699L);
            job.setJobId("CCL20261215J99");
            job.setJobTitle("Java后端工程师");
            job.setCompanyName("某人力代招公司");
            job.setDeliveryStatus("未投递");

            org.springframework.test.util.ReflectionTestUtils.invokeMethod(worker, "tryDeliverOnModernSplitPane", job);
            assertEquals(Boolean.TRUE, page.evaluate("window.applied"),
                    "2026 真实分栏 DOM（summary 外 view-more、含薪资标题、代招公司名、侧栏推荐链接）应正常完成投递");
            verify(service, times(1)).markDeliveredById(202699L);

            // 审查阻断项 #1 真实浏览器 DOM 验证：JD 含“本岗位正在招聘，招满后停止招聘。”且有正常「立即投递」时绝不可误判停招；真实停招错误页必须识别
            String detailOpenUrl = "https://www.zhaopin.com/jobdetail/CC_OPEN_JD.htm";
            String detailClosedUrl = "https://www.zhaopin.com/jobdetail/CC_REAL_CLOSED.htm";
            page.route("**/*", route -> {
                String target = route.request().url();
                if (detailOpenUrl.equals(target)) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <!doctype html><body>
                            <div class="summary-planes__action">
                              <button class="a-button a--bordered a--filled">立即投递</button>
                            </div>
                            <div class="describtion-card__detail-content">
                              本岗位正在招聘，招满后停止招聘。
                            </div>
                            <aside class="recommend"><div>其他职位已停止招聘</div></aside>
                            """));
                } else if (detailClosedUrl.equals(target)) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <!doctype html><body>
                            <div class="job-detail-status">抱歉，该职位已停止招聘</div>
                            """));
                } else {
                    route.abort();
                }
            });
            page.navigate(detailOpenUrl);
            assertFalse(worker.isDetailJobClosedOnPage(page),
                    "正常在招岗位且 JD 包含「招满后停止招聘」条件描述时，绝不可误判为已停招");
            page.navigate(detailClosedUrl);
            assertTrue(worker.isDetailJobClosedOnPage(page),
                    "明确停招状态容器必须被正确识别为已停招");
        }
    }
}
