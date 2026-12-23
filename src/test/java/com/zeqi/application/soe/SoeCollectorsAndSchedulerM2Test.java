package com.zeqi.application.soe;

import com.zeqi.application.notification.dto.NotificationModels;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.soe.collector.*;
import com.zeqi.application.soe.collector.SoeCollector.CollectedSoeItem;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.SoeConfigDto;
import com.zeqi.application.soe.dto.SoeModels.SourceCatalogFile;
import com.zeqi.application.soe.dto.SoeModels.SourceItemView;
import com.zeqi.application.soe.entity.SoeCatalogOverrideEntity;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.entity.SoeSourceSubscriptionEntity;
import com.zeqi.application.soe.mapper.SoeCatalogOverrideMapper;
import com.zeqi.application.soe.mapper.SoeJobMapper;
import com.zeqi.application.soe.mapper.SoeSourceSubscriptionMapper;
import com.zeqi.application.soe.service.*;
import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.Mockito;
import org.sqlite.SQLiteDataSource;

import java.lang.reflect.Field;
import java.net.URI;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.*;

/**
 * SOE-M2 5 大纯 HTTP 采集引擎、防 SSRF、劳务派遣排雷、目录熔断与截止提醒离线单元测试。
 */
class SoeCollectorsAndSchedulerM2Test {
    /** 手动选择的只读实机检查，仅访问内置来源的公开第一页，仅输出去重数量。 */
    @org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable(named = "ZEQI_PUBLIC_SOE_READ", matches = "true")
    @Test
    void publicNoticeFirstPageWhileBrowserIsOccupied() throws Exception {
        var coordinator = new com.zeqi.worker.scheduler.PlatformMonitorCoordinator();
        assertTrue(coordinator.tryAcquireBrowserSlot("boss"));
        try {
            var source = SourceItemView.builder().id("sydw_gxrc_recruit").engine("HTML_NOTICE")
                    .name("广西人才网事业单位").officialDomain("sydw.gxrc.com")
                    .listUrl("https://sydw.gxrc.com/Sydw/0").build();
            var stop = new java.util.concurrent.atomic.AtomicInteger();
            var items = new HtmlNoticeAndRssCollector().collect(source, null, List.of(), List.of(),
                    () -> stop.getAndIncrement() > 0);
            assertFalse(items.isEmpty());
            assertTrue(items.stream().allMatch(item -> item.getJobKey() != null && !item.getJobKey().isBlank()));
            assertEquals(items.size(), items.stream().map(CollectedSoeItem::getJobKey).distinct().count());
            assertEquals("boss", coordinator.getActiveBrowserPlatform());
            System.out.println("public-soe-deduplicated-rows=" + items.size());
        } finally { coordinator.releaseBrowserSlot("boss"); }
    }


    @Test
    void iguopinParserHandlesNegotiableFixedSalaryAndDistricts() throws Exception {
        String sampleJson = """
                {
                  "code": 200,
                  "msg": "ok",
                  "data": {
                    "list": [
                      {
                        "job_id": "gp-9001",
                        "job_name": "财务分析岗（2026届校招）",
                        "company_name": "中储粮集团广西分公司",
                        "department_cn": "中储粮集团",
                        "is_graduates": true,
                        "nature_cn": "校招",
                        "is_negotiable": false,
                        "min_wage": 8000,
                        "max_wage": 12000,
                        "months": 14,
                        "education_cn": "本科",
                        "experience_cn": "应届生",
                        "district_list": [{"area_cn": "广西-南宁市"}],
                        "major_cn": ["会计学", "财务管理"],
                        "contents": "负责财务报表分析与资金管理，双休五险二金。",
                        "refresh_time": "2026-12-06 10:00:00",
                        "end_time": "2026-12-20 23:59:59",
                        "company_info": {"nature_cn": "央企", "industry_cn": "能源/粮油", "scale_cn": "1000-9999人"}
                      },
                      {
                        "job_id": "gp-9002",
                        "job_name": "综合管理岗",
                        "company_name": "中国—东盟信息港股份有限公司",
                        "is_graduates": false,
                        "nature_cn": "社招",
                        "is_negotiable": true,
                        "education_cn": "硕士",
                        "district_list": [{"area_cn": "南宁"}],
                        "major_cn": ["不限专业"],
                        "contents": "负责政企项目协调管理。"
                      }
                    ]
                  }
                }
                """;

        SourceItemView src = SourceItemView.builder().id("iguopin_cujiuye").name("国聘网·央国企专场").build();
        List<CollectedSoeItem> items = IguopinSoeCollector.parseListResponse(sampleJson, src, null, Set.of());
        assertEquals(2, items.size());

        CollectedSoeItem first = items.get(0);
        assertEquals("iguopin:gp-9001", first.getJobKey());
        assertEquals("8-12K·14薪", first.getSalary());
        assertEquals(SoeModels.RECRUIT_CAMPUS, first.getRecruitmentType());
        assertEquals("会计学 / 财务管理", first.getMajorRequirements());
        assertEquals(LocalDateTime.of(2026, 12, 20, 23, 59, 59), first.getDeadlineAt());
        assertEquals("iguopin.com", first.getOfficialDomain());

        CollectedSoeItem second = items.get(1);
        assertNull(second.getSalary(), "面议薪资必须保留 null，严禁编造数字");
        assertEquals(SoeModels.RECRUIT_SOCIAL, second.getRecruitmentType());
    }

    @Test
    void ncss24365FiltersPrivateCompaniesWhileRetainingLocalSoeMarkedAsOther() throws Exception {
        String sampleJson = """
                {
                  "flag": true,
                  "data": {
                    "list": [
                      {
                        "jobId": "ncss-1",
                        "jobName": "法务专员",
                        "recName": "某民营商贸有限公司",
                        "recProperty": "民营企业",
                        "areaCodeName": "南宁市",
                        "degreeName": "本科",
                        "lowMonthPay": 6,
                        "highMonthPay": 8,
                        "major": "法学"
                      },
                      {
                        "jobId": "ncss-2",
                        "jobName": "给排水工程师",
                        "recName": "广西绿城水务股份有限公司",
                        "recProperty": "其他",
                        "areaCodeName": "南宁市",
                        "degreeName": "本科",
                        "lowMonthPay": 7,
                        "highMonthPay": 10,
                        "major": "给排水科学与工程"
                      },
                      {
                        "jobId": "ncss-3",
                        "jobName": "数据研发岗",
                        "recName": "中国信息通信研究院",
                        "recProperty": "机关/事业单位",
                        "areaCodeName": "北京市",
                        "degreeName": "硕士",
                        "major": "计算机类"
                      }
                    ]
                  }
                }
                """;
        SourceItemView src = SourceItemView.builder().id("ncss_24365").name("24365").build();
        List<CollectedSoeItem> items = Ncss24365SoeCollector.parseAjaxResponse(sampleJson, src, true, false);
        assertEquals(2, items.size());
        assertEquals("广西绿城水务股份有限公司", items.get(0).getCompanyName());
        assertEquals("7-10K", items.get(0).getSalary());
        assertEquals("中国信息通信研究院", items.get(1).getCompanyName());
        assertEquals(SoeModels.TIER_PUBLIC_INSTITUTION, items.get(1).getCompanyTier());

        String noticeJson = """
                {
                  "flag": true,
                  "data": {
                    "list": [
                      {
                        "jobId": "ncss-notice-1",
                        "jobName": "某师范大学2026年教师与辅导员公开招聘公告",
                        "recName": "某师范大学",
                        "recProperty": "机关/事业单位",
                        "areaCodeName": "北京市",
                        "degreeName": "学历不限"
                      },
                      {
                        "jobId": "ncss-notice-2",
                        "jobName": "某省属国企2026年市场化选聘公告",
                        "recName": "某省属国企",
                        "recProperty": "国有企业",
                        "areaCodeName": "北京市",
                        "degreeName": "学历不限"
                      }
                    ]
                  }
                }
                """;
        List<CollectedSoeItem> noticeItems = Ncss24365SoeCollector.parseAjaxResponse(noticeJson, src, true, false);
        assertEquals(2, noticeItems.size());
        assertEquals(SoeModels.ENTRY_NOTICE, noticeItems.get(0).getEntryType());
        assertEquals(SoeModels.ENTRY_NOTICE, noticeItems.get(1).getEntryType(), "公开/市场化选聘公告必须识别为 NOTICE");
        assertEquals("学历不限", noticeItems.get(0).getDegree(), "采集层保留源站原始学历字段，避免覆盖源数据");
        assertEquals("", com.zeqi.application.scoring.service.PreScreenScoringService.resolveEffectiveDegree(
                noticeItems.get(0).getDegree(), noticeItems.get(0).getJobName(),
                noticeItems.get(0).getJobDescription(), noticeItems.get(0).getEntryType()),
                "读取层汇总招考公告的占位「学历不限」不得污染单岗学历筛选");

        String iguopinUnrestrictedJson = """
                {
                  "code": 200,
                  "data": {
                    "list": [
                      {
                        "job_id": "gp-edu-1",
                        "job_name": "中学语文教师",
                        "company_name": "某国企附属学校",
                        "education_cn": "学历不限",
                        "contents": "任职要求：全日制本科及以上学历，持有相应学科教师资格证。",
                        "company_info": { "nature_cn": "国有企业" }
                      },
                      {
                        "job_id": "gp-ir-1",
                        "job_name": "证券事务及公告披露专员",
                        "company_name": "某上市国企",
                        "education_cn": "本科",
                        "min_wage": 10000,
                        "max_wage": 15000,
                        "contents": "负责上市公司信息披露及公告编制。",
                        "company_info": { "nature_cn": "国有企业" }
                      }
                    ]
                  }
                }
                """;
        SourceItemView gpSrc = SourceItemView.builder().id("iguopin_cujiuye").name("国聘网").build();
        List<CollectedSoeItem> gpItems = IguopinSoeCollector.parseListResponse(iguopinUnrestrictedJson, gpSrc, null, Set.of());
        assertEquals(2, gpItems.size());
        assertEquals("学历不限", gpItems.get(0).getDegree(), "采集层保留源站原始学历");
        assertEquals("本科", com.zeqi.application.scoring.service.PreScreenScoringService.resolveEffectiveDegree(
                gpItems.get(0).getDegree(), gpItems.get(0).getJobName(),
                gpItems.get(0).getJobDescription(), gpItems.get(0).getEntryType()),
                "读取层结构化标不限但正文明确要求本科及以上时应自动纠偏为本科");
        assertEquals(SoeModels.ENTRY_JOB, gpItems.get(1).getEntryType(), "含「公告披露」的证券岗位不得误判为 NOTICE 招聘公告");
        assertEquals("10-15K", gpItems.get(1).getSalary());
    }

    @Test
    void beisenParserDropsDotNetSentinelDatesAndMergesDutyRequire() throws Exception {
        String sampleJson = """
                {
                  "Code": 200,
                  "Count": 1,
                  "Data": [
                    {
                      "JobAdId": 390883851,
                      "JobAdName": "战略规划专员",
                      "CategoryId": "校园招聘",
                      "LocNames": ["北京市", "南宁市"],
                      "Duty": "协助集团制定年度战略规划。",
                      "Require": "本科及以上学历，经济学或管理学相关专业。",
                      "PostDate": "0001-01-01T00:00:00",
                      "ChangeDate": "2026-12-06T09:30:00",
                      "EndTime": "0001-01-01T00:00:00"
                    }
                  ]
                }
                """;
        SourceItemView src = SourceItemView.builder()
                .id("beisen_genertec").name("中国通用技术集团").tenant("genertec").companyNature("央企").build();
        List<CollectedSoeItem> items = BeisenZhiyeSoeCollector.parsePageResponse(sampleJson, "genertec", src, Set.of());
        assertEquals(1, items.size());
        CollectedSoeItem item = items.get(0);
        assertEquals("beisen:genertec:390883851", item.getJobKey());
        assertEquals("https://genertec.zhiye.com/zpdetail/390883851", item.getJobUrl());
        assertEquals(LocalDateTime.of(2026, 12, 6, 9, 30), item.getPublishedAt(), "0001 哨兵日期应回退到 ChangeDate");
        assertNull(item.getDeadlineAt(), "0001 哨兵截止日期应转为 null");
        assertTrue(item.getJobDescription().contains("【岗位职责】"));
        assertTrue(item.getJobDescription().contains("【任职要求】"));
    }

    @Test
    void dayeeWecruitParserBuildsPosDetailUrl() throws Exception {
        String sampleJson = """
                {
                  "code": 0,
                  "data": {
                    "totalCount": 1,
                    "pageData": [
                      {
                        "postId": "104567",
                        "postName": "客户经理（2026春季校园招聘）",
                        "recruitTypeName": "校园招聘",
                        "workPlaceStr": "广西南宁",
                        "education": "本科",
                        "major": "金融学/经济学",
                        "workContent": "负责对公客户维护与信贷支持。",
                        "serviceCondition": "2026届全日制本科及以上学历。",
                        "endDate": "2026-12-31 18:00:00"
                      }
                    ]
                  }
                }
                """;
        SourceItemView src = SourceItemView.builder()
                .id("custom_dayee:SU6412aabbcc").name("测试银行").tenant("SU6412aabbcc").companyNature("国有银行").build();
        List<CollectedSoeItem> items = DayeeWecruitSoeCollector.parsePositionList(sampleJson, "SU6412aabbcc", src, Set.of());
        assertEquals(1, items.size());
        assertEquals("dayee:SU6412aabbcc:104567", items.get(0).getJobKey());
        assertEquals("https://wecruit.hotjob.cn/SU6412aabbcc/pb/posDetail.html?postId=104567", items.get(0).getJobUrl());
        assertEquals(SoeModels.RECRUIT_CAMPUS, items.get(0).getRecruitmentType());
    }

    @Test
    void htmlNoticeFiltersOutProcurementAndRssBlocksXxe() throws Exception {
        String html = """
                <html><body>
                  <a href="./202612/t20261205_01.html">关于广西投资集团有限公司2026年度公开招聘公告</a>
                  <a href="./202612/t20261205_02.html">广西国资委物业服务采购项目竞争性磋商招标公告</a>
                  <a href="./202612/t20261205_03.html">广西北部湾投资集团2026届校园招聘拟录用人员公示</a>
                  <a href="./202612/t20261205_04.html">广西交通投资集团2026年社会招聘人才引进启事</a>
                </body></html>
                """;
        SourceItemView src = SourceItemView.builder()
                .id("sasac_guangxi").name("广西国资委·招聘信息").province("广西").build();
        List<CollectedSoeItem> notices = HtmlNoticeAndRssCollector.parseNoticeHtml(
                html, URI.create("http://gzw.gxzf.gov.cn/zwgk/tzgg/index.shtml"), src);
        assertEquals(2, notices.size(), "必须剔除采购招标与拟录用公示，仅保留真实招聘公告");
        assertEquals(SoeModels.ENTRY_NOTICE, notices.get(0).getEntryType());
        assertNull(notices.get(0).getSalary());
        assertEquals("http://gzw.gxzf.gov.cn/zwgk/tzgg/202612/t20261205_01.html", notices.get(0).getJobUrl());

        // 校验 RSS 解析正常条目
        String validRss = """
                <?xml version="1.0" encoding="UTF-8"?>
                <rss version="2.0"><channel><title>测试招聘订阅</title>
                  <item>
                    <title>某省能源集团2026校园招聘公告</title>
                    <link>https://example.com/jobs/2026</link>
                    <description>招收电气工程、计算机等专业本科生</description>
                  </item>
                </channel></rss>
                """;
        List<CollectedSoeItem> rssItems = HtmlNoticeAndRssCollector.parseRssXml(validRss, src);
        assertEquals(1, rssItems.size());
        assertEquals("https://example.com/jobs/2026", rssItems.get(0).getJobUrl());

        // 校验 XXE 外部实体注入被严格拒绝
        String xxeXml = """
                <?xml version="1.0" encoding="UTF-8"?>
                <!DOCTYPE foo [ <!ENTITY xxe SYSTEM "file:///etc/passwd"> ]>
                <rss version="2.0"><channel><item><title>&xxe;</title><link>https://example.com/1</link></item></channel></rss>
                """;
        assertThrows(Exception.class, () -> HtmlNoticeAndRssCollector.parseRssXml(xxeXml, src));
    }

    @Test
    void riskDetectorAndSsrfValidatorEnforceSafetyRules() {
        List<String> risky = SoeRiskTagDetector.detect(
                "客户服务专员（劳务派遣）",
                "本岗位与第三方人力资源公司签订合同，派驻至营业厅工作。",
                null
        );
        assertTrue(risky.contains("劳务派遣"));
        assertTrue(risky.contains("第三方签约"));

        for (String title : List.of("秩序维护员（代招）", "物业管理专员（代招）", "采购专员（代招）", "管理培训生（代招）")) {
            List<String> titleProxyRisk = SoeRiskTagDetector.detect(title, "负责日常工作执行。", null);
            // 融合后单标签统一为「代招」（本 PR 标签），上游词表与统一判定保留，不重复打「第三方代招」
            assertTrue(titleProxyRisk.contains("代招") && !titleProxyRisk.contains("第三方代招"),
                    "含管理/采购词的代招岗位不得被误豁免: " + title + " -> " + titleProxyRisk);
        }

        List<String> clean = SoeRiskTagDetector.detect(
                "宁德时代招聘专员 · 新一代招聘平台运营",
                "集团正式编制直签，非劳务派遣，非第三方代招，非代招，本公司未委托任何第三方代招，非第三方委托招聘，非外包岗位，不收取任何费用，服务新一代招商与替代招标平台。",
                null
        );
        assertTrue(clean.isEmpty(), "否定词（未委托任何第三方代招/非第三方委托招聘/非第三方代招）及宁德时代招聘/新一代招聘不得误报: " + clean);

        // 代招排雷：标题/正文正向出现须标出，否定表述与“时代招聘”跨词子串不得误伤
        assertTrue(SoeRiskTagDetector.detect("秩序维护员（代招）", null, null).contains("代招"));
        assertTrue(SoeRiskTagDetector.detect("Java开发", "受客户委托代招，入职后与人力公司签约。", null).contains("代招"));
        assertTrue(SoeRiskTagDetector.detect("代招Java开发", null, null).contains("代招"));
        assertFalse(SoeRiskTagDetector.detect("秩序维护员", "企业直招，非代招，直接与本公司签订合同。", null).contains("代招"));
        assertFalse(SoeRiskTagDetector.detect("秩序维护员", "本岗位不是代招，拒绝代招中介。", null).contains("代招"));
        assertFalse(SoeRiskTagDetector.detect("新时代招聘专员", "负责新时代招聘渠道运营。", null).contains("代招"));

        // SSRF 防护校验
        assertThrows(IllegalArgumentException.class, () -> SoeSourceValidator.validatePublicHttpUrl("http://127.0.0.1:8080/rss", false));
        assertThrows(IllegalArgumentException.class, () -> SoeSourceValidator.validatePublicHttpUrl("http://localhost/feed", false));
        assertThrows(IllegalArgumentException.class, () -> SoeSourceValidator.validatePublicHttpUrl("http://192.168.1.10/feed", false));
        assertThrows(IllegalArgumentException.class, () -> SoeSourceValidator.validatePublicHttpUrl("http://169.254.169.254/latest/meta-data", false));
        assertThrows(IllegalArgumentException.class, () -> SoeSourceValidator.validatePublicHttpUrl("file:///C:/Windows/win.ini", false));
        assertThrows(IllegalArgumentException.class, () -> SoeSourceValidator.validatePublicHttpUrl("http://example.com/catalog.json", true));
        assertEquals("genertec", SoeSourceValidator.parseAndValidateBeisenTenant("https://genertec.zhiye.com/social"));
        assertThrows(IllegalArgumentException.class, () -> SoeSourceValidator.parseAndValidateBeisenTenant("evil.com/path"));
        assertEquals("SU641234567890abcdef1234", SoeSourceValidator.parseAndValidateDayeeTenant("https://wecruit.hotjob.cn/SU641234567890abcdef1234/pb/school.html"));
        assertThrows(IllegalArgumentException.class, () -> SoeSourceValidator.parseAndValidateDayeeTenant("NOT_SU_PREFIX"));
    }

    @Test
    void catalogLoads27BuiltinSourcesCircuitBreaksAfter3FailuresAndPreservesSubscriptionsOnOverride() throws Exception {
        Map<String, SoeSourceSubscriptionEntity> subStore = new ConcurrentHashMap<>();
        SoeSourceSubscriptionMapper subMapper = mockSubscriptionMapper(subStore);
        Map<Long, SoeCatalogOverrideEntity> overrideStore = new ConcurrentHashMap<>();
        SoeCatalogOverrideMapper overrideMapper = mockOverrideMapper(overrideStore);

        SoeSourceCatalogService catalogService = new SoeSourceCatalogService(subMapper, overrideMapper);
        SourceCatalogFile builtin = catalogService.loadBuiltinCatalog();
        assertNotNull(builtin.getSources());
        assertTrue(builtin.getSources().size() >= 25, "内置官方源应包含至少 25 个实测源，实际=" + builtin.getSources().size());
        assertNotNull(builtin.getOfficialPortals());
        assertFalse(builtin.getOfficialPortals().isEmpty());
        assertNotNull(builtin.getCalendarMilestones());
        assertFalse(builtin.getCalendarMilestones().isEmpty());

        // 启用并连续失败 3 次触发熔断
        catalogService.saveSubscriptions(Map.of("beisen_genertec", true));
        assertFalse(catalogService.recordFailure("beisen_genertec", "timeout 1"));
        assertFalse(catalogService.recordFailure("beisen_genertec", "timeout 2"));
        assertTrue(catalogService.recordFailure("beisen_genertec", "timeout 3"), "第 3 次失败必须触发熔断暂停");
        assertTrue(catalogService.listRunnableEnabledSources().stream().noneMatch(s -> "beisen_genertec".equals(s.getId())));

        // 手动重置恢复
        assertTrue(catalogService.resetSourceCircuitBreaker("beisen_genertec"));
        assertTrue(catalogService.listRunnableEnabledSources().stream().anyMatch(s -> "beisen_genertec".equals(s.getId())));

        // 在线刷新目录覆盖后仍保留用户原有订阅状态与自定义源
        catalogService.addCustomSource(SoeModels.ENGINE_BEISEN_ZHIYE, "自定义测试央企", "https://demo-soe.zhiye.com", "能源", "广西", true);
        String newCatalogJson = """
                {
                  "catalogVersion": "2026.12.99",
                  "updatedAt": "2026-12-08",
                  "sources": [
                    {
                      "id": "beisen_genertec",
                      "name": "中国通用技术集团（新版）",
                      "engine": "BEISEN_ZHIYE",
                      "tier": "L2_ENTERPRISE_ATS",
                      "tenant": "genertec",
                      "officialDomain": "genertec.zhiye.com",
                      "homeUrl": "https://genertec.zhiye.com/",
                      "defaultEnabled": false
                    }
                  ],
                  "officialPortals": [],
                  "calendarMilestones": []
                }
                """;
        catalogService.saveValidatedCatalogOverride(newCatalogJson, "https://raw.githubusercontent.com/example/catalog.json");
        List<SourceItemView> afterRefresh = catalogService.listAllSources();
        assertTrue(afterRefresh.stream().anyMatch(s -> "beisen_genertec".equals(s.getId()) && s.isEnabled()),
                "目录刷新绝不可覆盖用户已有订阅状态");
        assertTrue(afterRefresh.stream().anyMatch(s -> "custom_beisen:demo-soe".equals(s.getId()) && s.isCustom()),
                "目录刷新绝不可丢弃用户自定义源");
    }

    @Test
    void upsertPreservesUpdatedAtAndDeadlineReminderFiresOnce(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("deadline-reminder.db"));
        new ScoringSchemaInitializer(ds).ensureSchema();
        MybatisConfiguration db = new MybatisConfiguration(new Environment("test", new JdbcTransactionFactory(), ds));
        db.setLocalCacheScope(LocalCacheScope.STATEMENT);
        db.addMapper(SoeJobMapper.class);
        try (var session = new MybatisSqlSessionFactoryBuilder().build(db).openSession(true)) {
            assertDeadlineReminderPreservesConcurrentChanges(ds, session.getMapper(SoeJobMapper.class));
        }
    }

    private void assertDeadlineReminderPreservesConcurrentChanges(SQLiteDataSource ds, SoeJobMapper jobMapper) throws Exception {
        JobEvaluationMapper evalMapper = Mockito.mock(JobEvaluationMapper.class);
        JobEvaluationEntity highEval = new JobEvaluationEntity();
        highEval.setPlatform(ScoringModels.PLATFORM_SOE);
        highEval.setJobKey("iguopin:ddl-1");
        highEval.setGrade("A");
        highEval.setTrackId(1L);
        highEval.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        highEval.setVetoTriggered(0);
        when(evalMapper.selectList(any())).thenReturn(List.of(highEval));

        NotificationRhythmService rhythmService = Mockito.mock(NotificationRhythmService.class);
        var deliveredAt = LocalDateTime.of(2026, 12, 7, 16, 45);
        var adapter = new com.zeqi.application.scoring.platform.SoePlatformJobAdapter(jobMapper, ds);
        when(rhythmService.dispatchSoeDeadlineReminder(any(), anyInt(), any())).thenAnswer(inv -> {
            List<com.zeqi.application.entity.BossJobDataEntity> displayed = inv.getArgument(0);
            long id = displayed.getFirst().getId();
            assertTrue(adapter.markDelivered(id));
            try (var connection = ds.getConnection(); var update = connection.prepareStatement(
                    "UPDATE soe_data SET user_archived=1, updated_at=? WHERE id=?")) {
                update.setString(1, deliveredAt.toString());
                update.setLong(2, id);
                update.executeUpdate();
            }
            return NotificationModels.DispatchSummary.builder().sentChannels(1).message("ok").outcomes(List.of()).build();
        });

        SoeService soeService = new SoeService(null, jobMapper, ds);
        SoeCollectionService collectionService = new SoeCollectionService(
                soeService, null, jobMapper, new SoeTrackMatcher(), List.of());
        setPrivateField(collectionService, "jobEvaluationMapper", evalMapper);
        setPrivateField(collectionService, "notificationRhythmService", rhythmService);

        CollectedSoeItem item = CollectedSoeItem.builder()
                .jobKey("iguopin:ddl-1")
                .sourceId("iguopin_cujiuye")
                .sourceEngine(SoeModels.ENGINE_IGUOPIN)
                .sourceSubPlatform("国聘网")
                .officialDomain("iguopin.com")
                .entryType(SoeModels.ENTRY_JOB)
                .companyName("中国南方电网广西电网公司")
                .jobName("电网调度运行岗")
                .jobUrl("https://www.iguopin.com/job/detail?id=ddl-1")
                .deadlineAt(LocalDateTime.now().minusHours(1))
                .build();

        SoeCollectionService.UpsertOutcome first = collectionService.upsertBatch(List.of(item), List.of(), Map.of(), null);
        assertEquals(1, first.newIds().size());
        Long jobId = first.newIds().getFirst();
        LocalDateTime originalUpdatedAt = jobMapper.selectById(jobId).getUpdatedAt();
        assertEquals(1, soeService.expireOverdueJobs(LocalDateTime.now()));
        assertEquals("CLOSED_CONFIRMED", jobMapper.selectById(jobId).getObservationStatus());
        item.setDeadlineAt(LocalDateTime.now().plusDays(2));

        // 官方延期应重开自动沉降的岗位，保留投递统计时间。
        SoeCollectionService.UpsertOutcome second = collectionService.upsertBatch(List.of(item), List.of(), Map.of(), null);
        SoeJobEntity stored = jobMapper.selectById(jobId);
        assertTrue(second.newIds().isEmpty());
        assertEquals(2, stored.getSeenCount());
        assertEquals(originalUpdatedAt, stored.getUpdatedAt(), "复扫老岗位严禁污染 updated_at");
        assertEquals("ACTIVE", stored.getObservationStatus());
        assertNull(stored.getClosedAt());
        assertEquals("在招", stored.getRecruitmentStatus());

        // 截止提醒首次发送成功并写 deadlineNotifiedAt，第二次不重复发送
        SoeConfigDto cfg = SoeConfigDto.builder().deadlineRemindDays(3).build();
        int sentFirst = collectionService.checkAndDispatchDeadlineReminders(cfg);
        assertEquals(1, sentFirst);
        stored = jobMapper.selectById(jobId);
        assertNotNull(stored.getDeadlineNotifiedAt());
        assertEquals(deliveredAt, stored.getUpdatedAt());
        assertEquals("已投递", stored.getDeliveryStatus());
        assertEquals(1, stored.getUserArchived());

        int sentSecond = collectionService.checkAndDispatchDeadlineReminders(cfg);
        assertEquals(0, sentSecond, "已提醒过的岗位不得重复推送截止提醒");
        verify(rhythmService, times(1)).dispatchSoeDeadlineReminder(any(), anyInt(), any());
    }

    @Test
    void preScreenScoringHandlesSoeCompanyNatureAndExpiredDeadline() {
        PreScreenScoringService scorer = new PreScreenScoringService(null, null);
        ScoringModels.PreferenceProfileDto profile = new ScoringModels.PreferenceProfileDto();
        profile.setTargetRoles(List.of("电气工程师"));
        profile.setCoreSkills(List.of("电力系统"));
        profile.setHomeCity("南宁");

        com.zeqi.application.entity.BossJobDataEntity job = new com.zeqi.application.entity.BossJobDataEntity();
        job.setId(10L);
        job.setEncryptId("iguopin:10");
        job.setCompanyName("南方电网广西电网公司");
        job.setJobName("电气工程师");
        job.setLocation("广西南宁");
        job.setFinancingStage("央企");
        job.setCompanyTier(SoeModels.TIER_CENTRAL_SOE);
        job.setMajorRequirements("电气工程及其自动化、电力系统");
        job.setJobDescription("负责电力系统调度自动化运维工作，提供完善培训与五险二金保障。");
        job.setDeadlineAt(LocalDateTime.of(2026, 12, 1, 18, 0));

        JobEvaluationEntity eval = scorer.evaluateSingleJob(
                ScoringModels.PLATFORM_SOE, job, profile, Set.of(), Set.of(), Set.of(), null, List.of(),
                LocalDateTime.of(2026, 12, 7, 12, 0));
        assertTrue(eval.getRedFlagsJson().contains("网申报名已截止"));
        assertTrue(eval.getDimensionScoresJson().contains("\"salary_fit\""));
        // 薪资为空时 salary_fit 应保持诚实 UNKNOWN
        assertTrue(eval.getDimensionScoresJson().contains("薪资标注为面议或无法解析"));
    }

    // ==================== 内存 Mock Mapper 工具 ====================

    private static SoeSourceSubscriptionMapper mockSubscriptionMapper(Map<String, SoeSourceSubscriptionEntity> store) {
        SoeSourceSubscriptionMapper m = Mockito.mock(SoeSourceSubscriptionMapper.class);
        when(m.selectList(any())).thenAnswer(inv -> new ArrayList<>(store.values()));
        when(m.selectById(any())).thenAnswer(inv -> store.get(String.valueOf((Object) inv.getArgument(0))));
        when(m.insert(any(SoeSourceSubscriptionEntity.class))).thenAnswer(inv -> {
            SoeSourceSubscriptionEntity e = inv.getArgument(0);
            store.put(e.getSourceId(), e);
            return 1;
        });
        when(m.updateById(any(SoeSourceSubscriptionEntity.class))).thenAnswer(inv -> {
            SoeSourceSubscriptionEntity e = inv.getArgument(0);
            store.put(e.getSourceId(), e);
            return 1;
        });
        when(m.deleteById(any(java.io.Serializable.class))).thenAnswer(inv -> store.remove(String.valueOf((Object) inv.getArgument(0))) != null ? 1 : 0);
        return m;
    }

    private static SoeCatalogOverrideMapper mockOverrideMapper(Map<Long, SoeCatalogOverrideEntity> store) {
        SoeCatalogOverrideMapper m = Mockito.mock(SoeCatalogOverrideMapper.class);
        when(m.selectById(any())).thenAnswer(inv -> store.get(((Number) inv.getArgument(0)).longValue()));
        when(m.insert(any(SoeCatalogOverrideEntity.class))).thenAnswer(inv -> {
            SoeCatalogOverrideEntity e = inv.getArgument(0);
            store.put(e.getId(), e);
            return 1;
        });
        when(m.updateById(any(SoeCatalogOverrideEntity.class))).thenAnswer(inv -> {
            SoeCatalogOverrideEntity e = inv.getArgument(0);
            store.put(e.getId(), e);
            return 1;
        });
        return m;
    }

    private static void setPrivateField(Object target, String fieldName, Object value) throws Exception {
        Field f = target.getClass().getDeclaredField(fieldName);
        f.setAccessible(true);
        f.set(target, value);
    }
}
