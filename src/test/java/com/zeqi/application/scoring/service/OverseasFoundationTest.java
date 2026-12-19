package com.zeqi.application.scoring.service;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OverseasFoundationTest {

    @Test
    void foreignCurrencyNeverParsedAsRmbAndSupportsOpenEndedDomesticFormats() {
        // 外币绝不被误解析为人民币月薪 K
        assertEquals("USD", BossService.detectForeignCurrency("$3000-5000/月"));
        assertEquals("USD", BossService.detectForeignCurrency("US$3000-5000/月"));
        assertEquals("ZAR", BossService.detectForeignCurrency("30,000-40,000 ZAR/月"));
        assertNull(BossService.parseMonthlySalaryRange("30,000-40,000 ZAR/月"));
        assertNotNull(BossService.parseMonthlySalaryRange("CNY 20,000-30,000/月"));
        assertEquals("USD", BossService.detectForeignCurrency("USD 4K-6K"));
        assertEquals("EUR", BossService.detectForeignCurrency("€3500-4500/月"));
        assertEquals("SGD", BossService.detectForeignCurrency("S$4500-6000"));
        assertEquals("HKD", BossService.detectForeignCurrency("HK$25000-35000"));
        assertEquals("AED", BossService.detectForeignCurrency("15000-20000迪拉姆"));
        assertEquals("GBP", BossService.detectForeignCurrency("£40000/年"));
        assertNull(BossService.detectForeignCurrency("20000以上/月"));
        assertNull(BossService.detectForeignCurrency("15-25K·14薪"));

        assertNull(BossService.parseMonthlySalaryRange("$3000-5000/月"));
        assertNull(BossService.parseMonthlySalaryRange("USD 3K-5K"));
        assertNull(BossService.parseMonthlySalaryRange("S$5000-7000/月"));
        assertNull(BossService.parseMonthlySalaryRange("HK$30000/月"));
        assertNull(BossService.parseSalary("$3000-5000/月"));

        // 结构化多币种展示仍可提取原币种数值，且 RMB 字段严格为 null
        var fx = BossService.parseSalaryWithCurrency("$3000-5000/月");
        assertNotNull(fx);
        assertTrue(fx.isForeignCurrency());
        assertEquals("USD", fx.currency());
        assertEquals(3000.0, fx.minAmount());
        assertEquals(5000.0, fx.maxAmount());
        assertNull(fx.rmbMonthlyMinK());

        // 国内及外聘网常见单边下限与中文区间格式
        var r1 = BossService.parseMonthlySalaryRange("20000以上/月");
        assertNotNull(r1);
        assertEquals(20.0, r1.minK());
        assertEquals(20.0, r1.maxK());

        var r2 = BossService.parseMonthlySalaryRange("10000~20000/月");
        assertNotNull(r2);
        assertEquals(10.0, r2.minK());
        assertEquals(20.0, r2.maxK());

        var r3 = BossService.parseMonthlySalaryRange("15K以上");
        assertNotNull(r3);
        assertEquals(15.0, r3.minK());
        assertEquals(15.0, r3.maxK());
    }

    @Test
    void overseasLocationProtectedInScoringAndIsolatedFromDomesticGeoMap() {
        assertTrue(OverseasLocationCatalog.isOverseasLocation("柬埔寨·金边", null));
        assertTrue(OverseasLocationCatalog.isOverseasLocation("阿联酋-迪拜", null));
        assertTrue(OverseasLocationCatalog.isOverseasLocation("Singapore", null));
        assertFalse(OverseasLocationCatalog.isOverseasLocation("上海·浦东新区", "张江高科技园区"));

        // 1. GeoLocationService 遇到海外地点立即返回 PRECISION_NONE，不落国内默认城中心
        GeoLocationService geoService = new GeoLocationService(null, null, null);
        assertEquals("德国", OverseasLocationCatalog.extractRegionLabel("德国", "新加坡区域团队"));
        assertEquals("欧洲", OverseasLocationCatalog.extractContinent("德国", "新加坡区域团队"));
        assertFalse(OverseasLocationCatalog.isOverseasLocation("上海欧洲城", "闵行区欧洲城"));
        BossJobDataEntity domesticJob = new BossJobDataEntity();
        domesticJob.setLocation("上海市");
        domesticJob.setCompanyAddress("闵行区欧洲城");
        domesticJob.setLongitude(121.42);
        domesticJob.setLatitude(31.21);
        assertEquals(GeoLocationService.PRECISION_EXACT, geoService.resolveForJob(domesticJob, Map.of()).precision());
        BossJobDataEntity overseasJob = new BossJobDataEntity();
        overseasJob.setId(1L);
        overseasJob.setLocation("柬埔寨·金边");
        overseasJob.setCompanyAddress("金边市工业园");
        GeoLocationService.ResolvedGeo resolved = geoService.resolveForJob(overseasJob, Map.of());
        assertEquals(GeoLocationService.PRECISION_NONE, resolved.precision());
        assertNull(resolved.longitude());
        assertNull(resolved.latitude());

        // 2. PreScreenScoringService 对海外岗位的 location_fit 保护
        PreScreenScoringService scoring = new PreScreenScoringService(null, null);
        overseasJob.setJobName("驻外财务经理");
        overseasJob.setCompanyName("中资出海制造集团");
        overseasJob.setSalary("20000~30000/月");
        overseasJob.setJobDescription("负责东南亚子公司财务核算与税务合规，提供正规工作签证、包食宿、境外商业保险与往返机票。");
        overseasJob.setFirstSeenAt(LocalDateTime.now());
        overseasJob.setLastSeenAt(LocalDateTime.now());

        // 用户仅填国内常驻城市“上海” -> location_fit 标为 UNKNOWN，不被错误扣至 26 分
        PreferenceProfileDto domesticProfile = PreferenceProfileDto.builder()
                .homeCity("上海")
                .targetRoles(List.of("财务经理"))
                .coreSkills(List.of("财务核算", "税务"))
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();
        JobEvaluationEntity evalDomestic = scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_WPIN, overseasJob, domesticProfile,
                Set.of(), Set.of(), Set.of(), null, List.of(), LocalDateTime.now());
        assertTrue(evalDomestic.getDimensionScoresJson().contains("\"key\":\"location_fit\",\"axis\":\"SUBJECTIVE\",\"status\":\"UNKNOWN\"")
                || evalDomestic.getDimensionScoresJson().contains("\"status\":\"UNKNOWN\""));

        // 用户配置了“东南亚”意向 -> location_fit 高分命中
        PreferenceProfileDto overseasProfile = PreferenceProfileDto.builder()
                .homeCity("东南亚")
                .targetRoles(List.of("财务经理"))
                .coreSkills(List.of("财务核算", "税务"))
                .weights(ScoringModels.defaultPresets().get(0).getWeights())
                .build();
        JobEvaluationEntity evalOverseas = scoring.evaluateSingleJob(
                ScoringModels.PLATFORM_WPIN, overseasJob, overseasProfile,
                Set.of(), Set.of(), Set.of(), null, List.of(), LocalDateTime.now());
        assertTrue(evalOverseas.getDimensionScoresJson().contains("命中海外/驻外意向"));
    }

    @Test
    void countryMatchingPrefersCompleteSegmentsAndKeepsOverlappingNamesSeparate() {
        assertEquals("印度", OverseasLocationCatalog.extractRegionLabel("项目位于印度尼西亚 / 印度", null));
        assertEquals("德国", OverseasLocationCatalog.extractRegionLabel("德国", "法国；加拿大"));
        assertEquals("印尼", OverseasLocationCatalog.extractRegionLabel("印尼—雅加达", null));
        assertEquals("南苏丹", OverseasLocationCatalog.extractRegionLabel("Juba, South Sudan", null));
        assertEquals("几内亚比绍", OverseasLocationCatalog.extractRegionLabel("西非岗位 Guinea-Bissau", null));
        assertEquals("北马其顿", OverseasLocationCatalog.extractRegionLabel("欧洲驻北马其顿工地", null));
        assertEquals("索马里", OverseasLocationCatalog.extractRegionLabel("驻索马里某项目", null));
        assertEquals("赤道几内亚", OverseasLocationCatalog.extractRegionLabel("驻赤道几内亚某项目", null));
        assertEquals("巴布亚新几内亚", OverseasLocationCatalog.extractRegionLabel("驻巴布亚新几内亚某项目", null));
        assertFalse(OverseasLocationCatalog.isOverseasLocation("上海", "几内亚路"));

        assertFalse(OverseasLocationCatalog.matchesUserOverseasIntent("印度", null, "印度尼西亚", null, null));
        assertFalse(OverseasLocationCatalog.matchesUserOverseasIntent("马里", null, null, null, List.of("驻索马里工程师")));
        assertFalse(OverseasLocationCatalog.matchesUserOverseasIntent("几内亚", null, "Papua New Guinea", null, null));
        assertFalse(OverseasLocationCatalog.matchesUserOverseasIntent("苏丹", null, "South Sudan", null, null));
        assertTrue(OverseasLocationCatalog.matchesUserOverseasIntent("刚果", null, null, List.of("刚果（金）"), null));
        assertTrue(OverseasLocationCatalog.matchesUserOverseasIntent("几内亚", null, null, List.of("赤道几内亚 / 几内亚"), null));
    }

    @Test
    void threeLevelWpinRegionMatchingSupportsContinentSubRegionCountryAndPreventsPrefixLeak() {
        // 大洲层级：选「亚洲」命中东南亚/西亚/东亚/中国香港，不命中非洲
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("新加坡", null, "运维工程师", "亚洲"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("伊拉克", null, "光伏运维", "亚洲"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("亚洲/东亚/中国香港", null, "运营", "亚洲"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("肯尼亚", null, "运维工程师", "亚洲"));

        // 子区层级：选「东非」命中仅写国家名的「肯尼亚/乌干达」，不命中西非「尼日利亚」；选「西亚」与「中东」互通
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("肯尼亚", null, "现场工程师", "东非"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("非洲/东非/乌干达", null, "运维", "东非"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("尼日利亚", null, "运维", "东非"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("阿联酋", null, "项目经理", "西亚"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("亚洲/西亚/伊拉克", null, "项目经理", "中东"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("澳大利亚", null, "工程师", "大洋洲"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("巴西", null, "工程师", "南美洲"));

        // 精准国家匹配：防止「印度」误命中「印度尼西亚」、「苏丹」误命中「南苏丹」，并区分刚果(金)与刚果(布)
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("印度尼西亚", null, "运维", "印度"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("印度尼西亚", null, "运维", "印尼"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("南苏丹", null, "运维", "苏丹"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("非洲/中非/刚果(金)", null, "运维", "刚果(金)"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("非洲/中非/刚果(布)", null, "运维", "刚果(金)"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("亚洲/东亚/中国大陆", null, "海外业务", "中国大陆"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("香港", null, "海外财务", "中国香港"));
        // 确保「中国大陆」不会破坏国内城市与海外岗位的隔离判定
        assertFalse(OverseasLocationCatalog.isOverseasLocation("亚洲/东亚/中国大陆", null));
    }

    @Test
    void wpinSubregionsUseWholeSegmentsAndOnlyInheritParentScopes() {
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("亚洲/东南亚/越南", null, "", "南亚"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("亚洲 · 东南亚 - 印度尼西亚", null, "", "西亚"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("马来西亚", null, "", "中东"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("大洋洲/太平洋岛国/斐济", null, "", "澳新"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("亚洲 东亚 蒙古", null, "", "中亚"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("大洋洲", null, "", "澳新"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("大洋洲/太平洋岛国/斐济", null, "", "大洋洲"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("Asia, South Asia, India", null, "", "南亚"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("Northern Europe", null, "", "欧洲"));
    }

    @Test
    void wpinLegacyScopesWorkWithRegionOnlyAndEnglishLocations() {
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("Southeast Asia", null, "", "东南亚"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("Middle East", null, "", "中东"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("Europe", null, "", "欧洲"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("亚洲/西亚/伊朗", null, "", "Middle East"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("澳新", null, "", "日韩澳新"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("日韩", null, "", "日韩澳新"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("新西兰", null, "", "日韩澳新"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("大洋洲", null, "", "日韩澳新"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("大洋洲/太平洋岛国/斐济", null, "", "日韩澳新"));
    }

    @Test
    void wpinUsesKnownWorkLocationBeforeTheMarketMentionedInTheTitle() {
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("新加坡", "新加坡", "香港市场运营", "中国香港"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("亚洲/东南亚", null, "台湾市场销售", "中国台湾"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion(null, "印度尼西亚", "澳门区域运营", "中国澳门"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("深圳", null, "香港市场运营", "中国香港"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("深圳", null, "香港市场运营", "中国大陆"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("亚洲/东亚/中国香港", null, "新加坡市场运营", "香港"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion(null, null, "驻香港运营", "中国香港"));
    }

    @Test
    void wpinCityAliasesStayLocalAndOfficialCongoNamesAreDistinct() {
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("亚洲/西亚/阿联酋", "阿联酋", "阿布扎比运营", "迪拜"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("越南·河内", "越南", "运营", "胡志明"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("UAE / Dubai", null, "工程师", "迪拜"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("阿联酋·迪拜", null, "工程师", "Dubai"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("Dubai", null, "工程师", "阿联酋"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("河内", null, "运营", "Hanoi"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("墨西哥", null, "运营", "墨西哥城"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("德国 / 法国", null, "运营", "法国"));

        assertTrue(OverseasLocationCatalog.matchesTargetRegion("非洲/中非/刚果民主共和国", null, "", "刚果(金)"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("非洲/中非/刚果民主共和国", null, "", "刚果(布)"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("刚果共和国", null, "", "刚果（布）"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion("刚果共和国", null, "", "刚果（金）"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("Africa/Central Africa/DRC", null, "", "刚果(金)"));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("Democratic Republic of the Congo", null, "", "刚果"));
    }

    @Test
    void newWpinSubregionNamesDoNotClassifyDomesticLocationsAsOverseas() {
        String location = "上海·中欧国际工商学院";
        BossJobDataEntity job = new BossJobDataEntity();
        job.setLocation(location);
        assertNull(OverseasLocationCatalog.extractRegionLabel(location, null));
        assertFalse(GeoLocationService.isOverseasJobLocation(job));
        assertTrue(OverseasLocationCatalog.matchesTargetRegion("欧洲/中欧", null, "", "中欧"));
        assertFalse(OverseasLocationCatalog.matchesTargetRegion(location, null, "", "中欧"));
    }

    @Test
    void migratesOnlyExplicitLegacyPlatformVisibilityAndKeepsNewSettingAuthoritative() {
        ConfigService config = mock(ConfigService.class);
        String legacyKey = OptionalPlatformVisibilityService.CONFIG_KEY_ENABLED_OPTIONAL_PLATFORMS;
        String newKey = OptionalPlatformVisibilityService.CONFIG_KEY_HIDDEN_PLATFORMS;
        Map<String, String> settings = new HashMap<>();
        when(config.getConfigValue(anyString())).thenAnswer(invocation -> settings.get(invocation.getArgument(0)));
        when(config.updateConfig(anyString(), anyString())).thenAnswer(invocation -> {
            settings.put(invocation.getArgument(0), invocation.getArgument(1));
            return true;
        });

        var visibility = new OptionalPlatformVisibilityService(config, null);
        assertTrue(visibility.getHiddenPlatforms().isEmpty());
        assertFalse(settings.containsKey(newKey));
        settings.put(legacyKey, "[]");
        assertEquals(List.of(ScoringModels.PLATFORM_WPIN), visibility.getHiddenPlatforms());
        assertEquals("[\"wpin\"]", settings.get(newKey));
        visibility.togglePlatformHidden("wpin", false);
        assertTrue(visibility.getHiddenPlatforms().isEmpty());
        assertEquals("[]", settings.get(newKey));
    }

    @Test
    void detectsZeroKeyOverseasRiskRedLinesAndPersistsOptionalVisibility() {
        var tags = OverseasRiskTagDetector.detect(
                "高薪出国推广专员",
                "某出海团队",
                "不限经验，月入5万高薪无门槛，需先交办签费3000元及保证金，入职后统一保管护照。",
                "",
                true
        );
        List<String> codes = tags.stream().map(OverseasRiskTagDetector.OverseasRiskTag::code).toList();
        assertTrue(codes.contains(OverseasRiskTagDetector.TAG_FEE_OR_DEPOSIT));
        assertTrue(codes.contains(OverseasRiskTagDetector.TAG_PASSPORT_HOLD));
        assertTrue(codes.contains(OverseasRiskTagDetector.TAG_HIGH_PAY_NO_BARRIER));
        assertTrue(codes.contains(OverseasRiskTagDetector.TAG_VERIFY_COMPLIANCE));
        var compliant = OverseasRiskTagDetector.detect(
                "驻外工程师", "示例公司", "本岗位不收中介费，不扣押护照。培训费由公司承担。", "", true);
        assertFalse(compliant.stream().anyMatch(tag -> "HIGH".equals(tag.severity())));
        var deposit = OverseasRiskTagDetector.detect(
                "驻外工程师", "示例公司", "先缴纳押金，且不退保证金。", "", true);
        assertTrue(deposit.stream().anyMatch(tag -> OverseasRiskTagDetector.TAG_FEE_OR_DEPOSIT.equals(tag.code())));

        // 侧栏通用显隐：默认 7 平台全显（hiddenPlatforms 为空），任意平台可收进隐藏分组且至少保留 1 个主显平台
        OptionalPlatformVisibilityService vis = new OptionalPlatformVisibilityService(null, null);
        assertTrue(vis.getHiddenPlatforms().isEmpty());
        assertTrue(vis.isPlatformVisible("wpin"));
        assertTrue(vis.isPlatformVisible("job51"));
        assertEquals(List.of(ScoringModels.PLATFORM_WPIN), vis.togglePlatformHidden("wpin", true));
        assertTrue(vis.isPlatformHidden("wpin"));
        assertEquals(List.of(ScoringModels.PLATFORM_WPIN, ScoringModels.PLATFORM_JOB51),
                vis.togglePlatformHidden("51job", true));
        assertEquals(List.of(ScoringModels.PLATFORM_JOB51), vis.togglePlatformHidden("wpin", false));
        assertThrows(IllegalArgumentException.class, () -> vis.setHiddenPlatforms(
                List.of("boss", "zhilian", "liepin", "job51", "soe", "wpin", "gxrc")));
    }
}
