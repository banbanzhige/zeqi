package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.mapper.BlacklistMapper;
import com.zeqi.application.mapper.BossJobDataMapper;
import com.zaxxer.hikari.HikariDataSource;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.BossOptionEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.*;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.UserPreferenceProfileEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.OverviewService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import com.zeqi.application.scoring.service.ScoringAggregator;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.boss.Boss;
import org.apache.ibatis.mapping.Environment;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.sqlite.SQLiteDataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ScoringPhase1ATest {

    @TempDir
    Path tempDir;

    @Test
    void schemaMigrationLeavesLegacyLastSeenNullAndIsIdempotent() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("schema_test.db"));

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT,
                        encrypt_user_id TEXT,
                        company_name TEXT,
                        job_name TEXT,
                        salary TEXT,
                        delivery_status TEXT,
                        recruitment_status TEXT,
                        hr_active_status TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
            st.execute("""
                    INSERT INTO boss_data (encrypt_id, encrypt_user_id, company_name, job_name, salary, delivery_status, recruitment_status, created_at, updated_at)
                    VALUES ('job1', 'u1', '测试科技', 'Java高级工程师', '25-35K', '已投递', '招聘中', '2026-11-20T10:00:00', '2026-11-24T15:00:00')
                    """);
        }

        ScoringSchemaInitializer init = new ScoringSchemaInitializer(ds);
        init.ensureSchema();

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("ALTER TABLE job_application_tracker DROP COLUMN removed_at");
            st.execute("""
                    INSERT INTO job_application_tracker (platform, job_key, stage, user_notes)
                    VALUES ('BOSS', 'historical', 'INTERVIEW_SCHEDULED', '旧版面试笔记')
                    """);
        }
        init.ensureSchema();
        init.ensureSchema(); // 幂等重复调用

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT stage, user_notes, removed_at FROM job_application_tracker WHERE job_key='historical'")) {
                assertTrue(rs.next());
                assertEquals("INTERVIEW_SCHEDULED", rs.getString("stage"));
                assertEquals("旧版面试笔记", rs.getString("user_notes"));
                assertNull(rs.getString("removed_at"));
            }
            try (ResultSet rs = st.executeQuery("SELECT first_seen_at, last_seen_at, seen_count, observation_status FROM boss_data WHERE encrypt_id='job1'")) {
                assertTrue(rs.next());
                assertEquals("2026-11-20T10:00:00", rs.getString("first_seen_at"));
                assertNull(rs.getString("last_seen_at"), "旧数据 last_seen_at 必须留空，不能拿 updated_at 回填");
                assertEquals(1, rs.getInt("seen_count"));
                assertEquals(BossService.OBS_ACTIVE, rs.getString("observation_status"));
            }

            // 验证 4 张新表均已创建
            for (String tbl : List.of("user_preference_profile", "job_evaluation", "job_analysis_task", "company_research_cache")) {
                try (ResultSet rs = st.executeQuery("SELECT name FROM sqlite_master WHERE type='table' AND name='" + tbl + "'")) {
                    assertTrue(rs.next(), "缺少数据表: " + tbl);
                }
            }
        }
    }

    @Test
    void observationRefreshRecoversUnseenJobsWithoutTouchingUpdatedAt() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("obs_test.db"));

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT,
                        encrypt_user_id TEXT,
                        company_name TEXT,
                        job_name TEXT,
                        salary TEXT,
                        delivery_status TEXT,
                        recruitment_status TEXT,
                        hr_active_status TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
        }

        ScoringSchemaInitializer init = new ScoringSchemaInitializer(ds);
        init.ensureSchema();

        String yesterdayDeliveredAt = "2026-11-24T11:30:00";
        LocalDateTime tenDaysAgo = LocalDateTime.of(2026, 11, 15, 10, 0);
        LocalDateTime now = LocalDateTime.of(2026, 11, 25, 18, 0);

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("INSERT INTO boss_data (encrypt_id, encrypt_user_id, company_name, job_name, salary, delivery_status, recruitment_status, hr_active_status, first_seen_at, last_seen_at, seen_count, observation_status, created_at, updated_at) " +
                    "VALUES ('e1', 'u1', '甲公司', '后端开发', '25-40K', '已投递', '招聘中', '今日活跃', '" + tenDaysAgo + "', '" + tenDaysAgo + "', 2, 'ACTIVE', '" + tenDaysAgo + "', '" + yesterdayDeliveredAt + "')");
            st.execute("INSERT INTO boss_data (encrypt_id, encrypt_user_id, company_name, job_name, salary, delivery_status, recruitment_status, hr_active_status, first_seen_at, last_seen_at, seen_count, observation_status, created_at, updated_at) " +
                    "VALUES ('e2', 'u2', '乙公司', '架构师', '35-50K', '未投递', '招聘中', '刚刚活跃', '" + tenDaysAgo + "', '" + tenDaysAgo + "', 1, 'IGNORED', '" + tenDaysAgo + "', '" + yesterdayDeliveredAt + "')");
        }

        BossService bossService = new BossService(null, null, null, null, null, ds);

        // 1. 超过 7 天未见 -> 标为 UNSEEN_RECENTLY，不触碰 updated_at，也不改变 IGNORED
        int transitioned = bossService.refreshObservationStaleness(7, now);
        assertEquals(1, transitioned);

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT observation_status, updated_at FROM boss_data WHERE encrypt_id='e1'")) {
                assertTrue(rs.next());
                assertEquals(BossService.OBS_UNSEEN_RECENTLY, rs.getString(1));
                assertEquals(yesterdayDeliveredAt, rs.getString(2), "刷新未见状态绝不能修改 updated_at");
            }
        }

        // 2. 后续扫描重新命中 e1 -> 立即恢复为 ACTIVE，seen_count+1，updated_at 仍保持昨日投递时间！
        int updatedRows = bossService.recordBossJobObservation("e1", "u1", "刚刚活跃", "招聘中", "28-42K", "[\"双休\"]", now);
        assertEquals(1, updatedRows);

        // 3. 重新命中用户手动忽略的 e2 -> 保持 IGNORED 不被覆盖
        bossService.recordBossJobObservation("e2", "u2", "刚刚活跃", "招聘中", "35-50K", null, now);

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT observation_status, seen_count, last_seen_at, updated_at, salary, job_labels, hr_status_observed_at FROM boss_data WHERE encrypt_id='e1'")) {
                assertTrue(rs.next());
                assertEquals(BossService.OBS_ACTIVE, rs.getString("observation_status"), "重新扫到后应自动恢复 ACTIVE");
                assertEquals(3, rs.getInt("seen_count"));
                assertEquals(now.toString(), rs.getString("last_seen_at"));
                assertEquals(yesterdayDeliveredAt, rs.getString("updated_at"), "监控刷新绝不能污染昨日已投递岗位的 updated_at");
                assertEquals("28-42K", rs.getString("salary"));
                assertEquals("[\"双休\"]", rs.getString("job_labels"));
                assertEquals(now.toString(), rs.getString("hr_status_observed_at"), "复扫拿到非空 HR 活跃状态时应同步刷新 hr_status_observed_at");
            }
            try (ResultSet rs = st.executeQuery("SELECT observation_status FROM boss_data WHERE encrypt_id='e2'")) {
                assertTrue(rs.next());
                assertEquals(BossService.OBS_IGNORED, rs.getString(1));
            }
        }

        // 3b. 复扫未传 HR 状态时保留原 hr_status_observed_at 不被冲掉
        bossService.recordBossJobObservation("e1", "u1", "", "招聘中", "28-42K", null, now.plusMinutes(30));
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT hr_active_status, hr_status_observed_at FROM boss_data WHERE encrypt_id='e1'")) {
                assertTrue(rs.next());
                assertEquals("刚刚活跃", rs.getString(1));
                assertEquals(now.toString(), rs.getString(2), "空 HR 状态不应覆盖原观测时间");
            }
        }

        // 4. 平台明确关闭 -> 标为 CLOSED_CONFIRMED
        bossService.recordBossJobObservation("e1", "u1", "今日活跃", "职位已关闭", "28-42K", null, now.plusHours(1));
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT observation_status, updated_at, hr_status_observed_at FROM boss_data WHERE encrypt_id='e1'")) {
                assertTrue(rs.next());
                assertEquals(BossService.OBS_CLOSED_CONFIRMED, rs.getString(1));
                assertEquals(yesterdayDeliveredAt, rs.getString(2));
                assertEquals(now.plusHours(1).toString(), rs.getString(3));
            }
        }
    }

    @Test
    void gradingIsMutuallyExclusiveGapFreeAndRespectsUnknownCoverage() {
        Map<String, Double> weights = ScoringModels.defaultPresets().get(0).getWeights();

        // 边界案例 1：主客观均 75，风险扣 10 分 -> 总分 65，严格归 B，不再与 S/C 冲突
        Map<String, DimensionScore> all75 = buildUniformDimensions(75.0, false);
        ScoreAggregationResult r1 = ScoringAggregator.aggregate(all75, weights, 10.0, false, List.of(), ScoringModels.STAGE_PRE_SCREEN);
        assertEquals(65.0, r1.getTotalScore());
        assertEquals("B", r1.getGrade());
        assertEquals("综合优选", r1.getQuadrantLabel());

        // 边界案例 2：主客观均 74，无扣分 -> 总分 74，严格归 A，不再掉入等级空洞
        Map<String, DimensionScore> all74 = buildUniformDimensions(74.0, false);
        ScoreAggregationResult r2 = ScoringAggregator.aggregate(all74, weights, 0.0, false, List.of(), ScoringModels.STAGE_PRE_SCREEN);
        assertEquals(74.0, r2.getTotalScore());
        assertEquals("A", r2.getGrade());

        // 边界案例 3：硬红线强制降为 D（即使各维度 95 分）
        Map<String, DimensionScore> all95 = buildUniformDimensions(95.0, false);
        ScoreAggregationResult rVeto = ScoringAggregator.aggregate(all95, weights, 0.0, true, List.of("命中外包红线"), ScoringModels.STAGE_PRE_SCREEN);
        assertEquals("D", rVeto.getGrade());
        assertEquals("红线避坑", rVeto.getQuadrantLabel());

        // 边界案例 4：UNKNOWN 维度不计分母，AI_DEEP 阶段客观覆盖不足 50% 时 88 分最高降为 A
        Map<String, DimensionScore> partialObj = buildUniformDimensions(88.0, true);
        ScoreAggregationResult rAiPartial = ScoringAggregator.aggregate(partialObj, weights, 0.0, false, List.of(), ScoringModels.STAGE_AI_DEEP);
        assertEquals(88.0, rAiPartial.getTotalScore());
        assertTrue(rAiPartial.getObjectiveCoverageRatio() < 0.5);
        assertEquals("A", rAiPartial.getGrade());
        assertEquals(6, rAiPartial.getScoredCount());

        // 边界案例 5：0~100 全分值扫描无空洞
        for (int s = 0; s <= 100; s++) {
            ScoreAggregationResult rs = ScoringAggregator.aggregate(buildUniformDimensions(s, false), weights, 0.0, false, List.of(), ScoringModels.STAGE_PRE_SCREEN);
            assertNotNull(rs.getGrade());
            assertTrue(Set.of("S", "A", "B", "C", "D").contains(rs.getGrade()));
        }
    }

    @Test
    void preScreenDoesNotDoublePenalizeAndKeepsUnverifiableDimensionsUnknown() {
        PreScreenScoringService service = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .targetRoles(List.of("Java", "大模型"))
                .targetLevel("SENIOR")
                .coreSkills(List.of("Java", "Spring Boot", "大模型", "Redis"))
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(35)
                .hardFloorSalaryK(15)
                .homeCity("上海")
                .preferredDistricts(List.of("张江"))
                .remotePreference("ANY")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(101L);
        job.setEncryptId("enc101");
        job.setEncryptUserId("usr101");
        job.setCompanyName("某AI科技公司");
        job.setJobName("高级Java大模型研发工程师");
        job.setSalary("18-36K·15薪"); // 宽薪资（2倍跨度），只在 salary_fit 折价，不计入 riskPenalty
        job.setLocation("上海");
        job.setCompanyAddress("上海市浦东新区张江高科");
        job.setExperience("5-10年");
        job.setHrPosition("技术总监");
        job.setHrActiveStatus("刚刚活跃");
        job.setFinancingStage("C轮");
        job.setCompanyScale("500-999人");
        job.setJobDescription("负责公司核心业务大模型平台架构设计与从0到1落地，要求精通Java、Spring Boot、Redis，高并发分布式经验，大小周，全额公积金。");

        JobEvaluationEntity eval = service.evaluateSingleBossJob(
                job, profile, Set.of(), Set.of(), Set.of(),
                new PreScreenScoringService.CompanyPeerStats(3, List.of(20.0, 25.0, 27.0)),
                LocalDateTime.of(2026, 11, 25, 18, 0)
        );

        // 宽薪资与大小周都已在对应维度处理，独立 riskPenalty 应为 0（杜绝双重扣分）
        assertEquals(0.0, eval.getRiskPenalty());
        assertEquals(0, eval.getVetoTriggered());
        assertEquals("enc101:usr101", eval.getJobKey());

        Map<String, DimensionScore> dims = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
        assertEquals(ScoringModels.STATUS_UNKNOWN, dims.get(ScoringModels.DIM_PROJECT_FUNDING).getStatus());
        assertNull(dims.get(ScoringModels.DIM_PROJECT_FUNDING).getScore());
        assertEquals(ScoringModels.STATUS_UNKNOWN, dims.get(ScoringModels.DIM_INDUSTRY_OUTLOOK).getStatus());
        assertNull(dims.get(ScoringModels.DIM_INDUSTRY_OUTLOOK).getScore());
        assertTrue(dims.get(ScoringModels.DIM_SALARY_FIT).getReason().contains("已折价"));
        assertTrue(dims.get(ScoringModels.DIM_WELFARE_FIT).getReason().contains("大小周"));
    }

    @Test
    void weightOnlyChangeKeepsInputHashUnchangedAndRecalculatesWithoutAi() {
        PreferenceProfileDto p1 = PreferenceProfileDto.builder()
                .targetRoles(List.of("Java"))
                .targetLevel("SENIOR")
                .coreSkills(List.of("Java", "Spring Boot"))
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(35)
                .hardFloorSalaryK(15)
                .homeCity("上海")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        PreferenceProfileDto p2 = PreferenceProfileDto.builder()
                .targetRoles(List.of("Java"))
                .targetLevel("SENIOR")
                .coreSkills(List.of("Java", "Spring Boot"))
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(35)
                .hardFloorSalaryK(15)
                .homeCity("上海")
                .weights(ScoringModels.defaultPresets().get(1).getWeights()) // 仅改变权重
                .hardVetoRules(new HardVetoRules())
                .build();

        PreferenceProfileDto p3 = PreferenceProfileDto.builder()
                .targetRoles(List.of("Java", "Python")) // 改变了非权重输入
                .targetLevel("SENIOR")
                .coreSkills(List.of("Java", "Spring Boot"))
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(35)
                .hardFloorSalaryK(15)
                .homeCity("上海")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        assertEquals(PreferenceProfileService.computeInputHash(p1), PreferenceProfileService.computeInputHash(p2));
        assertNotEquals(PreferenceProfileService.computeInputHash(p1), PreferenceProfileService.computeInputHash(p3));

        // 模拟调权重极速重算：验证直接使用已存 dimension_scores_json 更新总分，无需重新解析或调用 AI
        JobEvaluationMapper mockMapper = mock(JobEvaluationMapper.class);
        JobEvaluationEntity stored = new JobEvaluationEntity();
        stored.setId(1L);
        stored.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        stored.setRiskPenalty(0.0);
        stored.setVetoTriggered(0);

        Map<String, DimensionScore> dims = new LinkedHashMap<>();
        dims.put(ScoringModels.DIM_ROLE_SKILL_FIT, DimensionScore.builder()
                .key(ScoringModels.DIM_ROLE_SKILL_FIT).axis(ScoringModels.AXIS_SUBJECTIVE)
                .status(ScoringModels.STATUS_SCORED).score(60.0).confidence("HIGH").build());
        dims.put(ScoringModels.DIM_SALARY_FIT, DimensionScore.builder()
                .key(ScoringModels.DIM_SALARY_FIT).axis(ScoringModels.AXIS_SUBJECTIVE)
                .status(ScoringModels.STATUS_SCORED).score(100.0).confidence("HIGH").build());
        try {
            stored.setDimensionScoresJson(new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(dims));
        } catch (Exception e) {
            fail(e);
        }
        when(mockMapper.selectList(null)).thenReturn(List.of(stored));

        PreScreenScoringService scoringService = new PreScreenScoringService(mock(BossService.class), mockMapper);
        p2.setWeights(ScoringModels.orderedWeights(10, 0, 90, 0, 0, 0, 0, 0, 0));
        int updated = scoringService.recalculateWeightsOnly(p2);

        assertEquals(1, updated);
        assertEquals(96.0, stored.getTotalScore());
        assertEquals("S", stored.getGrade());
        verify(mockMapper, times(1)).updateById(stored);
    }

    @Test
    void upperOnlySalaryScoresWithoutAnInferredMinimumAndHonorsExplicitFloor() {
        var profile = ScoringModels.PreferenceProfileDto.builder().expectedSalaryMaxK(20).build();
        var job = new BossJobDataEntity();
        job.setSalary("10-12K");
        var scorer = new PreScreenScoringService(null, null);

        var evaluation = scorer.evaluateSingleBossJob(job, profile, Set.of(), Set.of(), Set.of(), null, LocalDateTime.now());
        var salary = PreScreenScoringService.parseDimensions(evaluation.getDimensionScoresJson()).get(ScoringModels.DIM_SALARY_FIT);
        assertEquals(81.0, salary.getScore());
        assertTrue(salary.getReason().contains("位于期望上限内"));

        job.setSalary("19-21K");
        evaluation = scorer.evaluateSingleBossJob(job, profile, Set.of(), Set.of(), Set.of(), null, LocalDateTime.now());
        salary = PreScreenScoringService.parseDimensions(evaluation.getDimensionScoresJson()).get(ScoringModels.DIM_SALARY_FIT);
        assertEquals(90.0, salary.getScore());

        job.setSalary("20-22K");
        profile.setHardFloorSalaryK(25);
        evaluation = scorer.evaluateSingleBossJob(job, profile, Set.of(), Set.of(), Set.of(), null, LocalDateTime.now());
        salary = PreScreenScoringService.parseDimensions(evaluation.getDimensionScoresJson()).get(ScoringModels.DIM_SALARY_FIT);
        assertTrue(salary.getScore() < 43.0);
        assertTrue(salary.getReason().contains("低于底薪预期"));
    }

    @Test
    void bossConfigSyncParsesSalaryRangesMultiLevelsAndStarWeights() {
        BossConfigEntity bossCfg = new BossConfigEntity();
        bossCfg.setSalary("[3-5K, 5-10K, 10-20K]");
        bossCfg.setExperience("[1年以下, 1-3年, 3-5年, 5-10年]");
        bossCfg.setExpectedSalaryMin(15);
        bossCfg.setExpectedSalaryMax(25);

        PreferenceProfileService.SalaryBand band = PreferenceProfileService.resolveBossSalaryBand(bossCfg);
        assertNotNull(band);
        assertEquals(3, band.minK(), "应优先采用 Boss 界面实际勾选的薪资字典下限");
        assertEquals(20, band.maxK(), "应优先采用 Boss 界面实际勾选的薪资字典上限");

        List<String> levels = PreferenceProfileService.inferTargetLevels(bossCfg.getExperience());
        assertEquals(List.of("JUNIOR", "MID", "SENIOR"), levels);

        // 验证全局 -> Boss 的反向映射精准对齐（3..20K -> [3-5K, 5-10K, 10-20K]）
        List<String> bossSalaries = PreferenceProfileService.mapSalaryRangeToBossLabels(
                3, 20, List.of("3K以下", "3-5K", "5-10K", "10-20K", "20-50K", "50K以上")
        );
        assertEquals(List.of("3-5K", "5-10K", "10-20K"), bossSalaries);

        List<String> bossExps = PreferenceProfileService.mapTargetLevelsToBossExperiences(
                List.of("JUNIOR", "MID", "SENIOR"),
                List.of("在校/应届", "1年以下", "1-3年", "3-5年", "5-10年", "10年以上")
        );
        assertEquals(List.of("1年以下", "1-3年", "3-5年", "5-10年"), bossExps);

        Map<String, Integer> stars = ScoringModels.orderedStars(10, 0, 10, 0, 0, 0, 0, 0, 0);
        Map<String, Double> weights = ScoringModels.starsToWeights(stars);
        assertEquals(50.0, weights.get(ScoringModels.DIM_ROLE_SKILL_FIT));
        assertEquals(50.0, weights.get(ScoringModels.DIM_SALARY_FIT));
        assertEquals(0.0, weights.get(ScoringModels.DIM_LOCATION_FIT));

        // 多选职级下，1-3年岗位命中 JUNIOR 不应被扣分
        PreScreenScoringService svc = new PreScreenScoringService(null, null);
        PreferenceProfileDto multiLevelProfile = PreferenceProfileDto.builder()
                .targetRoles(List.of("AI"))
                .targetLevels(List.of("JUNIOR", "MID", "SENIOR"))
                .coreSkills(List.of("Python", "AI"))
                .preferredIndustries(List.of("互联网/AI"))
                .expectedSalaryMinK(3)
                .expectedSalaryMaxK(20)
                .hardFloorSalaryK(3)
                .homeCity("南宁")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(202L);
        job.setEncryptId("enc202");
        job.setJobName("AI应用开发工程师");
        job.setSalary("8-15K");
        job.setExperience("1-3年");
        job.setLocation("南宁");
        job.setIndustry("互联网/AI");
        job.setHrActiveStatus("刚刚活跃");
        job.setJobDescription("负责Python与AI大模型应用研发，双休五险一金，团队氛围好，欢迎优秀人才加入。");

        JobEvaluationEntity eval = svc.evaluateSingleBossJob(job, multiLevelProfile, Set.of(), Set.of(), Set.of(), null, LocalDateTime.now());
        Map<String, DimensionScore> dims = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
        String roleReason = dims.get(ScoringModels.DIM_ROLE_SKILL_FIT).getReason();
        assertFalse(roleReason.contains("跨度较大"), "多选职级包含 JUNIOR 时 1-3年岗位不应提示跨度较大");
        assertTrue(roleReason.contains("命中意向行业"), "应参考 Boss 同步的意向行业加分");
    }

    @Test
    void degreeThresholdExcludeKeywordsAndResponseHeatWorkIndependently() {
        PreScreenScoringService svc = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .targetRoles(List.of("AI"))
                .targetLevels(List.of("MID", "SENIOR"))
                .coreSkills(List.of("Python", "大模型"))
                .userDegree("本科")
                .excludeKeywords(List.of("电销", "出差"))
                .expectedSalaryMinK(10)
                .expectedSalaryMaxK(20)
                .hardFloorSalaryK(8)
                .homeCity("南宁")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        LocalDateTime now = LocalDateTime.of(2026, 11, 25, 20, 0);
        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(303L);
        job.setEncryptId("enc303");
        job.setCompanyName("某某数科");
        job.setJobName("AI算法研发工程师");
        job.setSalary("12-18K");
        job.setDegree("硕士"); // 高于本人本科 -> 应扣分并标学历门槛风险
        job.setExperience("3-5年");
        job.setLocation("南宁");
        job.setHrActiveStatus("刚刚活跃");
        job.setHrStatusObservedAt(now);
        job.setFirstSeenAt(now.minusDays(2));
        job.setLastSeenAt(now);
        job.setJobDescription("负责Python大模型训练与优化，需要频繁出差支持客户现场落地，双休五险一金。");

        JobEvaluationEntity eval = svc.evaluateSingleBossJob(job, profile, Set.of(), Set.of(), Set.of(), null, now);
        Map<String, DimensionScore> dims = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
        List<String> topReasons = PreScreenScoringService.parseStringList(eval.getRecommendReasonsJson());

        assertTrue(dims.get(ScoringModels.DIM_ROLE_SKILL_FIT).getReason().contains("学历门槛高于本人"));
        assertTrue(topReasons.stream().anyMatch(r -> r.contains("学历门槛风险")));
        assertEquals(18.0, eval.getRiskPenalty(), "商业平台差1档学历(-10)与1个排雷词出差(-8)应合计计入18分独立扣分");
        assertTrue(Set.of("B", "C", "D").contains(eval.getGrade()), "学历不达标在商业平台最高封顶 B 级，实际=" + eval.getGrade());
        assertTrue(topReasons.stream().anyMatch(r -> r.contains("命中排雷词(出差)")));

        // 验证投递响应热度判定（HOT / COLD）
        assertEquals("HOT", BossRecommendationService.evaluateResponseHeat(job, 3L, now).code());
        BossJobDataEntity coldJob = new BossJobDataEntity();
        coldJob.setHrActiveStatus("2月前活跃");
        assertEquals("COLD", BossRecommendationService.evaluateResponseHeat(coldJob, 35L, now).code());
    }

    @Test
    void tieredDegreePenaltyAndGradeCapAcrossCommercialAndSoePlatforms() {
        PreScreenScoringService svc = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .targetRoles(List.of("运营", "研发"))
                .coreSkills(List.of("数据分析", "Python"))
                .userDegree("本科")
                .expectedSalaryMinK(10)
                .expectedSalaryMaxK(15)
                .hardFloorSalaryK(6)
                .homeCity("南宁")
                .preferredDistricts(List.of("良庆区"))
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();
        LocalDateTime now = LocalDateTime.of(2026, 12, 7, 20, 0);

        // 构造一个其他维度几乎满分的优质央企岗位，验证学历硬门槛能有效拉低分数并封顶
        java.util.function.BiFunction<String, String, BossJobDataEntity> buildJob = (title, deg) -> {
            BossJobDataEntity j = new BossJobDataEntity();
            j.setId(901L);
            j.setEncryptId("soe-deg-1");
            j.setCompanyName("中国—东盟信息港股份有限公司");
            j.setJobName(title);
            j.setSalary("10-15K·13薪");
            j.setDegree(deg);
            j.setExperience("应届生");
            j.setLocation("南宁·良庆区");
            j.setCompanyScale("1000-9999人");
            j.setFinancingStage("央企");
            j.setJobDescription("负责数据分析、Python自动化与运营增长策略落地，五险一金、双休、年终奖、餐补齐全。");
            j.setFirstSeenAt(now.minusDays(1));
            j.setLastSeenAt(now);
            return j;
        };

        // 1. 央国企跨 1 档（本科遇硕士）：-18 分 + 封顶 C 级
        JobEvaluationEntity soeMaster = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_SOE, buildJob.apply("营销主办", "硕士"),
                profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        assertEquals(18.0, soeMaster.getRiskPenalty());
        assertTrue(Set.of("C", "D").contains(soeMaster.getGrade()), "央国企差1档学历必须封顶C级，实际=" + soeMaster.getGrade());

        // 2. 央国企跨 2 档（本科遇博士后，甚至 degree 留空由标题推断为博士）：-24 分 + 封顶 C 级
        JobEvaluationEntity soePostdoc = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_SOE, buildJob.apply("2027届博士后（可全职入站）", ""),
                profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        assertEquals(24.0, soePostdoc.getRiskPenalty());
        assertTrue(Set.of("C", "D").contains(soePostdoc.getGrade()), "跨2档博士后必须封顶C级，实际=" + soePostdoc.getGrade());
        assertTrue(soePostdoc.getTotalScore() < soeMaster.getTotalScore(), "差2档博士扣分应重于差1档硕士");

        // 3. 0ms 权重重算仍必须维持 C 级封顶，绝不反弹回 A/S
        var reweighted = PreScreenScoringService.reweightEvaluation(
                soeMaster, PreScreenScoringService.parseDimensions(soeMaster.getDimensionScoresJson()), profile);
        assertTrue(Set.of("C", "D").contains(reweighted.getGrade()), "0ms权重重算必须保持学历封顶");

        // 4. 商业平台跨 1 档（本科遇硕士）：-10 分 + 封顶 B 级（绝不进 S/A）
        JobEvaluationEntity bossMaster = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_BOSS, buildJob.apply("运营专家", "硕士"),
                profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        assertEquals(10.0, bossMaster.getRiskPenalty());
        assertTrue(Set.of("B", "C", "D").contains(bossMaster.getGrade()), "商业平台差1档最高封顶B级，实际=" + bossMaster.getGrade());

        // 5. 商业平台跨 2 档（本科遇博士）：-24 分 + 封顶 C 级
        JobEvaluationEntity bossPhd = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_BOSS, buildJob.apply("算法专家", "博士"),
                profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        assertEquals(24.0, bossPhd.getRiskPenalty());
        assertTrue(Set.of("C", "D").contains(bossPhd.getGrade()), "商业平台差2档必须封顶C级，实际=" + bossPhd.getGrade());

        // 6. 开启「严格按学历红线拦截」后：直接触发硬红线判 D 级
        profile.getHardVetoRules().setVetoDegreeMismatch(true);
        JobEvaluationEntity vetoed = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_SOE, buildJob.apply("营销主办", "硕士"),
                profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        assertEquals(1, vetoed.getVetoTriggered());
        assertEquals("D", vetoed.getGrade());
        assertTrue(vetoed.getVetoReasonsJson().contains("学历不达标"));
    }

    @Test
    void legacyDbColumnOrderAndReloadPreserveAllObservationColumns() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("legacy_reload_test.db"));
        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();

        // 刻意使用旧列顺序（company_name 在 encrypt_id 前面），验证不再触发毁灭性重建删列
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        company_name TEXT,
                        job_name TEXT,
                        encrypt_id TEXT,
                        encrypt_user_id TEXT,
                        salary TEXT,
                        delivery_status TEXT,
                        recruitment_status TEXT,
                        hr_active_status TEXT,
                        last_detail_fetched_at TEXT,
                        observation_status TEXT NOT NULL DEFAULT 'ACTIVE',
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
            st.execute("""
                    INSERT INTO boss_data (company_name, job_name, encrypt_id, encrypt_user_id, salary, delivery_status, recruitment_status,
                                           hr_active_status, last_detail_fetched_at, created_at, updated_at)
                    VALUES ('老库科技', 'AI架构师', 'legacy_e1', 'legacy_u1', '30-45K', '未投递', '招聘中',
                            '5月内活跃', '2026-11-11T09:00:00', '2026-11-10T09:00:00', '2026-11-10T09:00:00')
                    """);
            st.execute("""
                    INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, recruitment_status, observation_status)
                    VALUES (2, 'legacy_closed', 'legacy_u2', '招聘中', 'CLOSED_CONFIRMED')
                    """);
            st.execute("""
                    INSERT INTO job_change_log (platform, source_row_id, job_key, field_name, change_type, new_value, detected_at)
                    VALUES ('boss', 2, 'legacy_closed:legacy_u2', 'recruitment_status', 'CLOSED', '已停招（手动归档）', '2026-11-12T09:00:00')
                    """);
        }

        BossService bossService = new BossService(null, null, null, null, null, ds);
        LocalDateTime seenAt = LocalDateTime.of(2026, 11, 25, 12, 0);

        // 首扫入口独立补列，并迁移已有详情时间和历史归档。
        bossService.ensureBossDataColumnOrder();
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(
                "SELECT hr_status_observed_at, user_archived, observation_status FROM boss_data ORDER BY id")) {
            assertTrue(rs.next());
            assertEquals("2026-11-11T09:00:00", rs.getString("hr_status_observed_at"));
            assertEquals(0, rs.getInt("user_archived"));
            assertTrue(rs.next());
            assertEquals(1, rs.getInt("user_archived"));
            assertEquals(BossService.OBS_ACTIVE, rs.getString("observation_status"));
        }
        initializer.ensureSchema();
        assertEquals(1, bossService.recordBossJobObservation("legacy_e1", "legacy_u1", "刚刚活跃", "招聘中", "30-45K", "[\"双休\"]", seenAt));

        // 再次迁移并手动刷新后，观测列和值仍然保留。
        Map<String, Object> reloadResp = bossService.reloadBossData();
        assertEquals(true, reloadResp.get("success"));

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery(
                    "SELECT first_seen_at, last_seen_at, seen_count, observation_status, job_labels, user_ignored FROM boss_data WHERE encrypt_id='legacy_e1'")) {
                assertTrue(rs.next());
                assertEquals("2026-11-10T09:00:00", rs.getString("first_seen_at"));
                assertEquals(seenAt.toString(), rs.getString("last_seen_at"));
                assertEquals(2, rs.getInt("seen_count"));
                assertEquals(BossService.OBS_ACTIVE, rs.getString("observation_status"));
                assertEquals("[\"双休\"]", rs.getString("job_labels"));
                assertEquals(0, rs.getInt("user_ignored"));
            }
        }
    }

    @Test
    void closedJobNeverResurrectsWindowAdjustmentIsBidirectionalAndNoCrossWrite() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("obs_lifecycle_test.db"));

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            st.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT,
                        encrypt_user_id TEXT,
                        company_name TEXT,
                        job_name TEXT,
                        salary TEXT,
                        delivery_status TEXT,
                        recruitment_status TEXT,
                        hr_active_status TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
        }
        new ScoringSchemaInitializer(ds).ensureSchema();

        LocalDateTime tenDaysAgo = LocalDateTime.of(2026, 11, 15, 10, 0);
        LocalDateTime now = LocalDateTime.of(2026, 11, 25, 18, 0);

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            // 1. 已确认关闭岗位
            st.execute("INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary, delivery_status, recruitment_status, first_seen_at, last_seen_at, seen_count, observation_status, user_ignored, created_at, updated_at) " +
                    "VALUES (1, 'closed_e', 'closed_u', '关停公司', '后端', '20-30K', '未投递', '职位已关闭', '" + tenDaysAgo + "', '" + tenDaysAgo + "', 1, 'CLOSED_CONFIRMED', 0, '" + tenDaysAgo + "', '" + tenDaysAgo + "')");
            // 2. 10 天前扫过的在招岗位
            st.execute("INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary, delivery_status, recruitment_status, first_seen_at, last_seen_at, seen_count, observation_status, user_ignored, created_at, updated_at) " +
                    "VALUES (2, 'win_e', 'win_u', '窗口公司', '前端', '20-30K', '未投递', '招聘中', '" + tenDaysAgo + "', '" + tenDaysAgo + "', 1, 'ACTIVE', 0, '" + tenDaysAgo + "', '" + tenDaysAgo + "')");
            // 3. 同 encrypt_id 两个不同招聘者（防串写测试）
            st.execute("INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary, delivery_status, recruitment_status, first_seen_at, last_seen_at, seen_count, observation_status, user_ignored, created_at, updated_at) " +
                    "VALUES (3, 'dup_e', 'hr_a', '双HR公司', 'Java', '20-30K', '未投递', '招聘中', '" + tenDaysAgo + "', '" + tenDaysAgo + "', 1, 'ACTIVE', 0, '" + tenDaysAgo + "', '" + tenDaysAgo + "')");
            st.execute("INSERT INTO boss_data (id, encrypt_id, encrypt_user_id, company_name, job_name, salary, delivery_status, recruitment_status, first_seen_at, last_seen_at, seen_count, observation_status, user_ignored, created_at, updated_at) " +
                    "VALUES (4, 'dup_e', 'hr_b', '双HR公司', 'Java', '25-35K', '未投递', '招聘中', '" + tenDaysAgo + "', '" + tenDaysAgo + "', 1, 'ACTIVE', 0, '" + tenDaysAgo + "', '" + tenDaysAgo + "')");
        }

        BossService bossService = new BossService(null, null, null, null, null, ds);

        // A. 关闭岗位再次扫描但招聘状态为空 -> 绝不洗白成 ACTIVE
        bossService.recordBossJobObservation("closed_e", "closed_u", "今日活跃", "", "20-30K", null, now);
        // B. 关闭岗位执行「忽略 -> 恢复」 -> 仍保持 CLOSED_CONFIRMED，不能回到推荐
        assertTrue(bossService.updateObservationStatus(1L, BossService.OBS_IGNORED));
        assertTrue(bossService.updateObservationStatus(1L, BossService.OBS_ACTIVE));

        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT observation_status, user_ignored FROM boss_data WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals(BossService.OBS_CLOSED_CONFIRMED, rs.getString(1), "关闭岗位不能因空状态或忽略后恢复而复活");
                assertEquals(0, rs.getInt(2));
            }
        }

        // C. 窗口从 7 天调长到 14 天 -> 10 天前的岗位先变 UNSEEN_RECENTLY，再自动纠正回 ACTIVE
        bossService.refreshObservationStaleness(7, now);
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT observation_status FROM boss_data WHERE id = 2")) {
                assertTrue(rs.next());
                assertEquals(BossService.OBS_UNSEEN_RECENTLY, rs.getString(1));
            }
        }
        bossService.refreshObservationStaleness(14, now);
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT observation_status FROM boss_data WHERE id = 2")) {
                assertTrue(rs.next());
                assertEquals(BossService.OBS_ACTIVE, rs.getString(1), "调长观测窗口后旧未见岗位应自动回正为 ACTIVE");
            }
        }

        // D. 同 encrypt_id 多招聘者时，缺 encrypt_user_id 或未知 userId 绝不串写
        assertEquals(0, bossService.recordBossJobObservation("dup_e", "", "刚刚活跃", "招聘中", "99-100K", null, now));
        assertEquals(0, bossService.recordBossJobObservation("dup_e", "hr_unknown", "刚刚活跃", "招聘中", "99-100K", null, now));
        assertEquals(1, bossService.recordBossJobObservation("dup_e", "hr_a", "刚刚活跃", "招聘中", "22-32K", null, now));
        try (Connection conn = ds.getConnection(); Statement st = conn.createStatement()) {
            try (ResultSet rs = st.executeQuery("SELECT salary, seen_count FROM boss_data WHERE id = 4")) {
                assertTrue(rs.next());
                assertEquals("25-35K", rs.getString(1), "hr_b 的薪资不应被串写");
                assertEquals(1, rs.getInt(2), "hr_b 的观测次数不应被串写");
            }
        }
    }

    @Test
    void roundingMustNotReactivateAZeroStarAxis() {
        var stars = ScoringModels.orderedStars(1, 0, 0, 0, 0, 0, 0, 1, 1, 0);
        var weights = ScoringModels.starsToWeights(stars);
        // 公司稳定性、项目资金暂无证据。行业前景虽然有分，但用户给了 0 星。
        var dims = Map.of(
                ScoringModels.DIM_ROLE_SKILL_FIT, DimensionScore.builder().status(ScoringModels.STATUS_SCORED)
                        .score(90.0).build(),
                ScoringModels.DIM_INDUSTRY_OUTLOOK, DimensionScore.builder().status(ScoringModels.STATUS_SCORED)
                        .score(15.0).build());

        var result = ScoringAggregator.aggregate(dims, weights, 0.0, false, List.of(), ScoringModels.STAGE_AI_DEEP);

        assertEquals(90.0, result.getTotalScore());
        assertNull(result.getObjectiveScore());
        assertEquals(0.0, weights.get(ScoringModels.DIM_INDUSTRY_OUTLOOK));
    }

    @Test
    void normalizedWeightsPreserveZeroesAndTotalForRepeatingFractions() {
        for (int count : List.of(3, 6)) {
            Map<String, Integer> stars = new LinkedHashMap<>();
            Map<String, Double> raw = new LinkedHashMap<>();
            for (String key : ScoringModels.ALL_DIMENSION_KEYS.subList(0, count)) {
                stars.put(key, 1);
                raw.put(key, 1.0);
            }
            var weights = ScoringModels.starsToWeights(stars);
            assertEquals(100.0, weights.values().stream().mapToDouble(Double::doubleValue).sum(), 1e-9);
            assertEquals(weights, ScoringAggregator.normalizeWeights(raw));
            assertEquals(weights, ScoringAggregator.normalizeWeights(weights));
            for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
                assertEquals(stars.containsKey(key), weights.get(key) > 0.0, key);
            }
        }
    }

    @Test
    void axisNormalizedAggregationPreservesSubjectiveObjectiveRatioAndRejectsZeroStarPromotion() {
        // 主观总权 60%，客观总权 40%（但客观仅有 1 维有分=0，其余 3 维 UNKNOWN）
        Map<String, Double> weights6040 = ScoringModels.orderedWeights(
                20, 10, 10, 10, 10, // subjective = 60
                10, 10, 10, 10      // objective = 40
        );
        Map<String, DimensionScore> dims = new LinkedHashMap<>();
        for (String k : ScoringModels.SUBJECTIVE_KEYS) {
            dims.put(k, DimensionScore.builder().key(k).axis(ScoringModels.AXIS_SUBJECTIVE)
                    .status(ScoringModels.STATUS_SCORED).score(90.0).confidence("HIGH").build());
        }
        dims.put(ScoringModels.DIM_ROLE_CORENESS, DimensionScore.builder()
                .key(ScoringModels.DIM_ROLE_CORENESS).axis(ScoringModels.AXIS_OBJECTIVE)
                .status(ScoringModels.STATUS_SCORED).score(0.0).confidence("MEDIUM").build());
        for (String k : List.of(ScoringModels.DIM_COMPANY_STABILITY, ScoringModels.DIM_PROJECT_FUNDING, ScoringModels.DIM_INDUSTRY_OUTLOOK)) {
            dims.put(k, DimensionScore.builder().key(k).axis(ScoringModels.AXIS_OBJECTIVE)
                    .status(ScoringModels.STATUS_UNKNOWN).score(null).confidence("UNKNOWN").build());
        }

        ScoreAggregationResult res = ScoringAggregator.aggregate(dims, weights6040, 0.0, false, List.of(), ScoringModels.STAGE_PRE_SCREEN);
        assertEquals(90.0, res.getSubjectiveScore());
        assertEquals(0.0, res.getObjectiveScore());
        assertEquals(54.0, res.getTotalScore(), "两轴均有证据时必须在各自轴内归一化再按 60:40 合成，应得 54.0");
        assertEquals("C", res.getGrade());

        // 0 星边界：仅给尚未有分的 UNKNOWN 维度打星，所有已评分维度权重为 0 -> 绝不能拉 0 星维度算出 S
        Map<String, Double> onlyUnknownWeighted = ScoringModels.orderedWeights(0, 0, 0, 0, 0, 0, 0, 50, 50);
        Map<String, DimensionScore> highScoredZeroWeight = new LinkedHashMap<>();
        for (String k : ScoringModels.SUBJECTIVE_KEYS) {
            highScoredZeroWeight.put(k, DimensionScore.builder().key(k).axis(ScoringModels.AXIS_SUBJECTIVE)
                    .status(ScoringModels.STATUS_SCORED).score(95.0).confidence("HIGH").build());
        }
        for (String k : ScoringModels.OBJECTIVE_KEYS) {
            highScoredZeroWeight.put(k, DimensionScore.builder().key(k).axis(ScoringModels.AXIS_OBJECTIVE)
                    .status(ScoringModels.STATUS_UNKNOWN).score(null).confidence("UNKNOWN").build());
        }
        ScoreAggregationResult zeroRes = ScoringAggregator.aggregate(highScoredZeroWeight, onlyUnknownWeighted, 0.0, false, List.of(), ScoringModels.STAGE_PRE_SCREEN);
        assertEquals(0.0, zeroRes.getTotalScore());
        assertEquals("C", zeroRes.getGrade());
        assertEquals("证据待补齐", zeroRes.getQuadrantLabel());
        assertEquals("LOW", zeroRes.getOverallConfidence());
    }

    @Test
    void negationWordBoundaryOnsiteLocationPeerStatsAndResumeSanitizerWorkCorrectly() {
        PreScreenScoringService svc = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .targetRoles(List.of("AI"))
                .targetLevels(List.of("SENIOR"))
                .coreSkills(List.of("Java", "AI"))
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(35)
                .hardFloorSalaryK(15)
                .homeCity("南宁")
                .remotePreference("ONSITE_ONLY")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        // 1. 否定句不误杀（非外包、无需驻场、无单休） + Java 不误命中 JavaScript + AI 不误命中 email/detail/maintain + ONSITE_ONLY 跨城混合不拿高分
        BossJobDataEntity negatedJob = new BossJobDataEntity();
        negatedJob.setId(501L);
        negatedJob.setEncryptId("neg501");
        negatedJob.setCompanyName("某自研科技");
        negatedJob.setJobName("前端开发工程师");
        negatedJob.setSalary("22-30K");
        negatedJob.setLocation("北京");
        negatedJob.setExperience("5-10年");
        negatedJob.setJobDescription("自研产品团队，非外包，无需驻场，无单休。负责 JavaScript 与 TypeScript 前端页面开发，send email detail to maintain system，支持混合办公/远程办公。");

        JobEvaluationEntity eval = svc.evaluateSingleBossJob(negatedJob, profile, Set.of(), Set.of(), Set.of(), null, LocalDateTime.now());
        assertEquals(0, eval.getVetoTriggered(), "“非外包/无需驻场/无单休”不应触发硬红线误杀");
        Map<String, DimensionScore> dims = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
        assertTrue(dims.get(ScoringModels.DIM_ROLE_SKILL_FIT).getReason().contains("未命中设定核心技能"),
                "Java 不应误命中 JavaScript，AI 不应误命中 email/detail/maintain");
        assertTrue(dims.get(ScoringModels.DIM_LOCATION_FIT).getScore() <= 30.0,
                "ONSITE_ONLY 偏好下，跨城混合/远程办公不应拿到跨城加分");

        // 2. 真实外包/驻场仍准确触发红线
        assertTrue(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "开发", "该项目需要驻场客户银行开发"));
        assertFalse(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "开发", "公司自研，非外包，不驻场，绝非劳务派遣"));

        // 3. 同社薪资分位：2 个同薪岗不给虚假前 30%，3 个有差异样本才区分高低位
        PreScreenScoringService.CompanyPeerStats tiedTwo = new PreScreenScoringService.CompanyPeerStats(2, List.of(15.0, 15.0));
        assertNull(tiedTwo.salaryPercentile(15.0));
        PreScreenScoringService.CompanyPeerStats tiedThree = new PreScreenScoringService.CompanyPeerStats(3, List.of(15.0, 15.0, 15.0));
        assertNull(tiedThree.salaryPercentile(15.0));
        PreScreenScoringService.CompanyPeerStats spreadThree = new PreScreenScoringService.CompanyPeerStats(3, List.of(15.0, 20.0, 30.0));
        assertTrue(spreadThree.salaryPercentile(30.0) >= 0.7);
        assertTrue(spreadThree.salaryPercentile(15.0) <= 0.25);

        // 4. 简历外发脱敏
        String raw = "8年Java/AI架构经验，手机 13812345678，邮箱 dev.user@example.com，身份证 45010219950101123X，欢迎联系。";
        String sanitized = ResumeSanitizer.sanitize(raw);
        assertFalse(sanitized.contains("13812345678"));
        assertFalse(sanitized.contains("dev.user@example.com"));
        assertFalse(sanitized.contains("45010219950101123X"));
        assertTrue(sanitized.contains("Java/AI架构经验"));
    }

    @Test
    void aiScoreSortCountsOnlyGradesThatCanAppearInTheList() {
        var boss = mock(BossService.class);
        var profiles = mock(PreferenceProfileService.class);
        var mapper = mock(JobEvaluationMapper.class);
        when(profiles.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .profileInputHash("profile").hardVetoRules(new HardVetoRules()).build());
        List<BossJobDataEntity> jobs = new ArrayList<>();
        List<JobEvaluationEntity> rules = new ArrayList<>();
        for (long id : List.of(1L, 2L)) {
            var job = new BossJobDataEntity();
            job.setId(id);
            job.setEncryptId("grade-" + id);
            job.setJobName("工程师");
            job.setCompanyName("测试公司" + id);
            job.setObservationStatus(BossService.OBS_ACTIVE);
            jobs.add(job);
            var rule = new JobEvaluationEntity();
            rule.setJobKey(BossService.buildBossJobKey(job));
            rule.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
            rule.setPromptVersion(PreScreenScoringService.PRE_SCREEN_VERSION);
            rule.setProfileInputHash("profile");
            rule.setGrade("S");
            rule.setTotalScore(90.0);
            rules.add(rule);
        }
        var ai = new JobEvaluationEntity();
        ai.setJobKey(rules.getFirst().getJobKey());
        ai.setEvalStage(ScoringModels.STAGE_AI_DEEP);
        ai.setTotalScore(80.0);
        ai.setGrade("A");
        when(boss.listAllBossJobs()).thenReturn(jobs);
        when(mapper.selectList(any())).thenAnswer(inv -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> query = inv.getArgument(0);
            query.getSqlSegment();
            return query.getParamNameValuePairs().containsValue(ScoringModels.STAGE_AI_DEEP) ? List.of(ai) : rules;
        });
        var service = new BossRecommendationService(boss, profiles, mock(PreScreenScoringService.class), mapper);

        var all = service.listRecommendations(null, null, null, null, null, null, null, false,
                null, "DEFAULT", false, "score", 1, 10);
        assertEquals(2, all.getTotal());
        assertEquals(1L, all.getGradeCounts().get("S"));
        assertEquals(1L, all.getGradeCounts().get("A"));

        var deep = service.listRecommendations(null, null, null, null, null, null, null, false,
                null, "DEFAULT", false, "ai_score", 1, 10);
        assertEquals(1, deep.getTotal());
        assertEquals(1L, deep.getGradeCounts().get("A"));
        assertEquals(0L, deep.getGradeCounts().get("S"));
        var filtered = service.listRecommendations(null, null, null, null, null, null, null, false,
                List.of("S"), "DEFAULT", false, "ai_score", 1, 10);
        assertEquals(0, filtered.getTotal());
        assertEquals(deep.getGradeCounts(), filtered.getGradeCounts());
    }

    @Test
    void liveBlacklistGuardBlocksHiddenVetoedJobsAndClampsOutOfRangePage() {
        BossService mockBossService = mock(BossService.class);
        PreferenceProfileService mockProfileService = mock(PreferenceProfileService.class);
        PreScreenScoringService mockScoringService = mock(PreScreenScoringService.class);
        JobEvaluationMapper mockEvalMapper = mock(JobEvaluationMapper.class);

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .profileInputHash("hash-v1")
                .unseenWarnDays(7)
                .unseenDemoteDays(14)
                .hardVetoRules(new HardVetoRules())
                .build();

        BossJobDataEntity job1 = new BossJobDataEntity();
        job1.setId(1L);
        job1.setEncryptId("e1");
        job1.setEncryptUserId("u1");
        job1.setCompanyName("黑心外包公司");
        job1.setJobName("AI工程师");
        job1.setSalary("20-30K");
        job1.setObservationStatus(BossService.OBS_ACTIVE);

        BossJobDataEntity job2 = new BossJobDataEntity();
        job2.setId(2L);
        job2.setEncryptId("e2");
        job2.setEncryptUserId("u2");
        job2.setCompanyName("靠谱自研公司");
        job2.setJobName("AI工程师");
        job2.setSalary("20-30K");
        job2.setObservationStatus(BossService.OBS_ACTIVE);

        // 模拟两份旧 PRE_SCREEN 快照都尚未命中黑名单，且规则版本已是最新 pre-v2.1
        JobEvaluationEntity eval1 = new JobEvaluationEntity();
        eval1.setJobKey("e1:u1");
        eval1.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        eval1.setTotalScore(88.0);
        eval1.setGrade("S");
        eval1.setVetoTriggered(0);
        eval1.setProfileInputHash("hash-v1");
        eval1.setPromptVersion(PreScreenScoringService.PRE_SCREEN_VERSION);

        JobEvaluationEntity eval2 = new JobEvaluationEntity();
        eval2.setJobKey("e2:u2");
        eval2.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        eval2.setTotalScore(80.0);
        eval2.setGrade("A");
        eval2.setVetoTriggered(0);
        eval2.setProfileInputHash("hash-v1");
        eval2.setPromptVersion(PreScreenScoringService.PRE_SCREEN_VERSION);

        when(mockProfileService.getOrCreateActiveProfile()).thenReturn(profile);
        when(mockBossService.listAllBossJobs()).thenReturn(List.of(job1, job2));
        when(mockBossService.getBlackCompanies()).thenReturn(Set.of("黑心外包公司"));
        when(mockBossService.getBlackJobs()).thenReturn(Set.of());
        when(mockBossService.getBlackRecruiters()).thenReturn(Set.of());
        when(mockScoringService.isRescoringInProgress()).thenReturn(false);
        when(mockEvalMapper.selectList(any())).thenReturn(List.of(eval1, eval2), Collections.emptyList());

        BossRecommendationService recService = new BossRecommendationService(
                mockBossService, mockProfileService, mockScoringService, mockEvalMapper
        );

        // 1. hideVetoed=true 且请求越界第 5 页 -> 实时黑名单立刻拦截 job1，且自动夹回第 1 页返回 job2
        RecommendationPagedResult res = recService.listRecommendations(
                null, null, null, null, null, null, null, false,
                null, "DEFAULT", true, "score", 5, 20
        );
        assertEquals(1, res.getTotal());
        assertEquals(1, res.getPage(), "越界页码应自动夹回有效末页");
        assertEquals(1, res.getItems().size());
        assertEquals("靠谱自研公司", res.getItems().get(0).getCompanyName());
    }

    @Test
    void upgradeFromLegacyPreScreenVersionAutoRescoresWithoutMixingVersions() throws Exception {
        BossService mockBossService = mock(BossService.class);
        PreferenceProfileService mockProfileService = mock(PreferenceProfileService.class);

        Map<String, JobEvaluationEntity> store = new ConcurrentHashMap<>();
        AtomicLong idGen = new AtomicLong(10);
        JobEvaluationMapper inMemoryMapper = createInMemoryEvaluationMapper(store, idGen);

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .profileInputHash("hash-upgrade-v1")
                .targetRoles(List.of("AI"))
                .targetLevels(List.of("SENIOR"))
                .coreSkills(List.of("Java", "AI"))
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(35)
                .hardFloorSalaryK(15)
                .homeCity("南宁")
                .unseenWarnDays(7)
                .unseenDemoteDays(14)
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        BossJobDataEntity oldScoredJob = new BossJobDataEntity();
        oldScoredJob.setId(1L);
        oldScoredJob.setEncryptId("old_e1");
        oldScoredJob.setEncryptUserId("u1");
        oldScoredJob.setCompanyName("自研公司A");
        oldScoredJob.setJobName("AI工程师");
        oldScoredJob.setSalary("22-30K");
        oldScoredJob.setLocation("南宁");
        oldScoredJob.setJobDescription("负责Java和AI应用研发，非外包，双休五险一金。");
        oldScoredJob.setObservationStatus(BossService.OBS_ACTIVE);

        BossJobDataEntity brandNewJob = new BossJobDataEntity();
        brandNewJob.setId(2L);
        brandNewJob.setEncryptId("new_e2");
        brandNewJob.setEncryptUserId("u2");
        brandNewJob.setCompanyName("自研公司B");
        brandNewJob.setJobName("AI研发工程师");
        brandNewJob.setSalary("24-32K");
        brandNewJob.setLocation("南宁");
        brandNewJob.setJobDescription("负责AI大模型应用与Java服务开发，双休。");
        brandNewJob.setObservationStatus(BossService.OBS_ACTIVE);

        // 旧库中仅 old_e1 有旧规则版本 pre-v2.0 的评分，new_e2 尚未评分
        JobEvaluationEntity legacyEval = new JobEvaluationEntity();
        legacyEval.setId(1L);
        legacyEval.setPlatform(ScoringModels.PLATFORM_BOSS);
        legacyEval.setJobKey("old_e1:u1");
        legacyEval.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        legacyEval.setTotalScore(50.0);
        legacyEval.setGrade("C");
        legacyEval.setVetoTriggered(0);
        legacyEval.setProfileInputHash("hash-upgrade-v1");
        legacyEval.setPromptVersion("pre-v2.0"); // 旧版本算法
        store.put("old_e1:u1", legacyEval);

        when(mockProfileService.getOrCreateActiveProfile()).thenReturn(profile);
        when(mockBossService.listAllBossJobs()).thenReturn(List.of(oldScoredJob, brandNewJob));
        when(mockBossService.getBlackCompanies()).thenReturn(Set.of());
        when(mockBossService.getBlackJobs()).thenReturn(Set.of());
        when(mockBossService.getBlackRecruiters()).thenReturn(Set.of());

        PreScreenScoringService scoringService = new PreScreenScoringService(mockBossService, inMemoryMapper);
        BossRecommendationService recService = new BossRecommendationService(
                mockBossService, mockProfileService, scoringService, inMemoryMapper
        );

        RecommendationPagedResult res = recService.listRecommendations(
                null, null, null, null, null, null, null, false,
                null, "DEFAULT", false, "score", 1, 20
        );

        assertEquals(2, res.getTotal());
        assertEquals(0L, res.getPendingScoreCount(), "升级自动补齐后待更新计数必须归零");
        assertEquals(PreScreenScoringService.PRE_SCREEN_VERSION, store.get("old_e1:u1").getPromptVersion(),
                "旧库已有评分记录必须一起升级到最新规则版本，绝不能与新岗位混用 pre-v2.0 与 pre-v2.1");
        assertEquals(PreScreenScoringService.PRE_SCREEN_VERSION, store.get("new_e2:u2").getPromptVersion());
    }

    @Test
    void staleBackgroundRescoreOn2001JobsNeverOverwritesNewerPreferenceRevision() {
        BossService mockBossService = mock(BossService.class);
        Map<String, JobEvaluationEntity> store = new ConcurrentHashMap<>();
        AtomicLong idGen = new AtomicLong(1);
        JobEvaluationMapper inMemoryMapper = createInMemoryEvaluationMapper(store, idGen);

        List<BossJobDataEntity> jobs = new ArrayList<>(2001);
        for (int i = 1; i <= 2001; i++) {
            BossJobDataEntity j = new BossJobDataEntity();
            j.setId((long) i);
            j.setEncryptId("e" + i);
            j.setEncryptUserId("u" + i);
            j.setCompanyName("公司" + (i % 50));
            j.setJobName("AI工程师" + i);
            j.setSalary("20-30K");
            j.setLocation("南宁");
            j.setJobDescription("负责Java与AI系统研发，双休五险一金。");
            j.setObservationStatus(BossService.OBS_ACTIVE);
            jobs.add(j);
        }

        when(mockBossService.listAllBossJobs()).thenReturn(jobs);
        when(mockBossService.getBlackCompanies()).thenReturn(Set.of());
        when(mockBossService.getBlackJobs()).thenReturn(Set.of());
        when(mockBossService.getBlackRecruiters()).thenReturn(Set.of());

        List<Runnable> queuedTasks = new ArrayList<>();
        PreScreenScoringService scoringService = new PreScreenScoringService(mockBossService, inMemoryMapper);
        SQLiteDataSource dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("background-rescore-cache.db"));
        ReflectionTestUtils.setField(scoringService, "transactionManager", new DataSourceTransactionManager(dataSource));
        OverviewService overview = new OverviewService(null, null, null, null, null, null, null, dataSource, null);
        scoringService.setRescoreExecutorForTesting(new AbstractExecutorService() {
            @Override public void execute(Runnable command) { queuedTasks.add(command); }
            @Override public void shutdown() {}
            @Override public List<Runnable> shutdownNow() { return List.of(); }
            @Override public boolean isShutdown() { return false; }
            @Override public boolean isTerminated() { return false; }
            @Override public boolean awaitTermination(long timeout, TimeUnit unit) { return true; }
        });

        PreferenceProfileDto profileV1 = PreferenceProfileDto.builder()
                .profileInputHash("hash-v1-old")
                .scoringRevision(1L)
                .targetRoles(List.of("Java"))
                .coreSkills(List.of("Java"))
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(25)
                .hardFloorSalaryK(10)
                .homeCity("南宁")
                .weights(ScoringModels.defaultPresets().get(1).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        PreferenceProfileDto profileV2 = PreferenceProfileDto.builder()
                .profileInputHash("hash-v2-latest")
                .scoringRevision(2L)
                .targetRoles(List.of("AI"))
                .coreSkills(List.of("AI"))
                .expectedSalaryMinK(20)
                .expectedSalaryMaxK(35)
                .hardFloorSalaryK(15)
                .homeCity("南宁")
                .weights(ScoringModels.defaultPresets().get(2).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        // 连续两次保存触发 2001 条后台任务
        PreScreenScoringService.RescoreSummary s1 = scoringService.rescoreBossJobsConsistent(profileV1);
        PreScreenScoringService.RescoreSummary s2 = scoringService.rescoreBossJobsConsistent(profileV2);
        assertTrue(s1.asyncInProgress());
        assertTrue(s2.asyncInProgress());
        assertEquals(2, queuedTasks.size());
        Map<String, Object> cachedBeforeRescore = overview.getHomeOverview();
        assertSame(cachedBeforeRescore, overview.getHomeOverview());

        // 刻意让新任务（revision 2）先完成，旧任务（revision 1）最后执行 -> 验证旧任务直接丢弃，绝不覆盖新版本！
        queuedTasks.get(1).run();
        assertNotSame(cachedBeforeRescore, overview.getHomeOverview(),
                "后台重评分提交后应立即失效旧总览缓存");
        queuedTasks.get(0).run();

        assertFalse(scoringService.isRescoringInProgress());
        assertEquals(2001, store.size());
        for (JobEvaluationEntity eval : store.values()) {
            assertEquals("hash-v2-latest", eval.getProfileInputHash(), "旧任务绝不能把新偏好盖回旧偏好");
            assertEquals(PreScreenScoringService.PRE_SCREEN_VERSION, eval.getPromptVersion());
        }

        // A synchronous monitor/manual rebuild supersedes a pending older task.
        assertTrue(scoringService.rescoreBossJobsConsistent(profileV2).asyncInProgress());
        PreferenceProfileDto profileV3 = PreferenceProfileDto.builder()
                .profileInputHash("hash-v3")
                .scoringRevision(3L)
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();
        assertEquals(2001, scoringService.rescoreAllBossJobs(profileV3));
        assertFalse(scoringService.isRescoringInProgress());
        queuedTasks.get(2).run();
        assertTrue(store.values().stream().allMatch(eval -> Long.valueOf(3L).equals(eval.getScoringRevision())));
    }

    @Test
    void scanScoringDoesNotHoldTheWriterDuringComputation() throws Exception {
        var data = mock(BossService.class);
        var mapper = mock(JobEvaluationMapper.class);
        var scorer = spy(new PreScreenScoringService(data, mapper));
        var row = new BossJobDataEntity();
        row.setEncryptId("sample");
        row.setCompanyName("示例公司");
        row.setSalary("8-12K");
        when(data.listAllBossJobs()).thenReturn(List.of(row));
        var profile = PreferenceProfileDto.builder().weights(ScoringModels.defaultPresets().getFirst().getWeights())
                .hardVetoRules(new HardVetoRules()).build();
        var started = new java.util.concurrent.CountDownLatch(1);
        var release = new java.util.concurrent.CountDownLatch(1);
        doAnswer(call -> {
            started.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return call.callRealMethod();
        }).when(scorer).evaluateSingleJob(any(), any(), any(), any(BossService.BlacklistSnapshot.class),
                any(), any(), any());
        try (var executor = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var scoring = executor.submit(() -> scorer.rescoreAfterScan("boss", profile, null));
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                boolean free = ScoringWriteLock.LOCK.tryLock(200, TimeUnit.MILLISECONDS);
                if (free) ScoringWriteLock.LOCK.unlock();
                assertTrue(free, "评分计算期间其他写入应能拿到写锁");
            } finally {
                release.countDown();
            }
            assertEquals(1, scoring.get(3, TimeUnit.SECONDS));
        }
        verify(mapper).insert(any(JobEvaluationEntity.class));
    }

    @Test
    void scanRecomputesWhenOnlyTheJobContentBlacklistChangesBeforeCommit() {
        var data = mock(BossService.class);
        var mapper = mock(JobEvaluationMapper.class);
        var scorer = new PreScreenScoringService(data, mapper);
        var row = new BossJobDataEntity();
        row.setEncryptId("live-content");
        row.setJobDescription("入职前需参加招转培课程");
        when(data.listAllBossJobs()).thenReturn(List.of(row));
        when(data.getBlackJobContents()).thenReturn(Set.of(), Set.of("招转培"));
        var profile = PreferenceProfileDto.builder().weights(ScoringModels.defaultPresets().getFirst().getWeights())
                .hardVetoRules(new HardVetoRules()).build();
        assertEquals(1, scorer.rescoreAfterScan("boss", profile, 1L));
        var written = org.mockito.ArgumentCaptor.forClass(JobEvaluationEntity.class);
        verify(mapper).insert(written.capture());
        assertEquals(1, written.getValue().getVetoTriggered());
        assertTrue(written.getValue().getVetoReasonsJson().contains("招转培"));
    }

    @Test
    void scanRechecksAllCompanyRowsAndPreferenceRevisionBeforeWriting() {
        var data = mock(BossService.class);
        var mapper = mock(JobEvaluationMapper.class);
        var profiles = mock(UserPreferenceProfileMapper.class);
        var scorer = new PreScreenScoringService(data, mapper);
        ReflectionTestUtils.setField(scorer, "profileMapper", profiles);
        var profile = PreferenceProfileDto.builder().id(1L).scoringRevision(4L)
                .weights(ScoringModels.defaultPresets().getFirst().getWeights())
                .hardVetoRules(new HardVetoRules()).build();
        var current = new com.zeqi.application.scoring.entity.UserPreferenceProfileEntity();
        current.setScoringRevision(4L);
        var edited = new com.zeqi.application.scoring.entity.UserPreferenceProfileEntity();
        edited.setScoringRevision(5L);
        when(profiles.selectById(1L)).thenReturn(current);
        var first = new BossJobDataEntity();
        first.setEncryptId("first");
        first.setCompanyName("同一家公司");
        first.setSalary("10-13K");
        var peer = new BossJobDataEntity();
        peer.setEncryptId("peer");
        peer.setCompanyName(first.getCompanyName());
        peer.setSalary("16-20K");
        when(data.listAllBossJobs()).thenReturn(List.of(first), List.of(first, peer));
        assertEquals(2, scorer.rescoreAfterScan("boss", profile, 3L));
        var written = org.mockito.ArgumentCaptor.forClass(JobEvaluationEntity.class);
        verify(mapper, times(2)).insert(written.capture());
        var expected = written.getAllValues();
        assertTrue(expected.stream().allMatch(score -> score.getTrackId() == 3L));
        clearInvocations(mapper);
        assertEquals(2, scorer.rescoreAllJobs("boss", profile, 3L));
        var serial = org.mockito.ArgumentCaptor.forClass(JobEvaluationEntity.class);
        verify(mapper, times(2)).insert(serial.capture());
        for (int i = 0; i < expected.size(); i++) {
            var reference = serial.getAllValues().get(i);
            assertEquals(reference.getJobKey(), expected.get(i).getJobKey());
            assertEquals(reference.getTotalScore(), expected.get(i).getTotalScore());
            assertEquals(reference.getDimensionScoresJson(), expected.get(i).getDimensionScoresJson());
        }

        clearInvocations(mapper);
        when(profiles.selectById(1L)).thenReturn(current, edited);
        assertEquals(0, scorer.rescoreAfterScan("boss", profile, 3L));
        verifyNoInteractions(mapper);
    }

    @Test
    void sqliteBusySnapshotRetriesWholeTransactionAndSucceeds() {
        BossService mockBossService = mock(BossService.class);
        JobEvaluationMapper flakyMapper = mock(JobEvaluationMapper.class);

        BossJobDataEntity job = new BossJobDataEntity();
        job.setId(1L);
        job.setEncryptId("busy_e1");
        job.setEncryptUserId("u1");
        job.setCompanyName("测试公司");
        job.setJobName("AI工程师");
        job.setSalary("20-30K");
        job.setLocation("南宁");
        job.setJobDescription("负责AI系统研发，双休五险一金。");
        job.setObservationStatus(BossService.OBS_ACTIVE);

        when(mockBossService.listAllBossJobs()).thenReturn(List.of(job));
        when(mockBossService.getBlackCompanies()).thenReturn(Set.of());
        when(mockBossService.getBlackJobs()).thenReturn(Set.of());
        when(mockBossService.getBlackRecruiters()).thenReturn(Set.of());

        AtomicInteger attempts = new AtomicInteger(0);
        when(flakyMapper.selectList(any())).thenAnswer(inv -> {
            int n = attempts.incrementAndGet();
            if (n <= 2) {
                throw new RuntimeException("[SQLITE_BUSY_SNAPSHOT] The database file is locked");
            }
            return Collections.emptyList();
        });
        when(flakyMapper.insert(any(JobEvaluationEntity.class))).thenReturn(1);

        PreScreenScoringService scoringService = new PreScreenScoringService(mockBossService, flakyMapper);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .profileInputHash("hash-retry")
                .targetRoles(List.of("AI"))
                .coreSkills(List.of("AI"))
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        int count = scoringService.rescoreAllBossJobs(profile);
        assertEquals(1, count);
        assertEquals(3, attempts.get(), "前两次 SQLITE_BUSY_SNAPSHOT 应自动整笔重试并在第 3 次成功");
    }

    @Test
    void unknownCityPreservesBossConfigDirectOutsourceVsVendorManagementSanitizerAndUnblacklistWork() {
        // 1. 未知城市校验：字典查不到时（旧 getCodeByTypeAndName 返回 "0"，新 findOptionByTypeAndName 返回 null）不覆盖原 Boss 城市并返回提示
        BossService mockBossService = mock(BossService.class);
        UserPreferenceProfileMapper mockProfileMapper = mock(UserPreferenceProfileMapper.class);
        when(mockBossService.normalizeCityToName("火星市")).thenReturn("火星市");
        when(mockBossService.findOptionByTypeAndName("city", "火星市")).thenReturn(null);
        when(mockBossService.getOptionByTypeAndCode("city", "火星市")).thenReturn(null);
        when(mockBossService.getCodeByTypeAndName("city", "火星市")).thenReturn("0");
        when(mockBossService.getOptionsByType(anyString())).thenReturn(Collections.emptyList());
        when(mockBossService.toBracketListString(anyList())).thenAnswer(inv -> inv.getArgument(0).toString());

        BossConfigEntity capturedPatch = new BossConfigEntity();
        when(mockBossService.saveOrUpdateFirstSelective(any(BossConfigEntity.class))).thenAnswer(inv -> {
            BossConfigEntity patch = inv.getArgument(0);
            capturedPatch.setCityCode(patch.getCityCode());
            capturedPatch.setExperience(patch.getExperience());
            BossConfigEntity saved = new BossConfigEntity();
            saved.setCityCode(patch.getCityCode() != null ? patch.getCityCode() : "南宁");
            return saved;
        });

        com.zeqi.application.scoring.entity.UserPreferenceProfileEntity entity =
                new com.zeqi.application.scoring.entity.UserPreferenceProfileEntity();
        entity.setId(1L);
        entity.setIsActive(1);
        entity.setHomeCity("火星市");
        entity.setTargetRolesJson("[\"AI\"]");
        entity.setTargetLevel("[\"SENIOR\"]");
        entity.setPreferredExperiencesJson("[]");
        when(mockProfileMapper.selectOne(any())).thenReturn(entity);

        PreferenceProfileService profileService = new PreferenceProfileService(mockProfileMapper, null, mockBossService);
        Map<String, Object> applied = profileService.applyProfileToBossConfig();
        assertNull(capturedPatch.getCityCode(), "未知城市绝不能写入 patch 覆盖原 Boss 城市配置");
        assertEquals("南宁", applied.get("city"));
        assertTrue(applied.get("warnings") instanceof List<?> w && !w.isEmpty(), "未知城市应返回明确提示");
        assertEquals("[不限]", capturedPatch.getExperience(), "工作经验留空必须忠实下发「不限」");

        // 2. 外包红线精准度：不误杀甲方直招与外包供应商管理，真实外包/驻场岗位仍判红线
        assertFalse(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "AI工程师", "甲方直招，不要求驻场，双休"));
        assertFalse(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "技术经理", "甲方直招，负责管理外包供应商及交付质量"));
        assertFalse(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "研发工程师", "自研团队，负责对接外包团队进行接口联调"));
        assertTrue(PreScreenScoringService.hasPositiveOutsourceSignal("某人力外包科技", "Java开发", "公司核心项目"));
        assertTrue(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "驻场Java工程师", "负责系统开发"));
        assertTrue(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "Java开发", "本岗位为劳务派遣，需要长期驻场客户现场"));

        // 3. 常见格式电话/全角数字/括号区号在最终发送给外部 AI 的 Prompt 中完全脱敏
        String rawResume = "10年架构师，手机 138 1234 5678 / １３９-８７６５-４３２１，座机 (0771) 1234567 与 （010）88886666，邮箱 dev＠example.com，证件 450102 19950101 123X";
        String finalPrompt = Boss.buildSanitizedAiGreetingPrompt(rawResume, null, "AI", "架构师", "JD内容", "你好");
        assertFalse(finalPrompt.contains("138 1234 5678"));
        assertFalse(finalPrompt.contains("１３９-８７６５-４３２１"));
        assertFalse(finalPrompt.contains("(0771) 1234567"));
        assertFalse(finalPrompt.contains("（010）88886666"));
        assertFalse(finalPrompt.contains("dev＠example.com"));
        assertFalse(finalPrompt.contains("450102 19950101 123X"));
        assertTrue(finalPrompt.contains("10年架构师"));

        // 4. 解除拉黑后，即使旧快照仍标着黑名单 D 级，查询侧实时撤销并还原真实高分等级
        BossService unblBoss = mock(BossService.class);
        PreferenceProfileService unblProfSvc = mock(PreferenceProfileService.class);
        PreScreenScoringService unblScoreSvc = mock(PreScreenScoringService.class);
        JobEvaluationMapper unblMapper = mock(JobEvaluationMapper.class);

        PreferenceProfileDto prof = PreferenceProfileDto.builder()
                .profileInputHash("h1")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();
        BossJobDataEntity unblJob = new BossJobDataEntity();
        unblJob.setId(9L);
        unblJob.setEncryptId("unbl_e");
        unblJob.setEncryptUserId("u9");
        unblJob.setCompanyName("洗白公司");
        unblJob.setJobName("AI架构师");
        unblJob.setSalary("30-45K");
        unblJob.setObservationStatus(BossService.OBS_ACTIVE);

        JobEvaluationEntity staleBlackEval = new JobEvaluationEntity();
        staleBlackEval.setJobKey("unbl_e:u9");
        staleBlackEval.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        staleBlackEval.setTotalScore(79.0);
        staleBlackEval.setSubjectiveScore(87.0);
        staleBlackEval.setGrade("D");
        staleBlackEval.setQuadrantLabel("红线避坑");
        staleBlackEval.setVetoTriggered(1);
        staleBlackEval.setVetoReasonsJson("[\"命中公司黑名单\"]");
        staleBlackEval.setRecommendReasonsJson("[\"红线：命中公司黑名单\",\"技能命中 4/4\"]");
        staleBlackEval.setRiskPenalty(8.0);
        staleBlackEval.setProfileInputHash("h1");
        staleBlackEval.setPromptVersion(PreScreenScoringService.PRE_SCREEN_VERSION);
        try {
            staleBlackEval.setDimensionScoresJson(
                    new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(buildUniformDimensions(88.0, false))
            );
        } catch (Exception e) {
            fail(e);
        }

        when(unblProfSvc.getOrCreateActiveProfile()).thenReturn(prof);
        when(unblBoss.listAllBossJobs()).thenReturn(List.of(unblJob));
        when(unblBoss.getBlackCompanies()).thenReturn(Set.of()); // 已从黑名单移除
        when(unblBoss.getBlackJobs()).thenReturn(Set.of());
        when(unblBoss.getBlackRecruiters()).thenReturn(Set.of());
        when(unblScoreSvc.isRescoringInProgress()).thenReturn(false);
        when(unblMapper.selectList(any())).thenReturn(List.of(staleBlackEval), Collections.emptyList());

        BossRecommendationService recSvc = new BossRecommendationService(unblBoss, unblProfSvc, unblScoreSvc, unblMapper);
        RecommendationPagedResult unblRes = recSvc.listRecommendations(
                null, null, null, null, null, null, null, false,
                null, "DEFAULT", true, "score", 1, 20
        );
        assertEquals(1, unblRes.getTotal(), "解除拉黑后即使 hideVetoed=true 也应立即放行");
        assertFalse(unblRes.getItems().get(0).getPreScreen().isVetoTriggered());
        assertEquals("A", unblRes.getItems().get(0).getPreScreen().getGrade());
        assertEquals(79.0, unblRes.getItems().get(0).getPreScreen().getTotalScore(),
                "解除拉黑应保留已发布快照里的排雷词扣分");

        // 5. 黑名单命中原因应携带具体命中词，且带词版本解除拉黑后同样可即时撤销
        BossJobDataEntity recruiterBlackJob = new BossJobDataEntity();
        recruiterBlackJob.setId(10L);
        recruiterBlackJob.setEncryptId("rec_e");
        recruiterBlackJob.setEncryptUserId("u10");
        recruiterBlackJob.setCompanyName("某科技公司");
        recruiterBlackJob.setJobName("后端工程师");
        recruiterBlackJob.setHrPosition("资深猎头顾问");
        recruiterBlackJob.setSalary("25-35K");
        recruiterBlackJob.setObservationStatus(BossService.OBS_ACTIVE);

        List<String> hits = BossRecommendationService.liveBlacklistHits(
                recruiterBlackJob, Set.of("某科技"), Set.of("后端"), Set.of("猎头", "猎头顾问"));
        assertEquals(List.of("命中公司黑名单（某科技）", "命中职位黑名单（后端）", "命中招聘者黑名单（猎头顾问）"), hits);

        JobEvaluationEntity withTermEval = new JobEvaluationEntity();
        withTermEval.setJobKey("rec_e:u10");
        withTermEval.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        withTermEval.setTotalScore(82.0);
        withTermEval.setSubjectiveScore(85.0);
        withTermEval.setGrade("D");
        withTermEval.setQuadrantLabel("红线避坑");
        withTermEval.setVetoTriggered(1);
        withTermEval.setVetoReasonsJson("[\"命中招聘者黑名单（猎头顾问）\"]");
        withTermEval.setRecommendReasonsJson("[\"红线：命中招聘者黑名单（猎头顾问）\",\"技能命中 3/4\"]");
        withTermEval.setProfileInputHash("h1");
        withTermEval.setPromptVersion(PreScreenScoringService.PRE_SCREEN_VERSION);
        try {
            withTermEval.setDimensionScoresJson(
                    new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(buildUniformDimensions(85.0, false))
            );
        } catch (Exception e) {
            fail(e);
        }
        when(unblBoss.listAllBossJobs()).thenReturn(List.of(recruiterBlackJob));
        when(unblMapper.selectList(any())).thenReturn(List.of(withTermEval), Collections.emptyList());

        RecommendationPagedResult termClearedRes = recSvc.listRecommendations(
                null, null, null, null, null, null, null, false,
                null, "DEFAULT", true, "score", 1, 20
        );
        assertEquals(1, termClearedRes.getTotal(), "带命中词的新格式黑名单红线移除后也应立即放行");
        assertFalse(termClearedRes.getItems().get(0).getPreScreen().isVetoTriggered());
        assertTrue(termClearedRes.getItems().get(0).getPreScreen().getVetoReasons().isEmpty());
        assertEquals(List.of("技能命中 3/4"), termClearedRes.getItems().get(0).getPreScreen().getRecommendReasons());

        // 6. 外发外部大模型前，黑名单具体命中词（含嵌套括号）必须剥离为通用原因
        assertEquals("红线：命中公司黑名单",
                BossRecommendationService.stripBlacklistHitDetail("红线：命中公司黑名单（示例（上海）示范事业部）"));
        assertEquals("命中招聘者黑名单",
                BossRecommendationService.stripBlacklistHitDetail("命中招聘者黑名单（猎头顾问）"));
        assertEquals("命中职位黑名单",
                BossRecommendationService.stripBlacklistHitDetail("命中职位黑名单（驻场）"));
        assertEquals("技能命中 3/4",
                BossRecommendationService.stripBlacklistHitDetail("技能命中 3/4"));
    }

    @Test
    void committedPreferenceRevisionFencesLateRequestsAndRecoversAfterRestart() {
        try (HikariDataSource dataSource = new HikariDataSource()) {
            dataSource.setJdbcUrl("jdbc:sqlite:" + tempDir.resolve("revision.db")
                    + "?busy_timeout=300&journal_mode=WAL");
            dataSource.setMaximumPoolSize(5);
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            jdbc.execute("CREATE TABLE boss_data (id INTEGER PRIMARY KEY, created_at TEXT, "
                    + "updated_at TEXT, recruitment_status TEXT)");
            new ScoringSchemaInitializer(dataSource).ensureSchema();
            jdbc.update("INSERT INTO boss_data (id, created_at, updated_at, last_seen_at) VALUES (1, ?, ?, ?)",
                    "2025-01-01T00:00", "2025-01-01T00:00", "2025-01-01T00:00");

            MybatisConfiguration configuration = new MybatisConfiguration(
                    new Environment("test", new SpringManagedTransactionFactory(), dataSource));
            configuration.addMapper(UserPreferenceProfileMapper.class);
            configuration.addMapper(JobEvaluationMapper.class);
            SqlSessionTemplate sql = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
            UserPreferenceProfileMapper profiles = sql.getMapper(UserPreferenceProfileMapper.class);
            JobEvaluationMapper evaluations = sql.getMapper(JobEvaluationMapper.class);
            DataSourceTransactionManager manager = new DataSourceTransactionManager(dataSource);
            TransactionTemplate tx = new TransactionTemplate(manager);

            BossJobDataMapper jobs = mock(BossJobDataMapper.class);
            BossJobDataEntity job = new BossJobDataEntity();
            job.setId(1L);
            job.setEncryptId("revision-job");
            job.setCompanyName("Company");
            job.setJobName("Java developer");
            job.setSalary("20-30K");
            when(jobs.selectList(null)).thenReturn(List.of(job));
            BossService boss = new BossService(null, null, null, mock(BlacklistMapper.class), jobs, dataSource);
            PreferenceProfileService preference = new PreferenceProfileService(profiles, null, boss);
            PreScreenScoringService scoring = scoringWithDatabase(boss, evaluations, profiles, manager);

            PreferenceProfileDto first = tx.execute(status -> preference.saveProfile(
                    PreferenceProfileDto.builder().targetRoles(List.of("Java")).build()).profile());
            PreferenceProfileDto latest = tx.execute(status -> preference.saveProfile(
                    PreferenceProfileDto.builder().targetRoles(List.of("Python")).build()).profile());
            assertEquals(first.getScoringRevision() + 1, latest.getScoringRevision());

            // B reaches the scorer first, although A saved first.
            assertEquals(1, scoring.rescoreAllBossJobs(latest));
            assertEquals(BossService.OBS_UNSEEN_RECENTLY, jdbc.queryForObject(
                    "SELECT observation_status FROM boss_data WHERE id = 1", String.class));
            assertEquals(0, scoring.rescoreAllBossJobs(first));
            assertEquals(latest.getScoringRevision(), evaluations.selectList(null).getFirst().getScoringRevision());

            jdbc.update("UPDATE boss_data SET observation_status = 'ACTIVE' WHERE id = 1");
            long versionBeforeRollback = ScoringWriteLock.currentMutationVersion();
            tx.executeWithoutResult(status -> {
                assertEquals(1, scoring.rescoreAllBossJobs(latest));
                assertEquals(BossService.OBS_UNSEEN_RECENTLY, jdbc.queryForObject(
                        "SELECT observation_status FROM boss_data WHERE id = 1", String.class));
                assertEquals(versionBeforeRollback, ScoringWriteLock.currentMutationVersion());
                status.setRollbackOnly();
            });
            assertEquals(versionBeforeRollback, ScoringWriteLock.currentMutationVersion());
            assertEquals(BossService.OBS_ACTIVE, jdbc.queryForObject(
                    "SELECT observation_status FROM boss_data WHERE id = 1", String.class));

            // Commit a new preference without running its scorer, then simulate restart.
            PreferenceProfileDto next = tx.execute(status -> preference.saveProfile(
                    PreferenceProfileDto.builder().targetRoles(List.of("Go")).build()).profile());
            PreScreenScoringService restarted = scoringWithDatabase(boss, evaluations, profiles, manager);
            assertEquals(0, restarted.rescoreCompanyBossJobs("Company", next));
            BossRecommendationService recommendations = new BossRecommendationService(
                    boss, preference, restarted, evaluations);
            RecommendationPagedResult result = recommendations.listRecommendations(
                    null, null, null, null, null, null, null, false, null, "ALL", false, "score", 1, 20);
            assertEquals(0L, result.getPendingScoreCount());
            assertEquals(next.getScoringRevision(), evaluations.selectList(null).getFirst().getScoringRevision());

            PreferenceProfileDto toggle = preference.getOrCreateActiveProfile();
            Map<String, Integer> stars = new LinkedHashMap<>(toggle.getDimensionStars());
            stars.put(ScoringModels.DIM_JOB_FRESHNESS, 0);
            toggle.setDimensionStars(stars);
            var off = tx.execute(status -> preference.saveProfile(toggle));
            assertFalse(off.weightsOnlyChanged(), "跨到 0 星必须重算旧的风险扣分");
            stars.put(ScoringModels.DIM_JOB_FRESHNESS, 6);
            toggle.setDimensionStars(stars);
            var on = tx.execute(status -> preference.saveProfile(toggle));
            assertFalse(on.weightsOnlyChanged(), "从 0 星恢复时也必须重算风险扣分");

        }
    }

    private PreScreenScoringService scoringWithDatabase(BossService boss, JobEvaluationMapper evaluations,
                                                       UserPreferenceProfileMapper profiles,
                                                       DataSourceTransactionManager manager) {
        PreScreenScoringService scoring = new PreScreenScoringService(boss, evaluations);
        ReflectionTestUtils.setField(scoring, "profileMapper", profiles);
        ReflectionTestUtils.setField(scoring, "transactionManager", manager);
        return scoring;
    }

    @Test
    void defaultGreetingPreservesReferenceAndRedactsFullWidthEmail() {
        String email = "name＠example．com";
        String prompt = Boss.buildSanitizedAiGreetingPrompt(
                "Java developer " + email, null, "Java", "Engineer", "JD", "Reference greeting");
        assertFalse(prompt.contains(email));
        assertTrue(prompt.contains("Java developer"));
        assertTrue(prompt.endsWith("Reference greeting"));
    }

    @Test
    void unsetTargetLevelsDoesNotApplySeniorExperiencePenaltyAndAllowsExplicitClear() {
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);

        BossJobDataEntity juniorJob = new BossJobDataEntity();
        juniorJob.setId(201L);
        juniorJob.setEncryptId("enc201");
        juniorJob.setEncryptUserId("usr201");
        juniorJob.setCompanyName("某电商公司");
        juniorJob.setJobName("国内电商运营");
        juniorJob.setSalary("6-8K");
        juniorJob.setLocation("南宁");
        juniorJob.setExperience("1-3年");
        juniorJob.setDegree("大专");
        juniorJob.setJobDescription("负责国内电商店铺日常运营、活动策划与数据分析复盘。");

        PreferenceProfileDto unsetLevelProfile = PreferenceProfileDto.builder()
                .targetRoles(List.of("电商运营"))
                .targetLevel("")
                .targetLevels(new ArrayList<>())
                .coreSkills(List.of("电商运营", "数据分析"))
                .expectedSalaryMinK(6)
                .expectedSalaryMaxK(8)
                .homeCity("南宁")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        PreferenceProfileDto seniorLevelProfile = PreferenceProfileDto.builder()
                .targetRoles(List.of("电商运营"))
                .targetLevel("SENIOR")
                .targetLevels(List.of("SENIOR"))
                .coreSkills(List.of("电商运营", "数据分析"))
                .expectedSalaryMinK(6)
                .expectedSalaryMaxK(8)
                .homeCity("南宁")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        JobEvaluationEntity unsetEval = scoring.evaluateSingleBossJob(
                juniorJob, unsetLevelProfile, Set.of(), Set.of(), Set.of(), null, LocalDateTime.of(2026, 12, 4, 10, 0));
        JobEvaluationEntity seniorEval = scoring.evaluateSingleBossJob(
                juniorJob, seniorLevelProfile, Set.of(), Set.of(), Set.of(), null, LocalDateTime.of(2026, 12, 4, 10, 0));

        DimensionScore unsetFit = PreScreenScoringService.parseDimensions(unsetEval.getDimensionScoresJson())
                .get(ScoringModels.DIM_ROLE_SKILL_FIT);
        DimensionScore seniorFit = PreScreenScoringService.parseDimensions(seniorEval.getDimensionScoresJson())
                .get(ScoringModels.DIM_ROLE_SKILL_FIT);

        assertFalse(unsetFit.getReason().contains("跨度较大"), "未设定期望职级时不应静默按 SENIOR 扣分");
        assertTrue(seniorFit.getReason().contains("跨度较大"), "显式设定 SENIOR 时应仍能识别 1-3年 跨度较大");
        assertTrue(unsetFit.getScore() >= seniorFit.getScore() + 7.5,
                "未设职级应免除 SENIOR 的 -8 惩罚分");

        // 校验 PreferenceProfileService 持久化与显式清空职级（targetLevel="" + targetLevels=[]）
        UserPreferenceProfileMapper profileMapper = mock(UserPreferenceProfileMapper.class);
        Map<Long, com.zeqi.application.scoring.entity.UserPreferenceProfileEntity> store = new ConcurrentHashMap<>();
        com.zeqi.application.scoring.entity.UserPreferenceProfileEntity existing =
                new com.zeqi.application.scoring.entity.UserPreferenceProfileEntity();
        existing.setId(1L);
        existing.setIsActive(1);
        existing.setTargetRolesJson("[\"电商运营\"]");
        existing.setTargetLevel("[\"SENIOR\"]");
        existing.setDimensionStarsJson("{}");
        existing.setWeightsJson("{}");
        existing.setScoringRevision(1L);
        store.put(1L, existing);

        when(profileMapper.selectById(1L)).thenAnswer(inv -> store.get(1L));
        when(profileMapper.updateById(any(com.zeqi.application.scoring.entity.UserPreferenceProfileEntity.class))).thenAnswer(inv -> {
            com.zeqi.application.scoring.entity.UserPreferenceProfileEntity e = inv.getArgument(0);
            store.put(e.getId(), e);
            return 1;
        });

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, null);
        // 显式清空为不限
        var cleared = profileService.saveProfileById(1L, PreferenceProfileDto.builder()
                .targetRoles(List.of("电商运营"))
                .targetLevel("")
                .targetLevels(new ArrayList<>())
                .build(), false);
        assertTrue(cleared.profile().getTargetLevels().isEmpty(), "清空期望职级后应返回空列表而非回退 SENIOR");
        assertEquals("", cleared.profile().getTargetLevel());
        assertEquals("[]", store.get(1L).getTargetLevel());
        assertTrue(profileService.toDto(store.get(1L)).getTargetLevels().isEmpty(), "空 JSON 数组 [] 回读时必须保持为空列表");

        // 兼容旧单选 targetLevel="SENIOR"
        var restored = profileService.saveProfileById(1L, PreferenceProfileDto.builder()
                .targetRoles(List.of("电商运营"))
                .targetLevel("SENIOR")
                .build(), false);
        assertEquals(List.of("SENIOR"), restored.profile().getTargetLevels());
    }

    @Test
    void blankJobDescriptionIsNotPenalizedAsBriefWhileShortNonEmptyJdIsPenalized() {
        assertEquals("pre-v3.4", PreScreenScoringService.PRE_SCREEN_VERSION);
        PreScreenScoringService svc = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .targetRoles(List.of("解决方案工程师"))
                .coreSkills(List.of("Linux", "云计算"))
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(25)
                .hardFloorSalaryK(10)
                .homeCity("成都")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();
        LocalDateTime now = LocalDateTime.of(2026, 12, 11, 18, 0);

        BossJobDataEntity emptyJdJob = new BossJobDataEntity();
        emptyJdJob.setId(501L);
        emptyJdJob.setEncryptId("lp-501");
        emptyJdJob.setCompanyName("示例云科");
        emptyJdJob.setJobName("解决方案工程师");
        emptyJdJob.setSalary("18-24K");
        emptyJdJob.setLocation("成都");
        emptyJdJob.setJobDescription("");

        JobEvaluationEntity evalEmpty = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_LIEPIN, emptyJdJob, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        List<String> emptyReasons = PreScreenScoringService.parseStringList(evalEmpty.getRecommendReasonsJson());
        assertEquals(0.0, evalEmpty.getRiskPenalty(), "尚未抓到 JD（为空）属于诚实未知，不应按简略 JD 扣 6 分");
        assertTrue(emptyReasons.stream().noneMatch(r -> r.contains("岗位描述过于简略")),
                "空 JD 不应打上「岗位描述过于简略」风险标签");

        BossJobDataEntity briefJdJob = new BossJobDataEntity();
        briefJdJob.setId(502L);
        briefJdJob.setEncryptId("lp-502");
        briefJdJob.setCompanyName("示例云科");
        briefJdJob.setJobName("解决方案工程师");
        briefJdJob.setSalary("18-24K");
        briefJdJob.setLocation("成都");
        briefJdJob.setJobDescription("招开发工程师");

        JobEvaluationEntity evalBrief = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_LIEPIN, briefJdJob, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        List<String> briefReasons = PreScreenScoringService.parseStringList(evalBrief.getRecommendReasonsJson());
        assertEquals(6.0, evalBrief.getRiskPenalty(), "已抓到但字数过少（<30字）的 JD 仍应扣 6 分");
        assertTrue(briefReasons.stream().anyMatch(r -> r.contains("岗位描述过于简略")));
    }

    @Test
    void nationwideHomeCityScoresDomesticJobsNeutrallyWithoutCrossCityPenaltyOrStaleDistrictBonus() {
        PreScreenScoringService svc = new PreScreenScoringService(mock(BossService.class), mock(JobEvaluationMapper.class));
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .targetRoles(List.of("运营"))
                .homeCity("全国")
                .preferredDistricts(List.of("浦东新区"))
                .remotePreference("PREFER_REMOTE")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        LocalDateTime now = LocalDateTime.of(2026, 6, 1, 10, 0);
        BossJobDataEntity shanghaiJob = new BossJobDataEntity();
        shanghaiJob.setId(701L);
        shanghaiJob.setEncryptId("nat_sh");
        shanghaiJob.setEncryptUserId("u701");
        shanghaiJob.setCompanyName("示例科技");
        shanghaiJob.setJobName("内容运营");
        shanghaiJob.setSalary("12-18K");
        shanghaiJob.setLocation("上海·浦东新区·张江");
        shanghaiJob.setJobDescription("负责内容运营与增长活动策划，双休，五险一金，团队氛围好，成长空间大。");

        JobEvaluationEntity evalSh = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_BOSS, shanghaiJob, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        DimensionScore locSh = PreScreenScoringService.parseDimensions(evalSh.getDimensionScoresJson())
                .get(ScoringModels.DIM_LOCATION_FIT);
        assertNotNull(locSh);
        assertEquals(74.0, locSh.getScore(), "全国模式下国内城市应按不限城市中性给分（74），不应判跨城 26 分也不应叠加旧商圈加分");
        assertTrue(locSh.getReason().contains("全国不限城市"), "地点理由应明确标注全国不限城市: " + locSh.getReason());

        BossJobDataEntity remoteJob = new BossJobDataEntity();
        remoteJob.setId(702L);
        remoteJob.setEncryptId("nat_rm");
        remoteJob.setEncryptUserId("u702");
        remoteJob.setCompanyName("远程科技");
        remoteJob.setJobName("内容运营");
        remoteJob.setSalary("12-18K");
        remoteJob.setLocation("杭州·余杭区");
        remoteJob.setJobDescription("支持全远程办公，在家办公即可，负责内容运营与数据分析。");

        JobEvaluationEntity evalRm = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_BOSS, remoteJob, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        DimensionScore locRm = PreScreenScoringService.parseDimensions(evalRm.getDimensionScoresJson())
                .get(ScoringModels.DIM_LOCATION_FIT);
        assertNotNull(locRm);
        assertEquals(88.0, locRm.getScore(), "全国模式下叠加远程偏好仍应正常加分（74 + 14 = 88）");
    }

    @Test
    void tagCleaningSplitsSafeDelimitersPreservesSymbolsAndDeduplicatesCaseInsensitively() {
        List<String> cleaned = PreferenceProfileService.splitAndCleanTagList(List.of(
                "高压、低压",
                "Linux; linux；LINUX",
                "Excel/PPT, A/B测试，Spring Boot\nC++\r\nNode.js"
        ));
        assertEquals(
                List.of("高压", "低压", "Linux", "Excel/PPT", "A/B测试", "Spring Boot", "C++", "Node.js"),
                cleaned
        );

        String longChineseList = "达梦、数据库实施运维、Linux系统运维、网络监控运维工程师、Kubernetes集群维护、Prometheus监控";
        List<String> trackKeywords = com.zeqi.application.scoring.service.JobTrackService.cleanKeywords(List.of(longChineseList));
        assertEquals(6, trackKeywords.size(), "必须先按顿号拆分再执行单条 40 字符截断");
        assertEquals("达梦", trackKeywords.get(0));
        assertEquals("Prometheus监控", trackKeywords.get(5));
    }

    @Test
    void excludeKeywordsCoverJobLabelsAvoidDoubleCasePenaltyAndPreserveNegation() {
        PreScreenScoringService svc = new PreScreenScoringService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 12, 20, 18, 0);

        PreferenceProfileDto dupCaseProfile = PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux", "linux"))
                .excludeKeywords(List.of("linux", "Linux"))
                .expectedSalaryMinK(10)
                .expectedSalaryMaxK(15)
                .homeCity("成都")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        BossJobDataEntity linuxJob = new BossJobDataEntity();
        linuxJob.setId(601L);
        linuxJob.setEncryptId("boss-601");
        linuxJob.setCompanyName("示例科技");
        linuxJob.setJobName("Linux运维工程师");
        linuxJob.setSalary("12-15K");
        linuxJob.setLocation("成都");
        linuxJob.setJobDescription("负责日常服务器巡检、监控告警处理与故障恢复，熟悉 Linux 系统维护工作。");

        JobEvaluationEntity dupEval = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_BOSS, linuxJob, dupCaseProfile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        assertEquals(8.0, dupEval.getRiskPenalty(), "大小写重复排雷词 linux/Linux 只应扣一次 8 分，不得双倍扣 16 分");

        PreferenceProfileDto labelExcludeProfile = PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .excludeKeywords(List.of("高压", "出差"))
                .expectedSalaryMinK(10)
                .expectedSalaryMaxK(15)
                .homeCity("成都")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();

        BossJobDataEntity labelOnlyJob = new BossJobDataEntity();
        labelOnlyJob.setId(602L);
        labelOnlyJob.setEncryptId("boss-602");
        labelOnlyJob.setCompanyName("示例数据中心");
        labelOnlyJob.setJobName("IDC机房运维工程师");
        labelOnlyJob.setSalary("10-12K");
        labelOnlyJob.setLocation("成都");
        labelOnlyJob.setJobLabels("[\"高压电工证\",\"五险一金\"]");
        labelOnlyJob.setJobDescription("负责机房设备巡检、网络维护与工单处理，工作稳定无需出差，周末无加班。");

        JobEvaluationEntity labelEval = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_BOSS, labelOnlyJob, labelExcludeProfile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        assertEquals(8.0, labelEval.getRiskPenalty(),
                "仅出现在 jobLabels 的「高压电工证」应命中排雷词「高压」(-8分)，且 JD 中「无需出差」应受否定词保护、句尾「无加班」不得跨字段否定标签");
    }

    @Test
    void sanitizeLegacyDirtyTagProfilesIsIdempotentAndSkipsCleanRows() {
        Map<Long, UserPreferenceProfileEntity> store = new LinkedHashMap<>();
        UserPreferenceProfileEntity dirty = new UserPreferenceProfileEntity();
        dirty.setId(1L);
        dirty.setIsActive(1);
        dirty.setScoringRevision(3L);
        dirty.setTargetRolesJson("[\"达梦、数据库实施运维\"]");
        dirty.setCoreSkillsJson("[\"Linux、MySQL\",\"linux\"]");
        dirty.setBonusSkillsJson("[\"Docker；K8s\"]");
        dirty.setExcludeKeywordsJson("[\"高压、低压\",\"高压\"]");
        dirty.setPreferredDistrictsJson("[\"高新区、天府新区\"]");
        dirty.setPreferredIndustriesJson("[\"软件/IT服务\"]");
        store.put(1L, dirty);

        UserPreferenceProfileEntity clean = new UserPreferenceProfileEntity();
        clean.setId(2L);
        clean.setIsActive(0);
        clean.setScoringRevision(5L);
        clean.setTargetRolesJson("[\"产品经理\"]");
        clean.setCoreSkillsJson("[\"Excel/PPT\"]");
        clean.setBonusSkillsJson("[]");
        clean.setExcludeKeywordsJson("[\"出差\"]");
        clean.setPreferredDistrictsJson("[]");
        clean.setPreferredIndustriesJson("[\"软件/IT服务\"]");
        store.put(2L, clean);

        UserPreferenceProfileMapper profileMapper = mock(UserPreferenceProfileMapper.class);
        when(profileMapper.selectList(any())).thenAnswer(inv -> new ArrayList<>(store.values()));
        when(profileMapper.updateById(any(UserPreferenceProfileEntity.class))).thenAnswer(inv -> {
            UserPreferenceProfileEntity e = inv.getArgument(0);
            store.put(e.getId(), e);
            return 1;
        });

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, null);
        Map<Long, PreferenceProfileDto> firstRun = profileService.sanitizeLegacyDirtyTagProfiles();
        assertEquals(1, firstRun.size(), "仅包含脏分隔符或重复大小写的档案应被更新");
        assertTrue(firstRun.containsKey(1L));
        assertFalse(firstRun.containsKey(2L), "原本干净的档案不得触发更新与重算");
        assertEquals(List.of("达梦", "数据库实施运维"), firstRun.get(1L).getTargetRoles());
        assertEquals(List.of("Linux", "MySQL"), firstRun.get(1L).getCoreSkills());
        assertEquals(List.of("Docker", "K8s"), firstRun.get(1L).getBonusSkills());
        assertEquals(List.of("高压", "低压"), firstRun.get(1L).getExcludeKeywords());
        assertEquals(List.of("高新区", "天府新区"), firstRun.get(1L).getPreferredDistricts());
        assertEquals(List.of("软件/IT服务"), firstRun.get(1L).getPreferredIndustries(), "固定行业字典项不得被拆坏");
        assertEquals(4L, store.get(1L).getScoringRevision());
        assertEquals(5L, store.get(2L).getScoringRevision());

        // 第二次运行必须完全幂等：0 写库、0 版本递增
        Map<Long, PreferenceProfileDto> secondRun = profileService.sanitizeLegacyDirtyTagProfiles();
        assertTrue(secondRun.isEmpty(), "二次运行必须完全幂等");
        assertEquals(4L, store.get(1L).getScoringRevision());
    }

    @Test
    void sanitizeLegacyDirtyTagDataIncludesTrackWhenOnlyJobTrackKeywordsChange() {
        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        // 偏好档案表原本完全干净，不返回变更
        when(profileService.sanitizeLegacyDirtyTagProfiles()).thenReturn(Collections.emptyMap());
        PreferenceProfileDto cleanProfile = PreferenceProfileDto.builder()
                .id(10L)
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .build();
        when(profileService.getProfileById(10L)).thenReturn(cleanProfile);

        com.zeqi.application.scoring.entity.JobTrackEntity dirtyKwTrack = new com.zeqi.application.scoring.entity.JobTrackEntity();
        dirtyKwTrack.setId(7L);
        dirtyKwTrack.setProfileId(10L);
        dirtyKwTrack.setSearchKeywordsJson("[\"达梦、数据库实施运维\",\"达梦\"]");

        com.zeqi.application.scoring.entity.JobTrackEntity cleanKwTrack = new com.zeqi.application.scoring.entity.JobTrackEntity();
        cleanKwTrack.setId(8L);
        cleanKwTrack.setProfileId(11L);
        cleanKwTrack.setSearchKeywordsJson("[\"产品经理\"]");

        com.zeqi.application.scoring.mapper.JobTrackMapper trackMapper =
                mock(com.zeqi.application.scoring.mapper.JobTrackMapper.class);
        when(trackMapper.selectList(any())).thenReturn(List.of(dirtyKwTrack, cleanKwTrack));
        when(trackMapper.update(isNull(), any())).thenReturn(1);

        com.zeqi.application.scoring.service.JobTrackService trackService =
                new com.zeqi.application.scoring.service.JobTrackService(trackMapper, profileService);
        Map<Long, PreferenceProfileDto> affected = trackService.sanitizeLegacyDirtyTagData();

        assertEquals(1, affected.size(), "仅 job_track.search_keywords_json 发生有效清洗变化的方向也必须纳入受影响集合");
        assertSame(cleanProfile, affected.get(7L));
        assertFalse(affected.containsKey(8L), "两张关键词配置表均无变化的方向不得误纳入");
        verify(trackMapper, times(1)).update(isNull(), any());
    }

    @Test
    void unifiedBlacklistScopeNegationGuardRecruiterNameAndAutoDeliverRedlines() {
        // 1. 新建硬红线默认值：主观类（外包/猎头代招/单休/超学历）默认关闭，不替需要外包过渡的用户一刀切
        HardVetoRules freshDefaults = new HardVetoRules();
        assertTrue(freshDefaults.isVetoBlacklist());
        assertTrue(freshDefaults.isVetoBelowFloorSalary());
        assertFalse(freshDefaults.isVetoOutsource(), "默认应关闭外包红线，由用户在引导或偏好中按需开启");
        assertFalse(freshDefaults.isVetoHeadhunter());
        assertFalse(freshDefaults.isVetoSingleRest());
        assertFalse(freshDefaults.isVetoDegreeMismatch());

        // 2. 岗位标题黑名单不误杀正文背景词，岗位正文严查黑名单可命中正文雷词并跳过否定句
        BossJobDataEntity salesDataJob = new BossJobDataEntity();
        salesDataJob.setCompanyName("正规互联网公司");
        salesDataJob.setJobName("数据分析师");
        salesDataJob.setJobLabels("[\"SQL\",\"Python\"]");
        salesDataJob.setJobDescription("负责销售数据分析与 BI 看板建设，无销售性质，非外包，但培训贷勿扰；需签署招转培协议。");
        salesDataJob.setHrName("张代招");
        salesDataJob.setHrPosition("招聘经理");

        // 只配「岗位标题」黑名单“销售” -> 绝不误杀“销售数据分析”
        assertEquals(List.of(), BossRecommendationService.liveBlacklistHits(
                salesDataJob, Set.of(), Set.of("销售"), Set.of(), Set.of()));
        // 配「岗位正文严查」黑名单“外包” -> 正文写“非外包”自动跳过
        assertEquals(List.of(), BossRecommendationService.liveBlacklistHits(
                salesDataJob, Set.of(), Set.of(), Set.of("外包"), Set.of()));
        // 配「岗位正文严查」黑名单“招转培” -> 精准命中并标注正文黑名单
        assertEquals(List.of("命中岗位正文黑名单（招转培）"), BossRecommendationService.liveBlacklistHits(
                salesDataJob, Set.of(), Set.of(), Set.of("招转培"), Set.of()));
        assertEquals("命中岗位正文黑名单", BossRecommendationService.stripBlacklistHitDetail("命中岗位正文黑名单（招转培）"));
        assertTrue(BossRecommendationService.isBlacklistVetoReason("命中岗位正文黑名单（招转培）"));

        // 3. 招聘者黑名单同时匹配 HR 姓名与职位（且大小写不敏感）
        assertEquals(List.of("命中招聘者黑名单（张代招）"), BossRecommendationService.liveBlacklistHits(
                salesDataJob, Set.of(), Set.of(), Set.of(), Set.of("张代招")));
        assertEquals(List.of("命中招聘者黑名单（招聘经理）"), BossRecommendationService.liveBlacklistHits(
                salesDataJob, Set.of(), Set.of(), Set.of(), Set.of("招聘经理")));

        // 4. 外包/派遣与猎头/代招精准信号（覆盖人才派遣/岗位代招，不误杀 HR 岗位、出差派遣与管理外包团队，含否定句保护）
        assertTrue(PreScreenScoringService.hasPositiveOutsourceSignal("XX人才派遣公司", "客服", "常规岗位"));
        assertTrue(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "软件开发", "本岗位为派遣制用工"));
        assertTrue(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "软件开发", "本岗位为劳务派遣制"));
        assertTrue(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "普工", "招派遣工，包吃住"));
        assertFalse(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "软件开发", "本岗位非劳务派遣制"));
        assertFalse(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "软件开发", "本岗位非劳务派遣"));
        assertFalse(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "实施工程师", "根据项目需要出差派遣学习交流"));
        assertFalse(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "运维主管", "负责工单派遣工作"));
        assertFalse(PreScreenScoringService.hasPositiveOutsourceSignal("某科技", "运维主管", "负责工单派遣及外包团队管理"));

        assertTrue(PreScreenScoringService.hasPositiveHeadhunterSignal("某人力服务", "代招Java开发", "招聘顾问", "王女士", "受银行委托代招", ""));
        assertTrue(PreScreenScoringService.hasPositiveHeadhunterSignal("某科技", "架构师", "RPO招聘顾问", "李明", "核心研发", ""));
        assertFalse(PreScreenScoringService.hasPositiveHeadhunterSignal("某自研科技", "人力资源专员", "HRBP", "陈女士", "企业直招非代招，负责对接猎头渠道与供应商管理", ""));

        // 4.5 英文与数字关键词同时具备词边界与否定语义保护（如 996 / RPO）
        BossJobDataEntity negatedAsciiJob = new BossJobDataEntity();
        negatedAsciiJob.setCompanyName("正规自研公司");
        negatedAsciiJob.setJobName("后端工程师");
        negatedAsciiJob.setJobDescription("企业直招，非RPO，无需996，岗位编号19960。");
        assertEquals(List.of(), BossRecommendationService.liveBlacklistHits(
                negatedAsciiJob, Set.of(), Set.of(), Set.of("996", "RPO"), Set.of()),
                "否定句中的英文与数字关键词（非RPO / 无需996）与数字子串（19960）均不应误杀");
        assertFalse(PreScreenScoringService.matchesExcludeKeyword("企业直招，非rpo，无需996", "996"));
        assertFalse(PreScreenScoringService.matchesExcludeKeyword("企业直招，非rpo，无需996", "RPO"));
        assertTrue(PreScreenScoringService.matchesExcludeKeyword("岗位要求接受996工作制", "996"));
        assertFalse(PreScreenScoringService.matchesExcludeKeyword("岗位编号19960", "996"));

        // 5. 自动投递统一拦截：全局黑名单无条件拦截；硬红线尊重用户各方向开关；缺失正文按需暂缓自动投递
        BossJobDataEntity agencyJob = new BossJobDataEntity();
        agencyJob.setCompanyName("某某劳务派遣有限公司");
        agencyJob.setJobName("代招Java开发");
        agencyJob.setSalary("10-12K");
        agencyJob.setJobDescription("受客户委托代招，劳务派遣用工");
        agencyJob.setHrName("李顾问");
        agencyJob.setHrPosition("项目经理");

        // 即使档案为空或关闭了外包/猎头开关，公司黑名单依然强制拦截自动投递
        PreferenceProfileDto permissiveProfile = PreferenceProfileDto.builder()
                .hardVetoRules(new HardVetoRules())
                .build();
        List<String> blacklistBlocks = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                agencyJob, permissiveProfile, Set.of("劳务派遣"), Set.of(), Set.of(), Set.of());
        assertFalse(blacklistBlocks.isEmpty(), "全局黑名单必须在自动投递前无条件拦截");

        // 未加黑名单且未开启外包/猎头红线 -> 允许需要外包过渡的用户自动投递
        List<String> allowedForOutsourceUser = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                agencyJob, permissiveProfile, Set.of(), Set.of(), Set.of(), Set.of());
        assertTrue(allowedForOutsourceUser.isEmpty(), "用户未开启外包/猎头红线且未加黑名单时不应误拦");

        // 用户主动开启外包 + 猎头代招红线 -> 自动投递自动跳过
        PreferenceProfileDto strictProfile = PreferenceProfileDto.builder()
                .hardVetoRules(HardVetoRules.builder().vetoOutsource(true).vetoHeadhunter(true).build())
                .build();
        List<String> redlineBlocks = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                agencyJob, strictProfile, Set.of(), Set.of(), Set.of(), Set.of());
        assertEquals(2, redlineBlocks.size(), "开启外包与猎头代招红线后自动投递必须跳过并给出两项红线原因");

        // 启用正文黑名单或依赖正文的红线时，尚未拿到正文的岗位仅采集、暂缓自动投递
        BossJobDataEntity noJdJob = new BossJobDataEntity();
        noJdJob.setCompanyName("普通科技公司");
        noJdJob.setJobName("Java开发工程师");
        noJdJob.setSalary("15-20K");
        noJdJob.setJobDescription("");
        List<String> deferredByContentBlacklist = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                noJdJob, permissiveProfile, Set.of(), Set.of(), Set.of("招转培"), Set.of());
        assertTrue(deferredByContentBlacklist.stream().anyMatch(r -> r.contains("岗位正文尚未获取")),
                "启用正文黑名单时，缺失正文的岗位必须暂缓自动投递: " + deferredByContentBlacklist);
        List<String> deferredByOutsourceRedline = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                noJdJob, strictProfile, Set.of(), Set.of(), Set.of(), Set.of());
        assertTrue(deferredByOutsourceRedline.stream().anyMatch(r -> r.contains("岗位正文尚未获取")),
                "开启外包/猎头等正文红线时，缺失正文的岗位必须暂缓自动投递: " + deferredByOutsourceRedline);
        List<String> allowedWhenNoJdRulesEnabled = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                noJdJob, permissiveProfile, Set.of(), Set.of(), Set.of(), Set.of());
        assertTrue(allowedWhenNoJdRulesEnabled.isEmpty(),
                "未配置正文黑名单且未开启正文红线时，不应误拦缺失正文的岗位");
    }

    @Test
    void explicitTitleDegreeTriggersHardVetoEvenWithoutFullDescriptionWhileSummaryOnlyDefers() {
        PreScreenScoringService svc = new PreScreenScoringService(null, null);
        HardVetoRules vetoRules = new HardVetoRules();
        vetoRules.setVetoDegreeMismatch(true);
        PreferenceProfileDto collegeProfile = PreferenceProfileDto.builder()
                .homeCity("北京")
                .userDegree("大专")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(vetoRules)
                .build();
        LocalDateTime now = LocalDateTime.of(2026, 12, 24, 10, 0);

        BossJobDataEntity explicitTitleJob = new BossJobDataEntity();
        explicitTitleJob.setId(901L);
        explicitTitleJob.setEncryptId("zl-title-deg");
        explicitTitleJob.setCompanyName("示例科技");
        explicitTitleJob.setJobName("行政助理（本科及以上）");
        explicitTitleJob.setDegree("学历不限");
        explicitTitleJob.setJobDescription("");
        explicitTitleJob.setJdComplete(false);

        JobEvaluationEntity titleEval = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_ZHILIAN, explicitTitleJob, collegeProfile,
                BossService.BlacklistSnapshot.EMPTY, null, List.of(), now, false);
        assertEquals(1, titleEval.getVetoTriggered(),
                "标题已明确写明本科及以上时，未抓完整正文也应触发学历硬红线以与展示/扣分一致");
        assertTrue(titleEval.getVetoReasonsJson() != null && titleEval.getVetoReasonsJson().contains("学历不达标"),
                "红线原因应标明学历不达标: " + titleEval.getVetoReasonsJson());

        BossJobDataEntity summaryOnlyJob = new BossJobDataEntity();
        summaryOnlyJob.setId(902L);
        summaryOnlyJob.setEncryptId("zl-summary-only");
        summaryOnlyJob.setCompanyName("示例科技");
        summaryOnlyJob.setJobName("行政助理");
        summaryOnlyJob.setDegree("学历不限");
        summaryOnlyJob.setJobDescription("要求本科及以上学历。");
        summaryOnlyJob.setJdComplete(false);

        JobEvaluationEntity summaryEval = svc.evaluateSingleJob(
                ScoringModels.PLATFORM_ZHILIAN, summaryOnlyJob, collegeProfile,
                BossService.BlacklistSnapshot.EMPTY, null, List.of(), now);
        assertEquals(0, summaryEval.getVetoTriggered(),
                "jdComplete=false 的摘要记录在默认本地重评时不得误触发学历硬红线");
    }

    private JobEvaluationMapper createInMemoryEvaluationMapper(
            Map<String, JobEvaluationEntity> store,
            AtomicLong idGen
    ) {
        JobEvaluationMapper mapper = mock(JobEvaluationMapper.class);
        when(mapper.selectList(any())).thenAnswer(inv -> new ArrayList<>(store.values()));
        when(mapper.insert(any(JobEvaluationEntity.class))).thenAnswer(inv -> {
            JobEvaluationEntity e = inv.getArgument(0);
            if (e.getId() == null) e.setId(idGen.getAndIncrement());
            store.put(e.getJobKey(), e);
            return 1;
        });
        when(mapper.updateById(any(JobEvaluationEntity.class))).thenAnswer(inv -> {
            JobEvaluationEntity e = inv.getArgument(0);
            store.put(e.getJobKey(), e);
            return 1;
        });
        return mapper;
    }

    private Map<String, DimensionScore> buildUniformDimensions(double score, boolean onlyOneObjectiveScored) {
        Map<String, DimensionScore> map = new LinkedHashMap<>();
        int objIdx = 0;
        for (DimensionMeta meta : ScoringModels.DIMENSION_METAS) {
            boolean isObj = ScoringModels.AXIS_OBJECTIVE.equals(meta.getAxis());
            if (onlyOneObjectiveScored && isObj && objIdx > 0) {
                map.put(meta.getKey(), DimensionScore.builder()
                        .key(meta.getKey()).label(meta.getLabel()).axis(meta.getAxis())
                        .status(ScoringModels.STATUS_UNKNOWN).score(null).confidence("UNKNOWN").build());
            } else {
                map.put(meta.getKey(), DimensionScore.builder()
                        .key(meta.getKey()).label(meta.getLabel()).axis(meta.getAxis())
                        .status(ScoringModels.STATUS_SCORED).score(score).confidence("HIGH").build());
            }
            if (isObj) objIdx++;
        }
        return map;
    }
}
