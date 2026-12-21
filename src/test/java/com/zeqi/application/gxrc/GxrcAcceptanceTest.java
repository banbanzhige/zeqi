package com.zeqi.application.gxrc;

import com.microsoft.playwright.Page;
import com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto;
import com.zeqi.application.gxrc.entity.GxrcJobEntity;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.FavoriteListFetchResult;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.scoring.service.PlatformSyncSession;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import com.zeqi.worker.gxrc.*;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.*;
import java.util.function.Function;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class GxrcAcceptanceTest {
    private static final String GUID = "1".repeat(32);

    private static Map<String, Object> response(String url, int status, String body) {
        return Map.of("ok", status == 200, "statusCode", status, "finalUrl", url, "body", body);
    }

    @Test void conflictingDefaultAndIncompleteResumeAreNotSelected() {
        String rows = "{code:1,data:{resumeList:[{resumeId:101,isDefault:false},{resumeId:202,isDefault:true,resumeState:0}]}}";
        for (String id : List.of("101", "202")) {
            var choice = GxrcPlatformResumeProvider.selectTargetResume(rows, id);
            assertNull(choice.resumeId());
            assertNotNull(choice.conflictMessage());
        }
    }

    @Test void emptyRecommendationIsValidOnlyWithSuccessAndExplicitNullOrArray() {
        for (String data : List.of("null", "[]")) {
            var result = GxrcCollector.parseRecommendResponse("{code:1,data:" + data + "}");
            assertTrue(result.validResponse());
            assertTrue(result.items().isEmpty());
        }
        assertFalse(GxrcCollector.parseRecommendResponse("{code:1}").validResponse());
        assertFalse(GxrcCollector.parseRecommendResponse("{code:0,data:null}").validResponse());
    }

    @Test void lateFailuresAndReadCountsCannotOverwriteAnotherAccountsSyncState() {
        var stale = PlatformSyncSession.capture("gxrc");
        var boss = PlatformSyncSession.capture("boss");
        PlatformSyncSession.invalidate("gxrc");
        assertTrue(boss.current());
        var intents = mock(com.zeqi.application.scoring.mapper.PlatformExpectationSyncStateMapper.class);
        var expectations = new com.zeqi.application.scoring.service.PlatformExpectationService(null, intents);
        ReflectionTestUtils.invokeMethod(expectations, "recordSyncFailure", stale, "gxrc", "ERROR", "旧账号");
        var counts = mock(com.zeqi.application.scoring.mapper.PlatformCommSyncStateMapper.class);
        var comm = new PlatformCommSyncService(null, counts, null, null);
        ReflectionTestUtils.invokeMethod(comm, "saveSyncState", stale, "gxrc", null, "SUCCESS", "旧账号",
                12, 8, 1, 2, java.time.LocalDateTime.now(), true);
        verifyNoInteractions(intents, counts);
    }

    @Test void contradictoryCareerIsNotAuthoritative() {
        for (String data : List.of("{}", "null")) {
            var r = GxrcPlatformFeedProvider.parseCareerExpectations("{code:1,data:" + data + "}",
                    "{code:1,data:{isExpectCareer:true}}", "scope", "1");
            assertFalse(r.complete());
        }
    }

    @Test void filteredFavoritesNeverClearLocalSnapshot() {
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://my.gxrc.com/");
        when(page.evaluate(anyString(), any())).thenAnswer(inv -> {
            String url = inv.getArgument(1);
            return response(url, 200, url.contains("/my/info") ? "{code:1,data:{jobSeekerID:101}}"
                    : "{code:1,data:{pageIndex:1,totalPages:3,totalCount:40,hasNextPages:true,items:[{positionGuid:'bad',positionName:'abc'}]}}");
        });
        FavoriteListFetchResult result = ReflectionTestUtils.invokeMethod(
                new GxrcPlatformFeedProvider(null), "fetchFavoritesInTab", page);
        assertNotNull(result);
        assertFalse(result.confirmedApiOk());
    }

    @Test void favoritesUsePageCountsWhenTheOptionalFlagIsAbsent() {
        for (boolean flag : List.of(false, true)) {
            Page page = mock(Page.class);
            when(page.url()).thenReturn("https://my.gxrc.com/");
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            when(page.evaluate(anyString(), any())).thenAnswer(inv -> {
                String url = inv.getArgument(1);
                if (url.contains("/my/info")) return response(url, 200, "{code:1,data:{jobSeekerID:101}}");
                int n = calls.incrementAndGet();
                var data = new JSONObject().put("pageIndex", n).put("totalPages", 2).put("totalCount", 2)
                        .put("items", new JSONArray().put(new JSONObject().put("positionGuid", String.valueOf(n).repeat(32))
                                .put("positionName", "测试")));
                if (flag) data.put("hasNextPages", n == 1);
                return response(url, 200, new JSONObject().put("code", 1).put("data", data).toString());
            });
            FavoriteListFetchResult result = ReflectionTestUtils.invokeMethod(
                    new GxrcPlatformFeedProvider(null), "fetchFavoritesInTab", page);
            assertNotNull(result);
            assertEquals(2, calls.get());
            assertTrue(result.confirmedApiOk());
            assertFalse(result.truncated());
        }
    }

    @Test void unrelatedDraftAndAttachmentDoNotBlockVerifiedDefault() {
        String valid = "{resumeId:101,isDefault:true,resumeState:2,resumeGuid:'" + GUID + "'}";
        for (String extra : List.of("{resumeId:202,resumeState:0}", "{isAttachment:true,attachmentCount:1}")) {
            var selection = GxrcPlatformResumeProvider.selectTargetResume(
                    "{code:1,data:{resumeList:[" + valid + "," + extra + "]}}", "101");
            assertEquals("101", selection.resumeId());
            assertNull(selection.conflictMessage());
        }
    }

    @Test void districtSelectionNeverExpandsSilently() {
        var loc = GxrcDictionaries.resolveSearchLocations(List.of("桂林"), List.of("秀峰区"));
        assertEquals(List.of("238"), loc.businessDistinctCodes());
        assertTrue(loc.workPlaceCodes().isEmpty());
        assertFalse(GxrcDictionaries.resolveSearchLocations(List.of("桂林"), List.of("不存在区")).hasValidTarget());
        assertFalse(GxrcDictionaries.resolveSearchLocations(List.of("桂林"), List.of("青秀区")).hasValidTarget());
        assertFalse(GxrcDictionaries.resolveSearchLocations(List.of("3"), List.of("230")).hasValidTarget());
        var mixed = GxrcDictionaries.resolvePickerLocations(List.of("3"), List.of("230"));
        assertEquals(mixed.toQuerySlices(), GxrcDictionaries.resolvePickerLocations(List.of("桂林"), List.of("青秀区")).toQuerySlices());
        assertEquals(List.of(3), mixed.workPlaceCodes());
        assertEquals(List.of("230"), mixed.businessDistinctCodes());
        assertEquals(2, mixed.toQuerySlices().size());
        assertEquals(14, GxrcDictionaries.listCities().stream().filter(c -> !c.districts().isEmpty()).count());
        assertEquals(113, GxrcDictionaries.listCities().stream().mapToInt(c -> c.districts().size()).sum());
    }

    @Test void appliedSignalsSurviveConversionAndConflictCannotRestoreMapPoint() {
        var card = GxrcCollector.parseSearchResponse("{code:1,data:{items:[{positionGuid:'"+GUID
                +"',positionName:'a',enterpriseName:'b',isDeliver:true,isCollection:true,workPropertyID:915,"
                +"isReceiveGraduate:true,positionZoomX:108.36,positionZoomY:22.83,workPlace:'青秀区'}]}}","南宁")
                .getItems().getFirst();
        var detail = GxrcCollector.parseDetailPageHtml("<input id='mapboxHiddenLongitude' value='109.10'>"
                +"<input id='mapboxHiddenLatitude' value='22.85'><pre id='examineSensitiveWordsContent'>jd</pre>",
                card.getSourceUrl(),108.36,22.83,"南宁市");
        GxrcJobEntity entity = ReflectionTestUtils.invokeMethod(GxrcCollector.class,"toEntity",card,detail);
        assertNotNull(entity);
        assertAll(() -> assertEquals("已投递",entity.getDeliveryStatus()),
                () -> assertEquals(1,entity.getDeliveredAtUnknown()),
                () -> assertEquals(1,entity.getIsPlatformFavorite()),
                () -> assertNotEquals("CAMPUS",entity.getRecruitmentType()),
                () -> assertNull(entity.getLongitude()));
    }

    @Test void newestApplicationWinsEvenWithOlderRejection() {
        String older = "{\"positionGuid\":\""+GUID+"\",\"deliveryID\":10,\"statusType\":5,\"statusTime\":\"2026-01-01 09:00\"}";
        String newer = "{\"positionGuid\":\""+GUID+"\",\"deliveryID\":11,\"statusType\":0,\"statusTime\":\"2026-02-01 11:00\"}";
        for (String rows : List.of(older+","+newer, newer+","+older)) {
            var hist = PlaywrightPlatformCommFetcher.parseGxrcDeliveryPageJson(
                    "{\"code\":1,\"data\":{\"items\":["+rows+"]}}","QA",new HashSet<>());
            assertEquals(PlatformCommSyncService.COMM_APPLIED, hist.items().getFirst().commStatus());
        }
    }

    @Test void verifyDetailIdentityAndSeparateContactFromWorkplace() {
        var selection = GxrcPlatformResumeProvider.selectTargetResume(
                "{code:1,data:{resumeList:[{resumeId:101,resumeGuid:'" + GUID + "',resumeState:2,isDefault:true}]}}", "101");
        assertTrue(GxrcPlatformResumeProvider.matchesResumeDetail(selection,
                "{code:1,data:{resumeGuid:'" + GUID + "',career:{resumeId:101}}}"));
        assertFalse(GxrcPlatformResumeProvider.matchesResumeDetail(selection,
                "{code:1,data:{resumeGuid:'" + GUID + "',career:{resumeId:102}}}"));
        assertFalse(GxrcPlatformResumeProvider.matchesResumeDetail(selection, "{code:1,data:{resumeGuid:'bad'}}"));
        var detail = GxrcCollector.parseDetailPageHtml("""
                <p class="detail">南宁市|学历本科|经验3年|招聘2人</p>
                <div class="contact-info-con con"><p class="requirements">
                <span>专业要求：<label></label></span><span>语言/程度：<label>普通话</label></span></p></div>
                <div class="contact-info-con con"><p>联系地址：<label>示例路一号</label></p></div>
                """, "", null, null, "南宁");
        assertNull(detail.getCompanyAddress());
        assertEquals("示例路一号", detail.getContactAddress());
        assertEquals("3年", detail.getExperience());
        assertEquals("本科", detail.getDegree());
        assertNull(detail.getMajorRequirements());
    }

    @Test void onlyAnExplicitlyEmptyCareerCanRemoveBindings() {
        var result = GxrcPlatformFeedProvider.parseCareerExpectations(
                "{code:1,data:{resumeId:21,expectCareer1:0,expectCareer2:0,expectCareer3:0}}",
                "{code:1,data:{isExpectCareer:false}}", "acct", "21");
        assertTrue(result.complete());
        assertTrue(result.expectations().isEmpty());
        assertFalse(GxrcPlatformFeedProvider.parseCareerExpectations(
                "{code:1,data:{resumeId:22,expectCareer1:20}}", null, "acct", "21").validPayload());
    }

    @Test void sessionExpiryAndBaselineAreIndependentOfJobCount(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dir.resolve("gxrc-qa.db"));
        var schema = new com.zeqi.application.scoring.service.ScoringSchemaInitializer(ds);
        schema.ensureSchema();
        schema.ensureSchema();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        var service = new GxrcService(null, null, null);
        ReflectionTestUtils.setField(service, "jdbc", jdbc);
        var epoch = PlatformSyncSession.capture("gxrc");
        assertTrue(service.needsScanBaseline("A|1|南宁"));
        service.completeScanBaselines(Set.of("A|1|南宁"), epoch);
        assertFalse(service.needsScanBaseline("A|1|南宁"));
        assertTrue(service.needsScanBaseline("A|2|南宁"));
        assertTrue(service.needsScanBaseline("A|1|桂林"));
        service.invalidateSession();
        assertThrows(IllegalStateException.class, () -> service.completeScanBaselines(Set.of("B"), epoch));
        assertTrue(service.needsScanBaseline("B"));
        assertEquals(1, jdbc.queryForObject("select count(*) from gxrc_scan_baseline", Integer.class));
        assertEquals(0, jdbc.queryForObject("select count(*) from sqlite_master where name='gxrc_delivery_event'", Integer.class));
    }

    @Test void explicitAccountSwitchRoundTripsAndRejectsStaleConfirmation(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dir.resolve("switch.db"));
        new com.zeqi.application.scoring.service.ScoringSchemaInitializer(ds).ensureSchema();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        var service = new com.zeqi.application.gxrc.service.GxrcAccountService(jdbc,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        String a = GxrcService.hashAccountIdentity("101");
        String b = GxrcService.hashAccountIdentity("202");
        jdbc.update("INSERT INTO gxrc_config(id,account_fingerprint,monitor_enabled) VALUES(1,?,1)",a);
        jdbc.update("INSERT INTO gxrc_data(job_key,external_job_id,job_name,company_name,source_url,created_at,is_platform_favorite,delivery_status,updated_at) VALUES('job','ext','岗','公司','url','2026-01-01',1,'已投递','2026-01-02')");
        jdbc.update("INSERT INTO user_resume(title,file_name,file_ext,file_sha256,relative_path,platform_sync_source,target_platform) VALUES('A','a.md','md','hash','file','gxrc','gxrc')");
        jdbc.update("INSERT INTO job_application_tracker(platform,job_key,user_notes) VALUES('gxrc','job','A备注'),('boss','job','不变')");
        jdbc.update("INSERT INTO platform_expectation_binding(platform,expect_id,expect_label,created_at,updated_at) VALUES('gxrc','A','A方向','2026-01-01','2026-01-01')");
        // 即使归档表意外残留旧快照，再次归档也应通过 INSERT OR REPLACE 安全覆盖而不冲突。
        jdbc.update("INSERT INTO gxrc_account_state(owner,kind,rows_json) VALUES(?,'job_application_tracker','[]')", a);
        var session = PlatformSyncSession.capture("gxrc");
        String token = service.prepare(b,session);
        assertThrows(IllegalStateException.class, () -> service.confirm(token,a));
        assertEquals(a,jdbc.queryForObject("SELECT account_fingerprint FROM gxrc_config",String.class));
        service.confirm(token,b);
        assertFalse(session.current());
        assertEquals(0,jdbc.queryForObject("SELECT monitor_enabled FROM gxrc_config",Integer.class));
        assertEquals("未投递",jdbc.queryForObject("SELECT delivery_status FROM gxrc_data",String.class));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM user_resume WHERE platform_sync_source='gxrc'",Integer.class));
        assertEquals(0,jdbc.queryForObject("SELECT count(*) FROM job_application_tracker WHERE platform='gxrc'",Integer.class));
        jdbc.update("INSERT INTO job_application_tracker(platform,job_key,user_notes) VALUES('gxrc','job','B备注')");
        String back = service.prepare(a,PlatformSyncSession.capture("gxrc"));
        service.confirm(back,a);
        assertEquals("已投递",jdbc.queryForObject("SELECT delivery_status FROM gxrc_data",String.class));
        assertEquals(1,jdbc.queryForObject("SELECT is_platform_favorite FROM gxrc_data",Integer.class));
        assertEquals("2026-01-02",jdbc.queryForObject("SELECT updated_at FROM gxrc_data",String.class));
        assertEquals("gxrc",jdbc.queryForObject("SELECT platform_sync_source FROM user_resume",String.class));
        assertEquals("A备注",jdbc.queryForObject("SELECT user_notes FROM job_application_tracker WHERE platform='gxrc'",String.class));
        assertEquals("不变",jdbc.queryForObject("SELECT user_notes FROM job_application_tracker WHERE platform='boss'",String.class));
        assertEquals("A方向",jdbc.queryForObject("SELECT expect_label FROM platform_expectation_binding",String.class));
        assertThrows(IllegalStateException.class, () -> service.confirm(back,a));
        String again = service.prepare(b,PlatformSyncSession.capture("gxrc"));
        service.confirm(again,b);
        assertEquals("B备注",jdbc.queryForObject("SELECT user_notes FROM job_application_tracker WHERE platform='gxrc'",String.class));
    }

    @Test void failedAccountRestoreRollsBackAllChanges(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dir.resolve("rollback.db"));
        new com.zeqi.application.scoring.service.ScoringSchemaInitializer(ds).ensureSchema();
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        var service = new com.zeqi.application.gxrc.service.GxrcAccountService(jdbc,
                new org.springframework.jdbc.datasource.DataSourceTransactionManager(ds));
        String a = GxrcService.hashAccountIdentity("101");
        String b = GxrcService.hashAccountIdentity("202");
        jdbc.update("INSERT INTO gxrc_config(id,account_fingerprint,monitor_enabled) VALUES(1,?,1)", a);
        jdbc.update("INSERT INTO job_application_tracker(platform,job_key,user_notes) VALUES('gxrc','job','保留')");
        jdbc.update("INSERT INTO gxrc_account_state(owner,kind,rows_json) VALUES(?,'job_application_tracker','invalid')", b);
        var session = PlatformSyncSession.capture("gxrc");
        String token = service.prepare(b, session);
        assertThrows(IllegalStateException.class, () -> service.confirm(token, b));
        assertTrue(session.current());
        assertEquals(a, jdbc.queryForObject("SELECT account_fingerprint FROM gxrc_config", String.class));
        assertEquals(1, jdbc.queryForObject("SELECT monitor_enabled FROM gxrc_config", Integer.class));
        assertEquals("保留", jdbc.queryForObject("SELECT user_notes FROM job_application_tracker", String.class));
        assertEquals(b, jdbc.queryForObject("SELECT owner FROM gxrc_account_state", String.class));
    }

    @Test void legacySnapshotAdoptsNewerApplicationAndDoesNotRegress(@org.junit.jupiter.api.io.TempDir java.nio.file.Path dir) {
        var ds = new org.sqlite.SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + dir.resolve("upgrade.db"));
        new com.zeqi.application.scoring.service.ScoringSchemaInitializer(ds).ensureSchema();
        var cfg = new com.baomidou.mybatisplus.core.MybatisConfiguration();
        cfg.setMapUnderscoreToCamelCase(true);
        var mapperType = com.zeqi.application.scoring.mapper.PlatformCommSnapshotMapper.class;
        cfg.addMapper(mapperType);
        cfg.setEnvironment(new org.apache.ibatis.mapping.Environment("test",
                new org.mybatis.spring.transaction.SpringManagedTransactionFactory(), ds));
        var mapper = new org.mybatis.spring.SqlSessionTemplate(
                new com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder().build(cfg)).getMapper(mapperType);
        var sync = new PlatformCommSyncService(mapper, null, null, null);
        var service = new GxrcService(null, null, null);
        var jdbc = new org.springframework.jdbc.core.JdbcTemplate(ds);
        ReflectionTestUtils.setField(service, "jdbc", jdbc);
        sync.setGxrcServiceForTesting(service);
        for (String id : List.of("", "11", "10", "11")) {
            boolean newer = "11".equals(id);
            String date = newer ? "2026-02-01" : "2026-01-01";
            String state = newer ? "APPLIED" : "REJECTED";
            var item = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                    "gxrc", "gxrc:del:scope:" + GUID, "gxrc:" + GUID, "示例", "岗位", null, null, null,
                    state, state, 0, state, false, java.time.LocalDate.parse(date).atStartOfDay(),
                    "投递日期 " + date, null, "GXRC_DELIVERY", "NONE", id.isEmpty() ? null : id);
            var batch = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommBatch(
                    "gxrc", "SUCCESS", "OK", 0, List.of(item));
            sync.ingestPlatformBatch("gxrc", batch, java.time.LocalDateTime.now());
            if (!id.isEmpty()) {
                assertEquals("APPLIED", jdbc.queryForObject("select comm_status from platform_comm_snapshot",String.class));
                assertEquals("11", jdbc.queryForObject("select delivery_event_id from platform_comm_snapshot",String.class));
            }
        }
        assertEquals(1, jdbc.queryForObject("select count(*) from platform_comm_snapshot", Integer.class));
    }

    @Test void partialHistoryIsNotSuccessAndVisitPaginationIsRead() {
        var pm = mock(PlaywrightManager.class);
        var fetcher = new PlaywrightPlatformCommFetcher(pm);
        for (int status : List.of(200, 401, 429, 500)) {
            var page = mock(Page.class);
            when(page.url()).thenReturn("https://my.gxrc.com/");
            List<String> urls = new ArrayList<>();
            var omitTotal = new java.util.concurrent.atomic.AtomicBoolean();
            when(page.evaluate(anyString(),any())).thenAnswer(inv -> {
                String u = inv.getArgument(1);
                urls.add(u);
                if (u.contains("/my/info")) return response(u,200,"{\"code\":1,\"data\":{\"jobSeekerID\":101}}");
                int n = Integer.parseInt(u.replaceFirst(".*[?&]page=([0-9]+)&.*", "$1"));
                boolean delivery = u.contains("/my/delivery");
                if (delivery && n == 2 && status != 200) return response(u,status,"");
                int lastPage = delivery ? 6 : 2;
                var row = delivery ? new JSONObject().put("deliveryID", n).put("positionGuid",GUID)
                        .put("statusType",n == 1 ? 5 : 0).put("statusTime","2026-02-0"+n+" 09:00")
                        : new JSONObject().put("enterpriseGuid",String.valueOf(n).repeat(32)).put("enterpriseName","企业"+n);
                return response(u,200,new JSONObject().put("code",1).put("data",new JSONObject()
                        .put("pageIndex",n).put("totalPages",omitTotal.get() ? null : lastPage).put("hasNextPages",n < lastPage)
                        .put("items",new JSONArray().put(row))).toString());
            });
            com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommBatch result =
                    ReflectionTestUtils.invokeMethod(fetcher,"fetchGxrcComm",page);
            assertNotNull(result);
            assertEquals(status == 200 ? "SUCCESS" : status == 401 ? "SKIPPED_NOT_LOGGED_IN"
                    : status == 429 ? "RISK_PAUSED" : "PARTIAL", result.status());
            assertEquals(status == 200 ? 3 : 1, result.items().size());
            assertEquals(status == 200 ? 6 : 2, urls.stream().filter(u -> u.contains("/api/my/delivery")).count());
            if (status == 200) assertEquals("6", result.items().getFirst().deliveryEventId());
            assertEquals(status == 200, urls.stream().anyMatch(u -> u.contains("enterprisevisit?page=2")));
            assertTrue(urls.stream().noneMatch(u -> u.contains("/chat/")));
            if (status == 200) {
                for (int n : List.of(2,3,4)) {
                    omitTotal.set(n == 4);
                    urls.clear();
                    com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommBatch recent =
                            ReflectionTestUtils.invokeMethod(fetcher,"fetchGxrcComm",page,true);
                    assertNotNull(recent);
                    assertEquals("SUCCESS", recent.status());
                    assertTrue(recent.message().contains("近期"));
                    assertEquals(2, urls.stream().filter(u -> u.contains("/api/my/delivery")).count());
                    assertTrue(urls.stream().anyMatch(u -> u.contains("delivery?") && u.contains("&page=" + n + "&")));
                }
            }
        }
    }

    private static class Scan {
        final PlaywrightManager browser = mock(PlaywrightManager.class);
        final Page page = mock(Page.class);
        final GxrcService db = mock(GxrcService.class);
        final PlatformCommAutoSyncScheduler comm = mock(PlatformCommAutoSyncScheduler.class);
        final GxrcCollector collector = new GxrcCollector();
        final List<Integer> pages = new ArrayList<>();
        int identityStatus = 200;
        int searchStatus = 200;
        Scan() {
            when(browser.ensureLoggedInOrWake("gxrc")).thenReturn(true);
            when(browser.callWithScanTab(eq("gxrc"), any(), any())).thenAnswer(inv -> {
                Function<Page,GxrcCollector.CollectionResult> fn = inv.getArgument(1);
                return fn.apply(page);
            });
            when(page.url()).thenReturn("https://s.gxrc.com/");
            when(db.verifyOrRecordAccountFingerprint("101")).thenReturn(
                    new GxrcService.AccountGuardResult(GxrcService.AccountGuardStatus.MATCHED,"demo","OK"));
            when(db.getConfig()).thenReturn(GxrcConfigDto.builder().enableKeywordSearch(true).enableExpectFeed(false)
                    .targetCities(List.of("2")).keywords(List.of("demo")).maxJobsPerKeyword(90)
                    .monitorMaxScan(90).detailBudgetPerRun(0).build());
            when(page.evaluate(anyString(),any())).thenAnswer(inv -> {
                Object arg = inv.getArgument(1);
                if (arg instanceof String url) return response(url, identityStatus, "{code:1,data:{jobSeekerID:101}}");
                int n = new JSONObject(String.valueOf(((List<?>)arg).get(1))).getInt("page");
                pages.add(n);
                var items = new JSONArray();
                for(int i=0; i<30; i++) items.put(new JSONObject().put("positionGuid",String.format("%032x",n*100+i))
                        .put("positionName","tester").put("enterpriseName","demo"));
                return response(GxrcCollector.SEARCH_API_URL,searchStatus,new JSONObject().put("code",1)
                        .put("data",new JSONObject().put("pageIndex",n).put("items",items)
                                .put("totalPages",9).put("hasNextPages",true)).toString());
            });
            when(db.upsertJob(any(),anyBoolean(),anyBoolean(),anyList(),any())).thenAnswer(inv -> {
                GxrcJobEntity e=inv.getArgument(0);
                e.setId(1L);
                return new GxrcService.UpsertOutcome(e,true);
            });
            collector.setDependenciesForTesting(browser,db,null,null,null,null,null,null);
            collector.setCommAutoSyncSchedulerForTesting(comm);
        }
        GxrcCollector.CollectionResult run() { return collector.executeCollection(null,false,()->false,null); }
    }

    @Test void scoringAfterTabCloseKeepsAccountAndRejectsOldSessionCompletion() throws Exception {
        var scan = new Scan();
        var coordinator = new PlatformMonitorCoordinator();
        var scorer = mock(PreScreenScoringService.class);
        var tabClosed = new CountDownLatch(1);
        var scoring = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        doAnswer(inv -> {
            Function<Page, ?> collect = inv.getArgument(1);
            try { return collect.apply(scan.page); }
            finally { tabClosed.countDown(); }
        }).when(scan.browser).callWithScanTab(eq("gxrc"), any(), any());
        when(scan.db.getConfig()).thenReturn(GxrcConfigDto.builder().enableKeywordSearch(true).enableExpectFeed(false)
                .targetCities(List.of("2")).keywords(List.of("demo")).maxJobsPerKeyword(1)
                .monitorMaxScan(1).detailBudgetPerRun(0).build());
        when(scorer.rescoreJob(eq("gxrc"), eq(1L), any())).thenAnswer(inv -> {
            scoring.countDown();
            release.await(10, TimeUnit.SECONDS);
            return 1;
        });
        scan.collector.setDependenciesForTesting(scan.browser, scan.db, null, coordinator, scorer, null, null, null);
        var scheduler = new GxrcMonitorScheduler(scan.db, scan.collector);
        scheduler.setDependenciesForTesting(coordinator, null, null, null, null);
        assertTrue(scheduler.runNowAsync(null, "MANUAL"));
        try {
            assertTrue(scoring.await(5, TimeUnit.SECONDS));
            assertEquals(0, tabClosed.getCount());
            assertTrue(coordinator.isAccountBusy("gxrc"));
            assertFalse(coordinator.tryFreezeMaintenance());
            assertNull(coordinator.tryAcquire("gxrc", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP));
            try (var other = coordinator.tryAcquire("wpin", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
                assertNotNull(other);
            }
            PlatformSyncSession.invalidate("gxrc");
        } finally {
            release.countDown();
        }
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (scheduler.isRunning() && System.nanoTime() < deadline) Thread.sleep(10);
        assertFalse(scheduler.isRunning());
        assertFalse(coordinator.hasActiveRuns());
        verify(scan.db, never()).completeScanBaselines(any(), any());
        verifyNoInteractions(scan.comm);
        assertTrue((boolean) scheduler.queueStatus().get("accountMismatchWarning"));
    }

    @Test void everyIncrementalRunStartsAtPageOne() {
        var scan = new Scan();
        scan.run();
        assertEquals(List.of(1,2,3),scan.pages);
        scan.pages.clear();
        scan.run();
        assertEquals(1,scan.pages.getFirst());
    }

    @Test void savedJobsAreScoredAfterStopExpiryOrRepeatedPageButNoSuccessCallbackRuns() {
        for (String scenario : List.of("repeat", "stop", "expired")) {
            boolean stopped = scenario.equals("stop");
            boolean expired = scenario.equals("expired");
            var scan = new Scan();
            doAnswer(inv -> {
                PlatformSyncSession.invalidate("gxrc");
                return null;
            }).when(scan.browser).invalidateGxrcLogin();
            var scorer = mock(com.zeqi.application.scoring.service.PreScreenScoringService.class);
            scan.collector.setDependenciesForTesting(scan.browser,scan.db,null,null,scorer,null,null,null);
            var writes = new java.util.concurrent.atomic.AtomicInteger();
            doAnswer(inv -> {
                GxrcJobEntity row = inv.getArgument(0);
                row.setId((long) writes.incrementAndGet());
                return new GxrcService.UpsertOutcome(row,true);
            }).when(scan.db).upsertJob(any(),anyBoolean(),anyBoolean(),anyList(),any());
            doAnswer(inv -> {
                Object arg = inv.getArgument(1);
                if (arg instanceof String url) return response(url,200,"{code:1,data:{jobSeekerID:101}}");
                int n = new JSONObject(((List<?>)arg).get(1).toString()).getInt("page");
                if (expired && n == 2) return response(GxrcCollector.SEARCH_API_URL, 401, "");
                return response(GxrcCollector.SEARCH_API_URL, 200,
                        "{code:1,data:{pageIndex:"+n+",totalPages:3,hasNextPages:true,items:[{positionGuid:'"
                                +GUID+"',positionName:'示例',enterpriseName:'公司'}]}}");
            }).when(scan.page).evaluate(anyString(),any());
            var result = scan.collector.executeCollection(null,false,()->stopped && writes.get()>0,null);
            assertEquals(1, result.getNewJobCount());
            assertEquals(stopped, result.isStoppedByUser());
            assertEquals(expired, result.isLoginExpired());
            verify(scan.browser, times(expired ? 1 : 0)).invalidateGxrcLogin();
            verify(scorer).rescoreJob(eq("gxrc"),eq(1L),any());
            verifyNoInteractions(scan.comm);
        }
    }

    @Test void isolatedDetailFailurePreservesListAndContinues() {
        var scan = new Scan();
        when(scan.db.getConfig()).thenReturn(GxrcConfigDto.builder().enableKeywordSearch(true).enableExpectFeed(false)
                .targetCities(List.of("2")).keywords(List.of("demo")).maxJobsPerKeyword(2).monitorMaxScan(2)
                .detailBudgetPerRun(2).dailyDetailBudget(10).build());
        Page detail = mock(Page.class);
        when(scan.browser.openBackgroundReadOnlySubTab(eq("gxrc"),anyString())).thenReturn(detail);
        when(scan.db.reserveDetailAttempt(anyInt())).thenReturn(true);
        when(detail.url()).thenReturn("https://www.gxrc.com/");
        var count = new java.util.concurrent.atomic.AtomicInteger();
        when(detail.evaluate(anyString(),any())).thenAnswer(inv -> {
            String url=inv.getArgument(1);
            return response(url,200,count.incrementAndGet()==1 ? "<html>加载中</html>"
                    : "<h1>示例</h1><pre id='examineSensitiveWordsContent'>完整正文</pre>");
        });
        var result=scan.run();
        assertEquals(2,result.getScannedCount());
        assertEquals(1,result.getDetailFetchedCount());
        assertFalse(result.isFailed());
        verify(scan.db,never()).markJobClosedWithoutTouchingUpdatedAt(anyLong());
    }

    @Test void failureDoesNotScheduleCommOrPretendToComplete() {
        var scan = new Scan();
        scan.searchStatus = 500;
        assertFalse(scan.run().getSummaryMessage().contains("采集完成"));
        verifyNoInteractions(scan.comm);
    }

    @Test void limitIsNotLogout() {
        var scan = new Scan();
        scan.identityStatus = 429;
        var r = scan.run();
        assertTrue(r.isRiskPaused());
        assertFalse(r.isLoginExpired());
        verify(scan.browser,never()).invalidateGxrcLogin();
    }

    @Test void stopOrUnavailableTabDoesNotSpendQuota() {
        var scan = new Scan();
        when(scan.db.getConfig()).thenReturn(GxrcConfigDto.builder().targetCities(List.of("2")).keywords(List.of("demo"))
                .monitorMaxScan(1).detailBudgetPerRun(1).dailyDetailBudget(3).enableKeywordSearch(true).enableExpectFeed(false).build());
        var result = scan.collector.executeCollection(null, false, () -> !scan.pages.isEmpty(), null);
        assertTrue(result.isStoppedByUser());
        verifyNoInteractions(scan.comm);
        verify(scan.db, never()).reserveDetailAttempt(anyInt());
        scan.run();
        verify(scan.db, never()).reserveDetailAttempt(anyInt());
    }

    @Test void bothEligibleTracksReceiveTheSameNewJobWithoutRedownloading() {
        var scan = new Scan();
        var tracks = mock(JobTrackService.class);
        var binding1 = new JobTrackEntity();
        binding1.setId(41L);
        binding1.setName("A");
        var binding2 = new JobTrackEntity();
        binding2.setId(42L);
        binding2.setName("B");
        when(tracks.listEnabledTracksForPlatform("gxrc")).thenReturn(List.of(binding1, binding2));
        when(tracks.getProfileForTrack(anyLong())).thenReturn(
                com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto.builder().homeCity("南宁市").build());
        when(scan.db.getConfig()).thenReturn(GxrcConfigDto.builder().targetCities(List.of("2"))
                .keywords(List.of("demo")).monitorMaxScan(2).detailBudgetPerRun(0)
                .enableKeywordSearch(true).enableExpectFeed(false).build());
        scan.collector.setDependenciesForTesting(scan.browser,scan.db,null,null,null,null,tracks,null);
        var result = scan.run();
        assertTrue(result.getNewJobIdsByTrack().get(41L).contains(1L));
        assertTrue(result.getNewJobIdsByTrack().get(42L).contains(1L));
        verify(scan.db, times(2)).upsertJob(any(), anyBoolean(), anyBoolean(), eq(List.of(41L)), eq("demo"));
        verify(scan.db, never()).upsertJob(any(), anyBoolean(), anyBoolean(), eq(List.of(42L)), anyString());
        verify(scan.db, times(2)).attachScanTracks(eq(1L), eq(List.of(42L)), anyString());
        verify(tracks).markTrackRunCompleted(41L);
        verify(tracks).markTrackRunCompleted(42L);
    }

    @Test void cannotScanUnboundTrack() {
        var scan = new Scan();
        var tracks = mock(JobTrackService.class);
        var t = new JobTrackEntity();
        t.setId(42L);
        t.setEnabled(1);
        t.setPlatformsJson("[\"boss\"]");
        when(tracks.getTrackEntityById(42L)).thenReturn(t);
        scan.collector.setDependenciesForTesting(scan.browser,scan.db,null,null,null,null,tracks,null);
        assertTrue(scan.collector.buildExecutionPlans(scan.db.getConfig(),42L,30,1).isEmpty());
    }
}
