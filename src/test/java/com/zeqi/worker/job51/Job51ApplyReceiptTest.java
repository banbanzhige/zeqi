package com.zeqi.worker.job51;

import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.service.Job51Service;
import com.zeqi.worker.utils.DeliveryBlock;
import com.zeqi.worker.utils.PlaywrightUtil;
import com.microsoft.playwright.ElementHandle;
import com.microsoft.playwright.Locator;
import com.microsoft.playwright.Page;
import com.microsoft.playwright.Response;
import com.microsoft.playwright.TimeoutError;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentMatchers;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

/**
 * 51job 三态申请回执、主操作区隔离、风控 URL 判定、卡片核验与滚动后停止竞态离线回归测试。
 */
class Job51ApplyReceiptTest {
    @Test
    void onlyDetailedModeReadsExtraExpectationAndReceiptDom() throws Exception {
        var diagnostics = new com.zeqi.application.diagnostics.BrowserDiagnosticsService();
        var provider = new Job51PlatformFeedProvider(mock(com.zeqi.worker.manager.PlaywrightManager.class));
        ReflectionTestUtils.setField(provider, "diagnosticsService", diagnostics);
        var page = mock(Page.class);
        var worker = new Job51(mock(Job51Service.class));
        worker.setDiagnosticsServiceForTest(diagnostics);
        ReflectionTestUtils.invokeMethod(provider, "logMyJobExpectationDiagnostics", page, java.util.List.of());
        ReflectionTestUtils.invokeMethod(worker, "record51jobApplyDiag", page, "NO_BUTTON", DeliveryBlock.NONE, null);
        verifyNoInteractions(page);
        assertEquals("JOB51_APPLY_NO_BUTTON", diagnostics.getRecentEvents(1).getFirst().code());
        diagnostics.setMode(com.zeqi.application.diagnostics.DiagnosticMode.DETAILED);
        ReflectionTestUtils.invokeMethod(provider, "logMyJobExpectationDiagnostics", page, java.util.List.of());
        verify(page).evaluate(anyString());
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
        when(loc.textContent()).thenReturn(text);
        when(loc.getAttribute("class")).thenReturn(cssClass);
        return loc;
    }

    @Test
    void ignoresHiddenPreferredCardFamilyWhenLegacyCardsAreVisible() {
        Page page = mock(Page.class);
        Locator hidden = mock(Locator.class);
        Locator empty = emptyLocator();
        Locator legacy = visibleLocator("测试岗位", "e");
        when(legacy.getAttribute("data-jobid")).thenReturn("702");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("div.joblist-item")).thenReturn(hidden);
        when(page.locator("div.j_joblist > div.e:visible")).thenReturn(legacy);

        Job51 worker = new Job51(mock(Job51Service.class));
        worker.setPage(page);
        assertSame(legacy, worker.resolveCardLocator());
    }

    @Test
    void requiresEvidenceThatTheRequestedPageActuallyLoaded() {
        assertFalse(Job51.isConfirmedPageChange(2, 1, 101L, 101L, false));
        assertFalse(Job51.isConfirmedPageChange(2, 2, 101L, 101L, false));
        assertFalse(Job51.isConfirmedPageChange(2, 3, 101L, 301L, true));
        assertTrue(Job51.isConfirmedPageChange(2, 2, 101L, 201L, false));
        assertTrue(Job51.isConfirmedPageChange(2, null, 101L, 201L, false));
        assertTrue(Job51.isConfirmedPageChange(2, 2, 101L, 101L, true));
    }

    @Test
    void retriesClickTimeoutAndAcceptsMissingApiResponseAfterCardsChange() {
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        Locator jumpInput = visibleLocator("", "");
        Locator card = visibleLocator("测试岗位", "joblist-item");
        when(page.url()).thenReturn("https://we.51job.com/pc/search");
        when(page.locator(anyString())).thenReturn(empty);
        when(page.locator("#jump_page")).thenReturn(jumpInput);
        when(page.locator("div.joblist-item:visible")).thenReturn(card);
        when(card.getAttribute("data-jobid")).thenReturn("101");
        doThrow(new TimeoutError("click timed out")).doNothing().when(jumpInput).click();
        doAnswer(inv -> {
            when(card.getAttribute("data-jobid")).thenReturn("201");
            return null;
        }).when(jumpInput).press("Enter");
        when(page.waitForResponse(ArgumentMatchers.<Predicate<Response>>any(),
                any(Page.WaitForResponseOptions.class), any(Runnable.class)))
                .thenAnswer(inv -> {
                    inv.getArgument(2, Runnable.class).run();
                    throw new TimeoutError("response timed out");
                });

        Job51 worker = new Job51(mock(Job51Service.class));
        worker.setPage(page);
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            assertTrue(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(worker, "jumpToPage", 2)));
        }
        verify(jumpInput, times(2)).click();
        verify(jumpInput).press("Enter");
    }

    @Test
    void unrelatedFavoriteToastAndZeroSuccessDialogReturnUnconfirmed() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://we.51job.com/pc/jobdetail?jobId=150001");
        when(page.locator(anyString())).thenReturn(empty);

        Locator favToast = visibleLocator("收藏成功", "el-message");
        when(page.locator(argThat(s -> s != null && s.contains(".el-message") && !s.contains("申请成功"))))
                .thenReturn(favToast);
        Locator applyBtn = visibleLocator("申请职位", "apply-btn");

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        assertEquals(Job51.ApplyState.UNCONFIRMED, worker.evaluateApplyOutcome(page, applyBtn).state());

        // 弹窗提示「投递成功 0 个，未投递 1 个」绝不能判为成功
        Locator zeroDialog = visibleLocator("投递成功 0 个，未投递 1 个", "el-dialog__body");
        when(page.locator(argThat(s -> s != null && s.contains(".el-dialog__body") && !s.contains("[role='alert']")))).thenReturn(zeroDialog);
        assertEquals(Job51.ApplyState.UNCONFIRMED, worker.evaluateApplyOutcome(page, applyBtn).state());
    }

    @Test
    void mutatedHandleAndPositiveSuccessDialogConfirmSuccessAndFailuresReject() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.url()).thenReturn("https://we.51job.com/pc/jobdetail?jobId=150002");
        when(page.locator(anyString())).thenReturn(empty);

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        // 1. 投递后仅重新定位本岗操作区，旧页面的 ElementHandle 已不再可靠。
        Locator scope = mock(Locator.class);
        Locator applied = visibleLocator("已申请", "apply-btn");
        when(scope.locator(anyString())).thenReturn(applied);
        assertEquals(Job51.ApplyState.CONFIRMED_SUCCESS, worker.evaluateApplyOutcome(page, scope).state());

        // 2. 弹窗提示「投递成功 1 个」
        Locator okDialog = visibleLocator("投递成功 1 个，未投递 0 个", "el-dialog__body");
        when(page.locator(argThat(s -> s != null && s.contains(".el-dialog__body") && !s.contains("[role='alert']")))).thenReturn(okDialog);
        Locator applyBtn = visibleLocator("申请职位", "apply-btn");
        assertEquals(Job51.ApplyState.CONFIRMED_SUCCESS, worker.evaluateApplyOutcome(page, applyBtn).state());

        // 3. 明确失败弹窗：需要到企业招聘平台单独申请
        Locator extErr = visibleLocator("该职位需要到企业招聘平台单独申请", "el-dialog__body");
        when(page.locator(argThat(s -> s != null && s.contains("[role='alert']") && s.contains(".el-dialog__body")))).thenReturn(extErr);
        Job51.ApplyOutcome failOutcome = worker.evaluateApplyOutcome(page, applyBtn);
        assertEquals(Job51.ApplyState.EXTERNAL_REQUIRED, failOutcome.state());
        assertTrue(failOutcome.message().contains("单独申请"));
    }

    @Test
    void sidebarAppliedButtonDoesNotTriggerFalsePreDeliveryAndQueryVerifyIsIgnored() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://we.51job.com/pc/search?jobArea=020000&keyword=verify");

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        assertFalse(worker.isSecurityOrLoginPage(page), "query 中的 keyword=verify 不得误报风控");

        when(page.url()).thenReturn("https://login.51job.com/login.php");
        assertTrue(worker.isSecurityOrLoginPage(page));

        // 详情页没有命中主操作区时，侧栏普通「已申请」按钮绝不能在点击前把当前岗标为已投
        when(page.url()).thenReturn("https://we.51job.com/pc/jobdetail?jobId=150005");
        Locator sidebarApplied = visibleLocator("已申请", "btn");
        when(page.locator(argThat(s -> s != null && s.contains("button:has-text('已申请')")))).thenReturn(sidebarApplied);
        Locator mainApplyBtn = visibleLocator("申请职位", "apply-btn");
        when(page.locator("button:has-text('申请职位')")).thenReturn(mainApplyBtn);

        Job51Entity job = new Job51Entity();
        job.setJobId(150005L);
        job.setJobTitle("后端架构师");
        job.setCompName("测试公司");
        job.setJobLink("https://we.51job.com/pc/jobdetail?jobId=150005");
        job.setDelivered(0);
        job.setDeliveryStatus("未投递");

        Job51.SingleDeliverResult res = worker.deliverSingleJob(job);
        verify(mainApplyBtn, times(1)).click(any());
        verify(svc, times(1)).recordDeliverAttempt();
        verify(svc, never()).syncAlreadyDelivered(anyLong());
        verify(svc, never()).markDelivered(anyLong());
        assertEquals("待核对", res.deliveryStatus());
    }

    @Test
    void resolveVerifiedCardMatchesReorderedDomAndStopDuringScrollBlocksClick() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 1. 重排后的 DOM 卡片身份核验
        Locator cards = mock(Locator.class);
        Locator missingIdCard = mock(Locator.class);
        Locator card702 = mock(Locator.class);
        when(missingIdCard.locator(anyString())).thenReturn(empty);
        when(missingIdCard.getAttribute(anyString())).thenReturn(null);
        when(card702.locator(anyString())).thenReturn(empty);
        when(card702.getAttribute("data-jobid")).thenReturn("702");
        when(cards.count()).thenReturn(2);
        when(cards.nth(0)).thenReturn(missingIdCard);
        when(cards.nth(1)).thenReturn(card702);
        when(page.locator(argThat(s -> s != null && s.contains("div.joblist-item")))).thenReturn(cards);

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        assertSame(card702, worker.resolveVerifiedCardForJob(0, 702L));
        assertNull(worker.resolveVerifiedCardForJob(0, 999L));

        // 2. 滚动期间收到停止信号，绝不调用 recordDeliverAttempt() 或 click()
        when(page.url()).thenReturn("https://we.51job.com/pc/jobdetail?jobId=150006");
        AtomicBoolean stop = new AtomicBoolean(false);
        Locator applyBtn = visibleLocator("申请职位", "apply-btn");
        doAnswer(inv -> {
            stop.set(true);
            return null;
        }).when(applyBtn).scrollIntoViewIfNeeded();
        when(page.locator("button:has-text('申请职位')")).thenReturn(applyBtn);
        worker.setShouldStopCallback(stop::get);

        Job51Entity job = new Job51Entity();
        job.setJobId(150006L);
        job.setJobTitle("Java开发");
        job.setCompName("测试科技");
        job.setJobLink("https://we.51job.com/pc/jobdetail?jobId=150006");
        job.setDelivered(0);
        job.setDeliveryStatus("未投递");

        Job51.SingleDeliverResult res = worker.deliverSingleJob(job);
        assertFalse(res.success());
        verify(applyBtn, times(1)).scrollIntoViewIfNeeded();
        verify(applyBtn, never()).click(any());
        verify(svc, never()).recordDeliverAttempt();
        verify(svc, never()).markDelivered(anyLong());
    }

    @Test
    void detailRedirectToDifferentJobBlocksDeliveryAndZeroCountToastIsNotConfirmed() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 1. 请求岗位 150010，但页面跳转到了岗位 150999 -> 绝不能写入 JD 或点击申请，更不得标已投
        when(page.url()).thenReturn("https://we.51job.com/pc/jobdetail?jobId=150999");
        Locator applyBtn = visibleLocator("申请职位", "apply-btn");
        when(page.locator("button:has-text('申请职位')")).thenReturn(applyBtn);

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        Job51Entity jobA = new Job51Entity();
        jobA.setJobId(150010L);
        jobA.setJobTitle("岗位 A");
        jobA.setCompName("测试公司");
        jobA.setJobLink("https://we.51job.com/pc/jobdetail?jobId=150010");
        jobA.setDelivered(0);
        jobA.setDeliveryStatus("未投递");

        Job51.SingleDeliverResult redirected = worker.deliverSingleJob(jobA);
        assertFalse(redirected.success());
        assertEquals("未投递", redirected.deliveryStatus());
        verify(applyBtn, never()).click(any());
        verify(svc, never()).updateDetailFields(anyLong(), any(), any(), any(), any());
        verify(svc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(svc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(svc, never()).updateDetailFields(anyLong(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any());
        verify(svc, never()).markDelivered(anyLong());
        verify(svc, never()).recordDeliverAttempt();

        // 2. 可见 toast 显示「投递成功 0 个」绝不能判定为成功；「投递成功 1 个」才判定成功
        assertFalse(Job51.isPositiveApplySuccessText("投递成功 0 个"));
        assertFalse(Job51.isPositiveApplySuccessText("申请成功0份"));
        assertFalse(Job51.isPositiveApplySuccessText("0 个投递成功，未投递 1 个"));
        assertFalse(Job51.isPositiveApplySuccessText("未申请成功 1 份"));
        assertFalse(Job51.isPositiveApplySuccessText("投递成功了 0 个"));
        assertFalse(Job51.isPositiveApplySuccessText("申请成功：共 0 份"));
        assertTrue(Job51.isPositiveApplySuccessText("投递成功 1 个"));
        assertTrue(Job51.isPositiveApplySuccessText("2 份申请成功，未投递 1 个"));
        assertTrue(Job51.isPositiveApplySuccessText("申请成功"));

        when(page.url()).thenReturn("https://we.51job.com/pc/jobdetail?jobId=150010");
        Locator zeroToast = visibleLocator("0 个投递成功，未投递 1 个", "el-message");
        when(page.locator(".el-message, .el-notification, [class*='toast']")).thenReturn(zeroToast);
        assertEquals(Job51.ApplyState.UNCONFIRMED, worker.evaluateApplyOutcome(page, applyBtn).state());

        Locator okToast = visibleLocator("投递成功 1 个", "el-message");
        when(page.locator(".el-message, .el-notification, [class*='toast']")).thenReturn(okToast);
        assertEquals(Job51.ApplyState.CONFIRMED_SUCCESS, worker.evaluateApplyOutcome(page, applyBtn).state());
    }

    @Test
    void applyConfirmationDialogIsConfirmedBeforeReceiptAndNavigationTimeoutMarksFailure() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://we.51job.com/pc/jobdetail?jobId=150020");

        // 1. 点击申请后弹出二次确认框 -> 确认按钮在回执判定前点击并随后收到「投递成功 1 个」回执
        AtomicBoolean confirmed = new AtomicBoolean(false);
        Locator applyBtn = visibleLocator("申请职位", "apply-btn");
        ElementHandle boundApplyButton = mock(ElementHandle.class);
        when(applyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(boundApplyButton);
        when(page.locator("button:has-text('申请职位')")).thenReturn(applyBtn);

        Locator settingsDialog = visibleLocator("是否修改投递设置？", "el-dialog");
        Locator settingsButton = visibleLocator("确定", "el-button--primary");
        when(settingsDialog.locator(anyString())).thenReturn(empty);
        when(settingsDialog.locator(contains("确定"))).thenReturn(settingsButton);

        Locator confirmDialog = visibleLocator("确认投递默认简历到该职位？", "el-dialog");
        when(confirmDialog.isVisible()).thenAnswer(inv -> !confirmed.get());
        Locator confirmBtn = visibleLocator("确定", "el-button--primary");
        doAnswer(inv -> {
            confirmed.set(true);
            return null;
        }).when(confirmBtn).click(any());
        when(confirmDialog.locator(anyString())).thenReturn(empty);
        when(confirmDialog.locator(contains("确定"))).thenReturn(confirmBtn);

        Locator dialogs = mock(Locator.class);
        when(dialogs.count()).thenReturn(2);
        when(dialogs.nth(0)).thenReturn(settingsDialog);
        when(dialogs.nth(1)).thenReturn(confirmDialog);
        when(page.locator(".el-dialog, .el-message-box, [role='dialog']")).thenReturn(dialogs);

        Locator successToast = mock(Locator.class);
        when(successToast.count()).thenAnswer(inv -> confirmed.get() ? 1 : 0);
        when(successToast.nth(0)).thenReturn(successToast);
        when(successToast.isVisible()).thenAnswer(inv -> confirmed.get());
        when(successToast.textContent()).thenReturn("投递成功 1 个");
        when(page.locator(".el-message, .el-notification, [class*='toast']")).thenReturn(successToast);

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        Job51Entity job = new Job51Entity();
        job.setJobId(150020L);
        job.setJobTitle("高级开发");
        job.setCompName("演示科技");
        job.setJobLink("https://we.51job.com/pc/jobdetail?jobId=150020");
        job.setDelivered(0);
        job.setDeliveryStatus("未投递");

        Job51.SingleDeliverResult res = worker.deliverSingleJob(job);
        assertTrue(confirmed.get(), "二次确认弹窗应在回执判定前完成确认");
        assertTrue(res.success());
        assertEquals("已投递", res.deliveryStatus());
        verify(boundApplyButton).scrollIntoViewIfNeeded();
        verify(boundApplyButton).click(any(ElementHandle.ClickOptions.class));
        verify(applyBtn, never()).click(any());
        verify(settingsButton, never()).click(any());
        verify(svc, times(1)).markDelivered(150020L);

        // 2. 搜索页导航超时应写入 failedKeywordCount 与 lastError，而非伪装为正常 0 岗完成
        Page timeoutPage = mock(Page.class);
        when(timeoutPage.navigate(anyString(), any())).thenThrow(new RuntimeException("Timeout 30000ms exceeded"));
        Job51 scanWorker = new Job51(svc);
        Job51Config cfg = new Job51Config();
        cfg.setKeywords(java.util.List.of("Java"));
        cfg.setAutoDeliver(false);
        scanWorker.setPage(timeoutPage);
        scanWorker.setConfig(cfg);
        scanWorker.prepare();

        Job51.RunSummary summary = scanWorker.execute(Job51.ExecutionMode.MONITOR_SCAN, false);
        assertEquals(0, summary.scannedCount());
        assertEquals(1, summary.failedKeywordCount());
        assertNotNull(summary.lastError());
        assertTrue(summary.lastError().contains("Timeout"));
    }

    @Test
    void singleCardCheckboxSubmitAbortsWhenStaleSelectionCannotBeCleared() throws Exception {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        // 模拟页面已有 1 个残留勾选且清除后仍然存在 -> 单卡投递前核验必须直接中止，绝不点击批量按钮或扣额度
        Locator staleChecked = mock(Locator.class);
        when(staleChecked.count()).thenReturn(1);
        when(page.locator("div.ick.on")).thenReturn(staleChecked);

        Locator batchBtns = mock(Locator.class);
        Locator batchBtn = mock(Locator.class);
        when(batchBtns.count()).thenReturn(2);
        when(batchBtns.nth(1)).thenReturn(batchBtn);
        when(page.locator("div.tabs_in button.p_but")).thenReturn(batchBtns);

        Locator currentCard = mock(Locator.class);
        Locator cardCheckbox = visibleLocator("", "ick");
        when(currentCard.locator("div.ick")).thenReturn(cardCheckbox);
        when(currentCard.getAttribute("data-jobid")).thenReturn("150030");

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        Class<?> pageJobClass = Class.forName("com.zeqi.worker.job51.Job51$PageJob");
        var ctor = pageJobClass.getDeclaredConstructor(int.class, Long.class, String.class, String.class, String.class, boolean.class, boolean.class, Job51Entity.class);
        ctor.setAccessible(true);
        Object pj = ctor.newInstance(0, 150030L, "后端开发", "测试科技", "未投递", false, true, null);

        var method = Job51.class.getDeclaredMethod("applySingleVerifiedCheckboxCard", Locator.class, pageJobClass, int.class);
        method.setAccessible(true);
        boolean submitted = (boolean) method.invoke(worker, currentCard, pj, 30);

        assertFalse(submitted, "旧勾选未能清空时必须中止单卡投递");
        verify(batchBtn, never()).click(any());
        verify(svc, never()).reserveDeliverAttempt(anyInt());
        verify(svc, never()).markDelivered(anyLong());

        // 选中集合在额度预留后发生变化时，即使首次核验成功也必须取消提交。
        when(staleChecked.count()).thenReturn(0, 1, 2);
        Locator targetChecked = visibleLocator("", "ick on");
        when(currentCard.locator("div.ick.on")).thenReturn(targetChecked);
        when(svc.reserveDeliverAttempt(30)).thenReturn(true);

        assertFalse((boolean) method.invoke(worker, currentCard, pj, 30));
        verify(svc).reserveDeliverAttempt(30);
        verify(batchBtn, never()).click(any());
        verify(svc, never()).markDelivered(anyLong());
    }

    @Test
    void liveDivApplyButtonImmediateDeliverAndAlreadyAppliedSkip() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://jobs.51job.com/chengdu-slq/174130299.html");

        // 1. 现网 2026 <div class="apply-btn-new big">立即投递</div> 点击后变为「已投递」-> 确认成功
        Locator scope = mock(Locator.class);
        when(scope.first()).thenReturn(scope);
        when(scope.count()).thenReturn(1);
        when(scope.locator(anyString())).thenReturn(empty);
        when(page.locator(".tHeader .op")).thenReturn(scope);

        Locator divApplyBtn = visibleLocator("立即投递", "apply-btn-new big");
        ElementHandle handle = mock(ElementHandle.class);
        AtomicBoolean clicked = new AtomicBoolean(false);
        when(divApplyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(handle);
        Locator receipt = visibleLocator("已投递", "apply-btn-new");
        when(scope.locator(contains("已投递"))).thenAnswer(inv -> clicked.get() ? receipt : empty);
        when(handle.getAttribute("class")).thenAnswer(inv -> clicked.get() ? "apply-btn-new big disabled" : "apply-btn-new big");
        doAnswer(inv -> {
            clicked.set(true);
            return null;
        }).when(handle).click(any(ElementHandle.ClickOptions.class));
        when(scope.locator(".jobapply-wrapper .apply-btn-new")).thenReturn(divApplyBtn);

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        Job51Entity job = new Job51Entity();
        job.setJobId(174130299L);
        job.setJobTitle("解决方案工程师");
        job.setCompName("测试科技");
        job.setJobLink("https://jobs.51job.com/chengdu-slq/174130299.html");
        job.setDelivered(0);
        job.setDeliveryStatus("未投递");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.SingleDeliverResult res = worker.deliverSingleJob(job);
            assertTrue(res.success());
            assertFalse(res.alreadyApplied());
            assertEquals("已投递", res.deliveryStatus());
        }
        verify(handle).click(any(ElementHandle.ClickOptions.class));
        verify(handle, never()).textContent();
        verify(svc).recordDeliverAttempt();
        verify(svc).markDelivered(174130299L);

        // 2. 现网主操作区已显示 <div class="apply-btn-new big disabled">已投递</div> -> 跳过点击并带 alreadyApplied=true 同步已投
        Job51Service svc2 = mock(Job51Service.class);
        Page page2 = mock(Page.class);
        when(page2.locator(anyString())).thenReturn(empty);
        when(page2.url()).thenReturn("https://jobs.51job.com/chengdu-slq/174130300.html");
        Locator scope2 = mock(Locator.class);
        when(scope2.first()).thenReturn(scope2);
        when(scope2.count()).thenReturn(1);
        when(scope2.locator(anyString())).thenReturn(empty);
        Locator alreadyDiv = visibleLocator("已投递", "apply-btn-new big disabled");
        when(scope2.locator(contains("div.apply-btn-new:has-text('已投递')"))).thenReturn(alreadyDiv);
        when(page2.locator(".tHeader .op")).thenReturn(scope2);

        Job51 worker2 = new Job51(svc2);
        worker2.setPage(page2);
        worker2.setConfig(new Job51Config());
        Job51Entity job2 = new Job51Entity();
        job2.setJobId(174130300L);
        job2.setJobTitle("系统运维");
        job2.setCompName("测试科技");
        job2.setJobLink("https://jobs.51job.com/chengdu-slq/174130300.html");
        job2.setDelivered(0);
        job2.setDeliveryStatus("未投递");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.SingleDeliverResult res2 = worker2.deliverSingleJob(job2);
            assertTrue(res2.success());
            assertTrue(res2.alreadyApplied());
            assertEquals("已投递", res2.deliveryStatus());
        }
        verify(svc2).syncAlreadyDelivered(174130300L);
        verify(svc2, never()).recordDeliverAttempt();
        verify(svc2, never()).markDelivered(anyLong());
    }

    @Test
    void lightApplyApiParserClassifiesSuccessJumpResumePickerAndErrors() {
        String okJson = """
                {"status":"1","message":"成功","resultbody":{"applyJobResult":{"applySuccessJobList":[{"jobId":"174130299","isJump":"0","jumpUrl":""}]}}}
                """;
        var ok = Job51.parseLightApplyApiResponse(okJson, 174130299L);
        assertNotNull(ok);
        assertEquals(Job51.ApplyState.CONFIRMED_SUCCESS, ok.state());

        String jumpJson = """
                {"status":"1","message":"成功","resultbody":{"applyJobResult":{"applySuccessJobList":[{"jobId":"174130299","isJump":"1","jumpUrl":"https://corp.example.com/apply"}]}}}
                """;
        var jump = Job51.parseLightApplyApiResponse(jumpJson, 174130299L);
        assertNotNull(jump);
        assertEquals(Job51.ApplyState.EXTERNAL_REQUIRED, jump.state());
        assertTrue(jump.message().contains("单独申请"));

        assertNull(Job51.parseLightApplyApiResponse("{\"status\":\"510003\",\"message\":\"请选择简历\"}", 174130299L));

        var incomplete = Job51.parseLightApplyApiResponse("{\"status\":\"510004\",\"message\":\"简历不完整\"}", 174130299L);
        assertNotNull(incomplete);
        assertEquals(Job51.ApplyState.EXPLICIT_FAILURE, incomplete.state());

        var limit = Job51.parseLightApplyApiResponse("{\"status\":\"0\",\"message\":\"您今日投递太多，休息一下明天再来\"}", 174130299L);
        assertNotNull(limit);
        assertEquals(Job51.ApplyState.EXPLICIT_FAILURE, limit.state());
        assertEquals(DeliveryBlock.LIMIT_REACHED, limit.block());

        // 未绑定当前岗位 ID 的业务失败/限流回执必须忽略；端点校验限定 HTTPS POST 且仅从明确岗位字段匹配 ID（防 resumeId 撞号串单）
        assertNull(Job51.parseLightApplyApiResponse("{\"status\":\"0\",\"message\":\"您今日投递太多，休息一下明天再来\"}", 174130299L, false));
        assertNull(Job51.parseLightApplyApiResponse("{\"status\":\"510004\",\"message\":\"简历不完整\"}", 174130299L, false));
        assertTrue(Job51.isValidLightApplyEndpoint("https://we.51job.com/open/user-apply/open/user-apply/light-apply-job", "POST"));
        assertFalse(Job51.isValidLightApplyEndpoint("http://we.51job.com/open/user-apply/open/user-apply/light-apply-job", "POST"));
        assertFalse(Job51.isValidLightApplyEndpoint("https://we.51job.com/open/user-apply/open/user-apply/light-apply-job", "GET"));
        assertFalse(Job51.isValidLightApplyEndpoint("https://we.51job.com/open/user-apply/open/user-apply/light-apply-job", null));
        assertFalse(Job51.isValidLightApplyEndpoint("https://evil.example.com/open/user-apply/light-apply-job", "POST"));
        assertTrue(Job51.isRequestBoundToJobId("https://we.51job.com/open/user-apply/light-apply-job", "jobid=174130299&resumeid=1", 174130299L));
        assertFalse(Job51.isRequestBoundToJobId("https://we.51job.com/open/user-apply/light-apply-job", "jobid=174130299&resumeid=1", 17413029L));
        assertFalse(Job51.isRequestBoundToJobId("https://we.51job.com/open/user-apply/light-apply-job", "{\"resumeId\":\"174130299\",\"jobId\":\"999999999\"}", 174130299L));
        assertFalse(Job51.isRequestBoundToJobId("https://we.51job.com/open/user-apply/light-apply-job", "resumeid=174130299&jobid=999999999", 174130299L));
        assertTrue(Job51.isRequestBoundToJobId("https://we.51job.com/open/user-apply/light-apply-job", "{\"jobIdList\":[\"174130299\"],\"resumeId\":\"88\"}", 174130299L));
    }

    @Test
    void asyncLightApplyResponseAfterResumeConfirmDialogIsCapturedWhileListenerActive() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://jobs.51job.com/chengdu-slq/174130299.html");

        java.util.concurrent.atomic.AtomicReference<java.util.function.Consumer<Response>> listenerRef = new java.util.concurrent.atomic.AtomicReference<>();
        AtomicBoolean listenerActive = new AtomicBoolean(false);
        doAnswer(inv -> {
            listenerRef.set(inv.getArgument(0));
            listenerActive.set(true);
            return null;
        }).when(page).onResponse(any());
        doAnswer(inv -> {
            listenerActive.set(false);
            return null;
        }).when(page).offResponse(any());

        Locator scope = mock(Locator.class);
        when(scope.first()).thenReturn(scope);
        when(scope.count()).thenReturn(1);
        when(scope.locator(anyString())).thenReturn(empty);
        when(page.locator(".tHeader .op")).thenReturn(scope);

        Locator divApplyBtn = visibleLocator("立即投递", "apply-btn-new big");
        when(scope.locator(".jobapply-wrapper .apply-btn-new")).thenReturn(divApplyBtn);

        AtomicBoolean confirmed = new AtomicBoolean(false);
        Locator resumeDialog = visibleLocator("请选择投递简历", "apply-component-resume-dialog");
        when(resumeDialog.isVisible()).thenAnswer(inv -> !confirmed.get());
        when(resumeDialog.locator(anyString())).thenReturn(empty);
        Locator confirmBtn = visibleLocator("立即申请", "btn");
        doAnswer(inv -> {
            confirmed.set(true);
            // 即使点击发出后因页面跳转超时抛错，仍应按 confirmAttempted 变化延长只读回执等待窗口并捕获异步成功
            throw new TimeoutError("timeout after resume confirm click");
        }).when(confirmBtn).click(any(Locator.ClickOptions.class));
        when(resumeDialog.locator(contains("sensor_my_applyButton"))).thenReturn(confirmBtn);
        when(page.locator(".apply-component-resume-dialog")).thenReturn(resumeDialog);

        // 模拟二次确认后在 waitForTimeout 驱动事件循环期间才异步收到 light-apply-job 成功回执（无页面 toast/按钮文案变化）
        java.util.concurrent.atomic.AtomicInteger pollsAfterConfirm = new java.util.concurrent.atomic.AtomicInteger(0);
        doAnswer(inv -> {
            if (confirmed.get() && listenerActive.get() && pollsAfterConfirm.incrementAndGet() == 2) {
                Response asyncResp = mock(Response.class);
                com.microsoft.playwright.Request asyncReq = mock(com.microsoft.playwright.Request.class);
                when(asyncReq.method()).thenReturn("POST");
                when(asyncReq.postData()).thenReturn("{\"jobId\":\"174130299\"}");
                when(asyncResp.status()).thenReturn(200);
                when(asyncResp.url()).thenReturn("https://we.51job.com/open/user-apply/open/user-apply/light-apply-job");
                when(asyncResp.request()).thenReturn(asyncReq);
                when(asyncResp.text()).thenReturn("{\"status\":\"1\",\"message\":\"成功\",\"resultbody\":{\"applyJobResult\":{\"applySuccessJobList\":[{\"jobId\":\"174130299\",\"isJump\":\"0\"}]}}}");
                listenerRef.get().accept(asyncResp);
            }
            return null;
        }).when(page).waitForTimeout(250);

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        Job51Entity job = new Job51Entity();
        job.setJobId(174130299L);
        job.setJobTitle("云方案架构师");
        job.setCompName("测试科技");
        job.setJobLink("https://jobs.51job.com/chengdu-slq/174130299.html");
        job.setDelivered(0);
        job.setDeliveryStatus("未投递");

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.SingleDeliverResult res = worker.deliverSingleJob(job);
            assertTrue(res.success(), "二次确认后的异步 light-apply-job 回执应在监听有效期内被捕获");
            assertFalse(res.alreadyApplied());
            assertEquals("已投递", res.deliveryStatus());
        }
        verify(confirmBtn, times(1)).click(any(Locator.ClickOptions.class));
        verify(svc).markDelivered(174130299L);
    }

    @Test
    void receiptHeaderLoginLinkDoesNotTriggerLoginExpiredAndInPlaceMutationConfirmsSuccess() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://jobs.51job.com/applysuccess.php?from=test");

        // 结果页顶栏出现 a.uname「登录」链接时，与 PlaywrightManager 保持一致：不视为掉线
        Locator headerLogin = visibleLocator("登录", "uname");
        when(page.locator("a.uname:has-text('登录')")).thenReturn(headerLogin);
        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());
        assertFalse(worker.isSecurityOrLoginPage(page), "申请结果页顶栏登录链接不应误判登录失效");

        // 结果页出现真正的登录表单时，仍必须判定登录失效
        Locator loginForm = visibleLocator("", "login-box");
        when(page.locator(Job51ApplicationPages.LOGIN_FORM_SELECTOR)).thenReturn(loginForm);
        assertTrue(worker.isSecurityOrLoginPage(page), "申请结果页出现可见登录表单应判定登录失效");

        // 主操作区未命中（scope=null）但原点击按钮仍挂载可见且文本原位变为「已投递」时，应确认成功
        when(page.url()).thenReturn("https://we.51job.com/pc/jobdetail?jobId=174130300");
        when(page.locator(anyString())).thenReturn(empty);
        ElementHandle mutated = mock(ElementHandle.class);
        when(mutated.evaluate(anyString())).thenReturn(true);
        when(mutated.textContent()).thenReturn("已投递");
        assertEquals(Job51.ApplyState.CONFIRMED_SUCCESS, worker.evaluateApplyOutcome(page, null, mutated).state());
    }

    @Test
    void unconfirmedAutoDeliveryStopsRemainingKeywordsInExecute() {
        Job51Service svc = mock(Job51Service.class);
        when(svc.reserveDeliverAttempt(anyLong())).thenReturn(true);
        Job51Entity saved = new Job51Entity();
        saved.setJobId(188001L);
        saved.setJobTitle("后端开发");
        saved.setCompName("测试公司");
        saved.setJobLink("https://we.51job.com/pc/jobdetail?jobId=188001");
        saved.setDelivered(0);
        saved.setDeliveryStatus("未投递");
        when(svc.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new Job51Service.UpsertObservationResult(saved, true, false));

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        java.util.concurrent.atomic.AtomicReference<String> currentUrl = new java.util.concurrent.atomic.AtomicReference<>("");
        when(page.url()).thenAnswer(inv -> currentUrl.get());
        when(page.navigate(anyString(), any())).thenAnswer(inv -> {
            currentUrl.set(inv.getArgument(0, String.class));
            return null;
        });

        Locator card = visibleLocator("后端开发", "joblist-item");
        when(card.locator(anyString())).thenReturn(empty);
        when(card.getAttribute("data-jobid")).thenReturn("188001");
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(card.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);
        Locator cardApplyBtn = visibleLocator("申请职位", "apply-btn");
        ElementHandle applyHandle = mock(ElementHandle.class);
        when(applyHandle.textContent()).thenReturn("申请职位");
        when(cardApplyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(applyHandle);
        when(card.locator("button:has-text('申请职位')")).thenReturn(cardApplyBtn);

        when(page.locator("div.joblist-item:visible")).thenReturn(card);
        when(page.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-job51-card='")))).thenReturn(card);

        Job51Config cfg = new Job51Config();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java", "Go"));
        cfg.setFullMaxScan(1);
        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(cfg);
        worker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.RunSummary summary = worker.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary.stoppedByUser(), "首个关键词投递待核对后应立即停止后续关键词自动投递");
        }
        verify(page, times(1)).navigate(anyString(), any());
        verify(applyHandle, times(1)).click(any(ElementHandle.ClickOptions.class));
        verify(svc, never()).markDelivered(anyLong());
    }

    @Test
    void stopRaisedDuringSameJobCheckPreventsClickAndCardAttributeLinkConflictReturnsNull() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://we.51job.com/pc/search?keyword=Java");

        AtomicBoolean stop = new AtomicBoolean(false);
        java.util.concurrent.atomic.AtomicInteger clicks = new java.util.concurrent.atomic.AtomicInteger(0);
        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());
        worker.setShouldStopCallback(stop::get);

        // 1. 点击前最后一次 sameJob 核对期间触发停止信号 -> 在真正 click 前必须最后再查一次 shouldStop() 并拦截点击
        java.util.concurrent.atomic.AtomicInteger sameJobCalls = new java.util.concurrent.atomic.AtomicInteger(0);
        Job51.ApplyOutcome stopOutcome = worker.clickAndCheck(
                page,
                null,
                null,
                () -> {
                    if (sameJobCalls.incrementAndGet() >= 2) {
                        stop.set(true);
                    }
                    return true;
                },
                resp -> {},
                new java.util.concurrent.atomic.AtomicReference<>(),
                clicks::incrementAndGet
        );
        assertEquals(0, clicks.get(), "核对岗位身份期间收到停止指令时绝不能点击申请");
        assertEquals(Job51.ApplyState.EXPLICIT_FAILURE, stopOutcome.state());

        // 2. 卡片 data-jobid 仍为 1001，但实际岗位链接已局部刷新为 2002 -> 存在冲突，extractJobIdFromCard 必须返回 null
        Locator conflictedCard = mock(Locator.class);
        when(conflictedCard.getAttribute("data-jobid")).thenReturn("1001");
        when(conflictedCard.getAttribute("data-analysis-jobid")).thenReturn(null);
        when(conflictedCard.getAttribute("data-job-id")).thenReturn(null);
        when(conflictedCard.locator(anyString())).thenReturn(empty);
        Locator linkB = mock(Locator.class);
        when(linkB.count()).thenReturn(1);
        when(linkB.first()).thenReturn(linkB);
        when(linkB.nth(0)).thenReturn(linkB);
        when(linkB.getAttribute("href")).thenReturn("https://jobs.51job.com/test/2002.html");
        when(conflictedCard.locator("a[href*='/pc/jobdetail'], a[href*='jobs.51job.com/'], a.jname[href], a[href*='jobId=']"))
                .thenReturn(linkB);
        assertNull(worker.extractJobIdFromCard(conflictedCard),
                "卡片属性与实际链接 jobId 不一致时必须判冲突返回 null");

        // 3. 列表自动投递点击后抛出异常 -> 必须立即置 stoppedByUser=true 停止后续关键词，不能继续投递下一岗
        Job51Service svc2 = mock(Job51Service.class);
        when(svc2.reserveDeliverAttempt(anyLong())).thenReturn(true);
        Job51Entity saved = new Job51Entity();
        saved.setJobId(188009L);
        saved.setJobTitle("后端开发");
        saved.setCompName("测试公司");
        saved.setJobLink("https://we.51job.com/pc/jobdetail?jobId=188009");
        saved.setDelivered(0);
        saved.setDeliveryStatus("未投递");
        when(svc2.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new Job51Service.UpsertObservationResult(saved, true, false));

        Page listPage = mock(Page.class);
        when(listPage.locator(anyString())).thenReturn(empty);
        java.util.concurrent.atomic.AtomicReference<String> urlRef = new java.util.concurrent.atomic.AtomicReference<>("");
        when(listPage.url()).thenAnswer(inv -> urlRef.get());
        when(listPage.navigate(anyString(), any())).thenAnswer(inv -> {
            urlRef.set(inv.getArgument(0, String.class));
            return null;
        });

        Locator card = visibleLocator("后端开发", "joblist-item");
        when(card.locator(anyString())).thenReturn(empty);
        when(card.getAttribute("data-jobid")).thenReturn("188009");
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(card.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);
        Locator cardApplyBtn = visibleLocator("申请职位", "apply-btn");
        ElementHandle applyHandle = mock(ElementHandle.class);
        when(applyHandle.textContent()).thenReturn("申请职位");
        doThrow(new RuntimeException("click detached after dispatch"))
                .when(applyHandle).click(any(ElementHandle.ClickOptions.class));
        when(cardApplyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(applyHandle);
        when(card.locator("button:has-text('申请职位')")).thenReturn(cardApplyBtn);

        when(listPage.locator("div.joblist-item:visible")).thenReturn(card);
        when(listPage.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-job51-card='")))).thenReturn(card);

        Job51Config cfg = new Job51Config();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java", "Go"));
        cfg.setFullMaxScan(1);
        Job51 listWorker = new Job51(svc2);
        listWorker.setPage(listPage);
        listWorker.setConfig(cfg);
        listWorker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.RunSummary summary = listWorker.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary.stoppedByUser(), "点击投递后抛出异常必须立即停止后续自动投递");
        }
        verify(listPage, times(1)).navigate(anyString(), any());
        verify(svc2, never()).markDelivered(anyLong());
    }

    @Test
    void checkboxFinalCountGuardAndTimeoutStopAndConfirmReceiptOrder() throws Exception {
        // 1. 全局勾选提交前最后一次核验发现选中数量变为 2 -> 绝不点击全局批量提交按钮
        Job51Service svc1 = mock(Job51Service.class);
        when(svc1.reserveDeliverAttempt(30)).thenReturn(true);
        Page page1 = mock(Page.class);
        Locator empty = emptyLocator();
        when(page1.locator(anyString())).thenReturn(empty);
        when(page1.url()).thenReturn("https://we.51job.com/pc/search?keyword=Java");

        Locator checkedBoxes = mock(Locator.class);
        // 顺序: 清空后=0 -> 初次核验=1 -> 预留额度后=1 -> clickAndCheck 点击前最终核验变为 2!
        when(checkedBoxes.count()).thenReturn(0, 1, 1, 2);
        when(page1.locator("div.ick.on")).thenReturn(checkedBoxes);

        Locator batchBtns = mock(Locator.class);
        Locator batchBtn = mock(Locator.class);
        when(batchBtns.count()).thenReturn(2);
        when(batchBtns.nth(1)).thenReturn(batchBtn);
        when(page1.locator("div.tabs_in button.p_but")).thenReturn(batchBtns);

        Locator card1 = mock(Locator.class);
        when(card1.count()).thenReturn(1);
        when(card1.locator(anyString())).thenReturn(empty);
        when(card1.getAttribute("data-jobid")).thenReturn("188020");
        Locator cardCheckbox = visibleLocator("", "ick");
        when(card1.locator("div.ick")).thenReturn(cardCheckbox);
        Locator cardChecked = visibleLocator("", "ick on");
        when(card1.locator("div.ick.on")).thenReturn(cardChecked);

        Job51 worker1 = new Job51(svc1);
        worker1.setPage(page1);
        worker1.setConfig(new Job51Config());

        Class<?> pageJobClass = Class.forName("com.zeqi.worker.job51.Job51$PageJob");
        var ctor = pageJobClass.getDeclaredConstructor(int.class, Long.class, String.class, String.class, String.class, boolean.class, boolean.class, Job51Entity.class);
        ctor.setAccessible(true);
        Object pj1 = ctor.newInstance(0, 188020L, "后端开发", "测试科技", "未投递", false, true, null);
        var applyCheckboxMethod = Job51.class.getDeclaredMethod("applySingleVerifiedCheckboxCard", Locator.class, pageJobClass, int.class);
        applyCheckboxMethod.setAccessible(true);

        boolean ok1 = (boolean) applyCheckboxMethod.invoke(worker1, card1, pj1, 30);
        assertFalse(ok1, "点击全局提交按钮前发现勾选变为 2 岗必须中止");
        verify(batchBtn, never()).click(any());
        verify(svc1, never()).markDelivered(anyLong());

        // 2. 勾选式申请点击超时 -> 置 stoppedByUser=true 且外层 catch 立即中止，绝不继续点击第 2 岗
        Job51Service svc2 = mock(Job51Service.class);
        when(svc2.reserveDeliverAttempt(anyLong())).thenReturn(true);
        Job51Entity jobA = new Job51Entity();
        jobA.setJobId(188021L);
        jobA.setJobTitle("岗位1");
        jobA.setCompName("公司1");
        jobA.setDelivered(0);
        jobA.setDeliveryStatus("未投递");
        Job51Entity jobB = new Job51Entity();
        jobB.setJobId(188022L);
        jobB.setJobTitle("岗位2");
        jobB.setCompName("公司2");
        jobB.setDelivered(0);
        jobB.setDeliveryStatus("未投递");
        when(svc2.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new Job51Service.UpsertObservationResult(jobA, true, false))
                .thenReturn(new Job51Service.UpsertObservationResult(jobB, true, false));

        Page page2 = mock(Page.class);
        when(page2.locator(anyString())).thenReturn(empty);
        java.util.concurrent.atomic.AtomicReference<String> url2 = new java.util.concurrent.atomic.AtomicReference<>("");
        when(page2.url()).thenAnswer(inv -> url2.get());
        when(page2.navigate(anyString(), any())).thenAnswer(inv -> {
            url2.set(inv.getArgument(0, String.class));
            return null;
        });

        Locator listCards = mock(Locator.class);
        Locator c1 = visibleLocator("岗位1", "joblist-item");
        Locator c2 = visibleLocator("岗位2", "joblist-item");
        Locator cb1 = visibleLocator("", "ick");
        Locator cb2 = visibleLocator("", "ick");
        Locator cb1On = visibleLocator("", "ick on");
        Locator cb2On = visibleLocator("", "ick on");
        when(c1.locator(anyString())).thenReturn(empty);
        when(c2.locator(anyString())).thenReturn(empty);
        when(c1.getAttribute("data-jobid")).thenReturn("188021");
        when(c2.getAttribute("data-jobid")).thenReturn("188022");
        ElementHandle h1 = mock(ElementHandle.class);
        ElementHandle h2 = mock(ElementHandle.class);
        when(c1.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(h1);
        when(c2.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(h2);
        when(c1.locator("div.ick")).thenReturn(cb1);
        when(c2.locator("div.ick")).thenReturn(cb2);
        when(c1.locator("div.ick.on")).thenReturn(cb1On);
        when(c2.locator("div.ick.on")).thenReturn(cb2On);
        when(listCards.count()).thenReturn(2);
        when(listCards.nth(0)).thenReturn(c1);
        when(listCards.nth(1)).thenReturn(c2);
        when(page2.locator("div.joblist-item:visible")).thenReturn(listCards);
        when(page2.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-job51-card='"))))
                .thenReturn(c1, c2);

        Locator checked2 = mock(Locator.class);
        when(checked2.count()).thenReturn(0, 1, 1, 1, 0, 1, 1, 1);
        when(page2.locator("div.ick.on")).thenReturn(checked2);

        Locator batchBtns2 = mock(Locator.class);
        Locator batchBtn2 = mock(Locator.class);
        doThrow(new TimeoutError("batch submit timeout")).when(batchBtn2).click(any());
        when(batchBtns2.count()).thenReturn(2);
        when(batchBtns2.nth(1)).thenReturn(batchBtn2);
        when(page2.locator("div.tabs_in button.p_but")).thenReturn(batchBtns2);

        Job51Config cfg2 = new Job51Config();
        cfg2.setAutoDeliver(true);
        cfg2.setKeywords(java.util.List.of("Java"));
        cfg2.setFullMaxScan(2);
        Job51 worker2 = new Job51(svc2);
        worker2.setPage(page2);
        worker2.setConfig(cfg2);
        worker2.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.RunSummary summary2 = worker2.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertTrue(summary2.stoppedByUser(), "勾选式提交超时后必须置 stoppedByUser 并中止后续岗位");
        }
        verify(batchBtn2, times(1)).click(any());
        verify(svc2, never()).markDelivered(anyLong());

        // 3. 二次确认弹窗：在 changed/sameJob 浏览器查询期间收到接口成功回执后，绝不能再点确认按钮
        Page page3 = mock(Page.class);
        when(page3.locator(anyString())).thenReturn(empty);
        when(page3.url()).thenReturn("https://we.51job.com/pc/search?keyword=Java");
        Locator dlg = visibleLocator("确认投递默认简历？", "el-dialog");
        Locator confirmBtn = visibleLocator("确认投递", "el-button");
        when(dlg.locator(anyString())).thenReturn(empty);
        when(dlg.locator(contains("确认投递"))).thenReturn(confirmBtn);
        Job51 worker3 = new Job51(mock(Job51Service.class));
        worker3.setPage(page3);
        worker3.setConfig(new Job51Config());

        java.util.concurrent.atomic.AtomicReference<Job51.ApplyOutcome> apiRef = new java.util.concurrent.atomic.AtomicReference<>();
        AtomicBoolean attempted = new AtomicBoolean(false);
        boolean clickedConfirm = worker3.tryConfirmInDialogList(page3, dlg, attempted, apiRef, () -> {
            // 模拟在浏览器 RPC 核验岗位身份期间，onResponse 刚好送达成功回执
            apiRef.set(new Job51.ApplyOutcome(Job51.ApplyState.CONFIRMED_SUCCESS, "投递成功"));
            return false;
        });
        assertFalse(clickedConfirm, "在核验页面期间已收到成功回执，不应再次点击确认按钮");
        assertFalse(attempted.get());
        verify(confirmBtn, never()).click(any());
    }

    @Test
    void detailVerificationFailsClosedWithoutPositiveEvidenceOrOnDomErrorAndScopesApplyButton() {
        Job51Service svc = mock(Job51Service.class);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());

        // 1. URL 无 jobId 且无 canonical / 主岗位 DOM 标识 -> 必须 fail-closed 返回 false，禁止点击申请
        when(page.url()).thenReturn("https://we.51job.com/pc/search");
        assertFalse(worker.verifyDetailPageMatchesJob(page, 188050L),
                "页面缺失任何主岗位身份正面证据时必须拒绝匹配");

        Locator pageWideApply = visibleLocator("申请职位", "apply-btn");
        when(page.locator("button:has-text('申请职位')")).thenReturn(pageWideApply);
        Job51Entity missingIdJob = new Job51Entity();
        missingIdJob.setJobId(188050L);
        missingIdJob.setJobTitle("测试岗");
        missingIdJob.setCompName("测试公司");
        missingIdJob.setJobLink("https://we.51job.com/pc/jobdetail?jobId=188050");
        missingIdJob.setDelivered(0);
        missingIdJob.setDeliveryStatus("未投递");
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.SingleDeliverResult res = worker.deliverSingleJob(missingIdJob);
            assertFalse(res.success());
            assertEquals("未投递", res.deliveryStatus());
        }
        verify(pageWideApply, never()).click(any());
        verify(svc, never()).recordDeliverAttempt();
        verify(svc, never()).markDelivered(anyLong());

        // 2. 非 51job 域 URL（含第三方域与 about:blank）即使 DOM 存在同号隐藏字段也必须拒绝
        Page offOriginPage = mock(Page.class);
        when(offOriginPage.url()).thenReturn("https://evil.example.com/188050.html");
        when(offOriginPage.locator(anyString())).thenReturn(empty);
        Locator spoofInput = visibleLocator("", "");
        when(spoofInput.locator(anyString())).thenReturn(empty);
        when(spoofInput.getAttribute("value")).thenReturn("188050");
        when(offOriginPage.locator(contains("input[name='jobid']"))).thenReturn(spoofInput);
        assertFalse(worker.verifyDetailPageMatchesJob(offOriginPage, 188050L),
                "非 51job 域页面即使含同号 DOM 隐藏字段也不应通过身份核验");

        when(offOriginPage.url()).thenReturn("about:blank");
        assertFalse(worker.verifyDetailPageMatchesJob(offOriginPage, 188050L),
                "about:blank 页面不应通过生产详情页身份核验");

        // 2b. URL 同时携带冲突的 query jobId 与路径 html jobId 时必须判冲突拒绝（即使 DOM 隐藏字段匹配目标）
        when(offOriginPage.url()).thenReturn("https://jobs.51job.com/chengdu/188050.html?jobId=188999");
        assertNull(Job51.parseJobIdFromHref("https://jobs.51job.com/chengdu/188050.html?jobId=188999"));
        assertFalse(worker.verifyDetailPageMatchesJob(offOriginPage, 188050L),
                "URL query 与 path 岗位编号冲突时必须拒绝匹配");

        // 3. DOM 读取抛出异常时必须 fail-closed 返回 false（即使 URL 含同号 ID）
        Page brokenPage = mock(Page.class);
        when(brokenPage.url()).thenReturn("https://we.51job.com/pc/jobdetail?jobId=188050");
        when(brokenPage.locator(anyString())).thenThrow(new RuntimeException("frame detached"));
        assertFalse(worker.verifyDetailPageMatchesJob(brokenPage, 188050L),
                "读取主岗位 DOM 抛出异常时必须 fail-closed");

        // 4. 51job 域内无 URL ID 参数但含主岗位隐藏域 <input name='jobid' value='188050'> -> 允许匹配
        Page domOnlyPage = mock(Page.class);
        when(domOnlyPage.url()).thenReturn("https://we.51job.com/pc/jobdetail");
        when(domOnlyPage.locator(anyString())).thenReturn(empty);
        Locator idInput = visibleLocator("", "");
        when(idInput.locator(anyString())).thenReturn(empty);
        when(idInput.getAttribute("value")).thenReturn("188050");
        when(domOnlyPage.locator(contains("input[name='jobid']"))).thenReturn(idInput);
        assertTrue(worker.verifyDetailPageMatchesJob(domOnlyPage, 188050L));

        // 5. 页面已命中主操作区(.tHeader .op)但区内无可用申请按钮时，绝不扩散到整页乱点其他申请入口
        Job51Service svc2 = mock(Job51Service.class);
        Page scopedPage = mock(Page.class);
        when(scopedPage.url()).thenReturn("https://jobs.51job.com/chengdu/188051.html");
        when(scopedPage.locator(anyString())).thenReturn(empty);
        Locator primaryScope = mock(Locator.class);
        when(primaryScope.first()).thenReturn(primaryScope);
        when(primaryScope.count()).thenReturn(1);
        when(primaryScope.locator(anyString())).thenReturn(empty);
        when(scopedPage.locator(".tHeader .op")).thenReturn(primaryScope);
        Locator strayPageBtn = visibleLocator("立即投递", "apply-btn-new");
        when(scopedPage.locator("div.apply-btn-new")).thenReturn(strayPageBtn);

        Job51 worker2 = new Job51(svc2);
        worker2.setPage(scopedPage);
        worker2.setConfig(new Job51Config());
        Job51Entity scopedJob = new Job51Entity();
        scopedJob.setJobId(188051L);
        scopedJob.setJobLink("https://jobs.51job.com/chengdu/188051.html");
        scopedJob.setDelivered(0);
        scopedJob.setDeliveryStatus("未投递");
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.SingleDeliverResult scopedRes = worker2.deliverSingleJob(scopedJob);
            assertFalse(scopedRes.success());
            assertEquals("未投递", scopedRes.deliveryStatus());
        }
        verify(strayPageBtn, never()).click(any());
        verify(svc2, never()).recordDeliverAttempt();
        verify(svc2, never()).markDelivered(anyLong());
    }

    @Test
    void live2026SensorsDataJobIdAndBtnApplyAutoDelivery() {
        Job51Service svc = mock(Job51Service.class);
        when(svc.reserveDeliverAttempt(anyLong())).thenReturn(true);
        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        java.util.concurrent.atomic.AtomicReference<String> currentUrl = new java.util.concurrent.atomic.AtomicReference<>("");
        when(page.url()).thenAnswer(inv -> currentUrl.get());
        when(page.navigate(anyString(), any())).thenAnswer(inv -> {
            currentUrl.set(inv.getArgument(0, String.class));
            return null;
        });

        // 1. 2026-12-15 现网 51job 卡片：无 data-jobid/a[href]，仅子元素 [sensorsdata] 含 jobId，按钮为 button.btn.apply「投递」
        Locator sensorsEl = mock(Locator.class);
        when(sensorsEl.count()).thenReturn(1);
        when(sensorsEl.first()).thenReturn(sensorsEl);
        when(sensorsEl.nth(0)).thenReturn(sensorsEl);
        when(sensorsEl.getAttribute("sensorsdata"))
                .thenReturn("{\"jobId\":\"172189266\",\"jobTitle\":\"Java高级开发\"}");

        Locator card = visibleLocator("Java高级开发", "joblist-item");
        when(card.locator(anyString())).thenReturn(empty);
        when(card.locator("[sensorsdata]")).thenReturn(sensorsEl);
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(card.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);

        AtomicBoolean applied = new AtomicBoolean(false);
        Locator btnApply = visibleLocator(" 投递 ", "btn apply");
        when(btnApply.textContent()).thenAnswer(inv -> applied.get() ? "已投递" : " 投递 ");
        ElementHandle applyHandle = mock(ElementHandle.class);
        when(applyHandle.evaluate(anyString())).thenReturn(true);
        when(applyHandle.textContent()).thenAnswer(inv -> applied.get() ? "已投递" : " 投递 ");
        doAnswer(inv -> {
            applied.set(true);
            return null;
        }).when(applyHandle).click(any(ElementHandle.ClickOptions.class));
        when(btnApply.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(applyHandle);
        when(card.locator("button.btn.apply")).thenReturn(btnApply);

        // 确保「去聊聊」按钮不会被误识别为投递按钮
        Locator chatBtn = visibleLocator("去聊聊", "chat");
        Locator chatOnlyCard = visibleLocator("某岗位", "joblist-item");
        when(chatOnlyCard.locator(anyString())).thenReturn(empty);
        when(chatOnlyCard.locator("button.btn.apply")).thenReturn(chatBtn);

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        Job51Config cfg = new Job51Config();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java"));
        cfg.setFullMaxScan(1);
        worker.setConfig(cfg);

        assertEquals(172189266L, worker.extractJobIdFromCard(card),
                "应从子元素 [sensorsdata] JSON 提取现网 51job 卡片 jobId");
        assertSame(btnApply, worker.findCardApplyButton(card),
                "应匹配现网 51job 卡片 button.btn.apply「投递」按钮");
        assertNull(worker.findCardApplyButton(chatOnlyCard),
                "包含「聊聊」文案的按钮绝不能误命中投递按钮");

        // 2. 多源冲突（data-jobid 与 sensorsdata 不一致）必须 fail-closed 返回 null
        Locator conflictedCard = mock(Locator.class);
        when(conflictedCard.locator(anyString())).thenReturn(empty);
        when(conflictedCard.getAttribute("data-jobid")).thenReturn("172189999");
        when(conflictedCard.locator("[sensorsdata]")).thenReturn(sensorsEl);
        assertNull(worker.extractJobIdFromCard(conflictedCard),
                "data-jobid 与 sensorsdata jobId 冲突时必须返回 null");

        // 3. 完整执行自动投递：经 sensorsdata 核验 -> 点击 button.btn.apply「投递」-> 按钮变「已投递」-> 标记已投
        Job51Entity saved = new Job51Entity();
        saved.setJobId(172189266L);
        saved.setJobTitle("Java高级开发");
        saved.setCompName("示例科技");
        saved.setJobDescription("已有完整描述");
        saved.setDelivered(0);
        saved.setDeliveryStatus("未投递");
        when(svc.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new Job51Service.UpsertObservationResult(saved, true, false));
        when(page.locator("div.joblist-item:visible")).thenReturn(card);
        when(page.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-job51-card='")))).thenReturn(card);

        worker.prepare();
        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.RunSummary summary = worker.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertEquals(1, summary.deliveredCount(), "2026 现网 sensorsdata + button.btn.apply 应顺利完成自动投递");
            assertFalse(summary.stoppedByUser());
        }
        verify(applyHandle, times(1)).click(any(ElementHandle.ClickOptions.class));
        verify(svc, times(1)).markDelivered(172189266L);
    }

    @Test
    void cardApplyButtonRejectsCancelDeliveryAndCardIdentityInspectsBeyondFourSensors() {
        Job51 worker = new Job51(mock(Job51Service.class));
        Locator empty = emptyLocator();

        // 1. #4：严格白名单拒绝「取消投递 / 撤销申请 / 去聊聊 / 未知按钮」，仅允许明确投递/已投文案
        assertFalse(Job51.isAllowedCardApplyButtonText("取消投递"));
        assertFalse(Job51.isAllowedCardApplyButtonText("撤销申请"));
        assertFalse(Job51.isAllowedCardApplyButtonText("去聊聊"));
        assertFalse(Job51.isAllowedCardApplyButtonText("查看投递记录"));
        assertTrue(Job51.isAllowedCardApplyButtonText("投递"));
        assertTrue(Job51.isAllowedCardApplyButtonText("立即投递"));
        assertTrue(Job51.isAllowedCardApplyButtonText("申请职位"));
        assertTrue(Job51.isAllowedCardApplyButtonText("已投递"));

        Locator cancelCard = visibleLocator("某岗位", "joblist-item");
        when(cancelCard.locator(anyString())).thenReturn(empty);
        Locator cancelBtn = visibleLocator("取消投递", "btn cancel");
        when(cancelCard.locator("button:has-text('投递')")).thenReturn(cancelBtn);
        assertNull(worker.findCardApplyButton(cancelCard), "包含「取消投递」的按钮绝不能误识别为投递按钮");

        // 2. P2-10：第 5 个及之后的 [sensorsdata] 埋点冲突也必须检出并返回 null
        Locator cardWithFiveSensors = mock(Locator.class);
        when(cardWithFiveSensors.locator(anyString())).thenReturn(empty);
        Locator sensorsList = mock(Locator.class);
        Locator okSensor = visibleLocator("", "sensors");
        when(okSensor.getAttribute("sensorsdata")).thenReturn("{\"jobId\":\"172189266\"}");
        Locator conflictSensor = visibleLocator("", "sensors");
        when(conflictSensor.getAttribute("sensorsdata")).thenReturn("{\"jobId\":\"172199999\"}");
        when(sensorsList.count()).thenReturn(5);
        when(sensorsList.first()).thenReturn(okSensor);
        when(sensorsList.nth(0)).thenReturn(okSensor);
        when(sensorsList.nth(1)).thenReturn(okSensor);
        when(sensorsList.nth(2)).thenReturn(okSensor);
        when(sensorsList.nth(3)).thenReturn(okSensor);
        when(sensorsList.nth(4)).thenReturn(conflictSensor);
        when(cardWithFiveSensors.locator("[sensorsdata]")).thenReturn(sensorsList);
        assertNull(worker.extractJobIdFromCard(cardWithFiveSensors),
                "第 5 个 sensorsdata 出现冲突 jobId 时必须拒绝返回 null");

        // 3. >200 个 [sensorsdata] 必须 fail-closed 返回 null
        Locator hugeCard = mock(Locator.class);
        when(hugeCard.locator(anyString())).thenReturn(empty);
        Locator hugeSensors = mock(Locator.class);
        when(hugeSensors.count()).thenReturn(201);
        when(hugeCard.locator("[sensorsdata]")).thenReturn(hugeSensors);
        assertNull(worker.extractJobIdFromCard(hugeCard), "sensorsdata 数量超过 200 上限时必须 fail-closed 返回 null");
    }

    @Test
    void dynamicMutationToCancelDeliveryBlocksClickAndRejectedActionNeverFallsBackToCheckbox() {
        // 1. 同一按钮滚动后原地从「投递」变成「取消投递」-> 预扣额度前拦截，绝不扣额度也不点击
        Job51Service svc1 = mock(Job51Service.class);
        when(svc1.reserveDeliverAttempt(anyLong())).thenReturn(true);
        Job51Entity saved = new Job51Entity();
        saved.setJobId(189001L);
        saved.setJobTitle("后端开发");
        saved.setCompName("测试公司");
        saved.setJobDescription("完整职位描述内容");
        saved.setDelivered(0);
        saved.setDeliveryStatus("未投递");
        when(svc1.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new Job51Service.UpsertObservationResult(saved, true, false));

        Page page1 = mock(Page.class);
        Locator empty = emptyLocator();
        when(page1.locator(anyString())).thenReturn(empty);
        java.util.concurrent.atomic.AtomicReference<String> url1 = new java.util.concurrent.atomic.AtomicReference<>("");
        when(page1.url()).thenAnswer(inv -> url1.get());
        when(page1.navigate(anyString(), any())).thenAnswer(inv -> {
            url1.set(inv.getArgument(0, String.class));
            return null;
        });

        Locator card1 = visibleLocator("后端开发", "joblist-item");
        when(card1.locator(anyString())).thenReturn(empty);
        when(card1.getAttribute("data-jobid")).thenReturn("189001");
        ElementHandle cardHandle1 = mock(ElementHandle.class);
        when(card1.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle1);
        Locator btn1 = visibleLocator("投递", "btn apply");
        ElementHandle handle1 = mock(ElementHandle.class);
        AtomicBoolean mutatedToCancel = new AtomicBoolean(false);
        doAnswer(inv -> {
            mutatedToCancel.set(true);
            return null;
        }).when(handle1).scrollIntoViewIfNeeded();
        when(handle1.textContent()).thenAnswer(inv -> mutatedToCancel.get() ? "取消投递" : "投递");
        when(btn1.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(handle1);
        when(card1.locator("button.btn.apply")).thenReturn(btn1);
        when(page1.locator("div.joblist-item:visible")).thenReturn(card1);
        when(page1.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-job51-card='")))).thenReturn(card1);

        Job51Config cfg = new Job51Config();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java"));
        cfg.setFullMaxScan(1);
        Job51 worker1 = new Job51(svc1);
        worker1.setPage(page1);
        worker1.setConfig(cfg);
        worker1.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.RunSummary summary = worker1.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertEquals(0, summary.deliveredCount());
        }
        verify(svc1, never()).reserveDeliverAttempt(anyLong());
        verify(handle1, never()).click(any());

        // 2. 卡片已有被白名单拒绝的「取消投递」按钮且页面存在旧版勾选栏 -> 严禁滑入旧版勾选投递分支
        Job51Service svc2 = mock(Job51Service.class);
        when(svc2.reserveDeliverAttempt(anyLong())).thenReturn(true);
        when(svc2.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new Job51Service.UpsertObservationResult(saved, true, false));
        Page page2 = mock(Page.class);
        when(page2.locator(anyString())).thenReturn(empty);
        java.util.concurrent.atomic.AtomicReference<String> url2 = new java.util.concurrent.atomic.AtomicReference<>("");
        when(page2.url()).thenAnswer(inv -> url2.get());
        when(page2.navigate(anyString(), any())).thenAnswer(inv -> {
            url2.set(inv.getArgument(0, String.class));
            return null;
        });

        Locator card2 = visibleLocator("后端开发", "joblist-item");
        when(card2.locator(anyString())).thenReturn(empty);
        when(card2.getAttribute("data-jobid")).thenReturn("189001");
        ElementHandle cardHandle2 = mock(ElementHandle.class);
        when(card2.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle2);
        Locator cancelBtn = visibleLocator("取消投递", "btn cancel");
        when(card2.locator("button:has-text('投递')")).thenReturn(cancelBtn);
        when(card2.locator("button:visible, a:visible")).thenReturn(cancelBtn);
        Locator checkbox = visibleLocator("", "ick");
        when(card2.locator("div.ick")).thenReturn(checkbox);
        Locator batchBar = mock(Locator.class);
        when(batchBar.count()).thenReturn(2);
        when(page2.locator("div.tabs_in button.p_but")).thenReturn(batchBar);
        when(page2.locator("div.joblist-item:visible")).thenReturn(card2);
        when(page2.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-job51-card='")))).thenReturn(card2);

        Job51 worker2 = new Job51(svc2);
        worker2.setPage(page2);
        worker2.setConfig(cfg);
        worker2.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.RunSummary summary2 = worker2.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertEquals(0, summary2.deliveredCount());
        }
        verify(checkbox, never()).click();
        verify(checkbox, never()).click(any());
        verify(checkbox, never()).evaluate(anyString());
        verify(checkbox, never()).evaluate(anyString(), any());
        verify(svc2, never()).reserveDeliverAttempt(anyLong());
    }

    @Test
    void job51BlacklistFailsClosedRefreshesLiveAndDefersMissingJd() {
        com.zeqi.application.service.BossService failingBoss = mock(com.zeqi.application.service.BossService.class);
        when(failingBoss.getBlackCompanies()).thenReturn(java.util.Set.of("现东家"));
        when(failingBoss.getBlackJobs()).thenReturn(java.util.Set.of());
        when(failingBoss.getBlackJobContents()).thenReturn(java.util.Set.of());
        when(failingBoss.getBlackRecruiters()).thenThrow(new RuntimeException("sqlite busy"));

        java.util.List<String> notices = new java.util.ArrayList<>();
        Job51 failingWorker = new Job51(mock(Job51Service.class));
        failingWorker.setBossService(failingBoss);
        failingWorker.setProgressCallback((msg, cur, tot) -> notices.add(msg));
        failingWorker.prepare();

        Job51Entity job = new Job51Entity();
        job.setCompName("现东家科技");
        job.setJobTitle("Java工程师");
        job.setJobDescription("正常岗位描述");
        assertTrue(failingWorker.isBlacklistUnavailable());
        assertEquals(1, notices.size());
        assertTrue(failingWorker.evaluateAutoDeliverBlockReasons(job).stream()
                .anyMatch(r -> r.contains("全局黑名单读取失败")));

        java.util.concurrent.atomic.AtomicBoolean added = new java.util.concurrent.atomic.AtomicBoolean(false);
        com.zeqi.application.service.BossService liveBoss = mock(com.zeqi.application.service.BossService.class);
        when(liveBoss.getBlackCompanies()).thenAnswer(inv -> added.get() ? java.util.Set.of("现东家") : java.util.Set.of());
        when(liveBoss.getBlackJobs()).thenReturn(java.util.Set.of());
        when(liveBoss.getBlackJobContents()).thenReturn(java.util.Set.of("招转培"));
        when(liveBoss.getBlackRecruiters()).thenReturn(java.util.Set.of());

        Job51 liveWorker = new Job51(mock(Job51Service.class));
        liveWorker.setBossService(liveBoss);
        liveWorker.prepare();
        assertTrue(liveWorker.evaluateAutoDeliverBlockReasons(job).isEmpty());
        added.set(true);
        assertTrue(liveWorker.evaluateAutoDeliverBlockReasons(job).stream()
                .anyMatch(r -> r.contains("命中公司黑名单")));

        Job51Entity noJdJob = new Job51Entity();
        noJdJob.setCompName("正规科技");
        noJdJob.setJobTitle("Java工程师");
        noJdJob.setJobDescription("");
        assertTrue(liveWorker.evaluateAutoDeliverBlockReasons(noJdJob).stream()
                .anyMatch(r -> r.contains("岗位正文尚未获取")));
    }

    @Test
    void blacklistUpdatedDuringCardScrollAbortsBeforeReserveAndClick() {
        Job51Service svc = mock(Job51Service.class);
        when(svc.reserveDeliverAttempt(anyLong())).thenReturn(true);
        Job51Entity saved = new Job51Entity();
        saved.setJobId(189101L);
        saved.setJobTitle("后端开发");
        saved.setCompName("现东家科技有限公司");
        saved.setJobDescription("负责后端核心系统研发");
        saved.setDelivered(0);
        saved.setDeliveryStatus("未投递");
        when(svc.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new Job51Service.UpsertObservationResult(saved, true, false));
        when(svc.getJob51ById(189101L)).thenReturn(saved);

        java.util.concurrent.atomic.AtomicLong blVersion = new java.util.concurrent.atomic.AtomicLong(1L);
        java.util.concurrent.atomic.AtomicBoolean blAddedDuringScroll = new java.util.concurrent.atomic.AtomicBoolean(false);
        com.zeqi.application.service.BossService bossSvc = mock(com.zeqi.application.service.BossService.class);
        when(bossSvc.getBlacklistVersion()).thenAnswer(inv -> blVersion.get());
        when(bossSvc.loadLiveBlacklistSnapshot()).thenAnswer(inv -> new com.zeqi.application.service.BossService.BlacklistSnapshot(
                blAddedDuringScroll.get() ? java.util.Set.of("现东家科技") : java.util.Set.of(),
                java.util.Set.of(),
                java.util.Set.of(),
                java.util.Set.of(),
                blVersion.get()
        ));

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        java.util.concurrent.atomic.AtomicReference<String> url = new java.util.concurrent.atomic.AtomicReference<>("");
        when(page.url()).thenAnswer(inv -> url.get());
        when(page.navigate(anyString(), any())).thenAnswer(inv -> {
            url.set(inv.getArgument(0, String.class));
            return null;
        });

        Locator card = visibleLocator("后端开发", "joblist-item");
        when(card.locator(anyString())).thenReturn(empty);
        when(card.getAttribute("data-jobid")).thenReturn("189101");
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(card.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);
        Locator applyBtn = visibleLocator("投递", "btn apply");
        ElementHandle btnHandle = mock(ElementHandle.class);
        when(btnHandle.textContent()).thenReturn("投递");
        when(btnHandle.evaluate(anyString())).thenReturn(true);
        // 模拟滚动到按钮期间用户将该公司加入黑名单（版本号 1 -> 2）
        doAnswer(inv -> {
            blAddedDuringScroll.set(true);
            blVersion.set(2L);
            return null;
        }).when(btnHandle).scrollIntoViewIfNeeded();
        when(applyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(btnHandle);
        when(card.locator("button.btn.apply")).thenReturn(applyBtn);
        when(page.locator("div.joblist-item:visible")).thenReturn(card);
        when(page.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-job51-card='")))).thenReturn(card);

        Job51Config cfg = new Job51Config();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java"));
        cfg.setFullMaxScan(1);
        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(cfg);
        worker.setBossService(bossSvc);
        worker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.RunSummary summary = worker.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertEquals(0, summary.deliveredCount(), "滚动期间新增屏蔽公司后，本条绝不能投递成功");
        }
        verify(svc, never()).reserveDeliverAttempt(anyLong());
        verify(btnHandle, never()).click(any());
        verify(svc, never()).markDelivered(anyLong());
    }

    @Test
    void job51BatchSingleDeliverRechecksGlobalBlacklistAfterDetailEnrich() {
        Job51Service svc = mock(Job51Service.class);
        com.zeqi.application.service.BossService bossSvc = mock(com.zeqi.application.service.BossService.class);
        when(bossSvc.getBlackCompanies()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobs()).thenReturn(java.util.Set.of());
        when(bossSvc.getBlackJobContents()).thenReturn(java.util.Set.of("招转培"));
        when(bossSvc.getBlackRecruiters()).thenReturn(java.util.Set.of());

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        when(page.url()).thenReturn("https://jobs.51job.com/chengdu/189201.html");

        Locator jdLoc = mock(Locator.class);
        when(jdLoc.count()).thenReturn(1);
        when(jdLoc.first()).thenReturn(jdLoc);
        when(jdLoc.textContent()).thenReturn("岗位入职须签署招转培协议。");
        when(page.locator(".job_msg")).thenReturn(jdLoc);

        Locator applyBtn = visibleLocator("申请职位", "apply-btn-new");
        ElementHandle btnHandle = mock(ElementHandle.class);
        when(applyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(btnHandle);
        when(page.locator(argThat(s -> s != null && s.contains("apply-btn-new")))).thenReturn(applyBtn);

        Job51Entity entity = new Job51Entity();
        entity.setJobId(189201L);
        entity.setJobTitle("Java实习生");
        entity.setCompName("某普通公司");
        entity.setJobLink("https://jobs.51job.com/chengdu/189201.html");
        entity.setDelivered(0);
        entity.setDeliveryStatus("未投递");
        entity.setJobDescription("");

        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(new Job51Config());
        worker.setBossService(bossSvc);
        worker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.SingleDeliverResult res = worker.deliverSingleJob(entity, true);
            assertFalse(res.success());
            assertTrue(res.skipped());
            assertTrue(res.message().contains("招转培"));
        }
        verify(svc, times(1)).updateDetailFields(eq(189201L), contains("招转培"), any(), any(), any(),
                any(), any(), any(), any(), any(), any(), any(), any());
        verify(svc, never()).recordDeliverAttempt();
        verify(btnHandle, never()).click(any());
    }

    @Test
    void blacklistUpdatedDuringClickAndCheckButtonProbeAbortsClick() {
        Job51Service svc = mock(Job51Service.class);
        when(svc.reserveDeliverAttempt(anyLong())).thenReturn(true);
        Job51Entity saved = new Job51Entity();
        saved.setJobId(189301L);
        saved.setJobTitle("后端开发");
        saved.setCompName("现东家科技有限公司");
        saved.setJobDescription("负责后端核心系统研发");
        saved.setDelivered(0);
        saved.setDeliveryStatus("未投递");
        when(svc.upsertObservedJob(any(), anyString(), anyBoolean()))
                .thenReturn(new Job51Service.UpsertObservationResult(saved, true, false));
        when(svc.getJob51ById(189301L)).thenReturn(saved);

        java.util.concurrent.atomic.AtomicLong blVersion = new java.util.concurrent.atomic.AtomicLong(1L);
        java.util.concurrent.atomic.AtomicBoolean blAddedLate = new java.util.concurrent.atomic.AtomicBoolean(false);
        com.zeqi.application.service.BossService bossSvc = mock(com.zeqi.application.service.BossService.class);
        when(bossSvc.getBlacklistVersion()).thenAnswer(inv -> blVersion.get());
        when(bossSvc.loadLiveBlacklistSnapshot()).thenAnswer(inv -> new com.zeqi.application.service.BossService.BlacklistSnapshot(
                blAddedLate.get() ? java.util.Set.of("现东家科技") : java.util.Set.of(),
                java.util.Set.of(),
                java.util.Set.of(),
                java.util.Set.of(),
                blVersion.get()
        ));

        Page page = mock(Page.class);
        Locator empty = emptyLocator();
        when(page.locator(anyString())).thenReturn(empty);
        java.util.concurrent.atomic.AtomicReference<String> url = new java.util.concurrent.atomic.AtomicReference<>("");
        when(page.url()).thenAnswer(inv -> url.get());
        when(page.navigate(anyString(), any())).thenAnswer(inv -> {
            url.set(inv.getArgument(0, String.class));
            return null;
        });

        Locator card = visibleLocator("后端开发", "joblist-item");
        when(card.locator(anyString())).thenReturn(empty);
        when(card.getAttribute("data-jobid")).thenReturn("189301");
        ElementHandle cardHandle = mock(ElementHandle.class);
        when(card.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(cardHandle);
        Locator applyBtn = visibleLocator("投递", "btn apply");
        ElementHandle btnHandle = mock(ElementHandle.class);
        java.util.concurrent.atomic.AtomicInteger textReadCount = new java.util.concurrent.atomic.AtomicInteger(0);
        // 模拟滚动与额度预留都通过后，进入 clickAndCheck 最后一次读取按钮状态时新增屏蔽公司（版本号 1 -> 2）
        when(btnHandle.textContent()).thenAnswer(inv -> {
            if (textReadCount.incrementAndGet() >= 2) {
                blAddedLate.set(true);
                blVersion.set(2L);
            }
            return "投递";
        });
        when(btnHandle.evaluate(anyString())).thenReturn(true);
        when(applyBtn.elementHandle(any(Locator.ElementHandleOptions.class))).thenReturn(btnHandle);
        when(card.locator("button.btn.apply")).thenReturn(applyBtn);
        when(page.locator("div.joblist-item:visible")).thenReturn(card);
        when(page.locator(argThat(s -> s != null && s.startsWith("[data-zeqi-job51-card='")))).thenReturn(card);

        Job51Config cfg = new Job51Config();
        cfg.setAutoDeliver(true);
        cfg.setKeywords(java.util.List.of("Java"));
        cfg.setFullMaxScan(1);
        Job51 worker = new Job51(svc);
        worker.setPage(page);
        worker.setConfig(cfg);
        worker.setBossService(bossSvc);
        worker.prepare();

        try (var delays = mockStatic(PlaywrightUtil.class)) {
            Job51.RunSummary summary = worker.execute(Job51.ExecutionMode.FULL_DELIVERY, true);
            assertEquals(0, summary.deliveredCount(), "clickAndCheck 内最后一次状态核验期间新增黑名单必须拦截点击");
        }
        verify(btnHandle, never()).click(any());
        verify(svc, never()).markDelivered(anyLong());
    }

    @Test
    void normalizeAndCardHrefPreferVerifiedJobs51DetailAndFallbackExtractsDomMeta() {
        assertEquals("https://jobs.51job.com/all/173710967.html", Job51.normalizeJobLink(null, 173710967L));
        assertEquals("https://jobs.51job.com/all/173710967.html",
                Job51.normalizeJobLink("https://we.51job.com/pc/jobdetail?jobId=173710967", 173710967L));
        assertEquals("https://jobs.51job.com/chengdu/173710967.html",
                Job51.normalizeJobLink("https://jobs.51job.com/chengdu/173710967.html", 173710967L));

        // 卡片上混有其他岗位链接和兜底链接时，仅采纳匹配当前 jobId 的链接，且优先保留城市 jobs.51job.com 详情页
        String picked = Job51.selectVerifiedCardHref(java.util.List.of(
                "https://jobs.51job.com/beijing/999999999.html",
                "/pc/jobdetail?jobId=173710967",
                "https://jobs.51job.com/chengdu/173710967.html"
        ), 173710967L);
        assertEquals("https://jobs.51job.com/chengdu/173710967.html", picked);
        assertTrue(Job51.isBetterJobLink("https://jobs.51job.com/chengdu/173710967.html",
                "https://jobs.51job.com/all/173710967.html"));
        assertFalse(Job51.isBetterJobLink("https://jobs.51job.com/all/173710967.html",
                "https://jobs.51job.com/chengdu/173710967.html"));

        // 详情失败诊断必须严守 isDetailedEnabled() 边界（基础诊断不写、详细诊断才写脱敏分类）
        var basicDiag = new com.zeqi.application.diagnostics.BrowserDiagnosticsService();
        Job51 workerBasic = new Job51(mock(Job51Service.class));
        org.springframework.test.util.ReflectionTestUtils.setField(workerBasic, "diagnosticsService", basicDiag);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                workerBasic, "record51jobDetailDiag", (Page) null, "SELECTOR_EMPTY",
                "https://jobs.51job.com/all/173710967.html?token=secret");
        assertTrue(basicDiag.getRecentEvents(10).stream()
                        .noneMatch(ev -> "JOB51_DETAIL_FAIL".equals(ev.code())),
                "基础诊断模式下不得记录 JOB51_DETAIL_FAIL 详细诊断");

        var detailedDiag = new com.zeqi.application.diagnostics.BrowserDiagnosticsService();
        try {
            detailedDiag.setMode(com.zeqi.application.diagnostics.DiagnosticMode.DETAILED);
        } catch (java.io.IOException e) {
            fail(e);
        }
        Job51 workerDetailed = new Job51(mock(Job51Service.class));
        org.springframework.test.util.ReflectionTestUtils.setField(workerDetailed, "diagnosticsService", detailedDiag);
        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                workerDetailed, "record51jobDetailDiag", (Page) null, "SELECTOR_EMPTY",
                "https://jobs.51job.com/all/173710967.html?token=secret");
        var events = detailedDiag.getRecentEvents(10).stream()
                .filter(ev -> "JOB51_DETAIL_FAIL".equals(ev.code()))
                .toList();
        assertEquals(1, events.size());
        assertEquals("JOB51_DETAIL_FAIL", events.get(0).code());
        assertEquals("SELECTOR_EMPTY", events.get(0).meta().get("category"));
        assertEquals("https://jobs.51job.com/all/173710967.html", events.get(0).meta().get("requestedPath"));
    }
}
