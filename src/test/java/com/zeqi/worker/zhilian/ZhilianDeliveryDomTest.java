package com.zeqi.worker.zhilian;

import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.service.ZhilianService;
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
}
