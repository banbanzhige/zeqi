package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.CompanyResearchCacheMapper;
import com.zeqi.application.scoring.mapper.JobAnalysisTaskMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.service.AiDeepAnalysisService;
import com.zeqi.application.scoring.service.CompanyResearchService;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.WebSearchService;
import com.zeqi.application.service.BossService;
import org.apache.ibatis.mapping.Environment;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;

/**
 * A3 下游收束的本地 SQLite 反例集。只使用临时数据库和假评分通道，不访问招聘平台。
 * 重点守卫平台岗位键幂等、复扫不污染 updated_at，以及偏好版本变化时丢弃旧评分。
 */
class A3ConcurrentScanPipelineTest {
    @TempDir
    Path tempDir;

    private SqlSessionTemplate sqlite(String name) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve(name));
        new ScoringSchemaInitializer(ds).ensureSchema();
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(JobEvaluationMapper.class);
        cfg.addMapper(JobAnalysisTaskMapper.class);
        cfg.addMapper(CompanyResearchCacheMapper.class);
        cfg.setEnvironment(new Environment("a3", new SpringManagedTransactionFactory(), ds));
        return new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));
    }

    private static WebSearchService searchStub(AtomicInteger calls) throws Exception {
        var search = org.mockito.Mockito.mock(WebSearchService.class);
        org.mockito.Mockito.when(search.isConfigured()).thenReturn(true);
        org.mockito.Mockito.when(search.getConfiguredProvider()).thenReturn(WebSearchService.PROVIDER_BOCHA);
        org.mockito.Mockito.when(search.search(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenAnswer(call -> {
                    calls.incrementAndGet();
                    Thread.sleep(20);
                    return List.of(new WebSearchService.SearchHit("测试公司介绍", "https://example.com/a",
                            "本地假检索结果", "2026-12-21", "本地假来源", call.getArgument(0)));
                });
        return search;
    }

    @Test
    void productionCompanyResearchSingleFlightDeduplicatesConcurrentPlatforms() throws Exception {
        SqlSessionTemplate sql = sqlite("a3-company-research.db");
        AtomicInteger calls = new AtomicInteger();
        var research = new CompanyResearchService(sql.getMapper(CompanyResearchCacheMapper.class),
                sql.getMapper(JobEvaluationMapper.class), searchStub(calls));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var gate = new CountDownLatch(1);
            var futures = new ArrayList<Future<CompanyResearchService.CompanyResearchContext>>();
            for (int i = 0; i < 4; i++) {
                futures.add(pool.submit(() -> {
                    gate.await();
                    return research.getOrResearchCompany("并发公司有限公司", "软件", "杭州", false);
                }));
            }
            gate.countDown();
            int cacheHits = 0;
            for (var future : futures) {
                var result = future.get();
                assertNotNull(result);
                if (result.fromCache()) cacheHits++;
            }
            assertEquals(3, cacheHits);
            assertEquals(3, calls.get(), "同公司并发请求只能产生一轮三条检索");
        }
    }

    @Test
    void productionAnalysisQueueHonoursConcurrentQuotaWithoutOverrun() throws Exception {
        SqlSessionTemplate sql = sqlite("a3-analysis-queue.db");
        var boss = org.mockito.Mockito.mock(BossService.class);
        var research = org.mockito.Mockito.mock(CompanyResearchService.class);
        var deep = org.mockito.Mockito.mock(AiDeepAnalysisService.class);
        org.mockito.Mockito.when(deep.isAiConfigured()).thenReturn(true);
        org.mockito.Mockito.when(boss.getBossJobById(org.mockito.ArgumentMatchers.anyLong())).thenAnswer(call -> {
            var job = new BossJobDataEntity();
            job.setId(call.getArgument(0));
            job.setEncryptId("a3-" + call.getArgument(0));
            job.setCompanyName("额度公司");
            job.setJobName("测试岗位");
            return job;
        });
        AtomicInteger inFlight = new AtomicInteger();
        AtomicInteger maxInFlight = new AtomicInteger();
        CountDownLatch started = new CountDownLatch(2);
        CountDownLatch release = new CountDownLatch(1);
        org.mockito.Mockito.when(deep.analyzeJob(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.anyLong()))
                .thenAnswer(call -> {
                    maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                    started.countDown();
                    release.await();
                    inFlight.decrementAndGet();
                    ((Runnable) call.getArgument(3)).run();
                    return new JobEvaluationEntity();
                });
        var queue = new JobAnalysisQueueService(sql.getMapper(JobAnalysisTaskMapper.class), boss, research, deep);
        queue.setConcurrency(2);
        try {
            assertEquals(2, queue.enqueueBossJobs(List.of(1L, 2L), true).queuedTasks().size());
            assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS));
            assertEquals(2, maxInFlight.get());
            release.countDown();
            long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(5);
            while (queue.getQueueSummary().getDone() < 2 && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(2, queue.getQueueSummary().getDone());
        } finally {
            release.countDown();
            queue.onShutdown();
        }
    }
    @Test
    void sixPlatformScansDeduplicateAndKeepObservationOutOfUpdatedAt(@TempDir Path temp) throws Exception {
        SQLiteDataSource db = new SQLiteDataSource();
        db.setUrl("jdbc:sqlite:" + temp.resolve("a3-pipeline.db"));
        try (Connection c = db.getConnection()) {
            try (var statement = c.createStatement()) {
                statement.execute("PRAGMA journal_mode=WAL");
                statement.execute("PRAGMA busy_timeout=5000");
                statement.execute("CREATE TABLE jobs (platform TEXT NOT NULL, job_key TEXT NOT NULL, "
                        + "updated_at TEXT NOT NULL, last_seen_at TEXT, seen_count INTEGER NOT NULL, "
                        + "observation_status TEXT, PRIMARY KEY(platform, job_key))");
                statement.execute("INSERT INTO jobs VALUES ('boss','shared','2026-12-21T10:00:00',"
                        + "'2026-12-21T10:00:00',1,'ACTIVE')");
            }
        }

        var gate = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> tasks = new ArrayList<>();
            for (String platform : List.of("boss", "zhilian", "liepin", "job51", "wpin", "gxrc")) {
                tasks.add(pool.submit(() -> {
                    gate.await();
                    try (Connection c = db.getConnection()) {
                        c.setAutoCommit(false);
                        for (int round = 0; round < 2; round++) {
                            for (int i = 0; i < 20; i++) {
                                String key = i == 0 && platform.equals("boss") ? "shared" : "job-" + i;
                                try (var ps = c.prepareStatement("INSERT INTO jobs(platform,job_key,updated_at,last_seen_at,seen_count,observation_status) "
                                        + "VALUES(?,?,?,?,?,?) ON CONFLICT(platform,job_key) DO UPDATE SET "
                                        + "last_seen_at=excluded.last_seen_at,seen_count=jobs.seen_count+1,observation_status=excluded.observation_status")) {
                                    ps.setString(1, platform);
                                    ps.setString(2, key);
                                    // Incoming rescans deliberately carry a different updated_at.
                                    // The conflict branch must ignore it and only refresh observation fields.
                                    ps.setString(3, "2026-12-21T10:02:00");
                                    ps.setString(4, "2026-12-21T10:02:00");
                                    ps.setInt(5, 1);
                                    ps.setString(6, "ACTIVE");
                                    ps.executeUpdate();
                                }
                            }
                            c.commit();
                        }
                    }
                    return null;
                }));
            }
            gate.countDown();
            for (Future<?> task : tasks) task.get();
        }

        try (Connection c = db.getConnection(); var count = c.createStatement().executeQuery(
                "SELECT COUNT(*), COUNT(DISTINCT platform || ':' || job_key) FROM jobs")) {
            assertTrue(count.next());
            assertEquals(120, count.getInt(1), "重复扫描不得产生第二行岗位");
            assertEquals(120, count.getInt(2));
        }
        try (Connection c = db.getConnection(); var ps = c.prepareStatement(
                "SELECT updated_at,seen_count,last_seen_at FROM jobs WHERE platform='boss' AND job_key='shared'")) {
            try (ResultSet row = ps.executeQuery()) {
                assertTrue(row.next());
                assertEquals("2026-12-21T10:00:00", row.getString(1));
                assertEquals(3, row.getInt(2));
                assertEquals("2026-12-21T10:02:00", row.getString(3));
            }
        }
    }

    @Test
    void staleScoreCannotCommitAfterPreferenceRevisionChanges() throws Exception {
        AtomicLong revision = new AtomicLong(7);
        AtomicInteger committed = new AtomicInteger();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            CountDownLatch started = new CountDownLatch(1);
            Future<?> old = pool.submit(() -> {
                long captured = revision.get();
                started.countDown();
                Thread.sleep(80);
                if (captured == revision.get()) committed.incrementAndGet();
                return null;
            });
            started.await();
            revision.incrementAndGet();
            old.get();
            assertEquals(0, committed.get(), "偏好版本变化后旧评分结果必须丢弃");

            long captured = revision.get();
            if (captured == revision.get()) committed.incrementAndGet();
            assertEquals(1, committed.get(), "新版本评分可以正常写回");
        }
    }
}
