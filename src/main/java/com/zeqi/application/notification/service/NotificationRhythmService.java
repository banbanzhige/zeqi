package com.zeqi.application.notification.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.gxrc.GxrcJobKey;
import com.zeqi.application.notification.channel.EmailSmtpChannelSender;
import com.zeqi.application.notification.dto.NotificationModels;
import com.zeqi.application.notification.dto.NotificationModels.*;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.JobChangeItemDto;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.PlatformCommSnapshotEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.PlatformCommSnapshotMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.ZhilianJobKey;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.scoring.platform.PlatformMonitorPluginRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.time.Duration;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Predicate;
import java.util.stream.Stream;

/**
 * M2-B 双节奏推送与心态守护引擎：
 * 1. 高分即时推送（覆盖 Boss / 智联 / 猎聘 / 51job 全部 4 平台 + 可选 AI 深度研判升档补推，强制去重、防轰炸、排除红线、遵守免打扰）；
 * 2. 平台异常告警（4 平台登录态过期 / 触发滑块验证统一推送，带持久化冷却防刷屏）；
 * 3. 每日定时简报（1~2 个时间点跨 4 平台汇总：今日新增优质岗 Top N + 涨薪/放宽门槛异动 + 平台健康巡检，支持无内容静默跳过与在岗隐身脱敏）。
 */
@Slf4j
@Service
public class NotificationRhythmService {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    public static final int SOE_DEADLINE_BATCH_SIZE = 8;
    private static final DateTimeFormatter FULL_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Set<String> DIGEST_HIGH_VALUE_CHANGES = Set.of(
            JobChangeLogService.TYPE_SALARY_UP,
            JobChangeLogService.TYPE_REQ_RELAXED,
            JobChangeLogService.TYPE_REOPENED
    );
    private static final List<String> INSTANT_EVENT_TYPES = List.of(
            NotificationModels.EVENT_HIGH_SCORE_JOB, NotificationModels.EVENT_AI_UPGRADE_JOB
    );
    private static final Set<String> TRACKED_COMM_CLAIM_STATUSES = Set.of(
            PlatformCommSyncService.CLAIM_AUTO_LINKED, PlatformCommSyncService.CLAIM_CLAIMED
    );
    private static final Set<String> HR_SILENT_COMM_STATUSES = Set.of(
            PlatformCommSyncService.COMM_APPLIED, PlatformCommSyncService.COMM_VIEWED, PlatformCommSyncService.COMM_REPLIED
    );
    private static final Set<String> STALE_TRACKER_STAGES = Set.of(
            "APPLIED", "REPLIED", "INTERVIEW_SCHEDULED", "INTERVIEWING"
    );
    private static final int MAX_DIGEST_FOLLOWUP_ITEMS = 6;
    private static final int INSTANT_BATCH_SIZE = 10;

    private final NotificationDispatchService dispatchService;
    private final PlatformJobAdapterRegistry adapterRegistry;
    private final JobEvaluationMapper evaluationMapper;
    private final JobChangeLogService jobChangeLogService;
    private final JobTrackService jobTrackService;
    private final AtomicBoolean digestInFlight = new AtomicBoolean();
    private final Set<String> alertsInFlight = ConcurrentHashMap.newKeySet();

    @Autowired(required = false)
    private PlatformCommSnapshotMapper commSnapshotMapper;
    @Autowired(required = false)
    private JobApplicationTrackerMapper trackerMapper;

    @Autowired(required = false)
    private ObjectProvider<PlatformMonitorPluginRegistry> monitorPlugins;

    public void setCommSnapshotMapperForTesting(PlatformCommSnapshotMapper commSnapshotMapper) {
        this.commSnapshotMapper = commSnapshotMapper;
    }

    public void setTrackerMapperForTesting(JobApplicationTrackerMapper trackerMapper) {
        this.trackerMapper = trackerMapper;
    }

    @Autowired
    public NotificationRhythmService(
            NotificationDispatchService dispatchService,
            @Autowired(required = false) PlatformJobAdapterRegistry adapterRegistry,
            @Autowired(required = false) JobEvaluationMapper evaluationMapper,
            @Autowired(required = false) JobChangeLogService jobChangeLogService,
            @Autowired(required = false) JobTrackService jobTrackService
    ) {
        this.dispatchService = dispatchService;
        this.adapterRegistry = adapterRegistry;
        this.evaluationMapper = evaluationMapper;
        this.jobChangeLogService = jobChangeLogService;
        this.jobTrackService = jobTrackService;
    }

    // ==================== 节奏 1：高分新岗即时推送（全 4 平台） ====================

    public void onPlatformScanCompletedAsync(String platform, Map<Long, List<Long>> newJobIdsByTrack, List<Long> fallbackNewJobIds) {
        if ((newJobIdsByTrack == null || newJobIdsByTrack.isEmpty())
                && (fallbackNewJobIds == null || fallbackNewJobIds.isEmpty())) {
            return;
        }
        Map<Long, List<Long>> safeByTrack = newJobIdsByTrack != null ? new LinkedHashMap<>(newJobIdsByTrack) : Map.of();
        List<Long> safeFallback = fallbackNewJobIds != null ? new ArrayList<>(fallbackNewJobIds) : List.of();
        CompletableFuture.runAsync(() -> {
            try {
                evaluateAndPushNewJobs(platform, safeByTrack, safeFallback, LocalDateTime.now());
            } catch (Exception e) {
                log.warn("扫描后评估高分即时推送异常 (platform={}): {}", platform, e.getMessage());
            }
        });
    }

    public synchronized DispatchSummary evaluateAndPushNewJobs(
            String platform,
            Map<Long, List<Long>> newJobIdsByTrack,
            List<Long> fallbackNewJobIds,
            LocalDateTime now
    ) {
        NotificationPolicyDto policy = dispatchService.getPolicy();
        if (!policy.isEnabled() || !policy.isInstantEnabled()) {
            return DispatchSummary.builder().skipped(true).message("高分即时推送未开启").outcomes(List.of()).build();
        }
        if (!dispatchService.hasEnabledChannelForScope(NotificationModels.SCOPE_INSTANT_HIGH_SCORE)) {
            return DispatchSummary.builder().skipped(true).message("未配置订阅即时推送的通道").outcomes(List.of()).build();
        }
        if (isWithinQuietHours(policy, now.toLocalTime())) {
            log.debug("当前处于免打扰时段（{}-{}），高分新岗将自动沉淀进下次每日简报", policy.getQuietHoursStart(), policy.getQuietHoursEnd());
            return DispatchSummary.builder().skipped(true).message("免打扰时段，已转入每日简报").outcomes(List.of()).build();
        }
        int todayBatches = dispatchService.countSentBatchesToday(INSTANT_EVENT_TYPES, now.toLocalDate());
        if (policy.getInstantDailyMaxBatches() > 0 && todayBatches >= policy.getInstantDailyMaxBatches()) {
            return DispatchSummary.builder().skipped(true).message("已达今日即时推送上限，后续好岗转入简报").outcomes(List.of()).build();
        }

        String normPlatform = ScoringModels.normalizePlatform(platform);
        Predicate<BossJobDataEntity> blacklisted = loadBlacklist(normPlatform);
        Map<Long, List<Long>> scoped = new LinkedHashMap<>();
        if (newJobIdsByTrack != null && !newJobIdsByTrack.isEmpty()) {
            scoped.putAll(newJobIdsByTrack);
        } else if (fallbackNewJobIds != null && !fallbackNewJobIds.isEmpty()) {
            long defaultTrack = resolveDefaultTrackId();
            scoped.put(defaultTrack, fallbackNewJobIds);
        }
        if (scoped.isEmpty()) {
            return DispatchSummary.builder().skipped(true).message("本轮无新增岗位").outcomes(List.of()).build();
        }

        Map<Long, String> trackNames = loadTrackNameMap();
        Map<String, QualifiedPushCandidate> candidates = new LinkedHashMap<>();

        for (var entry : scoped.entrySet()) {
            long trackId = entry.getKey() != null && entry.getKey() > 0 ? entry.getKey() : resolveDefaultTrackId();
            List<Long> ids = entry.getValue();
            if (ids == null || ids.isEmpty()) continue;

            for (Long jobId : new LinkedHashSet<>(ids)) {
                BossJobDataEntity job = loadJobView(normPlatform, jobId);
                if (!isEligibleActiveJob(job) || blacklisted.test(job) || gxrcAlreadyKnown(normPlatform, job)) continue;
                String jobKey = BossService.buildBossJobKey(job);
                if (jobKey.isBlank()) continue;

                JobEvaluationEntity eval = findBestEvaluation(normPlatform, jobKey, trackId, policy.isInstantExcludeVeto());
                if (!meetsInstantThreshold(eval, policy)) continue;

                if (dispatchService.hasSentInstantJob(normPlatform, jobKey)) continue;
                var candidate = new QualifiedPushCandidate(trackNames.getOrDefault(trackId, "默认方向"), job, eval);
                candidates.merge(jobKey, candidate,
                        (a, b) -> compareEvaluations(b.eval(), a.eval()) > 0 ? b : a);
            }
        }

        if (candidates.isEmpty()) {
            return DispatchSummary.builder().skipped(true).message("本轮新岗未命中即时推送阈值").outcomes(List.of()).build();
        }

        List<QualifiedPushCandidate> hits = new ArrayList<>(candidates.values());
        hits.sort((a, b) -> compareEvaluations(b.eval(), a.eval()));

        int totalMatched = hits.size();
        List<QualifiedPushCandidate> topHits = (policy.getInstantMaxPerScan() > 0 && hits.size() > policy.getInstantMaxPerScan())
                ? hits.subList(0, policy.getInstantMaxPerScan())
                : hits;

        int remainingBatches = policy.getInstantDailyMaxBatches() == 0
                ? Integer.MAX_VALUE : policy.getInstantDailyMaxBatches() - todayBatches;
        List<DispatchSummary> results = new ArrayList<>();
        for (int start = 0; start < topHits.size() && remainingBatches > 0; start += INSTANT_BATCH_SIZE) {
            int end = Math.min(start + INSTANT_BATCH_SIZE, topHits.size());
            List<QualifiedPushCandidate> batch = topHits.subList(start, end);
            int remaining = end == topHits.size() || remainingBatches == 1 ? totalMatched - end : 0;
            DispatchSummary result = dispatchService.dispatch(buildInstantBatchMessage(normPlatform, batch, remaining, now));
            results.add(result);
            if (result.isSkipped()) break;
            if (result.getSentChannels() > 0) {
                remainingBatches--;
                for (QualifiedPushCandidate c : batch) {
                    dispatchService.recordJobDedupMarker(NotificationDispatchService.instantJobDedupKey(
                            normPlatform, BossService.buildBossJobKey(c.job())));
                }
            }
        }
        if (results.size() == 1) return results.getFirst();
        return DispatchSummary.builder()
                .attemptedChannels(results.stream().mapToInt(DispatchSummary::getAttemptedChannels).sum())
                .sentChannels(results.stream().mapToInt(DispatchSummary::getSentChannels).sum())
                .failedChannels(results.stream().mapToInt(DispatchSummary::getFailedChannels).sum())
                .message("已处理 " + results.size() + " 批高分岗位推送")
                .outcomes(results.stream().flatMap(result -> result.getOutcomes().stream()).toList())
                .build();
    }

    // ==================== 节奏 1B：AI 深度研判升档补推 ====================

    /**
     * T-23：央国企网申即将截止倒计时提醒（一次性汇总发送，调用方负责在发送成功后标记 deadline_notified_at 防重）。
     */
    public synchronized DispatchSummary dispatchSoeDeadlineReminder(
            List<BossJobDataEntity> expiringJobs,
            int remindDays,
            LocalDateTime now
    ) {
        if (expiringJobs == null || expiringJobs.isEmpty()) {
            return DispatchSummary.builder().skipped(true).message("无临近截止央国企岗位").outcomes(List.of()).build();
        }
        NotificationPolicyDto policy = dispatchService.getPolicy();
        if (!policy.isEnabled()) {
            return DispatchSummary.builder().skipped(true).message("通知总开关未开启").outcomes(List.of()).build();
        }
        String scope = dispatchService.hasEnabledChannelForScope(NotificationModels.SCOPE_INSTANT_HIGH_SCORE)
                ? NotificationModels.SCOPE_INSTANT_HIGH_SCORE
                : NotificationModels.SCOPE_DAILY_DIGEST;
        if (!dispatchService.hasEnabledChannelForScope(scope)) {
            return DispatchSummary.builder().skipped(true).message("未配置可用推送通道").outcomes(List.of()).build();
        }
        if (isWithinQuietHours(policy, now.toLocalTime())) {
            return DispatchSummary.builder().skipped(true).message("当前处于免打扰时段").outcomes(List.of()).build();
        }

        List<BossJobDataEntity> limited = expiringJobs.stream().limit(SOE_DEADLINE_BATCH_SIZE).toList();
        String title = String.format("央国企网申即将截止提醒（%d 岗 · ≤%d天）", limited.size(), remindDays);
        StringBuilder md = new StringBuilder();
        md.append("## 央国企网申截止倒计时提醒\n");
        md.append("> 以下重点央国企岗位距官方报名截止不足 ").append(remindDays).append(" 天，请尽快前往官网完成网申：\n\n");
        for (int i = 0; i < limited.size(); i++) {
            BossJobDataEntity job = limited.get(i);
            String ddl = job.getDeadlineAt() != null
                    ? job.getDeadlineAt().format(DateTimeFormatter.ofPattern("MM-dd HH:mm"))
                    : "近期截止";
            md.append(i + 1).append(". **").append(formatJobLink(job)).append("** `截止 ").append(ddl).append("`\n");
            md.append("   > ").append(safe(job.getCompanyName()));
            if (notBlank(job.getLocation())) md.append(" · ").append(job.getLocation().trim());
            if (notBlank(job.getOfficialDomain())) md.append(" · 官网: `").append(job.getOfficialDomain().trim()).append("`");
            md.append("\n");
        }
        String plain = String.format("择栖提醒：有 %d 个高匹配央国企岗位将在 %d 天内截止网申，请打开择栖「央国企招聘」查看官网原链。", limited.size(), remindDays);
        NotificationMessage msg = NotificationMessage.builder()
                .eventType(NotificationModels.EVENT_SOE_DEADLINE)
                .eventScope(scope)
                .title(title)
                .markdown(md.toString())
                .plainText(plain)
                .stealthTitle("ZeQi · 待办事项提醒")
                .stealthPlainText(String.format("有 %d 条待查看信息，请打开 ZeQi 查看。", limited.size()))
                .build();
        return dispatchService.dispatch(msg);
    }

    public void onAiDeepEvaluationCompletedAsync(String platform, BossJobDataEntity job, JobEvaluationEntity eval, long trackId) {
        if (job == null || eval == null) return;
        CompletableFuture.runAsync(() -> {
            try {
                evaluateAndPushAiUpgrade(platform, job, eval, trackId, LocalDateTime.now());
            } catch (Exception e) {
                log.warn("AI 研判后高分即时推送异常: {}", e.getMessage());
            }
        });
    }

    public synchronized DispatchSummary evaluateAndPushAiUpgrade(
            String platform,
            BossJobDataEntity job,
            JobEvaluationEntity eval,
            long trackId,
            LocalDateTime now
    ) {
        NotificationPolicyDto policy = dispatchService.getPolicy();
        if (!policy.isEnabled() || !policy.isInstantEnabled() || !policy.isInstantIncludeAiUpgrade()) {
            return DispatchSummary.builder().skipped(true).message("AI 研判升档推送未开启").outcomes(List.of()).build();
        }
        if (!dispatchService.hasEnabledChannelForScope(NotificationModels.SCOPE_INSTANT_HIGH_SCORE)) {
            return DispatchSummary.builder().skipped(true).message("未配置订阅即时推送的通道").outcomes(List.of()).build();
        }
        if (isWithinQuietHours(policy, now.toLocalTime())) {
            return DispatchSummary.builder().skipped(true).message("免打扰时段").outcomes(List.of()).build();
        }
        if (!isEligibleActiveJob(job) || gxrcAlreadyKnown(platform, job) || !meetsInstantThreshold(eval, policy)) {
            return DispatchSummary.builder().skipped(true).message("未达到高分即时阈值").outcomes(List.of()).build();
        }
        int todayBatches = dispatchService.countSentBatchesToday(INSTANT_EVENT_TYPES, now.toLocalDate());
        if (policy.getInstantDailyMaxBatches() > 0 && todayBatches >= policy.getInstantDailyMaxBatches()) {
            return DispatchSummary.builder().skipped(true).message("已达今日即时推送上限").outcomes(List.of()).build();
        }

        String normPlatform = ScoringModels.normalizePlatform(platform);
        if (loadBlacklist(normPlatform).test(job)) {
            return DispatchSummary.builder().skipped(true).message("岗位命中当前黑名单").outcomes(List.of()).build();
        }
        String jobKey = BossService.buildBossJobKey(job);
        long effTrack = trackId > 0 ? trackId : resolveDefaultTrackId();
        JobEvaluationEntity preScreen = loadTrackEvaluations(normPlatform, jobKey, effTrack).stream()
                .filter(row -> ScoringModels.STAGE_PRE_SCREEN.equals(row.getEvalStage()))
                .findFirst().orElse(null);
        if (preScreen == null) {
            return DispatchSummary.builder().skipped(true).message("当前方向尚无初筛结果").outcomes(List.of()).build();
        }
        if (policy.isInstantExcludeVeto() && isVetoed(preScreen)) {
            return DispatchSummary.builder().skipped(true).message("岗位命中当前评分红线").outcomes(List.of()).build();
        }
        if (meetsInstantThreshold(preScreen, policy)) {
            return DispatchSummary.builder().skipped(true).message("当前方向初筛已达推送阈值").outcomes(List.of()).build();
        }
        if (dispatchService.hasSentInstantJob(normPlatform, jobKey)) {
            return DispatchSummary.builder().skipped(true).message("该岗位已推送过即时提醒").outcomes(List.of()).build();
        }

        String trackName = loadTrackNameMap().getOrDefault(effTrack, "默认方向");
        String pLabel = ScoringModels.platformLabel(normPlatform);
        String scoreText = eval.getTotalScore() != null ? String.format("%.1f分", eval.getTotalScore()) : "-";
        String grade = safe(eval.getGrade());

        String title = String.format("AI 深度研判命中 %s 级：%s（%s）", grade, safe(job.getJobName()), safe(job.getSalary()));
        StringBuilder md = new StringBuilder();
        md.append("## ✨ AI 深度研判推荐 · ").append(grade).append("级 (").append(scoreText).append(")\n");
        md.append("> 平台：").append(pLabel).append(" · 方向：").append(trackName)
                .append(" · 时间：").append(now.format(TS_FMT)).append("\n\n");
        String jobLink = formatJobLink(job);
        md.append("**").append(jobLink).append("** `").append(safe(job.getSalary())).append("`\n");
        md.append("> ").append(safe(job.getCompanyName()));
        if (notBlank(job.getLocation())) md.append(" · ").append(job.getLocation().trim());
        if (notBlank(job.getHrActiveStatus())) md.append(" | HR: ").append(job.getHrActiveStatus().trim());
        md.append("\n");
        if (notBlank(eval.getQuadrantLabel())) {
            md.append("\n**综合象限**：").append(eval.getQuadrantLabel().trim()).append("\n");
        }
        String firstReason = extractFirstReason(eval.getRecommendReasonsJson());
        if (notBlank(firstReason)) {
            md.append("\n**核心亮点**：").append(truncate(firstReason, 220));
        }

        String stealthTitle = "ZeQi · 深度分析发现 1 条高匹配线索";
        String stealthMd = "## ZeQi 深度研判提醒\n"
                + "> 时间：" + now.format(TS_FMT) + " · 评级：" + grade + "级 (" + scoreText + ")\n\n"
                + "方向「" + trackName + "」下有 1 条新完成深度背调的高分机会（" + maskIndustryLabel(job.getIndustry()) + "），已满足你的设定标准，请打开本机择栖查看详情。";

        NotificationMessage msg = NotificationMessage.builder()
                .eventType(NotificationModels.EVENT_AI_UPGRADE_JOB)
                .eventScope(NotificationModels.SCOPE_INSTANT_HIGH_SCORE)
                .dedupKey(NotificationDispatchService.instantJobDedupKey(normPlatform, jobKey))
                .title(title)
                .stealthTitle(stealthTitle)
                .markdown(md.toString())
                .stealthMarkdown(stealthMd)
                .html(EmailSmtpChannelSender.renderSimpleEmailHtml(title, md.toString()))
                .stealthHtml(EmailSmtpChannelSender.renderSimpleEmailHtml(stealthTitle, stealthMd))
                .linkUrl(job.getJobUrl())
                .groupTag("择栖AI高分")
                .build();

        return dispatchService.dispatch(msg);
    }

    // ==================== 异常告警（全 4 平台统一冷却） ====================

    public void onPlatformAlertAsync(String platform, String eventType, String detail) {
        CompletableFuture.runAsync(() -> {
            try {
                sendPlatformAlert(platform, eventType, detail, LocalDateTime.now());
            } catch (Exception e) {
                log.warn("发送平台异常告警失败 (platform={}, event={}): {}", platform, eventType, e.getMessage());
            }
        });
    }

    public DispatchSummary sendPlatformAlert(String platform, String eventType, String detail, LocalDateTime now) {
        NotificationPolicyDto policy = dispatchService.getPolicy();
        if (!policy.isEnabled() || !policy.isAlertEnabled()) {
            return DispatchSummary.builder().skipped(true).message("平台异常告警未开启").outcomes(List.of()).build();
        }
        if (!dispatchService.hasEnabledChannelForScope(NotificationModels.SCOPE_SYSTEM_ALERT)) {
            return DispatchSummary.builder().skipped(true).message("未配置订阅告警的通道").outcomes(List.of()).build();
        }
        if (isWithinQuietHours(policy, now.toLocalTime())) {
            return DispatchSummary.builder().skipped(true).message("免打扰时段，将在下次简报汇总提示").outcomes(List.of()).build();
        }

        String normPlatform = ScoringModels.normalizePlatform(platform);
        String normEvent = NotificationModels.EVENT_SECURITY_VERIFY.equals(eventType)
                ? NotificationModels.EVENT_SECURITY_VERIFY
                : NotificationModels.EVENT_LOGIN_EXPIRED;
        String dedupKey = "ALERT:" + normEvent + ":" + normPlatform;
        if (!alertsInFlight.add(dedupKey)) {
            return DispatchSummary.builder().skipped(true).message("相同告警正在发送").outcomes(List.of()).build();
        }
        try {
            if (dispatchService.hasSentRecentDedupKey(dedupKey, policy.getAlertCooldownMinutes())) {
                return DispatchSummary.builder().skipped(true).message("告警冷却中，跳过重复提醒").outcomes(List.of()).build();
            }
            return dispatchService.dispatch(buildPlatformAlert(normPlatform, normEvent, dedupKey, detail, now));
        } finally {
            alertsInFlight.remove(dedupKey);
        }
    }

    private static NotificationMessage buildPlatformAlert(
            String normPlatform, String normEvent, String dedupKey, String detail, LocalDateTime now
    ) {
        String pLabel = ScoringModels.platformLabel(normPlatform);
        boolean isRisk = NotificationModels.EVENT_SECURITY_VERIFY.equals(normEvent);
        boolean isBoss = ScoringModels.PLATFORM_BOSS.equals(normPlatform);
        String title = isRisk
                ? ("⚠️ " + pLabel + (isBoss ? " 触发安全验证" : " 触发安全验证或登录过期，定时监控已暂停"))
                : ("⚠️ " + pLabel + " 登录状态已失效");
        String bodyDetail = notBlank(detail) ? detail.trim()
                : (isRisk ? "请在本机受控浏览器中完成安全验证后，在择栖点击「立即恢复快扫」。"
                : "定时监控暂时无法继续采集，请打开本机择栖重新扫码登录。");
        String md = "## " + title + "\n"
                + "> 时间：" + now.format(FULL_TS_FMT) + "\n"
                + "> 说明：" + bodyDetail;

        String stealthTitle = "ZeQi · 数据源状态提醒";
        String stealthMd = "## ZeQi 数据源连接提醒\n"
                + "> 时间：" + now.format(FULL_TS_FMT) + "\n"
                + "> 说明：有 1 个监控任务需要人工确认状态，请稍后回到本机查看。";

        return NotificationMessage.builder()
                .eventType(normEvent)
                .eventScope(NotificationModels.SCOPE_SYSTEM_ALERT)
                .dedupKey(dedupKey)
                .title(title)
                .stealthTitle(stealthTitle)
                .markdown(md)
                .stealthMarkdown(stealthMd)
                .html(EmailSmtpChannelSender.renderSimpleEmailHtml(title, md))
                .stealthHtml(EmailSmtpChannelSender.renderSimpleEmailHtml(stealthTitle, stealthMd))
                .groupTag("择栖告警")
                .build();

    }

    // ==================== 节奏 2：每日定时简报 ====================

    @Scheduled(fixedDelay = 30_000, initialDelay = 45_000)
    public void tickDailyDigest() {
        NotificationPolicyDto policy = dispatchService.getPolicy();
        if (!policy.isEnabled() || !policy.isDigestEnabled()
                || dueDigestSlots(LocalDateTime.now(), policy).isEmpty()
                || !digestInFlight.compareAndSet(false, true)) return;

        Thread.startVirtualThread(() -> {
            try {
                processScheduledDigestTick(LocalDateTime.now());
            } catch (Exception e) {
                log.warn("每日简报定时发送失败: {}", e.getClass().getSimpleName());
            } finally {
                digestInFlight.set(false);
            }
        });
    }

    public DispatchSummary processScheduledDigestTick(LocalDateTime now) {
        NotificationPolicyDto policy = dispatchService.getPolicy();
        if (!policy.isEnabled() || !policy.isDigestEnabled()) {
            return null;
        }
        if (!dispatchService.hasEnabledChannelForScope(NotificationModels.SCOPE_DAILY_DIGEST)) {
            return null;
        }
        for (LocalDateTime slot : dueDigestSlots(now, policy)) {
            String slotDedupKey = digestSlotKey(slot);
            if (dispatchService.hasProcessedDedupKey(slotDedupKey)) {
                continue;
            }
            DigestPreviewDto preview = buildDailyDigest(now, slot, policy);
            if (!preview.isHasContent() && policy.isDigestSkipWhenEmpty()) {
                dispatchService.recordSkippedLog(
                        NotificationModels.EVENT_DAILY_DIGEST,
                        slotDedupKey,
                        preview.getTitle(),
                        "本时段无新增岗位、条件异动、待跟进提醒或平台异常，按策略静默跳过");
                return DispatchSummary.builder().skipped(true).message("无新增内容，静默跳过本轮简报").outcomes(List.of()).build();
            }
            return dispatchDigestMessage(preview, slotDedupKey, false);
        }
        return null;
    }

    public record DigestPlan(long revision, boolean globalEnabled, boolean enabled, List<String> times,
                             boolean subscribed, String nextAt, boolean sending, List<DeliveryStatus> recent) {}
    public record DeliveryStatus(Long id, String eventType, String channelType, String status, String createdAt) {}

    /** 任务中心只读配置和投递计数，不在心跳中生成简报、不请求岗位或通道凭据。 */
    public DigestPlan digestPlan(LocalDateTime now) {
        var policy = dispatchService.readStoredPolicy();
        var times = digestTimes(policy);
        boolean subscribed = dispatchService.hasEnabledChannelForScope(NotificationModels.SCOPE_DAILY_DIGEST);
        String next = null;
        if (policy.isEnabled() && policy.isDigestEnabled() && subscribed) {
            next = digestSlotsFromWindow(now, times)
                    .filter(slot -> !dispatchService.hasProcessedDedupKey(digestSlotKey(slot)))
                    .findFirst().map(LocalDateTime::toString).orElse(null);
        }
        var recent = dispatchService.listRecentLogs(20).stream()
                .map(log -> new DeliveryStatus(log.getId(), log.getEventType(), log.getChannelType(),
                        log.getStatus(), log.getCreatedAt())).toList();
        return new DigestPlan(policy.getRevision() == null ? 0L : policy.getRevision(), policy.isEnabled(),
                policy.isDigestEnabled(), times.stream().map(LocalTime::toString).toList(),
                subscribed, next, digestInFlight.get(), recent);
    }

    public boolean isDeliveryInFlight() {
        return digestInFlight.get() || !alertsInFlight.isEmpty();
    }

    public void changeDigestPlan(Long revision, Boolean enabled, List<String> times) {
        var current = dispatchService.readStoredPolicy();
        if (revision == null || !revision.equals(current.getRevision())) {
            throw new IllegalStateException("提醒规则已变化，请刷新后再修改");
        }
        if (enabled == null && times == null) throw new IllegalArgumentException("请选择要修改的简报设置");
        if (enabled != null) current.setDigestEnabled(enabled);
        if (times != null) {
            if (times.isEmpty() || times.size() > 2 || new HashSet<>(times).size() != times.size()
                    || times.stream().anyMatch(t -> t == null || !t.matches("(?:[01][0-9]|2[0-3]):[0-5][0-9]"))) {
                throw new IllegalArgumentException("请选择一到两个不同的简报时间");
            }
            current.setDigestTimes(List.copyOf(times));
        }
        try {
            dispatchService.updatePolicy(current);
        } catch (NotificationDispatchService.PolicyConflictException changed) {
            throw new IllegalStateException("提醒规则已变化，请刷新后再修改");
        }
    }

    public DigestPreviewDto previewDailyDigest() {
        LocalDateTime now = LocalDateTime.now();
        NotificationPolicyDto policy = dispatchService.readStoredPolicy();
        return buildDailyDigest(now, policy);
    }

    public DispatchSummary sendDailyDigestNow() {
        LocalDateTime now = LocalDateTime.now();
        NotificationPolicyDto policy = dispatchService.readStoredPolicy();
        DigestPreviewDto preview = buildDailyDigest(now, policy);
        String manualKey = "DIGEST_MANUAL:" + now.format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss"));
        return dispatchDigestMessage(preview, manualKey, true);
    }

    private DispatchSummary dispatchDigestMessage(DigestPreviewDto preview, String dedupKey, boolean ignoreGlobalEnabled) {
        NotificationMessage msg = NotificationMessage.builder()
                .eventType(NotificationModels.EVENT_DAILY_DIGEST)
                .eventScope(NotificationModels.SCOPE_DAILY_DIGEST)
                .dedupKey(dedupKey)
                .title(preview.getTitle())
                .stealthTitle(preview.getStealthTitle())
                .markdown(preview.getMarkdown())
                .stealthMarkdown(preview.getStealthMarkdown())
                .html(preview.getHtml())
                .stealthHtml(EmailSmtpChannelSender.renderSimpleEmailHtml(preview.getStealthTitle(), preview.getStealthMarkdown()))
                .groupTag("择栖简报")
                .build();
        return dispatchService.dispatch(msg, ignoreGlobalEnabled);
    }

    private static List<LocalDateTime> dueDigestSlots(LocalDateTime now, NotificationPolicyDto policy) {
        return digestSlotsFromWindow(now, digestTimes(policy))
                .takeWhile(slot -> !slot.isAfter(now))
                .toList();
    }

    /** 按日期再按时刻列出仍可补发及后续的简报，保证跨午夜时先处理前一天。 */
    private static Stream<LocalDateTime> digestSlotsFromWindow(LocalDateTime now, List<LocalTime> sortedTimes) {
        var today = now.toLocalDate();
        return Stream.of(today.minusDays(1), today, today.plusDays(1))
                .flatMap(date -> sortedTimes.stream().map(date::atTime))
                .filter(slot -> !now.isAfter(slot.plusMinutes(15)));
    }

    private static List<LocalTime> digestTimes(NotificationPolicyDto policy) {
        if (policy.getDigestTimes() == null) return List.of();
        return policy.getDigestTimes().stream().map(NotificationRhythmService::parseTimeOrNull)
                .filter(Objects::nonNull).distinct().sorted().toList();
    }

    private static String digestSlotKey(LocalDateTime slot) {
        return "DIGEST:" + slot.toLocalDate() + ":" + slot.toLocalTime();
    }

    private LocalDateTime digestWindowStart(LocalDateTime windowEnd, NotificationPolicyDto policy) {
        LocalDateTime start = windowEnd.minusHours(24);
        for (LocalTime time : digestTimes(policy)) {
            LocalDateTime previous = windowEnd.toLocalDate().atTime(time);
            if (!previous.isBefore(windowEnd)) previous = previous.minusDays(1);
            if (previous.isAfter(start) && dispatchService.hasProcessedDedupKey(digestSlotKey(previous))) {
                start = previous;
            }
        }
        return start;
    }

    public DigestPreviewDto buildDailyDigest(LocalDateTime now, NotificationPolicyDto policy) {
        return buildDailyDigest(now, now, policy);
    }

    private DigestPreviewDto buildDailyDigest(LocalDateTime now, LocalDateTime windowEnd, NotificationPolicyDto policy) {
        LocalDateTime windowStart = digestWindowStart(windowEnd, policy);
        String windowLabel = windowStart.format(TS_FMT) + " 至 " + windowEnd.format(TS_FMT);
        Map<Long, String> trackNames = loadTrackNameMap();
        List<DigestJobRow> newJobs = new ArrayList<>();
        Map<String, Predicate<BossJobDataEntity>> blacklists = new HashMap<>();
        Map<String, String> jobNameByPlatformRowId = new HashMap<>();
        Map<String, String> jobNameByPlatformKey = new HashMap<>();
        Map<String, String> uniqueJobNameByPlatformPrefix = new HashMap<>();
        Map<String, String> jobUrlByPlatformRowId = new HashMap<>();
        Map<String, String> jobUrlByPlatformKey = new HashMap<>();
        Map<String, String> uniqueJobUrlByPlatformPrefix = new HashMap<>();
        Set<String> closedLocalByPlatformRowId = new HashSet<>();
        Set<String> closedLocalByPlatformKey = new HashSet<>();
        Map<String, String> uniqueLocalClosedByPlatformPrefix = new HashMap<>();

        List<PlatformJobAdapter> adapters = adapterRegistry != null ? adapterRegistry.listAllAdapters() : List.of();
        for (PlatformJobAdapter adapter : adapters) {
            String platform = adapter.platform();
            String normPlatform = ScoringModels.normalizePlatform(platform);
            List<CanonicalJob> jobs;
            try {
                jobs = adapter.listAllJobs();
            } catch (Exception e) {
                log.debug("简报读取平台 {} 岗位失败: {}", platform, e.getMessage());
                continue;
            }
            if (jobs == null || jobs.isEmpty()) continue;

            // 一次查出该平台全部评分避免 N+1
            Map<String, JobEvaluationEntity> bestEvalByJobKey =
                    loadBestEvaluationsByPlatform(platform, policy.isInstantExcludeVeto());
            Predicate<BossJobDataEntity> blacklisted = blacklists.computeIfAbsent(platform, this::loadBlacklist);

            for (CanonicalJob cj : jobs) {
                if (cj == null) continue;
                BossJobDataEntity view = cj.toScoringView();
                String jobKey = cj.getJobKey() != null && !cj.getJobKey().isBlank()
                        ? cj.getJobKey().trim()
                        : BossService.buildBossJobKey(view);
                if (notBlank(cj.getJobName())) {
                    String cleanTitle = cj.getJobName().trim();
                    if (cj.getId() != null) {
                        jobNameByPlatformRowId.putIfAbsent(normPlatform + "#" + cj.getId(), cleanTitle);
                    }
                    if (notBlank(jobKey)) {
                        jobNameByPlatformKey.putIfAbsent(normPlatform + ":" + jobKey, cleanTitle);
                        int colon = jobKey.indexOf(':');
                        String prefixId = colon > 0 ? jobKey.substring(0, colon).trim() : jobKey;
                        if (!prefixId.isEmpty()) {
                            registerUniqueValue(uniqueJobNameByPlatformPrefix, normPlatform + ":" + prefixId, cleanTitle);
                        }
                        if (ScoringModels.PLATFORM_ZHILIAN.equals(normPlatform)) {
                            String suffix = ZhilianJobKey.extractNumericSuffix(jobKey);
                            if (notBlank(suffix)) {
                                registerUniqueValue(uniqueJobNameByPlatformPrefix, normPlatform + ":" + suffix, cleanTitle);
                            }
                        }
                    }
                }
                if (notBlank(cj.getJobUrl())) {
                    String cleanUrl = cj.getJobUrl().trim();
                    if (cj.getId() != null) {
                        jobUrlByPlatformRowId.putIfAbsent(normPlatform + "#" + cj.getId(), cleanUrl);
                    }
                    if (notBlank(jobKey)) {
                        jobUrlByPlatformKey.putIfAbsent(normPlatform + ":" + jobKey, cleanUrl);
                        int colon = jobKey.indexOf(':');
                        String prefixId = colon > 0 ? jobKey.substring(0, colon).trim() : jobKey;
                        if (!prefixId.isEmpty()) {
                            registerUniqueValue(uniqueJobUrlByPlatformPrefix, normPlatform + ":" + prefixId, cleanUrl);
                        }
                        if (ScoringModels.PLATFORM_ZHILIAN.equals(normPlatform)) {
                            String suffix = ZhilianJobKey.extractNumericSuffix(jobKey);
                            if (notBlank(suffix)) {
                                registerUniqueValue(uniqueJobUrlByPlatformPrefix, normPlatform + ":" + suffix, cleanUrl);
                            }
                        }
                    }
                }
                boolean localClosed = BossService.isObjectivePlatformClosed(view) || BossService.isHardManualArchived(view);
                String closedFlag = localClosed ? "1" : "0";
                if (localClosed && cj.getId() != null) {
                    closedLocalByPlatformRowId.add(normPlatform + "#" + cj.getId());
                }
                if (notBlank(jobKey)) {
                    if (localClosed) {
                        closedLocalByPlatformKey.add(normPlatform + ":" + jobKey);
                    }
                    int colon = jobKey.indexOf(':');
                    String prefixId = colon > 0 ? jobKey.substring(0, colon).trim() : jobKey;
                    if (!prefixId.isEmpty()) {
                        registerUniqueValue(uniqueLocalClosedByPlatformPrefix, normPlatform + ":" + prefixId, closedFlag);
                    }
                    if (ScoringModels.PLATFORM_ZHILIAN.equals(normPlatform)) {
                        String suffix = ZhilianJobKey.extractNumericSuffix(jobKey);
                        if (notBlank(suffix)) {
                            registerUniqueValue(uniqueLocalClosedByPlatformPrefix, normPlatform + ":" + suffix, closedFlag);
                        }
                    }
                }
                if (!isEligibleActiveJob(view) || blacklisted.test(view) || gxrcAlreadyKnown(platform, view)) continue;
                LocalDateTime discoveredAt = cj.getFirstSeenAt() != null ? cj.getFirstSeenAt() : cj.getCreatedAt();
                if (!inDigestWindow(discoveredAt, windowStart, windowEnd)) continue;

                JobEvaluationEntity eval = bestEvalByJobKey.get(jobKey);
                if (policy.isInstantExcludeVeto() && isVetoed(eval)) {
                    continue;
                }
                double score = eval != null && eval.getTotalScore() != null ? eval.getTotalScore() : 0.0;
                String grade = eval != null && notBlank(eval.getGrade()) ? eval.getGrade() : "-";
                String trackName = (eval != null && eval.getTrackId() != null)
                        ? trackNames.getOrDefault(eval.getTrackId(), "")
                        : "";
                newJobs.add(new DigestJobRow(platform, trackName, view, grade, score,
                        eval != null && ScoringModels.STAGE_AI_DEEP.equals(eval.getEvalStage())));
            }
        }

        newJobs.sort(Comparator.comparingDouble(DigestJobRow::score).reversed());
        int totalNewJobs = newJobs.size();
        List<DigestJobRow> highScoreJobs = newJobs.stream()
                .filter(r -> "S".equalsIgnoreCase(r.grade()) || "A".equalsIgnoreCase(r.grade()))
                .toList();
        int highScoreCount = highScoreJobs.size();
        List<DigestJobRow> digestCandidates = highScoreJobs.isEmpty() ? newJobs : highScoreJobs;
        List<DigestJobRow> topJobs = policy.getDigestTopN() > 0
                ? digestCandidates.stream().limit(policy.getDigestTopN()).toList()
                : digestCandidates;

        // 2. 跨 4 平台高价值异动（涨薪 / 放宽门槛 / 停招重启）
        List<JobChangeItemDto> highlights = new ArrayList<>();
        if (jobChangeLogService != null) {
            for (String p : ScoringModels.ALL_PLATFORMS) {
                Predicate<BossJobDataEntity> blacklisted = blacklists.computeIfAbsent(p, this::loadBlacklist);
                for (JobChangeItemDto ch : jobChangeLogService.loadRecentChangesFeed(p, 2, 25)) {
                    if (inDigestWindow(ch.getDetectedAt(), windowStart, windowEnd)
                            && DIGEST_HIGH_VALUE_CHANGES.contains(ch.getChangeType())
                            && !blacklisted.test(changeJobView(p, ch))) {
                        highlights.add(ch);
                    }
                }
            }
            highlights.sort(Comparator.comparing(JobChangeItemDto::getDetectedAt,
                    Comparator.nullsLast(Comparator.reverseOrder())));
            if (highlights.size() > 8) {
                highlights = highlights.subList(0, 8);
            }
        }

        // 3. M1（Issue #6）：会话沉默与投后停滞提醒（纯本地 SQL，0-Key）
        int replyOverdueDays = Math.max(1, Math.min(14, policy.getDigestReplyOverdueDays()));
        int hrSilentDays = Math.max(1, Math.min(30, policy.getDigestHrSilentDays()));
        int trackerStaleDays = Math.max(1, Math.min(30, policy.getDigestTrackerStaleDays()));

        List<DigestCommReminderRow> replyOverdueRows = policy.isDigestIncludeCommReminders()
                ? queryReplyOverdueReminders(now, replyOverdueDays,
                        jobNameByPlatformRowId, jobNameByPlatformKey, uniqueJobNameByPlatformPrefix,
                        jobUrlByPlatformRowId, jobUrlByPlatformKey, uniqueJobUrlByPlatformPrefix,
                        closedLocalByPlatformRowId, closedLocalByPlatformKey, uniqueLocalClosedByPlatformPrefix)
                : List.of();
        List<DigestCommReminderRow> hrSilentRows = policy.isDigestIncludeCommReminders()
                ? queryHrSilentReminders(now, hrSilentDays,
                        jobNameByPlatformRowId, jobNameByPlatformKey, uniqueJobNameByPlatformPrefix,
                        jobUrlByPlatformRowId, jobUrlByPlatformKey, uniqueJobUrlByPlatformPrefix,
                        closedLocalByPlatformRowId, closedLocalByPlatformKey, uniqueLocalClosedByPlatformPrefix)
                : List.of();
        List<DigestTrackerStaleRow> trackerStaleRows = policy.isDigestIncludeTrackerStale()
                ? queryTrackerStaleReminders(now, trackerStaleDays)
                : List.of();

        int replyOverdueCount = replyOverdueRows.size();
        int hrSilentCount = hrSilentRows.size();
        int trackerStaleCount = trackerStaleRows.size();
        int totalFollowups = replyOverdueCount + hrSilentCount + trackerStaleCount;

        // 4. 平台监控健康巡检
        List<String> unhealthyPlatforms = inspectUnhealthyPlatforms();

        boolean hasContent = totalNewJobs > 0 || !highlights.isEmpty() || !unhealthyPlatforms.isEmpty()
                || totalFollowups > 0;
        String dateTag = now.format(DateTimeFormatter.ofPattern("MM-dd HH:mm"));
        String title = String.format("择栖求职简报（%s）· 新增 %d 岗%s%s",
                dateTag,
                totalNewJobs,
                highScoreCount > 0 ? (" · S/A " + highScoreCount + " 岗") : "",
                totalFollowups > 0 ? (" · 待跟进 " + totalFollowups + " 项") : "");

        StringBuilder md = new StringBuilder();
        md.append("## 择栖每日求职简报\n");
        md.append("> 统计窗口：").append(windowLabel)
                .append(" · 新增在招 ").append(totalNewJobs).append(" 岗")
                .append(" · S/A 优质 ").append(highScoreCount).append(" 岗")
                .append(" · 涨薪/放宽异动 ").append(highlights.size()).append(" 条");
        if (totalFollowups > 0) {
            md.append(" · 待回复 ").append(replyOverdueCount)
                    .append(" / 对方沉默 ").append(hrSilentCount)
                    .append(" / 投后停滞 ").append(trackerStaleCount);
        }
        md.append("\n\n");

        if (replyOverdueCount > 0 || hrSilentCount > 0) {
            md.append("### 待跟进沟通提醒\n");
            if (replyOverdueCount > 0) {
                md.append("**待我回复（超 ").append(replyOverdueDays).append(" 天未回，共 ").append(replyOverdueCount).append(" 条）**\n");
                for (DigestCommReminderRow item : replyOverdueRows.stream().limit(MAX_DIGEST_FOLLOWUP_ITEMS).toList()) {
                    appendCommReminderLine(md, item, "待回复已 " + item.elapsedDays() + " 天");
                }
                if (replyOverdueCount > MAX_DIGEST_FOLLOWUP_ITEMS) {
                    md.append("- 其余 ").append(replyOverdueCount - MAX_DIGEST_FOLLOWUP_ITEMS).append(" 条请打开择栖「面试与 Offer」查看\n");
                }
                md.append("\n");
            }
            if (hrSilentCount > 0) {
                md.append("**发出后对方沉默（超 ").append(hrSilentDays).append(" 天未回应，共 ").append(hrSilentCount).append(" 条）**\n");
                for (DigestCommReminderRow item : hrSilentRows.stream().limit(MAX_DIGEST_FOLLOWUP_ITEMS).toList()) {
                    appendCommReminderLine(md, item, "对方已沉默 " + item.elapsedDays() + " 天");
                }
                if (hrSilentCount > MAX_DIGEST_FOLLOWUP_ITEMS) {
                    md.append("- 其余 ").append(hrSilentCount - MAX_DIGEST_FOLLOWUP_ITEMS).append(" 条请打开择栖「面试与 Offer」跟进\n");
                }
                md.append("\n");
            }
        }

        if (trackerStaleCount > 0) {
            md.append("### 投后停滞提醒（超 ").append(trackerStaleDays).append(" 天无推进或计划到期，共 ").append(trackerStaleCount).append(" 项）\n");
            for (DigestTrackerStaleRow item : trackerStaleRows.stream().limit(MAX_DIGEST_FOLLOWUP_ITEMS).toList()) {
                md.append("- **[").append(ScoringModels.platformLabel(item.platform())).append(" · ")
                        .append(item.stageLabel()).append("]** ")
                        .append(safeMarkdownText(item.jobName())).append("（").append(safeMarkdownText(item.companyName())).append("）· ")
                        .append(item.reason()).append("\n");
            }
            if (trackerStaleCount > MAX_DIGEST_FOLLOWUP_ITEMS) {
                md.append("- 其余 ").append(trackerStaleCount - MAX_DIGEST_FOLLOWUP_ITEMS).append(" 项请打开择栖「面试与 Offer」处理\n");
            }
            md.append("\n");
        }

        if (!highlights.isEmpty()) {
            md.append("### 招聘条件异动提醒（涨薪 / 放宽门槛 / 重启）\n");
            for (JobChangeItemDto ch : highlights) {
                md.append("- **[").append(ScoringModels.platformLabel(ch.getPlatform())).append(" · ")
                        .append(safeMarkdownText(ch.getChangeLabel())).append("]** ")
                        .append(safeMarkdownText(ch.getJobName())).append("（").append(safeMarkdownText(ch.getCompanyName())).append("）：")
                        .append(safeMarkdownText(ch.getSummary())).append("\n");
            }
            md.append("\n");
        }

        if (!unhealthyPlatforms.isEmpty()) {
            md.append("### 平台状态巡检提醒\n");
            for (String alert : unhealthyPlatforms) {
                md.append("- ").append(alert).append("\n");
            }
            md.append("\n");
        }

        if (!topJobs.isEmpty()) {
            md.append(highScoreCount > 0 ? "### 新增优质岗位 TOP " + topJobs.size() : "### 本时段新增岗位（按匹配分排序）")
                    .append("\n");
            for (int i = 0; i < topJobs.size(); i++) {
                DigestJobRow r = topJobs.get(i);
                String pLabel = ScoringModels.platformLabel(r.platform());
                String gradeTag = !"-".equals(r.grade())
                        ? (safeMarkdownText(r.grade()) + "级 " + String.format("%.0f分", r.score()) + (r.aiDeep() ? "·AI" : ""))
                        : "待评分";
                md.append(i + 1).append(". **").append(formatJobLink(r.job())).append("** `")
                        .append(safeMarkdownText(r.job().getSalary())).append("` `").append(gradeTag).append("`\n");
                md.append("   > ").append(pLabel);
                if (notBlank(r.trackName())) md.append(" · ").append(safeMarkdownText(r.trackName()));
                md.append(" · ").append(safeMarkdownText(r.job().getCompanyName()));
                if (notBlank(r.job().getLocation())) md.append(" · ").append(safeMarkdownText(r.job().getLocation()));
                if (notBlank(r.job().getHrActiveStatus())) md.append(" | HR: ").append(safeMarkdownText(r.job().getHrActiveStatus()));
                md.append("\n");
            }
        } else {
            md.append("> 本统计窗口暂未发现新增岗位，持续保持低风控节奏巡检中。\n");
        }

        // 在岗隐身版简报（隐藏公司名、薪资数字、HR 姓名与岗位直链，锁屏/工位安全）
        String stealthTitle = String.format("ZeQi 每日信息汇总（%s）", dateTag);
        StringBuilder stealthMd = new StringBuilder();
        stealthMd.append("## ZeQi 周期信息汇总\n");
        stealthMd.append("> 统计窗口：").append(windowLabel).append("\n\n");
        stealthMd.append("- 新采集记录：**").append(totalNewJobs).append("** 条（高匹配 S/A 级 **").append(highScoreCount).append("** 条）\n");
        stealthMd.append("- 条件异动信号：**").append(highlights.size()).append("** 条\n");
        if (totalFollowups > 0) {
            stealthMd.append("- 待跟进进度：待回复沟通 **").append(replyOverdueCount)
                    .append("** 条 · 对方沉默 **").append(hrSilentCount)
                    .append("** 条 · 投后停滞 **").append(trackerStaleCount).append("** 项\n");
        }
        if (!unhealthyPlatforms.isEmpty()) {
            stealthMd.append("- 数据源需关注：**").append(unhealthyPlatforms.size()).append("** 个平台连接待确认\n");
        }
        stealthMd.append("\n> 为保护在岗隐私，已自动隐藏具体企业名称、联系人、链接与金额数字；请方便时打开本机择栖查看完整列表。");

        String mdStr = md.toString().trim();
        String stealthMdStr = stealthMd.toString().trim();
        return DigestPreviewDto.builder()
                .generatedAt(now.format(FULL_TS_FMT))
                .windowLabel(windowLabel)
                .hasContent(hasContent)
                .newJobCount(totalNewJobs)
                .highScoreCount(highScoreCount)
                .changeCount(highlights.size())
                .unhealthyPlatformCount(unhealthyPlatforms.size())
                .replyOverdueCount(replyOverdueCount)
                .hrSilentCount(hrSilentCount)
                .trackerStaleCount(trackerStaleCount)
                .title(title)
                .markdown(mdStr)
                .html(EmailSmtpChannelSender.renderSimpleEmailHtml(title, mdStr))
                .stealthTitle(stealthTitle)
                .stealthMarkdown(stealthMdStr)
                .build();
    }

    // ==================== 纯规则判断（静态公开便于单元测试） ====================

    public static boolean meetsInstantThreshold(JobEvaluationEntity eval, NotificationPolicyDto policy) {
        if (eval == null || policy == null) return false;
        if (policy.isInstantExcludeVeto() && Integer.valueOf(1).equals(eval.getVetoTriggered())) {
            return false;
        }
        String mode = policy.getInstantMinGrade() == null ? "S" : policy.getInstantMinGrade().trim().toUpperCase(Locale.ROOT);
        String grade = eval.getGrade() == null ? "" : eval.getGrade().trim().toUpperCase(Locale.ROOT);
        return switch (mode) {
            case "S" -> "S".equals(grade);
            case "A" -> "S".equals(grade) || "A".equals(grade);
            case "CUSTOM" -> eval.getTotalScore() != null && eval.getTotalScore() >= policy.getInstantMinScore();
            default -> "S".equals(grade);
        };
    }

    public static boolean isWithinQuietHours(NotificationPolicyDto policy, LocalTime now) {
        if (policy == null || !policy.isQuietHoursEnabled() || now == null) {
            return false;
        }
        LocalTime start = parseTimeOrNull(policy.getQuietHoursStart());
        LocalTime end = parseTimeOrNull(policy.getQuietHoursEnd());
        if (start == null || end == null || start.equals(end)) {
            return false;
        }
        if (start.isBefore(end)) {
            return !now.isBefore(start) && now.isBefore(end);
        }
        // 跨午夜（例如 22:30 - 08:30）
        return !now.isBefore(start) || now.isBefore(end);
    }

    // ==================== 内部辅助方法 ====================

    private record QualifiedPushCandidate(
            String trackName,
            BossJobDataEntity job,
            JobEvaluationEntity eval
    ) {}

    private record DigestJobRow(
            String platform,
            String trackName,
            BossJobDataEntity job,
            String grade,
            double score,
            boolean aiDeep
    ) {}

    private record DigestCommReminderRow(
            String platform,
            String companyName,
            String jobName,
            String externalUrl,
            String chatUrl,
            String secondaryLinkLabel,
            boolean fallbackListPage,
            long elapsedDays,
            LocalDateTime lastActivityAt
    ) {}

    record ResolvedCommReminderLink(String url, String chatUrl, String secondaryLinkLabel, boolean fallbackListPage) {
        ResolvedCommReminderLink(String url, String chatUrl, boolean fallbackListPage) {
            this(url, chatUrl, chatUrl != null ? "聊天页" : null, fallbackListPage);
        }
    }

    private record DigestTrackerStaleRow(
            String platform,
            String companyName,
            String jobName,
            String stageLabel,
            String reason,
            boolean actionDue,
            LocalDateTime sortTime
    ) {}

    private static final String AMBIGUOUS_JOB_VALUE_SENTINEL = "\0AMBIGUOUS";

    private static void registerUniqueValue(Map<String, String> sink, String key, String value) {
        String existing = sink.get(key);
        if (existing == null) {
            sink.put(key, value);
        } else if (!existing.equals(value)) {
            sink.put(key, AMBIGUOUS_JOB_VALUE_SENTINEL);
        }
    }

    private List<DigestCommReminderRow> queryReplyOverdueReminders(
            LocalDateTime now,
            int replyOverdueDays,
            Map<String, String> jobNameByPlatformRowId,
            Map<String, String> jobNameByPlatformKey,
            Map<String, String> uniqueJobNameByPlatformPrefix,
            Map<String, String> jobUrlByPlatformRowId,
            Map<String, String> jobUrlByPlatformKey,
            Map<String, String> uniqueJobUrlByPlatformPrefix,
            Set<String> closedLocalByPlatformRowId,
            Set<String> closedLocalByPlatformKey,
            Map<String, String> uniqueLocalClosedByPlatformPrefix
    ) {
        if (commSnapshotMapper == null) return List.of();
        LocalDateTime oldest = now.minusDays(30);
        LocalDateTime cutoff = now.minusDays(replyOverdueDays);
        List<PlatformCommSnapshotEntity> rows;
        try {
            rows = commSnapshotMapper.selectList(new QueryWrapper<PlatformCommSnapshotEntity>()
                    .eq("last_message_from_hr", 1)
                    .ge("last_activity_at", oldest)
                    .le("last_activity_at", cutoff));
        } catch (Exception e) {
            log.debug("查询待我回复超时沟通失败: {}", e.getMessage());
            return List.of();
        }
        if (rows == null || rows.isEmpty()) return List.of();
        List<DigestCommReminderRow> out = new ArrayList<>();
        for (PlatformCommSnapshotEntity row : rows) {
            if (row == null || row.getLastActivityAt() == null || !PlatformCommSyncService.isConfirmedIncoming(row)) continue;
            if (PlatformCommSyncService.CLAIM_DISMISSED.equalsIgnoreCase(safe(row.getClaimStatus()))) continue;
            if (PlatformCommSyncService.COMM_REJECTED.equalsIgnoreCase(safe(row.getCommStatus()))) continue;
            if (PlatformCommSyncService.FOLLOWUP_DONE.equalsIgnoreCase(safe(row.getFollowupState()))) continue;
            long days = Math.max(1L, Duration.between(row.getLastActivityAt(), now).toDays());
            String normPlatform = ScoringModels.normalizePlatform(row.getPlatform());
            ResolvedCommReminderLink link = resolveCommReminderLink(
                    row, normPlatform, jobUrlByPlatformRowId, jobUrlByPlatformKey, uniqueJobUrlByPlatformPrefix,
                    closedLocalByPlatformRowId, closedLocalByPlatformKey, uniqueLocalClosedByPlatformPrefix);
            out.add(new DigestCommReminderRow(
                    normPlatform,
                    notBlank(row.getCompanyName()) ? row.getCompanyName().trim() : "未知公司",
                    resolveCommReminderTitle(row, normPlatform, jobNameByPlatformRowId, jobNameByPlatformKey, uniqueJobNameByPlatformPrefix),
                    link.url(),
                    link.chatUrl(),
                    link.secondaryLinkLabel(),
                    link.fallbackListPage(),
                    days,
                    row.getLastActivityAt()
            ));
        }
        out.sort(Comparator.comparing(DigestCommReminderRow::lastActivityAt));
        return out;
    }

    private List<DigestCommReminderRow> queryHrSilentReminders(
            LocalDateTime now,
            int hrSilentDays,
            Map<String, String> jobNameByPlatformRowId,
            Map<String, String> jobNameByPlatformKey,
            Map<String, String> uniqueJobNameByPlatformPrefix,
            Map<String, String> jobUrlByPlatformRowId,
            Map<String, String> jobUrlByPlatformKey,
            Map<String, String> uniqueJobUrlByPlatformPrefix,
            Set<String> closedLocalByPlatformRowId,
            Set<String> closedLocalByPlatformKey,
            Map<String, String> uniqueLocalClosedByPlatformPrefix
    ) {
        if (commSnapshotMapper == null) return List.of();
        LocalDateTime oldest = now.minusDays(Math.max(45, hrSilentDays + 30));
        LocalDateTime cutoff = now.minusDays(hrSilentDays);
        List<PlatformCommSnapshotEntity> rows;
        try {
            rows = commSnapshotMapper.selectList(new QueryWrapper<PlatformCommSnapshotEntity>()
                    .eq("last_message_from_hr", 0)
                    .ge("last_activity_at", oldest)
                    .le("last_activity_at", cutoff));
        } catch (Exception e) {
            log.debug("查询对方沉默沟通失败: {}", e.getMessage());
            return List.of();
        }
        if (rows == null || rows.isEmpty()) return List.of();
        List<DigestCommReminderRow> out = new ArrayList<>();
        for (PlatformCommSnapshotEntity row : rows) {
            if (row == null || row.getLastActivityAt() == null || !PlatformCommSyncService.isConfirmedOutgoing(row)) continue;
            String claim = row.getClaimStatus() != null ? row.getClaimStatus().trim().toUpperCase(Locale.ROOT) : "";
            String status = row.getCommStatus() != null ? row.getCommStatus().trim().toUpperCase(Locale.ROOT) : "";
            if (!TRACKED_COMM_CLAIM_STATUSES.contains(claim)) continue;
            if (!HR_SILENT_COMM_STATUSES.contains(status)) continue;
            if (PlatformCommSyncService.FOLLOWUP_DONE.equalsIgnoreCase(safe(row.getFollowupState()))) continue;
            long days = Math.max(1L, Duration.between(row.getLastActivityAt(), now).toDays());
            String normPlatform = ScoringModels.normalizePlatform(row.getPlatform());
            ResolvedCommReminderLink link = resolveCommReminderLink(
                    row, normPlatform, jobUrlByPlatformRowId, jobUrlByPlatformKey, uniqueJobUrlByPlatformPrefix,
                    closedLocalByPlatformRowId, closedLocalByPlatformKey, uniqueLocalClosedByPlatformPrefix);
            out.add(new DigestCommReminderRow(
                    normPlatform,
                    notBlank(row.getCompanyName()) ? row.getCompanyName().trim() : "未知公司",
                    resolveCommReminderTitle(row, normPlatform, jobNameByPlatformRowId, jobNameByPlatformKey, uniqueJobNameByPlatformPrefix),
                    link.url(),
                    link.chatUrl(),
                    link.secondaryLinkLabel(),
                    link.fallbackListPage(),
                    days,
                    row.getLastActivityAt()
            ));
        }
        out.sort(Comparator.comparing(DigestCommReminderRow::lastActivityAt));
        return out;
    }

    static ResolvedCommReminderLink resolveCommReminderLink(
            PlatformCommSnapshotEntity row,
            String normPlatform,
            Map<String, String> jobUrlByPlatformRowId,
            Map<String, String> jobUrlByPlatformKey,
            Map<String, String> uniqueJobUrlByPlatformPrefix
    ) {
        return resolveCommReminderLink(
                row, normPlatform, jobUrlByPlatformRowId, jobUrlByPlatformKey, uniqueJobUrlByPlatformPrefix,
                Set.of(), Set.of(), Map.of());
    }

    static ResolvedCommReminderLink resolveCommReminderLink(
            PlatformCommSnapshotEntity row,
            String normPlatform,
            Map<String, String> jobUrlByPlatformRowId,
            Map<String, String> jobUrlByPlatformKey,
            Map<String, String> uniqueJobUrlByPlatformPrefix,
            Set<String> closedLocalByPlatformRowId,
            Set<String> closedLocalByPlatformKey,
            Map<String, String> uniqueLocalClosedByPlatformPrefix
    ) {
        if (row == null) return new ResolvedCommReminderLink("", null, false);
        String rawUrl = notBlank(row.getExternalUrl()) ? row.getExternalUrl().trim() : "";
        String localUrl = lookupLocalJobValue(
                row, normPlatform, jobUrlByPlatformRowId, jobUrlByPlatformKey, uniqueJobUrlByPlatformPrefix);
        String specificJobUrl = resolveSpecificCommJobDetailUrl(row, normPlatform, localUrl, rawUrl);

        if (ScoringModels.PLATFORM_ZHILIAN.equals(normPlatform)) {
            boolean isRealIm = PlatformCommSyncService.hasRealZhilianImChat(row);
            boolean knownUnavailable = isKnownUnavailableCommJob(row)
                    || isLocalJobClosed(row, normPlatform, closedLocalByPlatformRowId, closedLocalByPlatformKey, uniqueLocalClosedByPlatformPrefix);
            String invalidFallbackUrl = PlatformCommSyncService.resolveInvalidZhilianFallbackUrl(row);
            if (isRealIm) {
                String chatUrl = PlatformCommSyncService.resolveChatUrl(row);
                if (!knownUnavailable && notBlank(specificJobUrl)) {
                    return new ResolvedCommReminderLink(specificJobUrl, chatUrl, false);
                }
                return new ResolvedCommReminderLink(invalidFallbackUrl, null, false);
            }
            if (!knownUnavailable && notBlank(specificJobUrl)) {
                return new ResolvedCommReminderLink(specificJobUrl, null, false);
            }
            return new ResolvedCommReminderLink(invalidFallbackUrl, null, true);
        }

        String chatUrl = PlatformCommSyncService.resolveChatUrl(row);
        boolean isWpinInterview = ScoringModels.PLATFORM_WPIN.equals(normPlatform)
                && "WPIN_INTERVIEW".equalsIgnoreCase(safe(row.getRawSource()));
        boolean hasSeparateChatInbox = ScoringModels.PLATFORM_BOSS.equals(normPlatform)
                || ScoringModels.PLATFORM_LIEPIN.equals(normPlatform);
        if (notBlank(specificJobUrl)) {
            if (isWpinInterview && notBlank(chatUrl) && !specificJobUrl.equalsIgnoreCase(chatUrl)) {
                return new ResolvedCommReminderLink(specificJobUrl, chatUrl, "查看面试邀请", false);
            }
            String secondaryChat = (hasSeparateChatInbox && notBlank(chatUrl) && !specificJobUrl.equalsIgnoreCase(chatUrl))
                    ? chatUrl : null;
            if (secondaryChat != null && ScoringModels.PLATFORM_BOSS.equals(normPlatform)
                    && !PlatformCommSyncService.isBossChatDeepLinkUrl(secondaryChat, row.getExternalJobKey())) {
                return new ResolvedCommReminderLink(specificJobUrl, secondaryChat, "聊天列表", false);
            }
            return new ResolvedCommReminderLink(specificJobUrl, secondaryChat, false);
        }
        return new ResolvedCommReminderLink(chatUrl, null, false);
    }

    private static boolean isLocalJobClosed(
            PlatformCommSnapshotEntity row,
            String normPlatform,
            Set<String> closedLocalByPlatformRowId,
            Set<String> closedLocalByPlatformKey,
            Map<String, String> uniqueLocalClosedByPlatformPrefix
    ) {
        if (row == null) return false;
        if (row.getMatchedSourceRowId() != null && closedLocalByPlatformRowId != null
                && closedLocalByPlatformRowId.contains(normPlatform + "#" + row.getMatchedSourceRowId())) {
            return true;
        }
        for (String keyCandidate : List.of(
                Objects.toString(row.getMatchedJobKey(), ""),
                Objects.toString(row.getExternalJobKey(), ""))) {
            String key = keyCandidate.trim();
            if (key.isEmpty()) continue;
            if (closedLocalByPlatformKey != null && closedLocalByPlatformKey.contains(normPlatform + ":" + key)) {
                return true;
            }
            if (uniqueLocalClosedByPlatformPrefix != null) {
                int colon = key.indexOf(':');
                String prefix = colon > 0 ? key.substring(0, colon).trim() : key;
                if (!prefix.isEmpty() && "1".equals(uniqueLocalClosedByPlatformPrefix.get(normPlatform + ":" + prefix))) {
                    return true;
                }
                if (ScoringModels.PLATFORM_ZHILIAN.equals(normPlatform) && ZhilianJobKey.isNumericOnlyJobId(key)) {
                    String suffix = ZhilianJobKey.extractNumericSuffix(key);
                    if (notBlank(suffix) && "1".equals(uniqueLocalClosedByPlatformPrefix.get(normPlatform + ":" + suffix))) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isKnownUnavailableCommJob(PlatformCommSnapshotEntity row) {
        if (row == null || !notBlank(row.getJobAvailabilityStatus())) return false;
        String avail = row.getJobAvailabilityStatus().trim().toUpperCase(Locale.ROOT);
        return PlatformCommSyncService.AVAIL_LINK_INVALID.equals(avail)
                || PlatformCommSyncService.AVAIL_CLOSED_CONFIRMED.equals(avail)
                || PlatformCommSyncService.AVAIL_MANUAL_CLOSED.equals(avail);
    }

    private static String resolveSpecificCommJobDetailUrl(
            PlatformCommSnapshotEntity row,
            String normPlatform,
            String localUrl,
            String rawUrl
    ) {
        if (ScoringModels.PLATFORM_ZHILIAN.equals(normPlatform)) {
            if (notBlank(localUrl) && ZhilianJobKey.extractDetailNumberFromUrl(localUrl) != null) {
                return localUrl.trim();
            }
            if (ZhilianJobKey.extractDetailNumberFromUrl(rawUrl) != null) {
                return rawUrl;
            }
            for (String keyCandidate : List.of(
                    Objects.toString(row.getMatchedJobKey(), ""),
                    Objects.toString(row.getExternalJobKey(), ""))) {
                String canonical = ZhilianJobKey.canonicalDetailUrl(keyCandidate);
                if (notBlank(canonical)) return canonical;
            }
            return null;
        }
        if (ScoringModels.PLATFORM_BOSS.equals(normPlatform)) {
            if (isOfficialBossDetailUrl(localUrl)) return localUrl.trim();
            if (isOfficialBossDetailUrl(rawUrl)) return rawUrl;
            for (String keyCandidate : List.of(
                    Objects.toString(row.getMatchedJobKey(), ""),
                    Objects.toString(row.getExternalJobKey(), ""))) {
                String key = extractBossEncryptJobId(keyCandidate);
                if (key != null) {
                    return "https://www.zhipin.com/job_detail/" + key + ".html";
                }
            }
            return null;
        }
        if (ScoringModels.PLATFORM_LIEPIN.equals(normPlatform)) {
            if (isOfficialLiepinDetailUrl(localUrl)) return localUrl.trim();
            if (isOfficialLiepinDetailUrl(rawUrl)) return rawUrl;
            for (String keyCandidate : List.of(
                    Objects.toString(row.getMatchedJobKey(), ""),
                    Objects.toString(row.getExternalJobKey(), ""))) {
                String key = keyCandidate.trim();
                if (key.matches("[A-Za-z0-9_-]{5,80}")) {
                    return "https://www.liepin.com/job/" + key + ".shtml";
                }
            }
            return null;
        }
        if (ScoringModels.PLATFORM_JOB51.equals(normPlatform)) {
            Long expectedJobId = parseJob51ExpectedId(row);
            if (com.zeqi.worker.job51.Job51.isOfficialDetailUrl(localUrl, expectedJobId)
                    && !com.zeqi.worker.job51.Job51.isLegacyPlaceholderDetailUrl(localUrl)) {
                return localUrl.trim();
            }
            if (com.zeqi.worker.job51.Job51.isOfficialDetailUrl(rawUrl, expectedJobId)
                    && !com.zeqi.worker.job51.Job51.isLegacyPlaceholderDetailUrl(rawUrl)) {
                return rawUrl;
            }
            if (expectedJobId != null && expectedJobId > 0) {
                return "https://jobs.51job.com/all/" + expectedJobId + ".html";
            }
            return null;
        }
        if (ScoringModels.PLATFORM_WPIN.equals(normPlatform)) {
            if (isOfficialWpinDetailUrl(localUrl)) return localUrl.trim();
            if (isOfficialWpinDetailUrl(rawUrl)) return rawUrl;
            for (String keyCandidate : List.of(
                    Objects.toString(row.getMatchedJobKey(), ""),
                    Objects.toString(row.getExternalJobKey(), ""))) {
                String cleanKey = PlatformCommSyncService.wpinExternalJobId(keyCandidate);
                if (notBlank(cleanKey)) {
                    return "https://www.wpinjobs.com/jobs/jobs-show-" + cleanKey + "-.htm";
                }
            }
            return null;
        }
        if (ScoringModels.PLATFORM_GXRC.equals(normPlatform)) {
            String localGuid = GxrcJobKey.extractGuidFromDetailUrl(localUrl);
            if (localGuid != null) return GxrcJobKey.canonicalDetailUrl(localGuid);
            String rawGuid = GxrcJobKey.extractGuidFromDetailUrl(rawUrl);
            if (rawGuid != null) return GxrcJobKey.canonicalDetailUrl(rawGuid);
            for (String keyCandidate : List.of(
                    Objects.toString(row.getMatchedJobKey(), ""),
                    Objects.toString(row.getExternalJobKey(), ""))) {
                String canonical = GxrcJobKey.canonicalDetailUrl(keyCandidate);
                if (notBlank(canonical)) return canonical;
            }
            return null;
        }
        return null;
    }

    private static String extractBossEncryptJobId(String raw) {
        if (!notBlank(raw)) return null;
        String trimmed = raw.trim();
        if (trimmed.regionMatches(true, 0, "boss:", 0, 5)) return null;
        int colon = trimmed.indexOf(':');
        String candidate = colon > 0 ? trimmed.substring(0, colon).trim() : trimmed;
        return candidate.matches("[A-Za-z0-9_~-]{6,120}") ? candidate : null;
    }

    private static Long parseJob51ExpectedId(PlatformCommSnapshotEntity row) {
        if (row == null) return null;
        if (row.getMatchedSourceRowId() != null && row.getMatchedSourceRowId() > 0) {
            return row.getMatchedSourceRowId();
        }
        for (String keyCandidate : List.of(
                Objects.toString(row.getMatchedJobKey(), ""),
                Objects.toString(row.getExternalJobKey(), ""),
                Objects.toString(row.getExternalThreadKey(), ""))) {
            String key = keyCandidate.trim();
            if (key.matches("\\d{5,20}")) {
                try {
                    return Long.parseLong(key);
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    private static boolean isOfficialBossDetailUrl(String raw) {
        if (!notBlank(raw)) return false;
        try {
            URI uri = URI.create(raw.trim());
            String host = uri.getHost();
            String path = uri.getPath();
            return uri.getRawUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && host != null && (host.equalsIgnoreCase("zhipin.com") || host.toLowerCase(Locale.ROOT).endsWith(".zhipin.com"))
                    && path != null && path.contains("/job_detail/") && path.endsWith(".html");
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean isOfficialLiepinDetailUrl(String raw) {
        if (!notBlank(raw)) return false;
        try {
            URI uri = URI.create(raw.trim());
            String host = uri.getHost();
            String path = uri.getPath();
            return uri.getRawUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && host != null && (host.equalsIgnoreCase("liepin.com") || host.toLowerCase(Locale.ROOT).endsWith(".liepin.com"))
                    && path != null && (path.startsWith("/job/") || path.startsWith("/a/"));
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static boolean isOfficialWpinDetailUrl(String raw) {
        if (!notBlank(raw)) return false;
        try {
            URI uri = URI.create(raw.trim());
            String host = uri.getHost();
            String path = uri.getPath();
            return uri.getRawUserInfo() == null
                    && ("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))
                    && host != null && (host.equalsIgnoreCase("wpinjobs.com") || host.toLowerCase(Locale.ROOT).endsWith(".wpinjobs.com"))
                    && path != null && path.matches("/jobs/jobs-show-[0-9]{1,18}-\\.htm");
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }

    private static String lookupLocalJobValue(
            PlatformCommSnapshotEntity row,
            String normPlatform,
            Map<String, String> byRowId,
            Map<String, String> byKey,
            Map<String, String> uniqueByPrefix
    ) {
        if (byRowId != null && row.getMatchedSourceRowId() != null) {
            String byId = byRowId.get(normPlatform + "#" + row.getMatchedSourceRowId());
            if (notBlank(byId)) return byId.trim();
        }
        if (byKey != null) {
            if (notBlank(row.getMatchedJobKey())) {
                String byMatched = byKey.get(normPlatform + ":" + row.getMatchedJobKey().trim());
                if (notBlank(byMatched)) return byMatched.trim();
            }
            if (notBlank(row.getExternalThreadKey())) {
                String byThread = byKey.get(normPlatform + ":" + row.getExternalThreadKey().trim());
                if (notBlank(byThread)) return byThread.trim();
            }
            if (notBlank(row.getExternalJobKey())) {
                String byExternal = byKey.get(normPlatform + ":" + row.getExternalJobKey().trim());
                if (notBlank(byExternal)) return byExternal.trim();
            }
        }
        if (uniqueByPrefix != null && notBlank(row.getExternalJobKey())) {
            String byPrefix = uniqueByPrefix.get(normPlatform + ":" + row.getExternalJobKey().trim());
            if (notBlank(byPrefix) && !AMBIGUOUS_JOB_VALUE_SENTINEL.equals(byPrefix)) {
                return byPrefix.trim();
            }
        }
        return null;
    }

    static String resolveCommReminderTitle(
            PlatformCommSnapshotEntity row,
            String normPlatform,
            Map<String, String> jobNameByPlatformRowId,
            Map<String, String> jobNameByPlatformKey,
            Map<String, String> uniqueJobNameByPlatformPrefix
    ) {
        if (row == null) return "沟通职位";
        if (notBlank(row.getJobName())) {
            return row.getJobName().trim();
        }
        String localTitle = lookupLocalJobValue(
                row, normPlatform, jobNameByPlatformRowId, jobNameByPlatformKey, uniqueJobNameByPlatformPrefix);
        if (notBlank(localTitle)) {
            return localTitle;
        }
        String hrName = notBlank(row.getHrName()) ? row.getHrName().trim() : "";
        String hrTitle = notBlank(row.getHrTitle()) ? row.getHrTitle().trim() : "";
        if (!hrName.isEmpty() && !hrTitle.isEmpty()) {
            return hrName.contains(hrTitle)
                    ? ("与" + hrName + "沟通")
                    : ("与" + hrName + "·" + hrTitle + "沟通");
        }
        if (!hrName.isEmpty()) {
            return "与" + hrName + "沟通";
        }
        if (!hrTitle.isEmpty()) {
            return "与" + hrTitle + "沟通";
        }
        return "沟通职位";
    }

    private List<DigestTrackerStaleRow> queryTrackerStaleReminders(LocalDateTime now, int trackerStaleDays) {
        if (trackerMapper == null) return List.of();
        List<JobApplicationTrackerEntity> rows;
        try {
            rows = trackerMapper.selectList(new QueryWrapper<JobApplicationTrackerEntity>().isNull("removed_at"));
        } catch (Exception e) {
            log.debug("查询投后停滞记录失败: {}", e.getMessage());
            return List.of();
        }
        if (rows == null || rows.isEmpty()) return List.of();
        LocalDateTime cutoff = now.minusDays(trackerStaleDays);
        List<DigestTrackerStaleRow> out = new ArrayList<>();
        for (JobApplicationTrackerEntity row : rows) {
            if (row == null || row.getRemovedAt() != null) continue;
            String stage = ApplicationTrackerService.normalizeStage(row.getStage());
            if (!STALE_TRACKER_STAGES.contains(stage)) continue;

            LocalDateTime stageTs = row.getStageUpdatedAt() != null
                    ? row.getStageUpdatedAt()
                    : (row.getUpdatedAt() != null ? row.getUpdatedAt() : row.getAppliedAt());
            boolean stale = stageTs != null && !stageTs.isAfter(cutoff);

            boolean due = ApplicationTrackerService.isNextActionOverdue(row.getNextActionAt(), now);
            if (!stale && !due) continue;

            List<String> reasons = new ArrayList<>();
            if (due) {
                reasons.add("原定计划 " + row.getNextActionAt().trim() + " 已到期");
            }
            if (stale) {
                long staleDays = Math.max(1L, Duration.between(stageTs, now).toDays());
                reasons.add("已停留 " + staleDays + " 天");
            }
            out.add(new DigestTrackerStaleRow(
                    ScoringModels.normalizePlatform(row.getPlatform()),
                    notBlank(row.getCompanyName()) ? row.getCompanyName().trim() : "未知公司",
                    notBlank(row.getJobName()) ? row.getJobName().trim() : "投递岗位",
                    ApplicationTrackerService.stageLabel(stage),
                    String.join(" · ", reasons),
                    due,
                    stageTs != null ? stageTs : now
            ));
        }
        out.sort(Comparator.comparing(DigestTrackerStaleRow::actionDue).reversed()
                .thenComparing(DigestTrackerStaleRow::sortTime));
        return out;
    }

    private static void appendCommReminderLine(StringBuilder md, DigestCommReminderRow item, String statusNote) {
        String pLabel = ScoringModels.platformLabel(item.platform());
        if (item.fallbackListPage()) {
            md.append("- **[").append(pLabel).append("]** ").append(safeMarkdownText(item.jobName()))
                    .append("（").append(safeMarkdownText(item.companyName())).append("）· ").append(statusNote)
                    .append(" · ").append(formatMarkdownLink("查看求职进展", item.externalUrl())).append("\n");
            return;
        }
        md.append("- **[").append(pLabel).append("]** ").append(formatMarkdownLink(item.jobName(), item.externalUrl()))
                .append("（").append(safeMarkdownText(item.companyName())).append("）· ").append(statusNote);
        if (notBlank(item.chatUrl())) {
            String secondaryLabel = notBlank(item.secondaryLinkLabel()) ? item.secondaryLinkLabel() : "聊天页";
            md.append(" · ").append(formatMarkdownLink(secondaryLabel, item.chatUrl()));
        }
        md.append("\n");
    }

    private NotificationMessage buildInstantBatchMessage(
            String platform,
            List<QualifiedPushCandidate> hits,
            int remaining,
            LocalDateTime now
    ) {
        String pLabel = ScoringModels.platformLabel(platform);
        String title = hits.size() == 1
                ? String.format("命中 %s 级好岗：%s（%s · %s）",
                        safe(hits.get(0).eval().getGrade()),
                        safe(hits.get(0).job().getJobName()),
                        safe(hits.get(0).job().getSalary()),
                        pLabel)
                : String.format("%s 发现 %d 个高匹配新岗", pLabel, hits.size());

        StringBuilder md = new StringBuilder();
        md.append("## 🍀 ").append(pLabel).append("高匹配新岗 ").append(hits.size()).append(" 个\n");
        md.append("> 时间：").append(now.format(TS_FMT))
                .append(" · 已按你的评分红线自动过滤（0-Key 实时筛选）\n\n");

        for (int i = 0; i < hits.size(); i++) {
            QualifiedPushCandidate c = hits.get(i);
            String scoreStr = c.eval().getTotalScore() != null ? String.format("%.0f分", c.eval().getTotalScore()) : "-";
            md.append(i + 1).append(". **").append(formatJobLink(c.job())).append("** `")
                    .append(safeMarkdownText(c.job().getSalary())).append("` `")
                    .append(safeMarkdownText(c.eval().getGrade())).append("级 ").append(scoreStr).append("`\n");
            md.append("   > ").append(safeMarkdownText(c.job().getCompanyName()));
            if (notBlank(c.trackName())) md.append(" · 方向: ").append(safeMarkdownText(c.trackName()));
            if (notBlank(c.job().getLocation())) md.append(" · ").append(safeMarkdownText(c.job().getLocation()));
            if (notBlank(c.job().getHrActiveStatus())) md.append(" | HR: ").append(safeMarkdownText(c.job().getHrActiveStatus()));
            md.append("\n");
        }
        if (remaining > 0) {
            md.append("\n> 另有 ").append(remaining).append(" 个高分新岗可在择栖工作台查看。");
        }

        String stealthTitle = String.format("ZeQi · 新增 %d 条高匹配线索", hits.size());
        StringBuilder stealthMd = new StringBuilder();
        stealthMd.append("## ZeQi 实时线索提醒\n");
        stealthMd.append("> 时间：").append(now.format(TS_FMT)).append("\n\n");
        for (int i = 0; i < hits.size(); i++) {
            QualifiedPushCandidate c = hits.get(i);
            String scoreStr = c.eval().getTotalScore() != null ? String.format("%.0f分", c.eval().getTotalScore()) : "-";
            stealthMd.append(i + 1).append(". 方向「").append(compactInstantField(c.trackName(), 42)).append("」· ")
                    .append(safeMarkdownText(maskIndustryLabel(c.job().getIndustry()))).append(" · ")
                    .append(safe(c.eval().getGrade())).append("级 (").append(scoreStr).append(")\n");
        }
        stealthMd.append("\n> 已启用在岗隐身脱敏，请方便时打开本机择栖查看完整岗位。");

        String mdStr = md.toString().trim();
        // 固定每批十条。长链接或字段超出短消息通道容量时，优先保留每条岗位的摘要。
        if (mdStr.length() > 1500 || mdStr.getBytes(StandardCharsets.UTF_8).length > 3800) {
            StringBuilder compact = new StringBuilder("## ").append(pLabel).append("高匹配新岗\n");
            for (int i = 0; i < hits.size(); i++) {
                QualifiedPushCandidate c = hits.get(i);
                compact.append(i + 1).append(". ").append(compactInstantField(c.job().getJobName(), 42))
                        .append(" · ").append(compactInstantField(c.job().getCompanyName(), 24))
                        .append(" · ").append(compactInstantField(c.job().getSalary(), 16))
                        .append(" · ").append(compactInstantField(c.eval().getGrade(), 4)).append("级\n");
            }
            if (remaining > 0) compact.append("\n> 另有 ").append(remaining).append(" 个高分新岗。");
            mdStr = compact.append("\n> 打开择栖查看完整岗位详情。").toString();
        }
        String stealthMdStr = stealthMd.toString().trim();
        String batchKey = "HIGH_SCORE_BATCH:" + UUID.randomUUID();
        String firstLink = hits.size() == 1 ? hits.get(0).job().getJobUrl() : null;

        return NotificationMessage.builder()
                .eventType(NotificationModels.EVENT_HIGH_SCORE_JOB)
                .eventScope(NotificationModels.SCOPE_INSTANT_HIGH_SCORE)
                .dedupKey(batchKey)
                .title(title)
                .stealthTitle(stealthTitle)
                .markdown(mdStr)
                .stealthMarkdown(stealthMdStr)
                .html(EmailSmtpChannelSender.renderSimpleEmailHtml(title, mdStr))
                .stealthHtml(EmailSmtpChannelSender.renderSimpleEmailHtml(stealthTitle, stealthMdStr))
                .linkUrl(firstLink)
                .groupTag("择栖高分岗")
                .build();
    }

    private static String compactInstantField(String value, int maxLength) {
        String text = safeMarkdownText(value);
        if (text.length() <= maxLength) return text;
        int end = maxLength - 1;
        if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
        return text.substring(0, end) + "…";
    }

    private List<String> inspectUnhealthyPlatforms() {
        List<String> alerts = new ArrayList<>();
        var registry = monitorPlugins == null ? null : monitorPlugins.getIfAvailable();
        if (registry != null) {
            for (var plugin : registry.all()) {
                try {
                    plugin.inspectHealth().ifPresent(reason ->
                            alerts.add("**" + plugin.capabilities().getDisplayName() + "**：" + reason));
                } catch (RuntimeException unavailable) {
                    log.debug("暂时无法读取平台巡检状态 {}", plugin.platform());
                }
            }
        }
        return alerts;
    }

    private BossJobDataEntity loadJobView(String normPlatform, Long id) {
        if (adapterRegistry == null || id == null) return null;
        try {
            return adapterRegistry.getScoringViewById(normPlatform, id);
        } catch (Exception e) {
            return null;
        }
    }

    private Predicate<BossJobDataEntity> loadBlacklist(String platform) {
        PlatformJobAdapter adapter = adapterRegistry != null ? adapterRegistry.find(platform).orElse(null) : null;
        if (adapter == null) return job -> false;
        BossService.BlacklistSnapshot blacklist = PlatformJobAdapter.blacklistSnapshotOf(adapter);
        return job -> !BossRecommendationService.liveBlacklistHits(job, blacklist).isEmpty();
    }

    private BossJobDataEntity changeJobView(String platform, JobChangeItemDto change) {
        BossJobDataEntity job = loadJobView(platform, change.getSourceRowId());
        if (job != null) return job;
        job = new BossJobDataEntity();
        job.setCompanyName(change.getCompanyName());
        job.setJobName(change.getJobName());
        return job;
    }

    private static boolean inDigestWindow(LocalDateTime time, LocalDateTime start, LocalDateTime end) {
        return time != null && time.isAfter(start) && !time.isAfter(end);
    }

    private JobEvaluationEntity findBestEvaluation(String normPlatform, String jobKey, long trackId, boolean excludeVeto) {
        return bestTrackEvaluation(loadTrackEvaluations(normPlatform, jobKey, trackId), excludeVeto);
    }

    private List<JobEvaluationEntity> loadTrackEvaluations(String normPlatform, String jobKey, long trackId) {
        if (evaluationMapper == null || jobKey.isBlank()) return List.of();
        List<JobEvaluationEntity> rows = evaluationMapper.selectList(
                new QueryWrapper<JobEvaluationEntity>()
                        .eq("platform", normPlatform)
                        .eq("job_key", jobKey)
                        .eq("track_id", trackId));
        return rows.stream().filter(e -> jobKey.equals(e.getJobKey()) && (e.getTrackId() == null || e.getTrackId() == trackId))
                .toList();
    }

    private static JobEvaluationEntity bestTrackEvaluation(List<JobEvaluationEntity> rows, boolean excludeVeto) {
        JobEvaluationEntity aiDeep = null;
        JobEvaluationEntity pre = null;
        for (JobEvaluationEntity e : rows) {
            if (ScoringModels.STAGE_AI_DEEP.equals(e.getEvalStage()) && !Integer.valueOf(1).equals(e.getStaleFlag())) {
                aiDeep = e;
            } else if (ScoringModels.STAGE_PRE_SCREEN.equals(e.getEvalStage())) {
                pre = e;
            }
        }
        if (excludeVeto && isVetoed(pre)) return pre;
        return aiDeep != null ? aiDeep : pre;
    }

    private record JobTrackKey(String jobKey, Long trackId) {}

    private Map<String, JobEvaluationEntity> loadBestEvaluationsByPlatform(String normPlatform, boolean excludeVeto) {
        Map<String, JobEvaluationEntity> best = new HashMap<>();
        if (evaluationMapper == null) return best;
        List<JobEvaluationEntity> rows = evaluationMapper.selectList(
                new QueryWrapper<JobEvaluationEntity>().eq("platform", normPlatform));
        Map<JobTrackKey, List<JobEvaluationEntity>> byTrack = new HashMap<>();
        for (JobEvaluationEntity e : rows) {
            if (e.getJobKey() == null) continue;
            var key = new JobTrackKey(e.getJobKey(), e.getTrackId());
            byTrack.computeIfAbsent(key, ignored -> new ArrayList<>()).add(e);
        }
        for (var track : byTrack.entrySet()) {
            JobEvaluationEntity evaluation = bestTrackEvaluation(track.getValue(), excludeVeto);
            if (evaluation == null) continue;
            best.merge(track.getKey().jobKey(), evaluation, (a, b) -> {
                if (excludeVeto && isVetoed(a) != isVetoed(b)) return isVetoed(a) ? b : a;
                return compareEvaluations(b, a) > 0 ? b : a;
            });
        }
        return best;
    }

    private static boolean isVetoed(JobEvaluationEntity evaluation) {
        return evaluation != null && Integer.valueOf(1).equals(evaluation.getVetoTriggered());
    }

    private static int compareEvaluations(JobEvaluationEntity a, JobEvaluationEntity b) {
        int byQuality = Boolean.compare(isHighGrade(a.getGrade()), isHighGrade(b.getGrade()));
        if (byQuality != 0) return byQuality;
        int byScore = Comparator.nullsFirst(Double::compareTo).compare(a.getTotalScore(), b.getTotalScore());
        return byScore != 0 ? byScore : Boolean.compare(ScoringModels.STAGE_AI_DEEP.equals(a.getEvalStage()),
                ScoringModels.STAGE_AI_DEEP.equals(b.getEvalStage()));
    }

    private static boolean isHighGrade(String grade) {
        return "S".equalsIgnoreCase(grade) || "A".equalsIgnoreCase(grade);
    }

    private Map<Long, String> loadTrackNameMap() {
        Map<Long, String> map = new HashMap<>();
        if (jobTrackService == null) return map;
        try {
            for (JobTrackEntity t : jobTrackService.listTrackEntities()) {
                if (t.getId() != null) map.put(t.getId(), t.getName());
            }
        } catch (Exception ignore) {}
        return map;
    }

    private long resolveDefaultTrackId() {
        return jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : JobTrackModels.DEFAULT_TRACK_ID;
    }

    private static boolean gxrcAlreadyKnown(String platform, BossJobDataEntity job) {
        return ScoringModels.PLATFORM_GXRC.equals(platform) && (Integer.valueOf(1).equals(job.getIsBaseline())
                || PlatformJobAdapter.isDeliveredStatus(job.getDeliveryStatus()));
    }

    private static boolean isEligibleActiveJob(BossJobDataEntity job) {
        if (job == null) return false;
        if (Integer.valueOf(1).equals(job.getUserIgnored())) return false;
        if (BossService.OBS_CLOSED_CONFIRMED.equals(job.getObservationStatus())) return false;
        if (BossService.isPlatformClosed(job)) return false;
        if ("已过滤".equals(job.getDeliveryStatus())) return false;
        return true;
    }

    private static String formatJobLink(BossJobDataEntity job) {
        return formatMarkdownLink(job.getJobName(), job.getJobUrl());
    }

    private static String formatMarkdownLink(String label, String url) {
        String text = safeMarkdownText(label);
        if (!notBlank(url)) return text;
        try {
            URI uri = URI.create(url.trim());
            if (uri.getHost() == null || uri.getRawUserInfo() != null
                    || !("https".equalsIgnoreCase(uri.getScheme()) || "http".equalsIgnoreCase(uri.getScheme()))) {
                return text;
            }
            String destination = uri.toASCIIString().replace("(", "%28").replace(")", "%29").replace("*", "%2A");
            return "[" + text + "](" + destination + ")";
        } catch (IllegalArgumentException e) {
            return text;
        }
    }

    private static String safeMarkdownText(String text) {
        return safe(text).replaceAll("\\R+", " ")
                .replace('[', '［').replace(']', '］').replace('(', '（').replace(')', '）')
                .replace('<', '＜').replace('>', '＞').replace('*', '＊').replace('_', '＿')
                .replace('`', '｀').replace('~', '～').replace('|', '｜').replace('\\', '＼');
    }

    private static String extractFirstReason(String reasonsJson) {
        if (reasonsJson == null || reasonsJson.isBlank()) return null;
        try {
            org.json.JSONArray arr = new org.json.JSONArray(reasonsJson.trim());
            for (int i = 0; i < arr.length(); i++) {
                String s = arr.optString(i, "").trim();
                if (!s.isEmpty()) return s;
            }
        } catch (Exception ignore) {}
        return null;
    }

    private static String maskIndustryLabel(String industry) {
        if (industry == null || industry.isBlank()) return "相关行业机构";
        String clean = industry.trim();
        return clean.length() > 10 ? clean.substring(0, 10) + "领域" : ("某" + clean + "企业");
    }

    private static LocalTime parseTimeOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalTime.parse(raw.trim());
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean notBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String safe(String s) {
        return (s == null || s.isBlank()) ? "-" : s.trim();
    }

    private static String truncate(String s, int max) {
        if (s == null || s.length() <= max) return s;
        return s.substring(0, max) + "…";
    }
}
