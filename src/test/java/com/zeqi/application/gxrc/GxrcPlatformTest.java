package com.zeqi.application.gxrc;

import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.gxrc.controller.GxrcController;
import com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto;
import com.zeqi.application.gxrc.entity.GxrcConfigEntity;
import com.zeqi.application.gxrc.entity.GxrcJobEntity;
import com.zeqi.application.gxrc.mapper.GxrcConfigMapper;
import com.zeqi.application.gxrc.mapper.GxrcJobMapper;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.GxrcPlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.service.GeoLocationService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import com.zeqi.worker.gxrc.GxrcCollector;
import com.zeqi.worker.gxrc.GxrcDictionaries;
import com.zeqi.worker.gxrc.GxrcReadPage;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.sqlite.SQLiteDataSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 广西人才网（gxrc）M1 + M2 核心单元测试：
 * 1. GUID 归一化与非法键拒绝；
 * 2. 幂等建表/迁移 + 模板库白名单隔离 + 自实现 updated_at 投递 SQL；
 * 3. 三类全局黑名单继承 + 复扫不改 updated_at、不覆盖完整 JD、历史回填不污染今日计数；
 * 4. 广西 15 城市/区县守卫（凭祥 150 叶节点、横州 66、区外拦截、显式全广西、组合薪资档完整保留）；
 * 5. SearchWithPush 请求 JSON 与响应解析（HTML 清洗、广告过滤、HR 活跃不误判、BD-09 单次转换）；
 * 6. 详情 SSR HTML 解析 + 停招核验严格判据（/NoPosition/<digits> vs 裸 /NoPosition vs 冲突 ID）；
 * 7. 多方向公平配额轮转（3 方向 2 预算）+ 每日详情额度预占与跨日重置 + 切号指纹守卫 + Controller 契约校验。
 */
class GxrcPlatformTest {

    private static final String SAMPLE_UUID_DASHED = "A1B2C3D4-E5F6-4789-ABCD-1234567890EF";
    private static final String SAMPLE_GUID_HEX = "a1b2c3d4e5f64789abcd1234567890ef";
    private static final String SAMPLE_JOB_KEY = "gxrc:" + SAMPLE_GUID_HEX;

    @Test
    void jobKeyNormalizesUuidAnd32HexAndRejectsInvalidInputs() {
        assertEquals(SAMPLE_JOB_KEY, GxrcJobKey.normalize(SAMPLE_UUID_DASHED));
        assertEquals(SAMPLE_JOB_KEY, GxrcJobKey.normalize(SAMPLE_GUID_HEX.toUpperCase(Locale.ROOT)));
        assertEquals(SAMPLE_JOB_KEY, GxrcJobKey.normalize("GXRC:" + SAMPLE_GUID_HEX));
        assertEquals(SAMPLE_GUID_HEX, GxrcJobKey.extractGuidFromDetailUrl(
                "https://www.gxrc.com/jobDetail/" + SAMPLE_UUID_DASHED + "?trackingGuid=xyz123"));
        assertEquals("https://www.gxrc.com/jobDetail/" + SAMPLE_GUID_HEX,
                GxrcJobKey.canonicalDetailUrl(SAMPLE_UUID_DASHED));
        assertTrue(GxrcJobKey.matches(SAMPLE_UUID_DASHED, SAMPLE_JOB_KEY));

        // 严禁接受空值、全零 UUID、纯数字短编号、畸形串或外域链接
        assertNull(GxrcJobKey.normalize(null));
        assertNull(GxrcJobKey.normalize(""));
        assertNull(GxrcJobKey.normalize("   "));
        assertNull(GxrcJobKey.normalize("00000000-0000-0000-0000-000000000000"));
        assertNull(GxrcJobKey.normalize("00000000000000000000000000000000"));
        assertNull(GxrcJobKey.normalize("123456789"));
        assertNull(GxrcJobKey.normalize("gxrc:12345"));
        assertNull(GxrcJobKey.normalize("not-a-valid-guid-string"));
        assertNull(GxrcJobKey.extractGuidFromDetailUrl("https://evil.example.com/jobDetail/" + SAMPLE_GUID_HEX));
        assertNull(GxrcJobKey.extractGuidFromDetailUrl("https://www.gxrc.com/NoPosition/123456"));
    }

    @Test
    void schemaMigrationAdapterCapabilitiesCustomUpdatedAtAndTemplateDbIsolation(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("gxrc.db"));

        // 模拟旧表增量迁移 + 连续两次 ensureSchema 验证幂等性
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.execute("""
                    CREATE TABLE gxrc_data (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        job_key TEXT NOT NULL UNIQUE,
                        external_job_id TEXT NOT NULL,
                        job_name TEXT NOT NULL,
                        company_name TEXT NOT NULL,
                        source_url TEXT NOT NULL,
                        delivery_status TEXT NOT NULL DEFAULT '未投递',
                        delivered_at TEXT,
                        first_seen_at TEXT,
                        last_seen_at TEXT,
                        seen_count INTEGER NOT NULL DEFAULT 1,
                        observation_status TEXT NOT NULL DEFAULT 'ACTIVE',
                        user_ignored INTEGER NOT NULL DEFAULT 0,
                        user_archived INTEGER NOT NULL DEFAULT 0,
                        is_baseline INTEGER NOT NULL DEFAULT 0,
                        closed_at TEXT,
                        last_detail_fetched_at TEXT,
                        search_keywords TEXT,
                        track_ids_json TEXT,
                        source_type TEXT NOT NULL DEFAULT 'KEYWORD_SEARCH',
                        created_at TEXT NOT NULL,
                        updated_at TEXT
                    )
                    """);
            stmt.execute("""
                    INSERT INTO gxrc_data (id, job_key, external_job_id, job_name, company_name, source_url,
                        first_seen_at, created_at, updated_at)
                    VALUES (1, 'gxrc:a1b2c3d4e5f64789abcd1234567890ef', 'a1b2c3d4e5f64789abcd1234567890ef',
                        '主办会计', '邕江数科', 'https://www.gxrc.com/jobDetail/a1b2c3d4e5f64789abcd1234567890ef',
                        '2026-12-10T09:00:00', '2026-12-10T09:00:00', '2026-12-10T09:00:00')
                    """);
        }
        var initializer = new ScoringSchemaInitializer(ds);
        initializer.ensureSchema();
        initializer.ensureSchema();

        GxrcPlatformJobAdapter adapter = new GxrcPlatformJobAdapter(null, ds);
        PlatformCapabilities cap = adapter.capabilities();
        assertEquals(ScoringModels.PLATFORM_GXRC, cap.getPlatform());
        assertEquals("广西人才网", cap.getDisplayName());
        assertEquals("广西人才", cap.getShortLabel());
        assertEquals(PlatformCapabilities.DELIVERY_EXTERNAL_LINK_ONLY, cap.getDeliveryMode());
        assertFalse(cap.isSupportsSingleDeliver());
        assertFalse(cap.isSupportsAutoDeliver());
        assertFalse(cap.isSupportsImageResume());
        assertTrue(cap.isHasHrActiveStatus());
        assertTrue(cap.isHasNativeGeoCoords());
        assertTrue(cap.isSupportsDetailFetch());
        assertTrue(cap.isSupportsMonitor());
        assertTrue(cap.isScoringEnabled());
        assertTrue(cap.isRequiresLogin());
        assertTrue(cap.isSupportsExpectationsSync());
        assertFalse(cap.isOverseas());
        assertFalse(cap.isOptInByDefault());

        // 验证自实现 markDelivered / unmarkDelivered 使用 updated_at 不报错
        assertTrue(adapter.markDelivered(1L));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT delivery_status, delivered_at, delivered_at_precision, delivered_at_unknown, updated_at FROM gxrc_data WHERE id = 1")) {
            assertTrue(rs.next());
            assertEquals("已投递", rs.getString("delivery_status"));
            assertNotNull(rs.getString("delivered_at"));
            assertEquals("DATETIME", rs.getString("delivered_at_precision"));
            assertEquals(0, rs.getInt("delivered_at_unknown"));
            assertNotEquals("2026-12-10T09:00:00", rs.getString("updated_at"));
        }

        assertTrue(adapter.unmarkDelivered(1L));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement();
             var rs = stmt.executeQuery("SELECT delivery_status, delivered_at, delivered_at_precision FROM gxrc_data WHERE id = 1")) {
            assertTrue(rs.next());
            assertEquals("未投递", rs.getString("delivery_status"));
            assertNull(rs.getString("delivered_at"));
            assertNull(rs.getString("delivered_at_precision"));
        }

        // 验证观测状态操作与收藏时间回填 SQL
        assertTrue(adapter.updateObservationStatus(1L, "IGNORED"));
        assertTrue(adapter.updateObservationStatus(1L, "ACTIVE"));
        try (var conn = ds.getConnection(); var stmt = conn.createStatement()) {
            stmt.executeUpdate("UPDATE gxrc_data SET is_platform_favorite = 1, platform_favorited_at = '2026-12-12 10:30:00' WHERE id = 1");
        }
        Map<String, LocalDateTime> favTimes = adapter.listPlatformFavoriteTimes();
        assertEquals(LocalDateTime.of(2026, 12, 12, 10, 30), favTimes.get(SAMPLE_JOB_KEY));

        // 验证继承 3 类全局黑名单
        BossService bossService = mock(BossService.class);
        when(bossService.getBlackCompanies()).thenReturn(Set.of("黑名单公司"));
        when(bossService.getBlackJobs()).thenReturn(Set.of("电销"));
        when(bossService.getBlackRecruiters()).thenReturn(Set.of("张猎头"));
        adapter.setBossServiceForTesting(bossService);
        assertEquals(Set.of("黑名单公司"), adapter.getBlackCompanies());
        assertEquals(Set.of("电销"), adapter.getBlackJobs());
        assertEquals(Set.of("张猎头"), adapter.getBlackRecruiters());

        // 模板库白名单审计红线：gxrc_data 与 gxrc_config 严禁出现在 BuildCleanTemplateDb.java
        String buildCleanSrc = Files.readString(Path.of("scripts/BuildCleanTemplateDb.java"));
        assertFalse(buildCleanSrc.contains("\"gxrc_data\""));
        assertFalse(buildCleanSrc.contains("\"gxrc_config\""));
    }

    @Test
    @SuppressWarnings("unchecked")
    void rescanPreservesUpdatedAtAndCompleteJdAndRecordsChangeLogOnDetailUpdate() {
        GxrcJobMapper jobMapper = mock(GxrcJobMapper.class);
        JobChangeLogService changeLog = mock(JobChangeLogService.class);
        LocalDateTime originalUpdatedAt = LocalDateTime.of(2026, 12, 1, 8, 30);

        GxrcJobEntity existing = new GxrcJobEntity();
        existing.setId(9L);
        existing.setJobKey(SAMPLE_JOB_KEY);
        existing.setExternalJobId(SAMPLE_GUID_HEX);
        existing.setJobName("财务会计");
        existing.setCompanyName("桂林山水集团");
        existing.setSalary("5-7K");
        existing.setJobDescription("完整历史岗位职责与任职资格正文，超过五十字确保完整。");
        existing.setJdComplete(1);
        existing.setSeenCount(3);
        existing.setDeliveryStatus("未投递");
        existing.setUpdatedAt(originalUpdatedAt);
        existing.setObservationStatus(BossService.OBS_ACTIVE);

        when(jobMapper.selectOne(any())).thenReturn(existing);
        when(jobMapper.update(isNull(), any())).thenReturn(1);

        GxrcService service = new GxrcService(jobMapper, null, null);
        service.setJobChangeLogServiceForTesting(changeLog);

        // 1. 列表复扫（detailFetched=false）：严禁修改 updated_at，严禁以短摘要覆盖完整 JD
        GxrcJobEntity listRescan = new GxrcJobEntity();
        listRescan.setExternalJobId(SAMPLE_UUID_DASHED);
        listRescan.setJobName("财务会计");
        listRescan.setCompanyName("桂林山水集团");
        listRescan.setSalary("6-8K");
        listRescan.setJobDescription("列表简短摘要");
        listRescan.setHrActiveStatus("不在线"); // 必须被清洗为 null

        GxrcService.UpsertOutcome res1 = service.upsertJob(listRescan, false, List.of(2L), "会计");
        assertFalse(res1.insertedNew());
        assertEquals(4, res1.entity().getSeenCount());
        assertEquals(originalUpdatedAt, res1.entity().getUpdatedAt());
        assertEquals("完整历史岗位职责与任职资格正文，超过五十字确保完整。", res1.entity().getJobDescription());
        assertNull(res1.entity().getHrActiveStatus());

        ArgumentCaptor<UpdateWrapper<GxrcJobEntity>> captor = ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(jobMapper).update(isNull(), captor.capture());
        String sqlSet = captor.getValue().getSqlSet();
        assertNotNull(sqlSet);
        assertFalse(sqlSet.contains("updated_at"), "复扫 SQL 严禁包含 updated_at: " + sqlSet);
        assertFalse(sqlSet.contains("job_description"), "列表复扫严禁覆盖已有完整 JD: " + sqlSet);
        verifyNoInteractions(changeLog);

        // 2. 显式详情更新（detailFetched=true）：不改 updated_at，但更新完整 JD/薪资并触发一次异动对比
        GxrcJobEntity detailUpdate = new GxrcJobEntity();
        detailUpdate.setExternalJobId(SAMPLE_GUID_HEX);
        detailUpdate.setJobName("财务会计");
        detailUpdate.setCompanyName("桂林山水集团");
        detailUpdate.setSalary("7-9K");
        detailUpdate.setJobDescription("新版完整岗位描述：负责集团全盘税务筹划、总账核算与年度审计对接。");
        detailUpdate.setHrActiveStatus("在线");

        service.upsertJob(detailUpdate, true, List.of(2L), "会计");
        verify(changeLog, times(1)).detectAndRecordChanges(eq(ScoringModels.PLATFORM_GXRC), any(), any(), any());
    }

    @Test
    void searchPayloadAndResponseParserEnforceSchemaHrStatusAndGeoInvariants() {
        // 1. 构造 SearchWithPush POST JSON（验证组合薪资档不被拆散、区县走 businessDistinct、不拼 3DayDay）
        GxrcDictionaries.LocationResolution qxLoc = GxrcDictionaries.resolveSearchLocations(
                List.of("2"), List.of("230", "234"));
        assertTrue(qxLoc.hasValidTarget());
        assertTrue(qxLoc.workPlaceCodes().isEmpty());
        assertEquals(List.of("230", "234"), qxLoc.businessDistinctCodes());
        assertEquals("南宁市", qxLoc.parentCityHint());

        String payload = GxrcCollector.buildSearchPayload(GxrcCollector.SearchQueryParams.builder()
                .keyword("会计")
                .page(2)
                .pageSize(30)
                .workPlace(qxLoc.workPlaceCodes())
                .businessDistinct(qxLoc.businessDistinctCodes())
                .payment(List.of("807,808"))
                .degreeCode(356)
                .orderType(2)
                .workProperty(-1)
                .firstPublishDate("3")
                .enterpriseProperty(List.of(873))
                .enterpriseEmployeeNumber(List.of(505))
                .welfare(List.of(1063, 1064))
                .online(false)
                .emergency(true)
                .build());

        JSONObject body = new JSONObject(payload);
        assertEquals(0, body.getInt("districtID"));
        assertEquals(2, body.getInt("page"));
        assertEquals(30, body.getInt("pageSize"));
        assertEquals("会计", body.getString("keyword"));
        assertEquals("2", body.getString("orderBy"));
        assertEquals("3Day", body.getString("firstPublishDate"));
        assertEquals(List.of("807,808"), toStringList(body.getJSONArray("payment")));
        assertEquals(List.of("230", "234"), toStringList(body.getJSONArray("businessDistinct")));
        assertEquals(0, body.getJSONArray("workPlace").length());
        assertEquals(List.of(-1), toIntList(body.getJSONArray("workProperty")));
        assertEquals(List.of(356), toIntList(body.getJSONArray("requirementOfEducationDegree")));
        assertTrue(body.getBoolean("emergency"));
        assertFalse(body.getBoolean("online"));

        // 2. 广西城市守卫：空值/区外拒绝、混合仅保留广西、凭祥 150 叶节点、显式全广西
        GxrcDictionaries.LocationResolution outOfGx = GxrcDictionaries.resolveSearchLocations(List.of("北京", "广东", "9"), List.of());
        assertFalse(outOfGx.hasValidTarget());
        assertEquals(3, outOfGx.skippedInputs().size());

        GxrcDictionaries.LocationResolution mixed = GxrcDictionaries.resolveSearchLocations(List.of("南宁市", "广州"), List.of());
        assertTrue(mixed.hasValidTarget());
        assertEquals(List.of(2), mixed.workPlaceCodes());
        assertEquals(List.of("广州"), mixed.skippedInputs());

        GxrcDictionaries.LocationResolution pingxiang = GxrcDictionaries.resolveSearchLocations(List.of("150"), List.of());
        assertEquals(List.of(150), pingxiang.workPlaceCodes());
        assertEquals("凭祥市", pingxiang.parentCityHint());

        GxrcDictionaries.LocationResolution allGx = GxrcDictionaries.resolveSearchLocations(List.of("1"), List.of());
        assertTrue(allGx.explicitAllGuangxi());
        assertEquals(List.of(1), allGx.workPlaceCodes());

        // 3. 解析搜索 JSON：清洗高亮、过滤广告/全零 GUID、校验 HR 活跃与直聊分离
        String searchJson = """
                {
                  "code": 1,
                  "data": {
                    "pageIndex": 32,
                    "pageSize": 30,
                    "totalCount": 933,
                    "totalPages": 32,
                    "hasPrevPages": true,
                    "hasNextPages": false,
                    "items": [
                      {
                        "recordType": 0,
                        "positionID": 88801,
                        "positionGuid": "A1B2C3D4-E5F6-4789-ABCD-1234567890EF",
                        "enterpriseID": 9901,
                        "enterpriseGuid": "11111111-2222-3333-4444-555555555555",
                        "positionName": "成本<span style=\\"color:#FF4400;\\">会计</span>",
                        "enterpriseName": "南宁高新科技",
                        "payPackage": "6-8K",
                        "workPlace": "青秀区",
                        "workPropertyID": 915,
                        "degreeName": "本科",
                        "workAge": "3-5年",
                        "online": false,
                        "zhiliao": true,
                        "lastReplyMessageTimeDesc": "",
                        "positionWelfareNames": ["周末双休", "五险一金"],
                        "positionKeywords": ["总账"],
                        "positionZoomX": 108.3982,
                        "positionZoomY": 22.8214
                      },
                      {
                        "recordType": 0,
                        "positionID": 88802,
                        "positionGuid": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                        "positionName": "高级财务",
                        "enterpriseName": "青秀实业",
                        "payPackage": "8-10K",
                        "workPlace": "良庆区",
                        "online": true,
                        "zhiliao": true
                      },
                      {
                        "recordType": 2,
                        "positionGuid": "cccccccccccccccccccccccccccccccc",
                        "positionName": "推荐广告卡",
                        "enterpriseName": "广告商"
                      },
                      {
                        "recordType": 0,
                        "positionGuid": "00000000-0000-0000-0000-000000000000",
                        "positionName": "全零异常岗",
                        "enterpriseName": "异常公司"
                      }
                    ]
                  }
                }
                """;
        GxrcCollector.SearchPageResult parsed = GxrcCollector.parseSearchResponse(searchJson, "南宁市");
        assertTrue(parsed.isValidResponse());
        assertEquals(32, parsed.getPageIndex());
        assertEquals(933, parsed.getTotalCount());
        assertEquals(2, parsed.getItems().size());
        assertEquals(2, parsed.getFilteredNonJobCount());

        GxrcCollector.GxrcCardDraft first = parsed.getItems().get(0);
        assertEquals("成本会计", first.getJobName());
        assertEquals("南宁市·青秀区", first.getLocation());
        assertNull(first.getHrActiveStatus(), "online=false 且无回复时效时 hrActiveStatus 必须为空，严禁写入不在线/在线直聊");
        assertTrue(first.getJobLabels().contains("支持直聊"));
        assertEquals(GeoLocationService.SOURCE_GXRC_BD09, first.getGeoSource());
        assertNotNull(first.getLongitude());
        assertTrue(Math.abs(first.getLongitude() - 108.3917) < 0.01);

        GxrcCollector.GxrcCardDraft second = parsed.getItems().get(1);
        assertEquals("在线", second.getHrActiveStatus());
        assertEquals("南宁市·良庆区", second.getLocation());

        // 有效空结果 vs 异常壳区分
        GxrcCollector.SearchPageResult validEmpty = GxrcCollector.parseSearchResponse(
                "{\"code\":1,\"data\":{\"pageIndex\":1,\"totalPages\":0,\"hasNextPages\":false,\"items\":[]}}", "南宁市");
        assertTrue(validEmpty.isValidResponse());
        assertTrue(validEmpty.getItems().isEmpty());

        GxrcCollector.SearchPageResult badShell = GxrcCollector.parseSearchResponse("{\"code\":0,\"message\":\"err\"}", "南宁市");
        assertFalse(badShell.isValidResponse());
    }

    @Test
    void detailHtmlParserAndStrictNoPositionAvailabilityVerdict() {
        String detailHtml = """
                <html><body>
                <div class="base-info">
                  <div class="pos-wrap">
                    <h1>后端研发工程师</h1>
                    <div class="salary">8-12K</div>
                  </div>
                  <p class="detail">南宁市-青秀区 | 本科 | 3-5年 | 招2人</p>
                </div>
                <div class="welfare-con con"><ul><li>周末双休</li><li>五险一金</li><li>年终奖金</li></ul></div>
                <div class="pos-details">
                  <ul><li class="layui-keyword"><span class="layui-keyword-text">Java</span></li></ul>
                  <div class="pos-details-con">
                    <pre id="examineSensitiveWordsContent">负责核心政务与企业级平台后端开发，熟悉 Spring Boot 与 SQLite。</pre>
                    <pre id="examineSensitiveWordsContent2">广西本土数字化服务领军企业。</pre>
                  </div>
                </div>
                <div class="contact-info-con con">
                  <p class="requirements">工作性质：全职 | 专业要求：计算机相关专业 | 更新时间：2026-12-19</p>
                  <p>联系人：陈女士</p>
                  <p>工作地址：南宁市青秀区民族大道136号 <a href="#">查看地图</a></p>
                  <p><span id="entPhone">138****8888</span><button id="checkEntContact">查看</button></p>
                </div>
                <div class="ent-wrap">
                  <div class="ent-name"><a href="/Company/11111111-2222-3333-4444-555555555555">桂数科技有限公司</a></div>
                  <div id="entDetails"><p>行业：互联网/软件</p><p>规模：101-300人</p><p>性质：民营企业</p></div>
                </div>
                <input type="hidden" id="mapboxHiddenLongitude" value="108.3982" />
                <input type="hidden" id="mapboxHiddenLatitude" value="22.8214" />
                </body></html>
                """;
        GxrcCollector.GxrcDetailDraft detail = GxrcCollector.parseDetailPageHtml(
                detailHtml, "https://www.gxrc.com/jobDetail/" + SAMPLE_GUID_HEX, null, null, "南宁市");
        assertEquals("后端研发工程师", detail.getJobName());
        assertEquals("8-12K", detail.getSalary());
        assertEquals("本科", detail.getDegree());
        assertEquals("3-5年", detail.getExperience());
        assertTrue(detail.getJobDescription().contains("Spring Boot"));
        assertTrue(detail.getIntroduce().contains("数字化服务"));
        assertEquals(List.of("周末双休", "五险一金", "年终奖金"), detail.getWelfareTags());
        assertEquals(List.of("Java"), detail.getJobLabels());
        assertEquals("计算机相关专业", detail.getMajorRequirements());
        assertEquals("SOCIAL", detail.getRecruitmentType());
        assertEquals("陈女士", detail.getHrName());
        assertEquals("南宁市青秀区民族大道136号", detail.getCompanyAddress());
        assertEquals("桂数科技有限公司", detail.getCompanyName());
        assertEquals("11111111222233334444555555555555", detail.getEnterpriseGuid());
        assertEquals("互联网/软件", detail.getIndustry());
        assertEquals("101-300人", detail.getCompanyScale());
        assertEquals("民营企业", detail.getCompanyNature());
        assertEquals(GeoLocationService.SOURCE_GXRC_BD09, detail.getGeoSource());
        assertTrue(GeoLocationService.isValidChinaCoord(detail.getLongitude(), detail.getLatitude()));

        // 在招核验严格判据（M2.5 / 关键不变量 #6）
        assertEquals(GxrcReadPage.AvailabilityVerdict.ACTIVE, GxrcReadPage.evaluateDetailAvailability(
                SAMPLE_GUID_HEX, "88801",
                "https://www.gxrc.com/jobDetail/" + SAMPLE_GUID_HEX, 200, "后端研发工程师", detailHtml));

        String expiredHtml = "<html><body><div class='tip'>很抱歉，该职位已过期或停止招聘</div></body></html>";
        assertEquals(GxrcReadPage.AvailabilityVerdict.CLOSED, GxrcReadPage.evaluateDetailAvailability(
                SAMPLE_GUID_HEX, "88801",
                "https://www.gxrc.com/NoPosition/88801", 200, "职位已过期", expiredHtml));

        // 裸 /NoPosition、数字 ID 冲突、正文偶现“已过期”、登录重定向、风控验证均不得标 CLOSED
        assertEquals(GxrcReadPage.AvailabilityVerdict.UNKNOWN, GxrcReadPage.evaluateDetailAvailability(
                SAMPLE_GUID_HEX, "88801",
                "https://www.gxrc.com/NoPosition", 200, "职位已过期", expiredHtml));
        assertEquals(GxrcReadPage.AvailabilityVerdict.UNKNOWN, GxrcReadPage.evaluateDetailAvailability(
                SAMPLE_GUID_HEX, "88801",
                "https://www.gxrc.com/NoPosition/99999", 200, "职位已过期", expiredHtml));
        assertEquals(GxrcReadPage.AvailabilityVerdict.NOT_LOGGED_IN, GxrcReadPage.evaluateDetailAvailability(
                SAMPLE_GUID_HEX, "88801",
                "https://my.gxrc.com/login?returnUrl=/", 200, "登录", "<form action='/login'></form>"));
        assertEquals(GxrcReadPage.AvailabilityVerdict.RISK_PAUSED, GxrcReadPage.evaluateDetailAvailability(
                SAMPLE_GUID_HEX, "88801",
                "https://www.gxrc.com/jobDetail/" + SAMPLE_GUID_HEX, 429, "安全验证", "请完成滑动验证"));

        // PlaywrightPlatformCommFetcher 详情键与 URL 校验
        assertTrue(PlaywrightPlatformCommFetcher.isMatchingPlatformDetailKey("gxrc", SAMPLE_UUID_DASHED, SAMPLE_JOB_KEY));
        assertEquals("https://www.gxrc.com/jobDetail/" + SAMPLE_GUID_HEX,
                PlaywrightPlatformCommFetcher.resolveSingleJobDetailUrl("gxrc", null, SAMPLE_UUID_DASHED));
    }

    @Test
    void multiTrackFairQuotaBudgetPersistenceAccountGuardAndControllerContract() {
        // 1. 多方向公平配额（3 有效广西方向、2 份扫描预算 -> 前 2 方向各 1 份，第 3 方向 0 份跳过；区外方向自动跳过）
        JobTrackService trackService = mock(JobTrackService.class);
        JobTrackEntity t1 = makeTrack(1L, "南宁后端", 1);
        JobTrackEntity t2 = makeTrack(2L, "桂林前端", 1);
        JobTrackEntity t3 = makeTrack(3L, "柳州运维", 1);
        JobTrackEntity tBeijing = makeTrack(4L, "北京测试", 1);
        when(trackService.listEnabledTracksForPlatform(ScoringModels.PLATFORM_GXRC))
                .thenReturn(List.of(t1, t2, t3, tBeijing));
        when(trackService.getProfileForTrack(1L)).thenReturn(ScoringModels.PreferenceProfileDto.builder().homeCity("南宁").build());
        when(trackService.getProfileForTrack(2L)).thenReturn(ScoringModels.PreferenceProfileDto.builder().homeCity("桂林").build());
        when(trackService.getProfileForTrack(3L)).thenReturn(ScoringModels.PreferenceProfileDto.builder().homeCity("柳州").build());
        when(trackService.getProfileForTrack(4L)).thenReturn(ScoringModels.PreferenceProfileDto.builder().homeCity("北京").build());

        GxrcCollector collector = new GxrcCollector();
        collector.setDependenciesForTesting(null, null, null, null, null, null, trackService, null);
        List<GxrcCollector.TrackExecutionPlan> plans = collector.buildExecutionPlans(
                GxrcConfigDto.builder().targetCities(List.of("2")).build(), null, 2, 1);
        assertEquals(2, plans.size());
        assertEquals(1L, plans.get(0).track().getId());
        assertEquals(2L, plans.get(1).track().getId());
        assertEquals(1, plans.get(0).scanBudget());
        assertEquals(1, plans.get(1).scanBudget());
        assertEquals(2, plans.stream().mapToInt(GxrcCollector.TrackExecutionPlan::scanBudget).sum());
        assertEquals(1, plans.stream().mapToInt(GxrcCollector.TrackExecutionPlan::detailBudget).sum());

        // 2. 轻量切号守卫 & 每日详情额度跨日滚动 + Controller GET/POST 契约
        GxrcConfigMapper cfgMapper = mock(GxrcConfigMapper.class);
        AtomicReference<GxrcConfigEntity> stored = new AtomicReference<>();
        when(cfgMapper.selectById(GxrcService.CONFIG_ROW_ID)).thenAnswer(inv -> stored.get());
        when(cfgMapper.insert(any(GxrcConfigEntity.class))).thenAnswer(inv -> {
            stored.set(inv.getArgument(0));
            return 1;
        });
        when(cfgMapper.updateById(any(GxrcConfigEntity.class))).thenAnswer(inv -> {
            stored.set(inv.getArgument(0));
            return 1;
        });
        when(cfgMapper.update(isNull(), any(UpdateWrapper.class))).thenAnswer(inv -> {
            // 同步更新内存副本的 dailyDetailUsed / dailyDetailDate / accountFingerprint
            GxrcConfigEntity cur = stored.get();
            if (cur == null) return 0;
            UpdateWrapper<?> uw = inv.getArgument(1);
            String set = uw.getSqlSet();
            Map<String, Object> params = uw.getParamNameValuePairs();
            if (set != null && set.contains("daily_detail_used")) {
                for (Object v : params.values()) {
                    if (v instanceof Integer iv && iv >= 0 && iv <= 300) cur.setDailyDetailUsed(iv);
                    if (v instanceof String sv && sv.matches("\\d{4}-\\d{2}-\\d{2}")) cur.setDailyDetailDate(sv);
                }
            }
            if (set != null && set.contains("account_fingerprint")) {
                for (Object v : params.values()) {
                    if (v instanceof String sv && sv.length() == 64) cur.setAccountFingerprint(sv);
                }
            }
            return 1;
        });

        GxrcService gxrcService = new GxrcService(null, cfgMapper, null);
        // 切号守卫
        assertEquals(GxrcService.AccountGuardStatus.INITIALIZED,
                gxrcService.verifyOrRecordAccountFingerprint("10001").status());
        assertEquals(GxrcService.AccountGuardStatus.MATCHED,
                gxrcService.verifyOrRecordAccountFingerprint("10001").status());
        assertEquals(GxrcService.AccountGuardStatus.MISMATCH,
                gxrcService.verifyOrRecordAccountFingerprint("20002").status());
        assertNotEquals("10001", stored.get().getAccountFingerprint());

        // 每日详情额度预占与跨日滚动
        stored.get().setDailyDetailBudget(2);
        LocalDate d1 = LocalDate.of(2026, 12, 19);
        assertTrue(gxrcService.reserveDetailAttempt(d1, 2));
        assertTrue(gxrcService.reserveDetailAttempt(d1, 2));
        assertFalse(gxrcService.reserveDetailAttempt(d1, 2));
        assertTrue(gxrcService.reserveDetailAttempt(d1.plusDays(1), 2));

        // Controller GET / POST 契约
        GxrcController controller = new GxrcController();
        ReflectionTestUtils.setField(controller, "gxrcService", gxrcService);
        var getResp = controller.getConfig();
        assertEquals(200, getResp.getStatusCode().value());
        Map<String, Object> getBody = getResp.getBody();
        assertNotNull(getBody);
        assertEquals(Boolean.TRUE, getBody.get("success"));
        assertNotNull(getBody.get("allGuangxiOption"));
        assertEquals(15, ((List<?>) getBody.get("cityOptions")).size());
        Map<?, ?> filterOpts = (Map<?, ?>) getBody.get("filterOptions");
        assertTrue(filterOpts.keySet().containsAll(List.of(
                "orderTypes", "workProperties", "paypackages", "degrees",
                "workAges", "firstDateOptions", "enterpriseProperties", "employeeNumbers", "welfares")));

        GxrcConfigDto toSave = GxrcConfigDto.builder()
                .targetCities(List.of("2"))
                .targetDistricts(List.of("230"))
                .salaryCodes(List.of("807,808"))
                .workProperty(-1)
                .orderType(2)
                .emergencyOnly(1)
                .onlyOnlineHr(1)
                .build();
        var postResp = controller.saveConfig(toSave);
        assertEquals(200, postResp.getStatusCode().value());
        GxrcConfigDto savedCfg = gxrcService.getConfig();
        assertEquals(List.of("2"), savedCfg.getTargetCities());
        assertEquals(List.of("230"), savedCfg.getTargetDistricts());
        assertEquals(List.of("807,808"), savedCfg.getSalaryCodes());
        assertEquals(-1, savedCfg.getWorkProperty());
        assertEquals(1, savedCfg.getEmergencyOnly());
        assertEquals(1, savedCfg.getOnlyOnlineHr());
    }

    @Test
    @SuppressWarnings("unchecked")
    void historicalDeliveryBackfillPreservesPrecisionWithoutTouchingUpdatedAtAndSchedulerAlertsRespectMonitorSwitch() {
        GxrcJobMapper jobMapper = mock(GxrcJobMapper.class);
        when(jobMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        GxrcService service = new GxrcService(jobMapper, null, null);

        // 1. 历史回填 DATE 精度（不写 updated_at，不补造零点时间）
        assertTrue(service.backfillHistoricalDelivery(10L, "2026-11-15", GxrcService.PRECISION_DATE));
        ArgumentCaptor<UpdateWrapper<GxrcJobEntity>> capDate = ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(jobMapper).update(isNull(), capDate.capture());
        String setSql = capDate.getValue().getSqlSet();
        assertNotNull(setSql);
        assertFalse(setSql.contains("updated_at"), "历史投递回填绝不能修改 updated_at: " + setSql);
        assertTrue(setSql.contains("delivered_at_precision"));
        assertTrue(capDate.getValue().getParamNameValuePairs().containsValue("2026-11-15"));
        assertTrue(capDate.getValue().getParamNameValuePairs().containsValue(GxrcService.PRECISION_DATE));

        // 2. 缺失时间回填：必须标 delivered_at_unknown=1 与 UNKNOWN 精度
        reset(jobMapper);
        when(jobMapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);
        assertTrue(service.backfillHistoricalDelivery(11L, null, GxrcService.PRECISION_UNKNOWN));
        ArgumentCaptor<UpdateWrapper<GxrcJobEntity>> capUnknown = ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(jobMapper).update(isNull(), capUnknown.capture());
        assertTrue(capUnknown.getValue().getParamNameValuePairs().containsValue(1));
        assertTrue(capUnknown.getValue().getParamNameValuePairs().containsValue(GxrcService.PRECISION_UNKNOWN));

        // 3. 调度器仅在开启监控的定时巡检中触发登录失效/安全验证告警，绝不为关闭监控的账号发告警
        GxrcService cfgSvc = mock(GxrcService.class);
        when(cfgSvc.getConfig()).thenReturn(GxrcConfigDto.builder().monitorEnabled(false).build());
        GxrcCollector collector = mock(GxrcCollector.class);
        when(collector.collectPages(any(), anyBoolean(), any(), any()))
                .thenReturn(() -> GxrcCollector.CollectionResult.builder()
                        .loginExpired(true)
                        .summaryMessage("登录已失效")
                        .build());
        var rhythm = mock(com.zeqi.application.notification.service.NotificationRhythmService.class);
        var scheduler = new com.zeqi.worker.gxrc.GxrcMonitorScheduler(cfgSvc, collector);
        scheduler.setDependenciesForTesting(null, null, null, null, rhythm);
        ReflectionTestUtils.invokeMethod(scheduler, "executeRun", null, "SCHEDULED", false);
        verifyNoInteractions(rhythm);

        // 开启监控后定时巡检遇登录失效则正常告警
        when(cfgSvc.getConfig()).thenReturn(GxrcConfigDto.builder().monitorEnabled(true).build());
        scheduler.onConfigUpdated(false);
        ReflectionTestUtils.invokeMethod(scheduler, "executeRun", null, "SCHEDULED", false);
        verify(rhythm, times(1)).onPlatformAlertAsync(
                eq(ScoringModels.PLATFORM_GXRC),
                eq(com.zeqi.application.notification.dto.NotificationModels.EVENT_LOGIN_EXPIRED),
                anyString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifierFixesMultiPageKeywordCapClosedDetailMixedCityCoordsConflictKeywordToggleAndWwwProbe() {
        // 1. 混合城市 + 他市区县：保留桂林(3)，仅移除被青秀区(230)细化的南宁(2)，并拆为两个独立非混合查询分片
        GxrcDictionaries.LocationResolution mixedCityDist = GxrcDictionaries.resolveSearchLocations(
                List.of("2", "3"), List.of("230"));
        assertEquals(List.of(3), mixedCityDist.workPlaceCodes());
        assertEquals(List.of("230"), mixedCityDist.businessDistinctCodes());
        List<GxrcDictionaries.LocationQuerySlice> slices = mixedCityDist.toQuerySlices();
        assertEquals(2, slices.size());
        assertTrue(slices.get(0).workPlaceCodes().isEmpty());
        assertEquals(List.of("230"), slices.get(0).businessDistinctCodes());
        assertEquals(List.of(3), slices.get(1).workPlaceCodes());
        assertTrue(slices.get(1).businessDistinctCodes().isEmpty());

        // 2. 坐标交叉校准：列表与详情相差 <= 50km 取详情；冲突 > 50km 降级返回 null
        // 南宁青秀区两处相近坐标（< 2km）
        GeoLocationService.GeoPoint agreed = ReflectionTestUtils.invokeMethod(
                GxrcCollector.class, "calibrateAndConvertCoords",
                108.3982, 22.8214, 108.4010, 22.8200, "南宁市");
        assertNotNull(agreed);
        // 南宁青秀区 vs 宾阳县/横州市外围（约 90km 冲突 > 50km）必须降级返回 null
        GeoLocationService.GeoPoint conflicted = ReflectionTestUtils.invokeMethod(
                GxrcCollector.class, "calibrateAndConvertCoords",
                108.3982, 22.8214, 109.2660, 22.6815, "南宁市");
        assertNull(conflicted, "列表与详情坐标冲突超过 50km 时必须降级为 null");

        // 3. enableKeywordSearch=false 且 enableExpectFeed=true 时绝不执行关键词搜索
        var pm = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        when(pm.ensureLoggedInOrWake(ScoringModels.PLATFORM_GXRC)).thenReturn(true);
        GxrcService disabledKwSvc = mock(GxrcService.class);
        when(disabledKwSvc.getConfig()).thenReturn(GxrcConfigDto.builder()
                .enableKeywordSearch(false)
                .enableExpectFeed(true)
                .targetCities(List.of("2"))
                .keywords(List.of("会计"))
                .build());
        GxrcCollector disabledKwCollector = new GxrcCollector();
        disabledKwCollector.setDependenciesForTesting(pm, disabledKwSvc, null, null, null, null, null, null);
        assertTrue(disabledKwCollector.buildExecutionPlans(disabledKwSvc.getConfig(), null, 60, 30).isEmpty());
        GxrcCollector.CollectionResult skippedRes = disabledKwCollector.executeCollection(null, false, () -> false, null);
        assertEquals(0, skippedRes.getScannedCount());
        verify(pm, never()).callWithScanTab(anyString(), any(), any());

        // 4. 多页 maxJobsPerKeyword 上限 + CLOSED 详情不入库新岗且关闭已有岗 + 后台子标签页打开
        var browser = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        var searchPage = mock(com.microsoft.playwright.Page.class);
        var detailBgPage = mock(com.microsoft.playwright.Page.class);
        var gxrcSvc = mock(GxrcService.class);
        var rhythm = mock(com.zeqi.application.notification.service.NotificationRhythmService.class);

        when(browser.ensureLoggedInOrWake(ScoringModels.PLATFORM_GXRC)).thenReturn(true);
        when(browser.callWithScanTab(eq(ScoringModels.PLATFORM_GXRC), any(), any())).thenAnswer(inv -> {
            java.util.function.Function<com.microsoft.playwright.Page, GxrcCollector.CollectionResult> fn = inv.getArgument(1);
            return fn.apply(searchPage);
        });
        when(browser.openBackgroundReadOnlySubTab(eq(ScoringModels.PLATFORM_GXRC), anyString())).thenReturn(detailBgPage);
        when(searchPage.url()).thenReturn("https://s.gxrc.com/");
        when(detailBgPage.url()).thenReturn("https://www.gxrc.com/");
        when(detailBgPage.isClosed()).thenReturn(false);

        when(gxrcSvc.countTotalJobs()).thenReturn(1L); // 非首轮基线
        when(gxrcSvc.verifyOrRecordAccountFingerprint("10001")).thenReturn(
                new GxrcService.AccountGuardResult(GxrcService.AccountGuardStatus.MATCHED, "fp1", "ok"));
        when(gxrcSvc.reserveDetailAttempt(anyInt())).thenReturn(true);

        String guidClosedNew = "11111111111111111111111111111111";
        String guidActiveP1 = "22222222222222222222222222222222";
        String guidClosedExisting = "44444444444444444444444444444444";
        String guidActiveP2 = "33333333333333333333333333333333";

        GxrcJobEntity existingClosedRow = new GxrcJobEntity();
        existingClosedRow.setId(88L);
        existingClosedRow.setJobKey("gxrc:" + guidClosedExisting);
        existingClosedRow.setExternalJobId(guidClosedExisting);
        existingClosedRow.setNumericPositionId("104");
        existingClosedRow.setJdComplete(0);
        when(gxrcSvc.findByJobKey("gxrc:" + guidClosedExisting)).thenReturn(existingClosedRow);

        // 身份探针 + 第 1 页（3 条：1 条新 CLOSED + 1 条已有 CLOSED + 1 条活跃，hasNextPages=true）+ 第 2 页（不应越过 maxJobsPerKeyword=3）
        when(gxrcSvc.getConfig()).thenReturn(GxrcConfigDto.builder()
                .enableKeywordSearch(true)
                .targetCities(List.of("2"))
                .keywords(List.of("会计"))
                .maxJobsPerKeyword(3)
                .monitorMaxScan(10)
                .detailBudgetPerRun(5)
                .dailyDetailBudget(10)
                .build());
        String identityResp = "{\"code\":1,\"data\":{\"jobSeekerID\":10001}}";
        String page1Resp = """
                {"code":1,"data":{"pageIndex":1,"totalPages":2,"hasNextPages":true,"items":[
                  {"recordType":0,"positionID":101,"positionGuid":"11111111111111111111111111111111","positionName":"已停招新岗","enterpriseName":"甲公司","workPlace":"青秀区"},
                  {"recordType":0,"positionID":104,"positionGuid":"44444444444444444444444444444444","positionName":"已停招老岗","enterpriseName":"丁公司","workPlace":"青秀区"},
                  {"recordType":0,"positionID":102,"positionGuid":"22222222222222222222222222222222","positionName":"在招岗一","enterpriseName":"乙公司","workPlace":"青秀区"}
                ]}}
                """;
        String page2Resp = """
                {"code":1,"data":{"pageIndex":2,"totalPages":2,"hasNextPages":false,"items":[
                  {"recordType":0,"positionID":103,"positionGuid":"33333333333333333333333333333333","positionName":"第二页越限岗","enterpriseName":"丙公司","workPlace":"青秀区"}
                ]}}
                """;
        when(searchPage.evaluate(anyString(), any())).thenAnswer(inv -> {
            Object arg = inv.getArgument(1);
            if (arg instanceof String u && u.contains("/api/User/Identity")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", u, "body", identityResp);
            }
            if (arg instanceof List<?> list && list.size() == 2) {
                String reqJson = String.valueOf(list.get(1));
                String body = reqJson.contains("\"page\":2") ? page2Resp : page1Resp;
                return Map.of("ok", true, "statusCode", 200, "finalUrl", GxrcCollector.SEARCH_API_URL, "body", body);
            }
            return Map.of("ok", false, "statusCode", 0, "finalUrl", "", "body", "");
        });

        // 详情页：第一条与第二条均落到 /NoPosition/<id>（CLOSED），第三条为在招
        when(detailBgPage.evaluate(anyString(), any())).thenAnswer(inv -> {
            Object rawArg = inv.getArgument(1);
            String url = String.valueOf(rawArg);
            if (url.contains(guidClosedNew)) {
                return Map.of("ok", true, "statusCode", 200,
                        "finalUrl", "https://www.gxrc.com/NoPosition/101",
                        "body", "<html><body>该职位已过期，停止招聘</body></html>");
            }
            if (url.contains(guidClosedExisting)) {
                return Map.of("ok", true, "statusCode", 200,
                        "finalUrl", "https://www.gxrc.com/NoPosition/104",
                        "body", "<html><body>该职位已过期，停止招聘</body></html>");
            }
            return Map.of("ok", true, "statusCode", 200,
                    "finalUrl", "https://www.gxrc.com/jobDetail/" + guidActiveP1,
                    "body", "<html><body><div class='pos-wrap'><h1>在招岗一</h1></div><pre id='examineSensitiveWordsContent'>完整JD正文内容</pre></body></html>");
        });

        when(gxrcSvc.upsertJob(any(), anyBoolean(), anyBoolean(), anyList(), anyString())).thenAnswer(inv -> {
            GxrcJobEntity ent = inv.getArgument(0);
            ent.setId(77L);
            return new GxrcService.UpsertOutcome(ent, true);
        });

        GxrcCollector capCollector = new GxrcCollector();
        capCollector.setDependenciesForTesting(browser, gxrcSvc, null, null, null, null, null, rhythm);
        GxrcCollector.CollectionResult runRes = capCollector.executeCollection(null, false, () -> false, null);

        // 严格卡在 maxJobsPerKeyword=3（不翻第 2 页），CLOSED 新岗不入库，CLOSED 老岗静默关停不调 upsertJob
        verify(browser, times(1)).openBackgroundReadOnlySubTab(eq(ScoringModels.PLATFORM_GXRC), anyString());
        verify(detailBgPage, times(3)).evaluate(anyString(), any());
        assertEquals(3, runRes.getScannedCount());
        assertEquals(1, runRes.getNewJobCount());
        assertEquals(1, runRes.getDetailFetchedCount());
        verify(gxrcSvc, times(1)).markJobClosedWithoutTouchingUpdatedAt(88L);
        verify(gxrcSvc, times(1)).upsertJob(argThat(e -> ("gxrc:" + guidActiveP1).equals(e.getJobKey())), eq(true), eq(false), anyList(), eq("会计"));
        verify(gxrcSvc, never()).upsertJob(argThat(e -> ("gxrc:" + guidClosedNew).equals(e.getJobKey())), anyBoolean(), anyBoolean(), anyList(), anyString());
        verify(gxrcSvc, never()).upsertJob(argThat(e -> ("gxrc:" + guidClosedExisting).equals(e.getJobKey())), anyBoolean(), anyBoolean(), anyList(), anyString());
        verify(gxrcSvc, never()).upsertJob(argThat(e -> ("gxrc:" + guidActiveP2).equals(e.getJobKey())), anyBoolean(), anyBoolean(), anyList(), anyString());

        // 5. Auth Cookie 严格收窄（排除匿名 ASP.NET_SessionId）& www.gxrc.com /UserService/LoginInfo 探针 & Controller /login/check
        var manager = new com.zeqi.worker.manager.PlaywrightManager();
        com.microsoft.playwright.options.Cookie anonSession = new com.microsoft.playwright.options.Cookie("ASP.NET_SessionId", "abc").setDomain(".gxrc.com");
        com.microsoft.playwright.options.Cookie authJs = new com.microsoft.playwright.options.Cookie("js", "val").setDomain(".gxrc.com");
        assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(manager, "isAuthCookie", "gxrc", anonSession));
        assertEquals(Boolean.TRUE, ReflectionTestUtils.invokeMethod(manager, "isAuthCookie", "gxrc", authJs));

        var wwwPage = mock(com.microsoft.playwright.Page.class);
        when(wwwPage.url()).thenReturn("https://www.gxrc.com/jobDetail/" + guidActiveP1);
        when(wwwPage.evaluate(anyString(), any())).thenReturn(
                Map.of("ok", true, "statusCode", 200, "finalUrl", "https://www.gxrc.com/UserService/LoginInfo", "body", "{\"IsLogin\":true}"));
        Object wwwSignedIn = ReflectionTestUtils.invokeMethod(manager, "observeGxrcLogin", wwwPage);
        assertEquals("SIGNED_IN", String.valueOf(wwwSignedIn));

        when(wwwPage.evaluate(anyString(), any())).thenReturn(
                Map.of("ok", true, "statusCode", 200, "finalUrl", "https://www.gxrc.com/UserService/LoginInfo", "body", "{\"IsLogin\":false}"));
        Object wwwSignedOut = ReflectionTestUtils.invokeMethod(manager, "observeGxrcLogin", wwwPage);
        assertEquals("SIGNED_OUT", String.valueOf(wwwSignedOut));

        var unprobedSubdomain = mock(com.microsoft.playwright.Page.class);
        when(unprobedSubdomain.url()).thenReturn("https://im.gxrc.com/chat");
        Object unprobedState = ReflectionTestUtils.invokeMethod(manager, "observeGxrcLogin", unprobedSubdomain);
        assertEquals("UNKNOWN", String.valueOf(unprobedState));

        GxrcController ctrl = new GxrcController();
        ReflectionTestUtils.setField(ctrl, "playwrightManager", browser);
        when(browser.refreshGxrcLoginStatus()).thenReturn(true);
        var checkResp = ctrl.refreshLoginStatus();
        assertEquals(200, checkResp.getStatusCode().value());
        assertEquals(Boolean.TRUE, checkResp.getBody().get("isLoggedIn"));
        verify(browser, times(1)).refreshGxrcLoginStatus();
    }

    @Test
    void m3ExpectationsRecommendFeedFavoritesAndResumeProviderStrictContracts() {
        // 1. M3.1 求职意向解析（最多 3 条、启用标志过滤、数组城市/行业、稳定键含账号/简历/职业/城市）
        String careerJson = """
                {
                  "code": 1,
                  "data": {
                    "expectCareer1": 1001, "expectCareer1Name": "Java开发", "expectCareer1Flag": 1,
                    "expectCareer2": 1002, "expectCareer2Name": "数据分析", "expectCareer2Flag": 0,
                    "expectCareer3": 1003, "expectCareer3Name": "项目经理", "expectCareer3Flag": true,
                    "expectWorkPlaceIds": ["2", "3"],
                    "expectWorkPlaceName": ["南宁市", "桂林市"],
                    "expectIndustry1Names": ["互联网", "软件服务"],
                    "expectSalary": "8K-12K",
                    "workingState": "离职-随时到岗"
                  }
                }
                """;
        String affirmJson = "{\"code\":1,\"data\":{\"isExpectCareer\":true,\"jobIntensionType\":1}}";
        var parsedExp = com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.parseCareerExpectations(
                careerJson, affirmJson, "acctfp01", "8899");
        assertTrue(parsedExp.validPayload());
        assertTrue(parsedExp.complete());
        assertEquals(2, parsedExp.expectations().size(), "未启用的 career2 必须被跳过");
        assertEquals("Java开发", parsedExp.expectations().get(0).positionName());
        assertEquals("1001", parsedExp.expectations().get(0).positionCode());
        assertEquals("南宁市、桂林市", parsedExp.expectations().get(0).cityName());
        assertEquals("gxrc:acctfp01:8899:1001:南宁市、桂林市".replace("、", ","), parsedExp.expectations().get(0).expectId());
        assertEquals(8, parsedExp.expectations().get(0).salaryMinK());
        assertEquals(12, parsedExp.expectations().get(0).salaryMaxK());

        // 2. M3.1 RecommendByCaree 请求体（小写 pagesize + districtId:"0"）与直接 data 数组解析（短页 != 末页）
        String recReq = GxrcCollector.buildRecommendPayload(1001, 2, 12, List.of());
        JSONObject recObj = new JSONObject(recReq);
        assertEquals("0", recObj.getString("districtId"));
        assertEquals(1001, recObj.getInt("positionCareeID"));
        assertEquals(2, recObj.getInt("page"));
        assertEquals(12, recObj.getInt("pagesize"));
        assertFalse(recObj.has("pageSize"), "RecommendByCaree 必须用小写 pagesize");

        String recResp = """
                {"code":1,"data":[
                  {
                    "positionGuid":"A1B2C3D4-E5F6-4789-ABCD-0123456789AB",
                    "positionID":555,
                    "positionName":"高级Java开发",
                    "enterpriseName":"广西数科",
                    "workPlace":"南宁·青秀区",
                    "monthPayPackageFrom":9000,
                    "monthPayPackageTo":14000,
                    "distance":"3.2km",
                    "recommendType":"高匹配",
                    "describe":"负责政务平台研发",
                    "isDeliver":true,
                    "deliverText":"已申请",
                    "chatStatus":1,
                    "online":false
                  }
                ]}
                """;
        GxrcCollector.RecommendPageResult recPage = GxrcCollector.parseRecommendResponse(recResp);
        assertTrue(recPage.validResponse());
        assertEquals(1, recPage.items().size());
        GxrcCollector.GxrcCardDraft recCard = recPage.items().get(0);
        assertEquals("gxrc:a1b2c3d4e5f64789abcd0123456789ab", recCard.getJobKey());
        assertEquals("9-14K", recCard.getSalary());
        assertNull(recCard.getHrActiveStatus(), "online=false 且 chatStatus=1 绝不能写入 hrActiveStatus");
        assertTrue(recCard.getJobLabels().contains("支持直聊"));
        assertTrue(recCard.getJobLabels().contains("官网已申请"));

        // 3. M3.2 收藏夹分页响应解析：兼容 enterPriseGuid 拼写、保留 addTime、positionState=1/2 绝不判闭或判活
        String favJson = """
                {
                  "code": 1,
                  "data": {
                    "pageIndex": 1, "totalPages": 1, "totalCount": 2, "hasNextPages": false,
                    "items": [
                      {
                        "collectionId": 9001,
                        "positionGuid": "11111111-2222-3333-4444-555555555555",
                        "positionName": "成本会计",
                        "enterPriseGuid": "aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeeee",
                        "enterpriseName": "柳州机械",
                        "addTime": "2026-12-10 09:30:00",
                        "positionState": 2,
                        "payPackage": "6-8K",
                        "workDistrict": "城中区",
                        "positionKeywords": ["双休", "五险一金"]
                      },
                      {
                        "collectionId": 9002,
                        "positionGuid": "66666666777788889999000011112222",
                        "positionName": "税务专员",
                        "enterPriseGuid": "12341234123412341234123412341234",
                        "enterpriseName": "桂林商贸",
                        "addTime": "2026-12-11 11:20:00",
                        "positionState": 1,
                        "payPackage": "5-7K",
                        "workDistrict": "秀峰区"
                      }
                    ]
                  }
                }
                """;
        var parsedFav = com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.parseFavoritesPageJson(favJson);
        assertTrue(parsedFav.valid());
        assertEquals(2, parsedFav.items().size());
        assertEquals("gxrc:11111111222233334444555555555555", parsedFav.items().get(0).externalJobKey());
        assertEquals("aaaaaaaabbbbccccddddeeeeeeeeeeee", parsedFav.items().get(0).encryptUserId());
        assertEquals("2026-12-10 09:30:00", parsedFav.items().get(0).favoritedAt());
        assertFalse(parsedFav.items().get(0).platformClosed(), "positionState=2 绝不能直接标 platformClosed");
        assertFalse(parsedFav.items().get(0).platformActiveConfirmed(), "positionState=2 绝不能直接标 platformActiveConfirmed");
        assertFalse(parsedFav.items().get(1).platformClosed());
        assertFalse(parsedFav.items().get(1).platformActiveConfirmed());

        // 4. M3.3 在线简历选主与冲突保护 + 嵌套 education[].practiceList 提取 + PII 剔除脱敏
        String conflictListJson = """
                {"code":1,"data":{"resumeList":[
                  {"resumeId":101,"resumeName":"简历A","isDefault":true},
                  {"resumeId":102,"resumeName":"简历B","isDefault":true}
                ]}}
                """;
        var conflictSel = com.zeqi.worker.gxrc.GxrcPlatformResumeProvider.selectTargetResume(conflictListJson, null);
        assertNotNull(conflictSel.conflictMessage(), "多份冲突默认简历且无法确定唯一默认时必须报错停止");

        var multiple = com.zeqi.worker.gxrc.GxrcPlatformResumeProvider.selectTargetResume(conflictListJson, "102");
        assertNull(multiple.resumeId());
        assertNotNull(multiple.conflictMessage(), "账号接口不能掩盖多份默认简历的冲突");

        String resumeInfoJson = """
                {
                  "code": 1,
                  "data": {
                    "baseInfo": {
                      "name": "张三丰",
                      "mobile": "13800138000",
                      "email": "test@example.com",
                      "degreeName": "本科",
                      "workAgeName": "3年",
                      "livePlaceName": "南宁市"
                    },
                    "career": {
                      "expectCareer1Name": "后端开发",
                      "expectWorkPlaceName": ["南宁市"],
                      "expectSalaryName": "10K-15K"
                    },
                    "work": [
                      {
                        "enterpriseName": "南宁云创科技",
                        "positionName": "Java开发工程师",
                        "beginDate": "2023-07",
                        "endDate": "2026-11",
                        "workDescription": "负责微服务订单与支付对账模块开发，联系手机 13912345678 优化接口吞吐量 40%。"
                      }
                    ],
                    "education": [
                      {
                        "schoolName": "广西大学",
                        "majorName": "计算机科学与技术",
                        "degreeName": "本科",
                        "beginDate": "2019-09",
                        "endDate": "2023-06",
                        "practiceList": [
                          {
                            "practiceName": "校园信息中心开发组",
                            "beginDate": "2021-09",
                            "endDate": "2022-06",
                            "practiceDescription": "主导校内选课辅助工具设计与维护"
                          }
                        ]
                      }
                    ],
                    "technology": [{"technologyName": "Java / Spring Boot", "proficiencyName": "精通"}],
                    "description": {"selfEvaluation": "注重工程质量与系统稳定性，擅长跨团队协作交付。"}
                  }
                }
                """;
        String md = com.zeqi.worker.gxrc.GxrcPlatformResumeProvider.buildSanitizedMarkdownFromResumeInfoJson(resumeInfoJson, "我的标准简历");
        assertNotNull(md);
        assertTrue(md.contains("校园信息中心开发组"), "必须提取嵌套在 education[].practiceList 中的在校实践");
        assertTrue(md.contains("Java / Spring Boot"));
        assertFalse(md.contains("张三丰"), "严禁拼入 baseInfo 真实姓名");
        assertFalse(md.contains("13800138000"), "严禁拼入 baseInfo 手机号");
        assertFalse(md.contains("test@example.com"), "严禁拼入 baseInfo 邮箱");
        assertFalse(md.contains("13912345678"), "正文内嵌手机号必须经 ResumeSanitizer 脱敏");

        // UserResumeService.detectPlatformSyncSource 识别 gxrc
        var resumeEntity = new com.zeqi.application.scoring.entity.UserResumeEntity();
        resumeEntity.setPlatformSyncSource("gxrc");
        assertEquals("gxrc", com.zeqi.application.scoring.service.UserResumeService.detectPlatformSyncSource(resumeEntity));
    }

    @Test
    @SuppressWarnings("unchecked")
    void m3CommE01ZeroChatRequestsDeliveryStatusPrecisionExploreGuardAndAutoSync() {
        // 1. E01 严格守护：fetchGxrcComm 默认绝不发起 latestsessions / dialogueposition 请求（0 次直聊请求）
        var pm = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        var gxrcSvc = mock(GxrcService.class);
        when(gxrcSvc.verifyOrRecordAccountFingerprint("10001")).thenReturn(
                new GxrcService.AccountGuardResult(GxrcService.AccountGuardStatus.MATCHED, "abcdef1234567890", "ok"));
        var commFetcher = new PlaywrightPlatformCommFetcher(pm);
        commFetcher.setGxrcServiceForTesting(gxrcSvc);
        assertFalse(commFetcher.isGxrcChatSummaryVerifiedE01(), "E01 开关默认必须为 false");

        var myPage = mock(com.microsoft.playwright.Page.class);
        when(myPage.url()).thenReturn("https://my.gxrc.com/");
        List<String> requestedUrls = new ArrayList<>();
        String deliveryJson = """
                {
                  "code": 1,
                  "data": {
                    "pageIndex": 1, "totalPages": 1, "hasNextPages": false,
                    "items": [
                      {
                        "deliveryID": 7001, "positionID": 0, "enterprisePositionID": 8801,
                        "positionGuid": "11111111-1111-1111-1111-111111111111",
                        "enterpriseGuid": "22222222-2222-2222-2222-222222222222",
                        "positionName": "成本会计", "enterpriseName": "邕城制造", "paypackage": "7-9K",
                        "statusType": 0, "status": "待企业查看", "enterpriseViewFlag": false,
                        "deliverTime": "2026-12-10", "statusTime": "2026-12-10 10:30", "isActive": false
                      },
                      {
                        "deliveryID": 7002, "positionID": 0, "enterprisePositionID": 8802,
                        "positionGuid": "33333333333333333333333333333333",
                        "positionName": "财务主管", "enterpriseName": "绿城集团", "paypackage": "10-14K",
                        "statusType": 5, "status": "不合适", "enterpriseViewFlag": true,
                        "deliverTime": "", "statusTime": "2026-12-11 16:00", "isActive": true
                      },
                      {
                        "deliveryID": 7003, "positionID": 0, "enterprisePositionID": 8803,
                        "positionGuid": "44444444444444444444444444444444",
                        "positionName": "未知状态岗", "enterpriseName": "北部湾数科", "paypackage": "8-12K",
                        "statusType": 2, "status": "流程处理中", "enterpriseViewFlag": false,
                        "deliverTime": "2026-12-12", "statusTime": "2026-12-12 09:00"
                      }
                    ]
                  }
                }
                """;
        String visitJson = """
                {"code":1,"data":{"items":[
                  {"enterpriseGuid":"55555555555555555555555555555555","enterpriseName":"桂林文旅","lastViewTime":"2026-12-12 11:00","viewCount":2}
                ]}}
                """;
        when(myPage.evaluate(anyString(), any())).thenAnswer(inv -> {
            Object rawArg = inv.getArgument(1);
            String url = String.valueOf(rawArg);
            requestedUrls.add(url);
            if (url.contains("/api/my/info")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", url, "body", "{\"code\":1,\"data\":{\"jobSeekerID\":10001}}");
            }
            if (url.contains("/api/my/delivery")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", url, "body", deliveryJson);
            }
            if (url.contains("/api/my/enterprisevisit")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", url, "body", visitJson);
            }
            return Map.of("ok", false, "statusCode", 404, "finalUrl", url, "body", "");
        });

        var batch = ReflectionTestUtils.invokeMethod(commFetcher, "fetchGxrcComm", myPage);
        assertNotNull(batch);
        var typedBatch = (com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommBatch) batch;
        assertEquals(com.zeqi.application.scoring.service.PlatformCommFetcher.STATUS_SUCCESS, typedBatch.status());
        assertTrue(requestedUrls.stream().noneMatch(u -> u.contains("latestsessions") || u.contains("dialogueposition") || u.contains("/chat/api/im/")),
                "E01 未验证前，直聊请求次数必须严格为 0: " + requestedUrls);
        assertEquals(4, typedBatch.items().size());

        // 校验 statusType=0/5 与未验证的 statusType=2 绝不反推为面试邀请、缺失 deliverTime 不伪造 statusTime
        var item0 = typedBatch.items().stream().filter(i -> "gxrc:11111111111111111111111111111111".equals(i.externalJobKey())).findFirst().orElseThrow();
        assertEquals(com.zeqi.application.scoring.service.PlatformCommSyncService.COMM_APPLIED, item0.commStatus());
        assertEquals("投递日期 2026-12-10", item0.lastActivityLabel());

        var item5 = typedBatch.items().stream().filter(i -> "gxrc:33333333333333333333333333333333".equals(i.externalJobKey())).findFirst().orElseThrow();
        assertEquals(com.zeqi.application.scoring.service.PlatformCommSyncService.COMM_REJECTED, item5.commStatus());
        assertEquals("投递日期未知", item5.lastActivityLabel(), "缺失 deliverTime 绝不能用 statusTime 冒充");

        var itemUnknown2 = typedBatch.items().stream().filter(i -> "gxrc:44444444444444444444444444444444".equals(i.externalJobKey())).findFirst().orElseThrow();
        assertNotEquals(com.zeqi.application.scoring.service.PlatformCommSyncService.COMM_INTERVIEW_INVITED, itemUnknown2.commStatus(),
                "E02 未取真实样本前绝不可按 statusType=2 反推邀面试");

        var visitItem = typedBatch.items().stream().filter(i -> "GXRC_VISIT".equals(i.rawSource())).findFirst().orElseThrow();
        assertNull(visitItem.externalJobKey(), "企业访问无 positionGuid，严禁绑定到具体岗位");
        assertFalse(visitItem.lastMessageFromHr());
        assertEquals(0, visitItem.unreadCount());

        // 2. 直聊摘要纯函数测试（仅单元测试验证：externalThreadKey 隔离、【邀投递】!= 已投/面试、E09 同企岗位不匹配只留候选）
        String chatJson = """
                {"code":1,"data":[
                  {"accID":"ent_99","name":"邕城科技","curPositionName":"产品经理","sessionTagString":"【邀投递】","lastContent":"你好，手机13900001111 邀请投递","time":"2026-12-12 14:00","updatetime":1765519200000},
                  {"accID":"ent_88","name":"桂林信息","curPositionName":"运维工程师","sessionTagString":"","lastContent":"看下简历","time":"2026-12-12 15:00","updatetime":1765522800000}
                ]}
                """;
        var dialogueMap = Map.of(
                "ent_99", new PlaywrightPlatformCommFetcher.GxrcDialoguePositionRef("99", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", "Java开发", "邕城科技"),
                "ent_88", new PlaywrightPlatformCommFetcher.GxrcDialoguePositionRef("88", "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", "运维工程师", "桂林信息")
        );
        var chatItems = PlaywrightPlatformCommFetcher.parseGxrcLatestSessionsJson(chatJson, "acct01", dialogueMap);
        assertEquals(2, chatItems.size());
        // ent_99 岗位已换（Java开发 != 产品经理）-> 必须降级为候选（externalJobKey=null），且 【邀投递】 标 GXRC_CHAT_INVITE
        assertEquals("GXRC_CHAT_INVITE", chatItems.get(0).rawSource());
        assertNull(chatItems.get(0).externalJobKey(), "E09 同企岗位名称不一致时严禁挂接 externalJobKey");
        assertFalse(chatItems.get(0).lastMessageFromHr());
        assertFalse(chatItems.get(0).lastMessagePreview().contains("13900001111"), "直聊摘要必须本地脱敏");
        // ent_88 企业与当前岗位完全匹配 -> 绑定规范 GUID
        assertEquals("gxrc:bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb", chatItems.get(1).externalJobKey());

        // 3. M3.5 ExploreSearch 广西地区守卫：区外城市直接跳过不发 POST，广西城市正常返回规范化卡片
        var searchClient = new com.zeqi.worker.search.PlaywrightTargetedSearchClient();
        searchClient.setPlaywrightManagerForTesting(pm);
        var sPage = mock(com.microsoft.playwright.Page.class);
        var skippedRes = ReflectionTestUtils.invokeMethod(searchClient, "searchGxrcFirstPage", sPage, "会计", "北京", 10, System.currentTimeMillis());
        var typedSkip = (com.zeqi.application.scoring.service.TargetedPlatformSearchClient.LivePlatformSearchResult) skippedRes;
        assertEquals(com.zeqi.application.scoring.dto.ExploreSearchModels.STATUS_SKIPPED, typedSkip.status());
        verifyNoInteractions(sPage);

        // 4. M3.6 PlatformCommSyncService.ALL_PLATFORMS 包含 gxrc
        assertTrue(com.zeqi.application.scoring.service.PlatformCommSyncService.ALL_PLATFORMS.contains(ScoringModels.PLATFORM_GXRC));
    }

    @Test
    void m4OfflineGuardrailsStrictReceiptEvaluationDualEncodingAndSingleFlightLock() throws Exception {
        // 0. 确认 M4 入口在产品内严格保持关闭
        GxrcPlatformJobAdapter adapter = new GxrcPlatformJobAdapter(null, null);
        assertEquals(PlatformCapabilities.DELIVERY_EXTERNAL_LINK_ONLY, adapter.capabilities().getDeliveryMode());
        assertFalse(adapter.capabilities().isSupportsSingleDeliver());
        assertFalse(adapter.capabilities().isSupportsAutoDeliver());

        String guidHex = "a1b2c3d4e5f64789abcd0123456789ab";
        String entHex = "11112222333344445555666677778888";
        String resHex = "99998888777766665555444433332222";

        // 1. 双编码请求契约校验（严禁混用、严禁拼错 PostionGuid、未勾选禁止发 isUseDefaultResume）
        var validSelectionReq = new com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.SubmitRequestSpec(
                "POST", "https://www.gxrc.com/home/jobDeliver",
                "application/x-www-form-urlencoded; charset=UTF-8",
                Map.of("X-Requested-With", "XMLHttpRequest"),
                Map.of("PostionGuid", guidHex, "resumeDeliveryType", "0", "ResumeID", "10086", "X-Requested-With", "XMLHttpRequest"),
                false
        );
        assertTrue(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.validateSubmitRequest(
                validSelectionReq, com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.SubmitBranch.RESUME_SELECTION_FORM_URLENCODED, guidHex, "10086").valid());

        // 未勾选长期默认却发送 isUseDefaultResume -> 拒绝
        var leakedCheckboxReq = new com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.SubmitRequestSpec(
                "POST", "https://www.gxrc.com/home/jobDeliver",
                "application/x-www-form-urlencoded; charset=UTF-8",
                Map.of("X-Requested-With", "XMLHttpRequest"),
                Map.of("PostionGuid", guidHex, "resumeDeliveryType", "0", "ResumeID", "10086",
                        "X-Requested-With", "XMLHttpRequest", "isUseDefaultResume", "true"),
                false
        );
        assertFalse(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.validateSubmitRequest(
                leakedCheckboxReq, com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.SubmitBranch.RESUME_SELECTION_FORM_URLENCODED, guidHex, "10086").valid());

        // 选简历分支误用 multipart -> 拒绝；默认直投分支使用 multipart -> 通过
        var multipartReq = new com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.SubmitRequestSpec(
                "POST", "https://www.gxrc.com/home/jobDeliver",
                "multipart/form-data; boundary=----WebKitFormBoundary",
                Map.of(),
                Map.of("PostionGuid", guidHex, "resumeDeliveryType", "0", "ResumeID", "10086"),
                false
        );
        assertFalse(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.validateSubmitRequest(
                multipartReq, com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.SubmitBranch.RESUME_SELECTION_FORM_URLENCODED, guidHex, "10086").valid());
        assertTrue(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.validateSubmitRequest(
                multipartReq, com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.SubmitBranch.DEFAULT_RESUME_MULTIPART, guidHex, "10086").valid());

        // 2. 严格布尔 IsOK 判别矩阵（对应调研 3.4.3 的 5 种离线响应）
        assertEquals(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.StrictBool.TRUE,
                com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.parseStrictIsOkResponse(200, "application/json", "{\"IsOK\":true}", false));
        assertEquals(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.StrictBool.FALSE,
                com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.parseStrictIsOkResponse(200, "application/json", "{\"IsOK\":false,\"Msg\":\"重复投递\"}", false));
        assertEquals(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.StrictBool.UNKNOWN,
                com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.parseStrictIsOkResponse(200, "application/json", "{\"IsOK\":\"false\"}", false));
        assertEquals(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.StrictBool.UNKNOWN,
                com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.parseStrictIsOkResponse(200, "application/json", "{}", false));
        assertEquals(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.StrictBool.UNKNOWN,
                com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.parseStrictIsOkResponse(200, "text/html", "<html><form action='/login'></form></html>", false));
        assertEquals(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.StrictBool.UNKNOWN,
                com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.parseStrictIsOkResponse(200, "application/json", "{\"IsOK\":true}", true));

        // 3. 交叉核验：iframe 销毁丢正文 + 新记录 isActive=false + HasDelivered 翻转 + 结果页 GUID 匹配 -> CONFIRMED_NEW_DELIVERY
        LocalDate opDay = LocalDate.of(2026, 12, 19);
        var sameDayOldRec = new com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.DeliveryHistoryRecord(
                "5001", guidHex, entHex, "10086", resHex, "2026-12-19", false);
        var newRecWithInactiveFlag = new com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.DeliveryHistoryRecord(
                "5002", guidHex, entHex, "10086", resHex, "2026-12-19", false);

        var confirmed = com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.evaluateReceipt(
                new com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.PostSubmitEvidence(
                        200, "application/json", "", true, false,
                        "https://www.gxrc.com/home/JobDeliveryResult?positionId=" + SAMPLE_UUID_DASHED, true,
                        false, true, "fpA", "fpA", guidHex, entHex, "10086", resHex,
                        opDay, Set.of("5001"), List.of(sameDayOldRec, newRecWithInactiveFlag)));
        assertEquals(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.ReceiptVerdict.CONFIRMED_NEW_DELIVERY, confirmed.verdict());
        assertTrue(confirmed.allowIncrementCount());
        assertFalse(confirmed.allowAutoRetry());
        assertEquals("5002", confirmed.matchedNewDeliveryId());

        // 同日历史旧记录（已在 baselineDeliveryIds 中）绝不能冒充本次新增，即便结果页跳转 + HasDelivered=true
        var sameDayConfusion = com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.evaluateReceipt(
                new com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.PostSubmitEvidence(
                        200, "application/json", "{\"IsOK\":\"false\"}", false, false,
                        "https://www.gxrc.com/home/JobDeliveryResult?positionId=" + guidHex, true,
                        false, true, "fpA", "fpA", guidHex, entHex, "10086", resHex,
                        opDay, Set.of("5001"), List.of(sameDayOldRec)));
        assertEquals(com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.ReceiptVerdict.UNKNOWN_PENDING_VERIFY, sameDayConfusion.verdict());
        assertFalse(sameDayConfusion.allowIncrementCount());
        assertFalse(sameDayConfusion.allowAutoRetry());

        // 4. 原子单飞锁：8 线程并发双击 + 重启持久化恢复 -> 每次确认至多 1 次发送
        var registry = new com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.SingleFlightRegistry();
        var submitCounter = new java.util.concurrent.atomic.AtomicInteger(0);
        var pool = java.util.concurrent.Executors.newFixedThreadPool(8);
        var latch = new java.util.concurrent.CountDownLatch(1);
        List<java.util.concurrent.Future<?>> futs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
            futs.add(pool.submit(() -> {
                try {
                    latch.await();
                    if (registry.tryAcquireBeforeSubmit("fpA", guidHex, "confirm-1")) {
                        submitCounter.incrementAndGet();
                    }
                } catch (InterruptedException ignored) {}
            }));
        }
        latch.countDown();
        for (var f : futs) f.get();
        pool.shutdownNow();
        assertEquals(1, submitCounter.get(), "高并发双击必须保证每次确认至多 1 次请求");

        // 模拟超时后进程重启恢复：处于 PENDING_VERIFY 的记录重启后仍禁止重发
        var restarted = com.zeqi.worker.gxrc.GxrcDeliveryReceiptGuard.SingleFlightRegistry.restoreFromSnapshot(registry.snapshot());
        assertFalse(restarted.tryAcquireBeforeSubmit("fpA", guidHex, "confirm-2"),
                "超时/未知待核验状态经重启恢复后绝不可自动或重复重发");
    }

    @Test
    void m5CrossPlatformSameRowIdIsolationAndDualTrackSnapshotResolution() throws Exception {
        // M5.4/M5.5：构造 Boss rowId=42 与 Gxrc rowId=42 同号不同岗，验证 PlatformJobAdapterRegistry / JobIntelService 严格按 platform 隔离不串数据
        GxrcJobEntity gxrcRow = new GxrcJobEntity();
        gxrcRow.setId(42L);
        gxrcRow.setJobKey(SAMPLE_JOB_KEY);
        gxrcRow.setExternalJobId(SAMPLE_GUID_HEX);
        gxrcRow.setJobName("广西电网运维专员");
        gxrcRow.setCompanyName("南宁能源科技");
        gxrcRow.setSalary("8-10K");
        gxrcRow.setTrackIdsJson("[1, 2]");

        GxrcJobMapper gxrcMapper = mock(GxrcJobMapper.class);
        when(gxrcMapper.selectById(42L)).thenReturn(gxrcRow);
        when(gxrcMapper.selectList(any())).thenReturn(List.of(gxrcRow));
        GxrcPlatformJobAdapter gxrcAdapter = new GxrcPlatformJobAdapter(gxrcMapper, null);

        com.zeqi.application.scoring.platform.PlatformJobAdapter bossAdapter = mock(com.zeqi.application.scoring.platform.PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.getJobById(42L)).thenReturn(CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS).id(42L).jobKey("bossEnc42:hr42")
                .jobName("上海架构师").companyName("外地互联").salary("35-45K").build());

        var registry = new com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry(List.of(bossAdapter, gxrcAdapter));
        var gxrcView = registry.getScoringViewById(ScoringModels.PLATFORM_GXRC, 42L);
        var bossView = registry.getScoringViewById(ScoringModels.PLATFORM_BOSS, 42L);

        assertNotNull(gxrcView);
        assertNotNull(bossView);
        assertEquals("广西电网运维专员", gxrcView.getJobName());
        assertEquals("上海架构师", bossView.getJobName());
        assertEquals(SAMPLE_JOB_KEY, BossService.buildBossJobKey(gxrcView), "Gxrc ScoringView 的 buildBossJobKey 必须返回规范 gxrc:<32hex>");
        assertNotEquals(BossService.buildBossJobKey(bossView), BossService.buildBossJobKey(gxrcView));
    }

    @Test
    @SuppressWarnings("unchecked")
    void verifierWave2FixesMissingSeekerIdGuardAffirmErrorSharedRecommendBudgetAndUnknownSenderChat() {
        // 1. #30-1a: /api/my/info 缺少 jobSeekerID 且已登记本地账号指纹、且无法经 s.gxrc.com 补验时 -> 暂停个人同步（不绕过切号守卫、不撤销收藏/意向）
        var pm = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        var gxrcSvc = mock(GxrcService.class);
        when(gxrcSvc.getStoredAccountFingerprint()).thenReturn("stored-fp-sha256");
        when(pm.openBackgroundReadOnlySubTab(eq(ScoringModels.PLATFORM_GXRC), anyString())).thenReturn(null);
        var myPage = mock(com.microsoft.playwright.Page.class);
        when(myPage.url()).thenReturn("https://my.gxrc.com/");
        when(myPage.evaluate(anyString(), any())).thenAnswer(inv -> {
            Object rawArg = inv.getArgument(1);
            String u = String.valueOf(rawArg);
            if (u.contains("/api/my/info")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", u,
                        "body", "{\"code\":1,\"data\":{\"jobSeekerName\":\"某求职者\",\"deliverCount\":3,\"defaultResumeId\":101}}");
            }
            return Map.of("ok", false, "statusCode", 500, "finalUrl", u, "body", "");
        });

        var feedProvider = new com.zeqi.worker.gxrc.GxrcPlatformFeedProvider(pm);
        feedProvider.setGxrcServiceForTesting(gxrcSvc);
        var favBlocked = (com.zeqi.application.scoring.dto.PlatformExpectationModels.FavoriteListFetchResult)
                ReflectionTestUtils.invokeMethod(feedProvider, "fetchFavoritesInTab", myPage);
        assertEquals(com.zeqi.application.scoring.dto.PlatformExpectationModels.STATUS_ERROR, favBlocked.status());
        assertFalse(favBlocked.confirmedApiOk(), "未确认账号身份时严禁返回 confirmedApiOk=true 撤销旧收藏");

        // 1b: 首次无本地指纹但 affirmjobintension 失败且意向为空 -> 必须返回 STATUS_ERROR（而非 STATUS_EMPTY + authoritativeComplete=false）
        when(gxrcSvc.getStoredAccountFingerprint()).thenReturn(null);
        var myPageNoAffirm = mock(com.microsoft.playwright.Page.class);
        when(myPageNoAffirm.url()).thenReturn("https://my.gxrc.com/");
        when(myPageNoAffirm.evaluate(anyString(), any())).thenAnswer(inv -> {
            Object rawArg = inv.getArgument(1);
            String u = String.valueOf(rawArg);
            if (u.contains("/api/my/info")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", u,
                        "body", "{\"code\":1,\"data\":{\"jobSeekerID\":20002,\"defaultResumeId\":101}}");
            }
            if (u.contains("/api/resume/affirmjobintension/0")) {
                return Map.of("ok", false, "statusCode", 503, "finalUrl", u, "body", "");
            }
            if (u.contains("/api/resumepart/career")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", u, "body", "{\"code\":1,\"data\":{}}");
            }
            return Map.of("ok", false, "statusCode", 404, "finalUrl", u, "body", "");
        });
        when(gxrcSvc.verifyOrRecordAccountFingerprint("20002")).thenReturn(
                new GxrcService.AccountGuardResult(GxrcService.AccountGuardStatus.INITIALIZED, "fp20002", "ok"));
        var expPartialErr = (com.zeqi.application.scoring.dto.PlatformExpectationModels.ExpectationDetectionResult)
                ReflectionTestUtils.invokeMethod(feedProvider, "detectExpectationsInTab", myPageNoAffirm);
        assertEquals(com.zeqi.application.scoring.dto.PlatformExpectationModels.STATUS_ERROR, expPartialErr.status());
        assertFalse(expPartialErr.authoritativeComplete());

        // 2. #30-2: 推荐流与关键词搜索同时开启时严格共享 totalScanLimit（推荐流至多 40%，不饿死关键词且总数 <= totalScanLimit）
        var browser = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        var searchPage = mock(com.microsoft.playwright.Page.class);
        var recPage = mock(com.microsoft.playwright.Page.class);
        var svc2 = mock(GxrcService.class);
        var expSvc = mock(com.zeqi.application.scoring.service.PlatformExpectationService.class);
        when(browser.ensureLoggedInOrWake(ScoringModels.PLATFORM_GXRC)).thenReturn(true);
        when(browser.callWithScanTab(eq(ScoringModels.PLATFORM_GXRC), any(), any())).thenAnswer(inv -> {
            java.util.function.Function<com.microsoft.playwright.Page, GxrcCollector.CollectionResult> fn = inv.getArgument(1);
            return fn.apply(searchPage);
        });
        when(browser.openBackgroundReadOnlySubTab(eq(ScoringModels.PLATFORM_GXRC), contains("推荐流"))).thenReturn(recPage);
        when(searchPage.url()).thenReturn("https://s.gxrc.com/");
        when(recPage.url()).thenReturn("https://my.gxrc.com/");
        var navigation = mock(com.microsoft.playwright.Response.class);
        when(navigation.status()).thenReturn(200);
        when(navigation.ok()).thenReturn(true);
        when(recPage.navigate(anyString(), any())).thenReturn(navigation);
        when(svc2.getConfig()).thenReturn(GxrcConfigDto.builder()
                .enableKeywordSearch(true)
                .enableExpectFeed(true)
                .targetCities(List.of("2"))
                .keywords(List.of("开发"))
                .monitorMaxScan(5) // 推荐流独立有界配额（<= min(5, 24) = 5），主搜索独立拿满 5（本例仅返回 4 条），互不挤占
                .maxJobsPerKeyword(10)
                .detailBudgetPerRun(0)
                .dailyDetailBudget(0)
                .build());
        when(svc2.countTotalJobs()).thenReturn(1L);
        when(svc2.verifyOrRecordAccountFingerprint("10001")).thenReturn(
                new GxrcService.AccountGuardResult(GxrcService.AccountGuardStatus.MATCHED, "fp1", "ok"));
        when(expSvc.listActiveBindingsForExecution(eq(ScoringModels.PLATFORM_GXRC), isNull())).thenReturn(List.of());

        String recData = """
                {"code":1,"data":[
                  {"positionGuid":"10000000000000000000000000000001","positionName":"推荐1","enterpriseName":"公司A"},
                  {"positionGuid":"10000000000000000000000000000002","positionName":"推荐2","enterpriseName":"公司A"},
                  {"positionGuid":"10000000000000000000000000000003","positionName":"推荐3","enterpriseName":"公司A"},
                  {"positionGuid":"10000000000000000000000000000004","positionName":"推荐4","enterpriseName":"公司A"},
                  {"positionGuid":"10000000000000000000000000000005","positionName":"推荐5","enterpriseName":"公司A"}
                ]}
                """;
        String kwData = """
                {"code":1,"data":{"pageIndex":1,"totalPages":1,"hasNextPages":false,"items":[
                  {"recordType":0,"positionGuid":"20000000000000000000000000000001","positionName":"搜索1","enterpriseName":"公司B"},
                  {"recordType":0,"positionGuid":"20000000000000000000000000000002","positionName":"搜索2","enterpriseName":"公司B"},
                  {"recordType":0,"positionGuid":"20000000000000000000000000000003","positionName":"搜索3","enterpriseName":"公司B"},
                  {"recordType":0,"positionGuid":"20000000000000000000000000000004","positionName":"搜索4","enterpriseName":"公司B"}
                ]}}
                """;
        when(recPage.evaluate(anyString(), any())).thenReturn(
                Map.of("ok", true, "statusCode", 200, "finalUrl", GxrcCollector.RECOMMEND_BY_CAREE_API_URL, "body", recData));
        when(searchPage.evaluate(anyString(), any())).thenAnswer(inv -> {
            Object arg = inv.getArgument(1);
            if (arg instanceof String u && u.contains("/api/User/Identity")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", u, "body", "{\"code\":1,\"data\":{\"jobSeekerID\":10001}}");
            }
            return Map.of("ok", true, "statusCode", 200, "finalUrl", GxrcCollector.SEARCH_API_URL, "body", kwData);
        });
        List<String> upsertedSourceTypes = new ArrayList<>();
        when(svc2.upsertJob(any(), anyBoolean(), anyBoolean(), anyList(), any())).thenAnswer(inv -> {
            GxrcJobEntity ent = inv.getArgument(0);
            upsertedSourceTypes.add(ent.getSourceType());
            ent.setId((long) upsertedSourceTypes.size());
            return new GxrcService.UpsertOutcome(ent, true);
        });

        GxrcCollector sharedCollector = new GxrcCollector();
        sharedCollector.setDependenciesForTesting(browser, svc2, null, null, null, null, null, null);
        sharedCollector.setPlatformExpectationServiceForTesting(expSvc);
        GxrcCollector.CollectionResult sharedRes = sharedCollector.executeCollection(null, false, () -> false, null);

        assertEquals(9, sharedRes.getScannedCount(), "推荐流(5)与主搜索(4)使用独立有界配额，不再互相 4:6 挤占");
        long recCount = upsertedSourceTypes.stream().filter(CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED::equals).count();
        long kwCount = upsertedSourceTypes.stream().filter(t -> !CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED.equals(t)).count();
        assertEquals(5, recCount, "推荐流应受自身有界上限 min(monitorMaxScan, 24) 约束");
        assertEquals(4, kwCount, "关键词搜索应拿到完整配额而不被推荐流饿死");

        // 3. #30-3: GXRC_CHAT 发送方未知时，绝不能伪造 FOLLOWUP_AWAITING_HR 或 FOLLOWUP_FOLLOWUP_DUE
        var gxrcChatItem = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                ScoringModels.PLATFORM_GXRC, "gxrc:chat:acct:ent_1", null, "测试公司", "测试岗", null,
                null, null, com.zeqi.application.scoring.service.PlatformCommSyncService.COMM_VIEWED, "直聊摘要（待确认）",
                0, "你好", false, LocalDateTime.now().minusDays(5), "5天前", "https://my.gxrc.com/Chat", "GXRC_CHAT", "NONE"
        );
        var followup = com.zeqi.application.scoring.service.PlatformCommSyncService.resolveFollowupOnSync(
                null, gxrcChatItem, com.zeqi.application.scoring.service.PlatformCommSyncService.COMM_VIEWED, LocalDateTime.now());
        assertEquals(com.zeqi.application.scoring.service.PlatformCommSyncService.FOLLOWUP_NONE, followup.followupState(),
                "GXRC_CHAT 未确认发送方不得标为 AWAITING_HR 或 FOLLOWUP_DUE");
    }

    @Test
    void gxrcLiveCareerShapeIgnoresFalseIsExpectCareerFlagsParsesZeroPaddedPlacesAndRealSalary() {
        // 复现实网 Bug：my.gxrc.com 正常已完善意向返回 isExpectCareer1..3=false（该字段意为“旧分类待完善”告警），
        // 且 expectWorkPlaceIds 补 0 占位、salary 承载真实月薪文案、expectSalary 承载薪资档码。
        String liveCareerJson = """
                {
                  "code": 1,
                  "data": {
                    "resumeId": 8899,
                    "expectCareer1": 1001, "expectCareer1Name": "后端开发工程师", "isExpectCareer1": false,
                    "expectCareer2": 1002, "expectCareer2Name": "数据分析师", "isExpectCareer2": false,
                    "expectCareer3": 0, "expectCareer3Name": "", "isExpectCareer3": false,
                    "expectWorkPlaceIds": [2, 0, 0],
                    "expectWorkPlaceName": ["南宁市", "", ""],
                    "expectSalary": "809",
                    "salary": "6000-8000",
                    "expectSalaryVisible": false,
                    "workingState": "在职-考虑机会"
                  }
                }
                """;
        String affirmJson = "{\"code\":1,\"data\":{\"isExpectCareer\":false,\"jobIntensionType\":0}}";
        var parsed = com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.parseCareerExpectations(
                liveCareerJson, affirmJson, "acctlive", "8899");
        assertTrue(parsed.validPayload());
        assertTrue(parsed.complete());
        assertEquals(2, parsed.expectations().size(), "isExpectCareer1..3=false 绝不能过滤掉正常求职意向");
        var first = parsed.expectations().get(0);
        assertEquals("后端开发工程师", first.positionName());
        assertEquals("1001", first.positionCode());
        assertEquals("南宁市", first.cityName());
        assertEquals("2", first.cityCode(), "expectWorkPlaceIds 中的 0 占位必须过滤");
        assertEquals("6000-8000元/月", first.salaryDesc());
        assertEquals(6, first.salaryMinK());
        assertEquals(8, first.salaryMaxK());
        assertEquals("recommend:1001", first.matchingFeedPath());

        // 面议（expectSalaryVisible=true）与单值月薪（salary=8000）与字典码（expectSalary="810"）
        var negotiable = com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.parseCareerSalary(
                new JSONObject("{\"expectSalaryVisible\":true,\"salary\":\"6000-8000\"}"));
        assertEquals("面议", negotiable.salaryDesc());
        assertNull(negotiable.minK());

        var singleYuan = com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.parseCareerSalary(
                new JSONObject("{\"expectSalaryVisible\":false,\"salary\":8000}"));
        assertEquals("8000元/月", singleYuan.salaryDesc());
        assertEquals(8, singleYuan.minK());
        assertEquals(8, singleYuan.maxK());

        var dictCode = com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.parseCareerSalary(
                new JSONObject("{\"expectSalaryVisible\":false,\"expectSalary\":\"810\"}"));
        assertEquals("8-10K", dictCode.salaryDesc());
        assertEquals(8, dictCode.minK());
        assertEquals(10, dictCode.maxK());

        // 异常数组 data 绝不能被误判为 authoritativeComplete 空集
        var invalidArrayData = com.zeqi.worker.gxrc.GxrcPlatformFeedProvider.parseCareerExpectations(
                "{\"code\":1,\"data\":[]}", affirmJson, "acctlive", "8899");
        assertFalse(invalidArrayData.validPayload());

        // 多城拼接与“城市·区县”复合串解析（供轨道与期望同步共享）
        var multiCityLoc = GxrcDictionaries.resolveSearchLocations(List.of("南宁市、桂林市"), List.of());
        assertTrue(multiCityLoc.hasValidTarget());
        assertEquals(List.of(2, 3), multiCityLoc.workPlaceCodes());

        var compositeDistLoc = GxrcDictionaries.resolveSearchLocations(List.of("南宁市·青秀区"), List.of());
        assertTrue(compositeDistLoc.hasValidTarget());
        assertTrue(compositeDistLoc.workPlaceCodes().isEmpty());
        assertEquals(List.of("230"), compositeDistLoc.businessDistinctCodes());
        assertEquals("南宁市", compositeDistLoc.parentCityHint());

        // GxrcService.backfillEmptyTargetRegionsFromExpectations：仅空配置时回填合法广西地区，绝不覆写用户自选、绝不编造区外城市
        GxrcConfigMapper cfgMapper = mock(GxrcConfigMapper.class);
        AtomicReference<GxrcConfigEntity> stored = new AtomicReference<>(new GxrcConfigEntity());
        stored.get().setId(GxrcService.CONFIG_ROW_ID);
        stored.get().setTargetCitiesJson("[]");
        stored.get().setTargetDistrictsJson("[]");
        when(cfgMapper.selectById(GxrcService.CONFIG_ROW_ID)).thenAnswer(inv -> stored.get());
        when(cfgMapper.updateById(any(GxrcConfigEntity.class))).thenAnswer(inv -> {
            stored.set(inv.getArgument(0));
            return 1;
        });

        GxrcService svc = new GxrcService(null, cfgMapper, null);
        assertFalse(svc.backfillEmptyTargetRegionsFromExpectations(List.of("北京", "上海")),
                "区外城市绝不能触发回填或编造南宁/全广西");
        assertTrue(svc.getConfig().getTargetCities().isEmpty());

        assertTrue(svc.backfillEmptyTargetRegionsFromExpectations(List.of("2", "南宁市")));
        assertEquals(List.of("2"), svc.getConfig().getTargetCities());

        assertFalse(svc.backfillEmptyTargetRegionsFromExpectations(List.of("3", "桂林市")),
                "已有配置地区时绝不能覆写用户选择");
        assertEquals(List.of("2"), svc.getConfig().getTargetCities());
    }

    @Test
    void gxrcRealResumeInfoSchemaParsesFullContentAndLocalRuleExtractsDegreeYearsAndProjectsWithoutAi() {
        // 复现实网 Bug #3：my.gxrc.com /api/resume/resumeinfo 真实字段名与此前猜测字段名不一致，
        // 导致学历/年限/公司/时间/职责/项目/技能/评价被静默丢弃；同时验证 0-Key 本地解析无需 AI 即可提取三项核心结构。
        String realResumeInfoJson = """
                {
                  "code": 1,
                  "data": {
                    "tags": ["电商操盘", "数据复盘"],
                    "baseInfo": {
                      "name": "测试姓名严禁输出",
                      "firstContact": "13800138000",
                      "email": "leak@example.com",
                      "webChat": "wx_secret_123",
                      "workYear": "6年工作经验",
                      "talentDegree": 356,
                      "talentDegreeName": "本科",
                      "residencyStr": "广西 南宁市 青秀区民族大道99号"
                    },
                    "career": {
                      "expectCareer1": 15931,
                      "expectCareer1Name": "电商运营经理/主管",
                      "expectWorkPlaceName": ["南宁市"],
                      "expectIndustry1Names": ["互联网/电子商务"],
                      "salary": "8000-12000",
                      "expectSalaryVisible": false,
                      "workingState": "在职-考虑机会"
                    },
                    "work": [
                      {
                        "workId": 101,
                        "entName": "南宁星河商贸有限公司",
                        "positionName": "电商运营主管",
                        "department": "电商部",
                        "timeRang": "2022.03 至 至今",
                        "workIndustryName": "电子商务",
                        "workPropertyName": "全职",
                        "workPlace": "南宁市",
                        "keywordIds": [{"keywordName": "淘宝运营"}, {"keywordName": "数据分析"}],
                        "positionDescription": "负责天猫与拼多多店铺日常运营、直通车推广投放及大促策划，联系微信 wx_body_999 协助团队复盘。",
                        "jobPerformance": "年度 GMV 同比增长 135%，ROI 稳定保持 4.3 以上。"
                      },
                      {
                        "workId": 102,
                        "entName": "桂林优品网络科技",
                        "positionName": "淘宝运营专员",
                        "department": "运营中心",
                        "experienceStartTime": "2019-07",
                        "experienceFinishTime": "2022-02",
                        "positionDescription": "负责爆款打造、详情页转化优化与活动报名。"
                      }
                    ],
                    "project": [
                      {
                        "projectName": "双十一千万级大促增长专项",
                        "playRoleStr": "项目负责人",
                        "beginTime": "2023.09",
                        "endTime": "2023.11",
                        "projectDescription": "统筹选品、内容种草与付费投流策略，单月成交额突破 1200 万。"
                      }
                    ],
                    "education": [
                      {
                        "school": "广西民族大学",
                        "specialityName": "电子商务",
                        "education": "",
                        "degreeId": 356,
                        "fullTimeFlag": true,
                        "timeRang": "2015.09 至 2019.06",
                        "practiceList": [
                          {
                            "practiceName": "校园电商创业社",
                            "parcticeTimeSpan": "2017.09 至 2018.06",
                            "practiceDescription": "组织校园直播带货实训项目"
                          }
                        ]
                      }
                    ],
                    "technology": [
                      {"techName": "生意参谋", "techLevel": "精通", "monthUsed": "60个月"}
                    ],
                    "language": [
                      {"langName": "英语", "langLevel": "CET-4", "lsLevel": "良好", "rwLevel": "熟练"}
                    ],
                    "train": [
                      {
                        "trainCourse": "电商全域投放实战班",
                        "trainInstitution": "某商学院",
                        "trainBeginTime": "2023.03",
                        "trainEndTime": "2023.05",
                        "trainingDescription": "系统学习付费流量精细化拆解与数据分析"
                      }
                    ],
                    "certificate": [
                      {"certName": "电子商务师", "getTime": "2019-06", "certTypeTitle": "职业资格", "certTypeLevelName": "三级"}
                    ],
                    "description": [
                      {"desName": "自我评价", "desContent": "6年一线电商操盘经验，擅长从 0 到 1 搭建运营体系。"}
                    ],
                    "otherAbility": {
                      "drivingLicense": "C1",
                      "computerLevel": "熟练"
                    }
                  }
                }
                """;

        String md = com.zeqi.worker.gxrc.GxrcPlatformResumeProvider.buildSanitizedMarkdownFromResumeInfoJson(
                realResumeInfoJson, "电商运营主管");
        assertNotNull(md);
        // 1. 严守零直接 PII 脱敏
        assertFalse(md.contains("测试姓名严禁输出"));
        assertFalse(md.contains("13800138000"));
        assertFalse(md.contains("leak@example.com"));
        assertFalse(md.contains("wx_secret_123"));
        assertFalse(md.contains("民族大道99号"), "详细门牌住址不得写入基本概况");
        // 2. 完整抽取真实字段
        assertTrue(md.contains("最高学历：本科"));
        assertTrue(md.contains("工作年限：6年工作经验"));
        assertTrue(md.contains("南宁星河商贸有限公司"));
        assertTrue(md.contains("2022.03 - 至今"));
        assertTrue(md.contains("直通车推广投放"));
        assertTrue(md.contains("年度 GMV 同比增长 135%"));
        assertTrue(md.contains("双十一千万级大促增长专项"));
        assertTrue(md.contains("2023.09 - 2023.11"));
        assertTrue(md.contains("广西民族大学 · 电子商务 · 本科 · 全日制（2015.09 - 2019.06）"));
        assertTrue(md.contains("校园电商创业社（2017.09 - 2018.06）"));
        assertTrue(md.contains("生意参谋（精通 · 60个月）"));
        assertTrue(md.contains("英语（CET-4 · 听说:良好 · 读写:熟练）"));
        assertTrue(md.contains("电商全域投放实战班 · 某商学院（2023.03 - 2023.05）"));
        assertTrue(md.contains("电子商务师（职业资格 · 三级 · 2019-06）"));
        assertTrue(md.contains("从 0 到 1 搭建运营体系"));
        assertTrue(md.contains("驾照：C1"));

        // 3. 当 baseInfo 缺失 talentDegreeName 时，仍可经 education[].degreeId=356 字典码回退识别「本科」
        String degFallbackJson = """
                {
                  "code": 1,
                  "data": {
                    "baseInfo": {"workYear": "5年"},
                    "work": [
                      {"entName": "南宁科技", "positionName": "产品运营", "timeRang": "2021.01 至 至今", "positionDescription": "负责核心活动策划与转化漏斗分析"}
                    ],
                    "education": [
                      {"school": "广西大学", "specialityInputName": "市场营销", "degreeId": 356, "timeRang": "2016.09 至 2020.06"}
                    ]
                  }
                }
                """;
        String fallbackMd = com.zeqi.worker.gxrc.GxrcPlatformResumeProvider.buildSanitizedMarkdownFromResumeInfoJson(
                degFallbackJson, "产品运营");
        assertNotNull(fallbackMd);
        assertTrue(fallbackMd.contains("最高学历：本科"));
        assertTrue(fallbackMd.contains("工作年限：5年工作经验"));

        // 4. 0-Key 本地解析（useAi=false）无需大模型 API Key 即可稳定产出 最高学历 / 工作年限 / 结构化项目块
        var parser = new com.zeqi.application.scoring.service.ResumeParserService(null, null);
        var localRes = parser.parse(md, false);
        assertEquals(com.zeqi.application.scoring.dto.ResumeModels.PARSE_LOCAL_RULE, localRes.parseMode());
        assertEquals("本科", localRes.draft().getUserDegree());
        assertEquals(6, localRes.draft().getYearsOfExperience());
        assertNotNull(localRes.draft().getProjects());
        assertEquals(3, localRes.draft().getProjects().size(), "0-Key 本地提取应从工作与项目块稳定抽取 3 个结构化经历块");
        assertEquals("南宁星河商贸有限公司", localRes.draft().getProjects().get(0).getName());
        assertEquals("电商运营主管", localRes.draft().getProjects().get(0).getRole());
        assertEquals("2022.03 - 至今", localRes.draft().getProjects().get(0).getPeriod());
        assertFalse(localRes.draft().getProjects().get(0).getHighlights().isEmpty());
        assertTrue(localRes.draft().getProjects().stream().anyMatch(p -> "双十一千万级大促增长专项".equals(p.getName())));

        var localFallbackRes = parser.parse(fallbackMd, false);
        assertEquals("本科", localFallbackRes.draft().getUserDegree());
        assertEquals(5, localFallbackRes.draft().getYearsOfExperience());
        assertEquals(1, localFallbackRes.draft().getProjects().size());
    }

    @Test
    void gxrcExploreLiveSearchResolvesEmptyAndNanningCityAndReportsCleanCountsWithoutAllGuangxiPrefix() {
        // 验证 Issue #4 后端修复：
        // 1. 留空城市走全广西 workPlace=[1] 时 parentCityHint 为 null（不给岗位拼出“全广西·青秀区”脏前缀），状态文案标明全广西范围；
        // 2. 指定“南宁”走 workPlace=[2]，状态文案标明南宁市并输出新增/本地重叠计数。
        var allGxLoc = GxrcDictionaries.resolveSearchLocations(List.of(GxrcDictionaries.ALL_GUANGXI_CODE), List.of());
        var allGxSlices = allGxLoc.toQuerySlices();
        assertEquals(1, allGxSlices.size());
        assertEquals(List.of(1), allGxSlices.get(0).workPlaceCodes());
        assertNull(allGxSlices.get(0).parentCityHint(), "全广西查询分片不应以“全广西”作为 parentCityHint 前缀");

        String searchJson = """
                {
                  "code": 1,
                  "data": {
                    "pageIndex": 1, "pageSize": 20, "totalCount": 2, "totalPages": 1, "hasNextPages": false,
                    "items": [
                      {
                        "recordType": 0,
                        "positionGuid": "11111111-1111-1111-1111-111111111111",
                        "positionName": "电商运营主管",
                        "enterpriseName": "南宁星河商贸",
                        "workPlace": "南宁市·青秀区",
                        "payPackage": "8-12K",
                        "degreeName": "本科",
                        "workAge": "3-5年",
                        "online": true,
                        "positionKeywords": ["电商运营", "数据分析"]
                      },
                      {
                        "recordType": 0,
                        "positionGuid": "22222222-2222-2222-2222-222222222222",
                        "positionName": "淘宝运营",
                        "enterpriseName": "邕城优选",
                        "workPlace": "南宁市·良庆区",
                        "payPackage": "6-8K",
                        "degreeName": "大专",
                        "workAge": "1-3年",
                        "online": false
                      }
                    ]
                  }
                }
                """;
        var pm = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        when(pm.isLoggedIn("gxrc")).thenReturn(true);
        var sPage = mock(com.microsoft.playwright.Page.class);
        when(sPage.url()).thenReturn("https://s.gxrc.com/");
        when(sPage.evaluate(anyString(), any())).thenReturn(
                Map.of("ok", true, "statusCode", 200, "finalUrl", GxrcCollector.SEARCH_API_URL, "body", searchJson));
        when(pm.callWithReadOnlyTab(eq("gxrc"), any())).thenAnswer(inv -> {
            java.util.function.Function<com.microsoft.playwright.Page, Object> fn = inv.getArgument(1);
            return fn.apply(sPage);
        });

        var client = new com.zeqi.worker.search.PlaywrightTargetedSearchClient();
        client.setPlaywrightManagerForTesting(pm);

        var emptyCity = client.searchPlatformFirstPage(ScoringModels.PLATFORM_GXRC, "运营", "", 20);
        assertEquals(com.zeqi.application.scoring.dto.ExploreSearchModels.STATUS_SUCCESS, emptyCity.status());
        assertTrue(emptyCity.message().contains("全广西"));
        assertFalse(GxrcDictionaries.resolveSearchLocations(List.of(), List.of()).hasValidTarget(),
                "手动探索留空不限，不得改变监控的地区守卫");
        var liveResAll = client.searchPlatformFirstPage(ScoringModels.PLATFORM_GXRC, "运营", "全广西", 20);
        assertEquals(com.zeqi.application.scoring.dto.ExploreSearchModels.STATUS_SUCCESS, liveResAll.status());
        assertEquals(2, liveResAll.items().size());
        assertTrue(liveResAll.message().contains("全广西"));
        assertEquals("南宁市·青秀区", liveResAll.items().get(0).getLocation());
        assertEquals("青秀区", liveResAll.items().get(0).getDistrict());

        // 串联 ExploreSearchService：1 条已在本地库 + 1 条实时新增 -> 状态文案明确区分新增与重叠
        var exploreService = new com.zeqi.application.scoring.service.ExploreSearchService(null);
        exploreService.setSearchClientForTesting(client);
        var gxrcAdapter = mock(com.zeqi.application.scoring.platform.PlatformJobAdapter.class);
        when(gxrcAdapter.platform()).thenReturn(ScoringModels.PLATFORM_GXRC);
        when(gxrcAdapter.listAllJobs()).thenReturn(List.of(
                CanonicalJob.builder()
                        .platform(ScoringModels.PLATFORM_GXRC)
                        .id(501L)
                        .jobKey("gxrc:11111111111111111111111111111111")
                        .companyName("南宁星河商贸")
                        .jobName("电商运营主管")
                        .location("南宁市·青秀区")
                        .salary("8-12K")
                        .build()
        ));
        var registry = mock(com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry.class);
        when(registry.listAllAdapters()).thenReturn(List.of(gxrcAdapter));
        exploreService.setAdapterRegistryForTesting(registry);

        var searchResp = exploreService.search(com.zeqi.application.scoring.dto.ExploreSearchModels.TargetedSearchRequest.builder()
                .role("运营")
                .city("南宁")
                .liveSearch(true)
                .platforms(List.of(ScoringModels.PLATFORM_GXRC))
                .build());
        assertEquals(2, searchResp.getItems().size());
        var gxrcStatus = searchResp.getPlatformStatuses().stream()
                .filter(s -> ScoringModels.PLATFORM_GXRC.equals(s.getPlatform()))
                .findFirst().orElseThrow();
        assertEquals(com.zeqi.application.scoring.dto.ExploreSearchModels.STATUS_SUCCESS, gxrcStatus.getStatus());
        assertEquals(2, gxrcStatus.getLiveHitCount());
        assertTrue(gxrcStatus.getMessage().contains("南宁市"), gxrcStatus.getMessage());
        assertTrue(gxrcStatus.getMessage().contains("新增 1 条"), gxrcStatus.getMessage());
        assertTrue(gxrcStatus.getMessage().contains("1 条已在本地库"), gxrcStatus.getMessage());
    }

    @Test
    @SuppressWarnings("unchecked")
    void p0p1p2FixesEntWrapIsolationSelfHealPositionCareeMultiPageDeepScanAndLocationNormalization(@TempDir Path tempDir) throws Exception {
        // 1. P0：真实详情页 HTML 中 .pos-recommend-con 存在 20 个前置 a.ent-name，必须严格锚定 .ent-wrap 内真实企业链接
        String liveLikeDetailHtml = """
                <html><body>
                <div class="base-info">
                  <div class="pos-wrap"><h1>门店运营主管/专员</h1><div class="salary">5-8K</div></div>
                  <p class="detail">广西壮族自治区/南宁市/青秀区<span class="vl">|</span>学历本科<span class="vl">|</span>经验3年<span class="vl">|</span>招聘1人</p>
                </div>
                <div class="pos-details-con"><pre id="examineSensitiveWordsContent">负责门店日常运营管理与增长指标落地。</pre></div>
                <div class="contact-info-con con">
                  <p class="requirements">
                    <span class="w1">工作性质：<label>全职</label></span>
                    <span class="w2">专业要求：<label></label></span>
                    <span class="w3">语言/程度：<label> &nbsp; </label></span>
                  </p>
                </div>
                <div class="pos-recommend-con">
                  <ul>
                    <li>
                      <p><a href="/Company/20c0078f-cc3c-4ee1-a74c-7fd9dc66254f" class="a ent-name">广西大德物流有限公司</a></p>
                    </li>
                    <li>
                      <a href="/jobDetail/bc6b77e45d5c4f6cbf6fe4506f5ae71a">运营专员(横州）【五险一金+周末双休】</a>
                    </li>
                  </ul>
                </div>
                <div class="main-right fr">
                  <div class="ent-wrap clearfix">
                    <div class="ent-logo">
                      <a id="entHead" href="/Company/91094fff-0131-43d1-8fb1-f054d11a951d" class="ent-head"><img src="x.jpg"/></a>
                    </div>
                    <div class="ent-name">
                      <a href="/Company/91094fff-0131-43d1-8fb1-f054d11a951d" class="a">南宁柏乐口腔医院有限公司</a>
                    </div>
                  </div>
                  <div id="entDetails" class="ent-details">
                    <p><span><i class="iconfont icon-building7"></i></span><span>民营企业</span></p>
                    <p><span><i class="iconfont icon-people7"></i></span><span>1001人以上</span></p>
                    <p><span><i class="iconfont icon-detailed3"></i></span><span>医疗机构</span></p>
                  </div>
                </div>
                </body></html>
                """;
        GxrcCollector.GxrcDetailDraft parsedDetail = GxrcCollector.parseDetailPageHtml(
                liveLikeDetailHtml, "https://www.gxrc.com/jobDetail/" + SAMPLE_GUID_HEX, null, null, "南宁市·青秀区");
        assertEquals("南宁柏乐口腔医院有限公司", parsedDetail.getCompanyName(), "绝不能被前置推荐区 a.ent-name 或 /jobDetail/ 污染");
        assertEquals("91094fff013143d18fb1f054d11a951d", parsedDetail.getEnterpriseGuid());
        assertEquals("南宁市·青秀区", parsedDetail.getLocation(), "必须剥离重复拼接与省区斜杠路径");
        assertEquals("2", parsedDetail.getCityCode());
        assertEquals("230", parsedDetail.getDistrictCode());
        assertEquals("本科", parsedDetail.getDegree());
        assertEquals("3年", parsedDetail.getExperience());
        assertNull(parsedDetail.getMajorRequirements(), "空专业要求绝不能吞入语言/程度标签");
        assertEquals("民营企业", parsedDetail.getCompanyNature());
        assertEquals("1001人以上", parsedDetail.getCompanyScale());
        assertEquals("医疗机构", parsedDetail.getIndustry());

        // 2. P0：toEntity 严格优先采信结构化 JSON card 的 companyName / enterpriseGuid，且 upsertJob 复扫可自愈坏数据而不改 updated_at
        GxrcCollector.GxrcCardDraft listCard = GxrcCollector.GxrcCardDraft.builder()
                .jobKey(SAMPLE_JOB_KEY)
                .externalJobId(SAMPLE_GUID_HEX)
                .jobName("流量主管+周末双休")
                .companyName("广西正果律师事务所")
                .enterpriseGuid("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa")
                .location("南宁市·青秀区")
                .cityCode("2")
                .districtCode("230")
                .degree("大专")
                .experience("1年")
                .sourceUrl("https://www.gxrc.com/jobDetail/" + SAMPLE_GUID_HEX)
                .build();
        GxrcCollector.GxrcDetailDraft conflictingDetail = GxrcCollector.GxrcDetailDraft.builder()
                .companyName("其他名称")
                .enterpriseGuid("bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb")
                .jobDescription("完整 JD 正文用于验证自愈")
                .build();
        GxrcJobEntity mergedEntity = ReflectionTestUtils.invokeMethod(GxrcCollector.class, "toEntity", listCard, conflictingDetail);
        assertNotNull(mergedEntity);
        assertEquals("广西正果律师事务所", mergedEntity.getCompanyName());
        assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", mergedEntity.getEnterpriseGuid());

        GxrcJobMapper healMapper = mock(GxrcJobMapper.class);
        GxrcJobEntity polluted = new GxrcJobEntity();
        polluted.setId(55L);
        polluted.setJobKey(SAMPLE_JOB_KEY);
        polluted.setExternalJobId(SAMPLE_GUID_HEX);
        polluted.setJobName("流量主管+周末双休");
        polluted.setCompanyName("商用密码评估工程师/经理");
        polluted.setEnterpriseGuid("e5563e6433eb4e39ba8563103c19cf87");
        polluted.setLocation("南宁市·青秀区·广西壮族自治区/南宁市/青秀区");
        polluted.setDegree("学历大专");
        polluted.setExperience("1年工龄");
        polluted.setMajorRequirements("语言/程度：");
        polluted.setJdComplete(1);
        polluted.setJobDescription("完整历史正文");
        LocalDateTime frozenUpdatedAt = LocalDateTime.of(2026, 12, 19, 19, 15);
        polluted.setUpdatedAt(frozenUpdatedAt);
        when(healMapper.selectOne(any())).thenReturn(polluted);
        when(healMapper.update(isNull(), any())).thenReturn(1);

        GxrcService healSvc = new GxrcService(healMapper, null, null);
        GxrcService.UpsertOutcome healOutcome = healSvc.upsertJob(mergedEntity, true, List.of(37L), "电商运营经理/主管");
        assertTrue(healOutcome.metadataChanged());
        assertEquals("广西正果律师事务所", healOutcome.entity().getCompanyName());
        assertEquals("aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa", healOutcome.entity().getEnterpriseGuid());
        assertEquals("南宁市·青秀区", healOutcome.entity().getLocation());
        assertEquals("2", healOutcome.entity().getCityCode());
        assertEquals("230", healOutcome.entity().getDistrictCode());
        assertEquals("大专", healOutcome.entity().getDegree());
        assertEquals("1年", healOutcome.entity().getExperience());
        assertNull(healOutcome.entity().getMajorRequirements(), "详情复扫应清空历史脏串「语言/程度：」");
        assertEquals(frozenUpdatedAt, healOutcome.entity().getUpdatedAt());
        ArgumentCaptor<UpdateWrapper<GxrcJobEntity>> healCap = ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(healMapper).update(isNull(), healCap.capture());
        assertFalse(healCap.getValue().getSqlSet().contains("updated_at"));

        // 3. P1：地区归一化（含裸区县反查父城、重复拼接清洗）+ MarketInsightService.extractDistrict 省区斜杠防护
        var bareDistrict = GxrcDictionaries.normalizeLocation("青秀区", null);
        assertEquals("南宁市·青秀区", bareDistrict.displayLocation());
        assertEquals("2", bareDistrict.cityCode());
        assertEquals("230", bareDistrict.districtCode());
        var slashPath = GxrcDictionaries.normalizeLocation("广西壮族自治区/南宁市/良庆区", null);
        assertEquals("南宁市·良庆区", slashPath.displayLocation());
        assertEquals("2", slashPath.cityCode());
        assertEquals("234", slashPath.districtCode());
        var duplicated = GxrcDictionaries.normalizeLocation("南宁市·青秀区·广西壮族自治区/南宁市/青秀区", "南宁市·青秀区");
        assertEquals("南宁市·青秀区", duplicated.displayLocation());

        var legacySlashJob = new com.zeqi.application.entity.BossJobDataEntity();
        legacySlashJob.setLocation("广西壮族自治区/南宁市/青秀区");
        assertEquals("青秀区", com.zeqi.application.scoring.service.MarketInsightService.extractDistrict(legacySlashJob),
                "省区斜杠路径绝不能把南宁市误判成区县");

        // 4. P1：官方 positionCaree 分类搜索接入（抑制带斜杠分类名噪音，同时保留用户自定义扩展关键词）
        var b1 = new com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity();
        b1.setTrackId(37L);
        b1.setPositionCode("15931");
        b1.setPositionName("电商运营经理/主管");
        b1.setExpectId("gxrc:acct:1:15931:南宁市");
        b1.setExpectLabel("电商运营经理/主管 · 南宁市");

        var onlyCategoryQueries = ReflectionTestUtils.invokeMethod(
                GxrcCollector.class, "buildTrackSearchQueries",
                List.of(b1), List.of("电商运营经理/主管"), List.of());
        assertNotNull(onlyCategoryQueries);
        var typedCatOnly = (List<GxrcCollector.SearchQuerySpec>) onlyCategoryQueries;
        assertEquals(1, typedCatOnly.size(), "已绑定官方分类码时，不应再拿同名含斜杠分类词硬搜制造跨行业噪音");
        assertEquals(List.of(15931), typedCatOnly.get(0).positionCaree());
        assertEquals("", typedCatOnly.get(0).keyword());

        String catPayload = GxrcCollector.buildSearchPayload(GxrcCollector.SearchQueryParams.builder()
                .keyword("")
                .positionCaree(List.of(15931))
                .workPlace(List.of(2))
                .page(1)
                .build());
        assertEquals(List.of(15931), toIntList(new JSONObject(catPayload).getJSONArray("positionCaree")));

        var catPlusCustom = (List<GxrcCollector.SearchQuerySpec>) ReflectionTestUtils.invokeMethod(
                GxrcCollector.class, "buildTrackSearchQueries",
                List.of(b1), List.of("电商运营经理/主管", "天猫运营"), List.of());
        assertNotNull(catPlusCustom);
        assertEquals(2, catPlusCustom.size(), "用户自定义扩展词应作为互补查询保留");
        assertEquals(List.of(15931), catPlusCustom.get(0).positionCaree());
        assertEquals("天猫运营", catPlusCustom.get(1).keyword());

        // 5. P1：多轨深度建库翻页验证（fullMaxScan=4 且 maxJobsPerKeyword=2 时，深度模式不被 maxJobsPerKeyword 夹死且自动越过第 1 页已存老岗翻到第 2 页）
        var browser = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        var page = mock(com.microsoft.playwright.Page.class);
        var dbSvc = mock(GxrcService.class);
        var trackSvc = mock(JobTrackService.class);
        var expSvc = mock(com.zeqi.application.scoring.service.PlatformExpectationService.class);
        JobTrackEntity trk = makeTrack(37L, "电商运营经理/主管", 1);
        trk.setSearchKeywordsJson("[\"电商运营经理/主管\"]");
        when(trackSvc.listEnabledTracksForPlatform(ScoringModels.PLATFORM_GXRC)).thenReturn(List.of(trk));
        when(trackSvc.resolveExecutionTracks(ScoringModels.PLATFORM_GXRC, 37L)).thenReturn(List.of(trk));
        when(trackSvc.getProfileForTrack(37L)).thenReturn(ScoringModels.PreferenceProfileDto.builder().homeCity("南宁市").build());
        when(expSvc.listActiveBindingsForExecution(eq(ScoringModels.PLATFORM_GXRC), isNull())).thenReturn(List.of(b1));
        when(browser.ensureLoggedInOrWake(ScoringModels.PLATFORM_GXRC)).thenReturn(true);
        when(browser.callWithScanTab(eq(ScoringModels.PLATFORM_GXRC), any(), any())).thenAnswer(inv -> {
            java.util.function.Function<com.microsoft.playwright.Page, GxrcCollector.CollectionResult> fn = inv.getArgument(1);
            return fn.apply(page);
        });
        when(page.url()).thenReturn("https://s.gxrc.com/");
        when(dbSvc.getConfig()).thenReturn(GxrcConfigDto.builder()
                .enableKeywordSearch(true)
                .enableExpectFeed(false)
                .targetCities(List.of("2"))
                .monitorMaxScan(2)
                .fullMaxScan(4)
                .maxJobsPerKeyword(2) // 深度模式不得被 2 夹死
                .detailBudgetPerRun(0)
                .dailyDetailBudget(0)
                .build());
        when(dbSvc.verifyOrRecordAccountFingerprint("10001")).thenReturn(
                new GxrcService.AccountGuardResult(GxrcService.AccountGuardStatus.MATCHED, "fp1", "ok"));
        String oldGuid1 = "11111111111111111111111111111101";
        String oldGuid2 = "11111111111111111111111111111102";
        GxrcJobEntity oldRow1 = new GxrcJobEntity();
        oldRow1.setId(101L);
        oldRow1.setJobKey("gxrc:" + oldGuid1);
        oldRow1.setTrackIdsJson("[37]");
        oldRow1.setJdComplete(1);
        oldRow1.setJobDescription("已完整老岗1");
        GxrcJobEntity oldRow2 = new GxrcJobEntity();
        oldRow2.setId(102L);
        oldRow2.setJobKey("gxrc:" + oldGuid2);
        oldRow2.setTrackIdsJson("[37]");
        oldRow2.setJdComplete(1);
        oldRow2.setJobDescription("已完整老岗2");
        when(dbSvc.findByJobKey("gxrc:" + oldGuid1)).thenReturn(oldRow1);
        when(dbSvc.findByJobKey("gxrc:" + oldGuid2)).thenReturn(oldRow2);

        List<String> sentPayloads = new ArrayList<>();
        when(page.evaluate(anyString(), any())).thenAnswer(inv -> {
            Object arg = inv.getArgument(1);
            if (arg instanceof String u && u.contains("/api/User/Identity")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", u, "body", "{\"code\":1,\"data\":{\"jobSeekerID\":10001}}");
            }
            String reqJson = String.valueOf(((List<?>) arg).get(1));
            sentPayloads.add(reqJson);
            if (reqJson.contains("\"page\":2")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", GxrcCollector.SEARCH_API_URL, "body", """
                        {"code":1,"data":{"pageIndex":2,"totalPages":2,"hasNextPages":false,"items":[
                          {"recordType":0,"positionGuid":"22222222222222222222222222222201","positionName":"第二页新岗1","enterpriseName":"公司丙","workPlace":"青秀区"},
                          {"recordType":0,"positionGuid":"22222222222222222222222222222202","positionName":"第二页新岗2","enterpriseName":"公司丁","workPlace":"良庆区"},
                          {"recordType":0,"positionGuid":"22222222222222222222222222222203","positionName":"第二页新岗3","enterpriseName":"公司戊","workPlace":"江南区"}
                        ]}}
                        """);
            }
            return Map.of("ok", true, "statusCode", 200, "finalUrl", GxrcCollector.SEARCH_API_URL, "body", """
                    {"code":1,"data":{"pageIndex":1,"totalPages":2,"hasNextPages":true,"items":[
                      {"recordType":0,"positionGuid":"11111111111111111111111111111101","positionName":"第一页老岗1","enterpriseName":"公司甲","workPlace":"青秀区"},
                      {"recordType":0,"positionGuid":"11111111111111111111111111111102","positionName":"第一页老岗2","enterpriseName":"公司乙","workPlace":"青秀区"}
                    ]}}
                    """);
        });
        var idSeq = new java.util.concurrent.atomic.AtomicLong(200);
        when(dbSvc.upsertJob(any(), anyBoolean(), anyBoolean(), anyList(), any())).thenAnswer(inv -> {
            GxrcJobEntity ent = inv.getArgument(0);
            boolean isOld = ent.getExternalJobId().startsWith("111111");
            ent.setId(isOld ? 101L : idSeq.incrementAndGet());
            return new GxrcService.UpsertOutcome(ent, !isOld, false);
        });

        GxrcCollector deepCollector = new GxrcCollector();
        deepCollector.setDependenciesForTesting(browser, dbSvc, null, null, null, null, trackSvc, null);
        deepCollector.setPlatformExpectationServiceForTesting(expSvc);
        GxrcCollector.CollectionResult deepRes = deepCollector.executeCollection(null, true, () -> false, null);

        assertEquals(2, sentPayloads.size(), "深度模式应自动越过第 1 页老岗翻到第 2 页");
        assertTrue(sentPayloads.get(0).contains("\"positionCaree\":[15931]"), "首请求应携带官方 positionCaree:[15931]");
        assertTrue(sentPayloads.get(1).contains("\"page\":2"), "应发出第 2 页请求");
        assertEquals(5, deepRes.getScannedCount(), "第 1 页 2 条老岗 + 第 2 页 3 条新岗均应完成扫描");
        assertEquals(3, deepRes.getNewJobCount(), "第 2 页 3 条新岗应全部入库（不被 maxJobsPerKeyword=2 夹死）");
    }

    @Test
    void reworkR2AtomicLocationR5CompanyGuardAndR6NoOpMetadataChanged() {
        // 使用内存映射模拟 GxrcJobMapper + MyBatis UpdateWrapper 写回，复现真实连续复扫状态演进
        GxrcJobMapper mapper = mock(GxrcJobMapper.class);
        Map<String, GxrcJobEntity> store = new LinkedHashMap<>();
        var seq = new java.util.concurrent.atomic.AtomicLong(500);
        when(mapper.selectOne(any())).thenAnswer(inv -> store.values().stream().findFirst().orElse(null));
        when(mapper.insert(any(GxrcJobEntity.class))).thenAnswer(inv -> {
            GxrcJobEntity e = inv.getArgument(0);
            e.setId(seq.incrementAndGet());
            store.put(e.getJobKey(), e);
            return 1;
        });
        when(mapper.update(isNull(), any(UpdateWrapper.class))).thenReturn(1);

        GxrcService svc = new GxrcService(mapper, null, null);
        String guid = "abcdef0123456789abcdef0123456789";
        String entGuid = "1234567890abcdef1234567890abcdef";

        // 1. 首次入库：南宁市·青秀区（city=2, district=230）+ 真实企业
        GxrcJobEntity first = new GxrcJobEntity();
        first.setExternalJobId(guid);
        first.setJobName("电商运营主管");
        first.setCompanyName("广西真实科技有限公司");
        first.setEnterpriseGuid(entGuid);
        first.setNumericEnterpriseId("8899");
        first.setLocation("南宁市·青秀区");
        first.setDegree("本科");
        first.setExperience("3年");
        var out1 = svc.upsertJob(first, false, List.of(11L), "国内电商运营");
        assertTrue(out1.insertedNew());
        assertEquals("南宁市·青秀区", out1.entity().getLocation());
        assertEquals("2", out1.entity().getCityCode());
        assertEquals("230", out1.entity().getDistrictCode());
        LocalDateTime originalUpdatedAt = out1.entity().getUpdatedAt();

        // 2. R6：完全相同字段与相同轨道再次入库 -> metadataChanged 必须为 false，updated_at 绝对不变
        GxrcJobEntity identical = new GxrcJobEntity();
        identical.setExternalJobId(guid);
        identical.setJobName("电商运营主管");
        identical.setCompanyName("广西真实科技有限公司");
        identical.setEnterpriseGuid(entGuid);
        identical.setNumericEnterpriseId("8899");
        identical.setLocation("南宁市·青秀区");
        identical.setDegree("本科");
        identical.setExperience("3年");
        var outSame = svc.upsertJob(identical, false, List.of(11L), "国内电商运营");
        assertFalse(outSame.insertedNew());
        assertFalse(outSame.metadataChanged(), "完全没变化的岗位复扫不得返回 metadataChanged=true");
        assertEquals(originalUpdatedAt, outSame.entity().getUpdatedAt());

        // 3. R2：非详情复扫传南宁市·江南区（2, 232）与桂林市·秀峰区（3, 238）-> 地区与编码三元组整体保持一致，不拆半写入
        GxrcJobEntity jiangnan = new GxrcJobEntity();
        jiangnan.setExternalJobId(guid);
        jiangnan.setCompanyName("广西真实科技有限公司");
        jiangnan.setEnterpriseGuid(entGuid);
        jiangnan.setLocation("南宁市·江南区");
        jiangnan.setCityCode("2");
        jiangnan.setDistrictCode("232");
        var outJn = svc.upsertJob(jiangnan, false, List.of(11L), "国内电商运营");
        assertEquals("南宁市·青秀区", outJn.entity().getLocation());
        assertEquals("2", outJn.entity().getCityCode());
        assertEquals("230", outJn.entity().getDistrictCode(), "非详情换区不得单独把区县码改成江南区 232");
        assertFalse(outJn.metadataChanged());

        GxrcJobEntity guilinDistrict = new GxrcJobEntity();
        guilinDistrict.setExternalJobId(guid);
        guilinDistrict.setCompanyName("广西真实科技有限公司");
        guilinDistrict.setEnterpriseGuid(entGuid);
        guilinDistrict.setLocation("桂林市·秀峰区");
        guilinDistrict.setCityCode("3");
        guilinDistrict.setDistrictCode("238");
        var outGlNonDetail = svc.upsertJob(guilinDistrict, false, List.of(11L), "国内电商运营");
        assertEquals("南宁市·青秀区", outGlNonDetail.entity().getLocation());
        assertEquals("2", outGlNonDetail.entity().getCityCode(), "非详情跨城不得单独把城市码改成桂林 3");
        assertEquals("230", outGlNonDetail.entity().getDistrictCode(), "非详情跨城不得单独把区县码改成秀峰区 238");

        // 详情核实换城到桂林市·秀峰区 -> 原子三元组一起更新
        guilinDistrict.setJobDescription("完整详情 JD 内容");
        var outGlDetail = svc.upsertJob(guilinDistrict, true, List.of(11L), "国内电商运营");
        assertEquals("桂林市·秀峰区", outGlDetail.entity().getLocation());
        assertEquals("3", outGlDetail.entity().getCityCode());
        assertEquals("238", outGlDetail.entity().getDistrictCode());
        assertTrue(outGlDetail.metadataChanged());

        // 详情核实降级为市级「桂林市」（无区县）-> 同步清空旧 district_code，严禁残留 238
        GxrcJobEntity guilinCityOnly = new GxrcJobEntity();
        guilinCityOnly.setExternalJobId(guid);
        guilinCityOnly.setCompanyName("广西真实科技有限公司");
        guilinCityOnly.setEnterpriseGuid(entGuid);
        guilinCityOnly.setLocation("桂林市");
        guilinCityOnly.setJobDescription("完整详情 JD 内容");
        var outGlCity = svc.upsertJob(guilinCityOnly, true, List.of(11L), "国内电商运营");
        assertEquals("桂林市", outGlCity.entity().getLocation());
        assertEquals("3", outGlCity.entity().getCityCode());
        assertNull(outGlCity.entity().getDistrictCode(), "切换为市级无区县地址时必须同步清空旧区县码 238");
        assertTrue(outGlCity.metadataChanged());

        // 4. R5：占位公司名与无企业标识的低可信名称绝不能覆盖真实企业名
        for (String lowTrustName : List.of("未知公司", "保密", "某***科技公司", "某科技公司")) {
            GxrcJobEntity badComp = new GxrcJobEntity();
            badComp.setExternalJobId(guid);
            badComp.setCompanyName(lowTrustName);
            badComp.setLocation("桂林市");
            var outBad = svc.upsertJob(badComp, false, List.of(11L), "国内电商运营");
            assertEquals("广西真实科技有限公司", outBad.entity().getCompanyName(),
                    "占位/脱敏名「" + lowTrustName + "」绝不能覆盖可信企业名");
            assertFalse(outBad.metadataChanged());
        }
        GxrcJobEntity idlessComp = new GxrcJobEntity();
        idlessComp.setExternalJobId(guid);
        idlessComp.setCompanyName("疑似错抓他司名");
        idlessComp.setLocation("桂林市");
        var outIdless = svc.upsertJob(idlessComp, false, List.of(11L), "国内电商运营");
        assertEquals("广西真实科技有限公司", outIdless.entity().getCompanyName(),
                "缺少企业 GUID 和数字 ID 的非详情文本不得覆盖已有标识核验的企业名");
        assertEquals(originalUpdatedAt, outIdless.entity().getUpdatedAt());
    }

    @Test
    @SuppressWarnings("unchecked")
    void reworkR3FairMultiQueryR4UnequalWeightsHardCapDeepTruncationAndR6NoRedundantRescore() {
        // 1. R4a：非等权（4:1:1）每轨上限 60 -> 实际分配 60 / 15 / 15，高权轨绝不突破每轨硬上限；等权 1:1:1 仍为 60 / 60 / 60
        JobTrackService wTrackSvc = mock(JobTrackService.class);
        JobTrackEntity wt1 = makeTrack(11L, "主攻轨", 4);
        JobTrackEntity wt2 = makeTrack(37L, "副轨A", 1);
        JobTrackEntity wt3 = makeTrack(38L, "副轨B", 1);
        when(wTrackSvc.listEnabledTracksForPlatform(ScoringModels.PLATFORM_GXRC)).thenReturn(List.of(wt1, wt2, wt3));
        when(wTrackSvc.getProfileForTrack(anyLong())).thenReturn(ScoringModels.PreferenceProfileDto.builder().homeCity("南宁市").build());
        GxrcCollector wCollector = new GxrcCollector();
        wCollector.setDependenciesForTesting(null, null, null, null, null, null, wTrackSvc, null);
        var unequalPlans = wCollector.buildExecutionPlansWithPerTrackCap(
                GxrcConfigDto.builder().enableKeywordSearch(true).targetCities(List.of("2")).build(),
                null, 60, 30, List.of());
        assertEquals(3, unequalPlans.size());
        assertEquals(60, unequalPlans.get(0).scanBudget(), "权重 4 的轨道必须封顶在每轨上限 60，绝不能放大成 120");
        assertEquals(15, unequalPlans.get(1).scanBudget());
        assertEquals(15, unequalPlans.get(2).scanBudget());

        wt1.setQuotaWeight(1);
        var equalPlans = wCollector.buildExecutionPlansWithPerTrackCap(
                GxrcConfigDto.builder().enableKeywordSearch(true).targetCities(List.of("2")).build(),
                null, 60, 30, List.of());
        assertEquals(List.of(60, 60, 60), equalPlans.stream().map(GxrcCollector.TrackExecutionPlan::scanBudget).toList());

        // 2. R3 + R6：单轨含官方分类 15931 + 方向词「天猫运营」+ 平台自定义词「独立站运营」连续两轮快扫，
        //    三类查询每轮全部执行且都不饿死；第二轮全老岗无变化时不触发任何无效 rescoreJob
        var browser = mock(com.zeqi.worker.manager.PlaywrightManager.class);
        var page = mock(com.microsoft.playwright.Page.class);
        var dbSvc = mock(GxrcService.class);
        var trackSvc = mock(JobTrackService.class);
        var expSvc = mock(com.zeqi.application.scoring.service.PlatformExpectationService.class);
        var scorer = mock(com.zeqi.application.scoring.service.PreScreenScoringService.class);
        var prefSvc = mock(com.zeqi.application.scoring.service.PreferenceProfileService.class);
        when(prefSvc.getOrCreateActiveProfile()).thenReturn(ScoringModels.PreferenceProfileDto.builder().homeCity("南宁市").build());

        JobTrackEntity trk = makeTrack(37L, "电商运营经理/主管", 1);
        trk.setSearchKeywordsJson("[\"电商运营经理/主管\",\"天猫运营\"]");
        when(trackSvc.listEnabledTracksForPlatform(ScoringModels.PLATFORM_GXRC)).thenReturn(List.of(trk));
        when(trackSvc.resolveExecutionTracks(ScoringModels.PLATFORM_GXRC, 37L)).thenReturn(List.of(trk));
        when(trackSvc.getProfileForTrack(37L)).thenReturn(ScoringModels.PreferenceProfileDto.builder().homeCity("南宁市").build());

        var b1 = new com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity();
        b1.setTrackId(37L);
        b1.setPositionCode("15931");
        b1.setPositionName("电商运营经理/主管");
        b1.setExpectId("gxrc:acct:1:15931:南宁市");
        b1.setExpectLabel("电商运营经理/主管 · 南宁市");
        when(expSvc.listActiveBindingsForExecution(eq(ScoringModels.PLATFORM_GXRC), isNull())).thenReturn(List.of(b1));
        when(browser.ensureLoggedInOrWake(ScoringModels.PLATFORM_GXRC)).thenReturn(true);
        when(browser.callWithScanTab(eq(ScoringModels.PLATFORM_GXRC), any(), any())).thenAnswer(inv -> {
            java.util.function.Function<com.microsoft.playwright.Page, GxrcCollector.CollectionResult> fn = inv.getArgument(1);
            return fn.apply(page);
        });
        when(page.url()).thenReturn("https://s.gxrc.com/");
        when(dbSvc.getConfig()).thenReturn(GxrcConfigDto.builder()
                .enableKeywordSearch(true).enableExpectFeed(false)
                .targetCities(List.of("2")).keywords(List.of("独立站运营"))
                .monitorMaxScan(6).fullMaxScan(6).maxJobsPerKeyword(6)
                .detailBudgetPerRun(0).dailyDetailBudget(0).build());
        when(dbSvc.verifyOrRecordAccountFingerprint("10001")).thenReturn(
                new GxrcService.AccountGuardResult(GxrcService.AccountGuardStatus.MATCHED, "fp1", "ok"));

        Map<String, GxrcJobEntity> dbStore = new LinkedHashMap<>();
        var idGen = new java.util.concurrent.atomic.AtomicLong(1);
        when(dbSvc.findByJobKey(anyString())).thenAnswer(inv -> dbStore.get(inv.getArgument(0)));
        when(dbSvc.upsertJob(any(), anyBoolean(), anyBoolean(), anyList(), any())).thenAnswer(inv -> {
            GxrcJobEntity incoming = inv.getArgument(0);
            GxrcJobEntity prev = dbStore.get(incoming.getJobKey());
            if (prev == null) {
                incoming.setId(idGen.getAndIncrement());
                incoming.setTrackIdsJson("[37]");
                dbStore.put(incoming.getJobKey(), incoming);
                return new GxrcService.UpsertOutcome(incoming, true, true);
            }
            return new GxrcService.UpsertOutcome(prev, false, false);
        });

        List<String> runPayloads = new ArrayList<>();
        when(page.evaluate(anyString(), any())).thenAnswer(inv -> {
            Object arg = inv.getArgument(1);
            if (arg instanceof String u && u.contains("/api/User/Identity")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", u, "body", "{\"code\":1,\"data\":{\"jobSeekerID\":10001}}");
            }
            String reqJson = String.valueOf(((List<?>) arg).get(1));
            runPayloads.add(reqJson);
            JSONObject q = new JSONObject(reqJson);
            String kw = q.optString("keyword", "");
            JSONArray caree = q.optJSONArray("positionCaree");
            String prefix = (caree != null && caree.length() > 0) ? "aa" : ("天猫运营".equals(kw) ? "bb" : "cc");
            JSONArray items = new JSONArray();
            for (int i = 1; i <= 5; i++) {
                items.put(new JSONObject()
                        .put("recordType", 0)
                        .put("positionGuid", prefix.repeat(15) + String.format("%02d", i))
                        .put("positionName", (kw.isEmpty() ? "分类岗" : kw) + i)
                        .put("enterpriseName", "真实企业" + prefix + i)
                        .put("workPlace", "南宁市·青秀区"));
            }
            return Map.of("ok", true, "statusCode", 200, "finalUrl", GxrcCollector.SEARCH_API_URL,
                    "body", new JSONObject().put("code", 1).put("data", new JSONObject()
                            .put("pageIndex", 1).put("totalPages", 1).put("hasNextPages", false).put("items", items)).toString());
        });

        GxrcCollector multiCollector = new GxrcCollector();
        multiCollector.setDependenciesForTesting(browser, dbSvc, null, null, scorer, prefSvc, trackSvc, null);
        multiCollector.setPlatformExpectationServiceForTesting(expSvc);

        // 第 1 轮快扫：3 类查询（15931、天猫运营、独立站运营）应全部执行，各自拿 2 岗共 6 岗
        var r1 = multiCollector.executeCollection(null, false, () -> false, null);
        assertEquals(6, r1.getNewJobCount());
        assertEquals(3, runPayloads.size(), "第 1 轮应依次执行分类、方向词、平台词 3 组查询");
        assertTrue(runPayloads.get(0).contains("\"positionCaree\":[15931]"));
        assertTrue(runPayloads.get(1).contains("\"keyword\":\"天猫运营\""));
        assertTrue(runPayloads.get(2).contains("\"keyword\":\"独立站运营\""));
        verify(scorer, times(6)).rescoreJob(eq(ScoringModels.PLATFORM_GXRC), anyLong(), any());

        // 第 2 轮快扫：3 类查询再次全部执行；因全是无变化老岗，rescoreJob 新增调用必须为 0！
        runPayloads.clear();
        clearInvocations(scorer);
        var r2 = multiCollector.executeCollection(null, false, () -> false, null);
        assertEquals(0, r2.getNewJobCount());
        assertEquals(3, runPayloads.size(), "第 2 轮三类查询仍应全部执行，不被分类查询饿死");
        verify(scorer, never()).rescoreJob(eq(ScoringModels.PLATFORM_GXRC), anyLong(), any());

        // 3. R4b：深度建库撞 6 页安全上限且官网仍有第 7-8 页 -> 第 1 轮诚实返回 partial=true，第 2 轮自动从第 7 页续扫并完结（partial=false）
        when(dbSvc.getConfig()).thenReturn(GxrcConfigDto.builder()
                .enableKeywordSearch(true).enableExpectFeed(false)
                .targetCities(List.of("2")).keywords(List.of())
                .monitorMaxScan(2).fullMaxScan(4).maxJobsPerKeyword(2)
                .detailBudgetPerRun(0).dailyDetailBudget(0).build());
        trk.setSearchKeywordsJson("[\"电商运营经理/主管\"]");
        dbStore.clear();
        for (int p = 1; p <= 6; p++) {
            GxrcJobEntity old = new GxrcJobEntity();
            old.setId((long) (1000 + p));
            String g = String.format("000000000000000000000000000000%02d", p);
            old.setJobKey("gxrc:" + g);
            old.setTrackIdsJson("[37]");
            old.setJdComplete(1);
            old.setJobDescription("历史老岗");
            dbStore.put("gxrc:" + g, old);
        }
        List<Integer> deepPagesRequested = new ArrayList<>();
        doAnswer(inv -> {
            Object arg = inv.getArgument(1);
            if (arg instanceof String u && u.contains("/api/User/Identity")) {
                return Map.of("ok", true, "statusCode", 200, "finalUrl", u, "body", "{\"code\":1,\"data\":{\"jobSeekerID\":10001}}");
            }
            int p = new JSONObject(String.valueOf(((List<?>) arg).get(1))).getInt("page");
            deepPagesRequested.add(p);
            String g = String.format("000000000000000000000000000000%02d", p);
            JSONArray items = new JSONArray().put(new JSONObject()
                    .put("recordType", 0).put("positionGuid", g)
                    .put("positionName", "深度第" + p + "页岗位").put("enterpriseName", "真实公司" + p).put("workPlace", "南宁市·青秀区"));
            return Map.of("ok", true, "statusCode", 200, "finalUrl", GxrcCollector.SEARCH_API_URL,
                    "body", new JSONObject().put("code", 1).put("data", new JSONObject()
                            .put("pageIndex", p).put("totalPages", 8).put("hasNextPages", p < 8).put("items", items)).toString());
        }).when(page).evaluate(anyString(), any());

        var deepRound1 = multiCollector.executeCollection(null, true, () -> false, null);
        assertEquals(List.of(1, 2, 3, 4, 5, 6), deepPagesRequested, "深度第 1 轮应翻满单轮安全页数上限 6 页");
        assertTrue(deepRound1.isPartial(), "官网仍有第 7-8 页未扫完时，深度建库必须返回 partial=true，绝不谎报采集完成");
        assertTrue(deepRound1.getSummaryMessage().contains("安全翻页上限"));
        assertEquals(0, deepRound1.getNewJobCount());

        deepPagesRequested.clear();
        var deepRound2 = multiCollector.executeCollection(null, true, () -> false, null);
        assertEquals(List.of(7, 8), deepPagesRequested, "再次触发深度建库应自动从第 7 页续扫而非重刷前 6 页");
        assertFalse(deepRound2.isPartial(), "翻完最后一页后应恢复 partial=false");
        assertEquals(2, deepRound2.getNewJobCount(), "第 7、8 页历史新岗应成功入库");
    }

    private static JobTrackEntity makeTrack(Long id, String name, int quotaWeight) {
        JobTrackEntity t = new JobTrackEntity();
        t.setId(id);
        t.setName(name);
        t.setEnabled(1);
        t.setQuotaWeight(quotaWeight);
        t.setPlatformsJson("[\"gxrc\"]");
        t.setSearchKeywordsJson("[\"开发\"]");
        return t;
    }

    private static List<String> toStringList(JSONArray arr) {
        List<String> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) out.add(arr.getString(i));
        return out;
    }

    private static List<Integer> toIntList(JSONArray arr) {
        List<Integer> out = new ArrayList<>();
        for (int i = 0; i < arr.length(); i++) out.add(arr.getInt(i));
        return out;
    }
}
