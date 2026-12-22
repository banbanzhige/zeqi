package com.zeqi.application.toolfacade;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.scoring.dto.ExploreSearchModels;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.M3DecisionModels;
import com.zeqi.application.scoring.dto.Phase3Models;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.CompanyResearchCacheEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.UserResumeEntity;
import com.zeqi.application.scoring.entity.UserStarredJobEntity;
import com.zeqi.application.scoring.mapper.CompanyResearchCacheMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.mapper.UserResumeMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.CompanyResearchService;
import com.zeqi.application.scoring.service.ExploreSearchService;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobIntelService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.scoring.service.ResumeDocumentExtractor;
import com.zeqi.application.scoring.service.ResumeParserService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.StarredJobService;
import com.zeqi.application.scoring.service.UserResumeService;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class ZeQiToolFacadeTest {

    private PlatformJobAdapter bossAdapter;
    private PlatformJobAdapter zhilianAdapter;
    private PlatformJobAdapterRegistry registry;
    private JobEvaluationMapper evaluationMapper;
    private JobChangeLogService changeLogService;
    private JobIntelService jobIntelService;
    private CompanyResearchService companyResearchService;
    private CompanyResearchCacheMapper companyResearchCacheMapper;
    private JobAnalysisQueueService analysisQueueService;
    private ExploreSearchService exploreSearchService;
    private UserResumeService userResumeService;
    private StarredJobService starredJobService;
    private JobTrackService jobTrackService;
    private PlatformCommSyncService commSyncService;
    private ZeQiToolFacade facade;

    private CanonicalJob bossJob;
    private CanonicalJob zhilianJob;

    @BeforeEach
    void setUp() {
        bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);

        bossJob = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(101L)
                .jobKey("boss-key-101")
                .companyName("星海科技")
                .jobName("Java 后端架构师")
                .salary("25-35K")
                .location("深圳")
                .businessDistrict("南山科技园")
                .jobDescription("负责高并发微服务架构与分布式存储。")
                .observationStatus("ACTIVE")
                .trackIdsJson("[1,2]")
                .lastSeenAt(LocalDateTime.now())
                .build();

        zhilianJob = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .id(101L) // 故意与 bossJob 同主键 ID，验证跨平台防撞车
                .jobKey("zl-key-101")
                .companyName("云帆数科")
                .jobName("高级后端研发")
                .salary("20-30K")
                .location("深圳")
                .observationStatus("ACTIVE")
                .lastSeenAt(LocalDateTime.now())
                .build();

        when(bossAdapter.listAllJobs()).thenReturn(List.of(bossJob));
        when(bossAdapter.getJobById(101L)).thenReturn(bossJob);
        when(bossAdapter.getJobByKey("boss-key-101")).thenReturn(bossJob);

        when(zhilianAdapter.listAllJobs()).thenReturn(List.of(zhilianJob));
        when(zhilianAdapter.getJobById(101L)).thenReturn(zhilianJob);
        when(zhilianAdapter.getJobByKey("zl-key-101")).thenReturn(zhilianJob);

        registry = new PlatformJobAdapterRegistry(List.of(bossAdapter, zhilianAdapter));
        evaluationMapper = mock(JobEvaluationMapper.class);
        changeLogService = mock(JobChangeLogService.class);
        jobIntelService = mock(JobIntelService.class);
        companyResearchService = mock(CompanyResearchService.class);
        companyResearchCacheMapper = mock(CompanyResearchCacheMapper.class);
        analysisQueueService = mock(JobAnalysisQueueService.class);
        exploreSearchService = mock(ExploreSearchService.class);
        userResumeService = mock(UserResumeService.class);
        starredJobService = mock(StarredJobService.class);
        jobTrackService = mock(JobTrackService.class);
        commSyncService = mock(PlatformCommSyncService.class);

        JobTrackEntity track1 = new JobTrackEntity();
        track1.setId(1L);
        track1.setName("Java后端");
        JobTrackEntity track2 = new JobTrackEntity();
        track2.setId(2L);
        track2.setName("架构师");
        when(jobTrackService.getTrackEntityById(1L)).thenReturn(track1);
        when(jobTrackService.getTrackEntityById(2L)).thenReturn(track2);
        when(jobTrackService.resolveTrackIdOrDefault(any())).thenAnswer(inv -> {
            Long req = inv.getArgument(0);
            return req != null && req > 0 ? req : 1L;
        });

        facade = new ZeQiToolFacade();
        facade.setAdapterRegistryForTesting(registry);
        facade.setEvaluationMapperForTesting(evaluationMapper);
        facade.setJobChangeLogServiceForTesting(changeLogService);
        facade.setJobIntelServiceForTesting(jobIntelService);
        facade.setCompanyResearchServiceForTesting(companyResearchService);
        facade.setCompanyResearchCacheMapperForTesting(companyResearchCacheMapper);
        facade.setAnalysisQueueServiceForTesting(analysisQueueService);
        facade.setExploreSearchServiceForTesting(exploreSearchService);
        facade.setUserResumeServiceForTesting(userResumeService);
        facade.setStarredJobServiceForTesting(starredJobService);
        facade.setJobTrackServiceForTesting(jobTrackService);
        facade.setCommSyncServiceForTesting(commSyncService);
    }

    @Test
    void jobRefParserResolvesCompositeRefRejectsNumericCollisionAndNeverFallsBackToMismatchedId() {
        JobRefParser.ResolvedJob resolved = JobRefParser.resolve(registry, "boss:boss-key-101", null, null, null);
        assertThat(resolved.platform()).isEqualTo("boss");
        assertThat(resolved.jobRef()).isEqualTo("boss:boss-key-101");
        assertThat(resolved.job().getCompanyName()).isEqualTo("星海科技");

        // 仅传跨平台撞车的纯数字 job_id 拒绝
        assertThatThrownBy(() -> JobRefParser.resolve(registry, null, null, 101L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("在多个平台均存在");

        // P1-4：失效的 job_ref + 另一个有效 job_id 必须直接报错，严禁静默落到另一个岗位
        assertThatThrownBy(() -> JobRefParser.resolve(registry, "boss:missing-key-999", null, 101L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未在平台");

        // 多标识冲突：有效 job_ref + 不同 job_id / platform 必须报错
        assertThatThrownBy(() -> JobRefParser.resolve(registry, "boss:boss-key-101", null, 999L, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("冲突");
        assertThatThrownBy(() -> JobRefParser.resolve(registry, "boss:boss-key-101", "zhilian", null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("不一致");

        // 复检 P1-3：纯数字业务键（如 zhilian:101）找不到业务键时严禁回退查本地行 ID=101
        assertThatThrownBy(() -> JobRefParser.resolve(registry, "zhilian:101", null, null, null))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未在平台");
        assertThatThrownBy(() -> JobRefParser.resolve(registry, null, "zhilian", null, "101"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("未在平台");

        // 明确行 ID 语法（platform:id:<id> / platform#<id> / platform + job_id）应正常命中
        JobRefParser.ResolvedJob byExplicitRowRef = JobRefParser.resolve(registry, "zhilian:id:101", null, null, null);
        assertThat(byExplicitRowRef.platform()).isEqualTo("zhilian");
        assertThat(byExplicitRowRef.job().getJobKey()).isEqualTo("zl-key-101");
        JobRefParser.ResolvedJob byHashRowRef = JobRefParser.resolve(registry, "zhilian#101", null, null, null);
        assertThat(byHashRowRef.job().getJobKey()).isEqualTo("zl-key-101");
        JobRefParser.ResolvedJob byPlatformAndId = JobRefParser.resolve(registry, null, "zhilian", 101L, null);
        assertThat(byPlatformAndId.job().getJobKey()).isEqualTo("zl-key-101");
    }

    @Test
    void getResumeAndListTracksUseAnonymousTitleAndSanitizeAllFieldsIncludingRoleTags() {
        when(userResumeService.getCurrentProfileActiveResumeId()).thenReturn(9L);

        ResumeModels.ResumeSummaryDto summary = ResumeModels.ResumeSummaryDto.builder()
                .id(9L)
                .title("张三_求职简历")
                .fileName("张三_13812345678_简历.pdf")
                .resumeKind("MASTER")
                .roleTags(List.of("role@example.org", "Java后端"))
                .build();
        ResumeModels.ParsedResumeProjectDto proj = ResumeModels.ParsedResumeProjectDto.builder()
                .name("分布式订单系统")
                .role("技术负责人")
                .highlights(List.of("联系人邮箱 zhangsan@example.com，微信 wxid_secret888"))
                .build();
        ResumeModels.ParsedResumeDraftDto draft = ResumeModels.ParsedResumeDraftDto.builder()
                .coreSkills(List.of("Java", "Spring Boot"))
                .summaryText("手机号 13812345678，身份证 110101199501011234")
                .projects(List.of(proj))
                .build();

        String rawText = "张三\n手机：13812345678\n邮箱：zhangsan@example.com\n身份证：110101199501011234\n微信：wxid_secret888\n熟悉 Spring Boot 与 SQLite。";
        when(userResumeService.getResumeDetail(9L)).thenReturn(new UserResumeService.ResumeDetailResult(
                summary, draft, rawText, "联系 13812345678", ResumeModels.SanitizeSummaryDto.empty(), List.of(), null
        ));

        Map<String, Object> result = facade.getResume(null);
        String json = ZeQiToolModels.serializeWithBudget(result).text();

        // P1-2：简历标题使用匿名标识，roleTags 与全部正文均经过脱敏
        assertThat(result.get("hardSanitized")).isEqualTo(true);
        assertThat(result.get("title")).isEqualTo("母版简历 #9");
        assertThat(json)
                .doesNotContain("张三_求职简历")
                .doesNotContain("role@example.org")
                .doesNotContain("13812345678")
                .doesNotContain("zhangsan@example.com")
                .doesNotContain("110101199501011234")
                .doesNotContain("wxid_secret888")
                .doesNotContain("张三_13812345678_简历.pdf")
                .contains("Spring Boot");

        // listTracks 同样不得泄露文件名派生的 resumeTitle
        when(jobTrackService.listTracks(null)).thenReturn(List.of(
                JobTrackModels.JobTrackDto.builder()
                        .id(1L).name("Java后端").enabled(true).resumeId(9L).resumeTitle("张三_求职简历").build()
        ));
        String tracksJson = ZeQiToolModels.serializeWithBudget(facade.listTracks(false)).text();
        assertThat(tracksJson).doesNotContain("张三_求职简历").contains("母版简历 #9");
    }

    @Test
    @SuppressWarnings("unchecked")
    void listJobsHandlesNullCoverageRatioPipeStarKeyAndStrictTrackIsolation() throws Exception {
        // 方向 1 为 S 级 97 分 AI 报告；方向 2 为 D 级 48 分规则报告且 coverageRatio 为 null
        JobEvaluationEntity track1Ai = new JobEvaluationEntity();
        track1Ai.setPlatform("boss");
        track1Ai.setJobKey("boss-key-101");
        track1Ai.setTrackId(1L);
        track1Ai.setEvalStage(ScoringModels.STAGE_AI_DEEP);
        track1Ai.setTotalScore(97.0);
        track1Ai.setGrade("S");
        track1Ai.setCoverageRatio(1.0);
        track1Ai.setTailoredGreeting("方向1专属开场白");

        JobEvaluationEntity track2Pre = new JobEvaluationEntity();
        track2Pre.setPlatform("boss");
        track2Pre.setJobKey("boss-key-101");
        track2Pre.setTrackId(2L);
        track2Pre.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        track2Pre.setTotalScore(48.0);
        track2Pre.setGrade("D");
        track2Pre.setCoverageRatio(null); // P2-7：空 coverage_ratio 不得触发拆箱 NPE

        when(evaluationMapper.selectList(any())).thenReturn(List.of(track1Ai, track2Pre));

        // P2-1：真实 StarredJobService 使用 platform|jobKey 竖线格式
        UserStarredJobEntity star = new UserStarredJobEntity();
        star.setPlatform("boss");
        star.setJobKey("boss-key-101");
        when(starredJobService.loadAllStarredByCompositeKey()).thenReturn(
                Map.of(StarredJobService.compositeKey("boss", "boss-key-101"), star));

        // P1-3：指定 track_id=2 + min_grade=A 绝不能串用方向 1 的 97 分 S 级
        Map<String, Object> highOnly = facade.listJobs(2L, "boss", "A", "ACTIVE", null, null, "score", 20, 0);
        assertThat((List<?>) highOnly.get("items")).isEmpty();

        // P2-1 + P2-7：按 STARRED 查询方向 2 应正常返回（无 NPE），显示 D 级 48 分与 starred=true
        Map<String, Object> starredList = facade.listJobs(2L, "boss", null, "STARRED", null, null, "score", 20, 0);
        List<Map<String, Object>> items = (List<Map<String, Object>>) starredList.get("items");
        assertThat(items).hasSize(1);
        assertThat(items.get(0).get("starred")).isEqualTo(true);
        assertThat(items.get(0).get("grade")).isEqualTo("D");
        assertThat(items.get(0).get("totalScore")).isEqualTo(48.0);
        assertThat(items.get(0).get("coverageRatio")).isEqualTo(0.0);
        assertThat(items.get(0)).doesNotContainKey("jobDescription");

        // P1-3：详情页指定 track_id=2 绝不混入方向 1 的 AI 报告或专属开场白
        when(changeLogService.loadChangesForJob("boss", "boss-key-101", 20)).thenReturn(List.of());
        when(jobIntelService.listIntelLogs("boss", "boss-key-101")).thenReturn(List.of());
        Map<String, Object> detail = facade.getJobDetail("boss:boss-key-101", null, null, null, 2L,
                ToolExecutionContext.mcpReadOnly(true));
        assertThat(detail).doesNotContainKey("aiDeepEvaluation");
        assertThat(detail.get("starred")).isEqualTo(true);
        assertThat(ZeQiToolModels.serializeWithBudget(detail).text()).doesNotContain("方向1专属开场白");
    }

    @Test
    void getJobDetailSanitizesNestedStructuredFactsMergedFactsAndCompanySnapshotNotes() throws Exception {
        when(evaluationMapper.selectList(any())).thenReturn(List.of());
        when(changeLogService.loadChangesForJob("boss", "boss-key-101", 20)).thenReturn(List.of(
                ScoringModels.JobChangeItemDto.builder()
                        .changeType(JobChangeLogService.TYPE_SALARY_UP)
                        .summary("薪资上调 22-30K -> 25-35K")
                        .build()
        ));
        M3DecisionModels.StructuredIntelFactsDto facts = M3DecisionModels.StructuredIntelFactsDto.builder()
                .monthlySalaryK(32.0)
                .reportTo("总监电话 13900001111")
                .otherTerms("HR 联系邮箱 hr.secret@corp.example，双休不打卡")
                .build();
        when(jobIntelService.listIntelLogs("boss", "boss-key-101")).thenReturn(List.of(
                M3DecisionModels.JobIntelLogDto.builder()
                        .id(1L)
                        .sourceType("HR_CHAT")
                        .title("HR 聊薪资")
                        .content("HR 微信 vx: hr_contact99，双休不打卡")
                        .structuredFacts(facts)
                        .build()
        ));
        CompanyResearchCacheEntity cache = new CompanyResearchCacheEntity();
        cache.setCompanyName("星海科技");
        cache.setUserNotes("外层备注 boss@corp.example");
        Phase3Models.CompanySnapshotDto snap = Phase3Models.CompanySnapshotDto.builder()
                .companyName("星海科技")
                .businessSummary("主营云原生")
                .userNotes("嵌套快照邮箱 nested.secret@corp.example 手机 13811112222")
                .build();
        cache.setSnapshotJson(ZeQiToolModels.JSON.writeValueAsString(snap));
        when(companyResearchCacheMapper.selectList(any())).thenReturn(List.of(cache));
        when(starredJobService.loadAllStarredByCompositeKey()).thenReturn(Map.of());

        // P1-1：开启脱敏后，嵌套 structuredFacts / mergedStructuredFacts / snapshot.userNotes 的联系方式全部遮蔽
        Map<String, Object> sanitized = facade.getJobDetail(
                "boss:boss-key-101", null, null, null, 1L, ToolExecutionContext.mcpReadOnly(true));
        String sanitizedJson = ZeQiToolModels.serializeWithBudget(sanitized).text();
        assertThat(sanitizedJson)
                .contains("SALARY_UP")
                .doesNotContain("hr_contact99")
                .doesNotContain("13900001111")
                .doesNotContain("hr.secret@corp.example")
                .doesNotContain("boss@corp.example")
                .doesNotContain("nested.secret@corp.example")
                .doesNotContain("13811112222");

        Map<String, Object> rawNotes = facade.getJobDetail(
                "boss:boss-key-101", null, null, null, 1L, ToolExecutionContext.mcpReadOnly(false));
        assertThat(ZeQiToolModels.serializeWithBudget(rawNotes).text())
                .contains("hr_contact99")
                .contains("nested.secret@corp.example");
    }

    @Test
    @SuppressWarnings("unchecked")
    void getDailyStatusCapturesFollowupDueSilentThreadsAndExcludesClosedDismissedRejected() {
        DateTimeFormatter fmt = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
        String fiveDaysAgo = LocalDateTime.now().minusDays(5).format(fmt);
        String oneHourAgo = LocalDateTime.now().minusHours(1).format(fmt);

        // P2-2：沉默 5 天已被业务层标为 FOLLOWUP_DUE
        M3DecisionModels.PlatformCommSnapshotDto silentDue = M3DecisionModels.PlatformCommSnapshotDto.builder()
                .platform("boss").companyName("甲公司").jobName("后端").claimStatus(PlatformCommSyncService.CLAIM_CLAIMED)
                .commStatus(PlatformCommSyncService.COMM_REPLIED)
                .followupState(PlatformCommSyncService.FOLLOWUP_FOLLOWUP_DUE)
                .unreadCount(0).lastActivityAt(fiveDaysAgo).build();

        // P2-3：已收尾（REJECTED + DONE + DISMISSED）即使带未读数也绝不重进待回复
        M3DecisionModels.PlatformCommSnapshotDto closedNoise = M3DecisionModels.PlatformCommSnapshotDto.builder()
                .platform("boss").companyName("乙公司").jobName("淘汰岗").claimStatus(PlatformCommSyncService.CLAIM_DISMISSED)
                .commStatus(PlatformCommSyncService.COMM_REJECTED)
                .followupState(PlatformCommSyncService.FOLLOWUP_DONE)
                .unreadCount(3).lastActivityAt(oneHourAgo).build();

        // 正常待我回复
        M3DecisionModels.PlatformCommSnapshotDto activeReply = M3DecisionModels.PlatformCommSnapshotDto.builder()
                .platform("boss").companyName("丙公司").jobName("架构师").claimStatus(PlatformCommSyncService.CLAIM_PENDING)
                .commStatus(PlatformCommSyncService.COMM_REPLIED)
                .followupState(PlatformCommSyncService.FOLLOWUP_AWAITING_YOU)
                .unreadCount(1).lastActivityAt(oneHourAgo).build();

        when(commSyncService.getBadgeSummary()).thenReturn(M3DecisionModels.OffersBadgeSummaryDto.builder().build());
        when(commSyncService.loadSnapshotFeed(null, "ALL")).thenReturn(
                new PlatformCommSyncService.SnapshotFeedResult(List.of(silentDue, closedNoise, activeReply), Map.of(), Map.of()));

        Map<String, Object> daily = facade.getDailyStatus(3, 15, ToolExecutionContext.mcpReadOnly(true));
        List<Map<String, Object>> awaiting = (List<Map<String, Object>>) daily.get("awaitingReply");
        List<Map<String, Object>> silent = (List<Map<String, Object>>) daily.get("silentThreads");

        assertThat(awaiting).extracting(m -> m.get("company")).containsExactly("丙公司");
        assertThat(silent).extracting(m -> m.get("company")).containsExactly("甲公司");
    }

    @Test
    void exploreJobsRespectsWriteGateAutoSelectsReadyPlatformsAndNeverWastesCooldownWhenNoneReady() {
        assertThatThrownBy(() -> facade.exploreJobs("深圳", "Java", null, List.of("boss"), true, null,
                ToolExecutionContext.mcpReadOnly(true)))
                .isInstanceOf(ToolExecutionContext.ToolPermissionDeniedException.class);

        AtomicInteger cooldownConsumed = new AtomicInteger(0);
        facade.setLiveExploreRateLimiter(cooldownConsumed::incrementAndGet);

        // P2-5 场景 1：live=true 且省略 platforms，但无就绪平台 -> 不扣冷却，liveSearch=false
        when(exploreSearchService.listPlatformReadiness()).thenReturn(List.of(
                ExploreSearchModels.PlatformReadinessDto.builder()
                        .platform("boss").supportsLiveSearch(true).readyForLiveSearch(false).build()
        ));
        when(exploreSearchService.search(any())).thenReturn(ExploreSearchModels.TargetedSearchResponse.builder()
                .searchQueryText("Java")
                .platformStatuses(List.of(ExploreSearchModels.PlatformSearchStatusDto.builder()
                        .platform("boss").status(ExploreSearchModels.STATUS_LOCAL_ONLY).build()))
                .items(List.of())
                .build());

        Map<String, Object> skippedResp = facade.exploreJobs("深圳", "Java", null, null, true, null,
                ToolExecutionContext.mcpReadWrite(true));
        assertThat(cooldownConsumed.get()).isZero();
        assertThat(skippedResp.get("liveSearch")).isEqualTo(false);
        assertThat(skippedResp.get("liveSearchExecuted")).isEqualTo(false);
        assertThat(skippedResp.get("liveSearchSkippedReason")).isNotNull();

        // P2-5 场景 2：有就绪平台时自动补齐 platforms，消耗冷却，且 maxPerPlatform 恒为 null
        when(exploreSearchService.listPlatformReadiness()).thenReturn(List.of(
                ExploreSearchModels.PlatformReadinessDto.builder()
                        .platform("boss").supportsLiveSearch(true).readyForLiveSearch(true).build()
        ));
        when(exploreSearchService.search(any())).thenReturn(ExploreSearchModels.TargetedSearchResponse.builder()
                .searchQueryText("Java")
                .platformStatuses(List.of(ExploreSearchModels.PlatformSearchStatusDto.builder()
                        .platform("boss").status(ExploreSearchModels.STATUS_SUCCESS).liveHitCount(10).build()))
                .items(List.of())
                .build());

        Map<String, Object> liveResp = facade.exploreJobs("深圳", "Java", null, null, true, null,
                ToolExecutionContext.mcpReadWrite(true));
        assertThat(cooldownConsumed.get()).isEqualTo(1);
        assertThat(liveResp.get("liveSearch")).isEqualTo(true);
        assertThat(liveResp.get("liveSearchExecuted")).isEqualTo(true);

        ArgumentCaptor<ExploreSearchModels.TargetedSearchRequest> captor =
                ArgumentCaptor.forClass(ExploreSearchModels.TargetedSearchRequest.class);
        verify(exploreSearchService, times(2)).search(captor.capture());
        ExploreSearchModels.TargetedSearchRequest secondReq = captor.getAllValues().get(1);
        assertThat(secondReq.isLiveSearch()).isTrue();
        assertThat(secondReq.getPlatforms()).containsExactly("boss");
        assertThat(secondReq.getMaxPerPlatform()).isNull();
    }

    @Test
    void saveJobIntelTagsMcpAndGracefullySkipsReevalInZeroKeyMode() {
        when(jobIntelService.addIntelLog(eq("boss"), eq(101L), any())).thenReturn(
                M3DecisionModels.JobIntelLogDto.builder().id(55L).title("[MCP] 背调结论").build()
        );
        when(analysisQueueService.enqueueJobs(eq("boss"), eq(List.of(101L)), eq(false), anyLong()))
                .thenThrow(new IllegalStateException("AI 模型尚未配置"));

        Map<String, Object> res = facade.saveJobIntel(
                "boss:boss-key-101", null, null, null,
                "USER_INVESTIGATION", "背调结论", "团队资金充足，双休 965",
                M3DecisionModels.StructuredIntelFactsDto.builder().monthlySalaryK(30.0).workSchedule("双休").build(),
                "口碑良好", true, 1L, ToolExecutionContext.mcpReadWrite(true)
        );

        assertThat(res.get("saved")).isEqualTo(true);
        assertThat(res.get("title")).isEqualTo("[MCP] 背调结论");
        assertThat(res.get("companyNoteSaved")).isEqualTo(true);
        assertThat(res.get("reevalQueued")).isEqualTo(false);
        assertThat(res.get("reevalReason")).isEqualTo("NO_LOCAL_AI_KEY");
        verify(companyResearchService).saveUserNotes("星海科技", null, "深圳", "口碑良好");
    }

    @Test
    void saveResumeAdviceIncrementallyMergesExistingSuggestionAndStoresGreetingInSummaryText() throws Exception {
        when(userResumeService.getCurrentProfileActiveResumeId()).thenReturn(9L);
        ResumeModels.ResumeSummaryDto master = ResumeModels.ResumeSummaryDto.builder()
                .id(9L).title("Java 母版").resumeKind("MASTER").build();
        when(userResumeService.getResumeDetail(9L)).thenReturn(new UserResumeService.ResumeDetailResult(
                master, null, "sanitized", "", ResumeModels.SanitizeSummaryDto.empty(), List.of(), null
        ));

        // P1-5：模拟同岗同方向已有一份完整定制优化成果
        UserResumeEntity existingEntity = new UserResumeEntity();
        existingEntity.setId(88L);
        existingEntity.setResumeKind(ResumeModels.KIND_TAILORED);
        existingEntity.setTitle("星海科技 · Java 后端架构师");
        when(userResumeService.findTailoredResumeForJob("boss", 101L, 1L)).thenReturn(existingEntity);

        ResumeModels.ResumeTailorWorkbenchDto existingReport = ResumeModels.ResumeTailorWorkbenchDto.builder()
                .targetPositioning("既有定位")
                .tailoredSummary("既有个人优势")
                .tailoredGreeting("旧开场白")
                .tailoredMarkdown("# 既有定制简历全文")
                .rewriteSuggestions(List.of(Phase3Models.ResumeRewriteItemDto.builder()
                        .section("核心项目").suggestedRewrite("既有改写1").build()))
                .keywordAlignments(List.of(Phase3Models.ResumeKeywordAlignmentDto.builder()
                        .keyword("高并发").status("MATCHED").build()))
                .build();
        when(userResumeService.getResumeDetail(88L)).thenReturn(new UserResumeService.ResumeDetailResult(
                ResumeModels.ResumeSummaryDto.builder().id(88L).resumeKind(ResumeModels.KIND_TAILORED).build(),
                null, "# 既有定制简历全文", "旧开场白", ResumeModels.SanitizeSummaryDto.empty(), List.of(), existingReport
        ));

        ResumeModels.ResumeSummaryDto savedTailor = ResumeModels.ResumeSummaryDto.builder()
                .id(88L).title("星海科技 · Java 后端架构师").resumeKind(ResumeModels.KIND_TAILORED).build();
        when(userResumeService.saveJobSuggestion(eq(9L), any())).thenReturn(new UserResumeService.ResumeDetailResult(
                savedTailor, null, "", "", ResumeModels.SanitizeSummaryDto.empty(), List.of(), null
        ));

        // 本次局部回写：只更新 tailoredSummary 和 tailoredGreeting，不传 rewrites / alignments / markdown
        Map<String, Object> res = facade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, null,
                null, "新版个人优势摘要",
                null, null, null, null,
                "您好，看到贵司架构师岗位非常契合...", null,
                ToolExecutionContext.mcpReadWrite(true)
        );

        assertThat(res.get("saved")).isEqualTo(true);
        assertThat(res.get("mergedWithExisting")).isEqualTo(true);
        assertThat(res.get("masterUntouched")).isEqualTo(true);
        assertThat(res.get("rewriteCount")).isEqualTo(1);
        assertThat(res.get("keywordAlignmentCount")).isEqualTo(1);

        ArgumentCaptor<ResumeModels.SaveTailoredResumeRequest> reqCaptor =
                ArgumentCaptor.forClass(ResumeModels.SaveTailoredResumeRequest.class);
        verify(userResumeService).saveJobSuggestion(eq(9L), reqCaptor.capture());
        ResumeModels.SaveTailoredResumeRequest savedReq = reqCaptor.getValue();

        // P1-5：既有改写清单、关键词矩阵、定位和定制全文均完整保留
        assertThat(savedReq.getOverwriteResumeId()).isEqualTo(88L);
        assertThat(savedReq.getTailoredMarkdown()).isEqualTo("# 既有定制简历全文");
        assertThat(savedReq.getTailorReport().getTargetPositioning()).isEqualTo("既有定位");
        assertThat(savedReq.getTailorReport().getRewriteSuggestions()).hasSize(1);
        assertThat(savedReq.getTailorReport().getKeywordAlignments()).hasSize(1);
        // P2-4：summaryText 优先保存专属开场白（与 ResumeTailorService.java:551 一致）
        assertThat(savedReq.getSummaryText()).isEqualTo("您好，看到贵司架构师岗位非常契合...");
        assertThat(savedReq.getTailorReport().getTailoredSummary()).isEqualTo("新版个人优势摘要");
        assertThat(savedReq.isAutoRenderImage()).isFalse();
    }

    @Test
    void responseBudgetStrictlyEnforces32KbCeilingEvenUnderHeavyJsonEscaping() throws Exception {
        // P2-6：模拟 50 条含大量引号与换行的岗位对象，验证再次 JSON 转义后仍严格 <= 32,768 字节且是合法 JSON
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 0; i < 50; i++) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("jobRef", "boss:key-" + i);
            item.put("title", "资深 \"Java\" 架构师\n第 " + i + " 岗");
            item.put("company", "星海\\云帆\"科技\"有限公司 " + i);
            item.put("summary", "负责\"高并发\"架构设计\\n与分布式治理；".repeat(25));
            rows.add(item);
        }
        ZeQiToolModels.ToolCallOutcome outcome = ZeQiToolModels.serializeWithBudget(Map.of("items", rows));

        assertThat(outcome.truncated()).isTrue();
        int finalBytes = outcome.text().getBytes(StandardCharsets.UTF_8).length;
        assertThat(finalBytes).isLessThanOrEqualTo(ZeQiToolModels.MAX_TOOL_TEXT_BYTES);
        assertThat(ZeQiToolModels.JSON.readTree(outcome.text()).path("truncated").asBoolean()).isTrue();
    }

    @Test
    void rejectsNonExistentExplicitTrackIdAcrossReadAndWriteTools() {
        // 复检 P1-4：显式指定不存在的 track_id=991 时，所有工具均直接报错，绝不静默回退默认母版或默认方向
        assertThatThrownBy(() -> facade.getResume(991L))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("track_id=991");
        assertThatThrownBy(() -> facade.listJobs(991L, "boss", null, "ACTIVE", null, null, "score", 20, 0))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("track_id=991");
        assertThatThrownBy(() -> facade.getJobDetail("boss:boss-key-101", null, null, null, 991L,
                ToolExecutionContext.mcpReadOnly(true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("track_id=991");
        assertThatThrownBy(() -> facade.exploreJobs("深圳", "Java", null, null, false, 991L,
                ToolExecutionContext.mcpReadWrite(true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("track_id=991");
        assertThatThrownBy(() -> facade.saveJobIntel("boss:boss-key-101", null, null, null,
                "USER_NOTE", "标题", "内容", null, null, false, 991L,
                ToolExecutionContext.mcpReadWrite(true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("track_id=991");
        assertThatThrownBy(() -> facade.saveResumeAdvice("boss:boss-key-101", null, null, null, 991L, null,
                "定位", null, null, null, null, null, null, null,
                ToolExecutionContext.mcpReadWrite(true)))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("track_id=991");
    }

    @Test
    @SuppressWarnings("unchecked")
    void exploreJobsChecksReadinessForExplicitPlatformsAndClassifiesOutcomesAccurately() {
        AtomicInteger cooldownConsumed = new AtomicInteger(0);
        facade.setLiveExploreRateLimiter(cooldownConsumed::incrementAndGet);

        // 复检 P2-1 场景 1：显式指定未登录平台 -> 不扣冷却、不发实网搜索、liveSearchExecuted=false
        when(exploreSearchService.listPlatformReadiness()).thenReturn(List.of(
                ExploreSearchModels.PlatformReadinessDto.builder()
                        .platform("boss").supportsLiveSearch(true).requiresLogin(true)
                        .loggedIn(false).readyForLiveSearch(false).build()
        ));
        when(exploreSearchService.search(any())).thenReturn(ExploreSearchModels.TargetedSearchResponse.builder()
                .searchQueryText("Java")
                .platformStatuses(List.of(ExploreSearchModels.PlatformSearchStatusDto.builder()
                        .platform("boss").status(ExploreSearchModels.STATUS_LOCAL_ONLY).build()))
                .items(List.of())
                .build());

        Map<String, Object> notLoggedInResp = facade.exploreJobs("深圳", "Java", null, List.of("boss"), true, null,
                ToolExecutionContext.mcpReadWrite(true));
        assertThat(cooldownConsumed.get()).isZero();
        assertThat(notLoggedInResp.get("liveSearch")).isEqualTo(false);
        assertThat(notLoggedInResp.get("liveSearchExecuted")).isEqualTo(false);
        Map<String, Object> outcome1 = (Map<String, Object>) notLoggedInResp.get("liveOutcome");
        assertThat((List<String>) outcome1.get("notLoggedIn")).containsExactly("boss");
        assertThat((List<String>) outcome1.get("executed")).isEmpty();

        // 复检 P2-1 场景 2：显式指定风控冷却中平台 -> 不扣冷却、liveSearchExecuted=false、归入 riskCooldown
        when(exploreSearchService.listPlatformReadiness()).thenReturn(List.of(
                ExploreSearchModels.PlatformReadinessDto.builder()
                        .platform("boss").supportsLiveSearch(true).requiresLogin(true)
                        .loggedIn(true).riskCooldown(true).readyForLiveSearch(false).build()
        ));
        Map<String, Object> cooldownResp = facade.exploreJobs("深圳", "Java", null, List.of("boss"), true, null,
                ToolExecutionContext.mcpReadWrite(true));
        assertThat(cooldownConsumed.get()).isZero();
        assertThat(cooldownResp.get("liveSearch")).isEqualTo(false);
        assertThat(cooldownResp.get("liveSearchExecuted")).isEqualTo(false);
        Map<String, Object> outcome2 = (Map<String, Object>) cooldownResp.get("liveOutcome");
        assertThat((List<String>) outcome2.get("riskCooldown")).containsExactly("boss");

        // 复检 P2-1 场景 3：同时指定未登录 boss + 就绪 zhilian -> 仅对 zhilian 发起实网搜索
        when(exploreSearchService.listPlatformReadiness()).thenReturn(List.of(
                ExploreSearchModels.PlatformReadinessDto.builder()
                        .platform("boss").supportsLiveSearch(true).requiresLogin(true)
                        .loggedIn(false).readyForLiveSearch(false).build(),
                ExploreSearchModels.PlatformReadinessDto.builder()
                        .platform("zhilian").supportsLiveSearch(true).requiresLogin(true)
                        .loggedIn(true).readyForLiveSearch(true).build()
        ));
        when(exploreSearchService.search(any())).thenReturn(ExploreSearchModels.TargetedSearchResponse.builder()
                .searchQueryText("Java")
                .platformStatuses(List.of(
                        ExploreSearchModels.PlatformSearchStatusDto.builder()
                                .platform("boss").status(ExploreSearchModels.STATUS_LOCAL_ONLY).build(),
                        ExploreSearchModels.PlatformSearchStatusDto.builder()
                                .platform("zhilian").status(ExploreSearchModels.STATUS_SUCCESS).liveHitCount(5).build()
                ))
                .items(List.of())
                .build());

        Map<String, Object> partialResp = facade.exploreJobs("深圳", "Java", null, List.of("boss", "zhilian"), true, null,
                ToolExecutionContext.mcpReadWrite(true));
        assertThat(cooldownConsumed.get()).isEqualTo(1);
        assertThat(partialResp.get("liveSearch")).isEqualTo(true);
        assertThat(partialResp.get("liveSearchExecuted")).isEqualTo(true);
        Map<String, Object> outcome3 = (Map<String, Object>) partialResp.get("liveOutcome");
        assertThat((List<String>) outcome3.get("executed")).containsExactly("zhilian");
        assertThat((List<String>) outcome3.get("notLoggedIn")).containsExactly("boss");

        // 复检 P2-1 场景 4：就绪态通过但实际搜索期返回未登录 / 失败 -> liveSearchExecuted=false
        when(exploreSearchService.listPlatformReadiness()).thenReturn(List.of(
                ExploreSearchModels.PlatformReadinessDto.builder()
                        .platform("boss").supportsLiveSearch(true).requiresLogin(true)
                        .loggedIn(true).readyForLiveSearch(true).build()
        ));
        when(exploreSearchService.search(any())).thenReturn(ExploreSearchModels.TargetedSearchResponse.builder()
                .searchQueryText("Java")
                .platformStatuses(List.of(ExploreSearchModels.PlatformSearchStatusDto.builder()
                        .platform("boss").status(ExploreSearchModels.STATUS_NOT_LOGGED_IN).build()))
                .items(List.of())
                .build());
        Map<String, Object> runtimeNotLoggedResp = facade.exploreJobs("深圳", "Java", null, List.of("boss"), true, null,
                ToolExecutionContext.mcpReadWrite(true));
        assertThat(runtimeNotLoggedResp.get("liveSearch")).isEqualTo(false);
        assertThat(runtimeNotLoggedResp.get("liveSearchExecuted")).isEqualTo(false);
        Map<String, Object> outcome4 = (Map<String, Object>) runtimeNotLoggedResp.get("liveOutcome");
        assertThat((List<String>) outcome4.get("executed")).isEmpty();
        assertThat((List<String>) outcome4.get("notLoggedIn")).containsExactly("boss");

        ArgumentCaptor<ExploreSearchModels.TargetedSearchRequest> captor =
                ArgumentCaptor.forClass(ExploreSearchModels.TargetedSearchRequest.class);
        verify(exploreSearchService, times(4)).search(captor.capture());
        assertThat(captor.getAllValues().get(0).isLiveSearch()).isFalse();
        assertThat(captor.getAllValues().get(0).getPlatforms()).isEmpty();
        assertThat(captor.getAllValues().get(2).isLiveSearch()).isTrue();
        assertThat(captor.getAllValues().get(2).getPlatforms()).containsExactly("zhilian");
    }

    @Test
    void saveResumeAdviceFailsClosedWhenReadingExistingTailoredRecordThrows() throws Exception {
        // 复检 P1-2：读取已有定制档案详情失败时必须直接终止写入，绝不吞错覆盖既有成果
        UserResumeEntity existingEntity = new UserResumeEntity();
        existingEntity.setId(88L);
        existingEntity.setResumeKind(ResumeModels.KIND_TAILORED);
        existingEntity.setParentResumeId(9L);
        when(userResumeService.findTailoredResumeForJob("boss", 101L, 1L)).thenReturn(existingEntity);
        when(userResumeService.getResumeDetail(88L)).thenThrow(new RuntimeException("模拟数据库读取异常"));

        assertThatThrownBy(() -> facade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, null,
                null, null, null, null, null, null,
                "只更新开场白", null, ToolExecutionContext.mcpReadWrite(true)
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已终止局部回写");

        verify(userResumeService, never()).saveJobSuggestion(any(), any());
    }

    @Test
    void realSqliteResumeServiceStripsAutoTitleReadsLatestEditsAndPreservesManualEditsAndParent(@TempDir Path tempDir) throws Exception {
        // 真实 SQLite + UserResumeService 端到端回归：同步验证复检 P1-1 与 P1-2 真实落盘结果
        Path dbFile = tempDir.resolve("mcp_resume_regression.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));

        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("data").toString());
        UserResumeService realResumeService = new UserResumeService(
                resumeMapper, profileMapper, new ResumeDocumentExtractor(), new ResumeParserService(null, null), runtimeProps
        );
        ReflectionTestUtils.setField(realResumeService, "transactionManager", new DataSourceTransactionManager(ds));

        ZeQiToolFacade realFacade = new ZeQiToolFacade();
        realFacade.setAdapterRegistryForTesting(registry);
        realFacade.setUserResumeServiceForTesting(realResumeService);
        realFacade.setJobTrackServiceForTesting(jobTrackService);

        // 1. 复检 P1-1：新建名为「张三_求职简历」的空白母版，首行 # 张三_求职简历 必须被剥离，不泄露姓名
        UserResumeService.ResumeDetailResult master1 = realResumeService.createBlankResume(
                ResumeModels.CreateBlankResumeRequest.builder().title("张三_求职简历").build());
        Long master1Id = master1.resume().getId();

        Map<String, Object> resumeOut1 = realFacade.getResume(null);
        String resumeJson1 = ZeQiToolModels.serializeWithBudget(resumeOut1).text();
        assertThat(resumeOut1.get("hardSanitized")).isEqualTo(true);
        assertThat(resumeOut1.get("title")).isEqualTo("母版简历 #" + master1Id);
        assertThat(resumeJson1).doesNotContain("张三_求职简历").doesNotContain("张三");

        // 2. 复检 P1-1：用户手动编辑正文后，getResume 必须返回最新编辑的 structuredMarkdown（不再读旧 sanitizedText）
        realResumeService.updateResumeContent(master1Id, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown("# 张三_求职简历\n\n## 核心技能\n- Java 21、Rust 存储引擎、2026最新项目成果\n\n## 联系方式\n手机：13800138000")
                .build());
        Map<String, Object> resumeOut2 = realFacade.getResume(null);
        String resumeJson2 = ZeQiToolModels.serializeWithBudget(resumeOut2).text();
        assertThat(String.valueOf(resumeOut2.get("sanitizedText")))
                .contains("Rust 存储引擎、2026最新项目成果")
                .doesNotContain("张三_求职简历")
                .doesNotContain("13800138000");
        assertThat(resumeJson2).doesNotContain("张三_求职简历").doesNotContain("张三");

        // 3. 复检 P1-2：首次 MCP 写入完整岗位建议（绑定母版 #1）
        Map<String, Object> firstSave = realFacade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, master1Id,
                "初始定位", "初始个人优势",
                List.of(Phase3Models.ResumeKeywordAlignmentDto.builder().keyword("高并发").status("MATCHED").build()),
                List.of(Phase3Models.ResumeRewriteItemDto.builder().section("项目经历").suggestedRewrite("改写条目1").build()),
                List.of("核心项目前置"), List.of("精简旧实习"),
                "旧 AI 生成开场白", "# 旧 AI 生成正文",
                ToolExecutionContext.mcpReadWrite(true)
        );
        Long savedAdviceId = ((Number) firstSave.get("savedResumeId")).longValue();

        // 4. 用户手动编辑该岗位建议的开场白与正文
        realResumeService.updateResumeContent(savedAdviceId, ResumeModels.UpdateResumeContentRequest.builder()
                .summaryText("用户亲手打磨的新开场白：您好，我对贵司高并发核心链路很感兴趣")
                .structuredMarkdown("# 用户亲手修改后的定制正文\n- 保留我自己的项目数据")
                .build());

        // 5. 新建另一份母版并设为当前激活母版，检验局部回写绝不篡改原岗位建议绑定的母版 ID
        UserResumeService.ResumeDetailResult master2 = realResumeService.createBlankResume(
                ResumeModels.CreateBlankResumeRequest.builder().title("另一方向母版").build());
        Long master2Id = master2.resume().getId();
        assertThat(master2Id).isNotEqualTo(master1Id);
        realResumeService.activateResume(master2Id);

        // 6. MCP 仅局部更新 positioningSummary（不传 parentResumeId / greeting / markdown / rewrites）
        Map<String, Object> secondSave = realFacade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, null,
                "更新后的精准定位", null,
                null, null, null, null,
                null, null,
                ToolExecutionContext.mcpReadWrite(true)
        );
        assertThat(secondSave.get("mergedWithExisting")).isEqualTo(true);
        assertThat(secondSave.get("parentResumeId")).isEqualTo(master1Id);

        // 7. 直查真实 SQLite 落盘记录验证全部 3 项防覆盖不变量
        UserResumeEntity persisted = resumeMapper.selectById(savedAdviceId);
        UserResumeService.ResumeDetailResult persistedDetail = realResumeService.getResumeDetail(savedAdviceId);
        assertThat(persisted.getParentResumeId()).isEqualTo(master1Id);
        assertThat(persistedDetail.summaryText()).isEqualTo("用户亲手打磨的新开场白：您好，我对贵司高并发核心链路很感兴趣");
        assertThat(persistedDetail.tailorReport().getTailoredGreeting()).isEqualTo("用户亲手打磨的新开场白：您好，我对贵司高并发核心链路很感兴趣");
        assertThat(persistedDetail.draft().getStructuredMarkdown()).contains("用户亲手修改后的定制正文");
        assertThat(persistedDetail.tailorReport().getTailoredMarkdown()).contains("用户亲手修改后的定制正文");
        assertThat(persistedDetail.tailorReport().getTargetPositioning()).isEqualTo("更新后的精准定位");
        assertThat(persistedDetail.tailorReport().getRewriteSuggestions()).hasSize(1);
        assertThat(persistedDetail.tailorReport().getKeywordAlignments()).hasSize(1);
    }

    @Test
    void realSqliteRejectsConcurrentOverwritePreservesCustomTagsRespectsClearsAndGuardsMasterBinding(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("mcp_resume_round3_regression.db");
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserPreferenceProfileMapper.class);
        cfg.addMapper(UserResumeMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(cfg));

        UserPreferenceProfileMapper profileMapper = sqlSessionTemplate.getMapper(UserPreferenceProfileMapper.class);
        UserResumeMapper resumeMapper = sqlSessionTemplate.getMapper(UserResumeMapper.class);

        ZeQiRuntimeProperties runtimeProps = new ZeQiRuntimeProperties();
        runtimeProps.setDataDir(tempDir.resolve("data").toString());
        UserResumeService realResumeService = new UserResumeService(
                resumeMapper, profileMapper, new ResumeDocumentExtractor(), new ResumeParserService(null, null), runtimeProps
        );
        ReflectionTestUtils.setField(realResumeService, "transactionManager", new DataSourceTransactionManager(ds));

        ZeQiToolFacade realFacade = new ZeQiToolFacade();
        realFacade.setAdapterRegistryForTesting(registry);
        realFacade.setUserResumeServiceForTesting(realResumeService);
        realFacade.setJobTrackServiceForTesting(jobTrackService);

        UserResumeService.ResumeDetailResult master1 = realResumeService.createBlankResume(
                ResumeModels.CreateBlankResumeRequest.builder().title("张三_求职简历").build());
        Long master1Id = master1.resume().getId();
        UserResumeService.ResumeDetailResult master2 = realResumeService.createBlankResume(
                ResumeModels.CreateBlankResumeRequest.builder().title("备用母版").build());
        Long master2Id = master2.resume().getId();
        realResumeService.activateResume(master1Id);

        // 1. P1-2（母版）：用户主动清空母版正文后，getResume 必须返回空字符串，绝不回退旧 sanitizedText
        realResumeService.updateResumeContent(master1Id, ResumeModels.UpdateResumeContentRequest.builder()
                .structuredMarkdown("")
                .build());
        Map<String, Object> clearedMasterOut = realFacade.getResume(null);
        assertThat(String.valueOf(clearedMasterOut.get("sanitizedText"))).isEmpty();

        // 2. 创建初始岗位建议，并设置用户自定义标签
        Map<String, Object> firstSave = realFacade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, master1Id,
                "初始定位", "既有个人优势",
                List.of(Phase3Models.ResumeKeywordAlignmentDto.builder().keyword("高并发").status("MATCHED").build()),
                List.of(Phase3Models.ResumeRewriteItemDto.builder().section("项目经历").suggestedRewrite("改写1").build()),
                null, null,
                "旧AI开场白", "# 旧AI正文",
                ToolExecutionContext.mcpReadWrite(true)
        );
        Long savedAdviceId = ((Number) firstSave.get("savedResumeId")).longValue();
        realResumeService.updateResumeMetadata(savedAdviceId, null, null, List.of("核心冲刺", "自定义标签"));

        // 3. P1-1（自定义标签保留）+ P1-2（主动清空开场白与正文不复活）
        realResumeService.updateResumeContent(savedAdviceId, ResumeModels.UpdateResumeContentRequest.builder()
                .summaryText("")
                .structuredMarkdown("")
                .build());

        realFacade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, null,
                "定位V2", null, null, null, null, null, null, null,
                ToolExecutionContext.mcpReadWrite(true)
        );
        UserResumeService.ResumeDetailResult afterClearMerge = realResumeService.getResumeDetail(savedAdviceId);
        assertThat(afterClearMerge.resume().getRoleTags()).containsExactly("核心冲刺", "自定义标签");
        assertThat(afterClearMerge.summaryText()).isEmpty();
        assertThat(afterClearMerge.tailorReport().getTailoredGreeting()).isEmpty();
        assertThat(afterClearMerge.draft().getStructuredMarkdown()).isEmpty();
        assertThat(afterClearMerge.tailorReport().getTailoredMarkdown()).isEmpty();
        assertThat(afterClearMerge.tailorReport().getTargetPositioning()).isEqualTo("定位V2");

        // 4. P1-3（禁止自身引用及定制版作为母版）
        assertThatThrownBy(() -> realFacade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, savedAdviceId,
                "定位V3", null, null, null, null, null, null, null,
                ToolExecutionContext.mcpReadWrite(true)
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("自身");

        Map<String, Object> otherTailor = realFacade.saveResumeAdvice(
                "zhilian:zl-key-101", null, null, null, 1L, master1Id,
                "智联定位", null, null, null, null, null, "智联开场白", "# 智联正文",
                ToolExecutionContext.mcpReadWrite(true)
        );
        Long otherTailoredId = ((Number) otherTailor.get("savedResumeId")).longValue();
        assertThatThrownBy(() -> realFacade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, otherTailoredId,
                "定位V3", null, null, null, null, null, null, null,
                ToolExecutionContext.mcpReadWrite(true)
        ))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("母版");
        assertThat(resumeMapper.selectById(savedAdviceId).getParentResumeId()).isEqualTo(master1Id);

        // 5. P1-3（原母版暂时读取异常时必须终止回写，绝不自动改绑到当前激活的 master2）
        realResumeService.activateResume(master2Id);
        UserResumeService spyForParentError = spy(realResumeService);
        doThrow(new RuntimeException("模拟原母版临时读取异常")).when(spyForParentError).getResumeDetail(master1Id);
        ZeQiToolFacade parentErrorFacade = new ZeQiToolFacade();
        parentErrorFacade.setAdapterRegistryForTesting(registry);
        parentErrorFacade.setUserResumeServiceForTesting(spyForParentError);
        parentErrorFacade.setJobTrackServiceForTesting(jobTrackService);

        assertThatThrownBy(() -> parentErrorFacade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, null,
                "定位V3", null, null, null, null, null, null, null,
                ToolExecutionContext.mcpReadWrite(true)
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("原母版");
        assertThat(resumeMapper.selectById(savedAdviceId).getParentResumeId()).isEqualTo(master1Id);

        // 6. P1-1（真实并发冲突：MCP 读取快照后，桌面端并发保存新正文/开场白/标签，MCP 写入必须被事务内乐观锁拒绝，绝不覆盖）
        UserResumeService spyForConcurrentEdit = spy(realResumeService);
        AtomicInteger injectedOnce = new AtomicInteger(0);
        doAnswer(inv -> {
            UserResumeService.ResumeDetailResult snap = (UserResumeService.ResumeDetailResult) inv.callRealMethod();
            if (injectedOnce.compareAndSet(0, 1)) {
                realResumeService.updateResumeContent(savedAdviceId, ResumeModels.UpdateResumeContentRequest.builder()
                        .summaryText("桌面端并发刚保存的最新开场白")
                        .structuredMarkdown("# 桌面端并发刚保存的最新正文")
                        .roleTags(List.of("并发手改标签"))
                        .build());
            }
            return snap;
        }).when(spyForConcurrentEdit).getResumeDetail(savedAdviceId);

        ZeQiToolFacade concurrentFacade = new ZeQiToolFacade();
        concurrentFacade.setAdapterRegistryForTesting(registry);
        concurrentFacade.setUserResumeServiceForTesting(spyForConcurrentEdit);
        concurrentFacade.setJobTrackServiceForTesting(jobTrackService);

        assertThatThrownBy(() -> concurrentFacade.saveResumeAdvice(
                "boss:boss-key-101", null, null, null, 1L, null,
                "试图覆盖定位", null, null, null, null, null, null, null,
                ToolExecutionContext.mcpReadWrite(true)
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("已被其他操作更新");

        UserResumeService.ResumeDetailResult afterConflict = realResumeService.getResumeDetail(savedAdviceId);
        assertThat(afterConflict.summaryText()).isEqualTo("桌面端并发刚保存的最新开场白");
        assertThat(afterConflict.draft().getStructuredMarkdown()).isEqualTo("# 桌面端并发刚保存的最新正文");
        assertThat(afterConflict.resume().getRoleTags()).containsExactly("并发手改标签");
        assertThat(afterConflict.tailorReport().getTargetPositioning()).isEqualTo("定位V2");
    }
}
