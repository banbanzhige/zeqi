package com.zeqi.worker.scheduler;

import com.zeqi.application.controller.BossController;
import com.zeqi.application.controller.JobController;
import com.zeqi.application.controller.LiepinController;
import com.zeqi.application.controller.ZhilianController;
import com.zeqi.application.entity.Job51ConfigEntity;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformMonitorPlugin;
import com.zeqi.application.scoring.platform.PlatformMonitorPluginRegistry;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.boss.BossConfig;
import com.zeqi.worker.job51.Job51Config;
import com.zeqi.worker.liepin.LiepinConfig;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.service.Job51JobService;
import com.zeqi.worker.service.LiepinJobService;
import com.zeqi.worker.service.ZhilianJobService;
import com.zeqi.worker.zhilian.ZhilianConfig;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.context.event.ContextRefreshedEvent;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.test.util.ReflectionTestUtils;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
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
        String msg = result.get("message").toString();
        assertFalse(msg.contains("null"), msg);
        assertTrue(localBusy ? msg.contains("任务正在运行") : (msg.contains("独占浏览器") || msg.contains("正在采集") || msg.contains("正在使用抓取浏览器")), msg);
        verifyNoInteractions(playwright);
    }

    @ParameterizedTest
    @CsvSource({
            "boss, DELIVERY, 2", "boss, READ_ONLY_STEP, 1",
            "zhilian, DELIVERY, 2", "zhilian, READ_ONLY_STEP, 1",
            "liepin, DELIVERY, 2", "liepin, READ_ONLY_STEP, 1",
            "job51, DELIVERY, 2", "job51, READ_ONLY_STEP, 1"
    })
    void readOnlyTriggersAndScheduledTicksRespectDeliveryExclusiveAndCapacityOne(
            String platform, PlatformMonitorCoordinator.Operation activeOp, int capacity) {
        var playwright = mock(PlaywrightManager.class);
        var coordinator = new PlatformMonitorCoordinator(capacity);
        String other = platform.equals("boss") ? "liepin" : "boss";
        try (var occupied = coordinator.tryAcquire(other, activeOp)) {
            assertTrue(occupied != null);
            var configService = mock(ConfigService.class);
            var bossCfg = new BossConfig();
            bossCfg.setMonitorEnabled(true);
            bossCfg.setMonitorActiveHours("00:00-23:59");
            bossCfg.setAutoGreet(false);
            bossCfg.setKeywords(List.of("运营"));
            when(configService.getBossConfig()).thenReturn(bossCfg);

            var zlCfg = new ZhilianConfig();
            zlCfg.setMonitorEnabled(true);
            zlCfg.setMonitorActiveHours("00:00-23:59");
            zlCfg.setAutoDeliver(false);
            when(configService.getZhilianConfig()).thenReturn(zlCfg);

            var lpCfg = new LiepinConfig();
            lpCfg.setMonitorEnabled(true);
            lpCfg.setMonitorActiveHours("00:00-23:59");
            lpCfg.setAutoDeliver(false);
            when(configService.getLiepinConfig()).thenReturn(lpCfg);

            var j51Cfg = new Job51Config();
            j51Cfg.setMonitorEnabled(true);
            j51Cfg.setMonitorActiveHours("00:00-23:59");
            j51Cfg.setAutoDeliver(false);
            when(configService.getJob51Config()).thenReturn(j51Cfg);

            Map<String, Object> manualResp = switch (platform) {
                case "boss" -> {
                    var scheduler = new BossMonitorScheduler(configService, null, mock(BossJobService.class), playwright);
                    ReflectionTestUtils.setField(scheduler, "monitorCoordinator", coordinator);
                    ReflectionTestUtils.setField(scheduler, "nextScanAt", LocalDateTime.now().minusMinutes(1));
                    ReflectionTestUtils.invokeMethod(scheduler, "checkSchedule");
                    yield scheduler.triggerScanNowForTracks(null, null, null, true);
                }
                case "zhilian" -> {
                    var scheduler = new ZhilianMonitorScheduler(configService, null, mock(ZhilianJobService.class), playwright, coordinator);
                    ReflectionTestUtils.setField(scheduler, "nextScanAt", LocalDateTime.now().minusMinutes(1));
                    scheduler.tick();
                    yield scheduler.triggerScanNowForTracks(null, false, null);
                }
                case "liepin" -> {
                    var scheduler = new LiepinMonitorScheduler(configService, null, mock(LiepinJobService.class), playwright, coordinator);
                    ReflectionTestUtils.setField(scheduler, "nextScanAt", LocalDateTime.now().minusMinutes(1));
                    scheduler.tick();
                    yield scheduler.triggerScanNowForTracks(null, false, null);
                }
                case "job51" -> {
                    var scheduler = new Job51MonitorScheduler(configService, null, mock(Job51JobService.class), playwright, coordinator);
                    ReflectionTestUtils.setField(scheduler, "nextScanAt", LocalDateTime.now().minusMinutes(1));
                    scheduler.tick();
                    yield scheduler.triggerScanNowForTracks(null, false, null);
                }
                default -> throw new IllegalArgumentException(platform);
            };

            assertEquals(false, manualResp.get("success"));
            String msg = manualResp.get("message").toString();
            assertFalse(msg.contains("null"), "繁忙提示绝不能暴露 null: " + msg);
            assertFalse(msg.contains("(boss)") || msg.contains("（boss）") || msg.contains("（liepin）"),
                    "繁忙提示应使用中文平台名而非内部英文码: " + msg);
            if (activeOp == PlatformMonitorCoordinator.Operation.DELIVERY) {
                assertTrue(msg.contains("投递任务"), msg);
            } else {
                assertTrue(msg.contains("并行上限（1/1）"), msg);
            }
            verifyNoInteractions(playwright);
        }
    }

    @ParameterizedTest
    @CsvSource({"boss", "zhilian", "liepin", "job51"})
    void startControllersRespectOmittedReadOnlyDefaultAcrossBusyAndSharedSlots(String platform) {
        String other = platform.equals("boss") ? "liepin" : "boss";

        // 1. 另一平台独占 DELIVERY（即便容量=2）时，省略 autoDeliver 的 /start 必须直接拒收且不唤醒浏览器
        var playwrightBlocked = mock(PlaywrightManager.class);
        var busyCoordinator = new PlatformMonitorCoordinator(2);
        try (var ignored = busyCoordinator.tryAcquire(other, PlatformMonitorCoordinator.Operation.DELIVERY)) {
            var resp = invokeStart(platform, playwrightBlocked, busyCoordinator);
            assertEquals(400, resp.getStatusCode().value());
            assertEquals("busy", resp.getBody().get("status"));
            verifyNoInteractions(playwrightBlocked);
        }

        // 2. 容量=2 且另一平台仅持有 READ_ONLY_STEP 时，省略 autoDeliver（配置默认为纯采集）应允许通过忙碌门禁并进入登录校验
        var playwrightAllowed = mock(PlaywrightManager.class);
        var sharedCoordinator = new PlatformMonitorCoordinator(2);
        try (var ignored = sharedCoordinator.tryAcquire(other, PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
            var resp = invokeStart(platform, playwrightAllowed, sharedCoordinator);
            assertEquals("not_logged_in", resp.getBody().get("status"));
            verify(playwrightAllowed).ensureLoggedInOrWake(platform.equals("job51") ? "51job" : platform);
        }
    }

    @Test
    void queuedDeliveryWaitingOnItsOwnBusyAccountDoesNotHeadOfLineBlockOtherPlatforms() {
        var coordinator = new PlatformMonitorCoordinator(2);
        try (var bossPostScan = coordinator.tryAcquire("boss", PlatformMonitorCoordinator.Operation.SCAN)) {
            // Boss 已释放浏览器，但账号槽仍在做扫描后置评分
            bossPostScan.releaseBrowser();
            try (var bossDeliveryWait = coordinator.queueDelivery("boss")) {
                assertEquals(false, bossDeliveryWait.ready(), "Boss 自身账号仍在扫尾，其投递暂不可领取");
                assertEquals(false, coordinator.deliveryBusy("liepin"), "等待自身账号的 Boss 投递不应队头阻塞猎聘");
                assertTrue(coordinator.canJoinReadOnlyScan("liepin"), "猎聘应可正常进入只读采集");
                try (var liepinRead = coordinator.tryAcquire("liepin", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
                    assertTrue(liepinRead != null);
                }
                try (var liepinDeliveryWait = coordinator.queueDelivery("liepin")) {
                    assertTrue(liepinDeliveryWait.ready(), "猎聘账号空闲且浏览器空闲时应立即就绪");
                    try (var claimed = liepinDeliveryWait.claim()) {
                        assertTrue(claimed != null && claimed.ownsBrowser());
                    }
                }
            }
        }

        // 反之，当队列头部的 Boss 投递自身账号空闲、只是在等别的平台归还浏览器时，仍应公平阻止新任务插队
        try (var zhilianScan = coordinator.tryAcquire("zhilian", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var bossDeliveryWait = coordinator.queueDelivery("boss")) {
            assertTrue(coordinator.deliveryBusy("liepin"), "公平等待浏览器的投递应阻止其他平台继续插队");
            assertEquals(false, coordinator.canJoinReadOnlyScan("liepin"));
            assertEquals(null, coordinator.tryAcquire("liepin", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP));
            assertEquals(false, bossDeliveryWait.ready());
        }
    }

    @Test
    void busyMessagesUseChinesePlatformNamesAndExplainBossExclusiveReasons() {
        // 1) 2/2 满额时不暴露 null，给出双平台中文名与上限
        var cap2 = new PlatformMonitorCoordinator(2);
        try (var z = cap2.tryAcquire("zhilian", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var j = cap2.tryAcquire("job51", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
            assertTrue(z != null && j != null);
            String msg = cap2.describeBusyMessage("liepin", null);
            assertEquals("智联招聘、51job正在采集，已达到并行上限（2/2），请稍候再试", msg);
            assertFalse(msg.contains("null"));
        }

        // 2) 2/3 容量下 Boss 开启期望推荐与优先最新排序（纯采集）可直接加入第 3 路并行；开启自动打招呼则明确提示独占原因
        var cap3 = new PlatformMonitorCoordinator(3);
        try (var z = cap3.tryAcquire("zhilian", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP);
             var j = cap3.tryAcquire("job51", PlatformMonitorCoordinator.Operation.READ_ONLY_STEP)) {
            assertTrue(z != null && j != null);
            var readOnlyCfg = new BossConfig();
            readOnlyCfg.setAutoGreet(false);
            readOnlyCfg.setEnableKeywordSearch(true);
            readOnlyCfg.setEnableExpectFeed(true);
            readOnlyCfg.setMonitorPreferLatestSort(true);
            assertTrue(com.zeqi.worker.boss.Boss.supportsReadOnlyKeywords(
                    readOnlyCfg, com.zeqi.worker.boss.Boss.ExecutionMode.MONITOR_SCAN, false));
            assertEquals(null, com.zeqi.worker.boss.Boss.describeExclusiveReadReason(
                    readOnlyCfg, com.zeqi.worker.boss.Boss.ExecutionMode.MONITOR_SCAN, false));
            assertTrue(cap3.canJoinReadOnlyScan("boss"));

            var autoGreetCfg = new BossConfig();
            autoGreetCfg.setAutoGreet(true);
            String reason = com.zeqi.worker.boss.Boss.describeExclusiveReadReason(
                    autoGreetCfg, com.zeqi.worker.boss.Boss.ExecutionMode.MONITOR_SCAN, false);
            assertEquals("开启了自动打招呼", reason);
            String msg = cap3.describeBusyMessage("boss", reason);
            assertEquals("Boss直聘本轮开启了自动打招呼，需要独占浏览器，请等待智联招聘、51job采集结束", msg);
        }

        // 3) Boss 正在独占采集时，2 路容量下智联被拦给出清晰中文说明，不再出现（boss）
        try (var b = cap2.tryAcquire("boss", PlatformMonitorCoordinator.Operation.EXCLUSIVE_READ)) {
            assertTrue(b != null);
            String msg = cap2.describeBusyMessage("zhilian", null);
            assertEquals("Boss直聘正在独占浏览器采集，请等待其结束后再试", msg);
            var snap = cap2.getCoordinatorSnapshot();
            assertEquals(true, snap.get("hasExclusiveRun"));
            assertEquals("Boss直聘", snap.get("exclusivePlatformLabel"));
        }

        // 4) 投递占用时优先提示正在处理投递
        try (var d = cap2.tryAcquire("boss", PlatformMonitorCoordinator.Operation.DELIVERY)) {
            assertTrue(d != null);
            String msg = cap2.describeBusyMessage("zhilian", null);
            assertEquals("正在处理Boss直聘投递任务，请等待平台返回结果后再试", msg);
        }
    }

    private static org.springframework.http.ResponseEntity<Map<String, Object>> invokeStart(
            String platform, PlaywrightManager playwright, PlatformMonitorCoordinator coordinator) {
        return switch (platform) {
            case "boss" -> {
                var cfgSvc = mock(ConfigService.class);
                var bossCfg = new BossConfig();
                bossCfg.setAutoGreet(false);
                bossCfg.setKeywords(List.of("运营"));
                when(cfgSvc.getBossConfig()).thenReturn(bossCfg);
                var ctrl = new BossController(mock(BossJobService.class), playwright, mock(BossMonitorScheduler.class));
                ReflectionTestUtils.setField(ctrl, "monitorCoordinator", coordinator);
                ReflectionTestUtils.setField(ctrl, "configService", cfgSvc);
                yield ctrl.startBoss(null, Map.of());
            }
            case "zhilian" -> {
                var svc = mock(ZhilianService.class);
                var entity = new ZhilianConfigEntity();
                entity.setAutoDeliver(0);
                when(svc.getFirstConfig()).thenReturn(entity);
                var ctrl = new ZhilianController();
                ReflectionTestUtils.setField(ctrl, "zhilianService", svc);
                ReflectionTestUtils.setField(ctrl, "zhilianJobService", mock(ZhilianJobService.class));
                ReflectionTestUtils.setField(ctrl, "playwrightManager", playwright);
                ReflectionTestUtils.setField(ctrl, "monitorCoordinator", coordinator);
                yield ctrl.startZhilianJob(null, Map.of());
            }
            case "liepin" -> {
                var svc = mock(LiepinService.class);
                var entity = new LiepinConfigEntity();
                entity.setAutoDeliver(0);
                when(svc.getFirstConfig()).thenReturn(entity);
                var ctrl = new LiepinController();
                ReflectionTestUtils.setField(ctrl, "liepinService", svc);
                ReflectionTestUtils.setField(ctrl, "liepinJobService", mock(LiepinJobService.class));
                ReflectionTestUtils.setField(ctrl, "playwrightManager", playwright);
                ReflectionTestUtils.setField(ctrl, "monitorCoordinator", coordinator);
                yield ctrl.startLiepinJob(null, Map.of());
            }
            case "job51" -> {
                var svc = mock(Job51Service.class);
                var entity = new Job51ConfigEntity();
                entity.setAutoDeliver(0);
                when(svc.getFirstConfig()).thenReturn(entity);
                var ctrl = new JobController(svc, mock(Job51JobService.class), playwright, null);
                ReflectionTestUtils.setField(ctrl, "monitorCoordinator", coordinator);
                yield ctrl.start51jobJob(null, Map.of());
            }
            default -> throw new IllegalArgumentException(platform);
        };
    }
}
