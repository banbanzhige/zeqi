package com.zeqi.application.notification;

import com.zeqi.application.notification.channel.BarkChannelSender;
import com.zeqi.application.notification.channel.WeComChannelSender;
import com.zeqi.application.notification.dto.NotificationModels;
import com.zeqi.application.notification.dto.NotificationModels.*;
import com.zeqi.application.notification.service.NotificationDispatchService;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.PlatformCommSnapshotEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.PlatformCommSnapshotMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.service.BossService;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class NotificationRhythmServiceTest {

    @Test
    void instantPushSplitsLongJobsAndDeduplicatesOnlySuccessfulBatches() throws Exception {
        var dispatch = mock(NotificationDispatchService.class);
        var adapter = mock(PlatformJobAdapter.class);
        var evalMapper = mock(JobEvaluationMapper.class);
        var policy = NotificationPolicyDto.defaults().toBuilder()
                .enabled(true).instantEnabled(true).instantDailyMaxBatches(0).instantMaxPerScan(0).build();
        when(dispatch.getPolicy()).thenReturn(policy);
        when(dispatch.hasEnabledChannelForScope(NotificationModels.SCOPE_INSTANT_HIGH_SCORE)).thenReturn(true);
        var sent = DispatchSummary.builder().attemptedChannels(1).sentChannels(1).outcomes(List.of()).build();
        var failed = DispatchSummary.builder().attemptedChannels(1).failedChannels(1).outcomes(List.of()).build();
        when(dispatch.dispatch(any(NotificationMessage.class))).thenReturn(sent, failed, sent);
        when(adapter.platform()).thenReturn("boss");

        List<Long> ids = new ArrayList<>();
        List<JobEvaluationEntity> evaluations = new ArrayList<>();
        List<String> dedupKeys = new ArrayList<>();
        for (long id = 1; id <= 21; id++) {
            var job = CanonicalJob.builder().id(id).platform("boss").jobKey("row-" + id)
                    .jobName("测试岗位" + id + "号" + "开发".repeat(60))
                    .companyName("测试企业".repeat(40)).salary("12-16K").deliveryStatus("未投递")
                    .jobUrl("https://example.com/" + "p".repeat(550)).build();
            String jobKey = BossService.buildBossJobKey(job.toScoringView());
            var evaluation = new JobEvaluationEntity();
            evaluation.setJobKey(jobKey);
            evaluation.setTrackId(1L);
            evaluation.setGrade("S");
            evaluation.setTotalScore(100 - id / 10.0);
            evaluation.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
            ids.add(id);
            evaluations.add(evaluation);
            dedupKeys.add("INSTANT_JOB:boss:" + jobKey);
            when(adapter.getJobById(id)).thenReturn(job);
        }
        when(evalMapper.selectList(any())).thenReturn(evaluations);
        var service = new NotificationRhythmService(dispatch, new PlatformJobAdapterRegistry(List.of(adapter)),
                evalMapper, null, null);
        var now = LocalDateTime.of(2026, 12, 8, 14, 0);
        var summary = service.evaluateAndPushNewJobs("boss", Map.of(1L, ids), List.of(), now);

        assertEquals(2, summary.getSentChannels());
        assertEquals(1, summary.getFailedChannels());
        var messages = ArgumentCaptor.forClass(NotificationMessage.class);
        verify(dispatch, times(3)).dispatch(messages.capture());
        assertTrue(messages.getAllValues().get(0).getMarkdown().contains("测试岗位10号"));
        assertTrue(messages.getAllValues().get(1).getMarkdown().contains("测试岗位20号"));
        assertTrue(messages.getAllValues().get(2).getMarkdown().contains("测试岗位21号"));
        for (var message : messages.getAllValues()) {
            for (boolean stealth : List.of(false, true)) {
                var bark = new JSONObject(BarkChannelSender.buildPayload(Map.of(), "test-key", message, stealth));
                var wecom = new JSONObject(WeComChannelSender.buildPayload(message, stealth));
                assertEquals(message.effectivePlainText(stealth), bark.getString("body"));
                assertEquals(message.effectiveMarkdown(stealth), wecom.getJSONObject("markdown").getString("content"));
            }
        }
        var marked = ArgumentCaptor.forClass(String.class);
        verify(dispatch, times(11)).recordJobDedupMarker(marked.capture());
        List<String> expected = new ArrayList<>(dedupKeys.subList(0, 10));
        expected.add(dedupKeys.getLast());
        assertEquals(expected, marked.getAllValues());

        clearInvocations(dispatch);
        when(dispatch.getPolicy()).thenReturn(policy.toBuilder().instantDailyMaxBatches(1).build());
        service.evaluateAndPushNewJobs("boss", Map.of(1L, ids), List.of(), now);
        verify(dispatch).dispatch(any(NotificationMessage.class));
        verify(dispatch, times(10)).recordJobDedupMarker(anyString());
    }

    @Test
    void dailyDigestAggregatesCommSilentAndTrackerStaleAndSanitizesStealth() {
        NotificationDispatchService dispatch = mock(NotificationDispatchService.class);
        PlatformCommSnapshotMapper commMapper = mock(PlatformCommSnapshotMapper.class);
        JobApplicationTrackerMapper trackerMapper = mock(JobApplicationTrackerMapper.class);

        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 18, 0);

        PlatformCommSnapshotEntity replyOverdue = comm("boss", "星云科技", "高级产品经理", "张经理",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(3), "https://www.zhipin.com/web/geek/chat?id=1");
        PlatformCommSnapshotEntity replyDismissed = comm("boss", "已忽略公司", "忽略岗", "李经理",
                PlatformCommSyncService.CLAIM_DISMISSED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(4), "https://www.zhipin.com/web/geek/chat?id=2");
        PlatformCommSnapshotEntity replyRejected = comm("boss", "已淘汰公司", "淘汰岗", "王经理",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REJECTED,
                1, now.minusDays(4), "https://www.zhipin.com/web/geek/chat?id=3");
        PlatformCommSnapshotEntity legacyPassive = comm("wpin", "旧版被动动态", "示例岗", "",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_VIEWED,
                1, now.minusDays(4), null);
        legacyPassive.setRawSource("WPIN_ATTENTION");
        legacyPassive.setUnreadCount(1);

        PlatformCommSnapshotEntity hrSilent = comm("liepin", "青石数科", "增长经理", "周女士",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_VIEWED,
                0, now.minusDays(5), "https://c.liepin.com/im/");
        PlatformCommSnapshotEntity hrSilentPendingClaim = comm("liepin", "未认领公司", "待认领岗", "赵女士",
                PlatformCommSyncService.CLAIM_PENDING, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(5), "https://c.liepin.com/im/");

        PlatformCommSnapshotEntity unknownSender = comm("liepin", "发件人未知", "待回复岗", "HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(33), "https://c.liepin.com/im/");
        unknownSender.setRawSource("LIEPIN_IM_DOM");
        unknownSender.setUnreadCount(0);

        when(commMapper.selectList(any()))
                .thenReturn(List.of(replyOverdue, replyDismissed, replyRejected, legacyPassive))
                .thenReturn(List.of(hrSilent, hrSilentPendingClaim, unknownSender));

        JobApplicationTrackerEntity staleTracker = tracker("zhilian", "海川智造", "运营专家",
                "INTERVIEWING", now.minusDays(7), null, null);
        JobApplicationTrackerEntity dueTracker = tracker("boss", "云桥数据", "数据分析师",
                "INTERVIEW_SCHEDULED", now.minusDays(1), "2026-12-08T17:45", null);
        JobApplicationTrackerEntity laterToday = tracker("boss", "晚间面试", "产品岗",
                "INTERVIEW_SCHEDULED", now.minusDays(1), "2026-12-08T19:00", null);
        JobApplicationTrackerEntity dateOnlyToday = tracker("boss", "今天跟进", "测试岗",
                "INTERVIEW_SCHEDULED", now.minusDays(1), "2026-12-08", null);
        JobApplicationTrackerEntity removedTracker = tracker("boss", "已移出企业", "已移出岗",
                "APPLIED", now.minusDays(10), "2026-12-01", now.minusDays(1));
        JobApplicationTrackerEntity offerClosedTracker = tracker("boss", "终态企业", "终态岗",
                "REJECTED", now.minusDays(10), null, null);

        when(trackerMapper.selectList(any())).thenReturn(List.of(
                staleTracker, dueTracker, laterToday, dateOnlyToday, removedTracker, offerClosedTracker));

        NotificationRhythmService service = new NotificationRhythmService(dispatch, null, null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);
        service.setTrackerMapperForTesting(trackerMapper);

        NotificationPolicyDto policy = NotificationPolicyDto.defaults();
        DigestPreviewDto preview = service.buildDailyDigest(now, policy);

        assertTrue(preview.isHasContent(), "仅有沟通沉默或投后停滞时也应触发简报 hasContent=true");
        assertEquals(0, preview.getNewJobCount());
        assertEquals(1, preview.getReplyOverdueCount());
        assertEquals(1, preview.getHrSilentCount());
        assertEquals(2, preview.getTrackerStaleCount());

        assertTrue(preview.getMarkdown().contains("待跟进沟通提醒"));
        assertTrue(preview.getMarkdown().contains("星云科技"));
        assertTrue(preview.getMarkdown().contains("青石数科"));
        assertTrue(preview.getMarkdown().contains("海川智造"));
        assertTrue(preview.getMarkdown().contains("云桥数据"));
        assertFalse(preview.getMarkdown().contains("已忽略公司"));
        assertFalse(preview.getMarkdown().contains("已淘汰公司"));
        assertFalse(preview.getMarkdown().contains("旧版被动动态"));
        assertFalse(preview.getMarkdown().contains("未认领公司"));
        assertFalse(preview.getMarkdown().contains("发件人未知"));
        assertFalse(preview.getMarkdown().contains("已移出企业"));
        assertFalse(preview.getMarkdown().contains("终态企业"));
        assertFalse(preview.getMarkdown().contains("晚间面试"));
        assertFalse(preview.getMarkdown().contains("今天跟进"));

        // 在岗隐身版仅展示计数，不泄露公司名、职位名、HR 姓名与链接
        String stealth = preview.getStealthMarkdown();
        assertTrue(stealth.contains("待回复沟通 **1** 条"));
        assertTrue(stealth.contains("对方沉默 **1** 条"));
        assertTrue(stealth.contains("投后停滞 **2** 项"));
        for (String secret : List.of("星云科技", "高级产品经理", "张经理", "青石数科", "海川智造", "云桥数据", "zhipin.com", "liepin.com")) {
            assertFalse(stealth.contains(secret), "隐身简报不得包含敏感信息: " + secret);
        }
    }

    @Test
    void digestQuotesRecruitmentDataAndPreservesGeneratedPlatformLinks() {
        var adapter = mock(PlatformJobAdapter.class);
        var commMapper = mock(PlatformCommSnapshotMapper.class);
        var trackerMapper = mock(JobApplicationTrackerMapper.class);
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 18, 0);
        String rawLink = "[说明](https://example.com/fixture)";
        String plainLink = "［说明］（https://example.com/fixture）";
        var job = CanonicalJob.builder()
                .id(10L).platform("boss").jobKey("example-job")
                .jobName("产品支持 " + rawLink)
                .companyName("公司 " + rawLink)
                .location("深圳\n" + rawLink)
                .jobUrl("https://www.zhipin.com/job_detail/example.html")
                .firstSeenAt(now.minusHours(1))
                .build();
        when(adapter.platform()).thenReturn("boss");
        when(adapter.listAllJobs()).thenReturn(List.of(job));
        when(commMapper.selectList(any())).thenReturn(List.of(comm("boss", "沟通公司 " + rawLink, "沟通职位 " + rawLink, "",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(3), null))).thenReturn(List.of());
        when(trackerMapper.selectList(any())).thenReturn(List.of(tracker("boss", "跟进公司 " + rawLink, "跟进职位 " + rawLink,
                "INTERVIEWING", now.minusDays(8), null, null)));
        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of(adapter)), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);
        service.setTrackerMapperForTesting(trackerMapper);

        var digest = service.buildDailyDigest(now, NotificationPolicyDto.defaults());

        String markdown = digest.getMarkdown();
        assertTrue(markdown.contains("[产品支持 " + plainLink + "](https://www.zhipin.com/job_detail/example.html)"), markdown);
        assertTrue(markdown.contains("公司 " + plainLink + " · 深圳 " + plainLink), markdown);
        assertTrue(markdown.contains("[沟通职位 " + plainLink + "](https://www.zhipin.com/web/geek/chat)"), markdown);
        assertTrue(markdown.contains("跟进职位 " + plainLink + "（跟进公司 " + plainLink + "）"), markdown);
        assertTrue(markdown.indexOf("待跟进沟通提醒") < markdown.indexOf("本时段新增岗位"), markdown);
        assertTrue(markdown.indexOf("投后停滞提醒") < markdown.indexOf("本时段新增岗位"), markdown);
        assertFalse(markdown.contains(rawLink), markdown);
        assertFalse(digest.getHtml().contains("href=\"https://example.com/fixture\""), digest.getHtml());
    }

    @Test
    void policyClampsFollowupThresholdsAndRespectsDisableSwitches() {
        NotificationPolicyDto raw = NotificationPolicyDto.builder()
                .digestReplyOverdueDays(99)
                .digestHrSilentDays(0)
                .digestTrackerStaleDays(60)
                .digestIncludeCommReminders(false)
                .digestIncludeTrackerStale(false)
                .build();
        NotificationPolicyDto clamped = NotificationDispatchService.sanitizePolicy(raw);
        assertEquals(14, clamped.getDigestReplyOverdueDays());
        assertEquals(1, clamped.getDigestHrSilentDays());
        assertEquals(30, clamped.getDigestTrackerStaleDays());

        NotificationDispatchService dispatch = mock(NotificationDispatchService.class);
        PlatformCommSnapshotMapper commMapper = mock(PlatformCommSnapshotMapper.class);
        JobApplicationTrackerMapper trackerMapper = mock(JobApplicationTrackerMapper.class);
        NotificationRhythmService service = new NotificationRhythmService(dispatch, null, null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);
        service.setTrackerMapperForTesting(trackerMapper);

        DigestPreviewDto preview = service.buildDailyDigest(LocalDateTime.of(2026, 12, 8, 18, 0), clamped);
        assertFalse(preview.isHasContent());
        assertEquals(0, preview.getReplyOverdueCount());
        assertEquals(0, preview.getHrSilentCount());
        assertEquals(0, preview.getTrackerStaleCount());
        verifyNoInteractions(commMapper, trackerMapper);
    }

    @Test
    void thirtyDaySilenceThresholdStillQueriesAUsableWindow() {
        var mapper = mock(PlatformCommSnapshotMapper.class);
        var service = new NotificationRhythmService(mock(NotificationDispatchService.class), null, null, null, null);
        service.setCommSnapshotMapperForTesting(mapper);
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 18, 0);
        var oldOutgoing = comm("boss", "示例公司", "运营岗", "HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(33), null);
        when(mapper.selectList(any())).thenReturn(List.of()).thenAnswer(invocation -> {
            com.baomidou.mybatisplus.core.conditions.query.QueryWrapper<?> query = invocation.getArgument(0);
            query.getSqlSegment();
            var bounds = query.getParamNameValuePairs().values();
            assertTrue(bounds.contains(now.minusDays(30)));
            assertTrue(bounds.contains(now.minusDays(60)));
            return List.of(oldOutgoing);
        });

        var policy = NotificationPolicyDto.builder().digestIncludeCommReminders(true)
                .digestHrSilentDays(30).digestIncludeTrackerStale(false).build();
        assertEquals(1, service.buildDailyDigest(now, policy).getHrSilentCount());
    }

    @Test
    void digestCommRemindersLinkToChatEntryInsteadOfJobDetailOrSchedule() {
        var mapper = mock(PlatformCommSnapshotMapper.class);
        var service = new NotificationRhythmService(mock(NotificationDispatchService.class), null, null, null, null);
        service.setCommSnapshotMapperForTesting(mapper);
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 18, 0);

        PlatformCommSnapshotEntity bossJobLink = comm("boss", "甲公司", "后端岗", "李经理",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://www.zhipin.com/job_detail/abc123.html");
        PlatformCommSnapshotEntity zhilianImSchedule = comm("zhilian", "乙公司", "产品岗", "王经理",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://i.zhaopin.com/schedule");
        zhilianImSchedule.setRawSource("ZHILIAN_IM");
        PlatformCommSnapshotEntity liepinJobLink = comm("liepin", "丙公司", "运营岗", "赵女士",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_VIEWED,
                0, now.minusDays(5), "https://www.liepin.com/job/999.shtml");

        when(mapper.selectList(any()))
                .thenReturn(List.of(bossJobLink, zhilianImSchedule))
                .thenReturn(List.of(liepinJobLink));

        var policy = NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build();
        DigestPreviewDto preview = service.buildDailyDigest(now, policy);
        String md = preview.getMarkdown();

        assertTrue(md.contains("[后端岗](https://www.zhipin.com/web/geek/chat)"), md);
        assertTrue(md.contains("[产品岗](https://i.zhaopin.com/im)"), md);
        assertTrue(md.contains("[运营岗](https://c.liepin.com/im/)"), md);
        assertFalse(md.contains("/job_detail/"), md);
        assertFalse(md.contains("/job/999.shtml"), md);
        assertFalse(md.contains("/schedule"), md);
    }

    @Test
    void digestCommRemindersBackfillMissingJobTitleFromLocalJobsAndFallbackToHrIdentity() {
        var adapter = mock(PlatformJobAdapter.class);
        var commMapper = mock(PlatformCommSnapshotMapper.class);
        LocalDateTime now = LocalDateTime.of(2026, 12, 22, 14, 0);

        // 即使本地岗位已投递且早于今日窗口，仍应可用于补全历史 Boss 沟通快照缺失的岗位名（覆盖真实 Boss 复合键 岗位ID:招聘者ID）
        var deliveredCompositeJob = CanonicalJob.builder()
                .id(88L).platform("boss").jobKey("enc_job_88:boss_r88")
                .jobName("系统运维工程师")
                .companyName("甲科技")
                .deliveryStatus("已投递")
                .firstSeenAt(now.minusDays(10))
                .build();
        var uniquePrefixJob = CanonicalJob.builder()
                .id(89L).platform("boss").jobKey("enc_job_89:boss_r1")
                .jobName("Linux运维")
                .companyName("戊云科")
                .deliveryStatus("已投递")
                .firstSeenAt(now.minusDays(9))
                .build();
        var ambigJobA = CanonicalJob.builder()
                .id(90L).platform("boss").jobKey("enc_ambig:boss_a")
                .jobName("运维岗")
                .companyName("己网络")
                .firstSeenAt(now.minusDays(8))
                .build();
        var ambigJobB = CanonicalJob.builder()
                .id(91L).platform("boss").jobKey("enc_ambig:boss_b")
                .jobName("开发岗")
                .companyName("己网络")
                .firstSeenAt(now.minusDays(8))
                .build();
        when(adapter.platform()).thenReturn("boss");
        when(adapter.listAllJobs()).thenReturn(List.of(deliveredCompositeJob, uniquePrefixJob, ambigJobA, ambigJobB));

        PlatformCommSnapshotEntity matchedByCompositeThreadKey = comm("boss", "甲科技", "", "谢先生",
                PlatformCommSyncService.CLAIM_PENDING, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(5), "https://www.zhipin.com/web/geek/chat");
        matchedByCompositeThreadKey.setExternalThreadKey("enc_job_88:boss_r88");
        matchedByCompositeThreadKey.setExternalJobKey("enc_job_88");
        matchedByCompositeThreadKey.setHrTitle("人事专员");

        PlatformCommSnapshotEntity matchedByUniquePrefix = comm("boss", "戊云科", "", "周女士",
                PlatformCommSyncService.CLAIM_PENDING, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(5), "https://www.zhipin.com/web/geek/chat");
        matchedByUniquePrefix.setExternalThreadKey("enc_job_89:boss_r2");
        matchedByUniquePrefix.setExternalJobKey("enc_job_89");

        PlatformCommSnapshotEntity ambiguousPrefixFallback = comm("boss", "己网络", "", "赵女士",
                PlatformCommSyncService.CLAIM_PENDING, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(5), "https://www.zhipin.com/web/geek/chat");
        ambiguousPrefixFallback.setExternalThreadKey("enc_ambig:boss_c");
        ambiguousPrefixFallback.setExternalJobKey("enc_ambig");

        PlatformCommSnapshotEntity offDbWithHrTitle = comm("boss", "乙网络", null, "李女士",
                PlatformCommSyncService.CLAIM_PENDING, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(7), "https://www.zhipin.com/web/geek/chat");
        offDbWithHrTitle.setHrTitle("招聘主管");

        PlatformCommSnapshotEntity offDbHrNameOnly = comm("boss", "丙信息", "   ", "王HR",
                PlatformCommSyncService.CLAIM_PENDING, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(6), "https://www.zhipin.com/web/geek/chat");
        offDbHrNameOnly.setHrTitle("HR");

        PlatformCommSnapshotEntity offDbNoMeta = comm("boss", "丁数科", "", "",
                PlatformCommSyncService.CLAIM_PENDING, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(4), "https://www.zhipin.com/web/geek/chat");

        when(commMapper.selectList(any()))
                .thenReturn(List.of(
                        matchedByCompositeThreadKey, matchedByUniquePrefix, ambiguousPrefixFallback,
                        offDbWithHrTitle, offDbHrNameOnly, offDbNoMeta))
                .thenReturn(List.of());

        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of(adapter)), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);

        var policy = NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build();
        DigestPreviewDto preview = service.buildDailyDigest(now, policy);
        String md = preview.getMarkdown();

        assertTrue(md.contains("[系统运维工程师](https://www.zhipin.com/web/geek/chat)（甲科技）"), md);
        assertTrue(md.contains("[Linux运维](https://www.zhipin.com/web/geek/chat)（戊云科）"), md);
        assertTrue(md.contains("[与赵女士沟通](https://www.zhipin.com/web/geek/chat)（己网络）"), md);
        assertTrue(md.contains("[与李女士·招聘主管沟通](https://www.zhipin.com/web/geek/chat)（乙网络）"), md);
        assertTrue(md.contains("[与王HR沟通](https://www.zhipin.com/web/geek/chat)（丙信息）"), md);
        assertTrue(md.contains("[沟通职位](https://www.zhipin.com/web/geek/chat)（丁数科）"), md);
        assertFalse(preview.getStealthMarkdown().contains("李女士"));
        assertFalse(preview.getStealthMarkdown().contains("招聘主管"));
    }

    private static PlatformCommSnapshotEntity comm(
            String platform, String company, String job, String hr,
            String claimStatus, String commStatus, int fromHr, LocalDateTime activityAt, String url
    ) {
        PlatformCommSnapshotEntity e = new PlatformCommSnapshotEntity();
        e.setPlatform(platform);
        e.setCompanyName(company);
        e.setJobName(job);
        e.setHrName(hr);
        e.setClaimStatus(claimStatus);
        e.setCommStatus(commStatus);
        e.setLastMessageFromHr(fromHr);
        e.setLastActivityAt(activityAt);
        e.setExternalUrl(url);
        return e;
    }

    private static JobApplicationTrackerEntity tracker(
            String platform, String company, String job, String stage,
            LocalDateTime stageUpdatedAt, String nextActionAt, LocalDateTime removedAt
    ) {
        JobApplicationTrackerEntity e = new JobApplicationTrackerEntity();
        e.setPlatform(platform);
        e.setCompanyName(company);
        e.setJobName(job);
        e.setStage(stage);
        e.setStageUpdatedAt(stageUpdatedAt);
        e.setNextActionAt(nextActionAt);
        e.setRemovedAt(removedAt);
        return e;
    }
}
