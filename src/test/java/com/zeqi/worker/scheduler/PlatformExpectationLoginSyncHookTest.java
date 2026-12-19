package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformExpectationService;
import com.zeqi.worker.manager.PlaywrightManager;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

/**
 * 登录后自动同步自选期望的防抢焦点与防抖延迟回归测试。
 */
class PlatformExpectationLoginSyncHookTest {

    private static final String BOSS = ScoringModels.PLATFORM_BOSS;
    private final PlaywrightManager pm = mock(PlaywrightManager.class);
    private final PlatformExpectationService expService = mock(PlatformExpectationService.class);
    private final ScheduledExecutorService scheduler = mock(ScheduledExecutorService.class);
    private final ScheduledFuture<?> initial = mock(ScheduledFuture.class);
    private final ScheduledFuture<?> retry = mock(ScheduledFuture.class);
    private final PlatformExpectationLoginSyncHook hook = new PlatformExpectationLoginSyncHook(pm, expService, scheduler);

    @BeforeEach
    void setUp() {
        when(pm.isLoggedIn("boss")).thenReturn(true);
        when(pm.isAnyPlatformLoggingIn()).thenReturn(true);
        when(expService.supportsExpectationDetection(BOSS)).thenReturn(true);
        when(expService.shouldAutoSyncOnLogin(BOSS)).thenReturn(true);
        when(expService.markAutoSyncPending(BOSS)).thenReturn(42L, 43L);
        doReturn(initial).when(scheduler).schedule(any(Runnable.class), eq(6L), eq(TimeUnit.SECONDS));
        doReturn(retry).when(scheduler).schedule(any(Runnable.class), eq(5L), eq(TimeUnit.SECONDS));
    }

    @AfterEach
    void tearDown() {
        hook.shutdown();
    }

    private void notifyLogin(boolean loggedIn) {
        hook.onLoginStatusChange(new PlaywrightManager.LoginStatusChange("boss", loggedIn, System.currentTimeMillis()));
    }

    @Test
    void defersAutoSyncWhileAnotherPlatformIsActivelyLoggingIn() {
        notifyLogin(true);
        hook.runDelayedAutoSync("boss", BOSS, 42L, 0);

        verify(expService, never()).detectAndSync(anyString(), anyBoolean());
        verify(expService, never()).clearAutoSyncPending(BOSS, 42L);

        when(pm.isAnyPlatformLoggingIn()).thenReturn(false);
        hook.runDelayedAutoSync("boss", BOSS, 42L, 1);

        verify(expService).detectAndSync(BOSS, true);
        verify(expService).clearAutoSyncPending(BOSS, 42L);
    }

    @Test
    void dropsAutoSyncAtTheDeferralLimitWhileLoginIsStillActive() {
        notifyLogin(true);
        hook.runDelayedAutoSync("boss", BOSS, 42L, PlatformExpectationLoginSyncHook.MAX_LOGIN_DEFER_ATTEMPTS);

        verify(scheduler, never()).schedule(any(Runnable.class), eq(5L), eq(TimeUnit.SECONDS));
        verify(expService, never()).detectAndSync(anyString(), anyBoolean());
        verify(expService).clearAutoSyncPending(BOSS, 42L);
    }

    @Test
    void cancelsRetryWhenANewerLoginReplacesItDuringScheduling() {
        notifyLogin(true);
        doAnswer(invocation -> {
            notifyLogin(true);
            return retry;
        }).when(scheduler).schedule(any(Runnable.class), eq(5L), eq(TimeUnit.SECONDS));
        hook.runDelayedAutoSync("boss", BOSS, 42L, 0);
        verify(retry).cancel(false);

        when(pm.isAnyPlatformLoggingIn()).thenReturn(false);
        hook.runDelayedAutoSync("boss", BOSS, 42L, 1);
        verify(expService, never()).detectAndSync(anyString(), anyBoolean());
        verify(expService, never()).clearAutoSyncPending(BOSS, 43L);

        hook.runDelayedAutoSync("boss", BOSS, 43L, 0);
        verify(expService).detectAndSync(BOSS, true);
        verify(expService).clearAutoSyncPending(BOSS, 43L);
    }

    @Test
    void rechecksTheTokenAfterCheckingWhetherSyncIsAllowed() {
        notifyLogin(true);
        when(pm.isAnyPlatformLoggingIn()).thenReturn(false);
        when(expService.shouldAutoSyncOnLogin(BOSS)).thenAnswer(invocation -> {
            notifyLogin(false);
            return true;
        });

        hook.runDelayedAutoSync("boss", BOSS, 42L, 0);

        verify(expService, never()).detectAndSync(anyString(), anyBoolean());
        verify(expService).clearAutoSyncPending(BOSS, 42L);
    }

    @Test
    void usesLongerSettleDelayForLiepinAndJob51() {
        assertTrue(PlatformExpectationLoginSyncHook.resolveLoginSyncDelaySeconds(ScoringModels.PLATFORM_LIEPIN) >= 8L);
        assertTrue(PlatformExpectationLoginSyncHook.resolveLoginSyncDelaySeconds(ScoringModels.PLATFORM_JOB51) >= 8L);
        assertTrue(PlatformExpectationLoginSyncHook.resolveLoginSyncDelaySeconds(ScoringModels.PLATFORM_BOSS) >= 6L);
        assertTrue(PlatformExpectationLoginSyncHook.resolveLoginSyncDelaySeconds(ScoringModels.PLATFORM_GXRC) >= 6L);
    }

    @Test
    void triggersDelayedAutoSyncForGxrcLogin() {
        String gxrc = ScoringModels.PLATFORM_GXRC;
        when(pm.isLoggedIn("gxrc")).thenReturn(true);
        when(pm.isAnyPlatformLoggingIn()).thenReturn(false);
        when(expService.supportsExpectationDetection(gxrc)).thenReturn(true);
        when(expService.shouldAutoSyncOnLogin(gxrc)).thenReturn(true);
        when(expService.markAutoSyncPending(gxrc)).thenReturn(99L);

        hook.onLoginStatusChange(new PlaywrightManager.LoginStatusChange("gxrc", true, System.currentTimeMillis()));
        hook.runDelayedAutoSync("gxrc", gxrc, 99L, 0);

        verify(expService).detectAndSync(gxrc, true);
        verify(expService).clearAutoSyncPending(gxrc, 99L);
    }
}
