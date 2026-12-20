package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.service.PendingQueueCountService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import com.zeqi.worker.utils.PendingQueueWaterlineGuard;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class PendingQueueWaterlineGuardTest {

    @Test
    void hysteresisPausesAt120HoldsAt100ResumesAt90AndRespectsZeroDisable() {
        PendingQueueWaterlineGuard guard = new PendingQueueWaterlineGuard();

        var below = guard.evaluate(119, 120, 90);
        assertFalse(below.shouldPause());
        assertFalse(guard.isPaused());

        var hit = guard.evaluate(120, 120, 90);
        assertTrue(hit.shouldPause());
        assertTrue(guard.isPaused());
        assertTrue(hit.message().contains("120"));
        assertTrue(hit.message().contains("90"));

        var middle = guard.evaluate(100, 120, 90);
        assertTrue(middle.shouldPause(), "降至 100 仍高于恢复水位 90，应维持暂停防抖");
        assertTrue(guard.isPaused());

        var resume = guard.evaluate(90, 120, 90);
        assertFalse(resume.shouldPause());
        assertTrue(resume.resumedNow());
        assertFalse(guard.isPaused());

        // 关闭水位闸（0）时不拦截
        guard.evaluate(200, 120, 90);
        assertTrue(guard.isPaused());
        var disabled = guard.evaluate(250, 0, 0);
        assertFalse(disabled.shouldPause());
        assertFalse(guard.isPaused());

        // 参数区间裁剪（纯本地水位闸保留 >= 20 下限，不再硬顶 500）
        assertEquals(120, CollectionLimitPolicy.clampPendingQueueLimit(null));
        assertEquals(0, CollectionLimitPolicy.clampPendingQueueLimit(0));
        assertEquals(20, CollectionLimitPolicy.clampPendingQueueLimit(5));
        assertEquals(999, CollectionLimitPolicy.clampPendingQueueLimit(999));
        assertEquals(90, CollectionLimitPolicy.clampPendingQueueResumeLimit(null, 120));
        assertEquals(119, CollectionLimitPolicy.clampPendingQueueResumeLimit(150, 120));
    }

    @Test
    void pendingCountExcludesIgnoredClosedDeliveredTrackedAndBlacklistedJobs() {
        PlatformJobAdapter adapter = new PlatformJobAdapter() {
            @Override public String platform() { return ScoringModels.PLATFORM_BOSS; }
            @Override public PlatformCapabilities capabilities() { return null; }
            @Override public List<CanonicalJob> listAllJobs() {
                return List.of(
                        job(1L, "k1", "好公司A", "产品经理", "张HR", BossService.OBS_ACTIVE, null, 0, 0),
                        job(2L, "k1", "好公司A", "产品经理", "张HR", BossService.OBS_ACTIVE, null, 0, 0), // duplicate key
                        job(3L, "k2", "好公司B", "数据分析", "李HR", BossService.OBS_ACTIVE, null, 1, 0), // ignored
                        job(4L, "k3", "好公司C", "运营", "王HR", BossService.OBS_CLOSED_CONFIRMED, null, 0, 0), // closed
                        job(5L, "k4", "好公司D", "后端", "赵HR", BossService.OBS_ACTIVE, "已投递", 0, 0), // delivered
                        job(6L, "k5", "黑名单外包公司", "Java", "周HR", BossService.OBS_ACTIVE, null, 0, 0), // blacklisted company
                        job(7L, "k6", "好公司E", "销售代表", "吴HR", BossService.OBS_ACTIVE, null, 0, 0), // blacklisted job
                        job(8L, "k7", "好公司F", "增长经理", "陈HR", BossService.OBS_ACTIVE, null, 0, 0),
                        job(9L, "k8", "历史公司", "财务", "金HR", BossService.OBS_ACTIVE, null, 0, 0),
                        job(10L, "k8", "历史公司", "财务", "金HR", BossService.OBS_ACTIVE, null, 1, 0),
                        CanonicalJob.builder().id(11L).jobKey("k9").hrName("林女士").hrPosition("外聘猎头").build()
                );
            }
            @Override public CanonicalJob getJobById(Long id) { return null; }
            @Override public boolean updateObservationStatus(Long id, String status) { return false; }
            @Override public int refreshObservationStaleness(int warnDays) { return 0; }
            @Override public boolean updateGeoFields(Long id, Double lon, Double lat, String d, String s) { return false; }
            @Override public boolean markDelivered(Long id) { return false; }
            @Override public Set<String> getBlackCompanies() { return Set.of("外包"); }
            @Override public Set<String> getBlackJobs() { return Set.of("销售"); }
            @Override public Set<String> getBlackRecruiters() { return Set.of("猎头"); }
        };

        assertEquals(1, adapter.countPendingUndeliveredJobs(Set.of("k7")));
    }

    @Test
    void bossSchedulerPausesScheduledScanAtWaterlineWithoutTriggeringRiskAlert() {
        ConfigService configService = mock(ConfigService.class);
        BossService bossService = mock(BossService.class);
        BossJobService bossJobService = mock(BossJobService.class);
        PlaywrightManager playwrightManager = mock(PlaywrightManager.class);
        PendingQueueCountService countService = mock(PendingQueueCountService.class);

        BossConfig cfg = new BossConfig();
        cfg.setMonitorEnabled(true);
        cfg.setMonitorActiveHours("00:00-00:00");
        cfg.setMonitorIntervalMinutes(30);
        cfg.setPendingQueueLimit(120);
        cfg.setPendingQueueResumeLimit(90);

        when(configService.getBossConfig()).thenReturn(cfg);
        when(bossJobService.isRunning()).thenReturn(false);
        when(countService.countPendingForPlatform("boss")).thenReturn(126);
        when(countService.cachedPendingForPlatform("boss")).thenReturn(126);

        BossMonitorScheduler scheduler = new BossMonitorScheduler(configService, bossService, bossJobService, playwrightManager);
        scheduler.setPendingQueueCountServiceForTest(countService);
        scheduler.setNextScanAtForTest(LocalDateTime.now().minusMinutes(1));

        assertTrue(assertDoesNotThrow(() -> scheduler.dispatchTick().join(java.time.Duration.ofSeconds(3))));

        verify(playwrightManager, never()).ensureLoggedInOrWake(anyString());
        Map<String, Object> snap = scheduler.getStatusSnapshot();
        assertEquals(Boolean.TRUE, snap.get("pausedByWaterline"));
        assertEquals(Boolean.FALSE, snap.get("pausedByRisk"), "水位闸暂停绝不能污染风控暂停 pausedByRisk");
        assertEquals(126, snap.get("pendingQueueCount"));
        assertEquals(120, snap.get("waterlineLimit"));
        assertEquals(90, snap.get("waterlineResumeAt"));

        clearInvocations(countService, configService, bossService);
        Map<String, Object> cached = scheduler.getStatusSnapshot(false);
        assertEquals(Boolean.TRUE, cached.get("pausedByWaterline"));
        assertEquals(126, cached.get("pendingQueueCount"));
        verify(countService, never()).countPendingForPlatform(anyString());
        verifyNoInteractions(configService, bossService);

        cfg.setMonitorEnabled(false);
        assertEquals(Boolean.FALSE, scheduler.getStatusSnapshot().get("pausedByWaterline"));
        assertEquals(Boolean.FALSE, scheduler.getStatusSnapshot(false).get("pausedByWaterline"));
    }

    @Test
    void failedTrackerReadKeepsLastCountForDisplayAndPreservesHysteresis() {
        var registry = mock(PlatformJobAdapterRegistry.class);
        var adapter = mock(PlatformJobAdapter.class);
        var tracker = mock(JobApplicationTrackerMapper.class);
        when(registry.find("boss")).thenReturn(Optional.of(adapter));
        when(tracker.selectList(any())).thenReturn(List.of()).thenThrow(new IllegalStateException("fixture read failed"));
        when(adapter.countPendingUndeliveredJobs(Set.of())).thenReturn(125);
        var counts = new PendingQueueCountService(registry, tracker);
        var guard = new PendingQueueWaterlineGuard();

        assertTrue(guard.evaluate(counts.countPendingForPlatform("boss"), 120, 90).shouldPause());
        assertEquals(125, counts.countPendingForPlatform("boss"));
        verify(tracker, times(1)).selectList(any());

        counts.invalidate("boss");
        assertNull(counts.countPendingForPlatform("boss"));
        assertEquals(125, counts.cachedPendingForPlatform("boss"));
        assertTrue(guard.evaluate(null, 120, 90).shouldPause());
        assertTrue(guard.evaluate(100, 120, 90).shouldPause());
        assertFalse(guard.evaluate(90, 120, 90).shouldPause());
    }

    private static CanonicalJob job(
            long id, String key, String comp, String title, String hr,
            String obs, String delivery, int ignored, int archived
    ) {
        return CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(id)
                .jobKey(key)
                .companyName(comp)
                .jobName(title)
                .hrName(hr)
                .observationStatus(obs)
                .deliveryStatus(delivery)
                .userIgnored(ignored)
                .userArchived(archived)
                .build();
    }
}
