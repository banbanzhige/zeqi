package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformExpectationService;
import com.zeqi.worker.manager.PlaywrightManager;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.*;

/**
 * T-18（P2）：登录态就绪自动同步平台自选求职期望钩子。
 * <p>
 * 规则：
 * 1. 监听 PlaywrightManager.LoginStatusChange，当某平台登录状态转为 true 时触发；
 * 2. 延迟 6–8 秒执行（避开刚登录完成的重定向期，并做同平台防抖合并）；
 * 3. 若当前任意平台仍处于主动登录扫码窗口期内，自动顺延排队，绝不弹新标签页抢占用户登录焦点；
 * 4. 仅在该平台从未同步过或距上次成功同步 > 6 小时（且不在失败短冷却期内）时触发只读同步；
 * 5. 若此时已有采集任务正在占用浏览器，自动让路跳过，绝不抢占浏览器资源。
 */
@Slf4j
@Component
public class PlatformExpectationLoginSyncHook {

    private static final long DEFAULT_LOGIN_SYNC_DELAY_SECONDS = 6L;
    private static final long REDIRECT_HEAVY_LOGIN_SYNC_DELAY_SECONDS = 8L;
    private static final long LOGIN_DEFER_RETRY_SECONDS = 5L;
    static final int MAX_LOGIN_DEFER_ATTEMPTS = 24;

    private final PlaywrightManager playwrightManager;
    private final PlatformExpectationService expectationService;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    private final ScheduledExecutorService scheduler;
    private record PendingSync(ScheduledFuture<?> future, long token) {}

    private final ConcurrentHashMap<String, PendingSync> pendingByPlatform = new ConcurrentHashMap<>();

    @Autowired
    public PlatformExpectationLoginSyncHook(PlaywrightManager playwrightManager, PlatformExpectationService expectationService) {
        this(playwrightManager, expectationService, Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "platform-expect-login-sync");
            t.setDaemon(true);
            return t;
        }));
    }

    PlatformExpectationLoginSyncHook(
            PlaywrightManager playwrightManager,
            PlatformExpectationService expectationService,
            ScheduledExecutorService scheduler
    ) {
        this.playwrightManager = playwrightManager;
        this.expectationService = expectationService;
        this.scheduler = scheduler;
    }

    @PostConstruct
    void registerListener() {
        if (playwrightManager != null) {
            playwrightManager.addLoginStatusListener(this::onLoginStatusChange);
        }
    }

    @PreDestroy
    void shutdown() {
        pendingByPlatform.forEach((platform, pending) -> {
            pending.future().cancel(false);
            expectationService.clearAutoSyncPending(platform, pending.token());
        });
        pendingByPlatform.clear();
        scheduler.shutdownNow();
    }

    static long resolveLoginSyncDelaySeconds(String canonicalPlatform) {
        if (ScoringModels.PLATFORM_LIEPIN.equals(canonicalPlatform)
                || ScoringModels.PLATFORM_JOB51.equals(canonicalPlatform)) {
            return REDIRECT_HEAVY_LOGIN_SYNC_DELAY_SECONDS;
        }
        return DEFAULT_LOGIN_SYNC_DELAY_SECONDS;
    }

    void onLoginStatusChange(PlaywrightManager.LoginStatusChange change) {
        if (change == null || change.platform() == null) {
            return;
        }
        String rawKey = change.platform().trim();
        String canonical;
        try {
            canonical = ScoringModels.normalizePlatform(rawKey);
        } catch (IllegalArgumentException ignored) {
            return;
        }
        if (!change.isLoggedIn()) {
            PendingSync prev = pendingByPlatform.remove(canonical);
            if (prev != null) {
                prev.future().cancel(false);
                expectationService.clearAutoSyncPending(canonical, prev.token());
            }
            return;
        }
        if (!expectationService.supportsExpectationDetection(canonical)) {
            return;
        }
        if (!expectationService.shouldAutoSyncOnLogin(canonical)) {
            log.debug("平台 {} 在冷却期内，跳过登录自动同步自选期望", canonical);
            return;
        }
        PendingSync prev = pendingByPlatform.remove(canonical);
        if (prev != null) {
            prev.future().cancel(false);
        }
        long token = expectationService.markAutoSyncPending(canonical);
        long delaySec = resolveLoginSyncDelaySeconds(canonical);
        ScheduledFuture<?> next = scheduler.schedule(
                () -> runDelayedAutoSync(rawKey, canonical, token, 0),
                delaySec,
                TimeUnit.SECONDS
        );
        pendingByPlatform.put(canonical, new PendingSync(next, token));
    }

    void runDelayedAutoSync(String rawKey, String canonical, long token, int deferAttempt) {
        PendingSync current = pendingByPlatform.get(canonical);
        if (current == null || current.token() != token) {
            return;
        }
        boolean deferred = false;
        try {
            if (!playwrightManager.isLoggedIn(rawKey)) {
                return;
            }
            if (playwrightManager.isAnyPlatformLoggingIn()) {
                if (deferAttempt >= MAX_LOGIN_DEFER_ATTEMPTS) {
                    log.debug("平台 {} 等待登录窗口结束超时，跳过本轮自动同步", canonical);
                    return;
                }
                ScheduledFuture<?> retry = scheduler.schedule(
                        () -> runDelayedAutoSync(rawKey, canonical, token, deferAttempt + 1),
                        LOGIN_DEFER_RETRY_SECONDS,
                        TimeUnit.SECONDS
                );
                deferred = pendingByPlatform.replace(canonical, current, new PendingSync(retry, token));
                if (!deferred) {
                    retry.cancel(false);
                    return;
                }
                if (deferAttempt == 0) {
                    log.info("检测到仍有平台处于登录扫码过程中，{} 自动同步自选期望已顺延排队（避免抢占登录页焦点）", canonical);
                }
                return;
            }
            if (monitorCoordinator != null && (monitorCoordinator.isBrowserInUse() || monitorCoordinator.isAccountBusy(canonical))) {
                log.info("正在执行采集任务，登录自动同步自选期望已自动让路");
                return;
            }
            if (!expectationService.shouldAutoSyncOnLogin(canonical) || !current.equals(pendingByPlatform.get(canonical))) {
                return;
            }
            var res = expectationService.detectAndSync(canonical, true);
            log.info("登录自动同步 {} 自选求职期望完成：{}", canonical, res != null ? res.message() : "");
        } catch (Exception e) {
            log.debug("登录自动同步 {} 自选求职期望异常（忽略）: {}", canonical, e.getMessage());
        } finally {
            if (!deferred && pendingByPlatform.remove(canonical, current)) {
                expectationService.clearAutoSyncPending(canonical, token);
            }
        }
    }
}
