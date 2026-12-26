package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto;
import com.zeqi.application.scoring.dto.Phase3Models.RejectionReviewDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobIntelLogEntity;
import com.zeqi.application.scoring.entity.PlatformCommSnapshotEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.JobIntelLogMapper;
import com.zeqi.application.scoring.mapper.PlatformCommSnapshotMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * Phase 4-B：投递后求职漏斗追踪服务（平台无关轻量 Pipeline）。
 * <p>
 * 阶段流转：APPLIED(已投递) -> REPLIED(已沟通) -> INTERVIEW_SCHEDULED(已约面) -> INTERVIEWING(面试中) -> OFFER / REJECTED / WITHDRAWN。
 * 系统内成功打招呼自动入轨 APPLIED（绝不降级已人工推进的阶段），支持面试轮次、时间节点、谈薪与面后复盘记录。
 */
@Slf4j
@Service
@DependsOn("scoringSchemaInitializer")
@Order(Ordered.HIGHEST_PRECEDENCE)
public class ApplicationTrackerService implements ApplicationRunner {

    public static final String STAGE_APPLIED = "APPLIED";
    public static final String STAGE_REPLIED = "REPLIED";
    public static final String STAGE_INTERVIEW_SCHEDULED = "INTERVIEW_SCHEDULED";
    public static final String STAGE_INTERVIEWING = "INTERVIEWING";
    public static final String STAGE_OFFER = "OFFER";
    public static final String STAGE_REJECTED = "REJECTED";
    public static final String STAGE_WITHDRAWN = "WITHDRAWN";

    public static final String RESUME_NOT_SENT = "NOT_SENT";
    public static final String RESUME_UNCONFIRMED = "UNCONFIRMED";
    public static final String RESUME_IMAGE_SENT = "IMAGE_SENT";
    public static final String RESUME_SENT = "RESUME_SENT";

    public static final String SOURCE_DELIVERY = "DELIVERY";
    public static final String SOURCE_AUTO_SYNC = "AUTO_SYNC";
    public static final String SOURCE_MANUAL = "MANUAL";
    public static final String SOURCE_CLAIM = "CLAIM";

    public static final List<String> VALID_RESUME_SENT_STATUSES = List.of(
            RESUME_NOT_SENT,
            RESUME_UNCONFIRMED,
            RESUME_IMAGE_SENT,
            RESUME_SENT
    );

    public static final List<String> VALID_STAGES = List.of(
            STAGE_APPLIED,
            STAGE_REPLIED,
            STAGE_INTERVIEW_SCHEDULED,
            STAGE_INTERVIEWING,
            STAGE_OFFER,
            STAGE_REJECTED,
            STAGE_WITHDRAWN
    );

    public static final Set<String> ACTIVE_STAGES = Set.of(
            STAGE_APPLIED, STAGE_REPLIED, STAGE_INTERVIEW_SCHEDULED, STAGE_INTERVIEWING
    );

    public static final Set<String> INTERVIEW_STAGES = Set.of(
            STAGE_INTERVIEW_SCHEDULED, STAGE_INTERVIEWING
    );

    public static final List<String> VALID_STOPPED_ROUNDS = List.of(
            "SCREENING", "WRITTEN_TEST", "ROUND_1", "ROUND_2", "FINAL", "HR_SALARY", "GHOSTED", "OTHER"
    );

    private static final ObjectMapper TRACKER_JSON = new ObjectMapper();
    private static final DateTimeFormatter REVIEW_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    private final JobApplicationTrackerMapper trackerMapper;
    private final BossService bossService;
    private final JobEvaluationMapper evaluationMapper;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private JobIntelLogMapper intelLogMapper;

    @Autowired(required = false)
    private PlatformCommSnapshotMapper snapshotMapper;

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    public void setSnapshotMapper(PlatformCommSnapshotMapper snapshotMapper) {
        this.snapshotMapper = snapshotMapper;
    }

    private List<BossJobDataEntity> loadPlatformJobs(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.listScoringViews(p);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.listAllBossJobs() : Collections.emptyList();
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

    @Autowired
    public ApplicationTrackerService(
            JobApplicationTrackerMapper trackerMapper,
            @Autowired(required = false) BossService bossService,
            @Autowired(required = false) JobEvaluationMapper evaluationMapper
    ) {
        this.trackerMapper = trackerMapper;
        this.bossService = bossService;
        this.evaluationMapper = evaluationMapper;
    }

    /**
     * 单岗成功投递/打招呼后自动入轨 APPLIED；若该岗已在追踪漏斗中，绝不回退或覆盖用户推进后的阶段与笔记。
     */
    public ApplicationTrackerDto ensureAppliedForBossJob(BossJobDataEntity job) {
        return ensureAppliedForJob(ScoringModels.PLATFORM_BOSS, job);
    }

    public ApplicationTrackerDto ensureAppliedForBossJob(BossJobDataEntity job, String resumeSentStatus) {
        return ensureAppliedForJob(ScoringModels.PLATFORM_BOSS, job, LocalDateTime.now(), resumeSentStatus);
    }

    public ApplicationTrackerDto ensureAppliedForJob(String platform, BossJobDataEntity job) {
        return ensureAppliedForJob(platform, job, LocalDateTime.now(), null);
    }

    public ApplicationTrackerDto ensureAppliedForJob(String platform, BossJobDataEntity job, LocalDateTime appliedAt) {
        return ensureAppliedForJob(platform, job, appliedAt, null);
    }

    public ApplicationTrackerDto ensureAppliedForJob(
            String platform,
            BossJobDataEntity job,
            LocalDateTime appliedAt,
            String rawResumeSentStatus
    ) {
        if (trackerMapper == null || job == null) return null;
        String p = ScoringModels.normalizePlatform(platform);
        String jobKey = BossService.buildBossJobKey(job);
        if (jobKey.isBlank()) return null;
        String resolvedResumeStatus = normalizeResumeSentStatus(rawResumeSentStatus);
        if (resolvedResumeStatus == null) {
            resolvedResumeStatus = defaultResumeSentStatusForPlatform(p);
        }
        final String effectiveResumeStatus = resolvedResumeStatus;

        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    JobApplicationTrackerEntity existing = findEntity(p, jobKey);
                    if (existing != null) {
                        if (existing.getRemovedAt() != null) return null;
                        if (effectiveResumeStatus != null
                                && resumeSentRank(effectiveResumeStatus) > resumeSentRank(existing.getResumeSentStatus())) {
                            LocalDateTime now = LocalDateTime.now();
                            trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                                    .eq("id", existing.getId())
                                    .set("resume_sent_status", effectiveResumeStatus)
                                    .set("updated_at", now));
                            existing.setResumeSentStatus(effectiveResumeStatus);
                            existing.setUpdatedAt(now);
                        }
                        return toDto(existing, job.getSalary(), false);
                    }
                    LocalDateTime now = LocalDateTime.now();
                    JobApplicationTrackerEntity entity = new JobApplicationTrackerEntity();
                    entity.setPlatform(p);
                    entity.setJobKey(jobKey);
                    entity.setSourceRowId(job.getId());
                    entity.setCompanyName(job.getCompanyName());
                    entity.setJobName(job.getJobName());
                    entity.setStage(STAGE_APPLIED);
                    entity.setResumeSentStatus(effectiveResumeStatus);
                    entity.setManualStageLocked(0);
                    entity.setStageUpdatedSource(SOURCE_DELIVERY);
                    entity.setAppliedAt(appliedAt);
                    entity.setStageUpdatedAt(now);
                    entity.setCreatedAt(now);
                    entity.setUpdatedAt(now);
                    trackerMapper.insert(entity);
                    return toDto(entity, job.getSalary(), false);
                }
        );
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            int created = syncDeliveredAllPlatformsToTracker();
            if (created > 0) log.info("启动时补录 {} 条跨平台投递跟进", created);
        } catch (RuntimeException ex) {
            log.warn("启动时补录投递跟进失败", ex);
        }
    }

    public int syncDeliveredAllPlatformsToTracker() {
        List<String> platforms = adapterRegistry != null
                ? adapterRegistry.listAllAdapters().stream().map(PlatformJobAdapter::platform).toList()
                : List.of(ScoringModels.PLATFORM_BOSS);
        int total = 0;
        for (String p : platforms) {
            total += syncDeliveredJobsToTracker(p);
        }
        return total;
    }

    /** 补录没有跟进记录的已投递岗位，已移出的岗位同样有记录。 */
    public int syncDeliveredBossJobsToTracker() {
        return syncDeliveredJobsToTracker(ScoringModels.PLATFORM_BOSS);
    }

    public int syncDeliveredJobsToTracker(String platform) {
        if (trackerMapper == null) return 0;
        String p = ScoringModels.normalizePlatform(platform);
        List<BossJobDataEntity> allJobs = MarketInsightService.deduplicateByJobKey(loadPlatformJobs(p));
        List<BossJobDataEntity> delivered = allJobs.stream()
                .filter(j -> j != null && "已投递".equals(j.getDeliveryStatus()))
                .toList();
        if (delivered.isEmpty()) return 0;

        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    List<JobApplicationTrackerEntity> existingRows = trackerMapper.selectList(
                            new QueryWrapper<JobApplicationTrackerEntity>().eq("platform", p));
                    Set<String> existingKeys = new HashSet<>();
                    for (JobApplicationTrackerEntity row : existingRows) {
                        if (row.getJobKey() != null) existingKeys.add(row.getJobKey());
                    }
                    int created = 0;
                    LocalDateTime now = LocalDateTime.now();
                    for (BossJobDataEntity job : delivered) {
                        String jk = BossService.buildBossJobKey(job);
                        if (jk.isBlank() || !existingKeys.add(jk)) continue;
                        LocalDateTime appliedAt = job.getUpdatedAt() != null ? job.getUpdatedAt() : now;
                        JobApplicationTrackerEntity entity = new JobApplicationTrackerEntity();
                        entity.setPlatform(p);
                        entity.setJobKey(jk);
                        entity.setSourceRowId(job.getId());
                        entity.setCompanyName(job.getCompanyName());
                        entity.setJobName(job.getJobName());
                        entity.setStage(STAGE_APPLIED);
                        entity.setResumeSentStatus(defaultResumeSentStatusForPlatform(p));
                        entity.setManualStageLocked(0);
                        entity.setStageUpdatedSource(SOURCE_DELIVERY);
                        entity.setAppliedAt(appliedAt);
                        entity.setStageUpdatedAt(appliedAt);
                        entity.setCreatedAt(now);
                        entity.setUpdatedAt(now);
                        trackerMapper.insert(entity);
                        created++;
                    }
                    return created;
                }
        );
    }

    /**
     * 新增或更新某个岗位的投递漏斗状态与面试/谈薪/复盘记录。
     */
    public ApplicationTrackerDto upsertBossJobTracker(
            Long jobId,
            String rawStage,
            String rawInterviewRound,
            String rawNextActionAt,
            String rawSalaryNotes,
            String rawUserNotes
    ) {
        return upsertJobTracker(ScoringModels.PLATFORM_BOSS, jobId, rawStage, rawInterviewRound, rawNextActionAt, rawSalaryNotes, rawUserNotes);
    }

    public ApplicationTrackerDto upsertJobTracker(
            String platform,
            Long jobId,
            String rawStage,
            String rawInterviewRound,
            String rawNextActionAt,
            String rawSalaryNotes,
            String rawUserNotes
    ) {
        return upsertJobTracker(platform, jobId, rawStage, rawInterviewRound, rawNextActionAt, rawSalaryNotes, rawUserNotes, true);
    }

    public ApplicationTrackerDto upsertJobTracker(
            String platform,
            Long jobId,
            String rawStage,
            String rawInterviewRound,
            String rawNextActionAt,
            String rawSalaryNotes,
            String rawUserNotes,
            boolean allowResurrect
    ) {
        return upsertJobTracker(platform, jobId, rawStage, rawInterviewRound, rawNextActionAt,
                rawSalaryNotes, rawUserNotes, allowResurrect, null);
    }

    public ApplicationTrackerDto upsertJobTracker(
            String platform,
            Long jobId,
            String rawStage,
            String rawInterviewRound,
            String rawNextActionAt,
            String rawSalaryNotes,
            String rawUserNotes,
            boolean allowResurrect,
            String rawResumeSentStatus
    ) {
        return upsertJobTracker(platform, jobId, rawStage, rawInterviewRound, rawNextActionAt,
                rawSalaryNotes, rawUserNotes, allowResurrect, rawResumeSentStatus, false);
    }

    public ApplicationTrackerDto upsertJobTracker(
            String platform,
            Long jobId,
            String rawStage,
            String rawInterviewRound,
            String rawNextActionAt,
            String rawSalaryNotes,
            String rawUserNotes,
            boolean allowResurrect,
            String rawResumeSentStatus,
            boolean unlockStage
    ) {
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = requireTrackerJob(p, jobId);
        String jobKey = BossService.buildBossJobKey(job);
        String requestedStage = normalizeStage(rawStage);
        if (rawStage != null && requestedStage == null) {
            throw new IllegalArgumentException("无效的跟进阶段，支持：" + String.join("/", VALID_STAGES));
        }
        boolean updateResumeSent = rawResumeSentStatus != null;
        String requestedResumeSent = null;
        if (updateResumeSent && !rawResumeSentStatus.isBlank()) {
            requestedResumeSent = normalizeResumeSentStatus(rawResumeSentStatus);
            if (requestedResumeSent == null) {
                throw new IllegalArgumentException("无效的简历发送状态，支持：" + String.join("/", VALID_RESUME_SENT_STATUSES));
            }
        }
        final String finalRequestedResumeSent = requestedResumeSent;

        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackerWriteLock,
                () -> {
                    LocalDateTime now = LocalDateTime.now();
                    JobApplicationTrackerEntity existing = findEntity(p, jobKey);
                    if (existing != null && existing.getRemovedAt() != null && !allowResurrect) {
                        throw new RemovedTrackerException();
                    }
                    boolean hasAnyFieldPayload = rawInterviewRound != null || rawNextActionAt != null
                            || rawSalaryNotes != null || rawUserNotes != null || updateResumeSent;
                    String stage = requestedStage != null
                            ? requestedStage
                            : (existing != null ? existing.getStage() : (hasAnyFieldPayload && !unlockStage ? STAGE_APPLIED : null));
                    if (stage == null) {
                        throw new IllegalArgumentException("请选择跟进阶段");
                    }
                    String interviewRound = existing != null && rawInterviewRound == null ? existing.getInterviewRound() : clampNullable(rawInterviewRound, 60);
                    String nextActionAt = existing != null && rawNextActionAt == null ? existing.getNextActionAt() : clampNullable(rawNextActionAt, 40);
                    String salaryNotes = existing != null && rawSalaryNotes == null ? existing.getSalaryNotes() : clampNullable(rawSalaryNotes, 300);
                    String userNotes = existing != null && rawUserNotes == null ? existing.getUserNotes() : clampNullable(rawUserNotes, 2000);
                    String resumeSent = updateResumeSent
                            ? finalRequestedResumeSent
                            : (existing != null ? existing.getResumeSentStatus() : defaultResumeSentStatusForPlatform(p));
                    boolean scheduledAtSubmitted = rawNextActionAt != null && parseFlexibleDateTime(nextActionAt) != null;
                    if (existing == null) {
                        JobApplicationTrackerEntity entity = newTracker(p, jobKey, job, stage, now);
                        entity.setResumeSentStatus(resumeSent);
                        entity.setInterviewRound(interviewRound);
                        entity.setNextActionAt(nextActionAt);
                        entity.setSalaryNotes(salaryNotes);
                        entity.setUserNotes(userNotes);
                        boolean shouldLock = !unlockStage && requestedStage != null && !STAGE_APPLIED.equals(stage);
                        entity.setManualStageLocked(shouldLock ? 1 : 0);
                        entity.setStageUpdatedSource(SOURCE_MANUAL);
                        trackerMapper.insert(entity);
                        if (shouldLock || scheduledAtSubmitted) {
                            ackExistingInterviewSnapshots(p, jobKey, now);
                        }
                        return toDto(entity, job.getSalary(), false);
                    }

                    boolean manualStageChanged = requestedStage != null && !stage.equals(existing.getStage());
                    boolean stageChanged = existing.getRemovedAt() != null || manualStageChanged;
                    LocalDateTime stageUpdatedAt = stageChanged ? now : existing.getStageUpdatedAt();
                    int nextManualLocked = manualStageChanged
                            ? 1
                            : (unlockStage ? 0 : (isManualStageLocked(existing) ? 1 : 0));
                    String nextStageSource = manualStageChanged ? SOURCE_MANUAL : existing.getStageUpdatedSource();
                    trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                            .eq("id", existing.getId())
                            .set("source_row_id", job.getId())
                            .set("company_name", job.getCompanyName())
                            .set("job_name", job.getJobName())
                            .set("stage", stage)
                            .set("resume_sent_status", resumeSent)
                            .set("interview_round", interviewRound)
                            .set("next_action_at", nextActionAt)
                            .set("salary_notes", salaryNotes)
                            .set("user_notes", userNotes)
                            .set("removed_at", null)
                            .set("manual_stage_locked", nextManualLocked)
                            .set("stage_updated_source", nextStageSource)
                            .set("stage_updated_at", stageUpdatedAt)
                            .set("updated_at", now));
                    if (manualStageChanged || scheduledAtSubmitted) {
                        ackExistingInterviewSnapshots(p, jobKey, now);
                    }

                    existing.setSourceRowId(job.getId());
                    existing.setCompanyName(job.getCompanyName());
                    existing.setJobName(job.getJobName());
                    existing.setStage(stage);
                    existing.setResumeSentStatus(resumeSent);
                    existing.setInterviewRound(interviewRound);
                    existing.setNextActionAt(nextActionAt);
                    existing.setSalaryNotes(salaryNotes);
                    existing.setUserNotes(userNotes);
                    existing.setRemovedAt(null);
                    existing.setManualStageLocked(nextManualLocked);
                    existing.setStageUpdatedSource(nextStageSource);
                    existing.setStageUpdatedAt(stageUpdatedAt);
                    existing.setUpdatedAt(now);
                    return toDto(existing, job.getSalary(), false);
                }
        );
    }

    public ApplicationTrackerDto joinJobTracker(String platform, Long jobId) {
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = requireTrackerJob(p, jobId);
        String jobKey = BossService.buildBossJobKey(job);
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeTrackerWriteLock, () -> {
            JobApplicationTrackerEntity existing = findEntity(p, jobKey);
            if (existing == null) {
                existing = newTracker(p, jobKey, job, STAGE_REPLIED, LocalDateTime.now());
                existing.setManualStageLocked(0);
                existing.setStageUpdatedSource(SOURCE_MANUAL);
                trackerMapper.insert(existing);
            } else if (existing.getRemovedAt() != null) {
                LocalDateTime now = LocalDateTime.now();
                trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                        .eq("id", existing.getId()).set("removed_at", null).set("updated_at", now));
                existing.setRemovedAt(null);
                existing.setUpdatedAt(now);
            }
            return toDto(existing, job.getSalary(), false);
        });
    }

    /**
     * 按平台与本地岗位 ID 保存「面试未通过经验总结」结构化复盘（若尚未入轨则自动以 REJECTED 入轨，不覆盖已有阶段锁定外的其他笔记）。
     */
    public ApplicationTrackerDto upsertRejectionReviewByJob(
            String platform,
            Long jobId,
            RejectionReviewDto rawReview
    ) {
        if (trackerMapper == null) {
            throw new IllegalStateException("投后追踪服务未初始化");
        }
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = requireTrackerJob(p, jobId);
        String jobKey = BossService.buildBossJobKey(job);
        LocalDateTime now = LocalDateTime.now();
        RejectionReviewDto normalized = sanitizeRejectionReview(rawReview, now);
        String serialized = normalized != null ? writeRejectionReviewJson(normalized) : null;

        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeTrackerWriteLock, () -> {
            JobApplicationTrackerEntity existing = findEntity(p, jobKey);
            if (existing == null) {
                existing = newTracker(p, jobKey, job, STAGE_REJECTED, now);
                existing.setManualStageLocked(1);
                existing.setStageUpdatedSource(SOURCE_MANUAL);
                existing.setRejectionReviewJson(serialized);
                trackerMapper.insert(existing);
                return toDto(existing, job.getSalary(), false);
            }
            if (existing.getRemovedAt() != null) {
                throw new RemovedTrackerException();
            }
            trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                    .eq("id", existing.getId())
                    .set("rejection_review_json", serialized)
                    .set("updated_at", now));
            existing.setRejectionReviewJson(serialized);
            existing.setUpdatedAt(now);
            return toDto(existing, job.getSalary(), false);
        });
    }

    /**
     * 按跟进记录 ID 保存「面试未通过经验总结」（同时支持库内与库外沟通同步岗位）。
     */
    public ApplicationTrackerDto upsertRejectionReviewByTrackerId(
            Long trackerId,
            RejectionReviewDto rawReview
    ) {
        if (trackerMapper == null) {
            throw new IllegalStateException("投后追踪服务未初始化");
        }
        if (trackerId == null || trackerId <= 0) {
            throw new IllegalArgumentException("请提供有效的跟进记录 ID");
        }
        LocalDateTime now = LocalDateTime.now();
        RejectionReviewDto normalized = sanitizeRejectionReview(rawReview, now);
        String serialized = normalized != null ? writeRejectionReviewJson(normalized) : null;

        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeTrackerWriteLock, () -> {
            JobApplicationTrackerEntity existing = trackerMapper.selectById(trackerId);
            if (existing == null) {
                throw new IllegalArgumentException("未找到对应的跟进记录");
            }
            if (existing.getRemovedAt() != null) {
                throw new RemovedTrackerException();
            }
            trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                    .eq("id", existing.getId())
                    .set("rejection_review_json", serialized)
                    .set("updated_at", now));
            existing.setRejectionReviewJson(serialized);
            existing.setUpdatedAt(now);
            return toDto(existing, null, false);
        });
    }

    public static String normalizeStoppedRound(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return VALID_STOPPED_ROUNDS.contains(upper) ? upper : "OTHER";
    }

    public static String stoppedRoundLabel(String stoppedRound) {
        if (stoppedRound == null || stoppedRound.isBlank()) return null;
        return switch (stoppedRound.trim().toUpperCase(Locale.ROOT)) {
            case "SCREENING" -> "简历初筛";
            case "WRITTEN_TEST" -> "笔试 / 测评";
            case "ROUND_1" -> "一面（业务 / 专业面）";
            case "ROUND_2" -> "二面 / 复试";
            case "FINAL" -> "终面 / 总监面";
            case "HR_SALARY" -> "HR 面 / 谈薪阶段";
            case "GHOSTED" -> "面试后无回音";
            default -> "其他阶段";
        };
    }

    public static RejectionReviewDto sanitizeRejectionReview(RejectionReviewDto raw, LocalDateTime now) {
        if (raw == null) return null;
        String stoppedRound = normalizeStoppedRound(raw.getStoppedRound());
        List<String> cleanTags = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        if (raw.getReasonTags() != null) {
            for (String tag : raw.getReasonTags()) {
                String cleaned = clampNullable(tag, 32);
                if (cleaned != null && seen.add(cleaned.toLowerCase(Locale.ROOT))) {
                    cleanTags.add(cleaned);
                    if (cleanTags.size() >= 8) break;
                }
            }
        }
        String questions = clampNullable(raw.getStumbledQuestions(), 1500);
        String reflection = clampNullable(raw.getReflectionSummary(), 1500);
        RejectionReviewDto dto = RejectionReviewDto.builder()
                .stoppedRound(stoppedRound)
                .stoppedRoundLabel(stoppedRoundLabel(stoppedRound))
                .reasonTags(cleanTags)
                .stumbledQuestions(questions)
                .reflectionSummary(reflection)
                .updatedAt(now != null ? now.format(REVIEW_TS_FMT) : raw.getUpdatedAt())
                .build();
        return dto.hasContent() ? dto : null;
    }

    public static RejectionReviewDto parseRejectionReview(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            RejectionReviewDto dto = TRACKER_JSON.readValue(json, RejectionReviewDto.class);
            if (dto == null || !dto.hasContent()) return null;
            if (dto.getStoppedRound() != null && (dto.getStoppedRoundLabel() == null || dto.getStoppedRoundLabel().isBlank())) {
                dto.setStoppedRoundLabel(stoppedRoundLabel(dto.getStoppedRound()));
            }
            if (dto.getReasonTags() == null) {
                dto.setReasonTags(new ArrayList<>());
            }
            return dto;
        } catch (Exception e) {
            return null;
        }
    }

    private static String writeRejectionReviewJson(RejectionReviewDto dto) {
        try {
            return TRACKER_JSON.writeValueAsString(dto);
        } catch (Exception e) {
            throw new IllegalStateException("序列化复盘内容失败", e);
        }
    }

    private BossJobDataEntity requireTrackerJob(String platform, Long jobId) {
        if (jobId == null) throw new IllegalArgumentException("请提供有效的岗位 ID");
        BossJobDataEntity job = loadPlatformJobById(platform, jobId);
        if (job == null) {
            throw new IllegalArgumentException("未找到对应" + ScoringModels.platformLabel(platform) + "岗位（ID=" + jobId + "）");
        }
        if (BossService.buildBossJobKey(job).isBlank()) throw new IllegalArgumentException("该岗位缺少有效标识");
        return job;
    }

    private void primeTrackerWriteLock() {
        trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>().setSql("id = id").apply("1 = 0"));
    }

    private static JobApplicationTrackerEntity newTracker(String platform, String jobKey, BossJobDataEntity job, String stage, LocalDateTime now) {
        var tracker = new JobApplicationTrackerEntity();
        tracker.setPlatform(platform);
        tracker.setJobKey(jobKey);
        tracker.setSourceRowId(job.getId());
        tracker.setCompanyName(job.getCompanyName());
        tracker.setJobName(job.getJobName());
        tracker.setStage(stage);
        tracker.setResumeSentStatus(defaultResumeSentStatusForPlatform(platform));
        tracker.setManualStageLocked(0);
        tracker.setAppliedAt("已投递".equals(job.getDeliveryStatus()) && job.getUpdatedAt() != null ? job.getUpdatedAt() : now);
        tracker.setStageUpdatedAt(now);
        tracker.setCreatedAt(now);
        tracker.setUpdatedAt(now);
        return tracker;
    }

    public static final class RemovedTrackerException extends IllegalStateException {
        private RemovedTrackerException() {
            super("该岗位已移出跟进，请重新加入后再更新");
        }
    }

    /**
     * 将岗位移出投后追踪列表（不改动原始岗位表的投递记录）。
     */
    public boolean removeBossJobTracker(Long jobId) {
        return removeJobTracker(ScoringModels.PLATFORM_BOSS, jobId);
    }

    public boolean removeJobTracker(String platform, Long jobId) {
        if (trackerMapper == null || jobId == null) return false;
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = loadPlatformJobById(p, jobId);
        if (job == null) return false;
        String jobKey = BossService.buildBossJobKey(job);
        if (jobKey.isBlank()) return false;
        LocalDateTime now = LocalDateTime.now();
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                        .eq("platform", p)
                        .eq("job_key", jobKey)
                        .isNull("removed_at")
                        .set("removed_at", now)
                        .set("updated_at", now)) > 0
        );
    }

    public enum UndoTrackerOutcome {
        DELETED,
        PRESERVED_HAS_PROGRESS,
        NOT_FOUND
    }

    /**
     * 判断跟进记录是否已经包含用户的实质性进展、笔记或已确认/待核对的简历发送记录，
     * 避免撤销投递标记时意外丢失珍贵的面试记录或 Boss/猎聘 简历投送状态。
     * 注意：智联 / 51job / 央国企 / 外聘网创建默认记录时自带 RESUME_SENT，仅先沟通型平台（Boss / 猎聘）将简历状态视作独立进展。
     */
    static boolean hasSubstantiveProgress(JobApplicationTrackerEntity entity) {
        if (entity == null) return false;
        String stage = normalizeStage(entity.getStage());
        if (stage != null && !STAGE_APPLIED.equals(stage)) {
            return true;
        }
        String resumeStatus = normalizeResumeSentStatus(entity.getResumeSentStatus());
        if (isChatFirstPlatform(entity.getPlatform())
                && (RESUME_UNCONFIRMED.equals(resumeStatus)
                    || RESUME_IMAGE_SENT.equals(resumeStatus)
                    || RESUME_SENT.equals(resumeStatus))) {
            return true;
        }
        return (entity.getInterviewRound() != null && !entity.getInterviewRound().isBlank())
                || (entity.getNextActionAt() != null && !entity.getNextActionAt().isBlank())
                || (entity.getSalaryNotes() != null && !entity.getSalaryNotes().isBlank())
                || (entity.getUserNotes() != null && !entity.getUserNotes().isBlank())
                || hasRejectionReview(entity);
    }

    private static boolean hasRejectionReview(JobApplicationTrackerEntity entity) {
        return entity.getRejectionReviewJson() != null && !entity.getRejectionReviewJson().isBlank();
    }

    /**
     * 撤销误触「已打招呼 / 已投递」标记时安全处理对应跟进记录：
     * - 仅对处于初始 {@code APPLIED} 阶段、无任何面试轮次/时间/谈薪/复盘笔记且无情报日志的“纯误触空记录”执行物理删除
     *   （不写 {@code removed_at} 墓碑，确保用户后续重新标记或真正投递时能恢复入轨）；
     * - 若该岗位已有实质性面试进展、跟进笔记或情报档案，则完整保留投后记录并返回 {@link UndoTrackerOutcome#PRESERVED_HAS_PROGRESS}。
     */
    public UndoTrackerOutcome cleanupTrackerForDeliveryUndo(String platform, Long jobId) {
        if (trackerMapper == null || jobId == null) return UndoTrackerOutcome.NOT_FOUND;
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = loadPlatformJobById(p, jobId);
        if (job == null) return UndoTrackerOutcome.NOT_FOUND;
        String jobKey = BossService.buildBossJobKey(job);
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    QueryWrapper<JobApplicationTrackerEntity> qw = new QueryWrapper<JobApplicationTrackerEntity>()
                            .eq("platform", p)
                            .isNull("removed_at");
                    if (!jobKey.isBlank()) {
                        qw.eq("job_key", jobKey);
                    } else {
                        qw.eq("source_row_id", jobId);
                    }
                    JobApplicationTrackerEntity existing = trackerMapper.selectOne(qw);
                    if (existing == null) {
                        return UndoTrackerOutcome.NOT_FOUND;
                    }
                    if (hasSubstantiveProgress(existing)) {
                        return UndoTrackerOutcome.PRESERVED_HAS_PROGRESS;
                    }
                    if (intelLogMapper != null && !jobKey.isBlank()) {
                        Long intelCount = intelLogMapper.selectCount(new QueryWrapper<JobIntelLogEntity>()
                                .eq("platform", p)
                                .eq("job_key", jobKey));
                        if (intelCount != null && intelCount > 0) {
                            return UndoTrackerOutcome.PRESERVED_HAS_PROGRESS;
                        }
                    }
                    return trackerMapper.deleteById(existing.getId()) > 0
                            ? UndoTrackerOutcome.DELETED
                            : UndoTrackerOutcome.NOT_FOUND;
                }
        );
    }

    public boolean deleteTrackerForDeliveryUndo(String platform, Long jobId) {
        return cleanupTrackerForDeliveryUndo(platform, jobId) == UndoTrackerOutcome.DELETED;
    }

    public enum OneWayAdvanceOutcome {
        CREATED,
        ADVANCED,
        ALREADY_TRACKED_UNCHANGED,
        REMOVED_BY_USER,
        NOT_TRACKED
    }

    /**
     * 跨平台进展同步专用的严格单向推进：
     * - 仅允许沿 APPLIED(1) -> REPLIED(2) -> INTERVIEW_SCHEDULED(3) 单向向前，绝不倒退已人工推进的阶段；
     * - 绝不覆盖用户手动锁定阶段（manual_stage_locked = 1）或 REJECTED / WITHDRAWN；
     * - 绝不自动复活用户已主动移出（removed_at != null）的记录；
     * - 未入跟进的本地岗位，仅在 allowAutoCreate = true（即已回复 / 邀面试）时自动建轨。
     */
    public OneWayAdvanceOutcome advanceTrackerOneWay(
            String platform,
            BossJobDataEntity job,
            String rawTargetStage,
            boolean allowAutoCreate,
            LocalDateTime activityAt
    ) {
        if (trackerMapper == null || job == null) return OneWayAdvanceOutcome.NOT_TRACKED;
        String p = ScoringModels.normalizePlatform(platform);
        String jobKey = BossService.buildBossJobKey(job);
        String targetStage = normalizeStage(rawTargetStage);
        if (jobKey.isBlank()) return OneWayAdvanceOutcome.NOT_TRACKED;
        if (targetStage == null) return advanceExistingTrackerOneWay(p, jobKey, null, activityAt);

        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackerWriteLock,
                () -> {
                    LocalDateTime now = LocalDateTime.now();
                    JobApplicationTrackerEntity existing = findEntity(p, jobKey);
                    if (existing != null) {
                        if (existing.getRemovedAt() != null) {
                            return OneWayAdvanceOutcome.REMOVED_BY_USER;
                        }
                        if (isManualStageLocked(existing)) {
                            return OneWayAdvanceOutcome.ALREADY_TRACKED_UNCHANGED;
                        }
                        int curRank = stageProgressRank(existing.getStage());
                        int nextRank = stageProgressRank(targetStage);
                        if (curRank > 0 && nextRank > curRank) {
                            LocalDateTime stageTs = activityAt != null && !activityAt.isAfter(now) ? activityAt : now;
                            trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                                    .eq("id", existing.getId())
                                    .set("stage", targetStage)
                                    .set("stage_updated_source", SOURCE_AUTO_SYNC)
                                    .set("stage_updated_at", stageTs)
                                    .set("updated_at", now));
                            return OneWayAdvanceOutcome.ADVANCED;
                        }
                        return OneWayAdvanceOutcome.ALREADY_TRACKED_UNCHANGED;
                    }
                    if (!allowAutoCreate) {
                        return OneWayAdvanceOutcome.NOT_TRACKED;
                    }
                    JobApplicationTrackerEntity entity = newTracker(p, jobKey, job, targetStage, now);
                    entity.setManualStageLocked(0);
                    entity.setStageUpdatedSource(SOURCE_AUTO_SYNC);
                    if (activityAt != null && !activityAt.isAfter(now)) {
                        entity.setStageUpdatedAt(activityAt);
                    }
                    trackerMapper.insert(entity);
                    return OneWayAdvanceOutcome.CREATED;
                }
        );
    }

    /**
     * 对已按 (platform, jobKey) 建轨的记录（含手机库外已认领岗 comm:...）执行严格单向推进；
     * 绝不自动新建、绝不覆盖人工锁定阶段、绝不倒退已人工推进的阶段、绝不自动复活用户已主动移出的记录。
     */
    public OneWayAdvanceOutcome advanceExistingTrackerOneWay(
            String platform,
            String jobKey,
            String rawTargetStage,
            LocalDateTime activityAt
    ) {
        if (trackerMapper == null || jobKey == null || jobKey.isBlank()) return OneWayAdvanceOutcome.NOT_TRACKED;
        String p = ScoringModels.normalizePlatform(platform);
        String targetStage = normalizeStage(rawTargetStage);
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackerWriteLock,
                () -> {
                    LocalDateTime now = LocalDateTime.now();
                    JobApplicationTrackerEntity existing = findEntity(p, jobKey.trim());
                    if (existing == null) {
                        return OneWayAdvanceOutcome.NOT_TRACKED;
                    }
                    if (existing.getRemovedAt() != null) {
                        return OneWayAdvanceOutcome.REMOVED_BY_USER;
                    }
                    if (isManualStageLocked(existing)) {
                        return OneWayAdvanceOutcome.ALREADY_TRACKED_UNCHANGED;
                    }
                    int curRank = stageProgressRank(existing.getStage());
                    int nextRank = targetStage != null ? stageProgressRank(targetStage) : 0;
                    if (curRank > 0 && nextRank > curRank) {
                        LocalDateTime stageTs = activityAt != null && !activityAt.isAfter(now) ? activityAt : now;
                        trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                                .eq("id", existing.getId())
                                .set("stage", targetStage)
                                .set("stage_updated_source", SOURCE_AUTO_SYNC)
                                .set("stage_updated_at", stageTs)
                                .set("updated_at", now));
                        return OneWayAdvanceOutcome.ADVANCED;
                    }
                    return OneWayAdvanceOutcome.ALREADY_TRACKED_UNCHANGED;
                }
        );
    }

    /**
     * 安全纠偏因历史文本误判被自动推成「已约面」的跟进记录：
     * 严格要求同时满足：未移出、当前为 INTERVIEW_SCHEDULED、未人工锁定、无任何面试轮次或时间排期，
     * 且来源明确为 AUTO_SYNC，或为旧版存量自动推进记录（stage_updated_source 为空且 stage_updated_at 与旧误标快照时间一致）。
     * 来源无法确证的历史记录保持不动，避免误伤用户手动标记的真实面试。
     */
    public boolean healAutoFalseInterviewStage(
            String platform,
            String jobKey,
            String rawHealedStage,
            LocalDateTime legacySnapshotActivityAt,
            LocalDateTime nextActivityAt
    ) {
        if (trackerMapper == null || jobKey == null || jobKey.isBlank()) return false;
        String p = ScoringModels.normalizePlatform(platform);
        String key = jobKey.trim();
        String healedStage = normalizeStage(rawHealedStage);
        if (!STAGE_REPLIED.equals(healedStage) && !STAGE_APPLIED.equals(healedStage)) {
            return false;
        }
        // 快速只读预检：绝大多数已跟踪岗位并非 INTERVIEW_SCHEDULED，直接返回避免每轮同步额外占用写事务锁
        JobApplicationTrackerEntity preCheck = findEntity(p, key);
        if (preCheck == null || preCheck.getRemovedAt() != null
                || !STAGE_INTERVIEW_SCHEDULED.equals(normalizeStage(preCheck.getStage()))
                || isManualStageLocked(preCheck)) {
            return false;
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackerWriteLock,
                () -> {
                    JobApplicationTrackerEntity existing = findEntity(p, key);
                    if (existing == null || existing.getRemovedAt() != null) return false;
                    if (!STAGE_INTERVIEW_SCHEDULED.equals(normalizeStage(existing.getStage()))) return false;
                    if (isManualStageLocked(existing)) return false;
                    if (existing.getInterviewRound() != null && !existing.getInterviewRound().isBlank()) return false;
                    if (existing.getNextActionAt() != null && !existing.getNextActionAt().isBlank()) return false;

                    String source = existing.getStageUpdatedSource();
                    boolean confirmedAuto = SOURCE_AUTO_SYNC.equals(source)
                            || (source == null
                            && legacySnapshotActivityAt != null
                            && legacySnapshotActivityAt.equals(existing.getStageUpdatedAt()));
                    if (!confirmedAuto) return false;

                    LocalDateTime now = LocalDateTime.now();
                    LocalDateTime stageTs = nextActivityAt != null && !nextActivityAt.isAfter(now) ? nextActivityAt : now;
                    return trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                            .eq("id", existing.getId())
                            .set("stage", healedStage)
                            .set("stage_updated_source", SOURCE_AUTO_SYNC)
                            .set("stage_updated_at", stageTs)
                            .set("updated_at", now)) > 0;
                }
        );
    }

    private void ackExistingInterviewSnapshots(String platform, String jobKey, LocalDateTime now) {
        if (snapshotMapper == null || jobKey == null || jobKey.isBlank()) return;
        snapshotMapper.update(null, new UpdateWrapper<PlatformCommSnapshotEntity>()
                .eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("matched_job_key", jobKey.trim())
                .eq("comm_status", PlatformCommSyncService.COMM_INTERVIEW_INVITED)
                .set("invite_acked", 1)
                .set("updated_at", now));
    }
    /**
     * 认领平台待认领记录（库外手机直投/沟通岗）进入「面试与 Offer」主跟进列表。
     */
    public ApplicationTrackerDto upsertOffDbTracker(
            String platform,
            String jobKey,
            String companyName,
            String jobName,
            String rawStage
    ) {
        return claimTracker(platform, jobKey, null, companyName, jobName, null, rawStage);
    }

    ApplicationTrackerDto claimLocalTracker(String platform, Long rowId, String rawStage) {
        BossJobDataEntity job = requireTrackerJob(platform, rowId);
        return claimTracker(platform, BossService.buildBossJobKey(job), rowId,
                job.getCompanyName(), job.getJobName(), job.getSalary(), rawStage);
    }

    private ApplicationTrackerDto claimTracker(
            String platform, String jobKey, Long rowId, String companyName, String jobName, String salary, String rawStage
    ) {
        if (trackerMapper == null) throw new IllegalStateException("投后追踪服务未初始化");
        String p = ScoringModels.normalizePlatform(platform);
        if (jobKey == null || jobKey.isBlank()) throw new IllegalArgumentException("缺少有效的外部会话标识");
        String targetStage = normalizeStage(rawStage);
        if (targetStage == null) targetStage = STAGE_APPLIED;
        final String safeStage = targetStage;
        final String safeCompany = clampNullable(companyName, 160);
        final String safeJob = clampNullable(jobName, 160);

        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackerWriteLock,
                () -> {
                    LocalDateTime now = LocalDateTime.now();
                    JobApplicationTrackerEntity existing = findEntity(p, jobKey);
                    if (existing == null) {
                        JobApplicationTrackerEntity entity = new JobApplicationTrackerEntity();
                        entity.setPlatform(p);
                        entity.setJobKey(jobKey);
                        entity.setSourceRowId(rowId);
                        entity.setCompanyName(safeCompany != null ? safeCompany : "未知公司");
                        entity.setJobName(safeJob != null ? safeJob : "平台沟通岗位");
                        entity.setStage(safeStage);
                        entity.setResumeSentStatus(defaultResumeSentStatusForPlatform(p));
                        entity.setManualStageLocked(0);
                        entity.setStageUpdatedSource(SOURCE_CLAIM);
                        entity.setAppliedAt(now);
                        entity.setStageUpdatedAt(now);
                        entity.setCreatedAt(now);
                        entity.setUpdatedAt(now);
                        trackerMapper.insert(entity);
                        return toDto(entity, salary, false);
                    }
                    String finalStage = existing.getStage();
                    boolean locked = isManualStageLocked(existing);
                    if (!locked) {
                        int curRank = stageProgressRank(existing.getStage());
                        int nextRank = stageProgressRank(safeStage);
                        if (curRank > 0 && nextRank > curRank) {
                            finalStage = safeStage;
                        }
                    }
                    boolean advancedOnClaim = !Objects.equals(finalStage, existing.getStage());
                    LocalDateTime stageTs = advancedOnClaim ? now : existing.getStageUpdatedAt();
                    String nextSource = advancedOnClaim ? SOURCE_CLAIM : existing.getStageUpdatedSource();
                    trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                            .eq("id", existing.getId())
                            .set(rowId != null, "source_row_id", rowId)
                            .set(safeCompany != null, "company_name", safeCompany)
                            .set(safeJob != null, "job_name", safeJob)
                            .set("stage", finalStage)
                            .set("stage_updated_source", nextSource)
                            .set("removed_at", null)
                            .set("stage_updated_at", stageTs)
                            .set("updated_at", now));
                    if (safeCompany != null) existing.setCompanyName(safeCompany);
                    if (safeJob != null) existing.setJobName(safeJob);
                    if (rowId != null) existing.setSourceRowId(rowId);
                    existing.setStage(finalStage);
                    existing.setStageUpdatedSource(nextSource);
                    existing.setRemovedAt(null);
                    existing.setStageUpdatedAt(stageTs);
                    existing.setUpdatedAt(now);
                    return toDto(existing, salary, false);
                }
        );
    }

    /** 在快照的写事务中把库外跟进绑定到已核验的本地岗位。 */
    void bindCommTrackerToLocalJob(String platform, String commKey, String jobKey, Long rowId,
                                  String companyName, String jobName) {
        JobApplicationTrackerEntity claimed = findEntity(platform, commKey);
        if (claimed == null) return;
        JobApplicationTrackerEntity duplicate = findEntity(platform, jobKey);
        UpdateWrapper<JobApplicationTrackerEntity> update = new UpdateWrapper<JobApplicationTrackerEntity>()
                .eq("id", claimed.getId())
                .set("job_key", jobKey)
                .set("source_row_id", rowId)
                .set("company_name", companyName)
                .set("job_name", jobName)
                .set("updated_at", LocalDateTime.now());
        if (duplicate != null && !Objects.equals(claimed.getId(), duplicate.getId())) {
            boolean claimedLocked = isManualStageLocked(claimed);
            boolean duplicateLocked = isManualStageLocked(duplicate);
            boolean preferDuplicate;
            if (claimedLocked != duplicateLocked) {
                preferDuplicate = duplicateLocked;
            } else if (claimedLocked) {
                LocalDateTime cTs = claimed.getStageUpdatedAt();
                LocalDateTime dTs = duplicate.getStageUpdatedAt();
                preferDuplicate = dTs != null && (cTs == null || dTs.isAfter(cTs));
            } else {
                int claimedRank = stageProgressRank(claimed.getStage());
                int duplicateRank = stageProgressRank(duplicate.getStage());
                preferDuplicate = claimedRank > 0 && (duplicateRank < 0 || duplicateRank > claimedRank);
            }
            JobApplicationTrackerEntity winner = preferDuplicate ? duplicate : claimed;
            update.set("stage", winner.getStage());
            update.set("stage_updated_at", winner.getStageUpdatedAt());
            update.set("manual_stage_locked", (claimedLocked || duplicateLocked) ? 1 : 0);
            update.set("stage_updated_source", winner.getStageUpdatedSource());
            update.set("removed_at", claimed.getRemovedAt() == null || duplicate.getRemovedAt() == null
                    ? null : claimed.getRemovedAt());
            update.set("track_id", claimed.getTrackId() != null ? claimed.getTrackId() : duplicate.getTrackId());
            update.set("interview_round", mergeTrackerText(claimed.getInterviewRound(), duplicate.getInterviewRound(), " / "));
            update.set("next_action_at", claimed.getNextActionAt() != null ? claimed.getNextActionAt() : duplicate.getNextActionAt());
            update.set("salary_notes", mergeTrackerText(claimed.getSalaryNotes(), duplicate.getSalaryNotes(), "\n"));
            update.set("user_notes", mergeTrackerText(claimed.getUserNotes(), duplicate.getUserNotes(), "\n"));
            // 复盘是独立的结构化记录，认领侧为空时原样保留本地复盘及其更新时间。
            if (!hasRejectionReview(claimed) && hasRejectionReview(duplicate)) {
                update.set("rejection_review_json", duplicate.getRejectionReviewJson());
            }
            String mergedResumeSent = resumeSentRank(duplicate.getResumeSentStatus()) > resumeSentRank(claimed.getResumeSentStatus())
                    ? duplicate.getResumeSentStatus()
                    : claimed.getResumeSentStatus();
            if (mergedResumeSent != null) {
                update.set("resume_sent_status", mergedResumeSent);
            }
            trackerMapper.deleteById(duplicate.getId());
        }
        trackerMapper.update(null, update);
    }

    private static String mergeTrackerText(String first, String second, String separator) {
        if (first == null || first.isBlank()) return second;
        return second == null || second.isBlank() || first.equals(second) ? first : first + separator + second;
    }

    /**
     * 按跟进记录主键更新阶段与备注（同时兼容本地库岗位与库外认领岗位）。
     */
    public ApplicationTrackerDto updateTrackerById(
            Long trackerId,
            String rawStage,
            String rawInterviewRound,
            String rawNextActionAt,
            String rawSalaryNotes,
            String rawUserNotes
    ) {
        return updateTrackerById(trackerId, rawStage, rawInterviewRound, rawNextActionAt, rawSalaryNotes, rawUserNotes, null);
    }

    public ApplicationTrackerDto updateTrackerById(
            Long trackerId,
            String rawStage,
            String rawInterviewRound,
            String rawNextActionAt,
            String rawSalaryNotes,
            String rawUserNotes,
            String rawResumeSentStatus
    ) {
        return updateTrackerById(trackerId, rawStage, rawInterviewRound, rawNextActionAt,
                rawSalaryNotes, rawUserNotes, rawResumeSentStatus, false);
    }

    public ApplicationTrackerDto updateTrackerById(
            Long trackerId,
            String rawStage,
            String rawInterviewRound,
            String rawNextActionAt,
            String rawSalaryNotes,
            String rawUserNotes,
            String rawResumeSentStatus,
            boolean unlockStage
    ) {
        if (trackerMapper == null || trackerId == null) {
            throw new IllegalArgumentException("请提供有效的跟进记录 ID");
        }
        String requestedStage = normalizeStage(rawStage);
        if (rawStage != null && requestedStage == null) {
            throw new IllegalArgumentException("无效的跟进阶段，支持：" + String.join("/", VALID_STAGES));
        }
        boolean updateResumeSent = rawResumeSentStatus != null;
        String requestedResumeSent = null;
        if (updateResumeSent && !rawResumeSentStatus.isBlank()) {
            requestedResumeSent = normalizeResumeSentStatus(rawResumeSentStatus);
            if (requestedResumeSent == null) {
                throw new IllegalArgumentException("无效的简历发送状态，支持：" + String.join("/", VALID_RESUME_SENT_STATUSES));
            }
        }
        final String finalRequestedResumeSent = requestedResumeSent;
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackerWriteLock,
                () -> {
                    JobApplicationTrackerEntity existing = trackerMapper.selectById(trackerId);
                    if (existing == null) {
                        throw new IllegalArgumentException("未找到对应跟进记录");
                    }
                    if (existing.getRemovedAt() != null) {
                        throw new RemovedTrackerException();
                    }
                    LocalDateTime now = LocalDateTime.now();
                    String stage = requestedStage != null ? requestedStage : existing.getStage();
                    String interviewRound = rawInterviewRound == null ? existing.getInterviewRound() : clampNullable(rawInterviewRound, 60);
                    String nextActionAt = rawNextActionAt == null ? existing.getNextActionAt() : clampNullable(rawNextActionAt, 40);
                    String salaryNotes = rawSalaryNotes == null ? existing.getSalaryNotes() : clampNullable(rawSalaryNotes, 300);
                    String userNotes = rawUserNotes == null ? existing.getUserNotes() : clampNullable(rawUserNotes, 2000);
                    String resumeSent = updateResumeSent ? finalRequestedResumeSent : existing.getResumeSentStatus();
                    boolean manualStageChanged = requestedStage != null && !Objects.equals(stage, existing.getStage());
                    boolean scheduledAtSubmitted = rawNextActionAt != null && parseFlexibleDateTime(nextActionAt) != null;
                    LocalDateTime stageTs = manualStageChanged ? now : existing.getStageUpdatedAt();
                    int nextManualLocked = manualStageChanged
                            ? 1
                            : (unlockStage ? 0 : (isManualStageLocked(existing) ? 1 : 0));
                    String nextStageSource = manualStageChanged ? SOURCE_MANUAL : existing.getStageUpdatedSource();
                    trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                            .eq("id", trackerId)
                            .set("stage", stage)
                            .set("resume_sent_status", resumeSent)
                            .set("interview_round", interviewRound)
                            .set("next_action_at", nextActionAt)
                            .set("salary_notes", salaryNotes)
                            .set("user_notes", userNotes)
                            .set("manual_stage_locked", nextManualLocked)
                            .set("stage_updated_source", nextStageSource)
                            .set("stage_updated_at", stageTs)
                            .set("updated_at", now));
                    if (manualStageChanged || scheduledAtSubmitted) {
                        ackExistingInterviewSnapshots(existing.getPlatform(), existing.getJobKey(), now);
                    }
                    existing.setStage(stage);
                    existing.setResumeSentStatus(resumeSent);
                    existing.setInterviewRound(interviewRound);
                    existing.setNextActionAt(nextActionAt);
                    existing.setSalaryNotes(salaryNotes);
                    existing.setUserNotes(userNotes);
                    existing.setManualStageLocked(nextManualLocked);
                    existing.setStageUpdatedSource(nextStageSource);
                    existing.setStageUpdatedAt(stageTs);
                    existing.setUpdatedAt(now);
                    return toDto(existing, null, false);
                }
        );
    }

    /**
     * 按跟进记录主键移出「面试与 Offer」（兼容库外认领岗位）。
     */
    public boolean removeTrackerById(Long trackerId) {
        if (trackerMapper == null || trackerId == null) return false;
        LocalDateTime now = LocalDateTime.now();
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::primeTrackerWriteLock,
                () -> trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>()
                        .eq("id", trackerId)
                        .isNull("removed_at")
                        .set("removed_at", now)
                        .set("updated_at", now)) > 0
        );
    }

    /**
     * 返回当前处于活跃跟进状态（removed_at IS NULL）的全部 platform:jobKey 集合。
     */
    public Set<String> listActiveCompositeKeys() {
        if (trackerMapper == null) return Collections.emptySet();
        List<JobApplicationTrackerEntity> rows = trackerMapper.selectList(
                new QueryWrapper<JobApplicationTrackerEntity>()
                        .select("platform", "job_key")
                        .isNull("removed_at"));
        Set<String> out = new HashSet<>();
        for (JobApplicationTrackerEntity row : rows) {
            if (row != null && row.getJobKey() != null && !row.getJobKey().isBlank()) {
                out.add(ScoringModels.normalizePlatform(row.getPlatform()) + ":" + row.getJobKey().trim());
            }
        }
        return out;
    }

    public record InterviewHandleMarker(boolean terminal, LocalDateTime handledAt) {}

    public Set<String> listHandledInterviewInviteKeys() {
        return listHandledInterviewMarkers().keySet();
    }

    /**
     * 返回各岗位当前已处置面试的基准信息：
     * - OFFER / REJECTED / WITHDRAWN 为终态（不再提示新面试邀约）；
     * - INTERVIEW_SCHEDULED（已填可解析排期）与 INTERVIEWING 仅记录对应排期/推进时间，
     *   用于兼容旧库已排期静默，但不压制一面结束后或新一轮正式面试卡片触发的二面提醒。
     */
    public Map<String, InterviewHandleMarker> listHandledInterviewMarkers() {
        if (trackerMapper == null) return Collections.emptyMap();
        List<JobApplicationTrackerEntity> rows = trackerMapper.selectList(
                new QueryWrapper<JobApplicationTrackerEntity>()
                        .select("platform", "job_key", "stage", "next_action_at", "stage_updated_at")
                        .isNull("removed_at")
                        .in("stage", List.of(STAGE_INTERVIEW_SCHEDULED, STAGE_INTERVIEWING,
                                STAGE_OFFER, STAGE_REJECTED, STAGE_WITHDRAWN)));
        Map<String, InterviewHandleMarker> markers = new HashMap<>();
        for (JobApplicationTrackerEntity row : rows) {
            if (row == null || row.getJobKey() == null || row.getJobKey().isBlank()) continue;
            String key = ScoringModels.normalizePlatform(row.getPlatform()) + ":" + row.getJobKey().trim();
            String st = row.getStage();
            if (STAGE_OFFER.equals(st) || STAGE_REJECTED.equals(st) || STAGE_WITHDRAWN.equals(st)) {
                markers.put(key, new InterviewHandleMarker(true, null));
                continue;
            }
            LocalDateTime scheduled = parseFlexibleDateTime(row.getNextActionAt());
            if (STAGE_INTERVIEW_SCHEDULED.equals(st)) {
                if (scheduled == null) {
                    continue;
                }
                markers.put(key, new InterviewHandleMarker(false, scheduled));
                continue;
            }
            if (STAGE_INTERVIEWING.equals(st)) {
                LocalDateTime stageTs = row.getStageUpdatedAt();
                LocalDateTime base = scheduled != null && (stageTs == null || scheduled.isAfter(stageTs))
                        ? scheduled : stageTs;
                markers.put(key, new InterviewHandleMarker(false, base));
            }
        }
        return markers;
    }

    public static boolean isManualStageLocked(JobApplicationTrackerEntity entity) {
        return entity != null && Integer.valueOf(1).equals(entity.getManualStageLocked());
    }

    /**
     * 统计未来 withinHours 小时内已排期面试的数量（含过去 2 小时内的进行中面试），供侧边栏红点提醒使用。
     */
    public int countUpcomingInterviews(int withinHours) {
        if (trackerMapper == null) return 0;
        List<JobApplicationTrackerEntity> rows = trackerMapper.selectList(
                new QueryWrapper<JobApplicationTrackerEntity>()
                        .select("stage", "next_action_at")
                        .isNull("removed_at")
                        .in("stage", INTERVIEW_STAGES)
                        .isNotNull("next_action_at")
                        .ne("next_action_at", "")
        );
        if (rows == null || rows.isEmpty()) return 0;
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime lower = now.minusHours(2);
        LocalDateTime upper = now.plusHours(Math.max(1, withinHours));
        int count = 0;
        for (JobApplicationTrackerEntity row : rows) {
            LocalDateTime scheduled = parseFlexibleDateTime(row != null ? row.getNextActionAt() : null);
            if (scheduled != null && !scheduled.isBefore(lower) && !scheduled.isAfter(upper)) {
                count++;
            }
        }
        return count;
    }

    static LocalDateTime parseFlexibleDateTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String clean = raw.trim().replace('/', '-').replace('T', ' ');
        LocalDateTime timestamp = parseActionTimestamp(clean);
        if (timestamp != null) return timestamp;
        try {
            return LocalDate.parse(clean.length() >= 10 ? clean.substring(0, 10) : clean,
                    DateTimeFormatter.ofPattern("yyyy-M-d")).atTime(10, 0);
        } catch (Exception ignored) {
            return null;
        }
    }

    public static boolean isNextActionOverdue(String raw, LocalDateTime now) {
        if (raw == null || raw.isBlank()) return false;
        String clean = raw.trim().replace('/', '-').replace('T', ' ');
        if (clean.contains(" ")) {
            LocalDateTime timestamp = parseActionTimestamp(clean);
            return timestamp != null && timestamp.isBefore(now);
        }
        try {
            return LocalDate.parse(clean, DateTimeFormatter.ofPattern("yyyy-M-d")).isBefore(now.toLocalDate());
        } catch (java.time.format.DateTimeParseException e) {
            return false;
        }
    }

    private static LocalDateTime parseActionTimestamp(String clean) {
        List<DateTimeFormatter> dtFormats = List.of(
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
                DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
                DateTimeFormatter.ofPattern("yyyy-M-d H:mm")
        );
        for (DateTimeFormatter fmt : dtFormats) {
            try {
                return LocalDateTime.parse(clean, fmt);
            } catch (Exception ignored) {}
        }
        return null;
    }

    public static int stageProgressRank(String stage) {
        String norm = normalizeStage(stage);
        if (norm == null) return 0;
        return switch (norm) {
            case STAGE_APPLIED -> 1;
            case STAGE_REPLIED -> 2;
            case STAGE_INTERVIEW_SCHEDULED -> 3;
            case STAGE_INTERVIEWING -> 4;
            case STAGE_OFFER -> 5;
            case STAGE_REJECTED, STAGE_WITHDRAWN -> -1;
            default -> 0;
        };
    }

    public ApplicationTrackerDto getBossTrackerByJobKey(String jobKey) {
        return getTrackerByJobKey(ScoringModels.PLATFORM_BOSS, jobKey);
    }

    public ApplicationTrackerDto getTrackerByJobKey(String platform, String jobKey) {
        if (trackerMapper == null || jobKey == null || jobKey.isBlank()) return null;
        JobApplicationTrackerEntity entity = findEntity(ScoringModels.normalizePlatform(platform), jobKey);
        return entity != null && entity.getRemovedAt() == null ? toDto(entity, null, false) : null;
    }

    public Map<String, ApplicationTrackerDto> loadBossTrackerMap() {
        return loadTrackerMap(ScoringModels.PLATFORM_BOSS);
    }

    public Map<String, ApplicationTrackerDto> loadTrackerMap(String platform) {
        if (trackerMapper == null) return Collections.emptyMap();
        List<JobApplicationTrackerEntity> rows = trackerMapper.selectList(
                new QueryWrapper<JobApplicationTrackerEntity>()
                        .eq("platform", ScoringModels.normalizePlatform(platform))
                        .isNull("removed_at")
                        .orderByDesc("updated_at")
        );
        Map<String, ApplicationTrackerDto> map = new LinkedHashMap<>();
        for (JobApplicationTrackerEntity row : rows) {
            if (row != null && row.getJobKey() != null && !row.getJobKey().isBlank()) {
                map.put(row.getJobKey(), toDto(row, null, false));
            }
        }
        return map;
    }

    /**
     * 首页行动指挥台 & 平台投后漏斗汇总（platform 为 null 时聚合全部平台）。
     */
    public Map<String, Object> getPipelineSummary() {
        return getPipelineSummary(null);
    }

    public Map<String, Object> getPipelineSummary(String platform) {
        return getPipelineSummary(platform, null);
    }

    /**
     * 投后漏斗汇总，支持复用调用方已按 job_key 去重后的平台岗位列表，避免重复全表扫描。
     */
    public Map<String, Object> getPipelineSummary(String platform, Map<String, List<BossJobDataEntity>> preloadedCanonicalJobsByPlatform) {
        Map<String, Integer> stageCounts = new LinkedHashMap<>();
        for (String st : VALID_STAGES) {
            stageCounts.put(st, 0);
        }
        if (trackerMapper == null) {
            return buildSummaryMap(stageCounts, Collections.emptyList());
        }

        String filterPlatform = (platform == null || platform.isBlank()) ? null : ScoringModels.normalizePlatform(platform);
        QueryWrapper<JobApplicationTrackerEntity> qw = new QueryWrapper<JobApplicationTrackerEntity>()
                .isNull("removed_at")
                .orderByDesc("updated_at");
        if (filterPlatform != null) {
            qw.eq("platform", filterPlatform);
        }
        List<JobApplicationTrackerEntity> rows = trackerMapper.selectList(qw);
        if (rows.isEmpty()) {
            return buildSummaryMap(stageCounts, Collections.emptyList());
        }

        Map<String, BossJobDataEntity> jobByPlatformKey = new HashMap<>();
        Set<String> involvedPlatforms = new LinkedHashSet<>();
        for (JobApplicationTrackerEntity r : rows) {
            involvedPlatforms.add(ScoringModels.normalizePlatform(r.getPlatform()));
        }
        for (String p : involvedPlatforms) {
            List<BossJobDataEntity> jobs = (preloadedCanonicalJobsByPlatform != null && preloadedCanonicalJobsByPlatform.containsKey(p))
                    ? preloadedCanonicalJobsByPlatform.getOrDefault(p, Collections.emptyList())
                    : MarketInsightService.deduplicateByJobKey(loadPlatformJobs(p));
            for (BossJobDataEntity j : jobs) {
                String jk = BossService.buildBossJobKey(j);
                if (!jk.isBlank()) jobByPlatformKey.put(p + ":" + jk, j);
            }
        }

        Set<String> prepKeys = new HashSet<>();
        if (evaluationMapper != null) {
            QueryWrapper<JobEvaluationEntity> aiQw = new QueryWrapper<JobEvaluationEntity>()
                    .eq("eval_stage", ScoringModels.STAGE_AI_DEEP);
            if (filterPlatform != null) {
                aiQw.eq("platform", filterPlatform);
            }
            for (JobEvaluationEntity e : evaluationMapper.selectList(aiQw)) {
                if (e.getJobKey() != null && AiDeepAnalysisService.parseInterviewPrep(e.getInterviewPrepJson()) != null) {
                    prepKeys.add(ScoringModels.normalizePlatform(e.getPlatform()) + ":" + e.getJobKey());
                }
            }
        }

        List<ApplicationTrackerDto> activeDtos = new ArrayList<>();
        for (JobApplicationTrackerEntity row : rows) {
            String st = normalizeStage(row.getStage());
            if (st == null) st = STAGE_APPLIED;
            stageCounts.merge(st, 1, Integer::sum);

            if (!STAGE_REJECTED.equals(st) && !STAGE_WITHDRAWN.equals(st)) {
                String compositeKey = ScoringModels.normalizePlatform(row.getPlatform()) + ":" + row.getJobKey();
                BossJobDataEntity job = jobByPlatformKey.get(compositeKey);
                ApplicationTrackerDto dto = toDto(row, job != null ? job.getSalary() : null, prepKeys.contains(compositeKey));
                if (job != null && job.getId() != null) {
                    dto.setSourceRowId(job.getId());
                }
                activeDtos.add(dto);
            }
        }

        activeDtos.sort(Comparator
                .comparingInt((ApplicationTrackerDto d) -> stagePriority(d.getStage()))
                .thenComparing(d -> d.getNextActionAt() != null && !d.getNextActionAt().isBlank() ? 0 : 1)
                .thenComparing(d -> d.getUpdatedAt() != null ? d.getUpdatedAt() : LocalDateTime.MIN, Comparator.reverseOrder()));

        List<ApplicationTrackerDto> topItems = activeDtos.size() > 6
                ? new ArrayList<>(activeDtos.subList(0, 6)) : activeDtos;
        return buildSummaryMap(stageCounts, topItems);
    }

    private Map<String, Object> buildSummaryMap(Map<String, Integer> stageCounts, List<ApplicationTrackerDto> topItems) {
        int total = stageCounts.values().stream().mapToInt(Integer::intValue).sum();
        int applied = stageCounts.getOrDefault(STAGE_APPLIED, 0);
        int replied = stageCounts.getOrDefault(STAGE_REPLIED, 0);
        int scheduled = stageCounts.getOrDefault(STAGE_INTERVIEW_SCHEDULED, 0);
        int interviewing = stageCounts.getOrDefault(STAGE_INTERVIEWING, 0);
        int offer = stageCounts.getOrDefault(STAGE_OFFER, 0);
        int closed = stageCounts.getOrDefault(STAGE_REJECTED, 0) + stageCounts.getOrDefault(STAGE_WITHDRAWN, 0);

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("totalTracked", total);
        resp.put("activeTotal", applied + replied + scheduled + interviewing);
        resp.put("interviewTotal", scheduled + interviewing);
        resp.put("repliedCount", replied);
        resp.put("offerCount", offer);
        resp.put("closedCount", closed);
        resp.put("stageCounts", stageCounts);
        resp.put("items", topItems);
        return resp;
    }

    private JobApplicationTrackerEntity findEntity(String platform, String jobKey) {
        return trackerMapper.selectOne(new QueryWrapper<JobApplicationTrackerEntity>()
                .eq("platform", platform)
                .eq("job_key", jobKey));
    }

    public static String normalizeStage(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return VALID_STAGES.contains(upper) ? upper : null;
    }

    public static String normalizeResumeSentStatus(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return VALID_RESUME_SENT_STATUSES.contains(upper) ? upper : null;
    }

    public static String defaultResumeSentStatusForPlatform(String platform) {
        if (platform == null || platform.isBlank()) return null;
        String p = ScoringModels.normalizePlatform(platform);
        return switch (p) {
            case ScoringModels.PLATFORM_ZHILIAN,
                 ScoringModels.PLATFORM_JOB51,
                 ScoringModels.PLATFORM_SOE,
                 ScoringModels.PLATFORM_WPIN,
                 ScoringModels.PLATFORM_GXRC -> RESUME_SENT;
            default -> null;
        };
    }

    public static int resumeSentRank(String status) {
        String normalized = normalizeResumeSentStatus(status);
        if (normalized == null) return 0;
        return switch (normalized) {
            case RESUME_NOT_SENT -> 1;
            case RESUME_UNCONFIRMED -> 2;
            case RESUME_IMAGE_SENT -> 3;
            case RESUME_SENT -> 4;
            default -> 0;
        };
    }

    public static String resumeSentLabel(String status) {
        String normalized = normalizeResumeSentStatus(status);
        if (normalized == null) return null;
        return switch (normalized) {
            case RESUME_NOT_SENT -> "未发简历";
            case RESUME_UNCONFIRMED -> "图简待核对";
            case RESUME_IMAGE_SENT -> "含图简";
            case RESUME_SENT -> "已发简历";
            default -> null;
        };
    }

    public static boolean isChatFirstPlatform(String platform) {
        if (platform == null || platform.isBlank()) return false;
        String p = ScoringModels.normalizePlatform(platform);
        return ScoringModels.PLATFORM_BOSS.equals(p) || ScoringModels.PLATFORM_LIEPIN.equals(p);
    }

    public static String stageLabel(String stage) {
        if (stage == null) return "未跟进";
        return switch (stage.trim().toUpperCase(Locale.ROOT)) {
            case STAGE_APPLIED -> "已投递";
            case STAGE_REPLIED -> "已沟通";
            case STAGE_INTERVIEW_SCHEDULED -> "已约面";
            case STAGE_INTERVIEWING -> "面试中";
            case STAGE_OFFER -> "已拿 Offer";
            case STAGE_REJECTED -> "未通过";
            case STAGE_WITHDRAWN -> "已放弃";
            default -> stage;
        };
    }

    public static String stageLabel(String platform, String stage) {
        if (stage == null) return "未跟进";
        String upper = stage.trim().toUpperCase(Locale.ROOT);
        if (STAGE_APPLIED.equals(upper) && isChatFirstPlatform(platform)) {
            return "已打招呼";
        }
        return stageLabel(stage);
    }

    private static int stagePriority(String stage) {
        if (stage == null) return 9;
        return switch (stage) {
            case STAGE_INTERVIEW_SCHEDULED -> 1;
            case STAGE_INTERVIEWING -> 2;
            case STAGE_OFFER -> 3;
            case STAGE_REPLIED -> 4;
            case STAGE_APPLIED -> 5;
            default -> 8;
        };
    }

    private static ApplicationTrackerDto toDto(JobApplicationTrackerEntity e, String salary, boolean hasInterviewPrep) {
        String resumeSentStatus = normalizeResumeSentStatus(e.getResumeSentStatus());
        return ApplicationTrackerDto.builder()
                .id(e.getId())
                .platform(e.getPlatform())
                .jobKey(e.getJobKey())
                .sourceRowId(e.getSourceRowId())
                .companyName(e.getCompanyName())
                .jobName(e.getJobName())
                .salary(salary)
                .stage(e.getStage())
                .stageLabel(stageLabel(e.getPlatform(), e.getStage()))
                .resumeSentStatus(resumeSentStatus)
                .resumeSentLabel(resumeSentLabel(resumeSentStatus))
                .interviewRound(e.getInterviewRound())
                .nextActionAt(e.getNextActionAt())
                .salaryNotes(e.getSalaryNotes())
                .userNotes(e.getUserNotes())
                .rejectionReview(parseRejectionReview(e.getRejectionReviewJson()))
                .hasInterviewPrep(hasInterviewPrep)
                .manualStageLocked(isManualStageLocked(e))
                .stageUpdatedSource(e.getStageUpdatedSource())
                .appliedAt(e.getAppliedAt())
                .stageUpdatedAt(e.getStageUpdatedAt())
                .updatedAt(e.getUpdatedAt())
                .build();
    }

    private static String clampNullable(String raw, int maxLen) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return null;
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen);
    }
}
