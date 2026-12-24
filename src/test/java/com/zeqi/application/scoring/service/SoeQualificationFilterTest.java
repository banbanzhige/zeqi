package com.zeqi.application.scoring.service;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.service.BossService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.*;

class SoeQualificationFilterTest {
    @Test
    void professionFilterIgnoresDutiesAndRespectsUnrestrictedMajors() {
        var job = new BossJobDataEntity();
        job.setJobName("设备采购专员");
        job.setJobDescription("负责计算机设备采购");
        job.setMajorRequirements("仅限会计学");
        assertFalse(BossRecommendationService.matchesSoeFilters(job, null, null, "计算机", false, LocalDateTime.now()));
        assertTrue(BossRecommendationService.matchesSoeFilters(job, null, null, "会计学", false, LocalDateTime.now()));
        job.setMajorRequirements("专业不限");
        assertTrue(BossRecommendationService.matchesSoeFilters(job, null, null, "计算机", false, LocalDateTime.now()));
    }

    @Test
    void specificEducationAlternativesAndExplicitNoRequirementAreRespected() {
        var job = new BossJobDataEntity();
        job.setJobName("博士后管理专员");
        job.setDegree("学历不限");
        assertEquals("学历不限", PreScreenScoringService.effectiveJobDegree(job));
        assertEquals(0, PreScreenScoringService.compareJobDegreeToUserDegree("本科或硕士", "本科"));
        assertEquals(1, PreScreenScoringService.compareJobDegreeToUserDegree("硕士研究生及以上学历", "本科"));
    }

    @Test
    void hardDegreeThresholdInJdOverridesPlaceholderUnrestrictedWithoutPenalizingSoftPreference() {
        var counselor = new BossJobDataEntity();
        counselor.setJobName("高校专职辅导员");
        counselor.setDegree("学历不限");
        counselor.setJobDescription("任职要求：1. 中共党员；2. 全日制硕士研究生及以上学历，并取得相应学位。");
        assertEquals("硕士", PreScreenScoringService.effectiveJobDegree(counselor));
        assertFalse(BossRecommendationService.matchesBaseFilters(counselor, null, null, null, "学历不限", null, null, null, false));
        assertTrue(BossRecommendationService.matchesBaseFilters(counselor, null, null, null, "硕士", null, null, null, false));
        assertTrue(PreScreenScoringService.compareJobDegreeToUserDegree(
                PreScreenScoringService.effectiveJobDegree(counselor), "中专") > 0);

        var softPref = new BossJobDataEntity();
        softPref.setJobName("综合服务专员");
        softPref.setDegree("学历不限");
        softPref.setJobDescription("1. 学历不限，本科及以上学历者优先考虑；2. 熟悉办公软件。");
        assertEquals("学历不限", PreScreenScoringService.effectiveJobDegree(softPref));

        var multiTier = new BossJobDataEntity();
        multiTier.setJobName("行政后勤岗");
        multiTier.setDegree("学历不限");
        multiTier.setJobDescription("要求大专及以上学历，本科优先，能适应排班。");
        assertEquals("大专", PreScreenScoringService.effectiveJobDegree(multiTier));

        var notice = new BossJobDataEntity();
        notice.setEntryType("NOTICE");
        notice.setJobName("某大学2026年公开招聘公告");
        notice.setDegree("学历不限");
        notice.setJobDescription("数据来自教育部 24365 平台，具体岗位要求详见公告附件。");
        assertEquals("", PreScreenScoringService.effectiveJobDegree(notice));
        assertFalse(BossRecommendationService.matchesBaseFilters(notice, null, null, null, "学历不限", null, null, null, false));
    }

    @Test
    void negatedAndServiceObjectDegreePhrasesNeverTriggerFalseThresholds() {
        List<String> nonThresholds = List.of(
                "不要求本科学历，有经验即可。",
                "无需具备本科及以上学历，欢迎转行者。",
                "不要求硕士及以上学历，重视实操能力。",
                "未取得本科学历也可报名，接受应往届。",
                "负责为本科及以上学历的学生提供职业咨询服务。",
                "不硬性要求本科学历，看重实际工作成果。",
                "不强制要求本科学历，能力优秀即可。",
                "本科及以上学历非必须，有相关证书即可。",
                "本科及以上学历并非必须，经验丰富者欢迎投递。",
                "本科及以上学历优先",
                "本科及以上学历（优先）",
                "本科及以上学历（非必须）",
                "本科及以上学历（非硬性要求）",
                "本科及以上学历…"
        );
        for (String jd : nonThresholds) {
            var job = new BossJobDataEntity();
            job.setJobName("综合顾问");
            job.setDegree("学历不限");
            job.setJobDescription(jd);
            assertEquals("学历不限", PreScreenScoringService.effectiveJobDegree(job),
                    "否定、服务对象或截断语境不得反向识别为学历门槛: " + jd);
        }
    }

    @Test
    void parentheticalPreferencesAndPartTimeDegreeModifiersPreserveRealHardThresholds() {
        List<String> bachelorThresholds = List.of(
                "必须具备本科及以上学历（有工作经验者优先）",
                "学历要求：本科及以上学历（有经验者优先）",
                "须具有本科学历及以上（党员优先）",
                "最低要求为非全日制本科及以上学历"
        );
        for (String jd : bachelorThresholds) {
            var job = new BossJobDataEntity();
            job.setJobName("综合岗位");
            job.setDegree("学历不限");
            job.setJobDescription(jd);
            assertEquals("本科", PreScreenScoringService.effectiveJobDegree(job),
                    "括号内优先条件或非全日制定语不得吞掉真实本科硬门槛: " + jd);
        }
    }

    @Test
    void conjunctiveDegreesPickHigherThresholdAndMixedNoticesDoNotLeakSingleThreshold() {
        var dualReq = new BossJobDataEntity();
        dualReq.setJobName("青年研究员");
        dualReq.setDegree("学历不限");
        dualReq.setJobDescription("须取得本科学历，且具有博士学位。");
        assertEquals("博士", PreScreenScoringService.effectiveJobDegree(dualReq));

        var postdoc = new BossJobDataEntity();
        postdoc.setJobName("2027届博士后研究岗");
        postdoc.setDegree("");
        postdoc.setJobDescription("第一学历须为全日制本科，具备独立科研能力。");
        assertEquals("博士", PreScreenScoringService.effectiveJobDegree(postdoc));

        var altReq = new BossJobDataEntity();
        altReq.setJobName("软件工程师");
        altReq.setDegree("学历不限");
        altReq.setJobDescription("要求本科或硕士及以上学历。");
        assertEquals("本科", PreScreenScoringService.effectiveJobDegree(altReq));

        var sameClauseAlt = new BossJobDataEntity();
        sameClauseAlt.setJobName("综合技术员");
        sameClauseAlt.setDegree("学历不限");
        sameClauseAlt.setJobDescription("要求本科学历或具有大专学历。");
        assertEquals("大专", PreScreenScoringService.effectiveJobDegree(sameClauseAlt),
                "同分句内由“或”连接的替代条件应取低门槛");

        var mixedNotice = new BossJobDataEntity();
        mixedNotice.setEntryType("NOTICE");
        mixedNotice.setJobName("某集团2026年公开招聘公告");
        mixedNotice.setDegree("学历不限");
        mixedNotice.setJobDescription("行政岗要求本科学历，科研岗要求硕士学历。");
        assertEquals("", PreScreenScoringService.effectiveJobDegree(mixedNotice),
                "汇总招考公告统一不从长正文硬猜单一门槛，也不冒充学历不限");
    }

    @Test
    void autoDeliverDefersWhenDegreeVetoNeedsFullDescriptionAndReevaluatesCleanly() {
        ScoringModels.HardVetoRules vetoRules = new ScoringModels.HardVetoRules();
        vetoRules.setVetoDegreeMismatch(true);
        ScoringModels.PreferenceProfileDto collegeProfile = ScoringModels.PreferenceProfileDto.builder()
                .userDegree("大专")
                .hardVetoRules(vetoRules)
                .build();

        // 1. 截断摘要未露门槛 -> 必须暂缓自动投递，绝不放行
        var truncatedClean = new BossJobDataEntity();
        truncatedClean.setJobName("前台接待");
        truncatedClean.setDegree("学历不限");
        truncatedClean.setJobDescription("公司直签，本岗位负责前台接待…");
        List<String> deferReasons = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                truncatedClean, collegeProfile, BossService.BlacklistSnapshot.EMPTY, false);
        assertEquals(1, deferReasons.size());
        assertTrue(deferReasons.get(0).contains("岗位正文尚未获取"), "应等待完整正文再判: " + deferReasons);

        // 2. 截断摘要把“优先”截掉 -> 同样仅暂缓等待完整正文，不误判硬学历红线
        var truncatedCutOff = new BossJobDataEntity();
        truncatedCutOff.setJobName("前台接待");
        truncatedCutOff.setDegree("学历不限");
        truncatedCutOff.setJobDescription("本科及以上学历…");
        List<String> cutOffReasons = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                truncatedCutOff, collegeProfile, BossService.BlacklistSnapshot.EMPTY, false);
        assertEquals(1, cutOffReasons.size());
        assertTrue(cutOffReasons.get(0).contains("岗位正文尚未获取"), "截断摘要不得误判硬门槛: " + cutOffReasons);

        // 3. 补全完整正文后：真要求本科 -> 拦截；仅本科优先 -> 放行
        var fullHard = new BossJobDataEntity();
        fullHard.setJobName("前台接待");
        fullHard.setDegree("学历不限");
        fullHard.setJobDescription("公司直签，本岗位负责前台接待，要求本科及以上学历。");
        List<String> hardBlocked = PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                fullHard, collegeProfile, BossService.BlacklistSnapshot.EMPTY, true);
        assertTrue(hardBlocked.stream().anyMatch(r -> r.contains("学历不达标")), "补全正文后应拦截: " + hardBlocked);

        var fullSoft = new BossJobDataEntity();
        fullSoft.setJobName("前台接待");
        fullSoft.setDegree("学历不限");
        fullSoft.setJobDescription("本科及以上学历者优先，接受大专毕业生。");
        assertTrue(PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                fullSoft, collegeProfile, BossService.BlacklistSnapshot.EMPTY, true).isEmpty(), "补全为软偏好后应放行");

        // 4. 结构化已明确标“大专”的普通岗位不额外卡正文
        var explicitCollege = new BossJobDataEntity();
        explicitCollege.setJobName("行政助理");
        explicitCollege.setDegree("大专");
        explicitCollege.setJobDescription("摘要…");
        assertTrue(PreScreenScoringService.evaluateAutoDeliverBlockReasons(
                explicitCollege, collegeProfile, BossService.BlacklistSnapshot.EMPTY, false).isEmpty());
    }
}
