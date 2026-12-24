package com.zeqi.worker.scheduler;

import com.zeqi.application.scoring.dto.M3DecisionModels.CommAutoSyncConfigDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.worker.manager.PlaywrightManager;
import jakarta.annotation.PreDestroy;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.time.LocalTime;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 「面试与 Offer」平台动态克制型自动只读拉取调度器（方案 2）：
 * 1. 扫岗顺风车：每次平台扫描无风控正常结束后，热态顺带静默拉取该平台最新进展（受最小间隔冷却约束）；
 * 2. 进页静默补拉：用户打开「面试与 Offer」页时，后台异步拉取当前已在线且超间隔未同步的平台；
 * 3. 低频后台定时：默认开启（60 分钟间隔）；仅在活跃时段内巡检「已在线」平台，绝不唤醒休眠待命平台，绝不与抓岗任务抢占浏览器。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class PlatformCommAutoSyncScheduler {

    private static final long AFTER_SCAN_DELAY_SECONDS = 5L;

    private final PlatformCommSyncService commSyncService;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private PlaywrightManager playwrightManager;

    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "offers-comm-auto-sync");
        t.setDaemon(true);
        return t;
    });
    private final ConcurrentHashMap<String, ScheduledFuture<?>> pendingAfterScan = new ConcurrentHashMap<>();
    private final java.util.Set<String> deferredKeys = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean autoTaskActive = new AtomicBoolean(false);
    private volatile long lastDeferredAtMs = 0L;
    private volatile String lastDeferredTrigger = null;
    private volatile String lastDeferredReason = null;
    private static final String DEFER_REASON_USER_ACTIVE = "USER_ACTIVE";
    private static final String DEFER_REASON_BROWSER_BUSY = "BROWSER_BUSY";
    private static final long DEFERRED_HINT_TTL_MS = 180_000L;

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private static final int MAX_DEFER_ATTEMPTS = 4;
    private static final long DEFER_RETRY_DELAY_SECONDS = 60L;
    private static final String PAGE_OPEN_DEFER_KEY = "__PAGE_OPEN__";

    private enum QuietSyncOutcome {
        DONE,
        DEFERRED_USER_ACTIVE,
        RETRY_BUSY
    }

    /**
     * 扫岗顺风车入口：某平台完成一轮无风控岗位扫描后，延迟 5 秒静默顺带同步该平台最新沟通/投递进展；
     * 若遇用户在受控浏览器编辑未发送草稿，最多延后重试 4 次（每次 60 秒，总覆盖 240 秒 > 180 秒草稿保护窗口），避免直接丢任务。
     */
    public void notifyScanCompleted(String rawPlatform) {
        if (commSyncService == null || rawPlatform == null || rawPlatform.isBlank()) return;
        CommAutoSyncConfigDto cfg = commSyncService.loadAutoSyncConfig();
        if (!cfg.isSyncAfterScan()) return;
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (!PlatformCommSyncService.ALL_PLATFORMS.contains(platform)) return;
        scheduleAfterScanSync(platform, 0, AFTER_SCAN_DELAY_SECONDS);
    }

    private void scheduleAfterScanSync(String platform, int attempt, long delaySeconds) {
        synchronized (pendingAfterScan) {
            ScheduledFuture<?> prev = pendingAfterScan.remove(platform);
            if (prev != null) prev.cancel(false);
            if (attempt <= 0) {
                deferredKeys.remove(platform);
            }

            java.util.concurrent.atomic.AtomicReference<ScheduledFuture<?>> selfRef = new java.util.concurrent.atomic.AtomicReference<>();
            ScheduledFuture<?> task = executor.schedule(
                    () -> {
                        boolean removedSelf;
                        synchronized (pendingAfterScan) {
                            ScheduledFuture<?> self = selfRef.get();
                            removedSelf = self != null
                                    ? pendingAfterScan.remove(platform, self)
                                    : pendingAfterScan.remove(platform) != null;
                            if (removedSelf) {
                                deferredKeys.remove(platform);
                            }
                        }
                        if (!removedSelf || commSyncService == null) return;
                        if (commSyncService.isSyncRunning() || !autoTaskActive.compareAndSet(false, true)) {
                            CommAutoSyncConfigDto cfg = commSyncService.loadAutoSyncConfig();
                            if (cfg.isSyncAfterScan() && attempt < MAX_DEFER_ATTEMPTS) {
                                scheduleAfterScanSync(platform, attempt + 1, DEFER_RETRY_DELAY_SECONDS);
                                log.debug("[offers-auto-sync] 扫岗后同步 {} 到期时遇并发同步在跑，将在 {} 秒后重排（第 {}/{} 次延后）",
                                        platform, DEFER_RETRY_DELAY_SECONDS, attempt + 1, MAX_DEFER_ATTEMPTS);
                            } else if (deferredKeys.isEmpty()) {
                                clearDeferralHint();
                            }
                            return;
                        }
                        boolean shouldRetry = false;
                        boolean deferredNow = false;
                        try {
                            CommAutoSyncConfigDto current = commSyncService.loadAutoSyncConfig();
                            if (current.isSyncAfterScan()) {
                                boolean userActive = shouldDeferForUserActivity(current);
                                if (userActive || isBrowserBusyOrFrozen()) {
                                    deferredNow = true;
                                    if (attempt < MAX_DEFER_ATTEMPTS) {
                                        if (userActive) {
                                            recordDeferral("扫岗顺手同步", DEFER_REASON_USER_ACTIVE);
                                        } else if (!isMaintenanceFrozen()) {
                                            recordDeferral("扫岗顺手同步", DEFER_REASON_BROWSER_BUSY);
                                        }
                                        shouldRetry = true;
                                        log.debug("[offers-auto-sync] 扫岗后同步 {} 遇{}，将在 {} 秒后重排（第 {}/{} 次延后）",
                                                platform, userActive ? "用户活跃" : "浏览器忙碌",
                                                DEFER_RETRY_DELAY_SECONDS, attempt + 1, MAX_DEFER_ATTEMPTS);
                                    } else {
                                        if (deferredKeys.isEmpty()) clearDeferralHint();
                                        log.debug("[offers-auto-sync] 扫岗后同步 {} 连续延后已达上限，本轮结束", platform);
                                    }
                                } else {
                                    QuietSyncOutcome outcome = runQuietSyncSafely(List.of(platform), current.getIntervalMinutes(), "扫岗顺手同步",
                                            current.isAvoidInterruptingUser());
                                    if (outcome != QuietSyncOutcome.DONE) {
                                        deferredNow = true;
                                        if (attempt < MAX_DEFER_ATTEMPTS) {
                                            shouldRetry = true;
                                        } else if (deferredKeys.isEmpty()) {
                                            clearDeferralHint();
                                        }
                                    } else if (deferredKeys.isEmpty()) {
                                        clearDeferralHint();
                                    }
                                }
                            } else if (deferredKeys.isEmpty()) {
                                clearDeferralHint();
                            }
                        } finally {
                            autoTaskActive.set(false);
                        }
                        if (shouldRetry) {
                            scheduleAfterScanSync(platform, attempt + 1, DEFER_RETRY_DELAY_SECONDS);
                        } else if (!deferredNow && deferredKeys.isEmpty()) {
                            clearDeferralHint();
                        }
                    },
                    delaySeconds,
                    TimeUnit.SECONDS
            );
            selfRef.set(task);
            pendingAfterScan.put(platform, task);
            if (attempt > 0) {
                deferredKeys.add(platform);
            }
        }
    }

    private void scheduleDeferredPageOpenSync(int attempt, long delaySeconds) {
        scheduleDeferredPageOpenSync(attempt, delaySeconds, false);
    }

    private void scheduleDeferredPageOpenSync(int attempt, long delaySeconds, boolean preserveExistingPending) {
        synchronized (pendingAfterScan) {
            ScheduledFuture<?> existing = pendingAfterScan.get(PAGE_OPEN_DEFER_KEY);
            if (preserveExistingPending && existing != null && !existing.isDone() && !existing.isCancelled()) {
                // 合并重复进页触发，保留最早一次待执行倒计时，避免反复切回页面把补拉无限推迟
                deferredKeys.add(PAGE_OPEN_DEFER_KEY);
                return;
            }
            ScheduledFuture<?> prev = pendingAfterScan.remove(PAGE_OPEN_DEFER_KEY);
            if (prev != null) prev.cancel(false);

            java.util.concurrent.atomic.AtomicReference<ScheduledFuture<?>> selfRef = new java.util.concurrent.atomic.AtomicReference<>();
            ScheduledFuture<?> task = executor.schedule(
                    () -> {
                        boolean removedSelf;
                        synchronized (pendingAfterScan) {
                            ScheduledFuture<?> self = selfRef.get();
                            removedSelf = self != null
                                    ? pendingAfterScan.remove(PAGE_OPEN_DEFER_KEY, self)
                                    : pendingAfterScan.remove(PAGE_OPEN_DEFER_KEY) != null;
                            if (removedSelf) {
                                deferredKeys.remove(PAGE_OPEN_DEFER_KEY);
                            }
                        }
                        if (!removedSelf || commSyncService == null) return;
                        if (commSyncService.isSyncRunning() || !autoTaskActive.compareAndSet(false, true)) {
                            CommAutoSyncConfigDto cfg = commSyncService.loadAutoSyncConfig();
                            if (cfg.isSyncOnPageOpen() && attempt < MAX_DEFER_ATTEMPTS) {
                                scheduleDeferredPageOpenSync(attempt + 1, DEFER_RETRY_DELAY_SECONDS);
                                log.debug("[offers-auto-sync] 进页自动补拉到期时遇并发同步在跑，将在 {} 秒后重排（第 {}/{} 次延后）",
                                        DEFER_RETRY_DELAY_SECONDS, attempt + 1, MAX_DEFER_ATTEMPTS);
                            } else if (deferredKeys.isEmpty()) {
                                clearDeferralHint();
                            }
                            return;
                        }
                        boolean shouldRetry = false;
                        boolean deferredNow = false;
                        try {
                            CommAutoSyncConfigDto current = commSyncService.loadAutoSyncConfig();
                            if (current.isSyncOnPageOpen()) {
                                boolean userActive = shouldDeferForUserActivity(current);
                                if (userActive || isBrowserBusyOrFrozen()) {
                                    deferredNow = true;
                                    if (attempt < MAX_DEFER_ATTEMPTS) {
                                        if (userActive) {
                                            recordDeferral("进页自动补拉", DEFER_REASON_USER_ACTIVE);
                                        } else if (!isMaintenanceFrozen()) {
                                            recordDeferral("进页自动补拉", DEFER_REASON_BROWSER_BUSY);
                                        }
                                        shouldRetry = true;
                                        log.debug("[offers-auto-sync] 进页自动补拉遇{}，将在 {} 秒后重排（第 {}/{} 次延后）",
                                                userActive ? "用户活跃" : "浏览器忙碌",
                                                DEFER_RETRY_DELAY_SECONDS, attempt + 1, MAX_DEFER_ATTEMPTS);
                                    } else {
                                        if (deferredKeys.isEmpty()) clearDeferralHint();
                                        log.debug("[offers-auto-sync] 进页自动补拉连续延后已达上限，已交还下一轮定时巡检");
                                    }
                                } else {
                                    List<String> eligible = commSyncService.findEligibleAutoSyncPlatforms(null, current.getIntervalMinutes());
                                    QuietSyncOutcome outcome = QuietSyncOutcome.DONE;
                                    if (!eligible.isEmpty()) {
                                        outcome = runQuietSyncSafely(eligible, current.getIntervalMinutes(), "进页自动补拉",
                                                current.isAvoidInterruptingUser());
                                    }
                                    if (outcome != QuietSyncOutcome.DONE) {
                                        deferredNow = true;
                                        if (attempt < MAX_DEFER_ATTEMPTS) {
                                            shouldRetry = true;
                                        } else if (deferredKeys.isEmpty()) {
                                            clearDeferralHint();
                                        }
                                    } else if (deferredKeys.isEmpty()) {
                                        clearDeferralHint();
                                    }
                                }
                            } else if (deferredKeys.isEmpty()) {
                                clearDeferralHint();
                            }
                        } finally {
                            autoTaskActive.set(false);
                        }
                        if (shouldRetry) {
                            scheduleDeferredPageOpenSync(attempt + 1, DEFER_RETRY_DELAY_SECONDS);
                        } else if (!deferredNow && deferredKeys.isEmpty()) {
                            clearDeferralHint();
                        }
                    },
                    delaySeconds,
                    TimeUnit.SECONDS
            );
            selfRef.set(task);
            pendingAfterScan.put(PAGE_OPEN_DEFER_KEY, task);
            deferredKeys.add(PAGE_OPEN_DEFER_KEY);
        }
    }

    /**
     * 进页静默补拉入口（非阻塞）：若配置开启且当前存在已在线且超间隔未同步的平台，异步后台拉取；
     * 若遇用户在受控浏览器编辑未发送草稿或浏览器正被扫描/投递占用，自动顺延排队等待空闲后补拉（不丢弃任务）。
     *
     * @return true 表示已立即提交后台静默同步任务；false 表示无需立即触发或已顺延排队
     */
    public boolean triggerOnPageOpenAsync() {
        if (commSyncService == null) return false;
        CommAutoSyncConfigDto cfg = commSyncService.loadAutoSyncConfig();
        if (!cfg.isSyncOnPageOpen()) return false;
        if (isMaintenanceFrozen()) return false;
        if (commSyncService.isSyncRunning() || isBrowserInUse()) {
            List<String> pendingEligible = commSyncService.findEligibleAutoSyncPlatforms(null, cfg.getIntervalMinutes());
            if (!pendingEligible.isEmpty()) {
                recordDeferral("进页自动补拉", DEFER_REASON_BROWSER_BUSY);
                scheduleDeferredPageOpenSync(1, DEFER_RETRY_DELAY_SECONDS, true);
            }
            return false;
        }
        if (shouldDeferForUserActivity(cfg)) {
            List<String> pendingEligible = commSyncService.findEligibleAutoSyncPlatforms(null, cfg.getIntervalMinutes());
            if (!pendingEligible.isEmpty()) {
                recordDeferral("进页自动补拉", DEFER_REASON_USER_ACTIVE);
                scheduleDeferredPageOpenSync(1, DEFER_RETRY_DELAY_SECONDS, true);
            }
            return false;
        }

        List<String> eligible = commSyncService.findEligibleAutoSyncPlatforms(null, cfg.getIntervalMinutes());
        if (eligible.isEmpty()) return false;
        if (!autoTaskActive.compareAndSet(false, true)) return false;
        synchronized (pendingAfterScan) {
            ScheduledFuture<?> staleDeferred = pendingAfterScan.remove(PAGE_OPEN_DEFER_KEY);
            if (staleDeferred != null) staleDeferred.cancel(false);
            deferredKeys.remove(PAGE_OPEN_DEFER_KEY);
        }

        executor.submit(() -> {
            QuietSyncOutcome outcome = QuietSyncOutcome.DONE;
            try {
                outcome = runQuietSyncSafely(eligible, cfg.getIntervalMinutes(), "进页自动补拉", cfg.isAvoidInterruptingUser());
                if (outcome == QuietSyncOutcome.DONE && deferredKeys.isEmpty()) {
                    clearDeferralHint();
                }
            } finally {
                autoTaskActive.set(false);
            }
            if (outcome != QuietSyncOutcome.DONE) {
                scheduleDeferredPageOpenSync(1, DEFER_RETRY_DELAY_SECONDS);
            }
        });
        return true;
    }

    /**
     * 低频后台定时巡检（每分钟检查一次窗口，实际同步频率由 intervalMinutes（15~240 分钟）严格控制）。
     */
    @Scheduled(fixedDelay = 60_000, initialDelay = 45_000)
    public void periodicTick() {
        if (commSyncService == null || commSyncService.isSyncRunning()) return;
        CommAutoSyncConfigDto cfg = commSyncService.loadAutoSyncConfig();
        if (!cfg.isPeriodicEnabled()) return;
        if (!PlatformMonitorCoordinator.isWithinActiveHours(cfg.getActiveHours(), LocalTime.now())) return;
        if (isBrowserBusyOrFrozen()) return;
        if (shouldDeferForUserActivity(cfg)) {
            List<String> eligibleWhileActive = commSyncService.findEligibleAutoSyncPlatforms(null, cfg.getIntervalMinutes());
            if (!eligibleWhileActive.isEmpty()) {
                recordDeferral("后台定时拉取", DEFER_REASON_USER_ACTIVE);
            }
            return;
        }

        List<String> eligible = commSyncService.findEligibleAutoSyncPlatforms(null, cfg.getIntervalMinutes());
        if (eligible.isEmpty()) return;
        if (!autoTaskActive.compareAndSet(false, true)) return;

        executor.submit(() -> {
            try {
                QuietSyncOutcome outcome = runQuietSyncSafely(eligible, cfg.getIntervalMinutes(), "后台定时拉取", cfg.isAvoidInterruptingUser());
                if (outcome == QuietSyncOutcome.DONE && deferredKeys.isEmpty()) {
                    clearDeferralHint();
                }
            } finally {
                autoTaskActive.set(false);
            }
        });
    }

    public boolean isAutoSyncRunning() {
        return autoTaskActive.get();
    }

    public boolean hasDeferredPageOpenSync() {
        synchronized (pendingAfterScan) {
            if (!deferredKeys.contains(PAGE_OPEN_DEFER_KEY)) return false;
            ScheduledFuture<?> pending = pendingAfterScan.get(PAGE_OPEN_DEFER_KEY);
            if (pending != null && !pending.isDone() && !pending.isCancelled()) {
                return true;
            }
            deferredKeys.remove(PAGE_OPEN_DEFER_KEY);
            return false;
        }
    }

    private boolean isRecentlyDeferred() {
        long deferredAt = lastDeferredAtMs;
        return deferredAt > 0L && (System.currentTimeMillis() - deferredAt) <= DEFERRED_HINT_TTL_MS;
    }

    public boolean hasAnyDeferredSync() {
        boolean hasQueued = false;
        synchronized (pendingAfterScan) {
            for (String key : List.copyOf(deferredKeys)) {
                ScheduledFuture<?> future = pendingAfterScan.get(key);
                if (future != null && !future.isDone() && !future.isCancelled()) {
                    hasQueued = true;
                } else {
                    deferredKeys.remove(key);
                }
            }
        }
        return hasQueued || isRecentlyDeferred();
    }

    /**
     * 当不打扰模式或浏览器忙碌正在顺延后台沟通进展同步时，返回简明人话提示。
     */
    public String getDeferredHint() {
        if (!hasAnyDeferredSync()) {
            return null;
        }
        String kind = lastDeferredTrigger != null && !lastDeferredTrigger.isBlank() ? lastDeferredTrigger : "自动拉取";
        if (DEFER_REASON_BROWSER_BUSY.equals(lastDeferredReason)) {
            return "抓岗浏览器当前正忙，本轮沟通进展同步（" + kind + "）已顺延，空闲后将自动补拉";
        }
        return "检测到你正在招聘浏览器中编辑或浏览，本轮沟通进展同步（" + kind + "）已顺延，空闲后将自动补拉";
    }

    private void recordDeferral(String triggerLabel, String reason) {
        lastDeferredTrigger = triggerLabel;
        lastDeferredReason = reason;
        lastDeferredAtMs = System.currentTimeMillis();
    }

    private void clearDeferralHint() {
        lastDeferredAtMs = 0L;
        lastDeferredTrigger = null;
        lastDeferredReason = null;
    }

    private boolean isMaintenanceFrozen() {
        return monitorCoordinator != null && monitorCoordinator.isMaintenanceFrozen();
    }

    private boolean isBrowserInUse() {
        return monitorCoordinator != null && monitorCoordinator.isBrowserInUse();
    }

    private boolean isBrowserBusyOrFrozen() {
        return isMaintenanceFrozen() || isBrowserInUse();
    }

    private boolean shouldDeferForUserActivity(CommAutoSyncConfigDto cfg) {
        if (playwrightManager == null) return false;
        if (playwrightManager.isAnyPlatformLoggingIn()) return true;
        if (cfg != null && cfg.isAvoidInterruptingUser() && playwrightManager.isUserActiveInControlledBrowser()) {
            log.debug("[offers-auto-sync] 检测到用户正在操作受控招聘浏览器，已顺延本轮自动只读拉取");
            return true;
        }
        return false;
    }

    private QuietSyncOutcome runQuietSyncSafely(List<String> platforms, int minIntervalMinutes, String triggerLabel, boolean avoidInterruptingUser) {
        if (platforms == null || platforms.isEmpty()) return QuietSyncOutcome.DONE;
        boolean hitBusy = false;
        for (String platform : platforms) {
            if (isBrowserBusyOrFrozen() || commSyncService.isSyncRunning()) {
                log.debug("自动同步 {} 进展已让路并等待重试（浏览器正忙或正在同步）", platform);
                hitBusy = true;
                break;
            }
            if (playwrightManager != null
                    && (playwrightManager.isAnyPlatformLoggingIn()
                    || (avoidInterruptingUser && playwrightManager.isUserActiveInControlledBrowser()))) {
                recordDeferral(triggerLabel, DEFER_REASON_USER_ACTIVE);
                log.debug("自动同步 {} 进展已顺延（用户正在操作受控招聘浏览器）", platform);
                return QuietSyncOutcome.DEFERRED_USER_ACTIVE;
            }
            boolean slotAcquired = false;
            try {
                if (monitorCoordinator != null) {
                    slotAcquired = monitorCoordinator.tryAcquireBrowserSlot(platform);
                    if (!slotAcquired) {
                        log.debug("自动同步 {} 进展未获浏览器槽位，标记本轮稍后重排", platform);
                        hitBusy = true;
                        continue;
                    }
                }
                var res = commSyncService.syncPlatformsQuietAuto(List.of(platform), minIntervalMinutes, triggerLabel);
                if (res != null && res.getSyncedPlatformsCount() > 0) {
                    clearDeferralHint();
                    log.info("[offers-auto-sync] {} -> {}", triggerLabel, res.getSummaryMessage());
                } else if (res == null && commSyncService.isSyncRunning()) {
                    // 并发抢锁瞬间其他同步已启动，保留重排而不误当本轮已完成
                    hitBusy = true;
                }
            } catch (Exception e) {
                log.debug("[offers-auto-sync] {} 平台 {} 静默同步异常（忽略）: {}", triggerLabel, platform, e.getMessage());
            } finally {
                if (slotAcquired && monitorCoordinator != null) {
                    monitorCoordinator.releaseBrowserSlot(platform);
                }
            }
        }
        return hitBusy ? QuietSyncOutcome.RETRY_BUSY : QuietSyncOutcome.DONE;
    }
}
