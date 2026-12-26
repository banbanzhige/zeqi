package com.zeqi.worker.manager;

import com.microsoft.playwright.Page;
import com.microsoft.playwright.Request;
import com.microsoft.playwright.Response;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

import static com.zeqi.worker.scheduler.PlatformMonitorCoordinator.Operation.READ_ONLY_STEP;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class ReadOnlyBrowserStepsTest {
    private final PlaywrightManager manager = new PlaywrightManager();
    private final PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();
    private final PlatformMonitorCoordinator.Run run = coordinator.tryAcquire("boss", READ_ONLY_STEP);
    private final AtomicBoolean stop = new AtomicBoolean();
    private final AtomicLong clock = new AtomicLong();
    private final ReadOnlyBrowserSteps steps = new ReadOnlyBrowserSteps(manager, run, stop::get, clock::get);

    @AfterEach
    void cleanup() {
        run.close();
        manager.destroy();
    }

    @Test
    @SuppressWarnings("unchecked")
    void accountSwitchPreventsOldClicksNavigationAndLoginExpiry() {
        var generations = (java.util.Map<String, Long>) org.springframework.test.util.ReflectionTestUtils
                .getField(manager, "sessionGenerations");
        var login = (java.util.Map<String, Boolean>) org.springframework.test.util.ReflectionTestUtils
                .getField(manager, "loginStatus");
        assertEquals(1, steps.call(() -> 1));
        generations.put("boss", 1L);
        login.put("boss", true);
        assertThrows(java.util.concurrent.CancellationException.class, () -> steps.call(() -> fail("旧任务不能点击")));
        assertThrows(java.util.concurrent.CancellationException.class, () -> steps.navigate(null, "about:blank"));
        manager.markLoginExpired("boss", 0L);
        assertEquals(true, login.get("boss"));
        assertTrue(run.ownsBrowser());
    }

    @Test
    void identityNotThreadNameControlsReentry() throws Exception {
        Thread owner = manager.callOnPlaywright(Thread::currentThread);
        var result = new FutureTask<>(() -> steps.call(() -> manager.callOnPlaywright(Thread::currentThread)));
        Thread.ofVirtual().name(owner.getName()).start(result);
        assertSame(owner, result.get(3, TimeUnit.SECONDS));
        assertFalse(owner.isVirtual());
    }

    @Test
    void stopOrExpiryBeforeDispatchPreventsTheAction() throws Exception {
        var clicks = new AtomicInteger();
        var page = mock(Page.class);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            for (boolean cancel : new boolean[]{false, true}) {
                var gate = blockController();
                try {
                    var queued = workers.submit(() -> steps.readAfterAction(page, url -> true, clicks::incrementAndGet,
                            Duration.ofSeconds(1)));
                    awaitQueued();
                    if (cancel) stop.set(true);
                    else clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
                    gate.countDown();
                    var error = assertThrows(ExecutionException.class, () -> queued.get(3, TimeUnit.SECONDS));
                    if (cancel) assertInstanceOf(CancellationException.class, error.getCause());
                    else assertInstanceOf(TimeoutException.class, error.getCause());
                    assertFalse(manager.hasPendingBrowserEvents());
                } finally {
                    gate.countDown();
                }
            }
        }
        assertEquals(0, clicks.get());
        verifyNoInteractions(page);
    }

    @Test
    void interruptedQueuedCommandIsWithdrawnButInFlightCommandReturnsItsResult() throws Exception {
        var gate = blockController();
        var clicks = new AtomicInteger();
        var queued = new FutureTask<>(() -> manager.callOnPlaywright(clicks::incrementAndGet));
        Thread caller = Thread.startVirtualThread(queued);
        try {
            awaitQueued();
            caller.interrupt();
            var error = assertThrows(ExecutionException.class, () -> queued.get(3, TimeUnit.SECONDS));
            assertInstanceOf(InterruptedException.class, error.getCause().getCause());
        } finally {
            gate.countDown();
        }
        var started = new CountDownLatch(1);
        var finish = new CountDownLatch(1);
        var running = new FutureTask<>(() -> {
            int result = steps.call(() -> {
                started.countDown();
                await(finish);
                return clicks.incrementAndGet();
            });
            assertTrue(Thread.currentThread().isInterrupted());
            return result;
        });
        Thread waiter = Thread.startVirtualThread(running);
        try {
            assertTrue(started.await(3, TimeUnit.SECONDS));
            waiter.interrupt();
            assertThrows(TimeoutException.class, () -> running.get(100, TimeUnit.MILLISECONDS));
            assertFalse(coordinator.tryAcquireBrowserSlot("job51"));
        } finally {
            finish.countDown();
        }
        assertEquals(1, running.get(3, TimeUnit.SECONDS));
    }

    @Test
    void stopWhileWaitingDetachesListenersAndLateResponseCannotFinishAnotherRead() throws Exception {
        var page = mock(Page.class);
        var old = mock(Request.class);
        var fresh = mock(Request.class);
        var response = mock(Response.class);
        when(old.method()).thenReturn("GET");
        when(fresh.method()).thenReturn("GET");
        when(old.url()).thenReturn("/jobs");
        when(fresh.url()).thenReturn("/jobs");
        when(fresh.response()).thenReturn(response);
        when(response.ok()).thenReturn(true);
        when(response.text()).thenReturn("新一轮");
        var started = new AtomicReference<Consumer<Request>>();
        var finished = new AtomicReference<Consumer<Request>>();
        doAnswer(call -> { started.set(call.getArgument(0)); return null; }).when(page).onRequest(any());
        doAnswer(call -> { finished.set(call.getArgument(0)); return null; }).when(page).onRequestFinished(any());
        doAnswer(call -> { stop.set(true); return null; }).when(page).waitForTimeout(anyDouble());
        assertThrows(CancellationException.class, () -> steps.readAfterAction(page, "/jobs"::equals,
                () -> started.get().accept(old), Duration.ofSeconds(2)));
        assertFalse(manager.hasPendingBrowserEvents());
        var late = finished.get();
        stop.set(false);
        var text = steps.readAfterAction(page, "/jobs"::equals, () -> {
            started.get().accept(fresh);
            late.accept(old);
            finished.get().accept(old);
            finished.get().accept(fresh);
        }, Duration.ofSeconds(2));
        assertEquals("新一轮", text);
        verify(old, never()).response();
        verify(page, times(2)).offRequest(any());
        verify(page, times(2)).offRequestFinished(any());
        verify(page, times(2)).offRequestFailed(any());
    }

    @Test
    void aClosedPageEndsOnlyItsOwnWaitAndLeavesControllerUsable() {
        var page = mock(Page.class);
        when(page.isClosed()).thenReturn(true);
        assertThrows(IllegalStateException.class, () -> steps.readAfterAction(page, url -> true,
                () -> {}, Duration.ofSeconds(2)));
        assertFalse(manager.hasPendingBrowserEvents());
        assertEquals("ok", manager.callOnPlaywright(() -> "ok"));
    }

    @Test
    void fourWakeRequestsDoNotPinTheTwoCarriersWhileBrowserIsBusy() throws Exception {
        var pm = spy(manager);
        doAnswer(call -> {
            assertTrue(manager.onPlaywrightThread());
            return true;
        }).when(pm).isPlatformReady(any());
        var gate = blockController();
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            try {
                var calls = java.util.List.of("boss", "job51", "zhilian", "liepin").stream()
                        .map(key -> workers.submit(() -> pm.ensurePlatformReady(key))).toList();
                assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
                    while (manager.getPlaywrightQueueDepth().get() < 4) Thread.sleep(1);
                });
                assertTrue(workers.submit(() -> Thread.currentThread().isVirtual()).get(2, TimeUnit.SECONDS));
                gate.countDown();
                for (var call : calls) call.get(2, TimeUnit.SECONDS);
            } finally {
                gate.countDown();
            }
        }
    }

    @Test
    void replacedRunCannotReadOrReleaseTheNextRun() {
        run.close();
        try (var next = coordinator.tryAcquire("boss", READ_ONLY_STEP)) {
            next.setTrack(2L, "方向乙");
            run.setTrack(1L, "方向甲");
            run.close();
            coordinator.releaseBrowserSlot("boss");
            assertThrows(CancellationException.class, () -> steps.call(() -> fail("旧命令不应执行")));
            assertTrue(next.ownsBrowser());
            assertEquals(2L, coordinator.getActiveTrackInfo().trackId());
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void activeLoginWindowRemainsEligibleWhileAnotherPlatformWaitsForBrowserEvents() {
        org.springframework.test.util.ReflectionTestUtils.setField(manager, "monitorCoordinator", coordinator);
        var initialized = (java.util.Set<String>) org.springframework.test.util.ReflectionTestUtils.getField(manager, "initializedPlatforms");
        initialized.add("boss");
        initialized.add("liepin");

        manager.beginEventWait();
        try {
            assertTrue(manager.hasPendingBrowserEvents());
            assertFalse(manager.hasActiveLoginWindowPlatform(), "未进入主动登录窗口时不应在事件等待期间放行轮询");

            // boss 正占用当前账号（run 已持有 boss），即便标记了登录窗口也不应探查正在采集的平台
            manager.markLoginInteractionActive("boss");
            assertFalse(manager.isPlatformInActiveLoginWindow("boss", System.currentTimeMillis()));

            // 猎聘账号空闲且处于主动扫码窗口，并发事件等待期间应放行探测
            manager.markLoginInteractionActive("liepin");
            assertTrue(manager.isPlatformInActiveLoginWindow("liepin", System.currentTimeMillis()));
            assertTrue(manager.hasActiveLoginWindowPlatform());

            manager.clearLoginInteraction("liepin");
            assertFalse(manager.hasActiveLoginWindowPlatform());
        } finally {
            manager.endEventWait();
        }
    }

    @Test
    void cleanupStillDetachesListenersAfterControlThreadUnblocks() throws Exception {
        var detached = new CountDownLatch(1);
        var gate = blockController();
        try {
            steps.cleanup(detached::countDown, Duration.ofMillis(100));
            assertEquals(1L, detached.getCount(), "控制线程阻塞时应先超时放行调用方");
            gate.countDown();
            assertTrue(detached.await(3, TimeUnit.SECONDS), "控制线程恢复后已排队的解绑清理命令必须继续执行");
        } finally {
            gate.countDown();
        }
    }

    private CountDownLatch blockController() throws InterruptedException {
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        manager.runOnPlaywright(() -> {});
        manager.getPlaywrightExecutor().execute(() -> {
            entered.countDown();
            await(release);
        });
        assertTrue(entered.await(3, TimeUnit.SECONDS));
        return release;
    }

    private void awaitQueued() {
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            while (!manager.isPlaywrightBusy()) Thread.sleep(1);
        });
    }

    private static void await(CountDownLatch gate) {
        try {
            assertTrue(gate.await(8, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }
}
