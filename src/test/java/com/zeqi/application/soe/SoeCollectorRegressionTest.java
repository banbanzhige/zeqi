package com.zeqi.application.soe;

import com.baomidou.mybatisplus.core.MybatisConfiguration;
import com.baomidou.mybatisplus.core.MybatisSqlSessionFactoryBuilder;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.platform.SoePlatformJobAdapter;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.soe.collector.DayeeWecruitSoeCollector;
import com.zeqi.application.soe.collector.HtmlNoticeAndRssCollector;
import com.zeqi.application.soe.collector.IguopinSoeCollector;
import com.zeqi.application.soe.collector.Ncss24365SoeCollector;
import com.zeqi.application.soe.collector.SoeCollector.CollectedSoeItem;
import com.zeqi.application.soe.collector.SydwGxrcNoticeParser;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.CatalogSourceDef;
import com.zeqi.application.soe.dto.SoeModels.SourceItemView;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.mapper.SoeJobMapper;
import com.zeqi.application.soe.service.SoeCollectionService;
import com.zeqi.application.soe.service.SoeService;
import com.zeqi.application.soe.service.SoeSourceCatalogService;
import com.zeqi.application.soe.service.SoeSourceValidator;
import com.zeqi.application.soe.service.SoeTrackMatcher;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.LocalCacheScope;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentMatchers;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SoeCollectorRegressionTest {
    private final ObjectMapper json = new ObjectMapper();

    @Test
    void rawPageSizeKeepsPaginationAfterEveryFirstPageJobWasFiltered() throws Exception {
        HttpClient iguopin = mock(HttpClient.class);
        HttpClient dayee = mock(HttpClient.class);
        var config = SoeService.defaultConfigDto();
        config.setRecruitmentTypes(List.of(SoeModels.RECRUIT_SOCIAL));
        config.setIguopinMaxScanPerCity(40);
        config.setAtsMaxJobsPerSource(60);
        var igFirst = Map.of("job_id", "ig-campus", "job_name", "技术校招", "company_name", "示例单位", "is_graduates", true);
        var igSecond = Map.of("job_id", "ig-social", "job_name", "会计社招", "company_name", "示例单位");
        var dyFirst = Map.of("postId", "dy-campus", "postName", "技术校招");
        var dySecond = Map.of("postId", "dy-social", "postName", "会计社招");
        var igFirstResponse = jsonResponse(Map.of("code", 200, "data", Map.of("list", Collections.nCopies(20, igFirst))));
        var igSecondResponse = jsonResponse(Map.of("code", 200, "data", Map.of("list", List.of(igSecond))));
        var dyFirstResponse = jsonResponse(Map.of("code", 0, "data", Map.of("pageData", Collections.nCopies(30, dyFirst))));
        var dySecondResponse = jsonResponse(Map.of("code", 0, "data", Map.of("pageData", List.of(dySecond))));
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            String tenant = "SU641234567890abcdef1234";
            transport.when(() -> SoeSourceValidator.parseAndValidateDayeeTenant(tenant)).thenReturn(tenant);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(iguopin), any(HttpRequest.class)))
                    .thenReturn(igFirstResponse, igSecondResponse);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(dayee), any(HttpRequest.class)))
                    .thenReturn(dyFirstResponse, dySecondResponse);

            assertEquals(List.of("iguopin:ig-social"), new IguopinSoeCollector(iguopin).collect(
                    SourceItemView.builder().id("ig").build(), config, List.of("南宁"), List.of(), () -> false)
                    .stream().map(CollectedSoeItem::getJobKey).toList());
            assertEquals(List.of("dayee:" + tenant + ":dy-social"), new DayeeWecruitSoeCollector(dayee).collect(
                    SourceItemView.builder().id("dy").tenant(tenant).build(), config, List.of(), List.of(), () -> false)
                    .stream().map(CollectedSoeItem::getJobKey).toList());
        }
    }

    @Test
    void iguopinSearchFirstPageFiltersExpiredBeforeApplyingLimit() throws Exception {
        HttpClient iguopin = mock(HttpClient.class);
        var expired = Map.of(
                "job_id", "ig-exp-1",
                "job_name", "过期岗位",
                "company_name", "示例单位",
                "end_time", "2020-01-01 00:00:00"
        );
        var active = Map.of(
                "job_id", "ig-ok-2",
                "job_name", "在招岗位",
                "company_name", "示例单位",
                "end_time", "2099-12-31 23:59:59"
        );
        var response = jsonResponse(Map.of("code", 200, "data", Map.of("list", List.of(expired, active))));
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            transport.when(() -> SoeSourceValidator.sendPublic(eq(iguopin), any(HttpRequest.class)))
                    .thenReturn(response);
            List<CollectedSoeItem> items = new IguopinSoeCollector(iguopin).searchFirstPage("岗位", "", 1);
            assertEquals(List.of("iguopin:ig-ok-2"), items.stream().map(CollectedSoeItem::getJobKey).toList(),
                    "limit=1 且首条过期时，必须跳过过期项并返回第二条有效岗位");
        }
    }

    @Test
    void unrecognizedCityMakesNoOutboundRequest() {
        HttpClient http = mock(HttpClient.class);
        var source = SourceItemView.builder().id("local-test").build();
        var config = SoeService.defaultConfigDto();
        List<String> cities = List.of("样例未知城市");
        assertThrows(IllegalArgumentException.class,
                () -> new IguopinSoeCollector(http).collect(source, config, cities, List.of(), () -> false));
        assertThrows(IllegalArgumentException.class,
                () -> new Ncss24365SoeCollector(http).collect(source, config, cities, List.of(), () -> false));
        verifyNoInteractions(http);
    }

    @Test
    void noticesKeepImageTitlesAndExcludeUnselectedRecruitmentTypes() throws Exception {
        String html = """
                <a title="示例物业服务有限公司实习生招聘公告" href="intern.html"><img alt=""></a>
                <a href="campus.html">示例单位 2027 届校园招聘公告</a>
                <a href="social.html">示例单位社会招聘公告</a>
                """;
        URI uri = URI.create("https://example.test/list.html");
        var http = mock(HttpClient.class);
        var config = SoeService.defaultConfigDto();
        config.setRecruitmentTypes(List.of(SoeModels.RECRUIT_INTERN, SoeModels.RECRUIT_SOCIAL));
        var source = SourceItemView.builder().engine(SoeModels.ENGINE_HTML_NOTICE).listUrl(uri.toString()).id("html").build();
        var response = response(200, html, uri, null);
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(uri.toString(), false)).thenReturn(uri);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(http), any(HttpRequest.class))).thenReturn(response);
            var items = new HtmlNoticeAndRssCollector(http).collect(source, config, List.of(), List.of(), () -> false);
            assertEquals(List.of(SoeModels.RECRUIT_INTERN, SoeModels.RECRUIT_SOCIAL),
                    items.stream().map(CollectedSoeItem::getRecruitmentType).toList());
        }
        assertFalse(HtmlNoticeAndRssCollector.isValidRecruitmentNoticeTitle("示例单位物业服务采购招标公告"));
    }

    @Test
    void noticeCardCleanupExtractsCleanTitleExactDateAndRejectsOutcomeNotices() {
        String html = """
                <a href="./202612/t20261223_183709.shtml" title="示例金融集团有限公司总部一般员工公开招聘公告">
                  <div><i>23</i><em>2026.12</em></div>
                  <div><b>示例金融集团有限公司总部一般员工公开招聘公告</b></div>
                </a>
                <a href="./202612/t20261211_183233.shtml">
                  <div><p>11</p><p>2026.12</p></div>
                  <div>示例空港投资有限公司市场化选聘公告</div>
                  <span>查看详情</span>
                </a>
                <a href="./202612/t20261209_36704.shtml">示例化工集团股份有限公司2026年校园招聘公告（免笔试直接面试）</a>
                <a href="./202611/t20261110_181676.shtml">
                  <div><p>10</p><p>2026.11</p></div>
                  <div>示例科技公司招聘拟录用人选公示</div>
                  <span>查看详情</span>
                </a>
                <a href="./202611/t20261105_181506.shtml">
                  <div><p>05</p><p>2026.11</p></div>
                  <div>示例服务公司2026年度秋季校园公开招聘资格审查结果及面试公告</div>
                  <span>查看详情</span>
                </a>
                """;
        var source = SourceItemView.builder()
                .id("demo_soe_notice")
                .name("示例省属国企 · 人才招聘")
                .engine(SoeModels.ENGINE_HTML_NOTICE)
                .province("湖北")
                .build();
        var items = HtmlNoticeAndRssCollector.parseNoticeHtml(html, URI.create("https://example.test/rczp/"), source);
        assertEquals(3, items.size(), "应过滤拟录用人选公示与资格审查结果及面试公告");

        assertEquals("示例金融集团有限公司总部一般员工公开招聘公告", items.get(0).getJobName());
        assertEquals("示例金融集团", items.get(0).getCompanyName());
        assertEquals(LocalDateTime.of(2026, 12, 23, 0, 0), items.get(0).getPublishedAt());

        assertEquals("示例空港投资有限公司市场化选聘公告", items.get(1).getJobName());
        assertEquals("示例空港投资有限公司", items.get(1).getCompanyName());
        assertEquals(LocalDateTime.of(2026, 12, 11, 0, 0), items.get(1).getPublishedAt());

        assertEquals("示例化工集团股份有限公司2026年校园招聘公告（免笔试直接面试）", items.get(2).getJobName());
        assertEquals(LocalDateTime.of(2026, 12, 9, 0, 0), items.get(2).getPublishedAt());
    }

    @Test
    void titleAttrCannotBypassVisibleNegativeNoticeAndPublishDateIgnoresDeadlines() {
        String html = """
                <a href="./202612/n1.html" title="某集团公开招聘公告">某集团公开招聘公告（拟录用人员公示）</a>
                <a href="./202612/n2.html" title="某集团公开招聘公告">某集团公开招聘公告（面试结果公示）</a>
                <a href="./202612/n3.html" title="某集团公开招聘公告（报名截至2026-12-31）">2026-12-10 某集团公开招聘公告</a>
                <a href="./202612/t20261212_1001.shtml" title="某集团社会招聘公告（截止日期：2026-12-31）">某集团社会招聘公告（截止日期：2026-12-31）</a>
                <a href="/notice/1002.html">某集团公开招聘公告（报名截至2026-12-31）</a>
                <a href="/notice/1003.html">某集团2026年12月08日公开招聘公告（2026-12-31截止）</a>
                """;
        var source = SourceItemView.builder()
                .id("demo_soe_guard")
                .name("示例国企 · 招聘")
                .engine(SoeModels.ENGINE_HTML_NOTICE)
                .province("湖北")
                .build();
        var items = HtmlNoticeAndRssCollector.parseNoticeHtml(html, URI.create("https://example.test/rczp/"), source);
        assertEquals(4, items.size(), "title 属性不得绕过可见文本中的拟录用/面试结果负排");

        assertEquals(LocalDateTime.of(2026, 12, 10, 0, 0), items.get(0).getPublishedAt(),
                "卡片发布日期应优先于标题里的报名截止日");
        assertEquals(LocalDateTime.of(2026, 12, 12, 0, 0), items.get(1).getPublishedAt(),
                "URL 发布日期应优先于标题里的截止日期");
        assertEquals("某集团公开招聘公告（报名截至2026-12-31）", items.get(2).getJobName());
        assertNull(items.get(2).getPublishedAt(),
                "仅标题包含报名截止日且无卡片/URL发布日时，不得误把截止日当成发布日");
        assertEquals(LocalDateTime.of(2026, 12, 8, 0, 0), items.get(3).getPublishedAt(),
                "标题同时含发布日与截止日时应仅提取非截止的发布日");
    }

    @Test
    void noticeCardKeepsDeadlineAndFindsPublishDateBeforeAction() {
        String html = """
                <a href="/news/1">某集团公开招聘公告 <span>2026-12-15</span><span>查看详情</span></a>
                <a href="/news/2">某集团公开招聘公告 截止日期： 2026-12-31 <span>阅读全文</span></a>
                <a href="/news/3">某集团公开招聘公告（报名截至2026-12-31） [2026-12-16] 详情</a>
                <a href="/news/4">某集团公开招聘公告 查看详情 2026-12-17</a>
                <a href="/news/5">某集团公开招聘公告 截止日期：（2026-12-31）</a>
                """;
        var items = HtmlNoticeAndRssCollector.parseNoticeHtml(html, URI.create("https://example.test/"), null);
        assertEquals(5, items.size());
        assertEquals("某集团公开招聘公告", items.get(0).getJobName());
        assertEquals(LocalDateTime.of(2026, 12, 15, 0, 0), items.get(0).getPublishedAt());
        assertEquals("某集团公开招聘公告 截止日期： 2026-12-31", items.get(1).getJobName());
        assertNull(items.get(1).getPublishedAt());
        assertEquals("某集团公开招聘公告（报名截至2026-12-31）", items.get(2).getJobName());
        assertEquals(LocalDateTime.of(2026, 12, 16, 0, 0), items.get(2).getPublishedAt());
        assertEquals("某集团公开招聘公告", items.get(3).getJobName());
        assertEquals(LocalDateTime.of(2026, 12, 17, 0, 0), items.get(3).getPublishedAt());
        assertEquals("某集团公开招聘公告 截止日期：（2026-12-31）", items.get(4).getJobName());
        assertNull(items.get(4).getPublishedAt());
    }

    @Test
    void noticeCardUsesSpecificVisibleRecruitmentTypeAndPreservesFullTitle() {
        String html = """
                <a href="/news/1" title="某集团公开招聘公告">某集团2026年校园招聘公告</a>
                <a href="/news/2" title="某集团2026年校园招聘公告">某集团2026年校园招...</a>
                """;
        var items = HtmlNoticeAndRssCollector.parseNoticeHtml(html, URI.create("https://example.test/"), null);
        assertEquals(2, items.size());
        for (var item : items) {
            assertEquals("某集团2026年校园招聘公告", item.getJobName());
            assertEquals(SoeModels.RECRUIT_CAMPUS, item.getRecruitmentType());
        }
    }

    @Test
    void noticeCardRecognizesPublishedRecruitmentResultsWithPersonnelLists() {
        String html = """
                <a href="/news/1" title="某集团公开招聘公告">某集团公开招聘拟录用人员名单公示</a>
                <a href="/news/2">某集团公开招聘拟聘用人选名单公示</a>
                <a href="/news/3">某集团公开招聘工作人员公告</a>
                """;
        var items = HtmlNoticeAndRssCollector.parseNoticeHtml(html, URI.create("https://example.test/"), null);
        assertEquals(1, items.size());
        assertEquals("某集团公开招聘工作人员公告", items.getFirst().getJobName());
    }

    @Test
    void noticeCardStripsHtmlCommentsAndCollectorRejectsHuaweiCloudWaf() throws Exception {
        String commentedCardHtml = """
                <a href="/2127206671364235265/news.shtml">
                  <div class="rqi-right-flex">
                    <!--<div class="rqi-data">-->
                    <!--  <div class="rqi-data-top">30</div>-->
                    <!--  <div>2026-11-30</div>-->
                    <!--</div>-->
                    <div class="rqi-text">
                      <div class="rqi-title">江西省铁路航空投资集团有限公司2027年度第一批校园招聘公告</div>
                      <!--<div class="rqi-content">江西铁航集团2027年度第一批校园招聘公告</div>-->
                    </div>
                    <div class="rqi-data-top">2026-11-30</div>
                  </div>
                </a>
                """;
        var source = SourceItemView.builder()
                .id("jiangxi_jxrag_recruit")
                .name("江西铁航集团 · 招聘专区")
                .engine(SoeModels.ENGINE_HTML_NOTICE)
                .province("江西")
                .build();
        var items = HtmlNoticeAndRssCollector.parseNoticeHtml(
                commentedCardHtml, URI.create("https://www.jxrag.com.cn/1836239160690888706/category.shtml"), source);
        assertEquals(1, items.size());
        assertEquals("江西省铁路航空投资集团有限公司2027年度第一批校园招聘公告", items.getFirst().getJobName());
        assertEquals("江西省铁路航空投资集团", items.getFirst().getCompanyName());
        assertEquals(LocalDateTime.of(2026, 11, 30, 0, 0), items.getFirst().getPublishedAt());

        String wafHtml = """
                <html><head><meta http-equiv="Server" content="HuaweiCloudWAF"></head>
                <body><noscript><h1><strong>Please Enable JavaScript and Cookie.</strong></h1></noscript></body></html>
                """;
        URI wafUri = URI.create("https://example.test/column.shtml");
        var http = mock(HttpClient.class);
        var wafSource = SourceItemView.builder().engine(SoeModels.ENGINE_HTML_NOTICE).listUrl(wafUri.toString()).id("waf").build();
        var wafResp = response(200, wafHtml, wafUri, null);
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(wafUri.toString(), false)).thenReturn(wafUri);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(http), any(HttpRequest.class))).thenReturn(wafResp);
            assertThrows(IllegalStateException.class,
                    () -> new HtmlNoticeAndRssCollector(http).collect(wafSource, SoeService.defaultConfigDto(), List.of(), List.of(), () -> false));
        }
    }

    @Test
    void noticeCardMatchesTrackBySourceIndustry() {
        var source = SourceItemView.builder().id("example").province("湖北").industry("金融服务").build();
        var item = HtmlNoticeAndRssCollector.parseNoticeHtml(
                "<a href='/detail/1'>某集团公开招聘公告</a>", URI.create("https://example.test/"), source).getFirst();
        var track = new JobTrackEntity();
        track.setId(1L);
        track.setEnabled(1);
        track.setSearchKeywordsJson("[\"金融服务\"]");
        var profile = PreferenceProfileDto.builder().homeCity("武汉").build();
        assertEquals(List.of(1L), new SoeTrackMatcher().matchTrackIds(
                item, List.of(track), Map.of(1L, profile), 1L));
    }

    @Test
    void dayeeBusinessErrorIsDifferentFromARealEmptyPage() throws Exception {
        assertThrows(IllegalStateException.class, () -> DayeeWecruitSoeCollector.parsePositionList(
                "{\"code\":500,\"data\":{\"pageData\":[]}}", "unused", null, null));
        assertTrue(DayeeWecruitSoeCollector.parsePositionList(
                "{\"code\":0,\"data\":{\"totalCount\":0,\"pageData\":[]}}", "unused", null, null).isEmpty());
    }

    @Test
    void recruitmentTypeAppliesToNcssAndRss() throws Exception {
        var ncss = mock(HttpClient.class);
        var rss = mock(HttpClient.class);
        URI rssUrl = URI.create("https://example.test/rss");
        var config = SoeService.defaultConfigDto();
        config.setRecruitmentTypes(List.of(SoeModels.RECRUIT_SOCIAL));
        var ncssResult = jsonResponse(Map.of("flag", true, "data", Map.of("list", List.of(
                Map.of("jobId", "campus", "jobName", "示例校园招聘", "recName", "示例国企", "recProperty", "国有企业"),
                Map.of("jobId", "social", "jobName", "示例社会招聘", "recName", "示例国企", "recProperty", "国有企业",
                        "recruitType", "2")))));
        var rssResult = response(200, """
                <rss><channel>
                  <item><title>示例校园招聘公告</title><link>https://example.test/campus</link></item>
                  <item><title>示例社会招聘公告</title><link>https://example.test/social</link></item>
                </channel></rss>
                """, rssUrl, null);
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(rssUrl.toString(), false)).thenReturn(rssUrl);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(ncss), any(HttpRequest.class))).thenReturn(ncssResult);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(rss), any(HttpRequest.class))).thenReturn(rssResult);
            var ncssJobs = new Ncss24365SoeCollector(ncss).collect(SourceItemView.builder().id("ncss").build(),
                    config, List.of("南宁"), List.of(), () -> false);
            var rssJobs = new HtmlNoticeAndRssCollector(rss).collect(SourceItemView.builder().id("rss")
                    .engine(SoeModels.ENGINE_RSS_FEED).listUrl(rssUrl.toString()).build(), config, List.of(), List.of(), () -> false);
            assertEquals(List.of("ncss:social"), ncssJobs.stream().map(CollectedSoeItem::getJobKey).toList());
            assertEquals(List.of("示例社会招聘公告"), rssJobs.stream().map(CollectedSoeItem::getJobName).toList());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void redirectLimitAndValidationAreAppliedBeforeSendingTheNextRequest() throws Exception {
        URI uri = URI.create("https://192.0.2.10/feed");
        HttpClient http = mock(HttpClient.class);
        var request = HttpRequest.newBuilder(uri).GET().build();
        var redirect = response(302, "", uri, "/next");
        var success = response(200, "feed", uri.resolve("/next"), null);
        when(http.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(redirect, success);
        assertEquals("feed", SoeSourceValidator.sendPublic(http, request).body());
        verify(http).send(argThat(req -> req.uri().equals(uri.resolve("/next"))), any());

        reset(http);
        when(http.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(redirect);
        assertThrows(IOException.class, () -> SoeSourceValidator.sendPublic(http, request));
        verify(http, times(6)).send(any(HttpRequest.class), any());

        reset(http);
        var invalidRedirect = response(302, "", uri, "mailto:jobs@example.test");
        when(http.send(any(HttpRequest.class), ArgumentMatchers.<HttpResponse.BodyHandler<String>>any()))
                .thenReturn(invalidRedirect);
        assertThrows(IllegalArgumentException.class, () -> SoeSourceValidator.sendPublic(http, request));
        verify(http).send(any(HttpRequest.class), any());
    }

    @Test
    void directoryRejectsMismatchedOrInsecureOfficialPortal() {
        var catalog = new SoeSourceCatalogService(null, mock(com.zeqi.application.soe.mapper.SoeCatalogOverrideMapper.class));
        String content = """
                {"catalogVersion":"test", "sources":[{"id":"ig","engine":"IGUOPIN"}],
                 "officialPortals":[{"id":"one","name":"示例","officialDomain":"official.example.test","url":"%s"}]}
                """;
        assertThrows(IllegalArgumentException.class, () -> catalog.saveValidatedCatalogOverride(
                content.formatted("https://other.example.test/recruit"), "test"));
        assertThrows(IllegalArgumentException.class, () -> catalog.saveValidatedCatalogOverride(
                content.formatted("http://official.example.test/recruit"), "test"));
        assertDoesNotThrow(() -> catalog.saveValidatedCatalogOverride(
                content.formatted("https://hire.official.example.test/recruit"), "test"));

        String govContent = """
                {"catalogVersion":"test", "sources":[{"id":"ig","engine":"IGUOPIN"}],
                 "officialPortals":[{"id":"gov","name":"政务示例","officialDomain":"job.mohrss.gov.cn","url":"%s"}]}
                """;
        assertDoesNotThrow(() -> catalog.saveValidatedCatalogOverride(
                govContent.formatted("http://job.mohrss.gov.cn/"), "test"));
        assertThrows(IllegalArgumentException.class, () -> catalog.saveValidatedCatalogOverride(
                govContent.formatted("http://job.mohrss.gov.cn.evil.test/"), "test"));
    }

    @Test
    void builtinCatalogPassesRemoteOverrideValidation() throws Exception {
        var catalog = new SoeSourceCatalogService(null, mock(com.zeqi.application.soe.mapper.SoeCatalogOverrideMapper.class));
        var builtin = catalog.loadBuiltinCatalog();
        String rawJson;
        try (var is = new org.springframework.core.io.ClassPathResource(SoeSourceCatalogService.BUILTIN_CATALOG_PATH).getInputStream()) {
            rawJson = new String(is.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        }
        Map<String, Object> summary = assertDoesNotThrow(() -> catalog.saveValidatedCatalogOverride(rawJson, "builtin-self-check"));
        assertEquals(builtin.getSources().size(), summary.get("sourceCount"));
        assertEquals(builtin.getOfficialPortals().size(), summary.get("portalCount"));
    }

    @Test
    void builtinCatalogRegistersSydwGxrcRecruitNextToGuangxiSasac() {
        var catalog = new SoeSourceCatalogService(null, null);
        List<CatalogSourceDef> sources = catalog.loadBuiltinCatalog().getSources();
        int gzwIdx = -1;
        int sydwIdx = -1;
        for (int i = 0; i < sources.size(); i++) {
            if ("gzw_gx_recruit".equals(sources.get(i).getId())) gzwIdx = i;
            if (SydwGxrcNoticeParser.SOURCE_ID.equals(sources.get(i).getId())) sydwIdx = i;
        }
        assertTrue(gzwIdx >= 0, "gzw_gx_recruit must exist");
        assertEquals(gzwIdx + 1, sydwIdx, "sydw_gxrc_recruit must sit immediately next to gzw_gx_recruit");

        CatalogSourceDef sydw = sources.get(sydwIdx);
        assertEquals("广西人才网 · 事业单位招聘报名", sydw.getName());
        assertEquals(SoeModels.ENGINE_HTML_NOTICE, sydw.getEngine());
        assertEquals("L4_OFFICIAL_NOTICE", sydw.getTier());
        assertEquals("广西人才网事业单位频道", sydw.getGroupName());
        assertEquals("机关事业单位", sydw.getCompanyNature());
        assertEquals(SoeModels.TIER_PUBLIC_INSTITUTION, sydw.getCompanyTier());
        assertEquals("全行业", sydw.getIndustry());
        assertEquals("广西", sydw.getProvince());
        assertEquals("sydw.gxrc.com", sydw.getOfficialDomain());
        assertEquals("https://sydw.gxrc.com/", sydw.getHomeUrl());
        assertEquals("https://sydw.gxrc.com/Sydw/0", sydw.getListUrl());
        assertFalse(sydw.isDefaultEnabled());
        assertFalse(sydw.isSupportsKeywordQuery());
    }

    @Test
    void sydwGxrcFirstPage20RowsYields8Active8PublishDatesAndZeroExpired() {
        URI page1Uri = URI.create("https://sydw.gxrc.com/Sydw/0");
        SourceItemView source = sydwSource();
        StringBuilder rows = new StringBuilder();
        // 8 条报名中与 12 条已过期交错分布（16 条 /Sydw/ArticleDetail + 4 条 www.gxrc.com/Article/info?v=...）
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111101", "示例厅直属单位2026年公开招聘工作人员公告", "2026-12-01", true));
        rows.append(sydwRow("报名中", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111102", "2026年广西壮族自治区中小学银龄教师招募公告", "2026-12-19", true));
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111103", "示例学院2026年公开招聘专业技术人员公告", "2026-12-02", true));
        rows.append(sydwRow("报名中", "https://www.gxrc.com/Article/info/22222222-2222-2222-2222-222222222201?v=2026121901", "2026年南宁市某事业单位公开选调工作人员公告", "2026-12-18", true));
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111104", "示例医院2026年度公开招聘工作人员公告", "2026-12-03", true));
        rows.append(sydwRow("报名中", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111105", "广西某研究院2026年度博士后招收公告", "2026-12-18", false));
        rows.append(sydwRow("已过期", "https://www.gxrc.com/Article/info/22222222-2222-2222-2222-222222222202?v=2026120401", "示例中学2026年公开招聘教师公告", "2026-12-04", true));
        rows.append(sydwRow("报名中", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111106", "广西某局2026年度公开招聘工作人员公告（第一批）", "2026-12-17", true));
        rows.append(sydwRow("报名中", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111107", "广西某局2026年度公开招聘工作人员公告（第二批）", "2026-12-17", true));
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111108", "示例中心2026年高层次人才引进公告", "2026-12-05", true));
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111109", "示例馆2026年公开招聘工作人员简章", "2026-12-06", true));
        rows.append(sydwRow("报名中", "https://www.gxrc.com/Article/info/22222222-2222-2222-2222-222222222203?v=2026121602", "广西某高校2026年校园招聘急需紧缺人才公告", "2026-12-16", true));
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111110", "示例所2026年公开招聘公告", "2026-12-07", true));
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111111", "示例院2026年公开招聘公告", "2026-12-08", true));
        rows.append(sydwRow("报名中", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111112", "广西某委直属单位2026年社会招聘公告", "2026-12-15", false));
        rows.append(sydwRow("已过期", "https://www.gxrc.com/Article/info/22222222-2222-2222-2222-222222222204?v=2026120901", "示例学校2026年公开招聘公告", "2026-12-09", true));
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111113", "示例医院2026年人才引进公告", "2026-12-10", true));
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111114", "示例局2026年公开招聘工作人员公告", "2026-12-11", true));
        rows.append(sydwRow("报名中", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111115", "广西某厅2026年公开招聘工作人员补充公告", "2026-12-14", true));
        rows.append(sydwRow("已过期", "/Sydw/ArticleDetail/11111111-1111-1111-1111-111111111116", "示例中心2026年公开招聘工作人员公告", "2026-12-12", true));

        String html = """
                <html><body>
                  <nav><ul>
                    <li><a href="/Sydw/0">广西事业单位公开招聘报名专栏首页</a></li>
                    <li><a href="/Sydw/1">广西事业单位公开招聘拟聘用公示</a></li>
                  </ul></nav>
                  <div id="Newslist"><ul>
                """ + rows + """
                  </ul></div>
                </body></html>
                """;

        List<CollectedSoeItem> activeItems = HtmlNoticeAndRssCollector.parseNoticeHtml(html, page1Uri, source);
        assertEquals(8, activeItems.size(), "20 行首屏应精准收录 8 条报名中公告");
        assertEquals(8, activeItems.stream().map(CollectedSoeItem::getPublishedAt).filter(Objects::nonNull).count(),
                "8 条报名中公告均须解析出同行发布日期");
        assertTrue(activeItems.stream().allMatch(i -> i.getDeadlineAt() == null),
                "列表发布日期绝不可写入 deadlineAt");
        assertTrue(activeItems.stream().allMatch(i -> SydwGxrcNoticeParser.STATUS_ACTIVE_LABEL.equals(i.getRecruitmentStatus())),
                "仅报名中公告可标为在招");
        assertTrue(activeItems.stream().anyMatch(i -> i.getJobName().contains("银龄教师招募")),
                "必须收录银龄教师招募公告");
        assertTrue(activeItems.stream().anyMatch(i -> i.getJobName().contains("公开选调")),
                "必须收录公开选调公告");
        assertTrue(activeItems.stream().anyMatch(i -> i.getJobName().contains("博士后招收")),
                "必须收录博士后招收公告");
        assertEquals(2, activeItems.stream().filter(i -> LocalDateTime.of(2026, 12, 17, 0, 0).equals(i.getPublishedAt())).count(),
                "同日多批次不同 GUID 公告须同时保留");

        CollectedSoeItem wwwArticle = activeItems.stream()
                .filter(i -> i.getJobName().contains("公开选调"))
                .findFirst().orElseThrow();
        assertEquals("https://www.gxrc.com/Article/info/22222222-2222-2222-2222-222222222201?v=2026121901",
                wwwArticle.getJobUrl(), "必须保留带 ?v= 的原始可点击链接");
        assertEquals("www.gxrc.com", wwwArticle.getOfficialDomain());
        assertEquals("notice:sydw_gxrc_recruit:www.gxrc.com:article_info:22222222222222222222222222222201",
                wwwArticle.getJobKey(), "规范身份须由主机 + 路径族 + 32 位小写 GUID 构成且排除 ?v=");

        SydwGxrcNoticeParser.ParsedPage parsed = SydwGxrcNoticeParser.parsePage(html, page1Uri, source, null);
        assertEquals(20, parsed.totalRows());
        assertEquals(8, parsed.activeItems().size());
        assertEquals(12, parsed.expiredItems().size());
        assertTrue(parsed.expiredItems().stream()
                .allMatch(i -> SydwGxrcNoticeParser.STATUS_EXPIRED_LABEL.equals(i.getRecruitmentStatus())
                        && i.getPublishedAt() != null && i.getDeadlineAt() == null),
                "12 条已过期公告必须准确标注过期且不写 deadlineAt");
    }

    @Test
    void sydwGxrcDedupesVolatileQueryParamsPreservesSameDayMultiBatchAndFiltersNoise() {
        URI page1Uri = URI.create("https://sydw.gxrc.com/Sydw/0");
        SourceItemView source = sydwSource();
        String html = """
                <html><body>
                  <div id="Newslist"><ul>
                    %s
                    %s
                    %s
                    %s
                    %s
                    %s
                    %s
                    %s
                    %s
                    %s
                    %s
                  </ul></div>
                </body></html>
                """.formatted(
                // 同一 www 文章，仅 ?v= 与 GUID 大小写/连字符变化 -> 去重为 1 条并保留原始可点链接
                sydwRow("报名中", "https://www.gxrc.com/Article/info/AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEE1?v=1001", "示例单位2026年公开招聘公告", "2026-12-18", true),
                sydwRow("报名中", "https://www.gxrc.com/Article/info/aaaaaaaabbbbccccddddeeeeeeeeeee1?v=9999", "示例单位2026年公开招聘公告", "2026-12-18", true),
                // 同日同标题不同 GUID（不同批次/补充）-> 不误合并，两条保留
                sydwRow("报名中", "/Sydw/ArticleDetail/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee2", "广西某单位2026年公开招聘工作人员公告", "2026-12-18", true),
                sydwRow("报名中", "/Sydw/ArticleDetail/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee3", "广西某单位2026年公开招聘工作人员公告", "2026-12-18", true),
                // 过滤公示 / 成绩 / 取消 / 非报名通知
                sydwRow("报名中", "/Sydw/ArticleDetail/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee4", "广西某局2026年公开招聘拟聘用人员公示", "2026-12-18", true),
                sydwRow("报名中", "/Sydw/ArticleDetail/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee5", "广西某局2026年公开招聘笔试成绩公布", "2026-12-18", true),
                sydwRow("报名中", "/Sydw/ArticleDetail/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee6", "关于取消2026年广西某局部分招聘岗位的公告", "2026-12-18", true),
                sydwRow("报名中", "/Sydw/ArticleDetail/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee7", "广西事业单位招聘报名系统维护升级通知", "2026-12-18", true),
                // 外站非法链接与全零 GUID -> 拒绝
                sydwRow("报名中", "https://evil.example/Sydw/ArticleDetail/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee8", "非法域名2026年公开招聘公告", "2026-12-18", true),
                sydwRow("报名中", "/Sydw/ArticleDetail/00000000-0000-0000-0000-000000000000", "全零GUID2026年公开招聘公告", "2026-12-18", true),
                // 未知状态 -> 不新增也不归入已过期
                sydwRow("待确认", "/Sydw/ArticleDetail/aaaaaaaa-bbbb-cccc-dddd-eeeeeeeeeee9", "状态未知2026年公开招聘公告", "2026-12-18", true)
        );

        SydwGxrcNoticeParser.ParsedPage parsed = SydwGxrcNoticeParser.parsePage(html, page1Uri, source, null);
        assertEquals(3, parsed.activeItems().size(), "易变 ?v= 去重后 + 同日双批次应保留 3 条有效报名中公告");
        assertEquals(0, parsed.expiredItems().size());
        assertEquals(1, parsed.unknownStatusCount());
        assertEquals("https://www.gxrc.com/Article/info/AAAAAAAA-BBBB-CCCC-DDDD-EEEEEEEEEEE1?v=1001",
                parsed.activeItems().get(0).getJobUrl());
        assertEquals("notice:sydw_gxrc_recruit:www.gxrc.com:article_info:aaaaaaaabbbbccccddddeeeeeeeeeee1",
                parsed.activeItems().get(0).getJobKey());
        assertNotEquals(parsed.activeItems().get(1).getJobKey(), parsed.activeItems().get(2).getJobKey());
    }

    @Test
    void sydwGxrcPaginationFetchesPage2PastExpiredItemsAndGuardsDuplicateOrCrossOriginPages() throws Exception {
        URI page1Uri = URI.create("https://sydw.gxrc.com/Sydw/0");
        URI page2Uri = URI.create("https://sydw.gxrc.com/?articleType=0&pageindex=2");
        SourceItemView source = sydwSource();
        var config = SoeService.defaultConfigDto();

        String page1Html = """
                <html><body>
                  <div id="Newslist"><ul>
                    %s
                    %s
                  </ul></div>
                  <div id="mvcPaper" data-pageparameter="pageindex" data-urlformat="/?articleType=0&amp;pageindex=__pageindex__" data-pagecount="2">
                    <span class="current">1</span>
                    <a href="/?articleType=0&amp;pageindex=2">2</a>
                    <a href="/?articleType=0&amp;pageindex=2">下一页</a>
                  </div>
                </body></html>
                """.formatted(
                sydwRow("已过期", "/Sydw/ArticleDetail/33333333-3333-3333-3333-333333333301", "示例第一页过期招聘公告", "2026-12-01", true),
                sydwRow("报名中", "https://www.gxrc.com/Article/info/33333333-3333-3333-3333-333333333302?v=1", "示例第一页在招公开招聘公告", "2026-12-18", true)
        );
        String page2Html = """
                <html><body>
                  <div id="Newslist"><ul>
                    %s
                    %s
                    %s
                  </ul></div>
                  <div id="mvcPaper" data-pageparameter="pageindex" data-urlformat="/?articleType=0&amp;pageindex=__pageindex__" data-pagecount="2">
                    <a href="/?articleType=0&amp;pageindex=1">1</a>
                    <span class="current">2</span>
                    <a disabled="disabled">下一页</a>
                  </div>
                </body></html>
                """.formatted(
                // 跨页重叠条目但 ?v= 变化 -> 自动去重
                sydwRow("报名中", "https://www.gxrc.com/Article/info/33333333-3333-3333-3333-333333333302?v=2", "示例第一页在招公开招聘公告", "2026-12-18", true),
                sydwRow("已过期", "/Sydw/ArticleDetail/33333333-3333-3333-3333-333333333303", "示例第二页过期招聘公告", "2026-12-02", true),
                sydwRow("报名中", "/Sydw/ArticleDetail/33333333-3333-3333-3333-333333333304", "示例第二页银龄教师招募公告", "2026-12-15", true)
        );

        HttpClient http = mock(HttpClient.class);
        var page1Resp = response(200, page1Html, page1Uri, null);
        var page2Resp = response(200, page2Html, page2Uri, null);
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(page1Uri.toString(), false)).thenReturn(page1Uri);
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(page2Uri.toString(), false)).thenReturn(page2Uri);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(http), argThat(req -> page1Uri.equals(req.uri()))))
                    .thenReturn(page1Resp);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(http), argThat(req -> page2Uri.equals(req.uri()))))
                    .thenReturn(page2Resp);

            List<CollectedSoeItem> items = new HtmlNoticeAndRssCollector(http)
                    .collect(source, config, List.of("南宁"), List.of(), () -> false);
            assertEquals(2, items.size(), "第 1 页出现已过期条目后仍应翻至第 2 页并发现新的报名中条目");
            assertEquals(List.of("示例第一页在招公开招聘公告", "示例第二页银龄教师招募公告"),
                    items.stream().map(CollectedSoeItem::getJobName).toList());
            transport.verify(() -> SoeSourceValidator.sendPublic(eq(http), any(HttpRequest.class)), times(2));
        }

        // 重复页守卫：服务端忽略 pageindex 并重复返回第 1 页内容时必须立即停翻（不发第 3 页请求）
        String dupPageHtml = page1Html.replace("data-pagecount=\"2\"", "data-pagecount=\"5\"");
        HttpClient dupHttp = mock(HttpClient.class);
        var dupResp1 = response(200, dupPageHtml, page1Uri, null);
        var dupResp2 = response(200, dupPageHtml, page2Uri, null);
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(page1Uri.toString(), false)).thenReturn(page1Uri);
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(page2Uri.toString(), false)).thenReturn(page2Uri);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(dupHttp), argThat(req -> page1Uri.equals(req.uri()))))
                    .thenReturn(dupResp1);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(dupHttp), argThat(req -> page2Uri.equals(req.uri()))))
                    .thenReturn(dupResp2);

            List<CollectedSoeItem> items = new HtmlNoticeAndRssCollector(dupHttp)
                    .collect(source, config, List.of(), List.of(), () -> false);
            assertEquals(1, items.size());
            transport.verify(() -> SoeSourceValidator.sendPublic(eq(dupHttp), any(HttpRequest.class)), times(2));
        }

        // 跨源 data-urlformat 守卫：禁止向外部域名发起翻页请求
        String crossOriginPagerHtml = """
                <html><body>
                  <div id="Newslist"><ul>%s</ul></div>
                  <div id="mvcPaper" data-urlformat="https://evil.example/?articleType=0&amp;pageindex=__pageindex__" data-pagecount="3">
                    <a href="https://evil.example/?articleType=0&amp;pageindex=2">2</a>
                  </div>
                </body></html>
                """.formatted(
                sydwRow("报名中", "/Sydw/ArticleDetail/33333333-3333-3333-3333-333333333305", "示例跨源分页拦截测试招聘公告", "2026-12-18", true)
        );
        HttpClient safeHttp = mock(HttpClient.class);
        var crossOriginResp = response(200, crossOriginPagerHtml, page1Uri, null);
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(page1Uri.toString(), false)).thenReturn(page1Uri);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(safeHttp), argThat(req -> page1Uri.equals(req.uri()))))
                    .thenReturn(crossOriginResp);

            List<CollectedSoeItem> items = new HtmlNoticeAndRssCollector(safeHttp)
                    .collect(source, config, List.of(), List.of(), () -> false);
            assertEquals(1, items.size());
            transport.verify(() -> SoeSourceValidator.sendPublic(eq(safeHttp), any(HttpRequest.class)), times(1));
        }

        // 非同源重定向守卫：第 2 页若最终落到外域则丢弃并停翻
        HttpClient redirectHttp = mock(HttpClient.class);
        var redirectPage1Resp = response(200, page1Html, page1Uri, null);
        var offOriginResp = response(200, page2Html, URI.create("https://other.example/login"), null);
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(page1Uri.toString(), false)).thenReturn(page1Uri);
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(page2Uri.toString(), false)).thenReturn(page2Uri);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(redirectHttp), argThat(req -> page1Uri.equals(req.uri()))))
                    .thenReturn(redirectPage1Resp);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(redirectHttp), argThat(req -> page2Uri.equals(req.uri()))))
                    .thenReturn(offOriginResp);

            List<CollectedSoeItem> items = new HtmlNoticeAndRssCollector(redirectHttp)
                    .collect(source, config, List.of(), List.of(), () -> false);
            assertEquals(1, items.size(), "非同源重定向页内容必须被丢弃");
        }
    }

    @Test
    void sydwGxrcClosesExistingExpiredNoticesWithoutInsertingNewExpiredOrMutatingUpdatedAt(@TempDir Path tempDir) throws Exception {
        SQLiteDataSource ds = new SQLiteDataSource();
        ds.setUrl("jdbc:sqlite:" + tempDir.resolve("sydw-closure.db"));
        new ScoringSchemaInitializer(ds).ensureSchema();

        MybatisConfiguration db = new MybatisConfiguration(new Environment("test", new JdbcTransactionFactory(), ds));
        db.setLocalCacheScope(LocalCacheScope.STATEMENT);
        db.addMapper(SoeJobMapper.class);

        try (var session = new MybatisSqlSessionFactoryBuilder().build(db).openSession(true)) {
            SoeJobMapper jobMapper = session.getMapper(SoeJobMapper.class);
            SoePlatformJobAdapter adapter = new SoePlatformJobAdapter(jobMapper, ds);
            SoeService soeService = new SoeService(null, jobMapper, ds);
            SoeCollectionService collectionService = new SoeCollectionService(
                    soeService, null, jobMapper, new SoeTrackMatcher(), List.of());

            URI page1Uri = URI.create("https://sydw.gxrc.com/Sydw/0");
            SourceItemView source = sydwSource();
            var config = SoeService.defaultConfigDto();
            HttpClient http = mock(HttpClient.class);
            HtmlNoticeAndRssCollector collector = new HtmlNoticeAndRssCollector(http, jobMapper, adapter, null);

            String run1Html = """
                    <html><body><div id="Newslist"><ul>
                      %s
                      %s
                      %s
                    </ul></div></body></html>
                    """.formatted(
                    sydwRow("报名中", "https://www.gxrc.com/Article/info/44444444-4444-4444-4444-444444444401?v=1", "示例首轮在招公告A公开招聘", "2026-12-18", true),
                    sydwRow("报名中", "/Sydw/ArticleDetail/44444444-4444-4444-4444-444444444402", "示例首轮在招公告B公开选调", "2026-12-18", true),
                    sydwRow("已过期", "/Sydw/ArticleDetail/44444444-4444-4444-4444-444444444403", "示例首轮已过期公告C公开招聘", "2026-12-01", true)
            );
            String run2Html = """
                    <html><body><div id="Newslist"><ul>
                      %s
                      %s
                      %s
                      %s
                    </ul></div></body></html>
                    """.formatted(
                    // 公告 A 变为已过期（且 ?v= 参数变化、GUID 变为无横杠大写）-> 必须关闭已有记录且不改 updated_at
                    sydwRow("已过期", "https://www.gxrc.com/Article/info/44444444444444444444444444444401?v=999", "示例首轮在招公告A公开招聘", "2026-12-18", true),
                    // 公告 B 状态未知 -> 保留在招，绝不误关
                    sydwRow("待确认", "/Sydw/ArticleDetail/44444444-4444-4444-4444-444444444402", "示例首轮在招公告B公开选调", "2026-12-18", true),
                    // 全新已过期公告 D -> 跳过新增
                    sydwRow("已过期", "/Sydw/ArticleDetail/44444444-4444-4444-4444-444444444404", "示例次轮新增已过期公告D招聘", "2026-12-05", true),
                    // 全新报名中公告 E -> 正常新增
                    sydwRow("报名中", "/Sydw/ArticleDetail/44444444-4444-4444-4444-444444444405", "示例次轮新增在招公告E银龄教师招募", "2026-12-19", true)
            );

            var run1Resp = response(200, run1Html, page1Uri, null);
            var run2Resp = response(200, run2Html, page1Uri, null);
            try (var transport = mockStatic(SoeSourceValidator.class)) {
                transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(page1Uri.toString(), false)).thenReturn(page1Uri);
                transport.when(() -> SoeSourceValidator.sendPublic(eq(http), any(HttpRequest.class)))
                        .thenReturn(run1Resp, run2Resp);

                List<CollectedSoeItem> firstCollected = collector.collect(source, config, List.of("南宁"), List.of(), () -> false);
                assertEquals(2, firstCollected.size());
                var firstUpsert = collectionService.upsertBatch(firstCollected, List.of(), Map.of(), null);
                assertEquals(2, firstUpsert.newIds().size());

                String keyA = "notice:sydw_gxrc_recruit:www.gxrc.com:article_info:44444444444444444444444444444401";
                String keyB = "notice:sydw_gxrc_recruit:sydw.gxrc.com:sydw_articledetail:44444444444444444444444444444402";
                SoeJobEntity beforeA = jobMapper.selectList(null).stream()
                        .filter(j -> keyA.equals(j.getJobKey())).findFirst().orElseThrow();
                LocalDateTime originalUpdatedAtA = beforeA.getUpdatedAt();

                List<CollectedSoeItem> secondCollected = collector.collect(source, config, List.of("南宁"), List.of(), () -> false);
                assertEquals(1, secondCollected.size());
                assertEquals("示例次轮新增在招公告E银龄教师招募", secondCollected.getFirst().getJobName());
                var secondUpsert = collectionService.upsertBatch(secondCollected, List.of(), Map.of(), null);
                assertEquals(1, secondUpsert.newIds().size());

                List<SoeJobEntity> allStored = jobMapper.selectList(null);
                assertEquals(3, allStored.size(), "仅允许 3 条报名中公告入库（C 与 D 两项已过期不得新增）");

                SoeJobEntity afterA = allStored.stream().filter(j -> keyA.equals(j.getJobKey())).findFirst().orElseThrow();
                assertEquals("CLOSED_CONFIRMED", afterA.getObservationStatus());
                assertEquals(SydwGxrcNoticeParser.STATUS_EXPIRED_LABEL, afterA.getRecruitmentStatus());
                assertNotNull(afterA.getClosedAt());
                assertNull(afterA.getDeadlineAt());
                assertEquals(originalUpdatedAtA, afterA.getUpdatedAt(), "关闭已过期已有公告严禁修改 updated_at");

                SoeJobEntity afterB = allStored.stream().filter(j -> keyB.equals(j.getJobKey())).findFirst().orElseThrow();
                assertEquals("ACTIVE", afterB.getObservationStatus(), "状态未知公告不得被误关闭");
                assertEquals(SydwGxrcNoticeParser.STATUS_ACTIVE_LABEL, afterB.getRecruitmentStatus());
            }
        }
    }

    @Test
    void existingOtherHtmlNoticeSourcesRemainUnaffected() throws Exception {
        URI gzwUri = URI.create("http://gzw.gxzf.gov.cn/qyxx/qyzpxx/");
        SourceItemView gzwSource = SourceItemView.builder()
                .id("gzw_gx_recruit")
                .name("广西国资委 · 企业招聘信息")
                .engine(SoeModels.ENGINE_HTML_NOTICE)
                .province("广西")
                .officialDomain("gzw.gxzf.gov.cn")
                .listUrl(gzwUri.toString())
                .build();
        String gzwHtml = """
                <html><body>
                  <a href="./202612/t20261218_100.html">广西投资集团有限公司2026年度社会招聘公告</a>
                  <a href="./202612/t20261218_101.html">广西国资委物业服务采购招标公告</a>
                </body></html>
                """;
        HttpClient http = mock(HttpClient.class);
        var gzwResp = response(200, gzwHtml, gzwUri, null);
        try (var transport = mockStatic(SoeSourceValidator.class)) {
            transport.when(() -> SoeSourceValidator.validatePublicHttpUrl(gzwUri.toString(), false)).thenReturn(gzwUri);
            transport.when(() -> SoeSourceValidator.sendPublic(eq(http), any(HttpRequest.class)))
                    .thenReturn(gzwResp);
            List<CollectedSoeItem> items = new HtmlNoticeAndRssCollector(http)
                    .collect(gzwSource, SoeService.defaultConfigDto(), List.of(), List.of(), () -> false);
            assertEquals(1, items.size());
            assertEquals("广西投资集团有限公司2026年度社会招聘公告", items.getFirst().getJobName());
            assertEquals("http://gzw.gxzf.gov.cn/qyxx/qyzpxx/202612/t20261218_100.html", items.getFirst().getJobUrl());
        }
    }

    private static SourceItemView sydwSource() {
        return SourceItemView.builder()
                .id(SydwGxrcNoticeParser.SOURCE_ID)
                .name("广西人才网 · 事业单位招聘报名")
                .engine(SoeModels.ENGINE_HTML_NOTICE)
                .tier("L4_OFFICIAL_NOTICE")
                .groupName("广西人才网事业单位频道")
                .companyNature("机关事业单位")
                .companyTier(SoeModels.TIER_PUBLIC_INSTITUTION)
                .industry("全行业")
                .province("广西")
                .officialDomain("sydw.gxrc.com")
                .homeUrl("https://sydw.gxrc.com/")
                .listUrl("https://sydw.gxrc.com/Sydw/0")
                .build();
    }

    private static String sydwRow(String state, String href, String title, String date, boolean wrappedState) {
        String stateHtml = wrappedState
                ? "<div class=\"state-wrap\"><span class=\"state\">" + state + "</span></div>"
                : "<span class=\"state\">" + state + "</span>";
        String displayTitle = title.length() > 16 ? title.substring(0, 14) + "..." : title;
        return "<li>"
                + stateHtml
                + "<div class=\"tit\"><a href=\"" + href + "\" title=\"" + title + "\" target=\"_blank\">" + displayTitle + "</a></div>"
                + "<div class=\"date\"><span>" + date + "</span></div>"
                + "</li>\n";
    }

    private HttpResponse<String> jsonResponse(Object body) throws Exception {
        return response(200, json.writeValueAsString(body), null, null);
    }

    @SuppressWarnings("unchecked")
    private static HttpResponse<String> response(int status, String body, URI uri, String location) {
        HttpResponse<String> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(status);
        when(response.body()).thenReturn(body);
        when(response.uri()).thenReturn(uri);
        when(response.headers()).thenReturn(HttpHeaders.of(
                location == null ? Map.of() : Map.of("Location", List.of(location)), (key, value) -> true));
        return response;
    }
}
