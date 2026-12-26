package com.zeqi.application.scoring;

import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.dto.MarketInsightModels.MarketInsightResponse;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.Job51PlatformJobAdapter;
import com.zeqi.application.scoring.platform.LiepinPlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Phase 5-A 多平台统一底座单元测试：
 * 1. 跨平台中文薪资解析（Boss / 智联 / 猎聘 / 51job）
 * 2. 3 张业务表与 3 张配置表的 SQLite 幂等补列与历史兼容
 * 3. CanonicalJob 转换 + 统一评分/市场洞察引擎按平台隔离运行
 * 4. PlatformMonitorCoordinator 跨平台浏览器抓取互斥与静默时段控制
 */
class MultiPlatformFoundationP5ATest {

    @Test
    void parseSalarySupportsAllChinesePlatformFormats() {
        BossService.SalaryInfo boss = BossService.parseSalary("20-35K·16薪");
        assertNotNull(boss);
        assertEquals(20, boss.minK);
        assertEquals(35, boss.maxK);
        assertEquals(16, boss.months);

        BossService.SalaryInfo zhilianWan = BossService.parseSalary("1.5-2.5万");
        assertNotNull(zhilianWan);
        assertEquals(15, zhilianWan.minK);
        assertEquals(25, zhilianWan.maxK);
        assertEquals(12, zhilianWan.months);

        BossService.SalaryInfo zhilianMixed = BossService.parseSalary("8千-1.2万/月");
        assertNotNull(zhilianMixed);
        assertEquals(8, zhilianMixed.minK);
        assertEquals(12, zhilianMixed.maxK);

        BossService.SalaryInfo liepinDoubleK = BossService.parseSalary("20k-35k·14薪");
        assertNotNull(liepinDoubleK);
        assertEquals(20, liepinDoubleK.minK);
        assertEquals(35, liepinDoubleK.maxK);
        assertEquals(14, liepinDoubleK.months);

        BossService.SalaryInfo liepinAnnual = BossService.parseSalary("24-36万/年");
        assertNotNull(liepinAnnual);
        assertEquals(20, liepinAnnual.minK);
        assertEquals(30, liepinAnnual.maxK);

        BossService.SalaryInfo yuanMonthly = BossService.parseSalary("10000-15000元/月");
        assertNotNull(yuanMonthly);
        assertEquals(10, yuanMonthly.minK);
        assertEquals(15, yuanMonthly.maxK);

        // 混合单位：左侧为元（>=1000 或 <1000 但显式带“元”），绝不可错继承右侧单位
        BossService.SalaryInfo mixedYuanWan = BossService.parseSalary("8500元-1.2万元/月");
        assertNotNull(mixedYuanWan);
        assertEquals(9, mixedYuanWan.minK);
        assertEquals(12, mixedYuanWan.maxK);

        BossService.SalaryInfo mixedSmallYuanQian = BossService.parseSalary("950元-2.5千元/月");
        assertNotNull(mixedSmallYuanQian);
        assertEquals(1, mixedSmallYuanQian.minK);
        assertEquals(3, mixedSmallYuanQian.maxK);

        BossService.SalaryInfo mixedSmallYuanQianTight = BossService.parseSalary("950元-1.2千元/月");
        assertNotNull(mixedSmallYuanQianTight);
        assertEquals(1, mixedSmallYuanQianTight.minK);
        assertEquals(1, mixedSmallYuanQianTight.maxK);

        assertNull(BossService.parseSalary("面议"));
        assertNull(BossService.parseSalary("200-300元/天"));
        assertNull(BossService.parseSalary("45元/小时"));
    }

    @Test
    void annualPrefixesAndSuffixesGiveTheSameMonthlyRange() {
        var expected = BossService.parseMonthlySalaryRange("24-36万/年");
        assertTrue(expected.annualQuoted());
        for (String salary : List.of("年薪24-36万元", "年薪：24 万至 36 万", "每年24-36万")) {
            assertEquals(expected, BossService.parseMonthlySalaryRange(salary), salary);
            var parsed = BossService.parseSalary(salary);
            assertTrue(parsed.annualQuoted, salary);
            assertEquals(300_000L, parsed.annualTotal, salary);
        }
        var annual13 = BossService.parseSalary("26万/年·13薪");
        assertTrue(annual13.annualQuoted);
        assertEquals(260_000L, annual13.annualTotal);
        var monthly = BossService.parseSalary("月薪2万元");
        assertFalse(monthly.annualQuoted);
        assertEquals(240_000L, monthly.annualTotal);
    }

    @Test
    void salaryMedianUsesUnroundedMonthlyBounds() {
        var single = BossService.parseSalary("7500元/月");
        assertEquals(7.5, single.medianK);
        assertEquals(90_000L, single.annualTotal);
        var range = BossService.parseSalary("8.5-10.5K·13薪");
        assertEquals(9.5, range.medianK);
        assertEquals(123_500L, range.annualTotal);
    }

    @Test
    void schemaInitializerIdempotentlyMigratesMultiPlatformTables(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("p5a-test.db"));

        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE zhilian_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        job_id VARCHAR(64),
                        job_title VARCHAR(200),
                        job_link VARCHAR(300),
                        salary VARCHAR(100),
                        location VARCHAR(100),
                        experience VARCHAR(100),
                        degree VARCHAR(100),
                        company_name VARCHAR(200),
                        delivery_status VARCHAR(20) DEFAULT '未投递',
                        create_time DATETIME,
                        update_time DATETIME
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE liepin_data (
                        job_id BIGINT PRIMARY KEY,
                        job_title VARCHAR(200),
                        comp_name VARCHAR(200),
                        delivered INTEGER DEFAULT 0,
                        create_time DATETIME,
                        update_time DATETIME
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE job51_data (
                        job_id BIGINT PRIMARY KEY,
                        job_title VARCHAR(200),
                        comp_name VARCHAR(200),
                        delivered INTEGER DEFAULT 0,
                        create_time TEXT,
                        update_time TEXT
                    )
                    """);
            stmt.execute("CREATE TABLE zhilian_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT, city_code TEXT, salary TEXT)");
            stmt.execute("CREATE TABLE liepin_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT, city TEXT, salary_code TEXT)");
            stmt.execute("CREATE TABLE job51_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT, job_area TEXT, salary TEXT)");

            stmt.execute("INSERT INTO liepin_data (job_id, job_title, comp_name, delivered, create_time) VALUES (1001, 'Java架构师', '星云科技', 1, '2026-11-20T10:00:00')");
            stmt.execute("INSERT INTO liepin_data (job_id, job_title, comp_name, delivered, create_time) VALUES (1002, '高级Go', '星云科技', 0, 1732096800000)");
            stmt.execute("INSERT INTO job51_data (job_id, job_title, comp_name, delivered, create_time) VALUES (2001, '高级后端', '远航数据', 0, '2026-11-20 09:00:00')");
            stmt.execute("INSERT INTO zhilian_config (keywords, city_code, salary) VALUES ('Java', '北京', '不限')");

            // 连续运行两次验证幂等性
            ScoringSchemaInitializer.ensureMultiPlatformTablesAndColumns(stmt);
            ScoringSchemaInitializer.ensureMultiPlatformTablesAndColumns(stmt);

            // 验证 delivered=1 已正确回填为 '已投递' 与 delivered_at，且 last_seen_at 保持 NULL 不伪造观测时间
            try (ResultSet rs = stmt.executeQuery("SELECT delivery_status, delivered_at, first_seen_at, last_seen_at, observation_status FROM liepin_data WHERE job_id = 1001")) {
                assertTrue(rs.next());
                assertEquals("已投递", rs.getString("delivery_status"));
                assertEquals("2026-11-20T10:00:00", rs.getString("first_seen_at"));
                assertNull(rs.getString("last_seen_at"));
                assertEquals("ACTIVE", rs.getString("observation_status"));
            }

            // 验证旧猎聘库 INTEGER 毫秒时间戳 create_time 已安全转换为标准日期时间字符串（不再是纯数字串）
            try (ResultSet rs = stmt.executeQuery("SELECT first_seen_at FROM liepin_data WHERE job_id = 1002")) {
                assertTrue(rs.next());
                String firstSeen = rs.getString("first_seen_at");
                assertNotNull(firstSeen);
                assertTrue(firstSeen.matches("\\d{4}-\\d{2}-\\d{2} \\d{2}:\\d{2}:\\d{2}"),
                        "旧库毫秒时间迁移后应为标准时间格式而非纯数字串，实际=" + firstSeen);
            }

            // 验证配置表新增的纯采集默认开关 auto_deliver = 0
            try (ResultSet rs = stmt.executeQuery("SELECT auto_deliver, monitor_enabled, monitor_interval_minutes FROM zhilian_config LIMIT 1")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt("auto_deliver"));
                assertEquals(0, rs.getInt("monitor_enabled"));
                assertEquals(30, rs.getInt("monitor_interval_minutes"));
            }
        }
    }

    @Test
    void canonicalMappingAndScoringInsightWorkForZhilianLiepinJob51() {
        ZhilianJobDataEntity zl = new ZhilianJobDataEntity();
        zl.setId(11L);
        zl.setJobId("ZL_9988");
        zl.setJobTitle("高级Java后端工程师");
        zl.setCompanyName("天青数智科技");
        zl.setSalary("1.8-2.8万");
        zl.setLocation("南宁·青秀区");
        zl.setExperience("3-5年");
        zl.setDegree("本科");
        zl.setIndustry("互联网");
        zl.setCompanyScale("100-499人");
        zl.setJobDescription("负责 Java / Spring Boot / Redis / AI Agent 平台研发，周末双休，五险一金。");
        zl.setDeliveryStatus("未投递");
        zl.setCreateTime(LocalDateTime.now().minusDays(2));

        CanonicalJob zlCanonical = ZhilianPlatformJobAdapter.toCanonical(zl);
        assertEquals(ScoringModels.PLATFORM_ZHILIAN, zlCanonical.getPlatform());
        assertEquals("ZL_9988", zlCanonical.getJobKey());
        assertEquals("ZL_9988", BossService.buildBossJobKey(zlCanonical.toScoringView()));

        LiepinEntity lp = new LiepinEntity();
        lp.setJobId(776655L);
        lp.setJobTitle("AI 应用架构师");
        lp.setCompName("云栖智造");
        lp.setJobSalaryText("25k-40k·15薪");
        lp.setJobArea("上海-浦东新区");
        lp.setDelivered(1);
        CanonicalJob lpCanonical = LiepinPlatformJobAdapter.toCanonical(lp);
        assertEquals("已投递", lpCanonical.getDeliveryStatus());
        assertEquals("776655", lpCanonical.getJobKey());

        Job51Entity j51 = new Job51Entity();
        j51.setJobId(887766L);
        j51.setJobTitle("后端开发工程师");
        j51.setCompName("瀚海信息");
        j51.setJobSalaryText("1.2-2万/月");
        j51.setDelivered(0);
        j51.setCreateTime("2026-11-26 14:30:00");
        CanonicalJob j51Canonical = Job51PlatformJobAdapter.toCanonical(j51);
        assertEquals("未投递", j51Canonical.getDeliveryStatus());
        assertNotNull(j51Canonical.getCreatedAt());

        // 验证预筛打分与市场洞察支持智联平台且带正确平台标识
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .targetRoles(List.of("Java后端"))
                .targetLevels(List.of("SENIOR"))
                .coreSkills(List.of("Java", "Spring Boot", "Redis"))
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(25)
                .hardFloorSalaryK(10)
                .homeCity("南宁")
                .preferredDistricts(List.of("青秀区"))
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(ScoringModels.HardVetoRules.builder().build())
                .build();

        PreScreenScoringService scoringService = new PreScreenScoringService(null, null);
        JobEvaluationEntity eval = scoringService.evaluateSingleJob(
                ScoringModels.PLATFORM_ZHILIAN,
                zlCanonical.toScoringView(),
                profile,
                Set.of(), Set.of(), Set.of(),
                null,
                List.of(),
                LocalDateTime.now()
        );
        assertEquals(ScoringModels.PLATFORM_ZHILIAN, eval.getPlatform());
        assertEquals("ZL_9988", eval.getJobKey());
        assertNotNull(eval.getTotalScore());
        assertTrue(eval.getTotalScore() >= 70.0, "高匹配智联岗位应得到较高预筛分: " + eval.getTotalScore());

        MarketInsightService insightService = new MarketInsightService(null, null);
        MarketInsightResponse insights = insightService.analyzeJobs(
                ScoringModels.PLATFORM_ZHILIAN,
                List.of(zlCanonical.toScoringView()),
                profile,
                null, null, null, null, null, null, null,
                false, 0, false, LocalDateTime.now(),
                Map.of("ZL_9988", eval.getGrade()),
                Map.of("ZL_9988", eval.getTotalScore()),
                null, null, false
        );
        assertEquals("智联招聘 监控样本挂牌岗位", insights.getMeta().getSourceLabel());
        assertEquals(1, insights.getKpi().getUniqueJobs());
        assertEquals(23.0, insights.getKpi().getSalaryMedianK(), 0.5);
    }

    @Test
    void platformMonitorCoordinatorEnforcesBrowserSlotExclusionAndActiveHours() {
        PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();
        assertNull(coordinator.getActiveBrowserPlatform());

        // 验证旧版猎聘/51job 仅写入 delivered=1 而默认列为 '未投递' 时，统一适配器仍正确识别为 '已投递'
        LiepinEntity lpLegacyDeliver = new LiepinEntity();
        lpLegacyDeliver.setJobId(776656L);
        lpLegacyDeliver.setJobTitle("后端专家");
        lpLegacyDeliver.setCompName("云栖智造");
        lpLegacyDeliver.setDelivered(1);
        lpLegacyDeliver.setDeliveryStatus("未投递");
        assertEquals("已投递", LiepinPlatformJobAdapter.toCanonical(lpLegacyDeliver).getDeliveryStatus());

        assertTrue(coordinator.tryAcquireBrowserSlot("boss"));
        assertEquals("boss", coordinator.getActiveBrowserPlatform());
        assertFalse(coordinator.tryAcquireBrowserSlot("boss"), "同平台并发二次申请槽位必须被拒绝");
        assertTrue(coordinator.isAnotherPlatformRunning("zhilian"));
        assertFalse(coordinator.tryAcquireBrowserSlot("zhilian"));

        // 释放后智联可接管
        coordinator.releaseBrowserSlot("boss");
        assertTrue(coordinator.tryAcquireBrowserSlot("zhilian"));
        assertEquals("zhilian", coordinator.getActiveBrowserPlatform());
        coordinator.releaseBrowserSlot("zhilian");
        assertNull(coordinator.getActiveBrowserPlatform());

        assertTrue(PlatformMonitorCoordinator.isWithinActiveHours("09:00-21:00", LocalTime.of(14, 30)));
        assertFalse(PlatformMonitorCoordinator.isWithinActiveHours("09:00-21:00", LocalTime.of(23, 0)));
        assertTrue(PlatformMonitorCoordinator.isWithinActiveHours("22:00-06:00", LocalTime.of(1, 0)));
    }

    @Test
    void registryNormalizesPlatformAliasesAndExposesCapabilities() {
        PlatformJobAdapter dummyBoss = new StubAdapter(ScoringModels.PLATFORM_BOSS, "Boss直聘");
        PlatformJobAdapter dummyZl = new StubAdapter(ScoringModels.PLATFORM_ZHILIAN, "智联招聘");
        PlatformJobAdapter dummyGxrc = new StubAdapter(ScoringModels.PLATFORM_GXRC, "广西人才网");
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(dummyBoss, dummyZl, dummyGxrc));

        assertEquals("zhilian", registry.getRequired("智联").platform());
        assertEquals("boss", registry.getRequired("BOSS").platform());
        assertEquals("gxrc", registry.getRequired("广西人才网").platform());
        assertEquals("gxrc", ScoringModels.normalizePlatform("广西人才"));
        assertEquals("广西人才网", ScoringModels.platformLabel("gxrc"));
        assertEquals("广西人才", ScoringModels.platformShortLabel("gxrc"));
        assertTrue(ScoringModels.ALL_PLATFORMS.contains(ScoringModels.PLATFORM_GXRC));
        assertEquals(3, registry.listCapabilities().size());
        assertThrows(IllegalArgumentException.class, () -> ScoringModels.normalizePlatform("unknown_site"));
    }

    private record StubAdapter(String platform, String displayName) implements PlatformJobAdapter {
        @Override public PlatformCapabilities capabilities() {
            return PlatformCapabilities.builder().platform(platform).displayName(displayName).scoringEnabled(true).build();
        }
        @Override public List<CanonicalJob> listAllJobs() { return List.of(); }
        @Override public CanonicalJob getJobById(Long id) { return null; }
        @Override public boolean updateObservationStatus(Long id, String status) { return false; }
        @Override public int refreshObservationStaleness(int warnDays) { return 0; }
        @Override public boolean updateGeoFields(Long id, Double lng, Double lat, String biz, String src) { return false; }
        @Override public boolean markDelivered(Long id) { return false; }
    }
}
