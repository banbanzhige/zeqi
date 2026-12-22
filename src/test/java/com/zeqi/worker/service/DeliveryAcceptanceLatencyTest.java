package com.zeqi.worker.service;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.microsoft.playwright.*;
import com.sun.net.httpserver.HttpServer;
import com.zeqi.application.scoring.controller.ManualBatchDeliverController;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import org.apache.ibatis.mapping.Environment;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 回环模拟确认窗 + 真实受理控制器、SQLite、图片指纹；回执由本机假执行器产生。 */
@EnabledIfEnvironmentVariable(named = "ZEQI_QUEUE_BENCHMARK", matches = "true")
class DeliveryAcceptanceLatencyTest {
    private static final List<String> SOURCES = List.of("gxrc", "wpin", "soe");
    private static final int JOBS_PER_SCAN = 6;
    private final ObjectMapper mapper = new ObjectMapper();

    @Test
    void localClickToReceiptAndClose(@TempDir Path temp) throws Exception {
        var db = new SQLiteDataSource();
        db.setUrl("jdbc:sqlite:" + temp.resolve("sample.db") + "?busy_timeout=5000&journal_mode=WAL");
        var sql = new JdbcTemplate(db);
        new ScoringSchemaInitializer(db).ensureSchema();
        // 计数与评分写入同一事务，回滚和未提交的结果均不计入压力样本。
        sql.execute("CREATE TABLE benchmark_writes(platform TEXT PRIMARY KEY, writes INTEGER NOT NULL)");
        for (String op : List.of("INSERT", "UPDATE")) {
            sql.execute("""
                    CREATE TRIGGER count_score_%s AFTER %s ON job_evaluation
                    WHEN NEW.eval_stage='PRE_SCREEN'
                    BEGIN
                        INSERT INTO benchmark_writes VALUES(NEW.platform,1)
                        ON CONFLICT(platform) DO UPDATE SET writes=writes+1;
                    END
                    """.formatted(op, op));
        }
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
        try (var driver = Playwright.create(new Playwright.CreateOptions().setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")))) {
            var page = driver.chromium().launch(new BrowserType.LaunchOptions().setHeadless(true)
                    .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME")))).newPage();
            page.route("**/*", route -> {
                if (route.request().url().startsWith(origin + "/")) route.resume(); else route.abort();
            });
            page.navigate(origin);
            for (int i = 0; i < 8; i++) measure(queue, page, i % 2 == 0);
            sampleGroups(queue, page, sql, List.of());
            measureWhileScoring(queue, page, db, sql);
            assertEquals(408, invoked.get());
        } finally {
            server.stop(0);
            queue.shutdown();
        }
    }

    private static void measureWhileScoring(ManualBatchDeliverService queue, Page page,
                                            SQLiteDataSource db, JdbcTemplate sql) throws Exception {
        var cfg = new MybatisConfiguration(new Environment("latency", new SpringManagedTransactionFactory(), db));
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(JobEvaluationMapper.class);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
        var profiles = session.getMapper(UserPreferenceProfileMapper.class);
        var tx = new DataSourceTransactionManager(db);
        var preferences = new PreferenceProfileService(profiles, null, null);
        ReflectionTestUtils.setField(preferences, "transactionManager", tx);
        var profile = preferences.createProfile(PreferenceProfileDto.builder().targetRoles(List.of("运营")).build(), true);
        var scorer = new PreScreenScoringService(null, session.getMapper(JobEvaluationMapper.class));
        ReflectionTestUtils.setField(scorer, "profileMapper", profiles);
        ReflectionTestUtils.setField(scorer, "transactionManager", tx);
        // 仅替代平台提供的输入。每轮走真实规则计算、版本复核和 Mapper 写事务。
        scorer.setAdapterRegistry(new PlatformJobAdapterRegistry(SOURCES.stream().map(platform -> {
            var source = mock(PlatformJobAdapter.class, withSettings().stubOnly());
            when(source.platform()).thenReturn(platform);
            List<CanonicalJob> jobs = new ArrayList<>();
            for (long i = 1; i <= JOBS_PER_SCAN; i++) {
                jobs.add(CanonicalJob.builder().platform(platform).id(i).jobKey(platform + "-" + i)
                        .jobName("运营专员" + i).salary("8-12K").companyName("样本公司").location("杭州").build());
            }
            when(source.listAllJobs()).thenReturn(List.copyOf(jobs));
            return source;
        }).toList()));

        var running = new AtomicBoolean(true);
        var ready = new CountDownLatch(SOURCES.size());
        var writers = new ArrayList<Future<?>>();
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                for (String platform : SOURCES) writers.add(tasks.submit(() -> {
                    boolean first = true;
                    while (running.get()) {
                        assertEquals(JOBS_PER_SCAN, scorer.rescoreAfterScan(platform, profile, 1L), platform);
                        if (first) {
                            ready.countDown();
                            first = false;
                        }
                        Thread.sleep(30);
                    }
                    return null;
                }));
                assertTrue(ready.await(15, TimeUnit.SECONDS), "各平台必须先提交一轮真实评分");
                sampleGroups(queue, page, sql, writers);
            } finally {
                running.set(false);
                // 不允许写入线程中途异常、测试却按空载计时通过。
                for (var writer : writers) writer.get(15, TimeUnit.SECONDS);
            }
        }
        assertEquals(SOURCES.size() * JOBS_PER_SCAN,
                sql.queryForObject("SELECT count(*) FROM job_evaluation WHERE eval_stage='PRE_SCREEN'", Integer.class));
    }

    private static void sampleGroups(ManualBatchDeliverService queue, Page page, JdbcTemplate sql,
                                     List<Future<?>> writers) throws Exception {
        for (boolean withImage : List.of(false, true)) {
            var before = writeCounts(sql);
            double[] samples = new double[100];
            for (int i = 0; i < samples.length; i++) {
                for (var writer : writers) if (writer.isDone()) writer.get();
                samples[i] = measure(queue, page, withImage);
            }
            Arrays.sort(samples);
            var writes = writeCounts(sql);
            for (String platform : SOURCES) {
                int delta = writes.getOrDefault(platform, 0) - before.getOrDefault(platform, 0);
                if (writers.isEmpty()) assertEquals(0, delta);
                else assertTrue(delta >= JOBS_PER_SCAN, platform + " 未在本组计时期间提交评分");
                writes.put(platform, delta);
            }
            System.out.printf(Locale.ROOT,
                    "queue-accept image=%s concurrentWrites=%s n=100 p50=%.1fms p95=%.1fms committedRows=%s%n",
                    withImage, !writers.isEmpty(), samples[49], samples[94], writes);
            assertTrue(samples[94] <= 200, "受理 P95 超过 200ms");
        }
    }

    private static Map<String, Integer> writeCounts(JdbcTemplate sql) {
        Map<String, Integer> counts = new TreeMap<>();
        sql.query("SELECT platform, writes FROM benchmark_writes", rs -> {
            counts.put(rs.getString(1), rs.getInt(2));
        });
        return counts;
    }

    private static double measure(ManualBatchDeliverService queue, Page page, boolean image) throws Exception {
        double elapsed = ((Number)page.evaluate("image => window.sample(image)", image)).doubleValue();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (queue.getStatus("boss").state().equals("RUNNING") && System.nanoTime() < deadline) Thread.sleep(5);
        assertEquals(1, queue.getStatus("boss").successCount());
        return elapsed;
    }
}
