package com.zeqi.worker.liepin;

import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.service.LiepinService;
import com.zeqi.worker.utils.DeliveryBlock;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 用真实浏览器处理本地模拟详情页。整个上下文离线，任何未匹配的请求均拦截。 */
@EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
class LiepinDeliveryDomTest {
    private static final String JD = """
            <dl class="job-intro-container"><dd>协助开展日常运营工作，完成数据整理、活动策划、客户回访等工作。</dd></dl>
            """;
    private static final String CLOSED = "<div class='job-status'>该职位已暂停招聘</div>";
    private static final String CHAT = """
            <button onclick="window.clicks++;this.innerText='继续聊';document.querySelector('#receipt').className='__im_basic__header-wrap'">聊一聊</button>
            <div id="receipt">测试窗口</div>
            """;

    @Test
    void statusBelongsToCurrentJobEvenWithDescriptionAndLateControls() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext(new com.microsoft.playwright.Browser.NewContextOptions().setOffline(true))) {
            var job = new LiepinEntity();
            job.setJobId(75743832L);
            job.setJobLink("https://www.liepin.com/job/1975743832.shtml");
            job.setDeliveryStatus("未投递");
            var html = new AtomicReference<String>();
            context.route("**/*", route -> {
                if (!route.request().url().equals(job.getJobLink())) {
                    route.abort();
                    return;
                }
                route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                        .setBody("<!doctype html><script>window.clicks=0</script><main>" + html.get() + "</main>"));
            });
            var page = context.newPage();
            var service = mock(LiepinService.class);
            var worker = new Liepin();
            worker.setPage(page);
            worker.setConfig(new LiepinConfig());
            worker.setLiepinService(service);

            html.set("<aside class='recommend'><div class='job-status'>正在招聘</div></aside>"
                    + CLOSED + JD + "<section class='job-apply-container'>" + CHAT + "</section>");
            var closed = worker.deliverSingleJob(job);
            assertTrue(closed.skipped(), closed.message());
            assertFalse(closed.success());
            assertEquals(0, page.evaluate("window.clicks"));
            verify(service).markLiepinJobClosedWithoutTouchingUpdatedAt(job.getJobId());
            verify(service, never()).recordDeliverAttempt();

            html.set("<section class='job-apply-container'><div class='recommend'>" + CLOSED
                    + "<button onclick='window.clicks+=100'>聊一聊</button></div>"
                    + "<div class='job-status' hidden>职位已下线</div><div id='slot'></div></section>"
                    + JD + "<template id='late'>" + CHAT + "</template>"
                    + "<script>setTimeout(()=>slot.append(late.content.cloneNode(true)),3500)</script>");
            var active = worker.deliverSingleJob(job);
            assertTrue(active.success(), active.message());
            assertEquals(1, page.evaluate("window.clicks"));
            verify(service).recordDeliverAttempt();
            verify(service).markDelivered(job.getJobId());

            html.set(JD + "<script>setTimeout(()=>document.querySelector('main').insertAdjacentHTML('afterbegin',"
                    + "\"<div class='job-status'>职位已下线</div>\"),3400)</script>");
            assertTrue(worker.deliverSingleJob(job).skipped());
            html.set("<div class='captcha-modal'>请完成安全验证</div>" + CLOSED + JD);
            assertEquals(DeliveryBlock.VERIFICATION_REQUIRED, worker.deliverSingleJob(job).block());
            html.set("<div class='login-dialog'>请登录</div>" + CLOSED + JD);
            assertEquals(DeliveryBlock.LOGIN_REQUIRED, worker.deliverSingleJob(job).block());

            html.set("""
                    <section class="job-apply-container" style="padding-top:3000px">
                      <button id="original" onclick="window.clicks++">聊一聊</button>
                    </section>
                    <script>
                      window.addEventListener('scroll', () => {
                        document.querySelector('#original').outerHTML =
                          '<button onclick="window.clicks+=100">聊一聊</button>';
                      }, {once:true});
                    </script>
                    """);
            var replaced = worker.deliverSingleJob(job);
            assertFalse(replaced.success());
            assertEquals(0, page.locator("#original").count());
            assertEquals(0, page.evaluate("window.clicks"));

            html.set("<section class='job-apply-container'><button disabled>聊一聊</button></section>"
                    + "<div class='job-description'>负责处理职位已下线的投诉，维护招聘信息</div>");
            var missing = worker.deliverSingleJob(job);
            assertFalse(missing.skipped());
            assertFalse(missing.success());
            assertEquals("未投递", missing.deliveryStatus());
            assertTrue(missing.message().contains("不可用"), missing.message());

            html.set("<div class='job-status'><span>该职位</span><span>已暂停</span><span>招聘</span></div>"
                    + JD + "<section class='job-apply-container'>" + CHAT + "</section>");
            var splitStatus = worker.deliverSingleJob(job);
            assertTrue(splitStatus.skipped(), splitStatus.message());
            assertEquals(0, page.evaluate("window.clicks"));

            html.set("<section class='job-apply-container'><span>该职位</span><span>已关闭</span>" + CHAT + "</section>" + JD);
            var splitInAction = worker.deliverSingleJob(job);
            assertTrue(splitInAction.skipped(), splitInAction.message());
            assertEquals(0, page.evaluate("window.clicks"));

            verify(service, times(4)).markLiepinJobClosedWithoutTouchingUpdatedAt(job.getJobId());
            verify(service, times(1)).recordDeliverAttempt();
            verify(service, times(1)).markDelivered(job.getJobId());
            verify(service, never()).syncAlreadyDelivered(anyLong());
        }
    }

    @Test
    void live2026SplitPaneDomSwitchesDetailAndChatsOnRightCard() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext(new com.microsoft.playwright.Browser.NewContextOptions().setOffline(true))) {
            String listUrl = "https://www.liepin.com/zhaopin/?city=010&dq=010&key=Java&currentPage=0";
            String html = """
                    <!doctype html><body>
                    <div class="job-card-pc-container" style="display:none"></div>
                    <div class="job-card-pc-container search-job-card"
                         data-tlg-ext="%7B%22jobId%22%3A%2287302475%22%7D"
                         onclick="switchDetail('87302475', '2')">直招Java</div>
                    <div class="job-card-pc-container search-job-card"
                         data-tlg-ext="%7B%22jobId%22%3A%2282499581%22%7D"
                         onclick="switchDetail('82499581', '1')">猎头Java</div>
                    <div class="search-job-detail-card" data-status="ready" data-job-id="87302475"
                         data-job-kind="2" data-tlg-scm="cid=2_87302475&scene=search">
                      <button type="button" data-tlg-elem-id="c_pc_search_job_detail_card_chat_btn"
                              data-tlg-scm="cid=2_87302475&scene=search"
                              onclick="window.chatClicks++;this.innerText='继续聊'">聊一聊</button>
                    </div>
                    <script>
                      window.chatClicks = 0;
                      function switchDetail(id, kind) {
                        const pane = document.querySelector('.search-job-detail-card');
                        pane.setAttribute('data-status', 'loading');
                        setTimeout(() => {
                          pane.setAttribute('data-job-id', id);
                          pane.setAttribute('data-job-kind', kind);
                          pane.setAttribute('data-tlg-scm', 'cid=' + kind + '_' + id + '&scene=search');
                          const btn = pane.querySelector('[data-tlg-elem-id="c_pc_search_job_detail_card_chat_btn"]');
                          btn.setAttribute('data-tlg-scm', 'cid=' + kind + '_' + id + '&scene=search');
                          btn.innerText = '聊一聊';
                          pane.setAttribute('data-status', 'ready');
                        }, 150);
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
            var worker = new Liepin();
            worker.setPage(page);

            var detailPane = page.locator(Locators.DETAIL_SPLIT_CARD + ":visible");
            assertTrue(worker.matchesSplitDetailCard(detailPane, 87302475L));
            assertNotNull(worker.findSplitDetailChatButton(detailPane, 87302475L));
            assertNull(worker.findSplitDetailChatButton(detailPane, 82499581L));

            var headhunterCard = worker.resolveVerifiedCardForJob(0, 82499581L);
            assertNotNull(headhunterCard);
            headhunterCard.click();
            page.waitForTimeout(300);
            assertTrue(worker.matchesSplitDetailCard(detailPane, 82499581L));
            var hhBtn = worker.findSplitDetailChatButton(detailPane, 82499581L);
            assertNotNull(hhBtn);
            assertEquals("聊一聊", hhBtn.textContent().trim());

            // 1. 推荐区按钮与无岗位标识按钮绝不能被选中；2. 面板显示停招时绝不能选中聊一聊按钮
            page.evaluate("""
                    () => {
                      const pane = document.querySelector('.search-job-detail-card');
                      pane.innerHTML = `
                        <div class="recommend">
                          <button type="button" data-tlg-elem-id="c_pc_search_job_detail_card_chat_btn"
                                  data-tlg-scm="cid=1_82499581&scene=recommend">聊一聊</button>
                          <button type="button">聊一聊</button>
                        </div>
                        <div class="job-apply-container">
                          <button type="button">聊一聊</button>
                        </div>
                      `;
                    }
                    """);
            assertNull(worker.findSplitDetailChatButton(detailPane, 82499581L),
                    "推荐区域按钮与缺少岗位标识的按钮均不可被选中");

            page.evaluate("""
                    () => {
                      const pane = document.querySelector('.search-job-detail-card');
                      pane.innerHTML = `
                        <div class="job-status">该职位已暂停招聘</div>
                        <button type="button" data-tlg-elem-id="c_pc_search_job_detail_card_chat_btn"
                                data-tlg-scm="cid=1_82499581&scene=search">聊一聊</button>
                      `;
                    }
                    """);
            assertTrue(worker.isClosedOrPausedSplitDetailCard(detailPane));
            assertNull(worker.findSplitDetailChatButton(detailPane, 82499581L),
                    "分栏同时显示停招与聊一聊按钮时必须拦截返回 null");

            // 审查阻断项 #3 真实浏览器 DOM 验证：原下标 0 为别名 1982499581，下标 1 为精确 ID 82499581 -> 必须精确命中后者
            page.evaluate("""
                    () => {
                      document.body.innerHTML = `
                        <div class="job-card-pc-container" data-tlg-scm="jobId=1982499581">别名卡</div>
                        <div class="job-card-pc-container" data-tlg-scm="jobId=82499581">精确卡</div>
                      `;
                    }
                    """);
            var resolved = worker.resolveVerifiedCardForJob(0, 82499581L);
            assertNotNull(resolved);
            assertEquals("精确卡", resolved.textContent().trim(),
                    "全页存在精确 ID 卡片时，绝不可被原下标的别名卡片抢先命中");
        }
    }
}
