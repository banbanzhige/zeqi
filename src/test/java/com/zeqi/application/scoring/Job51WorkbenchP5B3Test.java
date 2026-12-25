package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.baomidou.mybatisplus.core.config.GlobalConfig;
import com.baomidou.mybatisplus.core.toolkit.GlobalConfigUtils;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.mapper.Job51Mapper;
import com.zeqi.application.mapper.Job51OptionMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.Job51PlatformJobAdapter;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.Job51Service;
import com.zeqi.worker.job51.Job51;
import com.zeqi.worker.job51.Job51Config;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Phase 5-B3（51job 统一工作台、富字段 JSON 解析、持久化跨重启预算、历史同步隔离、异动与 10 维初筛）端到端单元测试。
 */
class Job51WorkbenchP5B3Test {

    @TempDir
    Path tempDir;

    private SQLiteDataSource dataSource;
    private JdbcTemplate jdbc;
    private SqlSessionTemplate sql;

    @BeforeEach
    void initDb() {
        dataSource = new SQLiteDataSource();
        dataSource.setUrl("jdbc:sqlite:" + tempDir.resolve("job51_p5b3.db").toAbsolutePath());
        MybatisConfiguration configuration = new MybatisConfiguration(
                new Environment("test", new SpringManagedTransactionFactory(), dataSource));
        GlobalConfig globalConfig = new GlobalConfig();
        GlobalConfig.DbConfig dbConfig = new GlobalConfig.DbConfig();
        dbConfig.setIdType(IdType.AUTO);
        globalConfig.setDbConfig(dbConfig);
        GlobalConfigUtils.setGlobalConfig(configuration, globalConfig);
        configuration.addMapper(Job51Mapper.class);
        configuration.addMapper(Job51OptionMapper.class);
        sql = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
        jdbc = new JdbcTemplate(dataSource);
        service().ensureJob51DataTable();
        migrate();
    }

    @Test
    void parseSearchApiJsonExtractsRichMetadataLabelsGeoAndNormalizesLink() {
        String sampleJson = """
                {
                  "status": "1",
                  "resultbody": {
                    "job": {
                      "items": [
                        {
                          "jobId": "159876543",
                          "jobName": "高级 Java 后端开发工程师",
                          "jobHref": "//jobs.51job.com/shanghai-pdxq/159876543.html",
                          "provideSalaryString": "2-3万/月",
                          "jobAreaString": "上海-浦东新区",
                          "jobAreaLevelDetail": {
                            "districtString": "浦东新区",
                            "landMarkString": "张江高科"
                          },
                          "degreeString": "本科",
                          "workYearString": "3-5年",
                          "issueDateString": "2026-11-27 09:00:00",
                          "ctmId": "889911",
                          "fullCompanyName": "云帆数科有限公司",
                          "industryType1Str": "计算机软件",
                          "companySizeString": "150-500人",
                          "companyTypeString": "民营公司",
                          "hrUid": "HR7766",
                          "hrName": "周女士",
                          "hrPosition": "资深招聘专员",
                          "jobTags": ["五险一金", "周末双休", "Java", "Spring Boot"],
                          "lon": "121.5921",
                          "lat": "31.2045"
                        }
                      ]
                    }
                  }
                }
                """;

        List<Job51Entity> parsed = Job51.parseSearchApiJson(sampleJson);
        assertEquals(1, parsed.size());
        Job51Entity job = parsed.get(0);
        assertEquals(159876543L, job.getJobId());
        assertEquals("高级 Java 后端开发工程师", job.getJobTitle());
        assertEquals("https://jobs.51job.com/shanghai-pdxq/159876543.html", job.getJobLink());
        assertEquals("2-3万/月", job.getJobSalaryText());
        assertEquals("上海-浦东新区", job.getJobArea());
        assertEquals("浦东新区", job.getBusinessDistrict());
        assertEquals("本科", job.getJobEduReq());
        assertEquals("3-5年", job.getJobExpReq());
        assertEquals("云帆数科有限公司", job.getCompName());
        assertEquals("计算机软件", job.getCompIndustry());
        assertEquals("150-500人", job.getCompScale());
        assertEquals("民营公司", job.getFinancingStage());
        assertEquals("周女士", job.getHrName());
        assertEquals("资深招聘专员", job.getHrTitle());
        assertEquals(121.5921, job.getLongitude(), 0.0001);
        assertEquals(31.2045, job.getLatitude(), 0.0001);
        assertEquals("PLATFORM_API", job.getGeoSource());
        assertNotNull(job.getJobLabels());
        assertTrue(job.getJobLabels().startsWith("["));
        List<String> labels = PreScreenScoringService.parseStringList(job.getJobLabels());
        assertTrue(labels.contains("Java"));
        assertTrue(labels.contains("周末双休"));
    }

    @Test
    void capabilitiesAndConfigDefaultsEnforceCollectOnlyDualGuard() {
        Job51PlatformJobAdapter adapter = new Job51PlatformJobAdapter(null, null);
        var cap = adapter.capabilities();
        assertEquals(ScoringModels.PLATFORM_JOB51, cap.getPlatform());
        assertEquals("ONE_CLICK_APPLY", cap.getDeliveryMode());
        assertTrue(cap.isScoringEnabled());
        assertTrue(cap.isSupportsMonitor());
        assertTrue(cap.isSupportsSingleDeliver());
        assertTrue(cap.isSupportsDetailFetch());
        assertTrue(cap.isHasHrActiveStatus());
        assertTrue(cap.isHasNativeGeoCoords());
        assertFalse(cap.isSupportsImageResume());

        Job51Config cfg = new Job51Config();
        assertEquals(Boolean.FALSE, cfg.getAutoDeliver(), "51job 默认必须为纯采集模式");
        assertEquals(Boolean.FALSE, cfg.getMonitorEnabled());
        assertEquals(30, cfg.getDailyDeliverLimit());

        cfg.setAutoDeliver(Boolean.TRUE);
        assertFalse(Job51.resolveEffectiveAutoDeliver(cfg, Boolean.FALSE));
        assertTrue(Job51.resolveEffectiveAutoDeliver(cfg, Boolean.TRUE));
        assertTrue(Job51.resolveEffectiveAutoDeliver(cfg, null));

        cfg.setAutoDeliver(Boolean.FALSE);
        assertFalse(Job51.resolveEffectiveAutoDeliver(cfg, Boolean.TRUE));
    }

    @Test
    void persistentAttemptBudgetAndHistorySyncSurviveRestartsAndMigrations() {
        String ts = LocalDate.now().atTime(8, 30).toString();
        for (int id = 1; id < 30; id++) {
            jdbc.update("INSERT INTO job51_data (job_id, delivered, update_time) VALUES (?, 1, ?)", id, ts);
        }
        migrate();

        // 已有 29 次历史当日已投递，跨实例预占第 30 次后拒绝第 31 次（即使回执待核对未标已投）
        assertEquals(29, service().countTodayDeliverAttempts());
        assertTrue(service().reserveDeliverAttempt(30));
        assertFalse(service().reserveDeliverAttempt(30));
        assertEquals(30, service().countTodayDeliverAttempts());
        assertEquals(29, service().countTodayDeliveredJobs());

        // 同一岗位详情补抓跨重启连续尝试 3 次，准确计 3 次
        jdbc.update("INSERT INTO job51_data (job_id, last_detail_fetched_at) VALUES (9001, ?)", ts);
        assertTrue(service().reserveDetailAttempt(3));
        service().touchDetailAttempted(9001L);
        assertTrue(service().reserveDetailAttempt(3));
        assertFalse(service().reserveDetailAttempt(3));
        assertEquals(3, service().countTodayDetailFetches());

        // 同步官网历史「已申请」：标记 delivered_at_unknown=1，重启反复迁移不伪造今天 delivered_at
        jdbc.update("INSERT INTO job51_data (job_id, job_title) VALUES (9002, '测试岗')");
        service().syncAlreadyDelivered(9002L);
        migrate();
        migrate();
        Job51Entity synced = service().getJob51ById(9002L);
        assertEquals(1, synced.getDelivered());
        assertEquals("已投递", synced.getDeliveryStatus());
        assertEquals(1, synced.getDeliveredAtUnknown());
        assertNull(synced.getDeliveredAt());
        assertEquals(29, service().countTodayDeliveredJobs());
    }

    @Test
    void upsertChangeDetectionAndPreScreenScoringWorkEndToEnd() {
        JobChangeLogService changeLogService = new JobChangeLogService(dataSource);

        Job51Entity v1 = new Job51Entity();
        v1.setJobId(88001L);
        v1.setJobTitle("Java 架构师");
        v1.setCompName("云帆数科");
        v1.setJobSalaryText("1.8-2.5万/月");
        v1.setJobArea("上海-浦东新区");
        v1.setBusinessDistrict("浦东新区");
        v1.setJobExpReq("3-5年");
        v1.setJobEduReq("本科");

        Job51Entity v2 = new Job51Entity();
        v2.setJobId(88001L);
        v2.setJobTitle("Java 架构师");
        v2.setCompName("云帆数科");
        v2.setJobSalaryText("2.5-3.5万/月");
        v2.setJobArea("上海-浦东新区");
        v2.setBusinessDistrict("浦东新区");
        v2.setJobExpReq("3-5年");
        v2.setJobEduReq("本科");
        v2.setCompIndustry("计算机软件");
        v2.setCompScale("150-500人");
        v2.setFinancingStage("民营公司");
        v2.setJobDescription("负责 Java / Spring Boot 核心高并发平台研发");
        v2.setJobLabels("[\"Java\",\"Spring Boot\",\"周末双休\"]");

        Job51Service svc = service();
        var r1 = svc.upsertObservedJob(v1, "Java", false);
        assertTrue(r1.isNew());
        assertNull(r1.entity().getLastDetailFetchedAt(), "列表摘要入库不得占用详情预算");

        var changes = changeLogService.detectAndRecordChanges(
                ScoringModels.PLATFORM_JOB51,
                Job51PlatformJobAdapter.toCanonical(v1).toScoringView(),
                Job51PlatformJobAdapter.toCanonical(v2).toScoringView(),
                LocalDateTime.now()
        );
        assertFalse(changes.isEmpty());
        assertEquals(ScoringModels.PLATFORM_JOB51, changes.get(0).getPlatform());
        assertEquals(JobChangeLogService.TYPE_SALARY_UP, changes.get(0).getChangeType());
        assertTrue(changeLogService.loadRecentChangesFeed(ScoringModels.PLATFORM_LIEPIN, 7, 10).isEmpty());

        Job51Service.SalaryInfo sal = Job51Service.parseSalary("2.5-3.5万/月");
        assertNotNull(sal);
        assertEquals(25, sal.minK);
        assertEquals(35, sal.maxK);

        ScoringModels.PreferenceProfileDto profile = ScoringModels.PreferenceProfileDto.builder()
                .homeCity("上海")
                .preferredDistricts(List.of("浦东新区"))
                .targetRoles(List.of("Java", "架构师"))
                .coreSkills(List.of("Java", "Spring Boot"))
                .expectedSalaryMinK(25)
                .expectedSalaryMaxK(35)
                .hardFloorSalaryK(18)
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(ScoringModels.HardVetoRules.builder().build())
                .build();

        PreScreenScoringService scoringService = new PreScreenScoringService(null, null);
        var eval = scoringService.evaluateSingleJob(
                ScoringModels.PLATFORM_JOB51,
                Job51PlatformJobAdapter.toCanonical(v2).toScoringView(),
                profile,
                Set.of(), Set.of(), Set.of(), null, List.of(), LocalDateTime.now()
        );
        assertNotNull(eval);
        assertEquals(ScoringModels.PLATFORM_JOB51, eval.getPlatform());
        assertTrue(eval.getTotalScore() >= 70.0, "匹配良好的 51job 岗位应得到高规则分，实际=" + eval.getTotalScore());
    }

    @Test
    void rescanLegacyJobPreservesOriginalCreateTimeAsFirstSeenAt() {
        String thirtyDaysAgo = LocalDateTime.now().minusDays(30).withNano(0).toString();
        jdbc.update("INSERT INTO job51_data (job_id, job_title, comp_name, create_time, first_seen_at) VALUES (?, ?, ?, ?, NULL)",
                77001L, "遗留老岗", "老公司", thirtyDaysAgo);

        Job51Entity rescanned = new Job51Entity();
        rescanned.setJobId(77001L);
        rescanned.setJobTitle("遗留老岗");
        rescanned.setCompName("老公司");
        service().upsertObservedJob(rescanned, "Java", false);

        Job51Entity updated = service().getJob51ById(77001L);
        assertNotNull(updated.getFirstSeenAt());
        assertTrue(updated.getFirstSeenAt().isBefore(LocalDateTime.now().minusDays(25)),
                "复扫旧岗补齐 first_seen_at 时必须沿用原 create_time，不得重置为今天: " + updated.getFirstSeenAt());
    }

    @Test
    void parse2026FieldsPreservesExplicitJobIdUnderAutoIdTypePreservesUpdateTimeAndSeedsNanningArea() {
        String sampleJson = """
                {
                  "status": "1",
                  "resultbody": {
                    "job": {
                      "items": [
                        {
                          "jobId": "171234567",
                          "jobName": "AI视频剪辑与电商运营",
                          "jobHref": "//jobs.51job.com/nanning-qxq/171234567.html",
                          "provideSalaryString": "8千-1.2万",
                          "jobAreaString": "南宁-青秀区",
                          "jobAreaLevelDetail": {
                            "cityString": "南宁",
                            "districtString": "青秀区",
                            "landMarkString": "万象城"
                          },
                          "fullCompanyName": "绿城数智科技有限公司",
                          "hrActiveStatusGreen": "当前活跃",
                          "hrIsOnline": true,
                          "isApply": true,
                          "jobDescribe": "负责AIGC短视频制作与抖音投流运营",
                          "jobTags": ["五险一金", "周末双休"]
                        }
                      ]
                    }
                  }
                }
                """;
        List<Job51Entity> parsed = Job51.parseSearchApiJson(sampleJson);
        assertEquals(1, parsed.size());
        Job51Entity job = parsed.get(0);
        assertEquals(171234567L, job.getJobId());
        assertEquals("当前活跃", job.getHrActiveStatus());
        assertEquals("南宁-青秀区-万象城", job.getCompanyAddress());
        assertEquals("已投递", job.getDeliveryStatus());

        Job51Service svc = service();
        svc.ensureJob51OptionTableAndData();
        String nanningCode = jdbc.queryForObject(
                "SELECT code FROM job51_option WHERE type = 'jobArea' AND name = '南宁'", String.class);
        assertEquals("140200", nanningCode);

        // 全局 IdType.AUTO 下 SQLite BIGINT PRIMARY KEY 绝不能被 rowid(1) 覆写 jobId
        var insertRes = svc.upsertObservedJob(job, "ai视频", false);
        assertTrue(insertRes.isNew());
        assertEquals(171234567L, insertRes.entity().getJobId());
        Job51Entity saved = svc.getJob51ById(171234567L);
        assertNotNull(saved);
        assertEquals("南宁-青秀区-万象城", saved.getCompanyAddress());
        assertEquals(1, saved.getDelivered());
        assertEquals(1, saved.getDeliveredAtUnknown());
        assertNull(saved.getDeliveredAt());
        String originalUpdateTime = saved.getUpdateTime();
        assertNotNull(originalUpdateTime);

        var scoringJob = Job51PlatformJobAdapter.toCanonical(saved).toScoringView();
        LocalDateTime now = saved.getHrStatusObservedAt().plusMinutes(1);
        var profile = ScoringModels.PreferenceProfileDto.builder()
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(ScoringModels.HardVetoRules.builder().build())
                .build();
        var eval = new PreScreenScoringService(null, null).evaluateSingleJob(
                ScoringModels.PLATFORM_JOB51, scoringJob, profile,
                Set.of(), Set.of(), Set.of(), null, List.of(), now);
        var freshness = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson())
                .get(ScoringModels.DIM_JOB_FRESHNESS);
        assertEquals(98.0, freshness.getScore(), 0.01, "当前活跃应计入岗位新鲜度");
        assertEquals("HOT", BossRecommendationService.evaluateResponseHeat(scoringJob, 1L, now).code());
        var market = new MarketInsightService(null, null).analyzeJobs(
                ScoringModels.PLATFORM_JOB51, List.of(scoringJob), null,
                null, null, null, null, null, null, null, false, 7, false, now,
                Map.of(), Map.of(), null, null, false);
        assertEquals(1, market.getKpi().getActiveHrJobCount());
        assertEquals(4, JobChangeLogService.hrHeatRank("5分钟前活跃"));

        // 复扫命中老岗位绝不能篡改 update_time，且应合并而非覆盖既有福利标签
        Job51Entity rescan = new Job51Entity();
        rescan.setJobId(171234567L);
        rescan.setJobTitle("AI视频剪辑与电商运营");
        rescan.setHrActiveStatus("刚刚活跃");
        rescan.setJobLabels("[\"AIGC\",\"短视频\",\"投流运营\",\"剪映\",\"电商运营\"]");
        svc.upsertObservedJob(rescan, "ai", false);
        Job51Entity afterRescan = svc.getJob51ById(171234567L);
        assertEquals(2, afterRescan.getSeenCount());
        assertEquals("刚刚活跃", afterRescan.getHrActiveStatus());
        assertTrue(PreScreenScoringService.parseStringList(afterRescan.getJobLabels())
                .containsAll(List.of("五险一金", "周末双休", "AIGC", "投流运营")),
                "51job 复扫应合并标签而非覆盖既有福利标签");
        assertEquals(originalUpdateTime, afterRescan.getUpdateTime(), "51job 复扫绝不能篡改 update_time");
    }

    @Test
    void cityOptionsDoNotDuplicateExistingNanningAlias() {
        Job51Service svc = service();
        svc.ensureJob51OptionTableAndData();
        jdbc.update("UPDATE job51_option SET name = '南宁市' WHERE type = 'jobArea' AND code = '140200'");

        svc.ensureJob51CityOptions();

        assertEquals(1, jdbc.queryForObject(
                "SELECT COUNT(*) FROM job51_option WHERE type = 'jobArea' AND code = '140200'", Integer.class));
        assertEquals("140200", svc.normalizeOptionCode("jobArea", "南宁市"));

        jdbc.update("INSERT INTO job51_option (type, name, code) VALUES ('jobArea', '南宁', '140200')");
        assertEquals("140200", svc.normalizeOptionCode("jobArea", "140200"));
    }

    @Test
    void rescanSelfHealsLegacyPlaceholderDetailLinkWithoutTouchingUpdateTime() {
        Job51Service svc = service();
        String originalUpdateTime = "2026-12-20T10:00:00";
        // 模拟历史入库的 /pc/jobdetail?jobId=... 异常兜底链接且无 JD 正文
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, last_detail_fetched_at, update_time)
                VALUES (173710967, '运维工程师', '某科技', 'https://we.51job.com/pc/jobdetail?jobId=173710967', '2026-12-22T23:55:00', ?)
                """, originalUpdateTime);

        Job51Entity rescan = new Job51Entity();
        rescan.setJobId(173710967L);
        rescan.setJobTitle("运维工程师");
        rescan.setJobSalaryText("1-1.5万");
        rescan.setJobArea("成都-高新区");
        rescan.setJobLink("https://jobs.51job.com/chengdu/173710967.html");

        Job51Service.UpsertObservationResult res = svc.upsertObservedJob(rescan, "运维工程师", false);
        assertNotNull(res);
        assertFalse(res.isNew());
        assertTrue(res.linkRepaired(), "历史 /pc/jobdetail 兜底链接被真实详情链接替换时应标记 linkRepaired");
        Job51Entity after = svc.getJob51ById(173710967L);
        assertEquals("https://jobs.51job.com/chengdu/173710967.html", after.getJobLink());
        assertEquals("1-1.5万", after.getJobSalaryText());
        assertEquals("成都-高新区", after.getJobArea());
        assertEquals(originalUpdateTime, after.getUpdateTime(), "复扫自愈链接绝不可篡改 update_time");

        // 即使尚在详情冷却期内，只要链接刚被修复且缺 JD，就应允许本轮立即重试补抓详情
        assertTrue(com.zeqi.worker.job51.Job51.isEligibleForJob51Detail(
                after, false, res.linkRepaired(), false,
                LocalDateTime.of(2026, 12, 22, 0, 0), Set.of()));
        assertFalse(com.zeqi.worker.job51.Job51.isEligibleForJob51Detail(
                after, false, false, false,
                LocalDateTime.of(2026, 12, 22, 0, 0), Set.of()),
                "未修复链接且在冷却期内的老岗仍应遵守冷却保护");
    }

    @Test
    void rescanAndCardHrefSelectionRejectCrossJobIdAndNonOfficialLinks() {
        Job51Service svc = service();
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, update_time)
                VALUES (123456789, '运维工程师', '甲公司', 'https://jobs.51job.com/all/123456789.html', '2026-12-20T10:00:00')
                """);

        // 1) 静态工具方法必须拒绝跨岗 ID 与非官方域名
        assertFalse(com.zeqi.worker.job51.Job51.isBetterJobLink(
                "https://jobs.51job.com/chengdu/987654321.html",
                "https://jobs.51job.com/all/123456789.html"));
        assertFalse(com.zeqi.worker.job51.Job51.isBetterJobLink(
                "https://jobs.51job.com/chengdu/987654321.html",
                "https://jobs.51job.com/all/123456789.html", 123456789L));
        assertFalse(com.zeqi.worker.job51.Job51.isBetterJobLink(
                "https://evil.example.com/chengdu/123456789.html",
                "https://jobs.51job.com/all/123456789.html", 123456789L));
        assertFalse(com.zeqi.worker.job51.Job51.isBetterJobLink(
                "https://jobs.51job.com@evil.example.com/chengdu/123456789.html",
                "https://jobs.51job.com/all/123456789.html", 123456789L));
        assertTrue(com.zeqi.worker.job51.Job51.isBetterJobLink(
                "https://jobs.51job.com/chengdu/123456789.html?s=sou&kw=运维",
                "https://jobs.51job.com/all/123456789.html", 123456789L));

        assertEquals("https://jobs.51job.com/all/123456789.html",
                com.zeqi.worker.job51.Job51.selectVerifiedCardHref(
                        List.of("https://evil.example.com/chengdu/123456789.html",
                                "https://jobs.51job.com/chengdu/987654321.html"),
                        123456789L));
        assertEquals("https://jobs.51job.com/chengdu-slq/123456789.html?s=sou",
                com.zeqi.worker.job51.Job51.selectVerifiedCardHref(
                        List.of("https://evil.example.com/chengdu/123456789.html",
                                "https://jobs.51job.com/chengdu-slq/123456789.html?s=sou"),
                        123456789L));

        // 2) 复扫入库必须阻止其他岗位地址与外部域名覆盖既有链接
        Job51Entity wrongIdIncoming = new Job51Entity();
        wrongIdIncoming.setJobId(123456789L);
        wrongIdIncoming.setJobLink("https://jobs.51job.com/chengdu/987654321.html");
        svc.upsertObservedJob(wrongIdIncoming, "运维", false);
        assertEquals("https://jobs.51job.com/all/123456789.html",
                svc.getJob51ById(123456789L).getJobLink());

        Job51Entity evilHostIncoming = new Job51Entity();
        evilHostIncoming.setJobId(123456789L);
        evilHostIncoming.setJobLink("https://evil.example.com/chengdu/123456789.html");
        svc.upsertObservedJob(evilHostIncoming, "运维", false);
        assertEquals("https://jobs.51job.com/all/123456789.html",
                svc.getJob51ById(123456789L).getJobLink());

        Job51Entity validCityIncoming = new Job51Entity();
        validCityIncoming.setJobId(123456789L);
        validCityIncoming.setJobLink("https://jobs.51job.com/chengdu/123456789.html");
        svc.upsertObservedJob(validCityIncoming, "运维", false);
        assertEquals("https://jobs.51job.com/chengdu/123456789.html",
                svc.getJob51ById(123456789L).getJobLink());
    }

    @Test
    void schemaMigrationAndDetailWritebackRepairLegacyPlaceholderUrlsWithoutTouchingUpdateTime() {
        String origUpdateA = "2026-12-20T08:00:00";
        String origUpdateB = "2026-12-20T09:00:00";
        String recentFetch = LocalDateTime.now().minusMinutes(10).toString();
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, job_description, last_detail_fetched_at, observation_status, update_time)
                VALUES (174563375, '研发专家', '阿里云计算', 'https://we.51job.com/pc/jobdetail?jobId=174563375', NULL, ?, 'ACTIVE', ?)
                """, recentFetch, origUpdateA);
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, job_description, last_detail_fetched_at, observation_status, update_time)
                VALUES (174563376, '运维工程师', '某科技', 'https://we.51job.com/pc/jobdetail?jobId=174563376', '已有完整 JD 正文', ?, 'ACTIVE', ?)
                """, recentFetch, origUpdateB);

        // 1) 启动迁移幂等自愈：占位链接统一升级为官方 /all/<id>.html，缺 JD 行解除旧失败冷却，已有 JD 行保留冷却，且绝不改 update_time
        migrate();
        Job51Service svc = service();
        Job51Entity afterMigA = svc.getJob51ById(174563375L);
        Job51Entity afterMigB = svc.getJob51ById(174563376L);
        assertEquals("https://jobs.51job.com/all/174563375.html", afterMigA.getJobLink());
        assertNull(afterMigA.getLastDetailFetchedAt(), "历史占位死链且缺 JD 的记录迁移修复后应清空失败冷却");
        assertEquals(origUpdateA, afterMigA.getUpdateTime(), "历史死链迁移绝不可篡改 update_time");
        assertEquals("https://jobs.51job.com/all/174563376.html", afterMigB.getJobLink());
        assertNotNull(afterMigB.getLastDetailFetchedAt(), "已有 JD 正文的记录迁移升级链接时应保留原冷却时间");
        assertEquals(origUpdateB, afterMigB.getUpdateTime());

        // 2) listActiveJobsMissingDetail 应返回缺 JD 且不在冷却期的历史在招岗，排除已有 JD 和已关闭/已忽略岗
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, job_description, last_detail_fetched_at, observation_status, user_ignored, update_time)
                VALUES (174563377, '冷却中岗', '丙司', 'https://jobs.51job.com/all/174563377.html', NULL, ?, 'ACTIVE', 0, '2026-12-20T10:00:00')
                """, recentFetch);
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, job_description, observation_status, user_ignored, update_time)
                VALUES (174563378, '已关闭岗', '丁司', 'https://jobs.51job.com/all/174563378.html', NULL, 'CLOSED_CONFIRMED', 0, '2026-12-20T10:00:00')
                """);
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, job_description, observation_status, user_ignored, user_archived, update_time)
                VALUES (174563379, '久未见软折叠岗', '戊司', 'https://jobs.51job.com/all/174563379.html', NULL, 'ACTIVE', 0, 2, '2026-12-20T10:00:00')
                """);
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, job_description, observation_status, user_ignored, user_archived, update_time)
                VALUES (174563380, '久未见归档岗', '己司', 'https://jobs.51job.com/all/174563380.html', NULL, 'STALE_ARCHIVED', 0, 0, '2026-12-20T10:00:00')
                """);
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, job_description, observation_status, user_ignored, user_archived, update_time)
                VALUES (174563381, '旧忽略态岗', '庚司', 'https://jobs.51job.com/all/174563381.html', NULL, 'IGNORED', 0, 0, '2026-12-20T10:00:00')
                """);
        List<Job51Entity> missing = svc.listActiveJobsMissingDetail(LocalDateTime.now().minusHours(24), 10);
        assertEquals(1, missing.size(), "历史缺 JD 回补必须排除 user_archived=2、STALE_ARCHIVED 与 IGNORED 岗位");
        assertEquals(174563375L, missing.getFirst().getJobId());

        // 3) 再次执行迁移幂等：不会误清已有非占位链接的冷却时间
        migrate();
        assertNotNull(svc.getJob51ById(174563377L).getLastDetailFetchedAt());

        // 4) 手动/扫描详情写回应同步升级更优官方城市链接并按“仅补空”补齐薪资/地区/HR，同时拒绝错岗链接且不改 update_time
        svc.updateDetailFields(174563375L, "完整 849 字 JD 正文", "杭州市余杭区", null, "[\"OSS\",\"Linux\"]",
                "https://jobs.51job.com/hangzhou/174563375.html", "3-5万", "杭州-余杭区", "王女士", "技术招聘");
        Job51Entity afterDetail = svc.getJob51ById(174563375L);
        assertEquals("https://jobs.51job.com/hangzhou/174563375.html", afterDetail.getJobLink());
        assertEquals("完整 849 字 JD 正文", afterDetail.getJobDescription());
        assertEquals("3-5万", afterDetail.getJobSalaryText());
        assertEquals("杭州-余杭区", afterDetail.getJobArea());
        assertEquals("余杭区", afterDetail.getBusinessDistrict());
        assertEquals("王女士", afterDetail.getHrName());
        assertEquals("技术招聘", afterDetail.getHrTitle());
        assertEquals(origUpdateA, afterDetail.getUpdateTime());

        // 5) 收藏同步已有行修复链接与 adapter 出库兜底规范化
        assertFalse(svc.repairJobLinkIfBetter(174563375L, "https://jobs.51job.com/chengdu/999999999.html"));
        assertEquals("https://jobs.51job.com/hangzhou/174563375.html", svc.getJob51ById(174563375L).getJobLink());
        assertTrue(svc.repairJobLinkIfBetter(174563376L, "https://jobs.51job.com/chengdu/174563376.html"));
        assertEquals("https://jobs.51job.com/chengdu/174563376.html", svc.getJob51ById(174563376L).getJobLink());
        assertEquals(origUpdateB, svc.getJob51ById(174563376L).getUpdateTime());

        Job51Entity rawLegacy = new Job51Entity();
        rawLegacy.setJobId(174563399L);
        rawLegacy.setJobLink("https://we.51job.com/pc/jobdetail?jobId=174563399");
        assertEquals("https://jobs.51job.com/all/174563399.html",
                Job51PlatformJobAdapter.toCanonical(rawLegacy).getJobUrl());
    }

    @Test
    void detailHrCardParserAndEnrichWritebackExtractVueSfcHrFieldsWithoutTouchingUpdateTime() {
        // 1) 现网 .hr-card .ict .iname + .itag span.at 双段（职位 + " · 活跃度"）
        Job51.DetailHrInfo fullCard = Job51.parseDetailHrInfo(
                " 吴先生 ", List.of("招聘经理", " · 7小时前活跃"), null, null, null, null);
        assertEquals("吴先生", fullCard.hrName());
        assertEquals("招聘经理", fullCard.hrTitle());
        assertEquals("7小时前活跃", fullCard.hrActiveStatus());

        // 2) 仅展示招聘官职位、不渲染活跃度（如实测 174043779）
        Job51.DetailHrInfo titleOnly = Job51.parseDetailHrInfo(
                "张先生", List.of("招聘", ""), null, null, null, null);
        assertEquals("张先生", titleOnly.hrName());
        assertEquals("招聘", titleOnly.hrTitle());
        assertNull(titleOnly.hrActiveStatus());

        // 3) 仅展示活跃度、不展示职位
        Job51.DetailHrInfo activeOnly = Job51.parseDetailHrInfo(
                "李女士", List.of(" · 刚刚活跃"), null, null, null, null);
        assertEquals("李女士", activeOnly.hrName());
        assertNull(activeOnly.hrTitle());
        assertEquals("刚刚活跃", activeOnly.hrActiveStatus());

        // 4) 职位含“在线”二字不得误判为活跃状态
        Job51.DetailHrInfo onlineInTitle = Job51.parseDetailHrInfo(
                "赵先生", List.of("在线教育招聘专员"), null, null, null, null);
        assertEquals("赵先生", onlineInTitle.hrName());
        assertEquals("在线教育招聘专员", onlineInTitle.hrTitle());
        assertNull(onlineInTitle.hrActiveStatus());

        // 5) 历史旧选择器兜底与空卡片不伪造
        Job51.DetailHrInfo legacy = Job51.parseDetailHrInfo(null, List.of(), null, "周女士", "HRBP", "今日活跃");
        assertEquals("周女士", legacy.hrName());
        assertEquals("HRBP", legacy.hrTitle());
        assertEquals("今日活跃", legacy.hrActiveStatus());
        Job51.DetailHrInfo empty = Job51.parseDetailHrInfo(null, List.of(), null, null, null, null);
        assertNull(empty.hrName());
        assertNull(empty.hrTitle());
        assertNull(empty.hrActiveStatus());

        // 6) 端到端 enrichDetailFromCurrentPage -> Job51Service.updateDetailFields 写库且严禁修改 update_time
        String originalUpdateTime = "2026-12-20T09:15:00";
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_link, observation_status, update_time)
                VALUES (173148256, '运维工程师', '成都示例科技', 'https://jobs.51job.com/chengdu/173148256.html', 'ACTIVE', ?)
                """, originalUpdateTime);

        Page page = mock(Page.class);
        Locator emptyLoc = mock(Locator.class);
        when(emptyLoc.count()).thenReturn(0);
        when(emptyLoc.first()).thenReturn(emptyLoc);
        when(page.locator(anyString())).thenReturn(emptyLoc);
        when(page.url()).thenReturn("https://jobs.51job.com/chengdu/173148256.html");

        Locator jdLoc = mock(Locator.class);
        when(jdLoc.count()).thenReturn(1);
        when(jdLoc.first()).thenReturn(jdLoc);
        when(jdLoc.textContent()).thenReturn("负责生产集群监控与故障排查。");
        when(page.locator(".bmsg.job_msg.inbox")).thenReturn(jdLoc);

        Locator hrNameLoc = mock(Locator.class);
        when(hrNameLoc.count()).thenReturn(1);
        when(hrNameLoc.first()).thenReturn(hrNameLoc);
        when(hrNameLoc.textContent()).thenReturn("吴先生");
        when(page.locator(".hr-card .ict .iname")).thenReturn(hrNameLoc);

        Locator tagSpan0 = mock(Locator.class);
        when(tagSpan0.textContent()).thenReturn("招聘经理");
        Locator tagSpan1 = mock(Locator.class);
        when(tagSpan1.textContent()).thenReturn(" · 7小时前活跃");
        Locator hrTagLoc = mock(Locator.class);
        when(hrTagLoc.count()).thenReturn(2);
        when(hrTagLoc.nth(0)).thenReturn(tagSpan0);
        when(hrTagLoc.nth(1)).thenReturn(tagSpan1);
        when(page.locator(".hr-card .ict .itag span.at")).thenReturn(hrTagLoc);

        Job51Service svc = service();
        Job51 worker = new Job51(svc);
        Job51Entity enriched = new Job51Entity();
        enriched.setJobId(173148256L);
        Boolean ok = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                worker, "enrichDetailFromCurrentPage", page, 173148256L, enriched);
        assertEquals(Boolean.TRUE, ok);
        assertEquals("吴先生", enriched.getHrName());
        assertEquals("招聘经理", enriched.getHrTitle());
        assertEquals("7小时前活跃", enriched.getHrActiveStatus());

        Job51Entity saved = svc.getJob51ById(173148256L);
        assertEquals("负责生产集群监控与故障排查。", saved.getJobDescription());
        assertEquals("吴先生", saved.getHrName());
        assertEquals("招聘经理", saved.getHrTitle());
        assertEquals("7小时前活跃", saved.getHrActiveStatus());
        assertNotNull(saved.getHrStatusObservedAt());
        assertEquals(originalUpdateTime, saved.getUpdateTime(), "51job 详情补抓 HR 字段绝不可篡改 update_time");
    }

    @Test
    void detailMsgLtypeExtractsPureAreaAndSearchJsonFiltersDuplicateExpEduLabels() {
        // 1) 无竖线空格分隔的现网 `.msg.ltype`：只提纯地区，不把经验/学历/语言混入 jobArea
        Job51.DetailMsgMeta spaced = Job51.parseDetailMsgMeta("杭州-萧山区\u00A0无需经验 大专 英语良好");
        assertEquals("杭州-萧山区", spaced.area());
        assertEquals("无需经验", spaced.experience());
        assertEquals("大专", spaced.degree());

        // 2) 经典竖线分隔 `.msg.ltype` 保持兼容
        Job51.DetailMsgMeta piped = Job51.parseDetailMsgMeta("北京-朝阳区 | 3-5年经验 | 本科 | 招2人");
        assertEquals("北京-朝阳区", piped.area());
        assertEquals("3-5年经验", piped.experience());
        assertEquals("本科", piped.degree());

        // 3) 搜索接口 JSON：与 workYearString/degreeString 重复的标签不再写入 jobLabels，保留真正福利/岗位标签
        String json = """
                {
                  "resultbody": {
                    "job": {
                      "items": [
                        {
                          "jobId": 175500001,
                          "jobName": "售后服务工程师（杭州）",
                          "provideSalaryString": "5千-1万·13薪",
                          "jobAreaString": "杭州-萧山区",
                          "workYearString": "无需经验",
                          "degreeString": "大专",
                          "jobTags": ["无需经验", "大专", "五险一金"],
                          "welfareList": ["周末双休"],
                          "termStr": "大专"
                        }
                      ]
                    }
                  }
                }
                """;
        List<Job51Entity> parsed = Job51.parseSearchApiJson(json);
        assertEquals(1, parsed.size());
        List<String> labels = PreScreenScoringService.parseStringList(parsed.get(0).getJobLabels());
        assertEquals(List.of("五险一金", "周末双休"), labels, "与独立经验/学历字段重复的标签应自动去重");
    }

    @Test
    void dirtyJob51AreaVariantsParseRecoverExpEduAndSelfHealWithoutTouchingUpdateTime() {
        // 1) 逐一覆盖 beta.5 真机反馈全部 5 类 `.msg.ltype` / 脏 `job_area` 样本
        Job51.DetailMsgMeta singleYear = Job51.parseDetailMsgMeta("杭州-滨江区\n1年\n大专");
        assertEquals("杭州-滨江区", singleYear.area());
        assertEquals("1年", singleYear.experience());
        assertEquals("大专", singleYear.degree());

        Job51.DetailMsgMeta multiLine = Job51.parseDetailMsgMeta("杭州-萧山区\n无需经验\n大专\n英语良好");
        assertEquals("杭州-萧山区", multiLine.area());
        assertEquals("无需经验", multiLine.experience());
        assertEquals("大专", multiLine.degree());

        Job51.DetailMsgMeta glued = Job51.parseDetailMsgMeta("杭州-钱塘区2年及以上本科招1人");
        assertEquals("杭州-钱塘区", glued.area());
        assertEquals("2年及以上", glued.experience());
        assertEquals("本科", glued.degree());

        Job51.DetailMsgMeta rangeHeadcount = Job51.parseDetailMsgMeta("杭州-滨江区\n2-3年\n大专\n招1人");
        assertEquals("杭州-滨江区", rangeHeadcount.area());
        assertEquals("2-3年", rangeHeadcount.experience());
        assertEquals("大专", rangeHeadcount.degree());

        Job51.DetailMsgMeta techEdu = Job51.parseDetailMsgMeta("杭州 | 无需经验 | 中技/中专 | 招10人");
        assertEquals("杭州", techEdu.area());
        assertEquals("无需经验", techEdu.experience());
        assertEquals("中技/中专", techEdu.degree());

        // RPO/代招详情页前置「客户公司：...」节点（2026-12-25 173621838 实机实证）
        Job51.DetailMsgMeta rpoClient = Job51.parseDetailMsgMeta("客户公司：云南众协运维风电电力科技有限公司 | 杭州 | 无需经验 | 中技/中专 | 招20人");
        assertEquals("杭州", rpoClient.area());
        assertEquals("无需经验", rpoClient.experience());
        assertEquals("中技/中专", rpoClient.degree());

        Job51.DetailMsgMeta rpoOnlyClient = Job51.parseDetailMsgMeta("客户公司：云南众协运维风电电力科技有限公司");
        assertNull(rpoOnlyClient.area(), "纯客户公司前缀不得误判为地区");
        assertTrue(Job51.isDirtyJobArea("客户公司：云南众协运维风电电力科技有限公司"));

        // 无地区仅含经验/学历/语言要求时，不得把尾随「英语良好」误判为地区
        Job51.DetailMsgMeta noCityLang = Job51.parseDetailMsgMeta("无需经验 | 大专 | 英语良好");
        assertNull(noCityLang.area());
        assertEquals("无需经验", noCityLang.experience());
        assertEquals("大专", noCityLang.degree());

        assertFalse(Job51.isDirtyJobArea("烟台-招远市"), "正常含「招」字地名绝不可被误判为招人尾缀脏串");
        assertFalse(Job51.isDirtyJobArea("杭州-滨江区"));

        // 2) 历史库启动幂等自愈：直接插入脏历史行再跑 migrate()，确认零污染 update_time 且原地拆分回填地区/商圈/经验/学历/去重标签
        String oldTs = "2026-12-24T00:12:00";
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_area, job_exp_req, job_edu_req, job_labels, update_time)
                VALUES (150406946, '调试工程师', '浙江诺盾消防科技', ?, NULL, NULL, '["1年","大专","五险一金"]', ?)
                """, "杭州-滨江区\n1年\n大专", oldTs);
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_area, job_exp_req, job_edu_req, job_labels, update_time)
                VALUES (174427499, 'IT工程师', '杭州远大生物制药', ?, NULL, NULL, NULL, ?)
                """, "杭州-钱塘区2年及以上本科招1人", oldTs);
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_area, job_exp_req, job_edu_req, job_labels, update_time)
                VALUES (173621899, '代招运维', '河北中聘', ?, '无需经验', '中技/中专', NULL, ?)
                """, "客户公司：云南众协运维风电电力科技有限公司", oldTs);

        migrate();

        Job51Service svc = service();
        Job51Entity r1 = svc.getJob51ById(150406946L);
        assertEquals("杭州-滨江区", r1.getJobArea());
        assertEquals("滨江区", r1.getBusinessDistrict());
        assertEquals("1年", r1.getJobExpReq());
        assertEquals("大专", r1.getJobEduReq());
        assertEquals(List.of("五险一金"), PreScreenScoringService.parseStringList(r1.getJobLabels()));
        assertEquals(oldTs, r1.getUpdateTime(), "历史脏地区启动自愈绝不可修改 update_time");

        Job51Entity r2 = svc.getJob51ById(174427499L);
        assertEquals("杭州-钱塘区", r2.getJobArea());
        assertEquals("钱塘区", r2.getBusinessDistrict());
        assertEquals("2年及以上", r2.getJobExpReq());
        assertEquals("本科", r2.getJobEduReq());
        assertEquals(oldTs, r2.getUpdateTime());

        Job51Entity rRpo = svc.getJob51ById(173621899L);
        assertNull(rRpo.getJobArea(), "历史残留的「客户公司：...」脏地区应自动清零而非保留");
        assertEquals(oldTs, rRpo.getUpdateTime());

        // 3) 详情补抓 updateDetailFields 同步回写缺失的地区/经验/学历/HR 且不篡改 update_time
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_area, job_exp_req, job_edu_req, hr_name, update_time)
                VALUES (173621838, '急聘新能源运维人员', '河北中聘人力资源服务', NULL, NULL, NULL, NULL, ?)
                """, oldTs);
        svc.updateDetailFields(173621838L, "负责光伏电站日常巡检维护。", "杭州市西湖区", null,
                "[\"无需经验\",\"中技/中专\",\"包住\"]", "https://jobs.51job.com/hangzhou/173621838.html",
                "6-8千", "杭州", "张女士", "招聘主管", "今日活跃", "无需经验", "中技/中专");

        Job51Entity r3 = svc.getJob51ById(173621838L);
        assertEquals("杭州", r3.getJobArea());
        assertEquals("无需经验", r3.getJobExpReq());
        assertEquals("中技/中专", r3.getJobEduReq());
        assertEquals("张女士", r3.getHrName());
        assertEquals("招聘主管", r3.getHrTitle());
        assertEquals(List.of("包住"), PreScreenScoringService.parseStringList(r3.getJobLabels()));
        assertEquals(oldTs, r3.getUpdateTime(), "51job 详情补抓写回学历/经验/HR 绝不可篡改 update_time");

        // 4) 脏 business_district（"|" / "无需经验"）全链路收口：extractDistrictFromArea / 启动自愈 / 适配器读取 / 实时入库与详情更新
        assertNull(Job51.extractDistrictFromArea("杭州 | 无需经验 | 中技/中专"));
        assertNull(Job51.extractDistrictFromArea("杭州 无需经验 大专"));
        assertTrue(Job51.isDirtyBusinessDistrict("|"));
        assertTrue(Job51.isDirtyBusinessDistrict("无需经验"));
        assertTrue(Job51.isDirtyBusinessDistrict("钱塘区2年及以上本科招1人"));
        assertFalse(Job51.isDirtyBusinessDistrict("滨江区"));

        // 4a) 即使 job_area 已经干净，脏 business_district 仍须被启动自愈与适配器独立清掉，且不碰 update_time
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_area, business_district, job_exp_req, job_edu_req, update_time)
                VALUES (173621901, '运维', '测试A', '杭州', '|', '无需经验', '大专', ?)
                """, oldTs);
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_area, business_district, job_exp_req, job_edu_req, update_time)
                VALUES (173621902, '运维', '测试B', '杭州-滨江区', '无需经验', '1年', '大专', ?)
                """, oldTs);
        Job51Entity dirtyDistInMemory = svc.getJob51ById(173621901L);
        assertNull(Job51PlatformJobAdapter.toCanonical(dirtyDistInMemory).getBusinessDistrict(),
                "适配器读取干净 job_area + 脏 business_district 时必须过滤脏商圈");
        migrate();
        Job51Entity healedDist1 = svc.getJob51ById(173621901L);
        assertEquals("杭州", healedDist1.getJobArea());
        assertNull(healedDist1.getBusinessDistrict(), "无区县城市的脏商圈「|」启动自愈应清空为 NULL");
        assertEquals(oldTs, healedDist1.getUpdateTime());
        Job51Entity healedDist2 = svc.getJob51ById(173621902L);
        assertEquals("滨江区", healedDist2.getBusinessDistrict(), "含区县城市的脏商圈应由干净地区重新派生");
        assertEquals(oldTs, healedDist2.getUpdateTime());

        // 4b) updateDetailFields 传入 jobLabels=null 时同样应去重库内既有重复经验/学历标签并清空纯脏 job_area，且不改 update_time
        jdbc.update("""
                INSERT INTO job51_data (job_id, job_title, comp_name, job_area, business_district, job_exp_req, job_edu_req, job_labels, update_time)
                VALUES (173621903, '代招运维', '测试C', '客户公司：某风电有限公司', '无需经验', NULL, NULL, '["无需经验","中技/中专"]', ?)
                """, oldTs);
        svc.updateDetailFields(173621903L, "负责风电设备巡检。", null, null, null,
                null, "6-8千", null, "张女士", "招聘主管", null, "无需经验", "中技/中专");
        Job51Entity r4 = svc.getJob51ById(173621903L);
        assertNull(r4.getJobArea(), "纯客户公司脏地区在详情更新无新地区时应清为 NULL");
        assertNull(r4.getBusinessDistrict(), "脏商圈应一并清为 NULL");
        assertNull(r4.getJobLabels(), "全部与经验/学历重复的既有标签在 jobLabels=null 路径也应去重清空为 NULL");
        assertEquals("无需经验", r4.getJobExpReq());
        assertEquals("中技/中专", r4.getJobEduReq());
        assertEquals(oldTs, r4.getUpdateTime());
    }

    private void migrate() {
        new ScoringSchemaInitializer(dataSource).ensureSchema();
    }

    private Job51Service service() {
        return new Job51Service(null, sql.getMapper(Job51OptionMapper.class), sql.getMapper(Job51Mapper.class), dataSource);
    }
}
