package com.zeqi.application.scoring.controller;

import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.MonitorPlanService;
import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.soe.service.SoeMonitorScheduler;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.worker.gxrc.GxrcMonitorScheduler;
import com.zeqi.worker.scheduler.*;
import com.zeqi.worker.service.ManualBatchDeliverService;
import com.zeqi.worker.wpin.WpinMonitorScheduler;
import jakarta.annotation.PreDestroy;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.context.event.EventListener;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.time.ZoneId;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.ReentrantLock;

/** 统一读取业务服务的快照，调度和停止仍由原平台执行。 */
@RestController
@RequestMapping("/api/queue-center")
@RequiredArgsConstructor
public class QueueCenterController {
    private final PlatformMonitorCoordinator coordinator;
    private final ManualBatchDeliverService deliveries;
    private final MonitorPlanService plans;
    private final JobAnalysisQueueService ai;
    private final PlatformCommAutoSyncScheduler communication;
    private final BossMonitorScheduler boss;
    private final ZhilianMonitorScheduler zhilian;
    private final LiepinMonitorScheduler liepin;
    private final Job51MonitorScheduler job51;
    private final WpinMonitorScheduler wpin;
    private final GxrcMonitorScheduler gxrc;
    private final SoeMonitorScheduler soe;
    private final NotificationRhythmService notifications;

    private final String instanceId = UUID.randomUUID().toString();
    private final ReentrantLock snapshotLock = new ReentrantLock();
    private final AtomicLong version = new AtomicLong();
    private final Set<Client> clients = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean sampling = new AtomicBoolean();
    private final AtomicReference<JobAnalysisQueueService.AiQueueSummarySnapshot> aiSummary = new AtomicReference<>();
    private Map<String, Object> previous;
    private Map<String, MonitorPlanService.Plan> planCache = Map.of();
    private long planReadAt;
    private NotificationRhythmService.DigestPlan digestPlan;
    private long deliveryVersion = -1;
    private int unresolved;
    private List<ManualBatchDeliverService.DeliveryRecord> issues = List.of();
    private List<ManualBatchDeliverService.DeliveryRecord> latestDeliveries = List.of();

    @ModelAttribute
    void requireAccess(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "请先解锁择栖再查看任务");
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, Object>> invalid(IllegalArgumentException e) {
        return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
    }

    @ExceptionHandler(IllegalStateException.class)
    ResponseEntity<Map<String, Object>> conflict(IllegalStateException e) {
        return ResponseEntity.status(409).body(Map.of("success", false, "message", e.getMessage()));
    }

    @EventListener
    public void aiChanged(JobAnalysisQueueService.AiQueueSummaryChanged event) {
        aiSummary.accumulateAndGet(event.snapshot(), (old, next) -> old == null || old.version() < next.version() ? next : old);
    }

    @GetMapping("/overview")
    public Map<String, Object> overview() { return snapshot(true); }

    @PutMapping("/capacity")
    public Map<String, Object> capacity(@RequestBody PlatformMonitorCoordinator.Capacity policy) {
        coordinator.configureCapacity(policy);
        return Map.of("success", true, "overview", overview());
    }

    public record AiSelection(String action, List<Long> ids) {}

    @PostMapping("/analysis/selected")
    public Map<String, Object> changeSelected(@RequestBody AiSelection selection) {
        var result = ai.changeSelected(selection.ids(), selection.action());
        return Map.of("success", true, "changed", result.changed(), "skipped", result.skipped());
    }

    public record DigestPatch(Long revision, Boolean enabled, List<String> times) {}

    @PutMapping("/digest")
    public Map<String, Object> updateDigest(@RequestBody DigestPatch patch) {
        notifications.changeDigestPlan(patch.revision(), patch.enabled(), patch.times());
        return Map.of("success", true, "overview", overview());
    }

    @GetMapping("/digest/preview")
    public Map<String, Object> digestPreview() {
        var preview = notifications.previewDailyDigest();
        return Map.of("success", true, "hasContent", preview.isHasContent(),
                "newJobs", preview.getNewJobCount(), "highScores", preview.getHighScoreCount(),
                "changes", preview.getChangeCount(), "alerts", preview.getUnhealthyPlatformCount());
    }

    @GetMapping("/records")
    public Map<String, Object> records(@RequestParam(defaultValue = "0") long before,
                                       @RequestParam(defaultValue = "50") int limit,
                                       @RequestParam(defaultValue = "false") boolean issuesOnly) {
        int size = Math.clamp(limit, 1, 50);
        var page = deliveries.records(before, size + 1, issuesOnly);
        return Map.of("success", true, "items", page.stream().limit(size).toList(),
                "next", page.size() > size ? page.get(size - 1).sequence() : 0);
    }

    private Map<String, Object> snapshot(boolean freshPlans) {
        snapshotLock.lock();
        try {
            long now = System.nanoTime();
            if (freshPlans || planCache.isEmpty() || now - planReadAt > TimeUnit.SECONDS.toNanos(15)) {
                Map<String, MonitorPlanService.Plan> next = new LinkedHashMap<>();
                for (String key : MonitorPlanService.PLATFORMS) {
                    try {
                        next.put(key, plans.read(key));
                    } catch (RuntimeException ignored) {
                        // 未知配置不显示成已暂停，其他平台仍可用。
                    }
                }
                planCache = Map.copyOf(next);
                try {
                    digestPlan = notifications.digestPlan(java.time.LocalDateTime.now());
                } catch (RuntimeException unavailable) {
                    digestPlan = null;
                }
                planReadAt = now;
            }
            List<Map<String, Object>> activities = new ArrayList<>();
            List<Map<String, Object>> batches = new ArrayList<>();
            int running = 0;
            int needsAction = 0;
            for (String key : MonitorPlanService.PLATFORMS) {
                Map<String, Object> status;
                try {
                    status = new LinkedHashMap<>(monitor(key));
                    status.keySet().retainAll(STATUS_FIELDS);
                } catch (RuntimeException e) {
                    status = new LinkedHashMap<>(Map.of("unavailable", true));
                }
                var plan = planCache.get(key);
                if (plan != null) {
                    status.put("monitorEnabled", plan.enabled());
                    status.put("monitorIntervalMinutes", plan.intervalMinutes());
                    status.put("monitorActiveHours", plan.activeHours());
                    if (!plan.enabled()) status.remove("nextScanAt");
                }
                if (Boolean.TRUE.equals(status.get("isRunning"))) running++;
                if (Boolean.TRUE.equals(status.get("pausedByRisk")) || Boolean.TRUE.equals(status.get("accountMismatchWarning"))) needsAction++;
                activities.add(Map.of("platform", key, "kind", "monitor", "snapshot", status));
                if (!deliveries.isSupportedPlatform(key)) continue;
                var batch = deliveries.getStatus(key);
                if (batch == null || batch.runId() == null) continue;
                if ("RUNNING".equals(batch.state())) running++;
                batches.add(Map.of("platform", key, "snapshot", batch));
            }
            long revision = deliveries.changeVersion();
            if (deliveryVersion != revision) {
                issues = deliveries.records(0, 50, true);
                latestDeliveries = deliveries.records(0, 50, false);
                unresolved = deliveries.actionCount();
                deliveryVersion = revision;
            }
            if (aiSummary.get() == null) aiSummary.compareAndSet(null, ai.getActiveSummarySnapshot());
            Map<String, Object> state = new LinkedHashMap<>();
            state.put("success", true);
            state.put("instanceId", instanceId);
            state.put("zoneId", ZoneId.systemDefault().getId());
            state.put("coordinator", coordinator.getCoordinatorSnapshot());
            state.put("plans", planCache);
            state.put("activities", activities);
            state.put("deliveries", batches);
            state.put("issues", issues);
            state.put("latestDeliveries", latestDeliveries);
            state.put("ai", aiSummary.get());
            if (digestPlan != null) state.put("notifications", Map.of("digest", digestPlan));
            state.put("syncRunning", communication.isAutoSyncRunning());
            state.put("syncDeferred", communication.hasAnyDeferredSync());
            state.put("pendingCount", Map.of("runningTasks", running, "needsAction", needsAction + unresolved));
            if (!state.equals(previous)) {
                previous = state;
                version.incrementAndGet();
            }
            var result = new LinkedHashMap<>(state);
            result.put("version", version.get());
            result.put("generatedAt", Instant.now().toString());
            return result;
        } finally {
            snapshotLock.unlock();
        }
    }

    private static final Set<String> STATUS_FIELDS = Set.of("runId", "isRunning", "stopping", "currentTaskMode",
            "currentTriggerSource", "currentProgressMessage", "currentProgressCurrent", "currentProgressTotal",
            "pausedByRisk", "accountMismatchWarning", "pausedByWaterline", "lastScanAt", "lastMessage", "nextScanAt",
            "recentRuns");

    private Map<String, Object> monitor(String key) {
        return switch (key) {
            case "boss" -> boss.queueStatus();
            case "zhilian" -> zhilian.queueStatus();
            case "liepin" -> liepin.queueStatus();
            case "job51" -> job51.queueStatus();
            case "wpin" -> wpin.queueStatus();
            case "gxrc" -> gxrc.queueStatus();
            case "soe" -> soe.queueStatus();
            default -> throw new IllegalArgumentException("不支持的招聘平台");
        };
    }

    @PutMapping("/plans/{platform}")
    public Map<String, Object> updatePlan(@PathVariable String platform, @RequestBody MonitorPlanService.Patch patch) {
        var saved = plans.update(platform, patch);
        switch (saved.platform()) {
            case "boss" -> boss.onConfigUpdated(false);
            case "zhilian" -> zhilian.onConfigUpdated(false);
            case "liepin" -> liepin.onConfigUpdated(false);
            case "job51" -> job51.onConfigUpdated(false);
            case "wpin" -> wpin.onConfigUpdated(saved.enabled());
            case "gxrc" -> gxrc.onConfigUpdated(false);
            case "soe" -> soe.onConfigUpdated(saved.enabled());
        }
        return Map.of("success", true, "plan", saved, "overview", overview());
    }

    @PostMapping("/plans/{platform}/run")
    public Map<String, Object> run(@PathVariable String platform) {
        String key = MonitorPlanService.platform(platform);
        if (Boolean.TRUE.equals(monitor(key).get("pausedByRisk"))) {
            throw new IllegalStateException("请先回平台页完成安全验证");
        }
        // 从中心手动发起始终只采集，不继承平台的自动联系选项。
        return switch (key) {
            case "boss" -> boss.triggerScanNow(null, null, null, true);
            case "zhilian" -> zhilian.triggerScanNow(null, false);
            case "liepin" -> liepin.triggerScanNow(null, false);
            case "job51" -> job51.triggerScanNow(null, false);
            case "wpin" -> started(wpin.runNowAsync(null, "MANUAL"));
            case "gxrc" -> started(gxrc.runNowAsync(null, "MANUAL"));
            case "soe" -> started(soe.runNowAsync(null, null, "MANUAL"));
            default -> throw new IllegalArgumentException("不支持的招聘平台");
        };
    }

    private Map<String, Object> started(boolean started) {
        return Map.of("success", started, "message", started ? "已启动采集" : "暂时无法启动，请查看平台状态");
    }

    @PostMapping("/plans/{platform}/runs/{runId}/stop")
    public Map<String, Object> stop(@PathVariable String platform, @PathVariable String runId) {
        boolean stopped = switch (MonitorPlanService.platform(platform)) {
            case "boss" -> boss.stopScan(runId);
            case "zhilian" -> zhilian.stopScan(runId);
            case "liepin" -> liepin.stopScan(runId);
            case "job51" -> job51.stopScan(runId);
            case "wpin" -> wpin.stopScan(runId);
            case "gxrc" -> gxrc.stopScan(runId);
            case "soe" -> soe.stopScan(runId);
            default -> false;
        };
        if (!stopped) throw new IllegalStateException("本轮已结束或正在停止，请查看最新进度");
        return Map.of("success", true, "message", "正在停止本轮，定时计划保持不变");
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter stream() {
        var client = new Client();
        var initial = overview();
        client.unsubscribe = ai.subscribeQueue(client::enqueue);
        clients.add(client);
        client.emitter.onCompletion(client::close);
        client.emitter.onTimeout(client::close);
        client.emitter.onError(error -> client.close());
        client.offer(initial);
        client.start();
        return client.emitter;
    }

    @Scheduled(fixedDelay = 1000)
    public void publish() {
        if (clients.isEmpty() || !sampling.compareAndSet(false, true)) return;
        Thread.startVirtualThread(() -> {
            try {
                var state = snapshot(false);
                clients.forEach(client -> client.offer(state));
            } finally {
                sampling.set(false);
            }
        });
    }

    @PreDestroy
    public void close() {
        clients.forEach(Client::close);
        clients.clear();
    }

    /** 每条连接独立顺序发送。队列满则断开并由客户端补快照，慢连接不拖累业务线程。 */
    private final class Client {
        final SseEmitter emitter = new SseEmitter(0L);
        final java.util.concurrent.BlockingQueue<SseEmitter.SseEventBuilder> pending =
                new java.util.concurrent.ArrayBlockingQueue<>(64);
        final AtomicBoolean closed = new AtomicBoolean();
        Runnable unsubscribe;
        volatile Thread writer;
        long offered;

        void enqueue(String event, Object data) {
            if (!closed.get() && !pending.offer(SseEmitter.event().name(event).data(data))) {
                Thread.startVirtualThread(this::close);
            }
        }

        synchronized void offer(Map<String, Object> state) {
            long revision = (long) state.get("version");
            if (revision <= offered) return;
            offered = revision;
            enqueue("snapshot", state);
        }

        void start() {
            writer = Thread.startVirtualThread(() -> {
                try {
                    while (!closed.get()) {
                        var event = pending.poll(15, TimeUnit.SECONDS);
                        if (!closed.get()) emitter.send(event != null ? event : SseEmitter.event().name("ping").data("ok"));
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                } catch (IOException | IllegalStateException disconnected) {
                    // 浏览器切页、锁定或离线。
                } finally { close(); }
            });
        }

        void close() {
            if (!closed.compareAndSet(false, true)) return;
            clients.remove(this);
            if (unsubscribe != null) unsubscribe.run();
            if (writer != null && writer != Thread.currentThread()) writer.interrupt();
            pending.clear();
            emitter.complete();
        }
    }
}
