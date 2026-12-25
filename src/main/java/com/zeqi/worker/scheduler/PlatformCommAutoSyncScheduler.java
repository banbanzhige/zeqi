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
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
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
    private static final String DEFER_REASON_TRANSIENT_RETRY = "TRANSIENT_RETRY";
    private static final long DEFERRED_HINT_TTL_MS = 180_000L;

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    private static final int MAX_DEFER_ATTEMPTS = 4;
    private static final long DEFER_RETRY_DELAY_SECONDS = 60L;
    private static final long MIN_TRANSIENT_RETRY_DELAY_SECONDS = 30L;
    private static final String PAGE_OPEN_DEFER_KEY = "__PAGE_OPEN__";
    private static final String PAGE_OPEN_RETRY_KEY_PREFIX = "__PAGE_OPEN_RETRY__:";
    private static final String PERIODIC_RETRY_KEY_PREFIX = "__PERIODIC_RETRY__:";

    public record PageOpenTriggerResult(
            boolean triggered,
            boolean deferred,
            String reason,
            List<String> eligiblePlatforms,
            Map<String, String> skippedPlatforms
    ) {}

    private enum QuietSyncStatus {
        DONE,
        DEFERRED_USER_ACTIVE,
        RETRY_BUSY,
        RETRY_TRANSIENT
    }

    private record QuietSyncOutcome(
            QuietSyncStatus status,
            long retryDelaySeconds,
            Map<String, Long> transientRetryDelays
    ) {
        static final QuietSyncOutcome DONE = new QuietSyncOutcome(QuietSyncStatus.DONE, 0L, Map.of());

        static QuietSyncOutcome deferredUserActive(Map<String, Long> transientDelays) {
            return new QuietSyncOutcome(QuietSyncStatus.DEFERRED_USER_ACTIVE, DEFER_RETRY_DELAY_SECONDS, normalizeDelays(transientDelays));
        }

        static QuietSyncOutcome retryBusy(Map<String, Long> transientDelays) {
            return new QuietSyncOutcome(QuietSyncStatus.RETRY_BUSY, DEFER_RETRY_DELAY_SECONDS, normalizeDelays(transientDelays));
        }

        static QuietSyncOutcome retryTransient(Map<String, Long> transientDelays) {
            Map<String, Long> normalized = normalizeDelays(transientDelays);
            long minDelay = normalized.values().stream().mapToLong(Long::longValue).min().orElse(MIN_TRANSIENT_RETRY_DELAY_SECONDS);
            return new QuietSyncOutcome(QuietSyncStatus.RETRY_TRANSIENT, minDelay, normalized);
        }

        private static Map<String, Long> normalizeDelays(Map<String, Long> raw) {
            if (raw == null || raw.isEmpty()) return Map.of();
            Map<String, Long> copy = new LinkedHashMap<>();
            raw.forEach((platform, delay) -> {
                if (platform != null && !platform.isBlank() && delay != null && delay > 0L) {
                    copy.put(platform, Math.max(MIN_TRANSIENT_RETRY_DELAY_SECONDS, delay));
                }
            });
            return Map.copyOf(copy);
        }

        boolean isDone() {
            return status == QuietSyncStatus.DONE && !hasTransientRetries();
        }

        boolean hasTransientRetries() {
            return transientRetryDelays != null && !transientRetryDelays.isEmpty();
        }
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
                                recordDeferral("扫岗顺手同步", DEFER_REASON_BROWSER_BUSY);
                                scheduleAfterScanSync(platform, attempt + 1, DEFER_RETRY_DELAY_SECONDS);
                                log.debug("[offers-auto-sync] 扫岗后同步 {} 到期时遇并发同步在跑，将在 {} 秒后重排（第 {}/{} 次延后）",
                                        platform, DEFER_RETRY_DELAY_SECONDS, attempt + 1, MAX_DEFER_ATTEMPTS);
                            } else if (deferredKeys.isEmpty()) {
                                clearDeferralHint();
                            }
                            return;
                        }
                        boolean shouldRetry = false;
                        long nextRetryDelay = DEFER_RETRY_DELAY_SECONDS;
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
                                    if (!outcome.isDone()) {
                                        deferredNow = true;
                                        if (attempt < MAX_DEFER_ATTEMPTS) {
                                            if (outcome.status() == QuietSyncStatus.RETRY_TRANSIENT) {
                                                recordDeferral("扫岗顺手同步", DEFER_REASON_TRANSIENT_RETRY);
                                            } else if (outcome.status() == QuietSyncStatus.RETRY_BUSY && !isMaintenanceFrozen()) {
                                                recordDeferral("扫岗顺手同步", DEFER_REASON_BROWSER_BUSY);
                                            }
                                            shouldRetry = true;
                                            nextRetryDelay = outcome.retryDelaySeconds() > 0L ? outcome.retryDelaySeconds() : DEFER_RETRY_DELAY_SECONDS;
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
                            scheduleAfterScanSync(platform, attempt + 1, nextRetryDelay);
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
                                recordDeferral("进页自动补拉", DEFER_REASON_BROWSER_BUSY);
                                scheduleDeferredPageOpenSync(attempt + 1, DEFER_RETRY_DELAY_SECONDS);
                                log.debug("[offers-auto-sync] 进页自动补拉到期时遇并发同步在跑，将在 {} 秒后重排（第 {}/{} 次延后）",
                                        DEFER_RETRY_DELAY_SECONDS, attempt + 1, MAX_DEFER_ATTEMPTS);
                            } else if (deferredKeys.isEmpty()) {
                                clearDeferralHint();
                            }
                            return;
                        }
                        boolean shouldRetry = false;
                        long nextRetryDelay = DEFER_RETRY_DELAY_SECONDS;
                        Map<String, Long> nextPlatformRetries = Map.of();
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
                                        log.info("[offers-auto-sync] 进页自动补拉遇{}，将在 {} 秒后重排（第 {}/{} 次延后）",
                                                userActive ? "用户活跃" : "浏览器忙碌",
                                                DEFER_RETRY_DELAY_SECONDS, attempt + 1, MAX_DEFER_ATTEMPTS);
                                    } else {
                                        if (deferredKeys.isEmpty()) clearDeferralHint();
                                        log.info("[offers-auto-sync] 进页自动补拉连续延后已达上限，已交还下一轮定时巡检");
                                    }
                                } else {
                                    List<String> eligible = commSyncService.findEligibleAutoSyncPlatforms(null, current.getIntervalMinutes());
                                    QuietSyncOutcome outcome = QuietSyncOutcome.DONE;
                                    if (eligible != null && !eligible.isEmpty()) {
                                        outcome = runQuietSyncSafely(eligible, current.getIntervalMinutes(), "进页自动补拉",
                                                current.isAvoidInterruptingUser());
                                    }
                                    if (!outcome.isDone()) {
                                        deferredNow = true;
                                        if (attempt < MAX_DEFER_ATTEMPTS) {
                                            if (outcome.hasTransientRetries()) {
                                                recordDeferral("进页自动补拉", DEFER_REASON_TRANSIENT_RETRY);
                                                nextPlatformRetries = outcome.transientRetryDelays();
                                            }
                                            if (outcome.status() == QuietSyncStatus.RETRY_BUSY) {
                                                if (!isMaintenanceFrozen()) {
                                                    recordDeferral("进页自动补拉", DEFER_REASON_BROWSER_BUSY);
                                                }
                                                shouldRetry = true;
                                            } else if (outcome.status() == QuietSyncStatus.DEFERRED_USER_ACTIVE) {
                                                shouldRetry = true;
                                            }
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
                        if (!nextPlatformRetries.isEmpty()) {
                            scheduleDeferredPageOpenPlatformRetries(nextPlatformRetries, attempt + 1);
                        }
                        if (shouldRetry) {
                            scheduleDeferredPageOpenSync(attempt + 1, nextRetryDelay);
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
     * 若遇用户在受控浏览器编辑未发送草稿、浏览器正被扫描/初始化占用或存在并发自动同步任务，自动顺延排队等待空闲后补拉（不丢弃任务）。
     *
     * @return true 表示已立即提交后台静默同步任务；false 表示无需立即触发或已顺延排队
     */
    public boolean triggerOnPageOpenAsync() {
        return triggerOnPageOpenAsyncDetailed().triggered();
    }

    public PageOpenTriggerResult triggerOnPageOpenAsyncDetailed() {
        if (commSyncService == null) {
            return new PageOpenTriggerResult(false, false, "SERVICE_UNAVAILABLE", List.of(), Map.of());
        }
        CommAutoSyncConfigDto cfg = commSyncService.loadAutoSyncConfig();
        if (!cfg.isSyncOnPageOpen()) {
            return new PageOpenTriggerResult(false, false, "CONFIG_DISABLED", List.of(), Map.of());
        }
        if (isMaintenanceFrozen()) {
            return new PageOpenTriggerResult(false, false, "MAINTENANCE_FROZEN", List.of(), Map.of());
        }
        boolean browserInitializing = isBrowserInitializing();
        if (commSyncService.isSyncRunning() || isBrowserInUse() || browserInitializing) {
            List<String> pendingEligible = safeFindEligible(cfg.getIntervalMinutes());
            String activePlatform = monitorCoordinator != null ? monitorCoordinator.getActiveBrowserPlatform() : null;
            boolean activePotentiallyEligible = activePlatform != null
                    && commSyncService.hasPlatformEligibleAfterInit(activePlatform, cfg.getIntervalMinutes());
            boolean initializingPotentiallyEligible = browserInitializing
                    && hasAnyInitializingPlatformEligible(cfg.getIntervalMinutes());
            if (!pendingEligible.isEmpty() || initializingPotentiallyEligible || activePotentiallyEligible) {
                recordDeferral("进页自动补拉", DEFER_REASON_BROWSER_BUSY);
                scheduleDeferredPageOpenSync(1, DEFER_RETRY_DELAY_SECONDS, true);
                log.info("[offers-auto-sync] 进页自动补拉遇浏览器忙碌或初始化中，已顺延排队（{}秒后复查，eligible={}，initializing={}，active={}）",
                        DEFER_RETRY_DELAY_SECONDS, pendingEligible, browserInitializing, activePlatform);
                return new PageOpenTriggerResult(false, true, "DEFERRED_BROWSER_BUSY", pendingEligible, Map.of());
            }
            Map<String, String> skipped = inspectSkippedReasons(cfg.getIntervalMinutes());
            log.info("[offers-auto-sync] 进页自动补拉跳过（浏览器忙碌且无待补拉平台，skipped={}）", skipped);
            return new PageOpenTriggerResult(false, false, "NO_ELIGIBLE_PLATFORM", List.of(), skipped);
        }
        if (shouldDeferForUserActivity(cfg)) {
            List<String> pendingEligible = safeFindEligible(cfg.getIntervalMinutes());
            if (!pendingEligible.isEmpty()) {
                recordDeferral("进页自动补拉", DEFER_REASON_USER_ACTIVE);
                scheduleDeferredPageOpenSync(1, DEFER_RETRY_DELAY_SECONDS, true);
                log.info("[offers-auto-sync] 进页自动补拉遇用户活跃，已顺延排队（{}秒后复查，eligible={}）",
                        DEFER_RETRY_DELAY_SECONDS, pendingEligible);
                return new PageOpenTriggerResult(false, true, "DEFERRED_USER_ACTIVE", pendingEligible, Map.of());
            }
            Map<String, String> skipped = inspectSkippedReasons(cfg.getIntervalMinutes());
            return new PageOpenTriggerResult(false, false, "NO_ELIGIBLE_PLATFORM", List.of(), skipped);
        }

        List<String> eligible = safeFindEligible(cfg.getIntervalMinutes());
        if (eligible.isEmpty()) {
            Map<String, String> skipped = inspectSkippedReasons(cfg.getIntervalMinutes());
            log.info("[offers-auto-sync] 进页自动补拉无待同步平台（reason=NO_ELIGIBLE_PLATFORM，skipped={}）", skipped);
            return new PageOpenTriggerResult(false, false, "NO_ELIGIBLE_PLATFORM", List.of(), skipped);
        }
        if (!autoTaskActive.compareAndSet(false, true)) {
            recordDeferral("进页自动补拉", DEFER_REASON_BROWSER_BUSY);
            scheduleDeferredPageOpenSync(1, DEFER_RETRY_DELAY_SECONDS, true);
            log.info("[offers-auto-sync] 进页自动补拉遇并发自动同步任务，已顺延排队（{}秒后复查，eligible={}）",
                    DEFER_RETRY_DELAY_SECONDS, eligible);
            return new PageOpenTriggerResult(false, true, "DEFERRED_CONCURRENT_AUTO_SYNC", eligible, Map.of());
        }
        synchronized (pendingAfterScan) {
            ScheduledFuture<?> staleDeferred = pendingAfterScan.remove(PAGE_OPEN_DEFER_KEY);
            if (staleDeferred != null) staleDeferred.cancel(false);
            deferredKeys.remove(PAGE_OPEN_DEFER_KEY);
            // 仅取消本轮已纳入执行的平台专属退避重试任务，绝不误杀其他仍在退避窗内的平台重试
            for (String platform : eligible) {
                String retryKey = PAGE_OPEN_RETRY_KEY_PREFIX + platform;
                ScheduledFuture<?> stalePlatformRetry = pendingAfterScan.remove(retryKey);
                if (stalePlatformRetry != null) stalePlatformRetry.cancel(false);
                deferredKeys.remove(retryKey);
            }
        }

        log.info("[offers-auto-sync] 进页自动补拉已触发（platforms={}）", eligible);
        executor.submit(() -> {
            QuietSyncOutcome outcome = QuietSyncOutcome.DONE;
            try {
                outcome = runQuietSyncSafely(eligible, cfg.getIntervalMinutes(), "进页自动补拉", cfg.isAvoidInterruptingUser());
                if (outcome.isDone() && deferredKeys.isEmpty()) {
                    clearDeferralHint();
                }
            } finally {
                autoTaskActive.set(false);
            }
            if (outcome.hasTransientRetries()) {
                recordDeferral("进页自动补拉", DEFER_REASON_TRANSIENT_RETRY);
                scheduleDeferredPageOpenPlatformRetries(outcome.transientRetryDelays(), 1);
            }
            if (outcome.status() == QuietSyncStatus.RETRY_BUSY) {
                if (!isMaintenanceFrozen()) {
                    recordDeferral("进页自动补拉", DEFER_REASON_BROWSER_BUSY);
                }
                scheduleDeferredPageOpenSync(1, DEFER_RETRY_DELAY_SECONDS);
            } else if (outcome.status() == QuietSyncStatus.DEFERRED_USER_ACTIVE) {
                scheduleDeferredPageOpenSync(1, DEFER_RETRY_DELAY_SECONDS);
            }
        });
        return new PageOpenTriggerResult(true, false, "TRIGGERED", eligible, Map.of());
    }

    private boolean hasAnyInitializingPlatformEligible(int intervalMinutes) {
        if (playwrightManager == null || !playwrightManager.isAnyPlatformInitializing()) {
            return false;
        }
        Set<String> initPlatforms = playwrightManager.getInitializingPlatforms();
        if (initPlatforms == null || initPlatforms.isEmpty()) {
            return true;
        }
        for (String raw : initPlatforms) {
            if (commSyncService.hasPlatformEligibleAfterInit(raw, intervalMinutes)) {
                return true;
            }
        }
        return false;
    }

    private void scheduleDeferredPageOpenPlatformRetries(Map<String, Long> delaysByPlatform, int attempt) {
        if (delaysByPlatform == null || delaysByPlatform.isEmpty() || attempt > MAX_DEFER_ATTEMPTS) return;
        delaysByPlatform.forEach((platform, delay) -> {
            if (platform != null && !platform.isBlank() && delay != null && delay > 0L) {
                scheduleDeferredPageOpenPlatformRetry(platform, attempt, delay);
            }
        });
    }

    private void scheduleDeferredPageOpenPlatformRetry(String platform, int attempt, long delaySeconds) {
        String key = PAGE_OPEN_RETRY_KEY_PREFIX + platform;
        synchronized (pendingAfterScan) {
            ScheduledFuture<?> prev = pendingAfterScan.remove(key);
            if (prev != null) prev.cancel(false);

            java.util.concurrent.atomic.AtomicReference<ScheduledFuture<?>> selfRef = new java.util.concurrent.atomic.AtomicReference<>();
            ScheduledFuture<?> task = executor.schedule(() -> {
                boolean removedSelf;
                synchronized (pendingAfterScan) {
                    ScheduledFuture<?> self = selfRef.get();
                    removedSelf = self != null
                            ? pendingAfterScan.remove(key, self)
                            : pendingAfterScan.remove(key) != null;
                    if (removedSelf) {
                        deferredKeys.remove(key);
                    }
                }
                if (!removedSelf || commSyncService == null) return;
                if (commSyncService.isSyncRunning() || !autoTaskActive.compareAndSet(false, true)) {
                    CommAutoSyncConfigDto cfg = commSyncService.loadAutoSyncConfig();
                    if (cfg.isSyncOnPageOpen() && attempt < MAX_DEFER_ATTEMPTS) {
                        recordDeferral("进页自动补拉", DEFER_REASON_BROWSER_BUSY);
                        scheduleDeferredPageOpenPlatformRetry(platform, attempt + 1, DEFER_RETRY_DELAY_SECONDS);
                    } else if (deferredKeys.isEmpty()) {
                        clearDeferralHint();
                    }
                    return;
                }
                boolean shouldRetry = false;
                long nextDelay = DEFER_RETRY_DELAY_SECONDS;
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
                            } else if (deferredKeys.isEmpty()) {
                                clearDeferralHint();
                            }
                        } else {
                            List<String> eligible = commSyncService.findEligibleAutoSyncPlatforms(List.of(platform), current.getIntervalMinutes());
                            QuietSyncOutcome outcome = QuietSyncOutcome.DONE;
                            if (eligible != null && !eligible.isEmpty()) {
                                outcome = runQuietSyncSafely(eligible, current.getIntervalMinutes(), "进页自动补拉（退避重试）",
                                        current.isAvoidInterruptingUser());
                            }
                            if (!outcome.isDone()) {
                                deferredNow = true;
                                if (attempt < MAX_DEFER_ATTEMPTS) {
                                    if (outcome.hasTransientRetries()) {
                                        recordDeferral("进页自动补拉", DEFER_REASON_TRANSIENT_RETRY);
                                        nextDelay = outcome.transientRetryDelays().getOrDefault(platform, outcome.retryDelaySeconds());
                                    } else if (outcome.status() == QuietSyncStatus.RETRY_BUSY && !isMaintenanceFrozen()) {
                                        recordDeferral("进页自动补拉", DEFER_REASON_BROWSER_BUSY);
                                    }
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
                    scheduleDeferredPageOpenPlatformRetry(platform, attempt + 1, nextDelay);
                } else if (!deferredNow && deferredKeys.isEmpty()) {
                    clearDeferralHint();
                }
            }, delaySeconds, TimeUnit.SECONDS);
            selfRef.set(task);
            pendingAfterScan.put(key, task);
            deferredKeys.add(key);
        }
    }

    private List<String> safeFindEligible(int intervalMinutes) {
        List<String> eligible = commSyncService.findEligibleAutoSyncPlatforms(null, intervalMinutes);
        return eligible != null ? List.copyOf(eligible) : List.of();
    }

    private Map<String, String> inspectSkippedReasons(int intervalMinutes) {
        PlatformCommSyncService.AutoSyncEligibilityReport report =
                commSyncService.inspectAutoSyncEligibility(null, intervalMinutes);
        return report != null && report.skippedReasons() != null ? report.skippedReasons() : Map.of();
    }

    private void schedulePeriodicTransientRetry(Map<String, Long> delaysByPlatform) {
        if (delaysByPlatform == null || delaysByPlatform.isEmpty()) return;
        for (Map.Entry<String, Long> entry : delaysByPlatform.entrySet()) {
            String platform = entry.getKey();
            Long delaySeconds = entry.getValue();
            if (platform == null || platform.isBlank() || delaySeconds == null || delaySeconds <= 0L || delaySeconds >= 60L) {
                continue;
            }
            String key = PERIODIC_RETRY_KEY_PREFIX + platform;
            synchronized (pendingAfterScan) {
                ScheduledFuture<?> existing = pendingAfterScan.get(key);
                if (existing != null && !existing.isDone() && !existing.isCancelled()) {
                    continue;
                }
                java.util.concurrent.atomic.AtomicReference<ScheduledFuture<?>> selfRef = new java.util.concurrent.atomic.AtomicReference<>();
                ScheduledFuture<?> task = executor.schedule(() -> {
                    boolean removedSelf;
                    synchronized (pendingAfterScan) {
                        ScheduledFuture<?> self = selfRef.get();
                        removedSelf = self != null
                                ? pendingAfterScan.remove(key, self)
                                : pendingAfterScan.remove(key) != null;
                    }
                    if (!removedSelf || commSyncService == null || commSyncService.isSyncRunning()) return;
                    CommAutoSyncConfigDto cfg = commSyncService.loadAutoSyncConfig();
                    if (!cfg.isPeriodicEnabled()) return;
                    if (!PlatformMonitorCoordinator.isWithinActiveHours(cfg.getActiveHours(), LocalTime.now())) return;
                    if (isBrowserBusyOrFrozen() || shouldDeferForUserActivity(cfg)) return;
                    List<String> eligible = commSyncService.findEligibleAutoSyncPlatforms(List.of(platform), cfg.getIntervalMinutes());
                    if (eligible == null || eligible.isEmpty()) return;
                    if (!autoTaskActive.compareAndSet(false, true)) return;
                    try {
                        QuietSyncOutcome outcome = runQuietSyncSafely(eligible, cfg.getIntervalMinutes(), "后台定时拉取（退避重试）",
                                cfg.isAvoidInterruptingUser());
                        if (outcome.isDone() && deferredKeys.isEmpty()) {
                            clearDeferralHint();
                        }
                    } finally {
                        autoTaskActive.set(false);
                    }
                }, delaySeconds, TimeUnit.SECONDS);
                selfRef.set(task);
                pendingAfterScan.put(key, task);
            }
        }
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
            List<String> eligibleWhileActive = safeFindEligible(cfg.getIntervalMinutes());
            if (!eligibleWhileActive.isEmpty()) {
                recordDeferral("后台定时拉取", DEFER_REASON_USER_ACTIVE);
            }
            return;
        }

        List<String> eligible = safeFindEligible(cfg.getIntervalMinutes());
        if (eligible.isEmpty()) return;
        if (!autoTaskActive.compareAndSet(false, true)) return;

        executor.submit(() -> {
            QuietSyncOutcome outcome = QuietSyncOutcome.DONE;
            try {
                outcome = runQuietSyncSafely(eligible, cfg.getIntervalMinutes(), "后台定时拉取", cfg.isAvoidInterruptingUser());
                if (outcome.isDone() && deferredKeys.isEmpty()) {
                    clearDeferralHint();
                }
            } finally {
                autoTaskActive.set(false);
            }
            // 首次瞬时失败（如休眠刚唤醒网络尚未就绪）的 30 秒退避不应被 60 秒定时粒度拖长，直接精准补试一次
            if (outcome.hasTransientRetries()) {
                schedulePeriodicTransientRetry(outcome.transientRetryDelays());
            }
        });
    }

    public boolean isAutoSyncRunning() {
        return autoTaskActive.get();
    }

    public boolean hasDeferredPageOpenSync() {
        synchronized (pendingAfterScan) {
            boolean hasAny = false;
            for (String key : List.copyOf(deferredKeys)) {
                if (!PAGE_OPEN_DEFER_KEY.equals(key) && !key.startsWith(PAGE_OPEN_RETRY_KEY_PREFIX)) {
                    continue;
                }
                ScheduledFuture<?> pending = pendingAfterScan.get(key);
                if (pending != null && !pending.isDone() && !pending.isCancelled()) {
                    hasAny = true;
                } else {
                    deferredKeys.remove(key);
                }
            }
            return hasAny;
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
        if (DEFER_REASON_TRANSIENT_RETRY.equals(lastDeferredReason)) {
            return "网络或浏览器连接暂时波动，本轮沟通进展同步（" + kind + "）已安排稍后自动重试";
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

    private boolean isBrowserInitializing() {
        return playwrightManager != null && playwrightManager.isAnyPlatformInitializing();
    }

    private boolean isBrowserBusyOrFrozen() {
        return isMaintenanceFrozen() || isBrowserInUse() || isBrowserInitializing();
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
        Map<String, Long> transientRetryDelays = new LinkedHashMap<>();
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
                return QuietSyncOutcome.deferredUserActive(transientRetryDelays);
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
                    if (deferredKeys.isEmpty()) {
                        clearDeferralHint();
                    }
                    log.info("[offers-auto-sync] {} -> {}", triggerLabel, res.getSummaryMessage());
                } else if (res == null && commSyncService.isSyncRunning()) {
                    // 并发抢锁瞬间其他同步已启动，保留重排而不误当本轮已完成
                    hitBusy = true;
                } else if (res == null) {
                    long retryDelay = commSyncService.consumeRecentTransientRetryDelaySeconds(platform);
                    if (retryDelay > 0L) {
                        transientRetryDelays.put(platform, retryDelay);
                        log.info("[offers-auto-sync] {} 平台 {} 遇到瞬时异常，将在 {} 秒后按退避策略重试",
                                triggerLabel, platform, retryDelay);
                    }
                }
            } catch (Exception e) {
                log.debug("[offers-auto-sync] {} 平台 {} 静默同步异常（忽略）: {}", triggerLabel, platform, e.getMessage());
            } finally {
                if (slotAcquired && monitorCoordinator != null) {
                    monitorCoordinator.releaseBrowserSlot(platform);
                }
            }
        }
        if (hitBusy) {
            return QuietSyncOutcome.retryBusy(transientRetryDelays);
        }
        if (!transientRetryDelays.isEmpty()) {
            return QuietSyncOutcome.retryTransient(transientRetryDelays);
        }
        return QuietSyncOutcome.DONE;
    }
}
