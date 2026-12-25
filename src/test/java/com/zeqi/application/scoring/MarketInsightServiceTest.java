package com.zeqi.application.scoring;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.MarketInsightModels;
import com.zeqi.application.scoring.dto.MarketInsightModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.controller.ScoringController;
import com.zeqi.application.scoring.service.CrossIndustrySkillCatalog;
import com.zeqi.application.scoring.service.GeoLocationService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.scoring.service.MarketSampleSummaryService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MarketInsightServiceTest {

    @Test
    void soePlaceholdersAndExpiredJobsDoNotInflateSkillAndActiveStats() {
        var service = new MarketInsightService(null, null);
        var now = LocalDateTime.of(2026, 12, 7, 18, 0);
        var notice = job(1L, "notice", "notice-url", "公告单位", "官方招聘公告", "", "",
                "来自「示例源」的官方招聘公告。点击下方链接可查看公告原文与附件岗位表，或在抽屉中上传官方 Excel/Word 岗位表按简历一键筛岗。");
        notice.setEntryType("NOTICE");
        notice.setDegree("学历不限");
        notice.setLastSeenAt(now);
        notice.setDeadlineAt(now.minusMinutes(1));
        var job = job(2L, "active", "active-url", "招聘单位", "会计岗位", "", "", "熟悉财务报表与会计核算，要求全日制本科及以上学历。");
        job.setDegree("学历不限");
        job.setLastSeenAt(now);
        job.setDeadlineAt(now.plusDays(2));
        var result = service.analyzeJobs(List.of(notice, job), null, null, null, null, null, null,
                null, null, false, 0, false, now);
        assertEquals(1, result.getKpi().getActiveJobs());
        assertEquals(1, result.getMeta().getJdValidCount());
        assertTrue(result.getTopSkills().stream().noneMatch(skill -> skill.getSkill().contains("Excel")));
        Map<String, Integer> degCounts = result.getDegreeBreakdown().stream()
                .collect(Collectors.toMap(NameCount::getName, NameCount::getCount));
        assertEquals(1, degCounts.getOrDefault("本科", 0), "行情学历分布应采用正文纠偏后的有效学历");
        assertEquals(1, degCounts.getOrDefault("未标注", 0), "汇总公告的占位学历不限应归入未标注而非学历不限");
        assertEquals(0, degCounts.getOrDefault("学历不限", 0));
    }

    @Test
    void seniorityClassificationIsNonCircularAndSeparatesExpertFromManagement() {
        // 同一岗位仅修改薪资（8-10K vs 80-100K），职级判定必须 100% 相同（杜绝薪资循环污染）
        BossJobDataEntity lowPay = job(1L, "e1", "u1", "甲公司", "Java研发工程师", "8-10K", "3-5年", "负责后台模块开发");
        BossJobDataEntity highPay = job(2L, "e2", "u2", "甲公司", "Java研发工程师", "80-100K", "3-5年", "负责后台模块开发");
        assertEquals(MarketInsightModels.TIER_MID, MarketInsightService.classifySeniority(lowPay));
        assertEquals(MarketInsightModels.TIER_MID, MarketInsightService.classifySeniority(highPay));

        // 资深专家/架构 与 管理岗 严格分离
        BossJobDataEntity architect = job(3L, "e3", "u3", "甲公司", "AI系统架构师", "35-50K", "5-10年", "负责核心平台架构设计");
        BossJobDataEntity director = job(4L, "e4", "u4", "甲公司", "研发总监", "45-65K", "10年以上", "负责整体研发团队管理");
        BossJobDataEntity techLead = job(5L, "e5", "u5", "甲公司", "技术经理", "30-45K", "5-10年", "带领15人研发团队");
        BossJobDataEntity senior = job(6L, "e6", "u6", "甲公司", "高级Java工程师", "25-35K", "3-5年", "核心业务研发");
        BossJobDataEntity junior = job(7L, "e7", "u7", "甲公司", "Java开发工程师", "8-12K", "1-3年", "协助完成日常需求开发");
        BossJobDataEntity pmNonLead = job(8L, "e8", "u8", "甲公司", "AI产品经理", "20-30K", "3-5年", "独立负责AI产品需求规划");
        BossJobDataEntity unspecified = job(9L, "e9", "u9", "甲公司", "软件工程师", "15-20K", "经验不限", "参与项目研发");
        BossJobDataEntity medicalExpertJunior = job(10L, "e10", "u10", "甲公司", "临床医学专家-飞行检查", "6-10K", "1-3年", "临床知识库整理与审核");
        BossJobDataEntity agentBizExpertMid = job(11L, "e11", "u11", "甲公司", "AI Agent 业务落地专家", "15-20K", "3-5年", "负责Agent工作流落地");
        BossJobDataEntity solutionExpertSenior = job(12L, "e12", "u12", "甲公司", "AI解决方案专家", "30-45K", "5-10年", "负责政企AI解决方案");
        BossJobDataEntity juniorSupervisor = job(13L, "e13", "u13", "甲公司", "AI 漫剧剪辑主管", "4-8K", "1-3年", "带领5人剪辑小组");
        BossJobDataEntity midSupervisor = job(14L, "e14", "u14", "甲公司", "研发主管", "25-35K", "3-5年", "负责研发小组交付");
        BossJobDataEntity gmAssistant = job(15L, "e15", "u15", "甲公司", "总经理助理", "6-8K", "1-3年", "协助总经理处理日常事务");
        BossJobDataEntity artDirector = job(16L, "e16", "u16", "甲公司", "AIGC 美术指导", "7-12K", "1-3年", "负责视觉风格标准把控");

        assertEquals(MarketInsightModels.TIER_STAFF_EXPERT, MarketInsightService.classifySeniority(architect));
        assertEquals(MarketInsightModels.TIER_MANAGEMENT, MarketInsightService.classifySeniority(director));
        assertEquals(MarketInsightModels.TIER_MANAGEMENT, MarketInsightService.classifySeniority(techLead));
        assertEquals(MarketInsightModels.TIER_SENIOR, MarketInsightService.classifySeniority(senior));
        assertEquals(MarketInsightModels.TIER_JUNIOR, MarketInsightService.classifySeniority(junior));
        assertEquals(MarketInsightModels.TIER_MID, MarketInsightService.classifySeniority(pmNonLead),
                "非带队型产品经理不应误判为管理岗");
        assertEquals(MarketInsightModels.TIER_UNSPECIFIED, MarketInsightService.classifySeniority(unspecified));
        assertEquals(MarketInsightModels.TIER_JUNIOR, MarketInsightService.classifySeniority(medicalExpertJunior),
                "1-3年跨行业泛称「专家」不应误入资深专家/架构");
        assertEquals(MarketInsightModels.TIER_SENIOR, MarketInsightService.classifySeniority(agentBizExpertMid),
                "3-5年泛称「专家」应归入高级/资深，而非架构师顶档");
        assertEquals(MarketInsightModels.TIER_STAFF_EXPERT, MarketInsightService.classifySeniority(solutionExpertSenior),
                "5-10年以上「专家」可归入资深专家/架构");
        assertEquals(MarketInsightModels.TIER_MID, MarketInsightService.classifySeniority(juniorSupervisor),
                "1-3年一线剪辑主管应归入中层/骨干，不与总监/总经理混档");
        assertEquals(MarketInsightModels.TIER_MANAGEMENT, MarketInsightService.classifySeniority(midSupervisor),
                "3-5年以上研发主管应归入管理岗");
        assertEquals(MarketInsightModels.TIER_JUNIOR, MarketInsightService.classifySeniority(gmAssistant),
                "助理头衔即使含总经理关键词也应锁定基层");
        assertEquals(MarketInsightModels.TIER_MID, MarketInsightService.classifySeniority(artDirector),
                "美术指导属于中层骨干岗位");
    }

    @Test
    void filteredJobsExcludedByDefaultAndExperienceStatsFollowCanonicalOrder() {
        MarketInsightService service = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 26, 12, 0);

        BossJobDataEntity validJunior = job(1L, "vj1", "u1", "甲厂", "AI研发", "6-10K", "1-3年", "Python");
        BossJobDataEntity validMid = job(2L, "vm1", "u2", "甲厂", "AI工程师", "10-14K", "3-5年", "Python");
        BossJobDataEntity validSenior = job(3L, "vs1", "u3", "甲厂", "AI产品经理", "18-26K", "5-10年", "Agent");
        BossJobDataEntity filteredNoise = job(4L, "fn1", "u4", "乙厂", "临床医学专家-飞行检查", "6-10K", "1-3年", "临床");
        filteredNoise.setDeliveryStatus("已过滤");

        List<BossJobDataEntity> pool = List.of(validSenior, validJunior, filteredNoise, validMid);

        // 1. 默认排除「已过滤」噪音岗，并记录被排除条数
        MarketInsightResponse defaultResp = service.analyzeJobs(
                pool, null, null, null, null, null, null, null, null, false, 0, false, now
        );
        assertEquals(3, defaultResp.getMeta().getUniqueJobCount());
        assertFalse(defaultResp.getMeta().isIncludeFiltered());
        assertEquals(1, defaultResp.getMeta().getExcludedFilteredCount());
        assertEquals(List.of("1-3年", "3-5年", "5-10年"),
                defaultResp.getExperienceStats().stream().map(ExperienceBucket::getExperienceLabel).toList());
        assertEquals(8.0, defaultResp.getExperienceStats().get(0).getMedianK());
        assertEquals(12.0, defaultResp.getExperienceStats().get(1).getMedianK());
        assertEquals(22.0, defaultResp.getExperienceStats().get(2).getMedianK());

        // 2. 开启 includeFiltered=true 时纳入统计
        MarketInsightResponse withFiltered = service.analyzeJobs(
                pool, null, null, null, null, null, null, null, null, false, 0, false, now,
                Map.of(), Map.of(), null, null, true
        );
        assertEquals(4, withFiltered.getMeta().getUniqueJobCount());
        assertTrue(withFiltered.getMeta().isIncludeFiltered());
        assertEquals(0, withFiltered.getMeta().getExcludedFilteredCount());

        // 3. 即使 includeFiltered=false，只要用户显式筛选状态「已过滤」，仍正常返回
        MarketInsightResponse explicitFiltered = service.analyzeJobs(
                pool, null, List.of("已过滤"), null, null, null, null, null, null, false, 0, false, now
        );
        assertEquals(1, explicitFiltered.getMeta().getUniqueJobCount());
        assertTrue(explicitFiltered.getMeta().isIncludeFiltered());
        assertEquals(0, explicitFiltered.getMeta().getExcludedFilteredCount());
    }

    @Test
    void salaryPercentilesExcludeNegotiableAndSkillFrequencyUsesWordBoundariesAndJdDenominator() {
        MarketInsightService service = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 25, 22, 0);

        BossJobDataEntity j1 = job(1L, "e1", "u1", "智科", "高级Java后端工程师", "20-30K", "5-10年",
                "精通Java、Spring Boot、Redis、大模型RAG应用研发，熟悉Kubernetes和金融风控业务。");
        j1.setIndustry("互联网/AI");
        j1.setFinancingStage("C轮");
        j1.setLocation("南宁·青秀区·东盟商务区");
        j1.setHrActiveStatus("刚刚活跃");
        j1.setHrStatusObservedAt(now);
        j1.setCompanyScale("100-499人");
        j1.setFirstSeenAt(now.minusDays(5));
        j1.setLastSeenAt(now);

        BossJobDataEntity j2 = job(2L, "e2", "u2", "前端厂", "高级前端工程师", "30-40K", "5-10年",
                "精通JavaScript、TypeScript、React、Kubernetes，send email with detail to maintain portal。");
        j2.setIndustry("互联网/AI");
        j2.setFinancingStage("已上市");
        j2.setLocation("南宁");
        j2.setCompanyAddress("广西壮族自治区南宁市良庆区五象大道100号");
        j2.setHrActiveStatus("3月前活跃");
        j2.setHrStatusObservedAt(now);
        j2.setCompanyScale("1000-9999人");
        j2.setFirstSeenAt(now.minusDays(3));
        j2.setLastSeenAt(now);

        // 面议且无 JD 的高级岗位：计入职级人数(3)，不计入有效薪资分母(2)，也不计入含 JD 技能分母(2)
        BossJobDataEntity j3 = job(3L, "e3", "u3", "神秘厂", "高级后端工程师", "面议", "5-10年", "");
        j3.setIndustry("计算机软件");
        j3.setFinancingStage("未融资");
        j3.setLocation("南宁·高新区·软件园");
        j3.setHrActiveStatus("今日活跃");
        j3.setHrStatusObservedAt(now);
        j3.setCompanyScale("20人以下");
        j3.setCreatedAt(now.minusDays(2));

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .coreSkills(List.of("Java", "Spring Boot", "金融风控"))
                .bonusSkills(List.of("Redis"))
                .preferredDistricts(List.of("青秀区"))
                .expectedSalaryMinK(18)
                .expectedSalaryMaxK(28)
                .unseenDemoteDays(14)
                .build();

        Map<String, String> grades = Map.of(
                BossService.buildBossJobKey(j1), "S",
                BossService.buildBossJobKey(j2), "A",
                BossService.buildBossJobKey(j3), "C"
        );

        MarketInsightResponse resp = service.analyzeJobs(
                List.of(j1, j2, j3), profile,
                null, null, null, null, null, null, null, false,
                0, false, now, grades
        );

        assertEquals(3, resp.getMeta().getUniqueJobCount());
        assertEquals(2, resp.getMeta().getSalaryValidCount(), "面议岗位应从有效薪资分母中剔除");
        assertEquals(2, resp.getMeta().getJdValidCount(), "空 JD 岗位应从技能出现率分母中剔除");

        // 决策 KPI：期望薪资区间、活跃 HR 占比、S/A 优质岗占比
        assertEquals(18, resp.getKpi().getExpectedSalaryMinK());
        assertEquals(28, resp.getKpi().getExpectedSalaryMaxK());
        assertEquals(2, resp.getKpi().getActiveHrJobCount());
        assertEquals(66.7, resp.getKpi().getActiveHrRatioPct());
        assertEquals(2, resp.getKpi().getHighGradeJobCount());
        assertEquals(66.7, resp.getKpi().getHighGradeRatioPct());
        Map<String, Integer> gradeMap = resp.getGradeBreakdown().stream()
                .collect(Collectors.toMap(NameCount::getName, NameCount::getCount));
        assertEquals(1, gradeMap.get("S"));
        assertEquals(1, gradeMap.get("A"));
        assertEquals(1, gradeMap.get("C"));

        // 高级/资深职级：3 岗、2 有效薪资（25K & 35K） -> P25=27.5, P50=30.0, P75=32.5
        SeniorityBucket seniorBucket = resp.getSeniorityStats().stream()
                .filter(s -> MarketInsightModels.TIER_SENIOR.equals(s.getTierCode()))
                .findFirst().orElseThrow();
        assertEquals(3, seniorBucket.getJobCount());
        assertEquals(2, seniorBucket.getSalaryValidCount());
        assertEquals(27.5, seniorBucket.getP25K());
        assertEquals(30.0, seniorBucket.getMedianK());
        assertEquals(32.5, seniorBucket.getP75K());

        // 技能频次、薪资溢价与用户缺口对照：Java 仅命中 j1（不误命中 JavaScript），Kubernetes 命中 2/2（100%）且标为 GAP
        Map<String, SkillFrequencyItem> skillMap = resp.getTopSkills().stream()
                .collect(Collectors.toMap(SkillFrequencyItem::getSkill, s -> s));
        assertEquals(1, skillMap.get("Java").getJobCount(), "Java 不得误命中 JavaScript");
        assertEquals(50.0, skillMap.get("Java").getCoveragePct());
        assertEquals(1, skillMap.get("Java").getSalaryValidCount());
        assertEquals(25.0, skillMap.get("Java").getAvgSalaryMedianK());
        assertEquals("CORE", skillMap.get("Java").getUserSkillStatus());
        assertEquals("BONUS", skillMap.get("Redis").getUserSkillStatus());
        assertEquals(2, skillMap.get("Kubernetes").getJobCount());
        assertEquals(100.0, skillMap.get("Kubernetes").getCoveragePct());
        assertEquals(2, skillMap.get("Kubernetes").getSalaryValidCount());
        assertEquals(30.0, skillMap.get("Kubernetes").getAvgSalaryMedianK());
        assertEquals("GAP", skillMap.get("Kubernetes").getUserSkillStatus());
        assertTrue(resp.getTopGapSkills().contains("Kubernetes"));
        assertTrue(skillMap.containsKey("金融风控"), "用户自定义核心技能应被纳入 JD 统计");
        assertFalse(skillMap.containsKey("AI应用"), "AI 不得误命中 email/detail/maintain");

        // 区域/商圈统计（location 第二段 + companyAddress 正则提取 + 偏好区高亮）
        Map<String, DistrictStatItem> districtMap = resp.getDistrictStats().stream()
                .collect(Collectors.toMap(DistrictStatItem::getDistrict, d -> d));
        assertTrue(districtMap.containsKey("青秀区"));
        assertTrue(districtMap.get("青秀区").isPreferred(), "青秀区应命中用户偏好通勤区高亮");
        assertEquals(25.0, districtMap.get("青秀区").getAvgSalaryMedianK());
        assertTrue(districtMap.containsKey("良庆区"), "应能从 companyAddress 提取区县名称");
        assertFalse(districtMap.get("良庆区").isPreferred());
        assertEquals(35.0, districtMap.get("良庆区").getAvgSalaryMedianK());
        assertTrue(districtMap.containsKey("高新区"));
        assertNull(districtMap.get("高新区").getAvgSalaryMedianK());

        // 公司规模 × 挂牌均薪（按逻辑顺序排列，且将 20人以下 归一为 0-20人）
        List<String> scaleNames = resp.getCompanyScaleStats().stream()
                .map(CompanyScaleStatItem::getScale).collect(Collectors.toList());
        assertEquals(List.of("0-20人", "100-499人", "1000-9999人"), scaleNames);
        assertEquals(25.0, resp.getCompanyScaleStats().get(1).getAvgSalaryMedianK());
        assertEquals(35.0, resp.getCompanyScaleStats().get(2).getAvgSalaryMedianK());

        // 行业 × 融资矩阵
        IndustryFinancingRow aiRow = resp.getIndustryFinancingMatrix().stream()
                .filter(r -> "互联网/AI".equals(r.getIndustry()))
                .findFirst().orElseThrow();
        assertEquals(2, aiRow.getTotalCount());
        assertEquals(1, aiRow.getStageCounts().get("已上市"));
        assertEquals(1, aiRow.getStageCounts().get("成熟期(C/D轮+)"));
    }

    @Test
    void deduplicationObservationDurationWindowFilterAndActiveCompanyScopeAreHonest() {
        MarketInsightService service = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 25, 22, 0);

        // 同一 encrypt_id:encrypt_user_id 两条重复行 -> 去重保留较新的一条
        BossJobDataEntity dupOld = job(1L, "dup_e", "dup_u", "活跃厂", "AI研发", "15-20K", "3-5年", "负责Python和Agent开发");
        dupOld.setLocation("南宁");
        dupOld.setHrActiveStatus("3月前活跃");
        dupOld.setHrStatusObservedAt(now);
        dupOld.setFirstSeenAt(now.minusDays(34));
        dupOld.setLastSeenAt(now.minusDays(5));

        BossJobDataEntity dupNew = job(2L, "dup_e", "dup_u", "活跃厂", "AI研发", "20-30K", "3-5年", "负责Python和Agent开发");
        dupNew.setLocation("南宁");
        dupNew.setHrActiveStatus("刚刚活跃");
        dupNew.setHrStatusObservedAt(now);
        dupNew.setFirstSeenAt(now.minusDays(34));
        dupNew.setLastSeenAt(now); // 持续观测 35 天 -> 计入 30天以上(长期挂牌)

        // 历史未监控行（lastSeenAt=null，但 updatedAt 非空）-> 绝不计入有效观测分母
        BossJobDataEntity legacyUnobserved = job(3L, "leg_e", "leg_u", "活跃厂", "Python后端", "18-24K", "3-5年", "负责Python服务");
        legacyUnobserved.setLocation("南宁");
        legacyUnobserved.setHrActiveStatus("今日活跃");
        legacyUnobserved.setHrStatusObservedAt(now);
        legacyUnobserved.setFirstSeenAt(now.minusDays(4));
        legacyUnobserved.setLastSeenAt(null);
        legacyUnobserved.setUpdatedAt(now);
        legacyUnobserved.setCreatedAt(now.minusDays(4));

        // 平台确认关闭岗位 -> 默认排除，即使 includeInactive=true 也不计入高活跃公司榜
        BossJobDataEntity closedJob = job(4L, "cls_e", "cls_u", "关停厂", "AI开发", "25-35K", "3-5年", "Python");
        closedJob.setLocation("南宁");
        closedJob.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        closedJob.setFirstSeenAt(now.minusDays(2));
        closedJob.setLastSeenAt(now.minusDays(1));

        // 20 天前的老岗 -> windowDays=7 时应被时间窗过滤
        BossJobDataEntity oldWindowJob = job(5L, "old_e", "old_u", "旧窗口厂", "AI开发", "20-25K", "3-5年", "Python");
        oldWindowJob.setLocation("南宁");
        oldWindowJob.setFirstSeenAt(now.minusDays(25));
        oldWindowJob.setLastSeenAt(now.minusDays(20));

        // 猎头岗 -> filterHeadhunter=true 时过滤
        BossJobDataEntity headhunterJob = job(6L, "hh_e", "hh_u", "某公司", "AI架构师", "35-50K", "5-10年", "Python");
        headhunterJob.setLocation("南宁");
        headhunterJob.setHrPosition("资深猎头顾问");
        headhunterJob.setFirstSeenAt(now.minusDays(1));
        headhunterJob.setLastSeenAt(now);

        List<BossJobDataEntity> all = List.of(dupOld, dupNew, legacyUnobserved, closedJob, oldWindowJob, headhunterJob);

        // 1. 近 7 天 + 默认排除关闭/忽略 + 过滤猎头
        MarketInsightResponse res7d = service.analyzeJobs(
                all, null,
                null, "南宁", null, null, null, null, "Python", true,
                7, false, now
        );
        assertEquals(3, res7d.getMeta().getRawMatchedRows(), "含重复行共命中 3 条原记录");
        assertEquals(2, res7d.getMeta().getUniqueJobCount(), "按 job_key 去重后应为 2 条唯一岗位");
        assertEquals(1, res7d.getMeta().getObservedValidCount(), "历史 last_seen_at=null 绝不计入有效观测分母");
        assertEquals(1, res7d.getKpi().getLongStandingCount(), "持续观测 35 天应计入长期挂牌");
        assertEquals(100.0, res7d.getKpi().getLongStandingRatioPct());
        assertEquals(1, res7d.getTopActiveCompanies().size());
        assertEquals("活跃厂", res7d.getTopActiveCompanies().get(0).getCompanyName());
        assertEquals(2, res7d.getTopActiveCompanies().get(0).getActiveJobCount());
        assertEquals(23.0, res7d.getTopActiveCompanies().get(0).getAvgSalaryMedianK(), "去重后应保留 dupNew(25K) 与 legacy(21K)，均值 23.0K");
        assertEquals(100.0, res7d.getTopActiveCompanies().get(0).getActiveHrRatioPct());

        // 2. includeInactive=true 时总样本包含关停厂，但高活跃公司榜仍严格排除关停厂
        MarketInsightResponse resWithInactive = service.analyzeJobs(
                all, null,
                null, "南宁", null, null, null, null, "Python", true,
                7, true, now
        );
        assertEquals(3, resWithInactive.getMeta().getUniqueJobCount());
        assertTrue(resWithInactive.getTopActiveCompanies().stream().noneMatch(c -> "关停厂".equals(c.getCompanyName())),
                "已确认关闭岗位绝不能计入当前高活跃招聘公司排行");
    }

    @Test
    void latestRowIndustryAndDiscoveryWindowControlTheSample() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 26, 10, 0);
        BossJobDataEntity old = job(11L, "dup", "hr", "A", "开发", "12-18K", "3-5年", "Java");
        old.setIndustry("计算机软件");
        old.setLastSeenAt(now.minusDays(2));
        BossJobDataEntity closed = job(12L, "dup", "hr", "A", "开发", "12-18K", "3-5年", "Java");
        closed.setIndustry("计算机软件");
        closed.setLastSeenAt(now.minusDays(1));
        closed.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
        BossJobDataEntity revisited = job(13L, "revisit", "hr", "B", "开发", "12-18K", "3-5年", "Java");
        revisited.setIndustry("计算机软件");
        revisited.setFirstSeenAt(now.minusDays(45));
        revisited.setLastSeenAt(now.minusDays(1));
        revisited.setHrActiveStatus("刚刚活跃");
        revisited.setHrStatusObservedAt(now.minusDays(10));
        BossJobDataEntity finance = job(14L, "finance", "hr", "C", "开发", "12-18K", "3-5年", "需计算机软件经验");
        finance.setIndustry("金融");
        finance.setFirstSeenAt(now.minusDays(1));

        MarketInsightResponse result = new MarketInsightService(null, null).analyzeJobs(
                List.of(old, closed, revisited, finance), null,
                null, null, null, null, null, null, null, false, 7, false, now, Map.of(), Map.of(), "计算机软件");
        assertEquals(1, result.getMeta().getUniqueJobCount());
        assertEquals("2026-11-19", result.getMeta().getWindowStart());
        assertTrue(result.getDailyDiscoveryTrend().isEmpty());
        assertEquals(0, result.getKpi().getActiveHrJobCount());
    }

    @Test
    void unlabelledIndustryBucketCanBeUsedAsAnExactFilter() {
        LocalDateTime now = LocalDateTime.of(2026, 11, 26, 10, 0);
        BossJobDataEntity unlabelled = job(1L, "no-industry", "hr", "A", "开发", "12-18K", "3-5年", "Java");
        unlabelled.setIndustry("  ");
        BossJobDataEntity labelled = job(2L, "labelled", "hr", "B", "开发", "12-18K", "3-5年", "Java");
        labelled.setIndustry("计算机软件");

        MarketInsightResponse result = new MarketInsightService(null, null).analyzeJobs(
                List.of(unlabelled, labelled), null,
                null, null, null, null, null, null, null, false, 0, false, now, Map.of(), Map.of(), "未标注行业");
        assertEquals(1, result.getMeta().getUniqueJobCount());
        assertEquals("未标注行业", result.getIndustryFinancingMatrix().get(0).getIndustry());
    }

    @Test
    void crossIndustrySkillCatalogExtractsNonTechRolesAndAvoidsFalsePositives() {
        MarketInsightService service = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 30, 10, 0);

        BossJobDataEntity ops = job(101L, "ops1", "u1", "星光电商", "高级电商运营", "12-18K", "3-5年",
                "负责抖音电商店铺运营、千川投流、提升GMV与ROI，擅长用户增长、私域社群运营和Excel数据复盘，https://example.com");
        BossJobDataEntity fin = job(102L, "fin1", "u2", "锦程制造", "财务经理", "15-22K", "5-10年",
                "持有CPA或中级会计职称，负责总账核算、税务筹划、合并报表与预算管理，熟练使用SAP/用友软件。");
        BossJobDataEntity design = job(103L, "des1", "u3", "创意工坊", "资深UI设计师", "14-20K", "3-5年",
                "精通Figma、交互设计与视觉规范，了解AIGC绘图和Photoshop，有电商详情页设计经验。");
        BossJobDataEntity supply = job(104L, "sup1", "u4", "精工科技", "供应链采购主管", "10-16K", "3-5年",
                "负责供应商开发、采购管理、仓储物流排产及ISO9001质量体系跟进，需跨部门协作和项目管理能力。");
        BossJobDataEntity pm = job(105L, "pm1", "u5", "星尘软件", "高级项目经理", "20-30K", "5-10年",
                "负责软件交付的项目管理与跨部门协作，编制项目进度计划并跟踪关键路径，参与供应商 sourcing 比选与总体规划评审。");

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .coreSkills(List.of("电商运营/投流", "数据分析/BI"))
                .bonusSkills(List.of("私域/社群运营"))
                .build();

        MarketInsightResponse resp = service.analyzeJobs(
                List.of(ops, fin, design, supply, pm), profile,
                null, null, null, null, null, null, null, false, 0, false, now
        );

        Map<String, SkillFrequencyItem> skillMap = resp.getTopSkills().stream()
                .collect(Collectors.toMap(SkillFrequencyItem::getSkill, s -> s));

        assertTrue(skillMap.containsKey("电商运营/投流"));
        assertEquals(CrossIndustrySkillCatalog.CAT_PRODUCT_OPS, skillMap.get("电商运营/投流").getCategory());
        assertEquals("CORE", skillMap.get("电商运营/投流").getUserSkillStatus());

        assertTrue(skillMap.containsKey("税务筹划/合并报表"));
        assertEquals(CrossIndustrySkillCatalog.CAT_FINANCE_LEGAL, skillMap.get("税务筹划/合并报表").getCategory());
        assertTrue(skillMap.containsKey("审计/CPA/会计职称"));
        assertTrue(skillMap.containsKey("UI/UX设计"));
        assertEquals(CrossIndustrySkillCatalog.CAT_DESIGN_MEDIA, skillMap.get("UI/UX设计").getCategory());
        assertTrue(skillMap.containsKey("供应链/采购管理"));
        assertEquals(CrossIndustrySkillCatalog.CAT_ENGINEERING_SUPPLY, skillMap.get("供应链/采购管理").getCategory());
        assertTrue(skillMap.containsKey("项目管理/跨部门协作"));
        assertEquals(CrossIndustrySkillCatalog.CAT_GENERAL, skillMap.get("项目管理/跨部门协作").getCategory());

        // 通用管理文案不应把软件 PM 岗标成建筑施工或外贸细分技能
        for (String niche : List.of("建筑/规划设计", "施工组织/进度管理", "外贸寻源/验货")) {
            assertFalse(skillMap.containsKey(niche), "行情技能榜单不应出现细分词条 " + niche);
        }
        assertFalse(resp.getSkillCategoryBreakdown().isEmpty());

        // 0-Key 跨行业本地文本技能抽取验证
        List<String> extracted = CrossIndustrySkillCatalog.extractSkillsFromText(
                "3年品牌公关与大客户销售经验，熟悉CRM管理、招投标和预算管理，擅长PPT汇报和英语六级读写。", 12);
        assertTrue(extracted.contains("品牌公关/传播"));
        assertTrue(extracted.contains("商务拓展/B端销售"));
        assertTrue(extracted.contains("财务分析/预算"));
        assertTrue(extracted.contains("英语/外语能力"));
    }

    @Test
    void crossPlatformAggregationDeduplicatesSameRoleEnrichesFieldsAndPreservesPlatformBreakdown() {
        MarketInsightService service = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 30, 12, 0);

        // Boss 岗位：有薪资与精准坐标，缺 JD
        BossJobDataEntity bossDup = job(1L, "b1", "hr1", "星辰科技", "高级电商运营", "18-24K", "3-5年", "");
        bossDup.setLocation("南宁·青秀区");
        bossDup.setLongitude(108.38);
        bossDup.setLatitude(22.81);
        bossDup.setGeoSource("BOSS_RAW");
        bossDup.setFirstSeenAt(now.minusDays(3));
        bossDup.setLastSeenAt(now);

        // 智联同公司（带“有限公司”尾缀）同城同岗：有完整 JD，应与 Boss 合并去重并互补 JD
        BossJobDataEntity zhilianDup = job(2L, "z1", "", "星辰科技有限公司", "高级电商运营（急招）", "18-24K", "3-5年",
                "负责抖音电商店铺运营、千川投流、用户增长与私域运营。");
        zhilianDup.setLocation("南宁");
        zhilianDup.setIndustry("电子商务");
        zhilianDup.setFirstSeenAt(now.minusDays(2));
        zhilianDup.setLastSeenAt(now);

        // 猎聘同公司不同城市（上海）：绝不可误合并
        BossJobDataEntity liepinDiffCity = job(3L, "l1", "", "星辰科技有限公司", "高级电商运营", "24-32K", "3-5年",
                "上海大区电商运营和品牌策划。");
        liepinDiffCity.setLocation("上海·浦东新区");
        liepinDiffCity.setFirstSeenAt(now.minusDays(1));
        liepinDiffCity.setLastSeenAt(now);

        // 51job 独立新岗位
        BossJobDataEntity job51Unique = job(4L, "j51_1", "", "海川金融", "财务分析专员", "10-14K", "1-3年",
                "负责财务分析、预算管理与税务筹划。");
        job51Unique.setLocation("南宁·良庆区");
        job51Unique.setFirstSeenAt(now.minusDays(1));
        job51Unique.setLastSeenAt(now);

        Map<String, List<BossJobDataEntity>> byPlatform = new LinkedHashMap<>();
        byPlatform.put(ScoringModels.PLATFORM_BOSS, List.of(bossDup));
        byPlatform.put(ScoringModels.PLATFORM_ZHILIAN, List.of(zhilianDup));
        byPlatform.put(ScoringModels.PLATFORM_LIEPIN, List.of(liepinDiffCity));
        byPlatform.put(ScoringModels.PLATFORM_JOB51, List.of(job51Unique));

        Map<String, String> grades = Map.of(
                "boss::" + BossService.buildBossJobKey(bossDup), "S",
                "zhilian::" + BossService.buildBossJobKey(zhilianDup), "S",
                "liepin::" + BossService.buildBossJobKey(liepinDiffCity), "A",
                "job51::" + BossService.buildBossJobKey(job51Unique), "B"
        );

        MarketInsightResponse resp = service.analyzeCrossPlatformJobs(
                byPlatform, null,
                null, null, null, null, null, null, null, false,
                0, false, now, grades, Map.of(), null, null, false
        );

        assertTrue(resp.getMeta().isCrossPlatform());
        assertEquals(4, resp.getMeta().getRawMatchedRows());
        assertEquals(3, resp.getMeta().getUniqueJobCount(), "Boss 与智联的同城同岗应去重合并为 1 条，跨城与独立岗保留");
        assertEquals(1, resp.getMeta().getCrossPlatformMergedCount());
        assertEquals(3, resp.getMeta().getJdValidCount(), "Boss 缺 JD 应从智联同岗无损互补后纳入统计");
        assertEquals(4, resp.getPlatformBreakdown().size());
        assertEquals(2, resp.getKpi().getHighGradeJobCount(), "S+A 应精确计为 2 岗");

        // 确认合并点位记录了双平台来源、保留了 Boss 精准坐标与商圈，且互补了智联的完整 JD
        MapJobPoint mergedPoint = resp.getGeoMap().getPoints().stream()
                .filter(p -> p.getJobName() != null && p.getJobName().contains("高级电商运营") && "南宁".equals(p.getCity()))
                .findFirst().orElseThrow();
        assertTrue(mergedPoint.getSourcePlatforms().containsAll(List.of("boss", "zhilian")));
        assertEquals(108.38, mergedPoint.getLongitude());
        assertEquals("青秀区", mergedPoint.getDistrict(), "跨平台合并应保留更精细的行政区信息");
        // 不应污染调用方原始实体
        assertEquals("", bossDup.getJobDescription());
    }

    @Test
    void crossPlatformAggregationUsesStableRankAwarePrimaryAndKeepsActiveSources() {
        var service = new MarketInsightService(null, null);
        var now = LocalDateTime.of(2026, 11, 30, 12, 0);
        var boss = job(1L, "m1", "", "星辰科技", "高级电商运营", "8-10K", "3-5年", "");
        var zhilian = job(2L, "m2", "", "星辰科技有限公司", "高级电商运营", "面议", "3-5年", "负责店铺与私域运行，汇总销售指标。");
        var liepin = job(3L, "m3", "", "星辰科技", "高级电商运营", "25-30K", "3-5年", "负责渠道经营、投流复盘与营销活动。");
        for (var listing : List.of(boss, zhilian, liepin)) {
            listing.setLocation("成都·高新区");
            listing.setLastSeenAt(now);
        }
        var byPlatform = new LinkedHashMap<String, List<BossJobDataEntity>>();
        byPlatform.put("boss", List.of(boss));
        byPlatform.put("zhilian", List.of(zhilian));
        byPlatform.put("liepin", List.of(liepin));
        var normal = aggregate(service, byPlatform, now, false);
        var reversed = aggregate(service, byPlatform.reversed(), now, false);
        assertEquals(1, normal.getMeta().getUniqueJobCount());
        assertEquals(27.5, normal.getKpi().getSalaryMedianK());
        assertEquals(normal.getKpi().getSalaryMedianK(), reversed.getKpi().getSalaryMedianK());

        zhilian.setJobName("初级电商运营");
        assertEquals(2, aggregate(service, byPlatform, now, false).getMeta().getUniqueJobCount());
        zhilian.setJobName("高级电商运营");
        zhilian.setLocation("");
        assertEquals(2, aggregate(service, byPlatform, now, false).getMeta().getUniqueJobCount());
        zhilian.setLocation("成都·高新区");

        liepin.setRecruitmentStatus("已关闭");
        var withHistory = aggregate(service, byPlatform, now, true);
        assertEquals(1, withHistory.getMeta().getUniqueJobCount());
        assertEquals(1, withHistory.getKpi().getActiveJobs());
        assertEquals(0, withHistory.getVacancyLifecycle().getClosedJobCount());
    }

    @Test
    void aggregateKeepsSecondaryChangesAndGeocodesTheActualAddressSource() {
        var service = new MarketInsightService(null, null);
        var now = LocalDateTime.of(2026, 11, 30, 12, 0);
        var boss = job(4L, "b4", "", "远航科技", "高级产品经理", "20-28K", "3-5年", "规划需求和产品路线。");
        boss.setLocation("成都·高新区");
        boss.setLastSeenAt(now);
        var secondary = job(88L, "z4", "", "远航科技有限公司", "高级产品经理", "面议", "3-5年", "");
        secondary.setLocation("成都·高新区");
        secondary.setCompanyAddress("成都市高新区模拟科技园 1 号");
        secondary.setLastSeenAt(now);
        var otherCity = job(5L, "l5", "", "远航科技有限公司", "增长运营", "12-16K", "3-5年", "增长活动");
        otherCity.setLocation("西安·高新区");
        otherCity.setLastSeenAt(now);
        var changeLog = mock(JobChangeLogService.class);
        when(changeLog.loadRecentChangesFeed("zhilian", 30, Integer.MAX_VALUE)).thenReturn(List.of(
                ScoringModels.JobChangeItemDto.builder().platform("zhilian").jobKey(BossService.buildBossJobKey(secondary))
                        .changeType(JobChangeLogService.TYPE_SALARY_UP).detectedAt(now.minusHours(1)).build()));
        service.setJobChangeLogService(changeLog);

        var result = aggregate(service, Map.of("boss", List.of(boss), "zhilian", List.of(secondary),
                "liepin", List.of(otherCity)), now, false);
        assertEquals(1, result.getVacancyLifecycle().getRecentChangeCount());
        assertEquals("zhilian", result.getVacancyLifecycle().getRecentChanges().getFirst().getPlatform());
        assertEquals(Map.of("zhilian", List.of(88L)), result.getGeoMap().getBackfillJobIdsByPlatform());
        assertEquals("boss", result.getGeoMap().getPoints().stream().filter(point -> point.getId() == 4L)
                .findFirst().orElseThrow().getPlatform());
        assertEquals(Set.of("成都·高新区", "西安·高新区"),
                result.getDistrictStats().stream().map(DistrictStatItem::getDistrict).collect(Collectors.toSet()));
        assertEquals(1, result.getTopActiveCompanies().size());
        assertEquals(2, result.getTopActiveCompanies().getFirst().getActiveJobCount());
    }

    @Test
    void emptyAggregateBackfillMeansAllPlatformsAndExplicitSelectionsStayScoped() {
        GeoLocationService geo = mock(GeoLocationService.class);
        var controller = new ScoringController(null, null, null, null, geo, null, null, null,
                null, null, null, null, null, null, null);
        controller.backfillAllPlatformsGeo(Map.of("platformJobIds", Map.of()));
        for (String platform : ScoringModels.ALL_PLATFORMS) {
            verify(geo).backfillMissingJobCoordinates(platform, null);
        }
        clearInvocations(geo);
        controller.backfillAllPlatformsGeo(Map.of("platformJobIds", Map.of("zhilian", List.of(88L))));
        verify(geo).backfillMissingJobCoordinates("zhilian", Set.of(88L));
        verifyNoMoreInteractions(geo);
    }

    @Test
    void savedCatalogSkillMatchesItsAliasesInRuleScoring() {
        var service = new PreScreenScoringService(null, null);
        var profile = PreferenceProfileDto.builder().coreSkills(List.of("大模型/LLM"))
                .bonusSkills(List.of("Agent/智能体")).build();
        var listing = job(9L, "tech-9", "", "模拟科技", "模型应用工程师", "16-22K", "3-5年",
                "负责大模型应用落地与智能体流程编排。");
        var evaluation = service.evaluateSingleBossJob(listing, profile, Set.of(), Set.of(), Set.of(), null,
                LocalDateTime.of(2026, 11, 30, 12, 0));
        assertTrue(evaluation.getDimensionScoresJson().contains("核心技能命中 1/1"));
    }

    @Test
    void sampleConfidenceAndSalaryHistogramReflectThresholdsAndExpectedRange() {
        assertEquals("NONE", MarketInsightService.evaluateSampleConfidence(0, 0).getLevel());
        assertFalse(MarketInsightService.evaluateSampleConfidence(0, 0).isLowSampleWarning());

        SampleConfidence insuff = MarketInsightService.evaluateSampleConfidence(6, 6);
        assertEquals("INSUFFICIENT", insuff.getLevel());
        assertTrue(insuff.isLowSampleWarning());

        SampleConfidence lowBySalary = MarketInsightService.evaluateSampleConfidence(42, 18);
        assertEquals("LOW", lowBySalary.getLevel());
        assertTrue(lowBySalary.isLowSampleWarning(), "有效薪资样本不足 30 条时仍应给出低样本提醒");

        SampleConfidence moderate = MarketInsightService.evaluateSampleConfidence(35, 32);
        assertEquals("MODERATE", moderate.getLevel());
        assertFalse(moderate.isLowSampleWarning());

        SampleConfidence high = MarketInsightService.evaluateSampleConfidence(96, 84);
        assertEquals("HIGH", high.getLevel());
        assertFalse(high.isLowSampleWarning());

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(26)
                .build();
        List<SalaryHistogramBucket> hist = MarketInsightService.buildSalaryHistogram(
                List.of(6.5, 10.0, 15.0, 20.0, 28.0, 42.0, 60.0), profile
        );
        assertEquals(7, hist.size());
        Map<String, SalaryHistogramBucket> byLabel = hist.stream()
                .collect(Collectors.toMap(SalaryHistogramBucket::getLabel, b -> b));
        assertEquals(1, byLabel.get("<8K").getJobCount());
        assertFalse(byLabel.get("<8K").isInExpectedRange());
        assertFalse(byLabel.get("8-12K").isInExpectedRange());
        assertTrue(byLabel.get("12-18K").isInExpectedRange());
        assertTrue(byLabel.get("18-25K").isInExpectedRange());
        assertTrue(byLabel.get("25-35K").isInExpectedRange());
        assertFalse(byLabel.get("35-50K").isInExpectedRange());
        assertFalse(byLabel.get("50K+").isInExpectedRange());
    }

    @Test
    void marketSampleSummaryServiceRespectsZeroKeySanitizesPiiAndRecoversFromMalformedJson() {
        MarketInsightService insightService = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 11, 30, 14, 0);

        BossJobDataEntity sample = job(201L, "s1", "u1", "远景电商", "内容运营主管", "14-20K", "3-5年",
                "负责小红书与抖音矩阵内容运营，熟悉爆款选题与转化复盘。联系HR王先生 13812345678 或 hr@yuanjing.cn。");
        sample.setLocation("杭州·余杭区");
        sample.setFirstSeenAt(now.minusDays(2));
        sample.setLastSeenAt(now);

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .targetRoles(List.of("内容运营 profile@example.com"))
                .homeCity("杭州")
                .expectedSalaryMinK(15)
                .expectedSalaryMaxK(22)
                .coreSkills(List.of("内容运营 core@example.com"))
                .bonusSkills(List.of("活动策划 bonus@example.com"))
                .build();
        MarketInsightResponse insight = insightService.analyzeJobs(
                List.of(sample), profile, null, null, null, null, null, null, null, false, 0, false, now
        );

        // 1. 0-Key 未配置 AI 时友好返回，不抛异常
        MarketSampleSummaryService zeroKeySvc = new MarketSampleSummaryService(insightService, null, null);
        AiMarketSummaryDto zeroKeyRes = zeroKeySvc.summarizeFromBundle(insight, List.of(sample), profile);
        assertFalse(zeroKeyRes.isSuccess());
        assertFalse(zeroKeyRes.isAiConfigured());

        // 2. 注入 LLM 桩：验证脱敏、低样本提示与 1 次 JSON 修复重试
        AtomicInteger callCount = new AtomicInteger(0);
        AtomicReference<String> capturedUserPrompt = new AtomicReference<>();
        zeroKeySvc.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            int n = callCount.incrementAndGet();
            if (n == 1) {
                capturedUserPrompt.set(user);
                return new AiService.AiChatResult("not-valid-json {{{", "mock-model", "chat/completions", 100, 20, 120, 50L);
            }
            return new AiService.AiChatResult("""
                    {
                      "marketTemperature": "杭州内容运营样本较少但挂牌中位接近期望区间。",
                      "implicitRequirements": ["强调小红书与抖音双平台爆款起号经验"],
                      "skillGapAdvice": ["在简历中量化内容转化率与爆文率，切忌虚构数据"],
                      "salaryNegotiationTips": ["当前样本不足30条，建议多采集几轮后再锁定16-20K议价区间"],
                      "sampleBasedDisclaimer": "基于1条样本提炼，仅供初步参考。"
                    }
                    """, "mock-model", "chat/completions", 100, 120, 220, 80L);
        });

        AiMarketSummaryDto aiRes = zeroKeySvc.summarizeFromBundle(insight, List.of(sample), profile);
        assertTrue(aiRes.isSuccess());
        assertTrue(aiRes.isAiConfigured());
        assertEquals(2, callCount.get(), "首次 JSON 损坏应自动执行 1 次 JSON 修复");
        assertEquals("mock-model", aiRes.getModelUsed());
        assertEquals(1, aiRes.getJdAnalyzedCount());
        assertEquals(1, aiRes.getImplicitRequirements().size());
        assertFalse(capturedUserPrompt.get().contains("13812345678"), "外发 Prompt 必须脱敏手机号");
        assertFalse(capturedUserPrompt.get().contains("hr@yuanjing.cn"), "外发 Prompt 必须脱敏邮箱");
        assertFalse(capturedUserPrompt.get().contains("@example.com"));
        assertTrue(capturedUserPrompt.get().contains("低于 30 条基准"), "低样本必须显式提醒模型");
        assertTrue(aiRes.getSampleBasedDisclaimer().contains("样本仍在积累中"));

        zeroKeySvc.setLlmCallerForTesting((sys, user, expectJson, timeout) ->
                new AiService.AiChatResult("{}", "mock-model", "chat/completions", 10, 2, 12, 5L));
        assertFalse(zeroKeySvc.summarizeFromBundle(insight, List.of(sample), profile).isSuccess());
    }

    @Test
    void marketInsightLivePreScreenLookupAppliesJobContentBlacklistUnconditionally() {
        BossService bossService = mock(BossService.class);
        when(bossService.getBlackCompanies()).thenReturn(Set.of());
        when(bossService.getBlackJobs()).thenReturn(Set.of());
        when(bossService.getBlackJobContents()).thenReturn(Set.of("招转培"));
        when(bossService.getBlackRecruiters()).thenReturn(Set.of());

        BossJobDataEntity scamJob = job(901L, "e901", "u901", "某普通科技公司", "Java开发工程师",
                "16-22K", "1-3年", "入职需先签署招转培协议。");
        String jobKey = BossService.buildBossJobKey(scamJob);

        com.zeqi.application.scoring.entity.JobEvaluationEntity cachedEval =
                new com.zeqi.application.scoring.entity.JobEvaluationEntity();
        cachedEval.setPlatform(ScoringModels.PLATFORM_BOSS);
        cachedEval.setJobKey(jobKey);
        cachedEval.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        cachedEval.setPromptVersion(PreScreenScoringService.PRE_SCREEN_VERSION);
        cachedEval.setGrade("A");
        cachedEval.setTotalScore(76.5);
        cachedEval.setVetoTriggered(0);

        com.zeqi.application.scoring.mapper.JobEvaluationMapper evalMapper =
                mock(com.zeqi.application.scoring.mapper.JobEvaluationMapper.class);
        when(evalMapper.selectList(any())).thenReturn(List.of(cachedEval));

        MarketInsightService insightService = new MarketInsightService(bossService, null);
        org.springframework.test.util.ReflectionTestUtils.setField(insightService, "evaluationMapper", evalMapper);

        // 即使旧配置里 vetoBlacklist=false，全局正文黑名单也必须无条件强制生效并将 A 级降为 D 级
        PreferenceProfileDto legacyProfile = PreferenceProfileDto.builder()
                .hardVetoRules(ScoringModels.HardVetoRules.builder().vetoBlacklist(false).build())
                .build();
        Object lookup = org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                insightService, "loadEffectivePreScreenLookup",
                ScoringModels.PLATFORM_BOSS, List.of(scamJob), legacyProfile, null);
        @SuppressWarnings("unchecked")
        Map<String, String> grades = (Map<String, String>) org.springframework.test.util.ReflectionTestUtils.invokeMethod(lookup, "gradesByJobKey");
        assertNotNull(grades);
        assertEquals("D", grades.get(jobKey), "市场行情实时分级必须命中正文黑名单并降为 D 级");
    }

    @Test
    void crossPlatformAggregationPreservesJdCompleteFalseSoDegreeBreakdownMatchesSinglePlatform() {
        MarketInsightService insightService = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 12, 24, 17, 0);

        BossJobDataEntity zhilianSummary = job(911L, "zl-summary-1", null, "星云科技", "运营专员",
                "10-15K", "1-3年", "要求本科及以上学历。");
        zhilianSummary.setDegree("学历不限");
        zhilianSummary.setJdComplete(false);
        zhilianSummary.setFirstSeenAt(now.minusDays(1));
        zhilianSummary.setLastSeenAt(now);

        MarketInsightResponse single = insightService.analyzeJobs(
                List.of(zhilianSummary), null, null, null, null, null, null, null, null,
                false, 0, false, now, Map.of(), Map.of(), null, null, false);
        MarketInsightResponse cross = aggregate(
                insightService, Map.of(ScoringModels.PLATFORM_ZHILIAN, List.of(zhilianSummary)), now, false);

        assertEquals(1, single.getDegreeBreakdown().size());
        assertEquals("学历不限", single.getDegreeBreakdown().get(0).getName());
        assertEquals(1, cross.getDegreeBreakdown().size());
        assertEquals("学历不限", cross.getDegreeBreakdown().get(0).getName(),
                "跨平台聚合必须保留 jdComplete=false，不得将摘要误当完整正文判为本科");
    }

    @Test
    void mergesSameDistrictWithAndWithoutSuffixAcrossPlatforms() {
        MarketInsightService insightService = new MarketInsightService(null, null);
        LocalDateTime now = LocalDateTime.of(2026, 12, 25, 16, 0);

        BossJobDataEntity bossJob = job(921L, "boss-qx-1", null, "广西甘化", "电商运营", "5-8K", "1-3年", "负责电商运营");
        bossJob.setLocation("南宁·青秀区");
        bossJob.setFirstSeenAt(now.minusDays(1));
        bossJob.setLastSeenAt(now);

        BossJobDataEntity zhilianJob = job(922L, "zl-qx-1", null, "智联企业", "产品经理", "8-12K", "3-5年", "负责产品规划");
        zhilianJob.setLocation("南宁·青秀·津头");
        zhilianJob.setFirstSeenAt(now.minusDays(1));
        zhilianJob.setLastSeenAt(now);

        MarketInsightResponse cross = aggregate(
                insightService,
                Map.of(
                        ScoringModels.PLATFORM_BOSS, List.of(bossJob),
                        ScoringModels.PLATFORM_ZHILIAN, List.of(zhilianJob)
                ),
                now,
                false
        );

        assertEquals(1, cross.getDistrictStats().size(), "同城「青秀」与「青秀区」必须合并为同一区域统计");
        assertEquals("青秀区", cross.getDistrictStats().get(0).getDistrict());
        assertEquals(2, cross.getDistrictStats().get(0).getJobCount());
    }

    private static MarketInsightResponse aggregate(
            MarketInsightService service, Map<String, List<BossJobDataEntity>> platforms,
            LocalDateTime now, boolean history
    ) {
        return service.analyzeCrossPlatformJobs(platforms, null,
                null, null, null, null, null, null, null, false,
                0, history, now, Map.of(), Map.of(), null, null, false);
    }

    private static BossJobDataEntity job(
            Long id, String eid, String uid, String company, String title, String salary, String exp, String jd
    ) {
        BossJobDataEntity j = new BossJobDataEntity();
        j.setId(id);
        j.setEncryptId(eid);
        j.setEncryptUserId(uid);
        j.setCompanyName(company);
        j.setJobName(title);
        j.setSalary(salary);
        j.setExperience(exp);
        j.setJobDescription(jd);
        j.setObservationStatus(BossService.OBS_ACTIVE);
        j.setDeliveryStatus("未投递");
        return j;
    }
}
