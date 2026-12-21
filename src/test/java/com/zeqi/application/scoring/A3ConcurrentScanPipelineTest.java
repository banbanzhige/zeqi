package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.gxrc.entity.GxrcJobEntity;
import com.zeqi.application.gxrc.mapper.GxrcJobMapper;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.mapper.BossJobDataMapper;
import com.zeqi.application.mapper.Job51Mapper;
import com.zeqi.application.mapper.LiepinMapper;
import com.zeqi.application.mapper.ZhilianJobDataMapper;
import com.zeqi.application.notification.channel.NotificationChannelSender;
import com.zeqi.application.notification.dto.NotificationModels;
import com.zeqi.application.notification.dto.NotificationModels.NotificationMessage;
import com.zeqi.application.notification.dto.NotificationModels.NotificationPolicyDto;
import com.zeqi.application.notification.dto.NotificationModels.SendResult;
import com.zeqi.application.notification.entity.NotificationChannelEntity;
import com.zeqi.application.notification.mapper.NotificationChannelMapper;
import com.zeqi.application.notification.mapper.NotificationDeliveryLogMapper;
import com.zeqi.application.notification.service.NotificationDispatchService;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.CompanyResearchCacheMapper;
import com.zeqi.application.scoring.mapper.JobAnalysisTaskMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.AiDeepAnalysisService;
import com.zeqi.application.scoring.service.CompanyResearchService;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.scoring.service.WebSearchService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.mapper.WpinJobMapper;
import com.zeqi.application.wpin.service.WpinService;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;
import org.sqlite.SQLiteErrorCode;
import org.sqlite.SQLiteException;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * A3 下游收束的生产级本地 SQLite 并发集成测试。
 * 全部走真实业务 Service、真实 MyBatis Mapper 与 WAL SQLite 临时库，不访问真实招聘平台或外网。
 */
class A3ConcurrentScanPipelineTest {
    private static final String HISTORICAL_TS = "2026-12-01T08:00:00";

    @TempDir
    Path tempDir;

    private record SqliteFixture(SQLiteDataSource ds, SqlSessionTemplate sql) {}

    private SqliteFixture sqlite(String name) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve(name) + "?busy_timeout=5000&journal_mode=WAL");
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("""
                    CREATE TABLE IF NOT EXISTS boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT, encrypt_user_id TEXT, company_name TEXT, job_name TEXT,
                        salary TEXT, location TEXT, experience TEXT, degree TEXT,
                        hr_name TEXT, hr_position TEXT, hr_active_status TEXT,
                        delivery_status TEXT DEFAULT '未投递', job_description TEXT, job_url TEXT,
                        recruitment_status TEXT, company_address TEXT, industry TEXT, introduce TEXT,
                        financing_stage TEXT, company_scale TEXT,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS zhilian_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        job_id TEXT, job_title TEXT, job_link TEXT, salary TEXT, location TEXT,
                        experience TEXT, degree TEXT, company_name TEXT,
                        create_time TEXT, update_time TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS liepin_data (
                        job_id BIGINT PRIMARY KEY, job_title TEXT, job_link TEXT, job_salary_text TEXT,
                        job_area TEXT, job_edu_req TEXT, job_exp_req TEXT, job_publish_time TEXT,
                        comp_id BIGINT, comp_name TEXT, comp_industry TEXT, comp_scale TEXT,
                        hr_id TEXT, hr_name TEXT, hr_title TEXT, hr_im_id TEXT,
                        delivered INTEGER DEFAULT 0, create_time TEXT, update_time TEXT
                    )
                    """);
            s.execute("""
                    CREATE TABLE IF NOT EXISTS job51_data (
                        job_id BIGINT PRIMARY KEY, job_title TEXT, job_link TEXT, job_salary_text TEXT,
                        job_area TEXT, job_edu_req TEXT, job_exp_req TEXT, job_publish_time TEXT,
                        comp_id BIGINT, comp_name TEXT, comp_industry TEXT, comp_scale TEXT,
                        hr_id TEXT, hr_name TEXT, hr_title TEXT,
                        delivered INTEGER DEFAULT 0, create_time TEXT, update_time TEXT
                    )
                    """);
        }
        new ScoringSchemaInitializer(ds).ensureSchema();
        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(BossJobDataMapper.class);
        cfg.addMapper(ZhilianJobDataMapper.class);
        cfg.addMapper(LiepinMapper.class);
        cfg.addMapper(Job51Mapper.class);
        cfg.addMapper(WpinJobMapper.class);
        cfg.addMapper(GxrcJobMapper.class);
        cfg.addMapper(JobEvaluationMapper.class);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(JobAnalysisTaskMapper.class);
        cfg.addMapper(CompanyResearchCacheMapper.class);
        cfg.addMapper(NotificationChannelMapper.class);
        cfg.addMapper(NotificationDeliveryLogMapper.class);
        cfg.setEnvironment(new Environment("a3", new SpringManagedTransactionFactory(), ds));
        return new SqliteFixture(ds, new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg)));
    }

    @Test
    void sixPlatformRealServicesConcurrentRescanDeduplicatesAndPreservesUpdatedAt() throws Exception {
        var fix = sqlite("a3-six-platform-upsert.db");
        var ds = fix.ds();
        var sql = fix.sql();

        var bossService = new BossService(null, null, null, null, sql.getMapper(BossJobDataMapper.class), ds);
        var zhilianService = new ZhilianService(null, null, sql.getMapper(ZhilianJobDataMapper.class), ds);
        var liepinService = new LiepinService(null, null, sql.getMapper(LiepinMapper.class), ds);
        var job51Service = new Job51Service(null, null, sql.getMapper(Job51Mapper.class), ds);
        var wpinService = new WpinService(sql.getMapper(WpinJobMapper.class), null, null);
        var gxrcService = new GxrcService(sql.getMapper(GxrcJobMapper.class), null, null);

        // 1. 预置 6 个平台的初始岗位，再将所有表的 updated_at / update_time 回拨到历史时间 2026-12-01T08:00:00
        long bossSharedId;
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("""
                    INSERT INTO boss_data(encrypt_id, company_name, job_name, salary, location,
                        first_seen_at, last_seen_at, seen_count, observation_status, created_at, updated_at)
                    VALUES('boss-shared-1', '测试企业', '运营经理', '15-20K', '杭州',
                        '2026-12-01T08:00:00', '2026-12-01T08:00:00', 1, 'ACTIVE', '2026-12-01T08:00:00', '2026-12-01T08:00:00')
                    """);
            try (ResultSet rs = s.executeQuery("SELECT id FROM boss_data WHERE encrypt_id='boss-shared-1'")) {
                assertTrue(rs.next());
                bossSharedId = rs.getLong(1);
            }
        }
        ZhilianJobDataEntity zlSeed = zhilianJob("zl-shared-1", "运营经理");
        assertTrue(zhilianService.upsertObservedJob(zlSeed, "运营", false).isNew());

        LiepinEntity lpSeed = liepinJob(500001L, "运营经理");
        assertTrue(liepinService.upsertObservedJob(lpSeed, "运营", false).isNew());

        Job51Entity j51Seed = job51Job(600001L, "运营经理");
        assertTrue(job51Service.upsertObservedJob(j51Seed, "运营", false).isNew());

        WpinJobEntity wpSeed = wpinJob("900001", "海外运营");
        assertTrue(wpinService.upsertJob(wpSeed, false, List.of(1L), "运营").insertedNew());

        String gxSharedGuid = "a3000000000000000000000000000000";
        GxrcJobEntity gxSeed = gxrcJob(gxSharedGuid, "南宁运营");
        assertTrue(gxrcService.upsertJob(gxSeed, false, List.of(1L), "运营").insertedNew());

        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.executeUpdate("UPDATE zhilian_data SET update_time='" + HISTORICAL_TS + "', last_seen_at='" + HISTORICAL_TS + "'");
            s.executeUpdate("UPDATE liepin_data SET update_time='" + HISTORICAL_TS + "', last_seen_at='" + HISTORICAL_TS + "'");
            s.executeUpdate("UPDATE job51_data SET update_time='" + HISTORICAL_TS + "', last_seen_at='" + HISTORICAL_TS + "'");
            s.executeUpdate("UPDATE wpin_data SET updated_at='" + HISTORICAL_TS + "', last_seen_at='" + HISTORICAL_TS + "'");
            s.executeUpdate("UPDATE gxrc_data SET updated_at='" + HISTORICAL_TS + "', last_seen_at='" + HISTORICAL_TS + "'");
        }

        // 2. 六家真实 Service 并发执行 3 轮复扫（携带当前时刻）+ 3 个新岗位写入
        CountDownLatch gate = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            List<Future<?>> tasks = List.of(
                    pool.submit(() -> {
                        gate.await();
                        for (int r = 1; r <= 3; r++) {
                            assertTrue(bossService.recordBossJobListOnlyObservation(
                                    bossSharedId, null, null, "滨江", LocalDateTime.now().plusMinutes(r), "运营", 1L, null));
                            BossJobDataEntity fresh = new BossJobDataEntity();
                            fresh.setEncryptId("boss-new-" + r);
                            fresh.setCompanyName("测试企业" + r);
                            fresh.setJobName("新增岗位" + r);
                            fresh.setSalary("12-16K");
                            fresh.setLocation("杭州");
                            fresh.setSeenCount(1);
                            fresh.setObservationStatus("ACTIVE");
                            fresh.setUpdatedAt(LocalDateTime.now());
                            sql.getMapper(BossJobDataMapper.class).insert(fresh);
                        }
                        return null;
                    }),
                    pool.submit(() -> {
                        gate.await();
                        for (int r = 1; r <= 3; r++) {
                            var rescan = zhilianService.upsertObservedJob(zhilianJob("zl-shared-1", "运营经理"), "运营", false);
                            assertFalse(rescan.isNew());
                            assertTrue(zhilianService.upsertObservedJob(zhilianJob("zl-new-" + r, "新岗" + r), "运营", false).isNew());
                        }
                        return null;
                    }),
                    pool.submit(() -> {
                        gate.await();
                        for (int r = 1; r <= 3; r++) {
                            var rescan = liepinService.upsertObservedJob(liepinJob(500001L, "运营经理"), "运营", false);
                            assertFalse(rescan.isNew());
                            assertTrue(liepinService.upsertObservedJob(liepinJob(500001L + r, "新岗" + r), "运营", false).isNew());
                        }
                        return null;
                    }),
                    pool.submit(() -> {
                        gate.await();
                        for (int r = 1; r <= 3; r++) {
                            var rescan = job51Service.upsertObservedJob(job51Job(600001L, "运营经理"), "运营", false);
                            assertFalse(rescan.isNew());
                            assertTrue(job51Service.upsertObservedJob(job51Job(600001L + r, "新岗" + r), "运营", false).isNew());
                        }
                        return null;
                    }),
                    pool.submit(() -> {
                        gate.await();
                        for (int r = 1; r <= 3; r++) {
                            var rescan = wpinService.upsertJob(wpinJob("900001", "海外运营"), false, List.of(1L), "运营");
                            assertFalse(rescan.insertedNew());
                            assertTrue(wpinService.upsertJob(wpinJob("90001" + r, "海外新岗" + r), false, List.of(1L), "运营").insertedNew());
                        }
                        return null;
                    }),
                    pool.submit(() -> {
                        gate.await();
                        for (int r = 1; r <= 3; r++) {
                            var rescan = gxrcService.upsertJob(gxrcJob(gxSharedGuid, "南宁运营"), false, List.of(1L), "运营");
                            assertFalse(rescan.insertedNew());
                            String freshGuid = "a300000000000000000000000000000" + r;
                            assertTrue(gxrcService.upsertJob(gxrcJob(freshGuid, "南宁新岗" + r), false, List.of(1L), "运营").insertedNew());
                        }
                        return null;
                    })
            );
            gate.countDown();
            for (Future<?> f : tasks) f.get(30, TimeUnit.SECONDS);
        }

        // 3. 核验六张真实平台表：无重复行 + 历史 updated_at/update_time 零污染 + seen_count=4 + last_seen_at 前推
        assertPlatformRescanInvariants(ds, "boss_data", "updated_at", "encrypt_id='boss-shared-1'");
        assertPlatformRescanInvariants(ds, "zhilian_data", "update_time", "job_id='zl-shared-1'");
        assertPlatformRescanInvariants(ds, "liepin_data", "update_time", "job_id=500001");
        assertPlatformRescanInvariants(ds, "job51_data", "update_time", "job_id=600001");
        assertPlatformRescanInvariants(ds, "wpin_data", "updated_at", "job_key='wpin:900001'");
        assertPlatformRescanInvariants(ds, "gxrc_data", "updated_at", "job_key='gxrc:" + gxSharedGuid + "'");
    }

    private static void assertPlatformRescanInvariants(SQLiteDataSource ds, String table, String updatedCol, String where)
            throws Exception {
        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            try (ResultSet cnt = s.executeQuery("SELECT COUNT(*) FROM " + table)) {
                assertTrue(cnt.next());
                assertEquals(4, cnt.getInt(1), table + " 重复扫描不得产生重复行");
            }
            try (ResultSet row = s.executeQuery("SELECT " + updatedCol + ", seen_count, last_seen_at FROM " + table + " WHERE " + where)) {
                assertTrue(row.next(), table + " 应存在共享岗位行");
                assertEquals(HISTORICAL_TS, row.getString(1), table + " 复扫老岗严禁污染 " + updatedCol);
                assertEquals(4, row.getInt(2), table + " seen_count 应为 1+3=4");
                String lastSeen = row.getString(3);
                assertNotNull(lastSeen);
                assertNotEquals(HISTORICAL_TS, lastSeen, table + " last_seen_at 应已推进为当前扫描时刻");
            }
        }
    }

    @Test
    void productionPreScreenRescoreDiscardsStalePreferenceRevisionAndHandlesSingleJobBusyRetry() throws Exception {
        var fix = sqlite("a3-prescreen-rescore.db");
        var ds = fix.ds();
        var sql = fix.sql();
        var evalMapper = sql.getMapper(JobEvaluationMapper.class);
        var profileMapper = sql.getMapper(UserPreferenceProfileMapper.class);
        var tx = new DataSourceTransactionManager(ds);

        var prefSvc = new PreferenceProfileService(profileMapper, null, null);
        ReflectionTestUtils.setField(prefSvc, "transactionManager", tx);
        PreferenceProfileDto profileV1 = prefSvc.createProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("运营经理"))
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(25)
                .build(), true);

        AtomicReference<String> currentSalary = new AtomicReference<>("8-10K");
        AtomicReference<CountDownLatch> enteredRead = new AtomicReference<>();
        AtomicReference<CountDownLatch> releaseRead = new AtomicReference<>();
        AtomicInteger busyFailuresRemaining = new AtomicInteger(0);

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenAnswer(inv -> {
            if (busyFailuresRemaining.getAndDecrement() > 0) {
                throw new RuntimeException("simulated lock", new SQLiteException("database is locked", SQLiteErrorCode.SQLITE_BUSY));
            }
            var entered = enteredRead.get();
            var release = releaseRead.get();
            if (entered != null && release != null) {
                enteredRead.set(null);
                entered.countDown();
                assertTrue(release.await(10, TimeUnit.SECONDS));
            }
            return List.of(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(1L)
                    .jobKey("enc-rescore-1")
                    .jobName("运营经理")
                    .companyName("样本企业")
                    .salary(currentSalary.get())
                    .location("杭州")
                    .jobDescription("负责核心业务增长与团队管理")
                    .build());
        });

        var scorer = new PreScreenScoringService(null, evalMapper);
        ReflectionTestUtils.setField(scorer, "profileMapper", profileMapper);
        ReflectionTestUtils.setField(scorer, "transactionManager", tx);
        scorer.setAdapterRegistry(new PlatformJobAdapterRegistry(List.of(bossAdapter)));

        // A. 偏好版本变更时，旧版本 profileV1 的锁外快照必须丢弃，绝不落库
        CountDownLatch startedV1 = new CountDownLatch(1);
        CountDownLatch allowV1Commit = new CountDownLatch(1);
        enteredRead.set(startedV1);
        releaseRead.set(allowV1Commit);

        PreferenceProfileDto profileV2;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Integer> staleTask = pool.submit(() -> scorer.rescoreJob(ScoringModels.PLATFORM_BOSS, 1L, profileV1));
            assertTrue(startedV1.await(5, TimeUnit.SECONDS));
            profileV2 = prefSvc.updateProfileTargetRoles(profileV1.getId(), List.of("运营经理", "增长运营"));
            assertNotEquals(profileV1.getScoringRevision(), profileV2.getScoringRevision());
            allowV1Commit.countDown();
            assertEquals(0, staleTask.get(10, TimeUnit.SECONDS), "旧偏好版本评分必须被丢弃");
        }
        assertEquals(0, evalMapper.selectList(null).size(), "旧偏好版本不得写入 job_evaluation");

        // B. 锁外计算期间若数据代次变更且薪资已更新，提交阶段必须丢弃旧快照并以最新岗位重算
        CountDownLatch startedMutation = new CountDownLatch(1);
        CountDownLatch allowMutationCommit = new CountDownLatch(1);
        enteredRead.set(startedMutation);
        releaseRead.set(allowMutationCommit);

        PreferenceProfileDto finalV2 = profileV2;
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<Integer> task = pool.submit(() -> scorer.rescoreJob(ScoringModels.PLATFORM_BOSS, 1L, finalV2));
            assertTrue(startedMutation.await(5, TimeUnit.SECONDS));
            currentSalary.set("20-25K");
            ScoringWriteLock.markDataMutated();
            allowMutationCommit.countDown();
            assertEquals(1, task.get(10, TimeUnit.SECONDS));
        }
        List<JobEvaluationEntity> afterMutation = evalMapper.selectList(null);
        assertEquals(1, afterMutation.size());
        double highSalaryScore = afterMutation.getFirst().getTotalScore();
        assertEquals(finalV2.getScoringRevision(), afterMutation.getFirst().getScoringRevision());

        // 对照：若薪资确实是低薪 8-10K，分数显著更低，证明上一步使用的是重算后的 20-25K 快照
        currentSalary.set("8-10K");
        assertEquals(1, scorer.rescoreJob(ScoringModels.PLATFORM_BOSS, 1L, finalV2));
        double lowSalaryScore = evalMapper.selectList(null).getFirst().getTotalScore();
        assertTrue(highSalaryScore > lowSalaryScore, "数据代次变更后必须用最新薪资重算（高薪=" + highSalaryScore + " vs 低薪=" + lowSalaryScore + "）");

        // C. 锁外预读遇到 SQLITE_BUSY 时，必须回退到写锁事务重试路径，不丢单岗重评也不直接抛出
        currentSalary.set("20-25K");
        busyFailuresRemaining.set(1);
        assertEquals(1, scorer.rescoreJob(ScoringModels.PLATFORM_BOSS, 1L, finalV2), "锁外 SQLITE_BUSY 应自动回退重试并成功写回");
        assertEquals(highSalaryScore, evalMapper.selectList(null).getFirst().getTotalScore(), 0.01);
    }

    private static WebSearchService searchStub(AtomicInteger calls) throws Exception {
        var search = mock(WebSearchService.class);
        when(search.isConfigured()).thenReturn(true);
        when(search.getConfiguredProvider()).thenReturn(WebSearchService.PROVIDER_BOCHA);
        when(search.search(anyString(), anyInt()))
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
        SqlSessionTemplate sql = sqlite("a3-company-research.db").sql();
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
    void productionAnalysisQueueHonoursLastOneAutoQuotaAndConcurrencyLimit() throws Exception {
        var fix = sqlite("a3-analysis-queue.db");
        var sql = fix.sql();
        var taskMapper = sql.getMapper(JobAnalysisTaskMapper.class);
        var boss = mock(BossService.class);
        var research = mock(CompanyResearchService.class);
        var deep = mock(AiDeepAnalysisService.class);
        when(deep.isAiConfigured()).thenReturn(true);
        when(boss.getBossJobById(anyLong())).thenAnswer(call -> {
            var job = new BossJobDataEntity();
            job.setId(call.getArgument(0));
            job.setEncryptId("a3-" + call.getArgument(0));
            job.setCompanyName("额度公司");
            job.setJobName("测试岗位");
            return job;
        });

        // 为 4 个平台注册轻量适配器，验证跨平台并发争抢最后 1 个自动研判日额度
        List<PlatformJobAdapter> adapters = new ArrayList<>();
        for (String p : List.of("boss", "zhilian", "liepin", "job51")) {
            var adapter = mock(PlatformJobAdapter.class);
            when(adapter.platform()).thenReturn(p);
            when(adapter.getJobById(anyLong())).thenAnswer(call -> CanonicalJob.builder()
                    .platform(p).id(call.getArgument(0)).jobKey(p + "-" + call.getArgument(0))
                    .jobName("自动研判岗").companyName("额度公司").build());
            adapters.add(adapter);
        }

        AtomicInteger analyzeCalls = new AtomicInteger();
        var queue = new JobAnalysisQueueService(taskMapper, boss, research, deep);
        ReflectionTestUtils.setField(queue, "adapterRegistry", new PlatformJobAdapterRegistry(adapters));
        ReflectionTestUtils.setField(queue, "transactionManager", new DataSourceTransactionManager(fix.ds()));
        queue.setAutoDispatchForTesting(false);
        try {
            // 1. 4 个平台并发争抢剩余 1 个自动研判日额度（dailyLimit = 1）
            CountDownLatch gate = new CountDownLatch(1);
            AtomicInteger totalQueued = new AtomicInteger();
            List<String> platforms = List.of("boss", "zhilian", "liepin", "job51");
            try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < platforms.size(); i++) {
                    String p = platforms.get(i);
                    long jobId = 100L + i;
                    futures.add(pool.submit(() -> {
                        gate.await();
                        var res = queue.enqueueAdvisorJobs(p, List.of(jobId), 1, 1, 1L);
                        totalQueued.addAndGet(res.queuedTasks().size());
                        return null;
                    }));
                }
                gate.countDown();
                for (var f : futures) f.get(10, TimeUnit.SECONDS);
            }
            assertEquals(1, totalQueued.get(), "四平台并发争抢最后 1 个自动研判额度时，总入队数绝不能超过 1");
            assertEquals(1, taskMapper.selectList(null).size());

            // 2. 验证工作池并发上限（concurrency = 2）不被越界
            AtomicInteger inFlight = new AtomicInteger();
            AtomicInteger maxInFlight = new AtomicInteger();
            CountDownLatch started = new CountDownLatch(2);
            CountDownLatch release = new CountDownLatch(1);
            when(deep.analyzeJob(anyString(), any(), any(), any(), anyLong()))
                    .thenAnswer(call -> {
                        analyzeCalls.incrementAndGet();
                        maxInFlight.accumulateAndGet(inFlight.incrementAndGet(), Math::max);
                        started.countDown();
                        release.await();
                        inFlight.decrementAndGet();
                        ((Runnable) call.getArgument(3)).run();
                        return new JobEvaluationEntity();
                    });
            queue.setAutoDispatchForTesting(true);
            queue.setConcurrency(2);
            assertEquals(2, queue.enqueueBossJobs(List.of(1L, 2L), true).queuedTasks().size());
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertEquals(2, maxInFlight.get());
            release.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (queue.getQueueSummary().getDone() < 3 && System.nanoTime() < deadline) Thread.sleep(10);
            assertEquals(3, queue.getQueueSummary().getDone());
            assertEquals(3, analyzeCalls.get());
        } finally {
            queue.onShutdown();
        }
    }

    @Test
    void productionNotificationRhythmDeduplicatesSameJobAcrossMultipleTracksAndConcurrentCalls() throws Exception {
        var fix = sqlite("a3-notification-dedup.db");
        var sql = fix.sql();
        var channelMapper = sql.getMapper(NotificationChannelMapper.class);
        var logMapper = sql.getMapper(NotificationDeliveryLogMapper.class);
        var evalMapper = sql.getMapper(JobEvaluationMapper.class);

        // 写入一条启用且订阅 INSTANT_HIGH_SCORE 的本地假通道
        NotificationChannelEntity ch = new NotificationChannelEntity();
        ch.setChannelType(NotificationModels.TYPE_WEBHOOK);
        ch.setName("A3本地假通道");
        ch.setEnabled(1);
        ch.setEventScopesJson("[\"" + NotificationModels.SCOPE_INSTANT_HIGH_SCORE + "\"]");
        ch.setConfigJson("{\"url\":\"http://127.0.0.1/mock\"}");
        ch.setPrivacyMode(NotificationModels.PRIVACY_FULL);
        ch.setCreatedAt(HISTORICAL_TS);
        ch.setUpdatedAt(HISTORICAL_TS);
        channelMapper.insert(ch);

        NotificationPolicyDto policy = NotificationPolicyDto.defaults().toBuilder()
                .enabled(true)
                .instantEnabled(true)
                .instantDailyMaxBatches(10)
                .instantMaxPerScan(10)
                .instantMinGrade("A")
                .instantMinScore(70)
                .quietHoursEnabled(false)
                .build();
        ConfigService configService = mock(ConfigService.class);
        when(configService.getConfigValue(NotificationModels.CFG_POLICY_JSON))
                .thenReturn(new ObjectMapper().writeValueAsString(policy));

        AtomicInteger sendCount = new AtomicInteger();
        List<String> sentMarkdowns = new java.util.concurrent.CopyOnWriteArrayList<>();
        NotificationChannelSender fakeSender = new NotificationChannelSender() {
            @Override public String channelType() { return NotificationModels.TYPE_WEBHOOK; }
            @Override public String displayName() { return "假Webhook"; }
            @Override public String validateConfig(Map<String, Object> config) { return null; }
            @Override public SendResult send(Map<String, Object> config, NotificationMessage message, boolean stealthMode) {
                sendCount.incrementAndGet();
                sentMarkdowns.add(message.getMarkdown());
                return SendResult.ok("ok");
            }
        };

        var dispatch = new NotificationDispatchService(channelMapper, logMapper, configService, List.of(fakeSender));

        // 同一岗位在两个方向（track 1: A/85分, track 2: S/96分）均达到推送阈值
        CanonicalJob job = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(101L)
                .jobKey("enc-dedup-101")
                .jobName("资深增长产品经理")
                .companyName("择栖测试公司")
                .salary("25-35K")
                .deliveryStatus("未投递")
                .observationStatus("ACTIVE")
                .build();
        String jobKey = BossService.buildBossJobKey(job.toScoringView());

        for (var pair : List.of(Map.entry(1L, 85.0), Map.entry(2L, 96.0))) {
            JobEvaluationEntity eval = new JobEvaluationEntity();
            eval.setPlatform(ScoringModels.PLATFORM_BOSS);
            eval.setJobKey(jobKey);
            eval.setTrackId(pair.getKey());
            eval.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
            eval.setGrade(pair.getValue() >= 90 ? "S" : "A");
            eval.setTotalScore(pair.getValue());
            eval.setVetoTriggered(0);
            eval.setAnalyzedAt(LocalDateTime.now());
            evalMapper.insert(eval);
        }

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.getJobById(101L)).thenReturn(job);

        var rhythm = new NotificationRhythmService(
                dispatch, new PlatformJobAdapterRegistry(List.of(bossAdapter)), evalMapper, null, null);
        LocalDateTime now = LocalDateTime.of(2026, 12, 21, 14, 0);
        Map<Long, List<Long>> multiTrack = Map.of(1L, List.of(101L), 2L, List.of(101L));

        CountDownLatch gate = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Future<?> c1 = pool.submit(() -> { gate.await(); return rhythm.evaluateAndPushNewJobs("boss", multiTrack, List.of(), now); });
            Future<?> c2 = pool.submit(() -> { gate.await(); return rhythm.evaluateAndPushNewJobs("boss", multiTrack, List.of(), now); });
            gate.countDown();
            c1.get(10, TimeUnit.SECONDS);
            c2.get(10, TimeUnit.SECONDS);
        }

        assertEquals(1, sendCount.get(), "多方向同岗与并发推送只允许发一次，绝不重复轰炸");
        assertEquals(1, sentMarkdowns.size());
        assertTrue(sentMarkdowns.getFirst().contains("资深增长产品经理"));
        assertTrue(dispatch.hasSentInstantJob(ScoringModels.PLATFORM_BOSS, jobKey), "发送成功后应写入持久去重标记");
    }

    private static ZhilianJobDataEntity zhilianJob(String jobId, String title) {
        ZhilianJobDataEntity e = new ZhilianJobDataEntity();
        e.setJobId(jobId);
        e.setJobTitle(title);
        e.setCompanyName("智联测试企业");
        e.setSalary("12-18K");
        e.setLocation("杭州");
        return e;
    }

    private static LiepinEntity liepinJob(long jobId, String title) {
        LiepinEntity e = new LiepinEntity();
        e.setJobId(jobId);
        e.setJobTitle(title);
        e.setCompName("猎聘测试企业");
        e.setJobSalaryText("15-22K");
        e.setJobArea("杭州");
        return e;
    }

    private static Job51Entity job51Job(long jobId, String title) {
        Job51Entity e = new Job51Entity();
        e.setJobId(jobId);
        e.setJobTitle(title);
        e.setCompName("前程测试企业");
        e.setJobSalaryText("10-15K");
        e.setJobArea("杭州");
        return e;
    }

    private static WpinJobEntity wpinJob(String externalId, String title) {
        WpinJobEntity e = new WpinJobEntity();
        e.setExternalJobId(externalId);
        e.setJobName(title);
        e.setCompanyName("外聘测试企业");
        e.setSalary("20000/月");
        e.setLocation("新加坡");
        return e;
    }

    private static GxrcJobEntity gxrcJob(String guidHex, String title) {
        GxrcJobEntity e = new GxrcJobEntity();
        e.setExternalJobId(guidHex);
        e.setJobKey("gxrc:" + guidHex);
        e.setJobName(title);
        e.setCompanyName("广西测试企业");
        e.setSalary("8000-12000");
        e.setLocation("南宁");
        return e;
    }
}
