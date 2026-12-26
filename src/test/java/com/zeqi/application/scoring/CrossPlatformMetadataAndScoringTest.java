package com.zeqi.application.scoring;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.dto.MarketInsightModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.DimensionScore;
import com.zeqi.application.scoring.dto.ScoringModels.HardVetoRules;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.WpinPlatformJobAdapter;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.worker.boss.Boss;
import com.zeqi.worker.liepin.Liepin;
import com.zeqi.worker.wpin.WpinCollector;
import com.zeqi.worker.zhilian.ZhiLian;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class CrossPlatformMetadataAndScoringTest {

    @Test
    void remoteInterviewsAndDutiesDoNotImproveLocationFit() {
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder().homeCity("上海")
                .remotePreference("PREFER_REMOTE").weights(ScoringModels.defaultPresets().getFirst().getWeights()).build();
        var job = new BossJobDataEntity();
        job.setEncryptId("cross-city-job");
        job.setLocation("南宁");
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 22, 0);

        for (String title : List.of("工程师（可远程视频面试）", "远程面试／远程笔试", "远程技术支持工程师",
                "远程协助与远程运维", "远程控制及远程监控", "不支持远程办公")) {
            job.setJobName(title);
            assertEquals(26.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                    .get(ScoringModels.DIM_LOCATION_FIT).getScore(), title);
        }

        job.setJobName("工程师（支持远程工作）");
        assertEquals(90.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                .get(ScoringModels.DIM_LOCATION_FIT).getScore());
        job.setJobName("工程师");
        job.setLocation("远程");
        assertEquals(90.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                .get(ScoringModels.DIM_LOCATION_FIT).getScore());
    }

    @Test
    void locationFitRecognizesFullRemoteAndHybridWorkInEnglish() {
        var scoring = new PreScreenScoringService(null, null);
        var profile = PreferenceProfileDto.builder().homeCity("上海").remotePreference("PREFER_REMOTE")
                .weights(ScoringModels.defaultPresets().getFirst().getWeights()).build();
        var job = new BossJobDataEntity();
        job.setEncryptId("work-mode");
        job.setLocation("南宁");
        var now = LocalDateTime.of(2026, 12, 8, 22, 0);

        for (String mode : List.of("Fully Remote", "100% remote", "fully-remote")) {
            job.setJobName("Engineer (" + mode + ")");
            assertEquals(90.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                    .get(ScoringModels.DIM_LOCATION_FIT).getScore(), mode);
        }
        for (String mode : List.of("hybrid", "Hybrid", "HYBRID", "Hybrid / Fully Remote")) {
            job.setJobName("Engineer (" + mode + ")");
            assertEquals(50.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                    .get(ScoringModels.DIM_LOCATION_FIT).getScore(), mode);
        }
        for (String mode : List.of("Not fully remote", "Fully Remote Interview", "100% remote technical support",
                "Not hybrid", "Hybrid interview", "Hybrid Cloud Architect", "Hybrid App Developer")) {
            job.setJobName("Engineer (" + mode + ")");
            job.setJobDescription("");
            assertEquals(26.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                    .get(ScoringModels.DIM_LOCATION_FIT).getScore(), mode);
        }

        // 英文前置/后置否定（含弯引号与复数名词）不得误判为全远程或混合办公
        for (String negatedJd : List.of(
                "We do not support fully remote work. On-site only.",
                "We don't offer fully remote roles.",
                "We don\u2019t offer fully remote work.",
                "We do not support remote or hybrid work.",
                "Fully remote is not available.",
                "Fully remote roles are not available.",
                "Fully remote positions aren\u2019t supported.",
                "Fully remote work is unsupported for this position.",
                "This is not a Hybrid position.",
                "Hybrid work is not offered.",
                "Hybrid: N/A",
                "WFH is not supported.")) {
            job.setJobName("Software Engineer");
            job.setJobDescription(negatedJd);
            assertEquals(26.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                    .get(ScoringModels.DIM_LOCATION_FIT).getScore(), negatedJd);
            assertFalse(PreScreenScoringService.isExplicitlyFullRemote(job), negatedJd);
        }

        // 技术名词中的 Hybrid、无关前缀否定、not only 递进肯定均不得压掉全远程信号
        for (String fullRemoteCase : List.of(
                "Hybrid Cloud Engineer，明确全远程办公",
                "Hybrid App Developer (Fully Remote)",
                "We do not require relocation and offer fully remote work.",
                "We do not require relocation. Fully remote work is supported.",
                "Fully remote is not only allowed but encouraged.",
                "Not only fully remote, we also provide home office stipend.",
                "Not onsite, but fully remote.")) {
            job.setJobName("Engineer");
            job.setJobDescription(fullRemoteCase);
            assertEquals(90.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                    .get(ScoringModels.DIM_LOCATION_FIT).getScore(), fullRemoteCase);
            assertTrue(PreScreenScoringService.isExplicitlyFullRemote(job), fullRemoteCase);
        }

        // 跨字段边界：标题末尾 Hybrid 与 JD 开头 Cloud 不得跨换行误合并为 Hybrid Cloud
        job.setJobName("Software Engineer - Hybrid");
        job.setJobLabels(null);
        job.setJobDescription("Cloud infrastructure experience required");
        assertEquals(50.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                .get(ScoringModels.DIM_LOCATION_FIT).getScore(), "跨字段 Hybrid + Cloud 仍应识别为混合办公");
        assertFalse(PreScreenScoringService.isExplicitlyFullRemote(job));

        // 后置 not just 递进肯定同样保留混合办公识别
        job.setJobName("Software Engineer");
        job.setJobDescription("Hybrid work isn't just allowed, it's standard.");
        assertEquals(50.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                .get(ScoringModels.DIM_LOCATION_FIT).getScore());

        profile.setRemotePreference("ONSITE_ONLY");
        job.setJobName("Engineer (Fully Remote)");
        job.setJobDescription("");
        assertEquals(26.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                .get(ScoringModels.DIM_LOCATION_FIT).getScore());
    }

    @Test
    void twoDescriptionHitsAreNotATitleMatch() {
        var scoring = new PreScreenScoringService(null, null);
        var profile = PreferenceProfileDto.builder().targetRoles(List.of("Java", "Python"))
                .weights(ScoringModels.defaultPresets().getFirst().getWeights()).build();
        var job = new BossJobDataEntity();
        job.setEncryptId("role-evidence");
        job.setJobName("研发工程师");
        job.setJobDescription("负责 Java 和 Python 服务开发");
        var now = LocalDateTime.of(2026, 12, 8, 22, 0);
        var body = dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                .get(ScoringModels.DIM_ROLE_SKILL_FIT);
        assertTrue(body.getReason().contains("JD关联目标方向"), body.getReason());
        assertFalse(body.getReason().contains("标题直中"));

        job.setJobName("Java 研发工程师");
        var title = dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                .get(ScoringModels.DIM_ROLE_SKILL_FIT);
        assertTrue(title.getReason().contains("标题直中目标方向"));
        assertEquals(body.getScore(), title.getScore());
    }

    @Test
    void negatedAndSelfPaidBenefitsGiveNoWelfareBonus() {
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder().weights(ScoringModels.defaultPresets().getFirst().getWeights()).build();
        var job = new BossJobDataEntity();
        job.setEncryptId("benefits-job");
        job.setJobName("工程师");
        String exclusions = "无包食宿，食宿自理；不包吃住；不提供餐补；没有餐饮补贴；无绩效奖金；无年底双薪；"
                + "不报销机票；不报销签证；境外保险自费；往返机票自理";
        job.setJobDescription(exclusions);
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 22, 0);

        assertEquals(ScoringModels.STATUS_UNKNOWN, dimsOf(scoring, ScoringModels.PLATFORM_WPIN, job, profile, now)
                .get(ScoringModels.DIM_WELFARE_FIT).getStatus());
        job.setJobDescription(exclusions + "；另有带薪年假和通讯津贴");
        assertEquals(71.0, dimsOf(scoring, ScoringModels.PLATFORM_WPIN, job, profile, now)
                .get(ScoringModels.DIM_WELFARE_FIT).getScore());
    }

    @Test
    void unlistedCompaniesDoNotInheritListedStageScoreOrMarketBucket() {
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder().weights(ScoringModels.defaultPresets().getFirst().getWeights()).build();
        profile.setPreferredStages(List.of("上市"));
        var job = new BossJobDataEntity();
        job.setEncryptId("stage-job");
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 22, 0);

        for (String stage : List.of("未上市", "非上市公司", "拟上市")) {
            job.setFinancingStage(stage);
            assertEquals(58.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                    .get(ScoringModels.DIM_COMPANY_STABILITY).getScore(), stage);
            assertNotEquals("已上市", MarketInsightService.normalizeFinancingBucket(stage));
        }
        job.setFinancingStage("已上市");
        assertEquals(87.0, dimsOf(scoring, ScoringModels.PLATFORM_BOSS, job, profile, now)
                .get(ScoringModels.DIM_COMPANY_STABILITY).getScore());
    }

    @Test
    void companyScaleParsesDecimalThousandsAndTenThousands() {
        assertArrayEquals(new int[]{10000, Integer.MAX_VALUE}, PreScreenScoringService.parseCompanyScaleBounds("1万人以上"));
        assertArrayEquals(new int[]{1500, 2500}, PreScreenScoringService.parseCompanyScaleBounds("1.5-2.5 千人"));
        assertArrayEquals(new int[]{500, 1000}, PreScreenScoringService.parseCompanyScaleBounds("500人至1千人"));
        assertArrayEquals(new int[]{500, 1000}, PreScreenScoringService.parseCompanyScaleBounds("500-1千人"));
        assertArrayEquals(new int[]{15000, 20000}, PreScreenScoringService.parseCompanyScaleBounds("1.5万~2万人"));
        assertEquals("10000人以上", MarketInsightService.normalizeCompanyScale("1万人以上"));
    }

    @Test
    void unsupportedCompanyScaleUnitsStayUnknown() {
        for (String scale : List.of("100万营收", "200家门店", "约100人", "2.5人", "2000-", "1200-1千人", "5万-10")) {
            assertNull(PreScreenScoringService.parseCompanyScaleBounds(scale), scale);
            assertEquals("未标注", MarketInsightService.normalizeCompanyScale(scale), scale);
        }
        var job = new BossJobDataEntity();
        job.setEncryptId("unknown-scale");
        job.setCompanyScale("300家门店");
        PreferenceProfileDto profile = PreferenceProfileDto.builder().weights(ScoringModels.defaultPresets().getFirst().getWeights()).build();
        assertEquals(ScoringModels.STATUS_UNKNOWN, dimsOf(new PreScreenScoringService(null, null),
                ScoringModels.PLATFORM_BOSS, job, profile, LocalDateTime.of(2026, 12, 8, 22, 0))
                .get(ScoringModels.DIM_COMPANY_STABILITY).getStatus());
    }

    @Test
    void bossKeepsRequirementLabelsWhenStructuredFieldsAreMissing() {
        List<String> labels = List.of("南宁", "3-5年", "本科", "五险一金");
        assertEquals(List.of("3-5年", "本科", "五险一金"), Boss.cleanBossJobLabels(labels, "南宁", null, " "));
        assertEquals(List.of("本科", "五险一金"), Boss.cleanBossJobLabels(labels, "南宁", "3-5年", null));
        assertEquals(List.of("3-5年", "五险一金"), Boss.cleanBossJobLabels(labels, "南宁", null, "本科"));
    }

    @Test
    void companyScaleAndTierEnumsScoreConsistentlyAcrossAllSixPlatforms() {
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .preferredScales(List.of("1000-9999人"))
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 22, 0);

        // 1. 智联 20人以下 -> 识别为小微 -10 (58 - 10 = 48)，且不与 20-99人 在端点 20 误重叠
        PreferenceProfileDto profileWith20to99 = PreferenceProfileDto.builder()
                .preferredScales(List.of("20-99人", "1000-9999人"))
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();
        BossJobDataEntity zlMicro = new BossJobDataEntity();
        zlMicro.setEncryptId("zl-micro");
        zlMicro.setFinancingStage("民营");
        zlMicro.setCompanyScale("20人以下");
        DimensionScore dMicro = dimsOf(scoring, ScoringModels.PLATFORM_ZHILIAN, zlMicro, profileWith20to99, now)
                .get(ScoringModels.DIM_COMPANY_STABILITY);
        assertEquals(48.0, dMicro.getScore());
        assertFalse(dMicro.getReason().contains("符合偏好规模"));

        // 2. 51job 1000-5000人 -> +5 且跨平台区间重叠命中偏好规模 1000-9999人 (+3) -> 58 + 5 + 3 = 66
        BossJobDataEntity j51Large = new BossJobDataEntity();
        j51Large.setEncryptId("j51-large");
        j51Large.setFinancingStage("民营");
        j51Large.setCompanyScale("1000-5000人");
        DimensionScore dLarge = dimsOf(scoring, ScoringModels.PLATFORM_JOB51, j51Large, profile, now)
                .get(ScoringModels.DIM_COMPANY_STABILITY);
        assertEquals(66.0, dLarge.getScore());
        assertTrue(dLarge.getReason().contains("符合偏好规模"));

        // 3. 51job/猎聘 5000-10000人 -> 归 1000~9999 档 (+5)，绝不误命中 10000人以上 (+8)
        BossJobDataEntity lp5k = new BossJobDataEntity();
        lp5k.setEncryptId("lp-5k");
        lp5k.setFinancingStage("战略融资"); // 70
        lp5k.setCompanyScale("5000-10000人"); // +5 +3(偏好) = 78
        DimensionScore d5k = dimsOf(scoring, ScoringModels.PLATFORM_LIEPIN, lp5k, profile, now)
                .get(ScoringModels.DIM_COMPANY_STABILITY);
        assertEquals(78.0, d5k.getScore());

        // 4. 央国企 company_tier 英文枚举 + 30000人以上 -> 央企 84 + 8 = 92，且中文展示不露英文枚举码
        BossJobDataEntity soeCentral = new BossJobDataEntity();
        soeCentral.setEncryptId("soe-central");
        soeCentral.setFinancingStage("国企");
        soeCentral.setCompanyTier("CENTRAL_SOE");
        soeCentral.setCompanyScale("30000人以上");
        DimensionScore dSoe = dimsOf(scoring, ScoringModels.PLATFORM_SOE, soeCentral, profile, now)
                .get(ScoringModels.DIM_COMPANY_STABILITY);
        assertEquals(92.0, dSoe.getScore());
        assertTrue(dSoe.getReason().contains("央企"));
        assertFalse(dSoe.getReason().contains("CENTRAL_SOE"));

        // 5. 猎聘「融资未公开」且无规模 -> 诚实标 UNKNOWN
        BossJobDataEntity lpUnknown = new BossJobDataEntity();
        lpUnknown.setEncryptId("lp-unk");
        lpUnknown.setFinancingStage("融资未公开");
        DimensionScore dUnk = dimsOf(scoring, ScoringModels.PLATFORM_LIEPIN, lpUnknown, profile, now)
                .get(ScoringModels.DIM_COMPANY_STABILITY);
        assertEquals(ScoringModels.STATUS_UNKNOWN, dUnk.getStatus());

        // 6. 智联 港澳台公司 -> 68
        BossJobDataEntity zlHk = new BossJobDataEntity();
        zlHk.setEncryptId("zl-hk");
        zlHk.setFinancingStage("港澳台公司");
        zlHk.setCompanyScale("100-299人");
        DimensionScore dHk = dimsOf(scoring, ScoringModels.PLATFORM_ZHILIAN, zlHk, profile, now)
                .get(ScoringModels.DIM_COMPANY_STABILITY);
        assertEquals(68.0, dHk.getScore());
    }

    @Test
    void hrHeatRankAndWpinAdapterPreserveCrossPlatformActivityAccurately() {
        // 智联高频文案
        assertEquals(3, JobChangeLogService.hrHeatRank("高回复率"));
        assertEquals(3, JobChangeLogService.hrHeatRank("昨日活跃"));
        assertEquals(3, JobChangeLogService.hrHeatRank("5日内活跃"));
        assertEquals(3, JobChangeLogService.hrHeatRank("7日内活跃"));
        assertEquals(4, JobChangeLogService.hrHeatRank("12小时内回复可能性大"));
        // 猎聘 N天前在线不再误判为最高档 rank 4
        assertEquals(3, JobChangeLogService.hrHeatRank("6天前在线"));
        assertEquals(2, JobChangeLogService.hrHeatRank("10天前在线"));
        assertEquals(4, JobChangeLogService.hrHeatRank("当前在线"));
        assertEquals(4, JobChangeLogService.hrHeatRank("23分钟前在线"));
        // 51job 文案
        assertEquals(4, JobChangeLogService.hrHeatRank("今日回复1次"));
        assertEquals(3, JobChangeLogService.hrHeatRank("本周人才搜索3次"));
        // 外聘网文案（含长周期防误抬）
        assertEquals(4, JobChangeLogService.hrHeatRank("今日活跃 · 处理率 85%"));
        assertEquals(3, JobChangeLogService.hrHeatRank("近3日活跃 · 处理率 80%"));
        assertEquals(1, JobChangeLogService.hrHeatRank("超30天前登录 2026-10-01"));
        assertEquals(0, JobChangeLogService.hrHeatRank("半年前登录 2026-03-01"));

        // 验证 WpinPlatformJobAdapter 透传 hrStatusObservedAt，使第 10 维不再丢弃外聘网 HR 活跃度
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 22, 0);
        WpinJobEntity wpin = new WpinJobEntity();
        wpin.setId(1L);
        wpin.setJobKey("wpin:999");
        wpin.setExternalJobId("999");
        wpin.setJobName("运维工程师");
        wpin.setCompanyName("中资海外能源公司");
        wpin.setLocation("亚洲/东南亚/新加坡");
        wpin.setHrActiveStatus("今日活跃 · 处理率 85%");
        wpin.setHrStatusObservedAt(now);
        wpin.setFirstSeenAt(now.minusDays(1));
        wpin.setLastSeenAt(now);

        CanonicalJob canonical = WpinPlatformJobAdapter.toCanonical(wpin);
        assertEquals(now, canonical.getHrStatusObservedAt());
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();
        DimensionScore dFresh = dimsOf(scoring, ScoringModels.PLATFORM_WPIN, canonical.toScoringView(), profile, now)
                .get(ScoringModels.DIM_JOB_FRESHNESS);
        assertTrue(dFresh.getScore() >= 96.0, "外聘网今日活跃新岗应拿到高新鲜度分，实际: " + dFresh.getScore());
        assertTrue(dFresh.getReason().contains("今日活跃"));
    }

    @Test
    void experienceParsingAndWelfareRemoteSingleRestSignalsWorkAcrossPlatforms() {
        // 51job / 猎聘 经验年限解析 & 日历年份免疫
        assertEquals(0, JobChangeLogService.experienceRank("无需经验"));
        assertEquals(2, JobChangeLogService.experienceRank("1年及以上"));
        assertEquals(2, JobChangeLogService.experienceRank("2年以上"));
        assertEquals(3, JobChangeLogService.experienceRank("3年及以上"));
        assertEquals(3, JobChangeLogService.experienceRank("2-4年"));
        assertEquals(4, JobChangeLogService.experienceRank("5年及以上"));
        assertEquals(4, JobChangeLogService.experienceRank("8年及以上"));
        assertEquals(-1, JobChangeLogService.experienceRank("2026年"));

        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        HardVetoRules vetoRules = new HardVetoRules();
        vetoRules.setVetoSingleRest(true);
        PreferenceProfileDto juniorProfile = PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .targetLevels(List.of("JUNIOR"))
                .homeCity("上海")
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(vetoRules)
                .build();
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 22, 0);

        // 51job 8年及以上 vs JUNIOR 期望应触发跨度扣分，绝不误加 +4
        BossJobDataEntity seniorJob = new BossJobDataEntity();
        seniorJob.setEncryptId("j51-8y");
        seniorJob.setJobName("运维工程师");
        seniorJob.setExperience("8年及以上");
        seniorJob.setJobLabels("[\"餐饮补贴\",\"通讯补贴\",\"绩效奖金\",\"岗位晋升\",\"专业培训\"]");
        DimensionScore dRole = dimsOf(scoring, ScoringModels.PLATFORM_JOB51, seniorJob, juniorProfile, now)
                .get(ScoringModels.DIM_ROLE_SKILL_FIT);
        assertTrue(dRole.getReason().contains("跨度较大"), "JUNIOR 遇 8年及以上应提示经验跨度较大: " + dRole.getReason());

        // 51job 福利标签 & 非研发成长标签生效
        Map<String, DimensionScore> j51Dims = dimsOf(scoring, ScoringModels.PLATFORM_JOB51, seniorJob, juniorProfile, now);
        assertEquals(ScoringModels.STATUS_SCORED, j51Dims.get(ScoringModels.DIM_WELFARE_FIT).getStatus());
        assertTrue(j51Dims.get(ScoringModels.DIM_WELFARE_FIT).getScore() >= 72.0);
        assertEquals(ScoringModels.STATUS_SCORED, j51Dims.get(ScoringModels.DIM_PERSONAL_GROWTH_FIT).getStatus());
        assertTrue(j51Dims.get(ScoringModels.DIM_PERSONAL_GROWTH_FIT).getReason().contains("岗位晋升"));

        // 猎聘标题含「双休+五险一金」与「可远程」，即使无 JD 也能识别
        BossJobDataEntity lpRemote = new BossJobDataEntity();
        lpRemote.setEncryptId("lp-remote");
        lpRemote.setJobName("网络推广专员（可远程·双休+五险一金）");
        lpRemote.setLocation("南宁-青秀区");
        Map<String, DimensionScore> lpDims = dimsOf(scoring, ScoringModels.PLATFORM_LIEPIN, lpRemote, juniorProfile, now);
        assertEquals(ScoringModels.STATUS_SCORED, lpDims.get(ScoringModels.DIM_WELFARE_FIT).getStatus());
        assertTrue(lpDims.get(ScoringModels.DIM_WELFARE_FIT).getScore() >= 84.0);
        assertTrue(lpDims.get(ScoringModels.DIM_LOCATION_FIT).getScore() >= 76.0, "跨城远程岗不应判 26 分");

        // 智联 job_labels 含「居家办公」识别远程；Boss「不接受居家办公」不误判远程；Boss「周末单休」触发单休红线
        BossJobDataEntity zlRemote = new BossJobDataEntity();
        zlRemote.setEncryptId("zl-remote");
        zlRemote.setJobName("数据标注员");
        zlRemote.setLocation("南宁");
        zlRemote.setJobLabels("[\"居家办公\",\"翻译\"]");
        assertTrue(dimsOf(scoring, ScoringModels.PLATFORM_ZHILIAN, zlRemote, juniorProfile, now)
                .get(ScoringModels.DIM_LOCATION_FIT).getScore() >= 76.0);

        BossJobDataEntity bossSingleRest = new BossJobDataEntity();
        bossSingleRest.setEncryptId("boss-single");
        bossSingleRest.setJobName("运维工程师");
        bossSingleRest.setLocation("南宁");
        bossSingleRest.setJobLabels("[\"不接受居家办公\",\"周末单休\"]");
        JobEvaluationEntity evalSingle = scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_BOSS, bossSingleRest, juniorProfile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        assertEquals(1, evalSingle.getVetoTriggered(), "job_labels 中的「周末单休」应触发单休硬红线");
        assertTrue(PreScreenScoringService.parseDimensions(evalSingle.getDimensionScoresJson())
                .get(ScoringModels.DIM_LOCATION_FIT).getScore() < 40.0, "不接受居家办公绝不能误判为远程");

        // 外聘网出海福利标签（包食宿 / 报销机票 / 报销签证 / 境外保险）
        BossJobDataEntity wpinJob = new BossJobDataEntity();
        wpinJob.setEncryptId("wpin-wf");
        wpinJob.setJobName("海外运维工程师");
        wpinJob.setJobLabels("[\"包食宿\",\"报销机票\",\"报销签证\",\"境外保险\"]");
        DimensionScore dWpinWf = dimsOf(scoring, ScoringModels.PLATFORM_WPIN, wpinJob, juniorProfile, now)
                .get(ScoringModels.DIM_WELFARE_FIT);
        assertEquals(ScoringModels.STATUS_SCORED, dWpinWf.getStatus());
        assertTrue(dWpinWf.getScore() >= 77.0, "外聘网出海福利应计入福利维度，实际: " + dWpinWf.getScore());

        // 顿号并列的福利与自理条款应分段判断：保留「提供住宿」，排除「往返机票自理」
        BossJobDataEntity mixedClauseJob = new BossJobDataEntity();
        mixedClauseJob.setEncryptId("mixed-clause");
        mixedClauseJob.setJobName("运维工程师");
        mixedClauseJob.setJobDescription("岗位福利：提供住宿、往返机票自理");
        DimensionScore dMixed = dimsOf(scoring, ScoringModels.PLATFORM_WPIN, mixedClauseJob, juniorProfile, now)
                .get(ScoringModels.DIM_WELFARE_FIT);
        assertEquals(ScoringModels.STATUS_SCORED, dMixed.getStatus());
        assertTrue(dMixed.getReason().contains("生活/驻外补贴"), "顿号并列时应保留提供住宿: " + dMixed.getReason());
        assertFalse(dMixed.getReason().contains("出海配套"), "往返机票自理不应误算机票报销: " + dMixed.getReason());
    }

    @Test
    void collectorParsersExtractMissingTagsAndFixDirtyFields() {
        // 1. 外聘网：过滤 2026年 误匹配，提取 职位类别 + 年龄要求 + 长期未登录防误判
        String oldLoginDate = LocalDate.now().minusDays(60).toString();
        String wpinHtml = """
                <div class="jobstit">
                  <div class="lab"><div class="li">包食宿</div><div class="li">可协助办理工作签证</div></div>
                </div>
                <div class="itemli"><span>工作性质</span>全职</div>
                <div class="itemli"><span>职位类别</span>软件工程师</div>
                <div class="itemli"><span>学历要求</span>本科</div>
                <div class="itemli"><span>工作经验</span>不限</div>
                <div class="itemli"><span>年龄要求</span>40岁以下</div>
                <div class="cominfo">
                  <div class="info"><span>性质</span>民营</div>
                  <div class="info"><span>行业</span>计算机软件/硬件</div>
                  <div class="info"><span>规模</span>100-499人</div>
                </div>
                <div class="statistics">
                  <div class="sli"><div class="slitit">%s</div><div class="slitxt">企业最近登录时间</div></div>
                  <div class="sli"><div class="slitit">75%%</div><div class="slitxthelp">简历处理率</div></div>
                </div>
                <div class="describe"><div class="txt">2026年乌干达海外运维项目，负责服务器与网络维护，提供食宿与往返机票。</div></div>
                """.formatted(oldLoginDate);
        WpinCollector.WpinDetailDraft wp = WpinCollector.parseDetailPageHtml(wpinHtml, "https://www.wpinjobs.com/jobs/jobs-show-123-.htm");
        assertEquals("不限", wp.getExperience());
        assertTrue(wp.getJobLabels().contains("软件工程师"));
        assertTrue(wp.getJobLabels().contains("40岁以下"));
        assertEquals("民营", wp.getCompanyNature());
        assertTrue(wp.getHrActiveStatus().startsWith("超30天前登录"));
        assertEquals(1, JobChangeLogService.hrHeatRank(wp.getHrActiveStatus()));

        // 验证无 .itemli 工作经验时，正文里的 2026年 绝不会被 EXPERIENCE_PATTERN 误抓
        String wpinNoExp = "<div class='describe'><div class='txt'>2026年新项目启动，2024年成立团队，负责海外设备维护与客户对接。</div></div>";
        assertNull(WpinCollector.parseDetailPageHtml(wpinNoExp, "https://www.wpinjobs.com/jobs/jobs-show-124-.htm").getExperience());

        // 2. 猎聘 2026 新版详情 HTML：精确区分 企业行业 vs 职位地址，并解析注册信息与福利标签
        String liepinHtml = """
                <section class="job-apply-container-desc">
                  <div class="labels"><span>五险一金</span><span>餐费补贴</span><span>年底双薪</span></div>
                </section>
                <section class="job-intro-container">
                  <dl><dt>职位介绍</dt><dd data-selector="job-intro-content">负责新业务营销企划与线上线下活动执行，具备独立项目统筹能力。</dd></dl>
                </section>
                <div class="company-other">
                  <div class="label-box"><span class="label">企业行业：</span><span class="text">餐饮业</span></div>
                  <div class="label-box"><span class="label">融资阶段：</span><span class="text">战略融资</span></div>
                  <div class="label-box"><span class="label">人数规模：</span><span class="text">100-499人</span></div>
                  <div class="label-box"><span class="label">职位地址：</span><span class="text">南宁-青秀区三祺广场22楼</span></div>
                </div>
                <div class="register-info">
                  <div class="label-box"><span class="label">注册时间：</span><span class="text">2000年07月</span></div>
                  <div class="label-box"><span class="label">注册资本：</span><span class="text">1955.77万人民币</span></div>
                </div>
                """;
        Liepin.ParsedLiepinDetail lp = Liepin.parseDetailHtml(liepinHtml);
        assertEquals("南宁-青秀区三祺广场22楼", lp.companyAddress());
        assertEquals("餐饮业", lp.compIndustry());
        assertEquals("战略融资", lp.financingStage());
        assertEquals("100-499人", lp.compScale());
        assertTrue(lp.introduce().contains("2000年07月"));
        assertTrue(lp.welfareLabelsJson().contains("餐费补贴"));

        // 3. 智联详情 __INITIAL_STATE__ 解析融资阶段与职位分类标签
        String zhilianHtml = """
                <script>window.__INITIAL_STATE__ = {
                  "jobDetail": {
                    "detailedPosition": {
                      "workType": "全职",
                      "description": "负责AI产品全生命周期规划与落地，协调算法与研发团队推进迭代。",
                      "workAddress": "南宁青秀区商务中心A座",
                      "welfareTags": ["五险一金", "绩效"],
                      "labels": ["人工智能"],
                      "jobTypeLevelName": "互联网/AI产品",
                      "subJobTypeLevelName": "AI产品经理"
                    },
                    "detailedCompany": {
                      "financingStageName": "A轮",
                      "companySize": "20-99人",
                      "industryNameLevel": "人工智能"
                    }
                  }
                };</script>
                """;
        ZhiLian.ZhilianDetailDraft zl = ZhiLian.parseDetailInitialState(zhilianHtml);
        assertNotNull(zl);
        assertEquals("A轮", zl.financingStage());
        assertTrue(zl.labels().contains("AI产品经理"));
        assertTrue(zl.labels().contains("互联网/AI产品"));
        assertTrue(zl.labels().contains("五险一金"));

        // 智联搜索 JSON 也支持 subJobTypeLevelName 与 detailedCompany.financingStageName
        String zhilianSearchJson = """
                {"data":{"list":[{
                  "number":"ZL001","name":"AI产品经理","property":"其他",
                  "subJobTypeLevelName":"AI产品经理",
                  "jobDetailData":{"company":{"financingStageName":"B轮"}}
                }]}}
                """;
        Map<String, ZhilianJobDataEntity> parsedSearch = ZhiLian.parseSearchApiJson(zhilianSearchJson);
        ZhilianJobDataEntity zlItem = parsedSearch.get("ZL001");
        assertNotNull(zlItem);
        assertEquals("B轮", zlItem.getFinancingStage());
        assertTrue(zlItem.getJobLabels().contains("AI产品经理"));

        // 4. Boss 标签去噪（剔除 ["南宁","1-3年","本科"]，保留技能/福利/单休，且支持 jobInfo.skills & welfareList）
        JSONObject jobInfo = new JSONObject("""
                {
                  "locationName": "南宁",
                  "experienceName": "1-3年",
                  "degreeName": "本科",
                  "jobLabels": ["南宁", "南宁 良庆区 青山路", "1-3年", "本科", "周末单休"],
                  "skills": ["Java", "Spring Boot"],
                  "welfareList": ["五险一金"]
                }
                """);
        String bossLabels = Boss.extractJobLabelsJson(jobInfo, new JSONObject("{\"welfareList\":[\"带薪年假\"]}"));
        assertNotNull(bossLabels);
        assertFalse(bossLabels.contains("南宁"));
        assertFalse(bossLabels.contains("1-3年"));
        assertFalse(bossLabels.contains("本科"));
        assertTrue(bossLabels.contains("Java"));
        assertTrue(bossLabels.contains("周末单休"));
        assertTrue(bossLabels.contains("五险一金"));
        assertTrue(bossLabels.contains("带薪年假"));
    }

    @Test
    void marketInsightsAndWorkbenchFiltersNormalizeAllSixPlatformsConsistently() {
        // 1. 市场行情规模桶归一化（不再碎裂成 15+ 根柱子，也不把 5000-10000人 误塞进 10000人以上）
        assertEquals("0-20人", MarketInsightService.normalizeCompanyScale("20人以下"));
        assertEquals("20-99人", MarketInsightService.normalizeCompanyScale("少于50人"));
        assertEquals("20-99人", MarketInsightService.normalizeCompanyScale("1-49人"));
        assertEquals("100-499人", MarketInsightService.normalizeCompanyScale("50-150人"));
        assertEquals("100-499人", MarketInsightService.normalizeCompanyScale("100-299人"));
        assertEquals("100-499人", MarketInsightService.normalizeCompanyScale("150-500人"));
        assertEquals("500-999人", MarketInsightService.normalizeCompanyScale("500-1000人"));
        assertEquals("1000-9999人", MarketInsightService.normalizeCompanyScale("1000-5000人"));
        assertEquals("1000-9999人", MarketInsightService.normalizeCompanyScale("5000-10000人"));
        assertEquals("10000人以上", MarketInsightService.normalizeCompanyScale("30000人以上"));

        // 2. 市场行情经验桶 & 职级分层归一化（覆盖 51job / 猎聘 / 外聘网日历年份清洗）
        assertEquals("经验不限", MarketInsightService.normalizeExperienceBucket("无需经验"));
        assertEquals("1-3年", MarketInsightService.normalizeExperienceBucket("1年及以上"));
        assertEquals("1-3年", MarketInsightService.normalizeExperienceBucket("2年以上"));
        assertEquals("3-5年", MarketInsightService.normalizeExperienceBucket("3年及以上"));
        assertEquals("3-5年", MarketInsightService.normalizeExperienceBucket("2-4年"));
        assertEquals("5-10年", MarketInsightService.normalizeExperienceBucket("5年及以上"));
        assertEquals("5-10年", MarketInsightService.normalizeExperienceBucket("8年及以上"));
        assertEquals("未标注", MarketInsightService.normalizeExperienceBucket("2026年"));

        BossJobDataEntity j51Mid = new BossJobDataEntity();
        j51Mid.setJobName("运维工程师");
        j51Mid.setExperience("3年及以上");
        assertEquals(MarketInsightModels.TIER_MID, MarketInsightService.classifySeniority(j51Mid));

        BossJobDataEntity lpSenior = new BossJobDataEntity();
        lpSenior.setJobName("市场企划");
        lpSenior.setExperience("5年以上");
        assertEquals(MarketInsightModels.TIER_SENIOR, MarketInsightService.classifySeniority(lpSenior));

        // 3. 融资桶归类战略融资
        assertEquals("成熟期(C/D轮+)", MarketInsightService.normalizeFinancingBucket("战略融资"));

        // 4. 工作台经验筛选跨平台等价命中（选 3-5年 能命中 51job 3年及以上 与 猎聘 3年以上；选 经验不限 能命中 无需经验）
        assertTrue(BossRecommendationService.matchesBaseFilters(j51Mid, null, null, "3-5年", null, null, null, null, false));
        assertFalse(BossRecommendationService.matchesBaseFilters(j51Mid, null, null, "5-10年", null, null, null, null, false));

        BossJobDataEntity j51NoExp = new BossJobDataEntity();
        j51NoExp.setJobName("运维助理");
        j51NoExp.setExperience("无需经验");
        assertTrue(BossRecommendationService.matchesBaseFilters(j51NoExp, null, null, "经验不限", null, null, null, null, false));
    }

    @Test
    void gxrcHrActiveStatusNeverFalselyScoresOfflineOrZhiliaoAndHonorsThreeBlacklists() {
        // 调研 4：不在线 / 在线直聊严禁送入 hrActiveStatus，防止误命中 hrHeatRank(".contains(在线)")
        assertEquals("在线", com.zeqi.application.gxrc.service.GxrcService.sanitizeHrActiveStatus("在线"));
        assertNull(com.zeqi.application.gxrc.service.GxrcService.sanitizeHrActiveStatus("不在线"));
        assertNull(com.zeqi.application.gxrc.service.GxrcService.sanitizeHrActiveStatus("在线直聊"));
        assertNull(com.zeqi.application.gxrc.service.GxrcService.sanitizeHrActiveStatus("支持直聊"));
        assertEquals(4, JobChangeLogService.hrHeatRank("在线"));

        LocalDateTime now = LocalDateTime.of(2026, 12, 19, 10, 0);
        com.zeqi.application.gxrc.entity.GxrcJobEntity gxrc = new com.zeqi.application.gxrc.entity.GxrcJobEntity();
        gxrc.setId(55L);
        gxrc.setJobKey("gxrc:11111111222233334444555555555555");
        gxrc.setExternalJobId("11111111222233334444555555555555");
        gxrc.setJobName("Java开发工程师");
        gxrc.setCompanyName("南宁优企科技");
        gxrc.setSalary("8-12K");
        gxrc.setLocation("南宁市·青秀区");
        gxrc.setHrName("陈经理");
        gxrc.setHrActiveStatus("在线直聊"); // 适配器必须过滤掉，避免误打高分
        gxrc.setHrStatusObservedAt(now);
        gxrc.setFirstSeenAt(now);
        gxrc.setLastSeenAt(now);

        CanonicalJob canonical = com.zeqi.application.scoring.platform.GxrcPlatformJobAdapter.toCanonical(gxrc);
        assertNull(canonical.getHrActiveStatus());

        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .homeCity("南宁")
                .targetRoles(List.of("Java开发"))
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .hardVetoRules(new HardVetoRules())
                .build();
        BossJobDataEntity view = canonical.toScoringView();
        // 招聘人黑名单同时支持 HR 姓名与职位：未命中的词不误伤，明确拉黑对应 HR 姓名或职位均触发一票否决
        JobEvaluationEntity notVetoedByOtherRecruiter = scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_GXRC, view, profile,
                Set.of(), Set.of(), Set.of("猎头"), null, List.of(), now);
        assertEquals(0, notVetoedByOtherRecruiter.getVetoTriggered());
        JobEvaluationEntity vetoedByHrName = scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_GXRC, view, profile,
                Set.of(), Set.of(), Set.of("陈经理"), null, List.of(), now);
        assertEquals(1, vetoedByHrName.getVetoTriggered());

        // 命中公司、岗位、招聘人职级三类全局黑名单均触发一票否决
        assertEquals(1, scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_GXRC, view, profile,
                Set.of("南宁优企"), Set.of(), Set.of(), null, List.of(), now).getVetoTriggered());
        assertEquals(1, scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_GXRC, view, profile,
                Set.of(), Set.of("Java开发"), Set.of(), null, List.of(), now).getVetoTriggered());
        view.setHrPosition("猎头顾问");
        assertEquals(1, scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_GXRC, view, profile,
                Set.of(), Set.of(), Set.of("猎头"), null, List.of(), now).getVetoTriggered());
    }

    private static Map<String, DimensionScore> dimsOf(
            PreScreenScoringService scoring,
            String platform,
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            LocalDateTime now
    ) {
        JobEvaluationEntity eval = scoring.evaluateSingleJob(
                platform, job, profile, Set.of(), Set.of(), Set.of(), null, List.of(), now);
        return PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
    }
}
