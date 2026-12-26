package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.ZeQiApplication;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.controller.OfferIntelController;
import com.zeqi.application.scoring.dto.M3DecisionModels;
import com.zeqi.application.scoring.dto.M3DecisionModels.*;
import com.zeqi.application.scoring.dto.Phase3Models.RedFlagDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.DimensionScore;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationHistoryMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.JobIntelLogMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.*;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import org.apache.ibatis.mapping.Environment;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.sqlite.SQLiteDataSource;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.*;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class M3DecisionSystemTest {

    @Test
    void springBootContextStartsWithoutCircularDependency(@TempDir Path tempDir) throws Exception {
        Path dbFile = tempDir.resolve("boot-smoke.db").toAbsolutePath();
        String dbUrl = "jdbc:sqlite:" + dbFile.toString().replace('\\', '/');
        SQLiteDataSource initDs = new SQLiteDataSource();
        initDs.setUrl(dbUrl);
        try (var conn = initDs.getConnection(); var st = conn.createStatement()) {
            st.execute("CREATE TABLE IF NOT EXISTS default_page_config_seed (id INTEGER PRIMARY KEY)");
            st.execute("INSERT OR IGNORE INTO default_page_config_seed(id) VALUES (1)");
            st.execute("CREATE TABLE IF NOT EXISTS config (id INTEGER PRIMARY KEY AUTOINCREMENT, config_key TEXT, config_value TEXT, config_type TEXT, category TEXT, description TEXT, created_at TEXT, updated_at TEXT)");
        }
        try (ConfigurableApplicationContext ctx = new SpringApplicationBuilder(ZeQiApplication.class)
                .run(
                        "--spring.datasource.url=" + dbUrl,
                        "--server.port=0",
                        "--zeqi.run-mode=SERVER",
                        "--zeqi.browser.auto-open-ui=false",
                        "--zeqi.browser.eager-init=false",
                        "--zeqi.static-server.extra-port-enabled=false",
                        "--spring.task.scheduling.enabled=false"
                )) {
            assertNotNull(ctx.getBean(OfferIntelController.class));
            assertNotNull(ctx.getBean(JobIntelService.class));
            assertNotNull(ctx.getBean(OfferDecisionService.class));
            assertNotNull(ctx.getBean(AiDeepAnalysisService.class));
        }
    }

    @Test
    void intelLogsMergeFactsSanitizeOutboundTextAndComputeScoreDiff(@TempDir Path tempDir) throws Exception {
        SqlSessionTemplate sql = m3Database(tempDir);
        JobIntelLogMapper intelMapper = sql.getMapper(JobIntelLogMapper.class);
        JobEvaluationHistoryMapper historyMapper = sql.getMapper(JobEvaluationHistoryMapper.class);
        JobEvaluationMapper evalMapper = sql.getMapper(JobEvaluationMapper.class);

        BossJobDataEntity job = sampleJob(101L, "星辰智算", "高级 AI 产品经理", "22-28K·14薪", "上海·徐汇");
        PlatformJobAdapter adapter = mockBossAdapter(job);
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(adapter));

        JobIntelService intelService = new JobIntelService(intelMapper, historyMapper, evalMapper, null);
        intelService.setAdapterRegistry(registry);

        // 1. 添加 HR 沟通情报（含个人敏感联系方式 + 引导反问回答 + 结构化事实）
        JobIntelLogDto hrLog = intelService.addIntelLog("boss", 101L, IntelUpsertRequest.builder()
                .sourceType(M3DecisionModels.SOURCE_HR_CHAT)
                .content("HR 王女士手机 13812345678，邮箱 hr@demo.com 说团队做核心大模型产品，目前双休不打卡，试用期打八折。")
                .qaAnswers(List.of(IntelQaAnswerDto.builder()
                        .category("作息与加班")
                        .question("团队日常上下班时间、是否双休、加班频率以及调休/加班费制度如何？")
                        .answer("早10晚7双休不打卡，极少周末加班")
                        .resolved(true)
                        .build()))
                .structuredFacts(StructuredIntelFactsDto.builder()
                        .monthlySalaryK(24.0)
                        .salaryMonths(14.0)
                        .workSchedule("965")
                        .probationDiscountPct(80)
                        .probationMonths(3)
                        .commuteMinutesOneWay(35)
                        .build())
                .build());
        assertNotNull(hrLog.getId());

        // 2. 添加 Offer 条款情报（覆盖月薪为 26K × 15薪，验证按时间合并取最新事实）
        intelService.addIntelLog("boss", 101L, IntelUpsertRequest.builder()
                .sourceType(M3DecisionModels.SOURCE_OFFER_TERMS)
                .content("最终口头 Offer 涨到 26K·15薪，签字前需确认年终保底。")
                .structuredFacts(StructuredIntelFactsDto.builder()
                        .monthlySalaryK(26.0)
                        .salaryMonths(15.0)
                        .probationDiscountPct(100)
                        .offerDeadline("12-08 前回复")
                        .build())
                .build());

        JobIntelBundleDto bundle = intelService.buildIntelBundle("boss", 101L, 1L);
        assertEquals(2, bundle.getLogs().size());
        assertTrue(bundle.isHasUnappliedIntel());
        assertEquals(26.0, bundle.getMergedFacts().getMonthlySalaryK());
        assertEquals(15.0, bundle.getMergedFacts().getSalaryMonths());
        assertEquals(100, bundle.getMergedFacts().getProbationDiscountPct());
        assertEquals("965", bundle.getMergedFacts().getWorkSchedule());
        assertEquals(35, bundle.getMergedFacts().getCommuteMinutesOneWay());
        assertTrue(bundle.getGuidedQuestions().stream().anyMatch(GuidedQuestionDto::isAnswered),
                "引导式清单应标记已回答项");

        // 3. 验证外发给 AI 的一手情报上下文已脱敏（不含原始手机号和邮箱）
        JobIntelService.SanitizedIntelContext ctx = intelService.buildSanitizedIntelContext("boss", BossService.buildBossJobKey(job));
        assertEquals(2, ctx.logCount());
        assertEquals(1, ctx.answeredQuestionCount());
        assertFalse(ctx.promptBlock().contains("13812345678"), "外发一手情报必须脱敏手机号");
        assertFalse(ctx.promptBlock().contains("hr@demo.com"), "外发一手情报必须脱敏邮箱");
        assertTrue(ctx.promptBlock().contains("26.0K"));

        // 4. 作息和薪资情报无法支撑项目资金评分
        JSONObject dimsJson = new JSONObject();
        dimsJson.put("welfare_fit", new JSONObject().put("status", "SCORED").put("score", 86).put("confidence", "HIGH").put("reason", "HR确认双休"));
        dimsJson.put("project_funding", new JSONObject().put("status", "SCORED").put("score", 82).put("confidence", "MEDIUM").put("reason", "核心大模型产线预算充足"));
        var guardedWithIntel = AiDeepAnalysisService.parseAndGuardDimensions(dimsJson, false, ctx.supportedExternalDims());
        assertEquals(ScoringModels.STATUS_UNKNOWN, guardedWithIntel.get("project_funding").getStatus());
        assertEquals(ScoringModels.STATUS_SCORED, guardedWithIntel.get("welfare_fit").getStatus());

        // 5. 验证增量重评历史快照与 Score Diff 计算
        JobEvaluationEntity prevEval = mockEvaluation(job, 74.0, "A", 0.60,
                Map.of("welfare_fit", unknownDim("welfare_fit", "作息福利"),
                        "project_funding", unknownDim("project_funding", "项目资金"),
                        "salary_fit", scoredDim("salary_fit", "薪资匹配", 75.0)),
                List.of(), LocalDateTime.now().minusHours(2));
        JobEvaluationEntity nextEval = mockEvaluation(job, 86.5, "S", 0.90,
                Map.of("welfare_fit", scoredDim("welfare_fit", "作息福利", 86.0),
                        "project_funding", scoredDim("project_funding", "项目资金", 82.0),
                        "salary_fit", scoredDim("salary_fit", "薪资匹配", 90.0)),
                List.of(RedFlagDto.builder().severity("MEDIUM").title("年终兑现未写入Offer").build()),
                LocalDateTime.now().plusMinutes(1));

        EvaluationHistoryDto recorded = intelService.recordEvaluationHistory(prevEval, nextEval, 2, 1);
        assertNotNull(recorded);
        assertEquals(2, recorded.getRevisionNo());
        assertNotNull(recorded.getDeltaSummary());
        ScoreDiffDto diff = recorded.getDeltaSummary();
        assertEquals(12.5, diff.getScoreDelta());
        assertEquals("A", diff.getPreviousGrade());
        assertEquals("S", diff.getCurrentGrade());
        assertEquals(2, diff.getNewlyIlluminatedCount());
        assertTrue(diff.getNewRedFlagTitles().contains("年终兑现未写入Offer"));
        assertEquals(2, intelService.listEvaluationHistory("boss", BossService.buildBossJobKey(job), 1L).size());

        // 6. 验证一手情报贴图上传、纯图入库、非法文件拦截与删除时磁盘清理
        intelService.setImageDirOverride(tempDir.resolve("intel-images"));
        byte[] fakePng = new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D};
        IntelImageDto uploaded = intelService.saveUploadedImage(fakePng, "hr-chat.png", "image/png");
        assertNotNull(uploaded.getFileName());
        assertTrue(uploaded.getUrl().startsWith("/api/scoring/intel/images/"));
        assertNotNull(intelService.loadImageFile(uploaded.getFileName()));
        assertThrows(IllegalArgumentException.class,
                () -> intelService.saveUploadedImage("<svg></svg>".getBytes(), "bad.svg", "image/svg+xml"));

        JobIntelLogDto imgOnlyLog = intelService.addIntelLog("boss", 101L, IntelUpsertRequest.builder()
                .sourceType(M3DecisionModels.SOURCE_HR_CHAT)
                .images(List.of(uploaded))
                .build());
        assertEquals(1, imgOnlyLog.getImages().size());
        assertTrue(intelService.deleteIntelLog(imgOnlyLog.getId()));
        assertNull(intelService.loadImageFile(uploaded.getFileName()), "删除情报记录应同步清理本地截图文件");
    }

    @Test
    void hourlyWageRevealsOvertimeDilutionAndMultiOfferComparisonWorksZeroKeyAndWithAi(@TempDir Path tempDir) throws Exception {
        SqlSessionTemplate sql = m3Database(tempDir);
        JobIntelLogMapper intelMapper = sql.getMapper(JobIntelLogMapper.class);
        JobEvaluationHistoryMapper historyMapper = sql.getMapper(JobEvaluationHistoryMapper.class);
        JobEvaluationMapper evalMapper = sql.getMapper(JobEvaluationMapper.class);
        JobApplicationTrackerMapper trackerMapper = sql.getMapper(JobApplicationTrackerMapper.class);

        BossJobDataEntity offerA = sampleJob(201L, "青瓷云科", "产品专家", "24-26K·14薪", "杭州·西湖");
        BossJobDataEntity offerB = sampleJob(202L, "极速互联", "高级产品经理", "28-30K·14薪", "杭州·余杭");
        BossJobDataEntity peer1 = sampleJob(203L, "同城公司甲", "产品经理", "20-25K", "杭州·西湖");
        BossJobDataEntity peer2 = sampleJob(204L, "同城公司乙", "产品经理", "22-28K", "杭州·西湖");
        BossJobDataEntity peer3 = sampleJob(205L, "同城公司丙", "产品经理", "18-24K", "杭州·西湖");

        PlatformJobAdapter adapter = mockBossAdapter(offerA, offerB, peer1, peer2, peer3);
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(adapter));

        JobIntelService intelService = new JobIntelService(intelMapper, historyMapper, evalMapper, null);
        intelService.setAdapterRegistry(registry);

        // Offer A：25K × 14薪，双休 965，通勤 20 分钟，试用期不打折
        intelService.addIntelLog("boss", 201L, IntelUpsertRequest.builder()
                .sourceType(M3DecisionModels.SOURCE_OFFER_TERMS)
                .structuredFacts(StructuredIntelFactsDto.builder()
                        .monthlySalaryK(25.0).salaryMonths(14.0).workSchedule("965")
                        .probationDiscountPct(100).commuteMinutesOneWay(20).build())
                .build());
        // Offer B：29K × 14薪，单休 996，通勤 60 分钟，试用期 3 个月打八折
        intelService.addIntelLog("boss", 202L, IntelUpsertRequest.builder()
                .sourceType(M3DecisionModels.SOURCE_OFFER_TERMS)
                .structuredFacts(StructuredIntelFactsDto.builder()
                        .monthlySalaryK(29.0).salaryMonths(14.0).workSchedule("996")
                        .probationDiscountPct(80).probationMonths(3).commuteMinutesOneWay(60).build())
                .build());

        evalMapper.insert(mockEvaluation(offerA, 86.0, "S", 0.9,
                Map.of("welfare_fit", scoredDim("welfare_fit", "作息福利", 90.0),
                        "salary_fit", scoredDim("salary_fit", "薪资匹配", 84.0)),
                List.of(), LocalDateTime.now()));
        evalMapper.insert(mockEvaluation(offerB, 78.0, "A", 0.8,
                Map.of("welfare_fit", scoredDim("welfare_fit", "作息福利", 48.0),
                        "salary_fit", scoredDim("salary_fit", "薪资匹配", 92.0)),
                List.of(RedFlagDto.builder().severity("HIGH").title("996 高强度加班").build()),
                LocalDateTime.now()));

        OfferDecisionService decisionService = new OfferDecisionService(intelService, trackerMapper, evalMapper, null);
        decisionService.setAdapterRegistry(registry);

        NegotiationCardDto cardA = decisionService.buildNegotiationCard("boss", 201L, 1L);
        NegotiationCardDto cardB = decisionService.buildNegotiationCard("boss", 202L, 1L);

        assertEquals("FIRST_HAND", cardA.getCompensationSource());
        assertNotNull(cardA.getMarketBenchmark());
        assertTrue(cardB.getAnnualCashMidWan() > cardA.getAnnualCashMidWan(), "Offer B 纸面年包应更高");
        assertTrue(cardA.getEffectiveHourlyWageYuan() > cardB.getEffectiveHourlyWageYuan(),
                "计入 996 工时与单程 60 分钟通勤后，Offer A 有效时薪应明显高于 Offer B");
        assertTrue(cardB.getNegotiationTips().stream().anyMatch(t -> t.contains("试用期")));

        // 0-Key 多 Offer 对比
        OfferCompareResponse cmp = decisionService.compareOffers(OfferCompareRequest.builder()
                .focusMode(M3DecisionModels.FOCUS_CASH_WLB)
                .items(List.of(
                        OfferJobRef.builder().platform("boss").jobId(201L).trackId(1L).build(),
                        OfferJobRef.builder().platform("boss").jobId(202L).trackId(1L).build()))
                .useAi(false)
                .build());
        assertEquals(2, cmp.getItems().size());
        assertEquals("boss:201", cmp.getDecisionSummary().getRecommendedCompositeId());
        assertTrue(cmp.getDecisionSummary().getTradeOffBullets().stream().anyMatch(b -> b.contains("年包与时薪出现分化")));

        // 带模拟 AI 生成谈薪策略与多 Offer 决策报告
        decisionService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> expectJson
                ? new AiService.AiChatResult(
                "{\"suggestedQuoteRange\":\"建议报价 26-27K·14薪\",\"bottomLine\":\"底线 25K 不打折\","
                        + "\"alternativeTerms\":[\"试用期100%发放\",\"签字费1万\"],"
                        + "\"riskChecklist\":[\"确认年终考核口径\"],"
                        + "\"scriptSummary\":\"感谢认可，结合市场水位希望能给到26K。\"}", "mock-llm", "chat", 10, 10, 20, 50L)
                : new AiService.AiChatResult("### 1. 核心权衡结论\n推荐优先考虑青瓷云科。", "mock-llm", "chat", 10, 10, 20, 50L));

        AiNegotiationAdviceDto advice = decisionService.generateAiNegotiationAdvice("boss", 201L, 1L);
        assertTrue(advice.getSuggestedQuoteRange().contains("26-27K"));
        assertEquals(2, advice.getAlternativeTerms().size());

        OfferCompareResponse aiCmp = decisionService.compareOffers(OfferCompareRequest.builder()
                .focusMode(M3DecisionModels.FOCUS_BALANCED)
                .items(List.of(
                        OfferJobRef.builder().platform("boss").jobId(201L).trackId(1L).build(),
                        OfferJobRef.builder().platform("boss").jobId(202L).trackId(1L).build()))
                .useAi(true)
                .build());
        assertTrue(aiCmp.getDecisionSummary().getAiExecutiveReport().contains("青瓷云科"));

        // 工作台汇总包含所有有情报的岗位（即使未手动加入 tracker）
        OfferWorkspaceResponse ws = decisionService.getOfferWorkspace("ALL");
        assertEquals(2, ws.getTotalCount());
        assertEquals(2, ws.getIntelEnrichedCount());

        // 仅移出跟进（保留情报档案）：应立即从工作台消失，但一手情报仍保留
        Map<String, Object> softRemoved = decisionService.removeFromWorkspace("boss", 201L, false);
        assertEquals(Boolean.TRUE, softRemoved.get("removed"));
        assertEquals(0, softRemoved.get("purgedIntelCount"));
        assertEquals(1, decisionService.getOfferWorkspace("ALL").getTotalCount());
        assertEquals(1, intelService.listIntelLogs("boss", BossService.buildBossJobKey(offerA)).size());

        // 永久清除（跟进记录 + 全部一手情报）：工作台与情报表均彻底清空
        Map<String, Object> purged = decisionService.removeFromWorkspace("boss", 202L, true);
        assertEquals(Boolean.TRUE, purged.get("removed"));
        assertEquals(1, purged.get("purgedIntelCount"));
        assertEquals(0, decisionService.getOfferWorkspace("ALL").getTotalCount());
        assertTrue(intelService.listIntelLogs("boss", BossService.buildBossJobKey(offerB)).isEmpty());
    }

    @Test
    void joinPreservesTrackerAndPatchCannotRestoreARemovedEntry(@TempDir Path tempDir) {
        var sql = m3Database(tempDir);
        var job = sampleJob(301L, "合成企业", "工程师", "20-25K", "上海");
        var registry = new PlatformJobAdapterRegistry(List.of(mockBossAdapter(job)));
        var trackerMapper = sql.getMapper(JobApplicationTrackerMapper.class);
        var tracker = new ApplicationTrackerService(trackerMapper, null, null);
        tracker.setAdapterRegistry(registry);
        var offer = new OfferDecisionService(null, trackerMapper, null, null);
        offer.setAdapterRegistry(registry);
        var controller = new OfferIntelController(null, offer, null, tracker);

        assertEquals(ApplicationTrackerService.STAGE_REPLIED, tracker.joinJobTracker("boss", job.getId()).getStage());
        var saved = tracker.upsertJobTracker("boss", job.getId(), "OFFER", "终面", "周五 15:00", "确认 14 薪", "已收到书面条件", false);
        assertEquals(HttpStatus.OK, controller.joinOfferWorkspace("boss", job.getId()).getStatusCode());
        assertEquals(saved, tracker.joinJobTracker("boss", job.getId()));
        assertEquals("ACTIVE", offer.searchCandidateJobs("合成企业", 5).getFirst().get("trackingStatus"));

        var patched = tracker.upsertJobTracker("boss", job.getId(), null, "", null, null, null, false);
        assertNull(patched.getInterviewRound());
        assertEquals(saved.getStage(), patched.getStage());
        assertEquals(saved.getNextActionAt(), patched.getNextActionAt());
        assertEquals(saved.getSalaryNotes(), patched.getSalaryNotes());
        assertEquals(saved.getUserNotes(), patched.getUserNotes());

        offer.removeFromWorkspace("boss", job.getId(), false);
        assertEquals("REMOVED", offer.searchCandidateJobs("合成企业", 5).getFirst().get("trackingStatus"));
        var removedOnly = offer.searchCandidateJobsWithMeta("", 5, true);
        assertEquals(1, removedOnly.removedCount());
        assertEquals(1, removedOnly.items().size());
        assertEquals("REMOVED", removedOnly.items().getFirst().get("trackingStatus"));
        assertNotNull(removedOnly.items().getFirst().get("removedAt"));
        var candResp = controller.searchCandidates("", 5, true);
        assertEquals(HttpStatus.OK, candResp.getStatusCode());
        assertEquals(1, candResp.getBody().get("removedCount"));
        assertThrows(ApplicationTrackerService.RemovedTrackerException.class,
                () -> tracker.upsertJobTracker("boss", job.getId(), "REPLIED", null, null, "迟到的资料", null, false));
        assertTrue(offer.getOfferWorkspace("ALL").getItems().isEmpty());

        var restored = tracker.joinJobTracker("boss", job.getId());
        assertEquals(saved.getId(), restored.getId());
        assertEquals(saved.getStage(), restored.getStage());
        assertEquals(saved.getStageUpdatedAt(), restored.getStageUpdatedAt());
        assertEquals(saved.getSalaryNotes(), restored.getSalaryNotes());
        assertEquals(saved.getUserNotes(), restored.getUserNotes());
        assertEquals(saved.getNextActionAt(), restored.getNextActionAt());
    }

    @Test
    void ignoredJobRemainsSearchableAfterRemovingFollowup(@TempDir Path tempDir) {
        var sql = m3Database(tempDir);
        var job = sampleJob(301L, "合成企业", "工程师", "20-25K", "上海");
        job.setUserIgnored(1);
        var registry = new PlatformJobAdapterRegistry(List.of(mockBossAdapter(job)));
        var mapper = sql.getMapper(JobApplicationTrackerMapper.class);
        var tracker = new ApplicationTrackerService(mapper, null, null);
        tracker.setAdapterRegistry(registry);
        var offer = new OfferDecisionService(null, mapper, null, null);
        offer.setAdapterRegistry(registry);

        var joined = tracker.joinJobTracker("boss", job.getId());
        assertTrue(offer.searchCandidateJobs("合成企业", 5).isEmpty());

        offer.removeFromWorkspace("boss", job.getId(), false);
        var result = offer.searchCandidateJobsWithMeta("合成企业", 5, true);
        assertEquals(1, result.removedCount());
        assertEquals(1, result.items().size());
        assertEquals(job.getId(), result.items().getFirst().get("jobId"));
        assertEquals("REMOVED", result.items().getFirst().get("trackingStatus"));
        assertEquals(result.items(), offer.searchCandidateJobs("合成企业", 5));

        assertEquals(joined.getId(), tracker.joinJobTracker("boss", job.getId()).getId());
        assertEquals(0, offer.searchCandidateJobsWithMeta("", 5, true).removedCount());
    }

    @Test
    void offerUsesExactListedSalaryBeforeRoundingForDisplay() {
        var job = sampleJob(302L, "合成企业", "分析师", "20万/年", "上海");
        var listed = OfferDecisionService.computeCompensation(job, null);
        assertEquals(20.0, listed.annualCashMidWan());
        assertEquals(16.7, listed.monthlySalaryK());
        var confirmed = OfferDecisionService.computeCompensation(job, StructuredIntelFactsDto.builder()
                .monthlySalaryK(16.25).salaryMonths(14.0).build());
        assertEquals(16.25, confirmed.monthlySalaryK());
        assertEquals(22.75, confirmed.annualCashMidWan());

        // 挂牌为年薪时，仅补填发薪月数应保持原挂牌年包不变，并按最终月数反推月薪。
        var annual13Job = sampleJob(304L, "合成企业", "分析师", "24万/年·13薪", "上海");
        var annual13Default = OfferDecisionService.computeCompensation(annual13Job, null);
        assertEquals(24.0, annual13Default.annualCashMidWan());
        assertEquals(18.5, annual13Default.monthlySalaryK());
        var annual13Override12 = OfferDecisionService.computeCompensation(annual13Job,
                StructuredIntelFactsDto.builder().salaryMonths(12.0).build());
        assertEquals(24.0, annual13Override12.annualCashMidWan());
        assertEquals(20.0, annual13Override12.monthlySalaryK());

        var annual12Job = sampleJob(305L, "合成企业", "分析师", "24万/年", "上海");
        var annual12Override13 = OfferDecisionService.computeCompensation(annual12Job,
                StructuredIntelFactsDto.builder().salaryMonths(13.0).build());
        assertEquals(24.0, annual12Override13.annualCashMidWan());
        assertEquals(18.5, annual12Override13.monthlySalaryK());

        // 挂牌为月薪时，仅补填发薪月数应按月薪乘以薪数重算年包。
        var monthlyJob = sampleJob(306L, "合成企业", "分析师", "20K", "上海");
        var monthlyOverride13 = OfferDecisionService.computeCompensation(monthlyJob,
                StructuredIntelFactsDto.builder().salaryMonths(13.0).build());
        assertEquals(26.0, monthlyOverride13.annualCashMidWan());
        assertEquals(20.0, monthlyOverride13.monthlySalaryK());
    }

    @Test
    void listedSalaryDoesNotOverrideConfirmedWorkSchedule(@TempDir Path tempDir) {
        var sql = m3Database(tempDir);
        var job = sampleJob(303L, "合成企业", "分析师", "15K", "上海");
        var registry = new PlatformJobAdapterRegistry(List.of(mockBossAdapter(job)));
        var intel = new JobIntelService(sql.getMapper(JobIntelLogMapper.class), null, null, null);
        intel.setAdapterRegistry(registry);
        var offer = new OfferDecisionService(intel, sql.getMapper(JobApplicationTrackerMapper.class), null, null);
        offer.setAdapterRegistry(registry);

        // 薪资与作息均未核实时，仍保留默认 965 估算与补充作息的提醒。
        var unconfirmedCard = offer.buildNegotiationCard("boss", job.getId(), 1L);
        var unconfirmedSummary = offer.compareOffers(OfferCompareRequest.builder().useAi(false)
                .items(List.of(OfferJobRef.builder().platform("boss").jobId(job.getId()).trackId(1L).build()))
                .build()).getDecisionSummary();
        assertTrue(unconfirmedCard.getNegotiationTips().stream().anyMatch(t -> t.contains("965") && t.contains("作息")));
        assertTrue(unconfirmedSummary.getBlindSpotWarnings().stream().anyMatch(t -> t.contains("965") && t.contains("作息")));

        intel.addIntelLog("boss", job.getId(), IntelUpsertRequest.builder()
                .structuredFacts(StructuredIntelFactsDto.builder().workSchedule("996").build()).build());

        var card = offer.buildNegotiationCard("boss", job.getId(), 1L);
        var summary = offer.compareOffers(OfferCompareRequest.builder().useAi(false)
                .items(List.of(OfferJobRef.builder().platform("boss").jobId(job.getId()).trackId(1L).build()))
                .build()).getDecisionSummary();
        assertEquals("LISTED_ESTIMATE", card.getCompensationSource());
        assertEquals(63.0, card.getWeeklyWorkHours());
        assertTrue(card.getWorkScheduleLabel().contains("996"));
        assertTrue(card.getNegotiationTips().stream().noneMatch(t -> t.contains("965")));
        assertTrue(summary.getBlindSpotWarnings().stream().noneMatch(t -> t.contains("965")));
        assertTrue(summary.getBlindSpotWarnings().stream().anyMatch(t -> t.contains("挂牌")));

        var custom = OfferDecisionService.computeCompensation(job, StructuredIntelFactsDto.builder()
                .weeklyWorkHours(48.0).build());
        assertEquals("自定义工时（48h/周）", custom.workScheduleLabel());
        assertEquals("自定义工时（52.5h/周）", OfferDecisionService.computeCompensation(job, StructuredIntelFactsDto.builder()
                .weeklyWorkHours(52.5).build()).workScheduleLabel());

        intel.addIntelLog("boss", job.getId(), IntelUpsertRequest.builder()
                .structuredFacts(StructuredIntelFactsDto.builder().weeklyWorkHours(55.0).build()).build());
        var label = offer.buildNegotiationCard("boss", job.getId(), 1L).getWorkScheduleLabel();
        assertEquals("单休 / 996（55h/周）", label);
        assertTrue(intel.buildSanitizedIntelContext("boss", BossService.buildBossJobKey(job))
                .promptBlock().contains(label));
    }

    @Test
    void negotiationKeepsEstimatesApartFromConfirmedTermsAndParsesSalaryMonths(@TempDir Path tempDir) {
        var sql = m3Database(tempDir);
        var job = sampleJob(301L, "合成企业", "分析师", "15K·14个月", "上海");
        var registry = new PlatformJobAdapterRegistry(List.of(mockBossAdapter(job)));
        var intel = new JobIntelService(sql.getMapper(JobIntelLogMapper.class), null, null, null);
        intel.setAdapterRegistry(registry);
        var offer = new OfferDecisionService(intel, sql.getMapper(JobApplicationTrackerMapper.class), null, null);
        offer.setAdapterRegistry(registry);

        var initial = offer.buildNegotiationCard("boss", job.getId(), 1L);
        assertEquals(14.0, initial.getSalaryMonths());
        assertEquals(21.0, initial.getAnnualCashMidWan());
        assertTrue(initial.getConfirmedFacts().isEmpty());
        intel.addIntelLog("boss", job.getId(), IntelUpsertRequest.builder()
                .structuredFacts(StructuredIntelFactsDto.builder().probationMonths(8).build()).build());
        intel.addIntelLog("boss", job.getId(), IntelUpsertRequest.builder()
                .structuredFacts(StructuredIntelFactsDto.builder().commuteMinutesOneWay(35).build()).build());

        var updated = offer.buildNegotiationCard("boss", job.getId(), 1L);
        assertEquals("LISTED_ESTIMATE", updated.getCompensationSource());
        assertEquals(35, updated.getConfirmedFacts().getCommuteMinutesOneWay());
        assertEquals(8, updated.getConfirmedFacts().getProbationMonths());
        assertNull(updated.getConfirmedFacts().getMonthlySalaryK());
        assertNull(updated.getConfirmedFacts().getSalaryMonths());
        assertNull(updated.getConfirmedFacts().getWorkSchedule());

        var shortContract = OfferDecisionService.computeCompensation(job, StructuredIntelFactsDto.builder()
                .monthlySalaryK(10.0).salaryMonths(10.0).probationDiscountPct(80).probationMonths(8).build());
        assertEquals(8.4, shortContract.annualCashMidWan());
        var noProbation = OfferDecisionService.computeCompensation(job, StructuredIntelFactsDto.builder()
                .monthlySalaryK(10.0).salaryMonths(10.0).probationDiscountPct(80).probationMonths(0).build());
        assertEquals(10.0, noProbation.annualCashMidWan());
    }

    @Test
    void comparisonUsesOnlyTheRequestedTrackAndDeduplicatesSourceRows(@TempDir Path tempDir) throws Exception {
        var sql = m3Database(tempDir);
        var first = sampleJob(301L, "合成企业甲", "工程师", "15K", "上海");
        var alias = sampleJob(302L, "合成企业甲", "工程师", "15K", "上海");
        alias.setEncryptId(first.getEncryptId());
        var unrated = sampleJob(303L, "合成企业乙", "工程师", "20K", "杭州");
        var mapper = sql.getMapper(JobEvaluationMapper.class);
        var ratedAt = LocalDateTime.of(2026, 11, 30, 11, 0);
        mapper.insert(mockEvaluation(first, 95.0, "S", 0.9, Map.of(), List.of(), ratedAt));
        var deepTrackTwo = mockEvaluation(first, 86.0, "S", 0.5, Map.of(), List.of(), ratedAt);
        deepTrackTwo.setTrackId(2L);
        mapper.insert(deepTrackTwo);
        var refreshed = mockEvaluation(first, 74.0, "A", 0.7, Map.of(), List.of(), ratedAt.plusHours(1));
        refreshed.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        refreshed.setTrackId(2L);
        refreshed.setRiskPenalty(5.0);
        mapper.insert(refreshed);

        var offer = new OfferDecisionService(null, null, mapper, null);
        offer.setAdapterRegistry(new PlatformJobAdapterRegistry(List.of(mockBossAdapter(first, alias, unrated))));
        var refs = List.of(offerRef(first, 2L), offerRef(alias, 2L), offerRef(unrated, 2L));
        var result = offer.compareOffers(OfferCompareRequest.builder().items(refs).build());
        assertEquals(2, result.getItems().size());
        assertEquals(74.0, result.getItems().getFirst().getTotalScore());
        assertEquals(ScoringModels.STAGE_PRE_SCREEN, result.getItems().getFirst().getEvalStage());
        assertNull(result.getItems().getLast().getTotalScore());
        assertTrue(result.getDecisionSummary().getLowRiskWinnerLabel().contains("合成企业甲"));

        var otherTrack = offer.compareOffers(OfferCompareRequest.builder().items(List.of(offerRef(first, 3L))).build());
        assertEquals(3L, otherTrack.getItems().getFirst().getTrackId());
        assertNull(otherTrack.getItems().getFirst().getTotalScore());
        assertNull(otherTrack.getDecisionSummary().getLowRiskWinnerLabel());
    }

    @Test
    void latestIntelAndDimensionEvidenceAreReadFromTheSameSnapshot(@TempDir Path tempDir) {
        var sql = m3Database(tempDir);
        var job = sampleJob(301L, "合成企业", "研究员", "15K", "上海");
        var intel = new JobIntelService(sql.getMapper(JobIntelLogMapper.class), null, null, null);
        intel.setAdapterRegistry(new PlatformJobAdapterRegistry(List.of(mockBossAdapter(job))));
        String key = BossService.buildBossJobKey(job);
        for (int i = 0; i < 3; i++) {
            intel.addIntelLog("boss", job.getId(), IntelUpsertRequest.builder().title("旧记录 " + i)
                    .content("既有面谈记录".repeat(250)).build());
        }
        var newest = intel.addIntelLog("boss", job.getId(), IntelUpsertRequest.builder()
                .content("面试逐字记录".repeat(720) + "。团队年度预算已获批，行业前景还不清楚。")
                .structuredFacts(StructuredIntelFactsDto.builder().commuteMinutesOneWay(35).build()).build());
        var snapshot = intel.buildSanitizedIntelContext("boss", key);
        assertTrue(snapshot.promptBlock().contains("单程通勤"));
        assertTrue(snapshot.promptBlock().contains("团队年度预算已获批"));
        assertFalse(snapshot.promptBlock().contains("旧记录 0"));
        assertEquals(Set.of(ScoringModels.DIM_PROJECT_FUNDING), snapshot.supportedExternalDims());

        var dims = new JSONObject();
        for (String dim : List.of(ScoringModels.DIM_PROJECT_FUNDING, ScoringModels.DIM_INDUSTRY_OUTLOOK)) {
            dims.put(dim, new JSONObject().put("status", "SCORED").put("score", 82).put("reason", "测试证据"));
        }
        var evaluated = AiDeepAnalysisService.parseAndGuardDimensions(dims, false, snapshot.supportedExternalDims());
        assertEquals(ScoringModels.STATUS_SCORED, evaluated.get(ScoringModels.DIM_PROJECT_FUNDING).getStatus());
        assertEquals(ScoringModels.STATUS_UNKNOWN, evaluated.get(ScoringModels.DIM_INDUSTRY_OUTLOOK).getStatus());

        var report = new JobEvaluationEntity();
        report.setAiIntelInputHash(snapshot.inputHash());
        report.setAnalyzedAt(LocalDateTime.now().plusHours(1));
        assertFalse(intel.hasUnappliedIntel("boss", key, report));
        intel.updateIntelLog(newest.getId(), IntelUpsertRequest.builder()
                .content("核心业务线如何？行业前景未知。过去一年赛道需求增长 20%。")
                .structuredFacts(StructuredIntelFactsDto.builder().commuteMinutesOneWay(35).build()).build());
        assertTrue(intel.hasUnappliedIntel("boss", key, report));
        var changed = intel.buildSanitizedIntelContext("boss", key);
        assertEquals(Set.of(ScoringModels.DIM_INDUSTRY_OUTLOOK), changed.supportedExternalDims());
        report.setAiIntelInputHash(changed.inputHash());
        assertTrue(intel.deleteIntelLog(newest.getId()));
        assertTrue(intel.hasUnappliedIntel("boss", key, report));
    }

    @Test
    void committedIntelIsReturnedWhenEnqueueFailsAndEditsClearStoredValues(@TempDir Path tempDir) {
        var sql = m3Database(tempDir);
        var job = sampleJob(301L, "合成企业", "研究员", "15K", "上海");
        var intel = new JobIntelService(sql.getMapper(JobIntelLogMapper.class), null, null, null);
        intel.setAdapterRegistry(new PlatformJobAdapterRegistry(List.of(mockBossAdapter(job))));
        intel.setImageDirOverride(tempDir.resolve("intel-images"));
        var image = intel.saveUploadedImage(samplePng(), "fixture.png", "image/png");
        var queue = mock(JobAnalysisQueueService.class);
        when(queue.enqueueJobs("boss", List.of(job.getId()), false, 1L)).thenThrow(new IllegalStateException("模型尚未配置"));
        var controller = new OfferIntelController(intel, null, queue, null);
        var response = controller.addJobIntel("boss", job.getId(), IntelUpsertRequest.builder()
                .trackId(1L).triggerReeval(true).content("模拟旧纪要").images(List.of(image))
                .qaAnswers(List.of(IntelQaAnswerDto.builder().question("旧问题").answer("旧答复").build()))
                .structuredFacts(StructuredIntelFactsDto.builder().monthlySalaryK(25.0).build()).build());
        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(true, response.getBody().get("success"));
        assertEquals(false, response.getBody().get("reevalQueued"));
        assertTrue(response.getBody().get("message").toString().contains("情报已保存"));
        String key = BossService.buildBossJobKey(job);
        var saved = intel.listIntelLogs("boss", key).getFirst();
        assertEquals("no-store", controller.getIntelImage(image.getFileName()).getHeaders().getCacheControl());

        intel.updateIntelLog(saved.getId(), IntelUpsertRequest.builder().images(List.of())
                .qaAnswers(List.of()).structuredFacts(StructuredIntelFactsDto.builder().commuteMinutesOneWay(12).build()).build());
        var reloaded = intel.listIntelLogs("boss", key).getFirst();
        assertNull(reloaded.getContent());
        assertTrue(reloaded.getQaAnswers().isEmpty());
        assertTrue(reloaded.getImages().isEmpty());
        assertNull(reloaded.getStructuredFacts().getMonthlySalaryK());
        assertNull(intel.loadImageFile(image.getFileName()));

        intel.updateIntelLog(saved.getId(), IntelUpsertRequest.builder().content("仅保留新正文").build());
        assertNull(intel.listIntelLogs("boss", key).getFirst().getStructuredFacts());
    }

    @Test
    void purgeRollsBackTrackerAndKeepsSharedFilesUntilLastReference(@TempDir Path tempDir) throws Exception {
        var sql = m3Database(tempDir);
        var ds = sql.getSqlSessionFactory().getConfiguration().getEnvironment().getDataSource();
        var tx = new DataSourceTransactionManager(ds);
        var first = sampleJob(301L, "合成企业甲", "工程师", "15K", "上海");
        var second = sampleJob(302L, "合成企业乙", "工程师", "15K", "上海");
        var registry = new PlatformJobAdapterRegistry(List.of(mockBossAdapter(first, second)));
        var trackerMapper = sql.getMapper(JobApplicationTrackerMapper.class);
        var tracker = new ApplicationTrackerService(trackerMapper, null, null);
        tracker.setAdapterRegistry(registry);
        var intel = new JobIntelService(sql.getMapper(JobIntelLogMapper.class), null, null, null);
        intel.setAdapterRegistry(registry);
        intel.setImageDirOverride(tempDir.resolve("intel-images"));
        var offer = new OfferDecisionService(intel, trackerMapper, null, null);
        offer.setAdapterRegistry(registry);
        ReflectionTestUtils.setField(offer, "transactionManager", tx);
        ReflectionTestUtils.setField(intel, "transactionManager", tx);

        var image = intel.saveUploadedImage(samplePng(), "fixture.png", "image/png");
        var firstIntel = intel.addIntelLog("boss", first.getId(), IntelUpsertRequest.builder().images(List.of(image)).build());
        var secondIntel = intel.addIntelLog("boss", second.getId(), IntelUpsertRequest.builder().images(List.of(image)).build());
        var saved = tracker.upsertJobTracker("boss", first.getId(), "OFFER", "终面", "周五", "保留的谈薪笔记", "保留的复盘");
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("CREATE TRIGGER reject_intel_delete BEFORE DELETE ON job_intel_log BEGIN SELECT RAISE(ABORT, 'test rollback'); END");
        }
        assertThrows(RuntimeException.class, () -> offer.removeFromWorkspace("boss", first.getId(), true));
        assertNull(trackerMapper.selectById(saved.getId()).getRemovedAt());
        assertEquals(saved.getSalaryNotes(), trackerMapper.selectById(saved.getId()).getSalaryNotes());
        assertEquals(1, intel.countIntelLogs("boss", firstIntel.getJobKey()));
        assertNotNull(intel.loadImageFile(image.getFileName()));

        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("DROP TRIGGER reject_intel_delete");
        }
        assertEquals(1, offer.removeFromWorkspace("boss", first.getId(), true).get("purgedIntelCount"));
        assertNotNull(trackerMapper.selectById(saved.getId()).getRemovedAt());
        assertNull(trackerMapper.selectById(saved.getId()).getSalaryNotes());
        assertEquals(0, intel.countIntelLogs("boss", firstIntel.getJobKey()));
        assertNotNull(intel.loadImageFile(image.getFileName()));
        assertTrue(intel.deleteIntelLog(secondIntel.getId()));
        assertNull(intel.loadImageFile(image.getFileName()));
    }

    @Test
    void rejectionReviewSavesAggregatesAndGeneratesSanitizedAiInsight(@TempDir Path tempDir) {
        SqlSessionTemplate tpl = m3Database(tempDir);
        JobIntelLogMapper intelMapper = tpl.getMapper(JobIntelLogMapper.class);
        JobEvaluationHistoryMapper historyMapper = tpl.getMapper(JobEvaluationHistoryMapper.class);
        JobEvaluationMapper evalMapper = tpl.getMapper(JobEvaluationMapper.class);
        JobApplicationTrackerMapper trackerMapper = tpl.getMapper(JobApplicationTrackerMapper.class);

        BossJobDataEntity first = sampleJob(801L, "启明数据", "数据分析师", "15-22K", "杭州");
        BossJobDataEntity second = sampleJob(802L, "蓝鲸电商", "电商运营主管", "16-24K", "杭州");
        BossJobDataEntity active = sampleJob(803L, "清风科技", "产品经理", "18-26K", "杭州");
        PlatformJobAdapterRegistry registry = new PlatformJobAdapterRegistry(List.of(mockBossAdapter(first, second, active)));

        JobIntelService intel = new JobIntelService(intelMapper, historyMapper, evalMapper, null);
        intel.setAdapterRegistry(registry);
        ApplicationTrackerService tracker = new ApplicationTrackerService(trackerMapper, null, evalMapper);
        tracker.setAdapterRegistry(registry);
        OfferDecisionService offer = new OfferDecisionService(intel, trackerMapper, evalMapper, null);
        offer.setAdapterRegistry(registry);

        tracker.upsertJobTracker("boss", first.getId(), "REJECTED", "一面", null, null, null);
        tracker.upsertJobTracker("boss", second.getId(), "REJECTED", "二面", null, null, null);
        tracker.upsertJobTracker("boss", active.getId(), "INTERVIEWING", "一面", null, null, null);

        var savedFirst = tracker.upsertRejectionReviewByJob("boss", first.getId(),
                com.zeqi.application.scoring.dto.Phase3Models.RejectionReviewDto.builder()
                        .stoppedRound("ROUND_1")
                        .reasonTags(List.of("项目 / 业务成果没讲透", "专业能力深度不够"))
                        .stumbledQuestions("追问漏斗转化归因方法，手机 13800138000 联系 HR 没给细反馈")
                        .reflectionSummary("补齐核心项目的转化率拆解案例")
                        .build());
        assertNotNull(savedFirst.getRejectionReview());
        assertEquals("一面（业务 / 专业面）", savedFirst.getRejectionReview().getStoppedRoundLabel());

        var secondTracker = trackerMapper.selectList(new com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<JobApplicationTrackerEntity>()
                .eq("source_row_id", second.getId())).getFirst();
        var savedSecond = tracker.upsertRejectionReviewByTrackerId(secondTracker.getId(),
                com.zeqi.application.scoring.dto.Phase3Models.RejectionReviewDto.builder()
                        .stoppedRound("ROUND_2")
                        .reasonTags(List.of("项目 / 业务成果没讲透", "薪资预期不匹配"))
                        .stumbledQuestions("追问大促复盘 ROI 口径")
                        .reflectionSummary("提前准备 3 个量化复盘模板")
                        .build());
        assertEquals("二面 / 复试", savedSecond.getRejectionReview().getStoppedRoundLabel());

        OfferWorkspaceResponse rejectedOnly = offer.getOfferWorkspace("REJECTED");
        assertEquals(2, rejectedOnly.getRejectedCount());
        assertEquals(2, rejectedOnly.getItems().size());
        assertNotNull(rejectedOnly.getRejectionSummary());
        assertEquals(2, rejectedOnly.getRejectionSummary().getTotalRejected());
        assertEquals(2, rejectedOnly.getRejectionSummary().getReviewedCount());
        assertEquals(2, rejectedOnly.getRejectionSummary().getReasonTagCounts().get("项目 / 业务成果没讲透"));
        assertEquals(1, rejectedOnly.getRejectionSummary().getStoppedRoundCounts().get("一面（业务 / 专业面）"));
        assertEquals(2, rejectedOnly.getRejectionSummary().getRecentDigests().size());

        offer.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            assertTrue(expectJson);
            assertFalse(user.contains("13800138000"), "发往 AI 的复盘文本必须先完成本地脱敏");
            assertTrue(user.contains("漏斗转化归因方法"));
            return new com.zeqi.application.service.AiService.AiChatResult(
                    "{\"executiveSummary\":\"核心瓶颈在于项目成果量化表达不足\",\"commonPatterns\":[\"连续两次因项目成果未讲透止步\"],\"priorityActions\":[\"用 STAR 梳理 2 个核心转化案例\"],\"questionDrills\":[\"演练漏斗转化与大促 ROI 追问\"]}",
                    "", "mock-model", 120, 80, 200, 40L);
        });
        AiRejectionInsightDto insight = offer.generateAiRejectionInsight(null);
        assertEquals(2, insight.getSampleCount());
        assertEquals("核心瓶颈在于项目成果量化表达不足", insight.getExecutiveSummary());
        assertEquals(1, insight.getCommonPatterns().size());
        assertEquals(1, insight.getPriorityActions().size());
        assertEquals(1, insight.getQuestionDrills().size());
    }

    private static OfferJobRef offerRef(BossJobDataEntity job, long trackId) {
        return OfferJobRef.builder().platform("boss").jobId(job.getId()).trackId(trackId).build();
    }

    private static byte[] samplePng() {
        return new byte[]{(byte) 0x89, 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A, 0x00, 0x00, 0x00, 0x0D};
    }

    private static SqlSessionTemplate m3Database(Path tempDir) {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("m3-decision.db").toAbsolutePath().toString().replace('\\', '/'));
        new ScoringSchemaInitializer(ds).ensureSchema();
        MybatisConfiguration config = new MybatisConfiguration();
        config.setMapUnderscoreToCamelCase(true);
        config.setEnvironment(new Environment("m3-test", new SpringManagedTransactionFactory(), ds));
        config.addMapper(JobIntelLogMapper.class);
        config.addMapper(JobEvaluationHistoryMapper.class);
        config.addMapper(JobEvaluationMapper.class);
        config.addMapper(JobApplicationTrackerMapper.class);
        return new SqlSessionTemplate(new MybatisSqlSessionFactoryBuilder().build(config));
    }

    private static BossJobDataEntity sampleJob(long id, String company, String title, String salary, String location) {
        BossJobDataEntity j = new BossJobDataEntity();
        j.setId(id);
        j.setEncryptId("m3-job-" + id);
        j.setCompanyName(company);
        j.setJobName(title);
        j.setSalary(salary);
        j.setLocation(location);
        j.setObservationStatus(BossService.OBS_ACTIVE);
        j.setDeliveryStatus("已投递");
        j.setFirstSeenAt(LocalDateTime.now().minusDays(3));
        return j;
    }

    private static PlatformJobAdapter mockBossAdapter(BossJobDataEntity... jobs) {
        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        when(adapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        List<BossJobDataEntity> list = Arrays.asList(jobs);
        when(adapter.listAllJobs()).thenReturn(list.stream().map(CanonicalJob::fromBossEntity).toList());
        for (BossJobDataEntity j : list) {
            when(adapter.getJobById(j.getId())).thenReturn(CanonicalJob.fromBossEntity(j));
        }
        return adapter;
    }

    private static DimensionScore unknownDim(String key, String label) {
        return DimensionScore.builder().key(key).label(label).status(ScoringModels.STATUS_UNKNOWN).confidence("UNKNOWN").build();
    }

    private static DimensionScore scoredDim(String key, String label, double score) {
        return DimensionScore.builder().key(key).label(label).status(ScoringModels.STATUS_SCORED).score(score).confidence("HIGH").build();
    }

    private static JobEvaluationEntity mockEvaluation(
            BossJobDataEntity job, double total, String grade, double coverage,
            Map<String, DimensionScore> dims, List<RedFlagDto> redFlags, LocalDateTime analyzedAt
    ) throws Exception {
        com.fasterxml.jackson.databind.ObjectMapper mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        JobEvaluationEntity e = new JobEvaluationEntity();
        e.setPlatform("boss");
        e.setSourceRowId(job.getId());
        e.setJobKey(BossService.buildBossJobKey(job));
        e.setCompanyName(job.getCompanyName());
        e.setEvalStage(ScoringModels.STAGE_AI_DEEP);
        e.setTrackId(1L);
        e.setTotalScore(total);
        e.setGrade(grade);
        e.setCoverageRatio(coverage);
        e.setDimensionScoresJson(mapper.writeValueAsString(dims));
        e.setRedFlagsJson(mapper.writeValueAsString(redFlags));
        e.setAnalyzedAt(analyzedAt);
        e.setCreatedAt(analyzedAt);
        e.setUpdatedAt(analyzedAt);
        return e;
    }
}
