package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.microsoft.playwright.Browser;
import com.microsoft.playwright.BrowserType;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Playwright;
import com.microsoft.playwright.Route;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ExploreSearchModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ExploreAiAdvisorService;
import com.zeqi.application.scoring.service.ExploreSearchService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PlatformCommFetcher;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.scoring.service.StarredJobService;
import com.zeqi.application.scoring.service.TargetedPlatformSearchClient;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.soe.collector.SoeCollector;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.search.PlaywrightTargetedSearchClient;
import com.zeqi.worker.zhilian.ZhiLian;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mockito.ArgumentCaptor;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * T-44 / T-46 / T-47：探索寻岗解析、统计图表、水位闸隔离、外包噪音降权与 AI 脱敏探索单测。
 */
class ExploreSearchAndStarTest {

    @Test
    void targetedSearchSourceMustNotTriggerPendingWaterline() {
        List<CanonicalJob> jobs = List.of(
                CanonicalJob.builder()
                        .platform(ScoringModels.PLATFORM_BOSS)
                        .id(1L)
                        .jobKey("k1")
                        .companyName("正常公司")
                        .jobName("产品经理")
                        .deliveryStatus("未投递")
                        .observationStatus("ACTIVE")
                        .sourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH)
                        .firstSeenAt(LocalDateTime.now())
                        .build(),
                CanonicalJob.builder()
                        .platform(ScoringModels.PLATFORM_BOSS)
                        .id(2L)
                        .jobKey("k2")
                        .companyName("寻岗公司")
                        .jobName("活动运营")
                        .deliveryStatus("未投递")
                        .observationStatus("ACTIVE")
                        .sourceType(CanonicalJob.SOURCE_TARGETED_SEARCH)
                        .firstSeenAt(LocalDateTime.now())
                        .build()
        );
        PlatformJobAdapter stubAdapter = new PlatformJobAdapter() {
            @Override public String platform() { return ScoringModels.PLATFORM_BOSS; }
            @Override public PlatformCapabilities capabilities() { return PlatformCapabilities.builder().platform("boss").build(); }
            @Override public List<CanonicalJob> listAllJobs() { return jobs; }
            @Override public CanonicalJob getJobById(Long id) { return null; }
            @Override public boolean updateObservationStatus(Long id, String status) { return false; }
            @Override public int refreshObservationStaleness(int warnDays) { return 0; }
            @Override public boolean updateGeoFields(Long id, Double lng, Double lat, String district, String geoSource) { return false; }
            @Override public boolean markDelivered(Long id) { return false; }
        };

        assertEquals(1, stubAdapter.countPendingUndeliveredJobs(Set.of()),
                "TARGETED_SEARCH 收录的岗位不应计入待处理水位闸");
        assertEquals(CanonicalJob.SOURCE_TARGETED_SEARCH, CanonicalJob.normalizeSourceType("targeted_search"));
    }

    @Test
    void parseBossSearchJsonExtractsRichCardMetadata() {
        String sampleJson = """
                {
                  "code": 0,
                  "zpData": {
                    "jobList": [
                      {
                        "encryptJobId": "eid_abc123",
                        "encryptBossId": "uid_boss9",
                        "jobName": "内容运营专员",
                        "brandName": "星辰科技",
                        "salaryDesc": "12-18K·14薪",
                        "cityName": "上海",
                        "areaDistrict": "徐汇区",
                        "businessDistrict": "漕河泾",
                        "jobExperience": "1-3年",
                        "jobDegree": "本科",
                        "brandIndustry": "互联网",
                        "brandScaleName": "500-999人",
                        "brandStageName": "C轮",
                        "bossName": "林女士",
                        "bossTitle": "招聘经理",
                        "bossOnline": true,
                        "skills": ["内容运营", "数据分析", "文案策划"],
                        "welfareList": ["五险一金", "双休"],
                        "gps": { "longitude": 121.40, "latitude": 31.17 }
                      }
                    ]
                  }
                }
                """;
        List<ExploreJobItemDto> items = PlaywrightTargetedSearchClient.parseBossSearchJson(sampleJson, 20);
        assertEquals(1, items.size());
        ExploreJobItemDto item = items.get(0);
        assertEquals("boss", item.getPlatform());
        assertEquals("eid_abc123", item.getEncryptId());
        assertEquals("uid_boss9", item.getEncryptUserId());
        assertEquals("星辰科技", item.getCompanyName());
        assertEquals("内容运营专员", item.getJobName());
        assertEquals("12-18K·14薪", item.getSalary());
        assertNotNull(item.getParsedSalaryMedianK());
        assertEquals("上海·徐汇区·漕河泾", item.getLocation());
        assertEquals("在线", item.getHrActiveStatus());
        assertTrue(item.getJobLabels().contains("内容运营"));
        assertEquals("https://www.zhipin.com/job_detail/eid_abc123.html", item.getJobUrl());
    }

    @Test
    void computeAnalyticsCalculatesSalaryPercentilesThresholdsAndLowSampleWarning() {
        List<ExploreJobItemDto> items = new ArrayList<>();
        items.add(ExploreJobItemDto.builder()
                .platform("boss").platformLabel("Boss直聘").jobKey("b1")
                .companyName("甲公司").jobName("内容运营").salary("10-14K")
                .parsedSalaryMedianK(12.0).location("上海·徐汇").experience("1-3年").degree("本科")
                .jobLabels(List.of("短视频", "数据分析", "互联网新零售", "兼职/临时", "外卖平台")).localExists(true).hasFullJd(true).sourceOrigin("BOTH").build());
        items.add(ExploreJobItemDto.builder()
                .platform("zhilian").platformLabel("智联招聘").jobKey("z1")
                .companyName("甲公司").jobName("新媒体运营").salary("16-24K")
                .parsedSalaryMedianK(20.0).location("上海·静安").experience("3-5年").degree("本科")
                .jobLabels(List.of("数据分析", "活动策划")).localExists(false).hasFullJd(false).sourceOrigin("LIVE").build());
        items.add(ExploreJobItemDto.builder()
                .platform("liepin").platformLabel("猎聘").jobKey("l1")
                .companyName("乙公司").jobName("增长运营").salary("22-30K")
                .parsedSalaryMedianK(26.0).location("北京·朝阳").experience("在校/应届").degree("硕士")
                .jobLabels(List.of("SQL", "数据分析")).localExists(false).hasFullJd(false).sourceOrigin("LIVE").build());

        ExploreSearchAnalyticsDto analytics = ExploreSearchService.computeAnalytics(items);
        assertEquals(3, analytics.getTotalCount());
        assertEquals(3, analytics.getPlatformCount());
        assertEquals(1, analytics.getLocalObservedCount());
        assertEquals(2, analytics.getLiveNewCount());
        assertEquals(1, analytics.getJdCoverageCount());
        assertEquals(3, analytics.getSalaryValidCount());
        assertEquals(20.0, analytics.getSalaryMedianK());
        assertTrue(analytics.isLowSampleWarning(), "少于 15 条有效薪资样本必须提示低样本");
        assertFalse(analytics.getPlatformComparisons().isEmpty());
        assertTrue(analytics.getTopSkills().stream().anyMatch(s -> "数据分析".equals(s.getLabel()) && s.getCount() == 3));
        assertTrue(analytics.getTopSkills().stream().noneMatch(s ->
                "互联网新零售".equals(s.getLabel()) || "兼职/临时".equals(s.getLabel()) || "外卖平台".equals(s.getLabel())),
                "行业大类与用工性质杂词不应混入高频技能词");
    }

    @Test
    void aiDirectionExploreSanitizesInputAndParsesStructuredDirectionCards() {
        ExploreAiAdvisorService advisor = new ExploreAiAdvisorService(null, null);
        AtomicReference<String> capturedPrompt = new AtomicReference<>();
        advisor.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            capturedPrompt.set(user);
            String json = """
                    {
                      "overallSummary": "你擅长文字创作与活动组织，适合切入内容与活动运营方向。",
                      "directions": [
                        {
                          "directionName": "内容与新媒体运营",
                          "fitSummary": "直接复用公众号排版与短视频剪辑经验。",
                          "searchKeywords": ["内容运营", "新媒体运营", "活动策划"],
                          "entryThreshold": "应届可投，建议准备 2-3 篇排版或视频作品链接。",
                          "pitfallWarning": "警惕以运营名义招电销或要求自费培训的岗位。",
                          "suggestedCoreSkills": ["文案写作", "短视频剪辑", "数据复盘"],
                          "suggestedCity": "杭州"
                        }
                      ]
                    }
                    """;
            return new AiService.AiChatResult(json, "mock-model", "mock://api", 100, 120, 220, 50L);
        });

        DirectionExploreResponse resp = advisor.exploreDirections(DirectionExploreRequest.builder()
                .selfDescription("汉语言应届，手机号 13812345678，邮箱 test@example.com，会写公众号和剪辑，不想做销售")
                .preferredCity("杭州")
                .includeResume(false)
                .build());

        assertFalse(capturedPrompt.get().contains("13812345678"), "发往大模型前必须脱敏手机号");
        assertFalse(capturedPrompt.get().contains("test@example.com"), "发往大模型前必须脱敏邮箱");
        assertEquals(1, resp.getDirections().size());
        assertEquals("内容与新媒体运营", resp.getDirections().get(0).getDirectionName());
        assertEquals(List.of("内容运营", "新媒体运营", "活动策划"), resp.getDirections().get(0).getSearchKeywords());
    }

    @Test
    void aiInsightReportsOverviewModeHonestDisclaimerWhenFewFullJds() {
        ExploreAiAdvisorService advisor = new ExploreAiAdvisorService(null, null);
        advisor.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            String json = """
                    {
                      "headline": "活动运营薪资集中在 12-18K，对 1-3 年经验最友好",
                      "marketVerdict": "当前样本集中在上海，本科为主。",
                      "dailyWorkPlainText": "负责活动策划、物料推进与复盘。",
                      "coreRequirements": ["活动执行", "跨部门沟通"],
                      "bonusSkills": ["数据分析"],
                      "hiddenRisks": ["部分岗位含周末活动值班"],
                      "personalGapSummary": "社团活动经验可迁移，需补强数据复盘指标。",
                      "prepActionPlan": ["整理过往 2 场活动执行流程与结果数据"],
                      "interviewTopics": ["如何处理活动现场突发状况"],
                      "sampleDisclaimer": ""
                    }
                    """;
            return new AiService.AiChatResult(json, "mock-model", "mock://api", 120, 140, 260, 60L);
        });

        ExploreAiInsightResponse resp = advisor.analyzeSearchResults(ExploreAiInsightRequest.builder()
                .role("活动运营")
                .city("上海")
                .mode("OVERVIEW")
                .items(List.of(ExploreJobItemDto.builder()
                        .platform("boss").platformLabel("Boss直聘").jobKey("b1")
                        .companyName("甲公司").jobName("活动运营").salary("12-18K")
                        .parsedSalaryMedianK(15.0).location("上海").experience("1-3年").degree("本科")
                        .hasFullJd(false).build()))
                .build());

        assertEquals("OVERVIEW", resp.getMode());
        assertEquals(0, resp.getJdSampleCount());
        assertTrue(resp.getSampleDisclaimer().contains("抽样拉取"), "缺完整 JD 时必须诚实提示抽样补拉");
    }

    @Test
    void fromSoeItemConvertsPublicSoeJobForLiveTargetedSearch() {
        SoeCollector.CollectedSoeItem soeItem = SoeCollector.CollectedSoeItem.builder()
                .jobKey("iguopin:998877")
                .companyName("中国—东盟信息港股份有限公司")
                .jobName("2027届运营培训生")
                .salary("10-15K·13薪")
                .location("南宁·良庆区")
                .experience("应届生")
                .degree("本科")
                .companyNature("国企")
                .recruitmentType("CAMPUS")
                .jobUrl("https://www.iguopin.com/job/detail?id=998877")
                .build();
        ExploreJobItemDto dto = PlaywrightTargetedSearchClient.fromSoeItem(soeItem);
        assertNotNull(dto);
        assertEquals(ScoringModels.PLATFORM_SOE, dto.getPlatform());
        assertEquals("iguopin:998877", dto.getJobKey());
        assertEquals("2027届运营培训生", dto.getJobName());
        assertTrue(dto.getJobLabels().contains("国企"));
        assertTrue(dto.getJobLabels().contains("校招"));
    }

    @Test
    void securityVerifyAndLoginUrlDetectionIgnoresSearchQueryKeywords() {
        assertFalse(PlaywrightTargetedSearchClient.isSecurityVerifyUrl(
                "https://www.zhipin.com/web/geek/jobs?query=WAF&city=101010100"));
        assertFalse(PlaywrightTargetedSearchClient.isSecurityVerifyUrl(
                "https://we.51job.com/pc/search?keyword=Verify"));
        assertFalse(PlaywrightTargetedSearchClient.isSecurityVerifyUrl(
                "https://www.liepin.com/zhaopin/?key=Captcha"));
        assertFalse(PlaywrightTargetedSearchClient.isLoginPageUrl(
                ScoringModels.PLATFORM_LIEPIN, "https://www.liepin.com/zhaopin/?key=%2Flogin"));

        assertTrue(PlaywrightTargetedSearchClient.isSecurityVerifyUrl(
                "https://www.zhipin.com/web/user/safe/verify-slider?callbackUrl=foo"));
        assertTrue(PlaywrightTargetedSearchClient.isSecurityVerifyUrl(
                "https://sec.zhipin.com/captcha?token=abc"));
        assertTrue(PlaywrightTargetedSearchClient.isLoginPageUrl(
                ScoringModels.PLATFORM_LIEPIN, "https://passport.liepin.com/login"));
    }

    @Test
    void zhilianNationwideCityCodeUsesZeroInsteadOfHardcoded489() {
        PlaywrightTargetedSearchClient client = new PlaywrightTargetedSearchClient();
        assertEquals("0", client.resolveZhilianCityCode(""));
        assertEquals("0", client.resolveZhilianCityCode("全国"));
        assertEquals("0", client.resolveZhilianCityCode("不限"));
        assertEquals("0", client.resolveZhilianCityCode("未知城市"));
        String nationwideUrl = ZhiLian.buildSearchUrl(client.resolveZhilianCityCode("全国"), "", "产品经理");
        assertFalse(nationwideUrl.contains("jl=489"), "全国搜索不应硬编码 jl=489: " + nationwideUrl);
        assertFalse(nationwideUrl.contains("jl="), "全国搜索应省略 jl 参数: " + nationwideUrl);
    }

    @Test
    void sampleJdFetchStopsSamePlatformAfterVerificationWhileContinuingOtherPlatforms() {
        ExploreSearchService service = new ExploreSearchService(null);
        PlatformCommSyncService commSync = mock(PlatformCommSyncService.class);
        service.setPlatformCommSyncServiceForTesting(commSync);

        when(commSync.fetchLocalJobOriginalJd(eq(ScoringModels.PLATFORM_BOSS), eq(101L), any()))
                .thenThrow(new PlatformCommSyncService.PlatformAccessBlockedException(
                        PlatformCommFetcher.STATUS_RISK_PAUSED,
                        "Boss直聘详情页需要安全验证，已暂停保护账号"
                ));
        ScoringModels.RecommendationItemDto zhilianRec = ScoringModels.RecommendationItemDto.builder()
                .id(201L)
                .jobDescription("负责新媒体内容策划、数据分析与跨部门活动执行，要求本科及以上学历与良好沟通能力。")
                .build();
        when(commSync.fetchLocalJobOriginalJd(eq(ScoringModels.PLATFORM_ZHILIAN), eq(201L), any()))
                .thenReturn(new PlatformCommSyncService.LocalJobJdFetchResult(false, true, 1, "已补拉", zhilianRec));

        SampleJdFetchResponse resp = service.fetchSampleJds(SampleJdFetchRequest.builder()
                .maxSamples(3)
                .candidates(List.of(
                        ExploreJobItemDto.builder().platform("boss").jobKey("b1").localRowId(101L)
                                .companyName("甲公司").jobName("运营A").parsedSalaryMedianK(10.0).hasFullJd(false).build(),
                        ExploreJobItemDto.builder().platform("boss").jobKey("b2").localRowId(102L)
                                .companyName("乙公司").jobName("运营B").parsedSalaryMedianK(15.0).hasFullJd(false).build(),
                        ExploreJobItemDto.builder().platform("zhilian").jobKey("z1").localRowId(201L)
                                .companyName("丙公司").jobName("运营C").parsedSalaryMedianK(20.0).hasFullJd(false).build()
                ))
                .build());

        assertEquals(3, resp.getAttemptedCount());
        assertEquals(1, resp.getSuccessCount());
        verify(commSync, times(1)).fetchLocalJobOriginalJd(eq(ScoringModels.PLATFORM_BOSS), eq(101L), any());
        verify(commSync, never()).fetchLocalJobOriginalJd(eq(ScoringModels.PLATFORM_BOSS), eq(102L), any());
        verify(commSync, times(1)).fetchLocalJobOriginalJd(eq(ScoringModels.PLATFORM_ZHILIAN), eq(201L), any());

        SampleJdFetchItemResult skippedBoss2 = resp.getResults().stream()
                .filter(r -> "b2".equals(r.getJobKey())).findFirst().orElseThrow();
        assertFalse(skippedBoss2.isFetched());
        assertTrue(skippedBoss2.getMessage().contains("同平台已暂停补拉"));
    }

    @Test
    void defaultTrackSearchFiltersEvaluationsByDefaultTrackId() {
        ExploreSearchService service = new ExploreSearchService(null);
        JobTrackService trackService = mock(JobTrackService.class);
        when(trackService.resolveTrackIdOrDefault(null)).thenReturn(1L);
        service.setJobTrackServiceForTesting(trackService);

        JobEvaluationMapper evalMapper = mock(JobEvaluationMapper.class);
        JobEvaluationEntity track1Eval = new JobEvaluationEntity();
        track1Eval.setId(10L);
        track1Eval.setPlatform("boss");
        track1Eval.setJobKey("k1");
        track1Eval.setTrackId(1L);
        track1Eval.setTotalScore(68.0);
        track1Eval.setGrade("B");
        when(evalMapper.selectList(any())).thenReturn(List.of(track1Eval));
        service.setEvaluationMapperForTesting(evalMapper);

        PlatformJobAdapter bossAdapter = new PlatformJobAdapter() {
            @Override public String platform() { return ScoringModels.PLATFORM_BOSS; }
            @Override public PlatformCapabilities capabilities() { return PlatformCapabilities.builder().platform("boss").build(); }
            @Override public List<CanonicalJob> listAllJobs() {
                return List.of(CanonicalJob.builder()
                        .platform("boss").id(1L).jobKey("k1").companyName("星辰科技")
                        .jobName("内容运营").salary("12-16K").location("上海").build());
            }
            @Override public CanonicalJob getJobById(Long id) { return null; }
            @Override public boolean updateObservationStatus(Long id, String status) { return false; }
            @Override public int refreshObservationStaleness(int warnDays) { return 0; }
            @Override public boolean updateGeoFields(Long id, Double lng, Double lat, String district, String geoSource) { return false; }
            @Override public boolean markDelivered(Long id) { return false; }
        };
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.listAllAdapters()).thenReturn(List.of(bossAdapter));
        service.setAdapterRegistryForTesting(registry);

        TargetedSearchResponse resp = service.search(TargetedSearchRequest.builder()
                .role("内容运营")
                .trackId(null)
                .liveSearch(false)
                .build());

        assertEquals(1, resp.getItems().size());
        assertEquals(68.0, resp.getItems().get(0).getLocalScore());
        @SuppressWarnings("unchecked")
        ArgumentCaptor<QueryWrapper<JobEvaluationEntity>> captor = ArgumentCaptor.forClass(QueryWrapper.class);
        verify(evalMapper).selectList(captor.capture());
        String sql = captor.getValue().getSqlSegment();
        assertTrue(sql.contains("track_id"), "默认方向查询评估表时必须按默认 track_id 过滤，避免混入其他方向最高分: " + sql);
        assertTrue(captor.getValue().getParamNameValuePairs().containsValue(1L));
    }

    @Test
    void bossStarIngestDoesNotReuseExistingRowOfDifferentRecruiter() {
        BossService bossService = mock(BossService.class);
        BossJobDataEntity recruiterA = new BossJobDataEntity();
        recruiterA.setId(501L);
        recruiterA.setEncryptId("eid_shared");
        recruiterA.setEncryptUserId("uid_recruiter_A");
        recruiterA.setCompanyName("甲公司");
        recruiterA.setJobName("内容运营");
        when(bossService.listAllBossJobs()).thenReturn(List.of(recruiterA));
        when(bossService.insertBossJob(any(BossJobDataEntity.class))).thenAnswer(inv -> {
            BossJobDataEntity inserted = inv.getArgument(0);
            inserted.setId(502L);
            return true;
        });

        StarredJobService starredJobService = new StarredJobService(null);
        starredJobService.setBossServiceForTesting(bossService);

        ExploreJobItemDto recruiterBCandidate = ExploreJobItemDto.builder()
                .platform("boss")
                .jobKey("eid_shared:uid_recruiter_B")
                .encryptId("eid_shared")
                .encryptUserId("uid_recruiter_B")
                .companyName("甲公司")
                .jobName("内容运营")
                .hrName("李经理")
                .build();

        StarredJobService.IngestResult result = starredJobService.ingestCandidate(IngestAndStarRequest.builder()
                .candidate(recruiterBCandidate)
                .star(false)
                .build());

        assertTrue(result.insertedNew(), "同岗位不同招聘者不应复用已有招聘者行，必须插入独立记录");
        assertEquals(502L, result.sourceRowId());
        assertEquals("eid_shared:uid_recruiter_B", result.jobKey());
        verify(bossService, times(1)).insertBossJob(any(BossJobDataEntity.class));
    }

    @Test
    void aiAdvisorResolvesTrackBoundResumeViaResumeResolutionService() {
        ExploreAiAdvisorService advisor = new ExploreAiAdvisorService(null, null);
        ResumeResolutionService resolutionService = mock(ResumeResolutionService.class);
        when(resolutionService.resolve(any(ResumeResolutionService.ResumeContext.class))).thenReturn(
                new ResumeResolutionService.ResolvedResumeSnapshot(
                        22L, "产品运营母版", ResumeResolutionService.SOURCE_TRACK_BOUND,
                        "拥有3年社区内容策划与活动复盘经验", null, null, 2L, null, null, List.of()
                )
        );
        advisor.setResumeResolutionServiceForTesting(resolutionService);

        AtomicReference<String> capturedPrompt = new AtomicReference<>();
        advisor.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            capturedPrompt.set(user);
            String json = """
                    {
                      "headline": "内容运营分析",
                      "marketVerdict": "薪资 12-18K",
                      "dailyWorkPlainText": "内容策划与活动复盘",
                      "coreRequirements": ["内容策划"],
                      "bonusSkills": ["数据分析"],
                      "hiddenRisks": [],
                      "personalGapSummary": "有内容策划基础",
                      "prepActionPlan": ["整理案例"],
                      "interviewTopics": ["活动复盘方法"],
                      "sampleDisclaimer": "样本说明"
                    }
                    """;
            return new AiService.AiChatResult(json, "mock-model", "mock://api", 100, 100, 200, 30L);
        });

        ExploreAiInsightResponse resp = advisor.analyzeSearchResults(ExploreAiInsightRequest.builder()
                .role("内容运营")
                .trackId(2L)
                .includeResume(true)
                .mode("OVERVIEW")
                .items(List.of(ExploreJobItemDto.builder()
                        .platform("boss").platformLabel("Boss直聘").jobKey("b1")
                        .companyName("甲公司").jobName("内容运营").salary("12-18K")
                        .parsedSalaryMedianK(15.0).location("上海").hasFullJd(false).build()))
                .build());

        assertTrue(resp.isResumeIncluded());
        assertTrue(capturedPrompt.get().contains("社区内容策划与活动复盘经验"));
        ArgumentCaptor<ResumeResolutionService.ResumeContext> ctxCaptor =
                ArgumentCaptor.forClass(ResumeResolutionService.ResumeContext.class);
        verify(resolutionService).resolve(ctxCaptor.capture());
        assertEquals("2", ctxCaptor.getValue().trackId(), "必须按当前求职方向 trackId 解析绑定简历");
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "BOSS_TEST_CHROME", matches = ".+")
    void liveBossSearchReceivesDelayedApiResponseAndDistinguishesTrueEmptyFromTimeout() {
        try (var driver = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             var browser = driver.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(System.getenv("BOSS_TEST_CHROME"))).setHeadless(true));
             var context = browser.newContext(new Browser.NewContextOptions().setOffline(true))) {
            AtomicReference<String> apiBody = new AtomicReference<>("""
                    {
                      "code": 0,
                      "zpData": {
                        "jobList": [
                          {
                            "encryptJobId": "eid_live_1",
                            "encryptBossId": "uid_live_1",
                            "jobName": "产品运营",
                            "brandName": "离线测试科技",
                            "salaryDesc": "15-20K",
                            "cityName": "上海"
                          }
                        ]
                      }
                    }
                    """);
            context.route("**/*", route -> {
                String url = route.request().url();
                if (url.startsWith("https://www.zhipin.com/web/geek/jobs")) {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <!doctype html><body><div id="app">loading</div>
                            <script>
                              setTimeout(() => {
                                fetch('/wapi/zpgeek/search/joblist.json?query=test').then(r => r.text());
                              }, 200);
                            </script></body>"""));
                } else if (url.contains("/wapi/zpgeek/search/joblist.json")) {
                    route.fulfill(new Route.FulfillOptions().setStatus(200)
                            .setContentType("application/json; charset=utf-8")
                            .setBody(apiBody.get()));
                } else {
                    route.abort();
                }
            });

            Page page = context.newPage();
            PlaywrightManager pm = mock(PlaywrightManager.class);
            when(pm.isLoggedIn("boss")).thenReturn(true);
            when(pm.callWithReadOnlyTab(eq("boss"), any())).thenAnswer(inv -> {
                @SuppressWarnings("unchecked")
                java.util.function.Function<Page, Object> fn = inv.getArgument(1);
                return fn.apply(page);
            });

            PlaywrightTargetedSearchClient client = new PlaywrightTargetedSearchClient();
            client.setPlaywrightManagerForTesting(pm);

            // 1. 延迟 200ms 返回 1 条岗位 -> Playwright 事件泵必须收到响应并返回 1 条（不再 7.5s 超时返回 0 条）
            TargetedPlatformSearchClient.LivePlatformSearchResult hitRes =
                    client.searchPlatformFirstPage(ScoringModels.PLATFORM_BOSS, "产品运营", "", 10);
            assertEquals("SUCCESS", hitRes.status());
            assertEquals(1, hitRes.items().size(), "离线模拟接口返回 1 条岗位时探索寻岗必须收到 1 条");
            assertEquals("产品运营", hitRes.items().get(0).getJobName());

            // 2. 真实空结果（API 返回 200 且 jobList 为空数组）-> 立刻返回 SUCCESS + 0 条，不误报超时
            apiBody.set("{\"code\":0,\"zpData\":{\"jobList\":[]}}");
            TargetedPlatformSearchClient.LivePlatformSearchResult emptyRes =
                    client.searchPlatformFirstPage(ScoringModels.PLATFORM_BOSS, "不存在的超冷门词", "", 10);
            assertEquals("SUCCESS", emptyRes.status());
            assertTrue(emptyRes.items().isEmpty());
            assertTrue(emptyRes.message().contains("未查到"));

            // 3. 51job 搜索接口返回 HTTP 200 但业务码为 401（登录失效）-> 必须识别为 NOT_LOGGED_IN，绝不误报 SUCCESS 0 条
            context.route("https://we.51job.com/**", route -> {
                String url = route.request().url();
                if (url.contains("/api/job/search-pc")) {
                    route.fulfill(new Route.FulfillOptions().setStatus(200)
                            .setContentType("application/json; charset=utf-8")
                            .setBody("{\"status\":\"0\",\"code\":401,\"message\":\"未登录\"}"));
                } else {
                    route.fulfill(new Route.FulfillOptions().setContentType("text/html; charset=utf-8").setBody("""
                            <!doctype html><body>
                            <script>
                              setTimeout(() => { fetch('/api/job/search-pc?keyword=Java').then(r => r.text()); }, 100);
                            </script></body>"""));
                }
            });
            when(pm.isLoggedIn("51job")).thenReturn(true);
            when(pm.callWithReadOnlyTab(eq("51job"), any())).thenAnswer(inv -> {
                @SuppressWarnings("unchecked")
                java.util.function.Function<Page, Object> fn = inv.getArgument(1);
                return fn.apply(page);
            });
            TargetedPlatformSearchClient.LivePlatformSearchResult authExpiredRes =
                    client.searchPlatformFirstPage(ScoringModels.PLATFORM_JOB51, "Java", "", 10);
            assertEquals("NOT_LOGGED_IN", authExpiredRes.status(),
                    "业务码 401 登录失效绝不能误判为 SUCCESS 0 条");
            assertTrue(authExpiredRes.items().isEmpty());
        }
    }

    @Test
    void searchApiPayloadClassificationDistinguishesAuthErrorVerifyErrorAndTrueEmpty() {
        // 401 / 登录失效业务码
        assertEquals("NOT_LOGGED_IN", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("job51", 200, "{\"status\":\"0\",\"code\":401,\"message\":\"未登录\"}").kind());
        assertEquals("NOT_LOGGED_IN", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("zhilian", 200, "{\"code\":401,\"message\":\"请先登录\"}").kind());
        assertEquals("NOT_LOGGED_IN", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("liepin", 200, "{\"flag\":0,\"code\":\"401\",\"msg\":\"请登录\"}").kind());
        assertEquals("NOT_LOGGED_IN", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("boss", 200, "{\"code\":401,\"message\":\"未登录\"}").kind());
        assertEquals("NOT_LOGGED_IN", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("job51", 401, "").kind());

        // 安全验证
        assertEquals("VERIFY", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("boss", 200, "{\"code\":37,\"message\":\"请完成安全验证\"}").kind());
        assertEquals("VERIFY", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("job51", 200, "{\"status\":\"0\",\"message\":\"触发安全滑块验证\"}").kind());

        // 业务异常或缺少岗位数组（不能谎报为空列表 SUCCESS）
        assertEquals("ERROR", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("job51", 200, "{\"status\":\"0\",\"message\":\"系统繁忙\"}").kind());
        assertEquals("ERROR", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("job51", 200, "{\"status\":\"1\",\"resultbody\":{}}").kind());
        assertEquals("ERROR", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("zhilian", 200, "{\"code\":200,\"data\":{}}").kind());
        assertEquals("ERROR", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("liepin", 200, "{\"flag\":0,\"msg\":\"参数异常\"}").kind());

        // 合法空列表 -> OK
        assertEquals("OK", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("job51", 200, "{\"status\":\"1\",\"resultbody\":{\"job\":{\"items\":[]}}}").kind());
        assertEquals("OK", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("zhilian", 200, "{\"code\":200,\"data\":{\"list\":[]}}").kind());
        assertEquals("OK", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("liepin", 200, "{\"flag\":1,\"data\":{\"data\":{\"jobCardList\":[]}}}").kind());
        assertEquals("OK", PlaywrightTargetedSearchClient
                .classifySearchApiPayload("boss", 200, "{\"code\":0,\"zpData\":{\"jobList\":[]}}").kind());
    }

    @Test
    void ingestCandidatePersistsAndAttachesTrackIdAndStarListNeverMixesTracks() {
        // 1. 新收录到非默认求职方向 (trackId=2) 时必须写入 trackIdsJson=[2]
        BossService bossService = mock(BossService.class);
        when(bossService.listAllBossJobs()).thenReturn(List.of());
        AtomicReference<BossJobDataEntity> insertedRef = new AtomicReference<>();
        when(bossService.insertBossJob(any(BossJobDataEntity.class))).thenAnswer(inv -> {
            BossJobDataEntity e = inv.getArgument(0);
            e.setId(601L);
            insertedRef.set(e);
            return true;
        });

        StarredJobService svc = new StarredJobService(null);
        svc.setBossServiceForTesting(bossService);

        ExploreJobItemDto candidate = ExploreJobItemDto.builder()
                .platform("boss")
                .jobKey("eid_t2:uid_hr1")
                .encryptId("eid_t2")
                .encryptUserId("uid_hr1")
                .companyName("新方向公司")
                .jobName("内容策划")
                .build();
        StarredJobService.IngestResult newRes = svc.ingestCandidate(IngestAndStarRequest.builder()
                .candidate(candidate)
                .trackId(2L)
                .star(false)
                .build());
        assertTrue(newRes.insertedNew());
        assertNotNull(insertedRef.get());
        assertEquals("[2]", insertedRef.get().getTrackIdsJson(), "定向收录到非默认方向时必须写入对应 track_ids_json");

        // 2. 已有本地岗位再次在其他方向 (trackId=3) 收录时，必须增量附加 trackId=3
        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        CanonicalJob existingCanon = CanonicalJob.builder()
                .platform("boss").id(601L).jobKey("eid_t2:uid_hr1")
                .companyName("新方向公司").jobName("内容策划").trackIdsJson("[2]").build();
        when(bossAdapter.getJobById(601L)).thenReturn(existingCanon);
        when(bossAdapter.getJobByKey("eid_t2:uid_hr1")).thenReturn(existingCanon);
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.find("boss")).thenReturn(java.util.Optional.of(bossAdapter));
        svc.setAdapterRegistryForTesting(registry);

        StarredJobService.IngestResult existingRes = svc.ingestCandidate(IngestAndStarRequest.builder()
                .candidate(candidate)
                .trackId(3L)
                .star(false)
                .build());
        assertFalse(existingRes.insertedNew());
        verify(bossAdapter, times(1)).attachTrackId(601L, 3L);

        // 3. 星标列表未传 trackId 时，绝不能混拼方向 A 的规则分与方向 B 的 AI 分
        var starMapper = mock(com.zeqi.application.scoring.mapper.UserStarredJobMapper.class);
        var evalMapper = mock(JobEvaluationMapper.class);

        var rowTrack2 = new com.zeqi.application.scoring.entity.UserStarredJobEntity();
        rowTrack2.setId(11L);
        rowTrack2.setPlatform("boss");
        rowTrack2.setJobKey("k_dual");
        rowTrack2.setSourceRowId(701L);
        rowTrack2.setCompanyName("双方向公司");
        rowTrack2.setJobName("运营专家");
        rowTrack2.setTrackId(2L);
        rowTrack2.setOriginType(com.zeqi.application.scoring.entity.UserStarredJobEntity.ORIGIN_TARGETED_SEARCH);
        rowTrack2.setCreatedAt(LocalDateTime.now());

        var rowUntracked = new com.zeqi.application.scoring.entity.UserStarredJobEntity();
        rowUntracked.setId(12L);
        rowUntracked.setPlatform("boss");
        rowUntracked.setJobKey("k_dual_no_track");
        rowUntracked.setSourceRowId(702L);
        rowUntracked.setCompanyName("双方向公司B");
        rowUntracked.setJobName("增长运营");
        rowUntracked.setTrackId(null);
        rowUntracked.setOriginType(com.zeqi.application.scoring.entity.UserStarredJobEntity.ORIGIN_PLATFORM_LIST);
        rowUntracked.setCreatedAt(LocalDateTime.now().minusMinutes(1));

        when(starMapper.selectList(any())).thenReturn(List.of(rowTrack2, rowUntracked));

        // 岗位 k_dual 与 k_dual_no_track 均有：方向 1 (pre=72, ai=88)，方向 2 (pre=95, 无 AI)
        JobEvaluationEntity d1Pre = eval("boss", "k_dual", 1L, ScoringModels.STAGE_PRE_SCREEN, 72.0, "B");
        JobEvaluationEntity d1Ai = eval("boss", "k_dual", 1L, ScoringModels.STAGE_AI_DEEP, 88.0, "S");
        JobEvaluationEntity d2Pre = eval("boss", "k_dual", 2L, ScoringModels.STAGE_PRE_SCREEN, 95.0, "S");

        JobEvaluationEntity u1Pre = eval("boss", "k_dual_no_track", 1L, ScoringModels.STAGE_PRE_SCREEN, 72.0, "B");
        JobEvaluationEntity u1Ai = eval("boss", "k_dual_no_track", 1L, ScoringModels.STAGE_AI_DEEP, 88.0, "S");
        JobEvaluationEntity u2Pre = eval("boss", "k_dual_no_track", 2L, ScoringModels.STAGE_PRE_SCREEN, 95.0, "S");
        when(evalMapper.selectList(any())).thenReturn(List.of(d1Pre, d1Ai, d2Pre, u1Pre, u1Ai, u2Pre));

        PlatformJobAdapter listAdapter = mock(PlatformJobAdapter.class);
        when(listAdapter.listAllJobs()).thenReturn(List.of(
                CanonicalJob.builder().platform("boss").id(701L).jobKey("k_dual").companyName("双方向公司")
                        .jobName("运营专家").trackIdsJson("[1,2]").build(),
                CanonicalJob.builder().platform("boss").id(702L).jobKey("k_dual_no_track").companyName("双方向公司B")
                        .jobName("增长运营").trackIdsJson("[1,2]").build()
        ));
        PlatformJobAdapterRegistry listRegistry = mock(PlatformJobAdapterRegistry.class);
        when(listRegistry.find("boss")).thenReturn(java.util.Optional.of(listAdapter));

        StarredJobService listSvc = new StarredJobService(starMapper);
        listSvc.setAdapterRegistryForTesting(listRegistry);
        listSvc.setEvaluationMapperForTesting(evalMapper);

        List<StarredJobItemDto> items = listSvc.listStarredJobs("boss", null, null, "latest");
        assertEquals(2, items.size());

        StarredJobItemDto track2Item = items.stream().filter(i -> "k_dual".equals(i.getJobKey())).findFirst().orElseThrow();
        assertEquals(2L, track2Item.getTrackId());
        assertEquals(95.0, track2Item.getScore());
        assertNull(track2Item.getAiScore(), "星标绑定方向 2 且方向 2 无 AI 分时，绝不能借用方向 1 的 AI 分");

        StarredJobItemDto untrackedItem = items.stream().filter(i -> "k_dual_no_track".equals(i.getJobKey())).findFirst().orElseThrow();
        assertEquals(1L, untrackedItem.getTrackId(), "未绑定方向时应选定唯一有效方向（优先已有 AI 研判的方向 1）");
        assertEquals(72.0, untrackedItem.getScore(), "规则分必须与所选有效方向 1 一致，不能混用方向 2 的 95 分");
        assertEquals(88.0, untrackedItem.getAiScore(), "AI 分必须来自同一有效方向 1");
    }

    @Test
    void explorePreviewScoringEnforcesJobContentBlacklist() {
        ExploreSearchService service = new ExploreSearchService(null);
        com.zeqi.application.scoring.service.PreScreenScoringService preScreen =
                new com.zeqi.application.scoring.service.PreScreenScoringService(null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(service, "preScreenScoringService", preScreen);

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.getBlackCompanies()).thenReturn(Set.of());
        when(bossAdapter.getBlackJobs()).thenReturn(Set.of());
        when(bossAdapter.getBlackJobContents()).thenReturn(Set.of("招转培"));
        when(bossAdapter.getBlackRecruiters()).thenReturn(Set.of());
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.find(ScoringModels.PLATFORM_BOSS)).thenReturn(java.util.Optional.of(bossAdapter));
        service.setAdapterRegistryForTesting(registry);

        ExploreJobItemDto item = ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .jobKey("preview-job-content-1")
                .companyName("某普通科技公司")
                .jobName("Java开发工程师")
                .salary("18-24K")
                .location("上海")
                .jobDescription("负责后端研发，入职需先参加招转培实训课程。")
                .build();
        ScoringModels.PreferenceProfileDto profile = ScoringModels.PreferenceProfileDto.builder()
                .homeCity("上海")
                .hardVetoRules(new ScoringModels.HardVetoRules())
                .build();

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "enrichLiveCandidateWithPreview", item, profile, null);

        assertTrue(item.isPreviewVetoed(), "探索寻岗预览评分必须同步命中正文黑名单");
        assertEquals("D", item.getPreviewGrade(), "命中正文黑名单的预览岗位必须降为 D 级");
        assertTrue(item.getPreviewVetoReasons() != null
                        && item.getPreviewVetoReasons().stream().anyMatch(r -> r.contains("招转培")),
                "预览否决原因应明确包含正文黑名单词: " + item.getPreviewVetoReasons());
    }

    @Test
    void exploreRelevanceDemotesOldBodyOnlyJobsAndFlagsProxyHiringWithoutFalsePositives() {
        LocalDateTime now = LocalDateTime.now();
        ExploreJobItemDto freshTitleMatch = ExploreJobItemDto.builder()
                .companyName("某科技集团")
                .jobName("秩序维护员")
                .jobDescription("负责园区日常秩序维护与值班。")
                .publishedAt(now.minusDays(3))
                .build();
        ExploreJobItemDto oldBodyOnly = ExploreJobItemDto.builder()
                .companyName("某行政单位")
                .jobName("后勤综合管理")
                .jobDescription("统筹园区绿化、保洁及秩序维护相关供应商对接。")
                .publishedAt(now.minusDays(220))
                .build();
        ExploreJobItemDto proxyJob = ExploreJobItemDto.builder()
                .companyName("某国有园区")
                .jobName("秩序维护员（代招）")
                .jobDescription("园区秩序维护。")
                .publishedAt(now.minusDays(2))
                .build();
        ExploreJobItemDto benign招商 = ExploreJobItemDto.builder()
                .companyName("宁德时代新能源科技股份有限公司")
                .jobName("宁德时代招聘专员 / 新一代招聘平台运营")
                .jobDescription("企业直招，非第三方代招，非代招，负责新一代招商与招聘。")
                .publishedAt(now.minusDays(2))
                .build();

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                ExploreSearchService.class, "applyRelevanceAndNoise", freshTitleMatch, "", "秩序维护");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                ExploreSearchService.class, "applyRelevanceAndNoise", oldBodyOnly, "", "秩序维护");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                ExploreSearchService.class, "applyRelevanceAndNoise", proxyJob, "", "秩序维护");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                ExploreSearchService.class, "applyRelevanceAndNoise", benign招商, "", "招聘");

        assertTrue(freshTitleMatch.getRelevanceRank() > oldBodyOnly.getRelevanceRank() + 50,
                "标题直中且近期发布的岗位应显著高于仅正文提及的陈年旧岗");
        assertTrue(proxyJob.isOutsourceSuspect(), "标题含「代招」应标记为疑似代理/外包提示");
        assertTrue(proxyJob.getOutsourceHint() != null && proxyJob.getOutsourceHint().contains("代招"));
        assertFalse(benign招商.isOutsourceSuspect(), "宁德时代招聘/新一代招聘/非第三方代招不得误报代招");
    }

    @Test
    void starredSoeIngestPreservesDatesEntryTypeAndConsistentFreshnessScore() {
        var soeMapper = mock(com.zeqi.application.soe.mapper.SoeJobMapper.class);
        when(soeMapper.selectOne(any())).thenReturn(null);
        ArgumentCaptor<com.zeqi.application.soe.entity.SoeJobEntity> entityCaptor =
                ArgumentCaptor.forClass(com.zeqi.application.soe.entity.SoeJobEntity.class);
        when(soeMapper.insert(entityCaptor.capture())).thenAnswer(inv -> {
            com.zeqi.application.soe.entity.SoeJobEntity inserted = inv.getArgument(0);
            inserted.setId(901L);
            return 1;
        });

        StarredJobService starredJobService = new StarredJobService(null);
        org.springframework.test.util.ReflectionTestUtils.setField(starredJobService, "soeJobMapper", soeMapper);

        LocalDateTime now = LocalDateTime.of(2026, 12, 24, 15, 0);
        LocalDateTime publishedAt = now.minusDays(210);
        LocalDateTime deadlineAt = now.plusDays(4);
        ExploreJobItemDto liveSoe = ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_SOE)
                .jobKey("iguopin:old-901")
                .companyName("某国有集团")
                .jobName("秩序维护员（代招）")
                .degree("学历不限")
                .jobDescription("负责园区秩序维护，周末双休，五险一金。")
                .publishedAt(publishedAt)
                .deadlineAt(deadlineAt)
                .entryType("JOB")
                .build();

        StarredJobService.IngestResult res = starredJobService.ingestCandidate(IngestAndStarRequest.builder()
                .candidate(liveSoe)
                .star(false)
                .build());
        assertTrue(res.insertedNew());

        com.zeqi.application.soe.entity.SoeJobEntity saved = entityCaptor.getValue();
        assertEquals(publishedAt, saved.getPublishedAt(), "收录央国企岗位必须保留原发布日期");
        assertEquals(deadlineAt, saved.getDeadlineAt(), "收录央国企岗位必须保留报名截止日期");
        assertEquals("JOB", saved.getEntryType());
        assertTrue(saved.getRiskFlagsJson() != null && saved.getRiskFlagsJson().contains("第三方代招"));

        var preScreen = new com.zeqi.application.scoring.service.PreScreenScoringService(null, null);
        ScoringModels.PreferenceProfileDto profile = ScoringModels.PreferenceProfileDto.builder()
                .homeCity("北京")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();
        BossJobDataEntity scoringView = com.zeqi.application.scoring.platform.SoePlatformJobAdapter.toCanonical(saved).toScoringView();
        JobEvaluationEntity postIngestEval = preScreen.evaluateSingleJob(
                ScoringModels.PLATFORM_SOE, scoringView, profile, BossService.BlacklistSnapshot.EMPTY, null, List.of(), now);
        double freshnessScore = com.zeqi.application.scoring.service.PreScreenScoringService
                .parseDimensions(postIngestEval.getDimensionScoresJson())
                .get(ScoringModels.DIM_JOB_FRESHNESS).getScore();
        assertEquals(20.0, freshnessScore, "收录后陈年旧岗新鲜度必须维持 20.0，不得飙升至 90.0");
    }

    @Test
    void exploreMergeRefreshesExtendedDeadlineAndCountsHighSchoolDegreeBucket() throws Exception {
        LocalDateTime now = LocalDateTime.now();
        ExploreJobItemDto localDto = ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_SOE)
                .jobKey("iguopin:ext-1")
                .companyName("某国企")
                .jobName("运维专员")
                .degree("学历不限")
                .publishedAt(now.minusDays(10))
                .deadlineAt(now.minusDays(2))
                .build();
        ExploreJobItemDto liveDto = ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_SOE)
                .jobKey("iguopin:ext-1")
                .companyName("某国企")
                .jobName("运维专员")
                .degree("高中/中专")
                .publishedAt(now.minusDays(1))
                .deadlineAt(now.plusDays(15))
                .build();

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                ExploreSearchService.class, "applyRelevanceAndNoise", localDto, "", "运维");
        int staleRank = localDto.getRelevanceRank();

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                ExploreSearchService.class, "mergeLiveFieldsIntoLocalDto", localDto, liveDto);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                ExploreSearchService.class, "applyRelevanceAndNoise", localDto, "", "运维");

        assertEquals(liveDto.getDeadlineAt(), localDto.getDeadlineAt(), "线上延期后必须同步最新截止时间");
        assertEquals("高中/中专", localDto.getDegree(), "合并后应更新有效学历");
        assertTrue(localDto.getRelevanceRank() >= staleRank + 40, "延期岗位不应继续承受已截止 -40 罚分");

        ExploreSearchService service = new ExploreSearchService(null);
        ExploreSearchAnalyticsDto analytics = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "computeAnalytics", List.of(localDto));
        assertNotNull(analytics);
        assertTrue(analytics.getDegreeBuckets().stream().anyMatch(b -> "高中/中专".equals(b.getLabel()) && b.getCount() == 1),
                "高中/中专学历必须归入独立分组而非未标注: " + analytics.getDegreeBuckets());

        // 历史库原学历为 null、误标为 JOB，本地先推断为硕士，实时识别为 NOTICE -> 合并后必须清除硕士且保留空原始学历
        CanonicalJob legacyNullDeg = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_SOE)
                .id(888L)
                .jobKey("ncss:notice-null-deg-1")
                .companyName("某大学")
                .jobName("某大学2026年公开选聘公告")
                .entryType("JOB")
                .degree(null)
                .jobDescription("行政岗要求本科学历，科研岗要求硕士学历。")
                .build();
        ExploreJobItemDto legacyLocalDto = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "buildFromLocalJob", ScoringModels.PLATFORM_SOE, "ncss:notice-null-deg-1", legacyNullDeg, null, null);
        assertNotNull(legacyLocalDto);
        assertEquals("", legacyLocalDto.getRawDegree(), "源站学历为 null 时 rawDegree 应明确记为空字符串");
        assertEquals("硕士", legacyLocalDto.getDegree());

        ExploreJobItemDto liveNoticeNullDeg = ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_SOE)
                .jobKey("ncss:notice-null-deg-1")
                .companyName("某大学")
                .jobName("某大学2026年公开选聘公告")
                .entryType("NOTICE")
                .degree(null)
                .rawDegree("")
                .build();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                ExploreSearchService.class, "mergeLiveFieldsIntoLocalDto", legacyLocalDto, liveNoticeNullDeg);
        assertEquals("NOTICE", legacyLocalDto.getEntryType());
        assertEquals("", legacyLocalDto.getRawDegree());
        assertNull(legacyLocalDto.getDegree(), "原学历为 null 的历史记录被纠正为公告后不得残留推断出的硕士");

        // 源站学历为 null + 完整正文推导为本科 -> 经 JSON 往返收录入库仍应落 null 而非本科
        ExploreJobItemDto liveNullDegJob = ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_SOE)
                .jobKey("iguopin:null-deg-1")
                .companyName("某国企")
                .jobName("综合岗")
                .degree(null)
                .jobDescription("岗位要求：全日制本科及以上学历，熟悉办公软件与公文写作，能独立推进项目落地并配合跨部门协同工作。")
                .hasFullJd(true)
                .build();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                service, "enrichLiveCandidateWithPreview", liveNullDegJob, null, null);
        assertEquals("", liveNullDegJob.getRawDegree());
        assertEquals("本科", liveNullDegJob.getDegree());
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        mapper.findAndRegisterModules();
        ExploreJobItemDto roundTripped = mapper.readValue(mapper.writeValueAsString(liveNullDegJob), ExploreJobItemDto.class);
        var soeMapper = mock(com.zeqi.application.soe.mapper.SoeJobMapper.class);
        when(soeMapper.selectOne(any())).thenReturn(null);
        ArgumentCaptor<com.zeqi.application.soe.entity.SoeJobEntity> soeCaptor =
                ArgumentCaptor.forClass(com.zeqi.application.soe.entity.SoeJobEntity.class);
        when(soeMapper.insert(soeCaptor.capture())).thenAnswer(inv -> {
            com.zeqi.application.soe.entity.SoeJobEntity ins = inv.getArgument(0);
            ins.setId(999L);
            return 1;
        });
        StarredJobService soeStarSvc = new StarredJobService(null);
        org.springframework.test.util.ReflectionTestUtils.setField(soeStarSvc, "soeJobMapper", soeMapper);
        soeStarSvc.ingestCandidate(IngestAndStarRequest.builder().candidate(roundTripped).star(false).build());
        assertNull(soeCaptor.getValue().getDegree(), "源站学历为 null 经 JSON 往返入库后不得被推断值「本科」污染");
    }

    @Test
    void zhilianPreviewAndIngestPreserveRawDegreeSoFullJdEnrichmentHealsCorrectly() {
        ExploreSearchService exploreService = new ExploreSearchService(null);
        var preScreen = new com.zeqi.application.scoring.service.PreScreenScoringService(null, null);
        org.springframework.test.util.ReflectionTestUtils.setField(exploreService, "preScreenScoringService", preScreen);

        ScoringModels.HardVetoRules vetoRules = new ScoringModels.HardVetoRules();
        vetoRules.setVetoDegreeMismatch(true);
        ScoringModels.PreferenceProfileDto collegeProfile = ScoringModels.PreferenceProfileDto.builder()
                .homeCity("北京")
                .userDegree("大专")
                .hardVetoRules(vetoRules)
                .build();

        // 0. 短摘要非完整正文（hasFullJd=false）时，展示与预览评分口径必须一致（都不凭未验证摘要否决）
        ExploreJobItemDto shortSummary = ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .jobKey("CC_SHORT_1")
                .externalJobId("CC_SHORT_1")
                .companyName("某企业")
                .jobName("行政专员")
                .degree("学历不限")
                .jobDescription("要求本科及以上学历。")
                .hasFullJd(false)
                .build();
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                exploreService, "enrichLiveCandidateWithPreview", shortSummary, collegeProfile, null);
        assertEquals("学历不限", shortSummary.getDegree());
        assertFalse(shortSummary.isPreviewVetoed(), "非完整正文下展示为学历不限时，预览评分不得矛盾触发学历否决");

        // 1. 智联实时搜索卡片：源站标「学历不限」，但摘要截断为「本科及以上学历…」（hasFullJd=false）
        ExploreJobItemDto liveZhilian = ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .jobKey("CC_TRUNC_1")
                .externalJobId("CC_TRUNC_1")
                .companyName("某企业")
                .jobName("行政综合专员")
                .degree("学历不限")
                .jobDescription("本科及以上学历…")
                .hasFullJd(false)
                .build();

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                exploreService, "enrichLiveCandidateWithPreview", liveZhilian, collegeProfile, null);

        assertEquals("学历不限", liveZhilian.getRawDegree(), "预览阶段不得破坏源站原始学历");
        assertEquals("学历不限", liveZhilian.getDegree(), "残缺摘要不得在预览阶段覆盖学历");

        // 2. 收录入库：持久化的 ZhilianJobDataEntity 必须保留原始「学历不限」
        com.zeqi.application.service.ZhilianService zhilianService = mock(com.zeqi.application.service.ZhilianService.class);
        when(zhilianService.findByJobId("CC_TRUNC_1")).thenReturn(null);
        ArgumentCaptor<com.zeqi.application.entity.ZhilianJobDataEntity> savedCaptor =
                ArgumentCaptor.forClass(com.zeqi.application.entity.ZhilianJobDataEntity.class);
        when(zhilianService.upsertObservedJob(savedCaptor.capture(), any(), eq(false))).thenAnswer(inv -> {
            com.zeqi.application.entity.ZhilianJobDataEntity e = inv.getArgument(0);
            e.setId(777L);
            return new com.zeqi.application.service.ZhilianService.UpsertObservationResult(e, true, false, null);
        });

        StarredJobService starredJobService = new StarredJobService(null);
        org.springframework.test.util.ReflectionTestUtils.setField(starredJobService, "zhilianService", zhilianService);
        starredJobService.ingestCandidate(IngestAndStarRequest.builder().candidate(liveZhilian).star(false).build());

        com.zeqi.application.entity.ZhilianJobDataEntity persisted = savedCaptor.getValue();
        assertEquals("学历不限", persisted.getDegree(), "收录入库必须保存源站原始学历而非推断值");
        assertEquals(0, persisted.getJdComplete(), "摘要卡片收录入库必须保存 jdComplete=0");

        // 2b. 未补抓完整正文前，即便摘要不含省略号（如「要求本科及以上学历。」），本地重评与本地搜索都不得将其当成完整正文强判否决
        persisted.setJobDescription("要求本科及以上学历。");
        var summaryCanon = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(persisted);
        assertEquals(Boolean.FALSE, summaryCanon.getJdComplete(), "智联适配器必须透传 jdComplete=false");
        JobEvaluationEntity summaryRescore = preScreen.evaluateSingleJob(
                ScoringModels.PLATFORM_ZHILIAN, summaryCanon.toScoringView(), collegeProfile,
                BossService.BlacklistSnapshot.EMPTY, null, List.of(), LocalDateTime.of(2026, 12, 24, 12, 0));
        assertEquals(0, summaryRescore.getVetoTriggered(), "摘要收录后未补抓完整正文直接重评不得触发学历否决");
        ExploreJobItemDto localSummaryDto = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                exploreService, "buildFromLocalJob", ScoringModels.PLATFORM_ZHILIAN, summaryCanon.getJobKey(), summaryCanon, summaryRescore, null);
        assertNotNull(localSummaryDto);
        assertFalse(localSummaryDto.isHasFullJd(), "jdComplete=0 的本地记录必须保持 hasFullJd=false");
        assertEquals("学历不限", localSummaryDto.getDegree(), "jdComplete=0 的本地记录不得凭摘要覆写展示学历");

        // 2c. 确认完整的短正文（jdComplete=1 且不足 60 字）：本地搜索保持 hasFullJd=true 与本科门槛，合并实时摘要不退回
        persisted.setJdComplete(1);
        var confirmedShortCanon = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(persisted);
        assertEquals(Boolean.TRUE, confirmedShortCanon.getJdComplete());
        ExploreJobItemDto confirmedShortDto = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                exploreService, "buildFromLocalJob", ScoringModels.PLATFORM_ZHILIAN, confirmedShortCanon.getJobKey(), confirmedShortCanon, null, null);
        assertNotNull(confirmedShortDto);
        assertTrue(confirmedShortDto.isHasFullJd(), "jdComplete=1 的短正文必须识别为完整 JD");
        assertEquals("本科", confirmedShortDto.getDegree());
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                ExploreSearchService.class, "mergeLiveFieldsIntoLocalDto", confirmedShortDto, shortSummary);
        assertTrue(confirmedShortDto.isHasFullJd(), "合并实时摘要不得覆盖已确认完整的本地短正文");
        assertEquals("本科", confirmedShortDto.getDegree(), "已确认完整短正文合并实时摘要后不得从本科退回学历不限");

        // 3. 补抓完整正文后重判：完整正文为「本科及以上学历者优先，接受大专毕业生」-> 放行大专求职者
        persisted.setJobDescription("本科及以上学历者优先，接受大专毕业生。");
        BossJobDataEntity fullView = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter
                .toCanonical(persisted).toScoringView();
        List<String> blocks = com.zeqi.application.scoring.service.PreScreenScoringService
                .evaluateAutoDeliverBlockReasons(fullView, collegeProfile, BossService.BlacklistSnapshot.EMPTY, true);
        assertTrue(blocks.isEmpty(), "补抓完整正文确认仅为本科优先后，不得拦截大专求职者: " + blocks);
    }

    @Test
    void sampleJdFetchReuseBranchPreservesDegreeAndScore() {
        ExploreSearchService service = new ExploreSearchService(null);
        ExploreJobItemDto alreadyFull = ExploreJobItemDto.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .jobKey("z-full-1")
                .localRowId(301L)
                .companyName("示例企业")
                .jobName("产品经理")
                .degree("本科")
                .jobDescription("岗位职责：负责核心产品需求梳理、方案设计与上线跟进；要求统招本科及以上学历，具备两年以上相关经验。")
                .hasFullJd(true)
                .localScore(82.5)
                .localGrade("A")
                .build();

        SampleJdFetchResponse resp = service.fetchSampleJds(SampleJdFetchRequest.builder()
                .maxSamples(2)
                .candidates(List.of(alreadyFull))
                .build());

        assertEquals(1, resp.getSuccessCount());
        assertEquals(1, resp.getResults().size());
        SampleJdFetchItemResult reused = resp.getResults().get(0);
        assertTrue(reused.isFetched());
        assertEquals("本科", reused.getDegree(), "已有完整 JD 复用分支必须保留原有效学历，不得返回 null 清空前端学历");
        assertEquals(82.5, reused.getLocalScore());
        assertEquals("A", reused.getLocalGrade());
    }

    @Test
    void aiInsightUsesHasFullJdFlagInsteadOfSixtyCharLengthThreshold() {
        ExploreAiAdvisorService advisor = new ExploreAiAdvisorService(null, null);
        advisor.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            String json = """
                    {
                      "headline": "短完整正文岗位深度拆解",
                      "marketVerdict": "共 3 条已确认完整短正文。",
                      "dailyWorkPlainText": "负责日常行政与文档支持。",
                      "coreRequirements": ["本科及以上"],
                      "bonusSkills": [],
                      "hiddenRisks": [],
                      "personalGapSummary": "满足基础门槛。",
                      "prepActionPlan": ["准备基础材料"],
                      "interviewTopics": ["沟通协作案例"],
                      "sampleDisclaimer": "基于 3 条完整 JD 样本。"
                    }
                    """;
            return new AiService.AiChatResult(json, "mock-model", "mock://api", 100, 100, 200, 30L);
        });

        List<ExploreJobItemDto> items = List.of(
                ExploreJobItemDto.builder()
                        .platform("zhilian").platformLabel("智联招聘").jobKey("z-short-1")
                        .companyName("甲公司").jobName("行政专员").degree("本科")
                        .jobDescription("要求本科及以上学历。").hasFullJd(true).build(),
                ExploreJobItemDto.builder()
                        .platform("zhilian").platformLabel("智联招聘").jobKey("z-short-2")
                        .companyName("乙公司").jobName("行政专员").degree("本科")
                        .jobDescription("负责档案整理，统招本科。").hasFullJd(true).build(),
                ExploreJobItemDto.builder()
                        .platform("zhilian").platformLabel("智联招聘").jobKey("z-short-3")
                        .companyName("丙公司").jobName("行政专员").degree("本科")
                        .jobDescription("协助人事行政，本科起。").hasFullJd(true).build(),
                ExploreJobItemDto.builder()
                        .platform("zhilian").platformLabel("智联招聘").jobKey("z-long-summary")
                        .companyName("丁公司").jobName("行政专员").degree("学历不限")
                        .jobDescription("这是一条超过六十个字但并未抓到完整详情页的列表截断摘要内容，用来验证摘要不会被 AI 服务误计入完整 JD 样本数量之中。")
                        .hasFullJd(false).build()
        );

        ExploreAiInsightResponse resp = advisor.analyzeSearchResults(ExploreAiInsightRequest.builder()
                .role("行政专员")
                .mode("DEEP_JD")
                .items(items)
                .build());

        assertEquals("DEEP_JD", resp.getMode(), "3 条已确认完整短正文不应被 60 字阈值降级为 OVERVIEW");
        assertEquals(3, resp.getJdSampleCount(), "仅计入 hasFullJd=true 的条目，长摘要不得混入完整 JD 样本数");
    }

    @Test
    void starredZhilianJobsExposeFallbackUrlAndSuppressLinkInvalidWhenObjectiveClosed(@org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("starred-link.db").toAbsolutePath().toString().replace('\\', '/'));
        new com.zeqi.application.scoring.service.ScoringSchemaInitializer(ds).ensureSchema();

        com.zeqi.application.scoring.platform.SqlPlatformTableHelper.upsertJobLinkInvalid(
                ds, "zhilian", 801L, "原平台链接返回 404");
        com.zeqi.application.scoring.platform.SqlPlatformTableHelper.upsertJobLinkInvalid(
                ds, "zhilian", 802L, "原平台链接返回 404");

        var starMapper = mock(com.zeqi.application.scoring.mapper.UserStarredJobMapper.class);
        var s1 = new com.zeqi.application.scoring.entity.UserStarredJobEntity();
        s1.setId(1L); s1.setPlatform("zhilian"); s1.setJobKey("CCL1416523550J40890683611"); s1.setSourceRowId(801L);
        s1.setCompanyName("甲公司"); s1.setJobName("运维A"); s1.setCreatedAt(LocalDateTime.now());
        var s2 = new com.zeqi.application.scoring.entity.UserStarredJobEntity();
        s2.setId(2L); s2.setPlatform("zhilian"); s2.setJobKey("CCL1416523550J40890683612"); s2.setSourceRowId(802L);
        s2.setCompanyName("乙公司"); s2.setJobName("运维B"); s2.setCreatedAt(LocalDateTime.now().minusMinutes(1));
        when(starMapper.selectList(any())).thenReturn(List.of(s1, s2));

        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.listAllJobs()).thenReturn(List.of(
                CanonicalJob.builder().platform("zhilian").id(801L).jobKey("CCL1416523550J40890683611")
                        .companyName("甲公司").jobName("运维A")
                        .jobUrl("https://www.zhaopin.com/jobdetail/CCL1416523550J40890683611.htm")
                        .observationStatus(BossService.OBS_ACTIVE).build(),
                CanonicalJob.builder().platform("zhilian").id(802L).jobKey("CCL1416523550J40890683612")
                        .companyName("乙公司").jobName("运维B")
                        .jobUrl("https://www.zhaopin.com/jobdetail/CCL1416523550J40890683612.htm")
                        .observationStatus(BossService.OBS_CLOSED_CONFIRMED).build()
        ));
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.find("zhilian")).thenReturn(java.util.Optional.of(zhilianAdapter));

        StarredJobService svc = new StarredJobService(starMapper);
        svc.setAdapterRegistryForTesting(registry);
        svc.setDataSourceForTesting(ds);

        List<StarredJobItemDto> items = svc.listStarredJobs("zhilian", null, null, "latest");
        assertEquals(2, items.size());
        StarredJobItemDto item801 = items.stream().filter(i -> Long.valueOf(801L).equals(i.getSourceRowId())).findFirst().orElseThrow();
        assertTrue(item801.isLinkInvalid());
        assertTrue(item801.isLinkFallback());
        assertEquals("https://i.zhaopin.com/schedule", item801.getFallbackExternalUrl());

        StarredJobItemDto item802 = items.stream().filter(i -> Long.valueOf(802L).equals(i.getSourceRowId())).findFirst().orElseThrow();
        assertFalse(item802.isLinkInvalid(), "客观已停招的关注岗应压制矛盾的 404 标记");
        assertTrue(item802.isLinkFallback(), "客观已停招的关注岗外链仍应回退到求职进展页");
        assertEquals("https://i.zhaopin.com/schedule", item802.getFallbackExternalUrl());
    }

    private static JobEvaluationEntity eval(String platform, String jobKey, Long trackId, String stage, double score, String grade) {
        JobEvaluationEntity e = new JobEvaluationEntity();
        e.setPlatform(platform);
        e.setJobKey(jobKey);
        e.setTrackId(trackId);
        e.setEvalStage(stage);
        e.setTotalScore(score);
        e.setGrade(grade);
        return e;
    }
}
