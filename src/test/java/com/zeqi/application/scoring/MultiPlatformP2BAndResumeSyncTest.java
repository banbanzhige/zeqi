package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.Job51ConfigEntity;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.mapper.BossConfigMapper;
import com.zeqi.application.mapper.BossOptionMapper;
import com.zeqi.application.mapper.Job51ConfigMapper;
import com.zeqi.application.mapper.Job51Mapper;
import com.zeqi.application.mapper.Job51OptionMapper;
import com.zeqi.application.mapper.LiepinConfigMapper;
import com.zeqi.application.mapper.LiepinMapper;
import com.zeqi.application.mapper.LiepinOptionMapper;
import com.zeqi.application.mapper.ZhilianConfigMapper;
import com.zeqi.application.mapper.ZhilianJobDataMapper;
import com.zeqi.application.mapper.ZhilianOptionMapper;
import com.zeqi.application.scoring.dto.JobTrackModels.ApplyOnboardingPreferencesRequest;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import com.zeqi.application.scoring.dto.PlatformResumeModels;
import com.zeqi.application.scoring.dto.PlatformResumeModels.PlatformResumeFetchResult;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.mapper.PlatformExpectationBindingMapper;
import com.zeqi.application.scoring.mapper.PlatformExpectationSyncStateMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.mapper.UserResumeMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PlatformCommFetcher;
import com.zeqi.application.scoring.service.PlatformExpectationService;
import com.zeqi.application.scoring.service.PlatformResumeProvider;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeDocumentExtractor;
import com.zeqi.application.scoring.service.ResumeParserService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.UserResumeService;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.job51.Job51PlatformFeedProvider;
import com.zeqi.worker.job51.Job51PlatformResumeProvider;
import com.zeqi.worker.liepin.LiepinPlatformFeedProvider;
import com.zeqi.worker.liepin.LiepinPlatformResumeProvider;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.utils.JobUtils;
import com.zeqi.worker.utils.PlatformWebReadUtils;
import com.zeqi.worker.zhilian.ZhilianPlatformFeedProvider;
import com.zeqi.worker.zhilian.ZhilianPlatformResumeProvider;
import com.zeqi.worker.zhilian.ZhilianConfig;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * T-18B（P2-B）与多平台在线简历只读同步回归测试：
 * 覆盖智联 / 猎聘 / 51job 期望解析、收藏解析与两阶段落库对账、在线简历解析与隔离存储、跨平台同名方向归并。
 */
class MultiPlatformP2BAndResumeSyncTest {

    @TempDir
    Path tempDir;

    private record Env(
            ZhilianService zhilianService,
            LiepinService liepinService,
            Job51Service job51Service,
            JobTrackService trackService,
            PlatformExpectationService expectationService,
            UserResumeService resumeService,
            ZhilianJobDataMapper zhilianMapper,
            LiepinMapper liepinMapper,
            Job51Mapper job51Mapper,
            BossService bossService,
            PreferenceProfileService profileService,
            JdbcTemplate jdbc
    ) {}

    private Env createEnv(String dbName) throws Exception {
        Path dbFile = tempDir.resolve(dbName);
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE boss_config (
                        id INTEGER PRIMARY KEY, debugger INTEGER, wait_time INTEGER,
                        keywords TEXT, city_code TEXT, industry TEXT, job_type TEXT, experience TEXT, degree TEXT,
                        salary TEXT, scale TEXT, stage TEXT, say_hi TEXT, expected_salary_min INTEGER, expected_salary_max INTEGER,
                        enable_ai INTEGER, send_img_resume INTEGER, default_resume_id INTEGER, allow_repeat_chat INTEGER,
                        repeat_chat_messages TEXT, filter_dead_hr INTEGER, dead_status TEXT, auto_greet INTEGER,
                        monitor_enabled INTEGER, monitor_interval_minutes INTEGER, monitor_active_hours TEXT,
                        monitor_max_scan INTEGER, full_max_scan INTEGER, monitor_detail_click_limit INTEGER,
                        full_detail_click_limit INTEGER, full_refresh_existing INTEGER, monitor_daily_detail_limit INTEGER,
                        monitor_detail_cooldown_hours INTEGER, monitor_rescan_grades TEXT, monitor_prefer_latest_sort INTEGER,
                        daily_greet_limit INTEGER, enable_expect_feed INTEGER, enable_keyword_search INTEGER,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            for (String table : List.of("boss_option", "job51_option")) {
                stmt.execute("CREATE TABLE " + table + " (id INTEGER PRIMARY KEY, type TEXT, name TEXT, code TEXT, "
                        + "sort_order INTEGER, created_at TEXT, updated_at TEXT)");
            }
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS zhilian_config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        keywords TEXT, city_code TEXT, salary TEXT,
                        auto_deliver INTEGER DEFAULT 0, monitor_enabled INTEGER DEFAULT 0,
                        monitor_interval_minutes INTEGER DEFAULT 30, monitor_active_hours TEXT,
                        monitor_max_scan INTEGER DEFAULT 40, full_max_scan INTEGER DEFAULT 120,
                        monitor_detail_click_limit INTEGER DEFAULT 15, full_detail_click_limit INTEGER DEFAULT 60,
                        full_refresh_existing INTEGER DEFAULT 0, monitor_daily_detail_limit INTEGER DEFAULT 150,
                        monitor_detail_cooldown_hours INTEGER DEFAULT 24, monitor_rescan_grades TEXT,
                        daily_deliver_limit INTEGER DEFAULT 30,
                        enable_expect_feed INTEGER DEFAULT 0, enable_keyword_search INTEGER DEFAULT 1,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS zhilian_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        job_id TEXT, job_title TEXT, job_link TEXT, salary TEXT, location TEXT,
                        experience TEXT, degree TEXT, company_name TEXT, delivery_status TEXT,
                        delivered_at TEXT, delivered_at_unknown INTEGER, industry TEXT, company_scale TEXT,
                        financing_stage TEXT, company_address TEXT, introduce TEXT, hr_name TEXT,
                        hr_title TEXT, hr_active_status TEXT, hr_status_observed_at TEXT,
                        job_description TEXT, job_labels TEXT, recruitment_status TEXT,
                        first_seen_at TEXT, last_seen_at TEXT, seen_count INTEGER,
                        observation_status TEXT, user_ignored INTEGER DEFAULT 0, user_archived INTEGER DEFAULT 0,
                        is_baseline INTEGER DEFAULT 0, last_detail_fetched_at TEXT, closed_at TEXT,
                        search_keywords TEXT, track_ids_json TEXT,
                        source_type TEXT, source_expect_id TEXT, source_expect_label TEXT,
                        is_platform_favorite INTEGER DEFAULT 0,
                        longitude REAL, latitude REAL, business_district TEXT, geo_source TEXT,
                        create_time TEXT, update_time TEXT
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS liepin_config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        keywords TEXT, city TEXT, salary_code TEXT,
                        auto_deliver INTEGER DEFAULT 0, monitor_enabled INTEGER DEFAULT 0,
                        monitor_interval_minutes INTEGER DEFAULT 30, monitor_active_hours TEXT,
                        monitor_max_scan INTEGER DEFAULT 40, full_max_scan INTEGER DEFAULT 120,
                        monitor_detail_click_limit INTEGER DEFAULT 15, full_detail_click_limit INTEGER DEFAULT 60,
                        full_refresh_existing INTEGER DEFAULT 0, monitor_daily_detail_limit INTEGER DEFAULT 150,
                        monitor_detail_cooldown_hours INTEGER DEFAULT 24, monitor_rescan_grades TEXT,
                        daily_deliver_limit INTEGER DEFAULT 30,
                        enable_expect_feed INTEGER DEFAULT 0, enable_keyword_search INTEGER DEFAULT 1,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS liepin_data (
                        job_id BIGINT PRIMARY KEY,
                        job_title TEXT, job_link TEXT, job_salary_text TEXT, job_area TEXT,
                        job_edu_req TEXT, job_exp_req TEXT, job_publish_time TEXT,
                        comp_id BIGINT, comp_name TEXT, comp_industry TEXT, comp_scale TEXT,
                        hr_id TEXT, hr_name TEXT, hr_title TEXT, hr_im_id TEXT,
                        delivered INTEGER DEFAULT 0, delivery_status TEXT, delivered_at TEXT, delivered_at_unknown INTEGER,
                        financing_stage TEXT, company_address TEXT, introduce TEXT,
                        hr_active_status TEXT, hr_status_observed_at TEXT, job_description TEXT,
                        job_labels TEXT, recruitment_status TEXT,
                        first_seen_at TEXT, last_seen_at TEXT, seen_count INTEGER,
                        observation_status TEXT, user_ignored INTEGER DEFAULT 0, user_archived INTEGER DEFAULT 0,
                        is_baseline INTEGER DEFAULT 0, last_detail_fetched_at TEXT, closed_at TEXT,
                        search_keywords TEXT, track_ids_json TEXT,
                        source_type TEXT, source_expect_id TEXT, source_expect_label TEXT,
                        is_platform_favorite INTEGER DEFAULT 0,
                        longitude REAL, latitude REAL, business_district TEXT, geo_source TEXT,
                        create_time TEXT, update_time TEXT
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS job51_config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        keywords TEXT, job_area TEXT, salary TEXT,
                        auto_deliver INTEGER DEFAULT 0, monitor_enabled INTEGER DEFAULT 0,
                        monitor_interval_minutes INTEGER DEFAULT 30, monitor_active_hours TEXT,
                        monitor_max_scan INTEGER DEFAULT 40, full_max_scan INTEGER DEFAULT 120,
                        monitor_detail_click_limit INTEGER DEFAULT 15, full_detail_click_limit INTEGER DEFAULT 60,
                        full_refresh_existing INTEGER DEFAULT 0, monitor_daily_detail_limit INTEGER DEFAULT 150,
                        monitor_detail_cooldown_hours INTEGER DEFAULT 24, monitor_rescan_grades TEXT,
                        daily_deliver_limit INTEGER DEFAULT 30,
                        enable_expect_feed INTEGER DEFAULT 0, enable_keyword_search INTEGER DEFAULT 1,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS job51_data (
                        job_id BIGINT PRIMARY KEY,
                        job_title TEXT, job_link TEXT, job_salary_text TEXT, job_area TEXT,
                        job_edu_req TEXT, job_exp_req TEXT, job_publish_time TEXT,
                        comp_id BIGINT, comp_name TEXT, comp_industry TEXT, comp_scale TEXT,
                        hr_id TEXT, hr_name TEXT, hr_title TEXT,
                        delivered INTEGER DEFAULT 0, delivery_status TEXT, delivered_at TEXT, delivered_at_unknown INTEGER,
                        financing_stage TEXT, company_address TEXT, introduce TEXT,
                        hr_active_status TEXT, hr_status_observed_at TEXT, job_description TEXT,
                        job_labels TEXT, recruitment_status TEXT,
                        first_seen_at TEXT, last_seen_at TEXT, seen_count INTEGER,
                        observation_status TEXT, user_ignored INTEGER DEFAULT 0, user_archived INTEGER DEFAULT 0,
                        is_baseline INTEGER DEFAULT 0, last_detail_fetched_at TEXT, closed_at TEXT,
                        search_keywords TEXT, track_ids_json TEXT,
                        source_type TEXT, source_expect_id TEXT, source_expect_label TEXT,
                        is_platform_favorite INTEGER DEFAULT 0,
                        longitude REAL, latitude REAL, business_district TEXT, geo_source TEXT,
                        create_time TEXT, update_time TEXT
                    )
                    """);
        }

        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(BossConfigMapper.class);
        config.addMapper(BossOptionMapper.class);
        config.addMapper(ZhilianConfigMapper.class);
        config.addMapper(ZhilianOptionMapper.class);
        config.addMapper(ZhilianJobDataMapper.class);
        config.addMapper(LiepinConfigMapper.class);
        config.addMapper(LiepinOptionMapper.class);
        config.addMapper(LiepinMapper.class);
        config.addMapper(Job51ConfigMapper.class);
        config.addMapper(Job51OptionMapper.class);
        config.addMapper(Job51Mapper.class);
        config.addMapper(UserPreferenceProfileMapper.class);
        config.addMapper(UserResumeMapper.class);
        config.addMapper(JobTrackMapper.class);
        config.addMapper(JobEvaluationMapper.class);
        config.addMapper(PlatformExpectationBindingMapper.class);
        config.addMapper(PlatformExpectationSyncStateMapper.class);
        config.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));

        SqlSessionFactory factory = new MybatisSqlSessionFactoryBuilder().build(config);
        SqlSessionTemplate template = new SqlSessionTemplate(factory);

        ZhilianService zhilianService = new ZhilianService(
                template.getMapper(ZhilianConfigMapper.class),
                template.getMapper(ZhilianOptionMapper.class),
                template.getMapper(ZhilianJobDataMapper.class),
                ds
        );
        LiepinService liepinService = new LiepinService(
                template.getMapper(LiepinConfigMapper.class),
                template.getMapper(LiepinOptionMapper.class),
                template.getMapper(LiepinMapper.class),
                ds
        );
        Job51Service job51Service = new Job51Service(
                template.getMapper(Job51ConfigMapper.class),
                template.getMapper(Job51OptionMapper.class),
                template.getMapper(Job51Mapper.class),
                ds
        );

        UserPreferenceProfileMapper profileMapper = template.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = template.getMapper(UserResumeMapper.class);
        JobTrackMapper trackMapper = template.getMapper(JobTrackMapper.class);
        JobEvaluationMapper evalMapper = template.getMapper(JobEvaluationMapper.class);

        BossService bossService = new BossService(template.getMapper(BossOptionMapper.class), null,
                template.getMapper(BossConfigMapper.class), null, null, ds);
        PreferenceProfileService profileService = new PreferenceProfileService(profileMapper, null, bossService);
        DataSourceTransactionManager txManager = new DataSourceTransactionManager(ds);
        ReflectionTestUtils.setField(profileService, "transactionManager", txManager);
        ReflectionTestUtils.setField(profileService, "zhilianService", zhilianService);
        ReflectionTestUtils.setField(profileService, "liepinService", liepinService);
        ReflectionTestUtils.setField(profileService, "job51Service", job51Service);
        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("data-" + dbName).toString());
        UserResumeService resumeService = new UserResumeService(
                resumeMapper, profileMapper, new ResumeDocumentExtractor(), new ResumeParserService(null, null), runtimeProps
        );
        ReflectionTestUtils.setField(resumeService, "transactionManager", txManager);
        ReflectionTestUtils.setField(resumeService, "bossResumeImageService", new BossResumeImageService(runtimeProps));
        ReflectionTestUtils.setField(resumeService, "jobTrackMapper", trackMapper);

        JobTrackService trackService = new JobTrackService(trackMapper, profileService);
        ReflectionTestUtils.setField(trackService, "userResumeMapper", resumeMapper);
        ReflectionTestUtils.setField(trackService, "userResumeService", resumeService);
        ReflectionTestUtils.setField(trackService, "evaluationMapper", evalMapper);
        ReflectionTestUtils.setField(trackService, "transactionManager", txManager);
        ReflectionTestUtils.setField(trackService, "bossService", bossService);
        ReflectionTestUtils.setField(trackService, "job51Service", job51Service);

        PlatformExpectationService expectationService = new PlatformExpectationService(
                template.getMapper(PlatformExpectationBindingMapper.class),
                template.getMapper(PlatformExpectationSyncStateMapper.class)
        );
        ReflectionTestUtils.setField(expectationService, "transactionManager", txManager);
        ReflectionTestUtils.setField(trackService, "expectationBindingMapper", template.getMapper(PlatformExpectationBindingMapper.class));
        expectationService.setJobTrackServiceForTesting(trackService);
        expectationService.setPreferenceProfileServiceForTesting(profileService);
        expectationService.setZhilianServiceForTesting(zhilianService);
        expectationService.setLiepinServiceForTesting(liepinService);
        expectationService.setJob51ServiceForTesting(job51Service);

        return new Env(
                zhilianService, liepinService, job51Service, trackService, expectationService, resumeService,
                template.getMapper(ZhilianJobDataMapper.class),
                template.getMapper(LiepinMapper.class),
                template.getMapper(Job51Mapper.class),
                bossService, profileService, new JdbcTemplate(ds)
        );
    }

    @Test
    void bossInheritedSalaryClearsOnReloadAndKeepsPlatformOverride() throws Exception {
        Env env = createEnv("boss_salary_clear.db");
        var defaultTrack = env.trackService.ensureDefaultTrackExists();
        var request = env.profileService.getOrCreateActiveProfile();
        request.setExpectedSalaryMinK(10);
        request.setExpectedSalaryMaxK(20);
        env.profileService.saveProfile(request);
        env.profileService.applyProfileToBossConfig();
        BossConfigEntity before = env.bossService.getFirstConfig();
        assertEquals("[10-20K]", before.getSalary());

        BossConfigEntity sparse = new BossConfigEntity();
        sparse.setId(before.getId());
        sparse.setMonitorEnabled(1);
        env.bossService.updateConfig(sparse);
        assertEquals(10, env.bossService.getFirstConfig().getExpectedSalaryMin());
        assertEquals(20, env.bossService.getFirstConfig().getExpectedSalaryMax());

        env.trackService.applyOnboardingPreferences(ApplyOnboardingPreferencesRequest.builder()
                .trackIds(List.of(defaultTrack.getId())).overwriteTrackSalary(true).build());
        BossConfigEntity cleared = env.bossService.getFirstConfig();
        assertEquals("[不限]", cleared.getSalary());
        assertNull(cleared.getExpectedSalaryMin());
        assertNull(cleared.getExpectedSalaryMax());
        assertTrue(JobUtils.appendListParam("salary", env.bossService.loadBossConfig().getSalary()).isEmpty());
        assertNull(env.bossService.loadBossConfig().getExpectedSalary());
        assertEquals(1, cleared.getMonitorEnabled());

        request.setExpectedSalaryMinK(10);
        request.setExpectedSalaryMaxK(20);
        env.profileService.saveProfile(request);
        BossConfigEntity override = new BossConfigEntity();
        override.setSalary("[20-50K]");
        override.setExpectedSalaryMin(20);
        override.setExpectedSalaryMax(50);
        env.bossService.saveOrUpdateFirstSelective(override);
        request.setExpectedSalaryMinK(0);
        request.setExpectedSalaryMaxK(0);
        assertTrue(env.profileService.saveProfile(request).bossPreservedOverrides().contains("薪资待遇"));
        BossConfigEntity preserved = env.bossService.getFirstConfig();
        assertEquals("[20-50K]", preserved.getSalary());
        assertEquals(20, preserved.getExpectedSalaryMin());
        assertEquals(50, preserved.getExpectedSalaryMax());
    }

    @Test
    void profileMappingUsesAllOverlappingBucketsAndClearsEveryPlatform() throws Exception {
        Env env = createEnv("platform_salary_clear.db");
        List<String> labels = List.of("3K以下", "0.3-0.45万", "0.45-0.6万", "0.6-0.8万", "0.8-1万",
                "1-1.5万", "1.5-2万", "2-3万", "3万以上");
        for (int i = 0; i < labels.size(); i++) {
            env.jdbc.update("INSERT INTO job51_option (type, name, code, sort_order) VALUES ('salary', ?, ?, ?)",
                    labels.get(i), String.valueOf(i + 1), i + 1);
        }
        var profile = env.profileService.getOrCreateActiveProfile();
        profile.setExpectedSalaryMinK(5);
        profile.setExpectedSalaryMaxK(20);
        profile.setHardFloorSalaryK(12);
        env.profileService.saveProfileById(profile.getId(), profile, false);
        env.profileService.applyProfileToAllPlatforms();
        assertEquals("5$20", env.liepinService.getFirstConfig().getSalaryCode());
        assertEquals("5000,20000", env.zhilianService.getFirstConfig().getSalary());
        assertEquals(List.of("3", "4", "5", "6", "7"), env.job51Service.loadJob51Config().getSalary());

        var track = new JobTrackEntity();
        var minOnly = PreferenceProfileDto.builder().expectedSalaryMinK(5).build();
        var maxOnly = PreferenceProfileDto.builder().expectedSalaryMaxK(5).build();
        assertEquals(List.of("3", "4", "5", "6", "7", "8", "9"),
                env.trackService.buildRuntimeJob51Config(new Job51Config(), track, minOnly).getSalary());
        assertEquals(List.of("1", "2", "3"),
                env.trackService.buildRuntimeJob51Config(new Job51Config(), track, maxOnly).getSalary());
        assertEquals(List.of("20-50K", "50K以上"), PreferenceProfileService.mapSalaryRangeToBossLabels(30, null, null));
        assertEquals(List.of("3K以下", "3-5K"), PreferenceProfileService.mapSalaryRangeToBossLabels(null, 5, null));

        var baseLiepin = new LiepinConfig();
        baseLiepin.setSalary("5$20");
        var baseZhilian = new ZhilianConfig();
        baseZhilian.setSalary("5000,20000");
        for (var oneSided : List.of(minOnly, maxOnly)) {
            assertEquals("", env.trackService.buildRuntimeLiepinConfig(baseLiepin, track, oneSided).getSalary());
            assertEquals("", env.trackService.buildRuntimeZhilianConfig(baseZhilian, track, oneSided).getSalary());
        }
        assertEquals("5$20", env.trackService.buildRuntimeLiepinConfig(baseLiepin, track, null).getSalary());
        assertEquals("5000,20000", env.trackService.buildRuntimeZhilianConfig(baseZhilian, track, null).getSalary());

        profile.setExpectedSalaryMinK(0);
        profile.setExpectedSalaryMaxK(0);
        env.profileService.saveProfileById(profile.getId(), profile, false);
        env.profileService.applyProfileToAllPlatforms();
        assertEquals("", env.liepinService.loadLiepinConfig().getSalary());
        assertEquals("0", env.zhilianService.loadZhilianConfig().getSalary());
        assertTrue(env.job51Service.loadJob51Config().getSalary().isEmpty());
        assertNull(PreferenceProfileService.resolveBossSalaryBand(env.bossService.getFirstConfig()));

        profile.setExpectedSalaryMaxK(4);
        env.profileService.saveProfileById(profile.getId(), profile, false);
        env.profileService.applyProfileToAllPlatforms();
        assertEquals(List.of("1", "2"), env.job51Service.loadJob51Config().getSalary());
        assertEquals(new PreferenceProfileService.SalaryBand(null, 4),
                PreferenceProfileService.resolveBossSalaryBand(env.bossService.getFirstConfig()));

        profile.setExpectedSalaryMinK(8);
        profile.setExpectedSalaryMaxK(14);
        env.profileService.saveProfileById(profile.getId(), profile, false);
        var imported = env.profileService.syncFromBossConfig(true).profile();
        assertNull(imported.getExpectedSalaryMinK());
        assertEquals(4, imported.getExpectedSalaryMaxK());
        assertEquals(12, imported.getHardFloorSalaryK());
    }

    @Test
    void parsersHandleZhilianLiepinAndJob51ExpectationsFavoritesAndResumes() {
        // 1. 平台键映射 & 薪资区间兼容万/K/元
        assertEquals("51job", PlatformWebReadUtils.toManagerPlatformKey(ScoringModels.PLATFORM_JOB51));
        assertArrayEquals(new int[]{15, 25}, PlatformWebReadUtils.parseSalaryKRange("1.5-2.5万·14薪"));
        assertArrayEquals(new int[]{12, 20}, PlatformWebReadUtils.parseSalaryKRange("12000-20000元/月"));

        // 2. 智联期望 + 收藏 + 简历
        var zlExpects = ZhilianPlatformFeedProvider.parseExpectationsFromJson("""
                {"code":200,"data":{"intentionList":[
                  {"intentionId":"zl-1","positionName":"电商运营","cityName":"上海","salaryDesc":"1.5-2.5万"}
                ]}}
                """);
        assertEquals(1, zlExpects.size());
        assertEquals("电商运营", zlExpects.getFirst().positionName());
        assertEquals(15, zlExpects.getFirst().salaryMinK());
        assertEquals(25, zlExpects.getFirst().salaryMaxK());

        var zlFavs = ZhilianPlatformFeedProvider.parseFavoritesFromJson("""
                {"code":200,"data":{"list":[
                  {"jobNumber":"CCL1000000001J90000000001","jobName":"资深电商运营","companyName":"星辰商贸","salary60":"18-25K","workCity":"上海","isOffline":false},
                  {"jobNumber":"CCL1000000002J90000000002","jobName":"旧岗位","companyName":"旧公司","salary60":"10-15K","isOffline":true},
                  {"jobNumber":"CCL15310927014090186014","jobName":"畸形编号岗","companyName":"畸形公司","salary60":"10-15K","isOffline":false}
                ]}}
                """);
        assertEquals(3, zlFavs.size());
        assertEquals("https://www.zhaopin.com/jobdetail/CCL1000000001J90000000001.htm", zlFavs.get(0).jobUrl());
        assertFalse(zlFavs.get(0).platformClosed());
        assertTrue(zlFavs.get(1).platformClosed());
        assertNull(zlFavs.get(2).jobUrl(), "缺少 J 分隔符的畸形智联编号严禁拼出 /jobdetail/ 链接");

        var zlResume = ZhilianPlatformResumeProvider.parseResumeJsonSnapshot("""
                {"code":200,"data":{"resumeName":"智联运营简历",
                  "userInfo":{"educationName":"本科","workYearsName":"5年","cityName":"上海"},
                  "selfEvaluation":"五年电商运营与内容增长实战经验，擅长数据分析与转化优化。",
                  "skillList":[{"skillName":"电商运营"},{"skillName":"数据分析"}],
                  "attachmentList":[{"fileName":"我的附件.pdf"}]
                }}
                """);
        assertNotNull(zlResume);
        assertTrue(zlResume.markdown().contains("电商运营"));
        assertEquals(List.of("我的附件.pdf"), zlResume.attachments());

        // 3. 猎聘期望 + 收藏 + 简历（验证 flag != 1 拒绝）
        assertTrue(LiepinPlatformFeedProvider.parseExpectationsFromJson("{\"flag\":0,\"data\":{\"expectList\":[]}}").isEmpty());
        var lpExpects = LiepinPlatformFeedProvider.parseExpectationsFromJson("""
                {"flag":1,"data":{"expectList":[
                  {"expectId":"lp-1","expectJobTitle":"增长产品经理","dqName":"杭州","expectSalary":"20-35K"}
                ]}}
                """);
        assertEquals(1, lpExpects.size());
        assertEquals("增长产品经理", lpExpects.getFirst().positionName());

        var lpFavs = LiepinPlatformFeedProvider.parseFavoritesFromJson("""
                {"flag":1,"data":{"jobCardList":[
                  {"job":{"jobId":"65432100","title":"高级产品经理","salary":"25-40K","dq":"杭州","jobStatus":1},
                   "comp":{"compName":"云鲸科技","compIndustry":"互联网"},
                   "recruiter":{"recruiterName":"陈女士","recruiterTitle":"招聘经理"}}
                ]}}
                """);
        assertEquals(1, lpFavs.size());
        assertEquals("65432100", lpFavs.getFirst().externalJobKey());
        assertEquals("https://www.liepin.com/job/65432100.shtml", lpFavs.getFirst().jobUrl());
        assertEquals("云鲸科技", lpFavs.getFirst().companyName());

        var lpResume = LiepinPlatformResumeProvider.parseResumeJsonSnapshot("""
                {"flag":1,"data":{"resumeName":"猎聘产品简历",
                  "baseInfo":{"eduLevelName":"硕士","workYearsText":"6年","dqName":"杭州"},
                  "selfEvaluation":"专注B端SaaS与增长产品，具备完整从0到1商业化交付经验。",
                  "skillList":["增长策略","SQL","Axure"]
                }}
                """);
        assertNotNull(lpResume);
        assertTrue(lpResume.markdown().contains("增长策略"));

        // 4. 51job 期望 + 收藏 + 简历
        var j51Expects = Job51PlatformFeedProvider.parseExpectationsFromJson("""
                {"status":"1","resultbody":{"intentionList":[
                  {"intentionId":"51-1","positionName":"Java后端开发","jobAreaName":"深圳","expectSalary":"18-28K"}
                ]}}
                """);
        assertEquals(1, j51Expects.size());
        assertEquals("Java后端开发", j51Expects.getFirst().positionName());

        var j51Favs = Job51PlatformFeedProvider.parseFavoritesFromJson("""
                {"status":"1","resultbody":{"job":{"items":[
                  {"jobId":"158888001","jobName":"Java工程师","fullCompanyName":"智远科技","provideSalaryString":"20-30K","jobAreaString":"深圳-南山区","isExpire":false}
                ]}}}
                """);
        assertEquals(1, j51Favs.size());
        assertEquals("158888001", j51Favs.getFirst().externalJobKey());
        assertEquals("https://jobs.51job.com/all/158888001.html", j51Favs.getFirst().jobUrl());

        var j51Resume = Job51PlatformResumeProvider.parseResumeJsonSnapshot("""
                {"status":"1","resultbody":{"resumeName":"51job后端简历",
                  "baseInfo":{"degreeString":"本科","workYearString":"4年","cityName":"深圳"},
                  "selfEvaluation":"4年高并发Java服务端开发经验，熟悉Spring Boot、MySQL与Redis调优。",
                  "skillList":["Java","Spring Boot","MySQL"]
                }}
                """);
        assertNotNull(j51Resume);
        assertTrue(j51Resume.markdown().contains("Spring Boot"));
    }

    @Test
    void liepinExpectationKeepsCityNameAndCodeFromTheSameEntryAndAcceptsNumericCodes() {
        var items = LiepinPlatformFeedProvider.parseExpectationsFromJson("""
                {"flag":1,"data":{"expectList":[
                  {"jobTitle":"运营","expectDqList":[{"code":"020"},{"name":"南宁","code":"0771"}]},
                  {"jobTitle":"分析师","expectDqCodes":[771]},
                  {"jobTitle":"产品经理","dqNames":[null,"南宁"],"dqCodes":[null,771]},
                  {"jobTitle":"行政","cityList":[{"name":"广州"},{"name":"南宁","code":"0771"}]}
                ]}}
                """);

        assertEquals(4, items.size());
        assertNull(items.get(0).cityName());
        assertEquals("020", items.get(0).cityCode());
        assertEquals("771", items.get(1).cityCode());
        assertEquals("liepin:分析师@771", items.get(1).expectId());
        assertEquals("南宁", items.get(2).cityName());
        assertEquals("771", items.get(2).cityCode());
        assertEquals("广州", items.get(3).cityName());
        assertNull(items.get(3).cityCode());
    }

    @Test
    void multiPlatformFavoritesReconcileTwoStagesWithoutTouchingUpdatedAt() throws Exception {
        Env env = createEnv("multi_platform_favorites.db");
        env.trackService.ensureDefaultTrackExists();

        // 预设一条智联老岗（记录原始 update_time）
        LocalDateTime oldTime = LocalDateTime.of(2026, 1, 10, 9, 0, 0);
        ZhilianJobDataEntity oldZl = new ZhilianJobDataEntity();
        oldZl.setJobId("CCL_EXISTING");
        oldZl.setJobTitle("老电商岗");
        oldZl.setCompanyName("老东家外公司");
        oldZl.setJobDescription("已有完整JD正文，不需要重复点击补抓");
        oldZl.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        oldZl.setIsPlatformFavorite(0);
        oldZl.setCreateTime(oldTime);
        oldZl.setUpdateTime(oldTime);
        env.zhilianService.insertZhilianJob(oldZl);

        // 预设一条曾收藏但已被用户在平台取消收藏的猎聘岗
        LiepinEntity staleLp = new LiepinEntity();
        staleLp.setJobId(900001L);
        staleLp.setJobTitle("旧收藏猎聘岗");
        staleLp.setCompName("旧公司");
        staleLp.setIsPlatformFavorite(1);
        staleLp.setSourceType(CanonicalJob.SOURCE_PLATFORM_FAVORITE);
        staleLp.setCreateTime(oldTime);
        staleLp.setUpdateTime(oldTime);
        env.liepinService.insertLiepinJob(staleLp);

        // Mock commFetcher 仅对缺失 JD 的新收藏岗触发 Stage-2 补抓
        PlatformCommFetcher mockFetcher = mock(PlatformCommFetcher.class);
        when(mockFetcher.fetchSingleJobDetail(eq(ScoringModels.PLATFORM_ZHILIAN), anyString(), eq("CCL_NEW")))
                .thenReturn(new PlatformCommFetcher.FetchedJobDetail(
                        PlatformCommFetcher.STATUS_SUCCESS, "ok", "CCL_NEW", null,
                        "新收藏电商岗", "星云电商", "20-30K", "上海",
                        "3-5年", "本科", "电商", "100-499人", "B轮",
                        "上海市浦东新区", "王女士", "HRBP", "今日活跃",
                        "负责全链路电商运营与数据分析", "[\"双休\"]", "https://www.zhaopin.com/jobdetail/CCL_NEW.htm"
                ));
        when(mockFetcher.fetchSingleJobDetail(eq(ScoringModels.PLATFORM_LIEPIN), anyString(), eq("900002")))
                .thenReturn(PlatformCommFetcher.FetchedJobDetail.closed("已下线"));
        when(mockFetcher.fetchSingleJobDetail(eq(ScoringModels.PLATFORM_JOB51), anyString(), eq("1588001")))
                .thenReturn(new PlatformCommFetcher.FetchedJobDetail(
                        PlatformCommFetcher.STATUS_SUCCESS, "ok", "1588001", null,
                        "Java工程师", "智远科技", "22-32K", "深圳",
                        "3-5年", "本科", "互联网", "500-999人", "上市",
                        "深圳市南山区", "李先生", "招聘经理", "在线",
                        "负责 Java 微服务设计与性能优化", "[\"五险一金\"]", "https://jobs.51job.com/all/1588001.html"
                ));
        env.expectationService.setCommFetcherForTesting(mockFetcher);

        // 1. 智联收藏同步：老岗 0 点击打标且不改 update_time；新岗补抓 JD；停招岗跳过补抓
        var zlRes = env.expectationService.reconcilePlatformFavorites(
                ScoringModels.PLATFORM_ZHILIAN,
                List.of(
                        new PlatformFavoriteItem("CCL_EXISTING", null, "老电商岗", "老东家外公司", "15-20K", "上海",
                                null, null, null, null, null, null, null, null, "https://www.zhaopin.com/jobdetail/CCL_EXISTING.htm", null, false),
                        new PlatformFavoriteItem("CCL_NEW", null, "新收藏电商岗", "星云电商", "20-30K", "上海",
                                null, null, null, null, null, null, null, null, "https://www.zhaopin.com/jobdetail/CCL_NEW.htm", null, false),
                        new PlatformFavoriteItem("CCL_CLOSED", null, "停招岗", "停招公司", "10-15K", "上海",
                                null, null, null, null, null, null, null, null, "https://www.zhaopin.com/jobdetail/CCL_CLOSED.htm", null, true)
                ),
                true,
                false
        );
        assertTrue(zlRes.success());
        assertEquals(2, zlRes.newlyInserted());
        assertEquals(1, zlRes.existingMarked());
        assertEquals(1, zlRes.detailsBackfilled());
        ZhilianJobDataEntity refreshedOldZl = env.zhilianMapper.selectById(oldZl.getId());
        assertEquals(1, refreshedOldZl.getIsPlatformFavorite());
        assertEquals(oldTime, refreshedOldZl.getUpdateTime(), "打标收藏严禁污染 update_time");
        verify(mockFetcher, never()).fetchSingleJobDetail(eq(ScoringModels.PLATFORM_ZHILIAN), any(), eq("CCL_EXISTING"));
        verify(mockFetcher, never()).fetchSingleJobDetail(eq(ScoringModels.PLATFORM_ZHILIAN), any(), eq("CCL_CLOSED"));

        // 2. 猎聘收藏同步：确认完整列表后取消旧收藏 900001；新收藏 900002 Stage-2 返回已关闭
        var lpRes = env.expectationService.reconcilePlatformFavorites(
                ScoringModels.PLATFORM_LIEPIN,
                List.of(new PlatformFavoriteItem("900002", null, "产品经理", "新公司", "25-35K", "杭州",
                        null, null, null, null, null, null, null, null, "https://www.liepin.com/job/900002.shtml", null, false)),
                true,
                false
        );
        assertTrue(lpRes.success());
        assertEquals(0, env.liepinMapper.selectById(900001L).getIsPlatformFavorite());
        assertEquals(CanonicalJob.SOURCE_PLATFORM_FAVORITE, env.liepinMapper.selectById(900001L).getSourceType());
        assertEquals(oldTime, env.liepinMapper.selectById(900001L).getUpdateTime());
        assertEquals(BossService.OBS_CLOSED_CONFIRMED, env.liepinMapper.selectById(900002L).getObservationStatus());

        // 3. 51job 收藏同步：新入库 + 补抓完整 JD
        var j51Res = env.expectationService.reconcilePlatformFavorites(
                ScoringModels.PLATFORM_JOB51,
                List.of(new PlatformFavoriteItem("1588001", null, "Java工程师", "智远科技", "22-32K", "深圳",
                        null, null, null, null, null, null, null, null, "https://jobs.51job.com/all/1588001.html", null, false)),
                true,
                false
        );
        assertTrue(j51Res.success());
        assertEquals(1, j51Res.newlyInserted());
        assertEquals(1, j51Res.detailsBackfilled());
        Job51Entity saved51 = env.job51Mapper.selectById(1588001L);
        assertNotNull(saved51);
        assertEquals(CanonicalJob.SOURCE_PLATFORM_FAVORITE, saved51.getSourceType());
        assertEquals(1, saved51.getIsPlatformFavorite());
        assertTrue(saved51.getJobDescription().contains("Java 微服务"));
    }

    @Test
    void partialExpectationKeepsOtherBindingsAndApiPromotesDomIdWithoutChangingUserChoice() throws Exception {
        Env env = createEnv("expectation-alias.db");
        var service = env.expectationService;
        String platform = ScoringModels.PLATFORM_JOB51;
        var dom = new DetectedExpectation("job51:电商运营@上海", null, "电商运营", null, "上海", null, null, null, null);
        var other = new DetectedExpectation("older", null, "销售主管", null, "杭州", null, null, null, null);
        service.reconcileDetectedExpectations(platform, ExpectationDetectionResult.success(platform, "ok", List.of(dom, other)));
        var original = service.getOverview(platform).expectations().stream()
                .filter(row -> row.expectId().equals(dom.expectId())).findFirst().orElseThrow();
        service.updateBinding(platform, original.id(), new UpdateExpectationBindingRequest(original.trackId(), false, false));

        LocalDateTime oldTime = LocalDateTime.of(2026, 1, 10, 9, 0);
        Job51Entity job = new Job51Entity();
        job.setJobId(1110001L);
        job.setSourceExpectId(dom.expectId());
        job.setUpdateTime(oldTime.toString());
        env.job51Service.insertJob51Job(job);

        var api = new DetectedExpectation("native-1", null, "电商运营", null, "上海市", null, null, null, null);
        service.reconcileDetectedExpectations(platform, ExpectationDetectionResult.success(platform, "partial", List.of(api), false));
        var partial = service.getOverview(platform).expectations();
        assertEquals(2, partial.size());
        // 关闭第一项后仍保持原 ID 稳定排序，不因 enabled 变化导致整组重排跳动
        assertEquals(original.id(), partial.get(0).id());
        assertTrue(partial.stream().noneMatch(ExpectationBindingDto::removedOnPlatform));
        var promoted = partial.stream().filter(row -> row.expectId().equals(api.expectId())).findFirst().orElseThrow();
        assertEquals(original.id(), promoted.id());
        assertEquals(original.trackId(), promoted.trackId());
        assertFalse(promoted.enabled());
        assertEquals(api.expectId(), env.job51Mapper.selectById(job.getJobId()).getSourceExpectId());
        assertEquals(oldTime.toString(), env.job51Mapper.selectById(job.getJobId()).getUpdateTime());

        service.reconcileDetectedExpectations(platform, ExpectationDetectionResult.success(platform, "complete", List.of(api), true));
        service.reconcileDetectedExpectations(platform, ExpectationDetectionResult.success(platform, "DOM", List.of(dom)));
        var rows = service.getOverview(platform).expectations();
        assertEquals(2, rows.size());
        assertTrue(rows.stream().anyMatch(row -> row.expectId().equals(other.expectId()) && row.removedOnPlatform()));
        assertTrue(rows.stream().anyMatch(row -> row.expectId().equals(api.expectId()) && !row.enabled()));
    }

    @Test
    void favoriteDetailsUseZeroAndOneLimitsAndLaterRowsGetATurn() throws Exception {
        Env env = createEnv("favorite-budget.db");
        var mockFetcher = mock(PlatformCommFetcher.class);
        when(mockFetcher.fetchSingleJobDetail(anyString(), anyString(), anyString()))
                .thenReturn(PlatformCommFetcher.FetchedJobDetail.error("详情暂不可读"));
        env.expectationService.setCommFetcherForTesting(mockFetcher);
        var job51 = new Job51ConfigEntity();
        job51.setMonitorDailyDetailLimit(0);
        env.job51Service.saveOrUpdateFirstSelective(job51);
        var liepin = new LiepinConfigEntity();
        liepin.setMonitorDailyDetailLimit(0);
        env.liepinService.saveOrUpdateFirstSelective(liepin);
        var zhilian = new ZhilianConfigEntity();
        zhilian.setMonitorDailyDetailLimit(0);
        env.zhilianService.saveOrUpdateFirstSelective(zhilian);
        var first = favorite("99887660", false);
        for (String platform : List.of("job51", "liepin", "zhilian")) {
            var result = env.expectationService.reconcilePlatformFavorites(platform, List.of(first), false, false);
            assertTrue(result.success());
            assertEquals(1, result.remainingMissingDetails());
        }
        verifyNoInteractions(mockFetcher);
        job51.setMonitorDailyDetailLimit(1);
        env.job51Service.saveOrUpdateFirstSelective(job51);
        env.expectationService.reconcilePlatformFavorites("job51", List.of(first, favorite("99887661", false)), false, false);
        verify(mockFetcher, times(1)).fetchSingleJobDetail(eq("job51"), anyString(), anyString());

        clearInvocations(mockFetcher);
        job51.setMonitorDailyDetailLimit(60);
        env.job51Service.saveOrUpdateFirstSelective(job51);
        int batchCap = PlatformExpectationService.FAVORITE_MAX_DETAIL_BACKFILL_PER_SYNC;
        var queue = IntStream.range(0, batchCap + 2).mapToObj(i -> favorite(Integer.toString(99887660 + i), false)).toList();
        String lastTailId = Integer.toString(99887660 + batchCap + 1);
        env.expectationService.reconcilePlatformFavorites("job51", queue, false, false);
        verify(mockFetcher, never()).fetchSingleJobDetail(eq("job51"), anyString(), eq(lastTailId));
        env.expectationService.reconcilePlatformFavorites("job51", queue, false, false);
        verify(mockFetcher, times(1)).fetchSingleJobDetail(eq("job51"), anyString(), eq(lastTailId));
    }

    @Test
    void liepinAliasMatchesStoredJobAndOnlyConfirmedOpenEvidenceReopensIt() throws Exception {
        Env env = createEnv("favorite-reopened.db");
        LocalDateTime yesterday = LocalDateTime.now().minusDays(1).withNano(0);
        LiepinEntity old = new LiepinEntity();
        old.setJobId(86756715L);
        old.setUpdateTime(yesterday);
        old.setDelivered(1);
        old.setDeliveryStatus("已投递");
        old.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        old.setClosedAt(yesterday);
        env.liepinService.insertLiepinJob(old);
        var unknown = favorite("1986756715", false);
        env.expectationService.reconcilePlatformFavorites("liepin", List.of(unknown), false, false);
        assertEquals(BossService.OBS_CLOSED_CONFIRMED, env.liepinMapper.selectById(old.getJobId()).getObservationStatus());

        var jd = PlaywrightPlatformCommFetcher.parseSingleJobDetailDom("liepin",
                Map.of("jobName", "原岗位", "jobDescription", "负责店铺活动策划与经营数据分析"),
                "https://www.liepin.com/job/1986756715.shtml", "86756715");
        assertEquals(PlatformCommFetcher.STATUS_SUCCESS, jd.status());
        assertEquals("86756715", jd.externalJobKey());
        PlatformCommFetcher mockFetcher = mock(PlatformCommFetcher.class);
        when(mockFetcher.fetchSingleJobDetail(eq("liepin"), anyString(), eq("86756715"))).thenReturn(jd);
        env.expectationService.setCommFetcherForTesting(mockFetcher);
        var result = env.expectationService.reconcilePlatformFavorites("liepin", List.of(unknown), true, false);
        assertEquals(0, result.newlyInserted());
        assertEquals(1, result.detailsBackfilled());
        assertNull(env.liepinMapper.selectById(1986756715L));
        var refreshed = env.liepinMapper.selectById(old.getJobId());
        assertEquals(1, refreshed.getIsPlatformFavorite());
        assertEquals(BossService.OBS_ACTIVE, refreshed.getObservationStatus());
        assertNull(refreshed.getClosedAt());
        assertEquals(yesterday, refreshed.getUpdateTime());
        assertEquals("已投递", refreshed.getDeliveryStatus());

        env.liepinService.markLiepinJobClosedWithoutTouchingUpdatedAt(old.getJobId());
        env.expectationService.reconcilePlatformFavorites("liepin", List.of(favorite("1986756715", true)), false, false);
        assertEquals(BossService.OBS_ACTIVE, env.liepinMapper.selectById(old.getJobId()).getObservationStatus());
        verify(mockFetcher, times(1)).fetchSingleJobDetail(anyString(), anyString(), anyString());
    }

    @Test
    void concurrentFavoriteAndObservationReuseOneZhilianRow() throws Exception {
        Env env = createEnv("favorite-concurrent.db");
        env.trackService.ensureDefaultTrackExists();
        CountDownLatch start = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var observe = pool.submit(() -> {
                start.await();
                ZhilianJobDataEntity job = new ZhilianJobDataEntity();
                job.setJobId("CC_CONCURRENT");
                job.setJobTitle("采集岗位");
                return env.zhilianService.upsertObservedJob(job, "运营", false);
            });
            var favoriteSync = pool.submit(() -> {
                start.await();
                return env.expectationService.reconcilePlatformFavorites(
                        "zhilian", List.of(favorite("CC_CONCURRENT", false)), false, false);
            });
            start.countDown();
            assertNotNull(observe.get(10, TimeUnit.SECONDS));
            assertTrue(favoriteSync.get(10, TimeUnit.SECONDS).success());
        }
        var rows = env.zhilianService.listAllZhilianJobs();
        assertEquals(1, rows.size());
        assertEquals(1, rows.getFirst().getIsPlatformFavorite());
        var emptyDom = env.expectationService.reconcilePlatformFavorites("zhilian", List.of(), false, false);
        assertTrue(emptyDom.success());
        assertEquals(1, env.zhilianMapper.selectById(rows.getFirst().getId()).getIsPlatformFavorite());
    }

    private static PlatformFavoriteItem favorite(String key, boolean activeConfirmed) {
        return new PlatformFavoriteItem(key, null, "收藏岗位", "合成公司", null, null, null, null,
                null, null, null, null, null, null, "https://www.liepin.com/job/" + key + ".shtml",
                null, false, activeConfirmed);
    }

    @Test
    void crossPlatformSameNameExpectationsMergeAndOnlineResumesStayIsolated() throws Exception {
        Env env = createEnv("multi_platform_merge_and_resumes.db");
        env.trackService.ensureDefaultTrackExists();

        // 智联与猎聘探测到同名自选方向「电商运营」，应自动归并至同一个轨道并挂载两个平台
        env.expectationService.reconcileDetectedExpectations(
                ScoringModels.PLATFORM_ZHILIAN,
                ExpectationDetectionResult.success(ScoringModels.PLATFORM_ZHILIAN, "ok", List.of(
                        new DetectedExpectation("zl-exp-1", "电商运营 · 上海", "电商运营", null, "上海", null, "15-25K", 15, 25)
                ))
        );
        env.expectationService.reconcileDetectedExpectations(
                ScoringModels.PLATFORM_LIEPIN,
                ExpectationDetectionResult.success(ScoringModels.PLATFORM_LIEPIN, "ok", List.of(
                        new DetectedExpectation("lp-exp-1", "电商运营 · 上海", "电商运营", null, "上海", null, "18-28K", 18, 28)
                ))
        );
        var ecomTracks = env.trackService.listTracks(null).stream()
                .filter(t -> "电商运营".equals(t.getName())).toList();
        assertEquals(1, ecomTracks.size(), "跨平台同名自选方向应合并为同一轨道");
        assertTrue(ecomTracks.getFirst().getPlatforms().contains(ScoringModels.PLATFORM_ZHILIAN));
        assertTrue(ecomTracks.getFirst().getPlatforms().contains(ScoringModels.PLATFORM_LIEPIN));

        // 四个平台在线简历同步能力同时注册时，各自独立保存且 platformSyncSource 隔离
        PlatformResumeProvider pZhilian = mockProvider(ScoringModels.PLATFORM_ZHILIAN, "智联在线简历", "# 智联在线简历\n五年电商运营与增长转化经验");
        PlatformResumeProvider pLiepin = mockProvider(ScoringModels.PLATFORM_LIEPIN, "猎聘在线简历", "# 猎聘在线简历\n六年互联网产品与商业化经验");
        PlatformResumeProvider pJob51 = mockProvider(ScoringModels.PLATFORM_JOB51, "51job在线简历", "# 51job在线简历\n四年Java后端微服务架构经验");
        env.resumeService.setPlatformResumeProvidersForTesting(List.of(pZhilian, pLiepin, pJob51));

        assertEquals(List.of("liepin", "job51", "zhilian"), env.resumeService.listResumeSyncSupportedPlatforms());
        var r1 = env.resumeService.syncPlatformOnlineResume("zhilian", false).resume();
        var r2 = env.resumeService.syncPlatformOnlineResume("liepin", false).resume();
        var r3 = env.resumeService.syncPlatformOnlineResume("job51", false).resume();

        assertEquals("zhilian", r1.getPlatformSyncSource());
        assertEquals("liepin", r2.getPlatformSyncSource());
        assertEquals("job51", r3.getPlatformSyncSource());
        assertEquals(3, env.resumeService.countMasterResumes());

        // 跨平台期望绑定操作越界防护：不允许通过 /api/platforms/zhilian/... 修改猎聘的绑定记录
        var lpBindings = env.expectationService.getOverview(ScoringModels.PLATFORM_LIEPIN).expectations();
        assertFalse(lpBindings.isEmpty());
        Long lpBindingId = lpBindings.getFirst().id();
        assertThrows(IllegalArgumentException.class, () -> env.expectationService.updateBinding(
                ScoringModels.PLATFORM_ZHILIAN, lpBindingId, new UpdateExpectationBindingRequest(null, false, false)));
        assertThrows(IllegalArgumentException.class, () -> env.expectationService.createTrackFromExpectation(
                ScoringModels.PLATFORM_ZHILIAN, lpBindingId));
    }

    @Test
    void calibrationRegressionGuardsRejectMetaTitles404ChromeAndMatchLiepinPrefixIds() {
        // 1. 智联期望解析必须过滤「在线简历」等简历元数据，防止误建伪方向
        var bogusZl = ZhilianPlatformFeedProvider.parseExpectationsFromJson("""
                {"code":200,"data":{"list":[{"id":355223592,"name":"在线简历"}]}}
                """);
        assertTrue(bogusZl.isEmpty(), "不应把简历元数据『在线简历』误判为求职期望");

        // 2. DOM 简历清洗器必须拒绝 404 错误页和纯导航/ICP 版权样板，并保留真实简历正文
        assertNull(PlatformWebReadUtils.cleanResumeDomLines(List.of(
                "职位", "校园", "我们找遍了所有地方", "此页面似乎不存在", "4s后将进入猎聘首页", "返回首页"
        ), "猎聘在线简历"));
        assertNull(PlatformWebReadUtils.cleanResumeDomLines(List.of(
                "南宁站 [切换城市]", "在线简历", "求职意向 必填", "工作经历", "教育经历",
                "未经 Zhaopin.com 同意，不得转载本网站之所有招聘信息及作品 智联招聘网版权所有",
                "京ICP备12025925号", "关于我们", "联系我们"
        ), "智联招聘在线简历"));
        String cleanResume = PlatformWebReadUtils.cleanResumeDomLines(List.of(
                "京ICP备12025925号",
                "工作经历",
                "2020.01 - 2025.01",
                "五年电商运营与增长转化经验，主导天猫与拼多多店铺全链路运营，年度 GMV 增长 45%。",
                "熟练使用数据分析工具开展商品动销、投放 ROI 优化与客单价提升策略。"
        ), "智联招聘在线简历");
        assertNotNull(cleanResume);
        assertFalse(cleanResume.contains("京ICP备"));
        assertTrue(cleanResume.contains("GMV 增长 45%"));

        // 3. 51job 真实 {"status":"1","resultbody":{...}} 封包解析（收藏 + 在线简历）
        var j51Favs = Job51PlatformFeedProvider.parseFavoritesFromJson("""
                {"status":"1","message":"成功","resultbody":{"items":[
                  {"jobid":"99887766","jobname":"电商运营主管","coname":"优品科技","providesalary":"1.2-1.8万",
                   "workarea":"上海-浦东","jobHref":"https://jobs.51job.com/all/99887766.html"}
                ],"totalCount":1}}
                """);
        assertEquals(1, j51Favs.size());
        assertEquals("99887766", j51Favs.getFirst().externalJobKey());
        assertEquals("https://jobs.51job.com/all/99887766.html", j51Favs.getFirst().jobUrl());

        var j51Res = Job51PlatformResumeProvider.parseResumeJsonSnapshot("""
                {"status":"1","resultbody":{"resume":{
                  "baseinfo":{"degree":"本科","workyear":"4年","city":"上海"},
                  "selfEvaluation":"专注电商投放与私域转化，擅长直通车与千川优化。",
                  "work":[{"coname":"星河电商","position":"运营主管","timefrom":"2022-03","timeto":"至今","workdesc":"负责核心类目月销破百万"}]
                }}}
                """);
        assertNotNull(j51Res);
        assertTrue(j51Res.markdown().contains("星河电商"));

        // 4. 猎聘 job_id 规范化与 2 位前缀详情 URL 互认（86756715 <-> /job/1986756715.shtml）
        assertEquals("86756715", LiepinPlatformFeedProvider.extractCanonicalLiepinJobId(
                null, "https://www.liepin.com/job/1986756715.shtml?job_id=86756715&job_kind=2"));
        assertTrue(com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.isMatchingPlatformDetailKey(
                ScoringModels.PLATFORM_LIEPIN, "86756715", "1986756715"));
        assertEquals(
                "https://www.liepin.com/job/1986756715.shtml",
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl(
                        ScoringModels.PLATFORM_LIEPIN,
                        "https://www.liepin.com/job/1986756715.shtml",
                        "86756715")
        );

        // 5. 智联毫秒时间戳格式化与 DOM 求职意向子字段过滤回归
        assertEquals("2024.02 - 至今", PlatformWebReadUtils.formatResumePeriod("1706716800000", "0"));
        assertEquals("2023.02 - 2023.12", PlatformWebReadUtils.formatResumePeriod("1675180800000", "1701360000000"));
        var domExpects = ZhilianPlatformFeedProvider.parseDomExpectationRows(List.of(
                List.of("数据分析师", "6000-10000元/月", "南宁", "互联网电商、产业互联网平台、软件"),
                List.of("6000-10000元/月"),
                List.of("南宁"),
                List.of("互联网电商、产业互联网平台、软件"),
                List.of("跨境电商运营", "6000-10000元/月", "南宁", "互联网电商")
        ));
        assertEquals(2, domExpects.size(), "DOM 子字段碎片（纯薪资/纯城市/纯行业）应被过滤，仅保留真实职位意向");
        assertEquals("数据分析师", domExpects.get(0).positionName());
        assertEquals("南宁", domExpects.get(0).cityName());
        assertEquals("6-10K", domExpects.get(0).salaryDesc());
        assertEquals("跨境电商运营", domExpects.get(1).positionName());

        // 6. 智联表单标签/占位符过滤 + 猎聘 api-batch/parallel 打包简历解析 + 51job「我的51Job」括号标签与数组简历解析
        var formLabels = ZhilianPlatformFeedProvider.parseDomExpectationRows(List.of(
                List.of("期望职位"), List.of("期望行业"), List.of("期望城市"), List.of("工作性质"),
                List.of("请选择期望职位 0/5"), List.of("请选择期望行业 0/3"), List.of("请选择工作城市，如：北京 0/5")
        ));
        assertTrue(formLabels.isEmpty(), "不应将添加意向表单标题或占位符误识别为自选方向");

        var arrayJ51Res = Job51PlatformResumeProvider.parseResumeJsonSnapshot("""
                {"status":"1","resultbody":{"resumes":[
                  {"baseinfo":{"degree":"本科","city":"南宁"},
                   "selfEvaluation":"五年电商精细化运营经验，擅长店铺全链路搭建与爆款打造。",
                   "work":[{"coname":"优品电商","position":"店长","timefrom":"2022-01","timeto":"至今","workdesc":"操盘千万级旗舰店日常运营与推广"}]
                  }
                ]}}
                """);
        assertNotNull(arrayJ51Res);
        assertTrue(arrayJ51Res.markdown().contains("优品电商"));

        var batchedLiepin = LiepinPlatformResumeProvider.parseResumeJsonSnapshot("""
                {"flag":1,"data":[
                  {"flag":1,"data":{"completeFlag":true}},
                  {"flag":1,"data":{"resBasicInfo":{"eduLevelName":"本科","dqName":"南宁"},
                    "resWorkExps":[{"compName":"星辰电商","jobTitle":"电商运营主管","startDate":"2023-01","endDate":"至今","duties":"负责店铺全链路运营与增长"}]}}
                ]}
                """);
        assertNotNull(batchedLiepin);
        assertTrue(batchedLiepin.markdown().contains("星辰电商"));

        var myJobTabs = Job51PlatformFeedProvider.parseMyJobExpectationTabLabels(List.of(
                "网店店长(南宁)", "国内电商运营(南宁)"
        ));
        assertEquals(2, myJobTabs.size());
        assertEquals("网店店长", myJobTabs.get(0).positionName());
        assertEquals("南宁", myJobTabs.get(0).cityName());
        assertEquals("国内电商运营", myJobTabs.get(1).positionName());

        var snakeJob51Expects = Job51PlatformFeedProvider.parseExpectationsFromJson("""
                {"status":"1","resultbody":{"personInfo":{"intention_list":[
                  {"intention_id":"51-sn-1","position_name":"网店店长","job_area_name":"南宁","salary_desc":"8-12K"}
                ]}}}
                """);
        assertEquals(1, snakeJob51Expects.size());
        assertEquals("51-sn-1", snakeJob51Expects.getFirst().expectId());
        assertEquals("网店店长", snakeJob51Expects.getFirst().positionName());
        assertEquals("南宁", snakeJob51Expects.getFirst().cityName());
    }

    @Test
    void nationwideCityAppearsInCatalogSyncsAllFourPlatformsWithoutWarningsAndImportsFromBoss() throws Exception {
        Env env = createEnv("nationwide_city_sync.db");

        // 1. 城市候选列表应包含且置顶「全国」，且传入「全国」时商圈候选恒为空
        Map<String, Object> opts = env.profileService.getLocationOptions("全国");
        @SuppressWarnings("unchecked")
        List<String> cities = (List<String>) opts.get("cities");
        @SuppressWarnings("unchecked")
        List<String> districts = (List<String>) opts.get("districts");
        assertNotNull(cities);
        assertFalse(cities.isEmpty());
        assertEquals("全国", cities.getFirst(), "城市候选列表首位应提供「全国」");
        assertNotNull(districts);
        assertTrue(districts.isEmpty(), "选择「全国」时不应返回杂项商圈候选");

        // 2. 全局偏好设为「全国」后一键同步四平台，零告警且各平台正确落为全国/不限配置
        var profile = env.profileService.getOrCreateActiveProfile();
        profile.setHomeCity("全国");
        profile.setTargetRoles(List.of("产品经理"));
        env.profileService.saveProfileById(profile.getId(), profile, false);

        Map<String, Object> syncRes = env.profileService.applyProfileToAllPlatforms();
        @SuppressWarnings("unchecked")
        List<String> warnings = (List<String>) syncRes.get("warnings");
        assertTrue(warnings == null || warnings.isEmpty(), "同步「全国」至四平台不应出现字典未匹配告警: " + warnings);

        assertEquals("全国", env.bossService.getFirstConfig().getCityCode());
        assertEquals("0", env.zhilianService.getFirstConfig().getCityCode());
        assertEquals("0", env.zhilianService.loadZhilianConfig().getCityCode());
        assertEquals("全国", env.liepinService.getFirstConfig().getCity());
        assertEquals("", env.liepinService.loadLiepinConfig().getCityCode());
        assertTrue(env.job51Service.loadJob51Config().getJobArea().isEmpty());

        // 3. Boss 期望默认值与反向同步均保留「全国」
        Map<String, Object> bossDefaults = env.profileService.computeExpectedBossFilterDefaults();
        assertEquals(BossService.NATIONWIDE_CITY_CODE, bossDefaults.get("cityCode"));
        assertEquals("全国", bossDefaults.get("cityName"));

        profile.setHomeCity("上海");
        profile.setPreferredDistricts(List.of("浦东新区"));
        env.profileService.saveProfileById(profile.getId(), profile, false);
        var imported = env.profileService.syncFromBossConfig(true).profile();
        assertEquals("全国", imported.getHomeCity());
        assertTrue(imported.getPreferredDistricts().isEmpty(), "从 Boss 同步为「全国」时应清空旧城市商圈");

        // 4. 智联直接存中文「全国」加载时也应静默映射为 "0"
        var zlPatch = new com.zeqi.application.entity.ZhilianConfigEntity();
        zlPatch.setCityCode("全国");
        env.zhilianService.saveOrUpdateFirstSelective(zlPatch);
        assertEquals("0", env.zhilianService.loadZhilianConfig().getCityCode());
    }

    @Test
    void unlimitedHomeCityNormalizesToNationwideAndCompatibleWithBossColdStartAndLegacyRows() throws Exception {
        Env env = createEnv("unlimited_city_boss_compat.db");

        // 1. 冷启动兜底：即便 boss_option 尚未写入「全国」字典行，Boss 加载「全国」仍返回 100010000（绝不误退为 0）
        env.jdbc.update("DELETE FROM boss_option WHERE type = 'city' AND name = '全国'");
        var bossNationwide = new BossConfigEntity();
        bossNationwide.setCityCode("全国");
        env.bossService.saveOrUpdateFirstSelective(bossNationwide);
        assertEquals(List.of(BossService.NATIONWIDE_CITY_CODE), env.bossService.loadBossConfig().getCityCode());

        // 2. 用户手输「不限」保存时规范为「全国」，并把原本未覆写的 Boss 城市（上海）联动更新为「全国」
        env.jdbc.update("INSERT OR IGNORE INTO boss_option (type, name, code, sort_order) VALUES ('city', '上海', '101020100', 2)");
        var bossShanghai = new BossConfigEntity();
        bossShanghai.setCityCode("上海");
        env.bossService.saveOrUpdateFirstSelective(bossShanghai);
        var profile = env.profileService.getOrCreateActiveProfile();
        profile.setHomeCity("上海");
        env.profileService.saveProfileById(profile.getId(), profile, false);

        profile.setHomeCity("不限");
        var outcome = env.profileService.saveProfile(profile);
        assertEquals("全国", outcome.profile().getHomeCity(), "保存入口应将手输「不限」统一规范为「全国」");
        assertEquals("全国", env.bossService.getFirstConfig().getCityCode(), "未覆写的 Boss 城市应随「不限→全国」联动切换为全国");

        // 3. 兼容历史库里已存在的 home_city='不限'：一键同步、默认映射与运行时轨道均走全国 100010000
        env.bossService.saveOrUpdateFirstSelective(bossShanghai);
        env.jdbc.update("UPDATE user_preference_profile SET home_city = '不限' WHERE id = ?", profile.getId());

        Map<String, Object> defaults = env.profileService.computeExpectedBossFilterDefaults();
        assertEquals(BossService.NATIONWIDE_CITY_CODE, defaults.get("cityCode"));
        assertEquals("全国", defaults.get("cityName"));

        var baseBoss = new com.zeqi.worker.boss.BossConfig();
        baseBoss.setCityCode(List.of("101020100"));
        var track = new JobTrackEntity();
        var legacyUnlimitedProfile = PreferenceProfileDto.builder().homeCity("不限").build();
        assertEquals(List.of(BossService.NATIONWIDE_CITY_CODE),
                env.trackService.buildRuntimeBossConfig(baseBoss, track, legacyUnlimitedProfile).getCityCode(),
                "历史库 home_city='不限' 在 Boss 运行时应走全国 100010000，而非沿用上海");

        // 4. 留空 homeCity 仍按原逻辑回退继承 Boss 基础配置，不受影响
        var blankCityProfile = PreferenceProfileDto.builder().homeCity("").build();
        assertEquals(List.of("101020100"),
                env.trackService.buildRuntimeBossConfig(baseBoss, track, blankCityProfile).getCityCode());

        Map<String, Object> syncRes = env.profileService.applyProfileToAllPlatforms();
        @SuppressWarnings("unchecked")
        List<String> warnings = (List<String>) syncRes.get("warnings");
        assertTrue(warnings == null || warnings.isEmpty(), "历史「不限」同步四平台不应告警: " + warnings);
        assertEquals("全国", env.bossService.getFirstConfig().getCityCode());

        // 5. 历史「不限」同步 Boss 为「全国」后，再修改为具体城市（上海），三方继承应正常联动 Boss 更新为上海
        profile.setHomeCity("上海");
        var cascadeToShanghai = env.profileService.saveProfile(profile);
        assertEquals("上海", cascadeToShanghai.profile().getHomeCity());
        assertTrue(cascadeToShanghai.bossSyncedFields().contains("工作城市"),
                "历史「不限」与 Boss「全国」口径一致，切回上海应正常联动 Boss");
        assertEquals("上海", env.bossService.getFirstConfig().getCityCode());

        // 6. 全国模式主保存入口应自动清空商圈，保证评分与行情大盘口径统一
        profile.setHomeCity("全国");
        profile.setPreferredDistricts(List.of("浦东新区", "张江"));
        var nationwideSaved = env.profileService.saveProfile(profile).profile();
        assertEquals("全国", nationwideSaved.getHomeCity());
        assertTrue(nationwideSaved.getPreferredDistricts().isEmpty(), "全国模式主保存入口应清空意向商圈");
    }

    private static PlatformResumeProvider mockProvider(String platform, String title, String md) {
        PlatformResumeProvider p = mock(PlatformResumeProvider.class);
        when(p.supportsResumeSync(platform)).thenReturn(true);
        when(p.fetchOnlineResume(platform)).thenReturn(PlatformResumeFetchResult.success(
                platform, "ok", title, md, List.of()));
        return p;
    }
}
