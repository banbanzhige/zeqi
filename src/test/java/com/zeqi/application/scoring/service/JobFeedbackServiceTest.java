package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.HardVetoRules;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobFeedbackEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobFeedbackMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class JobFeedbackServiceTest {

    @Test
    void recordFeedbackPopulatesJobMetadataDeduplicatesAndBackfillsSingleTrack() {
        List<JobFeedbackEntity> store = new ArrayList<>();
        AtomicLong seq = new AtomicLong(1);
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        when(mapper.selectList(any())).thenAnswer(inv -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> query = inv.getArgument(0);
            assertTrue(query.getSqlSegment().contains("track_id"));
            Long trackId = query.getParamNameValuePairs().values().stream()
                    .filter(Long.class::isInstance).map(Long.class::cast).findFirst().orElse(null);
            return store.stream().filter(row -> Objects.equals(trackId, row.getTrackId())).toList();
        });
        when(mapper.insert(any(JobFeedbackEntity.class))).thenAnswer(inv -> {
            JobFeedbackEntity e = inv.getArgument(0);
            e.setId(seq.getAndIncrement());
            store.add(e);
            return 1;
        });
        when(mapper.updateById(any(JobFeedbackEntity.class))).thenReturn(1);

        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);
        CanonicalJob job = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(42L)
                .jobKey("boss:enc-42")
                .companyName("星海科技")
                .jobName("运营专员")
                .industry("互联网外包")
                .companyScale("100-499人")
                .salary("8-12K")
                .build();
        when(adapter.getJobById(42L)).thenReturn(job);

        CanonicalJob singleTrackJob = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(99L)
                .jobKey("boss:enc-99")
                .companyName("晨光数据")
                .jobName("运维工程师")
                .trackIdsJson("[12]")
                .build();
        when(adapter.getJobById(99L)).thenReturn(singleTrackJob);

        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.of(adapter));

        JobFeedbackService service = new JobFeedbackService(mapper, registry, null, null);

        JobFeedbackEntity first = service.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss")
                .jobId(42L)
                .actionType(JobFeedbackService.ACTION_IGNORE)
                .reasonCode(JobFeedbackService.REASON_OTHER)
                .build());

        assertNotNull(first);
        assertEquals("boss:enc-42", first.getJobKey());
        assertEquals("互联网外包", first.getIndustry());
        assertEquals("100-499人", first.getCompanyScale());
        assertEquals(10.0, first.getSalaryMedianK());
        assertEquals(1, store.size());

        // 用户在 10 分钟内点选了具体原因胶囊，应原地更新而非重复插入
        JobFeedbackEntity updated = service.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss")
                .jobId(42L)
                .actionType(JobFeedbackService.ACTION_IGNORE)
                .reasonCode(JobFeedbackService.REASON_SALARY_LOW)
                .reasonNote("低于 13K 底线")
                .build());

        assertEquals(first.getId(), updated.getId());
        assertEquals(JobFeedbackService.REASON_SALARY_LOW, updated.getReasonCode());
        assertEquals("低于 13K 底线", updated.getReasonNote());
        assertEquals(1, store.size());
        verify(mapper, times(1)).updateById(any(JobFeedbackEntity.class));

        var otherTrack = service.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss").jobId(42L).trackId(7L)
                .reasonCode(JobFeedbackService.REASON_LOCATION_BAD).build());
        assertNotEquals(first.getId(), otherTrack.getId());
        assertEquals(JobFeedbackService.REASON_SALARY_LOW, first.getReasonCode());
        assertNull(first.getTrackId());
        assertEquals(7L, otherTrack.getTrackId());

        // 在「全部方向」视图（trackId=null）忽略仅归属单一方向的岗位时，自动补全该 trackId
        var autoTracked = service.recordFeedback(JobFeedbackService.FeedbackRecordRequest.builder()
                .platform("boss").jobId(99L)
                .reasonCode(JobFeedbackService.REASON_ROLE_MISMATCH).build());
        assertEquals(12L, autoTracked.getTrackId());

        // 严禁调用任何会修改岗位 updated_at 的写方法
        verify(adapter, never()).markDelivered(any());
        verify(adapter, never()).updateObservationStatus(any(), any());
    }

    @Test
    void insightsKeepsIndustryPortraitButNeverRecommendsIndustryAsExcludeKeyword() {
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        LocalDateTime now = LocalDateTime.now();
        List<JobFeedbackEntity> rows = List.of(
                row(1L, "boss", JobFeedbackService.ACTION_IGNORE, JobFeedbackService.REASON_SALARY_LOW, "计算机软件", "100-499人", 10.0, now),
                row(2L, "boss", JobFeedbackService.ACTION_IGNORE, JobFeedbackService.REASON_SALARY_LOW, "计算机软件", "100-499人", 11.0, now),
                row(3L, "boss", JobFeedbackService.ACTION_IGNORE, JobFeedbackService.REASON_SALARY_LOW, "软件/IT服务", "20-99人", 12.0, now),
                row(4L, "boss", JobFeedbackService.ACTION_BLACKLIST_COMPANY, JobFeedbackService.REASON_COMPANY_RISK, "软件外包", "100-499人", 15.0, now),
                row(5L, "boss", JobFeedbackService.ACTION_BLACKLIST_COMPANY, JobFeedbackService.REASON_COMPANY_RISK, "软件外包", "100-499人", 16.0, now)
        );
        when(mapper.selectList(any())).thenReturn(rows);

        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        PreferenceProfileDto profile = PreferenceProfileDto.builder()
                .hardFloorSalaryK(9)
                .excludeKeywords(List.of("电销"))
                .hardVetoRules(HardVetoRules.builder().vetoOutsource(false).build())
                .build();
        when(profileService.getOrCreateActiveProfile()).thenReturn(profile);

        JobFeedbackService service = new JobFeedbackService(mapper, null, profileService, null);
        JobFeedbackService.FeedbackInsightsDto insights = service.getInsights(30, null);

        assertEquals(5, insights.getTotalCount());
        assertEquals(3, insights.getIgnoreCount());
        assertEquals(2, insights.getBlacklistCount());
        assertEquals(2, insights.getReasonDistribution().size());
        assertFalse(insights.getTopIndustries().isEmpty(), "行业画像仍应保留用于只读展示");

        List<String> types = insights.getSuggestions().stream()
                .map(JobFeedbackService.TuningSuggestionDto::getActionType)
                .toList();
        assertEquals(2, insights.getSuggestions().size());
        assertTrue(types.contains(JobFeedbackService.SUGGEST_RAISE_HARD_FLOOR));
        assertTrue(types.contains(JobFeedbackService.SUGGEST_ENABLE_OUTSOURCE_VETO));
        assertFalse(types.contains(JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD),
                "绝不可再将行业名（如计算机软件/软件外包）作为一键排除关键词推荐");

        var floorSug = insights.getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_RAISE_HARD_FLOOR.equals(s.getActionType()))
                .findFirst().orElseThrow();
        assertEquals("13", floorSug.getSuggestedValue());
    }

    @Test
    void roleMismatchSuggestsContrastiveContentKeywordsAndProtectsCrossPlatformStarredJobs() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> zhilianJobs = new ArrayList<>();

        // 10 个智联「岗位方向或技能不符」有效拒岗：
        // - 6 个含「高压电工」（应被推荐）
        // - 6 个含「弱电」（但在 Boss 被收藏，跨平台正向保护必须拦住）
        // - 6 个含「无需出差」（否定语义，真实排雷匹配器必须过滤掉「出差」）
        // - 全部都含用户目标词「运维」与行业「计算机软件」（必须受白名单保护）
        for (int i = 1; i <= 10; i++) {
            String key = "zhilian:neg-" + i;
            JobFeedbackEntity fb = row((long) i, "zhilian", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 9.0, now);
            fb.setJobKey(key);
            fb.setTrackId(1L);
            feedbacks.add(fb);

            String jd = i <= 6
                    ? "负责机房巡检与运维，需持有高压电工证，熟悉弱电布线施工，固定地点无需出差。"
                    : "负责网络运维与Linux系统维护，熟悉监控告警。";
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id((long) i)
                    .jobKey(key)
                    .companyName("智联示例公司" + i)
                    .jobName("运维工程师")
                    .industry("计算机软件")
                    .jobDescription(jd)
                    .jobLabels(i <= 6 ? "[\"高压电工\",\"弱电\"]" : "[\"Linux\"]")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .trackIdsJson("[1]")
                    .lastSeenAt(now.minusDays(2))
                    .build());
        }

        // 1 个曾经拒绝但已恢复推荐的岗位，不应计入有效负样本
        JobFeedbackEntity restoredFb = row(11L, "zhilian", JobFeedbackService.ACTION_IGNORE,
                JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 9.0, now);
        restoredFb.setJobKey("zhilian:restored");
        restoredFb.setTrackId(1L);
        feedbacks.add(restoredFb);
        zhilianJobs.add(CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .id(11L)
                .jobKey("zhilian:restored")
                .companyName("恢复公司")
                .jobName("运维工程师")
                .jobDescription("含强电运维")
                .userIgnored(0)
                .observationStatus("ACTIVE")
                .trackIdsJson("[1]")
                .lastSeenAt(now.minusDays(1))
                .build());

        // 12 个同方向近期在招背景岗位（>= 10 门槛），仅 1 个提到高压电工（bgRate = 1/12 = 8.3% <= 20%，negRate = 60% >= 2x）
        for (int i = 1; i <= 12; i++) {
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id(100L + i)
                    .jobKey("zhilian:bg-" + i)
                    .companyName("在招公司" + i)
                    .jobName(i == 1 ? "IDC机房值守工程师" : "Linux系统运维工程师")
                    .industry("计算机软件")
                    .jobDescription(i == 1 ? "机房巡检与高压电工维护" : "负责Linux与数据库日常运维与监控告警")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .deliveryStatus("未投递")
                    .trackIdsJson("[1]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }

        // Boss 平台存在 1 个用户收藏的「弱电」岗位 -> 跨平台正向保护必须阻止推荐「弱电」！
        CanonicalJob starredBossJob = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(201L)
                .jobKey("boss:fav-1")
                .companyName("心仪科技")
                .jobName("弱电系统运维工程师")
                .industry("计算机软件")
                .jobDescription("负责弱电及网络系统运维，双休福利好。")
                .userIgnored(0)
                .observationStatus("ACTIVE")
                .trackIdsJson("[1]")
                .lastSeenAt(now.minusDays(1))
                .build();

        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(zhilianAdapter.listAllJobs()).thenReturn(zhilianJobs);

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenReturn(List.of(starredBossJob));

        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.listAllAdapters()).thenReturn(List.of(zhilianAdapter, bossAdapter));
        when(registry.find(ScoringModels.PLATFORM_ZHILIAN)).thenReturn(Optional.of(zhilianAdapter));
        when(registry.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.of(bossAdapter));

        StarredJobService starredJobService = mock(StarredJobService.class);
        when(starredJobService.loadStarredTimeMap(ScoringModels.PLATFORM_BOSS))
                .thenReturn(Map.of("boss:fav-1", now.minusDays(1)));
        when(starredJobService.loadStarredTimeMap(ScoringModels.PLATFORM_ZHILIAN))
                .thenReturn(Map.of());

        when(mapper.selectList(any())).thenReturn(feedbacks);

        JobTrackEntity track1 = new JobTrackEntity();
        track1.setId(1L);
        track1.setPlatformsJson("[\"boss\",\"zhilian\"]");

        JobTrackService trackService = mock(JobTrackService.class);
        when(trackService.listTrackEntities()).thenReturn(List.of(track1));
        when(trackService.getProfileForTrack(1L)).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .excludeKeywords(List.of())
                .hardVetoRules(new HardVetoRules())
                .build());

        JobFeedbackService service = new JobFeedbackService(mapper, registry, null, trackService);
        service.setProtectionServicesForTesting(starredJobService, null);

        JobFeedbackService.FeedbackInsightsDto insights = service.getInsights(30, 1L);
        List<JobFeedbackService.TuningSuggestionDto> kwSugs = insights.getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .toList();

        assertFalse(kwSugs.isEmpty(), "应基于拒岗内容给出可解释特征排雷词建议");
        List<String> suggestedTerms = kwSugs.stream().map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue).toList();
        assertTrue(suggestedTerms.contains("高压电工"), "高压电工满足三样本对比且零误伤正向样本，应被推荐: " + suggestedTerms);
        assertFalse(suggestedTerms.contains("弱电"), "弱电命中了 Boss 平台已收藏岗位，跨平台保护必须禁止推荐");
        assertFalse(suggestedTerms.contains("出差"), "无需出差属于否定语义，严禁推荐「出差」");
        assertFalse(suggestedTerms.contains("计算机软件"), "行业名不得被推荐为排雷词");
        assertFalse(suggestedTerms.contains("运维"), "用户目标岗位子词不得被推荐为排雷词");

        JobFeedbackService.TuningSuggestionDto hv = kwSugs.stream()
                .filter(s -> "高压电工".equals(s.getSuggestedValue()))
                .findFirst().orElseThrow();
        assertTrue(hv.getDetail().contains("1 个会受影响"), "文案应内联展示受影响在招岗位数: " + hv.getDetail());
        assertTrue(hv.getDetail().contains("IDC机房值守工程师"), "文案应展示示例受影响岗位名: " + hv.getDetail());
        assertTrue(hv.getDetail().contains("已收藏及已投递岗位均未命中"), "文案应确认正向保护零误伤: " + hv.getDetail());
    }

    @Test
    void roleMismatchSkipsExcludeKeywordSuggestionsWhenBackgroundPoolBelowTen() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> jobs = new ArrayList<>();

        for (int i = 1; i <= 9; i++) {
            String key = "boss:neg-" + i;
            JobFeedbackEntity fb = row((long) i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 10.0, now);
            fb.setJobKey(key);
            feedbacks.add(fb);
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("弱电实施")
                    .jobDescription("需要高压电工证")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        // 仅 5 个在招背景样本（< 10），不满足对照样本门槛
        for (int i = 1; i <= 5; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(100L + i)
                    .jobKey("boss:bg-" + i)
                    .jobName("Java工程师")
                    .jobDescription("后端开发")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenReturn(jobs);
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.listAllAdapters()).thenReturn(List.of(bossAdapter));
        when(mapper.selectList(any())).thenReturn(feedbacks);

        JobFeedbackService service = new JobFeedbackService(mapper, registry, null, null);
        JobFeedbackService.FeedbackInsightsDto insights = service.getInsights(30, null);
        assertTrue(insights.getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "背景有效岗位不足 10 个时，不得生成一键排雷建议");
    }

    @Test
    void multiTrackWorkspaceIsolatesQueriesAndEmitsGentleThresholdInfoTip() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> rows = new ArrayList<>();
        for (int i = 1; i <= 6; i++) {
            JobFeedbackEntity fb = row((long) i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_THRESHOLD_MISMATCH, "计算机软件", "100-499人", 12.0, now);
            fb.setTrackId(2L);
            rows.add(fb);
        }
        when(mapper.selectList(any())).thenAnswer(inv -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> query = inv.getArgument(0);
            String sql = query.getSqlSegment();
            assertTrue(sql.contains("track_id"), "多方向下必须按 track_id 过滤");
            assertFalse(sql.toUpperCase(Locale.ROOT).contains("IS NULL"),
                    "多方向工作区查询指定方向时严禁把 track_id IS NULL 的全局反馈混入");
            return rows;
        });

        JobTrackEntity t1 = new JobTrackEntity();
        t1.setId(1L);
        JobTrackEntity t2 = new JobTrackEntity();
        t2.setId(2L);
        JobTrackService trackService = mock(JobTrackService.class);
        when(trackService.listTrackEntities()).thenReturn(List.of(t1, t2));
        when(trackService.getProfileForTrack(2L)).thenReturn(PreferenceProfileDto.builder()
                .hardVetoRules(new HardVetoRules()).build());

        JobFeedbackService service = new JobFeedbackService(mapper, null, null, trackService);
        JobFeedbackService.FeedbackInsightsDto insights = service.getInsights(30, 2L);

        assertEquals(1, insights.getSuggestions().size());
        var sug = insights.getSuggestions().get(0);
        assertEquals(JobFeedbackService.SUGGEST_INFO, sug.getActionType(),
                "学历/经验门槛不符仅给出温和核对提醒，不得直接一键开启严格学历硬红线");
        assertEquals("review-threshold-mismatch", sug.getId());
    }

    @Test
    void roleMismatchFailClosedWhenAnyProtectionDataReadThrows() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> zhilianJobs = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            String key = "zhilian:fc-neg-" + i;
            JobFeedbackEntity fb = row((long) i, "zhilian", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 9.0, now);
            fb.setJobKey(key);
            feedbacks.add(fb);
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("运维工程师")
                    .jobDescription("需持有高压电工证")
                    .jobLabels("[\"高压电工\"]")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        for (int i = 1; i <= 12; i++) {
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id(100L + i)
                    .jobKey("zhilian:fc-bg-" + i)
                    .jobName("Linux运维工程师")
                    .jobDescription("负责服务器维护")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(zhilianAdapter.listAllJobs()).thenReturn(zhilianJobs);

        // 1. 另一相关平台岗位读取抛异常 -> 必须停止生成排雷词，严禁宣称零误伤
        PlatformJobAdapter brokenBossAdapter = mock(PlatformJobAdapter.class);
        when(brokenBossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(brokenBossAdapter.listAllJobs()).thenThrow(new RuntimeException("sqlite busy"));
        PlatformJobAdapterRegistry registry1 = mock(PlatformJobAdapterRegistry.class);
        when(registry1.listAllAdapters()).thenReturn(List.of(zhilianAdapter, brokenBossAdapter));
        JobFeedbackService svc1 = new JobFeedbackService(mapper, registry1, null, null);
        assertTrue(svc1.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "任一平台岗位表读取异常时必须停出排雷词建议");

        // 2. 收藏保护服务读取抛异常 -> 必须停止生成排雷词
        PlatformJobAdapterRegistry registry2 = mock(PlatformJobAdapterRegistry.class);
        when(registry2.listAllAdapters()).thenReturn(List.of(zhilianAdapter));
        JobFeedbackService svc2 = new JobFeedbackService(mapper, registry2, null, null);
        StarredJobService brokenStars = mock(StarredJobService.class);
        when(brokenStars.loadStarredTimeMap(anyString())).thenThrow(new RuntimeException("star db err"));
        org.springframework.test.util.ReflectionTestUtils.setField(svc2, "starredJobService", brokenStars);
        assertTrue(svc2.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "收藏保护数据读取异常时必须停出排雷词建议");

        // 3. 投后跟进保护表读取抛异常 -> 必须停止生成排雷词
        JobFeedbackService svc3 = new JobFeedbackService(mapper, registry2, null, null);
        com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper brokenTracker =
                mock(com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper.class);
        when(brokenTracker.selectList(any())).thenThrow(new RuntimeException("tracker err"));
        org.springframework.test.util.ReflectionTestUtils.setField(svc3, "applicationTrackerMapper", brokenTracker);
        assertTrue(svc3.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "投后保护数据读取异常时必须停出排雷词建议");
    }

    @Test
    void roleMismatchSplitsCompoundJobLabelsAndRespectsFullLifecycleInBackgroundPool() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> bossJobs = new ArrayList<>();

        // 10 条负样本带粘连复合标签 ["Linux、高压电工", "弱电、机房值守"]：
        // - Linux 在用户核心技能白名单；弱电命中收藏岗；
        // - 必须先拆分再逐词核验，绝不可直接把复合标签整体或受保护子词推荐出来。
        for (int i = 1; i <= 10; i++) {
            String key = "boss:sp-neg-" + i;
            JobFeedbackEntity fb = row((long) i, "boss", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "计算机软件", "100-499人", 10.0, now);
            fb.setJobKey(key);
            feedbacks.add(fb);
            bossJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("运维工程师")
                    .jobDescription("负责机房维护")
                    .jobLabels(i <= 6 ? "[\"Linux、高压电工\",\"弱电、机房值守\"]" : "[\"Linux\"]")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        // 收藏岗包含「弱电」，应挡住拆分后的「弱电」
        bossJobs.add(CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(50L)
                .jobKey("boss:sp-fav")
                .jobName("弱电系统工程师")
                .jobDescription("负责弱电项目")
                .isPlatformFavorite(1)
                .userIgnored(0)
                .observationStatus("ACTIVE")
                .lastSeenAt(now.minusDays(1))
                .build());

        // 先放 8 条真正在招背景岗 + 4 条非在招生命周期岗（CLOSED_CONFIRMED / STALE_ARCHIVED / UNSEEN_RECENTLY / user_archived=2）
        // 若生命周期过滤正确，仅剩 8 < 10，不得生成建议！
        for (int i = 1; i <= 8; i++) {
            bossJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(100L + i)
                    .jobKey("boss:sp-bg-" + i)
                    .jobName("Linux系统运维")
                    .jobDescription("负责Linux维护与自动化部署")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        bossJobs.add(CanonicalJob.builder().platform(ScoringModels.PLATFORM_BOSS).id(201L).jobKey("boss:lc-1")
                .jobName("停招岗").jobDescription("后端").userIgnored(0).observationStatus("CLOSED_CONFIRMED")
                .lastSeenAt(now.minusDays(1)).build());
        bossJobs.add(CanonicalJob.builder().platform(ScoringModels.PLATFORM_BOSS).id(202L).jobKey("boss:lc-2")
                .jobName("沉降归档岗").jobDescription("后端").userIgnored(0).observationStatus("STALE_ARCHIVED")
                .lastSeenAt(now.minusDays(1)).build());
        bossJobs.add(CanonicalJob.builder().platform(ScoringModels.PLATFORM_BOSS).id(203L).jobKey("boss:lc-3")
                .jobName("近期未见岗").jobDescription("后端").userIgnored(0).observationStatus("UNSEEN_RECENTLY")
                .lastSeenAt(now.minusDays(1)).build());
        bossJobs.add(CanonicalJob.builder().platform(ScoringModels.PLATFORM_BOSS).id(204L).jobKey("boss:lc-4")
                .jobName("软收起岗").jobDescription("后端").userIgnored(0).userArchived(2).observationStatus("ACTIVE")
                .lastSeenAt(now.minusDays(1)).build());

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenAnswer(inv -> bossJobs);
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        when(registry.listAllAdapters()).thenReturn(List.of(bossAdapter));
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PreferenceProfileService profileService = mock(PreferenceProfileService.class);
        when(profileService.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .unseenWarnDays(7)
                .hardVetoRules(new HardVetoRules())
                .build());

        JobFeedbackService service = new JobFeedbackService(mapper, registry, profileService, null);
        assertTrue(service.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "CLOSED_CONFIRMED/STALE_ARCHIVED/UNSEEN_RECENTLY/user_archived=2 均不得计入在招背景样本");

        // 补足至 10 条真正在招背景岗后，应推荐拆分后的安全词（如「高压电工」/「机房值守」），且绝不推荐复合原串、「Linux」或「弱电」
        for (int i = 9; i <= 11; i++) {
            bossJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id(100L + i)
                    .jobKey("boss:sp-bg-" + i)
                    .jobName("Linux系统运维")
                    .jobDescription("负责Linux维护与自动化部署")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        List<String> suggested = service.getInsights(30, null).getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue)
                .toList();
        assertFalse(suggested.isEmpty(), "补足有效在招背景样本后应推荐拆分后的安全排雷词");
        assertTrue(suggested.contains("高压电工") || suggested.contains("机房值守"), "实际推荐: " + suggested);
        assertFalse(suggested.stream().anyMatch(s -> s.contains("、")), "绝不可推荐未拆分的粘连复合标签: " + suggested);
        assertFalse(suggested.contains("Linux"), "拆分后命白名单核心技能的子词不得推荐");
        assertFalse(suggested.contains("弱电"), "拆分后命中收藏正向样本的子词不得推荐");
    }

    @Test
    void roleMismatchBlocksOnProfileFailureOrMissingAdapterAndMultiTrackWithoutTrackIdEmitsNoSuggestions() {
        LocalDateTime now = LocalDateTime.now();
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> zhilianJobs = new ArrayList<>();

        // 8 条拒岗均含「夜班」，同时 12 条在招背景不含「夜班」
        for (int i = 1; i <= 8; i++) {
            String key = "zhilian:p1-neg-" + i;
            JobFeedbackEntity fb = row((long) i, "zhilian", JobFeedbackService.ACTION_IGNORE,
                    JobFeedbackService.REASON_ROLE_MISMATCH, "物流", "100-499人", 8.0, now);
            fb.setJobKey(key);
            fb.setTrackId(i <= 4 ? 1L : 2L);
            feedbacks.add(fb);
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id((long) i)
                    .jobKey(key)
                    .jobName("夜班调度员")
                    .jobDescription("需要夜班轮班")
                    .jobLabels("[\"夜班\"]")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .trackIdsJson(i <= 4 ? "[1]" : "[2]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        for (int i = 1; i <= 12; i++) {
            zhilianJobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_ZHILIAN)
                    .id(100L + i)
                    .jobKey("zhilian:p1-bg-" + i)
                    .jobName("白班运营专员")
                    .jobDescription("日常白班运营")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .trackIdsJson("[1,2]")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(zhilianAdapter.listAllJobs()).thenReturn(zhilianJobs);

        // 1. 偏好档案读取异常 -> 必须停止生成排雷词，绝不能把用户目标词「夜班」错误推荐成排雷词
        PlatformJobAdapterRegistry regSingle = mock(PlatformJobAdapterRegistry.class);
        when(regSingle.listAllAdapters()).thenReturn(List.of(zhilianAdapter));
        when(regSingle.find(ScoringModels.PLATFORM_ZHILIAN)).thenReturn(Optional.of(zhilianAdapter));
        PreferenceProfileService brokenProfileSvc = mock(PreferenceProfileService.class);
        when(brokenProfileSvc.getOrCreateActiveProfile()).thenThrow(new RuntimeException("profile db err"));
        JobFeedbackService svcProfileErr = new JobFeedbackService(mapper, regSingle, brokenProfileSvc, null);
        assertTrue(svcProfileErr.getInsights(30, null).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "偏好档案读取异常时必须停出排雷词建议");

        // 2. 当前方向配置了 boss+zhilian，但 boss 适配器缺失 -> 必须停止生成排雷词建议
        JobTrackEntity trackWithTwoPlatforms = new JobTrackEntity();
        trackWithTwoPlatforms.setId(1L);
        trackWithTwoPlatforms.setPlatformsJson("[\"boss\",\"zhilian\"]");
        JobTrackService trackSvcMissingAdapter = mock(JobTrackService.class);
        when(trackSvcMissingAdapter.listTrackEntities()).thenReturn(List.of(trackWithTwoPlatforms));
        when(trackSvcMissingAdapter.getProfileForTrack(1L)).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运营专员"))
                .hardVetoRules(new HardVetoRules())
                .build());
        PlatformJobAdapterRegistry regMissingBoss = mock(PlatformJobAdapterRegistry.class);
        when(regMissingBoss.listAllAdapters()).thenReturn(List.of(zhilianAdapter));
        when(regMissingBoss.find(ScoringModels.PLATFORM_ZHILIAN)).thenReturn(Optional.of(zhilianAdapter));
        when(regMissingBoss.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.empty());
        JobFeedbackService svcMissingAdapter = new JobFeedbackService(mapper, regMissingBoss, null, trackSvcMissingAdapter);
        assertTrue(svcMissingAdapter.getInsights(30, 1L).getSuggestions().stream()
                        .noneMatch(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType())),
                "当前方向必要平台适配器缺失时必须停出排雷词建议");

        // 3. 多方向环境下未传 trackId（A 方向 4 条 + B 方向 4 条混合凑够 8 条）-> 只保留统计画像，不生成可执行调优建议
        JobTrackEntity trackA = new JobTrackEntity();
        trackA.setId(1L);
        trackA.setPlatformsJson("[\"zhilian\"]");
        JobTrackEntity trackB = new JobTrackEntity();
        trackB.setId(2L);
        trackB.setPlatformsJson("[\"zhilian\"]");
        JobTrackService multiTrackSvc = mock(JobTrackService.class);
        when(multiTrackSvc.listTrackEntities()).thenReturn(List.of(trackA, trackB));
        PreferenceProfileService okProfileSvc = mock(PreferenceProfileService.class);
        when(okProfileSvc.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运营专员"))
                .hardVetoRules(new HardVetoRules())
                .build());
        JobFeedbackService svcMultiGlobal = new JobFeedbackService(mapper, regSingle, okProfileSvc, multiTrackSvc);
        JobFeedbackService.FeedbackInsightsDto globalInsights = svcMultiGlobal.getInsights(30, null);
        assertEquals(8, globalInsights.getTotalCount(), "全局汇总视图仍应展示完整只读统计计数");
        assertFalse(globalInsights.getReasonDistribution().isEmpty(), "全局汇总视图仍应展示原因分布画像");
        assertTrue(globalInsights.getSuggestions().isEmpty(),
                "多方向工作区未指定 trackId 时严禁把多方向拒岗混合生成可执行调优建议");
    }

    @Test
    void roleMismatchSuggestionsExcludeTermsAlreadyCoveredByGlobalBlacklist() {
        JobFeedbackMapper mapper = mock(JobFeedbackMapper.class);
        LocalDateTime now = LocalDateTime.now();

        List<JobFeedbackEntity> feedbacks = new ArrayList<>();
        List<CanonicalJob> jobs = new ArrayList<>();
        for (int i = 1; i <= 10; i++) {
            feedbacks.add(row((long) i, "boss", "IGNORE", "ROLE_MISMATCH", "IT", "500-999人", 18.0, now.minusDays(1)));
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey("boss:k" + i)
                    .jobName("服务器运维工程师")
                    .jobLabels("[\"NPU\",\"DPU硬盘\",\"驻场\"]")
                    .jobDescription("需要熟悉 NPU 推理集群与 DPU硬盘 维护，长期客户现场驻场")
                    .userIgnored(1)
                    .observationStatus("IGNORED")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        for (int i = 11; i <= 25; i++) {
            jobs.add(CanonicalJob.builder()
                    .platform(ScoringModels.PLATFORM_BOSS)
                    .id((long) i)
                    .jobKey("boss:k" + i)
                    .jobName("Linux 运维工程师")
                    .jobLabels("[\"Linux\",\"自动化运维\"]")
                    .jobDescription("负责公司内部服务器日常运维与监控")
                    .userIgnored(0)
                    .observationStatus("ACTIVE")
                    .lastSeenAt(now.minusDays(1))
                    .build());
        }
        when(mapper.selectList(any())).thenReturn(feedbacks);

        PlatformJobAdapter bossAdapter = mock(PlatformJobAdapter.class);
        when(bossAdapter.platform()).thenReturn(ScoringModels.PLATFORM_BOSS);
        when(bossAdapter.listAllJobs()).thenReturn(jobs);

        PlatformJobAdapterRegistry reg = mock(PlatformJobAdapterRegistry.class);
        when(reg.listAllAdapters()).thenReturn(List.of(bossAdapter));
        when(reg.find(ScoringModels.PLATFORM_BOSS)).thenReturn(Optional.of(bossAdapter));

        PreferenceProfileService profileSvc = mock(PreferenceProfileService.class);
        when(profileSvc.getOrCreateActiveProfile()).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("运维工程师"))
                .coreSkills(List.of("Linux"))
                .excludeKeywords(List.of())
                .hardVetoRules(new HardVetoRules())
                .build());

        com.zeqi.application.service.BossService bossService = mock(com.zeqi.application.service.BossService.class);
        when(bossService.getBlacklistVersion()).thenReturn(2L);
        when(bossService.loadLiveBlacklistSnapshot()).thenReturn(new com.zeqi.application.service.BossService.BlacklistSnapshot(
                Set.of(), Set.of(), Set.of("NPU", "DPU"), Set.of(), 2L
        ));

        JobFeedbackService svc = new JobFeedbackService(mapper, reg, profileSvc, null);
        svc.setBossServiceForTesting(bossService);

        JobFeedbackService.FeedbackInsightsDto insights = svc.getInsights(30, null);
        List<String> suggestedValues = insights.getSuggestions().stream()
                .filter(s -> JobFeedbackService.SUGGEST_ADD_EXCLUDE_KEYWORD.equals(s.getActionType()))
                .map(JobFeedbackService.TuningSuggestionDto::getSuggestedValue)
                .toList();

        assertFalse(suggestedValues.contains("NPU"), "NPU 已在全局黑名单中，不应重复推荐");
        assertFalse(suggestedValues.contains("DPU硬盘"), "DPU 已在全局黑名单中且覆盖 DPU硬盘，不应重复推荐");
        assertTrue(suggestedValues.contains("驻场"), "未在全局黑名单中的高频负特征仍应正常推荐");
    }

    private static JobFeedbackEntity row(
            Long id, String platform, String action, String reason, String industry, String scale, Double salaryK, LocalDateTime at
    ) {
        JobFeedbackEntity e = new JobFeedbackEntity();
        e.setId(id);
        e.setPlatform(platform);
        e.setJobKey(platform + ":k" + id);
        e.setActionType(action);
        e.setReasonCode(reason);
        e.setIndustry(industry);
        e.setCompanyScale(scale);
        e.setSalaryMedianK(salaryK);
        e.setCreatedAt(at);
        return e;
    }
}
