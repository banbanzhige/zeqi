package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.BossOptionEntity;
import com.zeqi.application.entity.Job51OptionEntity;
import com.zeqi.application.scoring.controller.JobTrackController;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.JobTrackModels.CreateJobTrackRequest;
import com.zeqi.application.scoring.dto.JobTrackModels.DuplicateJobTrackRequest;
import com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto;
import com.zeqi.application.scoring.dto.JobTrackModels.UpdateJobTrackRequest;
import com.zeqi.application.scoring.dto.JobTrackModels.UpdatePersonalBaselineRequest;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.HardVetoRules;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.mapper.PlatformExpectationBindingMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.mapper.UserResumeMapper;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeDocumentExtractor;
import com.zeqi.application.scoring.service.ResumeParserService;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.UserResumeService;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.zhilian.ZhilianConfig;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * M1.5「求职岗位（Job Track）」多方向调度、独立评分隔离与配套简历路由全量回归单测：
 * 1. 存量单偏好/岗位表幂等零损迁移（重复执行不重复建轨、不污染 updated_at）；
 * 2. 多岗位 CRUD、应届生（FRESH_GRAD）预设、共享个人基线跨轨同步与末轨保护；
 * 3. 同岗多轨独立评分隔离、仅权重重算与 AI_DEEP 过期标记按 track_id 隔离；
 * 4. 6 级简历路由（EXPLICIT > JOB_TAILORED > TRACK_BOUND > PLATFORM_DEFAULT > ACTIVE_RESUME > LEGACY_FALLBACK）
 *    严格图/话术隔离与删除母版简历自动清空 job_track.resume_id；
 * 5. 单账号串行 Weighted Round-Robin 排序、公平反爬额度切分与 track_ids_json 幂等并集合并。
 */
class JobTrackMultiDirectionTest {

    @TempDir
    Path tempDir;

    private record TestEnv(
            SQLiteDataSource dataSource,
            UserPreferenceProfileMapper profileMapper,
            UserResumeMapper resumeMapper,
            JobTrackMapper trackMapper,
            JobEvaluationMapper evaluationMapper,
            PlatformExpectationBindingMapper expectationBindingMapper,
            PreferenceProfileService profileService,
            JobTrackService trackService,
            PreScreenScoringService scoringService,
            UserResumeService resumeService,
            ResumeResolutionService resolutionService,
            BossService mockBossService,
            BossConfigEntity bossConfigEntity
    ) {}

    private TestEnv createTestEnv(String dbName) {
        Path dbFile = tempDir.resolve(dbName);
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.addMapper(JobTrackMapper.class);
        cfg.addMapper(JobEvaluationMapper.class);
        cfg.addMapper(PlatformExpectationBindingMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);

        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);
        JobTrackMapper trackMapper = sqlSessionTemplate.getMapper(JobTrackMapper.class);
        JobEvaluationMapper evaluationMapper = sqlSessionTemplate.getMapper(JobEvaluationMapper.class);
        PlatformExpectationBindingMapper expectationBindingMapper = sqlSessionTemplate.getMapper(PlatformExpectationBindingMapper.class);

        DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);

        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, null);
        ReflectionTestUtils.setField(profileService, "userResumeMapper", resumeMapper);

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("data-" + dbName).toString());
        BossResumeImageService bossImageService = new BossResumeImageService(runtimeProps);
        ResumeDocumentExtractor extractor = new ResumeDocumentExtractor();
        ResumeParserService parserService = new ResumeParserService(null, null);

        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, extractor, parserService, runtimeProps
        );
        ReflectionTestUtils.setField(resumeService, "transactionManager", txManager);
        ReflectionTestUtils.setField(resumeService, "bossResumeImageService", bossImageService);
        ReflectionTestUtils.setField(resumeService, "jobTrackMapper", trackMapper);

        JobTrackService trackService = new JobTrackService(trackMapper, profileService);
        ReflectionTestUtils.setField(trackService, "userResumeMapper", resumeMapper);
        ReflectionTestUtils.setField(trackService, "userResumeService", resumeService);
        ReflectionTestUtils.setField(trackService, "evaluationMapper", evaluationMapper);
        ReflectionTestUtils.setField(trackService, "expectationBindingMapper", expectationBindingMapper);
        ReflectionTestUtils.setField(trackService, "transactionManager", txManager);

        BossConfigEntity bossCfgEntity = new BossConfigEntity();
        BossService mockBossService = mock(BossService.class);
        when(mockBossService.getFirstConfig()).thenAnswer(inv -> bossCfgEntity);
        when(mockBossService.getBlackCompanies()).thenReturn(Set.of());
        when(mockBossService.getBlackJobs()).thenReturn(Set.of());
        when(mockBossService.getBlackRecruiters()).thenReturn(Set.of());

        PreScreenScoringService scoringService = new PreScreenScoringService(mockBossService, evaluationMapper);
        ReflectionTestUtils.setField(scoringService, "profileMapper", profileMapper);
        ReflectionTestUtils.setField(scoringService, "transactionManager", txManager);
        scoringService.setJobTrackServiceForTesting(trackService);

        ResumeResolutionService resolutionService = new ResumeResolutionService(
                resumeMapper, resumeService, profileService
        );
        ReflectionTestUtils.setField(resolutionService, "bossService", mockBossService);
        ReflectionTestUtils.setField(resolutionService, "bossResumeImageService", bossImageService);
        resolutionService.setJobTrackMapperForTesting(trackMapper);

        return new TestEnv(
                ds, profileMapper, resumeMapper, trackMapper, evaluationMapper, expectationBindingMapper,
                profileService, trackService, scoringService, resumeService,
                resolutionService, mockBossService, bossCfgEntity
        );
    }

    private static byte[] createTinyPngBytes() throws Exception {
        BufferedImage img = new BufferedImage(8, 8, BufferedImage.TYPE_INT_RGB);
        img.setRGB(0, 0, 0x33AA99);
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    @Test
    void startupSchemaMigrationIsIdempotentAndBackfillsTrackIdsWithoutMutatingUpdatedAt() throws Exception {
        Path dbFile = tempDir.resolve("legacy_migration.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        // 模拟老版本数据库：仅有 boss_data、user_preference_profile、旧版无 track_id 的 job_evaluation
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE boss_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        encrypt_id TEXT,
                        job_name TEXT,
                        company_name TEXT,
                        recruitment_status TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
            stmt.execute("""
                    INSERT INTO boss_data (encrypt_id, job_name, company_name, recruitment_status, created_at, updated_at)
                    VALUES ('legacy_enc_1', 'Java后端工程师', '示例科技', '招聘中', '2025-01-10 08:00:00', '2025-01-15 09:30:00')
                    """);
            stmt.execute("""
                    CREATE TABLE user_preference_profile (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        is_active INTEGER NOT NULL DEFAULT 1,
                        preset_mode TEXT,
                        target_roles_json TEXT,
                        home_city TEXT,
                        created_at TEXT,
                        updated_at TEXT
                    )
                    """);
            stmt.execute("""
                    INSERT INTO user_preference_profile (id, is_active, preset_mode, target_roles_json, home_city, created_at, updated_at)
                    VALUES (1, 1, 'BALANCED', '["Java后端开发"]', '南宁', '2025-01-01 00:00:00', '2025-01-01 00:00:00')
                    """);
            stmt.execute("""
                    CREATE TABLE job_evaluation (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        platform TEXT NOT NULL,
                        source_row_id INTEGER,
                        job_key TEXT NOT NULL,
                        eval_stage TEXT NOT NULL,
                        total_score REAL,
                        grade TEXT,
                        profile_input_hash TEXT,
                        stale_flag INTEGER NOT NULL DEFAULT 0
                    )
                    """);
            stmt.execute("CREATE UNIQUE INDEX uk_job_eval_key_stage ON job_evaluation(platform, job_key, eval_stage)");
            stmt.execute("""
                    INSERT INTO job_evaluation (platform, source_row_id, job_key, eval_stage, total_score, grade, profile_input_hash, stale_flag)
                    VALUES ('boss', 1, 'legacy_enc_1', 'PRE_SCREEN', 82.5, 'A', 'h1', 0)
                    """);
        }

        // 连续运行两次迁移验证严格幂等
        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();
        initializer.ensureSchema();

        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*), MIN(is_default), MIN(profile_id) FROM job_track")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt(1), "重复迁移绝不能产生重复默认岗位");
                assertEquals(1, rs.getInt(2), "迁移生成的默认岗位必须标记 is_default=1");
                assertEquals(1, rs.getInt(3), "默认岗位必须绑定原活跃偏好档案");
            }
            try (ResultSet rs = stmt.executeQuery("SELECT track_ids_json, updated_at FROM boss_data WHERE encrypt_id = 'legacy_enc_1'")) {
                assertTrue(rs.next());
                assertEquals("[1]", rs.getString("track_ids_json"), "存量岗位应无损回填至 Track #1");
                assertEquals("2025-01-15 09:30:00", rs.getString("updated_at"), "回填 track_ids_json 绝不能篡改 updated_at");
            }
            try (ResultSet rs = stmt.executeQuery("SELECT track_id, total_score FROM job_evaluation WHERE job_key = 'legacy_enc_1'")) {
                assertTrue(rs.next());
                assertEquals(1L, rs.getLong("track_id"), "历史评分记录应自动归属 Track #1");
                assertEquals(82.5, rs.getDouble("total_score"), 0.01);
            }
            // 验证新唯一索引允许同 job_key 下插入 track_id=2 的独立评分记录
            stmt.execute("""
                    INSERT INTO job_evaluation (platform, source_row_id, job_key, eval_stage, track_id, total_score, grade, profile_input_hash, stale_flag)
                    VALUES ('boss', 1, 'legacy_enc_1', 'PRE_SCREEN', 2, 61.0, 'C', 'h2', 0)
                    """);
            try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM job_evaluation WHERE job_key = 'legacy_enc_1'")) {
                assertTrue(rs.next());
                assertEquals(2, rs.getInt(1), "升级后的联合唯一索引必须支持同岗多轨并存评分");
            }
        }
    }

    @Test
    void multiTrackCrudFreshGradPresetBaselineSyncAndLastTrackGuard() {
        TestEnv env = createTestEnv("track_crud.db");

        // 1. 初始化默认岗位 #1 的基线与 Java 方向配置
        env.profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("Java后端开发"))
                .targetLevels(List.of("MID"))
                .coreSkills(List.of("Java", "Spring Boot", "MySQL"))
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(25)
                .hardFloorSalaryK(12)
                .homeCity("南宁")
                .userDegree("本科")
                .preferredDistricts(List.of("青秀区"))
                .hardVetoRules(HardVetoRules.builder()
                        .vetoBlacklist(true)
                        .vetoOutsource(true)
                        .vetoSingleRest(true)
                        .build())
                .build());
        JobTrackEntity track1 = env.trackService.ensureDefaultTrackExists();

        // 2. 30 秒建轨：新建应届生方向 Track #2（继承个人基线 + FRESH_GRAD 预设）
        JobTrackDto track2 = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("应届管培生")
                .colorTag("indigo")
                .industryPreset("FRESH_GRAD")
                .inheritBaseline(true)
                .platforms(List.of("boss", "zhilian"))
                .searchKeywords(List.of("管培生", "市场专员"))
                .quotaWeight(2)
                .build());

        assertNotNull(track2.getId());
        assertNotEquals(track1.getId(), track2.getId());
        assertNotEquals(track1.getProfileId(), track2.getProfileId(), "每个求职岗位必须拥有独立的偏好档案");

        PreferenceProfileDto prof2 = env.trackService.getProfileForTrack(track2.getId());
        assertEquals("南宁", prof2.getHomeCity(), "新建岗位应继承个人基线城市");
        assertEquals("本科", prof2.getUserDegree(), "新建岗位应继承个人基线学历");
        assertEquals("FRESH_GRAD", prof2.getPresetMode(), "应届生预设应自动切换 FRESH_GRAD 评分模式");
        assertTrue(prof2.getExcludeKeywords().contains("培训贷"), "应届生预设必须自带培训贷防坑排雷词");
        assertTrue(prof2.getTargetRoles().contains("管培生"));

        // 3. 修改 Track #1 个人基线并同步至全部轨道，不能覆盖 Track #2 的岗位角色与技能
        PreferenceProfileDto updatedProf1 = env.trackService.getProfileForTrack(track1.getId());
        updatedProf1.setHomeCity("深圳");
        updatedProf1.setUserDegree("硕士");
        env.profileService.saveProfileById(track1.getProfileId(), updatedProf1, true);
        List<PreferenceProfileDto> synced = env.profileService.syncPersonalBaselineToProfiles(
                updatedProf1, List.of(track2.getProfileId())
        );
        assertEquals(1, synced.size());
        PreferenceProfileDto prof2AfterSync = env.trackService.getProfileForTrack(track2.getId());
        assertEquals("深圳", prof2AfterSync.getHomeCity(), "同步基线后 Track #2 城市应更新");
        assertEquals("硕士", prof2AfterSync.getUserDegree(), "同步基线后 Track #2 学历应更新");
        assertEquals(List.of("管培生", "市场专员"), prof2AfterSync.getTargetRoles(), "同步基线绝不能覆盖 Track #2 专属目标岗位");

        // 4. 复制派生 & 删除校验（至少保留 1 个岗位）
        JobTrackDto track3 = env.trackService.duplicateTrack(track2.getId(), "市场管培备选");
        assertEquals(3, env.trackService.listTrackEntities().size());
        env.trackService.deleteTrack(track3.getId());
        env.trackService.deleteTrack(track2.getId());
        assertEquals(1, env.trackService.listTrackEntities().size());
        assertThrows(IllegalArgumentException.class, () -> env.trackService.deleteTrack(track1.getId()),
                "删除最后一个求职岗位必须被拒绝");
    }

    @Test
    void perTrackScoringIsolationAndWeightOnlyRecalculation() {
        TestEnv env = createTestEnv("track_scoring_isolation.db");

        // Track #1: Java 后端开发
        env.profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("Java后端工程师", "微服务架构师"))
                .targetLevels(List.of("MID"))
                .coreSkills(List.of("Java", "Spring Boot", "Redis", "MySQL", "Kafka"))
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(25)
                .hardFloorSalaryK(12)
                .homeCity("南宁")
                .userDegree("本科")
                .build());
        JobTrackEntity track1 = env.trackService.ensureDefaultTrackExists();
        PreferenceProfileDto prof1 = env.trackService.getProfileForTrack(track1.getId());

        // Track #2: 电商运营主管
        JobTrackDto track2 = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营主管")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("电商运营", "抖音运营"))
                .inheritBaseline(true)
                .build());
        PreferenceProfileDto prof2 = env.trackService.getProfileForTrack(track2.getId());
        prof2.setTargetRoles(List.of("电商运营主管", "抖音运营"));
        prof2.setCoreSkills(List.of("抖音直播", "投放ROI", "私域流量", "活动策划"));
        prof2.setExpectedSalaryMinK(15);
        prof2.setExpectedSalaryMaxK(25);
        prof2.setHardFloorSalaryK(12);
        prof2 = env.profileService.saveProfileById(track2.getProfileId(), prof2, false).profile();

        // 同一条电商运营岗位，在两轨分别打分
        BossJobDataEntity ecommerceJob = new BossJobDataEntity();
        ecommerceJob.setId(101L);
        ecommerceJob.setEncryptId("enc_ecom_101");
        ecommerceJob.setCompanyName("星辰新消费科技");
        ecommerceJob.setJobName("电商运营主管");
        ecommerceJob.setSalary("18-24K");
        ecommerceJob.setLocation("南宁·青秀区");
        ecommerceJob.setExperience("3-5年");
        ecommerceJob.setDegree("本科");
        ecommerceJob.setCompanyScale("100-499人");
        ecommerceJob.setFinancingStage("A轮");
        ecommerceJob.setJobDescription("负责抖音直播投放ROI提升、私域流量运营与月度活动策划复盘，双休五险一金。");
        ecommerceJob.setDeliveryStatus("未投递");
        ecommerceJob.setTrackIdsJson("[" + track1.getId() + "," + track2.getId() + "]");

        BossJobDataEntity onlyTrack1 = new BossJobDataEntity();
        onlyTrack1.setId(102L);
        onlyTrack1.setEncryptId("enc_single_102");
        onlyTrack1.setTrackIdsJson("[" + track1.getId() + "]");
        when(env.mockBossService.listAllBossJobs()).thenReturn(List.of(ecommerceJob, onlyTrack1));

        int scored1 = env.scoringService.rescoreAllJobs(ScoringModels.PLATFORM_BOSS, prof1, track1.getId());
        int scored2 = env.scoringService.rescoreAllJobs(ScoringModels.PLATFORM_BOSS, prof2, track2.getId());
        assertEquals(2, scored1);
        assertEquals(1, scored2);
        assertEquals(0, env.evaluationMapper.selectCount(new QueryWrapper<JobEvaluationEntity>()
                .eq("job_key", "enc_single_102").eq("track_id", track2.getId())));

        List<JobEvaluationEntity> rows = env.evaluationMapper.selectList(
                new QueryWrapper<JobEvaluationEntity>()
                        .eq("platform", ScoringModels.PLATFORM_BOSS)
                        .eq("job_key", "enc_ecom_101")
                        .eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN)
        );
        assertEquals(2, rows.size(), "同一岗位在不同求职岗位下必须存两条独立评分快照");

        JobEvaluationEntity eval1 = rows.stream().filter(r -> track1.getId().equals(r.getTrackId())).findFirst().orElseThrow();
        JobEvaluationEntity eval2 = rows.stream().filter(r -> track2.getId().equals(r.getTrackId())).findFirst().orElseThrow();
        assertTrue(eval2.getTotalScore() > eval1.getTotalScore() + 5.0,
                "电商运营岗位在电商运营轨应显著高于 Java 后端轨（eval2=" + eval2.getTotalScore() + ", eval1=" + eval1.getTotalScore() + "）");

        // 写入两条 AI_DEEP 记录并测试 markAiDeepReportsStale 严格按 track_id 隔离
        for (Long tid : List.of(track1.getId(), track2.getId())) {
            JobEvaluationEntity aiEval = new JobEvaluationEntity();
            aiEval.setPlatform(ScoringModels.PLATFORM_BOSS);
            aiEval.setSourceRowId(101L);
            aiEval.setJobKey("enc_ecom_101");
            aiEval.setEvalStage(ScoringModels.STAGE_AI_DEEP);
            aiEval.setTrackId(tid);
            aiEval.setProfileInputHash("legacy-hash-before-update");
            aiEval.setTotalScore(80.0);
            aiEval.setGrade("A");
            aiEval.setStaleFlag(0);
            aiEval.setAnalyzedAt(LocalDateTime.now());
            env.evaluationMapper.insert(aiEval);
        }

        // 仅修改 Track #2 权重并调用重算与标旧
        Map<String, Integer> customStars = new LinkedHashMap<>(prof2.getDimensionStars());
        customStars.put("salary_fit", 10);
        prof2.setDimensionStars(customStars);
        PreferenceProfileDto savedProf2 = env.profileService.saveProfileById(track2.getProfileId(), prof2, false).profile();
        int recalc2 = env.scoringService.recalculateWeightsOnly(savedProf2, track2.getId());
        assertEquals(1, recalc2, "仅权重重算应只重算 Track #2 的 1 条记录");

        int staleCount = env.scoringService.markAiDeepReportsStale(savedProf2, track2.getId());
        assertEquals(1, staleCount);

        JobEvaluationEntity ai1After = env.evaluationMapper.selectOne(new QueryWrapper<JobEvaluationEntity>()
                .eq("job_key", "enc_ecom_101").eq("eval_stage", ScoringModels.STAGE_AI_DEEP).eq("track_id", track1.getId()));
        JobEvaluationEntity ai2After = env.evaluationMapper.selectOne(new QueryWrapper<JobEvaluationEntity>()
                .eq("job_key", "enc_ecom_101").eq("eval_stage", ScoringModels.STAGE_AI_DEEP).eq("track_id", track2.getId()));
        assertEquals(0, ai1After.getStaleFlag(), "Track #2 变更绝不能把 Track #1 的 AI 报告标旧");
        assertEquals(1, ai2After.getStaleFlag(), "Track #2 变更应仅把 Track #2 的 AI 报告标旧");
    }

    @Test
    void sixTierResumeRoutingTrackBoundStrictImageIsolationAndResumeDeleteCleanup() throws Exception {
        TestEnv env = createTestEnv("track_resume_routing.db");

        env.profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("Java后端"))
                .coreSkills(List.of("Java"))
                .homeCity("南宁")
                .build());
        JobTrackEntity track1 = env.trackService.ensureDefaultTrackExists();

        // 上传两份母版简历：Resume A 有图片，Resume B 无图片
        Long resumeAId = env.resumeService.uploadResume(
                new MockMultipartFile("file", "Java后端母版.md", "text/markdown",
                        "# Java后端架构师\n8年高并发分布式实战".getBytes(StandardCharsets.UTF_8)),
                null, false, false
        ).resume().getId();
        env.resumeService.uploadResumeImage(
                resumeAId, new MockMultipartFile("file", "java_resume.png", "image/png", createTinyPngBytes())
        );
        env.resumeService.activateResume(resumeAId);
        env.bossConfigEntity.setDefaultResumeId(resumeAId);

        Long resumeBId = env.resumeService.uploadResume(
                new MockMultipartFile("file", "电商运营母版.md", "text/markdown",
                        "# 电商运营主管\n负责抖音直播与天猫大促".getBytes(StandardCharsets.UTF_8)),
                null, false, false
        ).resume().getId();

        // 绑定 Track #1 -> Resume A，新建 Track #2 -> Resume B（无图）
        env.trackService.updateTrack(track1.getId(), UpdateJobTrackRequest.builder()
                .resumeId(resumeAId)
                .sayHiOverride("您好，我专注 Java 后端高并发架构")
                .build());
        JobTrackDto track2 = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营主管")
                .resumeId(resumeBId)
                .sayHiOverride("您好，我有多年抖音直播与电商 ROI 操盘经验")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("电商运营"))
                .applyResumeDraft(false)
                .build());

        // 1. Track #1 路由命中 SOURCE_TRACK_BOUND，带专属开场白 + Resume A 图片
        var snap1 = env.resolutionService.resolve(
                ResumeResolutionService.ResumeContext.forJobAndTrack("boss", 201L, track1.getId(), "Java后端", "Java高级开发")
        );
        assertEquals(ResumeResolutionService.SOURCE_TRACK_BOUND, snap1.source());
        assertEquals(resumeAId, snap1.resumeId());
        assertEquals("您好，我专注 Java 后端高并发架构", snap1.directGreetingText());
        assertTrue(snap1.hasImage());

        // 2. Track #2 路由命中 SOURCE_TRACK_BOUND，带电商开场白，且因 Resume B 无图绝不串发 Resume A 图片！
        var snap2 = env.resolutionService.resolve(
                ResumeResolutionService.ResumeContext.forJobAndTrack("boss", 202L, track2.getId(), "电商运营", "电商运营主管")
        );
        assertEquals(ResumeResolutionService.SOURCE_TRACK_BOUND, snap2.source());
        assertEquals(resumeBId, snap2.resumeId());
        assertEquals("您好，我有多年抖音直播与电商 ROI 操盘经验", snap2.directGreetingText());
        assertFalse(snap2.hasImage(), "绑定了无图母版简历的求职岗位绝不能回退发送平台/全局默认图片，防止错发简历");

        // 3. 显式指定 resumeId 优先级高于 TRACK_BOUND
        var explicitSnap = env.resolutionService.resolve(
                new ResumeResolutionService.ResumeContext(resumeAId, "boss", 202L, "电商运营", "电商运营主管", String.valueOf(track2.getId()))
        );
        assertEquals(ResumeResolutionService.SOURCE_EXPLICIT, explicitSnap.source());
        assertEquals(resumeAId, explicitSnap.resumeId());

        // 4. 删除 Resume B 后，job_track.resume_id 必须自动置空，再次解析平滑回退到 PLATFORM_DEFAULT (Resume A)
        env.resumeService.deleteResume(resumeBId);
        JobTrackEntity track2AfterDelete = env.trackMapper.selectById(track2.getId());
        assertNull(track2AfterDelete.getResumeId(), "删除母版简历后必须自动解除 job_track.resume_id 绑定");

        var fallbackSnap = env.resolutionService.resolve(
                ResumeResolutionService.ResumeContext.forJobAndTrack("boss", 202L, track2.getId(), "电商运营", "电商运营主管")
        );
        assertEquals(ResumeResolutionService.SOURCE_PLATFORM_DEFAULT, fallbackSnap.source());
        assertEquals(resumeAId, fallbackSnap.resumeId());

        env.trackService.updateTrack(track1.getId(), UpdateJobTrackRequest.builder()
                .clearResume(true).sayHiOverride(" ").build());
        assertNull(env.trackMapper.selectById(track1.getId()).getResumeId());
        assertNull(env.trackMapper.selectById(track1.getId()).getSayHiOverride());
        assertNull(env.trackService.getProfileForTrack(track1.getId()).getActiveResumeId());
    }

    @Test
    void suggestionsAndDismissalsUseTheSameDirectionAsDelivery() throws Exception {
        TestEnv env = createTestEnv("scoped_suggestions.db");
        JobTrackDto primary = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("物流运营").platforms(List.of("boss")).build());
        JobTrackDto other = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("生产运营").platforms(List.of("boss")).build());
        Long motherId = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("母版").structuredMarkdown("## 经历\n负责物流流程优化").build()).resume().getId();

        var legacy = env.resumeService.saveJobSuggestion(motherId, suggestionForTrack(null, "历史开场白"));
        var first = env.resumeService.saveJobSuggestion(motherId, suggestionForTrack(primary.getId(), "方向 A 的开场白"));
        var second = env.resumeService.saveJobSuggestion(motherId, suggestionForTrack(other.getId(), "方向 B 的开场白"));

        assertEquals(legacy.resume().getId(), env.resumeService.findTailoredResumeForJob("boss", 123L).getId());
        assertNotEquals(first.resume().getId(), second.resume().getId());
        var b = ResumeResolutionService.ResumeContext.forJobAndTrack("boss", 123L, other.getId(), null, null);
        assertEquals("方向 B 的开场白", env.resolutionService.resolve(b).directGreetingText());
        assertEquals(other.getId(), second.resume().getTargetTrackId());

        env.resumeService.deleteResume(first.resume().getId());
        assertFalse(env.resumeService.importJobSuggestion(motherId, suggestionForTrack(primary.getId(), "不恢复已删除档案")));
        assertFalse(env.resumeMapper.isTailorDismissed("boss", 123L, other.getId()));
        assertEquals(second.resume().getId(), env.resolutionService.resolve(b).resumeId());

        env.trackService.deleteTrack(other.getId());
        assertThrows(IllegalArgumentException.class, () -> env.resolutionService.resolve(b));
    }

    private static ResumeModels.SaveTailoredResumeRequest suggestionForTrack(Long trackId, String greeting) {
        return ResumeModels.SaveTailoredResumeRequest.builder()
                .targetPlatform("boss").targetJobId(123L).targetTrackId(trackId)
                .tailoredMarkdown("## 经历\n优化物流流程").summaryText(greeting).build();
    }

    @Test
    void platformSwitchControlsBossAutomaticGreetings() {
        TestEnv env = createTestEnv("auto_greet_switch.db");
        JobTrackEntity track = env.trackService.ensureDefaultTrackExists();
        BossConfig config = new BossConfig();
        track.setAutoGreet(1);
        config.setAutoGreet(false);
        assertFalse(env.trackService.buildRuntimeBossConfig(config, track, null).getAutoGreet());

        track.setAutoGreet(0);
        config.setAutoGreet(true);
        assertTrue(env.trackService.buildRuntimeBossConfig(config, track, null).getAutoGreet());

        var json = new com.fasterxml.jackson.databind.ObjectMapper()
                .valueToTree(JobTrackDto.builder().isDefault(true).build());
        assertTrue(json.path("isDefault").asBoolean());
        assertFalse(json.has("default"));
    }

    @Test
    void serialRotationOrderingFairBudgetSlicingAndUnionTrackIdsJson() {
        TestEnv env = createTestEnv("track_rotation.db");

        env.profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("Java后端"))
                .homeCity("南宁")
                .build());
        JobTrackEntity t1 = env.trackService.ensureDefaultTrackExists();
        env.trackService.updateTrack(t1.getId(), UpdateJobTrackRequest.builder()
                .platforms(List.of("boss"))
                .quotaWeight(3)
                .priority(10)
                .build());

        JobTrackDto t2 = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营")
                .platforms(List.of("boss"))
                .quotaWeight(2)
                .priority(20)
                .build());

        JobTrackDto t3Paused = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("已暂停方向")
                .enabled(false)
                .platforms(List.of("boss"))
                .quotaWeight(1)
                .priority(5)
                .build());

        // 1. 仅启用且勾选 boss 的轨道进入串行队列，按 last_run_at NULLS FIRST, priority ASC 排序
        List<JobTrackEntity> initialOrder = env.trackService.listEnabledTracksForPlatform("boss");
        assertEquals(2, initialOrder.size(), "已暂停岗位不应进入自动轮转队列");
        assertEquals(t1.getId(), initialOrder.get(0).getId());
        assertEquals(t2.getId(), initialOrder.get(1).getId());
        assertFalse(initialOrder.stream().anyMatch(t -> t.getId().equals(t3Paused.getId())));

        // 2. t1 执行完成后标记 last_run_at，下一轮 t2（从未跑过）自动排到最前，实现公平轮转防饥饿
        env.trackService.markTrackRunCompleted(t1.getId());
        List<JobTrackEntity> nextOrder = env.trackService.listEnabledTracksForPlatform("boss");
        assertEquals(t2.getId(), nextOrder.get(0).getId(), "最久未执行的岗位应优先轮转");
        assertEquals(t1.getId(), nextOrder.get(1).getId());

        // 3. 公平反爬预算切分：3:2 权重分 15 额度 -> 不超总上限且无轨道饥饿
        Map<Long, Integer> budgets = JobTrackService.allocateFairBudgets(initialOrder, 15);
        assertEquals(2, budgets.size());
        assertTrue(budgets.get(t1.getId()) >= budgets.get(t2.getId()));
        assertTrue(budgets.get(t2.getId()) >= 1);
        assertEquals(15, budgets.values().stream().mapToInt(Integer::intValue).sum());

        // 紧额度场景：3 条轨道分 2 额度，绝不超总上限 2
        JobTrackEntity syntheticT3 = new JobTrackEntity();
        syntheticT3.setId(99L);
        syntheticT3.setQuotaWeight(1);
        Map<Long, Integer> tightBudgets = JobTrackService.allocateFairBudgets(
                List.of(initialOrder.get(0), initialOrder.get(1), syntheticT3), 2
        );
        assertEquals(Map.of(t1.getId(), 1, t2.getId(), 1, 99L, 0), tightBudgets);
        assertEquals(Map.of(t1.getId(), 1, t2.getId(), 0), JobTrackService.allocateFairBudgets(initialOrder, 1));
        assertEquals(Map.of(t1.getId(), 0, t2.getId(), 1), JobTrackService.allocateFairBudgets(nextOrder, 1));
        assertEquals(Map.of(t1.getId(), 0, t2.getId(), 0), JobTrackService.allocateFairBudgets(initialOrder, 0));

        // 4. track_ids_json 幂等并集合并（绝不丢旧轨、绝不产生重复 ID）
        String m1 = JobTrackService.mergeTrackIdsJson(null, 1L);
        assertEquals("[1]", m1);
        String m2 = JobTrackService.mergeTrackIdsJson(m1, 2L);
        assertEquals("[1,2]", m2);
        String m3 = JobTrackService.mergeTrackIdsJson(m2, 1L);
        assertEquals("[1,2]", m3);
        assertEquals(List.of(1L, 2L), JobTrackService.parseTrackIds(m3));
    }

    @Test
    void runtimeConfigMapsSalaryAndCityCodesAcrossAllFourPlatforms() {
        TestEnv env = createTestEnv("track_runtime_mapping.db");

        // 配置四平台字典桩
        BossOptionEntity szBossCity = new BossOptionEntity();
        szBossCity.setType("city");
        szBossCity.setName("深圳");
        szBossCity.setCode("101280600");
        BossOptionEntity bossSal1 = new BossOptionEntity();
        bossSal1.setType("salary");
        bossSal1.setName("10-20K");
        bossSal1.setCode("405");
        BossOptionEntity bossSal2 = new BossOptionEntity();
        bossSal2.setType("salary");
        bossSal2.setName("20-50K");
        bossSal2.setCode("406");
        BossOptionEntity bossFullTime = new BossOptionEntity();
        bossFullTime.setType("jobType");
        bossFullTime.setName("全职");
        bossFullTime.setCode("1901");

        when(env.mockBossService.normalizeCityToName("深圳市")).thenReturn("深圳");
        when(env.mockBossService.normalizeCityToName("未知星球")).thenReturn("未知星球");
        when(env.mockBossService.findOptionByTypeAndName("city", "深圳")).thenReturn(szBossCity);
        when(env.mockBossService.getOptionsByType("salary")).thenReturn(List.of(bossSal1, bossSal2));
        when(env.mockBossService.toCodes("salary", List.of("10-20K", "20-50K"))).thenReturn(List.of("405", "406"));
        when(env.mockBossService.toCodes("degree", List.of("本科"))).thenReturn(List.of("203"));
        when(env.mockBossService.findOptionByTypeAndName("jobType", "全职")).thenReturn(bossFullTime);

        LiepinService mockLiepin = mock(LiepinService.class);
        when(mockLiepin.getCodeByTypeAndName("city", "深圳")).thenReturn("050090");

        ZhilianService mockZhilian = mock(ZhilianService.class);
        when(mockZhilian.getCodeByTypeAndName("city", "深圳")).thenReturn("765");

        Job51Service mockJob51 = mock(Job51Service.class);
        Job51OptionEntity j51Area = new Job51OptionEntity();
        j51Area.setType("jobArea");
        j51Area.setName("深圳");
        j51Area.setCode("040000");
        Job51OptionEntity j51Sal1 = new Job51OptionEntity();
        j51Sal1.setType("salary");
        j51Sal1.setName("1.5-2万");
        j51Sal1.setCode("08");
        Job51OptionEntity j51Sal2 = new Job51OptionEntity();
        j51Sal2.setType("salary");
        j51Sal2.setName("2-3万");
        j51Sal2.setCode("09");
        when(mockJob51.getOptionsByType("jobArea")).thenReturn(List.of(j51Area));
        when(mockJob51.getOptionsByType("salary")).thenReturn(List.of(j51Sal1, j51Sal2));

        env.trackService.setPlatformServicesForTesting(env.mockBossService, mockLiepin, mockZhilian, mockJob51);

        JobTrackEntity track = new JobTrackEntity();
        track.setId(2L);
        track.setName("AI产品经理");
        track.setSearchKeywordsJson("[\"AI产品经理\",\"大模型产品\"]");
        track.setSayHiOverride("您好，关注AI产品机会");

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .homeCity("深圳市")
                .expectedSalaryMinK(18)
                .expectedSalaryMaxK(30)
                .jobType("全职")
                .preferredDegrees(List.of("本科"))
                .filterDeadHr(true)
                .build();

        // 1. Boss 运行时编码映射
        BossConfig baseBoss = new BossConfig();
        baseBoss.setCityCode(List.of("101300100"));
        baseBoss.setSalary(List.of("404"));
        baseBoss.setAutoGreet(true);
        BossConfig rtBoss = env.trackService.buildRuntimeBossConfig(baseBoss, track, profile);
        assertEquals(List.of("AI产品经理", "大模型产品"), rtBoss.getKeywords());
        assertEquals(List.of("101280600"), rtBoss.getCityCode(), "Boss 城市必须转为字典编码而非中文");
        assertEquals(List.of("405", "406"), rtBoss.getSalary(), "Boss 薪资必须按岗位期望区间映射为编码列表");
        assertEquals(List.of("203"), rtBoss.getDegree());
        assertEquals("1901", rtBoss.getJobType());
        assertEquals(baseBoss.getSayHi(), rtBoss.getSayHi());
        assertTrue(rtBoss.getAutoGreet());

        // 显式填写的城市未命中字典时：退回全国纯采集并强制关闭自动打招呼，绝不静默沿用旧城市发错消息
        PreferenceProfileDto unknownCityProf = PreferenceProfileDto.builder().homeCity("未知星球").build();
        BossConfig rtBossFallback = env.trackService.buildRuntimeBossConfig(baseBoss, track, unknownCityProf);
        assertEquals(List.of(BossService.NATIONWIDE_CITY_CODE), rtBossFallback.getCityCode());
        assertFalse(rtBossFallback.getAutoGreet());

        // 2. 猎聘运行时编码与 min$max 映射
        LiepinConfig baseLp = new LiepinConfig();
        baseLp.setCityCode("410");
        baseLp.setAutoDeliver(true);
        LiepinConfig rtLp = env.trackService.buildRuntimeLiepinConfig(baseLp, track, profile);
        assertEquals("050090", rtLp.getCityCode());
        assertEquals("18$30", rtLp.getSalary());
        assertTrue(rtLp.getAutoDeliver());

        // 3. 智联运行时编码与月薪元范围映射
        ZhilianConfig baseZl = new ZhilianConfig();
        baseZl.setCityCode("0");
        baseZl.setAutoDeliver(true);
        ZhilianConfig rtZl = env.trackService.buildRuntimeZhilianConfig(baseZl, track, profile);
        assertEquals("765", rtZl.getCityCode());
        assertEquals("18000,30000", rtZl.getSalary());
        assertTrue(rtZl.getAutoDeliver());

        // 4. 51job 运行时地区码与多档薪资编码映射
        Job51Config baseJ51 = new Job51Config();
        baseJ51.setJobArea(List.of("020000"));
        baseJ51.setAutoDeliver(true);
        Job51Config rtJ51 = env.trackService.buildRuntimeJob51Config(baseJ51, track, profile);
        assertEquals(List.of("040000"), rtJ51.getJobArea());
        assertEquals(List.of("08", "09"), rtJ51.getSalary());
        assertTrue(rtJ51.getAutoDeliver());

        // 5. 猎聘 / 智联 / 51job 在显式配置了未命中字典的城市时退回全国，绝不静默误采平台旧默认城市（如上海）
        LiepinConfig fallbackLp = env.trackService.buildRuntimeLiepinConfig(baseLp, track, unknownCityProf);
        ZhilianConfig fallbackZl = env.trackService.buildRuntimeZhilianConfig(baseZl, track, unknownCityProf);
        Job51Config fallbackJ51 = env.trackService.buildRuntimeJob51Config(baseJ51, track, unknownCityProf);
        assertEquals("", fallbackLp.getCityCode());
        assertEquals("0", fallbackZl.getCityCode());
        assertEquals(List.of(), fallbackJ51.getJobArea());
        assertFalse(fallbackLp.getAutoDeliver());
        assertFalse(fallbackZl.getAutoDeliver());
        assertFalse(fallbackJ51.getAutoDeliver());
    }

    @Test
    void activeCountExcludesClosedJobsGetTrackDtoKeepsCountsAndPersonalBaselineSyncsAllTracks() {
        TestEnv env = createTestEnv("track_active_count_baseline.db");
        env.trackService.setPlatformServicesForTesting(env.mockBossService, null, null, null);

        env.profileService.saveProfile(PreferenceProfileDto.builder()
                .targetRoles(List.of("Java后端"))
                .coreSkills(List.of("Java"))
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(25)
                .homeCity("南宁")
                .userDegree("本科")
                .build());
        JobTrackEntity track1 = env.trackService.ensureDefaultTrackExists();

        JobTrackDto track2 = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("电商运营"))
                .inheritBaseline(true)
                .build());
        PreferenceProfileDto prof2 = env.trackService.getProfileForTrack(track2.getId());
        prof2.setHomeCity("深圳");
        prof2.setExpectedSalaryMinK(12);
        prof2.setExpectedSalaryMaxK(20);
        prof2.setCoreSkills(List.of("抖音直播", "私域"));
        env.profileService.saveProfileById(track2.getProfileId(), prof2, false);

        // 构造 2 条岗位：1 条有效在招，1 条平台已停招（CLOSED_CONFIRMED）
        BossJobDataEntity activeJob = new BossJobDataEntity();
        activeJob.setId(301L);
        activeJob.setEncryptId("enc_active_301");
        activeJob.setJobName("Java开发");
        activeJob.setObservationStatus(BossService.OBS_ACTIVE);
        activeJob.setTrackIdsJson("[" + track1.getId() + "]");

        BossJobDataEntity closedJob = new BossJobDataEntity();
        closedJob.setId(302L);
        closedJob.setEncryptId("enc_closed_302");
        closedJob.setJobName("已停招Java");
        closedJob.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        closedJob.setTrackIdsJson("[" + track1.getId() + "]");

        when(env.mockBossService.listAllBossJobs()).thenReturn(List.of(activeJob, closedJob));

        // 1. listTracks 与 getTrackDto 均只计入有效在招岗位（1 条），消除 0 岗覆盖与已停招虚高
        JobTrackDto detailDto = env.trackService.getTrackDto(track1.getId());
        assertEquals(1L, detailDto.getMatchedJobCount(), "详情接口必须携带真实有效在招数且剔除已停招岗位");

        // 2. 更新个人共享基线（不覆盖异地城市）：学历同步全轨，但 Track #2 保留深圳与自有薪资/技能
        env.profileService.updatePersonalBaselineAcrossProfiles(
                UpdatePersonalBaselineRequest.builder()
                        .userDegree("硕士")
                        .homeCity("杭州")
                        .remotePreference("PREFER_REMOTE")
                        .applyCityToAllTracks(false)
                        .hardVetoRules(HardVetoRules.builder()
                                .vetoBlacklist(true)
                                .vetoOutsource(true)
                                .vetoHeadhunter(true)
                                .vetoSingleRest(true)
                                .build())
                        .unseenWarnDays(5)
                        .unseenDemoteDays(10)
                        .build(),
                List.of(track1.getProfileId(), track2.getProfileId())
        );
        PreferenceProfileDto t2AfterKeepCity = env.trackService.getProfileForTrack(track2.getId());
        assertEquals("硕士", t2AfterKeepCity.getUserDegree());
        assertEquals("深圳", t2AfterKeepCity.getHomeCity(), "未勾选覆盖城市时应保留各岗自设异地城市");
        assertEquals("PREFER_REMOTE", t2AfterKeepCity.getRemotePreference());
        assertTrue(t2AfterKeepCity.getHardVetoRules().isVetoHeadhunter());
        assertEquals(List.of("抖音直播", "私域"), t2AfterKeepCity.getCoreSkills());
        assertEquals(12, t2AfterKeepCity.getExpectedSalaryMinK());

        // 3. 勾选覆盖全部岗位城市后，Track #2 城市同步为杭州，仍不碰技能与薪资
        env.profileService.updatePersonalBaselineAcrossProfiles(
                UpdatePersonalBaselineRequest.builder()
                        .userDegree("硕士")
                        .homeCity("杭州")
                        .applyCityToAllTracks(true)
                        .build(),
                List.of(track1.getProfileId(), track2.getProfileId())
        );
        PreferenceProfileDto t2AfterCitySync = env.trackService.getProfileForTrack(track2.getId());
        assertEquals("杭州", t2AfterCitySync.getHomeCity());
        assertEquals(List.of("抖音直播", "私域"), t2AfterCitySync.getCoreSkills());
    }

    @Test
    void newTracksDefaultToAllFourPlatformsAndPlatformBindingsSupportMultiSingleAndEmptySelection() {
        TestEnv env = createTestEnv("track_platform_bindings.db");

        JobTrackEntity t1 = env.trackService.ensureDefaultTrackExists();
        assertTrue(env.trackService.getTrackDto(t1.getId()).isBaselineOnly());
        assertTrue(env.trackService.resolveExecutionTracks("boss", null).isEmpty());
        env.trackService.updatePlatformBindings("boss", List.of(t1.getId()));
        assertTrue(env.trackService.getTrackDto(t1.getId()).getPlatforms().isEmpty());
        env.trackService.updateTrack(t1.getId(), UpdateJobTrackRequest.builder()
                .name("自定义方向").searchKeywords(List.of("美术")).platforms(JobTrackModels.ALL_PLATFORMS).build());
        JobTrackDto t2 = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("AI产品")
                .searchKeywords(List.of("AI产品经理"))
                .build());

        // 1. 新建岗位未显式指定平台时默认全选 4 个商业招聘平台（央国企招聘按需手动勾选）
        assertEquals(JobTrackModels.DEFAULT_COMMERCIAL_PLATFORMS, t2.getPlatforms(), "新建岗位默认应全选 4 个商业招聘平台");
        assertEquals(2, env.trackService.resolveExecutionTracks("boss", null).size());
        assertEquals(2, env.trackService.resolveExecutionTracks("liepin", null).size());

        // 2. 在 Boss 平台切换为单选 t2
        env.trackService.updatePlatformBindings("boss", List.of(t2.getId()));
        List<JobTrackEntity> bossSingle = env.trackService.resolveExecutionTracks("boss", null);
        assertEquals(1, bossSingle.size());
        assertEquals(t2.getId(), bossSingle.get(0).getId());
        // 不影响其他平台挂载
        assertEquals(2, env.trackService.resolveExecutionTracks("liepin", null).size());

        // 3. 允许在 Boss 平台全取消（0 选），且绝不偷偷回退默认主岗
        env.trackService.updatePlatformBindings("boss", List.of());
        assertTrue(env.trackService.resolveExecutionTracks("boss", null).isEmpty(), "全取消后自动扫描列表必须为空");
        assertFalse(env.trackService.hasExecutableTrack("boss", null));
        assertFalse(env.trackService.hasExecutableTrack("boss", t1.getId()), "手动定向也须绑定当前平台");
        assertTrue(env.trackService.hasExecutableTrack("liepin", t1.getId()));

        // 4. 一键全选恢复全部岗位
        env.trackService.updatePlatformBindings("boss", List.of(t1.getId(), t2.getId()));
        assertEquals(2, env.trackService.resolveExecutionTracks("boss", null).size());
        assertTrue(env.trackService.hasExecutableTrack("boss", t2.getId()));
        env.trackService.updateTrack(t2.getId(), UpdateJobTrackRequest.builder().enabled(false).build());
        assertFalse(env.trackService.hasExecutableTrack("boss", t2.getId()), "暂停方向不可手动采集");

        // 5. 回归：仅绑定单平台（如 ["boss"]）的岗位取消勾选后 platforms_json 变为 "[]"，
        //    toDto()/listTracks() 绝不能回填全部平台导致界面无法取消勾选
        JobTrackDto bossOnly = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("仅Boss岗")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("算法"))
                .build());
        assertEquals(List.of("boss"), bossOnly.getPlatforms());

        List<JobTrackDto> afterUnbind = env.trackService.updatePlatformBindings("boss", List.of(t1.getId()));
        JobTrackDto unboundDto = afterUnbind.stream()
                .filter(d -> d.getId().equals(bossOnly.getId()))
                .findFirst()
                .orElseThrow();
        assertTrue(unboundDto.getPlatforms().isEmpty(), "仅绑单平台的岗位取消后 DTO platforms 必须保持为空列表");

        List<JobTrackDto> reloaded = env.trackService.listTracks("boss");
        JobTrackDto reloadedDto = reloaded.stream()
                .filter(d -> d.getId().equals(bossOnly.getId()))
                .findFirst()
                .orElseThrow();
        assertTrue(reloadedDto.getPlatforms().isEmpty(), "重新拉取岗位列表时空平台集合也必须保持为空");

        // 再次勾选即可恢复绑定
        List<JobTrackDto> afterRebind = env.trackService.updatePlatformBindings("boss", List.of(t1.getId(), bossOnly.getId()));
        JobTrackDto reboundDto = afterRebind.stream()
                .filter(d -> d.getId().equals(bossOnly.getId()))
                .findFirst()
                .orElseThrow();
        assertEquals(List.of("boss"), reboundDto.getPlatforms());
    }

    @Test
    void retiresDemoWithoutDeletingDefaultProfileAndKeepsEditedDemo() {
        List<String> demo = List.of("大模型", "Python", "Golang", "Java");
        TestEnv env = createTestEnv("unused_demo.db");
        env.profileService.createProfile(PreferenceProfileDto.builder().targetRoles(demo).coreSkills(demo)
                .resumeText("请在「求职偏好」或此处填写你的真实技术栈、项目经验与核心优势，AI 将基于该背景生成定制打招呼语与岗位深度研判。")
                .build(), true);
        var original = env.trackService.ensureDefaultTrackExists();

        assertTrue(env.trackService.retireUnusedDefaultDemo(demo));
        var defaultDto = env.trackService.getTrackDto(original.getId());
        assertTrue(defaultDto.isBaselineOnly());
        assertEquals(original.getProfileId(), defaultDto.getProfileId());
        assertEquals(original.getId(), env.trackService.resolveTrackIdOrDefault(null));
        assertTrue(defaultDto.getSearchKeywords().isEmpty());
        assertTrue(env.trackService.getProfileForTrack(original.getId()).getCoreSkills().isEmpty());
        assertTrue(env.trackService.getProfileForTrack(original.getId()).getResumeText().isBlank());

        TestEnv edited = createTestEnv("edited_demo.db");
        edited.profileService.createProfile(PreferenceProfileDto.builder().targetRoles(demo).build(), true);
        var configured = edited.trackService.ensureDefaultTrackExists();
        var profile = edited.trackService.getProfileForTrack(configured.getId());
        profile.setHomeCity("南宁");
        edited.profileService.saveProfileById(configured.getProfileId(), profile, false);

        assertFalse(edited.trackService.retireUnusedDefaultDemo(demo));
        assertEquals("大模型", edited.trackService.getTrackDto(configured.getId()).getName());
        assertEquals("南宁", edited.trackService.getProfileForTrack(configured.getId()).getHomeCity());
    }

    @Test
    void trackDtoExposesSyncedPlatformExpectationSourcesAndSyncsEnabledOnPlatformUpdate() {
        TestEnv env = createTestEnv("track_synced_sources.db");

        JobTrackDto customTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("ai")
                .platforms(List.of())
                .searchKeywords(List.of("ai", "ai视频"))
                .build());
        JobTrackDto opsTrack = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("运维工程师")
                .platforms(List.of("boss"))
                .searchKeywords(List.of("运维工程师"))
                .build());

        LocalDateTime now = LocalDateTime.now();
        PlatformExpectationBindingEntity activeBoss = new PlatformExpectationBindingEntity();
        activeBoss.setPlatform("boss");
        activeBoss.setExpectId("exp_ops_1");
        activeBoss.setExpectLabel("运维工程师 · 上海 · 15-25K");
        activeBoss.setPositionName("运维工程师");
        activeBoss.setCityName("上海");
        activeBoss.setSalaryDesc("15-25K");
        activeBoss.setTrackId(opsTrack.getId());
        activeBoss.setEnabled(1);
        activeBoss.setRemovedOnPlatform(0);
        activeBoss.setDismissed(0);
        activeBoss.setCreatedAt(now);
        activeBoss.setUpdatedAt(now);
        env.expectationBindingMapper.insert(activeBoss);

        PlatformExpectationBindingEntity removedBoss = new PlatformExpectationBindingEntity();
        removedBoss.setPlatform("boss");
        removedBoss.setExpectId("exp_ops_removed");
        removedBoss.setExpectLabel("旧运维 · 上海");
        removedBoss.setPositionName("旧运维");
        removedBoss.setTrackId(opsTrack.getId());
        removedBoss.setEnabled(0);
        removedBoss.setRemovedOnPlatform(1);
        removedBoss.setDismissed(0);
        removedBoss.setCreatedAt(now);
        removedBoss.setUpdatedAt(now);
        env.expectationBindingMapper.insert(removedBoss);

        PlatformExpectationBindingEntity dismissedBoss = new PlatformExpectationBindingEntity();
        dismissedBoss.setPlatform("boss");
        dismissedBoss.setExpectId("exp_ops_dismissed");
        dismissedBoss.setExpectLabel("已忽略期望");
        dismissedBoss.setTrackId(opsTrack.getId());
        dismissedBoss.setEnabled(0);
        dismissedBoss.setRemovedOnPlatform(0);
        dismissedBoss.setDismissed(1);
        dismissedBoss.setCreatedAt(now);
        dismissedBoss.setUpdatedAt(now);
        env.expectationBindingMapper.insert(dismissedBoss);

        List<JobTrackDto> listed = env.trackService.listTracks(null);
        JobTrackDto customDto = listed.stream().filter(d -> d.getId().equals(customTrack.getId())).findFirst().orElseThrow();
        JobTrackDto opsDto = listed.stream().filter(d -> d.getId().equals(opsTrack.getId())).findFirst().orElseThrow();

        // 纯关键词自定义方向无平台自选期望来源，且显式空平台列表保留为空
        assertTrue(customDto.getSyncedExpectations().isEmpty());
        assertTrue(customDto.getPlatforms().isEmpty());

        // 平台导入方向返回非 dismissed 期望，活跃期望排在已删除期望之前
        assertEquals(2, opsDto.getSyncedExpectations().size());
        assertEquals("boss", opsDto.getSyncedExpectations().get(0).getPlatform());
        assertEquals("exp_ops_1", opsDto.getSyncedExpectations().get(0).getExpectId());
        assertEquals("运维工程师", opsDto.getSyncedExpectations().get(0).getPositionName());
        assertTrue(opsDto.getSyncedExpectations().get(0).isEnabled());
        assertFalse(opsDto.getSyncedExpectations().get(0).isRemovedOnPlatform());
        assertTrue(opsDto.getSyncedExpectations().get(1).isRemovedOnPlatform());
        assertFalse(opsDto.getSyncedExpectations().get(1).isEnabled());

        // 通过 updateTrack 取消 boss 挂载应同步关闭活跃自选期望；再次启用应恢复，但不误开 removed/dismissed 条目
        env.trackService.updateTrack(opsTrack.getId(), UpdateJobTrackRequest.builder()
                .platforms(List.of())
                .build());
        assertEquals(0, env.expectationBindingMapper.selectById(activeBoss.getId()).getEnabled());
        assertEquals(0, env.expectationBindingMapper.selectById(removedBoss.getId()).getEnabled());
        assertEquals(0, env.expectationBindingMapper.selectById(dismissedBoss.getId()).getEnabled());

        env.trackService.updateTrack(opsTrack.getId(), UpdateJobTrackRequest.builder()
                .platforms(List.of("boss"))
                .build());
        assertEquals(1, env.expectationBindingMapper.selectById(activeBoss.getId()).getEnabled());
        assertEquals(0, env.expectationBindingMapper.selectById(removedBoss.getId()).getEnabled());
        assertEquals(0, env.expectationBindingMapper.selectById(dismissedBoss.getId()).getEnabled());
    }

    @Test
    @SuppressWarnings("unchecked")
    void soeInheritsEnabledTracksByDefaultUntilExplicitlyCustomized() {
        TestEnv env = createTestEnv("soe_default_inherit.db");
        Map<String, String> kvStore = new LinkedHashMap<>();
        ConfigService mockConfig = mock(ConfigService.class);
        when(mockConfig.getConfigValue(anyString())).thenAnswer(inv -> kvStore.get(inv.getArgument(0)));
        doAnswer(inv -> {
            kvStore.put(inv.getArgument(0), inv.getArgument(1));
            return null;
        }).when(mockConfig).updateConfig(anyString(), anyString());
        ReflectionTestUtils.setField(env.trackService, "configService", mockConfig);

        env.trackService.ensureDefaultTrackExists();
        JobTrackDto t1 = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("国内电商运营")
                .searchKeywords(List.of("电商运营"))
                .build());
        JobTrackDto t2 = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("网店店长")
                .searchKeywords(List.of("店长"))
                .build());
        JobTrackDto paused = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("已暂停方向")
                .searchKeywords(List.of("测试"))
                .build());
        env.trackService.updateTrack(paused.getId(), UpdateJobTrackRequest.builder().enabled(false).build());

        JobTrackController controller = new JobTrackController(env.trackService, env.profileService, env.scoringService);

        // 1. 首次进入央国企招聘（未显式定制前）：默认继承已启用的非基线方向，跳过已暂停方向
        assertTrue(env.trackService.isSoeUsingDefaultInheritedTracks());
        Map<String, Object> firstResp = controller.listPlatformTracks("soe").getBody();
        assertNotNull(firstResp);
        assertEquals(Boolean.TRUE, firstResp.get("inheritedDefault"));
        List<JobTrackDto> inheritedBound = (List<JobTrackDto>) firstResp.get("boundTracks");
        assertEquals(2, inheritedBound.size());
        assertEquals(Set.of(t1.getId(), t2.getId()),
                inheritedBound.stream().map(JobTrackDto::getId).collect(java.util.stream.Collectors.toSet()));

        // 2. 用户在央国企显式清空（全城浏览）：记录自定义标记，后续严格保持空绑定不再回退继承
        controller.updatePlatformBindings("soe", Map.of("trackIds", List.of()));
        assertEquals("1", kvStore.get(JobTrackService.CFG_SOE_BINDINGS_CUSTOMIZED));
        assertFalse(env.trackService.isSoeUsingDefaultInheritedTracks());
        Map<String, Object> clearedResp = controller.listPlatformTracks("soe").getBody();
        assertNotNull(clearedResp);
        assertEquals(Boolean.FALSE, clearedResp.get("inheritedDefault"));
        assertTrue(((List<JobTrackDto>) clearedResp.get("boundTracks")).isEmpty());

        // 3. 用户在央国企显式勾选单个方向：按显式配置返回且不影响商业平台绑定
        controller.updatePlatformBindings("soe", Map.of("trackIds", List.of(t2.getId())));
        Map<String, Object> singleResp = controller.listPlatformTracks("soe").getBody();
        assertNotNull(singleResp);
        assertEquals(Boolean.FALSE, singleResp.get("inheritedDefault"));
        List<JobTrackDto> singleBound = (List<JobTrackDto>) singleResp.get("boundTracks");
        assertEquals(1, singleBound.size());
        assertEquals(t2.getId(), singleBound.get(0).getId());
    }

    @Test
    void quickDuplicateTrackClearsOldDistrictsOnCityChangeAndRespectsOverrides() {
        TestEnv env = createTestEnv("track_quick_duplicate.db");

        JobTrackDto src = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("产品经理·上海")
                .platforms(List.of("boss", "zhilian"))
                .searchKeywords(List.of("产品经理", "AI产品经理"))
                .inheritBaseline(false)
                .applyResumeDraft(false)
                .build());
        PreferenceProfileDto srcProfile = env.trackService.getProfileForTrack(src.getId());
        srcProfile.setHomeCity("上海");
        srcProfile.setPreferredDistricts(List.of("徐汇区", "张江"));
        srcProfile.setCoreSkills(List.of("PRD", "数据分析", "SQL"));
        srcProfile.setExpectedSalaryMinK(20);
        srcProfile.setExpectedSalaryMaxK(30);
        srcProfile.setHardFloorSalaryK(18);
        env.profileService.saveProfileById(src.getProfileId(), srcProfile, false);

        // 1. 换城市快速复制（不传自定义名称 -> 智能替换旧城后缀；自动清旧商圈；支持调薪与沿用原平台）
        JobTrackDto hzCopy = env.trackService.duplicateTrack(src.getId(), DuplicateJobTrackRequest.builder()
                .homeCity("杭州")
                .overrideSalary(true)
                .expectedSalaryMinK(16)
                .expectedSalaryMaxK(25)
                .hardFloorSalaryK(14)
                .inheritPlatforms(true)
                .build());
        assertEquals("产品经理·杭州", hzCopy.getName());
        assertEquals(List.of("boss", "zhilian"), hzCopy.getPlatforms());
        PreferenceProfileDto hzProfile = env.trackService.getProfileForTrack(hzCopy.getId());
        assertEquals("杭州", hzProfile.getHomeCity());
        assertTrue(hzProfile.getPreferredDistricts().isEmpty(), "换城复制必须自动清空原城市商圈");
        assertEquals(List.of("PRD", "数据分析", "SQL"), hzProfile.getCoreSkills(), "应完整继承原方向核心技能");
        assertEquals(16, hzProfile.getExpectedSalaryMinK());
        assertEquals(25, hzProfile.getExpectedSalaryMaxK());
        assertEquals(14, hzProfile.getHardFloorSalaryK());

        // 原方向不受任何影响
        PreferenceProfileDto srcAfter = env.trackService.getProfileForTrack(src.getId());
        assertEquals("上海", srcAfter.getHomeCity());
        assertEquals(List.of("徐汇区", "张江"), srcAfter.getPreferredDistricts());

        // 2. 同城派生相近岗位（保留旧商圈 + 覆盖关键词 + 取消沿用采集平台）
        JobTrackDto opsCopy = env.trackService.duplicateTrack(src.getId(), DuplicateJobTrackRequest.builder()
                .name("AI增长产品")
                .homeCity("上海")
                .searchKeywords(List.of("增长产品经理", "策略产品"))
                .inheritPlatforms(false)
                .build());
        assertEquals("AI增长产品", opsCopy.getName());
        assertTrue(opsCopy.getPlatforms().isEmpty(), "inheritPlatforms=false 时暂不开启平台采集");
        assertEquals(List.of("增长产品经理", "策略产品"), opsCopy.getSearchKeywords());
        PreferenceProfileDto opsProfile = env.trackService.getProfileForTrack(opsCopy.getId());
        assertEquals("上海", opsProfile.getHomeCity());
        assertEquals(List.of("徐汇区", "张江"), opsProfile.getPreferredDistricts(), "同城复制应保留原有商圈");
        assertEquals(List.of("增长产品经理", "策略产品"), opsProfile.getTargetRoles());
        assertEquals(20, opsProfile.getExpectedSalaryMinK(), "未传薪资时应沿用原方向薪资");

        // 3. 薪资下限高于上限应被明确拒绝
        assertThrows(IllegalArgumentException.class, () -> env.trackService.duplicateTrack(src.getId(),
                DuplicateJobTrackRequest.builder()
                        .homeCity("苏州")
                        .overrideSalary(true)
                        .expectedSalaryMinK(30)
                        .expectedSalaryMaxK(20)
                        .build()));

        // 4. 切换为「跟随全局默认简历」时必须同步清空原方向残留的 resumeText / greetingIntroduce / sayHiOverride
        PreferenceProfileDto withOldResume = env.trackService.getProfileForTrack(src.getId());
        withOldResume.setActiveResumeId(99L);
        withOldResume.setResumeText("原方向旧简历正文，绝不能泄露给切换全局默认简历后的新方向");
        withOldResume.setGreetingIntroduce("原方向个人简介");
        env.profileService.saveProfileById(src.getProfileId(), withOldResume, false);
        env.trackService.updateTrack(src.getId(), UpdateJobTrackRequest.builder()
                .sayHiOverride("原方向专属打招呼语")
                .build());

        JobTrackDto globalResumeCopy = env.trackService.duplicateTrack(src.getId(), DuplicateJobTrackRequest.builder()
                .name("运营·全局默认简历")
                .homeCity("南京")
                .clearResume(true)
                .build());
        assertNull(globalResumeCopy.getResumeId());
        assertNull(globalResumeCopy.getSayHiOverride(), "切换简历来源应清空旧方向专属打招呼语");
        PreferenceProfileDto globalResumeProfile = env.trackService.getProfileForTrack(globalResumeCopy.getId());
        assertNull(globalResumeProfile.getActiveResumeId());
        assertEquals("", globalResumeProfile.getResumeText(), "切回全局默认简历时不得残留原方向简历正文");
        assertEquals("", globalResumeProfile.getGreetingIntroduce(), "切回全局默认简历时不得残留原方向个人简介");

        // 5. 原平台关闭「关键词搜索」时，快速复制接口应明确返回提醒
        BossConfigEntity bossCfgDisabledKw = new BossConfigEntity();
        bossCfgDisabledKw.setEnableKeywordSearch(0);
        when(env.mockBossService.getFirstConfig()).thenReturn(bossCfgDisabledKw);
        env.trackService.setPlatformServicesForTesting(env.mockBossService, null, null, null);
        JobTrackController controller = new JobTrackController(env.trackService, env.profileService, env.scoringService);
        var dupResp = controller.duplicateTrack(src.getId(), DuplicateJobTrackRequest.builder()
                .name("产品经理·苏州")
                .homeCity("苏州")
                .inheritPlatforms(true)
                .build());
        assertEquals(200, dupResp.getStatusCode().value());
        Map<String, Object> dupBody = dupResp.getBody();
        assertNotNull(dupBody);
        assertEquals(List.of("boss"), dupBody.get("keywordSearchDisabledPlatforms"));
        assertTrue(String.valueOf(dupBody.get("message")).contains("关键词搜索"));
    }

    @Test
    void switchingResumeOnOriginalTrackSyncsDerivedTextBeforeDuplicate() throws Exception {
        TestEnv env = createTestEnv("track_resume_switch_sync.db");

        Long resume11Id = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("母版11")
                .structuredMarkdown("## 经历\n简历11专属经历内容")
                .summaryText("简历11个人简介")
                .build()).resume().getId();
        Long resume22Id = env.resumeService.createBlankResume(ResumeModels.CreateBlankResumeRequest.builder()
                .title("母版22")
                .structuredMarkdown("## 经历\n简历22全新运营经历")
                .summaryText("简历22个人简介")
                .build()).resume().getId();

        JobTrackDto src = env.trackService.createTrack(CreateJobTrackRequest.builder()
                .name("电商运营·上海")
                .resumeId(resume11Id)
                .platforms(List.of("boss"))
                .searchKeywords(List.of("电商运营"))
                .inheritBaseline(false)
                .applyResumeDraft(true)
                .build());
        assertTrue(env.trackService.getProfileForTrack(src.getId()).getResumeText().contains("简历11专属经历内容"));

        // 1. 在原方向直接将母版简历从 11 切到 22，再快速复制到杭州 -> 原方向与副本均应使用简历 22 的正文和简介
        env.trackService.updateTrack(src.getId(), UpdateJobTrackRequest.builder().resumeId(resume22Id).build());
        PreferenceProfileDto srcAfterSwitch = env.trackService.getProfileForTrack(src.getId());
        assertEquals(resume22Id, srcAfterSwitch.getActiveResumeId());
        assertTrue(srcAfterSwitch.getResumeText().contains("简历22全新运营经历"));
        assertFalse(srcAfterSwitch.getResumeText().contains("简历11"));
        assertEquals("简历22个人简介", srcAfterSwitch.getGreetingIntroduce());

        JobTrackDto copyAfterSwitch = env.trackService.duplicateTrack(src.getId(), DuplicateJobTrackRequest.builder()
                .homeCity("杭州")
                .build());
        assertEquals(resume22Id, copyAfterSwitch.getResumeId());
        PreferenceProfileDto copyProfile = env.trackService.getProfileForTrack(copyAfterSwitch.getId());
        assertTrue(copyProfile.getResumeText().contains("简历22全新运营经历"));
        assertFalse(copyProfile.getResumeText().contains("简历11"));
        assertEquals("简历22个人简介", copyProfile.getGreetingIntroduce());

        // 2. 在原方向切为「跟随全局默认简历」，再快速复制 -> 原方向与副本均应清空旧正文与旧简介
        env.trackService.updateTrack(src.getId(), UpdateJobTrackRequest.builder().clearResume(true).build());
        PreferenceProfileDto srcAfterClear = env.trackService.getProfileForTrack(src.getId());
        assertNull(srcAfterClear.getActiveResumeId());
        assertEquals("", srcAfterClear.getResumeText());
        assertEquals("", srcAfterClear.getGreetingIntroduce());

        JobTrackDto copyAfterClear = env.trackService.duplicateTrack(src.getId(), DuplicateJobTrackRequest.builder()
                .homeCity("苏州")
                .build());
        assertNull(copyAfterClear.getResumeId());
        PreferenceProfileDto copyClearProfile = env.trackService.getProfileForTrack(copyAfterClear.getId());
        assertNull(copyClearProfile.getActiveResumeId());
        assertEquals("", copyClearProfile.getResumeText());
        assertEquals("", copyClearProfile.getGreetingIntroduce());
    }
}
