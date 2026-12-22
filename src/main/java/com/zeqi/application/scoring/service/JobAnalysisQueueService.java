package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.Phase3Models.AnalysisTaskDto;
import com.zeqi.application.scoring.dto.Phase3Models.QueueSummaryDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobAnalysisTaskEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobAnalysisTaskMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.context.annotation.DependsOn;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Phase 3：持久化 AI 深度分析异步队列与 SSE 实时进度服务（job_analysis_task）。
 * <p>
 * 关键特性：
 * 1. 按配置并发消费，默认使用一个工作线程；
 * 2. 同岗位活动任务（QUEUED/COLLECTING/ANALYZING）自动去重，防止用户重复点击连烧 Token；
 * 3. 应用重启自动将上次意外中断的 COLLECTING/ANALYZING 任务标记为 FAILED（可一键重试），并恢复未执行的 QUEUED 队列；
 * 4. 全程通过 SSE 实时推送状态流转（QUEUED → COLLECTING → ANALYZING → DONE / FAILED / CANCELLED）。
 */
@Slf4j
@Service
@DependsOn("scoringSchemaInitializer")
public class JobAnalysisQueueService {

    public static final String STATUS_QUEUED = "QUEUED";
    public static final String STATUS_COLLECTING = "COLLECTING";
    public static final String STATUS_ANALYZING = "ANALYZING";
    public static final String STATUS_DONE = "DONE";
    public static final String STATUS_FAILED = "FAILED";
    public static final String STATUS_CANCELLED = "CANCELLED";
    static final String DEFAULT_FAILURE_MESSAGE = "研判未完成，请检查模型配置或稍后重试";
    private static final java.util.regex.Pattern SENSITIVE_ERROR_PATTERN = java.util.regex.Pattern.compile(
            "(?i)(https?://|bearer\\s+|sk-[a-z0-9_-]{6,}|api[_-]?key\\s*[:=])"
    );
    private static final java.util.regex.Pattern HTTP_AUTH_PATTERN = java.util.regex.Pattern.compile(
            "(?i)(?:http|status|状态码|code)[^0-9]{0,8}(401|403)\\b|\\b(401|403)\\s*(unauthorized|forbidden)\\b"
    );
    private static final java.util.regex.Pattern HTTP_NOT_FOUND_PATTERN = java.util.regex.Pattern.compile(
            "(?i)(?:http|status|状态码|code)[^0-9]{0,8}404\\b|\\b404\\s*not\\s*found\\b"
    );
    private static final java.util.regex.Pattern HTTP_RATE_LIMIT_PATTERN = java.util.regex.Pattern.compile(
            "(?i)(?:http|status|状态码|code)[^0-9]{0,8}429\\b|\\b429\\s*too\\s*many\\s*requests\\b"
    );
    private static final java.util.regex.Pattern HTTP_SERVER_ERROR_PATTERN = java.util.regex.Pattern.compile(
            "(?i)(?:http|status|状态码|code)[^0-9]{0,8}(500|502|503|504)\\b|\\b(500|502|503|504)\\s*(bad\\s*gateway|service\\s*unavailable|internal\\s*server\\s*error)\\b"
    );

    static final List<String> ACTIVE_STATUSES = List.of(STATUS_QUEUED, STATUS_COLLECTING, STATUS_ANALYZING);
    private static final int DEFAULT_LIST_LIMIT = 30;
    private static final int MAX_LIST_LIMIT = 500;

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final JobAnalysisTaskMapper taskMapper;
    private final BossService bossService;
    private final CompanyResearchService companyResearchService;
    private final AiDeepAnalysisService aiDeepAnalysisService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private com.zeqi.application.notification.service.NotificationRhythmService notificationRhythmService;

    @Autowired(required = false)
    private com.zeqi.worker.scheduler.PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private com.zeqi.application.service.ConfigService configService;

    @Autowired(required = false)
    private ApplicationEventPublisher eventPublisher;

    @Autowired
    @org.springframework.context.annotation.Lazy
    private AiAdvisorService advisor;

    private long resolveTrackId(Long requestedTrackId) {
        if (requestedTrackId != null && requestedTrackId > 0) return requestedTrackId;
        return jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
    }

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    private BossJobDataEntity loadPlatformJobById(String platform, Long id) {
        if (id == null) return null;
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.getScoringViewById(p, id);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.getBossJobById(id) : null;
    }

    private final AtomicInteger workerThreadSeq = new AtomicInteger(0);
    private final ExecutorService workerExecutor = Executors.newCachedThreadPool(r -> {
        Thread t = new Thread(r, "ai-deep-analysis-worker-" + workerThreadSeq.incrementAndGet());
        t.setDaemon(true);
        return t;
    });
    private final AtomicInteger activeWorkerLoops = new AtomicInteger(0);
    private volatile int configuredConcurrency = AiAdvisorService.DEFAULT_CONCURRENCY;
    private final Set<Long> cancelledTaskIds = ConcurrentHashMap.newKeySet();
    private final List<SseEmitter> sseEmitters = new CopyOnWriteArrayList<>();
    private final List<java.util.function.BiConsumer<String, String>> queueListeners = new CopyOnWriteArrayList<>();
    private final Object broadcastLock = new Object();
    private long queueSummaryVersion;
    private volatile boolean autoDispatchEnabled = true;

    public record EnqueueResult(
            List<AnalysisTaskDto> queuedTasks,
            int skippedDuplicateCount,
            int notFoundCount,
            String message
    ) {}

    public record AiQueueSummarySnapshot(long activeTotal, String runningLabel, long version) {}

    public record AiQueueSummaryChanged(AiQueueSummarySnapshot snapshot) {}

    @Autowired
    public JobAnalysisQueueService(
            JobAnalysisTaskMapper taskMapper,
            BossService bossService,
            CompanyResearchService companyResearchService,
            AiDeepAnalysisService aiDeepAnalysisService
    ) {
        this.taskMapper = taskMapper;
        this.bossService = bossService;
        this.companyResearchService = companyResearchService;
        this.aiDeepAnalysisService = aiDeepAnalysisService;
    }

    public void setAutoDispatchForTesting(boolean enabled) {
        this.autoDispatchEnabled = enabled;
    }

    public int getConcurrency() {
        return AiAdvisorService.clampConcurrency(configuredConcurrency);
    }

    public void setConcurrency(int concurrency) {
        this.configuredConcurrency = AiAdvisorService.clampConcurrency(concurrency);
        triggerWorker();
    }

    @PostConstruct
    public void onStartup() {
        if (configService != null) {
            this.configuredConcurrency = AiAdvisorService.parseConcurrency(
                    configService.getConfigValue(AiAdvisorService.CFG_CONCURRENCY));
        }
        int recovered = recoverInterruptedTasks();
        if (recovered > 0) {
            log.warn("启动恢复：已将 {} 条上次异常中断的 AI 深度分析任务标为 FAILED（可重试）", recovered);
        }
        if (autoDispatchEnabled && hasQueuedTasks()) {
            triggerWorker();
        }
    }

    @PreDestroy
    public void onShutdown() {
        workerExecutor.shutdownNow();
        closeAllEmitters();
        try {
            if (!workerExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                log.warn("AI 研判工作线程在关停等待期内尚未退出");
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 停机前主动结束 AI 分析任务 SSE 长连接，避免 Tomcat 优雅停机等待超时 */
    public void closeAllEmitters() {
        for (SseEmitter emitter : sseEmitters) {
            try { emitter.complete(); } catch (Exception ignore) {}
        }
        sseEmitters.clear();
    }

    /**
     * 启动时恢复意外中断任务（公开以便单元测试验证崩溃恢复逻辑）。
     */
    public int recoverInterruptedTasks() {
        if (taskMapper == null) return 0;
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    QueryWrapper<JobAnalysisTaskEntity> qw = new QueryWrapper<>();
                    qw.in("status", List.of(STATUS_COLLECTING, STATUS_ANALYZING));
                    List<JobAnalysisTaskEntity> stuck = taskMapper.selectList(qw);
                    LocalDateTime now = LocalDateTime.now();
                    for (JobAnalysisTaskEntity t : stuck) {
                        t.setStatus(STATUS_FAILED);
                        t.setErrorMessage("服务重启中断，请点击重试");
                        t.setFinishedAt(now);
                        taskMapper.updateById(t);
                    }
                    return stuck.size();
                }
        );
    }

    /**
     * 批量将岗位送入 AI 深度分析队列（自动去重活动任务）。
     */
    public EnqueueResult enqueueBossJobs(List<Long> jobIds, boolean forceRefreshCompany) {
        return enqueueJobs(ScoringModels.PLATFORM_BOSS, jobIds, forceRefreshCompany, null, Integer.MAX_VALUE, null);
    }

    public EnqueueResult enqueueJobs(String platform, List<Long> jobIds, boolean forceRefreshCompany) {
        return enqueueJobs(platform, jobIds, forceRefreshCompany, null, Integer.MAX_VALUE, null);
    }

    public EnqueueResult enqueueJobs(String platform, List<Long> jobIds, boolean forceRefreshCompany, Long trackId) {
        return enqueueJobs(platform, jobIds, forceRefreshCompany, null, Integer.MAX_VALUE, trackId);
    }

    public EnqueueResult enqueueAdvisorJobs(List<Long> jobIds, int dailyLimit, int batchLimit) {
        return enqueueJobs(ScoringModels.PLATFORM_BOSS, jobIds, false, dailyLimit, batchLimit, null);
    }

    public EnqueueResult enqueueAdvisorJobs(String platform, List<Long> jobIds, int dailyLimit, int batchLimit) {
        return enqueueJobs(platform, jobIds, false, dailyLimit, batchLimit, null);
    }

    public EnqueueResult enqueueAdvisorJobs(String platform, List<Long> jobIds, int dailyLimit, int batchLimit, Long trackId) {
        return enqueueJobs(platform, jobIds, false, dailyLimit, batchLimit, trackId);
    }

    private EnqueueResult enqueueJobs(String platform, List<Long> jobIds, boolean forceRefreshCompany, Integer dailyLimit, int batchLimit, Long requestedTrackId) {
        return enqueueJobs(platform, jobIds, forceRefreshCompany, dailyLimit, batchLimit, requestedTrackId, false);
    }

    EnqueueResult enqueueAdvisorJobs(String platform, List<Long> jobIds, int dailyLimit, int batchLimit, Long trackId, boolean automatic) {
        return enqueueJobs(platform, jobIds, false, dailyLimit, batchLimit, trackId, automatic);
    }

    private EnqueueResult enqueueJobs(String platform, List<Long> jobIds, boolean forceRefreshCompany, Integer dailyLimit,
                                      int batchLimit, Long requestedTrackId, boolean automatic) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        long effectiveTrackId = resolveTrackId(requestedTrackId);
        if (jobIds == null || jobIds.isEmpty()) {
            return new EnqueueResult(Collections.emptyList(), 0, 0, "请先选择至少一个岗位");
        }
        if (!aiDeepAnalysisService.isAiConfigured() && autoDispatchEnabled) {
            throw new IllegalStateException("AI 模型尚未配置，请先在「环境配置」填写 API Base URL、API Key 与模型名称");
        }

        List<Long> uniqueIds = new ArrayList<>(new LinkedHashSet<>(jobIds));
        EnqueueResult result = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    var track = jobTrackService != null ? jobTrackService.requireTrackEntity(effectiveTrackId) : null;
                    long defaultTrackId = track != null ? resolveTrackId(null) : effectiveTrackId;
                    List<String> keywords = track != null ? JobTrackService.resolveTrackKeywords(
                            track, jobTrackService.getProfileForTrack(effectiveTrackId)) : List.of();
                    LocalDateTime now = LocalDateTime.now();
                    int quota = dailyLimit == null
                            ? AiAdvisorService.UNLIMITED_DAILY_LIMIT : AiAdvisorService.normalizeDailyLimit(dailyLimit);
                    int limit = quota == AiAdvisorService.UNLIMITED_DAILY_LIMIT
                            ? batchLimit : Math.min(batchLimit, quota - advisorQuotaUsed(now));
                    if (limit <= 0) {
                        return new EnqueueResult(List.of(), 0, 0, "今日 AI 研判额度已用完或已被活动任务占用");
                    }
                    List<AnalysisTaskDto> created = new ArrayList<>();
                    int skippedDup = 0;
                    int notFound = 0;
                    QueryWrapper<JobAnalysisTaskEntity> activeQw = new QueryWrapper<>();
                    activeQw.eq("platform", normPlatform).eq("track_id", effectiveTrackId).in("status", ACTIVE_STATUSES);
                    Set<String> activeJobKeys = new HashSet<>();
                    for (JobAnalysisTaskEntity existing : taskMapper.selectList(activeQw)) {
                        if (existing != null && existing.getJobKey() != null) {
                            activeJobKeys.add(existing.getJobKey());
                        }
                    }

                    for (Long id : uniqueIds) {
                        if (created.size() >= limit) break;
                        BossJobDataEntity job = loadPlatformJobById(normPlatform, id);
                        if (job == null || (track != null
                                && !JobTrackService.jobBelongsToTrack(job, effectiveTrackId, defaultTrackId, keywords))) {
                            notFound++;
                            continue;
                        }
                        String jobKey = BossService.buildBossJobKey(job);
                        if (jobKey.isBlank()) {
                            notFound++;
                            continue;
                        }
                        if (!activeJobKeys.add(jobKey)) {
                            skippedDup++;
                            continue;
                        }

                        JobAnalysisTaskEntity entity = new JobAnalysisTaskEntity();
                        entity.setPlatform(normPlatform);
                        entity.setSourceRowId(job.getId());
                        entity.setJobKey(jobKey);
                        entity.setTrackId(effectiveTrackId);
                        entity.setCompanyName(job.getCompanyName());
                        entity.setJobName(job.getJobName());
                        entity.setStatus(STATUS_QUEUED);
                        entity.setTaskSource(automatic ? "AUTO" : "MANUAL");
                        entity.setPriority(0);
                        entity.setForceRefreshCompany(forceRefreshCompany ? 1 : 0);
                        entity.setErrorMessage(null);
                        entity.setRetryCount(0);
                        entity.setCreatedAt(now);
                        taskMapper.insert(entity);
                        created.add(toDto(entity));
                    }
                    String message;
                    if (!created.isEmpty()) {
                        message = "已将 " + created.size() + " 个岗位加入 AI 深度分析队列";
                    } else if (skippedDup > 0) {
                        message = "所选 " + skippedDup + " 个岗位已在 AI 分析队列中";
                    } else {
                        message = "未找到可加入队列的有效岗位";
                    }
                    return new EnqueueResult(created, skippedDup, notFound, message);
                }
        );

        if (result.queuedTasks().size() == 1) {
            broadcastTaskUpdate(result.queuedTasks().getFirst(), null, null);
        } else if (result.queuedTasks().size() > 1) {
            synchronized (broadcastLock) {
                if (!sseEmitters.isEmpty() || !queueListeners.isEmpty()) {
                    try {
                        Map<String, Object> snapshot = queueSnapshot();
                        snapshot.put("batchEnqueued", true);
                        broadcastRawEvent("snapshot", MAPPER.writeValueAsString(snapshot));
                    } catch (Exception e) {
                        log.debug("推送批量队列快照失败: {}", e.getMessage());
                    }
                }
                publishQueueSummaryChanged();
            }
        }
        if (!result.queuedTasks().isEmpty() && autoDispatchEnabled) {
            triggerWorker();
        }

        return result;
    }

    public int advisorQuotaUsed(LocalDateTime now) {
        String today = now.toLocalDate().toString();
        String tomorrow = now.toLocalDate().plusDays(1).toString();
        return Math.toIntExact(taskMapper.selectCount(new QueryWrapper<JobAnalysisTaskEntity>()
                .and(q -> q.in("status", ACTIVE_STATUSES)
                        .or(used -> used.ge("last_attempt_at", today).lt("last_attempt_at", tomorrow))
                        .or(done -> done.eq("status", STATUS_DONE).ge("finished_at", today).lt("finished_at", tomorrow)))));
    }

    /**
     * 重试已失败或已取消的任务。
     */
    public AnalysisTaskDto retryTask(Long taskId) {
        return retryTask(taskId, false);
    }

    private AnalysisTaskDto retryTask(Long taskId, boolean failedOnly) {
        if (taskId == null) return null;
        AnalysisTaskDto updated = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    JobAnalysisTaskEntity entity = taskMapper.selectById(taskId);
                    if (entity == null) return null;
                    if (failedOnly && !STATUS_FAILED.equals(entity.getStatus())) return null;
                    if (!STATUS_FAILED.equals(entity.getStatus()) && !STATUS_CANCELLED.equals(entity.getStatus())) {
                        return toDto(entity);
                    }
                    long taskTrackId = resolveTrackId(entity.getTrackId());
                    if (failedOnly) {
                        if (!aiDeepAnalysisService.isAiConfigured()) throw new IllegalStateException("未配置模型");
                        var job = loadPlatformJobById(entity.getPlatform(), entity.getSourceRowId());
                        if (job == null || !Objects.equals(BossService.buildBossJobKey(job), entity.getJobKey())
                                || BossService.isPlatformClosed(job) || BossService.isUserIgnored(job)) {
                            throw new IllegalStateException("岗位已变化");
                        }
                        if (jobTrackService != null) {
                            var track = jobTrackService.getTrackEntityById(taskTrackId);
                            if (track == null || !jobTrackService.hasExecutableTrack(entity.getPlatform(), taskTrackId)
                                    || !JobTrackService.jobBelongsToTrack(job, taskTrackId, resolveTrackId(null),
                                    JobTrackService.resolveTrackKeywords(track, jobTrackService.getProfileForTrack(taskTrackId)))) {
                                throw new IllegalStateException("求职方向已变化");
                            }
                        }
                        int limit = AiAdvisorService.parseDailyLimit(configService == null ? null
                                : configService.getConfigValue(AiAdvisorService.CFG_DAILY_LIMIT));
                        var now = LocalDateTime.now();
                        if (limit > 0 && (entity.getLastAttemptAt() == null
                                || !entity.getLastAttemptAt().toLocalDate().equals(now.toLocalDate()))
                                && advisorQuotaUsed(now) >= limit) throw new IllegalStateException("今日额度已用完");
                    }
                    if (jobTrackService != null) jobTrackService.requireTrackEntity(taskTrackId);
                    boolean duplicate = taskMapper.selectCount(new QueryWrapper<JobAnalysisTaskEntity>()
                            .eq("platform", entity.getPlatform()).eq("job_key", entity.getJobKey())
                            .eq("track_id", taskTrackId)
                            .in("status", ACTIVE_STATUSES)) > 0;
                    if (duplicate) {
                        throw new IllegalStateException("该岗位已有活动分析任务，无需重试");
                    }
                    entity.setTaskSource("MANUAL");
                    entity.setStatus(STATUS_QUEUED);
                    entity.setErrorMessage(null);
                    entity.setStartedAt(null);
                    entity.setFinishedAt(null);
                    entity.setRetryCount((entity.getRetryCount() != null ? entity.getRetryCount() : 0) + 1);
                    taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>().eq("id", taskId)
                            .set("task_source", "MANUAL").set("status", STATUS_QUEUED).set("retry_count", entity.getRetryCount())
                            .set("error_message", null).set("started_at", null).set("finished_at", null));
                    cancelledTaskIds.remove(taskId);
                    return toDto(entity);
                }
        );
        if (updated != null && STATUS_QUEUED.equals(updated.getStatus())) {
            broadcastTaskUpdate(updated, null, null);
            if (autoDispatchEnabled) triggerWorker();
        }
        return updated;
    }

    /**
     * 取消排队中或运行中的任务。
     */
    public AnalysisTaskDto cancelTask(Long taskId) {
        return cancelTask(taskId, false);
    }

    public record BatchDecision(int changed, Map<String, Integer> skipped) {}

    public BatchDecision changeSelected(List<Long> ids, String action) {
        if (ids == null || ids.isEmpty() || ids.size() > 100 || ids.stream().anyMatch(id -> id == null || id <= 0)
                || !("CANCEL".equals(action) || "RETRY".equals(action))) {
            throw new IllegalArgumentException("请选择 1～100 项等待中或失败的研判任务");
        }
        int changed = 0;
        Map<String, Integer> skipped = new LinkedHashMap<>();
        for (var id : new LinkedHashSet<>(ids)) {
            try {
                var updated = "CANCEL".equals(action) ? cancelTask(id, true) : retryTask(id, true);
                if (updated == null) skipped.merge("状态已变化", 1, Integer::sum);
                else changed++;
            } catch (IllegalArgumentException | IllegalStateException e) {
                String reason = switch (Objects.toString(e.getMessage(), "")) {
                    case "今日额度已用完", "求职方向已变化", "岗位已变化", "未配置模型" -> e.getMessage();
                    case "该岗位已有活动分析任务，无需重试" -> "已有活动任务";
                    default -> "当前无法处理";
                };
                skipped.merge(reason, 1, Integer::sum);
            }
        }
        return new BatchDecision(changed, skipped);
    }

    private AnalysisTaskDto cancelTask(Long taskId, boolean queuedOnly) {
        if (taskId == null) return null;
        AnalysisTaskDto updated = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    JobAnalysisTaskEntity entity = taskMapper.selectById(taskId);
                    if (entity == null) return null;
                    if (queuedOnly && !STATUS_QUEUED.equals(entity.getStatus())) return null;
                    if (STATUS_QUEUED.equals(entity.getStatus())) {
                        entity.setStatus(STATUS_CANCELLED);
                        entity.setErrorMessage("用户已取消");
                        entity.setFinishedAt(LocalDateTime.now());
                        taskMapper.updateById(entity);
                    } else if (ACTIVE_STATUSES.contains(entity.getStatus())) {
                        cancelledTaskIds.add(taskId);
                    }
                    return toDto(entity);
                }
        );
        if (updated != null) {
            broadcastTaskUpdate(updated, null, null);
        }
        return updated;
    }

    public List<AnalysisTaskDto> listRecentTasks(int limit) {
        if (taskMapper == null) return Collections.emptyList();
        int cap = Math.max(1, Math.min(MAX_LIST_LIMIT, limit > 0 ? limit : DEFAULT_LIST_LIMIT));
        QueryWrapper<JobAnalysisTaskEntity> qw = new QueryWrapper<>();
        qw.orderByDesc("id").last("LIMIT " + cap);
        return taskMapper.selectList(qw).stream().map(JobAnalysisQueueService::toDto).toList();
    }

    public List<AnalysisTaskDto> listActiveTasks() {
        if (taskMapper == null) return Collections.emptyList();
        return taskMapper.selectList(new QueryWrapper<JobAnalysisTaskEntity>()
                        .in("status", ACTIVE_STATUSES).orderByDesc("id"))
                .stream().map(JobAnalysisQueueService::toDto).toList();
    }

    public AiQueueSummarySnapshot getActiveSummarySnapshot() {
        synchronized (broadcastLock) {
            long activeTotal = taskMapper != null
                    ? taskMapper.selectCount(new QueryWrapper<JobAnalysisTaskEntity>().in("status", ACTIVE_STATUSES))
                    : 0;
            if (activeTotal == 0) {
                return new AiQueueSummarySnapshot(0, "", ++queueSummaryVersion);
            }
            JobAnalysisTaskEntity current = taskMapper.selectOne(
                    new QueryWrapper<JobAnalysisTaskEntity>()
                            .select("id", "company_name", "job_name")
                            .in("status", STATUS_ANALYZING, STATUS_COLLECTING)
                            .orderByDesc("id").last("LIMIT 1"));
            if (current == null) {
                current = taskMapper.selectOne(
                        new QueryWrapper<JobAnalysisTaskEntity>()
                                .select("id", "company_name", "job_name")
                                .eq("status", STATUS_QUEUED)
                                .orderByDesc("id").last("LIMIT 1"));
            }
            String company = current != null && current.getCompanyName() != null ? current.getCompanyName().trim() : "";
            String jobName = current != null && current.getJobName() != null ? current.getJobName().trim() : "";
            String label = !company.isEmpty() && !jobName.isEmpty()
                    ? company + "·" + jobName
                    : (!company.isEmpty() ? company : jobName);
            return new AiQueueSummarySnapshot(activeTotal, label, ++queueSummaryVersion);
        }
    }

    // 调用方持有 broadcastLock，避免旧摘要晚于新摘要送达。
    private void publishQueueSummaryChanged() {
        if (eventPublisher == null) return;
        try {
            eventPublisher.publishEvent(new AiQueueSummaryChanged(getActiveSummarySnapshot()));
        } catch (Exception e) {
            log.debug("发布 AI 队列摘要事件失败: {}", e.getMessage());
        }
    }

    public QueueSummaryDto getQueueSummary() {
        if (taskMapper == null) {
            return QueueSummaryDto.builder().build();
        }
        int queued = 0, running = 0, done = 0, failed = 0, cancelled = 0;
        for (JobAnalysisTaskEntity row : taskMapper.selectList(null)) {
            if (row == null || row.getStatus() == null) continue;
            switch (row.getStatus()) {
                case STATUS_QUEUED -> queued++;
                case STATUS_COLLECTING, STATUS_ANALYZING -> running++;
                case STATUS_DONE -> done++;
                case STATUS_FAILED -> failed++;
                case STATUS_CANCELLED -> cancelled++;
                default -> {}
            }
        }
        return QueueSummaryDto.builder()
                .queued(queued)
                .running(running)
                .done(done)
                .failed(failed)
                .cancelled(cancelled)
                .activeTotal(queued + running)
                .build();
    }

    public AnalysisTaskDto findActiveTaskForJob(Long sourceRowId, String jobKey) {
        return findActiveTaskForJob(ScoringModels.PLATFORM_BOSS, sourceRowId, jobKey, null);
    }

    public AnalysisTaskDto findActiveTaskForJob(String platform, Long sourceRowId, String jobKey) {
        return findActiveTaskForJob(platform, sourceRowId, jobKey, null);
    }

    public AnalysisTaskDto findActiveTaskForJob(String platform, Long sourceRowId, String jobKey, Long trackId) {
        if (taskMapper == null) return null;
        QueryWrapper<JobAnalysisTaskEntity> qw = new QueryWrapper<>();
        qw.eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("track_id", resolveTrackId(trackId)).in("status", ACTIVE_STATUSES);
        if (jobKey != null && !jobKey.isBlank()) {
            qw.eq("job_key", jobKey);
        } else if (sourceRowId != null) {
            qw.eq("source_row_id", sourceRowId);
        } else {
            return null;
        }
        qw.orderByDesc("id").last("LIMIT 1");
        JobAnalysisTaskEntity entity = taskMapper.selectOne(qw);
        return entity != null ? toDto(entity) : null;
    }

    /**
     * 订阅 AI 深度分析队列 SSE 实时流。
     */
    public SseEmitter subscribe() {
        SseEmitter emitter = new SseEmitter(0L);
        emitter.onCompletion(() -> sseEmitters.remove(emitter));
        emitter.onTimeout(() -> sseEmitters.remove(emitter));
        emitter.onError(e -> sseEmitters.remove(emitter));
        synchronized (broadcastLock) {
            try {
                emitter.send(SseEmitter.event().name("snapshot").data(MAPPER.writeValueAsString(queueSnapshot())));
                sseEmitters.add(emitter);
            } catch (Exception e) {
                emitter.completeWithError(e);
            }
        }
        return emitter;
    }

    /** 先交付快照再接收增量。监听器仅入队，禁止在广播锁中等待客户端。 */
    public Runnable subscribeQueue(java.util.function.BiConsumer<String, String> listener) {
        synchronized (broadcastLock) {
            try {
                listener.accept("ai-snapshot", MAPPER.writeValueAsString(queueSnapshot()));
            } catch (IOException e) {
                throw new IllegalStateException("无法生成研判进度", e);
            }
            queueListeners.add(listener);
        }
        return () -> queueListeners.remove(listener);
    }

    private Map<String, Object> queueSnapshot() {
        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("summary", getQueueSummary());
        snapshot.put("tasks", taskMapper == null ? List.of() : taskMapper.selectList(
                new QueryWrapper<JobAnalysisTaskEntity>()
                        .in("status", ACTIVE_STATUSES)
                        .or().inSql("id", "SELECT id FROM job_analysis_task ORDER BY id DESC LIMIT " + DEFAULT_LIST_LIMIT)
                        .orderByDesc("id")
        ).stream().map(JobAnalysisQueueService::toDto).toList());
        return snapshot;
    }

    @Scheduled(fixedDelay = 25_000)
    public void sendHeartbeat() {
        if (sseEmitters.isEmpty()) return;
        broadcastRawEvent("ping", "{\"ts\":" + System.currentTimeMillis() + "}");
    }

    private void triggerWorker() {
        if (!autoDispatchEnabled || workerExecutor.isShutdown()) return;
        if (monitorCoordinator != null && monitorCoordinator.isMaintenanceFrozen()) return;
        long queued = countQueuedTasks();
        while (queued > 0) {
            int current = activeWorkerLoops.get();
            if (current >= getConcurrency()) return;
            if (activeWorkerLoops.compareAndSet(current, current + 1)) {
                try {
                    workerExecutor.submit(this::drainQueueLoop);
                    queued--;
                } catch (RejectedExecutionException e) {
                    activeWorkerLoops.decrementAndGet();
                    return;
                }
            }
        }
    }

    public void resumeDispatchAfterMaintenance() {
        if (autoDispatchEnabled && hasQueuedTasks()) triggerWorker();
    }

    private void drainQueueLoop() {
        try {
            while (!workerExecutor.isShutdown()
                    && activeWorkerLoops.get() <= getConcurrency()
                    && processNextQueuedTaskOnce()) {
                // 继续消费下一条排队任务
            }
        } catch (Throwable t) {
            log.error("AI 分析队列消费循环异常", t);
        } finally {
            activeWorkerLoops.decrementAndGet();
            triggerWorker();
        }
    }

    /**
     * 取出并执行 1 条 QUEUED 任务（公开供单元测试确定性驱动队列）。
     *
     * @return 是否实际处理了一条任务
     */
    public boolean processNextQueuedTaskOnce() {
        var coordinator = monitorCoordinator;
        if (coordinator != null && !coordinator.tryAcquireAnalysisSlot()) return false;
        try {
            return processClaimedTaskOnce();
        } finally {
            if (coordinator != null) coordinator.releaseAnalysisSlot();
        }
    }

    private boolean processClaimedTaskOnce() {
        JobAnalysisTaskEntity task = claimNextQueuedTask();
        if (task == null) {
            return false;
        }
        Long taskId = task.getId();
        try {
            if (cancelledTaskIds.contains(taskId)) {
                markTaskTerminal(task, STATUS_CANCELLED, "用户已取消");
                return true;
            }

            broadcastTaskUpdate(toDto(task), null, null);

            long trackId = resolveTrackId(task.getTrackId());
            if (jobTrackService != null && jobTrackService.getTrackEntityById(trackId) == null) {
                markTaskTerminal(task, STATUS_CANCELLED, "求职岗位已删除");
                return true;
            }
            String taskPlatform = ScoringModels.normalizePlatform(task.getPlatform());
            BossJobDataEntity job = loadPlatformJobById(taskPlatform, task.getSourceRowId());
            if (job == null) {
                markTaskTerminal(task, STATUS_FAILED, "未在" + ScoringModels.platformLabel(taskPlatform) + "数据表中找到对应岗位（ID=" + task.getSourceRowId() + "）");
                return true;
            }

            if (!Objects.equals(task.getJobKey(), BossService.buildBossJobKey(job))) {
                markTaskTerminal(task, STATUS_CANCELLED, "岗位已变化，请重新确认");
                return true;
            }
            if (!authorized(task, trackId)) {
                markTaskTerminal(task, STATUS_CANCELLED, "自动研判已关闭或岗位不再符合条件");
                return true;
            }
            if (!reserveAttempt(task)) {
                markTaskTerminal(task, STATUS_CANCELLED, "今日研判额度已用完，未发起分析");
                return true;
            }
            boolean forceRefresh = Integer.valueOf(1).equals(task.getForceRefreshCompany());
            CompanyResearchService.PlatformCardHint cardHint = new CompanyResearchService.PlatformCardHint(
                    taskPlatform, job.getPlatformCompanyNumber(), task.getJobKey(), job.getJobUrl());
            CompanyResearchService.CompanyResearchContext research = forceRefresh
                    ? companyResearchService.getOrResearchCompany(
                            job.getCompanyName(), job.getIndustry(), job.getLocation(), true, task.getCreatedAt(), cardHint)
                    : companyResearchService.getOrResearchCompany(
                            job.getCompanyName(), job.getIndustry(), job.getLocation(), false, cardHint);

            if (cancelledTaskIds.contains(taskId)) {
                markTaskTerminal(task, STATUS_CANCELLED, "用户已取消");
                return true;
            }

            AnalysisTaskDto analyzingDto = updateTaskStatus(taskId, STATUS_ANALYZING, null);
            if (analyzingDto == null) return true;
            broadcastTaskUpdate(analyzingDto, null, null);

            if (!authorized(task, trackId)) {
                markTaskTerminal(task, STATUS_CANCELLED, "自动研判授权已变化");
                return true;
            }
            JobEvaluationEntity eval = aiDeepAnalysisService.analyzeJob(taskPlatform, job, research, () -> {
                if (cancelledTaskIds.contains(taskId)) {
                    throw new CancellationException("用户已取消");
                }
                writeTaskTerminal(task, STATUS_DONE, null);
            }, trackId);
            broadcastTaskUpdate(toDto(task), eval.getTotalScore(), eval.getGrade());
            if (notificationRhythmService != null) {
                notificationRhythmService.onAiDeepEvaluationCompletedAsync(taskPlatform, job, eval, trackId);
            }
            return true;
        } catch (CancellationException e) {
            markTaskTerminal(task, STATUS_CANCELLED, "用户已取消");
            return true;
        } catch (Exception e) {
            String safeReason = classifyFailureMessage(e);
            log.warn("AI 深度分析任务失败，任务编号 {}，错误类型 {}，脱敏原因：{}", taskId, e.getClass().getSimpleName(), safeReason);
            markTaskTerminal(task, STATUS_FAILED, safeReason);
            return true;
        } finally {
            cancelledTaskIds.remove(taskId);
        }
    }

    /** 领取后才消耗当天名额。与策略保存共用短事务，降额或跨天后按当前值重新核准。 */
    private boolean reserveAttempt(JobAnalysisTaskEntity task) {
        return ScoringWriteLock.executeInWriteTransaction(transactionManager,
                () -> taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>().setSql("id = id").apply("1 = 0")),
                () -> {
                    var now = LocalDateTime.now();
                    var day = now.toLocalDate();
                    if ("AUTO".equals(task.getTaskSource())) {
                        int limit = AiAdvisorService.parseDailyLimit(configService == null ? null
                                : configService.getConfigValue(AiAdvisorService.CFG_DAILY_LIMIT));
                        if (limit > 0) {
                            String today = day.toString();
                            String tomorrow = day.plusDays(1).toString();
                            long attempted = taskMapper.selectCount(new QueryWrapper<JobAnalysisTaskEntity>()
                                    .ne("id", task.getId())
                                    .and(q -> q.ge("last_attempt_at", today).lt("last_attempt_at", tomorrow)
                                            .or(done -> done.eq("status", STATUS_DONE)
                                                    .ge("finished_at", today).lt("finished_at", tomorrow))));
                            if (attempted >= limit) return false;
                        }
                    }
                    if (cancelledTaskIds.contains(task.getId())) throw new CancellationException("用户已取消");
                    if (taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>().eq("id", task.getId())
                            .eq("status", STATUS_COLLECTING).set("last_attempt_at", now)) != 1) {
                        throw new CancellationException("任务已变化");
                    }
                    task.setLastAttemptAt(now);
                    return true;
                });
    }

    private boolean authorized(JobAnalysisTaskEntity task, long trackId) {
        return !"AUTO".equals(task.getTaskSource()) || (advisor != null
                && advisor.stillAuthorized(task.getPlatform(), trackId, task.getSourceRowId(), task.getJobKey()));
    }

    private JobAnalysisTaskEntity claimNextQueuedTask() {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    QueryWrapper<JobAnalysisTaskEntity> qw = new QueryWrapper<>();
                    qw.eq("status", STATUS_QUEUED)
                            .orderByDesc("priority")
                            .orderByAsc("created_at")
                            .orderByAsc("id")
                            .last("LIMIT 1");
                    JobAnalysisTaskEntity next = taskMapper.selectOne(qw);
                    if (next == null) return null;
                    next.setStatus(STATUS_COLLECTING);
                    next.setStartedAt(LocalDateTime.now());
                    next.setErrorMessage(null);
                    taskMapper.updateById(next);
                    return next;
                }
        );
    }

    private AnalysisTaskDto updateTaskStatus(Long taskId, String status, String errorMessage) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    JobAnalysisTaskEntity entity = taskMapper.selectById(taskId);
                    if (entity == null || !ACTIVE_STATUSES.contains(entity.getStatus())) return null;
                    entity.setStatus(status);
                    if (errorMessage != null) entity.setErrorMessage(errorMessage);
                    taskMapper.updateById(entity);
                    return toDto(entity);
                }
        );
    }

    private void markTaskTerminal(JobAnalysisTaskEntity task, String status, String errorMessage) {
        AnalysisTaskDto dto = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    var saved = taskMapper.selectById(task.getId());
                    if (saved == null) return null;
                    if (STATUS_CANCELLED.equals(saved.getStatus())) return toDto(saved);
                    boolean cancelled = cancelledTaskIds.contains(task.getId());
                    writeTaskTerminal(task, cancelled ? STATUS_CANCELLED : status, cancelled ? "用户已取消" : errorMessage);
                    return toDto(task);
                }
        );
        broadcastTaskUpdate(dto, null, null);
    }

    private void writeTaskTerminal(JobAnalysisTaskEntity task, String status, String errorMessage) {
        LocalDateTime finishedAt = LocalDateTime.now();
        taskMapper.update(null, new UpdateWrapper<JobAnalysisTaskEntity>().eq("id", task.getId())
                .set("status", status).set("error_message", errorMessage).set("finished_at", finishedAt));
        task.setStatus(status);
        task.setErrorMessage(errorMessage);
        task.setFinishedAt(finishedAt);
    }

    private long countQueuedTasks() {
        if (taskMapper == null) return 0L;
        Long cnt = taskMapper.selectCount(new QueryWrapper<JobAnalysisTaskEntity>().eq("status", STATUS_QUEUED));
        return cnt != null ? cnt : 0L;
    }

    private boolean hasQueuedTasks() {
        return countQueuedTasks() > 0L;
    }

    private void broadcastTaskUpdate(AnalysisTaskDto task, Double totalScore, String grade) {
        if (task == null) return;
        synchronized (broadcastLock) {
            if (!sseEmitters.isEmpty() || !queueListeners.isEmpty()) {
                try {
                    Map<String, Object> payload = new LinkedHashMap<>();
                    payload.put("task", task);
                    payload.put("summary", getQueueSummary());
                    if (totalScore != null) payload.put("totalScore", totalScore);
                    if (grade != null) payload.put("grade", grade);
                    broadcastRawEvent("task-update", MAPPER.writeValueAsString(payload));
                } catch (Exception e) {
                    log.debug("序列化 AI 队列 SSE 事件失败: {}", e.getMessage());
                }
            }
            // 明细消费者先收到终态，再通知总览当前队列人数。
            publishQueueSummaryChanged();
        }
    }

    private void broadcastRawEvent(String eventName, String jsonData) {
        if (!"ping".equals(eventName)) {
            String name = "snapshot".equals(eventName) ? "ai-snapshot" : eventName;
            queueListeners.forEach(listener -> listener.accept(name, jsonData));
        }
        List<SseEmitter> dead = new ArrayList<>();
        for (SseEmitter emitter : sseEmitters) {
            try {
                synchronized (emitter) {
                    emitter.send(SseEmitter.event().name(eventName).data(jsonData));
                }
            } catch (Exception e) {
                if (e instanceof AsyncRequestNotUsableException
                        || e instanceof ClientAbortException
                        || (e.getCause() instanceof ClientAbortException)
                        || (e instanceof IOException && String.valueOf(e.getMessage()).contains("中止"))) {
                    try { emitter.complete(); } catch (Exception ignore) {}
                }
                dead.add(emitter);
            }
        }
        sseEmitters.removeAll(dead);
    }

    public static AnalysisTaskDto toDto(JobAnalysisTaskEntity e) {
        if (e == null) return null;
        return AnalysisTaskDto.builder()
                .id(e.getId())
                .platform(e.getPlatform())
                .sourceRowId(e.getSourceRowId())
                .jobKey(e.getJobKey())
                .trackId(e.getTrackId())
                .companyName(e.getCompanyName())
                .jobName(e.getJobName())
                .status(e.getStatus())
                .priority(e.getPriority())
                .taskSource(e.getTaskSource())
                .forceRefreshCompany(Integer.valueOf(1).equals(e.getForceRefreshCompany()))
                .errorMessage(STATUS_FAILED.equals(e.getStatus()) && e.getErrorMessage() != null
                        ? sanitizeFailureMessage(e.getErrorMessage()) : e.getErrorMessage())
                .retryCount(e.getRetryCount() != null ? e.getRetryCount() : 0)
                .createdAt(e.getCreatedAt())
                .startedAt(e.getStartedAt())
                .finishedAt(e.getFinishedAt())
                .build();
    }

    static String classifyFailureMessage(Throwable throwable) {
        if (throwable == null) {
            return DEFAULT_FAILURE_MESSAGE;
        }
        StringBuilder combined = new StringBuilder();
        boolean isTimeout = false;
        boolean isNetwork = false;
        boolean isJsonError = false;
        Throwable cursor = throwable;
        int depth = 0;
        while (cursor != null && depth++ < 8) {
            if (cursor instanceof java.net.SocketTimeoutException || cursor instanceof java.net.http.HttpTimeoutException) {
                isTimeout = true;
            }
            if (cursor instanceof java.net.UnknownHostException
                    || cursor instanceof java.net.ConnectException
                    || cursor instanceof java.net.NoRouteToHostException
                    || cursor instanceof javax.net.ssl.SSLHandshakeException) {
                isNetwork = true;
            }
            if (cursor instanceof com.fasterxml.jackson.core.JsonProcessingException
                    || cursor instanceof org.json.JSONException) {
                isJsonError = true;
            }
            combined.append(' ').append(cursor.getClass().getSimpleName());
            if (cursor.getMessage() != null) {
                combined.append(' ').append(cursor.getMessage());
            }
            cursor = cursor.getCause();
        }
        String lower = combined.toString().toLowerCase(Locale.ROOT);
        if ((lower.contains("尚未配置") || lower.contains("未配置"))
                && (lower.contains("模型") || lower.contains("api_key") || lower.contains("base_url"))) {
            return "尚未配置 AI 模型，请先前往「设置 → AI 与背调」填写接口信息";
        }
        if (HTTP_AUTH_PATTERN.matcher(lower).find()
                || lower.contains("invalid api key")
                || lower.contains("incorrect api key")
                || lower.contains("invalid_api_key")
                || lower.contains("authentication_error")
                || lower.contains("unauthorized")) {
            return "AI 接口密钥无效或无权限，请检查 API Key";
        }
        if (HTTP_NOT_FOUND_PATTERN.matcher(lower).find()
                || lower.contains("model_not_found")
                || lower.contains("model not found")
                || lower.contains("does not exist")) {
            return "模型名称或接口地址不可用，请检查 AI 配置";
        }
        if (HTTP_RATE_LIMIT_PATTERN.matcher(lower).find()
                || lower.contains("rate_limit")
                || lower.contains("rate limit")
                || lower.contains("too many requests")
                || lower.contains("insufficient_quota")
                || lower.contains("insufficient balance")
                || lower.contains("余额不足")
                || lower.contains("额度不足")
                || lower.contains("限流")) {
            return "AI 接口限流或余额不足，请稍后重试或检查账户额度";
        }
        if (HTTP_SERVER_ERROR_PATTERN.matcher(lower).find()
                || lower.contains("bad gateway")
                || lower.contains("service unavailable")
                || lower.contains("overloaded")
                || lower.contains("internal server error")) {
            return "模型服务商暂时异常或繁忙，请稍后重试";
        }
        if (isTimeout || lower.contains("timed out") || lower.contains("timeout") || lower.contains("超时")) {
            return "AI 模型响应超时，请检查网络或代理后重试";
        }
        if (isNetwork
                || lower.contains("connection refused")
                || lower.contains("connection reset")
                || lower.contains("err_proxy")
                || lower.contains("pkix path")) {
            return "无法连接 AI 模型接口，请检查网络或代理设置";
        }
        if (isJsonError || lower.contains("json") || lower.contains("格式异常") || lower.contains("未能解析")) {
            return "模型返回格式异常，请稍后重试或切换更稳定的模型";
        }
        if (lower.contains("sqlite_busy") || lower.contains("database is locked") || lower.contains("sqlite_locked")) {
            return "本地数据库正忙，请稍候片刻后重试";
        }
        String translated = UserFriendlyErrorTranslator.translate(throwable, "AI 研判未完成");
        return sanitizeFailureMessage(translated);
    }

    static String sanitizeFailureMessage(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_FAILURE_MESSAGE;
        }
        String trimmed = raw.trim();
        if (!UserFriendlyErrorTranslator.isSafeUserMessage(trimmed)
                || SENSITIVE_ERROR_PATTERN.matcher(trimmed).find()) {
            return DEFAULT_FAILURE_MESSAGE;
        }
        return trimmed;
    }

}
