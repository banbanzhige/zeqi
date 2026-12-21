package com.zeqi.worker.service;

import com.microsoft.playwright.Page;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.service.*;
import com.zeqi.worker.job51.Job51;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.liepin.Liepin;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.zhilian.ZhiLian;
import com.zeqi.worker.zhilian.ZhilianConfig;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;

import java.util.List;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

import static com.zeqi.worker.scheduler.PlatformMonitorCoordinator.Operation.*;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/** 真实任务服务与协调器。仅模拟浏览器、采集结果和评分边界，不访问招聘平台。 */
class SharedScanReleaseTest {
    private final PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();
    private final PlaywrightManager manager = mock(PlaywrightManager.class);
    private final ConfigService settings = mock(ConfigService.class);
    private final JobTrackService tracks = mock(JobTrackService.class);
    private final PreScreenScoringService scoring = mock(PreScreenScoringService.class);
    private final PreferenceProfileDto profile = mock(PreferenceProfileDto.class);
    private final JobTrackEntity track = new JobTrackEntity();
    private final Page page = mock(Page.class);

    @ParameterizedTest
    @CsvSource({"zhilian,false", "liepin,false", "job51,false", "zhilian,true", "liepin,true", "job51,true"})
    void releasesOnlyBrowserBeforeTrackScoringAndKeepsWritesExclusive(String key, boolean contact) {
        String browserKey = "job51".equals(key) ? "51job" : key;
        coordinator.configureCapacity(new PlatformMonitorCoordinator.Capacity("CUSTOM", 2));
        when(manager.isLoggedIn(browserKey)).thenReturn(true);
        when(manager.preservePlatformPageIfUserBrowsing(browserKey)).thenReturn(page);
        track.setId(7L);
        track.setName("方向甲");
        when(tracks.resolveExecutionTracksForIds(key, List.of(7L))).thenReturn(List.of(track));
        when(tracks.getProfileForTrack(7L)).thenReturn(profile);

        doAnswer(call -> {
            assertFalse(contact);
            assertTrue(coordinator.isAccountBusy(key));
            assertNull(coordinator.tryAcquire(browserKey, READ_ONLY_STEP));
            assertNull(coordinator.tryAcquire("boss", DELIVERY));
            try (var second = coordinator.tryAcquire("boss", READ_ONLY_STEP)) {
                assertNotNull(second, "纯采集时其他平台可以并行读取");
            }
            return ((Supplier<?>) call.getArgument(2)).get();
        }).when(manager).callReadOnlyMonitor(eq(browserKey), any(), any(), any());
        doAnswer(call -> {
            assertTrue(contact);
            assertTrue(coordinator.isBrowserInUse());
            assertNull(coordinator.tryAcquire("boss", READ_ONLY_STEP), "有写操作的采集仍须独占");
            return ((Callable<?>) call.getArgument(1)).call();
        }).when(manager).callTrackingLoginExpiry(eq(browserKey), any(), any());
        doAnswer(call -> {
            assertTrue(coordinator.isBrowserInUse(), "工作页收尾之前不能释放浏览器");
            return null;
        }).when(manager).releaseScheduledBackgroundScanPage(browserKey, page, false);
        when(scoring.rescoreAfterScan(key, profile, 7L)).thenAnswer(call -> {
            verify(manager).releaseScheduledBackgroundScanPage(browserKey, page, false);
            assertFalse(coordinator.isBrowserInUse());
            assertTrue(coordinator.isAccountBusy(browserKey));
            assertFalse(coordinator.tryFreezeMaintenance());
            assertNull(coordinator.tryAcquire(key, READ_ONLY_STEP));
            try (var other = coordinator.tryAcquire("boss", DELIVERY)) {
                assertNotNull(other, "本地评分期间其他账号可以独占浏览器");
            }
            return 1;
        });

        assertNotNull(scan(key, contact));
        verify(manager, times(contact ? 0 : 1)).callReadOnlyMonitor(eq(browserKey), any(), any(), any());
        verify(manager, times(contact ? 1 : 0)).callTrackingLoginExpiry(eq(browserKey), any(), any());
        verify(manager).releaseScheduledBackgroundScanPage(browserKey, page, false);
        verify(scoring).rescoreAfterScan(key, profile, 7L);
        verifyNoMoreInteractions(scoring);
        assertFalse(coordinator.hasActiveRuns());
        assertTrue(coordinator.tryFreezeMaintenance());
        coordinator.unfreezeMaintenance();
    }

    // 故意开启平台自动联系，显式传 false 的任务中心请求必须仍走只读路径。
    private Object scan(String key, boolean contact) {
        var risk = mock(PlatformRiskCooldown.class);
        return switch (key) {
            case "zhilian" -> {
                var config = new ZhilianConfig();
                config.setAutoDeliver(true);
                when(settings.getZhilianConfig()).thenReturn(config);
                when(tracks.buildRuntimeZhilianConfig(config, track, profile)).thenReturn(config);
                var worker = mock(ZhiLian.class);
                when(worker.execute(ZhiLian.ExecutionMode.MONITOR_SCAN, contact)).thenReturn(
                        new ZhiLian.RunSummary(1, 1, 0, 0, 0, 0, 0, false, false, false, List.of(19L)));
                var service = new ZhilianJobService(manager, provider(worker), settings, mock(ZhilianService.class), risk);
                configure(service);
                yield service.executeMonitorScan(null, "MANUAL", contact, 7L);
            }
            case "liepin" -> {
                var config = new LiepinConfig();
                config.setAutoDeliver(true);
                when(settings.getLiepinConfig()).thenReturn(config);
                when(tracks.buildRuntimeLiepinConfig(config, track, profile)).thenReturn(config);
                var worker = mock(Liepin.class);
                when(worker.execute(Liepin.ExecutionMode.MONITOR_SCAN, contact)).thenReturn(
                        new Liepin.RunSummary(1, 1, 0, 0, 0, 0, 0, false, false, false, List.of(19L)));
                var service = new LiepinJobService(manager, settings, provider(worker), mock(LiepinService.class), risk);
                configure(service);
                yield service.executeMonitorScan(null, "MANUAL", contact, 7L);
            }
            case "job51" -> {
                var config = new Job51Config();
                config.setAutoDeliver(true);
                when(settings.getJob51Config()).thenReturn(config);
                when(tracks.buildRuntimeJob51Config(config, track, profile)).thenReturn(config);
                var worker = mock(Job51.class);
                when(worker.execute(Job51.ExecutionMode.MONITOR_SCAN, contact)).thenReturn(
                        new Job51.RunSummary(1, 1, 0, 0, 0, 0, 0, false, false, false, List.of(19L)));
                var service = new Job51JobService(manager, provider(worker), settings, mock(Job51Service.class), risk);
                configure(service);
                yield service.executeMonitorScan(null, "MANUAL", contact, 7L);
            }
            default -> throw new AssertionError(key);
        };
    }

    private void configure(JobPlatformService service) {
        ReflectionTestUtils.setField(service, "monitorCoordinator", coordinator);
        ReflectionTestUtils.setField(service, "jobTrackServiceProvider", provider(tracks));
        ReflectionTestUtils.setField(service, "preScreenScoringServiceProvider", provider(scoring));
    }

    @SuppressWarnings("unchecked")
    private static <T> ObjectProvider<T> provider(T value) {
        ObjectProvider<T> provider = mock(ObjectProvider.class);
        when(provider.getObject()).thenReturn(value);
        when(provider.getIfAvailable()).thenReturn(value);
        return provider;
    }
}
