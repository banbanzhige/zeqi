package com.zeqi.application.scoring;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.MarketInsightModels.MarketInsightResponse;
import com.zeqi.application.scoring.dto.MarketInsightModels.VacancyLifecycleSummary;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.DimensionScore;
import com.zeqi.application.scoring.dto.ScoringModels.JobChangeItemDto;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.boss.Boss;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class JobFreshnessAndRescanTest {

    @Test
    void diffEngineCapturesSalaryUpRelaxedRequirementsJdRewriteAndLifecycleChanges() {
        LocalDateTime t = LocalDateTime.of(2026, 11, 26, 10, 0);

        BossJobDataEntity before = new BossJobDataEntity();
        before.setId(10L);
        before.setEncryptId("e10");
        before.setEncryptUserId("u10");
        before.setCompanyName("未来科技");
        before.setJobName("AI产品经理");
        before.setSalary("10-15K");
        before.setExperience("5-10年");
        before.setDegree("硕士");
        before.setHrActiveStatus("2月内活跃");
        before.setObservationStatus(BossService.OBS_UNSEEN_RECENTLY);
        before.setJobDescription("负责企业级大模型应用规划，要求具备5年以上B端产品架构经验及丰富团队管理背景。");

        BossJobDataEntity after = new BossJobDataEntity();
        after.setId(10L);
        after.setEncryptId("e10");
        after.setEncryptUserId("u10");
        after.setCompanyName("未来科技");
        after.setJobName("AI产品经理");
        after.setSalary("12-18K");
        after.setExperience("3-5年");
        after.setDegree("本科");
        after.setHrActiveStatus("刚刚活跃");
        after.setObservationStatus(BossService.OBS_ACTIVE);
        after.setJobDescription("负责智能体 Agent 与 RAG 知识库产品落地，欢迎有实际项目演示的同学沟通，放宽管理经验要求，支持快速推进面试流程与期权激励。");

        List<JobChangeItemDto> diffs = JobChangeLogService.computeBossDiffs(before, after, t);
        List<String> types = diffs.stream().map(JobChangeItemDto::getChangeType).toList();

        assertTrue(types.contains(JobChangeLogService.TYPE_SALARY_UP), "应识别涨薪");
        assertEquals(2, types.stream().filter(JobChangeLogService.TYPE_REQ_RELAXED::equals).count(), "应分别识别经验与学历放宽");
        assertTrue(types.contains(JobChangeLogService.TYPE_JD_UPDATED), "应识别 JD 实质改写");
        assertTrue(types.contains(JobChangeLogService.TYPE_HR_WARMED), "应识别 HR 活跃升温");
        assertTrue(types.contains(JobChangeLogService.TYPE_REOPENED), "应识别沉寂后重启");

        // 空白微调不应误报 JD 改写
        BossJobDataEntity sameJd = new BossJobDataEntity();
        sameJd.setId(10L);
        sameJd.setEncryptId("e10");
        sameJd.setEncryptUserId("u10");
        sameJd.setObservationStatus(before.getObservationStatus());
        sameJd.setJobDescription("  " + before.getJobDescription() + "  \n");
        assertTrue(JobChangeLogService.computeBossDiffs(before, sameJd, t).isEmpty());
    }

    @Test
    void onlyPositiveHrActivityExpires() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 26, 10, 0);
        // 刚刚活跃 / 今日活跃：0~1天保原态，1~3天自然降级为 3日内活跃，3~7天降级为 本周活跃，超7天过期
        for (String status : List.of("刚刚活跃", "今日活跃")) {
            assertEquals(status, BossService.recentHrStatus(status, now.minusDays(1), now));
            assertEquals("3日内活跃", BossService.recentHrStatus(status, now.minusDays(1).minusMinutes(1), now));
            assertEquals("3日内活跃", BossService.recentHrStatus(status, now.minusDays(3), now));
            assertEquals("本周活跃", BossService.recentHrStatus(status, now.minusDays(3).minusMinutes(1), now));
            assertEquals("本周活跃", BossService.recentHrStatus(status, now.minusDays(7), now));
            assertEquals("", BossService.recentHrStatus(status, now.minusDays(7).minusMinutes(1), now));
            assertEquals("", BossService.recentHrStatus(status, null, now));
        }

        // 3日内活跃：0~3天保原态，3~7天自然降级为 本周活跃，超7天过期
        assertEquals("3日内活跃", BossService.recentHrStatus("3日内活跃", now.minusDays(3), now));
        assertEquals("本周活跃", BossService.recentHrStatus("3日内活跃", now.minusDays(3).minusMinutes(1), now));
        assertEquals("本周活跃", BossService.recentHrStatus("3日内活跃", now.minusDays(7), now));
        assertEquals("", BossService.recentHrStatus("3日内活跃", now.minusDays(7).minusMinutes(1), now));
        assertEquals("", BossService.recentHrStatus("3日内活跃", null, now));

        // 本周活跃：0~7天有效，超7天过期
        assertEquals("本周活跃", BossService.recentHrStatus("本周活跃", now.minusDays(7), now));
        assertEquals("", BossService.recentHrStatus("本周活跃", now.minusDays(7).minusMinutes(1), now));
        assertEquals("", BossService.recentHrStatus("本周活跃", null, now));

        // 已观测到的偏冷状态不因超期而抹除，且不计入近期活跃
        for (String status : List.of("5月内活跃", "近一月活跃", "半年前活跃", "1年前活跃", "很久未活跃")) {
            assertEquals(status, BossService.recentHrStatus(status, now.minusDays(40), now));
            assertEquals(status, BossService.recentHrStatus(status, null, now));
            assertFalse(MarketInsightService.isActiveHrStatus(status));
        }

        // isExpiredPositiveHrStatus 精准区分“7日内有效”与“观测超期需复扫”
        BossJobDataEntity fresh = new BossJobDataEntity();
        fresh.setHrActiveStatus("刚刚活跃");
        fresh.setHrStatusObservedAt(now.minusDays(2));
        assertFalse(BossService.isExpiredPositiveHrStatus(fresh, now));
        assertTrue(MarketInsightService.isActiveHrStatus(BossService.recentHrStatus(fresh, now)));

        BossJobDataEntity expired = new BossJobDataEntity();
        expired.setHrActiveStatus("刚刚活跃");
        expired.setHrStatusObservedAt(now.minusDays(8));
        assertTrue(BossService.isExpiredPositiveHrStatus(expired, now));
        assertFalse(MarketInsightService.isActiveHrStatus(BossService.recentHrStatus(expired, now)));
    }

    @Test
    void tenthFreshnessDimensionScoresFreshHotHigherThanZombieAndBoostsOnSalaryUp() {
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 26, 10, 0);

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .homeCity("南宁")
                .targetRoles(List.of("AI产品经理"))
                .coreSkills(List.of("AI"))
                .expectedSalaryMinK(10)
                .expectedSalaryMaxK(18)
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();

        String normalJd = "负责 AI 产品规划、大模型应用落地与跨部门项目推进，周末双休并缴纳五险一金，团队氛围务实。";

        BossJobDataEntity freshHot = new BossJobDataEntity();
        freshHot.setEncryptId("fresh");
        freshHot.setEncryptUserId("u1");
        freshHot.setJobName("AI产品经理");
        freshHot.setSalary("12-16K");
        freshHot.setLocation("南宁");
        freshHot.setHrActiveStatus("刚刚活跃");
        freshHot.setHrStatusObservedAt(now);
        freshHot.setJobDescription(normalJd);
        freshHot.setFirstSeenAt(now.minusDays(1));
        freshHot.setLastSeenAt(now);

        BossJobDataEntity zombie = new BossJobDataEntity();
        zombie.setEncryptId("zombie");
        zombie.setEncryptUserId("u2");
        zombie.setJobName("AI产品经理");
        zombie.setSalary("12-16K");
        zombie.setLocation("南宁");
        zombie.setHrActiveStatus("半年前活跃");
        zombie.setHrStatusObservedAt(now.minusDays(8));
        zombie.setJobDescription(normalJd);
        zombie.setFirstSeenAt(now.minusDays(45));
        zombie.setLastSeenAt(now);

        JobEvaluationEntity evalFresh = scoring.evaluateSingleBossJob(freshHot, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        JobEvaluationEntity evalZombie = scoring.evaluateSingleBossJob(zombie, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);

        Map<String, DimensionScore> freshDims = PreScreenScoringService.parseDimensions(evalFresh.getDimensionScoresJson());
        Map<String, DimensionScore> zombieDims = PreScreenScoringService.parseDimensions(evalZombie.getDimensionScoresJson());

        assertEquals(10, freshDims.size(), "评分引擎应完整输出 10 个维度");
        assertEquals(ScoringModels.AXIS_OBJECTIVE, freshDims.get(ScoringModels.DIM_JOB_FRESHNESS).getAxis(), "岗位新鲜度应归属客观轴 B 轴");
        assertEquals(5, ScoringModels.SUBJECTIVE_KEYS.size(), "A 轴主观维度应为 5 维");
        assertEquals(5, ScoringModels.OBJECTIVE_KEYS.size(), "B 轴客观维度应为 5 维");
        assertTrue(freshDims.get(ScoringModels.DIM_JOB_FRESHNESS).getScore() > 90.0);
        assertTrue(zombieDims.get(ScoringModels.DIM_JOB_FRESHNESS).getScore() < 30.0);
        assertTrue(evalFresh.getTotalScore() > evalZombie.getTotalScore());
        assertEquals("ZOMBIE_RISK", BossRecommendationService.evaluateVacancyStage(zombie, 45L, now).code());
        // 新鲜度开启权重时，不再在 riskPenalty 对 HR 长期不活跃重复扣分
        assertEquals(0.0, evalZombie.getRiskPenalty());

        // 近期涨薪 + 门槛放宽应显著抬高长挂岗位的新鲜度分数
        BossJobDataEntity longActive = new BossJobDataEntity();
        longActive.setEncryptId("long");
        longActive.setEncryptUserId("u3");
        longActive.setJobName("AI产品经理");
        longActive.setSalary("14-18K");
        longActive.setHrActiveStatus("今日活跃");
        longActive.setHrStatusObservedAt(now);
        longActive.setJobDescription(normalJd);
        longActive.setFirstSeenAt(now.minusDays(25));
        longActive.setLastSeenAt(now);

        JobChangeItemDto salaryUp = JobChangeItemDto.builder().changeType(JobChangeLogService.TYPE_SALARY_UP).build();
        JobEvaluationEntity evalBase = scoring.evaluateSingleBossJob(longActive, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        JobEvaluationEntity evalBoosted = scoring.evaluateSingleBossJob(longActive, profile, Set.of(), Set.of(), Set.of(), null, List.of(salaryUp), now);
        double baseFreshScore = PreScreenScoringService.parseDimensions(evalBase.getDimensionScoresJson()).get(ScoringModels.DIM_JOB_FRESHNESS).getScore();
        double boostedFreshScore = PreScreenScoringService.parseDimensions(evalBoosted.getDimensionScoresJson()).get(ScoringModels.DIM_JOB_FRESHNESS).getScore();
        assertTrue(boostedFreshScore >= baseFreshScore + 10.0, "复扫捕获涨薪应抬升岗位新鲜度分");

        Map<String, Double> weightsWithoutFreshness = new LinkedHashMap<>(profile.getWeights());
        weightsWithoutFreshness.put(ScoringModels.DIM_JOB_FRESHNESS, 0.0);
        profile.setWeights(weightsWithoutFreshness);
        JobEvaluationEntity evalWithoutFreshness = scoring.evaluateSingleBossJob(
                zombie, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        assertEquals(10.0, evalWithoutFreshness.getRiskPenalty(), "0 星仍保留长期不活跃的兜底扣分");

        longActive.setFirstSeenAt(now.minusDays(35));
        longActive.setHrStatusObservedAt(now.minusDays(4));
        assertEquals("本周活跃", BossService.recentHrStatus(longActive, now));
        assertEquals(0.0, scoring.evaluateSingleBossJob(
                longActive, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now).getRiskPenalty());
        longActive.setHrActiveStatus("本月活跃");
        assertEquals(6.0, scoring.evaluateSingleBossJob(
                longActive, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now).getRiskPenalty());
    }

    @Test
    void twoTierLowRiskRescanDecisionsRespectCooldownBudgetChangesAndClosedJobs() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 26, 10, 0);
        Set<String> highGrades = Set.of("e_sa:u1");

        // 1. 纯新岗位 -> 点详情
        assertEquals(Boss.CardScanAction.FETCH_DETAIL_NEW, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, null, null, highGrades, 0, 15, 0, 150, 24, now));

        // 2. 已忽略或已投递老岗 -> 永远 0 点击仅列表刷新
        BossJobDataEntity ignored = new BossJobDataEntity();
        ignored.setEncryptId("e_ign");
        ignored.setUserIgnored(1);
        assertEquals(Boss.CardScanAction.LIST_ONLY_REFRESH, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, ignored, null, highGrades, 0, 15, 0, 150, 24, now));

        // 3. 冷却期内的 S/A 岗（12h 前刚拉过详情且列表无变化）-> 0 点击列表刷新
        BossJobDataEntity saRecent = new BossJobDataEntity();
        saRecent.setEncryptId("e_sa");
        saRecent.setEncryptUserId("u1");
        saRecent.setSalary("10-15K");
        saRecent.setExperience("3-5年");
        saRecent.setDegree("本科");
        saRecent.setDeliveryStatus("未投递");
        saRecent.setLastDetailFetchedAt(now.minusHours(12));
        Boss.ListCardSnapshot unchangedSnap = new Boss.ListCardSnapshot("e_sa", "u1", "AI产品", "10-15K", "3-5年", "本科", null, null, null);
        assertEquals(Boss.CardScanAction.LIST_ONLY_REFRESH, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, saRecent, unchangedSnap, highGrades, 0, 15, 0, 150, 24, now));

        // 4. 列表层捕获薪资变化 -> 立即点详情核对（即使在 24h 冷却期内！）
        Boss.ListCardSnapshot salaryChangedSnap = new Boss.ListCardSnapshot("e_sa", "u1", "AI产品", "12-18K", "3-5年", "本科", null, null, null);
        assertEquals(Boss.CardScanAction.FETCH_DETAIL_CHANGED, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, saRecent, salaryChangedSnap, highGrades, 0, 15, 0, 150, 24, now));

        // 5. 冷却期已过（30h 前）的 S/A 岗 -> 在预算内抽检详情；预算用尽后退化为 0 点击
        saRecent.setLastDetailFetchedAt(now.minusHours(30));
        assertEquals(Boss.CardScanAction.FETCH_DETAIL_COOLDOWN_EXPIRED, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, saRecent, unchangedSnap, highGrades, 5, 15, 10, 150, 24, now));
        assertEquals(Boss.CardScanAction.LIST_ONLY_REFRESH, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, saRecent, unchangedSnap, highGrades, 15, 15, 10, 150, 24, now));

        // 6. 普通 B/C 级老岗即使过冷却期，列表无变化也保持 0 点击
        BossJobDataEntity lowGrade = new BossJobDataEntity();
        lowGrade.setEncryptId("e_b");
        lowGrade.setEncryptUserId("u2");
        lowGrade.setDeliveryStatus("未投递");
        lowGrade.setLastDetailFetchedAt(now.minusHours(48));
        assertEquals(Boss.CardScanAction.LIST_ONLY_REFRESH, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, lowGrade, null, highGrades, 0, 15, 0, 150, 24, now));

        // 6.5 平台收藏但尚缺 JD 正文的在招岗 -> 定时监控在预算内应顺带补抓详情；补齐 JD 后恢复 0 点击
        BossJobDataEntity favMissingJd = new BossJobDataEntity();
        favMissingJd.setEncryptId("e_fav_nojd");
        favMissingJd.setEncryptUserId("u3");
        favMissingJd.setDeliveryStatus("未投递");
        favMissingJd.setIsPlatformFavorite(1);
        assertEquals(Boss.CardScanAction.FETCH_DETAIL_FALLBACK, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, favMissingJd, null, highGrades, 0, 15, 0, 150, 24, now));
        assertEquals(Boss.CardScanAction.LIST_ONLY_REFRESH, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, favMissingJd, null, highGrades, 15, 15, 0, 150, 24, now));
        favMissingJd.setJobDescription("已补齐完整职位描述正文");
        assertEquals(Boss.CardScanAction.LIST_ONLY_REFRESH, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, favMissingJd, null, highGrades, 0, 15, 0, 150, 24, now));

        // 7. 已停招岗位意外重新出现在活跃搜索列表 -> 预算内核实是否重启
        BossJobDataEntity closed = new BossJobDataEntity();
        closed.setEncryptId("e_closed");
        closed.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        assertEquals(Boss.CardScanAction.FETCH_DETAIL_REOPENED, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, closed, null, highGrades, 0, 15, 0, 150, 24, now));
    }

    @Test
    void marketInsightsComputesVacancyLifecycleAndClosedVacancyDays() {
        MarketInsightService svc = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 26, 10, 0);

        BossJobDataEntity closed = new BossJobDataEntity();
        closed.setId(1L);
        closed.setEncryptId("c1");
        closed.setEncryptUserId("u1");
        closed.setJobName("已招满岗位");
        closed.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        closed.setFirstSeenAt(now.minusDays(9));
        closed.setClosedAt(now);

        BossJobDataEntity fresh = new BossJobDataEntity();
        fresh.setId(2L);
        fresh.setEncryptId("f1");
        fresh.setEncryptUserId("u2");
        fresh.setJobName("新出热岗");
        fresh.setHrActiveStatus("刚刚活跃");
        fresh.setFirstSeenAt(now.minusDays(1));
        fresh.setLastSeenAt(now);

        MarketInsightResponse resp = svc.analyzeJobs(
                List.of(closed, fresh), null,
                null, null, null, null, null, null, null,
                false, 0, true, now
        );
        VacancyLifecycleSummary lifecycle = resp.getVacancyLifecycle();
        assertNotNull(lifecycle);
        assertEquals(1, lifecycle.getClosedJobCount());
        assertEquals(10.0, lifecycle.getAvgClosedVacancyDays());
    }

    @Test
    void baselineJobsAreDistinguishedFromTrueIncrementalNewJobsAndRespectPlatformLatestTag() {
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 26, 10, 0);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .homeCity("南宁")
                .targetRoles(List.of("AI产品经理"))
                .coreSkills(List.of("AI"))
                .expectedSalaryMinK(10)
                .expectedSalaryMaxK(18)
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();
        String normalJd = "负责 AI 产品规划、大模型应用落地与跨部门项目推进，周末双休并缴纳五险一金，团队氛围务实。";

        // 1. 首批建库基线岗（招聘中）-> 基线追踪，且不虚高打成 98 分
        BossJobDataEntity baselineNormal = new BossJobDataEntity();
        baselineNormal.setEncryptId("b1");
        baselineNormal.setEncryptUserId("u1");
        baselineNormal.setJobName("AI产品经理");
        baselineNormal.setSalary("12-16K");
        baselineNormal.setRecruitmentStatus("招聘中");
        baselineNormal.setHrActiveStatus("刚刚活跃");
        baselineNormal.setHrStatusObservedAt(now);
        baselineNormal.setJobDescription(normalJd);
        baselineNormal.setIsBaseline(1);
        baselineNormal.setFirstSeenAt(now.minusDays(1));
        baselineNormal.setLastSeenAt(now);

        // 2. 首批建库基线岗，但平台原生标注「最新」-> 认可为新出热岗
        BossJobDataEntity baselineMarkedLatest = new BossJobDataEntity();
        baselineMarkedLatest.setEncryptId("b2");
        baselineMarkedLatest.setEncryptUserId("u2");
        baselineMarkedLatest.setJobName("AI产品经理");
        baselineMarkedLatest.setSalary("12-16K");
        baselineMarkedLatest.setRecruitmentStatus("最新");
        baselineMarkedLatest.setHrActiveStatus("刚刚活跃");
        baselineMarkedLatest.setHrStatusObservedAt(now);
        baselineMarkedLatest.setJobDescription(normalJd);
        baselineMarkedLatest.setIsBaseline(1);
        baselineMarkedLatest.setFirstSeenAt(now.minusDays(1));
        baselineMarkedLatest.setLastSeenAt(now);

        // 3. 建库后增量新冒出的岗位 -> 真正新出热岗
        BossJobDataEntity trueNew = new BossJobDataEntity();
        trueNew.setEncryptId("n1");
        trueNew.setEncryptUserId("u3");
        trueNew.setJobName("AI产品经理");
        trueNew.setSalary("12-16K");
        trueNew.setRecruitmentStatus("招聘中");
        trueNew.setHrActiveStatus("刚刚活跃");
        trueNew.setHrStatusObservedAt(now);
        trueNew.setJobDescription(normalJd);
        trueNew.setIsBaseline(0);
        trueNew.setFirstSeenAt(now.minusDays(1));
        trueNew.setLastSeenAt(now);

        assertEquals("BASELINE", com.zeqi.application.scoring.service.BossRecommendationService
                .evaluateVacancyStage(baselineNormal, 2L, now).code());
        assertEquals("FRESH_HOT", com.zeqi.application.scoring.service.BossRecommendationService
                .evaluateVacancyStage(baselineMarkedLatest, 2L, now).code());
        assertEquals("FRESH_HOT", com.zeqi.application.scoring.service.BossRecommendationService
                .evaluateVacancyStage(trueNew, 2L, now).code());

        double scoreBase = PreScreenScoringService.parseDimensions(
                scoring.evaluateSingleBossJob(baselineNormal, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now).getDimensionScoresJson()
        ).get(ScoringModels.DIM_JOB_FRESHNESS).getScore();
        double scoreLatest = PreScreenScoringService.parseDimensions(
                scoring.evaluateSingleBossJob(baselineMarkedLatest, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now).getDimensionScoresJson()
        ).get(ScoringModels.DIM_JOB_FRESHNESS).getScore();
        double scoreNew = PreScreenScoringService.parseDimensions(
                scoring.evaluateSingleBossJob(trueNew, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now).getDimensionScoresJson()
        ).get(ScoringModels.DIM_JOB_FRESHNESS).getScore();

        assertTrue(scoreNew >= scoreBase + 15.0, "真正增量新岗的新鲜度分应明显高于原发布日未知的基线存量");
        assertTrue(scoreLatest >= scoreBase + 10.0, "平台原生标「最新」的基线岗应享有新鲜度加分");

        // 4. 关键词冷启动基线扫描判定逻辑
        assertTrue(Boss.isBaselineKeywordScan(0, 30, 0), "空库首次扫描应判定为基线");
        assertTrue(Boss.isBaselineKeywordScan(40, 30, 0), "换新词零重合应判定为新词冷启动基线");
        assertTrue(Boss.isBaselineKeywordScan(40, 30, 2), "30张仅2张偶然重合(<15%)应判定为新词冷启动基线");
        assertFalse(Boss.isBaselineKeywordScan(40, 30, 22), "高重合复扫应判定为增量复扫");
    }

    @Test
    void monitorBudgetAndKnownRecruiterMatchingAreConservative() {
        Map<String, BossJobDataEntity> known = new LinkedHashMap<>();
        BossJobDataEntity a = new BossJobDataEntity();
        a.setEncryptId("same");
        a.setEncryptUserId("a");
        BossJobDataEntity b = new BossJobDataEntity();
        b.setEncryptId("same");
        b.setEncryptUserId("b");
        known.put(BossService.buildBossJobKey(a), a);
        known.put(BossService.buildBossJobKey(b), b);
        var card = new Boss.ListCardSnapshot("same", "b", "Java", null, null, null, null, null, null);
        assertSame(b, Boss.matchListObservation("same", card, known));
        assertNull(Boss.matchListObservation("same", null, known));
        assertFalse(Boss.hasDetailBudget(2, 14, 15, 149, 150));
        assertEquals(Boss.CardScanAction.DEFER_DETAIL, Boss.decideCardScanAction(
                Boss.ExecutionMode.MONITOR_SCAN, null, card, Set.of(), 14, 15, 150, 150, 24, LocalDateTime.now()));
    }

    @Test
    void persistentBudgetAndDetailChangeRollbackOnSQLite(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        org.sqlite.SQLiteDataSource ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dir.resolve("p2.db") + "?busy_timeout=300&journal_mode=WAL");
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        jdbc.execute("""
                CREATE TABLE boss_data (
                  id INTEGER PRIMARY KEY, encrypt_id TEXT, encrypt_user_id TEXT, company_name TEXT,
                  job_name TEXT, salary TEXT, experience TEXT, degree TEXT, job_description TEXT,
                  hr_active_status TEXT, recruitment_status TEXT, created_at TEXT, updated_at TEXT, company_address TEXT
                )
                """);
        new com.zeqi.application.scoring.service.ScoringSchemaInitializer(ds).ensureSchema();
        BossService service = new BossService(null, null, null, null, null, ds);
        java.time.LocalDate day = java.time.LocalDate.of(2026, 11, 26);
        assertTrue(service.reserveDetailAttempt(day, 2));
        assertTrue(service.reserveDetailAttempt(day, 2));
        BossService restarted = new BossService(null, null, null, null, null, ds);
        assertFalse(restarted.reserveDetailAttempt(day, 2));
        assertTrue(restarted.reserveDetailAttempt(day.plusDays(1), 2));
        assertEquals(2, restarted.detailAttempts(day));

        jdbc.update("""
                INSERT INTO boss_data(id, encrypt_id, encrypt_user_id, company_name, job_name, salary, recruitment_status, company_address)
                VALUES (1, 'posting', 'hr', 'Company', 'Developer', '10-15K', '招聘中', 'Office')
                """);
        var changes = new JobChangeLogService(ds);
        var fresh = new BossJobDataEntity();
        fresh.setEncryptId("posting");
        fresh.setEncryptUserId("hr");
        fresh.setSalary("30-35K");
        fresh.setRecruitmentStatus("招聘中");
        LocalDateTime now = day.atTime(11, 0);
        jdbc.execute("""
                CREATE TRIGGER reject_test_change BEFORE INSERT ON job_change_log
                BEGIN SELECT RAISE(ABORT,'fixture'); END
                """);
        assertThrows(org.springframework.dao.DataAccessException.class,
                () -> restarted.recordBossJobDetailObservationWithDiff(fresh, changes, now));
        assertEquals("10-15K", jdbc.queryForObject("SELECT salary FROM boss_data WHERE id=1", String.class));
        assertEquals(0, jdbc.queryForObject("SELECT COUNT(*) FROM job_change_log", Integer.class));

        jdbc.execute("DROP TRIGGER reject_test_change");
        assertEquals(1, restarted.recordBossJobDetailObservationWithDiff(fresh, changes, now).size());
        assertEquals("30-35K", jdbc.queryForObject("SELECT salary FROM boss_data WHERE id=1", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM job_change_log", Integer.class));
        assertTrue(restarted.updateObservationStatus(1L, BossService.OBS_CLOSED_CONFIRMED));
        assertTrue(restarted.recordBossJobDetailObservationWithDiff(fresh, changes, now.plusHours(1)).isEmpty());
        assertEquals(1, jdbc.queryForObject("SELECT user_archived FROM boss_data WHERE id=1", Integer.class));
        jdbc.update("UPDATE boss_data SET longitude=108, latitude=22, geo_source='BOSS_RAW' WHERE id=1");
        assertFalse(restarted.updateBossJobGeoById(1L, "Office", 108.3, 22.5, "", "AMAP_GEOCODE"));
    }

    @Test
    void oldPublishedAtDemotesFreshnessEvenWhenNewlyDiscovered() {
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 12, 24, 15, 0);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .homeCity("北京")
                .targetRoles(List.of("综合行政"))
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();

        BossJobDataEntity oldSoe = new BossJobDataEntity();
        oldSoe.setEncryptId("iguopin:old-1");
        oldSoe.setCompanyName("某国有企业");
        oldSoe.setJobName("综合行政专员");
        oldSoe.setLocation("北京");
        oldSoe.setJobDescription("负责日常行政管理与文档整理，周末双休，五险一金。");
        oldSoe.setFirstSeenAt(now);
        oldSoe.setLastSeenAt(now);
        oldSoe.setPublishedAt(now.minusDays(210));

        BossJobDataEntity freshSoe = new BossJobDataEntity();
        freshSoe.setEncryptId("iguopin:new-1");
        freshSoe.setCompanyName("某国有企业");
        freshSoe.setJobName("综合行政专员");
        freshSoe.setLocation("北京");
        freshSoe.setJobDescription("负责日常行政管理与文档整理，周末双休，五险一金。");
        freshSoe.setFirstSeenAt(now);
        freshSoe.setLastSeenAt(now);
        freshSoe.setPublishedAt(now.minusDays(2));

        JobEvaluationEntity evalOld = scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_SOE, oldSoe, profile, BossService.BlacklistSnapshot.EMPTY, null, List.of(), now);
        JobEvaluationEntity evalFresh = scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_SOE, freshSoe, profile, BossService.BlacklistSnapshot.EMPTY, null, List.of(), now);

        DimensionScore oldDim = PreScreenScoringService.parseDimensions(evalOld.getDimensionScoresJson())
                .get(ScoringModels.DIM_JOB_FRESHNESS);
        DimensionScore freshDim = PreScreenScoringService.parseDimensions(evalFresh.getDimensionScoresJson())
                .get(ScoringModels.DIM_JOB_FRESHNESS);

        assertEquals(20.0, oldDim.getScore(), "发布 210 天的陈年旧岗不得被当成 90 分新岗");
        assertTrue(oldDim.getReason().contains("陈年旧岗"), "应标明原发布时间过久: " + oldDim.getReason());
        assertEquals(90.0, freshDim.getScore(), "2 天内新发布岗位应保持高新鲜度");
        assertTrue(evalFresh.getTotalScore() > evalOld.getTotalScore());

        // 发布时间早于发现时间 2 小时，同一天 9 点/11 点/13 点必须稳定一致，不得随整天截断反复跳变
        LocalDateTime publishedAt = LocalDateTime.of(2026, 5, 28, 10, 0);
        BossJobDataEntity sameDayDiscovered = new BossJobDataEntity();
        sameDayDiscovered.setEncryptId("iguopin:stable-1");
        sameDayDiscovered.setCompanyName("某国有企业");
        sameDayDiscovered.setJobName("综合行政专员");
        sameDayDiscovered.setLocation("北京");
        sameDayDiscovered.setJobDescription("负责日常行政管理与文档整理，周末双休，五险一金。");
        sameDayDiscovered.setPublishedAt(publishedAt);
        sameDayDiscovered.setFirstSeenAt(publishedAt.plusHours(2));
        sameDayDiscovered.setLastSeenAt(publishedAt.plusHours(2));
        for (int hour : List.of(9, 11, 13)) {
            LocalDateTime ref = LocalDateTime.of(2026, 12, 24, hour, 0);
            JobEvaluationEntity eval = scoring.evaluateSingleJob(
                    ScoringModels.PLATFORM_SOE, sameDayDiscovered, profile, BossService.BlacklistSnapshot.EMPTY, null, List.of(), ref);
            double score = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson())
                    .get(ScoringModels.DIM_JOB_FRESHNESS).getScore();
            assertEquals(20.0, score, "同一天 " + hour + " 点的新鲜度评分应稳定为 20.0");
        }
    }
}
