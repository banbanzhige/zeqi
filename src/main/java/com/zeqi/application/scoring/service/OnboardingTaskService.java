package com.zeqi.application.scoring.service;

import com.zeqi.application.scoring.dto.JobTrackModels.SmartFillTrackItemDto;
import com.zeqi.application.scoring.dto.JobTrackModels.SmartFillTracksFromResumeRequest;
import com.zeqi.application.scoring.dto.JobTrackModels.SmartFillTracksFromResumeResponse;
import com.zeqi.application.scoring.dto.PlatformResumeModels;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;

import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

/**
 * 新手引导与简历中心的轻量后台任务协调器：
 * 1. 为平台在线简历同步（按平台）与简历一键智能填充（全局单飞）提供并发防重锁，避免重开向导或双击触发重复 AI 调用；
 * 2. 支持异步后台执行：收起向导或切换页面后任务继续运行，并自动落库与重算初筛分；
 * 3. 通过 Spring 事件联动工作台 SSE（/api/jobs/login-status/stream），实时推送阶段进度并保留最近一次完成结果（含待确认方向）。
 */
@Slf4j
@Service
public class OnboardingTaskService {

    public static final String STAGE_FETCHING = "FETCHING";
    public static final String STAGE_SAVED_LOCAL = "SAVED_LOCAL";
    public static final String STAGE_AI_PARSING = "AI_PARSING";
    public static final String STAGE_AUTO_FILLING = "AUTO_FILLING";
    public static final String STAGE_RUNNING = "RUNNING";
    public static final String STAGE_DONE = "DONE";
    public static final String STAGE_FAILED = "FAILED";
    public static final String STAGE_REVIEW_REQUIRED = "REVIEW_REQUIRED";
    private static final String SMART_FILL_BUSY_TIP = "已有方向分析正在运行，请稍后手动点击一键填充。";

    public record ResumeSyncTaskSnapshot(
            String taskId,
            String platform,
            boolean running,
            String stage,
            boolean useAi,
            String message,
            Long resumeId,
            String resumeTitle,
            String parseMode,
            String modelUsed,
            boolean reusedExisting,
            boolean aiFallback,
            List<String> detectedAttachments,
            boolean autoFillRequested,
            List<Long> autoFillTrackIds,
            boolean autoFillUseAi,
            long updatedAt
    ) {}

    public record SmartFillTaskSnapshot(
            String taskId,
            boolean running,
            String stage,
            boolean useAi,
            Long resumeId,
            String resumeTitle,
            List<Long> trackIds,
            String message,
            SmartFillTracksFromResumeResponse result,
            int recalculatedCount,
            long updatedAt
    ) {}

    public record OnboardingTasksSnapshot(
            Map<String, ResumeSyncTaskSnapshot> resumeSyncs,
            ResumeSyncTaskSnapshot latestResumeSync,
            SmartFillTaskSnapshot smartFill,
            long version
    ) {}

    public record OnboardingTaskUpdated(OnboardingTasksSnapshot snapshot) {}

    public record AsyncResumeSyncLaunch(
            boolean accepted,
            boolean alreadyRunning,
            ResumeSyncTaskSnapshot task,
            String message
    ) {}

    public record BlockingResumeSyncOutcome(
            boolean alreadyRunning,
            UserResumeService.PlatformResumeSyncResult result,
            ResumeSyncTaskSnapshot task
    ) {}

    public record AttachAutoFillOutcome(
            boolean attached,
            boolean alreadyCompleted,
            boolean triggeredNow,
            Long resumeId,
            ResumeSyncTaskSnapshot resumeTask,
            SmartFillTaskSnapshot smartFillTask,
            String message
    ) {}

    public record AsyncSmartFillLaunch(
            boolean accepted,
            boolean alreadyRunning,
            SmartFillTaskSnapshot task,
            String message
    ) {}

    public record BlockingSmartFillOutcome(
            boolean alreadyRunning,
            SmartFillTracksFromResumeResponse result,
            int recalculatedCount,
            SmartFillTaskSnapshot task
    ) {}

    private record PendingAutoFill(List<Long> trackIds, boolean useAi) {}
    private record ResumeSyncReservation(ResumeSyncTaskSnapshot task, boolean alreadyRunning) {}

    private final UserResumeService userResumeService;
    private final JobTrackService jobTrackService;
    private final PreScreenScoringService preScreenScoringService;
    private final ApplicationEventPublisher eventPublisher;

    private final AtomicLong taskSeq = new AtomicLong(0L);
    // 保持版本在正常重启后仍可比较，避免已打开的工作台误丢弃新进程的状态。
    private final AtomicLong snapshotVersion = new AtomicLong(System.currentTimeMillis());
    private final ConcurrentHashMap<String, AtomicBoolean> resumeSyncLocks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, ResumeSyncTaskSnapshot> resumeSyncStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, PendingAutoFill> pendingAutoFillByPlatform = new ConcurrentHashMap<>();
    private final AtomicReference<String> latestResumeSyncPlatform = new AtomicReference<>(null);

    private final AtomicBoolean smartFillLock = new AtomicBoolean(false);
    private final AtomicReference<SmartFillTaskSnapshot> smartFillState = new AtomicReference<>(null);

    private final ExecutorService executor = Executors.newFixedThreadPool(2, runnable -> {
        Thread thread = new Thread(runnable, "onboarding-resume-task");
        thread.setDaemon(true);
        return thread;
    });

    @Autowired
    public OnboardingTaskService(
            UserResumeService userResumeService,
            @Autowired(required = false) JobTrackService jobTrackService,
            @Autowired(required = false) PreScreenScoringService preScreenScoringService,
            @Autowired(required = false) ApplicationEventPublisher eventPublisher
    ) {
        this.userResumeService = userResumeService;
        this.jobTrackService = jobTrackService;
        this.preScreenScoringService = preScreenScoringService;
        this.eventPublisher = eventPublisher;
    }

    @PreDestroy
    void shutdown() {
        executor.shutdownNow();
    }

    public synchronized OnboardingTasksSnapshot getSnapshot() {
        Map<String, ResumeSyncTaskSnapshot> copy = new LinkedHashMap<>();
        for (String platform : ScoringModels.ALL_PLATFORMS) {
            ResumeSyncTaskSnapshot item = resumeSyncStates.get(platform);
            if (item != null) {
                copy.put(platform, item);
            }
        }
        String latestKey = latestResumeSyncPlatform.get();
        ResumeSyncTaskSnapshot latest = latestKey != null ? copy.get(latestKey) : null;
        if (latest == null && !copy.isEmpty()) {
            latest = copy.values().stream()
                    .max(Comparator.comparingLong(ResumeSyncTaskSnapshot::updatedAt))
                    .orElse(null);
        }
        return new OnboardingTasksSnapshot(copy, latest, smartFillState.get(), snapshotVersion.get());
    }

    public synchronized OnboardingTasksSnapshot dismissCompleted(String kind, String rawPlatform) {
        String normKind = kind == null ? "all" : kind.trim().toLowerCase(Locale.ROOT);
        boolean changed = false;
        if ("all".equals(normKind) || "resume".equals(normKind)) {
            if (rawPlatform != null && !rawPlatform.isBlank()) {
                String p = ScoringModels.normalizePlatform(rawPlatform);
                ResumeSyncTaskSnapshot prev = resumeSyncStates.get(p);
                if (prev != null && !prev.running() && resumeSyncStates.remove(p, prev)) {
                    latestResumeSyncPlatform.compareAndSet(p, null);
                    changed = true;
                }
            } else {
                for (Map.Entry<String, ResumeSyncTaskSnapshot> entry : new ArrayList<>(resumeSyncStates.entrySet())) {
                    if (!entry.getValue().running() && resumeSyncStates.remove(entry.getKey(), entry.getValue())) {
                        latestResumeSyncPlatform.compareAndSet(entry.getKey(), null);
                        changed = true;
                    }
                }
            }
        }
        if ("all".equals(normKind) || "smartfill".equals(normKind) || "smart_fill".equals(normKind)) {
            SmartFillTaskSnapshot prev = smartFillState.get();
            if (prev != null && !prev.running() && smartFillState.compareAndSet(prev, null)) {
                changed = true;
            }
        }
        return changed ? publishSnapshotChange() : getSnapshot();
    }

    public AsyncResumeSyncLaunch startResumeSyncAsync(String rawPlatform, boolean useAi, List<Long> autoFillTrackIds) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        List<Long> cleanTrackIds = sanitizeIds(autoFillTrackIds);
        boolean effectiveAi = useAi && userResumeService.isAiConfigured();
        AtomicBoolean lock = resumeSyncLocks.computeIfAbsent(platform, k -> new AtomicBoolean(false));
        ResumeSyncReservation reservation = reserveResumeSync(platform, effectiveAi, cleanTrackIds, lock);
        ResumeSyncTaskSnapshot task = reservation.task();
        if (!reservation.alreadyRunning()) {
            executor.submit(() -> {
                try {
                    executeResumeSyncUnderLock(task.taskId(), platform, useAi, effectiveAi, null);
                } finally {
                    lock.set(false);
                }
            });
        }
        return new AsyncResumeSyncLaunch(true, reservation.alreadyRunning(), task,
                task != null ? task.message() : "正在同步该平台在线简历，请稍候");
    }

    public BlockingResumeSyncOutcome runResumeSyncBlocking(String rawPlatform, boolean useAi, List<Long> autoFillTrackIds) {
        return runResumeSyncBlocking(rawPlatform, useAi, autoFillTrackIds, null);
    }

    public BlockingResumeSyncOutcome runResumeSyncBlocking(String rawPlatform, boolean useAi, List<Long> autoFillTrackIds,
                                                           String reviewToken) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        List<Long> cleanTrackIds = sanitizeIds(autoFillTrackIds);
        boolean effectiveAi = useAi && userResumeService.isAiConfigured();
        AtomicBoolean lock = resumeSyncLocks.computeIfAbsent(platform, k -> new AtomicBoolean(false));
        if (reviewToken != null && cleanTrackIds.isEmpty()) {
            PendingAutoFill pending = pendingAutoFillByPlatform.get(platform);
            if (pending != null) cleanTrackIds = pending.trackIds();
        }
        ResumeSyncReservation reservation = reserveResumeSync(platform, effectiveAi, cleanTrackIds, lock);
        if (reservation.alreadyRunning()) {
            return new BlockingResumeSyncOutcome(true, null, reservation.task());
        }
        try {
            UserResumeService.PlatformResumeSyncResult res =
                    executeResumeSyncUnderLock(reservation.task().taskId(), platform, useAi, effectiveAi, reviewToken);
            return new BlockingResumeSyncOutcome(false, res, resumeSyncStates.get(platform));
        } finally {
            lock.set(false);
        }
    }

    private synchronized ResumeSyncReservation reserveResumeSync(
            String platform, boolean effectiveAi, List<Long> cleanTrackIds, AtomicBoolean lock
    ) {
        if (!lock.compareAndSet(false, true)) {
            tryAttachToRunningSync(platform, cleanTrackIds, effectiveAi);
            return new ResumeSyncReservation(resumeSyncStates.get(platform), true);
        }

        String taskId = "rsync-" + platform + "-" + taskSeq.incrementAndGet();
        if (!cleanTrackIds.isEmpty()) {
            pendingAutoFillByPlatform.put(platform, new PendingAutoFill(cleanTrackIds, effectiveAi));
        } else {
            pendingAutoFillByPlatform.remove(platform);
        }
        ResumeSyncTaskSnapshot initial = buildInitialResumeSyncSnapshot(taskId, platform, effectiveAi, cleanTrackIds);
        putResumeSyncSnapshot(platform, initial);
        return new ResumeSyncReservation(initial, false);
    }

    public AttachAutoFillOutcome attachAutoFillToResumeSync(
            String rawPlatform,
            List<Long> rawTrackIds,
            boolean useAi,
            boolean triggerIfCompleted
    ) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        List<Long> cleanIds = sanitizeIds(rawTrackIds);
        if (cleanIds.isEmpty()) {
            throw new IllegalArgumentException("请先至少选择 1 个要求填充的求职方向");
        }
        boolean effectiveAi = useAi && userResumeService.isAiConfigured();
        ResumeSyncTaskSnapshot current;
        synchronized (this) {
            ResumeSyncTaskSnapshot updated = tryAttachToRunningSync(platform, cleanIds, effectiveAi);
            if (updated != null) {
                return new AttachAutoFillOutcome(
                        true, false, false, updated.resumeId(), updated, smartFillState.get(),
                        "已安排在简历同步完成后自动填充 " + cleanIds.size() + " 个方向"
                );
            }
            current = resumeSyncStates.get(platform);
            if (current != null && current.running()) {
                return new AttachAutoFillOutcome(false, false, false, current.resumeId(), current, smartFillState.get(),
                        "简历已保存，正在准备自动填充。请稍后查看结果。");
            }
        }
        if (current != null && !current.running() && STAGE_DONE.equals(current.stage()) && current.resumeId() != null) {
            if (triggerIfCompleted && jobTrackService != null) {
                SmartFillTracksFromResumeRequest req = SmartFillTracksFromResumeRequest.builder()
                        .resumeId(current.resumeId())
                        .trackIds(cleanIds)
                        .useAi(effectiveAi)
                        .overwriteExisting(false)
                        .async(true)
                        .build();
                AsyncSmartFillLaunch launch = startSmartFillAsync(req);
                return new AttachAutoFillOutcome(
                        false, true, !launch.alreadyRunning(), current.resumeId(),
                        current, launch.task(),
                        launch.alreadyRunning()
                                ? "简历已同步完成。" + SMART_FILL_BUSY_TIP
                                : "简历已同步完成，已立即启动" + (effectiveAi ? " AI " : "本机") + "填充 " + cleanIds.size() + " 个方向"
                );
            }
            return new AttachAutoFillOutcome(
                    false, true, false, current.resumeId(),
                    current, smartFillState.get(),
                    "简历已同步完成，可直接点击一键填充"
            );
        }
        return new AttachAutoFillOutcome(
                false, false, false, null,
                current, smartFillState.get(),
                "当前没有进行中的在线简历同步任务"
        );
    }

    public AsyncSmartFillLaunch startSmartFillAsync(SmartFillTracksFromResumeRequest rawReq) {
        SmartFillTracksFromResumeRequest req = copyRequest(rawReq);
        boolean confirming = req.getConfirmedWeakTrackIds() != null && !req.getConfirmedWeakTrackIds().isEmpty();
        boolean effectiveAi = !confirming && req.isUseAi() && userResumeService.isAiConfigured();
        if (!smartFillLock.compareAndSet(false, true)) {
            SmartFillTaskSnapshot current = smartFillState.get();
            return new AsyncSmartFillLaunch(
                    true, true, current,
                    current != null && current.message() != null ? current.message() : "正在分析简历并填充方向，请稍候"
            );
        }
        SmartFillTaskSnapshot initial = publishStartingSmartFill(req, confirming, effectiveAi);
        executor.submit(() -> {
            try {
                executeSmartFillUnderLock(initial.taskId(), req, effectiveAi);
            } finally {
                smartFillLock.set(false);
            }
        });
        return new AsyncSmartFillLaunch(true, false, initial, initial.message());
    }

    public BlockingSmartFillOutcome runSmartFillBlocking(SmartFillTracksFromResumeRequest rawReq) {
        SmartFillTracksFromResumeRequest req = copyRequest(rawReq);
        boolean confirming = req.getConfirmedWeakTrackIds() != null && !req.getConfirmedWeakTrackIds().isEmpty();
        boolean effectiveAi = !confirming && req.isUseAi() && userResumeService.isAiConfigured();
        if (!smartFillLock.compareAndSet(false, true)) {
            return new BlockingSmartFillOutcome(true, null, 0, smartFillState.get());
        }
        try {
            SmartFillTaskSnapshot initial = publishStartingSmartFill(req, confirming, effectiveAi);
            ExecutedSmartFill executed = executeSmartFillUnderLock(initial.taskId(), req, effectiveAi);
            return new BlockingSmartFillOutcome(false, executed.response(), executed.recalculatedCount(), smartFillState.get());
        } finally {
            smartFillLock.set(false);
        }
    }

    private SmartFillTaskSnapshot publishStartingSmartFill(
            SmartFillTracksFromResumeRequest req, boolean confirming, boolean effectiveAi
    ) {
        String label = confirming
                ? "正在填充已确认的 " + req.getConfirmedWeakTrackIds().size() + " 个方向…"
                : effectiveAi
                ? "AI 正在按方向零编造提取技能与经历（约 15–60 秒）…"
                : "正在用本机规则匹配简历并填充方向…";
        SmartFillTaskSnapshot previous = smartFillState.get();
        SmartFillTracksFromResumeResponse keptResult = null;
        if ((confirming || req.isMergeIntoPrevious()) && previous != null && previous.result() != null
                && Objects.equals(req.getResumeId(), previous.result().getResumeId())) {
            keptResult = previous.result();
        }
        SmartFillTaskSnapshot initial = new SmartFillTaskSnapshot(
                "sfill-" + taskSeq.incrementAndGet(), true, STAGE_RUNNING, effectiveAi,
                req.getResumeId(), resolveResumeTitleQuietly(req.getResumeId()),
                sanitizeIds(req.getTrackIds()), label, keptResult,
                0, System.currentTimeMillis()
        );
        putSmartFillSnapshot(initial);
        return initial;
    }

    private UserResumeService.PlatformResumeSyncResult executeResumeSyncUnderLock(
            String taskId,
            String platform,
            boolean requestedUseAi,
            boolean effectiveAi,
            String reviewToken
    ) {
        try {
            java.util.function.Consumer<UserResumeService.ResumeSyncProgress> listener =
                    progress -> recordResumeSyncProgress(taskId, platform, progress);
            UserResumeService.PlatformResumeSyncResult res = reviewToken == null
                    ? userResumeService.syncPlatformOnlineResume(platform, requestedUseAi, listener)
                    : userResumeService.syncPlatformOnlineResume(platform, requestedUseAi, listener, reviewToken);

            List<String> attachments = res != null && res.detectedAttachments() != null
                    ? List.copyOf(res.detectedAttachments()) : List.of();
            if (res != null && STAGE_REVIEW_REQUIRED.equals(res.status())) {
                PendingAutoFill pending = pendingAutoFillByPlatform.get(platform);
                putResumeSyncSnapshot(platform, new ResumeSyncTaskSnapshot(
                        taskId, platform, false, STAGE_REVIEW_REQUIRED, effectiveAi, res.message(),
                        null, null, null, null, false, false, List.of(), pending != null,
                        pending == null ? List.of() : pending.trackIds(), pending != null && pending.useAi(),
                        System.currentTimeMillis()));
                return res;
            }
            if (res == null || !res.success() || res.resume() == null) {
                String failMsg = res != null && res.message() != null && !res.message().isBlank()
                        ? res.message()
                        : "未能同步 " + ScoringModels.platformLabel(platform) + " 在线简历，请确认登录态后重试";
                putResumeSyncSnapshot(platform, new ResumeSyncTaskSnapshot(
                        taskId, platform, false, STAGE_FAILED, effectiveAi,
                        failMsg, null, null, null, null, false, false,
                        attachments, false, List.of(), false, System.currentTimeMillis()
                ));
                return res != null ? res : new UserResumeService.PlatformResumeSyncResult(
                        false, platform, PlatformResumeModels.STATUS_ERROR, failMsg,
                        null, null, null, null, null, List.of(), false, List.of(), 0
                );
            }

            PendingAutoFill pending;
            synchronized (this) {
                pending = pendingAutoFillByPlatform.remove(platform);
                if (pending == null || jobTrackService == null) {
                    putSavedResumeSnapshot(taskId, platform, effectiveAi, res, attachments, null, STAGE_DONE, res.message());
                    return res;
                }
                // 在锁内结束预约阶段，避免接收一个已无人消费的新预约。
                putSavedResumeSnapshot(taskId, platform, effectiveAi, res, attachments, pending,
                        STAGE_AUTO_FILLING, "简历已保存，正在准备填充已选方向…");
            }

            AsyncSmartFillLaunch launch = startSmartFillAsync(SmartFillTracksFromResumeRequest.builder()
                    .resumeId(res.resume().getId())
                    .trackIds(pending.trackIds())
                    .useAi(pending.useAi())
                    .overwriteExisting(false)
                    .async(true)
                    .build());
            putSavedResumeSnapshot(taskId, platform, effectiveAi, res, attachments,
                    launch.alreadyRunning() ? null : pending, STAGE_DONE,
                    launch.alreadyRunning() ? "简历已保存。" + SMART_FILL_BUSY_TIP : res.message());
            return res;
        } catch (Exception e) {
            log.error("同步平台 {} 在线简历任务异常", platform, e);
            String errMsg = "同步平台在线简历失败：" + (e.getMessage() != null ? e.getMessage() : "服务异常");
            ResumeSyncTaskSnapshot prev = resumeSyncStates.get(platform);
            putResumeSyncSnapshot(platform, new ResumeSyncTaskSnapshot(
                    taskId, platform, false, STAGE_FAILED, effectiveAi, errMsg,
                    prev != null ? prev.resumeId() : null,
                    prev != null ? prev.resumeTitle() : null,
                    prev != null ? prev.parseMode() : null,
                    prev != null ? prev.modelUsed() : null,
                    false, false, List.of(), false, List.of(), false, System.currentTimeMillis()
            ));
            throw e instanceof RuntimeException re ? re : new RuntimeException(errMsg, e);
        }
    }

    private synchronized void recordResumeSyncProgress(
            String taskId, String platform, UserResumeService.ResumeSyncProgress progress
    ) {
        PendingAutoFill pending = pendingAutoFillByPlatform.get(platform);
        ResumeSyncTaskSnapshot prev = resumeSyncStates.get(platform);
        putResumeSyncSnapshot(platform, new ResumeSyncTaskSnapshot(
                taskId, platform, true, progress.stage(), progress.useAi(), progress.message(),
                progress.resumeId() != null ? progress.resumeId() : prev.resumeId(),
                progress.resumeTitle() != null ? progress.resumeTitle() : prev.resumeTitle(),
                progress.parseMode() != null ? progress.parseMode() : prev.parseMode(),
                progress.modelUsed() != null ? progress.modelUsed() : prev.modelUsed(),
                progress.reusedExisting(), false, prev.detectedAttachments(),
                pending != null, pending != null ? pending.trackIds() : List.of(), pending != null && pending.useAi(),
                System.currentTimeMillis()
        ));
    }

    private void putSavedResumeSnapshot(
            String taskId, String platform, boolean effectiveAi, UserResumeService.PlatformResumeSyncResult result,
            List<String> attachments, PendingAutoFill pending, String stage, String message
    ) {
        boolean aiFallback = effectiveAi
                && !ResumeModels.PARSE_AI_STRUCTURED.equalsIgnoreCase(result.resume().getParseMode());
        putResumeSyncSnapshot(platform, new ResumeSyncTaskSnapshot(
                taskId, platform, STAGE_AUTO_FILLING.equals(stage), stage, effectiveAi, message,
                result.resume().getId(), result.resume().getTitle(), result.resume().getParseMode(),
                result.resume().getModelUsed(), result.reusedExisting(), aiFallback, attachments,
                pending != null, pending != null ? pending.trackIds() : List.of(), pending != null && pending.useAi(),
                System.currentTimeMillis()
        ));
    }

    private record ExecutedSmartFill(SmartFillTracksFromResumeResponse response, int recalculatedCount) {}

    private ExecutedSmartFill executeSmartFillUnderLock(
            String taskId,
            SmartFillTracksFromResumeRequest req,
            boolean effectiveAi
    ) {
        SmartFillTaskSnapshot running = smartFillState.get();
        SmartFillTracksFromResumeResponse keptResult = running != null ? running.result() : null;
        try {
            if (jobTrackService == null) {
                throw new IllegalStateException("求职方向服务未就绪");
            }
            SmartFillTracksFromResumeResponse res = jobTrackService.smartFillTracksFromResume(req);
            int totalRescored = 0;
            if (preScreenScoringService != null && res.getUpdatedTrackIds() != null) {
                for (Long tid : res.getUpdatedTrackIds()) {
                    PreferenceProfileDto prof = jobTrackService.getProfileForTrack(tid);
                    if (prof != null) {
                        if (res.getResumeBindingChangedTrackIds() != null
                                && res.getResumeBindingChangedTrackIds().contains(tid)) {
                            preScreenScoringService.markAiDeepReportsStaleForTrack(tid);
                        } else {
                            preScreenScoringService.markAiDeepReportsStale(prof, tid);
                        }
                        totalRescored += preScreenScoringService.rescoreAllPlatforms(prof, tid);
                    }
                }
            }
            SmartFillTracksFromResumeResponse mergedForSnapshot = mergeSmartFillResult(keptResult, res);
            putSmartFillSnapshot(new SmartFillTaskSnapshot(
                    taskId, false, STAGE_DONE, effectiveAi,
                    mergedForSnapshot.getResumeId(), mergedForSnapshot.getResumeTitle(),
                    sanitizeIds(req.getTrackIds()),
                    mergedForSnapshot.getMessage(),
                    mergedForSnapshot,
                    totalRescored,
                    System.currentTimeMillis()
            ));
            return new ExecutedSmartFill(req.isMergeIntoPrevious() ? mergedForSnapshot : res, totalRescored);
        } catch (Exception e) {
            log.warn("简历智能填充方向失败: {}", e.getMessage());
            String msg = e.getMessage() != null && !e.getMessage().isBlank() ? e.getMessage() : "智能填充失败";
            putSmartFillSnapshot(new SmartFillTaskSnapshot(
                    taskId, false, STAGE_FAILED, effectiveAi,
                    req.getResumeId(), resolveResumeTitleQuietly(req.getResumeId()),
                    sanitizeIds(req.getTrackIds()),
                    msg,
                    keptResult,
                    0,
                    System.currentTimeMillis()
            ));
            throw e instanceof RuntimeException re ? re : new RuntimeException(msg, e);
        }
    }

    private SmartFillTracksFromResumeResponse mergeSmartFillResult(
            SmartFillTracksFromResumeResponse prevRes,
            SmartFillTracksFromResumeResponse incoming
    ) {
        if (prevRes == null || incoming == null || !Objects.equals(prevRes.getResumeId(), incoming.getResumeId())) {
            return incoming;
        }
        Map<Long, SmartFillTrackItemDto> updated = new LinkedHashMap<>();
        if (incoming.getItems() != null) {
            for (SmartFillTrackItemDto item : incoming.getItems()) {
                if (item != null && item.getTrackId() != null) {
                    updated.put(item.getTrackId(), item);
                }
            }
        }
        List<SmartFillTrackItemDto> mergedItems = new ArrayList<>();
        if (prevRes.getItems() != null) {
            for (SmartFillTrackItemDto item : prevRes.getItems()) {
                if (item == null) continue;
                SmartFillTrackItemDto replacement = item.getTrackId() != null ? updated.remove(item.getTrackId()) : null;
                mergedItems.add(replacement != null ? replacement : item);
            }
        }
        mergedItems.addAll(updated.values());

        int filled = 0;
        int kept = 0;
        int skipped = 0;
        int fallback = 0;
        boolean aiExtracted = false;
        for (SmartFillTrackItemDto item : mergedItems) {
            if ("FILLED".equals(item.getStatus())) filled++;
            else if ("KEPT_EXISTING".equals(item.getStatus())) kept++;
            else if ("SKIPPED_CROSS_DOMAIN".equals(item.getStatus())) skipped++;
            if (SmartFillTrackItemDto.SOURCE_LOCAL_FALLBACK.equals(item.getMatchSource())) fallback++;
            if (SmartFillTrackItemDto.SOURCE_AI_EXTRACTED.equals(item.getMatchSource())) aiExtracted = true;
        }
        boolean aiFailed = fallback > 0 && (incoming.isAiTimedOutOrFailed() || prevRes.isAiTimedOutOrFailed());
        String fallbackReason = incoming.getAiFallbackReason() != null
                ? incoming.getAiFallbackReason()
                : prevRes.getAiFallbackReason();
        return SmartFillTracksFromResumeResponse.builder()
                .resumeId(prevRes.getResumeId())
                .resumeTitle(prevRes.getResumeTitle())
                .mode(aiExtracted ? "AI_MATCHED" : "LOCAL_MATCHED")
                .modelUsed(incoming.getModelUsed() != null && !incoming.getModelUsed().isBlank()
                        ? incoming.getModelUsed() : prevRes.getModelUsed())
                .filledCount(filled)
                .keptExistingCount(kept)
                .skippedCrossDomainCount(skipped)
                .fallbackCount(fallback)
                .aiTimedOutOrFailed(aiFailed)
                .aiFallbackReason(fallback > 0 ? fallbackReason : null)
                .items(mergedItems)
                .updatedTrackIds(incoming.getUpdatedTrackIds())
                .message(incoming.getMessage())
                .build();
    }

    private ResumeSyncTaskSnapshot buildInitialResumeSyncSnapshot(
            String taskId,
            String platform,
            boolean effectiveAi,
            List<Long> autoFillTrackIds
    ) {
        String platLabel = ScoringModels.platformLabel(platform);
        String msg = effectiveAi
                ? "正在读取 " + platLabel + " 在线简历（随后将本地脱敏并调用 AI 整理，约 20–60 秒）…"
                : "正在读取 " + platLabel + " 在线简历（将仅在本机脱敏整理）…";
        return new ResumeSyncTaskSnapshot(
                taskId, platform, true, STAGE_FETCHING, effectiveAi, msg,
                null, null, null, null, false, false, List.of(),
                !autoFillTrackIds.isEmpty(), autoFillTrackIds, effectiveAi,
                System.currentTimeMillis()
        );
    }

    private ResumeSyncTaskSnapshot tryAttachToRunningSync(
            String platform,
            List<Long> cleanIds,
            boolean effectiveAi
    ) {
        ResumeSyncTaskSnapshot prev = resumeSyncStates.get(platform);
        if (cleanIds.isEmpty() || prev == null || !prev.running() || STAGE_AUTO_FILLING.equals(prev.stage())) {
            return null;
        }
        pendingAutoFillByPlatform.put(platform, new PendingAutoFill(cleanIds, effectiveAi));
        ResumeSyncTaskSnapshot updated = new ResumeSyncTaskSnapshot(
                prev.taskId(), prev.platform(), true, prev.stage(), prev.useAi(),
                prev.message(), prev.resumeId(), prev.resumeTitle(), prev.parseMode(),
                prev.modelUsed(), prev.reusedExisting(), prev.aiFallback(), prev.detectedAttachments(),
                true, cleanIds, effectiveAi, System.currentTimeMillis()
        );
        putResumeSyncSnapshot(platform, updated);
        return updated;
    }

    private synchronized void putResumeSyncSnapshot(String platform, ResumeSyncTaskSnapshot snapshot) {
        if (!snapshot.running()) {
            pendingAutoFillByPlatform.remove(platform);
        }
        resumeSyncStates.put(platform, snapshot);
        latestResumeSyncPlatform.set(platform);
        publishSnapshotChange();
    }

    private synchronized void putSmartFillSnapshot(SmartFillTaskSnapshot snapshot) {
        smartFillState.set(snapshot);
        publishSnapshotChange();
    }

    private OnboardingTasksSnapshot publishSnapshotChange() {
        snapshotVersion.incrementAndGet();
        OnboardingTasksSnapshot snapshot = getSnapshot();
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new OnboardingTaskUpdated(snapshot));
        }
        return snapshot;
    }

    private String resolveResumeTitleQuietly(Long resumeId) {
        if (resumeId == null || resumeId <= 0 || userResumeService == null) {
            return null;
        }
        try {
            var detail = userResumeService.getResumeDetail(resumeId);
            return detail != null && detail.resume() != null ? detail.resume().getTitle() : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static SmartFillTracksFromResumeRequest copyRequest(SmartFillTracksFromResumeRequest req) {
        if (req == null) {
            return SmartFillTracksFromResumeRequest.builder().build();
        }
        return SmartFillTracksFromResumeRequest.builder()
                .resumeId(req.getResumeId())
                .trackIds(req.getTrackIds() != null ? new ArrayList<>(req.getTrackIds()) : null)
                .confirmedWeakTrackIds(req.getConfirmedWeakTrackIds() != null
                        ? new ArrayList<>(req.getConfirmedWeakTrackIds()) : null)
                .useAi(req.isUseAi())
                .overwriteExisting(req.isOverwriteExisting())
                .mergeIntoPrevious(req.isMergeIntoPrevious())
                .async(req.isAsync())
                .build();
    }

    public static List<Long> sanitizeIds(List<Long> raw) {
        if (raw == null || raw.isEmpty()) return List.of();
        LinkedHashSet<Long> set = new LinkedHashSet<>();
        for (Long id : raw) {
            if (id != null && id > 0) set.add(id);
        }
        return set.isEmpty() ? List.of() : List.copyOf(set);
    }
}
