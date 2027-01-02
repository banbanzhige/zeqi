package com.zeqi.application.scoring;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.zeqi.application.entity.AiEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.controller.SkillCatalogController;
import com.zeqi.application.scoring.dto.MarketInsightModels.MarketInsightResponse;
import com.zeqi.application.scoring.dto.MarketInsightModels.SkillFrequencyItem;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.dto.SkillCatalogModels.*;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.mapper.UserSkillCatalogEntryMapper;
import com.zeqi.application.scoring.service.*;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import org.apache.ibatis.mapping.Environment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.TransactionSystemException;
import org.springframework.transaction.support.DefaultTransactionStatus;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * T-20：跨行业技能词库外置扩充、分层覆盖管理、三处词典收口、JSON 词包导入导出及本地 JD 新词发现单测。
 */
class SkillCatalogServiceTest {

    @TempDir
    Path tempDir;

    @AfterEach
    void cleanupRuntimeSnapshot() {
        CrossIndustrySkillCatalog.resetRuntimeSnapshot();
    }

    private record CatalogFixture(SkillCatalogService service, UserSkillCatalogEntryMapper mapper, SQLiteDataSource dataSource) {}

    private SkillCatalogService createCatalogService(String dbName) {
        return createCatalogFixture(dbName).service();
    }

    private CatalogFixture createCatalogFixture(String dbName) {
        Path dbFile = tempDir.resolve(dbName);
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dbFile);

        ScoringSchemaInitializer initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();
        initializer.ensureSchema(); // 幂等

        MybatisConfiguration cfg = new MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        cfg.addMapper(UserSkillCatalogEntryMapper.class);
        cfg.setEnvironment(new Environment("test", new SpringManagedTransactionFactory(), ds));
        var sessionFactory = new MybatisSqlSessionFactoryBuilder().build(cfg);
        SqlSessionTemplate sqlSessionTemplate = new SqlSessionTemplate(sessionFactory);
        UserSkillCatalogEntryMapper mapper = sqlSessionTemplate.getMapper(UserSkillCatalogEntryMapper.class);

        SkillCatalogService service = new SkillCatalogService(mapper, new DataSourceTransactionManager(ds), null);
        service.initRuntimeSnapshot();
        return new CatalogFixture(service, mapper, ds);
    }

    private static BossJobDataEntity sampleJob(
            long id, String title, String industry, String labelsJson, String jd
    ) {
        BossJobDataEntity e = new BossJobDataEntity();
        e.setId(id);
        e.setEncryptId("j-" + id);
        e.setEncryptUserId("u-" + id);
        e.setCompanyName("测试企业" + id);
        e.setJobName(title);
        e.setIndustry(industry);
        e.setSalary("12-18K");
        e.setExperience("3-5年");
        e.setJobLabels(labelsJson);
        e.setJobDescription(jd);
        e.setObservationStatus("ACTIVE");
        e.setDeliveryStatus("未投递");
        e.setFirstSeenAt(LocalDateTime.of(2026, 12, 6, 10, 0));
        e.setLastSeenAt(LocalDateTime.of(2026, 12, 6, 12, 0));
        return e;
    }

    @Test
    void builtinJsonLoadsExpandedNonTechCatalogAndProtectsWordBoundaries() {
        List<CrossIndustrySkillCatalog.SkillDefinition> builtin = CrossIndustrySkillCatalog.builtinSkills();
        assertTrue(builtin.size() >= 165, "扩充后内置词库应不少于 165 条");
        assertTrue(CrossIndustrySkillCatalog.managedCategories().contains(CrossIndustrySkillCatalog.CAT_MEDICAL_HEALTH));
        assertTrue(CrossIndustrySkillCatalog.managedCategories().contains(CrossIndustrySkillCatalog.CAT_EDUCATION_CONTENT));
        assertTrue(CrossIndustrySkillCatalog.managedCategories().contains(CrossIndustrySkillCatalog.CAT_TRADE_SERVICE));

        // 医疗、教育、外贸、建筑等非技术领域均可直接提取
        List<String> extracted = CrossIndustrySkillCatalog.extractSkillsFromText(
                "熟悉临床试验CRA监查与GMP合规，了解Revit BIM建模、一级建造师、外贸单证信用证与教师资格证。", 12);
        assertTrue(extracted.contains("临床试验/CRA/CRC"));
        assertTrue(extracted.contains("医药注册/GMP质量"));
        assertTrue(extracted.contains("建筑/土木/BIM工程"));
        assertTrue(extracted.contains("外贸单证/报关结汇"));
        assertTrue(extracted.contains("学科教学/教师资格"));

        // 严格词边界保护：Google 不应命中 Golang，email 不应命中 AI应用
        List<String> safeExtracted = CrossIndustrySkillCatalog.extractSkillsFromText(
                "Please email Google support via https://example.com for good details.", 10);
        assertFalse(safeExtracted.contains("Golang"));
        assertFalse(safeExtracted.contains("AI应用"));
    }

    @Test
    void builtinCatalogSeparatesDistinctSkillsAndPreservesLegacyResumeAndIntroductionTerms() {
        Map<String, String> distinctSkills = Map.of(
                "SQL Server", "Oracle", "Git", "Linux", "HTML5", "JavaScript", "CSS3", "JavaScript",
                "MyBatis", "Spring Boot", "Flask", "FastAPI", "GraphQL", "微服务", "Tailwind CSS", "Next.js");
        distinctSkills.forEach((term, unrelatedSkill) -> {
            String jd = "熟悉 " + term.toLowerCase(java.util.Locale.ROOT);
            assertTrue(CrossIndustrySkillCatalog.extractSkillsFromText(jd, 10).contains(term));
            assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(jd, unrelatedSkill));
        });

        String intro = "使用 SQLite 和 Angular，有会计和招聘经验，了解前端、后端、全栈、运维、测试、算法及产品经理岗位。";
        List<String> legacy = List.of("SQLite", "Angular", "会计", "招聘", "前端", "后端", "全栈", "运维", "测试", "算法", "产品经理");
        var resume = new ResumeParserService(null, null).parse(intro, false).draft();
        List<String> resumeSkills = new ArrayList<>(resume.getCoreSkills());
        resumeSkills.addAll(resume.getBonusSkills());
        assertTrue(resumeSkills.containsAll(legacy), resumeSkills::toString);

        AiEntity aiConfig = new AiEntity();
        aiConfig.setIntroduce(intro);
        AiService ai = mock(AiService.class);
        when(ai.getAiConfig()).thenReturn(aiConfig);
        var preferences = new PreferenceProfileService(mock(UserPreferenceProfileMapper.class), ai, null);
        List<String> profileSkills = preferences.getOrCreateActiveProfile().getCoreSkills();
        assertTrue(profileSkills.containsAll(legacy), profileSkills::toString);
    }

    @Test
    void builtinCatalogCoversTheThreeThinnestNonTechCategories() {
        List<CrossIndustrySkillCatalog.SkillDefinition> builtin = CrossIndustrySkillCatalog.builtinSkills();
        Map<String, Long> byCategory = builtin.stream()
                .collect(Collectors.groupingBy(CrossIndustrySkillCatalog.SkillDefinition::category, Collectors.counting()));
        assertTrue(byCategory.get(CrossIndustrySkillCatalog.CAT_ENGINEERING_SUPPLY) >= 23,
                "制造/供应链/工程应不少于 23 条");
        assertTrue(byCategory.get(CrossIndustrySkillCatalog.CAT_TRADE_SERVICE) >= 14,
                "外贸/物流/零售服务应不少于 14 条");
        assertTrue(byCategory.get(CrossIndustrySkillCatalog.CAT_FINANCE_LEGAL) >= 21,
                "财务/金融/法务应不少于 21 条");
        assertTrue(builtin.size() >= 217, "扩充后内置词库应不少于 217 条");

        var byKey = CrossIndustrySkillCatalog.builtinByKey();
        for (String key : List.of("builtin:eng_npi", "builtin:eng_sqe", "builtin:eng_semi",
                "builtin:trd_overseas_wh", "builtin:trd_compliance", "builtin:trd_customs",
                "builtin:fin_internal_ctrl", "builtin:fin_aml_kyc", "builtin:fin_risk_model")) {
            var def = byKey.get(key);
            assertNotNull(def, "缺少新增词条: " + key);
            assertTrue(def.aliases().stream().anyMatch(a -> !a.isEmpty()), key + " 必须有可用别名");
        }
    }

    @Test
    void newNonTechEntriesExtractFromChineseJdsAndTheirOwnAliases() {
        List<String> extracted = CrossIndustrySkillCatalog.extractSkillsFromText(
                "负责 NPI 新品导入与试产验证，推动量产爬坡，主导 DFM 评审与 PPAP 签署；"
                        + "同时管理供应商质量，处理来料检验与 AQL 抽检，跟进海外仓与尾程派送时效。", 20);
        assertTrue(extracted.contains("新品导入/NPI"), extracted::toString);
        assertTrue(extracted.contains("供应商质量/SQE"), extracted::toString);
        assertTrue(extracted.contains("海外仓/本地履约"), extracted::toString);

        List<String> regulated = CrossIndustrySkillCatalog.extractSkillsFromText(
                "建立反洗钱与可疑交易报送机制，完善客户身份识别；负责海关归类与 AEO 认证，跟踪出口管制与实体清单；"
                        + "推进内控体系建设与 SOX 合规。", 20);
        assertTrue(regulated.contains("反洗钱/KYC合规"), regulated::toString);
        assertTrue(regulated.contains("关务归类/AEO认证"), regulated::toString);
        assertTrue(regulated.contains("贸易合规/出口管制"), regulated::toString);
        assertTrue(regulated.contains("内控体系/SOX合规"), regulated::toString);
    }

    @Test
    void englishAliasesLetEnglishJdsHitLegacyChineseCanonicalEntries() {
        Map<String, String> canonicalOf = CrossIndustrySkillCatalog.builtinSkills().stream()
                .collect(Collectors.toMap(CrossIndustrySkillCatalog.SkillDefinition::skillKey,
                        CrossIndustrySkillCatalog.SkillDefinition::canonical));

        List<String> finance = CrossIndustrySkillCatalog.extractSkillsFromText(
                "Own month-end closing and reconcile the general ledger; support payroll and performance management cycles.", 20);
        assertTrue(finance.contains(canonicalOf.get("builtin:fin_gl")), finance::toString);
        assertTrue(finance.contains(canonicalOf.get("builtin:hr_comp")), finance::toString);

        List<String> tech = CrossIndustrySkillCatalog.extractSkillsFromText(
                "Build deep learning models over data mining pipelines and serve them as distributed systems.", 20);
        assertTrue(tech.contains(canonicalOf.get("builtin:tech_dl")), tech::toString);
        assertTrue(tech.contains(canonicalOf.get("builtin:tech_data_mining")), tech::toString);
        assertTrue(tech.contains(canonicalOf.get("builtin:tech_distributed")), tech::toString);

        List<String> supplyChain = CrossIndustrySkillCatalog.extractSkillsFromText(
                "Lead strategic sourcing and supply chain management, drive lean manufacturing and run freight forwarding for sea freight.", 20);
        assertTrue(supplyChain.contains(canonicalOf.get("builtin:eng_supply")), supplyChain::toString);
        assertTrue(supplyChain.contains(canonicalOf.get("builtin:eng_lean")), supplyChain::toString);
        assertTrue(supplyChain.contains(canonicalOf.get("builtin:trd_freight")), supplyChain::toString);

        // 英文 JD 覆盖率承诺：95% 以上词条至少有一个英文别名
        long withEnglish = CrossIndustrySkillCatalog.builtinSkills().stream()
                .filter(def -> def.aliases().stream().anyMatch(a -> a.chars().allMatch(c -> c < 128)))
                .count();
        assertTrue(withEnglish * 100 >= CrossIndustrySkillCatalog.builtinSkills().size() * 95,
                "英文别名覆盖应不低于 95%，当前 " + withEnglish + "/" + CrossIndustrySkillCatalog.builtinSkills().size());
    }

    @Test
    void builtinAliasesStayUniquePerEntryAndShortAcronymsKeepWordBoundaries() {
        Map<String, List<String>> owner = new java.util.HashMap<>();
        for (var def : CrossIndustrySkillCatalog.builtinSkills()) {
            for (String alias : def.aliases()) {
                owner.computeIfAbsent(alias, k -> new ArrayList<>()).add(def.skillKey());
            }
        }
        List<String> shared = owner.entrySet().stream()
                .filter(e -> e.getValue().size() > 1)
                .map(e -> e.getKey() + e.getValue().toString())
                .toList();
        assertTrue(shared.isEmpty(), "同一别名不得跨词条重复命中: " + shared);
        assertFalse(owner.getOrDefault("资产管理", List.of()).contains("builtin:fin_risk"),
                "「资产管理」重复别名应从 fin_risk 移除");

        List<String> shortAscii = CrossIndustrySkillCatalog.builtinByKey().entrySet().stream()
                .filter(e -> e.getKey().startsWith("builtin:eng_")
                        || e.getKey().startsWith("builtin:trd_")
                        || e.getKey().startsWith("builtin:fin_")
                        || e.getKey().startsWith("builtin:edu_"))
                .flatMap(e -> e.getValue().aliases().stream()
                        .filter(a -> a.chars().allMatch(c -> c < 128) && a.length() <= 3 && a.length() >= 2)
                        .map(a -> e.getKey() + "=" + a))
                .toList();
        assertFalse(shortAscii.isEmpty(), "本组应包含待校验的短缩写");
        for (String pair : shortAscii) {
            String[] parts = pair.split("=", 2);
            var def = CrossIndustrySkillCatalog.builtinByKey().get(parts[0]);
            List<String> hit = CrossIndustrySkillCatalog.extractSkillsFromText(
                    "reviewed the x" + parts[1] + "y option and z" + parts[1] + " list", 30);
            assertFalse(hit.contains(def.canonical()),
                    def.skillKey() + " 的短缩写 " + parts[1] + " 不应命中更长拉丁单词: " + hit);
        }
    }

    @Test
    void genericProjectBoilerplateMustNotClaimNicheEngineeringOrTradeEntries() {
        String boilerplate = ("负责软件交付的项目管理与跨部门协作，编制项目进度计划并跟踪关键路径，"
                + "组织系统质量验收，参与供应商 sourcing 比选与总体规划评审。").toLowerCase(Locale.ROOT);
        List<String> nicheEntries = List.of("建筑/规划设计", "施工组织/进度管理", "外贸寻源/验货");
        for (String canonical : nicheEntries) {
            assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(boilerplate, canonical),
                    "通用项目管理文案不应命中细分词条 " + canonical);
        }
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill(boilerplate, "项目管理/跨部门协作"),
                "正控：通用管理文案应归入 GENERAL 词条");
    }

    @Test
    void propertySecurityAndBlueCollarEntriesExtractFromMixedChineseEnglishJd() {
        var byKey = CrossIndustrySkillCatalog.builtinByKey();
        Map<String, String> expectedCategories = Map.of(
                "builtin:trd_security_patrol", CrossIndustrySkillCatalog.CAT_TRADE_SERVICE,
                "builtin:trd_fire_operator", CrossIndustrySkillCatalog.CAT_TRADE_SERVICE,
                "builtin:trd_cctv_monitoring", CrossIndustrySkillCatalog.CAT_TRADE_SERVICE,
                "builtin:trd_property_service", CrossIndustrySkillCatalog.CAT_TRADE_SERVICE,
                "builtin:trd_building_maintenance", CrossIndustrySkillCatalog.CAT_TRADE_SERVICE,
                "builtin:eng_special_operation", CrossIndustrySkillCatalog.CAT_ENGINEERING_SUPPLY,
                "builtin:trd_cleaning_greening", CrossIndustrySkillCatalog.CAT_TRADE_SERVICE,
                "builtin:trd_forklift_warehouse", CrossIndustrySkillCatalog.CAT_TRADE_SERVICE);
        expectedCategories.forEach((key, category) -> {
            var def = byKey.get(key);
            assertNotNull(def, "缺少新增词条: " + key);
            assertEquals(category, def.category(), key + " 分类归属不正确");
        });

        List<String> extracted = CrossIndustrySkillCatalog.extractSkillsFromText(
                "负责秩序维护与保安巡逻，持保安员证，兼顾停车场管理与车辆引导，security guard 经验优先；"
                        + "消防设施操作员持中级消控证，熟悉消防中控值守，fire safety operator；"
                        + "监控值机负责安防监控与视频监控，cctv monitoring / video surveillance；"
                        + "物业客服兼物业管家，负责业主服务，property concierge / resident services；"
                        + "水电维修与楼宇设施维护，building maintenance / facility maintenance；"
                        + "持特种作业操作证、电工证与高处作业证，special operation certificate；"
                        + "保洁主管负责保洁绿化与绿化养护，facility cleaning / janitorial management；"
                        + "仓配操作持叉车证，叉车司机负责 pda扫码 与理货员工作，forklift operator。", 30);
        for (String canonical : List.of("秩序维护/保安巡逻", "消防设施操作员/消控证", "监控值机/安防监控",
                "物业客服/物业管家", "水电维修/楼宇设施维护", "特种作业操作证", "保洁绿化管理", "仓配操作/叉车")) {
            assertTrue(extracted.contains(canonical), canonical + " 应被正向命中: " + extracted);
        }
    }

    @Test
    void itSecurityAndGenericSoftwareJdsDoNotHitPropertySecurityEntries() {
        List<String> propertySecurityEntries = List.of("秩序维护/保安巡逻", "消防设施操作员/消控证",
                "监控值机/安防监控", "物业客服/物业管家", "水电维修/楼宇设施维护",
                "特种作业操作证", "保洁绿化管理", "仓配操作/叉车");
        List<String> unrelatedJds = List.of(
                "Own security monitoring and network security for cloud services; "
                        + "build monitoring dashboards, alerting and incident response for backend systems.",
                "负责通用后台运维与软件项目交付，维护 customer service 工具和 property management 软件，"
                        + "做数据 cleaning、security 审计与 parking 页面开发，maintenance technician 仅为内部工单角色名。");
        for (String jd : unrelatedJds) {
            List<String> extracted = CrossIndustrySkillCatalog.extractSkillsFromText(jd, 30);
            for (String canonical : propertySecurityEntries) {
                assertFalse(extracted.contains(canonical),
                        "IT/通用软件 JD 不应误伤物业安保词条 " + canonical + ": " + extracted);
            }
        }
    }

    @Test
    void medicalHealthEntriesExtractFromMixedChineseEnglishClinicalJd() {
        var byKey = CrossIndustrySkillCatalog.builtinByKey();
        for (String key : List.of("builtin:med_lab", "builtin:med_pharmacist", "builtin:med_drg",
                "builtin:med_public_health", "builtin:med_dental", "builtin:med_tcm",
                "builtin:med_psych", "builtin:med_records", "builtin:med_imaging",
                "builtin:med_anesthesia")) {
            var def = byKey.get(key);
            assertNotNull(def, "缺少新增词条: " + key);
            assertEquals(CrossIndustrySkillCatalog.CAT_MEDICAL_HEALTH, def.category(),
                    key + " 分类归属不正确");
        }

        List<String> extracted = CrossIndustrySkillCatalog.extractSkillsFromText(
                "医学检验科招聘检验技师，熟悉临床检验流程，medical laboratory 经验优先；"
                        + "临床药师负责临床药学与药事管理，做处方审核，clinical pharmacist；"
                        + "医保支付岗熟悉医保结算与医保审核，了解 drg付费、dip医保与 drg/dip 分组规则；"
                        + "公共卫生方向在疾控中心做流行病学调查，public health 背景；"
                        + "口腔医学岗位招口腔医师与口腔技师，熟悉义齿加工，dental technician；"
                        + "中医针灸推拿招针灸师与推拿师，acupuncture 经验；"
                        + "心理咨询师提供心理治疗服务，psychological counseling / psychotherapy；"
                        + "病案管理负责病案编码与电子病历质控，熟悉 icd编码，electronic medical record；"
                        + "医学影像技术招放射技师与影像技师，熟悉 ct操作与核磁共振，medical imaging；"
                        + "麻醉科招麻醉医师，急诊重症与重症医学方向，icu护理经验，anesthesiology / critical care。", 30);
        for (String canonical : List.of("医学检验/检验技师", "临床药师/药事管理", "医保支付/DRG分组",
                "公共卫生/疾控", "口腔医学/口腔技师", "中医针灸推拿", "心理咨询/心理治疗",
                "病案管理/电子病历", "医学影像技术", "麻醉/急诊重症")) {
            assertTrue(extracted.contains(canonical), canonical + " 应被正向命中: " + extracted);
        }
    }

    @Test
    void itManufacturingAndGenericJdsDoNotHitMedicalHealthEntries() {
        List<String> medicalEntries = List.of("医学检验/检验技师", "临床药师/药事管理", "医保支付/DRG分组",
                "公共卫生/疾控", "口腔医学/口腔技师", "中医针灸推拿", "心理咨询/心理治疗",
                "病案管理/电子病历", "医学影像技术", "麻醉/急诊重症");
        List<String> unrelatedJds = List.of(
                "电子制造产线熟悉 DIP 封装与 DIP 插件工艺，负责来料检验与面料检验，"
                        + "跟踪 Cycle Time CT 与产线节拍，手机影像模组测试经验优先。",
                "Backend engineer: build data pipelines on AWS EMR, apply DIP dependency inversion, "
                        + "integrate ICU4J and ICU internationalization components, document the icd interface "
                        + "spec, and review his pull requests for the imaging pipeline.",
                "通用文案岗位要求良好心理素质与沟通能力，负责口腔咨询接待与客户回访，"
                        + "持有执业药师证书者优先，日常做数据整理与报表维护。");
        for (String jd : unrelatedJds) {
            List<String> extracted = CrossIndustrySkillCatalog.extractSkillsFromText(jd, 30);
            for (String canonical : medicalEntries) {
                assertFalse(extracted.contains(canonical),
                        "IT/电子制造/通用文案 JD 不应误伤医疗词条 " + canonical + ": " + extracted);
            }
        }
    }

    @Test
    void englishAliasesStayInsideTheIndustryContextThatJustifiesThem() {
        String languageJd = "responsibilities: ielts 6.5+ or toefl 95+, worked as a backend engineer at a saas company";
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill(languageJd, "英语/外语能力"),
                "正控：裸 IELTS/TOEFL 分数是语言能力证据");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(languageJd, "留学/考研/升学规划"),
                "裸 ielts/toefl 不应标成留学规划");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(languageJd, "B端/SaaS产品"),
                "裸 saas 不应把 SaaS 公司的技术岗标成 SaaS 产品");

        String aiJd = "build llm pre-training pipelines and model training infra for post-training evaluation";
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill(aiJd, "大模型/LLM"), "正控：应归入大模型/LLM");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(aiJd, "培训体系/企业文化"),
                "model training / pre-training 不应命中 HR 培训体系");

        String hrBoilerplate = "on-the-job training programs and employee retention initiatives";
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(hrBoilerplate, "培训体系/企业文化"),
                "福利话术 on-the-job training 不应命中培训体系");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(hrBoilerplate, "用户增长/留存"),
                "employee retention 不应命中用户增长/留存");

        String factoryQc = "incoming quality inspection and supplier quality alignment at the factory";
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill(factoryQc, "供应商质量/SQE"), "正控：应归入供应商质量/SQE");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(factoryQc, "客服管理/质检体系"),
                "产线品质检验不应标成客服质检体系");

        String broadEnglishNoise = "we offer competitive compensation and benefits; build scalable ai application "
                + "services, optimize ad bidding, run demand forecasting, and work on autonomous route planning";
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill(broadEnglishNoise, "AI应用"),
                "正控：英文 AI 研发岗应归入技术类 AI应用");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(broadEnglishNoise, "薪酬绩效"),
                "英文 JD 通用福利话术 competitive compensation 不应标成 HR 薪酬绩效");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(broadEnglishNoise, "AI产品/大模型应用"),
                "ai application 不应把纯技术开发岗标成 AI 产品");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(broadEnglishNoise, "政企大项目/招投标"),
                "广告竞价语境的 ad bidding 不应标成政企招投标");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(broadEnglishNoise, "财务分析/预算"),
                "非财务语境的 demand forecasting 不应标成财务分析/预算");
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill(broadEnglishNoise, "物流网络规划"),
                "自动驾驶/路径规划语境的 route planning 不应标成物流网络规划");
    }

    @Test
    void educationAndPublishingPhrasesMatchTheirOwnEntries() {
        String chineseEducationJd = (
                "负责教研和学习管理系统建设，"
                + "按照数字学习标准制作交互课件，"
                + "参与国际课程和双语教学，"
                + "负责学业测评与形成性评价，"
                + "开展融合教育和个别化教育计划，"
                + "进行学情分析与教育数据分析，"
                + "参与职业教育、产教融合和职业院校实训课程，"
                + "负责在线教育和微课制作，"
                + "并参与图书编辑与文字校对。"
        ).toLowerCase(Locale.ROOT);

        String englishEducationJd = (
                "Responsible for instructional design and LMS implementation, "
                + "SCORM/xAPI interactive course development, "
                + "IB curriculum and bilingual teaching, "
                + "formative assessment, inclusive education, "
                + "student performance analytics, "
                + "vocational education and work-based learning, "
                + "MOOC and online course development, "
                + "digital publishing and copy editing."
        ).toLowerCase(Locale.ROOT);

        List<String> expectedEducationSkills = List.of(
                "教研开发/课程设计",
                "学习管理系统/LMS",
                "数字学习标准/SCORM/xAPI",
                "国际课程体系/IB/AP/A-Level",
                "教育测评/学习成果评估",
                "特殊教育/融合教育",
                "学习分析/教育数据分析",
                "职业教育/产教融合",
                "在线教育/慕课开发",
                "编辑出版/审校排版"
        );

        for (String canonical : expectedEducationSkills) {
            assertTrue(
                    CrossIndustrySkillCatalog.matchesProfileSkill(
                            chineseEducationJd, canonical),
                    canonical + " should match the Chinese education JD"
            );

            assertTrue(
                    CrossIndustrySkillCatalog.matchesProfileSkill(
                            englishEducationJd, canonical),
                    canonical + " should match the English education JD"
            );
        }
    }

    @Test
    void genericCorporateTrainingAndDocumentReviewMustNotClaimEducationEntries() {
        List<String> genericJds = List.of(
                "internal training, content review, document editing, learning new tools",
                "具备较强的学习分析能力，负责高校校企合作招聘、员工技能培训与人才测评体系"
        );

        List<CrossIndustrySkillCatalog.SkillDefinition> educationSkills =
                CrossIndustrySkillCatalog.builtinSkills().stream()
                        .filter(skill -> "EDUCATION_CONTENT".equals(skill.category()))
                        .toList();

        assertFalse(educationSkills.isEmpty(), "Education catalog should not be empty");

        for (String genericJd : genericJds) {
            String normalizedJd = genericJd.toLowerCase(Locale.ROOT);

            for (CrossIndustrySkillCatalog.SkillDefinition skill : educationSkills) {
                assertFalse(
                        CrossIndustrySkillCatalog.matchesProfileSkill(
                                normalizedJd, skill.canonical()),
                        "Generic JD must not match education skill: "
                                + skill.canonical() + " | JD: " + genericJd
                );
            }
        }
    }

    @Test
    void qualifiedPhrasesAndBareAcronymsHitTheirOwnEntries() {
        String acronyms = "solid sqe background, esg disclosure, sap grc and itgc controls, "
                + "supplier sourcing and overseas sourcing, ielts teaching";
        for (String canonical : List.of("供应商质量/SQE", "ESG/可持续披露", "IT审计/数据审计",
                "外贸寻源/验货", "留学/考研/升学规划")) {
            assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill(acronyms, canonical),
                    canonical + " 应能被本行业缩写或限定词命中");
        }

        String qualified = "corporate training and employee training design, user retention dashboards, "
                + "customer renewal and insurance claims, saas product roadmap, study abroad consulting, "
                + "compensation & benefits and total rewards, ai product strategy, tender bidding and bid management, "
                + "financial forecasting, logistics network and delivery routing, 负责工程验收与竣工验收";
        for (String canonical : List.of("培训体系/企业文化", "用户增长/留存", "客户成功/体验管理",
                "保险精算/核保理赔", "B端/SaaS产品", "留学/考研/升学规划",
                "薪酬绩效", "AI产品/大模型应用", "政企大项目/招投标", "财务分析/预算",
                "物流网络规划", "施工组织/进度管理")) {
            assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill(qualified, canonical),
                    canonical + " 应能被收窄后的限定英文短语或行业词命中");
        }
    }

    @Test
    void layeredCrudToggleResetAndLivePropagationAcrossMarketScoringAndResumeParser() {
        SkillCatalogService catalogService = createCatalogService("catalog_crud.db");
        SkillCatalogResponse initial = catalogService.getCatalog(null, null, null);
        assertTrue(initial.isSuccess());
        int builtinCount = initial.getSummary().getBuiltinCount();
        assertEquals(builtinCount, initial.getSummary().getEnabledCount());

        // 1. 新增细分行业自定义词条
        SkillCatalogEntryDto custom = catalogService.upsertEntry(UpsertSkillRequest.builder()
                .canonical("宠物营养配方")
                .category(CrossIndustrySkillCatalog.CAT_MEDICAL_HEALTH)
                .aliases(List.of("宠物营养, 宠物食品研发、AAFCO标准"))
                .build());
        assertFalse(custom.isBuiltin());
        assertEquals(CrossIndustrySkillCatalog.SOURCE_USER_ADDED, custom.getSource());
        assertTrue(custom.getAliases().contains("aafco标准"));

        // 校验重名冲突拦截
        assertThrows(IllegalArgumentException.class, () -> catalogService.upsertEntry(UpsertSkillRequest.builder()
                .canonical("宠物营养配方")
                .category(CrossIndustrySkillCatalog.CAT_GENERAL)
                .build()));

        // 2. 联动验证：规则匹配 + 市场行情 + 0-Key 本地简历提取全部即时生效
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("熟悉aafco标准和犬猫粮配比", "宠物营养配方"));

        ResumeParserService parser = new ResumeParserService(null, null);
        var parsed = parser.parse("5年经验，精通 AAFCO标准 与宠物食品研发，同时熟练使用 Excel。", false);
        assertTrue(parsed.draft().getCoreSkills().contains("宠物营养配方"));
        assertTrue(parsed.draft().getCoreSkills().stream().anyMatch(s -> s.equalsIgnoreCase("Excel")));

        // 3. 停用内置词条 Excel/Office办公，验证行情与简历提取同步剔除
        SkillCatalogEntryDto disabledOffice = catalogService.toggleEntry("builtin:gen_office", false);
        assertFalse(disabledOffice.isEnabled());
        assertTrue(disabledOffice.isModified());
        assertEquals(CrossIndustrySkillCatalog.SOURCE_BUILTIN_OVERRIDE, disabledOffice.getSource());

        var parsedAfterDisable = parser.parse("5年经验，精通 AAFCO标准 与 Excel 透视表。", false);
        assertTrue(parsedAfterDisable.draft().getCoreSkills().contains("宠物营养配方"));
        assertFalse(parsedAfterDisable.draft().getCoreSkills().stream().anyMatch(s -> s.equalsIgnoreCase("Excel")));

        MarketInsightService marketService = new MarketInsightService(null, null);
        BossJobDataEntity petJob = sampleJob(1L, "高级宠物食品研发", "消费品", "[]",
                "负责犬猫主粮研发，熟悉 AAFCO标准 与宠物营养配方，熟练使用 Excel 做成本表。");
        MarketInsightResponse insight = marketService.analyzeJobs(
                List.of(petJob), PreferenceProfileDto.builder().coreSkills(List.of("Excel")).build(),
                null, null, null, null, null, null, null, false, 0, false, LocalDateTime.of(2026, 12, 6, 14, 0)
        );
        Map<String, SkillFrequencyItem> skillMap = insight.getTopSkills().stream()
                .collect(Collectors.toMap(SkillFrequencyItem::getSkill, s -> s));
        assertTrue(skillMap.containsKey("宠物营养配方"));
        assertFalse(skillMap.containsKey("Excel/Office办公"), "停用内置词后市场行情不应继续统计");
        assertFalse(skillMap.containsKey("Excel"), "个人偏好不应重新加入已停用词条的别名");

        // 4. 合并别名至内置词并验证一键恢复默认（保留自定义词）
        SkillCatalogEntryDto merged = catalogService.mergeAliases(MergeAliasesRequest.builder()
                .targetSkillKey("builtin:po_ecommerce")
                .aliases(List.of("全域推广", "星图达人"))
                .build());
        assertTrue(merged.getAliases().contains("全域推广"));
        assertTrue(merged.isModified());

        SkillCatalogSummaryDto afterKeepCustomReset = catalogService.resetAll(true);
        assertEquals(0, afterKeepCustomReset.getModifiedBuiltinCount());
        assertEquals(0, afterKeepCustomReset.getDisabledCount());
        assertEquals(1, afterKeepCustomReset.getCustomCount(), "keepCustom=true 应保留个人自定义词条");

        // 5. 物理删除自定义词条
        SkillCatalogSummaryDto afterDelete = catalogService.deleteOrResetEntry(custom.getSkillKey());
        assertEquals(0, afterDelete.getCustomCount());
    }

    @Test
    void skillPackExportAndImportSupportsDryRunMergeAndOverwrite() {
        SkillCatalogService catalogService = createCatalogService("catalog_pack.db");

        // 构造个人定制：1 条自建 + 1 条内置微调
        catalogService.upsertEntry(UpsertSkillRequest.builder()
                .canonical("低空经济/无人机测绘")
                .category(CrossIndustrySkillCatalog.CAT_ENGINEERING_SUPPLY)
                .aliases(List.of("无人机测绘", "倾斜摄影"))
                .build());
        catalogService.mergeAliases(MergeAliasesRequest.builder()
                .targetSkillKey("builtin:po_ecommerce")
                .aliases(List.of("全域推"))
                .build());

        SkillPackDto exported = catalogService.exportPack("custom", null, "我的测绘与电商词包");
        assertEquals(2, exported.getEntries().size());
        assertEquals("我的测绘与电商词包", exported.getPackName());

        // 切到另一份干净数据库模拟跨设备/好友导入
        SkillCatalogService friendService = createCatalogService("catalog_pack_friend.db");

        // 1. 预览导入（dryRun=true 不写库）
        SkillPackImportResponse dryResp = friendService.importPack(SkillPackImportRequest.builder()
                .pack(exported)
                .mode("MERGE")
                .dryRun(true)
                .build());
        assertTrue(dryResp.isDryRun());
        assertEquals(1, dryResp.getAddedCount());
        assertEquals(1, dryResp.getMergedAliasCount());
        assertEquals(0, friendService.getCatalog(null, null, null).getSummary().getCustomCount());

        // 2. 正式 MERGE 导入
        SkillPackImportResponse applyResp = friendService.importPack(SkillPackImportRequest.builder()
                .pack(exported)
                .mode("MERGE")
                .dryRun(false)
                .build());
        assertFalse(applyResp.isDryRun());
        assertEquals(1, applyResp.getAddedCount());
        assertEquals(1, applyResp.getMergedAliasCount());
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("负责全域推投放优化", "电商运营/投流"));
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("具备倾斜摄影实操经验", "低空经济/无人机测绘"));

        // 3. 再次导入相同词包 -> 全部跳过幂等
        SkillPackImportResponse dupResp = friendService.importPack(SkillPackImportRequest.builder()
                .pack(exported)
                .mode("MERGE")
                .dryRun(false)
                .build());
        assertEquals(0, dupResp.getAddedCount());
        assertEquals(0, dupResp.getMergedAliasCount());
        assertEquals(2, dupResp.getSkippedCount());
    }

    @Test
    void catalogReadsNeverPublishAndFailedCommitKeepsThePreviousSnapshot() {
        var fixture = createCatalogFixture("catalog_commit.db");
        var snapshot = CrossIndustrySkillCatalog.currentSnapshot();
        fixture.service().getCatalog(null, null, null);
        fixture.service().exportPack("all", null, null);
        new SkillDiscoveryService(fixture.service(), null, null, null, null, null)
                .discoverFromJobs(List.of(), false, 10);
        assertSame(snapshot, CrossIndustrySkillCatalog.currentSnapshot());

        var transactionManager = new DataSourceTransactionManager(fixture.dataSource()) {
            @Override
            protected void doCommit(DefaultTransactionStatus status) {
                assertSame(snapshot, CrossIndustrySkillCatalog.currentSnapshot(), "提交前读者仍应看到旧快照");
                throw new TransactionSystemException("模拟提交失败");
            }
        };
        transactionManager.setRollbackOnCommitFailure(true);
        var service = new SkillCatalogService(fixture.mapper(), transactionManager, null);
        assertThrows(TransactionSystemException.class, () -> service.toggleEntry("builtin:gen_office", false));
        assertSame(snapshot, CrossIndustrySkillCatalog.currentSnapshot());
        assertEquals(0, fixture.service().getCatalog(null, null, null).getSummary().getDisabledCount());
    }

    @Test
    void renamedBuiltinKeepsLegacyMatchingAndRejectsConflictingRestoresAndImports() {
        var service = createCatalogService("catalog_names.db");
        String officeKey = "builtin:gen_office";
        var builtin = CrossIndustrySkillCatalog.builtinByKey().get(officeKey);
        var rename = UpsertSkillRequest.builder().skillKey(officeKey).canonical("办公表格工具")
                .aliases(builtin.aliases()).category(builtin.category()).build();
        service.upsertEntry(rename);
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("熟练使用 excel", builtin.canonical()));
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("熟练使用办公表格工具", builtin.canonical()));

        service.upsertEntry(UpsertSkillRequest.builder().canonical(builtin.canonical())
                .category(builtin.category()).aliases(List.of("数据汇总")).build());
        var snapshot = CrossIndustrySkillCatalog.currentSnapshot();
        assertThrows(IllegalArgumentException.class, () -> service.deleteOrResetEntry(officeKey));
        assertThrows(IllegalArgumentException.class, () -> service.resetAll(true));

        var conflictingPack = SkillPackDto.builder().entries(List.of(SkillPackEntryDto.builder()
                .skillKey(officeKey).canonical(builtin.canonical()).category(builtin.category()).build())).build();
        for (boolean dryRun : List.of(true, false)) {
            assertThrows(IllegalArgumentException.class, () -> service.importPack(SkillPackImportRequest.builder()
                    .pack(conflictingPack).mode("OVERWRITE_CONFLICT").dryRun(dryRun).build()));
        }
        assertSame(snapshot, CrossIndustrySkillCatalog.currentSnapshot());
        assertEquals(1, service.getCatalog(null, null, null).getSummary().getCustomCount());

        var recipient = createCatalogService("catalog_names_recipient.db");
        var imported = recipient.importPack(SkillPackImportRequest.builder()
                .pack(service.exportPack("custom", null, null)).mode("OVERWRITE_CONFLICT").dryRun(false).build());
        assertEquals(1, imported.getAddedCount());
        assertEquals(1, imported.getUpdatedCount());
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("数据汇总", builtin.canonical()));
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("excel", "办公表格工具"));
    }

    @Test
    void mergePreviewAndApplyAgreeOnRemainingAliasCapacity() {
        var service = createCatalogService("catalog_alias_limit.db");
        service.upsertEntry(UpsertSkillRequest.builder().canonical("示例工具").category("GENERAL")
                .aliases(IntStream.range(0, 59).mapToObj(i -> "alias" + i).toList()).build());
        var pack = SkillPackDto.builder().entries(List.of(SkillPackEntryDto.builder()
                .canonical("示例工具").category("GENERAL").aliases(List.of("first", "second")).build())).build();
        var preview = service.importPack(SkillPackImportRequest.builder().pack(pack).dryRun(true).build());
        var applied = service.importPack(SkillPackImportRequest.builder().pack(pack).dryRun(false).build());
        assertEquals(List.of("first"), preview.getItems().getFirst().getAddedAliases());
        assertEquals(preview.getItems().getFirst().getAddedAliases(), applied.getItems().getFirst().getAddedAliases());
        assertEquals(preview.getItems().getFirst().getNote(), applied.getItems().getFirst().getNote());

        var full = service.importPack(SkillPackImportRequest.builder().pack(pack).dryRun(true).build());
        assertEquals(0, full.getMergedAliasCount());
        assertEquals(1, full.getSkippedCount());
        assertTrue(full.getItems().getFirst().getNote().contains("上限"));
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill("second", "示例工具"));
    }

    @Test
    void aiDiscoveryRedactsTheCompleteRequestAndKeepsOnlyGroundedCandidateNames() {
        var catalog = createCatalogService("catalog_privacy.db");
        catalog.upsertEntry(UpsertSkillRequest.builder().canonical("词条 catalog@example.test")
                .category("GENERAL").build());
        var discovery = new SkillDiscoveryService(catalog, null, null, null, null, null);
        var job = sampleJob(1L, "商品运营 title@example.test", "电子商务 13900139000",
                "[\"labels@a.test\",\"13700137000\",\"https://example.test/private-label\"]",
                "负责独立站商品更新与投放。熟悉 Keepa，招聘邮箱 hr@a.test，网址 https://example.test/private-jd。");
        var forbidden = List.of("catalog@example.test", "title@example.test", "13900139000", "labels@a.test",
                "13700137000", "hr@a.test", "example.test/private-label", "example.test/private-jd");
        var local = discovery.discoverFromJobs(List.of(job), false, 20);
        assertTrue(local.getCandidates().stream().anyMatch(candidate -> candidate.getTerm().equals("Keepa")));
        assertTrue(local.getCandidates().stream().noneMatch(candidate ->
                forbidden.stream().anyMatch(value -> candidate.getTerm().contains(value))));

        List<String> prompts = new ArrayList<>();
        discovery.setLlmCallerForTesting((system, user, expectJson, timeout) -> {
            prompts.add(user);
            String json = prompts.size() == 1 ? "格式错误 repair@a.test 13600136000" : """
                    {"candidates":[{"term":"仓库托盘检验师","category":"PRODUCT_OPS","aliases":["keepa","missingtool"]}]}
                    """;
            return new AiService.AiChatResult(json, "mock", "mock", 0, 0, 0, 0L);
        });
        var ai = discovery.discoverFromJobs(List.of(job), true, 20);
        assertTrue(ai.isAiUsed());
        assertEquals(2, prompts.size());
        assertTrue(prompts.getFirst().contains("Keepa"));
        for (String prompt : prompts) {
            forbidden.forEach(value -> assertFalse(prompt.contains(value)));
            assertFalse(prompt.contains("repair@a.test"));
            assertFalse(prompt.contains("13600136000"));
        }
        assertEquals("Keepa", ai.getCandidates().getFirst().getTerm());
        assertEquals(List.of("keepa"), ai.getCandidates().getFirst().getSuggestedAliases());
    }

    @Test
    void expiredDiscoveryTrackReturnsBadRequestWithoutLoadingJobs() {
        var tracks = mock(JobTrackService.class);
        var jobs = mock(BossService.class);
        var discovery = new SkillDiscoveryService(null, null, jobs, tracks, null, null);
        var controller = new SkillCatalogController(null, discovery, null, null);
        var response = controller.discover(SkillDiscoveryRequest.builder().platform("boss").trackId(42L)
                .useAi(true).build());
        assertEquals(HttpStatus.BAD_REQUEST, response.getStatusCode());
        assertFalse(response.getBody().isSuccess());
        assertTrue(response.getBody().getMessage().contains("重新选择"));
        verifyNoInteractions(jobs);
    }

    @Test
    void localRuleAndAiDiscoveryFilterNoiseGroundAgainstRealJobsAndBatchApply() {
        SkillCatalogService catalogService = createCatalogService("catalog_discovery.db");
        SkillDiscoveryService discoveryService = new SkillDiscoveryService(catalogService, null, null, null, null, null);

        List<BossJobDataEntity> jobs = List.of(
                sampleJob(1L, "跨境电商运营主管", "电子商务",
                        "[\"五险一金\",\"双休\",\"3-5年\",\"易仓ERP\",\"站外Deal\"]",
                        "负责亚马逊运营，熟练使用 易仓ERP、氦10、Keepa 选品，联系HR手机 13800138000，持有跨境电商运营师资格证。"),
                sampleJob(2L, "高级亚马逊运营", "跨境电商",
                        "[\"带薪年假\",\"年终奖\",\"易仓ERP\",\"站外Deal\"]",
                        "熟悉 易仓ERP、Keepa 选品分析、千川随心推投放优化，具备良好沟通能力。"),
                sampleJob(3L, "出海运营专员", "互联网电商",
                        "[\"易仓ERP\",\"海外众筹\"]",
                        "精通 易仓ERP、Keepa 与海外众筹项目落地，接受出差。")
        );

        // 1. 0-Key 本机规则发现
        SkillDiscoveryResponse localResp = discoveryService.discoverFromJobs(jobs, false, 20);
        assertTrue(localResp.isSuccess());
        assertEquals("LOCAL_RULE", localResp.getMode());
        assertEquals(3, localResp.getScannedJobCount());

        List<String> localTerms = localResp.getCandidates().stream().map(SkillDiscoveryCandidateDto::getTerm).toList();
        assertTrue(localTerms.stream().anyMatch(t -> t.equalsIgnoreCase("易仓ERP")));
        assertTrue(localTerms.stream().anyMatch(t -> t.equalsIgnoreCase("Keepa")));
        // 严禁把福利/工时/年限噪声词推荐给用户
        assertFalse(localTerms.contains("五险一金"));
        assertFalse(localTerms.contains("双休"));
        assertFalse(localTerms.contains("3-5年"));
        assertFalse(localTerms.contains("带薪年假"));
        assertFalse(localTerms.contains("沟通能力"));

        // 2. AI 提炼：验证脱敏 + 零编造本地回源核验（拦截模型臆造词）
        AtomicReference<String> capturedUserPrompt = new AtomicReference<>();
        discoveryService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            capturedUserPrompt.set(user);
            String json = """
                    {
                      "candidates": [
                        {
                          "term": "易仓ERP",
                          "category": "PRODUCT_OPS",
                          "suggestedAction": "NEW_SKILL",
                          "targetSkillKey": "",
                          "aliases": ["易仓erp"],
                          "reason": "跨境电商高频仓配订单管理工具"
                        },
                        {
                          "term": "站外Deal推广",
                          "category": "PRODUCT_OPS",
                          "suggestedAction": "MERGE_ALIAS",
                          "targetSkillKey": "builtin:po_crossborder",
                          "aliases": ["站外deal"],
                          "reason": "跨境站外促销常用手法，可归并入跨境电商"
                        },
                        {
                          "term": "宇宙飞船驾驶",
                          "category": "TECH_AI",
                          "suggestedAction": "NEW_SKILL",
                          "targetSkillKey": "",
                          "aliases": ["飞船驾驶"],
                          "reason": "模拟大模型编造的不存在词"
                        }
                      ]
                    }
                    """;
            return new AiService.AiChatResult(json, "mock-model", "https://mock", 100, 120, 220, 50L);
        });

        SkillDiscoveryResponse aiResp = discoveryService.discoverFromJobs(jobs, true, 20);
        assertTrue(aiResp.isAiUsed());
        assertEquals("AI_ASSISTED", aiResp.getMode());
        assertFalse(capturedUserPrompt.get().contains("13800138000"), "外发给 AI 的 JD 样本必须先脱敏手机号");

        List<String> aiTerms = aiResp.getCandidates().stream().map(SkillDiscoveryCandidateDto::getTerm).toList();
        assertTrue(aiTerms.contains("易仓ERP"));
        assertTrue(aiTerms.contains("站外Deal"));
        assertFalse(aiTerms.contains("站外Deal推广"));
        assertFalse(aiTerms.contains("宇宙飞船驾驶"), "未在本地岗位中真实命中的编造词必须被拦截");

        // 3. 批量收录（1 条新词 + 1 条合并别名）
        BatchApplyDiscoveryResponse applyRes = catalogService.batchApplyDiscoveries(BatchApplyDiscoveryRequest.builder()
                .items(List.of(
                        BatchApplyDiscoveryItem.builder()
                                .action("NEW_SKILL")
                                .canonical("易仓ERP")
                                .category(CrossIndustrySkillCatalog.CAT_PRODUCT_OPS)
                                .aliases(List.of("易仓erp", "易仓"))
                                .build(),
                        BatchApplyDiscoveryItem.builder()
                                .action("MERGE_ALIAS")
                                .canonical("站外Deal")
                                .targetSkillKey("builtin:po_crossborder")
                                .aliases(List.of("站外deal"))
                                .build()
                ))
                .build());
        assertEquals(1, applyRes.getAddedCount());
        assertEquals(1, applyRes.getMergedCount());
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("熟练操作易仓系统", "易仓ERP"));
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("擅长站外deal放量", "跨境电商/独立站"));

        // 4. AI 异常时优雅降级为本机规则
        discoveryService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            throw new RuntimeException("simulated timeout");
        });
        SkillDiscoveryResponse fallbackResp = discoveryService.discoverFromJobs(jobs, true, 20);
        assertTrue(fallbackResp.isSuccess());
        assertFalse(fallbackResp.isAiUsed());
        assertEquals("LOCAL_RULE", fallbackResp.getMode());
        assertNotNull(fallbackResp.getAiFallbackReason());
    }

    @Test
    void reverseAliasMatchingSupportsStrictSynonymsWithoutFabricatingVersionsToolsOrCertificates() {
        // 严格 1:1 等价同义词支持双向匹配（岗位匹配与简历核验均安全放行）
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("熟练掌握 kubernetes 集群管理", "K8s"));
        assertTrue(CrossIndustrySkillCatalog.matchesSkillEvidence("维护 kubernetes 集群", "K8s"));
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("熟悉 golang 并发编程", "Go"));
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("熟悉 postgresql 索引调优", "Postgres"));
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("精通 dotnet core 服务开发", ".NET"));
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("熟练使用 power bi 看板开发", "PowerBI"));
        assertTrue(CrossIndustrySkillCatalog.matchesProfileSkill("熟悉 site reliability 工程实践", "SRE"));

        // 严禁跨版本、跨具体工具/库、跨资格证书反向推断（零编造红线 + 防岗位技能分虚高）
        assertFalse(CrossIndustrySkillCatalog.matchesSkillEvidence("负责 vue2 老项目维护", "Vue3"));
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill("负责 vue2 老项目维护", "Vue3"));
        assertFalse(CrossIndustrySkillCatalog.matchesSkillEvidence("负责特种作业操作证资料归档", "焊工证"));
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill("负责特种作业操作证资料归档", "焊工证"));
        assertFalse(CrossIndustrySkillCatalog.matchesSkillEvidence("使用 python 完成自动化测试", "JMeter"));
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill("使用 python 完成自动化测试", "JMeter"));
        assertFalse(CrossIndustrySkillCatalog.matchesSkillEvidence("仅使用 langchain 开发业务系统", "LangGraph"));
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill("仅使用 langchain 开发业务系统", "LangGraph"));
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill("熟练使用 playwright 进行端到端测试", "JMeter"));
        assertFalse(CrossIndustrySkillCatalog.matchesProfileSkill("熟悉华为云资源运维", "AWS"));
        assertFalse(CrossIndustrySkillCatalog.matchesSkillEvidence("负责桌面日常运维支持", "SRE"));
        assertFalse(CrossIndustrySkillCatalog.matchesSkillEvidence("精通 c# 后端开发", ".NET"));

        // 具体经历仍可正向证明其上位标准技能（具体→上位不违背事实）
        assertTrue(CrossIndustrySkillCatalog.matchesSkillEvidence("持有效焊工证", "特种作业操作证"));
        assertTrue(CrossIndustrySkillCatalog.matchesSkillEvidence("负责 vue3 组件库开发", "Vue"));

        // 通用办公/软技能识别：Excel/跨部门沟通为通用词；Tableau/Power BI/公文写作/Linux 为专业技能
        assertTrue(CrossIndustrySkillCatalog.isGenericWorkplaceSkill("Excel"));
        assertTrue(CrossIndustrySkillCatalog.isGenericWorkplaceSkill("跨部门沟通"));
        assertFalse(CrossIndustrySkillCatalog.isGenericWorkplaceSkill("Tableau"));
        assertFalse(CrossIndustrySkillCatalog.isGenericWorkplaceSkill("Power BI"));
        assertFalse(CrossIndustrySkillCatalog.isGenericWorkplaceSkill("公文写作"));
        assertFalse(CrossIndustrySkillCatalog.isGenericWorkplaceSkill("Linux"));
    }
}
