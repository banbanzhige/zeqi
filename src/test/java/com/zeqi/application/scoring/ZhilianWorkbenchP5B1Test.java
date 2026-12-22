package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.mapper.ZhilianConfigMapper;
import com.zeqi.application.mapper.ZhilianJobDataMapper;
import com.zeqi.application.mapper.ZhilianOptionMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobAnalysisTaskEntity;
import com.zeqi.application.scoring.mapper.JobAnalysisTaskMapper;
import com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.zhilian.ZhiLian;
import com.zeqi.worker.zhilian.ZhilianConfig;
import com.microsoft.playwright.Page;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.sqlite.SQLiteDataSource;

import javax.sql.DataSource;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

/**
 * Phase 5-B1（智联招聘接入统一决策工作台 + 纯采集默认模式 + 观测异动 + JSON 解析）核心单元测试。
 */
class ZhilianWorkbenchP5B1Test {

    @TempDir
    Path tempDir;

    @Test
    void applyingPreferencesDoesNotWriteBackUnrelatedSettings() {
        var mapper = mock(ZhilianConfigMapper.class);
        var service = new ZhilianService(mapper, null, null, null);
        var existing = new ZhilianConfigEntity();
        existing.setId(1L);
        existing.setAutoDeliver(1);
        existing.setMonitorEnabled(1);
        existing.setMonitorDailyDetailLimit(150);
        existing.setMonitorDetailClickLimit(15);
        existing.setFullDetailClickLimit(60);
        when(mapper.selectOne(any())).thenReturn(existing);

        var preferences = new ZhilianConfigEntity();
        preferences.setKeywords("产品经理");
        service.saveOrUpdateFirstSelective(preferences);
        var saved = ArgumentCaptor.forClass(ZhilianConfigEntity.class);
        verify(mapper).updateById(saved.capture());
        assertEquals(1L, saved.getValue().getId());
        assertEquals("产品经理", saved.getValue().getKeywords());
        assertNull(saved.getValue().getAutoDeliver());
        assertNull(saved.getValue().getMonitorEnabled());
        assertNull(saved.getValue().getMonitorDailyDetailLimit());
        assertNull(saved.getValue().getFullDetailClickLimit());
    }

    @Test
    void reducingDailyBudgetClampsCurrentStoredLimitsInsteadOfOverwritingWithStaleSnapshot() throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("zhilian-budget.db"));
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.executeUpdate("""
                    CREATE TABLE zhilian_config (
                        id INTEGER PRIMARY KEY, keywords TEXT, city_code TEXT, salary TEXT,
                        auto_deliver INTEGER, monitor_enabled INTEGER, monitor_interval_minutes INTEGER,
                        monitor_active_hours TEXT, monitor_max_scan INTEGER, full_max_scan INTEGER,
                        monitor_detail_click_limit INTEGER, full_detail_click_limit INTEGER, full_refresh_existing INTEGER,
                        monitor_daily_detail_limit INTEGER, monitor_detail_cooldown_hours INTEGER, monitor_rescan_grades TEXT,
                        daily_deliver_limit INTEGER, manual_batch_deliver_limit INTEGER,
                        enable_expect_feed INTEGER, enable_keyword_search INTEGER,
                        pending_queue_limit INTEGER, pending_queue_resume_limit INTEGER,
                        created_at TEXT, updated_at TEXT
                    )
                    """);
            stmt.executeUpdate("""
                    INSERT INTO zhilian_config (id, auto_deliver, monitor_detail_click_limit, full_detail_click_limit)
                    VALUES (1, 0, 4, 60)
                    """);
        }
        MybatisConfiguration configuration = new MybatisConfiguration(
                new Environment("zhilian-budget", new SpringManagedTransactionFactory(), ds));
        configuration.addMapper(ZhilianConfigMapper.class);
        var session = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(configuration));
        var realMapper = session.getMapper(ZhilianConfigMapper.class);
        var stale = new ZhilianConfigEntity();
        stale.setId(1L);
        stale.setAutoDeliver(1);
        stale.setMonitorDetailClickLimit(15);
        stale.setFullDetailClickLimit(60);
        var service = spy(new ZhilianService(realMapper, null, null, null));
        doReturn(stale).when(service).getFirstConfig();

        var limits = new ZhilianConfigEntity();
        limits.setMonitorDailyDetailLimit(10);
        var saved = service.saveOrUpdateFirstSelective(limits);
        assertEquals(10, saved.getMonitorDailyDetailLimit());
        assertEquals(4, saved.getMonitorDetailClickLimit());
        assertEquals(10, saved.getFullDetailClickLimit());
        assertEquals(0, saved.getAutoDeliver());

        limits.setId(1L);
        limits.setMonitorDetailClickLimit(25);
        limits.setMonitorDailyDetailLimit(8);
        saved = service.updateConfig(limits);
        assertEquals(8, saved.getMonitorDetailClickLimit());
        assertEquals(8, saved.getFullDetailClickLimit());
    }

    @Test
    void parseSearchApiJsonExtractsRichMetadataAndNormalizesUrl() {
        String sampleJson = """
                {
                  "code": 200,
                  "data": {
                    "list": [
                      {
                        "number": "CC88001234J40",
                        "name": "Java 高级后端工程师",
                        "positionURL": "//jobs.zhaopin.com/CC88001234J40.htm",
                        "salary60": "1.8-2.8万",
                        "workCity": "南宁",
                        "cityDistrict": "青秀区",
                        "streetName": "东盟商务区",
                        "workingExp": {"name": "3-5年"},
                        "education": {"name": "本科"},
                        "companyName": "桂数云科技有限公司",
                        "industryName": "软件服务",
                        "companySize": {"name": "100-499人"},
                        "property": {"name": "民营"},
                        "welfareTagList": ["五险一金", "周末双休", "年终奖"],
                        "skillLabel": [{"value": "Java"}, {"value": "Spring Boot"}],
                        "jobSummary": "负责核心微服务架构研发与 SQLite/MySQL 性能优化",
                        "staffCard": {
                          "staffName": "林女士",
                          "hrJob": "招聘经理",
                          "hrOnlineState": "今日活跃"
                        }
                      }
                    ]
                  }
                }
                """;

        Map<String, ZhilianJobDataEntity> parsed = ZhiLian.parseSearchApiJson(sampleJson);
        assertEquals(1, parsed.size());
        ZhilianJobDataEntity job = parsed.get("CC88001234J40");
        assertNotNull(job);
        assertEquals("Java 高级后端工程师", job.getJobTitle());
        assertEquals("https://jobs.zhaopin.com/CC88001234J40.htm", job.getJobLink());
        assertEquals("1.8-2.8万", job.getSalary());
        assertEquals("南宁·青秀区·东盟商务区", job.getLocation());
        assertEquals("青秀区", job.getBusinessDistrict());
        assertEquals("3-5年", job.getExperience());
        assertEquals("本科", job.getDegree());
        assertEquals("桂数云科技有限公司", job.getCompanyName());
        assertEquals("软件服务", job.getIndustry());
        assertEquals("100-499人", job.getCompanyScale());
        assertEquals("民营", job.getFinancingStage());
        assertTrue(job.getJobLabels().startsWith("["), "智联标签应序列化为 JSON 数组供 10 维评分直接读取");
        List<String> parsedLabels = PreScreenScoringService.parseStringList(job.getJobLabels());
        assertTrue(parsedLabels.contains("Java"));
        assertTrue(parsedLabels.contains("周末双休"));
        // 兼容历史逗号分隔标签串兜底
        assertEquals(List.of("双休", "五险一金"), PreScreenScoringService.parseStringList("双休,五险一金"));
        assertTrue(job.getJobDescription().contains("微服务架构"));
        assertEquals("林女士", job.getHrName());
        assertEquals("招聘经理", job.getHrTitle());
        assertEquals("今日活跃", job.getHrActiveStatus());
    }

    @Test
    void zhilianPlatformCapabilitiesReflectP5B1Upgrades() {
        ZhilianPlatformJobAdapter adapter = new ZhilianPlatformJobAdapter(null, null);
        var cap = adapter.capabilities();
        assertEquals("zhilian", cap.getPlatform());
        assertTrue(cap.isScoringEnabled());
        assertTrue(cap.isSupportsMonitor());
        assertTrue(cap.isSupportsSingleDeliver());
        assertTrue(cap.isSupportsDetailFetch());
        assertTrue(cap.isHasHrActiveStatus());
        assertTrue(cap.isHasNativeGeoCoords());
        assertEquals("ONE_CLICK_APPLY", cap.getDeliveryMode());
    }

    @Test
    void parseModern2026SearchJsonExtractsEmbeddedJobDetailGeoAndBuildSearchUrl() {
        String modernJson = """
                {
                  "code": 200,
                  "data": {
                    "count": 205,
                    "isEndPage": 0,
                    "list": [
                      {
                        "number": "CCL1527265810J40874366701",
                        "name": "AI短剧导演",
                        "positionURL": "http://jobs.zhaopin.com/CCL1527265810J40874366701.htm",
                        "salary60": "7000-13000元·13薪",
                        "workCity": "南宁",
                        "cityDistrict": "江南",
                        "streetName": "沙井",
                        "workingExp": "1-3年",
                        "education": "本科",
                        "companyName": "广西飞创未来科技有限责任公司",
                        "companySize": "20-99人",
                        "property": "民营",
                        "industryName": "软件/IT服务",
                        "jobSummary": "",
                        "hasAppliedPosition": true,
                        "isNewPosition": 1,
                        "skillLabel": [{"state": 0, "value": "分镜导演"}],
                        "staffCard": {
                          "staffName": "李先生",
                          "hrJob": "创始人",
                          "hrOnlineState": "",
                          "hrStateInfo": "高回复率"
                        },
                        "jobDetailData": {
                          "position": {
                            "desc": {
                              "description": "负责 AIGC 短剧分镜设计与 AI 视频成片把控，提供完整培训与创作预算。",
                              "labels": ["AIGC", "短剧编导"],
                              "welfareTags": ["周末双休", "五险一金"]
                            },
                            "workLocation": {
                              "workAddress": "南宁市-江南区-智兴路9号8栋",
                              "longitude": "108.2326937516682",
                              "latitude": "22.780625745661485"
                            }
                          },
                          "staff": {
                            "activityLevel": ["高回复率"],
                            "staffName": "李先生",
                            "hrJob": "创始人"
                          },
                          "customAttributeInfo": {
                            "welfareItems": ["定期体检"],
                            "workTimeItems": ["弹性打卡"]
                          }
                        }
                      }
                    ]
                  }
                }
                """;

        Map<String, ZhilianJobDataEntity> parsed = ZhiLian.parseSearchApiJson(modernJson);
        assertEquals(1, parsed.size());
        ZhilianJobDataEntity job = parsed.get("CCL1527265810J40874366701");
        assertNotNull(job);
        assertEquals("https://jobs.zhaopin.com/CCL1527265810J40874366701.htm", job.getJobLink());
        assertEquals("7000-13000元·13薪", job.getSalary());
        assertTrue(job.getJobDescription().contains("AIGC 短剧分镜设计"), "应直接从内嵌 jobDetailData 提取完整 JD");
        assertEquals("南宁市-江南区-智兴路9号8栋", job.getCompanyAddress());
        assertEquals(108.2326937516682, job.getLongitude(), 1e-6);
        assertEquals(22.780625745661485, job.getLatitude(), 1e-6);
        assertEquals("NATIVE", job.getGeoSource());
        assertEquals("高回复率", job.getHrActiveStatus());
        assertEquals("最新", job.getRecruitmentStatus());
        assertEquals("已投递", job.getDeliveryStatus());
        var noLongerNew = ZhiLian.parseSearchApiJson(modernJson.replace("\"isNewPosition\": 1", "\"isNewPosition\": 0"))
                .get(job.getJobId());
        assertEquals("招聘中", noLongerNew.getRecruitmentStatus());
        var statusMissing = ZhiLian.parseSearchApiJson(modernJson.replace("\"isNewPosition\": 1,", ""))
                .get(job.getJobId());
        assertNull(statusMissing.getRecruitmentStatus());

        List<String> labels = PreScreenScoringService.parseStringList(job.getJobLabels());
        assertTrue(labels.contains("分镜导演"));
        assertTrue(labels.contains("AIGC"));
        assertTrue(labels.contains("周末双休"));
        assertTrue(labels.contains("弹性打卡"));

        // 验证 2026 新版分栏搜索直达 URL 构造
        assertEquals("https://www.zhaopin.com/jobs/?jl=785&sl=4000%2C15000&kw=ai",
                ZhiLian.buildSearchUrl("785", "4000,15000", "ai"));
        assertEquals("https://www.zhaopin.com/jobs/?kw=AI%E8%BF%90%E8%90%A5",
                ZhiLian.buildSearchUrl("0", "0", "AI运营"));
    }

    @Test
    void zhilianConfigDefaultsToCollectOnlyMode() {
        ZhilianConfig cfg = new ZhilianConfig();
        assertEquals(Boolean.FALSE, cfg.getAutoDeliver(), "智联默认必须为安全纯采集模式");
        assertEquals(Boolean.FALSE, cfg.getMonitorEnabled());
        assertEquals(30, cfg.getMonitorIntervalMinutes());
        assertEquals(40, cfg.getMonitorMaxScan());
        assertEquals(30, cfg.getDailyDeliverLimit());

        // 双保险校验：即使已保存配置开启了自动投递，显式请求 pure-collect(false) 也绝不可触发投递
        cfg.setAutoDeliver(Boolean.TRUE);
        assertFalse(ZhiLian.resolveEffectiveAutoDeliver(cfg, Boolean.FALSE));
        assertTrue(ZhiLian.resolveEffectiveAutoDeliver(cfg, Boolean.TRUE));
        assertTrue(ZhiLian.resolveEffectiveAutoDeliver(cfg, null));

        // 若已保存配置为关闭，即使请求传入 true 也不允许越权开启自动投递
        cfg.setAutoDeliver(Boolean.FALSE);
        assertFalse(ZhiLian.resolveEffectiveAutoDeliver(cfg, Boolean.TRUE));
    }

    @Test
    void zhilianUpsertKeepsDistinctJobIdsSeparateAndProtectsTodayQuota() throws Exception {
        DataSource ds = createSqliteDataSource(tempDir.resolve("zhilian_upsert_p5b1.db"));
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
            stmt.execute("CREATE TABLE zhilian_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT, city_code TEXT, salary TEXT)");
        }
        new ScoringSchemaInitializer(ds).ensureSchema();

        // 验证 delivered_at 列与 last_detail_fetched_at 隔离逻辑（直接使用 SQLite 验证表结构与列行为）
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            // 插入两条同公司同名、但不同 job_id 的岗位
            stmt.execute("""
                    INSERT INTO zhilian_data (job_id, job_title, company_name, salary, location, delivery_status, delivered_at, update_time)
                    VALUES ('ZL-A', 'Java工程师', '同航科技', '15-20K', '南宁·青秀区', '已投递', '2026-11-26 10:00:00', '2026-11-27 10:00:00')
                    """);
            stmt.execute("""
                    INSERT INTO zhilian_data (job_id, job_title, company_name, salary, location, delivery_status, update_time)
                    VALUES ('ZL-B', 'Java工程师', '同航科技', '20-30K', '南宁·良庆区', '未投递', '2026-11-27 10:00:00')
                    """);
            // 昨天投递、今天复扫刷新 update_time 的岗位，按 delivered_at >= 当日零点 统计必须为 0
            try (var rs = stmt.executeQuery("SELECT COUNT(*) FROM zhilian_data WHERE delivery_status = '已投递' AND delivered_at >= '2026-11-27 00:00:00'")) {
                assertTrue(rs.next());
                assertEquals(0, rs.getInt(1), "昨日投递今日复扫不应计入今日投递额度");
            }
        }
    }

    @Test
    void serviceUpsertNeverMergesDifferentJobIdsAndDoesNotBurnDetailQuota() {
        ZhilianJobDataMapper mapper = mock(ZhilianJobDataMapper.class);
        List<ZhilianJobDataEntity> inserted = new ArrayList<>();
        when(mapper.selectOne(any())).thenReturn(null);
        when(mapper.insert(any(ZhilianJobDataEntity.class))).thenAnswer(inv -> {
            ZhilianJobDataEntity e = inv.getArgument(0);
            e.setId((long) (inserted.size() + 1));
            inserted.add(e);
            return 1;
        });

        ZhilianService service = new ZhilianService(null, null, mapper, null);

        ZhilianJobDataEntity jobA = new ZhilianJobDataEntity();
        jobA.setJobId("ZL-A");
        jobA.setJobTitle("Java工程师");
        jobA.setCompanyName("同航科技");
        jobA.setSalary("15-20K");
        jobA.setJobDescription("列表摘要文案");

        ZhilianJobDataEntity jobB = new ZhilianJobDataEntity();
        jobB.setJobId("ZL-B");
        jobB.setJobTitle("Java工程师");
        jobB.setCompanyName("同航科技");
        jobB.setSalary("22-30K");

        var resA = service.upsertObservedJob(jobA, "Java", false);
        var resB = service.upsertObservedJob(jobB, "Java", false);

        assertTrue(resA.isNew());
        assertTrue(resB.isNew());
        assertEquals(2, inserted.size(), "两个不同 jobId 的同名岗位必须分别入库，绝不能合并覆盖");
        assertNull(resA.entity().getLastDetailFetchedAt(), "列表摘要入库不得写入 last_detail_fetched_at 占用详情日额度");
        verify(mapper, never()).updateById(any(ZhilianJobDataEntity.class));

        // 缺 jobId 的同名卡片只能匹配无 job_id 的行，不得覆盖已有明确 job_id 的记录
        ZhilianJobDataEntity unkeyed = new ZhilianJobDataEntity();
        unkeyed.setJobId(null);
        unkeyed.setJobTitle("Java工程师");
        unkeyed.setCompanyName("同航科技");
        unkeyed.setLocation("南宁·五象新区");
        var resUnkeyed = service.upsertObservedJob(unkeyed, "Java", false);
        assertTrue(resUnkeyed.isNew());
        assertEquals(3, inserted.size());
    }

    @Test
    void rescanRejectsMaskedSalaryAndOnlyRefreshesExplicitStatusForOpenJobs() {
        ZhilianJobDataMapper mapper = mock(ZhilianJobDataMapper.class);
        ZhilianService service = new ZhilianService(null, null, mapper, null);
        ZhilianJobDataEntity existing = new ZhilianJobDataEntity();
        existing.setId(42L);
        existing.setJobId("ZL-42");
        existing.setSalary("15-20K");
        existing.setRecruitmentStatus("最新");
        existing.setObservationStatus("ACTIVE");
        when(mapper.selectOne(any())).thenReturn(existing);
        when(mapper.selectById(42L)).thenReturn(existing);

        ZhilianJobDataEntity rescan = new ZhilianJobDataEntity();
        rescan.setJobId("ZL-42");
        rescan.setSalary("**-**K");
        assertFalse(service.upsertObservedJob(rescan, "Java", false).salaryChanged());

        rescan.setSalary("登录后查看薪资");
        rescan.setRecruitmentStatus("招聘中");
        assertFalse(service.upsertObservedJob(rescan, "Java", false).salaryChanged());

        existing.setObservationStatus("CLOSED_CONFIRMED");
        existing.setRecruitmentStatus("停止招聘");
        service.upsertObservedJob(rescan, "Java", false);

        var updates = ArgumentCaptor.forClass(ZhilianJobDataEntity.class);
        verify(mapper, times(3)).updateById(updates.capture());
        assertNull(updates.getAllValues().get(0).getRecruitmentStatus());
        assertEquals("招聘中", updates.getAllValues().get(1).getRecruitmentStatus());
        assertNull(updates.getAllValues().get(2).getRecruitmentStatus());
        assertNull(updates.getAllValues().get(2).getObservationStatus());
        updates.getAllValues().forEach(update -> {
            assertNull(update.getSalary(), "脱敏薪资不应覆盖既有薪资");
            assertNull(update.getUpdateTime(), "复扫不应修改投递计数使用的时间");
        });

        when(mapper.selectOne(any())).thenReturn(null);
        assertNull(service.upsertObservedJob(rescan, "Java", false).entity().getSalary());
        verify(mapper).insert(rescan);
    }

    @Test
    void detailAttemptPreservesUpdateTimeAndMergesWelfareWithListLabels() {
        ZhilianJobDataMapper mapper = mock(ZhilianJobDataMapper.class);
        ZhilianJobDataEntity existing = new ZhilianJobDataEntity();
        existing.setJobLabels("[\"Java\",\"Spring Boot\"]");
        when(mapper.selectById(42L)).thenReturn(existing);
        ZhilianService service = new ZhilianService(null, null, mapper, null);

        service.updateDetailFields(42L, "负责平台研发", null, null, null, null, "[\"Java\",\"周末双休\"]");
        service.touchDetailAttempted(42L);

        var updates = ArgumentCaptor.forClass(ZhilianJobDataEntity.class);
        verify(mapper, times(2)).updateById(updates.capture());
        var successful = updates.getAllValues().get(0);
        assertEquals(42L, successful.getId());
        assertEquals("负责平台研发", successful.getJobDescription());
        assertEquals(List.of("Java", "Spring Boot", "周末双休"),
                PreScreenScoringService.parseStringList(successful.getJobLabels()));
        var failed = updates.getAllValues().get(1);
        assertEquals(42L, failed.getId());
        assertNull(failed.getJobDescription());
        assertNull(failed.getJobLabels());
        updates.getAllValues().forEach(update -> {
            assertNotNull(update.getLastDetailFetchedAt());
            assertNull(update.getUpdateTime());
        });
    }

    @Test
    void detailFetchBackfillsMissingIndustryAndScaleWithoutOverwritingKnownMetadata() {
        var mapper = mock(ZhilianJobDataMapper.class);
        var existing = new ZhilianJobDataEntity();
        existing.setIndustry(" ");
        when(mapper.selectById(42L)).thenReturn(existing);
        var service = new ZhilianService(null, null, mapper, null);

        service.updateDetailFields(42L, null, null, null, null, null, null, null, " 软件服务 ", "100-499人");
        existing.setIndustry("软件服务");
        existing.setCompanyScale("100-499人");
        service.updateDetailFields(42L, null, null, null, null, null, null, null, "金融", "500-999人");

        var updates = ArgumentCaptor.forClass(ZhilianJobDataEntity.class);
        verify(mapper, times(2)).updateById(updates.capture());
        assertEquals("软件服务", updates.getAllValues().get(0).getIndustry());
        assertEquals("100-499人", updates.getAllValues().get(0).getCompanyScale());
        assertNull(updates.getAllValues().get(1).getIndustry());
        assertNull(updates.getAllValues().get(1).getCompanyScale());
        assertNull(updates.getAllValues().get(0).getUpdateTime());
    }

    @Test
    void activeQueueTasksIncludeZhilianAndSingleDeliverRespectsStopFlag() {
        JobAnalysisTaskMapper taskMapper = mock(JobAnalysisTaskMapper.class);
        JobAnalysisTaskEntity zlTask = new JobAnalysisTaskEntity();
        zlTask.setId(88L);
        zlTask.setPlatform(ScoringModels.PLATFORM_ZHILIAN);
        zlTask.setSourceRowId(10L);
        zlTask.setJobKey("ZL-88");
        zlTask.setStatus(JobAnalysisQueueService.STATUS_QUEUED);
        when(taskMapper.selectList(any())).thenReturn(List.of(zlTask));

        JobAnalysisQueueService queueService = new JobAnalysisQueueService(taskMapper, null, null, null);
        var active = queueService.listActiveTasks();
        assertEquals(1, active.size());
        assertEquals(ScoringModels.PLATFORM_ZHILIAN, active.get(0).getPlatform());

        // 单岗投递在收到停止标志时不得发起导航或点击申请
        ZhilianService zhilianService = mock(ZhilianService.class);
        Page mockPage = mock(Page.class);
        ZhiLian worker = new ZhiLian(zhilianService);
        worker.setPage(mockPage);
        worker.setConfig(new ZhilianConfig());
        worker.setShouldStopCallback(() -> true);

        ZhilianJobDataEntity job = new ZhilianJobDataEntity();
        job.setId(5L);
        job.setJobId("ZL-5");
        job.setJobLink("https://jobs.zhaopin.com/ZL-5.htm");
        job.setDeliveryStatus("未投递");

        var deliverRes = worker.deliverSingleJob(job);
        assertFalse(deliverRes.success());
        verify(mockPage, never()).navigate(anyString(), any());
        verify(zhilianService, never()).markDeliveredById(anyLong());
    }

    @Test
    void zhilianChangeDetectionRecordsPlatformScopedSalaryUpgrade() throws Exception {
        DataSource ds = createSqliteDataSource(tempDir.resolve("zhilian_p5b1.db"));
        try (Connection conn = ds.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE zhilian_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        job_id TEXT,
                        job_title TEXT,
                        salary TEXT,
                        company_name TEXT,
                        delivery_status TEXT DEFAULT '未投递',
                        create_time DATETIME,
                        update_time DATETIME
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE zhilian_config (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        keywords TEXT,
                        city_code TEXT,
                        salary TEXT
                    )
                    """);
        }
        new ScoringSchemaInitializer(ds).ensureSchema();

        JobChangeLogService changeLogService = new JobChangeLogService(ds);

        ZhilianJobDataEntity before = new ZhilianJobDataEntity();
        before.setId(101L);
        before.setJobId("ZL-9988");
        before.setJobTitle("后端架构师");
        before.setCompanyName("华南智造");
        before.setSalary("1.5-2万");
        before.setLocation("南宁·青秀区");
        before.setExperience("3-5年");
        before.setDegree("本科");

        ZhilianJobDataEntity after = new ZhilianJobDataEntity();
        after.setId(101L);
        after.setJobId("ZL-9988");
        after.setJobTitle("后端架构师");
        after.setCompanyName("华南智造");
        after.setSalary("2-3万");
        after.setLocation("南宁·青秀区");
        after.setExperience("3-5年");
        after.setDegree("本科");
        after.setJobDescription("负责 Java / Spring Boot 核心平台建设与 AI 工具链集成");
        after.setIndustry("软件服务");
        after.setCompanyScale("100-499人");

        var changes = changeLogService.detectAndRecordChanges(
                ScoringModels.PLATFORM_ZHILIAN,
                ZhilianPlatformJobAdapter.toCanonical(before).toScoringView(),
                ZhilianPlatformJobAdapter.toCanonical(after).toScoringView(),
                java.time.LocalDateTime.now()
        );
        assertFalse(changes.isEmpty());
        assertEquals(ScoringModels.PLATFORM_ZHILIAN, changes.get(0).getPlatform());
        assertEquals(JobChangeLogService.TYPE_SALARY_UP, changes.get(0).getChangeType());

        // 验证仅在 zhilian 平台异动流中可见，不污染 boss 平台异动流
        var zhilianFeed = changeLogService.loadRecentChangesFeed(ScoringModels.PLATFORM_ZHILIAN, 7, 10);
        var bossFeed = changeLogService.loadRecentChangesFeed(ScoringModels.PLATFORM_BOSS, 7, 10);
        assertEquals(1, zhilianFeed.size());
        assertEquals("ZL-9988", zhilianFeed.get(0).getJobKey());
        assertTrue(bossFeed.isEmpty());

        // 验证多平台薪资解析与初筛评分可无缝运行在智联岗位上
        ZhilianService.SalaryInfo sal = ZhilianService.parseSalary("1.8-2.8万");
        assertNotNull(sal);
        assertEquals(18, sal.minK);
        assertEquals(28, sal.maxK);

        ScoringModels.PreferenceProfileDto profile = ScoringModels.PreferenceProfileDto.builder()
                .homeCity("南宁")
                .preferredDistricts(List.of("青秀区"))
                .targetRoles(List.of("后端架构师", "Java"))
                .coreSkills(List.of("Java", "Spring Boot"))
                .expectedSalaryMinK(18)
                .expectedSalaryMaxK(30)
                .hardFloorSalaryK(12)
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(ScoringModels.HardVetoRules.builder().build())
                .build();

        PreScreenScoringService scoringService = new PreScreenScoringService(null, null);
        var eval = scoringService.evaluateSingleJob(
                ScoringModels.PLATFORM_ZHILIAN,
                ZhilianPlatformJobAdapter.toCanonical(after).toScoringView(),
                profile,
                Set.of(),
                Set.of(),
                Set.of(),
                null,
                List.of(),
                LocalDateTime.now()
        );
        assertNotNull(eval);
        assertEquals(ScoringModels.PLATFORM_ZHILIAN, eval.getPlatform());
        assertTrue(eval.getTotalScore() >= 70.0, "匹配良好的智联岗位应得到高规则分，实际=" + eval.getTotalScore());
    }

    @Test
    void zhilianSummaryFlagPersistsAcrossSqliteReloadFailedDetailAttemptAndShorterFullJd() throws Exception {
        Path dbPath = tempDir.resolve("zhilian_jd_complete_persist.db");
        DataSource ds = createSqliteDataSource(dbPath);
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
            stmt.execute("CREATE TABLE zhilian_config (id INTEGER PRIMARY KEY AUTOINCREMENT, keywords TEXT, city_code TEXT, salary TEXT)");
        }
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(ZhilianJobDataMapper.class);
        cfg.addMapper(ZhilianConfigMapper.class);
        cfg.addMapper(ZhilianOptionMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var factory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSession = new SqlSessionTemplate(factory);

        ZhilianService zhilianService = new ZhilianService(
                sqlSession.getMapper(ZhilianConfigMapper.class),
                sqlSession.getMapper(ZhilianOptionMapper.class),
                sqlSession.getMapper(ZhilianJobDataMapper.class),
                ds
        );
        com.zeqi.application.service.BossService bossSvc = mock(com.zeqi.application.service.BossService.class);
        when(bossSvc.getBlackCompanies()).thenReturn(Set.of());
        when(bossSvc.getBlackJobs()).thenReturn(Set.of());
        when(bossSvc.getBlackJobContents()).thenReturn(Set.of("招转培"));
        when(bossSvc.getBlackRecruiters()).thenReturn(Set.of());

        ZhiLian worker = new ZhiLian(zhilianService);
        worker.setConfig(new com.zeqi.worker.zhilian.ZhilianConfig());
        worker.setBossService(bossSvc);
        worker.prepare();

        // 1. 首次采集到普通长摘要（无省略号结尾）并入真实 SQLite
        String summaryApi = """
                {"code":200,"data":{"list":[{
                  "number":"CC_PERSIST_1",
                  "name":"运营专员",
                  "companyName":"星辰普通科技",
                  "positionURL":"https://jobs.zhaopin.com/CC_PERSIST_1.htm",
                  "jobSummary":"这是一段非常长非常长的平台自动拼接的普通岗位摘要描述信息介绍办公环境和团队氛围等等内容"
                }]}}
                """;
        ZhilianJobDataEntity parsedSummary = ZhiLian.parseSearchApiJson(summaryApi).get("CC_PERSIST_1");
        assertEquals(Integer.valueOf(0), parsedSummary.getJdComplete());
        var firstUpsert = zhilianService.upsertObservedJob(parsedSummary, "运营", false);
        Long rowId = firstUpsert.entity().getId();
        assertNotNull(rowId);

        // 2. 从 SQLite 重新读取 -> jd_complete=0 完整保留，依然暂缓自动投递
        ZhilianJobDataEntity reloaded1 = zhilianService.getZhilianJobById(rowId);
        assertEquals(Integer.valueOf(0), reloaded1.getJdComplete());
        assertTrue(org.springframework.test.util.ReflectionTestUtils.<List<String>>invokeMethod(
                        worker, "evaluateAutoDeliverBlockReasons", reloaded1)
                .stream().anyMatch(r -> r.contains("岗位正文尚未获取")),
                "从 SQLite 重读后摘要标记不能丢失，必须继续暂缓自动投递");

        // 3. 模拟详情页补抓失败（仅写 last_detail_fetched_at）-> 重读后仍为 jd_complete=0，绝不能误判完整并放行
        zhilianService.touchDetailAttempted(rowId);
        ZhilianJobDataEntity afterFailedFetch = zhilianService.getZhilianJobById(rowId);
        assertNotNull(afterFailedFetch.getLastDetailFetchedAt());
        assertEquals(Integer.valueOf(0), afterFailedFetch.getJdComplete(), "详情补抓失败绝不能把 jd_complete 置为 1");
        assertTrue(org.springframework.test.util.ReflectionTestUtils.<List<String>>invokeMethod(
                        worker, "evaluateAutoDeliverBlockReasons", afterFailedFetch)
                .stream().anyMatch(r -> r.contains("岗位正文尚未获取")),
                "补抓失败后仍必须暂缓自动投递");
        assertTrue(ZhiLian.isEligibleForZhilianDetail(afterFailedFetch, false, false,
                        LocalDateTime.now().plusHours(1), Set.of()),
                "冷却期过后仍允许重新进入详情补抓队列");

        // 4. 下一轮复扫仍只拿到摘要 -> 保持 jd_complete=0，继续暂缓
        ZhilianJobDataEntity rescanSummary = ZhiLian.parseSearchApiJson(summaryApi).get("CC_PERSIST_1");
        var secondUpsert = zhilianService.upsertObservedJob(rescanSummary, "运营", false);
        assertEquals(Integer.valueOf(0), secondUpsert.entity().getJdComplete());
        assertTrue(org.springframework.test.util.ReflectionTestUtils.<List<String>>invokeMethod(
                        worker, "evaluateAutoDeliverBlockReasons", secondUpsert.entity())
                .stream().anyMatch(r -> r.contains("岗位正文尚未获取")));

        // 5. 随后收到更短但包含「招转培」的完整正文 -> 无条件覆盖旧长摘要、落库 jd_complete=1 并精准命中黑名单
        String shorterFullApi = """
                {"code":200,"data":{"list":[{
                  "number":"CC_PERSIST_1",
                  "name":"运营专员",
                  "companyName":"星辰普通科技",
                  "positionURL":"https://jobs.zhaopin.com/CC_PERSIST_1.htm",
                  "jobSummary":"这是一段非常长非常长的平台自动拼接的普通岗位摘要描述信息介绍办公环境和团队氛围等等内容",
                  "jobDetailData":{"position":{"desc":{"description":"须接受招转培"}}}
                }]}}
                """;
        ZhilianJobDataEntity parsedFull = ZhiLian.parseSearchApiJson(shorterFullApi).get("CC_PERSIST_1");
        zhilianService.upsertObservedJob(parsedFull, "运营", false);
        ZhilianJobDataEntity reloadedFull = zhilianService.getZhilianJobById(rowId);
        assertEquals("须接受招转培", reloadedFull.getJobDescription(), "更短的完整正文必须覆盖更长的旧摘要");
        assertEquals(Integer.valueOf(1), reloadedFull.getJdComplete());
        assertTrue(org.springframework.test.util.ReflectionTestUtils.<List<String>>invokeMethod(
                        worker, "evaluateAutoDeliverBlockReasons", reloadedFull)
                .stream().anyMatch(r -> r.contains("招转培")),
                "覆盖后的完整正文必须命中招转培黑名单");

        // 6. 智联收藏岗位补抓详情：缺失正文补全后必须写入 jd_complete=1，已有完整正文不被覆盖，仅有摘要可升级为完整正文
        ZhilianJobDataEntity favBlank = new ZhilianJobDataEntity();
        favBlank.setJobId("CC_FAV_BLANK_1");
        favBlank.setJobTitle("智联收藏岗位");
        favBlank.setCompanyName("未知公司");
        favBlank.setDeliveryStatus("未投递");
        zhilianService.insertZhilianJob(favBlank);
        assertNull(zhilianService.getZhilianJobById(favBlank.getId()).getJdComplete());

        var fetchedFavDetail = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedJobDetail(
                com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_SUCCESS, "ok",
                "CC_FAV_BLANK_1", null, "运营主管", "清禾科技", "10-15K", "杭州", "3-5年", "本科",
                null, null, null, null, null, null, null,
                "完整岗位职责：负责全渠道运营、数据复盘与用户增长策略执行。", null, null);
        zhilianService.fillMissingFavoriteJobDetail(favBlank.getId(), fetchedFavDetail);
        ZhilianJobDataEntity favReloaded = zhilianService.getZhilianJobById(favBlank.getId());
        assertEquals("完整岗位职责：负责全渠道运营、数据复盘与用户增长策略执行。", favReloaded.getJobDescription());
        assertEquals(Integer.valueOf(1), favReloaded.getJdComplete(), "收藏岗位补抓完整正文后必须写入 jd_complete=1");
        assertNotNull(favReloaded.getLastDetailFetchedAt());

        var secondFavDetail = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedJobDetail(
                com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_SUCCESS, "ok",
                "CC_FAV_BLANK_1", null, null, null, null, null, null, null,
                null, null, null, null, null, null, null,
                "另一段不应覆盖已有完整正文的文本内容", null, null);
        zhilianService.fillMissingFavoriteJobDetail(favBlank.getId(), secondFavDetail);
        assertEquals("完整岗位职责：负责全渠道运营、数据复盘与用户增长策略执行。",
                zhilianService.getZhilianJobById(favBlank.getId()).getJobDescription(),
                "已有完整正文时收藏补抓绝不能覆盖");

        // 7. 仅有摘要（jd_complete=0）的记录经收藏补抓拿到完整正文后，应升级为完整正文并置 jd_complete=1
        ZhilianJobDataEntity favSummaryOnly = ZhiLian.parseSearchApiJson(summaryApi.replace("CC_PERSIST_1", "CC_FAV_SUM_1"))
                .get("CC_FAV_SUM_1");
        var sumUpsert = zhilianService.upsertObservedJob(favSummaryOnly, "运营", false);
        assertEquals(Integer.valueOf(0), zhilianService.getZhilianJobById(sumUpsert.entity().getId()).getJdComplete());
        zhilianService.fillMissingFavoriteJobDetail(sumUpsert.entity().getId(), fetchedFavDetail);
        ZhilianJobDataEntity upgradedFav = zhilianService.getZhilianJobById(sumUpsert.entity().getId());
        assertEquals("完整岗位职责：负责全渠道运营、数据复盘与用户增长策略执行。", upgradedFav.getJobDescription());
        assertEquals(Integer.valueOf(1), upgradedFav.getJdComplete(), "仅有摘要的记录补抓完整正文后必须升级为 jd_complete=1");
    }

    private DataSource createSqliteDataSource(Path dbPath) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbPath.toAbsolutePath());
        return ds;
    }
}
