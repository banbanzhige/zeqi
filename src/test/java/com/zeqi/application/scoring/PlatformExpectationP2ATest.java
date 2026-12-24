package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.scoring.controller.ScoringController;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.Job51OptionEntity;
import com.zeqi.application.entity.LiepinOptionEntity;
import com.zeqi.application.mapper.BossJobDataMapper;
import com.zeqi.application.scoring.dto.MarketInsightModels;
import com.zeqi.application.scoring.dto.PlatformExpectationModels;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationSyncStateEntity;
import com.zeqi.application.scoring.mapper.PlatformExpectationBindingMapper;
import com.zeqi.application.scoring.mapper.PlatformExpectationSyncStateMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.service.*;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.boss.BossPlatformFeedProvider;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.sqlite.SQLiteDataSource;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static com.zeqi.application.scoring.dto.PlatformExpectationModels.STATUS_EMPTY;
import static com.zeqi.application.scoring.dto.PlatformExpectationModels.STATUS_ERROR;
import static com.zeqi.application.scoring.dto.PlatformExpectationModels.STATUS_SUCCESS;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * T-18（P2-A）：通用自选期望底座、登录 6h 节流、方案 A 对账边界、两阶段收藏同步与行情来源保护单测。
 */
class PlatformExpectationP2ATest {

    @TempDir
    Path tempDir;

    @Test
    void schemaInitializerCreatesExpectationTablesAndFourPlatformSourceColumns() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("p2a-schema.db"));
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("CREATE TABLE boss_data (id INTEGER PRIMARY KEY AUTOINCREMENT, encrypt_id TEXT, job_name TEXT, recruitment_status TEXT, created_at TEXT, updated_at TEXT)");
            stmt.executeUpdate("CREATE TABLE boss_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT)");
            stmt.executeUpdate("CREATE TABLE zhilian_data (id INTEGER PRIMARY KEY AUTOINCREMENT, job_id TEXT, job_title TEXT)");
            stmt.executeUpdate("CREATE TABLE zhilian_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT)");
            stmt.executeUpdate("CREATE TABLE liepin_data (job_id BIGINT PRIMARY KEY, job_title TEXT)");
            stmt.executeUpdate("CREATE TABLE liepin_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT)");
            stmt.executeUpdate("CREATE TABLE job51_data (job_id BIGINT PRIMARY KEY, job_title TEXT)");
            stmt.executeUpdate("CREATE TABLE job51_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT)");
        }

        new ScoringSchemaInitializer(ds).ensureSchema();

        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            for (String table : List.of("boss_data", "zhilian_data", "liepin_data", "job51_data")) {
                Set<String> cols = readColumns(stmt, table);
                assertTrue(cols.contains("source_type"), table + " 缺少 source_type");
                assertTrue(cols.contains("source_expect_id"), table + " 缺少 source_expect_id");
                assertTrue(cols.contains("source_expect_label"), table + " 缺少 source_expect_label");
                assertTrue(cols.contains("is_platform_favorite"), table + " 缺少 is_platform_favorite");
            }
            for (String cfg : List.of("boss_config", "zhilian_config", "liepin_config", "job51_config")) {
                Set<String> cols = readColumns(stmt, cfg);
                assertTrue(cols.contains("enable_expect_feed"), cfg + " 缺少 enable_expect_feed");
                assertTrue(cols.contains("enable_keyword_search"), cfg + " 缺少 enable_keyword_search");
            }
            Set<String> bindingCols = readColumns(stmt, "platform_expectation_binding");
            assertTrue(bindingCols.containsAll(List.of("platform", "expect_id", "expect_label", "track_id", "enabled", "removed_on_platform", "dismissed", "manual_bound")));
            Set<String> syncCols = readColumns(stmt, "platform_expectation_sync_state");
            assertTrue(syncCols.containsAll(List.of("platform", "last_synced_at", "auto_enabled_once")));
        }
    }

    @Test
    void bossJsonParsersExtractExpectationsAndFavoritesAccurately() {
        String expectJson = """
                {
                  "code": 0,
                  "zpData": {
                    "expectList": [
                      {
                        "encryptExpectId": "exp_001",
                        "positionName": "AI产品经理",
                        "position": 110101,
                        "locationName": "北京",
                        "location": 101010100,
                        "lowSalary": 25,
                        "highSalary": 40
                      },
                      {
                        "expectId": "exp_002",
                        "positionName": "大模型运营",
                        "locationName": "上海",
                        "salaryDesc": "20-35K"
                      }
                    ]
                  }
                }
                """;
        List<DetectedExpectation> expectations = BossPlatformFeedProvider.parseExpectationsFromJson(expectJson);
        assertEquals(2, expectations.size());
        assertEquals("exp_001", expectations.get(0).expectId());
        assertEquals("AI产品经理", expectations.get(0).positionName());
        assertEquals("北京", expectations.get(0).cityName());
        assertEquals("101010100", expectations.get(0).cityCode());
        assertEquals(25, expectations.get(0).salaryMinK());
        assertEquals(40, expectations.get(0).salaryMaxK());
        assertEquals("25-40K", expectations.get(0).salaryDesc());
        assertEquals(20, expectations.get(1).salaryMinK());
        assertEquals(35, expectations.get(1).salaryMaxK());

        String favJson = """
                {
                  "code": 0,
                  "zpData": {
                    "jobList": [
                      {
                        "encryptJobId": "job_abc",
                        "encryptBossId": "boss_xyz",
                        "jobName": "高级AI产品经理",
                        "brandName": "星河智能",
                        "salaryDesc": "30-50K·15薪",
                        "cityName": "北京",
                        "areaDistrict": "海淀区",
                        "jobExperience": "3-5年",
                        "jobDegree": "本科",
                        "jobLabels": ["双休", "年终奖"]
                      }
                    ]
                  }
                }
                """;
        List<PlatformFavoriteItem> favs = BossPlatformFeedProvider.parseFavoritesFromJson(favJson);
        assertEquals(1, favs.size());
        assertEquals("job_abc", favs.get(0).externalJobKey());
        assertEquals("boss_xyz", favs.get(0).encryptUserId());
        assertEquals("高级AI产品经理", favs.get(0).jobName());
        assertEquals("北京·海淀区", favs.get(0).location());
        assertEquals("https://www.zhipin.com/job_detail/job_abc.html", favs.get(0).jobUrl());
    }

    @Test
    void optionAReconcileRespectsAutoEnableOnceSmartBindingAndSafeRemoval() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        JobTrackService trackService = mock(JobTrackService.class);
        BossService bossService = mock(BossService.class);
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        service.setJobTrackServiceForTesting(trackService);
        service.setBossServiceForTesting(bossService);

        // 场景 1：已有自定义默认主岗「ai」，Boss 探测到 1 条同名轨「AI产品经理」与 1 条全新平台方向「运维工程师」->
        // 同名轨自动合并挂载；全新平台方向自动导入为独立可见可选的 JobTrack（不覆盖 ai）；首次自动启用 enable_expect_feed=1
        JobTrackEntity customAiTrack = makeTrack(1L, "ai", 1, "[\"ai\"]");
        JobTrackEntity existingPmTrack = makeTrack(2L, "AI产品经理", 0, "[\"AI产品经理\"]");
        List<JobTrackEntity> trackRepo = new ArrayList<>(List.of(customAiTrack, existingPmTrack));
        when(trackService.listTrackEntities()).thenAnswer(inv -> new ArrayList<>(trackRepo));
        AtomicLong nextTrackId = new AtomicLong(10L);
        when(trackService.createTrack(any())).thenAnswer(inv -> {
            com.zeqi.application.scoring.dto.JobTrackModels.CreateJobTrackRequest req = inv.getArgument(0);
            long tid = nextTrackId.incrementAndGet();
            JobTrackEntity added = makeTrack(tid, req.getName(), 0, "[\"" + req.getName() + "\"]");
            added.setProfileId(tid);
            trackRepo.add(added);
            return com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto.builder()
                    .id(tid).name(req.getName()).profileId(tid).enabled(true).build();
        });

        var firstResult = service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok", List.of(
                        new DetectedExpectation("e1", "AI产品经理 · 北京", "AI产品经理", null, "北京", "101010100", "25-40K", 25, 40),
                        new DetectedExpectation("e2", "运维工程师 · 南宁", "运维工程师", null, "南宁", "101300100", "8-12K", 8, 12)
                )));
        assertTrue(firstResult.autoEnabledNow());
        verify(bossService, times(1)).saveOrUpdateFirstSelective(argThat(c -> Integer.valueOf(1).equals(c.getEnableExpectFeed())));
        verify(trackService, times(1)).ensureTrackBoundToPlatform(2L, "boss"); // 同名方向自动合并挂载
        verify(trackService, times(1)).createTrack(argThat(req -> "运维工程师".equals(req.getName()))); // 全新自选方向自动导入建轨
        assertEquals(2, store.bindings.size());
        assertEquals(2L, store.findByExpectId("e1").getTrackId());
        assertEquals(11L, store.findByExpectId("e2").getTrackId());
        assertEquals(1, store.findByExpectId("e2").getEnabled());

        // 场景 2：二次同步（e1 薪资变化，e2 已被用户手动删除标记 dismissed=1）->
        // 不再重复自动启用 enable_expect_feed；e1 保持原绑定且刷新薪资；e2 绝不强行重建轨道！
        PlatformExpectationBindingEntity dismissedE2 = store.findByExpectId("e2");
        dismissedE2.setTrackId(null);
        dismissedE2.setEnabled(0);
        dismissedE2.setDismissed(1);
        trackRepo.removeIf(t -> Long.valueOf(11L).equals(t.getId()));

        var secondResult = service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok", List.of(
                        new DetectedExpectation("e1", "AI产品经理 · 北京", "AI产品经理", null, "北京", "101010100", "30-50K", 30, 50),
                        new DetectedExpectation("e2", "运维工程师 · 南宁", "运维工程师", null, "南宁", "101300100", "8-12K", 8, 12)
                )));
        assertFalse(secondResult.autoEnabledNow());
        verify(bossService, times(1)).saveOrUpdateFirstSelective(any()); // 仍只被首次自动打开过 1 次
        verify(trackService, times(1)).createTrack(any()); // dismissed=1 的方向绝不复活重建！

        PlatformExpectationBindingEntity e1 = store.findByExpectId("e1");
        PlatformExpectationBindingEntity e2After = store.findByExpectId("e2");
        assertNotNull(e1);
        assertEquals("30-50K", e1.getSalaryDesc());
        assertEquals(2L, e1.getTrackId());
        assertNotNull(e2After);
        assertNull(e2After.getTrackId());
        assertEquals(1, e2After.getDismissed());

        // 场景 3：用户在平台删除了 e2 -> 仅标 removedOnPlatform=1 且停用采集，不删除记录与轨道
        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok", List.of(
                        new DetectedExpectation("e1", "AI产品经理 · 北京", "AI产品经理", null, "北京", "101010100", "30-50K", 30, 50)
                ), true));
        PlatformExpectationBindingEntity removedE2 = store.findByExpectId("e2");
        assertNotNull(removedE2);
        assertEquals(1, removedE2.getRemovedOnPlatform());
        assertEquals(0, removedE2.getEnabled());
    }

    @Test
    void loginAutoSyncThrottleEnforcesSixHourCooldown() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationProvider provider = mock(PlatformExpectationProvider.class);
        when(provider.supportsExpectationDetection("boss")).thenReturn(true);

        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        service.setExpectationProvidersForTesting(List.of(provider));

        assertTrue(service.shouldAutoSyncOnLogin("boss"), "从未同步过的平台首次登录应允许自动同步");

        PlatformExpectationSyncStateEntity recent = new PlatformExpectationSyncStateEntity();
        recent.setPlatform("boss");
        recent.setLastSyncedAt(LocalDateTime.now().minusHours(2));
        store.syncStates.put("boss", recent);
        assertFalse(service.shouldAutoSyncOnLogin("boss"), "6 小时内重复登录应跳过自动同步");

        recent.setLastSyncedAt(LocalDateTime.now().minusHours(7));
        assertTrue(service.shouldAutoSyncOnLogin("boss"), "超过 6 小时后应再次允许自动同步");

        // 失败短冷却：首次失败后 4 分钟内不得反复触发自动同步，超过 4 分钟允许重试
        PlatformExpectationSyncStateEntity failed = new PlatformExpectationSyncStateEntity();
        failed.setPlatform("boss");
        failed.setLastStatus(PlatformExpectationModels.STATUS_ERROR);
        failed.setUpdatedAt(LocalDateTime.now().minusMinutes(1));
        store.syncStates.put("boss", failed);
        assertFalse(service.shouldAutoSyncOnLogin("boss"), "失败后 4 分钟短冷却期内应跳过自动同步");

        failed.setUpdatedAt(LocalDateTime.now().minusMinutes(5));
        assertTrue(service.shouldAutoSyncOnLogin("boss"), "超过失败短冷却期后应允许再次自动同步");

        failed.setLastStatus(PlatformExpectationModels.STATUS_NOT_LOGGED_IN);
        failed.setUpdatedAt(LocalDateTime.now().minusMinutes(1));
        assertTrue(service.shouldAutoSyncOnLogin("boss"), "会话过期后重新登录应立即允许同步");
        failed.setLastSyncedAt(LocalDateTime.now().minusHours(2));
        assertFalse(service.shouldAutoSyncOnLogin("boss"), "重新登录仍遵守成功同步的 6 小时冷却");

        // EMPTY（0 条期望）状态仅冷却 15 分钟，不按成功同步锁死 6 小时
        PlatformExpectationSyncStateEntity emptyState = new PlatformExpectationSyncStateEntity();
        emptyState.setPlatform("boss");
        emptyState.setLastStatus(PlatformExpectationModels.STATUS_EMPTY);
        emptyState.setLastSyncedAt(LocalDateTime.now().minusMinutes(5));
        emptyState.setUpdatedAt(LocalDateTime.now().minusMinutes(5));
        store.syncStates.put("boss", emptyState);
        assertFalse(service.shouldAutoSyncOnLogin("boss"), "EMPTY 状态 15 分钟内应避免登录抖动反复重拉");

        emptyState.setLastSyncedAt(LocalDateTime.now().minusMinutes(20));
        emptyState.setUpdatedAt(LocalDateTime.now().minusMinutes(20));
        assertTrue(service.shouldAutoSyncOnLogin("boss"), "EMPTY 状态超过 15 分钟后再次登录应自动重探测");
    }

    @Test
    void completedSyncSignalsAfterWritingResultsAndSkipsCooldownNotifications() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        PlatformExpectationProvider provider = mock(PlatformExpectationProvider.class);
        when(provider.supportsExpectationDetection("boss")).thenReturn(true);
        var item = new DetectedExpectation("synced-1", "验收方向", "验收方向", null, null, null, null, null, null);
        when(provider.detectExpectations("boss"))
                .thenReturn(ExpectationDetectionResult.success("boss", "ok", List.of(item), true))
                .thenReturn(ExpectationDetectionResult.success("boss", "ok", List.of(), true))
                .thenThrow(new IllegalStateException("模拟探测失败"));
        service.setExpectationProvidersForTesting(List.of(provider));

        List<ExpectationSyncCompleted> completedEvents = new ArrayList<>();
        List<ExpectationSyncStateChanged> stateEvents = new ArrayList<>();
        ReflectionTestUtils.setField(service, "eventPublisher", (ApplicationEventPublisher) event -> {
            if (event instanceof ExpectationSyncStateChanged stateChange) {
                stateEvents.add(stateChange);
            } else {
                var change = assertInstanceOf(ExpectationSyncCompleted.class, event);
                assertEquals(change.status(), store.syncStates.get(change.platform()).getLastStatus());
                assertEquals(STATUS_SUCCESS.equals(change.status()) ? 0 : 1,
                        store.findByExpectId("synced-1").getRemovedOnPlatform());
                completedEvents.add(change);
            }
        });

        service.detectAndSync("boss", true);
        service.detectAndSync("boss", true);
        service.detectAndSync("boss", false);
        service.detectAndSync("boss", false);

        assertEquals(List.of(
                new ExpectationSyncStateChanged("boss", true),
                new ExpectationSyncStateChanged("boss", true),
                new ExpectationSyncStateChanged("boss", true)), stateEvents);
        assertEquals(List.of(
                new ExpectationSyncCompleted("boss", STATUS_SUCCESS, 1, true),
                new ExpectationSyncCompleted("boss", STATUS_EMPTY, 0, false),
                new ExpectationSyncCompleted("boss", STATUS_ERROR, 0, false)), completedEvents);
        assertTrue(service.getSyncingPlatforms().isEmpty(), "同步结束后运行中集合应清空");
        verify(provider, times(3)).detectExpectations("boss");
    }

    @Test
    void pendingAutoSyncLifecycleTracksSyncingStateAndIgnoresStaleTokens() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        List<ExpectationSyncStateChanged> stateEvents = new ArrayList<>();
        ReflectionTestUtils.setField(service, "eventPublisher", (ApplicationEventPublisher) event ->
                stateEvents.add(assertInstanceOf(ExpectationSyncStateChanged.class, event)));

        long firstToken = service.markAutoSyncPending("51job");
        assertTrue(service.isPlatformSyncing("job51"));
        assertEquals(List.of("job51"), service.getSyncingPlatforms());

        // 防抖重排后旧令牌失效，清理旧令牌不得提前结束过渡态
        long secondToken = service.markAutoSyncPending("job51");
        service.clearAutoSyncPending("51job", firstToken);
        assertTrue(service.isPlatformSyncing("job51"));

        service.clearAutoSyncPending("job51", secondToken);
        assertFalse(service.isPlatformSyncing("job51"));
        assertTrue(service.getSyncingPlatforms().isEmpty());
        assertEquals(List.of(
                new ExpectationSyncStateChanged("job51", true),
                new ExpectationSyncStateChanged("job51", true),
                new ExpectationSyncStateChanged("job51", false)), stateEvents);
    }

    @Test
    void detectAndFavoriteSyncFastReturnWhileAnotherScanOwnsBrowser() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationSyncStateEntity previous = new PlatformExpectationSyncStateEntity();
        previous.setPlatform("boss");
        previous.setLastStatus(STATUS_SUCCESS);
        previous.setDetectedCount(2);
        store.syncStates.put("boss", previous);
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        PlatformExpectationProvider provider = mock(PlatformExpectationProvider.class);
        when(provider.supportsExpectationDetection("boss")).thenReturn(true);
        PlatformFavoriteSyncer syncer = mock(PlatformFavoriteSyncer.class);
        when(syncer.supportsFavoriteSync("boss")).thenReturn(true);
        service.setExpectationProvidersForTesting(List.of(provider));
        service.setFavoriteSyncersForTesting(List.of(syncer));

        var coordinator = new com.zeqi.worker.scheduler.PlatformMonitorCoordinator();
        assertTrue(coordinator.tryAcquireBrowserSlot("liepin"));
        ReflectionTestUtils.setField(service, "monitorCoordinator", coordinator);

        var overview = service.detectAndSync("boss", false);
        assertTrue(overview.skipped());
        assertEquals(STATUS_SUCCESS, overview.syncState().lastStatus());
        assertEquals(2, overview.syncState().detectedCount());
        assertFalse(service.getOverview("boss").skipped());
        assertTrue(overview.message().contains("正在执行采集任务"));
        verify(provider, never()).detectExpectations(anyString());

        var favRes = service.syncFavorites("boss");
        assertFalse(favRes.success());
        assertTrue(favRes.message().contains("正在执行采集任务"));
        verify(syncer, never()).fetchFavoriteList(anyString());
    }

    @Test
    void favoriteSyncZeroClicksCompleteExistingJobsAndCapsBackfillAtFifteen() throws Exception {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        BossService bossService = mock(BossService.class);
        PlatformCommFetcher commFetcher = mock(PlatformCommFetcher.class);
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        service.setBossServiceForTesting(bossService);
        service.setCommFetcherForTesting(commFetcher);

        // 1 条已有完整 JD 的老岗（通过关键词搜索入库）
        BossJobDataEntity existingComplete = new BossJobDataEntity();
        existingComplete.setId(100L);
        existingComplete.setEncryptId("old_complete_1");
        existingComplete.setEncryptUserId("hr_1");
        existingComplete.setJobName("AI产品经理");
        existingComplete.setCompanyName("老牌公司");
        existingComplete.setJobDescription("已有完整 JD 正文，不需要重复补抓");
        existingComplete.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        LocalDateTime originalUpdatedAt = LocalDateTime.of(2026, 1, 1, 10, 0);
        existingComplete.setUpdatedAt(originalUpdatedAt);

        when(bossService.listAllBossJobs()).thenReturn(List.of(existingComplete));
        BossConfigEntity cfg = new BossConfigEntity();
        cfg.setMonitorDailyDetailLimit(150);
        when(bossService.getFirstConfig()).thenReturn(cfg);
        when(bossService.reserveDetailAttempt(any(LocalDate.class), eq(150))).thenReturn(true);

        AtomicLong idSeq = new AtomicLong(200L);
        doAnswer(inv -> {
            BossJobDataEntity inserted = inv.getArgument(0);
            inserted.setId(idSeq.incrementAndGet());
            return true;
        }).when(bossService).insertBossJob(any(BossJobDataEntity.class));

        when(commFetcher.fetchSingleJobDetail(eq("boss"), anyString(), anyString())).thenAnswer(inv ->
                new PlatformCommFetcher.FetchedJobDetail(
                        PlatformCommFetcher.STATUS_SUCCESS, "ok", inv.getArgument(2),
                        "hr_n_" + inv.<String>getArgument(2).substring("new_fav_".length()),
                        "收藏岗", "测试公司", "25-40K", "北京", "3-5年", "本科",
                        "互联网", "100-499人", "B轮", "朝阳区", "张女士", "HR", "刚刚活跃",
                        "完整补抓 JD 正文", "[\"双休\"]", inv.getArgument(1)
                ));

        List<PlatformFavoriteItem> fetched = new ArrayList<>();
        fetched.add(new PlatformFavoriteItem("old_complete_1", "hr_1", "AI产品经理", "老牌公司",
                "25-40K", "北京", null, null, null, null, null, null, null, null,
                "https://www.zhipin.com/job_detail/old_complete_1.html", null));
        for (int i = 1; i <= 35; i++) {
            fetched.add(new PlatformFavoriteItem("new_fav_" + i, "hr_n_" + i, "新收藏岗" + i, "公司" + i,
                    "20-35K", "北京", null, null, null, null, null, null, null, null,
                    "https://www.zhipin.com/job_detail/new_fav_" + i + ".html", null));
        }

        var capDiagProps = new java.util.Properties();
        capDiagProps.setProperty("version", "1.2.4");
        var capBasicDiag = new com.zeqi.application.diagnostics.BrowserDiagnosticsService(
                new com.zeqi.application.diagnostics.DiagnosticLogSanitizer(),
                Optional.of(new org.springframework.boot.info.BuildProperties(capDiagProps)));
        org.springframework.test.util.ReflectionTestUtils.setField(service, "diagnosticsService", capBasicDiag);

        FavoriteSyncResponse resp = service.reconcileBossFavorites(fetched);
        assertTrue(resp.success());
        assertEquals(36, resp.totalFetched());
        assertEquals(35, resp.newlyInserted());
        assertEquals(1, resp.existingMarked());
        assertEquals(PlatformExpectationService.FAVORITE_MAX_DETAIL_BACKFILL_PER_SYNC, resp.detailsBackfilled());
        assertEquals(5, resp.remainingMissingDetails());
        assertTrue(capBasicDiag.getRecentEvents(10).stream().anyMatch(ev -> "FAVORITE_SYNC_SUMMARY".equals(ev.code())
                        && Long.valueOf(30L).equals(ev.meta().get("success"))
                        && Long.valueOf(0L).equals(ev.meta().get("failed"))
                        && Long.valueOf(5L).equals(ev.meta().get("remaining"))),
                "达到单轮上限且全部成功时，诊断应记 failed=0、remaining=5，不将未轮到的岗位误计为失败");

        // 老岗 0 点击打标，绝不触发详情补抓，也绝不改 updated_at / source_type
        verify(bossService, times(1)).markBossJobFavorite(100L, true);
        verify(commFetcher, never()).fetchSingleJobDetail(eq("boss"), anyString(), eq("old_complete_1"));
        assertEquals(originalUpdatedAt, existingComplete.getUpdatedAt());
        assertEquals(CanonicalJob.SOURCE_KEYWORD_SEARCH, existingComplete.getSourceType());
        // 严格只补抓了单次上限（30 次）且优先从共享日桶扣减
        verify(bossService, times(30)).reserveDetailAttempt(any(LocalDate.class), eq(150));
        verify(commFetcher, times(30)).fetchSingleJobDetail(eq("boss"), anyString(), anyString());

        // 验证当常规每日详情总桶已被定时监控耗尽（reserveDetailAttempt 返回 false）时，
        // 收藏同步自动启用独立每日保底额度（60 条/天），不会被彻底饿死，且超额后平稳停止。
        PlatformExpectationService reservedSvc = new PlatformExpectationService(
                mock(PlatformExpectationBindingMapper.class),
                mock(PlatformExpectationSyncStateMapper.class));
        LocalDate testDay = LocalDate.of(2026, 12, 18);
        assertFalse(reservedSvc.reserveFavoriteDetailAttempt("boss", testDay, 0, () -> true),
                "显式将每日详情上限设为 0 时绝不绕过限制");
        assertFalse(reservedSvc.reserveFavoriteDetailAttempt("boss", testDay, 1, () -> false),
                "显式低配额（<20）耗尽后应严格遵守，不额外放行保底额度");
        int granted = 0;
        for (int i = 0; i < 80; i++) {
            if (reservedSvc.reserveFavoriteDetailAttempt("boss", testDay, 150, () -> false)) {
                granted++;
            }
        }
        assertEquals(PlatformExpectationService.FAVORITE_DAILY_RESERVED_DETAIL_QUOTA, granted,
                "正常档位日桶耗尽后，收藏专属每日保底额度应恰好放行 60 次");
        assertFalse(reservedSvc.reserveFavoriteDetailAttempt("boss", testDay, 150, () -> false));
        assertTrue(reservedSvc.reserveFavoriteDetailAttempt("boss", testDay.plusDays(1), 150, () -> false),
                "跨日后收藏专属保底额度应自动重置");

        // P2-4 回归：持久化到 SQLite 后，同日重启（新建服务实例）绝不会重置当日收藏保底额度
        java.nio.file.Path sqliteFile = java.nio.file.Files.createTempFile("fav-budget-persist-", ".db");
        try {
            org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
            ds.setUrl("jdbc:sqlite:" + sqliteFile.toAbsolutePath().toString().replace('\\', '/'));
            try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
                stmt.executeUpdate("CREATE TABLE IF NOT EXISTS boss_detail_budget (day TEXT PRIMARY KEY, attempts INTEGER NOT NULL)");
            }
            PlatformExpectationService beforeRestart = new PlatformExpectationService(
                    mock(PlatformExpectationBindingMapper.class),
                    mock(PlatformExpectationSyncStateMapper.class));
            beforeRestart.setDataSourceForTesting(ds);
            int usedBeforeRestart = 0;
            for (int i = 0; i < 80; i++) {
                if (beforeRestart.reserveFavoriteDetailAttempt("boss", testDay, 150, () -> false)) {
                    usedBeforeRestart++;
                }
            }
            assertEquals(PlatformExpectationService.FAVORITE_DAILY_RESERVED_DETAIL_QUOTA, usedBeforeRestart);

            PlatformExpectationService afterRestart = new PlatformExpectationService(
                    mock(PlatformExpectationBindingMapper.class),
                    mock(PlatformExpectationSyncStateMapper.class));
            afterRestart.setDataSourceForTesting(ds);
            assertFalse(afterRestart.reserveFavoriteDetailAttempt("boss", testDay, 150, () -> false),
                    "同日重启后收藏保底额度必须从 SQLite 续接，绝不能重新获得 60 次");
            assertTrue(afterRestart.reserveFavoriteDetailAttempt("boss", testDay.plusDays(1), 150, () -> false),
                    "跨日后 SQLite 中的收藏保底额度应自动开启新一轮计数");

            // P2-3 回归：生产环境存在 DataSource 但发生 SQLite 写锁异常时必须 fail-closed，绝不回退内存计数白送 60 次
            javax.sql.DataSource brokenDs = mock(javax.sql.DataSource.class);
            when(brokenDs.getConnection()).thenThrow(new java.sql.SQLException("database is locked"));
            PlatformExpectationService lockedSvc = new PlatformExpectationService(
                    mock(PlatformExpectationBindingMapper.class),
                    mock(PlatformExpectationSyncStateMapper.class));
            lockedSvc.setDataSourceForTesting(brokenDs);
            assertFalse(lockedSvc.reserveFavoriteDetailAttempt("boss", testDay, 150, () -> false),
                    "SQLite 写入异常时必须 fail-closed 跳过本次扣减，绝不能回退到空内存计数器超限放行");
        } finally {
            java.nio.file.Files.deleteIfExists(sqliteFile);
        }
    }

    @Test
    void bossFavoriteBackfillRotatesFailedJobsFairlyAndRecordsBasicSummaryDiag() throws Exception {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        BossService bossService = mock(BossService.class);
        PlatformCommFetcher commFetcher = mock(PlatformCommFetcher.class);
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        service.setBossServiceForTesting(bossService);
        service.setCommFetcherForTesting(commFetcher);

        var stableProps = new java.util.Properties();
        stableProps.setProperty("version", "1.2.4");
        var basicDiag = new com.zeqi.application.diagnostics.BrowserDiagnosticsService(
                new com.zeqi.application.diagnostics.DiagnosticLogSanitizer(),
                Optional.of(new org.springframework.boot.info.BuildProperties(stableProps)));
        service.setDiagnosticsServiceForTesting(basicDiag);

        // 老失败岗（已有昨日尝试时间）排在列表第 1 位；从未尝试岗（lastDetailFetchedAt == null）排在第 2 位
        BossJobDataEntity prevFailed = new BossJobDataEntity();
        prevFailed.setId(301L);
        prevFailed.setEncryptId("old_fail_1");
        prevFailed.setEncryptUserId("hr_1");
        prevFailed.setJobName("旧失败收藏岗");
        prevFailed.setLastDetailFetchedAt(LocalDateTime.of(2026, 12, 18, 10, 0));

        BossJobDataEntity neverTried = new BossJobDataEntity();
        neverTried.setId(302L);
        neverTried.setEncryptId("fresh_fav_2");
        neverTried.setEncryptUserId("hr_2");
        neverTried.setJobName("未尝试收藏岗");
        neverTried.setLastDetailFetchedAt(null);

        when(bossService.listAllBossJobs()).thenReturn(List.of(prevFailed, neverTried));
        BossConfigEntity cfg = new BossConfigEntity();
        cfg.setMonitorDailyDetailLimit(150);
        when(bossService.getFirstConfig()).thenReturn(cfg);
        when(bossService.reserveDetailAttempt(any(LocalDate.class), eq(150))).thenReturn(true);

        List<String> fetchOrder = new ArrayList<>();
        when(commFetcher.fetchSingleJobDetail(eq("boss"), anyString(), anyString())).thenAnswer(inv -> {
            String key = inv.getArgument(2);
            fetchOrder.add(key);
            if ("old_fail_1".equals(key)) {
                return PlatformCommFetcher.FetchedJobDetail.error("读取超时");
            }
            return new PlatformCommFetcher.FetchedJobDetail(
                    PlatformCommFetcher.STATUS_SUCCESS, "ok", key, "hr_2",
                    "未尝试收藏岗", "测试公司", "20-30K", "北京", "3-5年", "本科",
                    "互联网", "100-499人", "B轮", "朝阳区", "李女士", "HR", "刚刚活跃",
                    "完整 JD 正文内容", "[\"双休\"]", inv.getArgument(1));
        });

        List<PlatformFavoriteItem> favs = List.of(
                new PlatformFavoriteItem("old_fail_1", "hr_1", "旧失败收藏岗", "公司A",
                        "20-30K", "北京", null, null, null, null, null, null, null, null,
                        "https://www.zhipin.com/job_detail/old_fail_1.html", null),
                new PlatformFavoriteItem("fresh_fav_2", "hr_2", "未尝试收藏岗", "公司B",
                        "20-30K", "北京", null, null, null, null, null, null, null, null,
                        "https://www.zhipin.com/job_detail/fresh_fav_2.html", null)
        );
        FavoriteSyncResponse resp = service.reconcileBossFavorites(favs);
        assertTrue(resp.success());
        assertEquals(List.of("fresh_fav_2", "old_fail_1"), fetchOrder,
                "从未尝试补抓的收藏岗必须优先于已尝试失败的收藏岗");
        verify(bossService, times(1)).fillMissingFavoriteJobDetail(eq(302L), any());
        verify(bossService, times(1)).touchBossDetailAttempted(301L);
        assertTrue(basicDiag.getRecentEvents(10).stream().anyMatch(ev -> "FAVORITE_SYNC_SUMMARY".equals(ev.code())
                && Long.valueOf(2L).equals(ev.meta().get("total"))
                && Long.valueOf(1L).equals(ev.meta().get("success"))
                && Long.valueOf(1L).equals(ev.meta().get("failed"))
                && Long.valueOf(0L).equals(ev.meta().get("remaining"))),
                "基础诊断模式下应记录 FAVORITE_SYNC_SUMMARY 数值汇总并准确区分实际失败数与剩余待补数");

        // 真实 SQLite 验证 touchBossDetailAttempted 仅更新 last_detail_fetched_at，绝不污染 updated_at / 在招核验 / 投递状态
        java.nio.file.Path dbFile = java.nio.file.Files.createTempFile("boss-touch-attempt-", ".db");
        try {
            org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
            ds.setUrl("jdbc:sqlite:" + dbFile.toAbsolutePath().toString().replace('\\', '/'));
            try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
                stmt.execute("""
                        CREATE TABLE boss_data (
                            id INTEGER PRIMARY KEY,
                            delivery_status TEXT,
                            observation_status TEXT,
                            updated_at TEXT,
                            last_detail_fetched_at TEXT,
                            last_verified_active_at TEXT
                        )
                        """);
                stmt.execute("INSERT INTO boss_data VALUES (501, '未投递', 'UNSEEN_RECENTLY', '2026-12-01T09:00:00', NULL, NULL)");
            }
            BossService realBossService = new BossService(null, null, null, null, null, ds);
            realBossService.touchBossDetailAttempted(501L);
            try (var conn = ds.getConnection(); var stmt = conn.createStatement();
                 var rs = stmt.executeQuery("SELECT delivery_status, observation_status, updated_at, last_detail_fetched_at, last_verified_active_at FROM boss_data WHERE id = 501")) {
                assertTrue(rs.next());
                assertEquals("未投递", rs.getString(1));
                assertEquals("UNSEEN_RECENTLY", rs.getString(2));
                assertEquals("2026-12-01T09:00:00", rs.getString(3));
                assertNotNull(rs.getString(4), "应更新 last_detail_fetched_at");
                assertNull(rs.getString(5), "失败尝试绝不能刷新 last_verified_active_at");
            }
        } finally {
            java.nio.file.Files.deleteIfExists(dbFile);
        }
    }

    @Test
    void sourceFilterDecouplesFavoriteFromDiscoveryAndProtectsMarketInsightsObjectivity() {
        // 1. 关键词发现且后来被手机收藏的岗位：同时命中 KEYWORD_SEARCH（保持行情客观）和 PLATFORM_FAVORITE（方便筛收藏）
        BossJobDataEntity kwFavJob = makeJob(1L, "k1", "AI产品经理", "20-30K", CanonicalJob.SOURCE_KEYWORD_SEARCH, 1);
        BossJobDataEntity expectJob = makeJob(2L, "e1", "高级AI产品", "40-60K", CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED, 0);
        BossJobDataEntity pureFavJob = makeJob(3L, "f1", "大模型产品总监", "50-70K", CanonicalJob.SOURCE_PLATFORM_FAVORITE, 1);

        assertTrue(BossRecommendationService.matchesSourceFilter(kwFavJob, "KEYWORD_SEARCH"));
        assertTrue(BossRecommendationService.matchesSourceFilter(kwFavJob, "PLATFORM_FAVORITE"));
        assertFalse(BossRecommendationService.matchesSourceFilter(kwFavJob, "PLATFORM_EXPECT_FEED"));
        assertTrue(BossRecommendationService.matchesSourceFilter(expectJob, "PLATFORM_EXPECT_FEED"));
        assertFalse(BossRecommendationService.matchesSourceFilter(expectJob, "KEYWORD_SEARCH"));

        // 2. 行情大盘（方案 A）：默认 ALL 统计全部 3 条并显式报告 66.7% 个性化推荐/收藏占比；
        //    一键切 KEYWORD_SEARCH 后排除推荐流与纯收藏高薪样本，只保留客观搜索中位数 25K！
        BossService bossService = mock(BossService.class);
        when(bossService.listAllBossJobs()).thenReturn(List.of(kwFavJob, expectJob, pureFavJob));
        MarketInsightService insightService = new MarketInsightService(bossService, null);

        MarketInsightModels.MarketInsightResponse allResp = insightService.getPlatformMarketInsights(
                "boss", null, null, null, null, null, null, null, false, 0, true, null, null, true, null, "ALL");
        assertEquals(3, allResp.getMeta().getUniqueJobCount());
        assertEquals("ALL", allResp.getMeta().getSourceFilter());
        assertEquals(1, allResp.getMeta().getKeywordSearchSampleCount());
        assertEquals(1, allResp.getMeta().getExpectFeedSampleCount());
        assertEquals(2, allResp.getMeta().getFavoriteSampleCount());
        assertTrue(allResp.getMeta().getPersonalizedRatioPct() > 60.0);

        MarketInsightModels.MarketInsightResponse objectiveResp = insightService.getPlatformMarketInsights(
                "boss", null, null, null, null, null, null, null, false, 0, true, null, null, true, null, "KEYWORD_SEARCH");
        assertEquals(1, objectiveResp.getMeta().getUniqueJobCount());
        assertEquals("KEYWORD_SEARCH", objectiveResp.getMeta().getSourceFilter());
        assertEquals(25.0, objectiveResp.getKpi().getSalaryMedianK());
        assertEquals(0.0, objectiveResp.getMeta().getPersonalizedRatioPct());
    }

    @Test
    void bossFavoriteParserSupportsLiveInteractionCardListPayload() {
        String liveJson = """
                {
                  "code": 0,
                  "message": "Success",
                  "zpData": {
                    "hasMore": false,
                    "totalCount": 1,
                    "cardList": [
                      {
                        "encryptJobId": "0c7340471011252b0n152d20FlRY",
                        "encryptBossId": "0ebc92de42377ec01nZ_2dq0GFM~",
                        "jobName": "电商客服主管",
                        "brandName": "广西寰桂臻品科技",
                        "salaryDesc": "6-7K",
                        "cityName": "",
                        "areaDistrict": null,
                        "jobExperience": "3-5年",
                        "jobDegree": "大专",
                        "industryName": "电商",
                        "scaleName": "20-99人",
                        "brandStageName": "未融资",
                        "bossName": "刘先生",
                        "bossTitle": "HRBP",
                        "online": true,
                        "jobValidStatus": 1,
                        "jobLabels": ["南宁 青秀区 民族大道", "3-5年", "大专"]
                      },
                      {
                        "encryptJobId": "50fa58c1d97bc9b80nZz0tS_FFtQ",
                        "encryptBossId": "u_closed",
                        "jobName": "运维工程师",
                        "brandName": "信路威",
                        "salaryDesc": "10-15K·14薪",
                        "cityName": "南宁",
                        "areaDistrict": "良庆区",
                        "jobValidStatus": 2
                      }
                    ]
                  }
                }
                """;
        List<PlatformFavoriteItem> items = BossPlatformFeedProvider.parseFavoritesFromJson(liveJson);
        assertEquals(2, items.size());
        PlatformFavoriteItem item = items.get(0);
        assertEquals("0c7340471011252b0n152d20FlRY", item.externalJobKey());
        assertEquals("0ebc92de42377ec01nZ_2dq0GFM~", item.encryptUserId());
        assertEquals("电商客服主管", item.jobName());
        assertEquals("广西寰桂臻品科技", item.companyName());
        assertEquals("6-7K", item.salary());
        assertEquals("南宁 青秀区 民族大道", item.location());
        assertEquals("在线", item.hrActiveStatus());
        assertFalse(item.platformClosed());
        assertEquals("https://www.zhipin.com/job_detail/0c7340471011252b0n152d20FlRY.html", item.jobUrl());

        PlatformFavoriteItem closedItem = items.get(1);
        assertEquals("50fa58c1d97bc9b80nZz0tS_FFtQ", closedItem.externalJobKey());
        assertEquals("南宁·良庆区", closedItem.location());
        assertTrue(closedItem.platformClosed());
    }

    @Test
    void legacyBindingsAreMigratedInPlaceWithManualFlagDefaultZero() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("legacy-bindings.db"));
        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("ALTER TABLE platform_expectation_binding DROP COLUMN manual_bound");
            stmt.executeUpdate("""
                    INSERT INTO platform_expectation_binding (platform, expect_id, expect_label, created_at, updated_at)
                    VALUES ('boss', 'legacy', 'legacy', CURRENT_TIMESTAMP, CURRENT_TIMESTAMP)
                    """);
        }

        initializer.ensureSchema();
        initializer.ensureSchema();
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement();
             ResultSet rows = stmt.executeQuery("SELECT manual_bound FROM platform_expectation_binding WHERE expect_id='legacy'")) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt("manual_bound"));
            assertFalse(rows.wasNull());
        }
    }

    @Test
    void failedDetectionLeavesBindingsAloneAndConfirmedRemovalPreservesUserChoice() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        var active = binding(1L, "e", null, 0);
        store.bindings.add(active);

        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.ofError("boss", "ERROR", "invalid"));
        assertEquals(0, active.getRemovedOnPlatform());
        service.reconcileDetectedExpectations("boss", new ExpectationDetectionResult("boss", "SUCCESS", "missing", null));
        assertEquals(0, active.getRemovedOnPlatform());
        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success("boss", "empty", List.of()));
        assertEquals(0, active.getRemovedOnPlatform());
        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success("boss", "empty", List.of(), true));
        assertEquals(1, active.getRemovedOnPlatform());
        assertEquals(1, active.getEnabled());
        service.reconcileDetectedExpectations("boss", engineerExpectation());
        assertEquals(0, active.getRemovedOnPlatform());
        assertEquals(1, active.getEnabled());
    }

    @Test
    void manualBindingAndManualUnbindingAreRetainedAcrossSync() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        JobTrackService tracks = mock(JobTrackService.class);
        service.setJobTrackServiceForTesting(tracks);
        var defaultTrack = makeTrack(1L, "Default", 1, "[]");
        when(tracks.getTrackEntityById(1L)).thenReturn(defaultTrack);
        when(tracks.listTrackEntities()).thenReturn(List.of(defaultTrack, makeTrack(2L, "Engineer", 0, "[]")));
        var active = binding(1L, "e", null, 0);
        store.bindings.add(active);

        service.updateBinding(1L, new UpdateExpectationBindingRequest(1L, false, null));
        assertEquals(1, active.getManualBound());
        service.reconcileDetectedExpectations("boss", engineerExpectation());
        assertEquals(1L, active.getTrackId());

        service.updateBinding(1L, new UpdateExpectationBindingRequest(null, true, null));
        service.reconcileDetectedExpectations("boss", engineerExpectation());
        assertNull(active.getTrackId());
        assertEquals(1, active.getManualBound());
    }

    @Test
    void autoMigrationReadsLatestManualBindingAndAttachesWithinTheWriteTransaction() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("expectation-lock.db"));
        ReflectionTestUtils.setField(service, "transactionManager", new DataSourceTransactionManager(ds));
        JobTrackService tracks = mock(JobTrackService.class);
        BossService boss = mock(BossService.class);
        service.setJobTrackServiceForTesting(tracks);
        service.setBossServiceForTesting(boss);
        var defaultTrack = makeTrack(1L, "Default", 1, "[]");
        when(tracks.getTrackEntityById(1L)).thenReturn(defaultTrack);
        when(tracks.listTrackEntities()).thenReturn(List.of(defaultTrack, makeTrack(2L, "Engineer", 0, "[]")));
        var active = binding(1L, "e", 1L, 0);
        store.bindings.add(active);
        doAnswer(invocation -> {
            assertTrue(ScoringWriteLock.LOCK.isHeldByCurrentThread());
            assertTrue(TransactionSynchronizationManager.isActualTransactionActive());
            return null;
        }).when(tracks).ensureTrackBoundToPlatform(2L, "boss");

        // 模拟平台读取期间用户已经手动保存旧方向；对账以写事务里看到的记录为准。
        service.updateBinding(1L, new UpdateExpectationBindingRequest(1L, false, null));
        service.reconcileDetectedExpectations("boss", engineerExpectation());
        assertEquals(1L, active.getTrackId());
        verify(tracks, never()).ensureTrackBoundToPlatform(2L, "boss");
        verify(tracks, never()).createTrack(any());
        verify(boss, never()).reassignExpectationJobsTrack(anyString(), anyLong(), anyLong());

        active.setManualBound(0);
        service.reconcileDetectedExpectations("boss", engineerExpectation());
        assertEquals(2L, active.getTrackId());
        verify(tracks).ensureTrackBoundToPlatform(2L, "boss");
        verify(boss).reassignExpectationJobsTrack("e", 1L, 2L);
    }

    @Test
    void job51NumericCityKeepsPausedManualBindingWhenPlatformIdChanges() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        Job51Service job51 = mock(Job51Service.class);
        service.setJob51ServiceForTesting(job51);
        var city = new Job51OptionEntity();
        city.setCode("020000");
        city.setName("上海");
        when(job51.getOptionsByType("jobArea")).thenReturn(List.of(city));
        JobTrackService tracks = mock(JobTrackService.class);
        service.setJobTrackServiceForTesting(tracks);

        var existing = binding(1L, "job51:设计师@上海", 3L, 1);
        existing.setPlatform("job51");
        existing.setPositionName("设计师");
        existing.setCityName("上海市");
        existing.setEnabled(0);
        store.bindings.add(existing);
        var incoming = new DetectedExpectation("stable-1", null, "设计师", null, null, "020000", null, null, null);
        service.reconcileDetectedExpectations("job51",
                ExpectationDetectionResult.success("job51", "ok", List.of(incoming), true));

        assertEquals(1, store.bindings.size());
        assertEquals("stable-1", existing.getExpectId());
        assertEquals("上海", existing.getCityName());
        assertEquals(0, existing.getEnabled());
        assertEquals(0, existing.getRemovedOnPlatform());
        assertEquals(3L, existing.getTrackId());
        verify(tracks, never()).createTrack(any());
    }

    @ParameterizedTest
    @CsvSource({
            ", , 南宁",
            "北京, , 北京",
            "上海, , 上海",
            "全国, , 全国",
            "北京, 0771, 南宁"
    })
    void liepinExpectationPrefersPlatformCityThenDefaultThenConsensus(
            String defaultCity, String platformCityCode, String expectedCity) {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        JobTrackService tracks = mock(JobTrackService.class);
        PreferenceProfileService profiles = mock(PreferenceProfileService.class);
        service.setJobTrackServiceForTesting(tracks);
        ReflectionTestUtils.setField(service, "preferenceProfileService", profiles);
        LiepinService liepin = mock(LiepinService.class);
        service.setLiepinServiceForTesting(liepin);
        var nanningOption = new LiepinOptionEntity();
        nanningOption.setCode("0771");
        nanningOption.setName("南宁");
        when(liepin.getOptionsByType("city")).thenReturn(List.of(nanningOption));

        var defaultTrack = makeTrack(1L, "大模型", 1, "[]");
        defaultTrack.setProfileId(1L);
        var bossTrack = makeTrack(2L, "国内电商运营", 0, "[\"boss\"]");
        bossTrack.setProfileId(2L);
        var zhilianTrack = makeTrack(3L, "数据分析师", 0, "[\"zhilian\"]");
        zhilianTrack.setProfileId(3L);
        when(tracks.listTrackEntities()).thenReturn(List.of(defaultTrack, bossTrack, zhilianTrack));

        var nanningBoss = ScoringModels.PreferenceProfileDto.builder().id(2L).homeCity("南宁").build();
        var nanningZhilian = ScoringModels.PreferenceProfileDto.builder().id(3L).homeCity("南宁").build();
        List<String> districts = List.of("北京".equals(defaultCity) ? "海淀区" : "浦东新区");
        if (defaultCity == null || "全国".equals(defaultCity)) districts = List.of();
        var createdProfile = ScoringModels.PreferenceProfileDto.builder().id(7L)
                .homeCity(Objects.requireNonNullElse(defaultCity, "")).preferredDistricts(districts).build();
        when(profiles.getProfileById(2L)).thenReturn(nanningBoss);
        when(profiles.getProfileById(3L)).thenReturn(nanningZhilian);
        when(profiles.getProfileById(7L)).thenReturn(createdProfile);

        var createdDto = com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto.builder()
                .id(7L).name("电商运营").profileId(7L).build();
        when(tracks.createTrack(any())).thenReturn(createdDto);
        when(tracks.getTrackDto(7L)).thenReturn(createdDto);

        var expectation = new DetectedExpectation("liepin:电商运营@all", "电商运营", "电商运营",
                null, null, platformCityCode, null, null, null);
        service.reconcileDetectedExpectations("liepin",
                ExpectationDetectionResult.success("liepin", "ok", List.of(expectation), false));

        boolean cityChanged = !expectedCity.equals(defaultCity);
        assertEquals(expectedCity, createdProfile.getHomeCity());
        assertEquals(cityChanged ? List.of() : districts, createdProfile.getPreferredDistricts());
        verify(profiles, times(cityChanged ? 1 : 0)).saveProfileById(eq(7L), eq(createdProfile), eq(false));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(ints = 20)
    void reconcileBackfillsBlankSalaryOnExistingBoundTrackWithoutOverwritingConfiguredTrack(Integer hardFloor) {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        JobTrackService tracks = mock(JobTrackService.class);
        PreferenceProfileService profiles = mock(PreferenceProfileService.class);
        service.setJobTrackServiceForTesting(tracks);
        service.setPreferenceProfileServiceForTesting(profiles);

        var blankTrack = makeTrack(10L, "国内电商运营", 0, "[\"boss\"]");
        blankTrack.setProfileId(100L);
        var configuredTrack = makeTrack(11L, "运维工程师", 0, "[\"boss\"]");
        configuredTrack.setProfileId(110L);
        when(tracks.listTrackEntities()).thenReturn(List.of(blankTrack, configuredTrack));

        var blankProfile = ScoringModels.PreferenceProfileDto.builder()
                .id(100L)
                .homeCity("南宁")
                .expectedSalaryMinK(null)
                .expectedSalaryMaxK(null)
                .hardFloorSalaryK(hardFloor)
                .build();
        var configuredProfile = ScoringModels.PreferenceProfileDto.builder()
                .id(110L)
                .homeCity("南宁")
                .expectedSalaryMinK(12)
                .expectedSalaryMaxK(18)
                .hardFloorSalaryK(10)
                .build();
        when(profiles.getProfileById(100L)).thenReturn(blankProfile);
        when(profiles.getProfileById(110L)).thenReturn(configuredProfile);

        // 首次同步：先建立绑定（假设平台尚未返回薪资）
        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok",
                List.of(
                        new DetectedExpectation("exp_ecom", "国内电商运营 · 南宁", "国内电商运营", null, "南宁", "101300100", null, null, null),
                        new DetectedExpectation("exp_ops", "运维工程师 · 南宁", "运维工程师", null, "南宁", "101300100", null, null, null)
                ),
                true
        ));
        verify(profiles, never()).saveProfileById(any(), any(), anyBoolean());

        // 二次同步：平台侧返回了期望薪资 -> 空白方向温和回填 6-8K，已有 12-18K 的方向绝不覆盖
        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok",
                List.of(
                        new DetectedExpectation("exp_ecom", "国内电商运营 · 南宁", "国内电商运营", null, "南宁", "101300100", "6-8K", 6, 8),
                        new DetectedExpectation("exp_ops", "运维工程师 · 南宁", "运维工程师", null, "南宁", "101300100", "20-30K", 20, 30)
                ),
                true
        ));

        assertEquals(6, blankProfile.getExpectedSalaryMinK());
        assertEquals(8, blankProfile.getExpectedSalaryMaxK());
        assertEquals(hardFloor, blankProfile.getHardFloorSalaryK());
        verify(profiles, times(1)).saveProfileById(eq(100L), eq(blankProfile), eq(false));

        assertEquals(12, configuredProfile.getExpectedSalaryMinK(), "已有薪资的方向绝不能被二次同步覆盖");
        assertEquals(18, configuredProfile.getExpectedSalaryMaxK());
        assertEquals(10, configuredProfile.getHardFloorSalaryK());
        verify(profiles, never()).saveProfileById(eq(110L), any(), anyBoolean());
    }

    @Test
    void sharedBossInsertSerializesRecruiterKeyCheckAndPreservesExistingDelivery() throws Exception {
        BossJobDataMapper mapper = mock(BossJobDataMapper.class);
        BossService service = new BossService(null, null, null, null, mapper, null);
        List<BossJobDataEntity> inserted = new ArrayList<>();
        when(mapper.selectCount(any())).thenAnswer(inv -> {
            assertTrue(ScoringWriteLock.LOCK.isHeldByCurrentThread());
            QueryWrapper<?> query = inv.getArgument(0);
            query.getSqlSegment();
            var values = query.getParamNameValuePairs().values();
            return inserted.stream().filter(row -> values.contains(row.getEncryptId())
                    && (values.size() == 1 || values.contains(row.getEncryptUserId()))).count();
        });
        when(mapper.insert(any(BossJobDataEntity.class))).thenAnswer(inv -> {
            assertTrue(ScoringWriteLock.LOCK.isHeldByCurrentThread());
            inserted.add(inv.getArgument(0));
            return 1;
        });
        var job = makeJob(null, "shared", "采集岗", "10-20K", CanonicalJob.SOURCE_KEYWORD_SEARCH, 0);
        var favorite = makeJob(null, "shared", "收藏岗", "10-20K", CanonicalJob.SOURCE_PLATFORM_FAVORITE, 1);
        try (var threads = Executors.newFixedThreadPool(2)) {
            var collected = threads.submit(() -> service.insertBossJob(job));
            var synced = threads.submit(() -> service.insertBossJob(favorite));
            assertNotEquals(collected.get(5, TimeUnit.SECONDS), synced.get(5, TimeUnit.SECONDS));
        }
        var original = inserted.getFirst();
        original.setDeliveryStatus("已投递");
        var timestamp = original.getUpdatedAt();
        var anotherRecruiter = makeJob(null, "shared", "另一位招聘者", "10-20K", CanonicalJob.SOURCE_KEYWORD_SEARCH, 0);
        anotherRecruiter.setEncryptUserId("other");
        assertTrue(service.insertBossJob(anotherRecruiter));
        assertFalse(service.insertBossJob(job));
        assertEquals(2, inserted.size());
        assertEquals("已投递", original.getDeliveryStatus());
        assertEquals(timestamp, original.getUpdatedAt());
    }

    @Test
    void favoriteMatchingUsesExactRecruiterAndOnlyUnambiguousLegacyFallbacks() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        BossService boss = mock(BossService.class);
        service.setBossServiceForTesting(boss);
        var a = makeJob(1L, "same", "a", "10-20K", CanonicalJob.SOURCE_KEYWORD_SEARCH, 0);
        var b = makeJob(2L, "same", "b", "10-20K", CanonicalJob.SOURCE_KEYWORD_SEARCH, 0);
        var legacy = makeJob(3L, "legacy", "c", "10-20K", CanonicalJob.SOURCE_KEYWORD_SEARCH, 0);
        var unique = makeJob(4L, "unique", "d", "10-20K", CanonicalJob.SOURCE_KEYWORD_SEARCH, 0);
        a.setEncryptUserId("a");
        b.setEncryptUserId("b");
        legacy.setEncryptUserId(null);
        when(boss.listAllBossJobs()).thenReturn(List.of(a, b, legacy, unique));

        service.reconcileBossFavorites(List.of(favorite("same", "b", true), favorite("same", null, true),
                favorite("same", "unknown", true), favorite("legacy", "new-hr", false),
                favorite("unique", null, false)));
        verify(boss, never()).markBossJobFavorite(1L, true);
        verify(boss, never()).markBossJobClosedWithoutTouchingUpdatedAt(1L);
        verify(boss).markBossJobClosedWithoutTouchingUpdatedAt(2L);
        verify(boss).markBossJobFavorite(2L, true);
        verify(boss).markBossJobFavorite(3L, true);
        verify(boss).markBossJobFavorite(4L, true);
        verify(boss).insertBossJob(argThat(j -> "same".equals(j.getEncryptId()) && "unknown".equals(j.getEncryptUserId())));
    }

    @Test
    void detailBackfillDoesNotApplyAnotherRecruitersResponse() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        BossService boss = mock(BossService.class);
        service.setBossServiceForTesting(boss);
        PlatformCommFetcher fetcher = mock(PlatformCommFetcher.class);
        service.setCommFetcherForTesting(fetcher);
        var row = makeJob(1L, "same", "a", "10-20K", CanonicalJob.SOURCE_KEYWORD_SEARCH, 0);
        row.setEncryptUserId("a");
        when(boss.listAllBossJobs()).thenReturn(List.of(row));
        when(boss.reserveDetailAttempt(any(LocalDate.class), anyInt())).thenReturn(true);
        var detail = mock(PlatformCommFetcher.FetchedJobDetail.class);
        when(detail.status()).thenReturn(PlatformCommFetcher.STATUS_SUCCESS);
        when(detail.externalJobKey()).thenReturn("same");
        when(detail.encryptUserId()).thenReturn("b");
        when(fetcher.fetchSingleJobDetail("boss", null, "same")).thenReturn(detail);

        var result = service.reconcileBossFavorites(List.of(favorite("same", "a", false)));

        verify(boss).markBossJobFavorite(1L, true);
        verify(boss, never()).fillMissingFavoriteJobDetail(anyLong(), any());
        assertEquals(0, result.detailsBackfilled());
        assertEquals(1, result.remainingMissingDetails());
    }

    @Test
    void onlyCompleteFavoriteSyncClearsMissingFlagsAndPreservesDeliveryTimestamp() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("favorite-reconcile.db"));
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    CREATE TABLE boss_data (id INTEGER PRIMARY KEY, is_platform_favorite INTEGER,
                      source_type TEXT, delivery_status TEXT, updated_at TEXT)
                    """);
            stmt.executeUpdate("INSERT INTO boss_data VALUES (1, 1, 'PLATFORM_FAVORITE', '已投递', '2026-01-01 10:00:00')");
        }

        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        BossService boss = mock(BossService.class);
        ReflectionTestUtils.setField(boss, "dataSource", ds);
        doCallRealMethod().when(boss).markBossJobFavorite(anyLong(), anyBoolean());
        service.setBossServiceForTesting(boss);
        var old = makeJob(1L, "old", "old", "10-20K", CanonicalJob.SOURCE_PLATFORM_FAVORITE, 1);
        when(boss.listAllBossJobs()).thenReturn(List.of(old));
        PlatformFavoriteSyncer syncer = mock(PlatformFavoriteSyncer.class);
        when(syncer.supportsFavoriteSync("boss")).thenReturn(true);
        service.setFavoriteSyncersForTesting(List.of(syncer));

        when(syncer.fetchFavoriteList("boss")).thenReturn(new FavoriteListFetchResult(
                "boss", "SUCCESS", "ok", List.of(favorite("new", "hr", false)), true, true));
        assertTrue(service.syncFavorites("boss").message().contains("已同步最近 1 条收藏，平台仍有更多收藏未继续翻页"));
        when(syncer.fetchFavoriteList("boss")).thenReturn(FavoriteListFetchResult.success("boss", "unconfirmed", List.of()));
        service.syncFavorites("boss");
        verify(boss, never()).markBossJobFavorite(1L, false);

        when(syncer.fetchFavoriteList("boss")).thenReturn(
                new FavoriteListFetchResult("boss", "SUCCESS", "confirmed empty", List.of(), false, true));
        assertTrue(service.syncFavorites("boss").success());
        verify(boss).markBossJobFavorite(1L, false);
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement();
             ResultSet rows = stmt.executeQuery("SELECT * FROM boss_data WHERE id=1")) {
            assertTrue(rows.next());
            assertEquals(0, rows.getInt("is_platform_favorite"));
            assertEquals("PLATFORM_FAVORITE", rows.getString("source_type"));
            assertEquals("已投递", rows.getString("delivery_status"));
            assertEquals("2026-01-01 10:00:00", rows.getString("updated_at"));
        }
    }

    @Test
    void aiSummaryUsesSourceFilterForStatsAndSamplesInBothRoutes() throws Exception {
        BossService boss = mock(BossService.class);
        var favorite = makeJob(1L, "fav", "favorite", "10-20K", CanonicalJob.SOURCE_PLATFORM_FAVORITE, 1);
        var canceled = makeJob(2L, "canceled", "canceled", "30-40K", CanonicalJob.SOURCE_PLATFORM_FAVORITE, 0);
        var legacy = makeJob(3L, "legacy", "legacy", "20-30K", CanonicalJob.SOURCE_PLATFORM_FAVORITE, 0);
        legacy.setIsPlatformFavorite(null);
        when(boss.listAllBossJobs()).thenReturn(List.of(favorite, canceled, legacy));

        assertFalse(BossRecommendationService.matchesSourceFilter(CanonicalJob.fromBossEntity(canceled).toScoringView(), "PLATFORM_FAVORITE"));
        assertTrue(BossRecommendationService.matchesSourceFilter(CanonicalJob.fromBossEntity(legacy).toScoringView(), "PLATFORM_FAVORITE"));

        MarketSampleSummaryService service = spy(new MarketSampleSummaryService(new MarketInsightService(boss, null), null, null));
        service.setLlmCallerForTesting((system, prompt, json, timeout) -> null);
        doAnswer(invocation -> {
            MarketInsightModels.MarketInsightResponse response = invocation.getArgument(0);
            List<BossJobDataEntity> sampled = invocation.getArgument(1);
            assertEquals("PLATFORM_FAVORITE", response.getMeta().getSourceFilter());
            assertEquals(2, response.getMeta().getFavoriteSampleCount());
            assertEquals(Set.of("fav", "legacy"), sampled.stream()
                    .map(BossJobDataEntity::getEncryptId).collect(java.util.stream.Collectors.toSet()));
            return MarketInsightModels.AiMarketSummaryDto.builder().success(true).build();
        }).when(service).summarizeFromBundle(any(), anyList(), any());
        ScoringController controller = new ScoringController(null, null, null, null, null, null, null,
                null, null, null, null, null, null, null, null);
        ReflectionTestUtils.setField(controller, "marketSampleSummaryService", service);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();

        mvc.perform(post("/api/scoring/boss/market-insights/ai-summary").param("sourceFilter", "PLATFORM_FAVORITE"))
                .andExpect(status().isOk());
        mvc.perform(post("/api/scoring/all/market-insights/ai-summary")
                        .param("platforms", "boss").param("sourceFilter", "PLATFORM_FAVORITE"))
                .andExpect(status().isOk());
        verify(service, times(2)).summarizeFromBundle(any(), anyList(), any());
    }

    private static PlatformExpectationBindingEntity binding(long id, String expectId, Long trackId, int manual) {
        var binding = new PlatformExpectationBindingEntity();
        binding.setId(id);
        binding.setPlatform("boss");
        binding.setExpectId(expectId);
        binding.setTrackId(trackId);
        binding.setEnabled(1);
        binding.setRemovedOnPlatform(0);
        binding.setManualBound(manual);
        return binding;
    }

    private static ExpectationDetectionResult engineerExpectation() {
        return ExpectationDetectionResult.success("boss", "ok", List.of(
                new DetectedExpectation("e", "Engineer", "Engineer", null, null, null, null, null, null)));
    }

    private static PlatformFavoriteItem favorite(String encryptId, String uid, boolean closed) {
        return new PlatformFavoriteItem(encryptId, uid, "Title", "Company", "10-20K", null,
                null, null, null, null, null, null, null, null, null, null, closed);
    }

    // ==================== 辅助构造 ====================

    private static Set<String> readColumns(Statement stmt, String table) throws Exception {
        Set<String> cols = new HashSet<>();
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('" + table + "')")) {
            while (rs.next()) cols.add(rs.getString("name"));
        }
        return cols;
    }

    private static JobTrackEntity makeTrack(Long id, String name, int isDefault, String keywordsJson) {
        JobTrackEntity t = new JobTrackEntity();
        t.setId(id);
        t.setName(name);
        t.setIsDefault(isDefault);
        t.setEnabled(1);
        t.setSearchKeywordsJson(keywordsJson);
        return t;
    }

    private static BossJobDataEntity makeJob(Long id, String eid, String title, String salary, String sourceType, int fav) {
        BossJobDataEntity j = new BossJobDataEntity();
        j.setId(id);
        j.setEncryptId(eid);
        j.setEncryptUserId("u_" + eid);
        j.setJobName(title);
        j.setCompanyName("公司" + id);
        j.setSalary(salary);
        j.setLocation("北京·朝阳区");
        j.setDeliveryStatus("未投递");
        j.setObservationStatus(BossService.OBS_ACTIVE);
        j.setSourceType(sourceType);
        j.setIsPlatformFavorite(fav);
        j.setCreatedAt(LocalDateTime.now());
        j.setFirstSeenAt(LocalDateTime.now());
        j.setLastSeenAt(LocalDateTime.now());
        return j;
    }

    private static class InMemoryExpectationStore {
        final List<PlatformExpectationBindingEntity> bindings = new ArrayList<>();
        final Map<String, PlatformExpectationSyncStateEntity> syncStates = new HashMap<>();
        final AtomicLong seq = new AtomicLong(1L);
        final PlatformExpectationBindingMapper bindingMapper = mock(PlatformExpectationBindingMapper.class);
        final PlatformExpectationSyncStateMapper syncStateMapper = mock(PlatformExpectationSyncStateMapper.class);

        InMemoryExpectationStore() {
            when(bindingMapper.selectList(any())).thenAnswer(inv -> new ArrayList<>(bindings));
            when(bindingMapper.selectById(any())).thenAnswer(inv -> {
                Long id = inv.getArgument(0);
                return bindings.stream().filter(b -> Objects.equals(b.getId(), id)).findFirst().orElse(null);
            });
            when(bindingMapper.insert(any(PlatformExpectationBindingEntity.class))).thenAnswer(inv -> {
                PlatformExpectationBindingEntity e = inv.getArgument(0);
                if (e.getId() == null) e.setId(seq.getAndIncrement());
                bindings.add(e);
                return 1;
            });
            when(bindingMapper.updateById(any(PlatformExpectationBindingEntity.class))).thenAnswer(inv -> {
                PlatformExpectationBindingEntity e = inv.getArgument(0);
                for (int i = 0; i < bindings.size(); i++) {
                    if (Objects.equals(bindings.get(i).getId(), e.getId())) {
                        bindings.set(i, e);
                        return 1;
                    }
                }
                return 0;
            });
            when(bindingMapper.update(isNull(), any())).thenAnswer(inv -> {
                UpdateWrapper<PlatformExpectationBindingEntity> wrapper = inv.getArgument(1);
                String set = wrapper.getSqlSet();
                wrapper.getSqlSegment();
                var params = wrapper.getParamNameValuePairs().values();
                PlatformExpectationBindingEntity binding = bindings.stream()
                        .filter(row -> params.contains(row.getId())).findFirst().orElseThrow();
                if (set.contains("removed_on_platform=")) binding.setRemovedOnPlatform(1);
                if (set.contains("manual_bound=")) binding.setManualBound(1);
                if (set.contains("track_id=")) {
                    Long trackId = (Long) params.stream().filter(v -> v instanceof Long).reduce((first, last) -> last).orElse(null);
                    binding.setTrackId(params.contains(null) ? null : trackId);
                }
                return 1;
            });
            when(syncStateMapper.selectById(any())).thenAnswer(inv -> {
                Object key = inv.getArgument(0);
                return key != null ? syncStates.get(key.toString()) : null;
            });
            when(syncStateMapper.insert(any(PlatformExpectationSyncStateEntity.class))).thenAnswer(inv -> {
                PlatformExpectationSyncStateEntity s = inv.getArgument(0);
                syncStates.put(s.getPlatform(), s);
                return 1;
            });
            when(syncStateMapper.updateById(any(PlatformExpectationSyncStateEntity.class))).thenAnswer(inv -> {
                PlatformExpectationSyncStateEntity s = inv.getArgument(0);
                syncStates.put(s.getPlatform(), s);
                return 1;
            });
        }

        PlatformExpectationBindingEntity findByExpectId(String expectId) {
            return bindings.stream().filter(b -> expectId.equals(b.getExpectId())).findFirst().orElse(null);
        }
    }

    @Test
    void sameRoleDifferentCitiesSplitIntoSeparateTracksWhileSameCityCrossPlatformMerges(@TempDir java.nio.file.Path tempDir) throws Exception {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        JobTrackService trackService = mock(JobTrackService.class);
        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        BossService bossService = mock(BossService.class);
        ZhilianService zhilianService = mock(ZhilianService.class);

        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("city_change_no_job_migrate.db"));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT,
                        job_name TEXT,
                        location TEXT,
                        source_type TEXT,
                        source_expect_id TEXT,
                        track_ids_json TEXT
                    )
                    """);
        }

        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        service.setJobTrackServiceForTesting(trackService);
        service.setPreferenceProfileServiceForTesting(profileService);
        service.setBossServiceForTesting(bossService);
        service.setZhilianServiceForTesting(zhilianService);
        service.setDataSourceForTesting(ds);

        List<JobTrackEntity> trackRepo = new ArrayList<>();
        Map<Long, ScoringModels.PreferenceProfileDto> profileRepo = new HashMap<>();
        AtomicLong nextId = new AtomicLong(20L);

        when(trackService.listTrackEntities()).thenAnswer(inv -> new ArrayList<>(trackRepo));
        when(profileService.getProfileById(anyLong())).thenAnswer(inv -> profileRepo.get(inv.getArgument(0)));
        when(profileService.saveProfileById(anyLong(), any(), anyBoolean())).thenAnswer(inv -> {
            Long pid = inv.getArgument(0);
            ScoringModels.PreferenceProfileDto saved = inv.getArgument(1);
            profileRepo.put(pid, saved);
            return null;
        });
        when(trackService.getTrackDto(anyLong())).thenAnswer(inv -> {
            Long tid = inv.getArgument(0);
            JobTrackEntity e = trackRepo.stream().filter(t -> tid.equals(t.getId())).findFirst().orElseThrow();
            ScoringModels.PreferenceProfileDto p = profileRepo.get(e.getProfileId());
            return com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto.builder()
                    .id(e.getId()).name(e.getName()).profileId(e.getProfileId())
                    .homeCity(p != null ? p.getHomeCity() : null).enabled(true).build();
        });
        when(trackService.createTrack(any())).thenAnswer(inv -> {
            com.zeqi.application.scoring.dto.JobTrackModels.CreateJobTrackRequest req = inv.getArgument(0);
            long tid = nextId.incrementAndGet();
            JobTrackEntity added = makeTrack(tid, req.getName(), 0, "[\"" + req.getName() + "\"]");
            added.setProfileId(tid);
            trackRepo.add(added);
            ScoringModels.PreferenceProfileDto prof = ScoringModels.PreferenceProfileDto.builder()
                    .id(tid).homeCity("").preferredDistricts(new ArrayList<>()).build();
            profileRepo.put(tid, prof);
            return com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto.builder()
                    .id(tid).name(req.getName()).profileId(tid).homeCity("").enabled(true).build();
        });

        // 1. Boss 同时存在「产品经理·上海」和「产品经理·杭州」两条期望 -> 自动拆成 2 个独立城市方向，互不扣跨城分
        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok", List.of(
                        new DetectedExpectation("boss-sh", "产品经理 · 上海", "产品经理", null, "上海", "101020100", "20-30K", 20, 30),
                        new DetectedExpectation("boss-hz", "产品经理 · 杭州", "产品经理", null, "杭州", "101210100", "18-28K", 18, 28)
                )));

        assertEquals(2, trackRepo.size(), "同岗位不同城市应拆为两个独立方向");
        Long shTrackId = store.findByExpectId("boss-sh").getTrackId();
        Long hzTrackId = store.findByExpectId("boss-hz").getTrackId();
        assertNotNull(shTrackId);
        assertNotNull(hzTrackId);
        assertNotEquals(shTrackId, hzTrackId);
        assertEquals("上海", profileRepo.get(shTrackId).getHomeCity());
        assertEquals("杭州", profileRepo.get(hzTrackId).getHomeCity());
        assertEquals("产品经理·杭州", trackRepo.stream().filter(t -> hzTrackId.equals(t.getId())).findFirst().orElseThrow().getName());

        // 2. 智联同步到同岗同城「产品经理·杭州」 -> 精准合并入杭州方向，而非上海方向
        service.reconcileDetectedExpectations("zhilian", ExpectationDetectionResult.success(
                "zhilian", "ok", List.of(
                        new DetectedExpectation("zl-hz", "产品经理 · 杭州", "产品经理", null, "杭州", "653", "18-26K", 18, 26)
                )));

        assertEquals(2, trackRepo.size(), "跨平台同岗同城应合并到已有杭州方向，不重复新建");
        assertEquals(hzTrackId, store.findByExpectId("zl-hz").getTrackId());
        verify(trackService, times(1)).ensureTrackBoundToPlatform(hzTrackId, "zhilian");

        // 3. 已有「全国」方向时，同岗位具体城市期望仍可兼容归入，不强行重复建轨
        long nationwideId = nextId.incrementAndGet();
        JobTrackEntity nationwideTrack = makeTrack(nationwideId, "后端开发", 0, "[\"后端开发\"]");
        nationwideTrack.setProfileId(nationwideId);
        trackRepo.add(nationwideTrack);
        profileRepo.put(nationwideId, ScoringModels.PreferenceProfileDto.builder().id(nationwideId).homeCity("全国").build());

        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok", List.of(
                        new DetectedExpectation("boss-sh", "产品经理 · 上海", "产品经理", null, "上海", "101020100", "20-30K", 20, 30),
                        new DetectedExpectation("boss-hz", "产品经理 · 杭州", "产品经理", null, "杭州", "101210100", "18-28K", 18, 28),
                        new DetectedExpectation("boss-be-cd", "后端开发 · 成都", "后端开发", null, "成都", "101270100", "18-25K", 18, 25)
                )));
        assertEquals(nationwideId, store.findByExpectId("boss-be-cd").getTrackId());

        // 4. 平台原站将已自动绑定的「boss-sh」城市从上海改为杭州（保持同 expectId）->
        // 自动重匹配迁移后续采集绑定到杭州方向，但原上海历史岗位必须保留在上海方向、绝不迁进杭州方向
        try (var conn = ds.getConnection();
             var ps = conn.prepareStatement("INSERT INTO boss_data (encrypt_id, job_name, location, source_type, source_expect_id, track_ids_json) VALUES (?, ?, ?, ?, ?, ?)")) {
            ps.setString(1, "sh_job_1");
            ps.setString(2, "产品经理");
            ps.setString(3, "上海·徐汇区");
            ps.setString(4, CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED);
            ps.setString(5, "boss-sh");
            ps.setString(6, "[" + shTrackId + "]");
            ps.executeUpdate();
        }
        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok", List.of(
                        new DetectedExpectation("boss-sh", "产品经理 · 杭州", "产品经理", null, "杭州", "101210100", "20-30K", 20, 30),
                        new DetectedExpectation("boss-hz", "产品经理 · 杭州", "产品经理", null, "杭州", "101210100", "18-28K", 18, 28),
                        new DetectedExpectation("boss-be-cd", "后端开发 · 成都", "后端开发", null, "成都", "101270100", "18-25K", 18, 25)
                )));
        assertEquals(hzTrackId, store.findByExpectId("boss-sh").getTrackId(),
                "自动绑定的平台期望在原站改城市后应重新按新城市归轨");
        try (var conn = ds.getConnection();
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT track_ids_json FROM boss_data WHERE encrypt_id = 'sh_job_1'")) {
            assertTrue(rs.next());
            assertEquals("[" + shTrackId + "]", rs.getString(1),
                    "期望改城只更新后续采集绑定，原上海历史岗位不得被错误迁入杭州方向");
        }

        // 5. 若为用户手动绑定（manual_bound=1），即使原站改城也应尊重手动绑定不强行迁移
        store.findByExpectId("boss-hz").setManualBound(1);
        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok", List.of(
                        new DetectedExpectation("boss-sh", "产品经理 · 杭州", "产品经理", null, "杭州", "101210100", "20-30K", 20, 30),
                        new DetectedExpectation("boss-hz", "产品经理 · 上海", "产品经理", null, "上海", "101020100", "18-28K", 18, 28),
                        new DetectedExpectation("boss-be-cd", "后端开发 · 成都", "后端开发", null, "成都", "101270100", "18-25K", 18, 25)
                )));
        assertEquals(hzTrackId, store.findByExpectId("boss-hz").getTrackId(),
                "用户手动绑定的期望改城时应保留原手动绑定");
    }

    @Test
    void defaultTrackWithCitySuffixPreservesHistoricalJobsOnCityChange(@TempDir java.nio.file.Path tempDir) throws Exception {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        JobTrackService trackService = mock(JobTrackService.class);
        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        BossService bossService = mock(BossService.class);

        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("default_track_city_change.db"));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT,
                        job_name TEXT,
                        location TEXT,
                        source_type TEXT,
                        source_expect_id TEXT,
                        track_ids_json TEXT
                    )
                    """);
            stmt.execute("""
                    INSERT INTO boss_data (encrypt_id, job_name, location, source_type, source_expect_id, track_ids_json)
                    VALUES ('sh_default_job', '产品经理', '上海·徐汇区', 'PLATFORM_EXPECT_FEED', 'exp-sh-default', '[1]')
                    """);
        }

        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        service.setJobTrackServiceForTesting(trackService);
        service.setPreferenceProfileServiceForTesting(profileService);
        service.setBossServiceForTesting(bossService);
        service.setDataSourceForTesting(ds);

        JobTrackEntity defaultShTrack = makeTrack(1L, "产品经理·上海", 1, "[\"产品经理\"]");
        defaultShTrack.setProfileId(1L);
        List<JobTrackEntity> trackRepo = new ArrayList<>(List.of(defaultShTrack));
        Map<Long, ScoringModels.PreferenceProfileDto> profileRepo = new HashMap<>();
        profileRepo.put(1L, ScoringModels.PreferenceProfileDto.builder().id(1L).homeCity("上海").build());
        AtomicLong nextId = new AtomicLong(10L);

        PlatformExpectationBindingEntity existingBinding = new PlatformExpectationBindingEntity();
        existingBinding.setId(1L);
        existingBinding.setPlatform("boss");
        existingBinding.setExpectId("exp-sh-default");
        existingBinding.setExpectLabel("产品经理 · 上海");
        existingBinding.setPositionName("产品经理");
        existingBinding.setCityName("上海");
        existingBinding.setTrackId(1L);
        existingBinding.setEnabled(1);
        existingBinding.setRemovedOnPlatform(0);
        existingBinding.setDismissed(0);
        existingBinding.setManualBound(0);
        store.bindings.add(existingBinding);

        when(trackService.listTrackEntities()).thenAnswer(inv -> new ArrayList<>(trackRepo));
        when(profileService.getProfileById(anyLong())).thenAnswer(inv -> profileRepo.get(inv.getArgument(0)));
        when(profileService.saveProfileById(anyLong(), any(), anyBoolean())).thenAnswer(inv -> {
            profileRepo.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        });
        when(trackService.getTrackDto(anyLong())).thenAnswer(inv -> {
            Long tid = inv.getArgument(0);
            JobTrackEntity e = trackRepo.stream().filter(t -> tid.equals(t.getId())).findFirst().orElseThrow();
            ScoringModels.PreferenceProfileDto p = profileRepo.get(e.getProfileId());
            return com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto.builder()
                    .id(e.getId()).name(e.getName()).profileId(e.getProfileId())
                    .homeCity(p != null ? p.getHomeCity() : null).enabled(true).build();
        });
        when(trackService.createTrack(any())).thenAnswer(inv -> {
            com.zeqi.application.scoring.dto.JobTrackModels.CreateJobTrackRequest req = inv.getArgument(0);
            long tid = nextId.incrementAndGet();
            JobTrackEntity added = makeTrack(tid, req.getName(), 0, "[\"" + req.getName() + "\"]");
            added.setProfileId(tid);
            trackRepo.add(added);
            profileRepo.put(tid, ScoringModels.PreferenceProfileDto.builder()
                    .id(tid).homeCity("").preferredDistricts(new ArrayList<>()).build());
            return com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto.builder()
                    .id(tid).name(req.getName()).profileId(tid).homeCity("").enabled(true).build();
        });

        // 带城市后缀的默认方向「产品经理·上海」对应的期望在原站改城为杭州 -> 拆新杭州方向，但原上海历史岗位绝不迁移
        service.reconcileDetectedExpectations("boss", ExpectationDetectionResult.success(
                "boss", "ok", List.of(
                        new DetectedExpectation("exp-sh-default", "产品经理 · 杭州", "产品经理", null, "杭州", "101210100", "20-30K", 20, 30)
                )));

        Long newTrackId = store.findByExpectId("exp-sh-default").getTrackId();
        assertNotNull(newTrackId);
        assertNotEquals(1L, newTrackId, "改城后应绑定到新杭州方向");
        assertEquals("杭州", profileRepo.get(newTrackId).getHomeCity());
        try (var conn = ds.getConnection();
             var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT track_ids_json FROM boss_data WHERE encrypt_id = 'sh_default_job'")) {
            assertTrue(rs.next());
            assertEquals("[1]", rs.getString(1),
                    "带城市后缀的默认方向改城时，原上海历史岗位必须保留在原默认上海方向，不得迁移到杭州方向");
        }
    }

    @Test
    void gxrcExpectationReconcileEnablesExpectFeedAndBackfillsEmptyGuangxiRegions() {
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService service = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        com.zeqi.application.gxrc.service.GxrcService gxrcService = mock(com.zeqi.application.gxrc.service.GxrcService.class);
        service.setGxrcServiceForTesting(gxrcService);

        var detected = List.of(new DetectedExpectation(
                "gxrc:acct01:8899:1001:南宁市",
                "后端开发工程师 · 南宁市",
                "后端开发工程师",
                "1001",
                "南宁市",
                "2",
                "6000-8000元/月",
                6,
                8,
                "recommend:1001"
        ));
        var outcome = service.reconcileDetectedExpectations(
                ScoringModels.PLATFORM_GXRC,
                ExpectationDetectionResult.success(ScoringModels.PLATFORM_GXRC, "ok", detected, true)
        );

        assertTrue(outcome.autoEnabledNow());
        assertEquals(1, outcome.detectedCount());
        verify(gxrcService, times(1)).enableExpectFeedOnly();
        verify(gxrcService, times(1)).backfillEmptyTargetRegionsFromExpectations(argThat(
                list -> list != null && list.contains("2") && list.contains("南宁市")));
    }

    @Test
    void zhilianFavoriteAndStarredPersistNeverConcatenateNumericOrMalformedJobDetailUrl() {
        // 1) 智联收藏同步：上游对纯数字编号返回 jobUrl=null 后，下游入库必须保持 job_link=null，绝不可重新拼回 /jobdetail/90000000012.htm
        InMemoryExpectationStore store = new InMemoryExpectationStore();
        PlatformExpectationService expService = new PlatformExpectationService(store.bindingMapper, store.syncStateMapper);
        ZhilianService zhilianService = mock(ZhilianService.class);
        expService.setZhilianServiceForTesting(zhilianService);
        var insertedFavorites = new ArrayList<com.zeqi.application.entity.ZhilianJobDataEntity>();
        doAnswer(inv -> {
            com.zeqi.application.entity.ZhilianJobDataEntity e = inv.getArgument(0);
            e.setId((long) (insertedFavorites.size() + 1));
            insertedFavorites.add(e);
            return null;
        }).when(zhilianService).insertZhilianJob(any());
        when(zhilianService.listAllZhilianJobs()).thenReturn(List.of());

        List<PlatformFavoriteItem> favItems = List.of(
                new PlatformFavoriteItem(
                        "90000000012", null, "运维工程师", "纯数字测试公司", "10-15K", "成都", "3年", "本科",
                        "互联网", "100-499人", null, "张女士", "HR", null, null, null),
                new PlatformFavoriteItem(
                        "CCL1530910270J40901860014", null, "SRE工程师", "完整编号公司", "15-20K", "成都", "3年", "本科",
                        "互联网", "100-499人", null, "李先生", "HR", null, null, null)
        );
        Object nonBossStore = ReflectionTestUtils.invokeMethod(expService, "buildNonBossFavoriteStore", ScoringModels.PLATFORM_ZHILIAN);
        ReflectionTestUtils.invokeMethod(expService, "applyFavoriteSnapshot",
                ScoringModels.PLATFORM_ZHILIAN, nonBossStore, favItems, null, false);
        assertEquals(2, insertedFavorites.size());
        var numericFav = insertedFavorites.stream().filter(j -> "90000000012".equals(j.getJobId())).findFirst().orElseThrow();
        var validFav = insertedFavorites.stream().filter(j -> "CCL1530910270J40901860014".equals(j.getJobId())).findFirst().orElseThrow();
        assertNull(numericFav.getJobLink(), "智联纯数字收藏编号绝不可被重新拼成 /jobdetail/90000000012.htm");
        assertEquals("https://www.zhaopin.com/jobdetail/CCL1530910270J40901860014.htm", validFav.getJobLink());

        // 2) 探索寻岗/星标收录：畸形/纯数字编号同样严禁拼假 /jobdetail/ 链接
        var starredService = new StarredJobService(null);
        ReflectionTestUtils.setField(starredService, "zhilianService", zhilianService);
        var upsertedStarred = new ArrayList<com.zeqi.application.entity.ZhilianJobDataEntity>();
        when(zhilianService.upsertObservedJob(any(), any(), anyBoolean())).thenAnswer(inv -> {
            com.zeqi.application.entity.ZhilianJobDataEntity e = inv.getArgument(0);
            e.setId((long) (upsertedStarred.size() + 100));
            upsertedStarred.add(e);
            return new ZhilianService.UpsertObservationResult(e, true, false, null);
        });
        var badCandidate = com.zeqi.application.scoring.dto.ExploreSearchModels.ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .externalJobId("CCL15310927014090186014")
                .jobKey("CCL15310927014090186014")
                .jobName("运维工程师")
                .companyName("畸形星标公司")
                .jobUrl("https://www.zhaopin.com/jobdetail/CCL15310927014090186014.htm")
                .build();
        ReflectionTestUtils.invokeMethod(starredService, "persistCandidateIntoPlatformTable",
                ScoringModels.PLATFORM_ZHILIAN, badCandidate, "运维", null);
        assertEquals(1, upsertedStarred.size());
        assertNull(upsertedStarred.get(0).getJobLink(), "星标收录畸形智联编号绝不可落库坏的 /jobdetail/ 链接");
    }
}
