package com.zeqi.application.scoring.service;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import com.zeqi.application.soe.service.SoeService;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import jakarta.annotation.PreDestroy;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Instant;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 模式 A：受控串行实测原岗详情页，确认岗位是否真下架或仍在招。
 * <p>
 * 特点：
 * 1. 商业平台（Boss / 智联 / 猎聘 / 51job / 外聘网）复用 {@link PlatformCommFetcher#fetchSingleJobDetail} 只读探测；
 * 2. 央国企（SOE）直接按报名截止日 0 浏览器瞬时校验；
 * 3. 单线程异步串行执行，默认单轮上限 15 岗，严格受各平台每日详情总配额约束，间隔 1.5~2.5 秒；
 * 4. 实测真下架 -> 写入客观 CLOSED_CONFIRMED；实测仍在招 -> 刷新 last_seen_at 续鲜并捕获薪资/门槛/JD 异动；
 * 5. 遇登录失效 / 安全验证 / 连续 2 次异常自动熔断暂停，未核验岗位保持原样绝不误判。
 */
@Slf4j
@Service
public class JobAvailabilityVerifyService {

    public static final long MIN_INTERVAL_MS = 1500L;
    public static final long MAX_INTERVAL_MS = 2500L;
    public static final int MAX_CONSECUTIVE_FAILURES = 2;

    @FunctionalInterface
    public interface PauseSleeper {
        void sleepMillis(long millis) throws InterruptedException;
    }

    @Data
    @NoArgsConstructor
    @AllArgsConstructor
    @Builder
    public static class VerifyStartRequest {
        /** IDS（勾选核验）或 STALE_UNSEEN（按久未出现自动挑一批核验） */
        private String mode;
        private List<Long> ids;
        private Integer olderThanDays;
        private Long trackId;
        private Boolean excludeDelivered;
        private Boolean excludeTracked;
        private Boolean excludeStarred;
        private Boolean includeStoppedSources;
        private Integer maxCount;
    }

    public record VerifyItemStatus(
            Long jobId,
            String jobName,
            String companyName,
            String salary,
            String status,
            String message,
            List<String> changeSummaries
    ) {}

    public record VerifySnapshot(
            String runId,
            String platform,
            String state,
            int total,
            int processed,
            int closedCount,
            int activeCount,
            int unconfirmedCount,
            int skippedCount,
            Long currentJobId,
            String currentJobName,
            boolean waitingNext,
            String circuitBreakReason,
            boolean stopRequested,
            String startedAt,
            String finishedAt,
            List<VerifyItemStatus> items
    ) {
        public static VerifySnapshot idle(String platform) {
            return new VerifySnapshot(
                    null, platform, "IDLE", 0, 0, 0, 0, 0, 0,
                    null, null, false, null, false, null, null, List.of()
            );
        }
    }

    private static final class MutableItem {
        final BossJobDataEntity job;
        volatile String status = "PENDING";
        volatile String message;
        volatile List<String> changeSummaries = List.of();

        MutableItem(BossJobDataEntity job) {
            this.job = job;
        }

        VerifyItemStatus toSnapshot() {
            return new VerifyItemStatus(
                    job.getId(),
                    job.getJobName(),
                    job.getCompanyName(),
                    job.getSalary(),
                    status,
                    message,
                    changeSummaries
            );
        }
    }

    private static final class MutableRun {
        final String runId;
        final String platform;
        final List<MutableItem> items;
        final String startedAt;
        final AtomicBoolean stopRequested = new AtomicBoolean(false);
        volatile String state = "RUNNING";
        volatile int totalCount = 0;
        volatile int processed = 0;
        volatile int closedCount = 0;
        volatile int activeCount = 0;
        volatile int unconfirmedCount = 0;
        volatile int skippedCount = 0;
        volatile Long currentJobId;
        volatile String currentJobName;
        volatile boolean waitingNext = false;
        volatile String circuitBreakReason;
        volatile String finishedAt;
        volatile boolean dismissed = false;

        MutableRun(String runId, String platform, List<MutableItem> items) {
            this.runId = runId;
            this.platform = platform;
            this.items = items;
            this.totalCount = items != null ? items.size() : 0;
            this.startedAt = Instant.now().toString();
        }

        VerifySnapshot toSnapshot() {
            return new VerifySnapshot(
                    runId,
                    platform,
                    state,
                    Math.max(totalCount, items.size()),
                    processed,
                    closedCount,
                    activeCount,
                    unconfirmedCount,
                    skippedCount,
                    currentJobId,
                    currentJobName,
                    waitingNext,
                    circuitBreakReason,
                    stopRequested.get(),
                    startedAt,
                    finishedAt,
                    items.stream().map(MutableItem::toSnapshot).toList()
            );
        }
    }

    private final PlatformJobAdapterRegistry adapterRegistry;
    private final JobLifecycleCleanupService cleanupService;

    @Autowired(required = false)
    private PlatformCommFetcher commFetcher;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private PendingQueueCountService pendingQueueCountService;

    @Autowired(required = false)
    private SoeService soeService;

    @Autowired(required = false)
    private PlatformCommSyncService platformCommSyncService;

    private PauseSleeper sleeper = Thread::sleep;

    private final Map<String, MutableRun> latestRuns = new ConcurrentHashMap<>();
    private final ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "zeqi-verify-job-status");
        t.setDaemon(true);
        return t;
    });

    public JobAvailabilityVerifyService(
            PlatformJobAdapterRegistry adapterRegistry,
            JobLifecycleCleanupService cleanupService
    ) {
        this.adapterRegistry = adapterRegistry;
        this.cleanupService = cleanupService;
    }

    public void setOptionalDependencies(
            PlatformCommFetcher commFetcher,
            JobChangeLogService changeLogService,
            PreScreenScoringService scoringService,
            PreferenceProfileService profileService,
            PendingQueueCountService pendingCountService,
            SoeService soeService,
            PauseSleeper sleeper
    ) {
        this.commFetcher = commFetcher;
        this.jobChangeLogService = changeLogService;
        this.preScreenScoringService = scoringService;
        this.preferenceProfileService = profileService;
        this.pendingQueueCountService = pendingCountService;
        this.soeService = soeService;
        if (sleeper != null) this.sleeper = sleeper;
    }

    @PreDestroy
    public void shutdown() {
        executor.shutdownNow();
    }

    public VerifySnapshot getSnapshot(String rawPlatform) {
        String normPlatform = ScoringModels.normalizePlatform(rawPlatform);
        MutableRun run = latestRuns.get(normPlatform);
        return (run != null && !run.dismissed) ? run.toSnapshot() : VerifySnapshot.idle(normPlatform);
    }

    public boolean hasRunningVerification() {
        return latestRuns.values().stream().anyMatch(run -> run != null && "RUNNING".equals(run.state));
    }

    public VerifySnapshot requestStop(String rawPlatform, String runId) {
        String normPlatform = ScoringModels.normalizePlatform(rawPlatform);
        MutableRun run = latestRuns.get(normPlatform);
        if (run == null || run.dismissed) return VerifySnapshot.idle(normPlatform);
        if (runId == null || runId.isBlank() || runId.equals(run.runId)) {
            run.stopRequested.set(true);
        }
        return run.toSnapshot();
    }

    /**
     * 持久关闭已完成/已停止/已熔断的在招核验横幅快照（运行中任务不受影响，保留原批次引用）。
     */
    public synchronized VerifySnapshot dismissFinishedRun(String rawPlatform, String runId) {
        String normPlatform = ScoringModels.normalizePlatform(rawPlatform);
        MutableRun run = latestRuns.get(normPlatform);
        if (run == null || run.dismissed) return VerifySnapshot.idle(normPlatform);
        if ("RUNNING".equals(run.state)) {
            return run.toSnapshot();
        }
        if (runId == null || runId.isBlank() || runId.equals(run.runId)) {
            run.dismissed = true;
            return VerifySnapshot.idle(normPlatform);
        }
        return run.toSnapshot();
    }

    public synchronized VerifySnapshot startVerification(String rawPlatform, VerifyStartRequest req) {
        String normPlatform = ScoringModels.normalizePlatform(rawPlatform);
        MutableRun existing = latestRuns.get(normPlatform);
        if (existing != null && "RUNNING".equals(existing.state)) {
            throw new IllegalStateException("该平台已有在招状态核验任务正在运行中，请等待完成或先停止");
        }

        // 央国企：0 浏览器，按报名截止日瞬时核验
        if (ScoringModels.PLATFORM_SOE.equals(normPlatform)) {
            return runInstantSoeDeadlineVerify(req);
        }

        if (commFetcher == null) {
            throw new IllegalStateException("跨平台详情探测服务未就绪");
        }

        JobLifecycleCleanupService.QuotaSnapshot quota = cleanupService.resolveVerifyQuota(normPlatform);
        if (quota.dailyRemaining() <= 0) {
            throw new IllegalStateException("今日该平台防风控详情上限（" + quota.dailyLimit()
                    + " 次）已达阈值（择栖完全免费，此限制仅用于保护账号防封；可在「平台配置」调高上限或前往「系统设置」解除防风控限额）");
        }

        int requestedCap = req != null && req.getMaxCount() != null && req.getMaxCount() > 0
                ? req.getMaxCount()
                : quota.batchLimit();
        int effectiveCap = Math.max(1, Math.min(requestedCap, Math.min(quota.batchLimit(), quota.dailyRemaining())));

        List<BossJobDataEntity> candidates = resolveVerifyCandidates(normPlatform, req, effectiveCap);
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("当前没有符合核验条件的在招岗位（已自动跳过平台确认停招的岗位）");
        }

        String runId = UUID.randomUUID().toString().replace("-", "");
        List<MutableItem> items = candidates.stream().map(MutableItem::new).toList();
        MutableRun run = new MutableRun(runId, normPlatform, items);
        latestRuns.put(normPlatform, run);

        executor.submit(() -> executeCommercialRun(run, quota.dailyLimit()));
        return run.toSnapshot();
    }

    private List<BossJobDataEntity> resolveVerifyCandidates(
            String normPlatform, VerifyStartRequest req, int cap
    ) {
        String mode = req != null && req.getMode() != null && !req.getMode().isBlank()
                ? req.getMode().trim().toUpperCase(Locale.ROOT)
                : JobLifecycleCleanupService.MODE_STALE_UNSEEN;

        if (JobLifecycleCleanupService.MODE_IDS.equals(mode)) {
            List<Long> ids = req != null && req.getIds() != null ? req.getIds() : List.of();
            Set<Long> seen = new LinkedHashSet<>();
            List<BossJobDataEntity> out = new ArrayList<>();
            for (Long id : ids) {
                if (id == null || id <= 0 || !seen.add(id)) continue;
                BossJobDataEntity view = adapterRegistry.getScoringViewById(normPlatform, id);
                if (view == null) continue;
                if (BossService.isObjectivePlatformClosed(view)) continue;
                out.add(view);
                if (out.size() >= cap) break;
            }
            return out;
        }

        boolean excludeDelivered = req == null || req.getExcludeDelivered() == null || Boolean.TRUE.equals(req.getExcludeDelivered());
        boolean excludeTracked = req == null || req.getExcludeTracked() == null || Boolean.TRUE.equals(req.getExcludeTracked());
        boolean excludeStarred = req == null || req.getExcludeStarred() == null || Boolean.TRUE.equals(req.getExcludeStarred());
        boolean includeStoppedSources = req != null && Boolean.TRUE.equals(req.getIncludeStoppedSources());
        return cleanupService.selectCandidatesForLiveVerify(
                normPlatform,
                req != null ? req.getOlderThanDays() : null,
                req != null ? req.getTrackId() : null,
                excludeDelivered,
                excludeTracked,
                excludeStarred,
                includeStoppedSources,
                cap,
                LocalDateTime.now()
        );
    }

    private VerifySnapshot runInstantSoeDeadlineVerify(VerifyStartRequest req) {
        LocalDateTime now = LocalDateTime.now();
        String mode = req != null && req.getMode() != null && !req.getMode().isBlank()
                ? req.getMode().trim().toUpperCase(Locale.ROOT)
                : JobLifecycleCleanupService.MODE_STALE_UNSEEN;
        PlatformJobAdapter soeAdapter = adapterRegistry.getRequired(ScoringModels.PLATFORM_SOE);

        String runId = UUID.randomUUID().toString().replace("-", "");
        List<MutableItem> items = new ArrayList<>();
        MutableRun run = new MutableRun(runId, ScoringModels.PLATFORM_SOE, items);
        Set<String> companiesToRescore = new LinkedHashSet<>();
        boolean anyMutated = false;

        if (JobLifecycleCleanupService.MODE_IDS.equals(mode)) {
            List<Long> rawIds = req != null && req.getIds() != null ? req.getIds() : List.of();
            for (Long id : new LinkedHashSet<>(rawIds)) {
                if (id == null || id <= 0) continue;
                BossJobDataEntity job = adapterRegistry.getScoringViewById(ScoringModels.PLATFORM_SOE, id);
                if (job == null) continue;
                MutableItem item = new MutableItem(job);
                if (BossService.isObjectivePlatformClosed(job)) {
                    item.status = "CLOSED";
                    item.message = "已确认过报名截止日 / 停招";
                    run.closedCount++;
                } else if (job.getDeadlineAt() != null && !job.getDeadlineAt().isAfter(now)) {
                    boolean marked = soeAdapter.markObjectivePlatformClosed(id);
                    if (marked) {
                        anyMutated = true;
                        if (jobChangeLogService != null) {
                            jobChangeLogService.recordManualLifecycleChange(
                                    ScoringModels.PLATFORM_SOE, job, JobChangeLogService.TYPE_CLOSED,
                                    firstNonBlank(job.getRecruitmentStatus(), "招聘中"),
                                    "已过报名截止",
                                    "核验央国企报名截止日已过（" + job.getDeadlineAt().toLocalDate() + "），已自动归档停招"
                            );
                        }
                        if (job.getCompanyName() != null && !job.getCompanyName().isBlank()) {
                            companiesToRescore.add(job.getCompanyName().trim());
                        }
                        item.status = "CLOSED";
                        item.message = "已过报名截止日（" + job.getDeadlineAt().toLocalDate() + "），已自动归档停招";
                        run.closedCount++;
                    } else {
                        item.status = "UNCONFIRMED";
                        item.message = "已过报名截止日，但写入本地数据库失败";
                        run.unconfirmedCount++;
                    }
                } else if (job.getDeadlineAt() == null) {
                    item.status = "UNCONFIRMED";
                    item.message = "公告未标注报名截止日，无法自动判定在招状态，建议点原链接确认";
                    run.unconfirmedCount++;
                } else {
                    item.status = "ACTIVE";
                    item.message = "仍在报名期内（截止 " + job.getDeadlineAt().toLocalDate() + "）";
                    run.activeCount++;
                }
                run.processed++;
                items.add(item);
            }
            run.totalCount = items.size();
        } else {
            Set<Long> activeBeforeIds = new HashSet<>();
            for (BossJobDataEntity j : adapterRegistry.listScoringViews(ScoringModels.PLATFORM_SOE)) {
                if (j != null && j.getId() != null && !BossService.isObjectivePlatformClosed(j)) {
                    activeBeforeIds.add(j.getId());
                }
            }

            int expiredNow = soeService != null ? soeService.expireOverdueJobs(now) : 0;
            if (expiredNow > 0) {
                anyMutated = true;
            }

            List<BossJobDataEntity> newlyClosed = adapterRegistry.listScoringViews(ScoringModels.PLATFORM_SOE).stream()
                    .filter(j -> j != null && j.getId() != null && activeBeforeIds.contains(j.getId())
                            && BossService.isObjectivePlatformClosed(j))
                    .toList();
            // 全量统计关闭计数与待重评公司，仅截断明细展示列表（前 100 条），避免超过 100 岗时漏计、漏重评或进度超 100%
            run.totalCount = newlyClosed.size();
            for (BossJobDataEntity job : newlyClosed) {
                run.closedCount++;
                run.processed++;
                if (job.getCompanyName() != null && !job.getCompanyName().isBlank()) {
                    companiesToRescore.add(job.getCompanyName().trim());
                }
                if (items.size() < 100) {
                    MutableItem item = new MutableItem(job);
                    item.status = "CLOSED";
                    item.message = job.getDeadlineAt() != null
                            ? "已过报名截止日（" + job.getDeadlineAt().toLocalDate() + "），已自动归档停招"
                            : "已过报名截止日，已自动归档停招";
                    items.add(item);
                }
            }
        }

        if (anyMutated) {
            if (pendingQueueCountService != null) {
                pendingQueueCountService.invalidate(ScoringModels.PLATFORM_SOE);
            }
            if (!companiesToRescore.isEmpty() && preScreenScoringService != null && preferenceProfileService != null) {
                try {
                    ScoringModels.PreferenceProfileDto profile = preferenceProfileService.getOrCreateActiveProfile();
                    preScreenScoringService.rescoreCompaniesJobsAllTracks(ScoringModels.PLATFORM_SOE, companiesToRescore, profile);
                } catch (Exception ignored) {
                }
            }
        }

        run.state = "COMPLETED";
        run.finishedAt = Instant.now().toString();
        latestRuns.put(ScoringModels.PLATFORM_SOE, run);
        return run.toSnapshot();
    }

    private void executeCommercialRun(MutableRun run, int dailyLimit) {
        String platform = run.platform;
        PlatformJobAdapter adapter = adapterRegistry.getRequired(platform);
        int consecutiveFailures = 0;
        Set<String> companiesToRescore = new LinkedHashSet<>();

        try {
            for (int i = 0; i < run.items.size(); i++) {
                MutableItem item = run.items.get(i);
                if (run.stopRequested.get()) {
                    markRemainingSkipped(run, i, "已手动停止核验");
                    run.state = "STOPPED";
                    break;
                }

                if (!cleanupService.reserveVerifyDetailAttempt(platform, dailyLimit)) {
                    run.circuitBreakReason = "今日该平台防风控详情上限已达阈值（免费软件，仅为保护账号防封；可在「平台配置」调高或到「系统设置」解除限额）";
                    markRemainingSkipped(run, i, "已达今日防风控详情上限");
                    run.state = "CIRCUIT_BROKEN";
                    break;
                }

                BossJobDataEntity job = item.job;
                run.currentJobId = job.getId();
                run.currentJobName = job.getJobName();
                item.status = "CHECKING";
                item.message = "正在只读核验原岗详情页...";

                String externalKey = resolveExternalKey(platform, job);
                PlatformCommFetcher.FetchedJobDetail detail;
                try {
                    detail = commFetcher.fetchSingleJobDetail(platform, job.getJobUrl(), externalKey);
                } catch (Exception e) {
                    log.warn("核验 {} 岗位状态异常 (id={}): {}", platform, job.getId(), e.getMessage());
                    detail = PlatformCommFetcher.FetchedJobDetail.error("读取原页失败：" + e.getMessage());
                }

                if (detail == null) {
                    item.status = "UNCONFIRMED";
                    item.message = "未能读取原页内容，保持原状态";
                    run.unconfirmedCount++;
                    run.processed++;
                    consecutiveFailures++;
                } else if (PlatformCommFetcher.STATUS_NOT_LOGGED_IN.equals(detail.status())) {
                    item.status = "UNCONFIRMED";
                    item.message = firstNonBlank(detail.message(), "平台登录态已失效");
                    run.unconfirmedCount++;
                    run.processed++;
                    run.circuitBreakReason = firstNonBlank(detail.message(), "平台登录态已失效，已自动暂停核验，请重新登录后重试");
                    markRemainingSkipped(run, i + 1, "登录失效已暂停");
                    run.state = "CIRCUIT_BROKEN";
                    break;
                } else if (PlatformCommFetcher.STATUS_RISK_PAUSED.equals(detail.status())) {
                    item.status = "UNCONFIRMED";
                    item.message = firstNonBlank(detail.message(), "触发安全验证");
                    run.unconfirmedCount++;
                    run.processed++;
                    run.circuitBreakReason = firstNonBlank(detail.message(), "平台触发安全验证或限流，已自动暂停保护账号");
                    markRemainingSkipped(run, i + 1, "安全验证已暂停");
                    run.state = "CIRCUIT_BROKEN";
                    break;
                } else if (PlatformCommFetcher.STATUS_CLOSED.equals(detail.status())) {
                    if (isKeyMismatch(platform, externalKey, detail.externalJobKey())) {
                        item.status = "UNCONFIRMED";
                        item.message = "详情页岗位标识不匹配，保守跳过";
                        run.unconfirmedCount++;
                        run.processed++;
                        consecutiveFailures++;
                    } else {
                        boolean marked = adapter.markObjectivePlatformClosed(job.getId());
                        if (marked) {
                            if (jobChangeLogService != null) {
                                String oldRec = job.getRecruitmentStatus() != null && !job.getRecruitmentStatus().isBlank()
                                        ? job.getRecruitmentStatus() : "招聘中";
                                jobChangeLogService.recordManualLifecycleChange(
                                        platform, job, JobChangeLogService.TYPE_CLOSED,
                                        oldRec, "已停招（实测确认）",
                                        "实测原岗位详情页确认已下架或停止招聘"
                                );
                            }
                            if (job.getCompanyName() != null && !job.getCompanyName().isBlank()) {
                                companiesToRescore.add(job.getCompanyName().trim());
                            }
                            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(platform);
                            String closedMsg = firstNonBlank(detail.message(), "实测已下架/停招，已客观归档");
                            if (platformCommSyncService != null) {
                                try {
                                    platformCommSyncService.syncSnapshotsAvailabilityForLocalJob(
                                            platform, job.getId(), PlatformCommSyncService.AVAIL_CLOSED_CONFIRMED, closedMsg);
                                    platformCommSyncService.clearLocalJobLinkInvalid(platform, job.getId());
                                } catch (Exception ignored) {}
                            }
                            item.status = "CLOSED";
                            item.message = closedMsg;
                            run.closedCount++;
                            consecutiveFailures = 0;
                        } else {
                            item.status = "UNCONFIRMED";
                            item.message = "原页显示已停招，但写入状态失败";
                            run.unconfirmedCount++;
                            consecutiveFailures++;
                        }
                        run.processed++;
                    }
                } else if (PlatformCommFetcher.STATUS_LINK_INVALID.equals(detail.status())) {
                    String invalidMsg = firstNonBlank(detail.message(), "原链接失效或返回 404，保守跳过（未标停招）");
                    if (platformCommSyncService != null) {
                        try {
                            platformCommSyncService.recordLocalJobLinkInvalid(platform, job.getId(), invalidMsg);
                        } catch (Exception ignored) {}
                    }
                    item.status = "UNCONFIRMED";
                    item.message = invalidMsg;
                    run.unconfirmedCount++;
                    run.processed++;
                    consecutiveFailures = 0;
                } else if (PlatformCommFetcher.STATUS_SUCCESS.equals(detail.status())) {
                    if (isKeyMismatch(platform, externalKey, detail.externalJobKey())) {
                        item.status = "UNCONFIRMED";
                        item.message = "详情页岗位标识不匹配，保守跳过";
                        run.unconfirmedCount++;
                        run.processed++;
                        consecutiveFailures++;
                    } else {
                        LocalDateTime observedAt = LocalDateTime.now();
                        BossJobDataEntity beforeView = adapterRegistry.getScoringViewById(platform, job.getId());
                        boolean persistedActive = adapter.recordVerifiedActiveObservation(
                                job.getId(),
                                detail.salary(),
                                detail.experience(),
                                detail.degree(),
                                detail.hrActiveStatus(),
                                detail.jobDescription(),
                                observedAt
                        );
                        if (!persistedActive) {
                            item.status = "UNCONFIRMED";
                            item.message = "原页显示仍在招，但写入本地数据库失败";
                            run.unconfirmedCount++;
                            run.processed++;
                            consecutiveFailures++;
                        } else {
                            if (platformCommSyncService != null) {
                                try {
                                    platformCommSyncService.syncSnapshotsAvailabilityForLocalJob(
                                            platform, job.getId(), PlatformCommSyncService.AVAIL_ACTIVE, null);
                                    platformCommSyncService.clearLocalJobLinkInvalid(platform, job.getId());
                                } catch (Exception ignored) {
                                }
                            }
                            List<String> changeSummaries = List.of();
                            if (jobChangeLogService != null && beforeView != null) {
                                BossJobDataEntity afterView = adapterRegistry.getScoringViewById(platform, job.getId());
                                if (afterView != null) {
                                    var changes = jobChangeLogService.detectAndRecordChanges(platform, beforeView, afterView, observedAt);
                                    if (!changes.isEmpty()) {
                                        changeSummaries = changes.stream()
                                                .map(c -> firstNonBlank(c.getSummary(), c.getChangeLabel()))
                                                .filter(s -> s != null && !s.isBlank())
                                                .toList();
                                    }
                                }
                            }
                            if (job.getCompanyName() != null && !job.getCompanyName().isBlank()) {
                                // 实测老岗恢复在招会改变同社在招样本数与薪资分位，统一纳入同公司跨方向批量重评
                                companiesToRescore.add(job.getCompanyName().trim());
                            } else if (preScreenScoringService != null && preferenceProfileService != null) {
                                try {
                                    preScreenScoringService.rescoreJob(platform, job.getId(), preferenceProfileService.getOrCreateActiveProfile());
                                } catch (Exception ignored) {
                                }
                            }
                            if (pendingQueueCountService != null) pendingQueueCountService.invalidate(platform);
                            item.status = "ACTIVE";
                            item.changeSummaries = changeSummaries;
                            item.message = changeSummaries.isEmpty()
                                    ? "仍在招 · 已刷新在招核验时间"
                                    : "仍在招 · 捕获异动：" + String.join("；", changeSummaries);
                            run.activeCount++;
                            run.processed++;
                            consecutiveFailures = 0;
                        }
                    }
                } else {
                    item.status = "UNCONFIRMED";
                    item.message = firstNonBlank(detail.message(), "暂未能确认原页状态，保持原样");
                    run.unconfirmedCount++;
                    run.processed++;
                    consecutiveFailures++;
                }

                if (consecutiveFailures >= MAX_CONSECUTIVE_FAILURES && i + 1 < run.items.size()) {
                    run.circuitBreakReason = "连续 " + consecutiveFailures + " 次未能读取原页状态，已自动暂停核验";
                    markRemainingSkipped(run, i + 1, "连续异常已暂停");
                    run.state = "CIRCUIT_BROKEN";
                    break;
                }

                if (i + 1 < run.items.size() && !run.stopRequested.get()) {
                    run.waitingNext = true;
                    try {
                        long pauseMs = MIN_INTERVAL_MS + ThreadLocalRandom.current().nextLong(MAX_INTERVAL_MS - MIN_INTERVAL_MS + 1);
                        sleeper.sleepMillis(pauseMs);
                    } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        run.stopRequested.set(true);
                    } finally {
                        run.waitingNext = false;
                    }
                }
            }

            if ("RUNNING".equals(run.state)) {
                run.state = run.stopRequested.get() ? "STOPPED" : "COMPLETED";
            }
        } catch (Exception e) {
            log.error("后台串行核验 {} 岗位在招状态异常中止", platform, e);
            run.circuitBreakReason = "核验过程出现异常：" + e.getMessage();
            run.state = "CIRCUIT_BROKEN";
        } finally {
            run.currentJobId = null;
            run.currentJobName = null;
            run.waitingNext = false;
            run.finishedAt = Instant.now().toString();
            if (!companiesToRescore.isEmpty() && preScreenScoringService != null && preferenceProfileService != null) {
                try {
                    ScoringModels.PreferenceProfileDto profile = preferenceProfileService.getOrCreateActiveProfile();
                    preScreenScoringService.rescoreCompaniesJobsAllTracks(platform, companiesToRescore, profile);
                } catch (Exception ignored) {
                }
            }
        }
    }

    private static void markRemainingSkipped(MutableRun run, int fromIndex, String reason) {
        for (int j = fromIndex; j < run.items.size(); j++) {
            MutableItem item = run.items.get(j);
            if ("PENDING".equals(item.status)) {
                item.status = "SKIPPED";
                item.message = reason;
                run.skippedCount++;
                run.processed++;
            }
        }
    }

    private static String resolveExternalKey(String platform, BossJobDataEntity job) {
        String key = firstNonBlank(job.getEncryptId(), BossService.buildBossJobKey(job),
                job.getId() != null ? String.valueOf(job.getId()) : "");
        if (ScoringModels.PLATFORM_WPIN.equals(platform)) {
            String wpinId = PlatformCommSyncService.wpinExternalJobId(BossService.buildBossJobKey(job));
            if (wpinId != null && !wpinId.isBlank()) return wpinId;
        }
        if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
            String guid = com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(key);
            if (guid == null && job.getJobUrl() != null) {
                guid = com.zeqi.application.gxrc.GxrcJobKey.extractGuidFromDetailUrl(job.getJobUrl());
            }
            if (guid != null && !guid.isBlank()) return guid;
        }
        return key;
    }

    private static boolean isKeyMismatch(String platform, String expectedKey, String actualKey) {
        if (actualKey == null || actualKey.isBlank() || expectedKey == null || expectedKey.isBlank()) {
            return false;
        }
        return !PlaywrightPlatformCommFetcher.isMatchingPlatformDetailKey(platform, expectedKey, actualKey.trim());
    }

    private static String firstNonBlank(String... values) {
        if (values == null) return "";
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }
}
