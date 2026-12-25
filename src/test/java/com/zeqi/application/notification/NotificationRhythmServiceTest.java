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
import java.util.Set;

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
    void digestCommRemindersPreferSpecificJobDetailWithChatEntryInsteadOfOnlyGenericInbox() {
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

        assertTrue(md.contains("[后端岗](https://www.zhipin.com/job_detail/abc123.html)（甲公司）· 待回复已 2 天 · [聊天列表](https://www.zhipin.com/web/geek/chat)"), md);
        assertTrue(md.contains("[产品岗](https://i.zhaopin.com/im)（乙公司）· 待回复已 2 天\n"), md);
        assertTrue(md.contains("[运营岗](https://www.liepin.com/job/999.shtml)（丙公司）· 对方已沉默 5 天 · [聊天页](https://c.liepin.com/im/)"), md);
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

        assertTrue(md.contains("[系统运维工程师](https://www.zhipin.com/job_detail/enc_job_88.html)（甲科技）· 待回复已 5 天 · [聊天页](https://www.zhipin.com/web/geek/chat?id=boss_r88)"), md);
        assertTrue(md.contains("[Linux运维](https://www.zhipin.com/job_detail/enc_job_89.html)（戊云科）· 待回复已 5 天 · [聊天页](https://www.zhipin.com/web/geek/chat?id=boss_r2)"), md);
        assertTrue(md.contains("[与赵女士沟通](https://www.zhipin.com/job_detail/enc_ambig.html)（己网络）· 待回复已 5 天 · [聊天页](https://www.zhipin.com/web/geek/chat?id=boss_c)"), md);
        assertTrue(md.contains("[与李女士·招聘主管沟通](https://www.zhipin.com/web/geek/chat)（乙网络）"), md);
        assertTrue(md.contains("[与王HR沟通](https://www.zhipin.com/web/geek/chat)（丙信息）"), md);
        assertTrue(md.contains("[沟通职位](https://www.zhipin.com/web/geek/chat)（丁数科）"), md);
        assertFalse(preview.getStealthMarkdown().contains("李女士"));
        assertFalse(preview.getStealthMarkdown().contains("招聘主管"));
    }

    @Test
    void digestZhilianRemindersPreferImThenLocalJobLinkThenSnapshotDetailThenCanonicalAndLabelScheduleFallback() {
        var zhilianAdapter = mock(PlatformJobAdapter.class);
        var commMapper = mock(PlatformCommSnapshotMapper.class);
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 9, 0);

        var localJob = CanonicalJob.builder()
                .id(291L)
                .platform("zhilian")
                .jobKey("CCL1289950590J40899583414")
                .jobName("计算机运维工程师")
                .companyName("成都卡美多时尚科技")
                .jobUrl("https://www.zhaopin.com/jobdetail/CCL1289950590J40899583414.htm")
                .deliveryStatus("已投递")
                .firstSeenAt(now.minusDays(8))
                .build();
        when(zhilianAdapter.platform()).thenReturn("zhilian");
        when(zhilianAdapter.listAllJobs()).thenReturn(List.of(localJob));

        // 1) 智联真实 IM 会话（待我回复） -> 仍跳转智联聊天页 /im
        PlatformCommSnapshotEntity imRow = comm("zhilian", "甲智联", "平台架构师", "李HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://i.zhaopin.com/schedule");
        imRow.setRawSource("ZHILIAN_IM");

        // 2) 智联非 IM 待我回复 + 本地已关联岗位（仅凭 matchedSourceRowId 或纯数字后缀关联） -> 使用本地 job_link
        PlatformCommSnapshotEntity replyLocalLinked = comm("zhilian", "成都卡美多时尚科技", "计算机运维工程师", "张HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(3), "https://i.zhaopin.com/schedule");
        replyLocalLinked.setRawSource("ZHILIAN_SCHEDULE");
        replyLocalLinked.setMatchedSourceRowId(291L);

        // 3) 智联对方沉默 + 本地关联（同测试员反馈场景 id=291） -> 使用本地 job_link，绝不跳 /schedule
        PlatformCommSnapshotEntity silentLocalLinked = comm("zhilian", "成都卡美多时尚科技", "计算机运维工程师", "张HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(4), "https://i.zhaopin.com/schedule");
        silentLocalLinked.setRawSource("ZHILIAN_SCHEDULE");
        silentLocalLinked.setExternalJobKey("40899583414");

        // 4) 智联对方沉默 + 快照自带合法 jobdetail 链接（本地库无此岗） -> 使用快照原岗链接
        PlatformCommSnapshotEntity silentSnapshotDetail = comm("zhilian", "乙科技", "系统工程师", "陈HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_VIEWED,
                0, now.minusDays(5), "https://www.zhaopin.com/jobdetail/CC223344556J90000001234.htm");
        silentSnapshotDetail.setRawSource("ZHILIAN_SCHEDULE");

        // 5) 智联对方沉默 + 仅有完整编号 externalJobKey（无本地岗、快照 url 是 /schedule） -> 构造官方 jobdetail
        PlatformCommSnapshotEntity silentCanonical = comm("zhilian", "丙数科", "云运维", "赵HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(6), "https://i.zhaopin.com/schedule");
        silentCanonical.setRawSource("ZHILIAN_SCHEDULE");
        silentCanonical.setExternalJobKey("CC778899001J90000005678");

        // 6) 智联对方沉默 + 仅剩纯数字编号且无本地匹配 -> 兜底显示「查看求职进展」，绝不把岗位名链接到 /schedule
        PlatformCommSnapshotEntity silentNumericFallback = comm("zhilian", "丁网络", "基础运维", "孙HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(7), "https://www.zhaopin.com/jobdetail/99988877766.htm");
        silentNumericFallback.setRawSource("ZHILIAN_SCHEDULE");
        silentNumericFallback.setExternalJobKey("99988877766");

        // 1b) 智联已投递的真实 IM 会话（ZHILIAN_IM_DELIVERED） -> 岗位名直达具体原岗，末尾附「聊天页」入口；resolveChatUrl 仍返回 /im
        PlatformCommSnapshotEntity imDeliveredRow = comm("zhilian", "甲子科技", "云原生运维", "林HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://www.zhaopin.com/jobdetail/CC111222333J90000009999.htm");
        imDeliveredRow.setRawSource("ZHILIAN_IM_DELIVERED");
        assertEquals("https://i.zhaopin.com/im", PlatformCommSyncService.resolveChatUrl(imDeliveredRow));

        // 7) Boss 有具体原岗链接 -> 岗位名直达原岗详情页，同时附「聊天页」入口
        PlatformCommSnapshotEntity bossSilent = comm("boss", "戊科技", "SRE工程师", "周HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(4), "https://www.zhipin.com/job_detail/boss_xyz.html");

        // 8) Boss 无原岗链接但有 externalJobKey -> 构造官方 job_detail 原岗 + 附「聊天页」入口
        PlatformCommSnapshotEntity bossByKey = comm("boss", "己数科", "中间件运维", "吴HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(5), "https://www.zhipin.com/web/geek/chat");
        bossByKey.setExternalJobKey("encrypt_boss_999");

        // 9) Boss 纯聊天记录（无原岗链接也无 jobKey） -> 退回聊天页且不重复附「聊天页」
        PlatformCommSnapshotEntity bossChatOnly = comm("boss", "庚信息", "", "王女士",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://www.zhipin.com/web/geek/chat");
        bossChatOnly.setHrTitle("HR");

        when(commMapper.selectList(any()))
                .thenReturn(List.of(imRow, imDeliveredRow, replyLocalLinked, bossChatOnly))
                .thenReturn(List.of(silentLocalLinked, silentSnapshotDetail, silentCanonical, silentNumericFallback, bossSilent, bossByKey));

        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of(zhilianAdapter)), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);

        var policy = NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build();
        DigestPreviewDto preview = service.buildDailyDigest(now, policy);
        String md = preview.getMarkdown();

        assertTrue(md.contains("[平台架构师](https://i.zhaopin.com/im)（甲智联）· 待回复已 2 天\n"), md);
        assertTrue(md.contains("[云原生运维](https://www.zhaopin.com/jobdetail/CC111222333J90000009999.htm)（甲子科技）· 待回复已 2 天 · [聊天页](https://i.zhaopin.com/im)"), md);
        assertTrue(md.contains("[计算机运维工程师](https://www.zhaopin.com/jobdetail/CCL1289950590J40899583414.htm)（成都卡美多时尚科技）· 待回复已 3 天"), md);
        assertTrue(md.contains("[计算机运维工程师](https://www.zhaopin.com/jobdetail/CCL1289950590J40899583414.htm)（成都卡美多时尚科技）· 对方已沉默 4 天"), md);
        assertTrue(md.contains("[系统工程师](https://www.zhaopin.com/jobdetail/CC223344556J90000001234.htm)"), md);
        assertTrue(md.contains("[云运维](https://www.zhaopin.com/jobdetail/CC778899001J90000005678.htm)"), md);
        assertTrue(md.contains("基础运维（丁网络）· 对方已沉默 7 天 · [查看求职进展](https://i.zhaopin.com/schedule)"), md);
        assertFalse(md.contains("[基础运维](https://i.zhaopin.com/schedule)"), md);
        assertFalse(md.contains("[计算机运维工程师](https://i.zhaopin.com/schedule)"), md);
        assertTrue(md.contains("[SRE工程师](https://www.zhipin.com/job_detail/boss_xyz.html)（戊科技）· 对方已沉默 4 天 · [聊天列表](https://www.zhipin.com/web/geek/chat)"), md);
        assertTrue(md.contains("[中间件运维](https://www.zhipin.com/job_detail/encrypt_boss_999.html)（己数科）· 对方已沉默 5 天 · [聊天列表](https://www.zhipin.com/web/geek/chat)"), md);
        assertTrue(md.contains("[与王女士·HR沟通](https://www.zhipin.com/web/geek/chat)（庚信息）· 待回复已 2 天\n"), md);
    }

    @Test
    void mergedZhilianFeedbackWithImPreservesChatEntryAndJob51DigestRejectsDirtyLocalLink() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 12, 0);

        // 1) 智联多来源合并：ZHILIAN_FEEDBACK + ZHILIAN_IM / ZHILIAN_IM_DELIVERED
        var mergedMap = new java.util.LinkedHashMap<String, com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem>();
        String keyA = "CC100000001J90000001111";
        String urlA = "https://www.zhaopin.com/jobdetail/" + keyA + ".htm";
        var fbA = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", keyA, keyA, "甲智联", "运维A", "10-15K", "张HR", "HR",
                PlatformCommSyncService.COMM_VIEWED, "已查看", 0, "已查看", false,
                now.minusDays(4), "4天前", urlA, "ZHILIAN_FEEDBACK");
        var imA = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", keyA, keyA, "甲智联", "运维A", "10-15K", "张HR", "HR",
                PlatformCommSyncService.COMM_REPLIED, "已回复", 1, "方便聊下吗", true,
                now.minusDays(2), "2天前", urlA, "ZHILIAN_IM");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", mergedMap, fbA);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", mergedMap, imA);
        var mergedA = mergedMap.get(keyA);
        assertNotNull(mergedA);
        assertEquals("ZHILIAN_FEEDBACK", mergedA.rawSource(), "合并后仍应保留投递凭证来源");
        assertTrue(mergedA.hasImChat(), "投递反馈合并普通 IM 后必须保留真实聊天标记");

        String keyB = "CC100000002J90000002222";
        String urlB = "https://www.zhaopin.com/jobdetail/" + keyB + ".htm";
        var fbB = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", keyB, keyB, "乙智联", "运维B", "12-18K", "李HR", "HR",
                PlatformCommSyncService.COMM_VIEWED, "已查看", 0, "已查看", false,
                now.minusDays(4), "4天前", urlB, "ZHILIAN_FEEDBACK");
        var imDeliveredB = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", keyB, keyB, "乙智联", "运维B", "12-18K", "李HR", "HR",
                PlatformCommSyncService.COMM_REPLIED, "已回复", 1, "已收到简历", true,
                now.minusDays(2), "2天前", urlB, "ZHILIAN_IM_DELIVERED");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", mergedMap, fbB);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", mergedMap, imDeliveredB);
        var mergedB = mergedMap.get(keyB);
        assertNotNull(mergedB);
        assertEquals("ZHILIAN_FEEDBACK", mergedB.rawSource());
        assertTrue(mergedB.hasImChat(), "投递反馈合并已投递 IM 后必须保留真实聊天标记");

        PlatformCommSnapshotEntity snapA = comm("zhilian", "甲智联", "运维A", "张HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), urlA);
        snapA.setRawSource(mergedA.rawSource());
        snapA.setHasImChat(mergedA.hasImChat() ? 1 : 0);

        PlatformCommSnapshotEntity snapB = comm("zhilian", "乙智联", "运维B", "李HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), urlB);
        snapB.setRawSource(mergedB.rawSource());
        snapB.setHasImChat(mergedB.hasImChat() ? 1 : 0);

        assertEquals("https://i.zhaopin.com/im", PlatformCommSyncService.resolveChatUrl(snapA));
        assertEquals("https://i.zhaopin.com/im", PlatformCommSyncService.resolveChatUrl(snapB));

        // 2) 51job 历史脏数据：本地库岗位 123456789 存着错误链接 987654321.html，快照里有正确链接 123456789.html
        var job51Adapter = mock(PlatformJobAdapter.class);
        when(job51Adapter.platform()).thenReturn("job51");
        when(job51Adapter.listAllJobs()).thenReturn(List.of(
                CanonicalJob.builder()
                        .id(123456789L)
                        .platform("job51")
                        .jobKey("123456789")
                        .jobName("51运维岗")
                        .companyName("丙科技")
                        .jobUrl("https://jobs.51job.com/chengdu/987654321.html")
                        .firstSeenAt(now.minusDays(10))
                        .build()
        ));
        PlatformCommSnapshotEntity job51Snap = comm("job51", "丙科技", "51运维岗", "陈HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(4), "https://jobs.51job.com/chengdu/123456789.html");
        job51Snap.setExternalJobKey("123456789");
        job51Snap.setMatchedSourceRowId(123456789L);

        var commMapper = mock(PlatformCommSnapshotMapper.class);
        when(commMapper.selectList(any()))
                .thenReturn(List.of(snapA, snapB))
                .thenReturn(List.of(job51Snap));

        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of(job51Adapter)), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);
        var policy = NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build();
        String md = service.buildDailyDigest(now, policy).getMarkdown();

        assertTrue(md.contains("[运维A](" + urlA + ")（甲智联）· 待回复已 2 天 · [聊天页](https://i.zhaopin.com/im)"), md);
        assertTrue(md.contains("[运维B](" + urlB + ")（乙智联）· 待回复已 2 天 · [聊天页](https://i.zhaopin.com/im)"), md);
        assertTrue(md.contains("[51运维岗](https://jobs.51job.com/chengdu/123456789.html)（丙科技）· 对方已沉默 4 天"), md);
        assertFalse(md.contains("987654321.html"), md);
    }

    @Test
    void zhilianSessionThreadKeyNeverBecomesJobDetailAndDomBackfillPreservesImChat() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 14, 0);

        // 1) 智联 IM（普通 IM + 已投递 IM）缺少岗位编号、仅有会话编号 sessionid 时，严禁拼接 /jobdetail/<sessionid>.htm
        String talkJson = """
            {
              "code": 200,
              "data": {
                "list": [
                  {
                    "sessionid": "talk_session_ab12",
                    "companyName": "会话甲科技",
                    "jobName": "Linux运维",
                    "hrName": "张女士",
                    "lastMsg": "你好方便发份简历吗",
                    "lastSenderRole": "HR",
                    "unreadCount": 1,
                    "jobResumeId": 0,
                    "lastMsgTime": "2026-12-21 10:00:00"
                  },
                  {
                    "sessionid": "talk_session_cd34",
                    "companyName": "会话乙科技",
                    "jobName": "系统运维",
                    "hrName": "李先生",
                    "lastMsg": "简历已收到，聊一下",
                    "lastSenderRole": "HR",
                    "unreadCount": 1,
                    "jobResumeId": 987654,
                    "lastMsgTime": "2026-12-21 11:00:00"
                  }
                ]
              }
            }
            """;
        var parsedTalks = com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.parseZhilianTalkListJson(talkJson);
        assertEquals(2, parsedTalks.size());

        PlatformCommSnapshotEntity sessionIm = comm("zhilian", parsedTalks.get(0).companyName(),
                parsedTalks.get(0).jobName(), parsedTalks.get(0).hrName(),
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), parsedTalks.get(0).externalUrl());
        sessionIm.setExternalThreadKey(parsedTalks.get(0).externalThreadKey());
        sessionIm.setExternalJobKey(parsedTalks.get(0).externalJobKey());
        sessionIm.setRawSource(parsedTalks.get(0).rawSource());
        sessionIm.setHasImChat(parsedTalks.get(0).hasImChat() ? 1 : 0);

        PlatformCommSnapshotEntity sessionImDelivered = comm("zhilian", parsedTalks.get(1).companyName(),
                parsedTalks.get(1).jobName(), parsedTalks.get(1).hrName(),
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), parsedTalks.get(1).externalUrl());
        sessionImDelivered.setExternalThreadKey(parsedTalks.get(1).externalThreadKey());
        sessionImDelivered.setExternalJobKey(parsedTalks.get(1).externalJobKey());
        sessionImDelivered.setRawSource(parsedTalks.get(1).rawSource());
        sessionImDelivered.setHasImChat(parsedTalks.get(1).hasImChat() ? 1 : 0);

        // 2) 智联 投递反馈 + 普通 IM / 已投递 IM 合并后，通过页面 DOM 补全完整岗位编号时必须保留 hasImChat 与元数据
        var items = new java.util.LinkedHashMap<String, com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem>();
        String numA = "40899583414";
        String fullA = "CCL1289950590J40899583414";
        var fbNumA = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", numA, numA, "甲智联", "运维A", "10-15K", "王HR", "HR",
                PlatformCommSyncService.COMM_VIEWED, "已查看", 0, "已查看", false,
                now.minusDays(4), "4天前", "https://i.zhaopin.com/schedule", "ZHILIAN_FEEDBACK",
                "NONE", "ev_num_a");
        var imNumA = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", numA, numA, "甲智联", "运维A", "10-15K", "王HR", "HR",
                PlatformCommSyncService.COMM_REPLIED, "已回复", 1, "方便聊聊吗", true,
                now.minusDays(2), "2天前", "https://i.zhaopin.com/im", "ZHILIAN_IM");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", items, fbNumA);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", items, imNumA);

        String numB = "40899583499";
        String fullB = "CCL1289950590J40899583499";
        var fbNumB = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", numB, numB, "乙智联", "运维B", "12-18K", "赵HR", "HR",
                PlatformCommSyncService.COMM_VIEWED, "已查看", 0, "已查看", false,
                now.minusDays(4), "4天前", "https://i.zhaopin.com/schedule", "ZHILIAN_FEEDBACK",
                "NONE", "ev_num_b");
        var imDeliveredNumB = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", numB, numB, "乙智联", "运维B", "12-18K", "赵HR", "HR",
                PlatformCommSyncService.COMM_REPLIED, "已回复", 1, "简历已收到", true,
                now.minusDays(2), "2天前", "https://i.zhaopin.com/im", "ZHILIAN_IM_DELIVERED");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", items, fbNumB);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", items, imDeliveredNumB);

        com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.reconcileZhilianFeedbackWithDomHints(
                items,
                List.of(
                        new com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.ZhilianFeedbackDomHint(
                                fullA, "运维A", "甲智联", "https://www.zhaopin.com/jobdetail/" + fullA + ".htm"),
                        new com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.ZhilianFeedbackDomHint(
                                fullB, "运维B", "乙智联", "https://www.zhaopin.com/jobdetail/" + fullB + ".htm")
                )
        );
        var upgradedA = items.get(fullA);
        var upgradedB = items.get(fullB);
        assertNotNull(upgradedA);
        assertNotNull(upgradedB);
        assertTrue(upgradedA.hasImChat(), "DOM 补全编号后必须保留普通 IM 的 hasImChat 标记");
        assertTrue(upgradedB.hasImChat(), "DOM 补全编号后必须保留已投递 IM 的 hasImChat 标记");
        assertEquals("ev_num_a", upgradedA.deliveryEventId());
        assertEquals("ev_num_b", upgradedB.deliveryEventId());

        // 3) 同样验证 reconcileZhilianFeedback 在纯数字已合并 IM 记录与完整编号记录合并时保留 hasImChat 与元数据
        var reconcileItems = new java.util.LinkedHashMap<String, com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem>();
        String numC = "40899583555";
        String fullC = "CCL1289950590J40899583555";
        var fbNumC = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", numC, numC, "丙智联", "运维C", "14-20K", "周HR", "HR",
                PlatformCommSyncService.COMM_VIEWED, "已查看", 0, "已查看", false,
                now.minusDays(4), "4天前", "https://i.zhaopin.com/schedule", "ZHILIAN_FEEDBACK",
                "NONE", "ev_num_c");
        var imNumC = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", numC, numC, "丙智联", "运维C", "14-20K", "周HR", "HR",
                PlatformCommSyncService.COMM_REPLIED, "已回复", 1, "约个时间", true,
                now.minusDays(2), "2天前", "https://i.zhaopin.com/im", "ZHILIAN_IM");
        var interviewFullC = new com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem(
                "zhilian", fullC, fullC, "丙智联", "运维C", "14-20K", "周HR", "HR",
                PlatformCommSyncService.COMM_VIEWED, "已查看", 0, "进展更新", false,
                now.minusDays(3), "3天前", "https://www.zhaopin.com/jobdetail/" + fullC + ".htm", "ZHILIAN_FEEDBACK");
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", reconcileItems, fbNumC);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", reconcileItems, imNumC);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "mergeItem", reconcileItems, interviewFullC);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                com.zeqi.worker.comm.PlaywrightPlatformCommFetcher.class, "reconcileZhilianFeedback", reconcileItems);
        var reconciledC = reconcileItems.get(fullC);
        assertNotNull(reconciledC);
        assertTrue(reconciledC.hasImChat(), "reconcileZhilianFeedback 补全编号后必须保留 hasImChat 标记");
        assertEquals("ev_num_c", reconciledC.deliveryEventId());

        PlatformCommSnapshotEntity domSnapA = comm("zhilian", "甲智联", "运维A", "王HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), upgradedA.externalUrl());
        domSnapA.setExternalJobKey(upgradedA.externalJobKey());
        domSnapA.setRawSource(upgradedA.rawSource());
        domSnapA.setHasImChat(upgradedA.hasImChat() ? 1 : 0);

        PlatformCommSnapshotEntity domSnapB = comm("zhilian", "乙智联", "运维B", "赵HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), upgradedB.externalUrl());
        domSnapB.setExternalJobKey(upgradedB.externalJobKey());
        domSnapB.setRawSource(upgradedB.rawSource());
        domSnapB.setHasImChat(upgradedB.hasImChat() ? 1 : 0);

        var commMapper = mock(PlatformCommSnapshotMapper.class);
        when(commMapper.selectList(any()))
                .thenReturn(List.of(sessionIm, sessionImDelivered, domSnapA, domSnapB))
                .thenReturn(List.of());
        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of()), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);
        String md = service.buildDailyDigest(now, NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build()).getMarkdown();

        assertFalse(md.contains("talk_session_ab12.htm"), md);
        assertFalse(md.contains("talk_session_cd34.htm"), md);
        assertTrue(md.contains("[Linux运维](https://i.zhaopin.com/im)（会话甲科技）· 待回复已 2 天\n"), md);
        assertTrue(md.contains("[系统运维](https://i.zhaopin.com/im)（会话乙科技）· 待回复已 2 天\n"), md);
        assertTrue(md.contains("[运维A](https://www.zhaopin.com/jobdetail/" + fullA + ".htm)（甲智联）· 待回复已 2 天 · [聊天页](https://i.zhaopin.com/im)"), md);
        assertTrue(md.contains("[运维B](https://www.zhaopin.com/jobdetail/" + fullB + ".htm)（乙智联）· 待回复已 2 天 · [聊天页](https://i.zhaopin.com/im)"), md);
    }

    @Test
    void commReminderResolvesBossCompositeKeyAndWpinGxrcDetailLinks() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 23, 17, 0);

        // 1) Boss 仅保留 matchedJobKey 复合键 encryptJobId:encryptBossId，无本地链接与 externalJobKey（发出后对方沉默分组）
        PlatformCommSnapshotEntity bossComposite = comm("boss", "栖木数科", "后端研发", "林总",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(4), "https://www.zhipin.com/web/geek/chat");
        bossComposite.setMatchedJobKey("encJob998877:encBoss112233");

        // 2) Boss 纯招聘者键 boss:<bossId> 严禁拼接假 /job_detail/ 链接
        PlatformCommSnapshotEntity bossRecruiterOnly = comm("boss", "未匹配公司", "沟通职位", "周女士",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://www.zhipin.com/web/geek/chat");
        bossRecruiterOnly.setMatchedJobKey("boss:encBoss445566");

        // 3) 外聘网面试邀请（WPIN_INTERVIEW）：保留原岗详情链接，同时附带「查看面试邀请」处理入口；无岗位编号时回退面试邀请页
        PlatformCommSnapshotEntity wpinInterview = comm("wpin", "出海科技", "海外运营", "陈HR",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_INTERVIEW_INVITED,
                1, now.minusDays(2), "https://www.wpinjobs.com/personal/jobs_interview.htm");
        wpinInterview.setExternalJobKey("wpin:778899");
        wpinInterview.setRawSource("WPIN_INTERVIEW");

        PlatformCommSnapshotEntity wpinInterviewNoKey = comm("wpin", "远航科技", "海外产品", "赵HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_INTERVIEW_INVITED,
                1, now.minusDays(2), "https://www.wpinjobs.com/personal/jobs_interview.htm");
        wpinInterviewNoKey.setRawSource("WPIN_INTERVIEW");

        // 4) 广西人才网：优先解析规范原岗详情链接（剔除 trackingGuid）
        PlatformCommSnapshotEntity gxrcRow = comm("gxrc", "南宁智造", "电气工程师", "梁HR",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://www.gxrc.com/jobDetail/0123456789abcdef0123456789abcdef?trackingGuid=xyz");

        var commMapper = mock(PlatformCommSnapshotMapper.class);
        when(commMapper.selectList(any()))
                .thenReturn(List.of(bossRecruiterOnly, wpinInterview, wpinInterviewNoKey, gxrcRow))
                .thenReturn(List.of(bossComposite));
        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of()), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);
        String md = service.buildDailyDigest(now, NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build()).getMarkdown();

        assertTrue(md.contains("[后端研发](https://www.zhipin.com/job_detail/encJob998877.html)（栖木数科）· 对方已沉默 4 天 · [聊天页](https://www.zhipin.com/web/geek/chat?id=encBoss112233)"), md);
        assertFalse(md.contains("boss:encBoss445566"), md);
        assertFalse(md.contains("encBoss445566.html"), md);
        assertTrue(md.contains("[沟通职位](https://www.zhipin.com/web/geek/chat?id=encBoss445566)（未匹配公司）· 待回复已 2 天\n"), md);
        assertTrue(md.contains("[海外运营](https://www.wpinjobs.com/jobs/jobs-show-778899-.htm)（出海科技）· 待回复已 2 天 · [查看面试邀请](https://www.wpinjobs.com/personal/jobs_interview.htm)\n"), md);
        assertTrue(md.contains("[海外产品](https://www.wpinjobs.com/personal/jobs_interview.htm)（远航科技）· 待回复已 2 天\n"), md);
        assertTrue(md.contains("[电气工程师](https://www.gxrc.com/jobDetail/0123456789abcdef0123456789abcdef)（南宁智造）· 待回复已 2 天\n"), md);
        assertFalse(md.contains("trackingGuid=xyz"), md);
    }

    @Test
    void zhilianMalformedNumberAndUnavailableSnapshotFallbackAndMixedPlatformBriefCoverage() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 24, 10, 0);
        String malformedKey = "CCL15310927014090186014";
        assertFalse(com.zeqi.application.scoring.platform.ZhilianJobKey.isValidDetailJobNumber(malformedKey));
        assertNull(com.zeqi.application.scoring.platform.ZhilianJobKey.canonicalDetailUrl(malformedKey));
        assertTrue(com.zeqi.application.scoring.platform.ZhilianJobKey.isBrokenDetailUrl(
                "https://www.zhaopin.com/jobdetail/" + malformedKey + ".htm"));

        // 1) 智联畸形编号（无 J）IM 必须回退到 https://i.zhaopin.com/im，绝不生成 jobdetail
        PlatformCommSnapshotEntity malformedIm = comm("zhilian", "畸形IM公司", "运维专员", "张HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(3), "https://www.zhaopin.com/jobdetail/" + malformedKey + ".htm");
        malformedIm.setExternalJobKey(malformedKey);
        malformedIm.setRawSource("ZHILIAN_IM");
        malformedIm.setHasImChat(1);

        // 2) 智联畸形编号（无 J）非 IM 投递反馈必须回退「查看求职进展」
        PlatformCommSnapshotEntity malformedFb = comm("zhilian", "畸形反馈公司", "系统运维", "李HR",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(5), "https://www.zhaopin.com/jobdetail/" + malformedKey + ".htm");
        malformedFb.setExternalJobKey(malformedKey);
        malformedFb.setRawSource("ZHILIAN_FEEDBACK");

        // 3) 智联完整编号但已核实 LINK_INVALID -> 回退求职进展，不再输出已知 404 链接
        String deadKey = "CCL1530910270J40901860014";
        PlatformCommSnapshotEntity deadFeedback = comm("zhilian", "已删岗公司", "运维工程师", "王HR",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_VIEWED,
                0, now.minusDays(4), "https://www.zhaopin.com/jobdetail/" + deadKey + ".htm");
        deadFeedback.setExternalJobKey(deadKey);
        deadFeedback.setRawSource("ZHILIAN_FEEDBACK");
        deadFeedback.setJobAvailabilityStatus(PlatformCommSyncService.AVAIL_LINK_INVALID);

        // 4) Boss + 51job 混合样本同时出现在「待我回复」与「发出后对方沉默」分组
        PlatformCommSnapshotEntity bossReply = comm("boss", "青瓷云", "SRE工程师", "周总",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://www.zhipin.com/job_detail/encBossSre123.html");
        PlatformCommSnapshotEntity job51Reply = comm("job51", "天工科技", "Linux运维", "陈HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://jobs.51job.com/chengdu/174581839.html");
        PlatformCommSnapshotEntity bossSilent = comm("boss", "锦江数据", "云平台运维", "刘HR",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(6), "https://www.zhipin.com/job_detail/encBossCloud99.html");
        PlatformCommSnapshotEntity job51Silent = comm("job51", "蜀道数科", "自动化运维", "吴HR",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_VIEWED,
                0, now.minusDays(4), "https://jobs.51job.com/all/172190414.html");

        var commMapper = mock(PlatformCommSnapshotMapper.class);
        when(commMapper.selectList(any()))
                .thenReturn(List.of(malformedIm, bossReply, job51Reply))
                .thenReturn(List.of(malformedFb, deadFeedback, bossSilent, job51Silent));
        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of()), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);

        String md = service.buildDailyDigest(now, NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build()).getMarkdown();

        assertFalse(md.contains(malformedKey), "简报绝不能输出畸形智联编号链接：\n" + md);
        assertFalse(md.contains(deadKey), "已标记 LINK_INVALID 的智联失效岗不应继续输出 404 原岗链接：\n" + md);
        assertTrue(md.contains("[运维专员](https://i.zhaopin.com/im)（畸形IM公司）"), md);
        assertTrue(md.contains("系统运维（畸形反馈公司）· 对方已沉默 5 天 · [查看求职进展](https://i.zhaopin.com/schedule)"), md);
        assertTrue(md.contains("运维工程师（已删岗公司）· 对方已沉默 4 天 · [查看求职进展](https://i.zhaopin.com/schedule)"), md);
        assertTrue(md.contains("**[Boss直聘]** [SRE工程师](https://www.zhipin.com/job_detail/encBossSre123.html)"), md);
        assertTrue(md.contains("**[51job]** [Linux运维](https://jobs.51job.com/chengdu/174581839.html)"), md);
        assertTrue(md.contains("**[Boss直聘]** [云平台运维](https://www.zhipin.com/job_detail/encBossCloud99.html)"), md);
        assertTrue(md.contains("**[51job]** [自动化运维](https://jobs.51job.com/all/172190414.html)"), md);
    }

    @Test
    void bossChatDeepLinkTargetsDistinctConversationsAndFallsBackToChatListWhenBossIdMissing() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 24, 19, 30);

        PlatformCommSnapshotEntity convA = comm("boss", "甲云科技", "运维开发", "张女士",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://www.zhipin.com/job_detail/encJobA01~.html");
        convA.setExternalThreadKey("encJobA01~:encBossA8899~");
        convA.setExternalJobKey("encJobA01~");

        PlatformCommSnapshotEntity convB = comm("boss", "乙数智", "SRE工程师", "李先生",
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(3), "https://www.zhipin.com/job_detail/encJobB02~.html");
        convB.setExternalThreadKey("encJobB02~:encBossB7766~");
        convB.setExternalJobKey("encJobB02~");

        // 仅有岗位 ID、无招聘者 ID 时绝不可误拼 ?id=<encryptJobId>，且次级文案须降级为「聊天列表」
        PlatformCommSnapshotEntity noBossId = comm("boss", "丙网络", "平台工程师", "王HR",
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(4), "https://www.zhipin.com/job_detail/encJobOnly03.html");
        noBossId.setExternalThreadKey("encJobOnly03");
        noBossId.setExternalJobKey("encJobOnly03");

        // 纯 Boss 线程（无岗位 ID）主链接直达深链，不拼假 job_detail
        PlatformCommSnapshotEntity bossOnly = comm("boss", "丁科技", "", "周总",
                PlatformCommSyncService.CLAIM_PENDING, PlatformCommSyncService.COMM_REPLIED,
                1, now.minusDays(2), "https://www.zhipin.com/web/geek/chat");
        bossOnly.setExternalThreadKey("boss:encBossOnly55~");

        var commMapper = mock(PlatformCommSnapshotMapper.class);
        when(commMapper.selectList(any()))
                .thenReturn(List.of(convA, convB, bossOnly))
                .thenReturn(List.of(noBossId));
        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of()), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);

        String md = service.buildDailyDigest(now, NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build()).getMarkdown();

        assertTrue(md.contains("[运维开发](https://www.zhipin.com/job_detail/encJobA01~.html)（甲云科技）· 待回复已 2 天 · [聊天页](https://www.zhipin.com/web/geek/chat?id=encBossA8899~)"), md);
        assertTrue(md.contains("[SRE工程师](https://www.zhipin.com/job_detail/encJobB02~.html)（乙数智）· 待回复已 3 天 · [聊天页](https://www.zhipin.com/web/geek/chat?id=encBossB7766~)"), md);
        assertTrue(md.contains("[平台工程师](https://www.zhipin.com/job_detail/encJobOnly03.html)（丙网络）· 对方已沉默 4 天 · [聊天列表](https://www.zhipin.com/web/geek/chat)"), md);
        assertFalse(md.contains("?id=encJobOnly03"), md);
        assertTrue(md.contains("[与周总沟通](https://www.zhipin.com/web/geek/chat?id=encBossOnly55~)（丁科技）· 待回复已 2 天\n"), md);
    }

    @Test
    void dailyDigestZhilianReminderFallsBackWhenMatchedLocalJobIsManuallyClosed() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 25, 11, 30);
        String key = "CCL1530910270J40901860014";
        CanonicalJob closedLocal = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .id(106L)
                .jobKey(key)
                .companyName("星脉智动传媒科技")
                .jobName("运维工程师")
                .jobUrl("https://www.zhaopin.com/jobdetail/" + key + ".htm")
                .observationStatus(BossService.OBS_ACTIVE)
                .userArchived(BossService.ARCHIVE_MANUAL_CLOSED)
                .build();

        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(zhilianAdapter.listAllJobs()).thenReturn(List.of(closedLocal));
        when(zhilianAdapter.getBlackCompanies()).thenReturn(Set.of());
        when(zhilianAdapter.getBlackJobs()).thenReturn(Set.of());
        when(zhilianAdapter.getBlackJobContents()).thenReturn(Set.of());
        when(zhilianAdapter.getBlackRecruiters()).thenReturn(Set.of());

        PlatformCommSnapshotEntity snap = comm("zhilian", "星脉智动传媒科技", "运维工程师", null,
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(8), "https://www.zhaopin.com/jobdetail/" + key + ".htm");
        snap.setMatchedSourceRowId(106L);
        snap.setMatchedJobKey(key);
        snap.setExternalJobKey(key);
        snap.setRawSource("ZHILIAN_FEEDBACK");
        snap.setJobAvailabilityStatus(PlatformCommSyncService.AVAIL_UNKNOWN);

        var commMapper = mock(PlatformCommSnapshotMapper.class);
        when(commMapper.selectList(any()))
                .thenReturn(List.of())
                .thenReturn(List.of(snap));
        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of(zhilianAdapter)), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);

        String md = service.buildDailyDigest(now, NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build()).getMarkdown();

        assertFalse(md.contains(key), "关联本地岗已手动标停招时，简报绝不应继续拼 404 原岗链接：\n" + md);
        assertTrue(md.contains("运维工程师（星脉智动传媒科技）· 对方已沉默 8 天 · [查看求职进展](https://i.zhaopin.com/schedule)"), md);
    }

    @Test
    void dailyDigestZhilianDoesNotMisclassifyStaleFoldedOrDifferentCompanySameNumericSuffix() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 25, 12, 0);
        String closedKeyA = "CCL1000000001J90000000017";
        String activeKeyB = "CCL1000000002J90000000017"; // 不同公司但 11 位数字后缀相同的在招岗
        String staleFoldedKeyC = "CCL1000000003J90000000099"; // 仅久未见软收起，非停招

        CanonicalJob closedA = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .id(201L)
                .jobKey(closedKeyA)
                .companyName("甲公司")
                .jobName("旧运维")
                .jobUrl("https://www.zhaopin.com/jobdetail/" + closedKeyA + ".htm")
                .observationStatus(BossService.OBS_ACTIVE)
                .userArchived(BossService.ARCHIVE_MANUAL_CLOSED)
                .build();
        CanonicalJob staleC = CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .id(203L)
                .jobKey(staleFoldedKeyC)
                .companyName("丙公司")
                .jobName("软收起岗")
                .jobUrl("https://www.zhaopin.com/jobdetail/" + staleFoldedKeyC + ".htm")
                .observationStatus(BossService.OBS_STALE_ARCHIVED)
                .userArchived(BossService.ARCHIVE_STALE_FOLDED)
                .build();

        PlatformJobAdapter zhilianAdapter = mock(PlatformJobAdapter.class);
        when(zhilianAdapter.platform()).thenReturn(ScoringModels.PLATFORM_ZHILIAN);
        when(zhilianAdapter.listAllJobs()).thenReturn(List.of(closedA, staleC));
        when(zhilianAdapter.getBlackCompanies()).thenReturn(Set.of());
        when(zhilianAdapter.getBlackJobs()).thenReturn(Set.of());
        when(zhilianAdapter.getBlackJobContents()).thenReturn(Set.of());
        when(zhilianAdapter.getBlackRecruiters()).thenReturn(Set.of());

        PlatformCommSnapshotEntity snapB = comm("zhilian", "乙公司", "在招运维", null,
                PlatformCommSyncService.CLAIM_CLAIMED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(4), "https://www.zhaopin.com/jobdetail/" + activeKeyB + ".htm");
        snapB.setExternalJobKey(activeKeyB);
        snapB.setRawSource("ZHILIAN_FEEDBACK");
        snapB.setJobAvailabilityStatus(PlatformCommSyncService.AVAIL_UNKNOWN);

        PlatformCommSnapshotEntity snapC = comm("zhilian", "丙公司", "软收起岗", null,
                PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.COMM_APPLIED,
                0, now.minusDays(5), "https://www.zhaopin.com/jobdetail/" + staleFoldedKeyC + ".htm");
        snapC.setMatchedSourceRowId(203L);
        snapC.setMatchedJobKey(staleFoldedKeyC);
        snapC.setExternalJobKey(staleFoldedKeyC);
        snapC.setRawSource("ZHILIAN_FEEDBACK");
        snapC.setJobAvailabilityStatus(PlatformCommSyncService.AVAIL_UNKNOWN);

        var commMapper = mock(PlatformCommSnapshotMapper.class);
        when(commMapper.selectList(any()))
                .thenReturn(List.of())
                .thenReturn(List.of(snapB, snapC));
        var service = new NotificationRhythmService(mock(NotificationDispatchService.class),
                new PlatformJobAdapterRegistry(List.of(zhilianAdapter)), null, null, null);
        service.setCommSnapshotMapperForTesting(commMapper);

        String md = service.buildDailyDigest(now, NotificationPolicyDto.builder()
                .digestIncludeCommReminders(true)
                .digestIncludeTrackerStale(false)
                .build()).getMarkdown();

        assertTrue(md.contains("https://www.zhaopin.com/jobdetail/" + activeKeyB + ".htm"),
                "完整智联编号绝不可误用 11 位数字后缀撞上他司停招岗：\n" + md);
        assertTrue(md.contains("https://www.zhaopin.com/jobdetail/" + staleFoldedKeyC + ".htm"),
                "仅久未见软收起（ARCHIVE_STALE_FOLDED）的智联岗不应误判停招降级：\n" + md);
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
