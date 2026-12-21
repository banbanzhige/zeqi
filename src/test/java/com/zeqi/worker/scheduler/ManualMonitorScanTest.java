package com.zeqi.worker.scheduler;

import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformMonitorPlugin;
import com.zeqi.application.scoring.platform.PlatformMonitorPluginRegistry;
import org.junit.jupiter.api.Test;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.support.GenericApplicationContext;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.service.Job51JobService;
import com.zeqi.worker.service.LiepinJobService;
import com.zeqi.worker.service.ZhilianJobService;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ManualMonitorScanTest {

    @Test
    void pluginCanRequireExclusiveSchedulingWithoutChangingTheQueue() {
        var plugin = mock(PlatformMonitorPlugin.class);
        when(plugin.platform()).thenReturn("eighth");
        when(plugin.capabilities()).thenReturn(PlatformCapabilities.builder()
                .platform("eighth").displayName("样本").supportsMonitor(true).supportsInterleavedRead(false).build());
        var coordinator = new PlatformMonitorCoordinator(3);
        try (var context = new GenericApplicationContext()) {
            context.registerBean(PlatformMonitorPluginRegistry.class,
                    () -> new PlatformMonitorPluginRegistry(java.util.List.of(plugin)));
            context.refresh();
            coordinator.loadCapabilities(new ContextRefreshedEvent(context));
            try (var first = coordinator.tryAcquire("boss", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
                assertTrue(first.sharedRead());
                assertTrue(coordinator.canJoinReadOnlyScan("51job"));
                assertEquals(false, coordinator.canJoinReadOnlyScan("eighth"));
                assertEquals(null, coordinator.tryAcquire("eighth", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP));
            }
            try (var single = coordinator.tryAcquire("eighth", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
                assertEquals(false, single.sharedRead());
                assertEquals(false, coordinator.canJoinReadOnlyScan("liepin"));
                assertEquals("样本", coordinator.getCoordinatorSnapshot().get("activePlatformLabel"));
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
            "boss, true", "boss, false",
            "liepin, true", "liepin, false",
            "zhilian, true", "zhilian, false",
            "job51, true", "job51, false"
    })
    void busyScanReturnsBeforeWakingBrowser(String platform, boolean localBusy) {
        var playwright = mock(PlaywrightManager.class);
        var coordinator = new PlatformMonitorCoordinator();
        if (!localBusy) {
            assertTrue(coordinator.tryAcquireBrowserSlot(platform.equals("boss") ? "liepin" : "boss"));
        }

        Map<String, Object> result = switch (platform) {
            case "boss" -> {
                var service = mock(BossJobService.class);
                when(service.isRunning()).thenReturn(localBusy);
                var scheduler = new BossMonitorScheduler(null, null, service, playwright);
                ReflectionTestUtils.setField(scheduler, "monitorCoordinator", coordinator);
                yield scheduler.triggerScanNow(null);
            }
            case "liepin" -> {
                var service = mock(LiepinJobService.class);
                when(service.isRunning()).thenReturn(localBusy);
                yield new LiepinMonitorScheduler(null, null, service, playwright, coordinator).triggerScanNow(null);
            }
            case "zhilian" -> {
                var service = mock(ZhilianJobService.class);
                when(service.isRunning()).thenReturn(localBusy);
                yield new ZhilianMonitorScheduler(null, null, service, playwright, coordinator).triggerScanNow(null);
            }
            case "job51" -> {
                var service = mock(Job51JobService.class);
                when(service.isRunning()).thenReturn(localBusy);
                yield new Job51MonitorScheduler(null, null, service, playwright, coordinator).triggerScanNow(null);
            }
            default -> throw new IllegalArgumentException(platform);
        };

        assertEquals(false, result.get("success"));
        assertTrue(result.get("message").toString().contains(localBusy ? "任务正在运行" : "另一平台正在使用抓取浏览器"));
        verifyNoInteractions(playwright);
    }
}
