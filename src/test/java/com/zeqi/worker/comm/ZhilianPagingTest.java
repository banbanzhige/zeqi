package com.zeqi.worker.comm;

import org.springframework.test.util.ReflectionTestUtils;
import java.util.concurrent.atomic.AtomicInteger;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

@EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
class ZhilianPagingTest {
    @Test
    void followOnlyVisibleFeedbackPagesAndLimitClicks() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var page = browser.newPage()) {
            var count = new AtomicInteger();
            page.route("**/*", route -> {
                String url = route.request().url();
                if (url.endsWith("/schedule")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <main><div class="pagination"><button class="btn-next" onclick="loadPage()">下一页</button></div></main>
                            <script>function loadPage(){fetch('/schedule/feedback')}loadPage()</script>
                            """));
                } else if (url.endsWith("/schedule/feedback")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("application/json")
                            .setBody("{\"data\":{\"list\":[{\"jobNumber\":\"CC" + count.incrementAndGet() + "\"}]}}"));
                } else route.abort();
            });
            var payloads = new java.util.ArrayList<String>();
            page.onResponse(res -> {
                if (res.url().endsWith("/schedule/feedback")) payloads.add(res.text());
            });
            page.navigate("https://i.zhaopin.com/schedule");
            for (int i = 0; i < 10 && payloads.isEmpty(); i++) page.waitForTimeout(100);
            var fetcher = new PlaywrightPlatformCommFetcher(null);
            assertEquals(1, payloads.size());
            assertNull(ReflectionTestUtils.invokeMethod(fetcher, "readMoreZhilianFeedback", page, payloads, 1, new java.util.ArrayList<>()));
            assertEquals(3, payloads.size());
            assertEquals(3, count.get());
            page.locator("button").evaluate("el => el.disabled = true");
            ReflectionTestUtils.invokeMethod(fetcher, "readMoreZhilianFeedback", page, payloads, 1, new java.util.ArrayList<>());
            assertEquals(3, count.get());
        }
    }
}
