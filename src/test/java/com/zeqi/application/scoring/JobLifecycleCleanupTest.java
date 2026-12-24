package com.zeqi.application.scoring;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.MarketInsightModels;
import com.zeqi.application.scoring.dto.Phase3Models;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.BossPlatformJobAdapter;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.SqlPlatformTableHelper;
import com.zeqi.application.scoring.service.*;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.boss.Boss;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

/**
 * 跨平台软归档清理（模式 B）、受控实测核验（模式 A）、4 情况兜底与双态复现自动恢复单元测试。
 */
class JobLifecycleCleanupTest {

    private SQLiteDataSource createBossDb(Path dir, String name) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dir.resolve(name) + "?busy_timeout=500&journal_mode=WAL");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE boss_data (
                  id INTEGER PRIMARY KEY,
                  encrypt_id TEXT,
                  encrypt_user_id TEXT,
                  company_name TEXT,
                  job_name TEXT,
                  salary TEXT,
                  location TEXT,
                  experience TEXT,
                  degree TEXT,
                  job_description TEXT,
                  hr_active_status TEXT,
                  recruitment_status TEXT,
                  delivery_status TEXT DEFAULT '未投递',
                  job_url TEXT,
                  created_at TEXT,
                  updated_at TEXT,
                  company_address TEXT
                )
                """);
        new ScoringSchemaInitializer(ds).ensureSchema();
        return ds;
    }

    private BossService newBossServiceWithDb(SQLiteDataSource ds) {
        var mapper = Mockito.mock(com.zeqi.application.mapper.BossJobDataMapper.class);
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        when(mapper.selectList(any())).thenAnswer(inv -> queryAllBoss(jdbc));
        when(mapper.selectById(any())).thenAnswer(inv -> {
            Object id = inv.getArgument(0);
            return queryAllBoss(jdbc).stream()
                    .filter(r -> Objects.equals(r.getId(), id))
                    .findFirst().orElse(null);
        });
        return new BossService(null, null, null, null, mapper, ds);
    }

    private List<BossJobDataEntity> queryAllBoss(JdbcTemplate jdbc) {
        return jdbc.query("""
                SELECT id, encrypt_id, encrypt_user_id, company_name, job_name, salary, location,
                       experience, degree, job_description, hr_active_status, recruitment_status,
                       delivery_status, job_url, created_at, updated_at, company_address,
                       first_seen_at, last_seen_at, last_detail_fetched_at, last_verified_active_at, seen_count, observation_status,
                       user_ignored, user_archived, closed_at, search_keywords, source_type, is_platform_favorite
                  FROM boss_data ORDER BY id
                """, new org.springframework.jdbc.core.BeanPropertyRowMapper<>(BossJobDataEntity.class));
    }

    @Test
    void batchDualArchiveAndRestoreRespectsPlatformClosedAndNeverTouchesUpdatedAt(@TempDir Path dir) {
        SQLiteDataSource ds = createBossDb(dir, "dual-archive.db");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        String fixedUpdatedAt = "2026-12-01T09:00:00";

        jdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary, recruitment_status,
                                       observation_status, user_ignored, user_archived, updated_at)
                VALUES
                  (1, 'e1', 'u1', 'A司', '后端', '20-30K', '招聘中', 'ACTIVE', 0, 0, ?),
                  (2, 'e2', 'u2', 'B司', '前端', '18-25K', '招聘中', 'ACTIVE', 0, 0, ?),
                  (3, 'e3', 'u3', 'C司', '测试', '15-20K', '停止招聘', 'CLOSED_CONFIRMED', 0, 0, ?)
                """, fixedUpdatedAt, fixedUpdatedAt, fixedUpdatedAt);

        // 1. 批量软收起（user_archived=2）跳过已客观停招的 #3
        List<Long> folded = SqlPlatformTableHelper.batchUpdateObservationStatus(
                ds, "boss_data", "id", List.of(1L, 2L, 3L), BossService.OBS_STALE_ARCHIVED);
        assertEquals(List.of(1L, 2L), folded);
        assertEquals(2, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=1", Integer.class));
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=1", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=3", Integer.class));

        // 2. 将 #2 升级为手动确认停招（user_archived=1）
        List<Long> manualClosed = SqlPlatformTableHelper.batchUpdateObservationStatus(
                ds, "boss_data", "id", List.of(2L, 3L), BossService.OBS_CLOSED_CONFIRMED);
        assertEquals(List.of(2L), manualClosed);
        assertEquals(1, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=2", Integer.class));

        // 3. 批量恢复（ACTIVE）：#1、#2 恢复在招，#3 客观停招严格保持 CLOSED_CONFIRMED 拒绝复活
        List<Long> restored = SqlPlatformTableHelper.batchUpdateObservationStatus(
                ds, "boss_data", "id", List.of(1L, 2L, 3L), BossService.OBS_ACTIVE);
        assertEquals(List.of(1L, 2L), restored);
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=1", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=2", Integer.class));
        assertEquals("CLOSED_CONFIRMED", jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=3", String.class));

        // 4. 所有记录的 updated_at 严禁被修改
        List<String> updatedAts = jdbc.queryForList("SELECT updated_at FROM boss_data ORDER BY id", String.class);
        assertEquals(List.of(fixedUpdatedAt, fixedUpdatedAt, fixedUpdatedAt), updatedAts);
    }

    @Test
    void staleFoldedReopensAndLogsDiffOnRescanWhileManualClosedStaysLocked(@TempDir Path dir) {
        SQLiteDataSource ds = createBossDb(dir, "reopen-diff.db");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        LocalDateTime tenDaysAgo = LocalDateTime.of(2026, 12, 1, 10, 0);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 10, 0);

        jdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary, recruitment_status,
                                       observation_status, user_ignored, user_archived, first_seen_at, last_seen_at, seen_count, updated_at)
                VALUES
                  (1, 'stale_e', 'hr1', '星河科技', 'Java架构师', '20-25K', '招聘中', 'ACTIVE', 0, 2, ?, ?, 2, ?),
                  (2, 'locked_e', 'hr2', '蓝海科技', 'Go开发', '20-25K', '招聘中', 'ACTIVE', 0, 1, ?, ?, 2, ?)
                """, tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString());

        BossService bossService = newBossServiceWithDb(ds);
        JobChangeLogService changeLog = new JobChangeLogService(ds);

        // Boss 决策函数：user_archived=2 触发 FETCH_DETAIL_REOPENED，user_archived=1 保持 0 点击 LIST_ONLY_REFRESH
        BossJobDataEntity staleRow = bossService.getBossJobById(1L);
        BossJobDataEntity lockedRow = bossService.getBossJobById(2L);
        assertEquals(Boss.CardScanAction.FETCH_DETAIL_REOPENED, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, staleRow, null, Set.of(), 0, 15, 0, 150, 24, now, false));
        assertEquals(Boss.CardScanAction.LIST_ONLY_REFRESH, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, lockedRow, null, Set.of(), 0, 15, 0, 150, 24, now, false));

        // 复扫再次出现并提薪：stale_e 自动恢复在招(user_archived=0) + 记录 REOPENED 与 SALARY_UP
        BossJobDataEntity freshStale = new BossJobDataEntity();
        freshStale.setEncryptId("stale_e");
        freshStale.setEncryptUserId("hr1");
        freshStale.setSalary("25-35K");
        freshStale.setRecruitmentStatus("招聘中");
        var changes = bossService.recordBossJobDetailObservationWithDiff(freshStale, changeLog, now);
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=1", Integer.class));
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=1", String.class));
        assertEquals(3, jdbc.queryForObject("SELECT seen_count FROM boss_data WHERE id=1", Integer.class));
        assertEquals(tenDaysAgo.toString(), jdbc.queryForObject("SELECT updated_at FROM boss_data WHERE id=1", String.class));
        assertTrue(changes.stream().anyMatch(c -> JobChangeLogService.TYPE_REOPENED.equals(c.getChangeType())
                && c.getSummary().contains("久未见已收起")));
        assertTrue(changes.stream().anyMatch(c -> JobChangeLogService.TYPE_SALARY_UP.equals(c.getChangeType())));

        // 手动确认停招（user_archived=1）即使复扫也严格保持锁定不复活
        BossJobDataEntity freshLocked = new BossJobDataEntity();
        freshLocked.setEncryptId("locked_e");
        freshLocked.setEncryptUserId("hr2");
        freshLocked.setSalary("28-38K");
        freshLocked.setRecruitmentStatus("招聘中");
        bossService.recordBossJobDetailObservationWithDiff(freshLocked, changeLog, now);
        assertEquals(1, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=2", Integer.class));
    }

    @Test
    void cleanupPreviewDistinguishesAllFourCasesProtectsImportantJobsAndSupportsUndo(@TempDir Path dir) {
        SQLiteDataSource ds = createBossDb(dir, "four-cases.db");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 14, 0);
        LocalDateTime today = now.minusHours(2);
        LocalDateTime tenDaysAgo = now.minusDays(10);

        // #1: 今日在招 Java 岗（证明 Java 关键词今天刚扫过）
        // #2: 10 天前 Java 岗（同词今天复扫未再命中 -> RESCANNED_MISSED，应被默认命中）
        // #3: 10 天前 PHP 岗（PHP 词后来再没扫过 -> STOPPED_SOURCE，默认排除，勾选后才纳入）
        // #4: 10 天前 主动寻岗来源（SOURCE_TARGETED_SEARCH -> STOPPED_SOURCE）
        // #5: 10 天前 Java 岗但已投递（默认保护跳过）
        // #6: 10 天前 Java 岗但在投后跟进中（默认保护跳过）
        // #7: 10 天前 Java 岗但已星标（默认保护跳过）
        jdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary, delivery_status,
                                       observation_status, user_ignored, user_archived, last_seen_at, search_keywords, source_type, updated_at)
                VALUES
                  (1, 'e1', 'u1', '甲司', 'Java今日在招', '20-30K', '未投递', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH', ?),
                  (2, 'e2', 'u2', '乙司', 'Java复扫消失', '20-30K', '未投递', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH', ?),
                  (3, 'e3', 'u3', '丙司', 'PHP停扫旧词', '18-25K', '未投递', 'ACTIVE', 0, 0, ?, '["PHP"]', 'KEYWORD_SEARCH', ?),
                  (4, 'e4', 'u4', '丁司', '寻岗单次收录', '22-32K', '未投递', 'ACTIVE', 0, 0, ?, '["Java"]', 'TARGETED_SEARCH', ?),
                  (5, 'e5', 'u5', '戊司', 'Java已投递', '20-30K', '已投递', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH', ?),
                  (6, 'e6', 'u6', '己司', 'Java面试中', '20-30K', '未投递', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH', ?),
                  (7, 'e7', 'u7', '庚司', 'Java星标收藏', '20-30K', '未投递', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH', ?)
                """,
                today.toString(), today.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString()
        );

        BossService bossService = newBossServiceWithDb(ds);
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(new BossPlatformJobAdapter(bossService)));
        PreferenceProfileService profileSvc = Mockito.mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder()
                .unseenWarnDays(7).unseenDemoteDays(14).build());

        ApplicationTrackerService trackerSvc = Mockito.mock(ApplicationTrackerService.class);
        when(trackerSvc.loadTrackerMap("boss")).thenReturn(Map.of(
                "e6:u6", Phase3Models.ApplicationTrackerDto.builder().stage(ApplicationTrackerService.STAGE_INTERVIEWING).build()
        ));
        StarredJobService starredSvc = Mockito.mock(StarredJobService.class);
        when(starredSvc.loadStarredTimeMap("boss")).thenReturn(Map.of("e7:u7", tenDaysAgo));

        JobLifecycleCleanupService cleanupSvc = new JobLifecycleCleanupService(registry, profileSvc);
        cleanupSvc.setOptionalDependencies(trackerSvc, starredSvc, null, new JobChangeLogService(ds), null, null);

        // 1. 默认预览（includeStoppedSources=false）：仅命中 #2，#3/#4 归为停扫旧词，#5/#6/#7 被保护
        var previewDefault = cleanupSvc.previewStaleCleanup("boss", 7, null, true, true, true, false, now);
        assertEquals(7, previewDefault.getTotalActiveCount());
        assertEquals(1, previewDefault.getRescannedMissedCount());
        assertEquals(2, previewDefault.getStoppedSourceCount());
        assertEquals(1, previewDefault.getMatchedCount());
        assertEquals(3, previewDefault.getProtectedTotalCount());
        assertEquals(1, previewDefault.getProtectedDeliveredCount());
        assertEquals(1, previewDefault.getProtectedTrackedCount());
        assertEquals(1, previewDefault.getProtectedStarredCount());
        assertFalse(previewDefault.isScanStaleBlocked());

        // 2. 勾选 includeStoppedSources=true 后：命中 #2/#3/#4 共 3 个
        var previewWithStopped = cleanupSvc.previewStaleCleanup("boss", 7, null, true, true, true, true, now);
        assertEquals(3, previewWithStopped.getMatchedCount());

        // 3. 执行模式 B 本地软收起（默认不含停扫旧词）-> 仅 #2 变为 user_archived=2，且不写假 CLOSED 异动，updated_at 不变
        var foldRes = cleanupSvc.executeBatchStatusUpdate("boss",
                JobLifecycleCleanupService.BatchObservationStatusRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_STALE_UNSEEN)
                        .olderThanDays(7)
                        .excludeDelivered(true).excludeTracked(true).excludeStarred(true)
                        .includeStoppedSources(false)
                        .build(), now);
        assertEquals(1, foldRes.getAffectedCount());
        assertEquals(List.of(2L), foldRes.getAffectedIds());
        assertEquals(2, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=2", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=3", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM job_change_log", Integer.class));
        assertEquals(tenDaysAgo.toString(), jdbc.queryForObject("SELECT updated_at FROM boss_data WHERE id=2", String.class));

        // 4. 一键撤销收起 -> #2 恢复为 user_archived=0
        var undoRes = cleanupSvc.executeBatchStatusUpdate("boss",
                JobLifecycleCleanupService.BatchObservationStatusRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_IDS)
                        .status(BossService.OBS_ACTIVE)
                        .ids(foldRes.getAffectedIds())
                        .build(), now);
        assertEquals(1, undoRes.getAffectedCount());
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=2", Integer.class));
    }

    @Test
    void case4BlocksBlindLocalFoldWhenPlatformHasNotBeenScannedRecently(@TempDir Path dir) {
        SQLiteDataSource ds = createBossDb(dir, "case4-gate.db");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 14, 0);
        LocalDateTime tenDaysAgo = now.minusDays(10);

        // 用户 10 天没打开软件扫描：所有在招岗都在 10 天前那轮扫描中正常出现过
        jdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary,
                                       observation_status, user_ignored, user_archived, last_seen_at, search_keywords, source_type)
                VALUES
                  (1, 'e1', 'u1', '甲司', 'Java岗1', '20-30K', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH'),
                  (2, 'e2', 'u2', '乙司', 'Java岗2', '20-30K', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH')
                """, tenDaysAgo.toString(), tenDaysAgo.toString());

        BossService bossService = newBossServiceWithDb(ds);
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(new BossPlatformJobAdapter(bossService)));
        PreferenceProfileService profileSvc = Mockito.mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder()
                .unseenWarnDays(7).unseenDemoteDays(14).build());

        JobLifecycleCleanupService cleanupSvc = new JobLifecycleCleanupService(registry, profileSvc);

        var preview = cleanupSvc.previewStaleCleanup("boss", 7, null, true, true, true, true, now);
        assertTrue(preview.isScanStaleBlocked(), "10 天未扫描应触发情况 4 门禁拦截模式 B 盲目收起");
        assertEquals(0, preview.getMatchedCount());
        assertEquals(2, preview.getSeenOnLatestScanCount());
        assertEquals(2, preview.getVerifiableCount(), "模式 A 实测核验不受情况 4 限制，仍可直接联网验原页");

        var foldRes = cleanupSvc.executeBatchStatusUpdate("boss",
                JobLifecycleCleanupService.BatchObservationStatusRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_STALE_UNSEEN)
                        .olderThanDays(7)
                        .includeStoppedSources(true)
                        .build(), now);
        assertEquals(0, foldRes.getAffectedCount());
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=1", Integer.class));
    }

    @Test
    void modeALiveVerifyMarksClosedRefreshesActiveWithDiffAndCircuitBreaksOnRisk(@TempDir Path dir) throws Exception {
        SQLiteDataSource ds = createBossDb(dir, "mode-a-verify.db");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        LocalDateTime tenDaysAgo = LocalDateTime.of(2026, 12, 1, 10, 0);

        jdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary, recruitment_status,
                                       observation_status, user_ignored, user_archived, first_seen_at, last_seen_at, seen_count, job_url, updated_at)
                VALUES
                  (1, 'closed_key', 'u1', '甲司', '已下架岗', '15-20K', '招聘中', 'UNSEEN_RECENTLY', 0, 2, ?, ?, 1, 'https://www.zhipin.com/job_detail/closed_key.html', ?),
                  (2, 'active_key', 'u2', '乙司', '仍在招提薪岗', '15-20K', '招聘中', 'UNSEEN_RECENTLY', 0, 2, ?, ?, 1, 'https://www.zhipin.com/job_detail/active_key.html', ?),
                  (3, 'risk_key', 'u3', '丙司', '触发验证岗', '15-20K', '招聘中', 'ACTIVE', 0, 0, ?, ?, 1, 'https://www.zhipin.com/job_detail/risk_key.html', ?),
                  (4, 'tail_key', 'u4', '丁司', '排队未执行岗', '15-20K', '招聘中', 'ACTIVE', 0, 0, ?, ?, 1, 'https://www.zhipin.com/job_detail/tail_key.html', ?)
                """,
                tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString()
        );

        BossService bossService = newBossServiceWithDb(ds);
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(new BossPlatformJobAdapter(bossService)));
        PreferenceProfileService profileSvc = Mockito.mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder()
                .unseenWarnDays(7).unseenDemoteDays(14).build());
        JobLifecycleCleanupService cleanupSvc = new JobLifecycleCleanupService(registry, profileSvc);
        JobChangeLogService changeLogSvc = new JobChangeLogService(ds);

        PlatformCommFetcher mockFetcher = Mockito.mock(PlatformCommFetcher.class);
        when(mockFetcher.fetchSingleJobDetail(anyString(), anyString(), anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(2);
            if ("closed_key".equals(key)) {
                return PlatformCommFetcher.FetchedJobDetail.closed("该职位已停止招聘");
            }
            if ("active_key".equals(key)) {
                return new PlatformCommFetcher.FetchedJobDetail(
                        PlatformCommFetcher.STATUS_SUCCESS, "ok", "active_key", "u2", "仍在招提薪岗", "乙司",
                        "22-30K", "上海", "3-5年", "本科", null, null, null, null, null, null,
                        "刚刚活跃", "负责核心后端架构研发与高并发治理，周末双休五险一金。", null, null
                );
            }
            return PlatformCommFetcher.FetchedJobDetail.riskPaused("触发安全滑块验证");
        });

        JobAvailabilityVerifyService verifySvc = new JobAvailabilityVerifyService(registry, cleanupSvc);
        verifySvc.setOptionalDependencies(mockFetcher, changeLogSvc, null, profileSvc, null, null, ms -> {});

        var started = verifySvc.startVerification("boss",
                JobAvailabilityVerifyService.VerifyStartRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_IDS)
                        .ids(List.of(1L, 2L, 3L, 4L))
                        .build());
        assertNotNull(started.runId());

        // 等待后台单线程执行结束
        JobAvailabilityVerifyService.VerifySnapshot done = started;
        for (int i = 0; i < 60 && "RUNNING".equals(done.state()); i++) {
            Thread.sleep(50);
            done = verifySvc.getSnapshot("boss");
        }
        assertEquals("CIRCUIT_BROKEN", done.state());
        assertEquals(1, done.closedCount());
        assertEquals(1, done.activeCount());
        assertEquals(1, done.unconfirmedCount());
        assertEquals(1, done.skippedCount());
        assertTrue(done.circuitBreakReason().contains("滑块"));

        // #1 客观确认停招，且 user_archived 清理为 0，updated_at 不变
        assertEquals("CLOSED_CONFIRMED", jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=1", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=1", Integer.class));
        assertNotNull(jdbc.queryForObject("SELECT closed_at FROM boss_data WHERE id=1", String.class));
        assertEquals(tenDaysAgo.toString(), jdbc.queryForObject("SELECT updated_at FROM boss_data WHERE id=1", String.class));

        // #2 实测仍在招：user_archived 归 0，observation_status=ACTIVE，薪资刷新并捕获 REOPENED + SALARY_UP，updated_at 不变
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=2", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=2", Integer.class));
        assertEquals("22-30K", jdbc.queryForObject("SELECT salary FROM boss_data WHERE id=2", String.class));
        assertEquals(tenDaysAgo.toString(), jdbc.queryForObject("SELECT updated_at FROM boss_data WHERE id=2", String.class));
        var activeItem = done.items().stream().filter(it -> Long.valueOf(2L).equals(it.jobId())).findFirst().orElseThrow();
        assertEquals("ACTIVE", activeItem.status());
        assertTrue(activeItem.changeSummaries().stream().anyMatch(s -> s.contains("薪资上调")));

        // #3、#4 未被误改
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=3", String.class));
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=4", String.class));
        verifySvc.shutdown();
    }

    @Test
    void marketInsightAvgClosedVacancyDaysExcludesStaleFoldedJobs() {
        MarketInsightService svc = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 10, 0);

        BossJobDataEntity objClosed = new BossJobDataEntity();
        objClosed.setId(1L);
        objClosed.setEncryptId("c1");
        objClosed.setEncryptUserId("u1");
        objClosed.setJobName("客观确认停招岗");
        objClosed.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        objClosed.setFirstSeenAt(now.minusDays(9));
        objClosed.setClosedAt(now);

        BossJobDataEntity staleFolded = new BossJobDataEntity();
        staleFolded.setId(2L);
        staleFolded.setEncryptId("s1");
        staleFolded.setEncryptUserId("u2");
        staleFolded.setJobName("本地软收起久未见岗");
        staleFolded.setObservationStatus(BossService.OBS_ACTIVE);
        staleFolded.setUserArchived(BossService.ARCHIVE_STALE_FOLDED);
        staleFolded.setFirstSeenAt(now.minusDays(40));
        staleFolded.setLastSeenAt(now.minusDays(39));

        MarketInsightModels.MarketInsightResponse resp = svc.analyzeJobs(
                List.of(objClosed, staleFolded), null,
                null, null, null, null, null, null, null,
                false, 0, true, now
        );
        MarketInsightModels.VacancyLifecycleSummary lifecycle = resp.getVacancyLifecycle();
        assertNotNull(lifecycle);
        assertEquals(1, lifecycle.getClosedJobCount(), "久未见已收起不应计入已停招数");
        assertEquals(10.0, lifecycle.getAvgClosedVacancyDays(), "久未见已收起不应拉偏平均招满周期");
    }

    @Test
    void singleJobLiveVerifyDoesNotPollutePeerKeywordScanTime(@TempDir Path dir) {
        SQLiteDataSource ds = createBossDb(dir, "verify-peer-isolation.db");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 16, 0);
        LocalDateTime tenDaysAgo = now.minusDays(10);

        jdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary,
                                       observation_status, user_ignored, user_archived, first_seen_at, last_seen_at,
                                       search_keywords, source_type, updated_at)
                VALUES
                  (1, 'eA', 'uA', '甲司', 'Java岗A', '20-30K', 'ACTIVE', 0, 0, ?, ?, '["Java"]', 'KEYWORD_SEARCH', ?),
                  (2, 'eB', 'uB', '乙司', 'Java岗B', '20-30K', 'ACTIVE', 0, 0, ?, ?, '["Java"]', 'KEYWORD_SEARCH', ?)
                """, tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString(),
                tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString());

        BossService bossService = newBossServiceWithDb(ds);
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(new BossPlatformJobAdapter(bossService)));
        PreferenceProfileService profileSvc = Mockito.mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder()
                .unseenWarnDays(7).unseenDemoteDays(14).build());
        JobLifecycleCleanupService cleanupSvc = new JobLifecycleCleanupService(registry, profileSvc);

        // 核验前：A 和 B 同词且 10 天前同轮扫描，均受情况 4 保护 -> matchedCount = 0
        var before = cleanupSvc.previewStaleCleanup("boss", 7, null, true, true, true, false, now);
        assertEquals(0, before.getMatchedCount());

        // 仅对 A 做单岗实测在招核验 -> 更新 last_detail_fetched_at 与 last_verified_active_at，严禁修改 last_seen_at
        assertTrue(bossService.recordVerifiedActiveObservation(1L, "22-32K", null, null, "刚刚活跃", null, now));
        assertEquals(tenDaysAgo.toString(), jdbc.queryForObject("SELECT last_seen_at FROM boss_data WHERE id=1", String.class));
        assertEquals(now.toString(), jdbc.queryForObject("SELECT last_detail_fetched_at FROM boss_data WHERE id=1", String.class));
        assertEquals(now.toString(), jdbc.queryForObject("SELECT last_verified_active_at FROM boss_data WHERE id=1", String.class));

        // 仅对 B 模拟失败详情尝试（只更新 last_detail_fetched_at，不更新 last_verified_active_at）-> 绝不可把 B 误刷新为 ACTIVE
        jdbc.update("UPDATE boss_data SET last_detail_fetched_at = ? WHERE id = 2", now.toString());

        // 核验后：A 自身恢复新鲜（ACTIVE），B 仍为 UNSEEN_RECENTLY；且 B 绝不能因 A 的单岗核验被误判为「复扫未命中」
        BossJobDataEntity jobA = bossService.getBossJobById(1L);
        BossJobDataEntity jobB = bossService.getBossJobById(2L);
        assertEquals(BossService.OBS_ACTIVE, BossService.resolveEffectiveObservationStatus(jobA, 7, now));
        assertEquals(BossService.OBS_UNSEEN_RECENTLY, BossService.resolveEffectiveObservationStatus(jobB, 7, now),
                "失败的详情拉取尝试（仅更新 last_detail_fetched_at）绝不可把老岗位误续鲜为 ACTIVE");

        // refreshObservationStaleness 也应仅依据 max(last_seen_at, last_verified_active_at) 判定新鲜度
        bossService.refreshObservationStaleness(7, now);
        assertEquals(BossService.OBS_ACTIVE, jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=1", String.class));
        assertEquals(BossService.OBS_UNSEEN_RECENTLY, jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=2", String.class));

        // 同公司薪资分位统计应保留实测确认在招的老岗位 A，同时排除仅发生失败详情拉取的旧岗位 B
        var peerStats = PreScreenScoringService.buildCompanyPeerStats(List.of(jobA, jobB), 7, now);
        assertTrue(peerStats.containsKey("甲司"), "实测确认仍在招的老岗位必须继续纳入同公司薪资分位统计");
        assertFalse(peerStats.containsKey("乙司"), "仅失败拉取过详情的旧岗位不应混入同公司薪资分位统计");

        var after = cleanupSvc.previewStaleCleanup("boss", 7, null, true, true, true, false, now);
        assertEquals(0, after.getMatchedCount(), "单岗核验绝不可导致同关键词其他正常岗位被误判为复扫未命中");
        assertEquals(0, after.getRescannedMissedCount());
        assertEquals(1, after.getSeenOnLatestScanCount());
    }

    @Test
    void exactUndoRestoresIgnoredAndStaleArchivedWithoutLeakingToActivePool(@TempDir Path dir) {
        SQLiteDataSource ds = createBossDb(dir, "exact-undo.db");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        String fixedUpdatedAt = "2026-12-01T10:00:00";

        jdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary,
                                       observation_status, user_ignored, user_archived, updated_at)
                VALUES
                  (1, 'e1', 'u1', '甲司', '在招岗', '20-30K', 'ACTIVE', 0, 0, ?),
                  (2, 'e2', 'u2', '乙司', '原已忽略岗', '20-30K', 'ACTIVE', 1, 0, ?),
                  (3, 'e3', 'u3', '丙司', '原软收起岗', 'ACTIVE', 'ACTIVE', 0, 2, ?)
                """, fixedUpdatedAt, fixedUpdatedAt, fixedUpdatedAt);

        BossService bossService = newBossServiceWithDb(ds);
        // 验证 P1-5：user_archived=2 的有效状态必须是 STALE_ARCHIVED 而非 CLOSED_CONFIRMED
        assertEquals(BossService.OBS_STALE_ARCHIVED,
                BossService.resolveEffectiveObservationStatus(bossService.getBossJobById(3L), 7, LocalDateTime.now()));

        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(new BossPlatformJobAdapter(bossService)));
        PreferenceProfileService profileSvc = Mockito.mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder().build());
        JobLifecycleCleanupService cleanupSvc = new JobLifecycleCleanupService(registry, profileSvc);

        // 批量标记为手动停招（user_archived=1）
        var closedRes = cleanupSvc.executeBatchStatusUpdate("boss",
                JobLifecycleCleanupService.BatchObservationStatusRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_IDS)
                        .status(BossService.OBS_CLOSED_CONFIRMED)
                        .ids(List.of(1L, 2L, 3L))
                        .build());
        assertEquals(3, closedRes.getAffectedCount());
        assertEquals(3, closedRes.getPreviousStates().size());

        // 使用 RESTORE_STATES 精确撤销：#1 回 ACTIVE，#2 维持 user_ignored=1，#3 维持 user_archived=2，且不改 updated_at
        var undoRes = cleanupSvc.executeBatchStatusUpdate("boss",
                JobLifecycleCleanupService.BatchObservationStatusRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_RESTORE_STATES)
                        .restoreStates(closedRes.getPreviousStates())
                        .build());
        assertEquals(3, undoRes.getAffectedCount());
        assertEquals(0, jdbc.queryForObject("SELECT user_ignored FROM boss_data WHERE id=1", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=1", Integer.class));
        assertEquals(1, jdbc.queryForObject("SELECT user_ignored FROM boss_data WHERE id=2", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=2", Integer.class));
        assertEquals(0, jdbc.queryForObject("SELECT user_ignored FROM boss_data WHERE id=3", Integer.class));
        assertEquals(2, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=3", Integer.class));
        assertEquals(List.of(fixedUpdatedAt, fixedUpdatedAt, fixedUpdatedAt),
                jdbc.queryForList("SELECT updated_at FROM boss_data ORDER BY id", String.class));
    }

    @Test
    void stoppedSourcesExcludedConsistentlyAndDbWriteFailureIsNotSwallowed(@TempDir Path dir) throws Exception {
        SQLiteDataSource ds = createBossDb(dir, "stopped-and-fail.db");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 16, 0);
        LocalDateTime today = now.minusHours(1);
        LocalDateTime tenDaysAgo = now.minusDays(10);

        // #1 今日 Java 岗，#2 10 天前 PHP 停扫旧词岗 -> rescannedMissedCount=0，stoppedSourceCount=1
        jdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary,
                                       observation_status, user_ignored, user_archived, last_seen_at, search_keywords, source_type)
                VALUES
                  (1, 'e1', 'u1', '甲司', 'Java今日', '20-30K', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH'),
                  (2, 'e2', 'u2', '乙司', 'PHP停扫', '18-25K', 'ACTIVE', 0, 0, ?, '["PHP"]', 'KEYWORD_SEARCH')
                """, today.toString(), tenDaysAgo.toString());

        BossService bossService = newBossServiceWithDb(ds);
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(new BossPlatformJobAdapter(bossService)));
        PreferenceProfileService profileSvc = Mockito.mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder()
                .unseenWarnDays(7).unseenDemoteDays(14).build());
        JobLifecycleCleanupService cleanupSvc = new JobLifecycleCleanupService(registry, profileSvc);

        // P1-4：includeStoppedSources=false 时，即使 rescannedMissedCount==0，预览与执行候选均必须为 0
        var previewNoStopped = cleanupSvc.previewStaleCleanup("boss", 7, null, true, true, true, false, now);
        assertEquals(0, previewNoStopped.getRescannedMissedCount());
        assertEquals(1, previewNoStopped.getStoppedSourceCount());
        assertEquals(0, previewNoStopped.getVerifiableCount());
        assertTrue(cleanupSvc.selectCandidatesForLiveVerify("boss", 7, null, true, true, true, false, 15, now).isEmpty());

        var previewWithStopped = cleanupSvc.previewStaleCleanup("boss", 7, null, true, true, true, true, now);
        assertEquals(1, previewWithStopped.getVerifiableCount());
        assertEquals(1, cleanupSvc.selectCandidatesForLiveVerify("boss", 7, null, true, true, true, true, 15, now).size());

        // P1-6a：批量更新 SQL 异常必须抛出 IllegalStateException，绝不静默返回空列表
        assertThrows(IllegalStateException.class, () ->
                SqlPlatformTableHelper.batchUpdateObservationStatusDetailed(
                        ds, "non_existent_table_xyz", "id", List.of(1L), BossService.OBS_CLOSED_CONFIRMED));

        // P1-6b：详情核验写库失败（recordVerifiedActiveObservation 返回 false）时，必须标记为 UNCONFIRMED 而非 ACTIVE
        var failingAdapter = Mockito.spy(new BossPlatformJobAdapter(bossService));
        Mockito.doReturn(false).when(failingAdapter).recordVerifiedActiveObservation(
                any(), any(), any(), any(), any(), any(), any());
        PlatformJobAdapterRegistry failingRegistry = new PlatformJobAdapterRegistry(List.of(failingAdapter));
        JobLifecycleCleanupService failingCleanup = new JobLifecycleCleanupService(failingRegistry, profileSvc);
        PlatformCommFetcher mockFetcher = Mockito.mock(PlatformCommFetcher.class);
        when(mockFetcher.fetchSingleJobDetail(anyString(), any(), any())).thenReturn(
                new PlatformCommFetcher.FetchedJobDetail(
                        PlatformCommFetcher.STATUS_SUCCESS, "ok", "e1", "u1", "Java今日", "甲司",
                        "20-30K", "上海", "3-5年", "本科", null, null, null, null, null, null,
                        "刚刚活跃", "完整岗位职责描述长度足够。", null, null));
        JobAvailabilityVerifyService verifySvc = new JobAvailabilityVerifyService(failingRegistry, failingCleanup);
        verifySvc.setOptionalDependencies(mockFetcher, null, null, profileSvc, null, null, ms -> {});
        var snap = verifySvc.startVerification("boss",
                JobAvailabilityVerifyService.VerifyStartRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_IDS)
                        .ids(List.of(1L))
                        .build());
        for (int i = 0; i < 60 && "RUNNING".equals(snap.state()); i++) {
            Thread.sleep(30);
            snap = verifySvc.getSnapshot("boss");
        }
        assertEquals(0, snap.activeCount());
        assertEquals(1, snap.unconfirmedCount());
        assertEquals("UNCONFIRMED", snap.items().getFirst().status());
        assertTrue(snap.items().getFirst().message().contains("写入本地数据库失败"));
        verifySvc.shutdown();
    }

    @Test
    void soeScopedIdsVerifyDoesNotExpireUnselectedRowsAndReportsMissingDeadlineHonestly(@TempDir Path dir) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dir.resolve("soe-verify.db") + "?busy_timeout=500&journal_mode=WAL");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE soe_data (
                  id INTEGER PRIMARY KEY,
                  job_key TEXT,
                  company_name TEXT,
                  job_name TEXT,
                  salary TEXT,
                  recruitment_status TEXT,
                  delivery_status TEXT DEFAULT '未投递',
                  observation_status TEXT DEFAULT 'ACTIVE',
                  user_ignored INTEGER DEFAULT 0,
                  user_archived INTEGER DEFAULT 0,
                  deadline_at TEXT,
                  closed_at TEXT,
                  created_at TEXT,
                  updated_at TEXT
                )
                """);
        LocalDateTime now = LocalDateTime.now();
        String past = now.minusDays(5).toString();
        String future = now.plusDays(10).toString();
        String fixedUpdated = now.minusDays(20).toString();

        // #1 未勾选但已过期（勾选核验绝不可误动它）；#2 勾选的已忽略过期岗；#3 勾选的缺截止日岗；#4 勾选的报名期内岗
        jdbc.update("""
                INSERT INTO soe_data (id, job_key, company_name, job_name, recruitment_status, observation_status,
                                      user_ignored, user_archived, deadline_at, updated_at)
                VALUES
                  (1, 'soe:1', '国家电网', '未勾选过期岗', '在招', 'ACTIVE', 0, 0, ?, ?),
                  (2, 'soe:2', '中石油', '忽略的过期岗', '在招', 'ACTIVE', 1, 0, ?, ?),
                  (3, 'soe:3', '中移动', '无截止日岗', '在招', 'ACTIVE', 0, 0, NULL, ?),
                  (4, 'soe:4', '中航工业', '报名期内岗', '在招', 'ACTIVE', 0, 0, ?, ?)
                """, past, fixedUpdated, past, fixedUpdated, fixedUpdated, future, fixedUpdated);

        var soeMapper = Mockito.mock(com.zeqi.application.soe.mapper.SoeJobMapper.class);
        when(soeMapper.selectById(any())).thenAnswer(inv -> {
            Long id = inv.getArgument(0);
            return jdbc.query("SELECT * FROM soe_data WHERE id = ?",
                    new org.springframework.jdbc.core.BeanPropertyRowMapper<>(com.zeqi.application.soe.entity.SoeJobEntity.class),
                    id).stream().findFirst().orElse(null);
        });
        var soeAdapter = new com.zeqi.application.scoring.platform.SoePlatformJobAdapter(soeMapper, ds);
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(soeAdapter));
        PreferenceProfileService profileSvc = Mockito.mock(PreferenceProfileService.class);
        JobLifecycleCleanupService cleanupSvc = new JobLifecycleCleanupService(registry, profileSvc);
        var soeService = Mockito.mock(com.zeqi.application.soe.service.SoeService.class);

        JobAvailabilityVerifyService verifySvc = new JobAvailabilityVerifyService(registry, cleanupSvc);
        verifySvc.setOptionalDependencies(null, null, null, profileSvc, null, soeService, ms -> {});

        var snap = verifySvc.startVerification(ScoringModels.PLATFORM_SOE,
                JobAvailabilityVerifyService.VerifyStartRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_IDS)
                        .ids(List.of(2L, 3L, 4L))
                        .build());

        assertEquals("COMPLETED", snap.state());
        assertEquals(1, snap.closedCount(), "已过截止日的勾选忽略岗应标记为停招");
        assertEquals(1, snap.unconfirmedCount(), "缺截止日岗应诚实标为 UNCONFIRMED 而非在招");
        assertEquals(1, snap.activeCount(), "未来截止日岗应标为在招");
        // 未勾选的 #1 严禁被误改，且绝不调用全表 expireOverdueJobs
        Mockito.verify(soeService, Mockito.never()).expireOverdueJobs(any());
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT observation_status FROM soe_data WHERE id=1", String.class));
        assertEquals("CLOSED_CONFIRMED", jdbc.queryForObject("SELECT observation_status FROM soe_data WHERE id=2", String.class));
        assertEquals(fixedUpdated, jdbc.queryForObject("SELECT updated_at FROM soe_data WHERE id=2", String.class));
        verifySvc.shutdown();
    }

    @Test
    void lifecycleReviewFixesSoeStalenessUnfavoriteUndoGuardPrioritySampleOrderAndChangeLog30d(@TempDir Path dir) {
        // 1. 央国企真实表结构（无 last_detail_fetched_at / last_verified_active_at）刷新观测陈旧度必须生效
        SQLiteDataSource soeDs = new SQLiteDataSource();
        soeDs.setUrl("jdbc:sqlite:" + dir.resolve("soe-staleness-105.db") + "?busy_timeout=500&journal_mode=WAL");
        JdbcTemplate soeJdbc = new JdbcTemplate(soeDs);
        soeJdbc.execute("""
                CREATE TABLE soe_data (
                  id INTEGER PRIMARY KEY,
                  job_key TEXT,
                  company_name TEXT,
                  job_name TEXT,
                  salary TEXT,
                  recruitment_status TEXT,
                  delivery_status TEXT DEFAULT '未投递',
                  observation_status TEXT DEFAULT 'ACTIVE',
                  user_ignored INTEGER DEFAULT 0,
                  user_archived INTEGER DEFAULT 0,
                  last_seen_at TEXT,
                  deadline_at TEXT,
                  closed_at TEXT,
                  created_at TEXT,
                  updated_at TEXT
                )
                """);
        LocalDateTime now = LocalDateTime.now();
        soeJdbc.update("""
                INSERT INTO soe_data (id, job_key, company_name, job_name, recruitment_status, observation_status, last_seen_at, deadline_at)
                VALUES
                  (1, 'soe:old', '中建集团', '久未见央企岗', '在招', 'ACTIVE', ?, ?),
                  (2, 'soe:fresh', '中铁建', '新复现央企岗', '在招', 'UNSEEN_RECENTLY', ?, ?)
                """, now.minusDays(15).toString(), now.plusDays(20).toString(),
                now.minusHours(3).toString(), now.plusDays(20).toString());

        var soeMapper = Mockito.mock(com.zeqi.application.soe.mapper.SoeJobMapper.class);
        var soeAdapter = new com.zeqi.application.scoring.platform.SoePlatformJobAdapter(soeMapper, soeDs);
        int refreshed = soeAdapter.refreshObservationStaleness(7);
        assertEquals(2, refreshed, "soe_data 无详情时间列时应自动退化为仅按 last_seen_at 刷新");
        assertEquals(BossService.OBS_UNSEEN_RECENTLY,
                soeJdbc.queryForObject("SELECT observation_status FROM soe_data WHERE id=1", String.class));
        assertEquals(BossService.OBS_ACTIVE,
                soeJdbc.queryForObject("SELECT observation_status FROM soe_data WHERE id=2", String.class));

        // 2. 央国企全局核验超过 100 岗时，全部计数与重评公司都应完整覆盖，仅明细 items 截断 100 条
        for (int i = 1; i <= 105; i++) {
            soeJdbc.update("""
                    INSERT INTO soe_data (id, job_key, company_name, job_name, recruitment_status, observation_status, last_seen_at, deadline_at)
                    VALUES (?, ?, ?, ?, '在招', 'ACTIVE', ?, ?)
                    """, 1000L + i, "soe:ov:" + i, i <= 60 ? "国家电网" : "中国电信",
                    "过期岗-" + i, now.minusDays(5).toString(), now.minusDays(2).toString());
        }
        when(soeMapper.selectList(any())).thenAnswer(inv -> soeJdbc.query(
                "SELECT * FROM soe_data ORDER BY id",
                new org.springframework.jdbc.core.BeanPropertyRowMapper<>(com.zeqi.application.soe.entity.SoeJobEntity.class)));
        var soeService = Mockito.mock(com.zeqi.application.soe.service.SoeService.class);
        when(soeService.expireOverdueJobs(any())).thenAnswer(inv ->
                soeJdbc.update("UPDATE soe_data SET observation_status='CLOSED_CONFIRMED', recruitment_status='已过截止' WHERE id >= 1001"));
        PreScreenScoringService mockPreScreen = Mockito.mock(PreScreenScoringService.class);
        PreferenceProfileService mockProfileSvc = Mockito.mock(PreferenceProfileService.class);
        when(mockProfileSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder().build());

        PlatformJobAdapterRegistry soeRegistry = new PlatformJobAdapterRegistry(List.of(soeAdapter));
        JobLifecycleCleanupService soeCleanup = new JobLifecycleCleanupService(soeRegistry, mockProfileSvc);
        JobAvailabilityVerifyService soeVerify = new JobAvailabilityVerifyService(soeRegistry, soeCleanup);
        soeVerify.setOptionalDependencies(null, null, mockPreScreen, mockProfileSvc, null, soeService, ms -> {});
        var soeSnap = soeVerify.startVerification(ScoringModels.PLATFORM_SOE,
                JobAvailabilityVerifyService.VerifyStartRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_STALE_UNSEEN)
                        .build());
        assertEquals("COMPLETED", soeSnap.state());
        assertEquals(105, soeSnap.total(), "超过 100 条过期央企岗应保持真实总数 105 而非截断长度 100");
        assertEquals(105, soeSnap.closedCount(), "超过 100 条过期央企岗应全部计入 closedCount");
        assertEquals(105, soeSnap.processed());
        assertEquals(100, soeSnap.items().size(), "仅明细展示列表保留前 100 条");
        Mockito.verify(mockPreScreen, Mockito.times(1)).rescoreCompaniesJobsAllTracks(
                Mockito.eq(ScoringModels.PLATFORM_SOE),
                Mockito.argThat(set -> set.contains("国家电网") && set.contains("中国电信")),
                any());
        soeVerify.shutdown();

        // 3. Boss 平台取关排除 + 撤销防并发覆盖 + 停扫来源优先于最近扫描窗口 + 样本按原因优先级排序 + 30天异动全量计数
        SQLiteDataSource bossDs = createBossDb(dir, "boss-review-fixes.db");
        JdbcTemplate bossJdbc = new JdbcTemplate(bossDs);
        LocalDateTime baseNow = LocalDateTime.of(2026, 12, 15, 18, 0);
        LocalDateTime tenDaysAgo = baseNow.minusDays(10);

        bossJdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary,
                                       observation_status, user_ignored, user_archived, last_seen_at,
                                       search_keywords, source_type, is_platform_favorite)
                VALUES
                  (1, 'fav_on', 'u1', '甲司', '收藏中', '20K', 'ACTIVE', 0, 0, ?, '["Java"]', 'PLATFORM_FAVORITE', 1),
                  (2, 'fav_off', 'u2', '乙司', '已取关', '20K', 'ACTIVE', 0, 0, ?, '["Java"]', 'PLATFORM_FAVORITE', 0),
                  (3, 'fav_kw', 'u3', '丙司', '搜索并收藏', '20K', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH', 1),
                  (4, 'targeted_same_day', 'u4', '丁司', '主动寻岗同日', '20K', 'ACTIVE', 0, 0, ?, '["Java"]', 'TARGETED_SEARCH', 0)
                """, tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString(), tenDaysAgo.toString());

        BossService bossService = newBossServiceWithDb(bossDs);
        Map<String, LocalDateTime> favTimes = bossService.listPlatformFavoriteTimes();
        assertTrue(favTimes.containsKey("fav_on:u1"));
        assertFalse(favTimes.containsKey("fav_off:u2"), "显式取消平台收藏（is_platform_favorite=0）后绝不可再被纳入平台收藏盯防集合");
        assertTrue(favTimes.containsKey("fav_kw:u3"), "关键词来源但已同步为平台收藏（is_platform_favorite=1）应纳入收藏盯防集合");

        // 撤销防并发覆盖：先批量软收起 #1,#2 -> 将 #2 升级为手动停招(1) -> 撤销软收起时仅恢复 #1，保留 #2 的手动停招
        PlatformJobAdapterRegistry bossRegistry = new PlatformJobAdapterRegistry(List.of(new BossPlatformJobAdapter(bossService)));
        JobLifecycleCleanupService bossCleanup = new JobLifecycleCleanupService(bossRegistry, mockProfileSvc);
        var foldRes = bossCleanup.executeBatchStatusUpdate("boss",
                JobLifecycleCleanupService.BatchObservationStatusRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_IDS)
                        .status(BossService.OBS_STALE_ARCHIVED)
                        .ids(List.of(1L, 2L))
                        .build());
        assertEquals(2, foldRes.getAffectedCount());
        bossCleanup.executeBatchStatusUpdate("boss",
                JobLifecycleCleanupService.BatchObservationStatusRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_IDS)
                        .status(BossService.OBS_CLOSED_CONFIRMED)
                        .ids(List.of(2L))
                        .build());
        var undoFold = bossCleanup.executeBatchStatusUpdate("boss",
                JobLifecycleCleanupService.BatchObservationStatusRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_RESTORE_STATES)
                        .restoreStates(foldRes.getPreviousStates())
                        .build());
        assertEquals(1, undoFold.getAffectedCount(), "已被后续手动归档覆盖的记录在撤销旧批次时必须跳过");
        assertEquals(0, bossJdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=1", Integer.class));
        assertEquals(1, bossJdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=2", Integer.class));

        // 停扫来源（主动寻岗 #4、平台收藏 #1）即使落盘日与普通关键词岗 #3 同属平台最近扫描日，也必须归类为停扫来源，而非误归为最近扫描岗
        var previewTargeted = bossCleanup.previewStaleCleanup("boss", 7, null, true, true, false, false, baseNow);
        assertEquals(0, previewTargeted.getMatchedCount());
        assertEquals(2, previewTargeted.getStoppedSourceCount(), "平台收藏(#1)与主动寻岗(#4)必须归类为停扫/非定时来源");
        assertEquals(1, previewTargeted.getSeenOnLatestScanCount(), "仅普通关键词岗(#3)属于最近扫描窗口保护分类");

        // 预览 sampleJobs 顺序必须与真实核验 selectCandidatesForLiveVerify 一致：复扫未命中优先于更老的停扫来源
        bossJdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary,
                                       observation_status, user_ignored, user_archived, last_seen_at,
                                       search_keywords, source_type)
                VALUES
                  (10, 'fresh_java', 'u10', '新司', 'Java今日', '25K', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH'),
                  (11, 'missed_java', 'u11', '漏司', 'Java复扫未命中', '25K', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH'),
                  (12, 'older_php', 'u12', '老司', 'PHP极老停扫', '25K', 'ACTIVE', 0, 0, ?, '["PHP"]', 'KEYWORD_SEARCH')
                """, baseNow.minusHours(1).toString(), baseNow.minusDays(8).toString(), baseNow.minusDays(25).toString());
        var orderedPreview = bossCleanup.previewStaleCleanup("boss", 7, null, true, true, true, true, baseNow);
        assertFalse(orderedPreview.getSampleJobs().isEmpty());
        assertEquals(11L, orderedPreview.getSampleJobs().getFirst().getId(),
                "预览首批样本应与真实核验同序：复扫未命中（#11）排在更老的停扫来源（#12）之前");

        // 30 天异动全量查询（单条星标接口与列表接口对齐，不被 LIMIT 5 截断）
        JobChangeLogService changeLogSvc = new JobChangeLogService(bossDs);
        for (int i = 0; i < 7; i++) {
            bossJdbc.update("""
                    INSERT INTO job_change_log (platform, job_key, field_name, change_type, summary, detected_at)
                    VALUES ('boss', 'fav_on:u1', 'salary', 'SALARY_UP', ?, ?)
                    """, "第" + i + "次变动", now.minusDays(i + 1).toString());
        }
        bossJdbc.update("""
                INSERT INTO job_change_log (platform, job_key, field_name, change_type, summary, detected_at)
                VALUES ('boss', 'fav_on:u1', 'salary', 'SALARY_DOWN', '45天前旧变动', ?)
                """, now.minusDays(45).toString());
        assertEquals(7, changeLogSvc.loadRecentChangesForJob("boss", "fav_on:u1", 30).size(),
                "30 天单岗异动查询应返回完整 7 条而非被 LIMIT 5 截断，并排除 45 天前记录");
    }

    @Test
    void jdBackfillRefreshesVerifiedActivePreviewVerifySamplesMatchActualOrderAndActiveVerifyRescoresPeers(@TempDir Path dir) throws Exception {
        SQLiteDataSource ds = createBossDb(dir, "polish-verify.db");
        JdbcTemplate jdbc = new JdbcTemplate(ds);
        LocalDateTime now = LocalDateTime.of(2026, 12, 15, 19, 0);
        LocalDateTime twentyDaysAgo = now.minusDays(20);
        LocalDateTime tenDaysAgo = now.minusDays(10);
        LocalDateTime thirtyDaysAgo = now.minusDays(30);

        // #1: 20 天前缺 JD 且为 UNSEEN_RECENTLY（用于验补拉 JD 续鲜）；#2: 10 天前最近扫描仍出现(NO_RECENT_SCAN)；#3: 30 天前停扫来源(STOPPED_SOURCE)
        jdbc.update("""
                INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary,
                                       job_description, observation_status, user_ignored, user_archived,
                                       last_seen_at, search_keywords, source_type)
                VALUES
                  (1, 'e_jd', 'u1', '同司测试', '缺JD老岗', '25-35K', '', 'UNSEEN_RECENTLY', 0, 0, ?, '["Go"]', 'KEYWORD_SEARCH'),
                  (2, 'e_recent', 'u2', '甲司', '最近扫描岗A', '20-30K', '有描述', 'ACTIVE', 0, 0, ?, '["Java"]', 'KEYWORD_SEARCH'),
                  (3, 'e_stopped', 'u3', '乙司', '停扫旧岗B', '20-30K', '有描述', 'ACTIVE', 0, 0, ?, '["PHP"]', 'TARGETED_SEARCH')
                """, twentyDaysAgo.toString(), tenDaysAgo.toString(), thirtyDaysAgo.toString());

        BossService bossService = newBossServiceWithDb(ds);
        // 1. P1：补拉完整 JD 必须同步更新 last_verified_active_at 并恢复 ACTIVE，同时绝不修改 last_seen_at
        bossService.fillMissingJobDescription(1L, "负责核心高并发后端架构研发与线上稳定性保障。");
        assertEquals(twentyDaysAgo.toString(), jdbc.queryForObject("SELECT last_seen_at FROM boss_data WHERE id=1", String.class));
        assertNotNull(jdbc.queryForObject("SELECT last_verified_active_at FROM boss_data WHERE id=1", String.class));
        assertEquals(BossService.OBS_ACTIVE, jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=1", String.class));
        assertEquals(BossService.OBS_ACTIVE, BossService.resolveEffectiveObservationStatus(bossService.getBossJobById(1L), 7, now));

        // 2. P2：预览 sampleJobs（本地收起）与 verifySampleJobs（联网核验）各自对齐真实候选名单
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(new BossPlatformJobAdapter(bossService)));
        PreferenceProfileService profileSvc = Mockito.mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder()
                .unseenWarnDays(7).unseenDemoteDays(14).build());
        JobLifecycleCleanupService cleanupSvc = new JobLifecycleCleanupService(registry, profileSvc);

        var preview = cleanupSvc.previewStaleCleanup("boss", 7, null, true, true, true, true, now);
        assertEquals(List.of(3L), preview.getSampleJobs().stream().map(JobLifecycleCleanupService.CleanupSampleJob::getId).toList(),
                "本地收起示例应只包含模式 B 命中的停扫旧岗 B(#3)");
        assertEquals(2L, preview.getVerifySampleJobs().getFirst().getId(),
                "联网核验示例首条应为优先级更高的最近扫描岗 A(#2)");
        var actualTop1 = cleanupSvc.selectCandidatesForLiveVerify("boss", 7, null, true, true, true, true, 1, now);
        assertEquals(preview.getVerifySampleJobs().getFirst().getId(), actualTop1.getFirst().getId(),
                "联网核验预览首条必须与额度=1 时的真实首批核验岗位完全一致");

        // 3. P2：实测确认老岗仍在招（ACTIVE）后，必须把所属公司纳入同公司跨方向批量重评
        PreScreenScoringService mockPreScreen = Mockito.mock(PreScreenScoringService.class);
        PlatformCommFetcher mockFetcher = Mockito.mock(PlatformCommFetcher.class);
        when(mockFetcher.fetchSingleJobDetail(anyString(), any(), any())).thenReturn(
                new PlatformCommFetcher.FetchedJobDetail(
                        PlatformCommFetcher.STATUS_SUCCESS, "ok", "e_recent", "u2", "最近扫描岗A", "甲司",
                        "22-32K", "上海", "3-5年", "本科", null, null, null, null, null, null,
                        "刚刚活跃", "完整在招职位描述内容。", null, null));
        PlatformCommSyncService mockCommSync = Mockito.mock(PlatformCommSyncService.class);
        JobAvailabilityVerifyService verifySvc = new JobAvailabilityVerifyService(registry, cleanupSvc);
        verifySvc.setOptionalDependencies(mockFetcher, null, mockPreScreen, profileSvc, null, null, ms -> {});
        ReflectionTestUtils.setField(verifySvc, "platformCommSyncService", mockCommSync);
        var snap = verifySvc.startVerification("boss",
                JobAvailabilityVerifyService.VerifyStartRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_IDS)
                        .ids(List.of(2L))
                        .build());
        for (int i = 0; i < 60 && "RUNNING".equals(snap.state()); i++) {
            Thread.sleep(30);
            snap = verifySvc.getSnapshot("boss");
        }
        assertEquals(1, snap.activeCount());
        Mockito.verify(mockCommSync, Mockito.times(1)).syncSnapshotsAvailabilityForLocalJob(
                "boss", 2L, PlatformCommSyncService.AVAIL_ACTIVE, null);
        Mockito.verify(mockPreScreen, Mockito.times(1)).rescoreCompaniesJobsAllTracks(
                Mockito.eq("boss"),
                Mockito.argThat(set -> set.contains("甲司")),
                any());

        // 4. 核验完成横幅 dismissFinishedRun 应持久清回 IDLE，避免切平台后重复出现
        var dismissed = verifySvc.dismissFinishedRun("boss", snap.runId());
        assertEquals("IDLE", dismissed.state());
        assertEquals("IDLE", verifySvc.getSnapshot("boss").state());

        // 5. STATUS_LINK_INVALID（如智联 404）在核验时必须保守记为 UNCONFIRMED，绝不误标停招且不触发失败熔断
        when(mockFetcher.fetchSingleJobDetail(anyString(), any(), any())).thenReturn(
                PlatformCommFetcher.FetchedJobDetail.linkInvalid("原平台链接返回 404（页面不存在），未能确认停招"));
        var snap404 = verifySvc.startVerification("boss",
                JobAvailabilityVerifyService.VerifyStartRequest.builder()
                        .mode(JobLifecycleCleanupService.MODE_IDS)
                        .ids(List.of(2L, 3L))
                        .build());
        for (int i = 0; i < 60 && "RUNNING".equals(snap404.state()); i++) {
            Thread.sleep(30);
            snap404 = verifySvc.getSnapshot("boss");
        }
        assertEquals("COMPLETED", snap404.state(), "404 链接失效不应触发连续失败熔断");
        assertEquals(0, snap404.closedCount(), "404 页面绝不可误标停招");
        assertEquals(2, snap404.unconfirmedCount());
        assertEquals("ACTIVE", jdbc.queryForObject("SELECT observation_status FROM boss_data WHERE id=2", String.class));
        verifySvc.shutdown();
    }
}
