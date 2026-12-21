package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.dto.M3DecisionModels.CommReplyDraftDto;
import com.zeqi.application.scoring.dto.M3DecisionModels.CommReplyGenerateRequest;
import com.zeqi.application.scoring.dto.M3DecisionModels.CommReplySaveRequest;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.CommReplyDraftEntity;
import com.zeqi.application.scoring.entity.PlatformCommSnapshotEntity;
import com.zeqi.application.scoring.mapper.CommReplyDraftMapper;
import com.zeqi.application.scoring.mapper.PlatformCommSnapshotMapper;
import com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedCommItem;
import com.zeqi.application.service.AiService;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

class CommReplyAdvisorAndFollowupTest {

    @Test
    void detectsReadOnlyCardTypesFromBossFriendListJsonWithoutClickingChats() {
        String json = """
                {
                  "code": 0,
                  "zpData": {
                    "result": [
                      {
                        "encryptJobId": "job1",
                        "encryptBossId": "boss1",
                        "uid": 1001,
                        "brandName": "云帆科技",
                        "jobName": "产品经理",
                        "name": "李女士",
                        "unreadMsgCount": 0,
                        "lastMessageInfo": {
                          "fromId": 1001,
                          "type": 4,
                          "showText": "对方请求交换微信，是否同意？",
                          "msgTime": 1733640000000
                        }
                      },
                      {
                        "encryptJobId": "job2",
                        "encryptBossId": "boss2",
                        "uid": 1002,
                        "brandName": "星辰数据",
                        "jobName": "数据分析师",
                        "name": "王先生",
                        "unreadMsgCount": 0,
                        "lastMessageInfo": {
                          "fromId": 1002,
                          "type": 4,
                          "showText": "对方想要一份您的简历",
                          "msgTime": 1733640100000
                        }
                      },
                      {
                        "encryptJobId": "job3",
                        "encryptBossId": "boss3",
                        "uid": 1003,
                        "brandName": "远景智造",
                        "jobName": "后端工程师",
                        "name": "周女士",
                        "unreadMsgCount": 1,
                        "lastMessageInfo": {
                          "fromId": 1003,
                          "type": 8,
                          "showText": "向您发起了面试邀请",
                          "msgTime": 1733640200000
                        }
                      }
                    ]
                  }
                }
                """;
        List<FetchedCommItem> items = PlaywrightPlatformCommFetcher.parseBossFriendListJson(json, Set.of());
        assertEquals(3, items.size());
        assertEquals(PlatformCommSyncService.CARD_EXCHANGE_CONTACT, items.get(0).cardType());
        assertTrue(items.get(0).lastMessageFromHr());
        assertEquals(0, items.get(0).unreadCount());

        assertEquals(PlatformCommSyncService.CARD_RESUME_REQUEST, items.get(1).cardType());
        assertEquals(PlatformCommSyncService.CARD_INTERVIEW_CARD, items.get(2).cardType());
    }

    @Test
    void followupStateMarksAwaitingYouWithoutUnreadCountAndPreventsDowngradeWhenLocked() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 12, 0);

        // 1. 手机端已读（unread=0）但最后一条来自 HR -> 仍精准标记 AWAITING_YOU
        FetchedCommItem hrZeroUnread = new FetchedCommItem(
                ScoringModels.PLATFORM_BOSS, "t1", "j1", "A司", "运营", "12-15K", "张HR", "HRBP",
                PlatformCommSyncService.COMM_REPLIED, "对方已回复", 0,
                "你好，方便看下你对这个岗位的想法吗？", true, now.minusHours(5), "今天",
                "https://www.zhipin.com/job_detail/j1.html", "BOSS_FRIEND_LIST", PlatformCommSyncService.CARD_NONE
        );
        var res1 = PlatformCommSyncService.resolveFollowupOnSync(null, hrZeroUnread, PlatformCommSyncService.COMM_REPLIED, now);
        assertEquals(PlatformCommSyncService.FOLLOWUP_AWAITING_YOU, res1.followupState());
        assertFalse(res1.manualLocked());

        // 2. 人工锁定 NEEDS_HUMAN 后，后台普通同步绝不降级
        PlatformCommSnapshotEntity lockedHuman = new PlatformCommSnapshotEntity();
        lockedHuman.setFollowupState(PlatformCommSyncService.FOLLOWUP_NEEDS_HUMAN);
        lockedHuman.setManualFollowupLocked(1);
        lockedHuman.setLastActivityAt(now.minusHours(5));
        lockedHuman.setLastMessagePreview("对方询问期望薪资");
        var resLocked = PlatformCommSyncService.resolveFollowupOnSync(lockedHuman, hrZeroUnread, PlatformCommSyncService.COMM_REPLIED, now);
        assertEquals(PlatformCommSyncService.FOLLOWUP_NEEDS_HUMAN, resLocked.followupState());
        assertTrue(resLocked.manualLocked());

        // 3. 人工锁定 DONE 后，同时间旧消息同步不解开；但若出现更新的 HR 新消息则自动解锁为 AWAITING_YOU
        PlatformCommSnapshotEntity lockedDone = new PlatformCommSnapshotEntity();
        lockedDone.setFollowupState(PlatformCommSyncService.FOLLOWUP_DONE);
        lockedDone.setManualFollowupLocked(1);
        lockedDone.setLastActivityAt(now.minusHours(5));
        lockedDone.setLastMessagePreview("好的谢谢");

        FetchedCommItem sameOldMsg = new FetchedCommItem(
                ScoringModels.PLATFORM_BOSS, "t1", "j1", "A司", "运营", "12-15K", "张HR", "HRBP",
                PlatformCommSyncService.COMM_REPLIED, "对方已回复", 0,
                "好的谢谢", true, now.minusHours(5), "今天",
                "https://www.zhipin.com/job_detail/j1.html", "BOSS_FRIEND_LIST", PlatformCommSyncService.CARD_NONE
        );
        var stillDone = PlatformCommSyncService.resolveFollowupOnSync(lockedDone, sameOldMsg, PlatformCommSyncService.COMM_REPLIED, now);
        assertEquals(PlatformCommSyncService.FOLLOWUP_DONE, stillDone.followupState());
        assertTrue(stillDone.manualLocked());

        FetchedCommItem newerHrMsg = new FetchedCommItem(
                ScoringModels.PLATFORM_BOSS, "t1", "j1", "A司", "运营", "12-15K", "张HR", "HRBP",
                PlatformCommSyncService.COMM_REPLIED, "对方已回复", 1,
                "业务负责人很认可，想再约一次复试", true, now.minusMinutes(10), "刚刚",
                "https://www.zhipin.com/job_detail/j1.html", "BOSS_FRIEND_LIST", PlatformCommSyncService.CARD_NONE
        );
        var reopened = PlatformCommSyncService.resolveFollowupOnSync(lockedDone, newerHrMsg, PlatformCommSyncService.COMM_REPLIED, now);
        assertEquals(PlatformCommSyncService.FOLLOWUP_AWAITING_YOU, reopened.followupState());
        assertFalse(reopened.manualLocked());
    }

    @Test
    void detectsAllFiveSensitiveRedCardCategories() {
        assertTrue(CommReplyAdvisorService.detectRiskTags("NONE", "请问您目前的期望薪资是多少K？")
                .contains(CommReplyAdvisorService.RISK_SALARY_QUOTE));
        assertTrue(CommReplyAdvisorService.detectRiskTags("NONE", "请问明天下午三点方便视频面试吗？")
                .contains(CommReplyAdvisorService.RISK_INTERVIEW_TIME));
        assertTrue(CommReplyAdvisorService.detectRiskTags("NONE", "这边已经走完审批，准备给您发 offer 谈一下定薪")
                .contains(CommReplyAdvisorService.RISK_OFFER_DECISION));
        assertTrue(CommReplyAdvisorService.detectRiskTags("EXCHANGE_CONTACT", "方便加个微信沟通吗")
                .contains(CommReplyAdvisorService.RISK_CONTACT_EXCHANGE));
        assertTrue(CommReplyAdvisorService.detectRiskTags("NONE", "想确认一下您是否接受 offer 并确认入职")
                .contains(CommReplyAdvisorService.RISK_ACCEPT_DECISION));
        assertTrue(CommReplyAdvisorService.detectRiskTags("NONE", "您好，请问目前还在看新的产品经理机会吗？").isEmpty());
    }

    @Test
    void sanitizesPiiBeforeLlmCallAndSupportsZeroKeyFallback() {
        PlatformCommSnapshotMapper snapMapper = mock(PlatformCommSnapshotMapper.class);
        CommReplyDraftMapper draftMapper = mock(CommReplyDraftMapper.class);
        JobTrackService tracks = mock(JobTrackService.class);
        ResumeResolutionService resumeService = mock(ResumeResolutionService.class);
        PlatformJobAdapterRegistry registry = mock(PlatformJobAdapterRegistry.class);
        PlatformJobAdapter adapter = mock(PlatformJobAdapter.class);

        PlatformCommSnapshotEntity snap = new PlatformCommSnapshotEntity();
        snap.setId(9L);
        snap.setPlatform(ScoringModels.PLATFORM_BOSS);
        snap.setExternalThreadKey("thread-9");
        snap.setCompanyName("明月科技");
        snap.setJobName("高级产品经理");
        snap.setMatchedSourceRowId(42L);
        snap.setMatchedJobKey("boss:key");
        snap.setHrName("林女士");
        snap.setCommStatus(PlatformCommSyncService.COMM_REPLIED);
        snap.setCardType(PlatformCommSyncService.CARD_EXCHANGE_CONTACT);
        snap.setLastMessagePreview("请问您期望薪资多少，方便留个电话吗？");

        when(snapMapper.selectById(9L)).thenReturn(snap);
        when(draftMapper.selectList(any())).thenReturn(List.of());
        when(draftMapper.insert(any(CommReplyDraftEntity.class))).thenReturn(1);
        when(registry.find("boss")).thenReturn(Optional.of(adapter));
        when(adapter.getJobById(42L)).thenReturn(CanonicalJob.builder()
                .id(42L).jobKey("boss:key").jobName("高级产品经理").trackIdsJson("[7, 8]").build());
        JobTrackEntity activeTrack = new JobTrackEntity();
        activeTrack.setId(7L);
        activeTrack.setEnabled(1);
        when(tracks.getTrackEntityById(7L)).thenReturn(activeTrack);
        when(resumeService.resolve(any())).thenReturn(new ResumeResolutionService.ResolvedResumeSnapshot(
                13L, "方向简历", ResumeResolutionService.SOURCE_TRACK_BOUND,
                "简历含经核对的方向经历", null, null, 7L, null, null, List.of()));
        when(tracks.getProfileForTrack(7L)).thenReturn(PreferenceProfileDto.builder()
                .targetRoles(List.of("产品经理"))
                .coreSkills(List.of("需求分析", "B端产品"))
                .resumeText("姓名：张伟，手机：13800138000，邮箱：zhangwei@example.com，微信号：wxid_secret99，5年B端产品经验。")
                .build());

        // 1. 0-Key 兜底（无 AI 配置）
        CommReplyAdvisorService zeroKeyService = new CommReplyAdvisorService(
                snapMapper, draftMapper, null, null, tracks, resumeService, registry);
        CommReplyDraftDto fallbackDraft = zeroKeyService.generateDraft(9L, CommReplyGenerateRequest.builder()
                .useAi(true)
                .contextPaste("HR：请问期望薪资范围是多少？")
                .build());

        assertNull(fallbackDraft.getModelUsed());
        assertTrue(fallbackDraft.isRisky());
        assertTrue(fallbackDraft.getRiskTags().contains(CommReplyAdvisorService.RISK_SALARY_QUOTE));
        assertTrue(fallbackDraft.getRiskTags().contains(CommReplyAdvisorService.RISK_CONTACT_EXCHANGE));
        assertNotNull(fallbackDraft.getDraftText());
        assertFalse(fallbackDraft.getDraftText().isBlank());

        // 2. 配置大模型时，验证外发 Prompt 已彻底脱敏个人隐私
        AtomicReference<String> capturedUserPrompt = new AtomicReference<>();
        zeroKeyService.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            capturedUserPrompt.set(user);
            return new AiService.AiChatResult(
                    "{\"draftText\":\"林女士您好！岗位方向很匹配，薪资方面希望结合职级和薪资结构进一步了解。\",\"strategyNotes\":\"请本人确认区间后再报价\"}",
                    "test-model", "/chat/completions", 100, 50, 150, 200L
            );
        });

        CommReplyDraftDto aiDraft = zeroKeyService.generateDraft(9L, CommReplyGenerateRequest.builder()
                .useAi(true)
                .contextPaste("我发了手机号 13912345678 和邮箱 hr_chat@example.com 以及微信test_chat88、wxid_example")
                .userGoal("沟".repeat(393) + "微信example_1234")
                .build());

        assertEquals("test-model", aiDraft.getModelUsed());
        assertTrue(aiDraft.isRisky());
        String sent = capturedUserPrompt.get();
        assertNotNull(sent);
        assertFalse(sent.contains("13800138000"), "简历手机号不得外发");
        assertFalse(sent.contains("13912345678"), "聊天粘贴手机号不得外发");
        assertFalse(sent.contains("zhangwei@example.com"), "简历邮箱不得外发");
        assertFalse(sent.contains("hr_chat@example.com"), "聊天粘贴邮箱不得外发");
        assertFalse(sent.contains("wxid_secret99"), "简历微信号不得外发");
        assertFalse(sent.contains("test_chat88"), "省略分隔符的账号必须脱敏");
        assertFalse(sent.contains("wxid_example"), "独立微信账号必须脱敏");
        assertFalse(sent.contains("微信examp"), "外发前先脱敏，避免截断留下账号前缀");
        assertTrue(sent.contains("简历含经核对的方向经历"));
        verify(resumeService).resolve(ResumeResolutionService.ResumeContext.forJobAndTrack("boss", 42L, 7L, null, "高级产品经理"));
    }

    @Test
    void preservesFreshFollowupAndLeavesUnknownLiepinSenderUnclassified() {
        LocalDateTime now = LocalDateTime.of(2026, 12, 8, 12, 0);
        FetchedCommItem oldest = new FetchedCommItem("liepin", "t", "j", "示例公司", "分析岗", null, null, null,
                PlatformCommSyncService.COMM_APPLIED, null, 0, "旧摘要", false, now.minusDays(4), null,
                null, "LIEPIN_IM_DOM");
        assertEquals(PlatformCommSyncService.FOLLOWUP_NONE,
                PlatformCommSyncService.resolveFollowupOnSync(null, oldest, oldest.commStatus(), now).followupState());

        PlatformCommSnapshotEntity fresh = new PlatformCommSnapshotEntity();
        fresh.setLastActivityAt(now.minusHours(1));
        fresh.setLastMessagePreview("新的 HR 回复");
        fresh.setLastMessageFromHr(1);
        fresh.setFollowupState(PlatformCommSyncService.FOLLOWUP_AWAITING_YOU);
        assertEquals(PlatformCommSyncService.FOLLOWUP_AWAITING_YOU,
                PlatformCommSyncService.resolveFollowupOnSync(fresh, oldest, oldest.commStatus(), now).followupState());
    }

    @Test
    void clearsDraftContextAndWarnsAboutSensitiveModelOutput() {
        PlatformCommSnapshotMapper snapshots = mock(PlatformCommSnapshotMapper.class);
        CommReplyDraftMapper drafts = mock(CommReplyDraftMapper.class);
        PlatformCommSnapshotEntity snapshot = new PlatformCommSnapshotEntity();
        snapshot.setId(9L);
        snapshot.setPlatform("boss");
        snapshot.setExternalThreadKey("t9");
        snapshot.setLastMessagePreview("请问还在看机会吗");
        when(snapshots.selectById(9L)).thenReturn(snapshot);
        CommReplyDraftEntity previous = new CommReplyDraftEntity();
        previous.setId(5L);
        previous.setContextPaste("需要从草稿清除的聊天");
        when(drafts.selectList(any())).thenReturn(List.of(previous));

        CommReplyAdvisorService service = new CommReplyAdvisorService(snapshots, drafts, null, null, null, null, null);
        service.setLlmCallerForTesting((system, user, json, timeout) -> new AiService.AiChatResult(
                "{\"draftText\":\"我的期望薪资是20K。\"}", "test-model", "/chat/completions", 1, 1, 2, 0L));
        var generated = service.generateDraft(9L, CommReplyGenerateRequest.builder().useAi(true).build());
        assertTrue(generated.isRisky());
        assertTrue(generated.getRiskTags().contains(CommReplyAdvisorService.RISK_SALARY_QUOTE));

        var saved = service.saveDraft(9L, CommReplySaveRequest.builder().draftText("谢谢，方便先了解职责吗？").build());
        assertNull(saved.getContextPaste());
        @SuppressWarnings("unchecked")
        var updates = org.mockito.ArgumentCaptor.forClass(UpdateWrapper.class);
        verify(drafts, times(2)).update(isNull(), updates.capture());
        UpdateWrapper<?> update = updates.getValue();
        String sql = update.getSqlSet();
        assertTrue(sql.contains("context_paste="));
        assertTrue(sql.contains("strategy_notes="));
        assertTrue(sql.contains("model_used="));
        assertTrue(update.getParamNameValuePairs().containsValue(null));
    }

    @Test
    void sanitizerRedactsAdjacentMessagingHandlesWithoutManglingCamelCaseProductNames() {
        String raw = "熟悉 WeChatMiniProgram、QQMusic、QQBrowser 和 WeChatPay 开发；联系微信zhangsan、QQ12345678、WeChat: alice_chen、wechat998877、wxid_demo01";
        String sanitized = ResumeSanitizer.sanitize(raw);

        assertTrue(sanitized.contains("WeChatMiniProgram"), sanitized);
        assertTrue(sanitized.contains("QQMusic"), sanitized);
        assertTrue(sanitized.contains("QQBrowser"), sanitized);
        assertTrue(sanitized.contains("WeChatPay"), sanitized);
        assertFalse(sanitized.contains("zhangsan"), sanitized);
        assertFalse(sanitized.contains("12345678"), sanitized);
        assertFalse(sanitized.contains("alice_chen"), sanitized);
        assertFalse(sanitized.contains("998877"), sanitized);
        assertFalse(sanitized.contains("wxid_demo01"), sanitized);
    }

    @Test
    void platformSyncStatesUseLiveActiveUnreadThreadsInsteadOfStaleSyncCache() {
        PlatformCommSnapshotMapper snapshotMapper = mock(PlatformCommSnapshotMapper.class);
        com.zeqi.application.scoring.mapper.PlatformCommSyncStateMapper stateMapper =
                mock(com.zeqi.application.scoring.mapper.PlatformCommSyncStateMapper.class);

        // 模拟脏缓存：猎聘 sync_state 残留 unreadTotal=2（但实际无活跃快照），智联 sync_state 为 0（但实际有 2 个未读会话）
        var staleLiepin = new com.zeqi.application.scoring.entity.PlatformCommSyncStateEntity();
        staleLiepin.setPlatform("liepin");
        staleLiepin.setFetchedCount(0);
        staleLiepin.setUnreadTotal(2);
        var staleZhilian = new com.zeqi.application.scoring.entity.PlatformCommSyncStateEntity();
        staleZhilian.setPlatform("zhilian");
        staleZhilian.setFetchedCount(6);
        staleZhilian.setUnreadTotal(0);
        when(stateMapper.selectList(isNull())).thenReturn(List.of(staleLiepin, staleZhilian));

        LocalDateTime now = LocalDateTime.now();
        PlatformCommSnapshotEntity zl1 = new PlatformCommSnapshotEntity();
        zl1.setId(1L);
        zl1.setPlatform("zhilian");
        zl1.setExternalThreadKey("zl-1");
        zl1.setClaimStatus(PlatformCommSyncService.CLAIM_PENDING);
        zl1.setCommStatus(PlatformCommSyncService.COMM_REPLIED);
        zl1.setUnreadCount(3);
        zl1.setLastMessageFromHr(1);
        zl1.setLastActivityAt(now.minusHours(2));
        PlatformCommSnapshotEntity zl2 = new PlatformCommSnapshotEntity();
        zl2.setId(2L);
        zl2.setPlatform("zhilian");
        zl2.setExternalThreadKey("zl-2");
        zl2.setClaimStatus(PlatformCommSyncService.CLAIM_PENDING);
        zl2.setCommStatus(PlatformCommSyncService.COMM_REPLIED);
        zl2.setUnreadCount(2);
        zl2.setLastMessageFromHr(1);
        zl2.setLastActivityAt(now.minusHours(3));
        when(snapshotMapper.selectList(any())).thenReturn(List.of(zl1, zl2));

        PlatformCommSyncService syncService = new PlatformCommSyncService(snapshotMapper, stateMapper, null, null);
        var states = syncService.loadSyncStates();
        var badge = syncService.getBadgeSummary();

        var liepinState = states.stream().filter(s -> "liepin".equals(s.getPlatform())).findFirst().orElseThrow();
        var zhilianState = states.stream().filter(s -> "zhilian".equals(s.getPlatform())).findFirst().orElseThrow();
        assertEquals(0, liepinState.getUnreadThreadCount(), "0 条快照的猎聘绝不能再显示残留未读 2");
        assertEquals(2, zhilianState.getUnreadThreadCount(), "智联卡片应实时反映 2 个未读会话");
        assertEquals(2, badge.getUnreadThreadCount());
        assertEquals(2, badge.getBadgeNumber());
    }

    @Test
    void replyAdvisorIgnoresLegacyOutgoingGreetingResumeCardInRiskAndPrompt() {
        PlatformCommSnapshotMapper snapMapper = mock(PlatformCommSnapshotMapper.class);
        CommReplyDraftMapper draftMapper = mock(CommReplyDraftMapper.class);

        PlatformCommSnapshotEntity snap = new PlatformCommSnapshotEntity();
        snap.setId(77L);
        snap.setPlatform(ScoringModels.PLATFORM_BOSS);
        snap.setExternalThreadKey("thread-out-77");
        snap.setCompanyName("示例测试公司");
        snap.setJobName("测试工程师");
        snap.setHrName("沈女士");
        snap.setCommStatus(PlatformCommSyncService.COMM_APPLIED);
        snap.setLastMessageFromHr(0); // 求职者自己发出的打招呼语
        snap.setCardType(PlatformCommSyncService.CARD_RESUME_REQUEST); // 模拟历史库中残留的误标
        snap.setLastMessagePreview("你好，方便的话我发份简历给你看看？");

        when(snapMapper.selectById(77L)).thenReturn(snap);
        when(draftMapper.selectList(any())).thenReturn(List.of());
        when(draftMapper.insert(any(CommReplyDraftEntity.class))).thenReturn(1);

        CommReplyAdvisorService service = new CommReplyAdvisorService(
                snapMapper, draftMapper, null, null, null, null, null);
        // 1. 0-Key 模式下不得误触发敏感话题红牌
        CommReplyDraftDto zeroKey = service.generateDraft(77L, CommReplyGenerateRequest.builder().useAi(false).build());
        assertFalse(zeroKey.isRisky(), "求职者自发招呼语历史误标不得触发敏感话题红牌");
        assertTrue(zeroKey.getRiskTags().isEmpty());

        // 2. AI 模式下外发 Prompt 不得注入虚假的「索要简历」系统卡片事件
        AtomicReference<String> capturedPrompt = new AtomicReference<>();
        service.setLlmCallerForTesting((sys, user, expectJson, timeout) -> {
            capturedPrompt.set(user);
            return new AiService.AiChatResult(
                    "{\"draftText\":\"沈女士您好，方便同步下岗位最新进展吗？\",\"strategyNotes\":\"礼貌跟进即可\"}",
                    "test-model", "/chat/completions", 50, 20, 70, 100L
            );
        });
        CommReplyDraftDto aiDraft = service.generateDraft(77L, CommReplyGenerateRequest.builder().useAi(true).build());
        assertFalse(aiDraft.isRisky());
        assertNotNull(capturedPrompt.get());
        assertFalse(capturedPrompt.get().contains("识别到的系统卡片事件"), "已清洗的虚假卡片绝不得注入 AI Prompt");
        assertFalse(capturedPrompt.get().contains("索要简历"), "已清洗的索要简历标签不得进入 AI Prompt");
    }

}
