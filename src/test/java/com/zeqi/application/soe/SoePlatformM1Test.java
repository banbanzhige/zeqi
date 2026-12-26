package com.zeqi.application.soe;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.SoePlatformJobAdapter;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.entity.SoeConfigEntity;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.entity.SoeSourceSubscriptionEntity;
import com.zeqi.application.soe.mapper.SoeConfigMapper;
import com.zeqi.application.soe.mapper.SoeSourceSubscriptionMapper;
import com.zeqi.application.soe.service.SoeCityCodes;
import com.zeqi.application.soe.service.SoeService;
import com.zeqi.application.soe.service.SoeSourceCatalogService;
import com.zeqi.application.service.ConfigService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * SOE-M1 底座契约与防漂移红线单测。
 */
class SoePlatformM1Test {

    @Test
    void capabilitiesAndPlatformIsolationEnforceLoginFreeBoundary() {
        SoePlatformJobAdapter adapter = new SoePlatformJobAdapter(null, null);
        PlatformCapabilities cap = adapter.capabilities();
        assertEquals(ScoringModels.PLATFORM_SOE, adapter.platform());
        assertEquals("央国企招聘", cap.getDisplayName());
        assertEquals(PlatformCapabilities.DELIVERY_EXTERNAL_LINK_ONLY, cap.getDeliveryMode());
        assertFalse(cap.isRequiresLogin(), "央国企平台必须声明免登录");
        assertFalse(cap.isSupportsExpectationsSync(), "央国企平台严禁进入平台账号期望流同步");
        assertFalse(cap.isSupportsAutoDeliver(), "央国企平台绝不启用自动投递");
        assertFalse(cap.isHasHrActiveStatus());
        assertTrue(cap.isScoringEnabled());
        assertTrue(cap.isSupportsMonitor());

        // 防漂移红线 #7：soe 严禁加入站内沟通同步平台列表，同时必须包含于 ScoringController 路径正则
        assertFalse(PlatformCommSyncService.ALL_PLATFORMS.contains(ScoringModels.PLATFORM_SOE));
        assertTrue(ScoringModels.ALL_PLATFORMS.contains(ScoringModels.PLATFORM_SOE));
        assertEquals(ScoringModels.PLATFORM_SOE, ScoringModels.normalizePlatform("央国企招聘"));
        try {
            var field = com.zeqi.application.scoring.controller.ScoringController.class.getDeclaredField("PLATFORM_REGEX");
            field.setAccessible(true);
            String regex = String.valueOf(field.get(null));
            assertTrue(regex.matches(".*[:|]soe[|}].*"), "ScoringController.PLATFORM_REGEX 必须放行 soe 路由，实际=" + regex);
        } catch (ReflectiveOperationException e) {
            fail(e);
        }
    }

    @Test
    void schemaInitExpireOverdueDoesNotMutateUpdatedAtAndMarkDeliveredWorks(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("soe_m1.db"));
        new ScoringSchemaInitializer(ds).ensureSchema();

        String originalUpdatedAt = "2026-12-01T10:00:00";
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("""
                     INSERT INTO soe_data (
                         job_key, source_id, source_engine, source_sub_platform, official_domain, entry_type,
                         company_name, job_name, job_url, recruitment_status, deadline_at,
                         observation_status, created_at, updated_at
                     ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                     """)) {
            ps.setString(1, "iguopin:1001");
            ps.setString(2, "iguopin_cujiuye");
            ps.setString(3, "IGUOPIN");
            ps.setString(4, "国聘网·央国企专场");
            ps.setString(5, "iguopin.com");
            ps.setString(6, "JOB");
            ps.setString(7, "中储粮广西分公司");
            ps.setString(8, "购销统计岗");
            ps.setString(9, "https://www.iguopin.com/job/detail?id=1001");
            ps.setString(10, "在招");
            ps.setString(11, "2026-12-05T23:59:59");
            ps.setString(12, "ACTIVE");
            ps.setString(13, originalUpdatedAt);
            ps.setString(14, originalUpdatedAt);
            ps.executeUpdate();
        }

        SoeService soeService = new SoeService(null, null, ds);
        int expired = soeService.expireOverdueJobs(LocalDateTime.of(2026, 12, 7, 12, 0));
        assertEquals(1, expired);

        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT observation_status, recruitment_status, updated_at FROM soe_data WHERE id = 1");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals("CLOSED_CONFIRMED", rs.getString("observation_status"));
            assertEquals("已过报名截止", rs.getString("recruitment_status"));
            // 防漂移红线 #6：过期自动沉降严禁污染 updated_at
            assertEquals(originalUpdatedAt, rs.getString("updated_at"));
        }

        SoePlatformJobAdapter adapter = new SoePlatformJobAdapter(null, ds);
        assertTrue(adapter.markDelivered(1L));
        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT delivery_status, delivered_at FROM soe_data WHERE id = 1");
             ResultSet rs = ps.executeQuery()) {
            assertTrue(rs.next());
            assertEquals("已投递", rs.getString("delivery_status"));
            assertNotNull(rs.getString("delivered_at"));
        }
    }

    @Test
    void toCanonicalAndScoringViewPreservesSoeMetadata() {
        SoeJobEntity entity = new SoeJobEntity();
        entity.setId(42L);
        entity.setJobKey("beisen:genertec:390883851");
        entity.setCompanyName("中国通用技术集团");
        entity.setJobName("战略规划岗");
        entity.setJobUrl("https://genertec.zhiye.com/zpdetail/390883851");
        entity.setSourceSubPlatform("中国通用技术集团官网");
        entity.setOfficialDomain("genertec.zhiye.com");
        entity.setEntryType("JOB");
        entity.setRecruitmentType("CAMPUS");
        entity.setMajorRequirements("经济学类/管理学类");
        entity.setCompanyNature("央企");
        entity.setCompanyTier("CENTRAL_SOE");
        entity.setRiskFlagsJson("[\"劳务派遣\"]");
        entity.setDeadlineAt(LocalDateTime.of(2026, 12, 20, 23, 59));

        CanonicalJob cj = SoePlatformJobAdapter.toCanonical(entity);
        assertNotNull(cj);
        assertEquals("soe", cj.getPlatform());
        assertEquals("genertec.zhiye.com", cj.getOfficialDomain());
        assertEquals("CAMPUS", cj.getRecruitmentType());
        var view = cj.toScoringView();
        assertEquals("beisen:genertec:390883851", view.getEncryptId());
        assertEquals("genertec.zhiye.com", view.getOfficialDomain());
        assertEquals("[\"劳务派遣\"]", view.getRiskFlagsJson());
        assertEquals(entity.getDeadlineAt(), view.getDeadlineAt());
    }

    @Test
    void provinceResolutionAutoEnablesMatchingProvincialSasacAndRespectsExplicitOptOut() {
        assertEquals(Optional.of("广西"), SoeCityCodes.resolveProvinceName("南宁"));
        assertEquals(Optional.of("广西"), SoeCityCodes.resolveProvinceName("南宁-青秀区"));
        assertEquals(Optional.of("广西"), SoeCityCodes.resolveProvinceName("广西壮族自治区"));
        assertEquals(Optional.of("四川"), SoeCityCodes.resolveProvinceName("成都市"));

        Map<String, SoeSourceSubscriptionEntity> subStore = new LinkedHashMap<>();
        SoeSourceSubscriptionMapper subMapper = mock(SoeSourceSubscriptionMapper.class);
        when(subMapper.selectList(any())).thenAnswer(inv -> List.copyOf(subStore.values()));
        when(subMapper.selectById(any())).thenAnswer(inv -> subStore.get(inv.getArgument(0)));
        when(subMapper.insert(any(SoeSourceSubscriptionEntity.class))).thenAnswer(inv -> {
            SoeSourceSubscriptionEntity e = inv.getArgument(0);
            subStore.put(e.getSourceId(), e);
            return 1;
        });
        when(subMapper.updateById(any(SoeSourceSubscriptionEntity.class))).thenAnswer(inv -> {
            SoeSourceSubscriptionEntity e = inv.getArgument(0);
            subStore.put(e.getSourceId(), e);
            return 1;
        });

        SoeService mockSoeService = mock(SoeService.class);
        when(mockSoeService.getConfig()).thenReturn(SoeModels.SoeConfigDto.builder()
                .targetCities(List.of("南宁"))
                .build());

        SoeSourceCatalogService catalog = new SoeSourceCatalogService(subMapper, null);
        ReflectionTestUtils.setField(catalog, "soeService", mockSoeService);

        // 定位南宁时：广西国资委自动默认开启并标记 recommendedByCity=true，其他省国资委保持关闭
        List<SoeModels.SourceItemView> initial = catalog.listAllSources();
        SoeModels.SourceItemView gx = initial.stream().filter(s -> "gzw_gx_recruit".equals(s.getId())).findFirst().orElseThrow();
        SoeModels.SourceItemView sd = initial.stream().filter(s -> "gzw_sd_recruit".equals(s.getId())).findFirst().orElseThrow();
        assertTrue(gx.isEnabled(), "定位南宁应默认开启广西国资委源");
        assertTrue(gx.isRecommendedByCity(), "定位南宁应标记广西国资委为随定位推荐");
        assertFalse(sd.isEnabled(), "非定位省份国资委不应默认开启");
        assertFalse(sd.isRecommendedByCity());

        catalog.recordSuccess("gzw_gx_recruit", 3);
        when(mockSoeService.getConfig()).thenReturn(SoeModels.SoeConfigDto.builder().targetCities(List.of("广州")).build());
        assertTrue(catalog.listAllSources().stream()
                .noneMatch(s -> "gzw_gx_recruit".equals(s.getId()) && s.isEnabled()));
        when(mockSoeService.getConfig()).thenReturn(SoeModels.SoeConfigDto.builder().targetCities(List.of("南宁")).build());

        // 用户手动关闭广西国资委后：严格尊重显式关闭，不再自动回弹开启
        catalog.saveSubscriptions(Map.of("gzw_gx_recruit", false));
        SoeModels.SourceItemView afterOptOut = catalog.listAllSources().stream()
                .filter(s -> "gzw_gx_recruit".equals(s.getId())).findFirst().orElseThrow();
        assertFalse(afterOptOut.isEnabled(), "手动取消订阅后必须尊重关闭态");
        assertTrue(afterOptOut.isRecommendedByCity());

        // 定位武汉时：湖北单家省属国企公告源显式标注 autoEnableByProvince=false，
        // 仅在列表置顶标「随定位推荐」供按需一键勾选，默认不替用户全自动开启。
        when(mockSoeService.getConfig()).thenReturn(SoeModels.SoeConfigDto.builder()
                .targetCities(List.of("武汉"))
                .build());
        List<SoeModels.SourceItemView> wuhanSources = catalog.listAllSources();
        for (String hubeiId : List.of("hubei_cjcy_recruit", "hubei_hongtai_recruit",
                "hubei_airport_recruit", "hubei_wenlv_recruit")) {
            SoeModels.SourceItemView item = wuhanSources.stream()
                    .filter(s -> hubeiId.equals(s.getId())).findFirst().orElseThrow();
            assertTrue(item.isRecommendedByCity(), hubeiId + " 在武汉定位下应标记同省推荐");
            assertFalse(item.isEnabled(), hubeiId + " 单企静态公告源默认不应随城市自动开启");
        }
        catalog.saveSubscriptions(Map.of("hubei_cjcy_recruit", true));
        SoeModels.SourceItemView optedIn = catalog.listAllSources().stream()
                .filter(s -> "hubei_cjcy_recruit".equals(s.getId())).findFirst().orElseThrow();
        assertTrue(optedIn.isEnabled(), "用户手动勾选单企公告源后应正常生效");
    }

    @Test
    void legacyCatalogOverrideInheritsBuiltinAutoEnableByProvinceFalse() {
        var overrideMapper = mock(com.zeqi.application.soe.mapper.SoeCatalogOverrideMapper.class);
        var overrideEntity = new com.zeqi.application.soe.entity.SoeCatalogOverrideEntity();
        overrideEntity.setId(1L);
        overrideEntity.setCatalogVersion("2026.12.2-legacy");
        // 模拟旧版在线刷新缓存：未包含 autoEnableByProvince 字段
        overrideEntity.setCatalogJson("""
                {
                  "catalogVersion": "2026.12.2-legacy",
                  "sources": [
                    {
                      "id": "hubei_cjcy_recruit",
                      "name": "长江产业投资集团 · 人才招聘",
                      "engine": "HTML_NOTICE",
                      "tier": "L4_OFFICIAL_NOTICE",
                      "province": "湖北",
                      "officialDomain": "www.cjtouzi.com",
                      "homeUrl": "https://www.cjtouzi.com/jrwm/rczp/",
                      "listUrl": "https://www.cjtouzi.com/jrwm/rczp/",
                      "defaultEnabled": false
                    },
                    {
                      "id": "gzw_gx_recruit",
                      "name": "广西国资委 · 企业招聘信息",
                      "engine": "HTML_NOTICE",
                      "tier": "L4_OFFICIAL_NOTICE",
                      "province": "广西",
                      "officialDomain": "gzw.gxzf.gov.cn",
                      "homeUrl": "http://gzw.gxzf.gov.cn/qyxx/qyzpxx/",
                      "listUrl": "http://gzw.gxzf.gov.cn/qyxx/qyzpxx/",
                      "defaultEnabled": false
                    }
                  ],
                  "officialPortals": [],
                  "calendarMilestones": []
                }
                """);
        when(overrideMapper.selectById(1L)).thenReturn(overrideEntity);

        SoeService mockSoeService = mock(SoeService.class);
        when(mockSoeService.getConfig()).thenReturn(SoeModels.SoeConfigDto.builder()
                .targetCities(List.of("武汉"))
                .build());

        SoeSourceCatalogService catalog = new SoeSourceCatalogService(null, overrideMapper);
        ReflectionTestUtils.setField(catalog, "soeService", mockSoeService);

        SoeModels.SourceItemView hubei = catalog.listAllSources().stream()
                .filter(s -> "hubei_cjcy_recruit".equals(s.getId())).findFirst().orElseThrow();
        assertTrue(hubei.isRecommendedByCity(), "旧目录缓存下湖北单企源仍应标同省推荐");
        assertFalse(hubei.isEnabled(), "旧目录缓存缺失 autoEnableByProvince 时必须继承内置 false，不随武汉定位自动开启");

        when(mockSoeService.getConfig()).thenReturn(SoeModels.SoeConfigDto.builder()
                .targetCities(List.of("南宁"))
                .build());
        SoeModels.SourceItemView gx = catalog.listAllSources().stream()
                .filter(s -> "gzw_gx_recruit".equals(s.getId())).findFirst().orElseThrow();
        assertTrue(gx.isEnabled(), "省国资委汇总源在旧目录缓存下仍应正常随定位自动开启");
    }

    @Test
    void firstManualScanAutoEnablesMonitorUnlessUserExplicitlyConfigured() {
        AtomicReference<SoeConfigEntity> configRow = new AtomicReference<>();
        SoeConfigMapper cfgMapper = mock(SoeConfigMapper.class);
        when(cfgMapper.selectById(1L)).thenAnswer(inv -> configRow.get());
        when(cfgMapper.insert(any(SoeConfigEntity.class))).thenAnswer(inv -> {
            configRow.set(inv.getArgument(0));
            return 1;
        });
        when(cfgMapper.updateById(any(SoeConfigEntity.class))).thenAnswer(inv -> {
            configRow.set(inv.getArgument(0));
            return 1;
        });

        Map<String, String> kv = new LinkedHashMap<>();
        ConfigService mockConfig = mock(ConfigService.class);
        when(mockConfig.getConfigValue(anyString())).thenAnswer(inv -> kv.get(inv.getArgument(0)));
        doAnswer(inv -> {
            kv.put(inv.getArgument(0), inv.getArgument(1));
            return true;
        }).when(mockConfig).updateConfig(anyString(), anyString());

        SoeService service = new SoeService(cfgMapper, null, null);
        ReflectionTestUtils.setField(service, "configService", mockConfig);

        // 1. 初始默认关闭，避免未访问前打扰
        assertFalse(service.getConfig().isMonitorEnabled());
        assertFalse(service.isMonitorUserConfigured());

        // 2. 首次点击拉取：自动开启定时巡检
        assertTrue(service.autoEnableMonitorOnFirstScanIfUnconfigured());
        assertTrue(service.getConfig().isMonitorEnabled());
        // 再次调用不重复触发
        assertFalse(service.autoEnableMonitorOnFirstScanIfUnconfigured());

        // 3. 用户到平台配置显式关闭并保存：永久尊重关闭，后续手动拉取绝不擅自重开
        SoeModels.SoeConfigDto turnedOff = service.getConfig();
        turnedOff.setMonitorEnabled(false);
        service.saveConfig(turnedOff);
        assertTrue(service.isMonitorUserConfigured());
        assertEquals("1", kv.get(SoeService.CFG_SOE_MONITOR_USER_CONFIGURED));
        assertFalse(service.autoEnableMonitorOnFirstScanIfUnconfigured());
        assertFalse(service.getConfig().isMonitorEnabled());
    }

    @Test
    void soeConfigRejectsUnrecognizedCityAndInvalidHours() {
        SoeService service = new SoeService(null, null, null);
        SoeModels.SoeConfigDto invalid = SoeService.defaultConfigDto();
        invalid.setTargetCities(List.of("样例无效城市"));
        assertThrows(IllegalArgumentException.class, () -> service.saveConfig(invalid));
        invalid.setTargetCities(List.of("全国"));
        invalid.setMonitorActiveHours("25:00-26:00");
        assertThrows(IllegalArgumentException.class, () -> service.saveConfig(invalid));
        invalid.setMonitorActiveHours("22:00-06:00");
        assertEquals(List.of("全国"), service.saveConfig(invalid).getTargetCities());
    }

    @Test
    void loadBuiltinCatalogWorksEvenWhenThreadContextClassLoaderCannotSeeAppResources() {
        ClassLoader originalTccl = Thread.currentThread().getContextClassLoader();
        ClassLoader isolatedTccl = ClassLoader.getPlatformClassLoader();
        assertNull(
                isolatedTccl.getResource(SoeSourceCatalogService.BUILTIN_CATALOG_PATH),
                "测试前提：隔离后的 TCCL 不应能直接看到应用内置资源"
        );
        try {
            Thread.currentThread().setContextClassLoader(isolatedTccl);
            SoeSourceCatalogService catalogService = new SoeSourceCatalogService(null, null);
            SoeModels.SourceCatalogFile catalog = catalogService.loadBuiltinCatalog();
            assertNotNull(catalog);
            assertNotNull(catalog.getSources());
            assertFalse(catalog.getSources().isEmpty(),
                    "在独立 bootJar 异步线程（如 ForkJoinPool.commonPool）中仍必须能加载内置央国企官方源目录");
        } finally {
            Thread.currentThread().setContextClassLoader(originalTccl);
        }
    }
}
