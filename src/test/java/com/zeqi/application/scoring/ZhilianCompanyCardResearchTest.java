package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.dto.Phase3Models.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.CompanyResearchCacheMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter;
import com.zeqi.application.scoring.service.*;
import com.zeqi.application.service.AiService;
import com.zeqi.worker.zhilian.ZhiLian;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ZhilianCompanyCardResearchTest {

    private static final String SAMPLE_COMPANY_DETAIL_HTML = """
            <html><head><title>星河数科招聘</title></head><body>
            <script>window.__INITIAL_STATE__ = {
              "companyDetail": {
                "companyBase": {
                  "companyName": "星河数科科技有限公司",
                  "companyNumber": "CZ120160390",
                  "rootCompanyNumber": "CZ120160390",
                  "locateTime": "已入驻12年3个月",
                  "workTime": "09:00 ~ 18:00",
                  "breakTimeTag": "周末双休",
                  "overTimeWorkTag": "偶尔加班",
                  "interviewInviteCount": 1820,
                  "orgReliableDelivery": {
                    "source": "4.4",
                    "recommendContent": "智联 x 芝麻企业信用 联合认证",
                    "tagList": ["高新技术企业", "A级纳税人", "薪资水平全省同行前30%"]
                  }
                },
                "businessInformationData": {
                  "businessInformationData": {
                    "registeredName": "星河数科科技有限公司",
                    "epStatus": "存续（在营、开业、在册）",
                    "epType": "有限责任公司",
                    "createDate": "2014-06-18",
                    "registeredCapital": "5000万元人民币"
                  }
                },
                "tagModule": {
                  "brightSpotLabel": [{"value": "五险一金"}, {"value": "定期体检"}]
                },
                "companyInterview": { "items": [], "total": 47 },
                "companyAsks": { "items": [], "total": 12 }
              }
            };</script></body></html>
            """;

    private static final String SAMPLE_ZHIQ_HTML = """
            <html><head><title>星河数科科技有限公司—职Q</title></head><body>
            <script>window.__INITIAL_STATE__ = {
              "cid": "CZ120160390",
              "companyInfo": {
                "name": "星河数科科技有限公司",
                "orgNumber": "CZ120160390",
                "totalScore": 42,
                "reviewNum": 186,
                "interviewExpNum": 47,
                "questionNum": 12,
                "salaryNum": 65,
                "criterionPercentages": {
                  "环境氛围": 82,
                  "尊重员工": 88,
                  "薪资福利": 68,
                  "学习成长": 85
                }
              },
              "interviewExpInfo": {
                "interviewScore": 28,
                "totalCount": 47
              },
              "momentList": [
                {
                  "content": "团队氛围还不错，但年底交付阶段偶有加班，联系 13900139000 可了解内推",
                  "createdTime": "2026-10-12 10:00:00"
                },
                {
                  "content": "*******************",
                  "createdTime": "2026-09-01 10:00:00"
                }
              ],
              "interviewExpList": [
                {
                  "content": "两轮面试比较务实，重点问了业务漏斗拆解和数据库索引优化",
                  "difficulty": 3,
                  "resultType": 1,
                  "createdTime": "2026-12-10 09:00:00"
                },
                {
                  "content": "等待时间偏长，会议室等了一个多小时，部分外包岗存在严重加班",
                  "difficulty": 4,
                  "resultType": 2,
                  "createdTime": "2026-11-22 14:00:00"
                }
              ],
              "salaryList": [
                { "jobType": "Java开发工程师", "salaryRangeShow": "1.2万-2万", "salaryNum": 18 }
              ]
            };</script></body></html>
            """;

    @Test
    void candidateCompanyNumbersHandlesDirectBranchAndUrlInputs() {
        assertEquals(List.of("CZ120160390"),
                ZhilianCompanyCardFetcher.candidateCompanyNumbers(null, "CC120160390J40253045216", null));
        // 分支账号末位非 0 时优先尝试标准根企业号（末位归 0），再回退精确前缀
        assertEquals(List.of("CZ194746210", "CZ194746218"),
                ZhilianCompanyCardFetcher.candidateCompanyNumbers(null, "CC194746218J00235906414", null));
        assertEquals(List.of("CZL1524888250"),
                ZhilianCompanyCardFetcher.candidateCompanyNumbers(
                        "CZL1524888250", "CCL1524888250J40980901308", "https://www.zhaopin.com/jobdetail/CCL1524888250J40980901308.htm"));
    }

    @Test
    void parserSanitizesExcerptsRejectsMismatchedCompanyAndExtractsZhilianMetadata() {
        var cd = ZhilianCompanyCardFetcher.parseCompanyDetailHtml(SAMPLE_COMPANY_DETAIL_HTML, "星河数科科技有限公司");
        assertNotNull(cd);
        assertEquals("4.4", cd.reliableScore());
        assertEquals("存续（在营、开业、在册）", cd.businessStatus());
        assertEquals("09:00 ~ 18:00", cd.workTime());
        assertEquals("周末双休", cd.breakTimeTag());

        var zq = ZhilianCompanyCardFetcher.parseZhiQHtml(SAMPLE_ZHIQ_HTML, "星河数科科技有限公司");
        assertNotNull(zq);
        assertEquals(4.2, zq.overallRating());
        assertEquals(2.8, zq.interviewDifficulty());
        assertEquals(1, zq.reviewSamples().size(), "应跳过星号占位点评");
        assertFalse(zq.reviewSamples().getFirst().contains("13900139000"), "匿名点评中的手机号应先本地脱敏");
        assertEquals(2, zq.interviewSamples().size());
        assertTrue(zq.interviewSamples().get(0).contains("面试通过"));
        assertTrue(zq.interviewSamples().get(1).contains("面试未通过"));

        // 公司名不匹配时绝不串用他司数据
        assertNull(ZhilianCompanyCardFetcher.parseCompanyDetailHtml(SAMPLE_COMPANY_DETAIL_HTML, "完全无关的另一家公司"));
        assertNull(ZhilianCompanyCardFetcher.parseZhiQHtml(SAMPLE_ZHIQ_HTML, "完全无关的另一家公司"));

        // 智联列表与详情解析应同步提取 companyNumber
        Map<String, ZhilianJobDataEntity> listParsed = ZhiLian.parseSearchApiJson("""
                {"data":{"list":[{"number":"CC120160390J40253045216","name":"后端工程师","companyName":"星河数科科技有限公司","companyNumber":"CZ120160390","salary60":"1.5-2万"}]}}
                """);
        assertEquals("CZ120160390", listParsed.get("CC120160390J40253045216").getCompanyNumber());

        ZhiLian.ZhilianDetailDraft draft = ZhiLian.parseDetailInitialState("""
                {"jobDetail":{"detailedPosition":{"description":"负责后端开发"},"detailedCompany":{"companyNumber":"CZ120160390","companySize":"100-499人"}}}
                """);
        assertNotNull(draft);
        assertEquals("CZ120160390", draft.companyNumber());
    }

    @Test
    void zeroKeyResearchCachesZhilianCardAndFeedsStage1AndStage2Safely(@TempDir Path tempDir) {
        SqlSessionTemplate sql = initDb(tempDir);
        CompanyResearchCacheMapper cacheMapper = sql.getMapper(CompanyResearchCacheMapper.class);
        JobEvaluationMapper evalMapper = sql.getMapper(JobEvaluationMapper.class);

        WebSearchService webSearch = mock(WebSearchService.class);
        when(webSearch.isConfigured()).thenReturn(false);
        when(webSearch.getConfiguredProvider()).thenReturn(WebSearchService.PROVIDER_NONE);

        AtomicInteger httpCalls = new AtomicInteger();
        ZhilianCompanyCardFetcher fetcher = new ZhilianCompanyCardFetcher();
        fetcher.setTransportForTesting(url -> {
            httpCalls.incrementAndGet();
            if (url.contains("zq.zhaopin.com/companyDetail/CZ120160390")) return SAMPLE_ZHIQ_HTML;
            if (url.contains("www.zhaopin.com/companydetail/CZ120160390.htm")) return SAMPLE_COMPANY_DETAIL_HTML;
            return null;
        });

        CompanyResearchService researchService = new CompanyResearchService(cacheMapper, evalMapper, webSearch);
        researchService.setZhilianCompanyCardFetcherForTesting(fetcher);

        CompanyResearchService.PlatformCardHint hint = new CompanyResearchService.PlatformCardHint(
                ScoringModels.PLATFORM_ZHILIAN, "CZ120160390", "CC120160390J40253045216",
                "https://www.zhaopin.com/jobdetail/CC120160390J40253045216.htm");

        // 0-Key 下首次拉取成功并落入 14 天缓存
        CompanyResearchService.CompanyResearchContext ctx1 = researchService.getOrResearchCompany(
                "星河数科科技有限公司", "软件/IT服务", "北京", false, hint);
        assertFalse(ctx1.webSearchEnabled(), "0-Key 模式下 webSearchEnabled 应保持 false 以守住诚实未知护栏");
        assertFalse(ctx1.fromCache());
        assertNotNull(ctx1.snapshot().getPlatformCard());
        assertEquals("4.4", ctx1.snapshot().getPlatformCard().getReliableScore());
        assertEquals(4.2, ctx1.snapshot().getPlatformCard().getOverallRating());
        assertEquals(2, ctx1.evidences().size());
        assertEquals(2, httpCalls.get());

        // 二次读取命中 14 天缓存，0 次额外请求
        CompanyResearchService.CompanyResearchContext ctx2 = researchService.getOrResearchCompany(
                "星河数科科技有限公司", "软件/IT服务", "北京", false, hint);
        assertTrue(ctx2.fromCache());
        assertNotNull(ctx2.snapshot().getPlatformCard());
        assertEquals(2, httpCalls.get());

        // 0-Key 手动刷新：智联允许直采刷新，非智联继续提示未开启联网背调
        CompanyResearchService.RefreshResult refreshed = researchService.refreshCompanyResearch(
                "星河数科科技有限公司", "软件/IT服务", "北京", hint);
        assertTrue(refreshed.refreshed());
        assertEquals(4, httpCalls.get());
        assertThrows(IllegalStateException.class, () ->
                researchService.refreshCompanyResearch("星河数科科技有限公司", "软件/IT服务", "北京"));

        // Stage 1 与 Stage 2 深度研判：注入智联名片与面经，白名单放行真实职Q/智联链接、拦截伪造链接，且保持 project_funding/industry_outlook 为 UNKNOWN
        ZhilianJobDataEntity zEntity = new ZhilianJobDataEntity();
        zEntity.setId(501L);
        zEntity.setJobId("CC120160390J40253045216");
        zEntity.setJobTitle("中高级 Java 开发工程师");
        zEntity.setCompanyName("星河数科科技有限公司");
        zEntity.setCompanyNumber("CZ120160390");
        zEntity.setSalary("1.5-2万");
        zEntity.setLocation("北京·朝阳区");
        zEntity.setIndustry("软件/IT服务");
        zEntity.setCompanyScale("100-499人");
        zEntity.setFinancingStage("不需要融资");
        zEntity.setJobDescription("负责核心业务接口开发与数据库性能优化，熟悉 Spring Boot 与 MySQL。");
        zEntity.setJobLink("https://www.zhaopin.com/jobdetail/CC120160390J40253045216.htm");

        CanonicalJob canonical = ZhilianPlatformJobAdapter.toCanonical(zEntity);
        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(zhilianAdapter.getJobById(501L)).thenReturn(canonical);
        when(zhilianAdapter.listAllJobs()).thenReturn(List.of(canonical));
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(zhilianAdapter));

        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        Map<String, Double> equalWeights = new LinkedHashMap<>();
        for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
            equalWeights.put(key, 10.0);
        }
        ScoringModels.PreferenceProfileDto profile = ScoringModels.PreferenceProfileDto.builder()
                .targetRoles(List.of("Java 后端开发"))
                .coreSkills(List.of("Java", "Spring Boot", "MySQL"))
                .homeCity("北京")
                .resumeText("5年 Java 后端研发经验，负责高并发交易与数据库优化。")
                .weights(equalWeights)
                .scoringRevision(1L)
                .profileInputHash("hash-1")
                .build();
        when(profileService.getOrCreateActiveProfile()).thenReturn(profile);

        AiDeepAnalysisService aiService = new AiDeepAnalysisService(
                null, null, null, profileService, evalMapper, researchService, webSearch);
        aiService.setAdapterRegistry(registry);

        List<String> capturedUserPrompts = new ArrayList<>();
        aiService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            capturedUserPrompts.add(user);
            if (capturedUserPrompts.size() == 1) {
                return new AiService.AiChatResult("""
                        {
                          "actionVerdict": "VERIFY",
                          "jobArchetype": "成熟软件企业核心后端岗",
                          "executiveVerdict": "技术栈匹配，职Q面经偏务实但需核实年底加班节奏。",
                          "scoreDeltaReason": "结合职Q名片与JD综合评估",
                          "dimensions": {
                            "role_skill_fit": {"status":"SCORED","score":84,"confidence":"HIGH","reason":"Java与MySQL匹配"},
                            "personal_growth_fit": {"status":"SCORED","score":76,"confidence":"MEDIUM","reason":"有性能优化空间"},
                            "salary_fit": {"status":"SCORED","score":78,"confidence":"MEDIUM","reason":"薪资符合预期"},
                            "location_fit": {"status":"SCORED","score":85,"confidence":"HIGH","reason":"北京朝阳通勤可达"},
                            "welfare_fit": {"status":"SCORED","score":72,"confidence":"MEDIUM","reason":"标称双休但职Q提及偶有加班"},
                            "role_coreness": {"status":"SCORED","score":75,"confidence":"MEDIUM","reason":"核心业务接口开发"},
                            "company_stability": {"status":"SCORED","score":82,"confidence":"HIGH","reason":"工商存续且靠谱分4.4"},
                            "job_freshness": {"status":"SCORED","score":80,"confidence":"MEDIUM","reason":"新近观测在招"},
                            "project_funding": {"status":"SCORED","score":90,"confidence":"HIGH","reason":"模型误打分应被护栏拦截"},
                            "industry_outlook": {"status":"SCORED","score":88,"confidence":"HIGH","reason":"模型误打分应被护栏拦截"}
                          },
                          "riskPenalty": 2,
                          "recommendReasons": ["技术匹配", "工商存续靠谱分4.4"],
                          "entryAngles": [{"jdNeed":"数据库优化","cvProof":"5年高并发数据库优化经验","pitchAngle":"突出慢SQL治理案例"}],
                          "gapMitigations": ["提前核实部门加班频次"],
                          "negotiationAnchor": "建议报价18-20K并确认年终结构",
                          "signals": {"vacancyDiagnosis":"在招","companyMatrixDiagnosis":"核心研发岗","skillGaps":[],"highlights":["双休"]},
                          "companySnapshot": {
                            "legalEntityName": "星河数科科技有限公司",
                            "businessSummary": "专注行业软件研发",
                            "fundingAndScale": "100-499人",
                            "reputationSummary": "靠谱分4.4，职Q 4.2分，偶有交付期加班"
                          },
                          "pros": ["双休与靠谱分较高"],
                          "cons": ["部分岗位年底有加班"],
                          "redFlags": [],
                          "evidences": [
                            {"dimension":"company_stability","title":"职Q真实链接","snippet":"评分4.2","url":"https://zq.zhaopin.com/companyDetail/CZ120160390"},
                            {"dimension":"company_stability","title":"模型编造链接","snippet":"假新闻","url":"https://fake.example.com/news/1"}
                          ],
                          "interviewQuestions": [{"category":"加班与绩效","question":"项目交付期加班频率如何？","purpose":"核实职Q点评提及的交付期加班"}],
                          "tailoredGreeting": "您好，看到贵司Java开发岗与我5年Spring Boot及数据库优化经验高度契合，期待交流。"
                        }
                        """, "", "mock-model", 100, 100, 200, 30L);
            }
            return new AiService.AiChatResult("""
                    {
                      "openingPitch": "5年Java后端与数据库优化背景开场白",
                      "predictedQuestions": [{"category":"核心技术","question":"结合项目谈数据库索引优化实战","whyAsked":"职Q面经高频提及数据库优化","answerStrategy":"用执行计划与慢查询指标作答"}],
                      "starScripts": [{"title":"高并发慢SQL治理","targetCompetency":"性能优化","situation":"交易峰值响应慢","task":"降低RT","action":"索引重构与分表","resultGuide":"[待补充真实耗时降幅]","avoidPitfall":"勿空谈理论"}],
                      "weaknessDefenses": [],
                      "reverseQuestions": [{"category":"加班与绩效","question":"团队平时与交付期的加班安排如何？","purpose":"核实职Q匿名反馈"}],
                      "salaryNegotiationScript": "结合市场水位沟通18-20K月薪结构。"
                    }
                    """, "", "mock-model", 100, 100, 200, 30L);
        });

        BossJobDataEntity view = canonical.toScoringView();
        JobEvaluationEntity eval = aiService.analyzeJob(ScoringModels.PLATFORM_ZHILIAN, view, null, null);
        assertNotNull(eval);
        assertTrue(capturedUserPrompts.get(0).contains("靠谱分：4.4"));
        assertTrue(capturedUserPrompts.get(0).contains("重点问了业务漏斗拆解和数据库索引优化"));

        AiDeepReportDto report = aiService.getAiReportForJob(ScoringModels.PLATFORM_ZHILIAN, 501L, null);
        assertTrue(report.isEvaluated());
        assertNotNull(report.getCompanySnapshot().getPlatformCard());
        assertEquals("4.4", report.getCompanySnapshot().getPlatformCard().getReliableScore());
        // 真实职Q与智联主页链接应通过白名单保留，伪造外链应被剔除
        assertTrue(report.getEvidences().stream().anyMatch(e -> "https://zq.zhaopin.com/companyDetail/CZ120160390".equals(e.getUrl())));
        assertTrue(report.getEvidences().stream().noneMatch(e -> "https://fake.example.com/news/1".equals(e.getUrl())));
        // 0-Key 下 project_funding 与 industry_outlook 必须继续保持 UNKNOWN
        assertEquals(ScoringModels.STATUS_UNKNOWN, report.getSummary().getDimensions().get(ScoringModels.DIM_PROJECT_FUNDING).getStatus());
        assertEquals(ScoringModels.STATUS_UNKNOWN, report.getSummary().getDimensions().get(ScoringModels.DIM_INDUSTRY_OUTLOOK).getStatus());

        // Stage 2 面试攻略应消费平台名片里的真实面经样本
        InterviewPrepPackDto prep = aiService.generateInterviewPrepForJob(ScoringModels.PLATFORM_ZHILIAN, 501L, true);
        assertNotNull(prep);
        assertEquals(2, capturedUserPrompts.size());
        assertTrue(capturedUserPrompts.get(1).contains("重点问了业务漏斗拆解和数据库索引优化"));
        assertTrue(capturedUserPrompts.get(1).contains("难度 2.8"));
    }

    private static SqlSessionTemplate initDb(Path tempDir) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("zhilian-card.db").toAbsolutePath().toString().replace('\\', '/'));
        new ScoringSchemaInitializer(ds).ensureSchema();
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.addMapper(CompanyResearchCacheMapper.class);
        config.addMapper(JobEvaluationMapper.class);
        config.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        return new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
    }
}
