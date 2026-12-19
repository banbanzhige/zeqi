package com.zeqi.worker.service;

import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.Job51ConfigEntity;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import com.zeqi.worker.wpin.WpinMonitorScheduler;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/**
 * 支持站内投递的平台共用的后台异步串行批量投递服务。
 * <p>
 * 特点：
 * 1. 用户在前端二次确认清单后触发，后端单线程异步串行执行，关闭弹窗/切页均不中断；
 * 2. 强制受各平台配置的 manualBatchDeliverLimit（1-30）约束；
 * 3. 单岗自带真实浏览器操作耗时，相邻两岗之间追加 1-2 秒随机自然停顿；
 * 4. 遇滑块/验证码/风控/未登录/额度上限/待核对或连续 2 次失败立即自动熔断暂停。
 */
@Slf4j
@Service
public class ManualBatchDeliverService {

    public static final long MIN_INTERVAL_MS = 1000L;
    public static final long MAX_INTERVAL_MS = 2000L;
    public static final int MAX_CONSECUTIVE_FAILURES = 2;

    private static final Set<String> SUPPORTED_PLATFORMS = Set.of(
            ScoringModels.PLATFORM_BOSS,
            ScoringModels.PLATFORM_ZHILIAN,
            ScoringModels.PLATFORM_LIEPIN,
            ScoringModels.PLATFORM_JOB51,
            ScoringModels.PLATFORM_WPIN
    );

    private static final Pattern CIRCUIT_BREAKER_PATTERN = Pattern.compile(
            "验证码|滑块|安全验证|访问验证|风控|频繁|访问异常|未登录|请先.*登录|登录已过期|登录失效|登录跳转|掉线|额度|上限|待核对|冷却|暂停|另一平台正在使用|已有.*任务在运行",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CLIENT_RUN_ID = Pattern.compile("[a-f0-9]{32}");

    @FunctionalInterface
    public interface SingleDeliverInvoker {
        Map<String, Object> deliver(String platform, BatchDeliverItemRequest item);
    }

    @FunctionalInterface
    public interface PlatformLimitResolver {
        int resolveLimit(String platform);
    }

    @FunctionalInterface
    public interface PauseSleeper {
        void sleepMillis(long millis) throws InterruptedException;
    }

    public record BatchDeliverItemRequest(
            Long jobId,
            String jobName,
            String companyName,
            String salary,
            String customGreeting,
            Boolean sendImgResume,
            Boolean allowRepeatChat,
            Long resumeId,
            Long trackId,
            PreviewSelection expectedResume
    ) {}

    public record BatchDeliverItemStatus(
            Long jobId,
            String jobName,
            String companyName,
            String salary,
            String status,
            String message,
            String imageResumeStatus,
            boolean imageResumeWarning
    ) {
        public BatchDeliverItemStatus(Long jobId, String jobName, String companyName, String salary, String status, String message) {
            this(jobId, jobName, companyName, salary, status, message, null, false);
        }
    }

    public record BatchDeliverSnapshot(
            String runId,
            String platform,
            String state,
            int total,
            int processed,
            int successCount,
            int failedCount,
            int skippedCount,
            Long currentJobId,
            String currentJobName,
            boolean waitingNext,
            String circuitBreakReason,
            boolean stopRequested,
            String startedAt,
            String finishedAt,
            List<BatchDeliverItemStatus> items,
            int imageSentCount,
            int imageUnconfirmedCount,
            int imageFailedCount
    ) {
        public BatchDeliverSnapshot(
                String runId, String platform, String state, int total, int processed,
                int successCount, int failedCount, int skippedCount,
                Long currentJobId, String currentJobName, boolean waitingNext,
                String circuitBreakReason, boolean stopRequested, String startedAt, String finishedAt,
                List<BatchDeliverItemStatus> items
        ) {
            this(runId, platform, state, total, processed, successCount, failedCount, skippedCount,
                    currentJobId, currentJobName, waitingNext, circuitBreakReason, stopRequested,
                    startedAt, finishedAt, items, 0, 0, 0);
        }

        public static BatchDeliverSnapshot idle(String platform) {
            return new BatchDeliverSnapshot(
                    null, platform, "IDLE", 0, 0, 0, 0, 0,
                    null, null, false, null, false, null, null, List.of(),
                    0, 0, 0
            );
        }
    }

    private static final class MutableItem {
        final BatchDeliverItemRequest request;
        volatile String status = "PENDING";
        volatile String message;
        volatile String imageResumeStatus;
        volatile boolean imageResumeWarning;

        MutableItem(BatchDeliverItemRequest request) {
            this.request = request;
        }

        BatchDeliverItemStatus toSnapshot() {
            return new BatchDeliverItemStatus(
                    request.jobId(),
                    request.jobName(),
                    request.companyName(),
                    request.salary(),
                    status,
                    message,
                    imageResumeStatus,
                    imageResumeWarning
            );
        }
    }

    private static final class ActiveRun {
        final String runId;
        final String platform;
        final List<MutableItem> items;
        final AtomicBoolean stopRequested = new AtomicBoolean(false);
        final String startedAt = Instant.now().toString();
        volatile String state = "RUNNING";
        volatile Long currentJobId;
        volatile String currentJobName;
        volatile boolean waitingNext;
        volatile String circuitBreakReason;
        volatile String finishedAt;
        volatile Future<?> future;
        volatile boolean dismissed = false;

        ActiveRun(String runId, String platform, List<BatchDeliverItemRequest> requests) {
            this.runId = runId;
            this.platform = platform;
            this.items = requests.stream().map(MutableItem::new).toList();
        }

        BatchDeliverSnapshot toSnapshot() {
            int success = 0;
            int failed = 0;
            int skipped = 0;
            int processed = 0;
            int imageSent = 0;
            int imageUnconfirmed = 0;
            int imageFailed = 0;
            List<BatchDeliverItemStatus> itemSnapshots = new ArrayList<>(items.size());
            for (MutableItem item : items) {
                BatchDeliverItemStatus snap = item.toSnapshot();
                itemSnapshots.add(snap);
                switch (snap.status()) {
                    case "SUCCESS" -> {
                        success++;
                        processed++;
                        if ("SENT".equalsIgnoreCase(snap.imageResumeStatus())) {
                            imageSent++;
                        } else if ("UNCONFIRMED".equalsIgnoreCase(snap.imageResumeStatus())) {
                            imageUnconfirmed++;
                        } else if ("FAILED".equalsIgnoreCase(snap.imageResumeStatus())) {
                            imageFailed++;
                        }
                    }
                    case "FAILED", "UNCONFIRMED" -> {
                        failed++;
                        processed++;
                    }
                    case "SKIPPED" -> {
                        skipped++;
                        processed++;
                    }
                    default -> {
                    }
                }
            }
            return new BatchDeliverSnapshot(
                    runId,
                    platform,
                    state,
                    items.size(),
                    processed,
                    success,
                    failed,
                    skipped,
                    currentJobId,
                    currentJobName,
                    waitingNext,
                    circuitBreakReason,
                    stopRequested.get(),
                    startedAt,
                    finishedAt,
                    List.copyOf(itemSnapshots),
                    imageSent,
                    imageUnconfirmed,
                    imageFailed
            );
        }
    }

    private final ExecutorService executor;
    private final SingleDeliverInvoker invoker;
    private final PlatformLimitResolver limitResolver;
    private final PauseSleeper sleeper;
    private final PlatformJobAdapterRegistry adapterRegistry;
    private final ApplicationTrackerService trackerService;
    private final long minIntervalMs;
    private final long maxIntervalMs;

    private final ConcurrentHashMap<String, ActiveRun> runsByPlatform = new ConcurrentHashMap<>();
    private final Object startLock = new Object();
    private final AtomicBoolean applicationInFlight = new AtomicBoolean();
    private Job51JobService job51BatchService;
    private ZhilianJobService zhilianBatchService;
    private LiepinJobService liepinBatchService;

    @Autowired(required = false)
    private com.zeqi.application.diagnostics.BrowserDiagnosticsService diagnosticsService;

    @Autowired
    public ManualBatchDeliverService(
            @Autowired(required = false) BossJobService bossJobService,
            @Autowired(required = false) ZhilianJobService zhilianJobService,
            @Autowired(required = false) LiepinJobService liepinJobService,
            @Autowired(required = false) Job51JobService job51JobService,
            @Autowired(required = false) WpinMonitorScheduler wpinMonitorScheduler,
            @Autowired(required = false) BossService bossService,
            @Autowired(required = false) ZhilianService zhilianService,
            @Autowired(required = false) LiepinService liepinService,
            @Autowired(required = false) Job51Service job51Service,
            @Autowired(required = false) WpinService wpinService,
            PlatformJobAdapterRegistry adapterRegistry,
            ApplicationTrackerService trackerService
    ) {
        this(
                (platform, item) -> invokeSinglePlatformDeliver(
                        platform, item, bossJobService, zhilianJobService, liepinJobService, job51JobService, wpinMonitorScheduler
                ),
                platform -> resolveConfiguredLimit(platform, bossService, zhilianService, liepinService, job51Service, wpinService),
                Thread::sleep,
                MIN_INTERVAL_MS,
                MAX_INTERVAL_MS,
                adapterRegistry,
                trackerService
        );
        this.job51BatchService = job51JobService;
        this.zhilianBatchService = zhilianJobService;
        this.liepinBatchService = liepinJobService;
    }

    /** 测试专用构造器，支持注入假投递器、上限解析器与零等待睡眠器。 */
    ManualBatchDeliverService(
            SingleDeliverInvoker invoker,
            PlatformLimitResolver limitResolver,
            PauseSleeper sleeper,
            long minIntervalMs,
            long maxIntervalMs,
            PlatformJobAdapterRegistry adapterRegistry,
            ApplicationTrackerService trackerService
    ) {
        this.invoker = invoker;
        this.limitResolver = limitResolver;
        this.sleeper = sleeper;
        this.adapterRegistry = adapterRegistry;
        this.trackerService = trackerService;
        this.minIntervalMs = Math.max(0L, minIntervalMs);
        this.maxIntervalMs = Math.max(this.minIntervalMs, maxIntervalMs);
        this.executor = Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "zeqi-manual-batch-deliver");
            t.setDaemon(true);
            return t;
        });
    }

    @PreDestroy
    public void shutdown() {
        for (ActiveRun run : runsByPlatform.values()) {
            if ("RUNNING".equals(run.state)) {
                run.stopRequested.set(true);
                Future<?> f = run.future;
                if (f != null) f.cancel(true);
            }
        }
        executor.shutdownNow();
    }

    public boolean isSupportedPlatform(String platform) {
        if (platform == null || platform.isBlank()) return false;
        return SUPPORTED_PLATFORMS.contains(ScoringModels.normalizePlatform(platform));
    }

    public BatchDeliverSnapshot getStatus(String rawPlatform) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        ActiveRun run = runsByPlatform.get(platform);
        return (run != null && !run.dismissed) ? run.toSnapshot() : BatchDeliverSnapshot.idle(platform);
    }

    public BatchDeliverSnapshot startBatch(String rawPlatform, List<BatchDeliverItemRequest> rawItems) {
        return startBatch(rawPlatform, rawItems, null);
    }

    public BatchDeliverSnapshot startBatch(String rawPlatform, List<BatchDeliverItemRequest> rawItems, String runId) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (!SUPPORTED_PLATFORMS.contains(platform)) {
            throw new IllegalArgumentException("当前平台暂不支持批量确认投递：" + platform);
        }
        if (rawItems == null || rawItems.isEmpty()) {
            throw new IllegalArgumentException("请至少选择 1 个岗位再开始批量投递");
        }
        if (runId != null && !CLIENT_RUN_ID.matcher(runId).matches()) {
            throw new IllegalArgumentException("批次编号无效，请重新打开投递确认窗口");
        }

        // 去重保持顺序，并过滤无效 ID
        LinkedHashMap<Long, BatchDeliverItemRequest> dedup = new LinkedHashMap<>();
        for (BatchDeliverItemRequest item : rawItems) {
            if (item == null || item.jobId() == null || item.jobId() <= 0) continue;
            dedup.putIfAbsent(item.jobId(), item);
        }
        List<BatchDeliverItemRequest> items = new ArrayList<>(dedup.values());
        if (items.isEmpty()) {
            throw new IllegalArgumentException("所选岗位均缺少有效 ID");
        }

        int limit = CollectionLimitPolicy.clampManualBatchDeliverLimit(limitResolver.resolveLimit(platform));
        if (items.size() > limit) {
            throw new IllegalArgumentException("本次选择 " + items.size() + " 岗，超过当前平台设置的单次批量上限（" + limit + " 岗）");
        }

        if (ScoringModels.PLATFORM_BOSS.equals(platform)) {
            for (BatchDeliverItemRequest item : items) {
                if (item.customGreeting() == null || item.customGreeting().isBlank()) {
                    throw new IllegalArgumentException("Boss 批量打招呼每条均需提供确认后的开场白正文");
                }
                if (item.expectedResume() == null || item.expectedResume().source() == null || item.expectedResume().source().isBlank()) {
                    throw new IllegalArgumentException("Boss 批量打招呼每条均需先完成简历快照预览再发送");
                }
            }
        }

        synchronized (startLock) {
            ActiveRun previous = runsByPlatform.get(platform);
            if (previous != null && previous.runId.equals(runId)) {
                return previous.toSnapshot();
            }
            for (ActiveRun existing : runsByPlatform.values()) {
                if ("RUNNING".equals(existing.state)) {
                    if (existing.platform.equals(platform)) {
                        throw new IllegalStateException("当前平台已有批量投递任务在后台运行，请等待完成或先停止后再发起新一批");
                    }
                    throw new IllegalStateException("另一平台（" + existing.platform + "）正在执行批量投递，为防浏览器槽位冲突请稍候再试");
                }
            }

            if (applicationInFlight.get()) {
                throw new IllegalStateException("上一条申请仍在收尾，请先核对投递记录，持续无响应时请重启择栖");
            }
            ActiveRun run = new ActiveRun(runId != null ? runId : UUID.randomUUID().toString(), platform, items);
            runsByPlatform.put(platform, run);
            run.future = executor.submit(() -> executeRun(run));
            return run.toSnapshot();
        }
    }

    public BatchDeliverSnapshot stopBatch(String rawPlatform, String runId) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        synchronized (startLock) {
            ActiveRun run = runsByPlatform.get(platform);
            if (run == null || run.dismissed) {
                return BatchDeliverSnapshot.idle(platform);
            }
            if ((runId == null || run.runId.equals(runId)) && "RUNNING".equals(run.state)) {
                if (run.stopRequested.compareAndSet(false, true)) {
                    recordItemProgress(run, run.toSnapshot().processed(), "BATCH_STOP_REQUESTED", 0);
                }
                // 仅打断条间等待，已开始的单条投递继续收尾。
                if (run.waitingNext && run.future != null) {
                    run.future.cancel(true);
                }
            }
            return run.toSnapshot();
        }
    }

    /**
     * 持久关闭已完成/已停止/已熔断的批量投递横幅快照（运行中任务不受影响）。
     * 仅标记 dismissed 隐藏展示，不删除原 ActiveRun，确保相同 runId 重试仍受幂等防重保护。
     */
    public BatchDeliverSnapshot dismissFinishedRun(String rawPlatform, String runId) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        synchronized (startLock) {
            ActiveRun run = runsByPlatform.get(platform);
            if (run == null || run.dismissed) {
                return BatchDeliverSnapshot.idle(platform);
            }
            if ("RUNNING".equals(run.state)) {
                return run.toSnapshot();
            }
            if (runId == null || runId.isBlank() || runId.equals(run.runId)) {
                run.dismissed = true;
                return BatchDeliverSnapshot.idle(platform);
            }
            return run.toSnapshot();
        }
    }

    /** 队列停止等待后，仍由原服务持有浏览器槽位直到真正返回，避免重复提交。 */
    private Map<String, Object> deliverOne(ActiveRun run, MutableItem item, int index, long started) throws Exception {
        if (ScoringModels.PLATFORM_LIEPIN.equals(run.platform) && liepinBatchService != null) {
            return liepinBatchService.deliverSingleJob(item.request.jobId(), run.stopRequested::get);
        }
        boolean zhilian = ScoringModels.PLATFORM_ZHILIAN.equals(run.platform);
        if (!zhilian && !ScoringModels.PLATFORM_JOB51.equals(run.platform)) {
            return invoker.deliver(run.platform, item.request);
        }
        AtomicBoolean expired = new AtomicBoolean();
        java.util.function.BooleanSupplier cancelled = () -> expired.get() || run.stopRequested.get();
        applicationInFlight.set(true);
        CompletableFuture<Map<String, Object>> task = CompletableFuture.supplyAsync(() -> {
            try {
                if (cancelled.getAsBoolean()) return Map.of("skipped", true, "message", "已停止，未发送");
                if (zhilian && zhilianBatchService != null) {
                    return zhilianBatchService.deliverSingleJob(item.request.jobId(), cancelled);
                }
                if (!zhilian && job51BatchService != null) {
                    return job51BatchService.deliverSingleJob(item.request.jobId(), cancelled);
                }
                return invoker.deliver(run.platform, item.request);
            } finally {
                applicationInFlight.set(false);
            }
        }, Thread::startVirtualThread);
        long deadline = started + TimeUnit.SECONDS.toNanos(zhilian ? 45 : 75);
        boolean stopping = false;
        while (true) {
            try {
                return task.get(250, TimeUnit.MILLISECONDS);
            } catch (TimeoutException waiting) {
                if (!stopping && run.stopRequested.get()) {
                    stopping = true;
                    deadline = Math.min(deadline, System.nanoTime() + TimeUnit.SECONDS.toNanos(4));
                }
                if (System.nanoTime() >= deadline) {
                    expired.set(true);
                    recordItemProgress(run, index, "BATCH_ITEM_TIMEOUT", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                    return Map.of("unconfirmed", true, "message",
                            (zhilian ? "智联" : "前程无忧") + "未及时返回，当前申请待核对。请查看官网投递记录，勿重复申请");
                }
            } catch (InterruptedException interrupted) {
                expired.set(true);
                Thread.currentThread().interrupt();
                return Map.of("unconfirmed", true, "message", "已中断等待，当前申请待核对");
            }
        }
    }

    private void recordItemProgress(ActiveRun run, int index, String code, long elapsedMs) {
        if (diagnosticsService == null || !diagnosticsService.isEnabled()) return;
        if (!diagnosticsService.isDetailedEnabled() && !"BATCH_ITEM_TIMEOUT".equals(code)
                && !"BATCH_ITEM_FAILED".equals(code) && !"BATCH_ITEM_UNCONFIRMED".equals(code)) return;
        try {
            String platform = ScoringModels.PLATFORM_JOB51.equals(run.platform) ? "51job" : run.platform;
            diagnosticsService.record(platform, com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_DELIVER_DIAG,
                    "INFO", code, "批量投递第 " + (index + 1) + " 项",
                    Map.of("index", Math.min(index + 1, run.items.size()), "total", run.items.size(), "elapsedMs", elapsedMs));
        } catch (RuntimeException ignored) {}
    }

    private void executeRun(ActiveRun run) {
        int consecutiveFailures = 0;
        int sendAttempts = 0;
        String breakReason = null;
        try {
            for (int i = 0; i < run.items.size(); i++) {
                MutableItem item = run.items.get(i);
                if (run.stopRequested.get() || Thread.currentThread().isInterrupted()) {
                    markRemainingSkipped(run, i, "已手动停止队列，未发送");
                    break;
                }

                run.waitingNext = false;
                try {
                    String skipReason = getSkipReason(run.platform, item.request.jobId());
                    if (skipReason != null) {
                        consecutiveFailures = 0;
                        item.message = skipReason;
                        item.status = "SKIPPED";
                        continue;
                    }
                    if (run.stopRequested.get()) {
                        markRemainingSkipped(run, i, "已手动停止队列，未发送");
                        break;
                    }
                    int currentCeiling = CollectionLimitPolicy.effectiveMaxManualBatchDeliverLimit();
                    if (sendAttempts >= currentCeiling) {
                        run.circuitBreakReason = "已恢复默认安全上限，本批达到 " + currentCeiling + " 次发送，已停止余下投递。";
                        markRemainingSkipped(run, i, "已恢复默认安全上限，未发送");
                        break;
                    }
                    run.currentJobId = item.request.jobId();
                    run.currentJobName = item.request.jobName();
                    item.message = "正在发送…";
                    item.status = "SENDING";

                    sendAttempts++;
                    long started = System.nanoTime();
                    recordItemProgress(run, i, "BATCH_ITEM_START", 0);
                    Map<String, Object> res = deliverOne(run, item, i, started);
                    boolean unconfirmed = flag(res, "unconfirmed");
                    boolean loginExpired = flag(res, "loginExpired");
                    boolean riskPaused = flag(res, "riskPaused");
                    boolean ok = !unconfirmed && flag(res, "success");
                    boolean alreadyApplied = ok && flag(res, "alreadyApplied");
                    boolean nonFailureSkipped = !unconfirmed && !loginExpired && !riskPaused
                            && (alreadyApplied || flag(res, "skipped") || flag(res, "jobClosed"));
                    String msg = res != null && res.get("message") != null && !String.valueOf(res.get("message")).isBlank()
                            ? String.valueOf(res.get("message")).trim()
                            : unconfirmed ? "投递结果待核对" : loginExpired ? "登录已过期" : riskPaused ? "平台要求验证或限制发送"
                            : ok ? "已完成投递" : nonFailureSkipped ? "已跳过本次投递" : "投递未成功";

                    item.message = msg;
                    item.status = nonFailureSkipped ? "SKIPPED" : ok ? "SUCCESS" : unconfirmed ? "UNCONFIRMED" : "FAILED";
                    item.imageResumeStatus = (ok && !nonFailureSkipped && res != null && res.get("imageResumeStatus") != null)
                            ? String.valueOf(res.get("imageResumeStatus")).trim()
                            : null;
                    item.imageResumeWarning = ok && !nonFailureSkipped && flag(res, "imageResumeWarning");
                    recordItemProgress(run, i, "BATCH_ITEM_" + item.status,
                            TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
                    if (ok || nonFailureSkipped) {
                        consecutiveFailures = 0;
                    } else {
                        consecutiveFailures++;
                    }
                    if (unconfirmed || loginExpired || riskPaused
                            || (!ok && !nonFailureSkipped && CIRCUIT_BREAKER_PATTERN.matcher(msg).find())) {
                        breakReason = "触发安全熔断（" + msg + "），已自动暂停后续投递，请先在受控浏览器核对页面状态。";
                    } else if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        breakReason = "连续 " + MAX_CONSECUTIVE_FAILURES + " 个岗位投递失败，为防异常操作已自动暂停队列。";
                    }
                } catch (Exception e) {
                    log.warn("后台批量投递单条异常 (platform={}, jobId={}): {}", run.platform, item.request.jobId(), e.getMessage());
                    consecutiveFailures++;
                    item.status = "FAILED";
                    item.message = e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : "执行单条投递时发生异常";
                    if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES) {
                        breakReason = "连续 " + MAX_CONSECUTIVE_FAILURES + " 条异常，已自动暂停批量投递队列。";
                    }
                }

                if (breakReason != null) {
                    run.circuitBreakReason = breakReason;
                    markRemainingSkipped(run, i + 1, "已触发安全熔断，未继续发送");
                    break;
                }

                if (i < run.items.size() - 1) {
                    if (run.stopRequested.get()) {
                        markRemainingSkipped(run, i + 1, "已手动停止队列，未发送");
                        break;
                    }
                    long delayMs = nextIntervalMillis();
                    if (delayMs > 0) {
                        run.waitingNext = true;
                        try {
                            sleeper.sleepMillis(delayMs);
                        } catch (InterruptedException ie) {
                            Thread.currentThread().interrupt();
                            run.waitingNext = false;
                            markRemainingSkipped(run, i + 1, "已手动停止队列，未发送");
                            break;
                        } finally {
                            run.waitingNext = false;
                        }
                    }
                }
            }
        } finally {
            run.waitingNext = false;
            run.currentJobId = null;
            run.currentJobName = null;
            run.finishedAt = Instant.now().toString();
            if (run.circuitBreakReason != null) {
                run.state = "CIRCUIT_BROKEN";
            } else if (run.stopRequested.get()) {
                run.state = "STOPPED";
            } else {
                run.state = "COMPLETED";
            }
            recordBatchDeliverSummary(run, consecutiveFailures);
        }
    }

    private void recordBatchDeliverSummary(ActiveRun run, int consecutiveFailures) {
        if (diagnosticsService == null || !diagnosticsService.isEnabled() || run == null) {
            return;
        }
        try {
            BatchDeliverSnapshot snap = run.toSnapshot();
            String diagPlatform = ScoringModels.PLATFORM_JOB51.equals(run.platform) ? "51job"
                    : ScoringModels.PLATFORM_ZHILIAN.equals(run.platform) ? "zhilian"
                    : ScoringModels.PLATFORM_LIEPIN.equals(run.platform) ? "liepin"
                    : ScoringModels.PLATFORM_WPIN.equals(run.platform) ? "wpin" : "boss";
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("state", snap.state());
            meta.put("total", snap.total());
            meta.put("processed", snap.processed());
            meta.put("success", snap.successCount());
            meta.put("skipped", snap.skippedCount());
            meta.put("failed", snap.failedCount());
            meta.put("consecutiveFailures", consecutiveFailures);
            String breakCode = classifyCircuitBreakCode(snap.circuitBreakReason());
            meta.put("circuitBreakCode", breakCode);
            String level = "CIRCUIT_BROKEN".equals(snap.state()) ? "WARN" : "INFO";
            diagnosticsService.record(diagPlatform,
                    com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_DELIVER_DIAG,
                    level, "BATCH_DELIVER_" + snap.state(),
                    diagPlatform + " 批量投递汇总: " + snap.state()
                            + "（成功=" + snap.successCount() + "，跳过=" + snap.skippedCount()
                            + "，失败=" + snap.failedCount() + "，熔断=" + breakCode + "）",
                    meta);
        } catch (Exception ignored) {
        }
    }

    private static String classifyCircuitBreakCode(String reason) {
        if (reason == null || reason.isBlank()) return "NONE";
        if (reason.contains("连续")) return "CONSECUTIVE_FAIL";
        if (reason.contains("待核对")) return "UNCONFIRMED";
        if (reason.contains("登录")) return "LOGIN_EXPIRED";
        if (reason.contains("上限") || reason.contains("次数")) return "LIMIT_OR_CEILING";
        if (reason.contains("验证") || reason.contains("风控")) return "RISK_VERIFY";
        return "OTHER";
    }

    private String getSkipReason(String platform, Long jobId) {
        PlatformJobAdapter adapter = adapterRegistry.getRequired(platform);
        CanonicalJob job = adapter.getJobById(jobId);
        if (job == null) return "岗位记录已不存在，未发送";

        var current = job.toScoringView();
        if (BossService.isUserIgnored(current)) return "岗位已忽略，未发送";
        if (BossService.isPlatformClosed(current)) return "岗位已关闭或归档，未发送";
        if (PlatformJobAdapter.isDeliveredStatus(job.getDeliveryStatus())) return "岗位已投递，未重复发送";

        var tracker = trackerService.getTrackerByJobKey(platform, job.getJobKey());
        if (tracker != null && tracker.getStage() != null && !"SAVED".equals(tracker.getStage())) {
            return "岗位已进入投后跟进，未重复发送";
        }

        Set<String> blackRecruiters = adapter.getBlackRecruiters();
        if (PlatformJobAdapter.matchesAnyBlacklist(job.getCompanyName(), adapter.getBlackCompanies())
                || PlatformJobAdapter.matchesAnyBlacklist(job.getJobName(), adapter.getBlackJobs())
                || PlatformJobAdapter.matchesAnyBlacklist(job.getHrPosition(), blackRecruiters)
                || PlatformJobAdapter.matchesAnyBlacklist(job.getHrName(), blackRecruiters)) {
            return "岗位命中黑名单，未发送";
        }
        return null;
    }

    private static boolean flag(Map<String, Object> response, String key) {
        return response != null && Boolean.TRUE.equals(response.get(key));
    }

    private void markRemainingSkipped(ActiveRun run, int startIndex, String reason) {
        for (int idx = startIndex; idx < run.items.size(); idx++) {
            MutableItem pending = run.items.get(idx);
            if ("PENDING".equals(pending.status)) {
                pending.message = reason;
                pending.status = "SKIPPED";
            }
        }
    }

    private long nextIntervalMillis() {
        if (maxIntervalMs <= minIntervalMs) return minIntervalMs;
        return ThreadLocalRandom.current().nextLong(minIntervalMs, maxIntervalMs + 1);
    }

    private static Map<String, Object> invokeSinglePlatformDeliver(
            String platform,
            BatchDeliverItemRequest item,
            BossJobService bossJobService,
            ZhilianJobService zhilianJobService,
            LiepinJobService liepinJobService,
            Job51JobService job51JobService,
            WpinMonitorScheduler wpinMonitorScheduler
    ) {
        return switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> {
                if (bossJobService == null) yield Map.of("success", false, "message", "Boss 投递服务未就绪");
                yield bossJobService.deliverSingleJob(
                        item.jobId(),
                        item.customGreeting(),
                        item.sendImgResume(),
                        Boolean.FALSE,
                        item.resumeId(),
                        item.trackId(),
                        item.expectedResume()
                );
            }
            case ScoringModels.PLATFORM_ZHILIAN -> {
                if (zhilianJobService == null) yield Map.of("success", false, "message", "智联投递服务未就绪");
                yield zhilianJobService.deliverSingleJob(item.jobId());
            }
            case ScoringModels.PLATFORM_LIEPIN -> {
                if (liepinJobService == null) yield Map.of("success", false, "message", "猎聘沟通服务未就绪");
                yield liepinJobService.deliverSingleJob(item.jobId());
            }
            case ScoringModels.PLATFORM_JOB51 -> {
                if (job51JobService == null) yield Map.of("success", false, "message", "51job 申请服务未就绪");
                yield job51JobService.deliverSingleJob(item.jobId());
            }
            case ScoringModels.PLATFORM_WPIN -> {
                if (wpinMonitorScheduler == null) yield Map.of("success", false, "message", "外聘网投递服务未就绪");
                yield wpinMonitorScheduler.deliverSingleJob(item.jobId());
            }
            default -> Map.of("success", false, "message", "不支持的平台：" + platform);
        };
    }

    private static int resolveConfiguredLimit(
            String platform,
            BossService bossService,
            ZhilianService zhilianService,
            LiepinService liepinService,
            Job51Service job51Service,
            WpinService wpinService
    ) {
        Integer raw = switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> {
                BossConfigEntity cfg = bossService != null ? bossService.getFirstConfig() : null;
                yield cfg != null ? cfg.getManualBatchDeliverLimit() : null;
            }
            case ScoringModels.PLATFORM_ZHILIAN -> {
                ZhilianConfigEntity cfg = zhilianService != null ? zhilianService.getFirstConfig() : null;
                yield cfg != null ? cfg.getManualBatchDeliverLimit() : null;
            }
            case ScoringModels.PLATFORM_LIEPIN -> {
                LiepinConfigEntity cfg = liepinService != null ? liepinService.getFirstConfig() : null;
                yield cfg != null ? cfg.getManualBatchDeliverLimit() : null;
            }
            case ScoringModels.PLATFORM_JOB51 -> {
                Job51ConfigEntity cfg = job51Service != null ? job51Service.getFirstConfig() : null;
                yield cfg != null ? cfg.getManualBatchDeliverLimit() : null;
            }
            case ScoringModels.PLATFORM_WPIN -> wpinService != null ? wpinService.getConfig().getManualBatchDeliverLimit() : null;
            default -> null;
        };
        return CollectionLimitPolicy.clampManualBatchDeliverLimit(raw);
    }
}
