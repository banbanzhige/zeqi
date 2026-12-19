package com.zeqi.application.scoring;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.MarketInsightModels.MarketInsightResponse;
import com.zeqi.application.scoring.dto.ScoringModels.EvaluationSummaryDto;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.dto.ScoringModels.RecommendationItemDto;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.WpinPlatformJobAdapter;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.scoring.service.OptionalPlatformVisibilityService;
import com.zeqi.application.scoring.service.OverviewService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.mapper.WpinJobMapper;
import com.zeqi.application.wpin.service.WpinService;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class OverviewServiceTest {

    @Test
    void selectPriorityJobsPrioritizesActiveHighGradeAndExcludesClosedIgnored() {
        RecommendationItemDto closedHigh = RecommendationItemDto.builder()
                .id(1L).jobName("已关闭S岗").platformClosed(true).hrActiveStatus("刚刚活跃").hrStatusObservedAt(java.time.LocalDateTime.now())
                .preScreen(EvaluationSummaryDto.builder().grade("S").totalScore(95.0).build())
                .build();
        RecommendationItemDto coldHigh = RecommendationItemDto.builder()
                .id(2L).jobName("冷HR高分S岗").hrActiveStatus("半年前活跃").hrStatusObservedAt(java.time.LocalDateTime.now())
                .preScreen(EvaluationSummaryDto.builder().grade("S").totalScore(92.0).build())
                .build();
        RecommendationItemDto hotA = RecommendationItemDto.builder()
                .id(3L).jobName("活跃HR优质A岗").hrActiveStatus("刚刚活跃").hrStatusObservedAt(java.time.LocalDateTime.now())
                .preScreen(EvaluationSummaryDto.builder().grade("A").totalScore(84.0).build())
                .build();
        RecommendationItemDto hotS = RecommendationItemDto.builder()
                .id(4L).jobName("活跃HR顶级S岗").hrActiveStatus("今日活跃").hrStatusObservedAt(java.time.LocalDateTime.now())
                .preScreen(EvaluationSummaryDto.builder().grade("S").totalScore(89.5).build())
                .build();
        RecommendationItemDto hotB = RecommendationItemDto.builder()
                .id(5L).jobName("活跃HR普通B岗").hrActiveStatus("刚刚活跃").hrStatusObservedAt(java.time.LocalDateTime.now())
                .preScreen(EvaluationSummaryDto.builder().grade("B").totalScore(76.0).build())
                .build();
        RecommendationItemDto ignoredS = RecommendationItemDto.builder()
                .id(6L).jobName("已忽略S岗").userIgnored(true).hrActiveStatus("刚刚活跃").hrStatusObservedAt(java.time.LocalDateTime.now())
                .preScreen(EvaluationSummaryDto.builder().grade("S").totalScore(91.0).build())
                .build();

        List<RecommendationItemDto> top = OverviewService.selectPriorityJobs(
                List.of(closedHigh, coldHigh, hotA, hotS, hotB, ignoredS), 6
        );

        assertEquals(4, top.size());
        assertEquals(4L, top.get(0).getId());
        assertEquals(3L, top.get(1).getId());
        assertEquals(2L, top.get(2).getId());
        assertEquals(5L, top.get(3).getId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void getHomeOverviewReturnsAllFourPlatformsAndHandlesNullDependencies() {
        OverviewService svc = new OverviewService(null, null, null, null, null, null, null);
        Map<String, Object> summary = svc.getHomeOverview();
        assertEquals(Boolean.TRUE, summary.get("success"));
        assertNotNull(summary.get("alerts"));
        assertNotNull(summary.get("funnelKpi"));
        assertNotNull(summary.get("marketPulse"));
        assertTrue(((List<?>) summary.get("priorityItems")).isEmpty());
        assertTrue(((List<?>) summary.get("recentRuns")).isEmpty());

        List<Map<String, Object>> platforms = (List<Map<String, Object>>) summary.get("platforms");
        assertEquals(7, platforms.size());
        assertEquals("boss", platforms.get(0).get("code"));
        assertEquals(Boolean.TRUE, platforms.get(0).get("scoringEnabled"));
        assertEquals("liepin", platforms.get(1).get("code"));
        assertEquals("51job", platforms.get(2).get("code"));
        assertEquals("zhilian", platforms.get(3).get("code"));
        assertEquals("soe", platforms.get(4).get("code"));
        assertEquals(Boolean.FALSE, platforms.get(4).get("requiresLogin"));
        assertEquals("wpin", platforms.get(5).get("code"));
        assertEquals(Boolean.TRUE, platforms.get(5).get("requiresLogin"));
        assertEquals("gxrc", platforms.get(6).get("code"));
        assertEquals(Boolean.TRUE, platforms.get(6).get("requiresLogin"));
    }

    @Test
    void hiddenWpinJobsCountForColdStartWithoutAddingHiddenPlatformCards() {
        var service = overviewWithWpin();
        var visibility = new OptionalPlatformVisibilityService(null, null);
        visibility.setHiddenPlatforms(List.of("wpin"));
        ReflectionTestUtils.setField(service, "optionalPlatformVisibilityService", visibility);

        for (Map<String, Object> summary : List.of(service.getHomeOverview(), service.getHomeOverview(42L))) {
            Map<?, ?> kpi = (Map<?, ?>) summary.get("funnelKpi");
            assertEquals(0, kpi.get("activeTotalCount"));
            assertEquals(1, kpi.get("globalActiveTotalCount"));
            assertEquals(6, ((List<?>) summary.get("platforms")).size());
        }
    }

    @Test
    void wpinDeliveriesAddToDailyTotalWithoutAddingQuota() {
        var service = overviewWithWpin();
        var wpin = mock(WpinService.class);
        when(wpin.countTodayDeliveredJobs()).thenReturn(2L);
        ReflectionTestUtils.setField(service, "wpinService", wpin);

        Map<?, ?> kpi = (Map<?, ?>) service.getHomeOverview().get("funnelKpi");
        assertEquals(2, kpi.get("todayDeliveredCount"));
        assertEquals(30, kpi.get("dailyGreetLimit"));
    }

    private static OverviewService overviewWithWpin() {
        var wpinMapper = mock(WpinJobMapper.class);
        var job = new WpinJobEntity();
        job.setId(1L);
        job.setJobKey("wpin:100");
        job.setJobName("运维工程师");
        job.setExternalJobId("100");
        var closed = new WpinJobEntity();
        closed.setId(2L);
        closed.setJobKey("wpin:101");
        closed.setExternalJobId("101");
        closed.setRecruitmentStatus("停止招聘");
        when(wpinMapper.selectList(null)).thenReturn(List.of(job, closed));
        var registry = new PlatformJobAdapterRegistry(List.of(new WpinPlatformJobAdapter(wpinMapper, null)));
        var service = new OverviewService(null, null, null, null, null, null, null);
        service.setMultiPlatformDependenciesForTesting(registry, null, null, null, null, null, null);
        return service;
    }

    @Test
    void profileConfiguredCheckWorksAsExpected() {
        PreferenceProfileDto empty = new PreferenceProfileDto();
        assertFalse(OverviewService.isProfileConfigured(empty));

        PreferenceProfileDto withCity = new PreferenceProfileDto();
        withCity.setHomeCity("南宁");
        assertTrue(OverviewService.isProfileConfigured(withCity));
    }

    @Test
    void matchesTermZeroRegexPreservesExactAsciiBoundaries() {
        assertTrue(PreScreenScoringService.matchesTerm("熟悉java开发与微服务", "Java"));
        assertFalse(PreScreenScoringService.matchesTerm("熟悉javascript前端开发", "Java"));
        assertTrue(PreScreenScoringService.matchesTerm("javascript与java双栈开发", "Java"));

        assertTrue(PreScreenScoringService.matchesTerm("负责ai应用落地", "AI"));
        assertFalse(PreScreenScoringService.matchesTerm("please email detail to hr", "AI"));

        assertTrue(PreScreenScoringService.matchesTerm("熟练使用go语言开发", "Go"));
        assertFalse(PreScreenScoringService.matchesTerm("good golang engineer", "Go"));

        assertTrue(PreScreenScoringService.matchesTerm("精通c++后台服务", "C++"));
        assertFalse(PreScreenScoringService.matchesTerm("c+++ custom syntax", "C++"));

        assertTrue(PreScreenScoringService.matchesTerm("熟悉c#/.net开发", "C#"));
        assertFalse(PreScreenScoringService.matchesTerm("c## invalid", "C#"));

        assertTrue(PreScreenScoringService.matchesTerm("负责跨部门数据分析与复盘", "数据分析"));
    }

    @Test
    void overviewCacheHitsUntilDataMutationOrForceRefresh() {
        var wpinMapper = mock(WpinJobMapper.class);
        var job = new WpinJobEntity();
        job.setId(1L);
        job.setJobKey("wpin:200");
        job.setJobName("运维工程师");
        job.setExternalJobId("200");
        when(wpinMapper.selectList(null)).thenReturn(List.of(job));

        var registry = new PlatformJobAdapterRegistry(List.of(new WpinPlatformJobAdapter(wpinMapper, null)));
        DataSource ds = mock(DataSource.class);
        var service = new OverviewService(null, null, null, null, null, null, null, ds, null);
        service.setMultiPlatformDependenciesForTesting(registry, null, null, null, null, null, null);

        service.getHomeOverview(null, false);
        service.getHomeOverview(null, false);
        verify(wpinMapper, times(1)).selectList(null);

        ScoringWriteLock.markDataMutated();
        service.getHomeOverview(null, false);
        verify(wpinMapper, times(2)).selectList(null);

        service.getHomeOverview(null, true);
        verify(wpinMapper, times(3)).selectList(null);
    }

    @Test
    void analyzeOverviewMarketPulseComputesCrossPlatformSalaryAndSkills() {
        MarketInsightService insightService = new MarketInsightService(null, null);
        BossJobDataEntity bossJob = new BossJobDataEntity();
        bossJob.setEncryptId("b1");
        bossJob.setCompanyName("星辰科技有限公司");
        bossJob.setJobName("AI应用工程师");
        bossJob.setSalary("15-25K");
        bossJob.setLocation("南宁·青秀区");
        bossJob.setJobDescription("熟悉 Python、大模型应用和 SQL 数据分析");
        bossJob.setDeliveryStatus("未投递");
        bossJob.setLastSeenAt(LocalDateTime.now());

        BossJobDataEntity zhilianDup = new BossJobDataEntity();
        zhilianDup.setEncryptId("z1");
        zhilianDup.setCompanyName("星辰科技");
        zhilianDup.setJobName("AI应用工程师");
        zhilianDup.setSalary("15-25K");
        zhilianDup.setLocation("南宁·青秀区");
        zhilianDup.setJobDescription("熟悉 Python");
        zhilianDup.setDeliveryStatus("未投递");
        zhilianDup.setLastSeenAt(LocalDateTime.now());

        BossJobDataEntity filteredOut = new BossJobDataEntity();
        filteredOut.setEncryptId("z2");
        filteredOut.setCompanyName("其他公司");
        filteredOut.setJobName("测试岗");
        filteredOut.setSalary("50-60K");
        filteredOut.setDeliveryStatus("已过滤");
        filteredOut.setLastSeenAt(LocalDateTime.now());

        Map<String, List<BossJobDataEntity>> byPlatform = new LinkedHashMap<>();
        byPlatform.put("boss", List.of(bossJob));
        byPlatform.put("zhilian", List.of(zhilianDup, filteredOut));

        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .homeCity("南宁")
                .coreSkills(List.of("SQL"))
                .expectedSalaryMinK(12)
                .expectedSalaryMaxK(22)
                .build();

        MarketInsightResponse pulse = insightService.analyzeOverviewMarketPulse(byPlatform, profile, LocalDateTime.now());
        assertNotNull(pulse);
        assertEquals(1, pulse.getMeta().getUniqueJobCount());
        assertEquals(List.of("boss", "zhilian"), pulse.getMeta().getIncludedPlatforms());
        assertEquals(1, pulse.getMeta().getCrossPlatformMergedCount());
        assertEquals(20.0, pulse.getKpi().getSalaryMedianK());
        assertTrue(pulse.getTopGapSkills().contains("Python"));
        assertFalse(pulse.getTopGapSkills().contains("SQL"));
        assertEquals(1, pulse.getDistrictStats().size());
        assertEquals("青秀区", pulse.getDistrictStats().getFirst().getDistrict());
    }

    @Test
    void overviewMarketPulseSeparatesSameDistrictNamesInMultipleCities() {
        MarketInsightService insightService = new MarketInsightService(null, null);
        BossJobDataEntity beijing = new BossJobDataEntity();
        beijing.setEncryptId("b1");
        beijing.setLocation("北京·朝阳区");
        BossJobDataEntity changchun = new BossJobDataEntity();
        changchun.setEncryptId("b2");
        changchun.setLocation("长春·朝阳区");
        BossJobDataEntity filtered = new BossJobDataEntity();
        filtered.setEncryptId("z1");
        filtered.setDeliveryStatus("已过滤");

        var pulse = insightService.analyzeOverviewMarketPulse(
                Map.of("boss", List.of(beijing, changchun), "zhilian", List.of(filtered)), null, LocalDateTime.now());

        assertEquals(List.of("boss"), pulse.getMeta().getIncludedPlatforms());
        assertEquals(java.util.Set.of("北京·朝阳区", "长春·朝阳区"),
                pulse.getDistrictStats().stream().map(district -> district.getDistrict())
                        .collect(java.util.stream.Collectors.toSet()));
    }
}
