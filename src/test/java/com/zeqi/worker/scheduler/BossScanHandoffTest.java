package com.zeqi.worker.scheduler;

import com.microsoft.playwright.Page;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.PlatformRiskCooldown;
import com.zeqi.worker.boss.Boss;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.service.BossJobService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class BossScanHandoffTest {
    private final PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();
    private final PlaywrightManager browser = mock(PlaywrightManager.class);
    private final Page page = mock(Page.class);
    private final PreScreenScoringService scoring = mock(PreScreenScoringService.class);
    private final NotificationRhythmService notifications = mock(NotificationRhythmService.class);
    private final Boss.RunSummary result = new Boss.RunSummary(Boss.ExecutionMode.MONITOR_SCAN,
            3, 1, 1, 0, false, false, List.of(), 2, 0, 0, List.of(41L), Map.of());
    private final BossJobService service;
    private final Boss worker = mock(Boss.class);
    private final BossConfig settings = new BossConfig();
    private final ConfigService config = mock(ConfigService.class);

    BossScanHandoffTest() {
        when(browser.preservePlatformPageIfUserBrowsing("boss")).thenReturn(page);
        when(browser.isLoggedIn("boss")).thenReturn(true);
        when(browser.callTrackingLoginExpiry(eq("boss"), any(), any())).thenReturn(result);
        when(config.getBossConfig()).thenReturn(settings);
        service = new BossJobService(browser, config, mock(BossService.class), mock(PlatformRiskCooldown.class),
                provider(worker), provider(mock(PreferenceProfileService.class)), provider(scoring));
        ReflectionTestUtils.setField(service, "monitorCoordinator", coordinator);
        ReflectionTestUtils.setField(service, "notificationRhythmServiceProvider", provider(notifications));
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void onlyReadOnlyScansHandOffBrowserDuringScoring(boolean autoGreet) throws Exception {
        settings.setAutoGreet(autoGreet);
        var scoringStarted = new CountDownLatch(1);
        var finishScoring = new CountDownLatch(1);
        org.mockito.stubbing.Answer<Integer> block = call -> {
            scoringStarted.countDown();
            assertTrue(finishScoring.await(10, TimeUnit.SECONDS));
            return 3;
        };
        when(scoring.rescoreAllBossJobs(any())).thenAnswer(block);
        when(scoring.rescoreAfterScan(eq("boss"), any(), isNull())).thenAnswer(block);
        try (var tasks = Executors.newVirtualThreadPerTaskExecutor()) {
            var scan = tasks.submit(() -> service.executeMonitorScan(null, "SCHEDULED"));
            try {
                assertTrue(scoringStarted.await(5, TimeUnit.SECONDS));
                assertTrue(service.isRunning());
                assertFalse(coordinator.tryFreezeMaintenance());
                assertFalse(coordinator.tryAcquireBrowserSlot("boss"));
                assertEquals(!autoGreet, coordinator.tryAcquireBrowserSlot("51job"));
                verifyNoInteractions(notifications);
                verify(browser, times(autoGreet ? 0 : 1)).releaseScheduledBackgroundScanPage("boss", page, false);
                verify(browser, times(autoGreet ? 0 : 1)).resumeBossMonitoring();
                if (!autoGreet) assertEquals("job51", coordinator.getActiveBrowserPlatform());
            } finally {
                finishScoring.countDown();
            }
            assertEquals(result, scan.get(5, TimeUnit.SECONDS));
        }
        verify(notifications).onPlatformScanCompletedAsync("boss", Map.of(), List.of(41L));
        verify(browser).releaseScheduledBackgroundScanPage("boss", page, false);
        verify(browser).resumeBossMonitoring();
        assertFalse(service.isRunning());
        if (!autoGreet) {
            assertEquals("job51", coordinator.getActiveBrowserPlatform());
            coordinator.releaseBrowserSlot("job51");
        }
        assertTrue(coordinator.tryFreezeMaintenance());
    }

    @Test
    void scheduledKeywordPilotTracksLoginExpiry() {
        settings.setKeywords(List.of("测试"));
        settings.setAutoGreet(false);
        when(worker.executeReadOnlyMonitor(any(), any())).thenReturn(result.withLoginExpired(true));
        assertTrue(service.executeMonitorScan(null, "SCHEDULED").hitLoginExpired());
        verify(browser).markLoginExpired("boss", 0L);
        verify(browser, never()).callTrackingLoginExpiry(any(), any(), any());
        verify(browser).releaseScheduledBackgroundScanPage("boss", page, false);
        assertTrue(coordinator.tryFreezeMaintenance());
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void manualKeywordScanSharesAnotherReaderButRetainsAccountUntilScored(boolean full) {
        settings.setKeywords(List.of("测试"));
        settings.setAutoGreet(true);
        coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity("CUSTOM", 2));
        try (var other = coordinator.tryAcquire("zhilian", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
            assertNotNull(other);
            when(worker.executeReadOnlyMonitor(any(), any())).thenAnswer(call -> {
                assertTrue(other.ownsBrowser());
                assertEquals(2L, coordinator.getCoordinatorSnapshot().get("browserUsed"));
                assertFalse(coordinator.tryAcquireBrowserSlot("liepin"));
                return result;
            });
            when(scoring.rescoreAfterScan(eq("boss"), any(), isNull())).thenAnswer(call -> {
                assertEquals("zhilian", coordinator.getActiveBrowserPlatform());
                assertTrue(coordinator.isAccountBusy("boss"));
                verify(browser).resumeBossMonitoring();
                verify(browser).releaseScheduledBackgroundScanPage("boss", page, false);
                return 1;
            });
            if (full) service.executeDelivery(null, null, true, null);
            else assertEquals(result, service.executeMonitorScan(null, "MANUAL", null, null, true));
            verify(worker).setExecutionMode(full ? Boss.ExecutionMode.FULL_DELIVERY : Boss.ExecutionMode.MONITOR_SCAN);
            verify(worker).setConfig(argThat(c -> !c.getAutoGreet()));
            verify(worker).executeReadOnlyMonitor(any(), any());
            verify(browser, never()).callTrackingLoginExpiry(any(), any(), any());
            verify(notifications).onPlatformScanCompletedAsync("boss", Map.of(), List.of(41L));
            assertTrue(settings.getAutoGreet());
            assertFalse(coordinator.isAccountBusy("boss"));
        }
    }

    @Test
    void manualSchedulerCanJoinAnotherReaderButCannotJoinDelivery() throws Exception {
        settings.setKeywords(List.of("测试"));
        coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity("CUSTOM", 2));
        var scheduler = new BossMonitorScheduler(config, null, service, browser);
        ReflectionTestUtils.setField(scheduler, "monitorCoordinator", coordinator);
        try (var delivery = coordinator.tryAcquire("job51", PlatformMonitorCoordinator.Operation.DELIVERY)) {
            assertNotNull(delivery);
            assertEquals(false, scheduler.triggerScanNow(null, null, null, true).get("success"));
            verify(browser, never()).ensureLoggedInOrWake("boss");
        }
        var finished = new CountDownLatch(1);
        when(browser.ensureLoggedInOrWake("boss")).thenReturn(true);
        when(worker.executeReadOnlyMonitor(any(), any())).thenReturn(result);
        when(scoring.rescoreAfterScan(eq("boss"), any(), isNull())).thenReturn(1);
        try (var other = coordinator.tryAcquire("job51", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
            assertNotNull(other);
            assertEquals(true, scheduler.triggerScanNow(msg -> {
                if ("success".equalsIgnoreCase(msg.getType())) finished.countDown();
            }, null, null, true).get("success"));
            assertTrue(finished.await(5, TimeUnit.SECONDS));
            verify(worker).executeReadOnlyMonitor(any(), any());
            assertTrue(other.ownsBrowser());
        }
    }

    @Test
    void changedGreetingModeAfterClaimCannotRunAWriterInTheSharedSlot() {
        settings.setKeywords(List.of("测试"));
        var changed = new BossConfig();
        changed.setKeywords(List.of("测试"));
        changed.setAutoGreet(true);
        when(config.getBossConfig()).thenReturn(settings, changed);
        assertNull(service.executeMonitorScan(null, "MANUAL"));
        verify(worker, never()).executeReadOnlyMonitor(any(), any());
        verify(browser, never()).callTrackingLoginExpiry(any(), any(), any());
        verify(browser).releaseScheduledBackgroundScanPage("boss", page, false);
        assertTrue(coordinator.tryFreezeMaintenance());
    }

    @Test
    void sortedMonitorAndExpectationFeedRunInSharedReadOnlySlotWhileAutoGreetStaysExclusive() {
        var cap3 = new PlatformMonitorCoordinator(3);
        ReflectionTestUtils.setField(service, "monitorCoordinator", cap3);
        settings.setKeywords(List.of("测试"));
        settings.setMonitorPreferLatestSort(true);
        settings.setEnableExpectFeed(true);
        settings.setAutoGreet(false);
        assertTrue(BossJobService.supportsReadSteps(settings));
        assertTrue(Boss.supportsReadOnlyKeywords(settings, Boss.ExecutionMode.MONITOR_SCAN, false));
        assertTrue(Boss.supportsReadOnlyKeywords(settings, Boss.ExecutionMode.FULL_DELIVERY, true));

        // 智联与 51job 已占用 2/3 只读并行位时，Boss 开启期望推荐 + 优先最新排序仍可加入第 3 路并行
        when(worker.executeReadOnlyMonitor(any(), any())).thenReturn(result);
        try (var z = cap3.tryAcquire("zhilian", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var j = cap3.tryAcquire("job51", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
            assertNotNull(z);
            assertNotNull(j);
            assertEquals(result, service.executeMonitorScan(null, "MANUAL"));
            assertTrue(z.ownsBrowser());
            assertTrue(j.ownsBrowser());
        }
        verify(worker, times(1)).executeReadOnlyMonitor(any(), any());

        // 开启自动打招呼（非 forcePureCollect）时仍必须走独占通道，绝不走共享只读路径
        settings.setAutoGreet(true);
        assertFalse(BossJobService.supportsReadSteps(settings));
        assertEquals("开启了自动打招呼", Boss.describeExclusiveReadReason(settings, Boss.ExecutionMode.MONITOR_SCAN, false));
        assertEquals(result, service.executeMonitorScan(null, "MANUAL"));
        verify(worker, times(1)).executeReadOnlyMonitor(any(), any());
        verify(browser, times(1)).callTrackingLoginExpiry(eq("boss"), any(), any());
        verify(scoring, times(1)).rescoreAfterScan(eq("boss"), any(), isNull());
        verify(scoring, times(1)).rescoreAllBossJobs(any());
    }

    @Test
    void rejectedScoreRevisionDoesNotSendAnOldMatch() {
        settings.setAutoGreet(false);
        when(scoring.rescoreAfterScan(eq("boss"), any(), isNull())).thenReturn(0);
        assertEquals(result, service.executeMonitorScan(null, "SCHEDULED"));
        verifyNoInteractions(notifications);
        assertTrue(coordinator.tryFreezeMaintenance());
    }

    @Test
    void failedScoringDoesNotSendMatchesOrLeaveAccountLocked() {
        settings.setAutoGreet(false);
        when(scoring.rescoreAfterScan(eq("boss"), any(), isNull())).thenThrow(new IllegalStateException("模拟写入失败"));
        assertEquals(result, service.executeMonitorScan(null, "SCHEDULED"));
        verifyNoInteractions(notifications);
        assertTrue(coordinator.tryFreezeMaintenance());
    }

    @Test
    void failedBrowserStepStillReturnsItsPageAndDoesNotScoreOrNotify() {
        when(browser.callTrackingLoginExpiry(eq("boss"), any(), any()))
                .thenThrow(new IllegalStateException("模拟页面关闭"));
        assertNull(service.executeMonitorScan(null, "SCHEDULED"));
        verifyNoInteractions(scoring, notifications);
        verify(browser).releaseScheduledBackgroundScanPage("boss", page, false);
        verify(browser).resumeBossMonitoring();
        assertFalse(service.isRunning());
        assertTrue(coordinator.tryFreezeMaintenance());
    }
}
