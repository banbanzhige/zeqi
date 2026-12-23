package com.zeqi.worker.service;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformCapabilities;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import jakarta.annotation.PreDestroy;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import javax.sql.DataSource;
import java.util.regex.Pattern;

/**
 * 支持站内投递的平台共用的后台异步串行批量投递服务。
 * <p>
 * 特点：
 * 1. 用户在前端二次确认清单后触发，各账号异步串行执行，关闭弹窗/切页均不中断；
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

    private static final Pattern CIRCUIT_BREAKER_PATTERN = Pattern.compile(
            "验证码|滑块|安全验证|访问验证|风控|频繁|访问异常|未登录|请先.*登录|登录已过期|登录失效|登录跳转|掉线|额度|上限|待核对|冷却|暂停|另一平台正在使用|已有.*任务在运行",
            Pattern.CASE_INSENSITIVE
    );
    private static final Pattern CLIENT_RUN_ID = Pattern.compile("[A-Za-z0-9_-]{8,64}");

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
    ) {
        public BatchDeliverItemRequest {
            // 排队后配置可能变化，未授权图简和再次沟通的请求始终保持关闭。
            sendImgResume = Boolean.TRUE.equals(sendImgResume);
            allowRepeatChat = Boolean.TRUE.equals(allowRepeatChat);
        }
    }

    public record BatchDeliverItemStatus(
            Long jobId, String jobName, String companyName, String salary, String status, String message,
            String imageResumeStatus, boolean imageResumeWarning, String requestId, String itemId, String jobKey,
            Long trackId, boolean jobClosed, boolean loginExpired, boolean riskPaused, String resultCode,
            String updatedAt
    ) {
        public BatchDeliverItemStatus(Long jobId, String jobName, String companyName, String salary, String status, String message) {
            this(jobId, jobName, companyName, salary, status, message, null, false, null, null, null,
                    null, false, false, false, null, null);
        }
    }

    public record DeliveryRecord(long sequence, String requestId, String runId, String itemId, String platform,
                                 Long jobId, String jobKey, Long trackId, int position, String status,
                                 String imageResumeStatus, String resultCode, boolean acknowledged,
                                 boolean jobClosed, String createdAt, String updatedAt,
                                 @com.fasterxml.jackson.annotation.JsonIgnore String confirmation) {
        DeliveryRecord changed(String next, String code, String image, boolean closed) {
            return new DeliveryRecord(sequence, requestId, runId, itemId, platform, jobId, jobKey, trackId, position,
                    next, image, code, acknowledged, closed, createdAt, Instant.now().toString(), confirmation);
        }

        public boolean imageWarning() {
            return "FAILED".equals(imageResumeStatus) || "UNCONFIRMED".equals(imageResumeStatus);
        }

        String description() {
            if ("RESTART".equals(resultCode)) return "UNCONFIRMED".equals(status)
                    ? "服务重启前未收到回执，请到原平台核对" : "服务已重启，未发送";
            if ("CANCELLED".equals(resultCode)) return "用户已移出队列，未发送";
            if ("REVIEWED".equals(resultCode)) return "SUCCESS".equals(status) ? "已核对为已投递" : "已核对为未投递";
            return switch (status) {
                case "SUCCESS" -> imageWarning() ? "文字已发送，图片简历请单独核对" : "已发送";
                case "SKIPPED" -> "已跳过，未发送";
                case "UNCONFIRMED" -> "投递结果待核对，请勿重复发送";
                case "PENDING" -> "等待处理";
                case "SENDING" -> "正在处理";
                default -> "投递未成功";
            };
        }
    }

    public record QueueReceipt(
            String requestId,
            String runId,
            String itemId,
            String platform,
            Long jobId,
            int position,
            String state,
            BatchDeliverSnapshot snapshot
    ) {}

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
        volatile BatchDeliverItemRequest request;
        final String jobName;
        final String companyName;
        final String salary;
        final long session;
        boolean mayWait;
        long waitUntil;
        boolean awaitingConsent;
        PlatformMonitorCoordinator.DeliveryWait ticket;

        void withdraw() {
            if (ticket != null) ticket.close();
            ticket = null;
        }
        volatile DeliveryRecord record;
        volatile String message;

        MutableItem(DeliveryRecord record, BatchDeliverItemRequest request, long session, boolean mayWait) {
            this.record = record;
            this.request = request;
            this.session = session;
            this.mayWait = mayWait;
            jobName = request == null ? null : request.jobName();
            companyName = request == null ? null : request.companyName();
            salary = request == null ? null : request.salary();
        }

        BatchDeliverItemStatus toSnapshot() {
            var r = record;
            return new BatchDeliverItemStatus(r.jobId(), jobName, companyName, salary, r.status(),
                    message == null ? r.description() : message, r.imageResumeStatus(), r.imageWarning(),
                    r.requestId(), r.itemId(), r.jobKey(), r.trackId(), r.jobClosed(), "LOGIN".equals(r.resultCode()),
                    "RISK".equals(r.resultCode()), awaitingConsent && "PENDING".equals(r.status()) ? "WAIT_CONFIRM" : r.resultCode(), r.updatedAt());
        }
    }

    private static final class Lane {
        final java.util.concurrent.locks.ReentrantLock lock = new java.util.concurrent.locks.ReentrantLock();
        final java.util.concurrent.locks.Condition changed = lock.newCondition();
        ActiveRun current;
        DeliveryAttempt legacy;
        volatile String inFlight;
        long nextAttempt;
    }

    private static final class ActiveRun {
        final String runId;
        final String platform;
        final List<MutableItem> items = new ArrayList<>();
        final AtomicBoolean stopRequested = new AtomicBoolean(false);
        final AtomicBoolean drainingForExit = new AtomicBoolean(false);
        final String startedAt;
        String state = "RUNNING";
        Long currentJobId;
        String currentJobName;
        boolean waitingNext;
        String circuitBreakReason;
        String timeoutCircuitBreakItemId;
        boolean lateReconciledStopped;
        String finishedAt;
        boolean dismissed;

        ActiveRun(String runId, String platform, String startedAt) {
            this.runId = runId;
            this.platform = platform;
            this.startedAt = startedAt;
        }

        boolean running() { return "RUNNING".equals(state); }

        MutableItem pending() {
            for (var item : items) if ("PENDING".equals(item.record.status())) return item;
            return null;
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
    private final Map<String, PlatformDeliveryExecutor> deliveries;
    private final PauseSleeper sleeper;
    private final PlatformJobAdapterRegistry adapterRegistry;
    private final ApplicationTrackerService trackerService;
    private final long minIntervalMs;
    private final long maxIntervalMs;

    private final Map<String, Lane> lanes = new ConcurrentHashMap<>();
    // 无数据库的独立单测也使用相同的状态转换。实际运行从 SQLite 查询历史凭据。
    private final Map<String, DeliveryRecord> localRecords = new ConcurrentHashMap<>();
    private final AtomicBoolean closing = new AtomicBoolean();

    @Autowired(required = false)
    private com.zeqi.application.diagnostics.BrowserDiagnosticsService diagnosticsService;
    @Autowired(required = false)
    private com.zeqi.worker.scheduler.PlatformMonitorCoordinator coordinator;
    @Autowired(required = false)
    private com.zeqi.worker.manager.PlaywrightManager browser;
    @Autowired(required = false)
    private com.zeqi.application.scoring.service.ResumeResolutionService resumeResolver;
    @Autowired
    private DataSource dataSource;
    private volatile DeliveryJournal journal;
    private volatile boolean journalFailed;
    private final java.util.concurrent.atomic.AtomicLong changes = new java.util.concurrent.atomic.AtomicLong();

    @PostConstruct
    void recoverJournal() {
        if (dataSource == null) return;
        try {
            journal = new DeliveryJournal(dataSource);
            journalFailed = false;
        } catch (RuntimeException failure) {
            journalFailed = true;
            log.error("本地投递记录不可用，已停止受理投递", failure);
        }
    }

    // 桌面关窗询问期间暂停领取和受理。宿主崩溃或工作台被刷新时，临时冻结自动失效。
    private record ExitLease(String owner, long expiresAt, boolean draining) {}
    private volatile ExitLease exitLease;

    private boolean exitFrozen() {
        var lease = exitLease;
        return lease != null && waitClock.getAsLong() - lease.expiresAt() < 0;
    }

    public enum ExitResult { READY, BUSY, STALE }

    /** 固定顺序锁住所有已注册投递账号，仅检查内存状态。不能在询问用户或等待平台回执时持锁。 */
    public ExitResult desktopExit(String owner, String action) {
        if (owner == null || action == null || !CLIENT_RUN_ID.matcher(owner).matches()) return ExitResult.STALE;
        var all = deliveries.keySet().stream().sorted().map(this::lane).toList();
        all.forEach(lane -> lane.lock.lock());
        try {
            if (closing.get()) return ExitResult.STALE;
            boolean held = exitFrozen();
            if (held && !exitLease.owner().equals(owner)) return ExitResult.STALE;
            if (!held && !"prepare".equals(action) && !"direct".equals(action)) return ExitResult.STALE;
            if ("cancel".equals(action)) {
                exitLease = null;
                all.forEach(lane -> lane.changed.signalAll());
                return ExitResult.READY;
            }
            if (!Set.of("prepare", "stop", "status", "commit", "direct").contains(action)) return ExitResult.STALE;
            // 询问与确认收尾各自只有一次有效期，轮询不会把冻结无限延长。
            if (!held && "prepare".equals(action)) {
                exitLease = new ExitLease(owner, waitClock.getAsLong() + TimeUnit.SECONDS.toNanos(90), false);
            } else if ("stop".equals(action) && !exitLease.draining()) {
                exitLease = new ExitLease(owner, waitClock.getAsLong() + TimeUnit.SECONDS.toNanos(210), true);
            }
            boolean busy = false;
            for (var lane : all) {
                if (lane.legacy != null || lane.inFlight != null) busy = true;
                if (lane.legacy != null && "stop".equals(action)) lane.legacy.revoke();
                if (lane.current != null && lane.current.running()) {
                    busy = true;
                    if ("stop".equals(action)) {
                        lane.current.items.forEach(MutableItem::withdraw);
                        lane.current.drainingForExit.set(true);
                        lane.current.stopRequested.set(true);
                        lane.changed.signalAll();
                    }
                }
            }
            boolean commit = "commit".equals(action) || "direct".equals(action);
            if (coordinator != null) {
                busy = coordinator.desktopExit(this::exitFrozen, "stop".equals(action), commit, busy);
            }
            if (busy) return ExitResult.BUSY;
            // 与全部账号的最后一次检查同一临界区，拒绝随后到达的受理和旧弹窗的取消。
            if (commit) closing.set(true);
            return ExitResult.READY;
        } finally {
            for (var lane : all.reversed()) lane.lock.unlock();
        }
    }

    private void requireAvailable() {
        if (closing.get() || exitFrozen()) throw new IllegalStateException("正在退出，无法受理新的投递");
        if (journalFailed || (dataSource != null && journal == null)) throw new IllegalStateException("本地记录不可用，已暂停投递");
        if (coordinator != null && (coordinator.isMaintenanceFrozen() || coordinator.isBrowserMaintenanceLocked())) {
            throw new IllegalStateException("择栖正在维护，请稍后再试");
        }
    }

    @Autowired
    public ManualBatchDeliverService(List<PlatformDeliveryExecutor> executors,
                                     PlatformJobAdapterRegistry adapterRegistry,
                                     ApplicationTrackerService trackerService) {
        this(executors, null, MIN_INTERVAL_MS, MAX_INTERVAL_MS, adapterRegistry, trackerService);
    }

    ManualBatchDeliverService(List<PlatformDeliveryExecutor> executors, PauseSleeper sleeper,
                                      long minIntervalMs, long maxIntervalMs,
                                      PlatformJobAdapterRegistry adapterRegistry,
                                      ApplicationTrackerService trackerService) {
        var registered = new LinkedHashMap<String, PlatformDeliveryExecutor>();
        for (var plugin : executors) {
            if (plugin.platformKey() == null || plugin.platformKey().isBlank() || plugin.timeoutSeconds() <= 0) {
                throw new IllegalArgumentException("投递执行器缺少平台标识或等待时间");
            }
            String key = adapterRegistry.resolveKey(plugin.platformKey());
            var capabilities = adapterRegistry.getRequired(key).capabilities();
            if (capabilities == null || !capabilities.isSupportsSingleDeliver()
                    || PlatformCapabilities.DELIVERY_EXTERNAL_LINK_ONLY.equals(capabilities.getDeliveryMode())) continue;
            if (registered.putIfAbsent(key, plugin) != null) throw new IllegalArgumentException("重复注册投递执行器：" + key);
        }
        this.deliveries = Map.copyOf(registered);
        this.sleeper = sleeper;
        this.adapterRegistry = adapterRegistry;
        this.trackerService = trackerService;
        this.minIntervalMs = Math.max(0L, minIntervalMs);
        this.maxIntervalMs = Math.max(this.minIntervalMs, maxIntervalMs);
        this.executor = Executors.newVirtualThreadPerTaskExecutor();
    }

    @PreDestroy
    public void shutdown() {
        closing.set(true);
        stopPending();
        executor.shutdown();
        try {
            // 已进入发送的调用自行核对。超时仍留 SENDING 供下次启动恢复。
            executor.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    public void stopPending() {
        for (String platform : deliveries.keySet()) stopBatch(platform, null);
    }

    public boolean isSupportedPlatform(String platform) {
        if (platform == null || platform.isBlank()) return false;
        try { return deliveries.containsKey(adapterRegistry.resolveKey(platform)); }
        catch (IllegalArgumentException ignored) { return false; }
    }

    private String canonical(String raw) {
        if (!isSupportedPlatform(raw)) throw new IllegalArgumentException("该平台不支持站内投递");
        return adapterRegistry.resolveKey(raw);
    }

    private Lane lane(String platform) { return lanes.computeIfAbsent(platform, key -> new Lane()); }

    public BatchDeliverSnapshot getStatus(String rawPlatform) {
        String platform = canonical(rawPlatform);
        Lane lane = lane(platform);
        lane.lock.lock();
        try {
            var run = lane.current;
            return run == null || run.dismissed ? BatchDeliverSnapshot.idle(platform) : run.toSnapshot();
        } finally {
            lane.lock.unlock();
        }
    }

    public long changeVersion() { return changes.get(); }

    public List<DeliveryRecord> records(long before, int limit, boolean issues) {
        return journal == null ? List.of() : journal.recent(before, limit, issues);
    }

    public int actionCount() { return journal == null ? 0 : journal.actionCount(); }

    private static String id() { return UUID.randomUUID().toString().replace("-", ""); }

    private static String confirmation(String platform, BatchDeliverItemRequest item) {
        // 仅用单向摘要判定同一确认是否改变。不持久化正文或图片路径。
        try {
            byte[] bytes = JSON.writeValueAsBytes(Arrays.asList(platform, item.jobId(), item.trackId(), item.resumeId(),
                    item.customGreeting(), item.sendImgResume(), item.allowRepeatChat(), item.expectedResume()));
            return HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (java.io.IOException | java.security.NoSuchAlgorithmException failure) {
            throw new IllegalStateException("无法核对本次确认");
        }
    }

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();

    private DeliveryRecord lookup(String requestId) {
        return journal == null ? localRecords.get(requestId) : journal.request(requestId);
    }

    private boolean blocked(String platform, String jobKey, Long jobId) {
        if (journal != null) return journal.blocked(platform, jobKey, jobId);
        return localRecords.values().stream().anyMatch(r -> r.platform().equals(platform)
                && "UNCONFIRMED".equals(r.status()) && (Objects.equals(r.jobKey(), jobKey) || r.jobId().equals(jobId)));
    }

    private List<DeliveryRecord> history(String platform, String runId) {
        if (journal != null) return journal.run(platform, runId);
        return localRecords.values().stream().filter(r -> r.platform().equals(platform) && r.runId().equals(runId))
                .sorted(Comparator.comparingInt(DeliveryRecord::position)).toList();
    }

    private BatchDeliverSnapshot snapshot(Lane lane, List<DeliveryRecord> records) {
        var first = records.getFirst();
        if (lane.current != null && lane.current.runId.equals(first.runId())) return lane.current.toSnapshot();
        var recovered = new ActiveRun(first.runId(), first.platform(), first.createdAt());
        for (var row : records) recovered.items.add(new MutableItem(row, null, 0, false));
        recovered.state = records.stream().anyMatch(r -> "UNCONFIRMED".equals(r.status())) ? "CIRCUIT_BROKEN"
                : records.stream().anyMatch(r -> "RESTART".equals(r.resultCode()) || "STOPPED".equals(r.resultCode()))
                ? "STOPPED" : "COMPLETED";
        recovered.finishedAt = records.stream().map(DeliveryRecord::updatedAt).max(String::compareTo).orElse(null);
        return recovered.toSnapshot();
    }

    private QueueReceipt receipt(DeliveryRecord r, BatchDeliverSnapshot snapshot) {
        return new QueueReceipt(r.requestId(), r.runId(), r.itemId(), r.platform(), r.jobId(), r.position(),
                r.status(), snapshot);
    }

    public QueueReceipt getRequest(String requestId) {
        if (requestId == null || !CLIENT_RUN_ID.matcher(requestId).matches()) return null;
        var record = lookup(requestId);
        if (record == null) return null;
        var lane = lane(record.platform());
        lane.lock.lock();
        try {
            var rows = history(record.platform(), record.runId());
            var current = rows.stream().filter(r -> requestId.equals(r.requestId())).findFirst().orElse(null);
            return current == null ? null : receipt(current, snapshot(lane, rows));
        } finally { lane.lock.unlock(); }
    }

    public BatchDeliverSnapshot startBatch(String platform, List<BatchDeliverItemRequest> items) {
        return startBatch(platform, items, null);
    }

    public BatchDeliverSnapshot startBatch(String platform, List<BatchDeliverItemRequest> items, String runId) {
        return startBatch(platform, items, runId, false);
    }

    public BatchDeliverSnapshot startBatch(String raw, List<BatchDeliverItemRequest> items, String runId, boolean wait) {
        String platform = canonical(raw);
        if (items == null || items.isEmpty()) throw new IllegalArgumentException("请至少选择一个岗位");
        if (runId != null && !CLIENT_RUN_ID.matcher(runId).matches()) throw new IllegalArgumentException("批次编号无效");
        var distinct = new LinkedHashMap<Long, BatchDeliverItemRequest>();
        for (var item : items) {
            if (item == null || item.jobId() == null || item.jobId() <= 0) throw new IllegalArgumentException("岗位编号无效");
            if (Boolean.TRUE.equals(item.allowRepeatChat())) throw new IllegalArgumentException("批量投递不支持二次跟进");
            distinct.putIfAbsent(item.jobId(), item);
        }
        return admit(platform, runId == null ? id() : runId, List.copyOf(distinct.values()), false, wait).snapshot();
    }

    public QueueReceipt enqueue(String platform, String requestId, BatchDeliverItemRequest item) {
        return enqueue(platform, requestId, item, false);
    }

    public QueueReceipt enqueue(String raw, String requestId, BatchDeliverItemRequest item, boolean wait) {
        String platform = canonical(raw);
        if (requestId == null || !CLIENT_RUN_ID.matcher(requestId).matches()) throw new IllegalArgumentException("请求编号无效");
        if (item == null || item.jobId() == null || item.jobId() <= 0) throw new IllegalArgumentException("缺少有效岗位");
        return admit(platform, requestId, List.of(item), true, wait);
    }

    private QueueReceipt replay(String platform, String id, boolean single, List<BatchDeliverItemRequest> items) {
        if (single) {
            var old = lookup(id);
            if (old == null) return null;
            if (!old.platform().equals(platform) || !old.jobId().equals(items.getFirst().jobId())
                    || !Objects.equals(old.confirmation(), confirmation(platform, items.getFirst()))) {
                throw new IllegalStateException("该请求已绑定其他确认内容，请先核对原记录");
            }
            return getRequest(id);
        }
        var rows = history(platform, id);
        if (rows.isEmpty()) return null;
        var original = rows.stream().filter(r -> r.requestId().startsWith("batch:")).toList();
        if (original.size() != items.size()) throw new IllegalStateException("该批次的岗位已变化，请先核对原记录");
        for (int i = 0; i < items.size(); i++) {
            if (!confirmation(platform, items.get(i)).equals(original.get(i).confirmation())) {
                throw new IllegalStateException("该批次的确认内容已变化，请先核对原记录");
            }
        }
        return receipt(rows.getFirst(), snapshot(lane(platform), rows));
    }

    private record Prepared(BatchDeliverItemRequest item, String jobKey, String confirmation) {}

    private Prepared prepare(String platform, BatchDeliverItemRequest item, boolean single) {
        deliveries.get(platform).validateConfirmation(item, resumeResolver);
        var job = adapterRegistry.getRequired(platform).getJobById(item.jobId());
        if (job == null || job.getJobKey() == null || job.getJobKey().isBlank()) {
            throw new IllegalArgumentException("岗位信息已变化，请刷新后重新确认");
        }
        if (single) {
            String reason = skipReason(platform, job, Boolean.TRUE.equals(item.allowRepeatChat()));
            if (reason != null) throw new IllegalStateException(reason);
        }
        return new Prepared(item, job.getJobKey(), confirmation(platform, item));
    }

    public static final class BrowserBusy extends IllegalStateException {
        BrowserBusy() { super("浏览器正在处理其他任务，可选择最多等待 20 秒，超时不发送"); }
    }

    private java.util.function.LongSupplier waitClock = System::nanoTime;
    private java.util.function.LongSupplier deliveryClock = System::nanoTime;

    private boolean busy(String platform) {
        return coordinator != null && coordinator.deliveryBusy(platform);
    }

    private QueueReceipt admit(String platform, String id, List<BatchDeliverItemRequest> items, boolean single, boolean wait) {
        Lane lane = lane(platform);
        lane.lock.lock();
        try {
            var old = replay(platform, id, single, items);
            if (old != null) return old;
        } finally { lane.lock.unlock(); }
        requireAvailable();
        int limit = CollectionLimitPolicy.clampManualBatchDeliverLimit(deliveries.get(platform).configuredLimit());
        if (items.size() > limit) throw new IllegalArgumentException("超过当前平台设置的单次批量上限（" + limit + " 岗）");
        long session = browser == null ? 0 : browser.sessionGeneration(platform);
        if (browser != null && browser.isLoginChecked(platform) && !browser.isLoggedIn(platform)
                && !browser.hasSavedSession(platform)) throw new IllegalStateException("请先登录该平台后再确认");
        var prepared = items.stream().map(item -> prepare(platform, item, single)).toList();
        lane.lock.lock();
        try {
            var old = replay(platform, id, single, items);
            if (old != null) return old;
            requireAvailable();
            var existing = lane.current;
            boolean append = existing != null && existing.running();
            if (lane.legacy != null || (!append && lane.inFlight != null)) throw new IllegalStateException("上一条申请仍在收尾，请稍后核对");
            if (append && (!single || existing.stopRequested.get() || existing.circuitBreakReason != null)) {
                throw new IllegalStateException("这批任务正在运行或停止，请稍后再试");
            }
            if (!append && busy(platform) && !wait) throw new BrowserBusy();
            var now = Instant.now().toString();
            var run = append ? existing : new ActiveRun(single ? id() : id, platform, now);
            if (run.items.size() + prepared.size() > limit) throw new IllegalStateException("当前批次已达到安全上限");
            Set<String> keys = new HashSet<>();
            for (var entry : run.items) keys.add(entry.record.jobKey());
            List<MutableItem> accepted = new ArrayList<>();
            for (var candidate : prepared) {
                var item = candidate.item();
                if (!keys.add(candidate.jobKey())) throw new IllegalStateException("同一岗位已在这批任务中，请勿重复确认");
                if (blocked(platform, candidate.jobKey(), item.jobId())) throw new IllegalStateException("该岗位还有投递结果待核对，暂不能重发");
                int position = run.items.size() + accepted.size() + 1;
                var row = new DeliveryRecord(0, single ? id : "batch:" + platform + ":" + id + ":" + position,
                        run.runId, id(), platform, item.jobId(), candidate.jobKey(), item.trackId(), position,
                        "PENDING", null, null, false, false, now, now, candidate.confirmation());
                accepted.add(new MutableItem(row, item, session, wait));
            }
            if (!append && coordinator != null && !coordinator.beginDeliveryBatch()) {
                throw new IllegalStateException("正在维护，无法加入投递队列");
            }
            try {
                if (journal != null) journal.accept(accepted.stream().map(m -> m.record).toList());
                else accepted.forEach(entry -> localRecords.put(entry.record.requestId(), entry.record));
            } catch (RuntimeException failure) {
                if (!append && coordinator != null) coordinator.endDeliveryBatch();
                throw new IllegalStateException("未能保存投递记录，请先核对队列", failure);
            }
            run.items.addAll(accepted);
            if (!append) {
                lane.current = run;
                if (wait && busy(platform)) registerWait(accepted.getFirst(), waitClock.getAsLong());
                try {
                    executor.execute(() -> executeRun(lane, run));
                } catch (RejectedExecutionException failure) {
                    complete(lane, run, "服务正在退出，未发送后续岗位");
                }
            }
            changes.incrementAndGet();
            lane.changed.signalAll();
            return receipt(accepted.getFirst().record, run.toSnapshot());
        } finally {
            lane.lock.unlock();
        }
    }

    private void registerWait(MutableItem item, long now) {
        if (item.waitUntil == 0) item.waitUntil = now + TimeUnit.SECONDS.toNanos(20);
        if (item.ticket == null && coordinator != null) {
            item.ticket = coordinator.queueDelivery(item.record.platform());
        }
        item.message = "等待浏览器，最多 20 秒";
    }

    public void allowWait(String raw, String runId, String itemId) {
        var lane = lane(canonical(raw));
        lane.lock.lock();
        try {
            var run = lane.current;
            var item = run == null ? null : run.pending();
            if (item == null || run.stopRequested.get() || !run.runId.equals(runId)
                    || !item.record.itemId().equals(itemId) || !item.awaitingConsent
                    || waitClock.getAsLong() - item.waitUntil >= 0) {
                throw new IllegalStateException("等待请求已失效，请核对最新进度");
            }
            item.mayWait = true;
            item.awaitingConsent = false;
            item.waitUntil = 0;
            registerWait(item, waitClock.getAsLong());
            lane.changed.signalAll();
        } finally { lane.lock.unlock(); }
    }

    public BatchDeliverSnapshot cancelItem(String raw, String runId, String itemId) {
        var lane = lane(canonical(raw));
        lane.lock.lock();
        try {
            var run = lane.current;
            if (run == null || !run.runId.equals(runId)) throw new IllegalStateException("批次已变更，请刷新队列");
            var item = run.items.stream().filter(i -> i.record.itemId().equals(itemId)).findFirst()
                    .orElseThrow(() -> new IllegalStateException("未找到本批次的岗位"));
            if ("CANCELLED".equals(item.record.resultCode())) return run.toSnapshot();
            if (!"PENDING".equals(item.record.status())) throw new IllegalStateException("该项已开始处理或已经结束，无法移出");
            transition(item, "SKIPPED", "CANCELLED", null, false, "用户已移出队列，未发送");
            lane.changed.signalAll();
            return run.toSnapshot();
        } finally { lane.lock.unlock(); }
    }

    public BatchDeliverSnapshot stopBatch(String raw, String runId) {
        String platform = canonical(raw);
        Lane lane = lane(platform);
        lane.lock.lock();
        try {
            var run = lane.current;
            if (run == null || run.dismissed) return BatchDeliverSnapshot.idle(platform);
            if ((runId == null || run.runId.equals(runId)) && run.running()) {
                run.stopRequested.set(true);
                run.items.forEach(MutableItem::withdraw);
                lane.changed.signalAll();
            }
            return run.toSnapshot();
        } finally { lane.lock.unlock(); }
    }

    public BatchDeliverSnapshot dismissFinishedRun(String raw, String runId) {
        var platform = canonical(raw);
        var lane = lane(platform);
        lane.lock.lock();
        try {
            var run = lane.current;
            if (run == null || run.dismissed) return BatchDeliverSnapshot.idle(platform);
            if (!run.running() && (runId == null || run.runId.equals(runId))) {
                run.dismissed = true;
                return BatchDeliverSnapshot.idle(platform);
            }
            return run.toSnapshot();
        } finally { lane.lock.unlock(); }
    }

    public void review(String raw, String itemId, String decision) {
        String platform = canonical(raw);
        var lane = lane(platform);
        lane.lock.lock();
        try {
            if (journal == null) throw new IllegalStateException("暂时无法核对本地记录");
            var row = journal.find(platform, itemId);
            if ("READ".equals(decision)) {
                journal.acknowledge(platform, itemId);
            } else {
                if (!"SENT".equals(decision) && !"NOT_SENT".equals(decision)) {
                    throw new IllegalArgumentException("请选择核对结果");
                }
                if (!"UNCONFIRMED".equals(row.status()) || itemId.equals(lane.inFlight)) {
                    throw new IllegalStateException("该条仍在收尾或已核对，请刷新后再试");
                }
                boolean sent = "SENT".equals(decision);
                var adapter = adapterRegistry.getRequired(platform);
                var job = adapter.getJobById(row.jobId());
                if (sent && (job == null || !Objects.equals(job.getJobKey(), row.jobKey()))) {
                    throw new IllegalStateException("原岗位已变化，请回平台页核对");
                }
                if (sent && !PlatformJobAdapter.isDeliveredStatus(job.getDeliveryStatus()) && !adapter.markDelivered(row.jobId())) {
                    throw new IllegalStateException("未能更新岗位状态，请稍后重试");
                }
                journal.reconcile(row, sent);
                if (lane.current != null && lane.current.runId.equals(row.runId())) {
                    for (var entry : lane.current.items) {
                        if (entry.record.itemId().equals(itemId)) {
                            entry.record = journal.find(platform, itemId);
                            entry.message = entry.record.description();
                        }
                    }
                }
            }
            changes.incrementAndGet();
        } finally { lane.lock.unlock(); }
    }

    /** 旧同步接口也必须先持有账号执行权，队列内部直接调用原平台服务。 */
    public Map<String, Object> legacy(String raw, Long jobId, java.util.function.Supplier<Map<String, Object>> action) {
        return legacy(raw, jobId, null, action);
    }

    public Map<String, Object> legacy(String raw, Long jobId, Long trackId, java.util.function.Supplier<Map<String, Object>> action) {
        MutableItem entry;
        String platform = canonical(raw);
        long session = browser == null ? 0 : browser.sessionGeneration(platform);
        var attempt = new DeliveryAttempt(() -> closing.get() ||
                (browser != null && session != browser.sessionGeneration(platform)), ignored -> {});
        Lane lane = lane(platform);
        lane.lock.lock();
        try {
            requireAvailable();
            if (lane.legacy != null || lane.inFlight != null || (lane.current != null && lane.current.running())
                    || (lane.nextAttempt != 0 && System.nanoTime() - lane.nextAttempt < 0)) {
                return Map.of("success", false, "skipped", true, "message", "该平台有任务正在处理，请稍后再试");
            }
            var job = adapterRegistry.getRequired(platform).getJobById(jobId);
            if (job == null || job.getJobKey() == null || job.getJobKey().isBlank() || blocked(platform, job.getJobKey(), jobId)) {
                return Map.of("success", false, "skipped", true, "message", "岗位已变化或仍有投递结果待核对");
            }
            if (coordinator != null && !coordinator.beginDeliveryBatch()) throw new IllegalStateException("正在维护，无法投递");
            try {
                String now = Instant.now().toString();
                String operation = id();
                var row = new DeliveryRecord(0, "legacy:" + operation, operation, id(), platform, jobId,
                        job.getJobKey(), trackId, 1, "PENDING", null, null, false, false, now, now, operation);
                entry = new MutableItem(row, null, 0, false);
                if (journal != null) journal.accept(List.of(row));
                else localRecords.put(row.requestId(), row);
                transition(entry, "SENDING", null, null, false, "正在处理");
                lane.legacy = attempt;
            } catch (RuntimeException failure) {
                if (coordinator != null) coordinator.endDeliveryBatch();
                throw new IllegalStateException("未能保存投递记录，本次未发送", failure);
            }
        } finally { lane.lock.unlock(); }
        Map<String, Object> result = null;
        try {
            try {
                result = attempt.execute(() -> {
                    DeliveryAttempt.opening();
                    return action.get();
                });
            } catch (RuntimeException failure) {
                if (!attempt.stoppedBeforeSubmit()) throw failure;
            }
            if (attempt.stoppedBeforeSubmit()) result = attempt.expire();
            return result;
        } finally {
            lane.lock.lock();
            try {
                try {
                    applyResult(entry, result);
                } catch (RuntimeException failure) {
                    if (!com.zeqi.application.scoring.service.ScoringWriteLock.isSqliteBusyException(failure)) {
                        journalFailed = true;
                    }
                    log.error("旧入口投递回执无法保存，平台 {}", platform, failure);
                }
                lane.legacy = null;
                lane.nextAttempt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(nextIntervalMillis());
                if (coordinator != null) coordinator.endDeliveryBatch();
            } finally { lane.lock.unlock(); }
        }
    }

    private void transition(MutableItem item, String status, String code, String image, boolean jobClosed, String message) {
        item.withdraw();
        DeliveryRecord before = item.record;
        DeliveryRecord next = before.changed(status, code, image, jobClosed);
        if (journal != null) journal.transition(next, before.status());
        else localRecords.put(next.requestId(), next);
        item.record = next;
        item.message = message;
        if (!"SENDING".equals(status)) item.request = null;
        changes.incrementAndGet();
    }

    private void complete(Lane lane, ActiveRun run, String reason) {
        if (!run.running()) return;
        if (reason != null) run.circuitBreakReason = reason;
        try {
            for (var item : run.items) {
                if ("PENDING".equals(item.record.status())) {
                    transition(item, "SKIPPED", "STOPPED", null, false, "队列已停止，未发送");
                }
            }
        } catch (RuntimeException failure) {
            if (!com.zeqi.application.scoring.service.ScoringWriteLock.isSqliteBusyException(failure)) {
                journalFailed = true;
            }
            run.circuitBreakReason = "投递记录无法保存，已停止队列，请先核对";
            run.timeoutCircuitBreakItemId = null;
            run.lateReconciledStopped = false;
            log.error("保存队列收尾状态失败", failure);
        } finally {
            for (var item : run.items) {
                item.withdraw();
                boolean sending = "SENDING".equals(item.record.status());
                if (sending || "PENDING".equals(item.record.status())) {
                    item.record = item.record.changed(sending ? "UNCONFIRMED" : "SKIPPED", "INTERRUPTED", null, false);
                    item.message = item.record.description();
                }
                item.request = null;
            }
            run.currentJobId = null;
            run.currentJobName = null;
            run.waitingNext = false;
            run.finishedAt = Instant.now().toString();
            run.state = run.lateReconciledStopped ? "STOPPED"
                    : run.circuitBreakReason != null ? "CIRCUIT_BROKEN"
                    : run.stopRequested.get() ? "STOPPED" : "COMPLETED";
            if (lane.inFlight == null && coordinator != null) coordinator.endDeliveryBatch();
            lane.changed.signalAll();
            changes.incrementAndGet();
        }
    }

    private boolean sessionChanged(MutableItem item) {
        return browser != null && item.session != browser.sessionGeneration(item.record.platform());
    }

    private void awaitSpacing(Lane lane, ActiveRun run, long remaining) throws InterruptedException {
        run.waitingNext = true;
        try {
            if (sleeper == null) {
                lane.changed.awaitNanos(remaining);
            } else {
                // 可控时钟测试只中止停顿，不中断执行平台操作的线程。
                var pause = new FutureTask<Void>(() -> {
                    sleeper.sleepMillis(Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
                    return null;
                });
                var timer = Thread.startVirtualThread(() -> {
                    pause.run();
                    lane.lock.lock();
                    try { lane.changed.signalAll(); } finally { lane.lock.unlock(); }
                });
                try {
                    while (!pause.isDone() && !run.stopRequested.get()) lane.changed.await();
                    lane.nextAttempt = 0;
                } finally { if (!pause.isDone()) timer.interrupt(); }
            }
        } finally { run.waitingNext = false; }
    }

    private MutableItem selectNext(Lane lane, ActiveRun run) throws InterruptedException {
        lane.lock.lock();
        try {
            for (;;) {
                var item = run.pending();
                if (closing.get() || run.stopRequested.get() || run.circuitBreakReason != null || item == null) {
                    complete(lane, run, run.circuitBreakReason);
                    return null;
                }
                if (exitFrozen()) {
                    lane.changed.await(250, TimeUnit.MILLISECONDS);
                    continue;
                }
                long remaining = lane.nextAttempt - System.nanoTime();
                if (lane.nextAttempt != 0 && remaining > 0) {
                    awaitSpacing(lane, run, remaining);
                    continue;
                }
                // 等待预算属于当前队首，不能消耗后续岗位的时间。未经同意不会在空闲后自动发出。
                long now = waitClock.getAsLong();
                if (item.waitUntil != 0 && now - item.waitUntil >= 0) {
                    transition(item, "SKIPPED", "BUSY", null, false, "等待已过期，未发送，请重新确认");
                    continue;
                }
                if (sessionChanged(item)) {
                    run.circuitBreakReason = "登录账号已变化，未发送的岗位请重新确认";
                    continue;
                }
                if (item.ticket != null) {
                    if (item.ticket.ready()) return item;
                } else if (item.awaitingConsent || busy(run.platform)) {
                    if (item.mayWait) {
                        registerWait(item, now);
                    } else {
                        if (item.waitUntil == 0) item.waitUntil = now + TimeUnit.SECONDS.toNanos(20);
                        item.awaitingConsent = true;
                        item.message = "浏览器忙，请在 20 秒内选择是否等待，否则跳过";
                    }
                } else {
                    return item;
                }
                // await 原子释放账号锁。停止、移出和退出操作均可立即唤醒本线程。
                lane.changed.await(50, TimeUnit.MILLISECONDS);
            }
        } finally { lane.lock.unlock(); }
    }

    private void executeRun(Lane lane, ActiveRun run) {
        int failures = 0;
        int attempts = 0;
        try {
            for (;;) {
                MutableItem item = selectNext(lane, run);
                if (item == null) break;
                var record = item.record;
                var request = item.request;
                if (request == null) continue;
                var job = adapterRegistry.getRequired(run.platform).getJobById(request.jobId());
                String skip = job == null || !Objects.equals(job.getJobKey(), record.jobKey())
                        ? "岗位信息已变化，未发送" : skipReason(run.platform, job, Boolean.TRUE.equals(request.allowRepeatChat()));
                int limit = CollectionLimitPolicy.clampManualBatchDeliverLimit(deliveries.get(run.platform).configuredLimit());
                PlatformMonitorCoordinator.Run slot;
                lane.lock.lock();
                try {
                    if (closing.get() || exitFrozen() || run.stopRequested.get() || !"PENDING".equals(item.record.status())) continue;
                    if (sessionChanged(item)) {
                        run.circuitBreakReason = "登录账号已变化，未发送的岗位请重新确认";
                        continue;
                    }
                    if (skip != null || (item.waitUntil != 0 && waitClock.getAsLong() - item.waitUntil >= 0)) {
                        transition(item, "SKIPPED", "NOT_SENT", null, false, skip == null ? "等待已过期，请重新确认" : skip);
                        failures = 0;
                        continue;
                    }
                    if (attempts >= limit) {
                        run.circuitBreakReason = "已恢复默认安全上限或调整上限，本批达到 " + limit + " 次发送，已停止余下投递。";
                        continue;
                    }
                    slot = coordinator == null ? null : item.ticket != null ? item.ticket.claim()
                            : coordinator.tryAcquire(run.platform, PlatformMonitorCoordinator.Operation.DELIVERY);
                    if (coordinator != null && slot == null) continue;
                    try {
                        transition(item, "SENDING", null, null, false, "正在处理");
                    } catch (RuntimeException failure) {
                        if (slot != null) slot.close();
                        throw failure;
                    }
                    lane.inFlight = record.itemId();
                    run.currentJobId = record.jobId();
                    run.currentJobName = item.jobName;
                    attempts++;
                } finally { lane.lock.unlock(); }
                int index = record.position() - 1;
                long start = System.nanoTime();
                recordItemProgress(run, index, "BATCH_ITEM_START", 0);
                var lateCompleted = new java.util.concurrent.atomic.AtomicReference<Map<String, Object>>();
                var result = deliverOne(lane, run, item, request, slot, lateCompleted);
                lane.lock.lock();
                try {
                    Map<String, Object> late = lateCompleted.get();
                    if (late != null && late != result && canResolveLateResult(item, result, late)) {
                        result = late;
                    }
                    applyResult(item, result);
                    String status = item.record.status();
                    failures = "FAILED".equals(status) ? failures + 1 : 0;
                    boolean loginExpired = flag(result, "loginExpired");
                    boolean riskPaused = flag(result, "riskPaused");
                    boolean patternBreak = failures > 0 && CIRCUIT_BREAKER_PATTERN.matcher(item.message).find();
                    boolean timeoutOrUnconfirmed = lane.inFlight != null || "UNCONFIRMED".equals(status);
                    if (timeoutOrUnconfirmed || loginExpired || riskPaused || patternBreak) {
                        run.circuitBreakReason = "本批已暂停，请先核对平台状态。" + item.message;
                        run.timeoutCircuitBreakItemId = (timeoutOrUnconfirmed && !loginExpired && !riskPaused && !patternBreak)
                                ? item.record.itemId() : null;
                    } else if (failures >= MAX_CONSECUTIVE_FAILURES) {
                        run.circuitBreakReason = "连续两次投递失败，已暂停后续投递";
                        run.timeoutCircuitBreakItemId = null;
                    }
                    run.currentJobId = null;
                    run.currentJobName = null;
                    lane.nextAttempt = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(nextIntervalMillis());
                } finally { lane.lock.unlock(); }
                recordItemProgress(run, index, "BATCH_ITEM_" + item.record.status(),
                        TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            run.stopRequested.set(true);
        } catch (RuntimeException failure) {
            log.error("投递队列异常停止，平台 {}", run.platform, failure);
            lane.lock.lock();
            try {
                if (run.currentJobId != null
                        && !com.zeqi.application.scoring.service.ScoringWriteLock.isSqliteBusyException(failure)) {
                    journalFailed = true;
                }
                run.circuitBreakReason = "投递异常，已暂停本批，请先核对结果";
                run.timeoutCircuitBreakItemId = null;
                run.lateReconciledStopped = false;
            } finally { lane.lock.unlock(); }
        } finally {
            lane.lock.lock();
            try { complete(lane, run, run.circuitBreakReason); } finally { lane.lock.unlock(); }
            recordBatchDeliverSummary(run, failures);
        }
    }

    private record ResolvedOutcome(String status, String code, String image, boolean closed, String message, boolean definite) {}

    private ResolvedOutcome resolveOutcome(MutableItem item, Map<String, Object> result) {
        boolean unknown = result == null || flag(result, "unconfirmed");
        boolean login = flag(result, "loginExpired");
        boolean risk = flag(result, "riskPaused");
        boolean closed = flag(result, "jobClosed");
        boolean skipped = !unknown && !login && !risk && (flag(result, "alreadyApplied") || flag(result, "skipped") || closed);
        String status = unknown ? "UNCONFIRMED" : skipped ? "SKIPPED" : flag(result, "success") ? "SUCCESS" : "FAILED";
        String image = "SUCCESS".equals(status) ? Objects.toString(result.get("imageResumeStatus"), "") : "";
        if (!Set.of("NOT_REQUESTED", "SENT", "FAILED", "UNCONFIRMED").contains(image)) image = null;
        String code = login ? "LOGIN" : risk ? "RISK" : closed ? "CLOSED" : flag(result, "alreadyApplied") ? "ALREADY" : status;
        String message = result == null ? null : Objects.toString(result.get("message"), null);
        if (message == null || message.isBlank()) {
            message = login ? "请先登录" : risk ? "平台要求安全验证" : item.record.changed(status, code, image, closed).description();
        }
        return new ResolvedOutcome(status, code, image, closed, message, !unknown);
    }

    private void applyResult(MutableItem item, Map<String, Object> result) {
        ResolvedOutcome resolved = resolveOutcome(item, result);
        transition(item, resolved.status(), resolved.code(), resolved.image(), resolved.closed(), resolved.message());
    }

    private boolean canResolveLateResult(MutableItem item, Map<String, Object> currentResult, Map<String, Object> lateResult) {
        if (lateResult == null) return false;
        ResolvedOutcome current = resolveOutcome(item, currentResult);
        ResolvedOutcome next = resolveOutcome(item, lateResult);
        if (!next.definite()) return false;
        if ("UNCONFIRMED".equals(current.status())) {
            return isSafeResolutionForUnconfirmed(lateResult, next);
        }
        if ("SUCCESS".equals(current.status()) && "UNCONFIRMED".equals(current.image())) {
            return "SUCCESS".equals(next.status()) && "SENT".equals(next.image());
        }
        return false;
    }

    /**
     * 已提交等待回执超时的 UNCONFIRMED 仅允许被明确送达或明确未提交/已关闭/已投递的强证据覆盖；
     * 普通失败、网络异常或风控/登录失效均不得解除防重投保护。
     */
    private boolean isSafeResolutionForUnconfirmed(Map<String, Object> completedResult, ResolvedOutcome nextOutcome) {
        if (nextOutcome == null || !nextOutcome.definite()) return false;
        if ("SUCCESS".equals(nextOutcome.status())) return true;
        return "SKIPPED".equals(nextOutcome.status())
                && (nextOutcome.closed() || flag(completedResult, "alreadyApplied"));
    }

    private void reconcileLateReceiptLocked(ActiveRun run, MutableItem item, Map<String, Object> completedResult) {
        if (completedResult == null) return;
        ResolvedOutcome nextOutcome = resolveOutcome(item, completedResult);
        if (!nextOutcome.definite()) return;
        DeliveryRecord before = item.record;
        String expectedStatus;
        String expectedImage = null;
        if ("UNCONFIRMED".equals(before.status())) {
            if (!isSafeResolutionForUnconfirmed(completedResult, nextOutcome)) return;
            expectedStatus = "UNCONFIRMED";
        } else if ("SUCCESS".equals(before.status())
                && "UNCONFIRMED".equals(before.imageResumeStatus())
                && "SUCCESS".equals(nextOutcome.status())
                && "SENT".equals(nextOutcome.image())) {
            expectedStatus = "SUCCESS";
            expectedImage = "UNCONFIRMED";
        } else {
            return;
        }
        DeliveryRecord updated = before.changed(nextOutcome.status(), nextOutcome.code(), nextOutcome.image(), nextOutcome.closed());
        try {
            boolean persisted = journal == null
                    || journal.reconcileLateReceipt(updated, expectedStatus, expectedImage);
            if (!persisted) return;
            if (journal == null) localRecords.put(updated.requestId(), updated);
            item.record = updated;
            item.message = nextOutcome.message();
            syncBatchAfterLateReconcileLocked(run, item);
            changes.incrementAndGet();
        } catch (RuntimeException failure) {
            log.warn("迟到投递回执写回失败，平台 {}，itemId={}: {}", before.platform(), before.itemId(), failure.getMessage());
        }
    }

    private void syncBatchAfterLateReconcileLocked(ActiveRun run, MutableItem item) {
        if (run == null || item == null || !item.record.itemId().equals(run.timeoutCircuitBreakItemId)) {
            return;
        }
        DeliveryRecord updated = item.record;
        if ("UNCONFIRMED".equals(updated.status()) || "UNCONFIRMED".equals(updated.imageResumeStatus())) {
            run.circuitBreakReason = "本批已暂停，请先核对平台状态。" + item.message;
            return;
        }
        // 仅检查同批是否还有其他「整条投递 UNCONFIRMED」条目；前序成功岗位的图简待核对不会触发批次熔断，
        // 独立在条目上展示，不应阻止当前超时岗位迟到确认成功后解除旧熔断提示。
        boolean anyOtherUnconfirmed = run.items.stream().anyMatch(entry ->
                "UNCONFIRMED".equals(entry.record.status()));
        if (anyOtherUnconfirmed) {
            return;
        }
        run.timeoutCircuitBreakItemId = null;
        boolean hasPendingOrStopped = run.items.stream().anyMatch(entry ->
                "PENDING".equals(entry.record.status())
                        || ("SKIPPED".equals(entry.record.status())
                            && ("STOPPED".equals(entry.record.resultCode())
                                || "INTERRUPTED".equals(entry.record.resultCode()))));
        if (hasPendingOrStopped) {
            String stopNotice = "SUCCESS".equals(updated.status())
                    ? "原超时岗位已确认投递成功；其余后续岗位已停止未发送，如需继续请重新提交"
                    : "原超时岗位已确认结果；其余后续岗位已停止未发送，如需继续请重新提交";
            // 绝不自动恢复发送后续岗位，保留停止事实并清除失效的待核对警告。
            run.stopRequested.set(true);
            run.lateReconciledStopped = true;
            run.circuitBreakReason = stopNotice;
            if (!run.running()) {
                run.state = "STOPPED";
            }
        } else {
            run.lateReconciledStopped = false;
            run.circuitBreakReason = null;
            if (!run.running()) {
                run.state = run.stopRequested.get() ? "STOPPED" : "COMPLETED";
            }
        }
    }

    /** 超时仅停止等待。底层操作真正结束前，同一账号和更新保护均不可释放。 */
    private Map<String, Object> deliverOne(Lane lane, ActiveRun run, MutableItem item, BatchDeliverItemRequest request,
                                           PlatformMonitorCoordinator.Run slot,
                                           java.util.concurrent.atomic.AtomicReference<Map<String, Object>> lateCompleted) {
        var expired = new AtomicBoolean();
        String itemId = item.record.itemId();
        BooleanSupplier cancelled = () -> expired.get() || closing.get() || run.stopRequested.get()
                || !itemId.equals(lane.inFlight) || sessionChanged(item);
        var attempt = new DeliveryAttempt(cancelled, progress -> {
            if (itemId.equals(lane.inFlight) && "SENDING".equals(item.record.status())) item.message = progress;
        });
        PlatformDeliveryExecutor plugin = deliveries.get(run.platform);
        long seconds = plugin.timeoutSeconds();
        long lastNow = deliveryClock.getAsLong();
        long deadline = lastNow + TimeUnit.SECONDS.toNanos(seconds);
        var completedAtNanos = new java.util.concurrent.atomic.AtomicLong(Long.MIN_VALUE);
        var task = CompletableFuture.supplyAsync(() -> {
            Map<String, Object> completedResult = null;
            try {
                if (cancelled.getAsBoolean()) {
                    completedResult = Map.of("skipped", true, "message", "已停止，未发送");
                    return completedResult;
                }
                java.util.function.Supplier<Map<String, Object>> action =
                        () -> attempt.execute(() -> {
                            DeliveryAttempt.opening();
                            return plugin.deliver(request, cancelled);
                        });
                var result = slot == null ? action.get() : coordinator.withDeliverySlot(slot, action);
                // 旧适配器可能捕获了提交前的取消异常。此处仍持有在途编号，能准确区分点击前后。
                completedResult = attempt.cancelledBeforeClick() ? attempt.expire() : result;
                return completedResult;
            } finally {
                if (slot != null) slot.close();
                completedAtNanos.set(deliveryClock.getAsLong());
                lane.lock.lock();
                try {
                    if (completedResult != null) {
                        lateCompleted.set(completedResult);
                        if (!"SENDING".equals(item.record.status())) {
                            reconcileLateReceiptLocked(run, item, completedResult);
                        }
                    }
                    if (itemId.equals(lane.inFlight)) {
                        lane.inFlight = null;
                        if (!run.running() && coordinator != null) coordinator.endDeliveryBatch();
                        lane.changed.signalAll();
                    }
                } finally { lane.lock.unlock(); }
            }
        }, Thread::startVirtualThread);
        try {
            while (true) {
                long remainingNanos = deadline - lastNow;
                long waitMs = Math.max(1L, Math.min(100L, (remainingNanos + 999_999L) / 1_000_000L));
                try {
                    Map<String, Object> doneResult = task.get(waitMs, TimeUnit.MILLISECONDS);
                    long finishedAt = completedAtNanos.get();
                    if (finishedAt == Long.MIN_VALUE) {
                        finishedAt = deliveryClock.getAsLong();
                    }
                    if (finishedAt - deadline >= 0) {
                        lane.lock.lock();
                        try {
                            expired.set(true);
                            Map<String, Object> fallback = attempt.expire();
                            return canResolveLateResult(item, fallback, doneResult) ? doneResult : fallback;
                        } finally { lane.lock.unlock(); }
                    }
                    return doneResult;
                } catch (TimeoutException waiting) {
                    long now = deliveryClock.getAsLong();
                    lastNow = now;
                    // 图片上传等待回执期间，以及安全退出收尾阶段已提交等待回执期间，均保留原回执期限，避免 4 秒截短误标 UNCONFIRMED。
                    boolean preserveReceiptWindow = attempt.isUploading()
                            || (run.drainingForExit.get() && attempt.isAwaitingReceipt());
                    if (run.stopRequested.get() && !preserveReceiptWindow) {
                        deadline = Math.min(deadline, now + TimeUnit.SECONDS.toNanos(4));
                    }
                    if (now - deadline >= 0) {
                        lane.lock.lock();
                        try {
                            expired.set(true);
                            Map<String, Object> fallback = attempt.expire();
                            Map<String, Object> finished = lateCompleted.get();
                            if (finished != null) {
                                long finishedAt = completedAtNanos.get();
                                if (finishedAt != Long.MIN_VALUE && finishedAt - deadline < 0) {
                                    return finished;
                                }
                                if (canResolveLateResult(item, fallback, finished)) {
                                    return finished;
                                }
                            }
                            return fallback;
                        } finally { lane.lock.unlock(); }
                    }
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (ExecutionException failure) {
            log.warn("平台操作未返回有效回执，平台 {}", run.platform);
        }
        lane.lock.lock();
        try {
            expired.set(true);
            Map<String, Object> fallback = attempt.expire();
            Map<String, Object> finished = lateCompleted.get();
            return (finished != null && canResolveLateResult(item, fallback, finished))
                    ? finished : fallback;
        } finally { lane.lock.unlock(); }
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

    private void recordBatchDeliverSummary(ActiveRun run, int consecutiveFailures) {
        if (diagnosticsService == null || !diagnosticsService.isEnabled() || run == null) {
            return;
        }
        try {
            BatchDeliverSnapshot snap = run.toSnapshot();
            String diagPlatform = ScoringModels.PLATFORM_JOB51.equals(run.platform) ? "51job" : run.platform;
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

    private String skipReason(String platform, CanonicalJob job, boolean followUp) {
        var adapter = adapterRegistry.getRequired(platform);
        boolean repeat = followUp && deliveries.get(platform).supportsRepeatChat();
        if (job == null) return "岗位记录已不存在，未发送";

        var current = job.toScoringView();
        if (BossService.isUserIgnored(current)) return "岗位已忽略，未发送";
        if (BossService.isPlatformClosed(current)) return "岗位已关闭或归档，未发送";
        if (!repeat && PlatformJobAdapter.isDeliveredStatus(job.getDeliveryStatus())) return "岗位已投递，未重复发送";

        var tracker = trackerService.getTrackerByJobKey(platform, job.getJobKey());
        if (!repeat && tracker != null && tracker.getStage() != null && !"SAVED".equals(tracker.getStage())) {
            return "岗位已进入投后跟进，未重复发送";
        }

        if (!com.zeqi.application.scoring.service.BossRecommendationService.liveBlacklistHits(
                current,
                PlatformJobAdapter.blacklistSnapshotOf(adapter)
        ).isEmpty()) {
            return "岗位命中黑名单，未发送";
        }
        return null;
    }

    private static boolean flag(Map<String, Object> response, String key) {
        return response != null && Boolean.TRUE.equals(response.get(key));
    }

    private long nextIntervalMillis() {
        if (maxIntervalMs <= minIntervalMs) return minIntervalMs;
        return ThreadLocalRandom.current().nextLong(minIntervalMs, maxIntervalMs + 1);
    }
}
