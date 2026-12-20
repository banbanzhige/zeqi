package com.zeqi.application.scoring.controller;

import com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.MonitorPlanService;
import com.zeqi.application.scoring.service.MonitorPlanService.Patch;
import com.zeqi.application.service.*;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.soe.dto.SoeModels.SoeConfigDto;
import com.zeqi.application.soe.service.SoeMonitorScheduler;
import com.zeqi.application.soe.service.SoeService;
import com.zeqi.application.wpin.dto.WpinModels.WpinConfigDto;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.gxrc.GxrcMonitorScheduler;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.scheduler.*;
import com.zeqi.worker.service.ManualBatchDeliverService;
import com.zeqi.worker.service.PlatformTaskState;
import com.zeqi.worker.wpin.WpinMonitorScheduler;
import com.zeqi.worker.zhilian.ZhilianConfig;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Map;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class MonitorPlanContractTest {
    private final BossService boss = mock(BossService.class);
    private final Job51Service job51 = mock(Job51Service.class);
    private final ZhilianService zhilian = mock(ZhilianService.class);
    private final LiepinService liepin = mock(LiepinService.class);
    private final WpinService wpin = mock(WpinService.class);
    private final GxrcService gxrc = mock(GxrcService.class);
    private final SoeService soe = mock(SoeService.class);
    private final MonitorPlanService plans = new MonitorPlanService(boss, zhilian, liepin, job51, wpin, gxrc, soe);
    private final Job51MonitorScheduler scheduler = mock(Job51MonitorScheduler.class);
    private final SoeMonitorScheduler http = mock(SoeMonitorScheduler.class);
    private final PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();
    private final QueueCenterController center = new QueueCenterController(coordinator,
            mock(ManualBatchDeliverService.class), plans, mock(JobAnalysisQueueService.class),
            mock(PlatformCommAutoSyncScheduler.class), mock(BossMonitorScheduler.class),
            mock(ZhilianMonitorScheduler.class), mock(LiepinMonitorScheduler.class), scheduler,
            mock(WpinMonitorScheduler.class), mock(GxrcMonitorScheduler.class), http,
            mock(NotificationRhythmService.class));

    MonitorPlanContractTest() {
        when(boss.loadBossConfig()).thenReturn(new BossConfig());
        when(zhilian.loadZhilianConfig()).thenReturn(new ZhilianConfig());
        when(liepin.loadLiepinConfig()).thenReturn(new LiepinConfig());
        when(job51.loadJob51Config()).thenReturn(new Job51Config());
        when(wpin.getConfig()).thenReturn(WpinConfigDto.builder().build());
        when(gxrc.getConfig()).thenReturn(GxrcConfigDto.builder().build());
        var config = SoeConfigDto.builder().monitorActiveHours("08:00-22:00").monitorIntervalMinutes(360).build();
        when(soe.getConfig()).thenReturn(config);
    }

    @Test
    void sevenSourcesNoInventedSettingsOrWakeAndNoVersionChangeOnRead() {
        var initial = center.overview();
        assertEquals(7, ((Map<?, ?>) initial.get("plans")).size());
        assertEquals(7, ((List<?>) initial.get("activities")).size());
        assertEquals(initial.get("version"), center.overview().get("version"));
        assertEquals(60, plans.read("soe").minMinutes());
        assertEquals(15, plans.read("gxrc").minMinutes());
        assertEquals(30, plans.read("wpin").minMinutes());
        verify(http, never()).runNowAsync(any(), any(), any());
        verify(scheduler, never()).triggerScanNow(any(), any());
        assertTrue(coordinator.tryAcquireBrowserSlot("boss"));
        when(http.runNowAsync(null, null, "MANUAL")).thenReturn(true);
        assertEquals(true, center.run("soe").get("success"));
        assertEquals("boss", coordinator.getActiveBrowserPlatform());
    }

    @Test
    void aliasEditDoesNotResumePlanOrClearRiskOrReturnWholeConfiguration() {
        var cfg = new Job51Config();
        cfg.setMonitorEnabled(false);
        when(job51.loadJob51Config()).thenReturn(cfg);
        doAnswer(call -> {
            assertNull(call.getArgument(0));
            cfg.setMonitorIntervalMinutes(call.getArgument(1));
            cfg.setMonitorActiveHours(call.getArgument(2));
            return null;
        }).when(job51).updateMonitorPlan(any(), any(), any());
        var response = center.updatePlan("51job", new Patch(null, 80, "22:00-06:00"));
        var plan = (MonitorPlanService.Plan) response.get("plan");
        assertEquals("job51", plan.platform());
        assertEquals(80, plan.intervalMinutes());
        assertEquals("22:00-06:00", plan.activeHours());
        assertFalse(plan.enabled());
        assertFalse(response.containsKey("config"));
        verify(scheduler).onConfigUpdated(false);
        verify(scheduler, never()).onConfigUpdated(true);
    }

    @Test
    void invalidLimitsHoursAndImplicitContactNeverPersist() {
        for (String key : MonitorPlanService.PLATFORMS) {
            var current = plans.read(key);
            assertThrows(IllegalArgumentException.class, () -> plans.update(key, new Patch(true, current.minMinutes() - 1, null)));
            assertThrows(IllegalArgumentException.class, () -> plans.update(key, new Patch(true, current.maxMinutes() + 1, null)));
            assertThrows(IllegalArgumentException.class, () -> plans.update(key, new Patch(true, null, "25:00-09:00")));
        }
        var cfg = new BossConfig();
        cfg.setAutoGreet(true);
        when(boss.loadBossConfig()).thenReturn(cfg);
        assertThrows(IllegalArgumentException.class, () -> plans.update("boss", new Patch(true, null, null)));
        assertThrows(IllegalArgumentException.class, () -> plans.read(""));
        verify(boss, never()).updateMonitorPlan(any(), any(), any());
        verify(gxrc, never()).updateMonitorPlan(any(), any(), any());
    }

    @Test
    void staleStopCannotAffectANewRunAndRemoteAccessIsGuarded() {
        var state = new PlatformTaskState();
        assertTrue(state.tryStartScan());
        String previous = state.scanId();
        state.finish();
        assertTrue(state.tryStartScan());
        when(scheduler.stopScan(any())).thenAnswer(call -> state.requestStop(call.getArgument(0)));
        assertThrows(IllegalStateException.class, () -> center.stop("51job", previous));
        assertFalse(state.isStopping());
        assertEquals(true, center.stop("job51", state.scanId()).get("success"));
        assertTrue(state.isStopping());
        var request = new MockHttpServletRequest();
        request.setRemoteAddr("192.0.2.1");
        assertThrows(ResponseStatusException.class, () -> center.requireAccess(request));
    }
}
