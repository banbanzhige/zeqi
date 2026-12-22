package com.zeqi.worker.service;

import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.scoring.platform.LiepinPlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.liepin.Liepin;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.manager.PlaywrightManager;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.ObjectProvider;

import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

@EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
class LiepinBatchDeliveryTest {
    private static LiepinEntity job(long id) {
        var job = new LiepinEntity();
        job.setJobId(id);
        job.setJobLink("https://www.liepin.com/job/" + id + ".shtml");
        job.setDeliveryStatus("未投递");
        return job;
    }

    private static ManualBatchDeliverService.BatchDeliverItemRequest item(long id) {
        return new ManualBatchDeliverService.BatchDeliverItemRequest(
                id, "模拟岗位", "模拟公司", null, null, null, null, null, null, null);
    }

    private static ManualBatchDeliverService.BatchDeliverSnapshot finish(ManualBatchDeliverService batch)
            throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(30);
        while (System.nanoTime() < deadline) {
            var state = batch.getStatus("liepin");
            if (!"RUNNING".equals(state.state())) return state;
            Thread.sleep(50);
        }
        return fail("猎聘队列未在预期时间内结束");
    }

    @Test
    @SuppressWarnings("unchecked")
    void twoClosedJobsAllowTheNextJobAndStopCancelsPendingChat() throws Exception {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext(new Browser.NewContextOptions().setOffline(true))) {
            var pending = new CountDownLatch(1);
            String jd = "<dl class='job-intro-container'><dd>负责本部门的行政事务、运营活动、客户回访和日常维护工作。</dd></dl>";
            String chat = "<section class='job-apply-container'><button onclick=\"this.innerText='继续聊';"
                    + "document.body.insertAdjacentHTML('beforeend','<div class=__im_basic__header-wrap>回执</div>')\">聊一聊</button></section>";
            var responses = Map.of(
                    job(100001L).getJobLink(), "<div class='job-status'>职位已下线</div>" + jd + chat,
                    job(100002L).getJobLink(), "<div class='job-apply-content'>已停止招聘</div>" + jd,
                    job(100003L).getJobLink(), jd + chat,
                    job(100004L).getJobLink(), "<div id='waiting'>加载中</div><template id='late'>" + chat
                            + "</template><script>setTimeout(()=>waiting.replaceWith(late.content.cloneNode(true)),2600)</script>");
            context.route("**/*", route -> {
                String url = route.request().url();
                if (!responses.containsKey(url)) { route.abort(); return; }
                route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8")
                        .setBody("<!doctype html><main>" + responses.get(url) + "</main>"));
                if (url.equals(job(100004L).getJobLink())) pending.countDown();
            });
            var manager = mock(PlaywrightManager.class);
            var page = context.newPage();
            when(manager.preservePlatformPageIfUserBrowsing("liepin")).thenReturn(page);
            when(manager.isLoggedIn("liepin")).thenReturn(true);
            doAnswer(i -> ((Callable<?>) i.getArgument(1)).call()).when(manager)
                    .callTrackingLoginExpiry(eq("liepin"), any(), any());
            var db = mock(LiepinService.class);
            when(db.getLiepinJobById(anyLong())).thenAnswer(i -> job(i.getArgument(0)));
            ObjectProvider<Liepin> provider = mock(ObjectProvider.class);
            when(provider.getObject()).thenAnswer(i -> {
                var worker = new Liepin();
                worker.setLiepinService(db);
                return worker;
            });
            var settings = mock(ConfigService.class);
            when(settings.getLiepinConfig()).thenReturn(new LiepinConfig());
            var service = new LiepinJobService(manager, settings, provider, db, mock(PlatformRiskCooldown.class));
            var adapter = mock(PlatformJobAdapter.class);
            when(adapter.capabilities()).thenReturn(PlatformCapabilities.builder().supportsSingleDeliver(true).build());
            when(adapter.platform()).thenReturn("liepin");
            when(adapter.getJobById(anyLong())).thenAnswer(i -> LiepinPlatformJobAdapter.toCanonical(job(i.getArgument(0))));
            var executor = new PlatformDeliveryExecutors().liepinDeliveryExecutor(service, db);
            var batch = new ManualBatchDeliverService(List.of(executor),
                    new PlatformJobAdapterRegistry(List.of(adapter)), mock(ApplicationTrackerService.class));
            try {
                batch.startBatch("liepin", List.of(item(100001), item(100002), item(100003)));
                var done = finish(batch);
                assertEquals("COMPLETED", done.state());
                assertEquals(List.of("SKIPPED", "SKIPPED", "SUCCESS"),
                        done.items().stream().map(ManualBatchDeliverService.BatchDeliverItemStatus::status).toList());
                verify(db).markLiepinJobClosedWithoutTouchingUpdatedAt(100001L);
                verify(db).markLiepinJobClosedWithoutTouchingUpdatedAt(100002L);
                verify(db).markDelivered(100003L);
                var run = batch.startBatch("liepin", List.of(item(100004), item(100003)));
                assertTrue(pending.await(6, TimeUnit.SECONDS));
                batch.stopBatch("liepin", run.runId());
                var stopped = finish(batch);
                assertEquals("STOPPED", stopped.state());
                assertEquals(2, stopped.skippedCount());
                verify(db, times(1)).recordDeliverAttempt();
                verify(db, times(1)).markDelivered(anyLong());
            } finally {
                batch.shutdown();
            }
        }
    }
}
