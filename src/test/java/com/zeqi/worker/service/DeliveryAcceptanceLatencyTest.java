package com.zeqi.worker.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.*;
import com.sun.net.httpserver.HttpServer;
import com.zeqi.application.scoring.controller.ManualBatchDeliverController;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 回环模拟确认窗 + 真实受理控制器、SQLite、图片指纹；回执由本机假执行器产生。 */
@EnabledIfEnvironmentVariable(named = "ZEQI_QUEUE_BENCHMARK", matches = "true")
class DeliveryAcceptanceLatencyTest {
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void localClickToReceiptAndClose(@TempDir Path temp) throws Exception {
        var db = new SQLiteDataSource();
        db.setUrl("jdbc:sqlite:" + temp.resolve("sample.db") + "?busy_timeout=5000&journal_mode=WAL");
        var sql = new JdbcTemplate(db);
        sql.execute("CREATE TABLE sample_scores (platform TEXT PRIMARY KEY, score INTEGER)");
        var image = temp.resolve("sample.bin");
        Files.write(image, new byte[1024 * 1024]);
        var snapshot = new ResumeResolutionService.ResolvedResumeSnapshot(1L, "样本", "ACTIVE_RESUME",
                "", "", "", 1L, image, null, List.of());
        var resolver = mock(ResumeResolutionService.class);
        when(resolver.resolve(any(ResumeResolutionService.ResumeContext.class))).thenReturn(snapshot);
        var adapter = mock(PlatformJobAdapter.class);
        when(adapter.capabilities()).thenReturn(PlatformCapabilities.builder().supportsSingleDeliver(true).build());
        when(adapter.platform()).thenReturn("boss");
        when(adapter.getJobById(anyLong())).thenAnswer(call -> {
            long id = call.getArgument(0);
            return CanonicalJob.builder().platform("boss").id(id).jobKey("sample-" + id).build();
        });
        var invoked = new AtomicInteger();
        var queue = DeliveryTestFixture.create((platform, item) -> {
            invoked.incrementAndGet();
            try { Thread.sleep(125); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            return Map.of("success", true, "imageResumeStatus", item.sendImgResume() ? "SENT" : "NOT_REQUESTED");
        }, p -> 10, null, 0, 0, new PlatformJobAdapterRegistry(List.of(adapter)), mock(ApplicationTrackerService.class));
        ReflectionTestUtils.setField(queue, "dataSource", db);
        ReflectionTestUtils.setField(queue, "resumeResolver", resolver);
        queue.recoverJournal();
        var api = new ManualBatchDeliverController(queue);
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String origin = "http://127.0.0.1:" + server.getAddress().getPort();
        String selection = mapper.writeValueAsString(snapshot.preview().selection());
        server.createContext("/", exchange -> {
            try (exchange) {
                String path = exchange.getRequestURI().getPath();
                byte[] bytes;
                if (path.equals("/")) {
                    bytes = """
                            <dialog><button>确认</button></dialog>
                            <script>
                            const dialog = document.querySelector('dialog')
                            let i = 0
                            window.sample = image => new Promise((resolve, reject) => {
                              dialog.showModal()
                              const button = dialog.querySelector('button')
                              button.onclick = async () => {
                                const start = performance.now()
                                const id = ++i
                                try {
                                  const res = await fetch('/enqueue', {method:'POST', body:JSON.stringify({
                                    requestId:'latency-' + id, jobId:id, trackId:1, customGreeting:'模拟',
                                    expectedResume:SELECTION, sendImgResume:image
                                  })})
                                  const data = await res.json()
                                  if (!data.success || data.receipt?.jobId !== id) return reject(Error(data.message || '缺少凭据'))
                                  dialog.close()
                                  resolve(performance.now() - start)
                                } catch (e) {reject(e)}
                              }
                              button.click()
                            })
                            </script>
                            """.replace("SELECTION", selection).getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().add("Content-Type", "text/html;charset=UTF-8");
                } else if (path.equals("/enqueue") && "POST".equals(exchange.getRequestMethod())
                        && origin.equals(exchange.getRequestHeaders().getFirst("Origin"))) {
                    Map<String,Object> body = mapper.readValue(exchange.getRequestBody(), new com.fasterxml.jackson.core.type.TypeReference<>() {});
                    bytes = mapper.writeValueAsBytes(api.enqueue("boss", body).getBody());
                    exchange.getResponseHeaders().add("Content-Type", "application/json");
                } else { exchange.sendResponseHeaders(404, -1); return; }
                exchange.sendResponseHeaders(200, bytes.length);
                exchange.getResponseBody().write(bytes);
            }
        });
        server.start();
        var load = new AtomicBoolean();
        var jobs = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();
        try (var driver = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")))) {
            var page = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                    .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME")))).newPage();
            page.route("**/*", route -> {
                if (route.request().url().startsWith(origin + "/")) route.resume(); else route.abort();
            });
            page.navigate(origin);
            for (int i = 0; i < 8; i++) measure(queue, page, i % 2 == 0);
            for (boolean concurrent : List.of(false, true)) {
                if (concurrent) {
                    load.set(true);
                    for (String key : List.of("gxrc", "wpin", "soe")) jobs.submit(() -> {
                        while (load.get()) {
                            sql.update("INSERT OR REPLACE INTO sample_scores(platform,score) VALUES(?,?)", key, 85);
                            Thread.sleep(30);
                        }
                        return null;
                    });
                }
                for (boolean withImage : List.of(false, true)) {
                    double[] samples = new double[100];
                    for (int i = 0; i < samples.length; i++) samples[i] = measure(queue, page, withImage);
                    Arrays.sort(samples);
                    System.out.printf(Locale.ROOT, "queue-accept image=%s concurrentWrites=%s n=100 p50=%.1fms p95=%.1fms%n",
                            withImage, concurrent, samples[49], samples[94]);
                    assertTrue(samples[94] <= 200);
                }
            }
            assertEquals(408, invoked.get());
        } finally {
            load.set(false);
            jobs.close();
            server.stop(0);
            queue.shutdown();
        }
    }

    private static double measure(ManualBatchDeliverService queue, Page page, boolean image) throws Exception {
        double elapsed = ((Number)page.evaluate("image => window.sample(image)", image)).doubleValue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queue.getStatus("boss").state().equals("RUNNING") && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(1, queue.getStatus("boss").successCount());
        return elapsed;
    }
}
