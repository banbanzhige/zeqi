package com.zeqi.worker.liepin;

import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.service.LiepinService;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 猎聘三态「聊一聊」回执、卡片身份核验、安全尝试上限、推荐位隔离与滚动停止竞态离线回归测试。
 */
class LiepinChatReceiptTest {
    @Test
    void onlyMatchingClosedDetailIsSkippedWithoutAnAttempt() {
        var page = mock(Page.class);
        var svc = mock(LiepinService.class);
        var worker = new Liepin();
        worker.setPage(page);
        worker.setConfig(new LiepinConfig());
        worker.setLiepinService(svc);
        var job = new LiepinEntity();
        job.setJobId(75743832L);
        job.setJobLink("https://www.liepin.com/job/1975743832.shtml");
        var empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.evaluate(anyString())).thenReturn("该职位已暂停招聘");
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            when(page.url()).thenReturn("https://www.liepin.com/job/1900000000.shtml");
            assertFalse(worker.deliverSingleJob(job).skipped());
            verify(svc, never()).markLiepinJobClosedWithoutTouchingUpdatedAt(anyLong());
            when(page.url()).thenReturn(job.getJobLink());
            var result = worker.deliverSingleJob(job);
            assertTrue(result.skipped());
            assertFalse(result.success());
            verify(svc).markLiepinJobClosedWithoutTouchingUpdatedAt(75743832L);
        }
    }

    private static Locator emptyLocator() {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(0);
        when(loc.isVisible()).thenReturn(false);
        return loc;
    }

    private static Locator visibleLocator(String text, String cssClass) {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.nth(0)).thenReturn(loc);
        when(loc.count()).thenReturn(1);
        when(loc.isVisible()).thenReturn(true);
        when(loc.isEnabled()).thenReturn(true);
        when(loc.textContent()).thenReturn(text);
        when(loc.getAttribute("class")).thenReturn(cssClass);
        return loc;
    }

    @Test
    void firstEmptySearchPageContinuesButSecondEmptyPageStops() {
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator pager = visibleLocator("", "");
        Locator next = visibleLocator("下一页", "ant-pagination-next");
        when(page.url()).thenReturn("https://www.liepin.com/zhaopin/");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator(Locators.PAGINATION_BOX)).thenReturn(pager);
        when(pager.locator("li")).thenReturn(empty);
        when(pager.locator(Locators.NEXT_PAGE)).thenReturn(next);
        when(next.locator("button.ant-pagination-item-link")).thenReturn(empty);
        Liepin worker = new Liepin();
        worker.setPage(page);
        worker.setConfig(new LiepinConfig());
        worker.setLiepinService(mock(LiepinService.class));

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ReflectionTestUtils.invokeMethod(worker, "collectByKeyword", "Java", Liepin.ExecutionMode.MONITOR_SCAN, false);
        }
        verify(next).click();
        verify(page, times(2)).waitForSelector(eq(Locators.JOB_CARDS), any(Page.WaitForSelectorOptions.class));
    }

    @Test
    void detailDescriptionFallsThroughFromHeadingToBody() {
        LiepinService svc = mock(LiepinService.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        String description = "负责电商短视频制作、发布与后续数据分析";
        Locator heading = visibleLocator("职位描述", "");
        Locator body = visibleLocator(description, "");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("dd[data-selector='job-intro-content']")).thenReturn(heading);
        when(page.locator(".job-description")).thenReturn(body);
        Liepin worker = new Liepin();
        worker.setLiepinService(svc);

        assertTrue(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(worker, "enrichDetailFromCurrentPage", page, 42L)));
        verify(svc).updateDetailFields(42L, description, null, null, null);
    }

    @Test
    void unrelatedFavoriteToastReturnsUnconfirmedInsteadOfDelivered() {
        LiepinService svc = mock(LiepinService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.liepin.com/job/1968001.shtml");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        Locator favToast = visibleLocator("收藏成功", "ant-message");
        when(page.locator(argThat(s -> s != null && s.contains(".ant-message") && !s.contains("沟通成功"))))
                .thenReturn(favToast);
        Locator chatBtn = visibleLocator("聊一聊", "ant-btn ant-btn-primary");

        Liepin worker = new Liepin();
        worker.setLiepinService(svc);
        worker.setPage(page);
        worker.setConfig(new LiepinConfig());

        Liepin.ChatOutcome outcome = worker.evaluateChatOutcome(page, chatBtn);
        assertEquals(Liepin.ChatState.UNCONFIRMED, outcome.state(),
                "无关「收藏成功」绝不能被误判为沟通成功");
    }

    @Test
    void chatHeaderOrContinueChatButtonConfirmsSuccess() {
        LiepinService svc = mock(LiepinService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.liepin.com/job/1968002.shtml");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 场景 A：按钮自身切换为「继续聊」（模拟原 text Locator 失效 count=0，但点击前绑定的稳定 ElementHandle 读到「继续聊」）
        Locator staleBtnLocator = emptyLocator();
        ElementHandle mutatedHandle = mock(ElementHandle.class);
        when(mutatedHandle.textContent()).thenReturn("继续聊");

        Liepin worker = new Liepin();
        worker.setLiepinService(svc);
        worker.setPage(page);
        worker.setConfig(new LiepinConfig());

        assertEquals(
                Liepin.ChatState.CONFIRMED_SUCCESS,
                worker.evaluateChatOutcome(page, staleBtnLocator, mutatedHandle, null, false).state(),
                "按钮文案从「聊一聊」切换为「继续聊」后，应通过稳定 DOM 句柄准确判为 CONFIRMED_SUCCESS"
        );

        // 场景 B：本次新弹出 IM 聊天窗口头部（chatOverlayPreExisting = false）
        Locator chatHeader = visibleLocator("与 HR 沟通中", "__im_basic__header-wrap");
        when(page.locator(argThat(s -> s != null && s.contains(".__im_basic__header-wrap"))))
                .thenReturn(chatHeader);
        Locator chatBtn = visibleLocator("聊一聊", "ant-btn");
        assertEquals(
                Liepin.ChatState.CONFIRMED_SUCCESS,
                worker.evaluateChatOutcome(page, chatBtn, null, null, false).state()
        );
    }

    @Test
    void preExistingChatOverlayDoesNotMaskExplicitFailureOrFakeSuccess() {
        LiepinService svc = mock(LiepinService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.liepin.com/job/1968008.shtml");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 页面上原本就开着旧的 IM 聊天窗
        Locator oldChatHeader = visibleLocator("历史聊天窗口", "__im_basic__header-wrap");
        when(page.locator(argThat(s -> s != null && s.contains(".__im_basic__header-wrap"))))
                .thenReturn(oldChatHeader);
        Locator chatBtn = visibleLocator("聊一聊", "ant-btn");

        Liepin worker = new Liepin();
        worker.setLiepinService(svc);
        worker.setPage(page);
        worker.setConfig(new LiepinConfig());

        // 1. 仅存在预存旧聊天窗、按钮未变且无成功 toast -> 必须判 UNCONFIRMED
        assertEquals(
                Liepin.ChatState.UNCONFIRMED,
                worker.evaluateChatOutcome(page, chatBtn, null, null, true).state(),
                "点击前已存在的旧聊天窗不得被当成本次沟通成功"
        );

        // 2. 同时弹出明确失败弹窗 -> 即使旧聊天窗存在，也必须判 EXPLICIT_FAILURE
        Locator modalErr = visibleLocator("简历不完整，请先完善简历", "ant-modal-content");
        when(page.locator(argThat(s -> s != null && s.contains(".ant-modal-content"))))
                .thenReturn(modalErr);
        assertEquals(
                Liepin.ChatState.EXPLICIT_FAILURE,
                worker.evaluateChatOutcome(page, chatBtn, null, null, true).state(),
                "明确失败弹窗绝不能被已有聊天窗掩盖"
        );
    }

    @Test
    void scopedModalResumeOrLimitErrorReturnsExplicitFailure() {
        LiepinService svc = mock(LiepinService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.liepin.com/job/1968003.shtml");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        Locator modalErr = visibleLocator("今日沟通次数已用完，明日再试", "ant-modal-content");
        when(page.locator(argThat(s -> s != null && s.contains(".ant-modal-content"))))
                .thenReturn(modalErr);
        Locator chatBtn = visibleLocator("聊一聊", "ant-btn");

        Liepin worker = new Liepin();
        worker.setLiepinService(svc);
        worker.setPage(page);
        worker.setConfig(new LiepinConfig());

        Liepin.ChatOutcome outcome = worker.evaluateChatOutcome(page, chatBtn);
        assertEquals(Liepin.ChatState.EXPLICIT_FAILURE, outcome.state());
        assertTrue(outcome.message().contains("上限"));
    }

    @Test
    void recommendedJobContinueChatDoesNotTriggerFalsePreDeliveryOnDetailPage() {
        LiepinService svc = mock(LiepinService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.liepin.com/job/1968009.shtml");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 主岗位操作区存在「聊一聊」，不存在「继续聊」；页面其他推荐区存在「继续聊」
        Locator primaryScope = mock(Locator.class);
        when(primaryScope.first()).thenReturn(primaryScope);
        when(primaryScope.count()).thenReturn(1);
        when(primaryScope.locator(anyString())).thenReturn(empty);

        Locator primaryChatBtn = visibleLocator("聊一聊", "ant-btn ant-btn-primary");
        ElementHandle original = mock(ElementHandle.class);
        when(primaryChatBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(original);
        when(primaryChatBtn.evaluate(anyString(), eq(original))).thenReturn(true);
        when(primaryScope.locator(Liepin.CHAT_ACTIONS)).thenReturn(primaryChatBtn);
        when(page.locator("section.job-apply-container")).thenReturn(primaryScope);

        // 模拟全页推荐岗位区存在「继续聊」（若未限定作用域会被误判为已投递）
        Locator recContinueBtn = visibleLocator("继续聊", "ant-btn");
        when(page.locator(argThat(s -> s != null && s.contains("button:has-text('继续聊')"))))
                .thenReturn(recContinueBtn);

        Liepin worker = new Liepin();
        worker.setLiepinService(svc);
        worker.setPage(page);
        worker.setConfig(new LiepinConfig());

        LiepinEntity job = new LiepinEntity();
        job.setJobId(1968009L);
        job.setJobTitle("后端架构师");
        job.setCompName("测试科技");
        job.setJobLink("https://www.liepin.com/job/1968009.shtml");
        job.setDelivered(0);
        job.setDeliveryStatus("未投递");

        Liepin.SingleDeliverResult res = worker.deliverSingleJob(job);
        // 应点击主操作区的「聊一聊」（而不是直接误判已沟通并跳过点击），且点击后无回执返回「待核对」
        verify(original).click(any(ElementHandle.ClickOptions.class));
        verify(original).dispose();
        verify(svc, times(1)).recordDeliverAttempt();
        verify(svc, never()).markDelivered(anyLong());
        verify(svc, never()).syncAlreadyDelivered(anyLong());
        assertFalse(res.success());
        assertEquals("待核对", res.deliveryStatus());
    }

    @Test
    void verifyKeywordInQueryStringDoesNotTriggerSecurityFalsePositive() {
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://www.liepin.com/zhaopin/?city=020&currentPage=0&key=verify");

        Liepin worker = new Liepin();
        worker.setPage(page);
        assertFalse(worker.isSecurityOrLoginPage(page), "搜索关键词 verify 位于 query 中，绝不能误报风控");

        when(page.url()).thenReturn("https://sec.liepin.com/verify/captcha?from=search");
        assertTrue(worker.isSecurityOrLoginPage(page), "真实风控域/路径仍应准确拦截");
    }

    @Test
    void resolveVerifiedCardMatchesByJobIdAcrossReorderedDomAndSkipsMissingId() {
        Page page = mock(Page.class);
        Locator cards = mock(Locator.class);
        Locator cardMissingId = mock(Locator.class);
        Locator card203 = mock(Locator.class);
        Locator card202 = mock(Locator.class);
        Locator empty = emptyLocator();

        when(cardMissingId.locator(anyString())).thenReturn(empty);
        when(cardMissingId.getAttribute(anyString())).thenReturn(null);

        when(card203.locator(anyString())).thenReturn(empty);
        when(card203.getAttribute("data-tlg-ext")).thenReturn(null);
        when(card203.getAttribute("data-tlg-scm")).thenReturn("jobId=203");

        when(card202.locator(anyString())).thenReturn(empty);
        when(card202.getAttribute("data-tlg-ext")).thenReturn(null);
        when(card202.getAttribute("data-tlg-scm")).thenReturn("jobId=202");

        when(cards.count()).thenReturn(3);
        when(cards.nth(0)).thenReturn(cardMissingId);
        when(cards.nth(1)).thenReturn(card203);
        when(cards.nth(2)).thenReturn(card202);
        when(page.locator(Locators.JOB_CARDS)).thenReturn(cards);

        Liepin worker = new Liepin();
        worker.setPage(page);

        // 原下标 0 是缺 ID 卡片，重排后 202 位于下标 2 -> 必须定位到 card202，而不是盲点下标 0
        assertSame(card202, worker.resolveVerifiedCardForJob(0, 202L));
        // 若目标 jobId 在页面上不存在，必须返回 null 拒绝盲点
        assertNull(worker.resolveVerifiedCardForJob(0, 999L));
    }

    @Test
    void stopFlagRaisedDuringScrollPreventsChatClick() {
        LiepinService svc = mock(LiepinService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://www.liepin.com/job/1968004.shtml");

        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        AtomicBoolean stop = new AtomicBoolean(false);
        Locator chatBtn = visibleLocator("聊一聊", "ant-btn ant-btn-primary");
        doAnswer(inv -> {
            stop.set(true);
            return null;
        }).when(chatBtn).scrollIntoViewIfNeeded();
        when(page.locator(Liepin.CHAT_ACTIONS)).thenReturn(chatBtn);

        Liepin worker = new Liepin();
        worker.setLiepinService(svc);
        worker.setPage(page);
        worker.setConfig(new LiepinConfig());
        worker.setShouldStopCallback(stop::get);

        LiepinEntity job = new LiepinEntity();
        job.setJobId(1968004L);
        job.setJobTitle("Java 架构师");
        job.setCompName("测试科技");
        job.setJobLink("https://www.liepin.com/job/1968004.shtml");
        job.setDelivered(0);
        job.setDeliveryStatus("未投递");

        Liepin.SingleDeliverResult res = worker.deliverSingleJob(job);
        assertFalse(res.success());
        verify(chatBtn, times(1)).scrollIntoViewIfNeeded();
        verify(chatBtn, never()).click(any());
        verify(chatBtn, never()).click();
        verify(svc, never()).markDelivered(anyLong());
        verify(svc, never()).recordDeliverAttempt();
    }

    @Test
    void pausedJobTextAndSafeLiepinBlockAreDetected() {
        assertTrue(Liepin.isClosedOrPausedJobText("该职位已暂停招聘，看看其他热门岗位"));
        assertTrue(Liepin.isClosedOrPausedJobText("提示：职位已下线"));
        assertTrue(Liepin.isClosedOrPausedJobText("抱歉，该职位不存在"));
        assertTrue(Liepin.isClosedOrPausedJobText("该岗位已停止招聘"));
        assertTrue(Liepin.isClosedOrPausedJobText("职位已下线啦！"));
        assertFalse(Liepin.isClosedOrPausedJobText("负责处理职位已下线的投诉"));
        assertFalse(Liepin.isClosedOrPausedJobText("职位介绍：负责后端系统架构设计与核心服务研发"));

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://safe.liepin.com/v/intercept/verifysms");
        Liepin worker = new Liepin();
        worker.setPage(page);
        assertTrue(worker.isSecurityOrLoginPage(page), "safe.liepin.com 应被识别为风控拦截");

        when(page.url()).thenReturn("https://www.liepin.com/job/1968004.shtml");
        when(page.evaluate(anyString())).thenReturn("访问频率过高，请稍后再试");
        assertTrue(worker.isSecurityOrLoginPage(page), "软限流正文提示应被识别为风控拦截");
    }

    @Test
    void detailIdentityCheckPreventsClosingWrongRedirectedJobAndReturnsClosedIdsForSamePageSkip() {
        assertTrue(Liepin.isDetailPageMatchingJob("https://www.liepin.com/job/1975743831.shtml", 75743831L));
        assertTrue(Liepin.isDetailPageMatchingJob("https://www.liepin.com/job/1975743831.shtml", 1975743831L));
        assertFalse(Liepin.isDetailPageMatchingJob("https://www.liepin.com/job/1999999999.shtml", 75743831L));
        assertFalse(Liepin.isDetailPageMatchingJob("https://evil.example.com/job/1975743831.shtml", 75743831L));

        LiepinService svc = mock(LiepinService.class);
        when(svc.reserveDetailAttempt(anyInt())).thenReturn(true);
        // 即使停招写库遇 SQLite 锁抛异常，本轮已确认停招的岗位也必须留在 closedIds 中供列表循环跳过
        when(svc.markLiepinJobClosedWithoutTouchingUpdatedAt(75743832L))
                .thenThrow(new RuntimeException("SQLITE_BUSY"));

        Page mainPage = mock(Page.class);
        com.microsoft.playwright.BrowserContext ctx = mock(com.microsoft.playwright.BrowserContext.class);
        when(mainPage.context()).thenReturn(ctx);

        Page redirectedClosedPage = mock(Page.class);
        Locator empty = emptyLocator();
        when(redirectedClosedPage.locator(anyString())).thenReturn(empty);
        when(redirectedClosedPage.url()).thenReturn("https://www.liepin.com/job/1999999999.shtml");
        when(redirectedClosedPage.evaluate(anyString())).thenReturn("该职位已暂停招聘");

        Page matchingClosedPage = mock(Page.class);
        when(matchingClosedPage.locator(anyString())).thenReturn(empty);
        when(matchingClosedPage.url()).thenReturn("https://www.liepin.com/job/1975743832.shtml");
        when(matchingClosedPage.evaluate(anyString())).thenReturn("该职位已暂停招聘");

        when(ctx.newPage()).thenReturn(redirectedClosedPage, matchingClosedPage);

        Liepin worker = new Liepin();
        worker.setLiepinService(svc);
        worker.setPage(mainPage);
        worker.setConfig(new LiepinConfig());

        LiepinEntity redirectedJob = new LiepinEntity();
        redirectedJob.setJobId(75743831L);
        redirectedJob.setJobLink("https://www.liepin.com/job/1975743831.shtml");

        LiepinEntity closedJob = new LiepinEntity();
        closedJob.setJobId(75743832L);
        closedJob.setJobLink("https://www.liepin.com/job/1975743832.shtml");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            @SuppressWarnings("unchecked")
            java.util.Set<Long> closedIds = (java.util.Set<Long>) ReflectionTestUtils.invokeMethod(
                    worker, "fetchDetailsWithinBudget", java.util.List.of(redirectedJob, closedJob));
            assertNotNull(closedIds);
            assertFalse(closedIds.contains(75743831L), "落地页跳到其他岗位时绝不能把原岗位标为停招");
            assertTrue(closedIds.contains(75743832L), "本轮确认停招的岗位 ID 必须返回给当页自动沟通循环跳过");
        }
        verify(svc, never()).markLiepinJobClosedWithoutTouchingUpdatedAt(75743831L);
        verify(svc, times(1)).markLiepinJobClosedWithoutTouchingUpdatedAt(75743832L);
    }

    @Test
    void autoChatStopsRemainingCardsAndKeywordsOnUnconfirmedOrPostClickExceptionOrCardDrift() {
        // 场景 1：首张卡片点击「聊一聊」后无回执（UNCONFIRMED）-> 立即置 stoppedByUser 并中止第二张卡与第二个关键词
        LiepinService svc1 = mock(LiepinService.class);
        when(svc1.reserveDeliverAttempt(anyLong())).thenReturn(true);
        LiepinEntity job1 = new LiepinEntity();
        job1.setJobId(910001L);
        job1.setJobTitle("后端架构师");
        job1.setCompName("测试科技");
        job1.setJobDescription("已有描述");
        job1.setDelivered(0);
        job1.setDeliveryStatus("未投递");
        LiepinEntity job2 = new LiepinEntity();
        job2.setJobId(910002L);
        job2.setJobTitle("高级开发");
        job2.setCompName("测试科技B");
        job2.setJobDescription("已有描述");
        job2.setDelivered(0);
        job2.setDeliveryStatus("未投递");
        when(svc1.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new LiepinService.UpsertObservationResult(job1, true, false))
                .thenReturn(new LiepinService.UpsertObservationResult(job2, true, false));

        Page page1 = mock(Page.class);
        Locator empty = emptyLocator();
        when(page1.locator(anyString())).thenReturn(empty);
        when(page1.url()).thenReturn("https://www.liepin.com/zhaopin/?key=Java");

        Locator c1 = visibleLocator("后端架构师", "job-card-pc-container");
        when(c1.locator(anyString())).thenReturn(empty);
        when(c1.getAttribute("data-tlg-scm")).thenReturn("jobId=910001");
        ElementHandle h1 = mock(ElementHandle.class);
        when(c1.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(h1);
        Locator chatBtn1 = visibleLocator("聊一聊", "ant-btn");
        ElementHandle btnHandle1 = mock(ElementHandle.class);
        when(btnHandle1.textContent()).thenReturn("聊一聊");
        when(chatBtn1.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(btnHandle1);
        when(c1.locator(contains("聊一聊"))).thenReturn(chatBtn1);

        Locator c2 = visibleLocator("高级开发", "job-card-pc-container");
        when(c2.locator(anyString())).thenReturn(empty);
        when(c2.getAttribute("data-tlg-scm")).thenReturn("jobId=910002");
        ElementHandle h2 = mock(ElementHandle.class);
        when(c2.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(h2);
        Locator chatBtn2 = visibleLocator("聊一聊", "ant-btn");
        ElementHandle btnHandle2 = mock(ElementHandle.class);
        when(chatBtn2.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(btnHandle2);
        when(c2.locator(contains("聊一聊"))).thenReturn(chatBtn2);

        Locator cards1 = mock(Locator.class);
        when(cards1.count()).thenReturn(2);
        when(cards1.nth(0)).thenReturn(c1);
        when(cards1.nth(1)).thenReturn(c2);
        when(page1.locator(Locators.JOB_CARDS)).thenReturn(cards1);
        when(page1.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-chat-card='")))).thenReturn(c1);

        LiepinConfig cfg1 = new LiepinConfig();
        cfg1.setAutoDeliver(true);
        cfg1.setKeywords(java.util.List.of("Java", "Go"));
        cfg1.setFullMaxScan(2);
        Liepin worker1 = new Liepin();
        worker1.setLiepinService(svc1);
        worker1.setPage(page1);
        worker1.setConfig(cfg1);
        worker1.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Liepin.RunSummary summary1 = worker1.execute(Liepin.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary1.stoppedByUser(), "猎聘批量沟通出现 UNCONFIRMED 后必须立即停止本轮及后续关键词");
        }
        verify(page1, times(1)).navigate(anyString(), any());
        verify(btnHandle1, times(1)).click(any(ElementHandle.ClickOptions.class));
        verify(btnHandle2, never()).click(any());
        verify(svc1, never()).markDelivered(anyLong());

        // 场景 2：点击后抛出异常 -> 同样必须立即停止，不得继续发下一张卡或下一关键词
        LiepinService svc2 = mock(LiepinService.class);
        when(svc2.reserveDeliverAttempt(anyLong())).thenReturn(true);
        when(svc2.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new LiepinService.UpsertObservationResult(job1, true, false));
        Page page2 = mock(Page.class);
        when(page2.locator(anyString())).thenReturn(empty);
        when(page2.url()).thenReturn("https://www.liepin.com/zhaopin/?key=Java");
        Locator cErr = visibleLocator("后端架构师", "job-card-pc-container");
        when(cErr.locator(anyString())).thenReturn(empty);
        when(cErr.getAttribute("data-tlg-scm")).thenReturn("jobId=910001");
        ElementHandle hErr = mock(ElementHandle.class);
        when(cErr.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(hErr);
        Locator chatBtnErr = visibleLocator("聊一聊", "ant-btn");
        ElementHandle btnHandleErr = mock(ElementHandle.class);
        when(btnHandleErr.textContent()).thenReturn("聊一聊");
        doThrow(new RuntimeException("click detached after dispatch"))
                .when(btnHandleErr).click(any(ElementHandle.ClickOptions.class));
        when(chatBtnErr.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(btnHandleErr);
        when(cErr.locator(contains("聊一聊"))).thenReturn(chatBtnErr);
        when(page2.locator(Locators.JOB_CARDS)).thenReturn(cErr);
        when(page2.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-chat-card='")))).thenReturn(cErr);

        Liepin worker2 = new Liepin();
        worker2.setLiepinService(svc2);
        worker2.setPage(page2);
        worker2.setConfig(cfg1);
        worker2.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Liepin.RunSummary summary2 = worker2.execute(Liepin.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary2.stoppedByUser(), "猎聘批量沟通点击后抛出异常必须立即停止后续沟通");
        }
        verify(page2, times(1)).navigate(anyString(), any());
        verify(svc2, never()).markDelivered(anyLong());

        // 场景 3：点击后目标卡片身份漂移为另一岗位 -> 即使页面有聊天窗也绝不标已投，且立即停止本轮
        LiepinService svc3 = mock(LiepinService.class);
        when(svc3.reserveDeliverAttempt(anyLong())).thenReturn(true);
        when(svc3.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new LiepinService.UpsertObservationResult(job1, true, false));
        Page page3 = mock(Page.class);
        when(page3.locator(anyString())).thenReturn(empty);
        when(page3.url()).thenReturn("https://www.liepin.com/zhaopin/?key=Java");
        AtomicBoolean drifted = new AtomicBoolean(false);
        Locator cDrift = visibleLocator("后端架构师", "job-card-pc-container");
        when(cDrift.locator(anyString())).thenReturn(empty);
        when(cDrift.getAttribute("data-tlg-scm")).thenAnswer(inv -> drifted.get() ? "jobId=999999" : "jobId=910001");
        ElementHandle hDrift = mock(ElementHandle.class);
        when(cDrift.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(hDrift);
        Locator chatBtnDrift = visibleLocator("聊一聊", "ant-btn");
        ElementHandle btnHandleDrift = mock(ElementHandle.class);
        when(btnHandleDrift.textContent()).thenReturn("聊一聊");
        doAnswer(inv -> {
            drifted.set(true);
            return null;
        }).when(btnHandleDrift).click(any(ElementHandle.ClickOptions.class));
        when(chatBtnDrift.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(btnHandleDrift);
        when(cDrift.locator(contains("聊一聊"))).thenReturn(chatBtnDrift);
        when(page3.locator(Locators.JOB_CARDS)).thenReturn(cDrift);
        when(page3.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-chat-card='")))).thenReturn(cDrift);

        Liepin worker3 = new Liepin();
        worker3.setLiepinService(svc3);
        worker3.setPage(page3);
        worker3.setConfig(cfg1);
        worker3.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Liepin.RunSummary summary3 = worker3.execute(Liepin.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary3.stoppedByUser(), "猎聘批量沟通点击后卡片身份变化必须立即停止本轮");
        }
        verify(page3, times(1)).navigate(anyString(), any());
        verify(svc3, never()).markDelivered(anyLong());
    }

    @Test
    void live2026SplitPaneAutoChatAndCompanyIntroInnerParsing() {
        // 1. 校验 2026-12-15 登录态右侧详情面板 matchesSplitDetailCard 与按钮埋点冲突拒绝（覆盖直招 jobKind=2 与猎头 jobKind=1）
        LiepinService svc = mock(LiepinService.class);
        when(svc.reserveDeliverAttempt(anyLong())).thenReturn(true);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://www.liepin.com/zhaopin/?city=010&dq=010&key=Java&currentPage=0");

        Liepin worker = new Liepin();
        worker.setLiepinService(svc);
        worker.setPage(page);

        Locator readyDirectPane = visibleLocator("直招详情", "search-job-detail-card");
        when(readyDirectPane.locator(anyString())).thenReturn(empty);
        when(readyDirectPane.getAttribute("data-status")).thenReturn("ready");
        when(readyDirectPane.getAttribute("data-job-id")).thenReturn("87302475");
        when(readyDirectPane.getAttribute("data-tlg-scm")).thenReturn("cid=2_87302475&scene=search");
        assertTrue(worker.matchesSplitDetailCard(readyDirectPane, 87302475L));
        assertTrue(worker.matchesSplitDetailCard(readyDirectPane, 1987302475L), "应兼容 19 前缀与短号互认");
        assertFalse(worker.matchesSplitDetailCard(readyDirectPane, 99999999L));

        Locator readyHeadhunterPane = visibleLocator("猎头详情", "search-job-detail-card");
        when(readyHeadhunterPane.locator(anyString())).thenReturn(empty);
        when(readyHeadhunterPane.getAttribute("data-status")).thenReturn("ready");
        when(readyHeadhunterPane.getAttribute("data-job-id")).thenReturn("82499581");
        when(readyHeadhunterPane.getAttribute("data-tlg-scm")).thenReturn("cid=1_82499581&scene=search");
        assertTrue(worker.matchesSplitDetailCard(readyHeadhunterPane, 82499581L));

        Locator loadingPane = visibleLocator("加载中", "search-job-detail-card");
        when(loadingPane.getAttribute("data-status")).thenReturn("loading");
        when(loadingPane.getAttribute("data-job-id")).thenReturn("87302475");
        assertFalse(worker.matchesSplitDetailCard(loadingPane, 87302475L), "未就绪的 loading 面板不得通过校验");

        Locator conflictingBtn = visibleLocator("聊一聊", "ant-btn");
        when(conflictingBtn.getAttribute("data-tlg-scm")).thenReturn("cid=2_99999999&scene=search");
        when(readyDirectPane.locator(Locators.DETAIL_SPLIT_CHAT_BTN)).thenReturn(conflictingBtn);
        assertNull(worker.findSplitDetailChatButton(readyDirectPane, 87302475L),
                "右栏按钮 data-tlg-scm 指向其他岗位时必须拒绝点击");

        // 2. 端到端登录态分栏自动沟通：隐藏空卡自动跳过，左卡无悬停按钮，点击左卡后右栏切换为目标岗位并点击「聊一聊」确认成功
        LiepinEntity saved = new LiepinEntity();
        saved.setJobId(87302475L);
        saved.setJobTitle("Java架构师");
        saved.setCompName("示例直招企业");
        saved.setJobDescription("已有描述");
        saved.setDelivered(0);
        saved.setDeliveryStatus("未投递");
        when(svc.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new LiepinService.UpsertObservationResult(saved, true, false));

        Locator hiddenEmptyCard = mock(Locator.class);
        when(hiddenEmptyCard.isVisible()).thenReturn(false);
        when(hiddenEmptyCard.locator(anyString())).thenReturn(empty);

        Locator leftCard = visibleLocator("Java架构师", "job-card-pc-container search-job-card");
        when(leftCard.locator(anyString())).thenReturn(empty);
        when(leftCard.getAttribute("data-tlg-ext")).thenReturn("%7B%22jobId%22%3A%2287302475%22%7D");
        ElementHandle leftCardHandle = mock(ElementHandle.class);
        when(leftCard.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(leftCardHandle);

        AtomicBoolean detailSwitched = new AtomicBoolean(false);
        doAnswer(inv -> {
            detailSwitched.set(true);
            return null;
        }).when(leftCard).click(any(Locator.ClickOptions.class));

        Locator splitPane = visibleLocator("右栏详情", "search-job-detail-card");
        when(splitPane.locator(anyString())).thenReturn(empty);
        when(splitPane.getAttribute("data-status")).thenReturn("ready");
        when(splitPane.getAttribute("data-job-id")).thenAnswer(inv -> detailSwitched.get() ? "87302475" : "11111111");
        when(splitPane.getAttribute("data-tlg-scm")).thenAnswer(inv -> detailSwitched.get() ? "cid=2_87302475" : "cid=2_11111111");

        AtomicBoolean chatted = new AtomicBoolean(false);
        Locator splitChatBtn = visibleLocator("聊一聊", "ant-btn");
        when(splitChatBtn.getAttribute("data-tlg-scm")).thenReturn("cid=2_87302475&pos=detail");
        ElementHandle splitBtnHandle = mock(ElementHandle.class);
        when(splitBtnHandle.textContent()).thenAnswer(inv -> chatted.get() ? "继续聊" : "聊一聊");
        doAnswer(inv -> {
            chatted.set(true);
            return null;
        }).when(splitBtnHandle).click(any(ElementHandle.ClickOptions.class));
        when(splitChatBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(splitBtnHandle);
        when(splitPane.locator(argThat((String s) -> s != null && s.startsWith(Locators.DETAIL_SPLIT_CHAT_BTN)))).thenReturn(splitChatBtn);

        Locator cards = mock(Locator.class);
        when(cards.count()).thenReturn(2);
        when(cards.nth(0)).thenReturn(hiddenEmptyCard);
        when(cards.nth(1)).thenReturn(leftCard);
        when(page.locator(Locators.JOB_CARDS)).thenReturn(cards);
        when(page.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-chat-card='")))).thenReturn(leftCard);
        when(page.locator(Locators.DETAIL_SPLIT_CARD + ":visible")).thenReturn(splitPane);

        LiepinConfig cfg = new LiepinConfig();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java"));
        cfg.setFullMaxScan(1);
        worker.setConfig(cfg);
        worker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Liepin.RunSummary summary = worker.execute(Liepin.ExecutionMode.FULL_DELIVERY, true);
            assertEquals(1, summary.deliveredCount(), "2026 登录态左右分栏应跳过隐藏空卡并在右栏完成自动沟通");
            assertFalse(summary.stoppedByUser());
        }
        verify(leftCard, times(1)).click(any(Locator.ClickOptions.class));
        verify(splitBtnHandle, times(1)).click(any(ElementHandle.ClickOptions.class));
        verify(svc, times(1)).markDelivered(87302475L);

        // 3. 2026-12-15 直招详情页公司简介改用 .company-intro-container .inner 也能正确提取
        String detailHtml = """
                <dl class="job-intro-container"><dd data-selector="job-intro-content">负责核心交易系统研发与性能优化，保障高可用稳定运行。</dd></dl>
                <section class="company-intro-container">
                  <div class="paragraph-box"><div class="inner">专注企业级云原生与数据基础设施研发。</div></div>
                </section>
                """;
        Liepin.ParsedLiepinDetail parsed = Liepin.parseDetailHtml(detailHtml);
        assertEquals("专注企业级云原生与数据基础设施研发。", parsed.introduce());
    }

    @Test
    void splitPaneRejectsUnidentifiedOrPausedButtonsAndResolvesHeadhunterAlias() {
        Liepin worker = new Liepin();

        // 1. #1：分栏主按钮缺少岗位标识（data-tlg-scm / data-tlg-ext / data-job-id 均为空）时，绝不允许选中
        Locator paneUnidentified = visibleLocator("右栏详情", "search-job-detail-card");
        Locator empty = emptyLocator();
        when(paneUnidentified.locator(anyString())).thenReturn(empty);
        when(paneUnidentified.evaluate(anyString())).thenReturn("");
        Locator noIdBtn = visibleLocator("聊一聊", "ant-btn");
        when(paneUnidentified.locator(argThat((String s) -> s != null && s.startsWith(Locators.DETAIL_SPLIT_CHAT_BTN)))).thenReturn(noIdBtn);
        assertNull(worker.findSplitDetailChatButton(paneUnidentified, 87302475L),
                "缺少岗位标识的分栏沟通按钮绝不可被选中");

        // 2. #2：分栏面板显示「该职位已暂停招聘」时，即使存在身份一致的聊一聊按钮也必须阻断返回 null
        Locator panePaused = visibleLocator("右栏详情", "search-job-detail-card");
        when(panePaused.locator(anyString())).thenReturn(empty);
        when(panePaused.evaluate(anyString())).thenReturn("该职位已暂停招聘");
        Locator validBtn = visibleLocator("聊一聊", "ant-btn");
        when(validBtn.getAttribute("data-tlg-scm")).thenReturn("cid=2_87302475&scene=search");
        when(panePaused.locator(argThat((String s) -> s != null && s.startsWith(Locators.DETAIL_SPLIT_CHAT_BTN)))).thenReturn(validBtn);
        assertTrue(worker.isClosedOrPausedSplitDetailCard(panePaused));
        assertNull(worker.findSplitDetailChatButton(panePaused, 87302475L),
                "右侧详情面板已暂停招聘时绝不可选中聊一聊按钮");

        // 3. #3：/a/1982499581.shtml 长号能按 LiepinJobKey 唯一关联接口短号 82499581，且备用卡片解析支持 /a/ 链接
        LiepinEntity shortApiEntity = new LiepinEntity();
        shortApiEntity.setJobId(82499581L);
        shortApiEntity.setJobTitle("猎头Java专家");
        shortApiEntity.setCompName("某知名科技公司");
        @SuppressWarnings("unchecked")
        java.util.Map<Long, LiepinEntity> intercepted =
                (java.util.Map<Long, LiepinEntity>) ReflectionTestUtils.getField(worker, "interceptedJobsById");
        assertNotNull(intercepted);
        intercepted.put(82499581L, shortApiEntity);
        assertSame(shortApiEntity, worker.resolveInterceptedJobByCardId(1982499581L),
                "长号 1982499581 必须唯一命中短号 82499581 的接口数据");
        assertTrue(Liepin.matchesJobIdAlias(1982499581L, 82499581L));

        Locator fallbackCard = visibleLocator("猎头卡片", "job-card-pc-container");
        when(fallbackCard.locator(anyString())).thenReturn(empty);
        Locator aLink = visibleLocator("猎头Java专家", "");
        when(aLink.getAttribute("href")).thenReturn("/a/1982499581.shtml");
        when(fallbackCard.locator("a[href*='/job/'], a[href*='/a/']")).thenReturn(aLink);
        Locator compEl = visibleLocator("某知名科技公司", "company-name");
        when(fallbackCard.locator("[class*='company-name'], .company-name")).thenReturn(compEl);
        LiepinEntity fallback = worker.extractFallbackCardEntity(fallbackCard, 1982499581L);
        assertEquals("https://www.liepin.com/a/1982499581.shtml", fallback.getJobLink());
        assertEquals("猎头Java专家", fallback.getJobTitle());
        assertEquals("某知名科技公司", fallback.getCompName());
    }

    @Test
    void exactIdBeatsAliasAtExpectedIndexAmbiguousAliasReturnsNullAndSplitButtonDriftBlocksClick() {
        // 1. 复现审查阻断项 #3：原下标 0 是别名 1982499581，下标 1 是精确 ID 82499581 -> 必须选精确匹配卡片
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        Locator aliasCard = visibleLocator("别名岗", "job-card-pc-container");
        when(aliasCard.locator(anyString())).thenReturn(empty);
        when(aliasCard.getAttribute("data-tlg-scm")).thenReturn("jobId=1982499581");
        Locator exactCard = visibleLocator("精确岗", "job-card-pc-container");
        when(exactCard.locator(anyString())).thenReturn(empty);
        when(exactCard.getAttribute("data-tlg-scm")).thenReturn("jobId=82499581");

        Locator cards = mock(Locator.class);
        when(cards.count()).thenReturn(2);
        when(cards.nth(0)).thenReturn(aliasCard);
        when(cards.nth(1)).thenReturn(exactCard);
        when(page.locator(Locators.JOB_CARDS)).thenReturn(cards);

        Liepin worker = new Liepin();
        worker.setPage(page);
        assertSame(exactCard, worker.resolveVerifiedCardForJob(0, 82499581L),
                "精确 ID 必须优先于原下标别名卡片");

        // 2. 两个不同长号别名（1982499581 与 1882499581）同时存在且无精确匹配 -> 必须返回 null 禁止盲点
        Locator aliasCard2 = visibleLocator("别名岗2", "job-card-pc-container");
        when(aliasCard2.locator(anyString())).thenReturn(empty);
        when(aliasCard2.getAttribute("data-tlg-scm")).thenReturn("jobId=1882499581");
        Locator ambiguousCards = mock(Locator.class);
        when(ambiguousCards.count()).thenReturn(2);
        when(ambiguousCards.nth(0)).thenReturn(aliasCard);
        when(ambiguousCards.nth(1)).thenReturn(aliasCard2);
        when(page.locator(Locators.JOB_CARDS)).thenReturn(ambiguousCards);
        assertNull(worker.resolveVerifiedCardForJob(0, 82499581L),
                "存在多个别名候选时必须返回 null，严禁回退原下标");

        // 3. 审查阻断项 #4：分栏按钮在滚动后自身 data-tlg-scm 漂移到其他岗位 -> 预扣额度前阻断点击
        LiepinService svc = mock(LiepinService.class);
        when(svc.reserveDeliverAttempt(anyLong())).thenReturn(true);
        LiepinEntity saved = new LiepinEntity();
        saved.setJobId(87302475L);
        saved.setJobTitle("Java架构师");
        saved.setCompName("示例直招企业");
        saved.setJobDescription("已有描述");
        saved.setDelivered(0);
        saved.setDeliveryStatus("未投递");
        when(svc.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new LiepinService.UpsertObservationResult(saved, true, false));

        Page splitPage = mock(Page.class);
        when(splitPage.locator(anyString())).thenReturn(empty);
        when(splitPage.url()).thenReturn("https://www.liepin.com/zhaopin/?key=Java");

        Locator leftCard = visibleLocator("Java架构师", "job-card-pc-container");
        when(leftCard.locator(anyString())).thenReturn(empty);
        when(leftCard.getAttribute("data-tlg-ext")).thenReturn("%7B%22jobId%22%3A%2287302475%22%7D");
        ElementHandle leftHandle = mock(ElementHandle.class);
        when(leftCard.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(leftHandle);

        Locator splitPane = visibleLocator("右栏详情", "search-job-detail-card");
        when(splitPane.locator(anyString())).thenReturn(empty);
        when(splitPane.getAttribute("data-status")).thenReturn("ready");
        when(splitPane.getAttribute("data-job-id")).thenReturn("87302475");
        when(splitPane.getAttribute("data-tlg-scm")).thenReturn("cid=2_87302475");

        Locator splitBtn = visibleLocator("聊一聊", "ant-btn");
        when(splitBtn.getAttribute("data-tlg-scm")).thenReturn("cid=2_87302475&pos=detail");
        ElementHandle splitBtnHandle = mock(ElementHandle.class);
        AtomicBoolean btnDrifted = new AtomicBoolean(false);
        doAnswer(inv -> {
            btnDrifted.set(true);
            return null;
        }).when(splitBtnHandle).scrollIntoViewIfNeeded();
        when(splitBtnHandle.textContent()).thenReturn("聊一聊");
        when(splitBtnHandle.getAttribute("data-tlg-scm"))
                .thenAnswer(inv -> btnDrifted.get() ? "cid=2_99999999&pos=detail" : "cid=2_87302475&pos=detail");
        when(splitBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(splitBtnHandle);
        when(splitPane.locator(argThat((String s) -> s != null && s.startsWith(Locators.DETAIL_SPLIT_CHAT_BTN)))).thenReturn(splitBtn);

        when(splitPage.locator(Locators.JOB_CARDS)).thenReturn(leftCard);
        when(splitPage.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-chat-card='")))).thenReturn(leftCard);
        when(splitPage.locator(Locators.DETAIL_SPLIT_CARD + ":visible")).thenReturn(splitPane);

        LiepinConfig cfg = new LiepinConfig();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java"));
        cfg.setFullMaxScan(1);
        Liepin splitWorker = new Liepin();
        splitWorker.setLiepinService(svc);
        splitWorker.setPage(splitPage);
        splitWorker.setConfig(cfg);
        splitWorker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Liepin.RunSummary summary = splitWorker.execute(Liepin.ExecutionMode.FULL_DELIVERY, true);
            assertEquals(0, summary.deliveredCount());
        }
        verify(svc, never()).reserveDeliverAttempt(anyLong());
        verify(splitBtnHandle, never()).click(any());
    }

    @Test
    void liepinBlacklistFailsClosedRefreshesLiveAndDefersMissingJd() {
        com.zeqi.application.service.BossService failingBoss = mock(com.zeqi.application.service.BossService.class);
        when(failingBoss.getBlackCompanies()).thenReturn(java.util.Set.of("现东家"));
        when(failingBoss.getBlackJobs()).thenReturn(java.util.Set.of());
        when(failingBoss.getBlackJobContents()).thenReturn(java.util.Set.of());
        when(failingBoss.getBlackRecruiters()).thenThrow(new RuntimeException("sqlite busy"));

        java.util.List<String> notices = new java.util.ArrayList<>();
        Liepin failingWorker = new Liepin();
        failingWorker.setBossService(failingBoss);
        failingWorker.setProgressCallback((msg, cur, tot) -> notices.add(msg));
        failingWorker.prepare();

        LiepinEntity job = new LiepinEntity();
        job.setCompName("现东家科技");
        job.setJobTitle("后端开发");
        job.setJobDescription("正常岗位");
        assertTrue(failingWorker.isBlacklistUnavailable());
        assertEquals(1, notices.size());
        assertTrue(failingWorker.evaluateAutoDeliverBlockReasons(job).stream()
                .anyMatch(r -> r.contains("全局黑名单读取失败")));

        AtomicBoolean added = new AtomicBoolean(false);
        com.zeqi.application.service.BossService liveBoss = mock(com.zeqi.application.service.BossService.class);
        when(liveBoss.getBlackCompanies()).thenAnswer(inv -> added.get() ? java.util.Set.of("现东家") : java.util.Set.of());
        when(liveBoss.getBlackJobs()).thenReturn(java.util.Set.of());
        when(liveBoss.getBlackJobContents()).thenReturn(java.util.Set.of("招转培"));
        when(liveBoss.getBlackRecruiters()).thenReturn(java.util.Set.of());

        Liepin liveWorker = new Liepin();
        liveWorker.setBossService(liveBoss);
        liveWorker.prepare();
        assertTrue(liveWorker.evaluateAutoDeliverBlockReasons(job).isEmpty());
        added.set(true);
        assertTrue(liveWorker.evaluateAutoDeliverBlockReasons(job).stream()
                .anyMatch(r -> r.contains("命中公司黑名单")));

        LiepinEntity noJdJob = new LiepinEntity();
        noJdJob.setCompName("正规科技");
        noJdJob.setJobTitle("后端开发");
        noJdJob.setJobDescription("");
        assertTrue(liveWorker.evaluateAutoDeliverBlockReasons(noJdJob).stream()
                .anyMatch(r -> r.contains("岗位正文尚未获取")));
    }

    @Test
    void liepinBatchSingleDeliverRechecksGlobalBlacklistAfterDetailEnrich() {
        LiepinService svc = mock(LiepinService.class);
        com.zeqi.application.service.BossService bossSvc = mock(com.zeqi.application.service.BossService.class);
        when(bossSvc.getBlackCompanies()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobs()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobContents()).thenReturn(java.util.Set.of("招转培"));
        when(bossSvc.getBlackRecruiters()).thenReturn(java.util.Set.of());

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://www.liepin.com/job/1999101.shtml");

        Locator primaryScope = mock(Locator.class);
        when(primaryScope.first()).thenReturn(primaryScope);
        when(primaryScope.count()).thenReturn(1);
        when(primaryScope.locator(anyString())).thenReturn(empty);
        Locator primaryChatBtn = visibleLocator("聊一聊", "ant-btn ant-btn-primary");
        ElementHandle original = mock(ElementHandle.class);
        when(primaryChatBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(original);
        when(primaryScope.locator(Liepin.CHAT_ACTIONS)).thenReturn(primaryChatBtn);
        when(page.locator("section.job-apply-container")).thenReturn(primaryScope);

        Locator jdLoc = mock(Locator.class);
        when(jdLoc.count()).thenReturn(1);
        when(jdLoc.first()).thenReturn(jdLoc);
        when(jdLoc.textContent()).thenReturn("负责日常后端研发，岗位入职须签署招转培协议并参加三个月实训。");
        when(page.locator(".job-intro-container dd")).thenReturn(jdLoc);

        LiepinEntity entity = new LiepinEntity();
        entity.setJobId(1999101L);
        entity.setJobTitle("Java实习生");
        entity.setCompName("某普通公司");
        entity.setJobLink("https://www.liepin.com/job/1999101.shtml");
        entity.setDelivered(0);
        entity.setDeliveryStatus("未投递");
        entity.setJobDescription("");

        Liepin worker = new Liepin();
        worker.setLiepinService(svc);
        worker.setBossService(bossSvc);
        worker.setPage(page);
        worker.setConfig(new LiepinConfig());
        worker.prepare();

        Liepin.SingleDeliverResult res = worker.deliverSingleJob(entity, true);
        assertFalse(res.success());
        assertTrue(res.skipped());
        assertTrue(res.message().contains("招转培"));
        verify(svc, times(1)).updateDetailFields(eq(1999101L), contains("招转培"), any(), any(), any());
        verify(svc, never()).recordDeliverAttempt();
        verify(original, never()).click(any());
    }
}
