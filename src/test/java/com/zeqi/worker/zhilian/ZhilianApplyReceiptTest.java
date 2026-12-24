package com.zeqi.worker.zhilian;

import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.BrowserContext;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 智联三态投递回执与滚动停止竞态离线回归测试：
 * 1. 页面存在无关「收藏成功」提示时，不误判为已投递；
 * 2. 申请按钮变为「已申请」时，侧栏常驻「完善简历」提示不会反判失败；
 * 3. 弹窗明确提示「简历不完整，无法申请」时返回明确失败，绝不标记已投；
 * 4. 滚动定位按钮期间收到停止请求时，绝不继续执行 click()。
 */
class ZhilianApplyReceiptTest {

    private static Locator emptyLocator() {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.count()).thenReturn(0);
        when(loc.isVisible()).thenReturn(false);
        return loc;
    }

    private static ElementHandle bindAction(Page page, Locator button) {
        when(page.locator(ZhiLian.DETAIL_ACTION_SELECTOR)).thenReturn(button);
        ElementHandle handle = mock(ElementHandle.class);
        when(button.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(handle);
        when(handle.textContent()).thenAnswer(inv -> button.textContent());
        when(handle.evaluate(anyString(), eq(ZhiLian.DETAIL_ACTION_SELECTOR))).thenReturn(true);
        return handle;
    }

    private static Locator visibleLocator(String text, String cssClass) {
        Locator loc = mock(Locator.class);
        when(loc.first()).thenReturn(loc);
        when(loc.nth(0)).thenReturn(loc);
        when(loc.count()).thenReturn(1);
        when(loc.isVisible()).thenReturn(true);
        when(loc.textContent()).thenReturn(text);
        when(loc.getAttribute("class")).thenReturn(cssClass);
        return loc;
    }

    @Test
    void modernCardUsesPlatformIdAndRejectsDifferentDetailBeforeApply() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator expectedCard = visibleLocator("测试岗位", "job-card");
        Locator stalePanel = visibleLocator("另一岗位", "job-detail-panel");
        when(expectedCard.locator(anyString())).thenReturn(empty);
        when(expectedCard.getAttribute("data-position-number")).thenReturn("CC101J1");
        when(stalePanel.locator(anyString())).thenReturn(empty);
        when(stalePanel.getAttribute("data-job-id")).thenReturn("CC202J2");
        when(page.url()).thenReturn("https://www.zhaopin.com/jobs/?kw=Java");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator(argThat(s -> s != null && s.contains("data-position-number='CC101J1'"))))
                .thenReturn(expectedCard);
        when(page.locator(".job-detail-panel:visible")).thenReturn(stalePanel);
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(expectedCard.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);

        ZhilianJobDataEntity job = new ZhilianJobDataEntity();
        job.setId(3L);
        job.setJobId("CC101J1");
        job.setJobTitle("测试岗位");
        job.setCompanyName("合成企业");
        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        assertSame(expectedCard, worker.findModernCardForJob(job));
        assertFalse(worker.matchesModernDetail(stalePanel, job));
        ReflectionTestUtils.invokeMethod(worker, "tryDeliverOnModernSplitPane", job);
        verify(cardHandle).click(any(ElementHandle.ClickOptions.class));
        verify(cardHandle).dispose();
        verifyNoInteractions(svc);

        Locator summary = visibleLocator("测试岗位", "job-detail-summary");
        Locator detailsLink = visibleLocator("查看详情", "");
        when(stalePanel.locator(".job-detail-summary")).thenReturn(summary);
        when(summary.locator(anyString())).thenReturn(detailsLink);
        when(detailsLink.getAttribute("href")).thenReturn("/jobdetail/CC101J1.htm");
        assertFalse(worker.matchesModernDetail(stalePanel, job), "详情链接与面板岗位 ID 冲突时必须跳过");

        when(stalePanel.getAttribute("data-job-id")).thenReturn("CC101J1");
        assertTrue(worker.matchesModernDetail(stalePanel, job));
    }

    @Test
    void searchWithoutKeywordResubmitsAndRequiresChangedResultsOrMatchingUrl() {
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator input = visibleLocator("", "");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("input[placeholder*='职位']")).thenReturn(input);
        when(input.inputValue()).thenReturn("Java");
        var currentUrl = new AtomicReference<>("https://www.zhaopin.com/jobs/");
        when(page.url()).thenAnswer(inv -> currentUrl.get());
        ZhiLian worker = new ZhiLian(mock(ZhilianService.class));
        worker.setPage(page);

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            assertFalse(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(worker, "confirmSearchKeyword", "Java")));

            doAnswer(inv -> {
                currentUrl.set("https://www.zhaopin.com/jobs/?kw=Java");
                return null;
            }).when(input).press("Enter");
            assertTrue(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(worker, "confirmSearchKeyword", "Java")));
        }
        verify(input, times(2)).fill("Java");
        verify(input, times(2)).press("Enter");
    }

    @Test
    void unkeyedModernCandidatesUseLocationAndSearchOnlyReadsActualKeywordParameter() {
        var downtown = new ZhilianJobDataEntity();
        downtown.setJobTitle("测试岗位");
        downtown.setCompanyName("合成企业");
        downtown.setLocation("南宁·青秀区");
        var otherDistrict = new ZhilianJobDataEntity();
        otherDistrict.setJobTitle(downtown.getJobTitle());
        otherDistrict.setCompanyName(downtown.getCompanyName());
        otherDistrict.setLocation("南宁·良庆区");
        assertNotEquals(ZhiLian.modernDedupeKey(downtown), ZhiLian.modernDedupeKey(otherDistrict));
        assertEquals("Java 开发", ZhiLian.searchKeywordFromUrl(
                "https://www.zhaopin.com/jobs/?jl=0&kw=Java+%E5%BC%80%E5%8F%91"));
        assertEquals("Java 开发", ZhiLian.searchKeywordFromUrl(
                "https://www.zhaopin.com/jobs/?jl=773&kw=Java 开发&extra={\"a\":1}#list"));
        assertNull(ZhiLian.searchKeywordFromUrl("https://www.zhaopin.com/jobs/?from=%2Fjobs%2F%3Fkw%3DJava"));

        Page ciPage = mock(Page.class);
        when(ciPage.url()).thenReturn("https://www.zhaopin.com/jobs/?jl=773&kw=ai");
        ZhiLian ciWorker = new ZhiLian(mock(ZhilianService.class));
        ciWorker.setPage(ciPage);
        assertTrue(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(ciWorker, "confirmSearchKeyword", "AI")),
                "关键词 URL 大小写归一化不应误判跳过");
    }

    @Test
    void unrelatedFavoriteSuccessToastIsNotMisclassifiedAsApplied() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://jobs.zhaopin.com/CC123.htm");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 模拟存在普通 toast「收藏成功」（不包含「申请成功/投递成功」），且按钮仍为「申请职位」
        Locator favToast = visibleLocator("收藏成功", "zp-toast");
        when(page.locator(argThat(s -> s != null && s.contains("[class*='toast']") && !s.contains("申请成功"))))
                .thenReturn(favToast);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        ZhiLian.ApplyOutcome outcome = worker.evaluateApplyOutcome(page, null, true);
        assertEquals(ZhiLian.ApplyState.UNCONFIRMED, outcome.state(),
                "无关的「收藏成功」提示绝不能误判为已投递，应返回待核对状态");
    }

    @Test
    void sidebarResumePromptDoesNotOverrideConfirmedAppliedButton() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://jobs.zhaopin.com/CC124.htm");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 申请按钮自身已切换为「已申请」（模拟文本型 Locator 失效 count=0，但稳定 ElementHandle 读到「已申请」）
        ElementHandle appliedHandle = mock(ElementHandle.class);
        when(appliedHandle.textContent()).thenReturn("已申请");

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        ZhiLian.ApplyOutcome outcome = worker.evaluateApplyOutcome(page, appliedHandle, true);
        assertEquals(ZhiLian.ApplyState.CONFIRMED_SUCCESS, outcome.state(),
                "申请按钮文案从「申请职位」变为「已申请」后，应通过稳定 DOM 句柄准确判为 CONFIRMED_SUCCESS");
    }

    @Test
    void modalIncompleteResumeErrorReturnsExplicitFailure() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        when(page.url()).thenReturn("https://jobs.zhaopin.com/CC125.htm");
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        Locator dialogErr = visibleLocator("简历不完整，无法申请该职位", "el-dialog");
        when(page.locator(argThat(s -> s != null && s.contains("[role='dialog']") && s.contains("a-job-apply-workflow"))))
                .thenReturn(dialogErr);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        ZhiLian.ApplyOutcome outcome = worker.evaluateApplyOutcome(page, null, true);
        assertEquals(ZhiLian.ApplyState.EXPLICIT_FAILURE, outcome.state(),
                "弹窗明确提示「简历不完整，无法申请」必须判定为明确失败");
        assertTrue(outcome.message().contains("简历不完整"));
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void onlyNewResumeAndGreetingReceiptConfirmsDelivery(boolean visibleBeforeClick) {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        ZhilianJobDataEntity job = applicationJob();
        Locator empty = emptyLocator();
        BrowserContext context = mock(BrowserContext.class);
        when(page.url()).thenReturn(job.getJobLink());
        when(page.locator(anyString())).thenReturn(empty);
        when(page.context()).thenReturn(context);

        AtomicBoolean receiptVisible = new AtomicBoolean(visibleBeforeClick);
        Locator receipt = mock(Locator.class);
        when(page.getByText(eq("已向对方发送简历和打招呼语"), any(Page.GetByTextOptions.class))).thenReturn(receipt);
        when(receipt.and(any(Locator.class))).thenReturn(receipt);
        when(receipt.filter(any(Locator.FilterOptions.class))).thenReturn(receipt);
        when(receipt.count()).thenAnswer(inv -> receiptVisible.get() ? 1 : 0);

        Locator applyBtn = visibleLocator("申请职位", "summary-plane__action");
        ElementHandle handle = bindAction(page, applyBtn);
        doAnswer(inv -> {
            receiptVisible.set(true);
            return null;
        }).when(handle).click(any(ElementHandle.ClickOptions.class));

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult result = worker.deliverSingleJob(job);
            assertEquals(!visibleBeforeClick, result.success());
            assertEquals(visibleBeforeClick ? "待核对" : "已投递", result.deliveryStatus());
            assertFalse(result.alreadyApplied());
        }
        verify(handle).click(any(ElementHandle.ClickOptions.class));
        verify(svc).recordDeliverAttempt();
        verify(svc, times(visibleBeforeClick ? 0 : 1)).markDeliveredById(job.getId());
        verify(svc, never()).syncAlreadyDeliveredById(anyLong());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void confirmedHistoricalApplicationIsSkippedWithoutRecordingAnAttempt(boolean alreadySaved) {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        ZhilianJobDataEntity job = applicationJob();
        if (alreadySaved) {
            job.setDeliveryStatus("已投递");
            job.setJobLink(null);
        } else {
            Locator empty = emptyLocator();
            Locator applied = visibleLocator("已申请", "job-detail-summary__apply");
            when(page.url()).thenReturn(job.getJobLink());
            when(page.locator(anyString())).thenReturn(empty);
            when(page.locator(ZhiLian.APPLIED_SELECTOR)).thenReturn(applied);
        }

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult result = worker.deliverSingleJob(job);
            assertTrue(result.success());
            assertTrue(result.alreadyApplied());
            assertEquals("已投递", result.deliveryStatus());
        }
        if (alreadySaved) verifyNoInteractions(page);
        verify(svc, times(alreadySaved ? 0 : 1)).syncAlreadyDeliveredById(job.getId());
        verify(svc, never()).markDeliveredById(anyLong());
        verify(svc, never()).recordDeliverAttempt();
    }

    private static ZhilianJobDataEntity applicationJob() {
        ZhilianJobDataEntity job = new ZhilianJobDataEntity();
        job.setId(99L);
        job.setJobId(null);
        job.setJobTitle("Java开发");
        job.setCompanyName("测试科技");
        job.setJobLink("https://jobs.zhaopin.com/CC126.htm");
        job.setDeliveryStatus("未投递");
        return job;
    }

    @Test
    void stopFlagRaisedDuringScrollPreventsApplyClick() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        BrowserContext ctx = mock(BrowserContext.class);
        when(page.context()).thenReturn(ctx);
        when(page.url()).thenReturn("https://jobs.zhaopin.com/CC126.htm");

        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        AtomicBoolean stop = new AtomicBoolean(false);
        Locator applyBtn = visibleLocator("申请职位", "summary-plane__action");
        ElementHandle handle = bindAction(page, applyBtn);
        doAnswer(inv -> {
            // 模拟在 scrollIntoViewIfNeeded() 执行期间收到用户停止信号
            stop.set(true);
            return null;
        }).when(handle).scrollIntoViewIfNeeded(any(ElementHandle.ScrollIntoViewIfNeededOptions.class));

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        worker.setShouldStopCallback(stop::get);

        ZhilianJobDataEntity job = applicationJob();

        ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
        assertFalse(res.success());
        verify(handle).scrollIntoViewIfNeeded(any(ElementHandle.ScrollIntoViewIfNeededOptions.class));
        verify(handle, never()).click(any(ElementHandle.ClickOptions.class));
        verify(svc, never()).markDeliveredById(anyLong());
    }

    @Test
    void liveSummaryPlanesActionButtonTransitionsToContinueChatAndPrechatDoesNotFalseMatch() {
        // 1. 先聊聊按钮(.summary-planes__prechat)为「继续沟通」，但主操作区(.summary-planes__action button)仍为「立即投递」
        //    必须真实点击主操作区「立即投递」，点击后主按钮变为「继续沟通」才判 CONFIRMED_SUCCESS
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        BrowserContext ctx = mock(BrowserContext.class);
        Locator empty = emptyLocator();
        when(page.context()).thenReturn(ctx);
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC650993730J40894185201.htm");
        when(page.locator(anyString())).thenReturn(empty);

        Locator prechatBtn = visibleLocator("继续沟通", "summary-planes__prechat");
        when(page.locator(".summary-planes__prechat")).thenReturn(prechatBtn);

        AtomicBoolean applied = new AtomicBoolean(false);
        Locator actionBtn = visibleLocator("立即投递", "a-button a--filled");
        when(actionBtn.textContent()).thenAnswer(inv -> applied.get() ? "继续沟通" : "立即投递");
        ElementHandle actionHandle = bindAction(page, actionBtn);
        doAnswer(inv -> {
            applied.set(true);
            return null;
        }).when(actionHandle).click(any(ElementHandle.ClickOptions.class));

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity job = applicationJob();
        job.setJobLink("https://www.zhaopin.com/jobdetail/CC650993730J40894185201.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
            assertTrue(res.success());
            assertFalse(res.alreadyApplied());
            assertEquals("已投递", res.deliveryStatus());
        }
        verify(actionHandle).click(any(ElementHandle.ClickOptions.class));
        verify(actionHandle).dispose();
        verify(svc).recordDeliverAttempt();
        verify(svc).markDeliveredById(job.getId());
        verify(svc, never()).syncAlreadyDeliveredById(anyLong());

        // 主操作区的“继续沟通”也可能属于其他岗位，不能据此补记历史。
        ZhilianService svc2 = mock(ZhilianService.class);
        Page page2 = mock(Page.class);
        when(page2.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC650993730J40894185202.htm");
        when(page2.locator(anyString())).thenReturn(empty);
        Locator alreadyAction = visibleLocator("继续沟通", "a-button a--filled");
        when(page2.locator(ZhiLian.CONTINUE_CHAT_SELECTOR)).thenReturn(alreadyAction);

        ZhiLian worker2 = new ZhiLian(svc2);
        worker2.setPage(page2);
        worker2.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity job2 = applicationJob();
        job2.setId(100L);
        job2.setJobLink("https://www.zhaopin.com/jobdetail/CC650993730J40894185202.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res2 = worker2.deliverSingleJob(job2);
            assertFalse(res2.success());
            assertFalse(res2.alreadyApplied());
            assertTrue(res2.skipped());
            assertEquals("未投递", res2.deliveryStatus());
        }
        verify(svc2, never()).syncAlreadyDeliveredById(anyLong());
        verify(svc2, never()).recordDeliverAttempt();
        verify(svc2, never()).markDeliveredById(anyLong());
    }

    @Test
    void edgeOneSecurityVerificationBlocksZhilianDelivery() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC999.htm");
        when(page.title()).thenReturn("Security Verification");
        when(page.evaluate(anyString())).thenReturn("正在验证连接安全性 Protected by Tencent Cloud EdgeOne");
        when(page.locator(anyString())).thenReturn(empty);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity job = applicationJob();
        job.setJobLink("https://www.zhaopin.com/jobdetail/CC999.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
            assertFalse(res.success());
            assertEquals(DeliveryBlock.VERIFICATION_REQUIRED, res.block());
            assertEquals("未投递", res.deliveryStatus());
        }
        verifyNoInteractions(svc);
    }

    @Test
    void resumeSelectionDialogChecksStopBeforeClickAndNeverRetriesAfterClickTimeout() {
        // 1. 查找到二次确认按钮时收到停止信号 -> 绝不执行 submitBtn.click()
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        BrowserContext ctx = mock(BrowserContext.class);
        Locator empty = emptyLocator();
        when(page.context()).thenReturn(ctx);
        when(page.url()).thenReturn(applicationJob().getJobLink());
        when(page.locator(anyString())).thenReturn(empty);

        AtomicBoolean stop = new AtomicBoolean(false);
        Locator applyBtn = visibleLocator("立即投递", "a-button");
        ElementHandle firstHandle = bindAction(page, applyBtn);
        AtomicBoolean firstPickerOpen = new AtomicBoolean(false);
        doAnswer(inv -> { firstPickerOpen.set(true); return null; }).when(firstHandle)
                .click(any(ElementHandle.ClickOptions.class));

        Locator panel = visibleLocator("选择投递简历", "a-job-apply-resume-selection-panel");
        when(panel.locator(anyString())).thenReturn(empty);
        Locator submitBtn = visibleLocator("确定投递", "a-button--filled");
        when(submitBtn.isVisible()).thenAnswer(inv -> {
            stop.set(true); // 模拟 DOM 查询期间用户点击停止
            return true;
        });
        Locator selected = visibleLocator("在线简历", "");
        when(panel.locator(contains("input[type=radio]:checked"))).thenReturn(selected);
        when(panel.locator(contains(":is(button,"))).thenReturn(submitBtn);
        when(submitBtn.filter(any(Locator.FilterOptions.class))).thenReturn(submitBtn);
        when(page.locator(startsWith(".a-job-apply-resume-selection-panel:")))
                .thenAnswer(inv -> firstPickerOpen.get() ? panel : empty);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        worker.setShouldStopCallback(stop::get);

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(applicationJob());
            assertFalse(res.success());
            assertEquals("待核对", res.deliveryStatus());
        }
        verify(submitBtn, never()).click(any(Locator.ClickOptions.class));
        verify(svc, never()).markDeliveredById(anyLong());

        // 2. 二次确认点击发出后抛出超时异常，但随后主按钮已变为「继续沟通」-> 绝不二次点击，只读确认成功
        ZhilianService svc2 = mock(ZhilianService.class);
        Page page2 = mock(Page.class);
        when(page2.context()).thenReturn(ctx);
        when(page2.url()).thenReturn(applicationJob().getJobLink());
        when(page2.locator(anyString())).thenReturn(empty);

        AtomicBoolean confirmClicked = new AtomicBoolean(false);
        Locator applyBtn2 = visibleLocator("立即投递", "a-button");
        ElementHandle handle2 = bindAction(page2, applyBtn2);
        AtomicBoolean secondPickerOpen = new AtomicBoolean(false);
        doAnswer(inv -> { secondPickerOpen.set(true); return null; }).when(handle2)
                .click(any(ElementHandle.ClickOptions.class));
        when(handle2.textContent()).thenAnswer(inv -> confirmClicked.get() ? "继续沟通" : "立即投递");

        Locator panel2 = visibleLocator("选择投递简历", "a-job-apply-resume-selection-panel");
        when(panel2.locator(anyString())).thenReturn(empty);
        Locator submitBtn2 = visibleLocator("确定投递", "a-button--filled");
        doAnswer(inv -> {
            confirmClicked.set(true);
            secondPickerOpen.set(false);
            throw new com.microsoft.playwright.TimeoutError("click wait timeout after send");
        }).when(submitBtn2).click(any(Locator.ClickOptions.class));
        when(panel2.locator(contains("input[type=radio]:checked"))).thenReturn(selected);
        when(panel2.locator(contains(":is(button,"))).thenReturn(submitBtn2);
        when(submitBtn2.filter(any(Locator.FilterOptions.class))).thenReturn(submitBtn2);
        when(page2.locator(startsWith(".a-job-apply-resume-selection-panel:")))
                .thenAnswer(inv -> secondPickerOpen.get() ? panel2 : empty);

        ZhiLian worker2 = new ZhiLian(svc2);
        worker2.setPage(page2);
        worker2.setConfig(new ZhilianConfig());

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res2 = worker2.deliverSingleJob(applicationJob());
            assertTrue(res2.success());
            assertEquals("已投递", res2.deliveryStatus());
        }
        verify(submitBtn2, times(1)).click(any(Locator.ClickOptions.class));
        verify(svc2).markDeliveredById(99L);
    }

    @Test
    void lateHydratedContinueChatSkipsWithoutClaimingDelivery() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        BrowserContext ctx = mock(BrowserContext.class);
        Locator empty = emptyLocator();
        when(page.context()).thenReturn(ctx);
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC777.htm");
        when(page.locator(anyString())).thenReturn(empty);

        AtomicBoolean hydratedAlreadyApplied = new AtomicBoolean(false);
        Locator actionBtn = visibleLocator("立即投递", "a-button");
        when(actionBtn.textContent()).thenAnswer(inv -> hydratedAlreadyApplied.get() ? "继续沟通" : "立即投递");
        ElementHandle handle = bindAction(page, actionBtn);
        doAnswer(inv -> {
            hydratedAlreadyApplied.set(true);
            return null;
        }).when(handle).scrollIntoViewIfNeeded(any(ElementHandle.ScrollIntoViewIfNeededOptions.class));

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity job = applicationJob();
        job.setId(777L);
        job.setJobLink("https://www.zhaopin.com/jobdetail/CC777.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
            assertFalse(res.success());
            assertFalse(res.alreadyApplied());
            assertTrue(res.skipped());
            assertEquals("未投递", res.deliveryStatus());
        }
        verify(handle, never()).click(any(ElementHandle.ClickOptions.class));
        verify(svc, never()).recordDeliverAttempt();
        verify(svc, never()).markDeliveredById(anyLong());
        verify(svc, never()).syncAlreadyDeliveredById(anyLong());
    }

    @Test
    void hiddenStickyHeaderDoesNotHideExplicitDeliveryReceipt() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC601.htm");
        when(page.locator(anyString())).thenReturn(empty);

        Locator hiddenSticky = mock(Locator.class);
        when(hiddenSticky.isVisible()).thenReturn(false);
        Locator visibleMain = visibleLocator("已申请", "a-button a--filled");
        Locator multiApplied = mock(Locator.class);
        when(multiApplied.count()).thenReturn(2);
        when(multiApplied.first()).thenReturn(hiddenSticky);
        when(multiApplied.nth(1)).thenReturn(visibleMain);
        when(page.locator(ZhiLian.APPLIED_SELECTOR)).thenReturn(multiApplied);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity job = applicationJob();
        job.setId(601L);
        job.setJobLink("https://www.zhaopin.com/jobdetail/CC601.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
            assertTrue(res.success());
            assertTrue(res.alreadyApplied());
            assertTrue(res.skipped());
            assertEquals("已投递", res.deliveryStatus());
        }
        verify(svc).syncAlreadyDeliveredById(601L);
        verify(svc, never()).recordDeliverAttempt();
        verify(svc, never()).markDeliveredById(anyLong());
    }

    @Test
    void summaryOnlyContinueChatSkipsWithoutMarkingDeliveredAndClosedJobDoesNotSkip() {
        // 1. 同一 HR 发布的不同岗位（页面未下线、无「立即投递」按钮、仅摘要区显示「继续沟通」）-> 非失败跳过且不误标已投
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC602.htm");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.evaluate(anyString())).thenReturn("高级产品经理 20-30K 某科技公司 职位描述");

        Locator continueChat = visibleLocator("继续沟通", "summary-planes__prechat");
        when(continueChat.locator(anyString())).thenReturn(empty);
        when(page.locator(ZhiLian.CONTINUE_CHAT_SELECTOR)).thenReturn(continueChat);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity job = applicationJob();
        job.setId(602L);
        job.setJobLink("https://www.zhaopin.com/jobdetail/CC602.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
            assertFalse(res.success());
            assertFalse(res.alreadyApplied());
            assertTrue(res.skipped(), "仅显示「继续沟通」的在招岗位必须标记 skipped 防止批量连续 2 岗误熔断");
            assertEquals("未投递", res.deliveryStatus());
        }
        verify(svc, never()).syncAlreadyDeliveredById(anyLong());
        verify(svc, never()).markDeliveredById(anyLong());
        verify(svc, never()).recordDeliverAttempt();

        // 2. 已下线岗位即使页内残留「继续沟通」也必须走客观停招分支（标停招 + jobClosed=true + skipped=true），绝不按继续沟通跳过，也不得触发详情刷新
        ZhilianService svc2 = mock(ZhilianService.class);
        when(svc2.markZhilianJobClosedWithoutTouchingUpdatedAt(603L)).thenReturn(true);
        Page closedPage = mock(Page.class);
        when(closedPage.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC603.htm");
        when(closedPage.locator(anyString())).thenReturn(empty);
        when(closedPage.evaluate(anyString())).thenReturn("抱歉，该职位已下线或停止招聘");
        when(closedPage.locator(ZhiLian.CONTINUE_CHAT_SELECTOR)).thenReturn(continueChat);

        ZhiLian worker2 = new ZhiLian(svc2);
        worker2.setPage(closedPage);
        worker2.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity closedJob = applicationJob();
        closedJob.setId(603L);
        closedJob.setJobLink("https://www.zhaopin.com/jobdetail/CC603.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res2 = worker2.deliverSingleJob(closedJob);
            assertFalse(res2.success());
            assertFalse(res2.alreadyApplied());
            assertTrue(res2.jobClosed(), "已下线岗位必须明确返回 jobClosed=true");
            assertTrue(res2.skipped(), "已确认停招的岗位应标记 skipped=true 避免批量队列连续 2 岗误熔断");
            assertFalse(res2.message().contains("继续沟通"), "已下线岗位不得误报为继续沟通");
        }
        verify(svc2, times(1)).markZhilianJobClosedWithoutTouchingUpdatedAt(603L);
        verify(svc2, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any());
        verify(svc2, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(svc2, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(svc2, never()).recordDeliverAttempt();
    }

    @Test
    void continueChatSkipRecordsSanitizedDiagnosticEventWithoutLeakingBusinessInfo() throws Exception {
        ZhilianService svc = mock(ZhilianService.class);
        when(svc.findPeerDeliveredRelation(eq(609L), eq("张私密HR"), eq("机密科技有限公司")))
                .thenReturn(new ZhilianService.PeerDeliveredRelation(true, true));
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC609.htm?refcode=secretToken");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.evaluate(anyString())).thenAnswer(inv -> {
            String js = inv.getArgument(0, String.class);
            if (js != null && js.contains("actions:")) {
                return java.util.Map.of("actions", "A.summary-planes__prechat[VP]=继续沟通", "dialogs", "");
            }
            return "岗位正文";
        });
        Locator continueChat = visibleLocator("继续沟通", "summary-planes__prechat");
        when(continueChat.locator(anyString())).thenReturn(empty);
        when(page.locator(ZhiLian.CONTINUE_CHAT_SELECTOR)).thenReturn(continueChat);

        var diag = new com.zeqi.application.diagnostics.BrowserDiagnosticsService();
        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        worker.setDiagnosticsServiceForTest(diag);

        ZhilianJobDataEntity job = applicationJob();
        job.setId(609L);
        job.setJobTitle("绝密架构师岗");
        job.setCompanyName("机密科技有限公司");
        job.setHrName("张私密HR");
        job.setJobLink("https://www.zhaopin.com/jobdetail/CC609.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
            assertTrue(res.skipped());
        }

        verifyNoInteractions(svc);
        assertEquals(0, diag.getEventCount());
        diag.setMode(com.zeqi.application.diagnostics.DiagnosticMode.DETAILED);
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            assertTrue(worker.deliverSingleJob(job).skipped());
        }
        var events = diag.getRecentEvents(5);
        assertEquals(1, events.size());
        var ev = events.get(0);
        assertEquals("ZHILIAN_APPLY_CONTINUE_CHAT_SKIP", ev.code());
        assertEquals(true, ev.meta().get("sameHrDeliveredInDb"));
        assertEquals(true, ev.meta().get("sameCompDeliveredInDb"));
        assertEquals("www.zhaopin.com/jobdetail/{id}", ev.meta().get("urlPattern"));
        String serialized = ev.toString();
        assertFalse(serialized.contains("机密科技有限公司"), serialized);
        assertFalse(serialized.contains("张私密HR"), serialized);
        assertFalse(serialized.contains("绝密架构师岗"), serialized);
        assertFalse(serialized.contains("secretToken"), serialized);
    }

    @Test
    void unconfirmedAutoDeliveryStopsRemainingKeywordsInExecute() {
        ZhilianService svc = mock(ZhilianService.class);
        when(svc.reserveDeliverAttempt(anyLong())).thenReturn(true);
        ZhilianJobDataEntity saved = new ZhilianJobDataEntity();
        saved.setId(701L);
        saved.setJobId("CC701");
        saved.setJobTitle("后端开发");
        saved.setCompanyName("测试公司");
        saved.setDeliveryStatus("未投递");
        when(svc.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new ZhilianService.UpsertObservationResult(saved, true, false, null));

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        AtomicReference<String> currentUrl = new AtomicReference<>("");
        when(page.url()).thenAnswer(inv -> currentUrl.get());
        when(page.navigate(anyString(), any())).thenAnswer(inv -> {
            currentUrl.set(inv.getArgument(0, String.class));
            return null;
        });

        Locator card = visibleLocator("后端开发", "job-card");
        when(card.locator(anyString())).thenReturn(empty);
        when(card.getAttribute("data-job-id")).thenReturn("CC701");
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(card.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);
        when(page.locator(".job-list-panel > .job-card")).thenReturn(card);
        when(page.locator(argThat(s -> s != null && s.contains("data-job-id='CC701'")))).thenReturn(card);

        Locator panel = visibleLocator("后端开发", "job-detail-panel");
        when(panel.locator(anyString())).thenReturn(empty);
        when(panel.getAttribute("data-job-id")).thenReturn("CC701");
        Locator applyBtn = visibleLocator("立即投递", "a-job-apply-button");
        ElementHandle applyHandle = mock(ElementHandle.class);
        when(applyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(applyHandle);
        when(applyHandle.textContent()).thenReturn("立即投递");
        when(applyHandle.evaluate(anyString(), eq(ZhiLian.DETAIL_ACTION_SELECTOR))).thenReturn(true);
        when(panel.locator(ZhiLian.DETAIL_ACTION_SELECTOR)).thenReturn(applyBtn);
        when(page.locator(".job-detail-panel:visible")).thenReturn(panel);

        when(page.evaluate(anyString())).thenAnswer(inv -> {
            String js = inv.getArgument(0, String.class);
            if (js != null && js.contains("__INITIAL_STATE__") && js.contains("JSON.stringify")) {
                return "{\"data\":{\"list\":[{\"number\":\"CC701\",\"name\":\"后端开发\",\"companyName\":\"测试公司\",\"positionURL\":\"https://www.zhaopin.com/jobdetail/CC701.htm\"}],\"count\":1,\"isEndPage\":1}}";
            }
            return "";
        });

        ZhilianConfig cfg = new ZhilianConfig();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java", "Go"));
        cfg.setFullMaxScan(1);
        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(cfg);
        worker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.RunSummary summary = worker.execute(ZhiLian.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary.stoppedByUser(), "首个关键词投递待核对后应立即停止整轮自动投递");
        }
        verify(page, times(1)).navigate(anyString(), any());
        verify(applyHandle, times(1)).click(any(ElementHandle.ClickOptions.class));
        verify(svc, never()).markDeliveredById(anyLong());
    }

    @Test
    void legacyListPostClickExceptionStopsRemainingKeywords() {
        ZhilianService svc = mock(ZhilianService.class);
        when(svc.reserveDeliverAttempt(anyLong())).thenReturn(true);
        ZhilianJobDataEntity saved = new ZhilianJobDataEntity();
        saved.setId(702L);
        saved.setJobId("CC702");
        saved.setJobTitle("测试开发");
        saved.setCompanyName("旧版列表公司");
        saved.setJobDescription("已有完整岗位描述，无需补抓详情页");
        saved.setDeliveryStatus("未投递");
        when(svc.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new ZhilianService.UpsertObservationResult(saved, true, false, null));

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        AtomicReference<String> currentUrl = new AtomicReference<>("");
        when(page.url()).thenAnswer(inv -> currentUrl.get());
        when(page.navigate(anyString(), any())).thenAnswer(inv -> {
            String target = inv.getArgument(0, String.class);
            // 模拟落地旧版 /sou/ 翻页布局
            currentUrl.set(target.replace("/jobs/", "/sou/").replace("/sou/sou/", "/sou/"));
            return null;
        });

        Locator legacyCard = visibleLocator("测试开发", "joblist-box__item");
        when(legacyCard.locator(anyString())).thenReturn(empty);
        Locator titleEl = visibleLocator("测试开发", "jobinfo__name");
        when(titleEl.getAttribute("href")).thenReturn("https://www.zhaopin.com/jobdetail/CC702.htm");
        when(legacyCard.locator("a.jobinfo__name")).thenReturn(titleEl);
        Locator compEl = visibleLocator("旧版列表公司", "companyinfo__name");
        when(legacyCard.locator("a.companyinfo__name, div.companyinfo__name")).thenReturn(compEl);
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(legacyCard.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);
        Locator applyBtn = visibleLocator("立即申请", "collect-and-apply__btn");
        ElementHandle applyHandle = mock(ElementHandle.class);
        when(applyHandle.textContent()).thenReturn("立即申请");
        when(applyHandle.evaluate(anyString())).thenReturn(true);
        doThrow(new RuntimeException("click detached after submit"))
                .when(applyHandle).click(any(ElementHandle.ClickOptions.class));
        when(applyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(applyHandle);
        when(legacyCard.locator("button.collect-and-apply__btn")).thenReturn(applyBtn);

        when(page.locator("div.joblist-box__item")).thenReturn(legacyCard);
        when(page.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-zhilian-card='")))).thenReturn(legacyCard);
        when(page.evaluate(anyString())).thenReturn("");

        ZhilianConfig cfg = new ZhilianConfig();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java", "Go"));
        cfg.setFullMaxScan(1);
        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(cfg);
        worker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.RunSummary summary = worker.execute(ZhiLian.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary.stoppedByUser(), "旧版列表点击申请后抛出异常必须立即停止后续自动投递");
        }
        verify(page, times(1)).navigate(anyString(), any());
        verify(applyHandle, times(1)).click(any(ElementHandle.ClickOptions.class));
        verify(applyBtn, never()).click();
        verify(svc, never()).markDeliveredById(anyLong());
    }

    @Test
    void legacyListResolvesReorderedCardByJobIdAndRejectsShiftedOrNonApplyButtons() {
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 卡片 0 为重排后插入的推荐岗位 CC999，原岗位 CC701 已移至下标 1；卡片 2 属性与链接冲突应被拒绝
        Locator cardB = visibleLocator("推荐岗", "joblist-box__item");
        when(cardB.locator(anyString())).thenReturn(empty);
        Locator linkB = visibleLocator("推荐岗", "jobinfo__name");
        when(linkB.getAttribute("href")).thenReturn("https://www.zhaopin.com/jobdetail/CC999.htm");
        when(cardB.locator("a.jobinfo__name")).thenReturn(linkB);

        Locator cardA = visibleLocator("目标岗", "joblist-box__item");
        when(cardA.locator(anyString())).thenReturn(empty);
        Locator linkA = visibleLocator("目标岗", "jobinfo__name");
        when(linkA.getAttribute("href")).thenReturn("https://www.zhaopin.com/jobdetail/CC701.htm");
        when(cardA.locator("a.jobinfo__name")).thenReturn(linkA);

        Locator conflictedCard = visibleLocator("冲突岗", "joblist-box__item");
        when(conflictedCard.locator(anyString())).thenReturn(empty);
        when(conflictedCard.getAttribute("data-job-id")).thenReturn("CC703");
        Locator linkConflict = visibleLocator("冲突岗", "jobinfo__name");
        when(linkConflict.getAttribute("href")).thenReturn("https://www.zhaopin.com/jobdetail/CC704.htm");
        when(conflictedCard.locator("a.jobinfo__name")).thenReturn(linkConflict);

        Locator cards = mock(Locator.class);
        when(cards.count()).thenReturn(3);
        when(cards.nth(0)).thenReturn(cardB);
        when(cards.nth(1)).thenReturn(cardA);
        when(cards.nth(2)).thenReturn(conflictedCard);
        when(page.locator("div.joblist-box__item")).thenReturn(cards);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        assertSame(cardA, worker.resolveVerifiedLegacyCardForJob(0, "CC701"),
                "旧版列表发生重排后，必须按稳定 jobId 重新定位目标卡片而非盲点原下标 0");
        assertNull(worker.resolveVerifiedLegacyCardForJob(0, "CC888"),
                "页面不存在目标 jobId 时必须返回 null");
        assertNull(worker.extractLegacyCardJobId(conflictedCard),
                "旧版卡片属性与标题链接 jobId 冲突时必须判冲突返回 null");
        assertNull(worker.resolveVerifiedLegacyCardForJob(2, "CC703"));
    }

    @Test
    void live2026SplitPaneMatchesViewMoreOutsideSummaryAndTextFallbackPrefersInnerNodes() {
        ZhilianService svc = mock(ZhilianService.class);
        when(svc.reserveDeliverAttempt(anyLong())).thenReturn(true);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.zhaopin.com/jobs/?jl=530&kw=Java");
        when(page.locator(anyString())).thenReturn(empty);

        // 1. 2026-12-15 现网分栏（含代招场景）：卡片/面板/summary 均无 data-job-id，唯一 jobId 在 summary 外的 a.job-detail-view-more
        Locator cardTitle = visibleLocator("Java开发", "job-card__title-clamp");
        Locator cardCompany = visibleLocator("某人力外包公司", "job-card__company-name");
        Locator card = visibleLocator("Java开发 某人力外包公司", "job-card");
        when(card.locator(anyString())).thenReturn(empty);
        when(card.locator(".job-card__title-clamp")).thenReturn(cardTitle);
        when(card.locator("a.job-card__company-name")).thenReturn(cardCompany);
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(card.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);
        when(page.locator(".job-list-panel > .job-card")).thenReturn(card);

        Locator panelTitle = visibleLocator("Java开发 1.2-1.9万", "job-detail-summary__title");
        Locator panelTitleText = visibleLocator("Java开发", "job-detail-summary__title-text");
        Locator panelCompany = visibleLocator("客户公司：真实雇主 / 20-99人", "job-detail-summary__company");
        Locator panelCompanyName = visibleLocator("客户公司：真实雇主", "job-detail-summary__company-name");
        Locator panel = visibleLocator("Java开发 1.2-1.9万 客户公司：真实雇主", "job-detail-panel");
        when(panel.locator(anyString())).thenReturn(empty);
        Locator summary = visibleLocator("Java开发 1.2-1.9万", "job-detail-summary");
        when(summary.locator(anyString())).thenReturn(empty);
        when(panel.locator(".job-detail-summary")).thenReturn(summary);
        when(panel.locator(".job-detail-summary__title")).thenReturn(panelTitle);
        when(panel.locator(".job-detail-summary__title-text")).thenReturn(panelTitleText);
        when(panel.locator(".job-detail-summary__company")).thenReturn(panelCompany);
        when(panel.locator(".job-detail-summary__company-name")).thenReturn(panelCompanyName);

        AtomicReference<String> viewMoreHref = new AtomicReference<>("https://www.zhaopin.com/jobdetail/CC_PREV_JOB.htm");
        Locator viewMore = visibleLocator("查看更多职位信息", "job-detail-view-more");
        when(viewMore.getAttribute("href")).thenAnswer(inv -> viewMoreHref.get());
        when(panel.locator(ZhiLian.MODERN_DETAIL_LINK_SELECTOR)).thenReturn(viewMore);

        // 模拟点击左卡后右栏异步延迟切换为目标 jobId，点击立即投递后原位变为「继续沟通」
        java.util.concurrent.atomic.AtomicInteger polls = new java.util.concurrent.atomic.AtomicInteger(0);
        doAnswer(inv -> {
            if (polls.incrementAndGet() >= 1) {
                viewMoreHref.set("https://www.zhaopin.com/jobdetail/CCL20261215J01.htm?refcode=4019");
            }
            return null;
        }).when(page).waitForTimeout(250);

        AtomicBoolean applied = new AtomicBoolean(false);
        Locator applyBtn = visibleLocator("立即投递", "a-button job-detail-summary__apply a--bordered a--filled");
        ElementHandle applyHandle = mock(ElementHandle.class);
        when(applyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(applyHandle);
        when(applyHandle.textContent()).thenAnswer(inv -> applied.get() ? "继续沟通" : "立即投递");
        when(applyHandle.evaluate(anyString(), eq(ZhiLian.DETAIL_ACTION_SELECTOR))).thenReturn(true);
        doAnswer(inv -> {
            applied.set(true);
            return null;
        }).when(applyHandle).click(any(ElementHandle.ClickOptions.class));
        when(panel.locator(ZhiLian.DETAIL_ACTION_SELECTOR)).thenReturn(applyBtn);
        when(page.locator(".job-detail-panel:visible")).thenReturn(panel);

        ZhilianJobDataEntity agencyJob = new ZhilianJobDataEntity();
        agencyJob.setId(2026L);
        agencyJob.setJobId("CCL20261215J01");
        agencyJob.setJobTitle("Java开发");
        agencyJob.setCompanyName("某人力外包公司");
        agencyJob.setDeliveryStatus("未投递");

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ReflectionTestUtils.invokeMethod(worker, "tryDeliverOnModernSplitPane", agencyJob);
        }
        verify(cardHandle).click(any(ElementHandle.ClickOptions.class));
        verify(applyHandle).click(any(ElementHandle.ClickOptions.class));
        verify(svc).markDeliveredById(2026L);

        // 2. summary 与 panel 外链 ID 冲突时必须 fail-closed 返回 false
        Locator conflictingSummaryLink = visibleLocator("旧摘要链", "");
        when(conflictingSummaryLink.getAttribute("href")).thenReturn("https://www.zhaopin.com/jobdetail/CC_CONFLICT.htm");
        when(summary.locator(anyString())).thenReturn(conflictingSummaryLink);
        assertFalse(worker.matchesModernDetail(panel, agencyJob), "摘要链接与右栏 view-more 链接冲突时必须拒绝匹配");
        when(summary.locator(anyString())).thenReturn(empty);

        // 3. 无 jobId 链接时文本兜底必须优先读 .job-detail-summary__title-text 与 .job-detail-summary__company-name（避免被薪资与 meta 污染）
        Locator matchingCompanyName = visibleLocator("某人力外包公司", "job-detail-summary__company-name");
        when(panel.locator(ZhiLian.MODERN_DETAIL_LINK_SELECTOR)).thenReturn(empty);
        when(panel.locator(".job-detail-summary__company-name")).thenReturn(matchingCompanyName);
        ZhilianJobDataEntity unkeyedJob = new ZhilianJobDataEntity();
        unkeyedJob.setJobTitle("Java开发");
        unkeyedJob.setCompanyName("某人力外包公司");
        assertTrue(worker.matchesModernDetail(panel, unkeyedJob),
                "无 jobId 时应通过纯标题子节点与纯公司名子节点匹配，而非被父容器薪资/meta 破坏");
    }

    @Test
    void detailBudgetRescanValidatesRedirectedJobAndChecksBeyondTwentyLinks() {
        ZhilianService svc = mock(ZhilianService.class);
        when(svc.reserveDetailAttempt(anyInt())).thenReturn(true);

        Page mainPage = mock(Page.class);
        com.microsoft.playwright.BrowserContext ctx = mock(com.microsoft.playwright.BrowserContext.class);
        Page detailPage = mock(Page.class);
        Locator empty = emptyLocator();
        when(mainPage.context()).thenReturn(ctx);
        when(ctx.newPage()).thenReturn(detailPage);
        when(detailPage.locator(anyString())).thenReturn(empty);
        when(detailPage.evaluate(anyString())).thenReturn("");
        // 1. #7：请求岗位 CC100，但落地页跳转到其他岗位 CC999 -> 绝不能写入 JD 覆盖原岗位
        when(detailPage.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC999.htm");
        Locator otherJd = visibleLocator("这是其他岗位的完整描述内容，绝对不能覆盖原岗位的 JD 描述。", "describtion");
        when(detailPage.locator(".describtion-card__detail-content")).thenReturn(otherJd);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(mainPage);
        ZhilianConfig cfg = new ZhilianConfig();
        cfg.setMonitorDailyDetailLimit(50);
        cfg.setFullDetailClickLimit(10);
        worker.setConfig(cfg);

        ZhilianJobDataEntity job = new ZhilianJobDataEntity();
        job.setId(88L);
        job.setJobId("CC100");
        job.setJobLink("https://www.zhaopin.com/jobdetail/CC100.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ReflectionTestUtils.invokeMethod(worker, "fetchDetailsWithinBudget", java.util.List.of(job));
        }
        verify(svc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any());
        verify(svc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(svc, times(1)).touchDetailAttempted(88L);

        // 2. P2-10：超过 20 个岗位链接后的第 21 个冲突链接仍必须被检出
        Locator links = mock(Locator.class);
        Locator okLink = mock(Locator.class);
        when(okLink.getAttribute("href")).thenReturn("https://www.zhaopin.com/jobdetail/CC100.htm");
        Locator conflictLink = mock(Locator.class);
        when(conflictLink.getAttribute("href")).thenReturn("https://www.zhaopin.com/jobdetail/CC999.htm");
        when(links.count()).thenReturn(21);
        for (int i = 0; i < 20; i++) {
            when(links.nth(i)).thenReturn(okLink);
        }
        when(links.nth(20)).thenReturn(conflictLink);
        String[] state = new String[2];
        Boolean merged = ReflectionTestUtils.invokeMethod(worker, "mergeJobLinks", links, state);
        assertEquals(Boolean.FALSE, merged, "第 21 个链接出现不同 jobId 时必须判定冲突返回 false");

        // 3. >200 个岗位链接必须 fail-closed 返回 false（防止超上限截断漏检）
        Locator hugeLinks = mock(Locator.class);
        when(hugeLinks.count()).thenReturn(201);
        assertEquals(Boolean.FALSE, ReflectionTestUtils.invokeMethod(worker, "mergeJobLinks", hugeLinks, new String[2]),
                "链接数量超过 200 安全上限时必须 fail-closed 返回 false");
    }

    @Test
    void detailClosedCheckIgnoresJdConditionalTextAndTracksClosedRowIdsAndRechecksIdentityBeforeWrite() {
        // 1. 复现审查阻断项 #1：JD 中“本岗位正在招聘，招满后停止招聘。”绝不可误判停招；明确停招文案必须命中
        assertFalse(ZhiLian.isClosedOrPausedJobText("本岗位正在招聘，招满后停止招聘。"),
                "JD 条件性描述绝不可误判为已停招");
        assertTrue(ZhiLian.isClosedOrPausedJobText("抱歉，该职位已下线或停止招聘"));
        assertTrue(ZhiLian.isClosedOrPausedJobText("该岗位已暂停招聘"));

        // 存在可见可用「立即投递」按钮时，即使 evaluate 返回杂项文本也直接短路返回 false
        ZhilianService svc = mock(ZhilianService.class);
        Page openPage = mock(Page.class);
        Locator empty = emptyLocator();
        when(openPage.locator(anyString())).thenReturn(empty);
        Locator applyBtn = visibleLocator("立即投递", "a-job-apply-button");
        when(openPage.locator(ZhiLian.DETAIL_ACTION_SELECTOR)).thenReturn(applyBtn);
        when(openPage.evaluate(anyString())).thenReturn("该职位已停止招聘");
        ZhiLian worker = new ZhiLian(svc);
        assertFalse(worker.isDetailJobClosedOnPage(openPage),
                "存在正常可见可用「立即投递」按钮的岗位绝不可被误判为停招");

        // 2. 审查阻断项 #2：详情补抓确认停招时返回 closedRowIds 并落库停招（供旧版列表跳过投递）
        when(svc.reserveDetailAttempt(anyInt())).thenReturn(true);
        Page mainPage = mock(Page.class);
        com.microsoft.playwright.BrowserContext ctx = mock(com.microsoft.playwright.BrowserContext.class);
        Page closedDetailPage = mock(Page.class);
        when(mainPage.context()).thenReturn(ctx);
        when(ctx.newPage()).thenReturn(closedDetailPage);
        when(closedDetailPage.locator(anyString())).thenReturn(empty);
        when(closedDetailPage.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC555.htm");
        when(closedDetailPage.evaluate(anyString())).thenReturn("该职位已停止招聘");

        worker.setPage(mainPage);
        ZhilianConfig cfg = new ZhilianConfig();
        cfg.setMonitorDailyDetailLimit(50);
        cfg.setFullDetailClickLimit(10);
        worker.setConfig(cfg);

        ZhilianJobDataEntity closedJob = new ZhilianJobDataEntity();
        closedJob.setId(555L);
        closedJob.setJobId("CC555");
        closedJob.setJobLink("https://www.zhaopin.com/jobdetail/CC555.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            @SuppressWarnings("unchecked")
            java.util.Set<Long> closedIds = ReflectionTestUtils.invokeMethod(
                    worker, "fetchDetailsWithinBudget", java.util.List.of(closedJob));
            assertNotNull(closedIds);
            assertTrue(closedIds.contains(555L), "本轮详情确认停招的岗位行 ID 必须返回给旧版自动投递链路做强制跳过");
        }
        verify(svc, times(1)).markZhilianJobClosedWithoutTouchingUpdatedAt(555L);

        // 3. 审查阻断项 #4：详情提取过程中 URL 跳转到另一岗位 -> 写库前二次核验拦截 updateDetailFields
        ZhilianService svcRedirect = mock(ZhilianService.class);
        when(svcRedirect.reserveDetailAttempt(anyInt())).thenReturn(true);
        Page redirectPage = mock(Page.class);
        when(redirectPage.locator(anyString())).thenReturn(empty);
        when(redirectPage.evaluate(anyString())).thenReturn("");
        // 首次 matchesRequestedJob 为 CC777，提取 JD 时页面已跳到 CC888
        AtomicReference<String> detailUrl = new AtomicReference<>("https://www.zhaopin.com/jobdetail/CC777.htm");
        when(redirectPage.url()).thenAnswer(inv -> detailUrl.get());
        Locator jdLoc = mock(Locator.class);
        when(jdLoc.count()).thenReturn(1);
        when(jdLoc.first()).thenReturn(jdLoc);
        when(jdLoc.textContent()).thenAnswer(inv -> {
            detailUrl.set("https://www.zhaopin.com/jobdetail/CC888.htm");
            return "这是一段在提取期间页面跳转后的另一岗位完整职位描述内容，绝不可写入原岗位。";
        });
        when(redirectPage.locator(".describtion-card__detail-content")).thenReturn(jdLoc);
        when(ctx.newPage()).thenReturn(redirectPage);

        ZhiLian redirectWorker = new ZhiLian(svcRedirect);
        redirectWorker.setPage(mainPage);
        redirectWorker.setConfig(cfg);
        ZhilianJobDataEntity job777 = new ZhilianJobDataEntity();
        job777.setId(777L);
        job777.setJobId("CC777");
        job777.setJobLink("https://www.zhaopin.com/jobdetail/CC777.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ReflectionTestUtils.invokeMethod(redirectWorker, "fetchDetailsWithinBudget", java.util.List.of(job777));
        }
        verify(svcRedirect, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any());
        verify(svcRedirect, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(svcRedirect, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void closedJobWithRetainedJdNeverRevivesActiveAnd404DoesNotMarkClosed() throws Exception {
        // 1. 现网失效胶囊「ⓘ 该职位已失效，看看其他机会吧」且保留完整 JD：必须先判停招再短路，绝不调用 updateDetailFields 反向刷活
        assertTrue(ZhiLian.isClosedOrPausedJobText("ⓘ 该职位已失效，看看其他机会吧"));

        ZhilianService closedSvc = mock(ZhilianService.class);
        when(closedSvc.markZhilianJobClosedWithoutTouchingUpdatedAt(881L)).thenReturn(true);
        Page closedPage = mock(Page.class);
        Locator empty = emptyLocator();
        Locator jdLoc = mock(Locator.class);
        when(jdLoc.count()).thenReturn(1);
        when(jdLoc.first()).thenReturn(jdLoc);
        when(jdLoc.textContent()).thenReturn("工作职责：负责 Linux 服务器与 K8s 集群日常运维保障与监控体系建设。");
        when(closedPage.url()).thenReturn("https://www.zhaopin.com/jobdetail/CCL8810000001J90000000011.htm");
        when(closedPage.locator(anyString())).thenReturn(empty);
        when(closedPage.locator(".describtion-card__detail-content")).thenReturn(jdLoc);
        when(closedPage.evaluate(anyString())).thenAnswer(inv -> {
            String js = inv.getArgument(0, String.class);
            if (js != null && js.contains("啊哦，页面不小心走丢了")) return false;
            return "__ZHILIAN_INVALID_DOM__";
        });

        ZhiLian worker = new ZhiLian(closedSvc);
        worker.setPage(closedPage);
        worker.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity expiredJob = applicationJob();
        expiredJob.setId(881L);
        expiredJob.setJobId("CCL8810000001J90000000011");
        expiredJob.setJobLink("https://www.zhaopin.com/jobdetail/CCL8810000001J90000000011.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(expiredJob);
            assertFalse(res.success());
            assertTrue(res.jobClosed());
            assertTrue(res.skipped());
        }
        verify(closedSvc, times(1)).markZhilianJobClosedWithoutTouchingUpdatedAt(881L);
        verify(closedSvc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any());
        verify(closedSvc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(closedSvc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());

        // 2. 404 页面（「啊哦，页面不小心走丢了…」）：既不可误标停招，也不可反向刷新详情
        ZhilianService notFoundSvc = mock(ZhilianService.class);
        Page page404 = mock(Page.class);
        when(page404.url()).thenReturn("https://www.zhaopin.com/jobdetail/CCL8820000001J90000000012.htm");
        when(page404.locator(anyString())).thenReturn(empty);
        when(page404.evaluate(anyString())).thenAnswer(inv -> {
            String js = inv.getArgument(0, String.class);
            if (js != null && js.contains("啊哦，页面不小心走丢了")) return true;
            return "";
        });

        ZhiLian worker404 = new ZhiLian(notFoundSvc);
        worker404.setPage(page404);
        worker404.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity job404 = applicationJob();
        job404.setId(882L);
        job404.setJobId("CCL8820000001J90000000012");
        job404.setJobLink("https://www.zhaopin.com/jobdetail/CCL8820000001J90000000012.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker404.deliverSingleJob(job404);
            assertFalse(res.success());
            assertFalse(res.jobClosed(), "404 页面不能直接等同于客观停招");
            assertTrue(res.message().contains("404"));
        }
        verify(notFoundSvc, never()).markZhilianJobClosedWithoutTouchingUpdatedAt(anyLong());
        verify(notFoundSvc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any());
        verify(notFoundSvc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(notFoundSvc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void autoDeliverGuardEnforcesGlobalBlacklistAndEnabledTrackRedlines() {
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        com.zeqi.application.service.BossService bossSvc = mock(com.zeqi.application.service.BossService.class);
        when(bossSvc.getBlackCompanies()).thenReturn(java.util.Set.of("人力资源"));
        when(bossSvc.getBlackJobs()).thenReturn(java.util.Set.of("电销"));
        when(bossSvc.getBlackJobContents()).thenReturn(java.util.Set.of("招转培"));
        when(bossSvc.getBlackRecruiters()).thenReturn(java.util.Set.of("李代招"));

        ZhiLian worker = new ZhiLian(zhilianSvc);
        worker.setConfig(new ZhilianConfig());
        worker.setBossService(bossSvc);
        worker.setActiveTrackProfile(com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto.builder()
                .hardVetoRules(com.zeqi.application.scoring.dto.ScoringModels.HardVetoRules.builder()
                        .vetoOutsource(true)
                        .vetoHeadhunter(true)
                        .build())
                .build());
        worker.prepare();

        ZhilianJobDataEntity hrAgency = new ZhilianJobDataEntity();
        hrAgency.setCompanyName("某某人力资源服务有限公司");
        hrAgency.setJobTitle("客服专员");
        assertFalse(worker.evaluateAutoDeliverBlockReasons(hrAgency).isEmpty(), "公司黑名单必须拦截智联自动投递");

        ZhilianJobDataEntity scamContent = new ZhilianJobDataEntity();
        scamContent.setCompanyName("某普通公司");
        scamContent.setJobTitle("Java实习生");
        scamContent.setJobDescription("入职前需签署招转培协议");
        assertFalse(worker.evaluateAutoDeliverBlockReasons(scamContent).isEmpty(), "正文黑名单必须拦截智联自动投递");

        ZhilianJobDataEntity recruiterHit = new ZhilianJobDataEntity();
        recruiterHit.setCompanyName("某普通公司");
        recruiterHit.setJobTitle("后端开发");
        recruiterHit.setHrName("李代招");
        assertFalse(worker.evaluateAutoDeliverBlockReasons(recruiterHit).isEmpty(), "HR 姓名黑名单必须拦截智联自动投递");

        ZhilianJobDataEntity proxyJob = new ZhilianJobDataEntity();
        proxyJob.setCompanyName("某科技公司");
        proxyJob.setJobTitle("银行代招Java开发");
        proxyJob.setJobDescription("受银行委托代招，人才派遣用工");
        assertEquals(2, worker.evaluateAutoDeliverBlockReasons(proxyJob).size(), "开启外包与猎头代招红线时自动投递应跳过");

        ZhilianJobDataEntity cleanJob = new ZhilianJobDataEntity();
        cleanJob.setCompanyName("某自研科技公司");
        cleanJob.setJobTitle("Java后端工程师");
        cleanJob.setJobDescription("企业直招，非外包，非代招，无招转培");
        cleanJob.setHrName("王经理");
        cleanJob.setHrTitle("技术负责人");
        assertTrue(worker.evaluateAutoDeliverBlockReasons(cleanJob).isEmpty(), "合规直招岗位应正常放行");

        // 缺失正文且启用正文黑名单时暂缓自动投递（防止先投后抓详情导致漏检）
        ZhilianJobDataEntity missingJdJob = new ZhilianJobDataEntity();
        missingJdJob.setCompanyName("某普通公司");
        missingJdJob.setJobTitle("Java开发");
        missingJdJob.setJobDescription("");
        assertTrue(worker.evaluateAutoDeliverBlockReasons(missingJdJob).stream()
                        .anyMatch(r -> r.contains("岗位正文尚未获取")),
                "缺失正文且存在正文黑名单/红线时必须暂缓智联自动投递");
    }

    @Test
    void blacklistReadFailureFailsClosedAndMidScanAdditionTakesEffectImmediately() {
        // 1. 任意一类黑名单读取异常时，绝不能清空放行，必须降级纯采集并拦截全部自动投递且只提示一次
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        com.zeqi.application.service.BossService failingBoss = mock(com.zeqi.application.service.BossService.class);
        when(failingBoss.getBlackCompanies()).thenReturn(java.util.Set.of("现东家科技"));
        when(failingBoss.getBlackJobs()).thenReturn(java.util.Set.of());
        when(failingBoss.getBlackJobContents()).thenReturn(java.util.Set.of());
        when(failingBoss.getBlackRecruiters()).thenThrow(new RuntimeException("sqlite read error"));

        java.util.List<String> notices = new java.util.ArrayList<>();
        ZhiLian failingWorker = new ZhiLian(zhilianSvc);
        failingWorker.setConfig(new ZhilianConfig());
        failingWorker.setBossService(failingBoss);
        failingWorker.setProgressCallback((msg, cur, tot) -> notices.add(msg));
        failingWorker.prepare();

        assertTrue(failingWorker.isBlacklistUnavailable(), "黑名单读取失败必须置位降级标记");
        assertEquals(1, notices.size(), "降级提示应立即通知用户一次");
        ZhilianJobDataEntity employerJob = new ZhilianJobDataEntity();
        employerJob.setCompanyName("现东家科技有限公司");
        employerJob.setJobTitle("后端研发");
        employerJob.setJobDescription("正常岗位说明");
        java.util.List<String> failClosedReasons = failingWorker.evaluateAutoDeliverBlockReasons(employerJob);
        assertTrue(failClosedReasons.stream().anyMatch(r -> r.contains("全局黑名单读取失败")),
                "读取异常后必须 fail-closed 暂停自动投递，绝不可放行现东家: " + failClosedReasons);
        assertEquals(1, notices.size(), "后续重复判定不应刷屏重复发送降级提示");

        // 2. 扫描中途新增黑名单无需重启扫描，下一次自动投递校验立即生效
        AtomicBoolean midScanAdded = new AtomicBoolean(false);
        com.zeqi.application.service.BossService liveBoss = mock(com.zeqi.application.service.BossService.class);
        when(liveBoss.getBlackCompanies()).thenAnswer(inv -> midScanAdded.get() ? java.util.Set.of("现东家科技") : java.util.Set.of());
        when(liveBoss.getBlackJobs()).thenReturn(java.util.Set.of());
        when(liveBoss.getBlackJobContents()).thenReturn(java.util.Set.of());
        when(liveBoss.getBlackRecruiters()).thenReturn(java.util.Set.of());

        ZhiLian liveWorker = new ZhiLian(zhilianSvc);
        liveWorker.setConfig(new ZhilianConfig());
        liveWorker.setBossService(liveBoss);
        liveWorker.prepare();

        assertTrue(liveWorker.evaluateAutoDeliverBlockReasons(employerJob).isEmpty(), "新增前应放行");
        midScanAdded.set(true);
        java.util.List<String> immediateBlocks = liveWorker.evaluateAutoDeliverBlockReasons(employerJob);
        assertTrue(immediateBlocks.stream().anyMatch(r -> r.contains("命中公司黑名单")),
                "扫描中途新增屏蔽公司必须在下一次投递前立即拦截: " + immediateBlocks);
    }

    @Test
    void zhilianSummaryOnlyIsDeferredAndFullDescAlwaysBeatsLongerSummary() {
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        com.zeqi.application.service.BossService bossSvc = mock(com.zeqi.application.service.BossService.class);
        when(bossSvc.getBlackCompanies()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobs()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobContents()).thenReturn(java.util.Set.of("招转培"));
        when(bossSvc.getBlackRecruiters()).thenReturn(java.util.Set.of());

        ZhiLian worker = new ZhiLian(zhilianSvc);
        worker.setConfig(new ZhilianConfig());
        worker.setBossService(bossSvc);
        worker.prepare();

        String apiJson = """
                {
                  "code": 200,
                  "data": {
                    "list": [
                      {
                        "number": "CC_EMPTY_1",
                        "name": "运营专员",
                        "companyName": "普通科技A",
                        "positionURL": "https://jobs.zhaopin.com/CC_EMPTY_1.htm"
                      },
                      {
                        "number": "CC_FULL_SCAM_2",
                        "name": "运营专员",
                        "companyName": "普通科技B",
                        "positionURL": "https://jobs.zhaopin.com/CC_FULL_SCAM_2.htm",
                        "jobDetailData": { "position": { "desc": { "description": "岗位要求：入职前须签署招转培协议。" } } }
                      },
                      {
                        "number": "CC_SUMMARY_ONLY_3",
                        "name": "运营专员",
                        "companyName": "普通科技C",
                        "positionURL": "https://jobs.zhaopin.com/CC_SUMMARY_ONLY_3.htm",
                        "jobSummary": "负责运营……"
                      },
                      {
                        "number": "CC_FULL_SHORTER_4",
                        "name": "运营专员",
                        "companyName": "普通科技D",
                        "positionURL": "https://jobs.zhaopin.com/CC_FULL_SHORTER_4.htm",
                        "jobSummary": "这里是平台拼接的一段非常长非常长的列表摘要描述用于介绍公司福利氛围和通勤路线等等信息超过完整正文长度",
                        "jobDetailData": { "position": { "desc": { "description": "须接受招转培" } } }
                      }
                    ]
                  }
                }
                """;

        var parsed = ZhiLian.parseSearchApiJson(apiJson);
        ZhilianJobDataEntity emptyJd = parsed.get("CC_EMPTY_1");
        ZhilianJobDataEntity fullScam = parsed.get("CC_FULL_SCAM_2");
        ZhilianJobDataEntity summaryOnly = parsed.get("CC_SUMMARY_ONLY_3");
        ZhilianJobDataEntity fullShorterThanSummary = parsed.get("CC_FULL_SHORTER_4");

        // 1. 正文为空 -> 暂缓自动投递
        assertTrue(worker.evaluateAutoDeliverBlockReasons(emptyJd).stream()
                .anyMatch(r -> r.contains("岗位正文尚未获取")));
        // 2. 完整正文含招转培 -> 准确拦截
        assertTrue(worker.evaluateAutoDeliverBlockReasons(fullScam).stream()
                .anyMatch(r -> r.contains("招转培")));
        // 3. 仅有列表摘要「负责运营……」 -> 标注 summaryOnly、允许进入详情补抓、且暂缓依赖正文的自动投递
        assertEquals(Boolean.TRUE, summaryOnly.getDescriptionSummaryOnly());
        assertTrue(ZhiLian.isEligibleForZhilianDetail(summaryOnly, false, false,
                java.time.LocalDateTime.now().minusHours(24), java.util.Set.of()),
                "仅拿到列表摘要的岗位必须允许进入详情补抓队列");
        assertTrue(worker.evaluateAutoDeliverBlockReasons(summaryOnly).stream()
                .anyMatch(r -> r.contains("岗位正文尚未获取")),
                "仅有列表摘要时绝不可误判为完整正文而放行自动投递");
        // 4. 完整正文短于摘要但含「须接受招转培」 -> 完整正文无条件优先，绝不被更长摘要覆盖，准确拦截
        assertEquals("须接受招转培", fullShorterThanSummary.getJobDescription());
        assertEquals(Boolean.FALSE, fullShorterThanSummary.getDescriptionSummaryOnly());
        assertTrue(worker.evaluateAutoDeliverBlockReasons(fullShorterThanSummary).stream()
                .anyMatch(r -> r.contains("招转培")),
                "完整正文即使短于列表摘要也必须优先保留并命中正文黑名单");
    }

    @Test
    void batchSingleDeliverRechecksGlobalBlacklistAfterEnrichingDetailWhileManualSinglePreservesUserChoice() {
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        com.zeqi.application.service.BossService bossSvc = mock(com.zeqi.application.service.BossService.class);
        when(bossSvc.getBlackCompanies()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobs()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobContents()).thenReturn(java.util.Set.of("招转培"));
        when(bossSvc.getBlackRecruiters()).thenReturn(java.util.Set.of());

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CCL8890000001J90000000099.htm");
        when(page.evaluate(anyString())).thenAnswer(inv -> {
            String js = inv.getArgument(0, String.class);
            if (js != null && js.contains("啊哦，页面不小心走丢了")) return false;
            return "";
        });

        Locator jdLoc = mock(Locator.class);
        when(jdLoc.count()).thenReturn(1);
        when(jdLoc.first()).thenReturn(jdLoc);
        when(jdLoc.textContent()).thenReturn("岗位入职须签署招转培协议，培训三个月后安排上岗。");
        when(page.locator(".describtion-card__detail-content")).thenReturn(jdLoc);

        Locator applyBtn = visibleLocator("立即投递", "a-button");
        ElementHandle applyHandle = bindAction(page, applyBtn);

        ZhilianJobDataEntity missingJdEntity = new ZhilianJobDataEntity();
        missingJdEntity.setId(889L);
        missingJdEntity.setJobId("CCL8890000001J90000000099");
        missingJdEntity.setJobTitle("Java实习生");
        missingJdEntity.setCompanyName("某普通公司");
        missingJdEntity.setJobLink("https://www.zhaopin.com/jobdetail/CCL8890000001J90000000099.htm");
        missingJdEntity.setDeliveryStatus("未投递");
        missingJdEntity.setJobDescription("");

        ZhiLian worker = new ZhiLian(zhilianSvc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        worker.setBossService(bossSvc);
        worker.prepare();

        // 1. 批量队列投递（enforceGlobalBlacklistGuard=true）：补抓详情后发现「招转培」必须跳过且绝不点击
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult batchRes = worker.deliverSingleJob(missingJdEntity, true);
            assertFalse(batchRes.success());
            assertTrue(batchRes.skipped(), "批量投递补抓正文命中黑名单必须返回 skipped=true 跳过而非报错熔断");
            assertTrue(batchRes.message().contains("招转培"));
        }
        verify(zhilianSvc, times(1)).updateDetailFields(eq(889L), contains("招转培"), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(zhilianSvc, never()).recordDeliverAttempt();
        verify(applyHandle, never()).click(any());

        // 2. 用户在单岗详情主动点「立即投递」（默认 enforceGlobalBlacklistGuard=false）：保留用户自主决定权
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            worker.deliverSingleJob(missingJdEntity);
        }
        verify(zhilianSvc, times(1)).recordDeliverAttempt();
        verify(applyHandle, times(1)).click(any(ElementHandle.ClickOptions.class));
    }

    @Test
    void batchSingleDeliverProtectsFreshJdOnDbWriteFailureAndSkipsWhenJdStillMissing() {
        // 场景 A：详情页提取到短正文「须接受招转培」，写库抛异常且库内回读返回更长旧摘要 -> 本次抓到的真实正文优先，依然拦截跳过
        ZhilianService zhilianSvc = mock(ZhilianService.class);
        doThrow(new RuntimeException("sqlite busy"))
                .when(zhilianSvc)
                .updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        ZhilianJobDataEntity staleDbRow = new ZhilianJobDataEntity();
        staleDbRow.setId(890L);
        staleDbRow.setJobId("CCL8900000001J90000000090");
        staleDbRow.setJobTitle("Java实习生");
        staleDbRow.setCompanyName("某普通公司");
        staleDbRow.setJobDescription("这是一段非常长非常长的数据库历史旧摘要用于描述公司福利和日常工作不包含敏感词");
        staleDbRow.setJdComplete(0);
        when(zhilianSvc.getZhilianJobById(890L)).thenReturn(staleDbRow);

        com.zeqi.application.service.BossService bossSvc = mock(com.zeqi.application.service.BossService.class);
        when(bossSvc.getBlackCompanies()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobs()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobContents()).thenReturn(java.util.Set.of("招转培"));
        when(bossSvc.getBlackRecruiters()).thenReturn(java.util.Set.of());

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CCL8900000001J90000000090.htm");
        when(page.evaluate(anyString())).thenAnswer(inv -> {
            String js = inv.getArgument(0, String.class);
            if (js != null && js.contains("啊哦，页面不小心走丢了")) return false;
            return "";
        });

        Locator jdLoc = mock(Locator.class);
        when(jdLoc.count()).thenReturn(1);
        when(jdLoc.first()).thenReturn(jdLoc);
        when(jdLoc.textContent()).thenReturn("须接受招转培");
        when(page.locator(".describtion-card__detail-content")).thenReturn(jdLoc);

        Locator applyBtn = visibleLocator("立即投递", "a-button");
        ElementHandle applyHandle = bindAction(page, applyBtn);

        ZhilianJobDataEntity entity = new ZhilianJobDataEntity();
        entity.setId(890L);
        entity.setJobId("CCL8900000001J90000000090");
        entity.setJobTitle("Java实习生");
        entity.setCompanyName("某普通公司");
        entity.setJobLink("https://www.zhaopin.com/jobdetail/CCL8900000001J90000000090.htm");
        entity.setDeliveryStatus("未投递");
        entity.setJobDescription(staleDbRow.getJobDescription());
        entity.setJdComplete(0);

        ZhiLian worker = new ZhiLian(zhilianSvc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        worker.setBossService(bossSvc);
        worker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(entity, true);
            assertFalse(res.success());
            assertTrue(res.skipped(), "写库异常回读旧摘要时，刚抓取的完整正文必须保持最高优先级并跳过投递");
            assertTrue(res.message().contains("招转培"));
        }
        verify(zhilianSvc, never()).recordDeliverAttempt();
        verify(applyHandle, never()).click(any());

        // 场景 B：启用正文黑名单时，详情页完全抓不到正文 -> 批量投递跳过并提示单岗核对，单岗手动投递仍放行
        when(page.locator(".describtion-card__detail-content")).thenReturn(empty);
        when(zhilianSvc.getZhilianJobById(890L)).thenReturn(null);
        ZhilianJobDataEntity emptyJdEntity = new ZhilianJobDataEntity();
        emptyJdEntity.setId(890L);
        emptyJdEntity.setJobId("CCL8900000001J90000000090");
        emptyJdEntity.setJobTitle("Java实习生");
        emptyJdEntity.setCompanyName("某普通公司");
        emptyJdEntity.setJobLink("https://www.zhaopin.com/jobdetail/CCL8900000001J90000000090.htm");
        emptyJdEntity.setDeliveryStatus("未投递");
        emptyJdEntity.setJobDescription("");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult batchNoJd = worker.deliverSingleJob(emptyJdEntity, true);
            assertFalse(batchNoJd.success());
            assertTrue(batchNoJd.skipped(), "批量投递开启正文黑名单且详情页抓不到正文时必须跳过");
            assertTrue(batchNoJd.message().contains("未获取到完整岗位正文"));
        }
        verify(applyHandle, never()).click(any());

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            worker.deliverSingleJob(emptyJdEntity, false);
        }
        verify(applyHandle, times(1)).click(any(ElementHandle.ClickOptions.class));
    }
}
