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
        Locator applyBtn = visibleLocator("申请职位", "summary-plane__action");

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        ZhiLian.ApplyOutcome outcome = worker.evaluateApplyOutcome(page, applyBtn, null, false, null, true);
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
        Locator staleBtnLocator = emptyLocator();
        ElementHandle appliedHandle = mock(ElementHandle.class);
        when(appliedHandle.textContent()).thenReturn("已申请");

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        ZhiLian.ApplyOutcome outcome = worker.evaluateApplyOutcome(page, staleBtnLocator, appliedHandle, false, null, true);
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
        Locator applyBtn = visibleLocator("申请职位", "summary-plane__action");

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());

        ZhiLian.ApplyOutcome outcome = worker.evaluateApplyOutcome(page, applyBtn, null, false, null, true);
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
        when(receipt.filter(any(Locator.FilterOptions.class))).thenReturn(receipt);
        when(receipt.count()).thenAnswer(inv -> receiptVisible.get() ? 1 : 0);

        Locator applyBtn = visibleLocator("申请职位", "summary-plane__action");
        when(page.locator("button.summary-plane__action")).thenReturn(applyBtn);
        doAnswer(inv -> {
            receiptVisible.set(true);
            return null;
        }).when(applyBtn).click(any(Locator.ClickOptions.class));

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult result = worker.deliverSingleJob(job);
            assertEquals(!visibleBeforeClick, result.success());
            assertEquals(visibleBeforeClick ? "待核对" : "已投递", result.deliveryStatus());
            assertFalse(result.alreadyApplied());
        }
        verify(applyBtn).click(any(Locator.ClickOptions.class));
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
            when(page.locator(contains("button.job-detail-summary__apply:has-text('已申请')"))).thenReturn(applied);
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
        job.setJobId("CC126");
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
        doAnswer(inv -> {
            // 模拟在 scrollIntoViewIfNeeded() 执行期间收到用户停止信号
            stop.set(true);
            return null;
        }).when(applyBtn).scrollIntoViewIfNeeded();
        when(page.locator("button.summary-plane__action")).thenReturn(applyBtn);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        worker.setShouldStopCallback(stop::get);

        ZhilianJobDataEntity job = applicationJob();

        ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
        assertFalse(res.success());
        verify(applyBtn, times(1)).scrollIntoViewIfNeeded();
        verify(applyBtn, never()).click(any());
        verify(applyBtn, never()).click();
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
        ElementHandle actionHandle = mock(ElementHandle.class);
        when(actionBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(actionHandle);
        when(actionHandle.textContent()).thenAnswer(inv -> applied.get() ? "继续沟通" : "立即投递");
        doAnswer(inv -> {
            applied.set(true);
            return null;
        }).when(actionBtn).click(any(Locator.ClickOptions.class));
        when(page.locator(".summary-planes__action button")).thenReturn(actionBtn);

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
        verify(actionBtn).click(any(Locator.ClickOptions.class));
        verify(actionHandle).dispose();
        verify(svc).recordDeliverAttempt();
        verify(svc).markDeliveredById(job.getId());
        verify(svc, never()).syncAlreadyDeliveredById(anyLong());

        // 2. 主操作区 .summary-planes__action button 已是「继续沟通」-> 识别为历史已投并跳过点击
        ZhilianService svc2 = mock(ZhilianService.class);
        Page page2 = mock(Page.class);
        when(page2.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC650993730J40894185202.htm");
        when(page2.locator(anyString())).thenReturn(empty);
        Locator alreadyAction = visibleLocator("继续沟通", "a-button a--filled");
        when(page2.locator(contains(".summary-planes__action button:has-text('继续沟通')"))).thenReturn(alreadyAction);

        ZhiLian worker2 = new ZhiLian(svc2);
        worker2.setPage(page2);
        worker2.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity job2 = applicationJob();
        job2.setId(100L);
        job2.setJobLink("https://www.zhaopin.com/jobdetail/CC650993730J40894185202.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res2 = worker2.deliverSingleJob(job2);
            assertTrue(res2.success());
            assertTrue(res2.alreadyApplied());
            assertEquals("已投递", res2.deliveryStatus());
        }
        verify(svc2).syncAlreadyDeliveredById(100L);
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
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC888.htm");
        when(page.locator(anyString())).thenReturn(empty);

        AtomicBoolean stop = new AtomicBoolean(false);
        Locator applyBtn = visibleLocator("立即投递", "a-button");
        when(page.locator(".summary-planes__action button")).thenReturn(applyBtn);

        Locator panel = visibleLocator("选择投递简历", "a-job-apply-resume-selection-panel");
        when(panel.locator(anyString())).thenReturn(empty);
        Locator submitBtn = visibleLocator("确定投递", "a-button--filled");
        when(submitBtn.isVisible()).thenAnswer(inv -> {
            stop.set(true); // 模拟 DOM 查询期间用户点击停止
            return true;
        });
        when(panel.locator(contains(".a-job-apply-resume-selection-panel__actions"))).thenReturn(submitBtn);
        when(page.locator(".a-job-apply-resume-selection-panel")).thenReturn(panel);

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
        when(page2.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC889.htm");
        when(page2.locator(anyString())).thenReturn(empty);

        AtomicBoolean confirmClicked = new AtomicBoolean(false);
        Locator applyBtn2 = visibleLocator("立即投递", "a-button");
        ElementHandle handle2 = mock(ElementHandle.class);
        when(applyBtn2.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(handle2);
        when(handle2.textContent()).thenAnswer(inv -> confirmClicked.get() ? "继续沟通" : "立即投递");
        when(page2.locator(".summary-planes__action button")).thenReturn(applyBtn2);

        Locator panel2 = visibleLocator("选择投递简历", "a-job-apply-resume-selection-panel");
        when(panel2.locator(anyString())).thenReturn(empty);
        Locator submitBtn2 = visibleLocator("确定投递", "a-button--filled");
        doAnswer(inv -> {
            confirmClicked.set(true);
            throw new com.microsoft.playwright.TimeoutError("click wait timeout after send");
        }).when(submitBtn2).click(any(Locator.ClickOptions.class));
        when(panel2.locator(contains(".a-job-apply-resume-selection-panel__actions"))).thenReturn(submitBtn2);
        when(page2.locator(".a-job-apply-resume-selection-panel")).thenReturn(panel2);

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
    void lateHydratedContinueChatButtonBeforeClickSyncsHistoricalDeliveryWithoutClicking() {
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
        doAnswer(inv -> {
            // 模拟在滚动定位期间官网 SPA 晚水合出历史已投状态「继续沟通」
            hydratedAlreadyApplied.set(true);
            return null;
        }).when(actionBtn).scrollIntoViewIfNeeded();
        when(page.locator(".summary-planes__action button")).thenReturn(actionBtn);

        ZhiLian worker = new ZhiLian(svc);
        worker.setPage(page);
        worker.setConfig(new ZhilianConfig());
        ZhilianJobDataEntity job = applicationJob();
        job.setId(777L);
        job.setJobLink("https://www.zhaopin.com/jobdetail/CC777.htm");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            ZhiLian.SingleDeliverResult res = worker.deliverSingleJob(job);
            assertTrue(res.success());
            assertTrue(res.alreadyApplied(), "晚水合出的「继续沟通」必须走历史已投同步分支");
            assertEquals("已投递", res.deliveryStatus());
        }
        verify(actionBtn, never()).click(any(Locator.ClickOptions.class));
        verify(svc, never()).recordDeliverAttempt();
        verify(svc, never()).markDeliveredById(anyLong());
        verify(svc).syncAlreadyDeliveredById(777L);
    }

    @Test
    void hiddenStickyHeaderDoesNotHideVisibleContinueChatAndLegacyContinueChatVariantsSyncAsAlreadyApplied() {
        // 1. DOM 第 1 个匹配节点为未滚动前隐藏的吸顶栏按钮，第 2 个才是可见的主按钮「继续沟通」-> 仍须识别为已投递跳过
        ZhilianService svc = mock(ZhilianService.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC601.htm");
        when(page.locator(anyString())).thenReturn(empty);

        Locator hiddenSticky = mock(Locator.class);
        when(hiddenSticky.isVisible()).thenReturn(false);
        Locator visibleMain = visibleLocator("继续沟通", "a-button a--filled");
        Locator multiApplied = mock(Locator.class);
        when(multiApplied.count()).thenReturn(2);
        when(multiApplied.first()).thenReturn(hiddenSticky);
        when(multiApplied.nth(1)).thenReturn(visibleMain);
        when(page.locator(argThat(s -> s != null && s.contains("button.summary-plane__action:has-text('继续沟通')")
                && s.contains("a.a-job-apply-button:has-text('继续沟通')")
                && s.contains(".summary-planes__action a:has-text('继续沟通')")))).thenReturn(multiApplied);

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
        when(page.locator(argThat(s -> s != null && s.contains(".summary-planes button:has-text('继续沟通')")
                && !s.contains("已投递")))).thenReturn(continueChat);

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

        // 2. 已下线岗位即使页内残留「继续沟通」也不得误判为非失败跳过
        ZhilianService svc2 = mock(ZhilianService.class);
        Page closedPage = mock(Page.class);
        when(closedPage.url()).thenReturn("https://www.zhaopin.com/jobdetail/CC603.htm");
        when(closedPage.locator(anyString())).thenReturn(empty);
        when(closedPage.evaluate(anyString())).thenReturn("抱歉，该职位已下线或停止招聘");
        when(closedPage.locator(argThat(s -> s != null && s.contains(".summary-planes button:has-text('继续沟通')")
                && !s.contains("已投递")))).thenReturn(continueChat);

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
            assertFalse(res2.skipped(), "已下线岗位不应按继续沟通跳过");
        }
        verifyNoInteractions(svc2);
    }

    @Test
    void continueChatSkipRecordsSanitizedDiagnosticEventWithoutLeakingBusinessInfo() {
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
        when(page.locator(argThat(s -> s != null && s.contains(".summary-planes button:has-text('继续沟通')")
                && !s.contains("已投递")))).thenReturn(continueChat);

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
}
