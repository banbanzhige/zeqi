package com.zeqi.application.soe.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.notification.dto.NotificationModels.DispatchSummary;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.SoePlatformJobAdapter;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.service.BossService;
import com.zeqi.application.soe.collector.SoeCollector;
import com.zeqi.application.soe.collector.SoeCollector.CollectedSoeItem;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.SoeConfigDto;
import com.zeqi.application.soe.dto.SoeModels.SourceItemView;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.mapper.SoeJobMapper;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.dto.MonitorProgress;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDateTime;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * 央国企招聘（soe）多源采集编排、落库去重、评分联动与截止提醒服务。
 * <p>
 * 严格遵循防漂移红线：
 * 1. 复扫老岗位绝不修改 updated_at；
 * 2. 单源连续失败 3 次自动熔断暂停，不连坐拖垮其他正常源；
 * 3. 宽进严选：所有拉回岗位完整入库，既支持按 JobTrack 推荐也支持「全部岗位」自由浏览。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SoeCollectionService {

    private final SoeService soeService;
    private final SoeSourceCatalogService catalogService;
    private final SoeJobMapper soeJobMapper;
    private final SoeTrackMatcher trackMatcher;
    private final List<SoeCollector> collectors;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private JobEvaluationMapper jobEvaluationMapper;

    @Autowired(required = false)
    private NotificationRhythmService notificationRhythmService;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RunResult {
        private int sourcesAttempted;
        private int sourcesSucceeded;
        private int sourcesFailed;
        private int scannedCount;
        private int newJobCount;
        private int expiredCount;
        private int deadlineRemindedCount;
        private boolean stoppedEarly;
        private String summaryMessage;
        @Builder.Default
        private List<String> errors = new ArrayList<>();
    }

    public RunResult executeRun(
            String explicitSourceId,
            Long explicitTrackId,
            BooleanSupplier stopRequested,
            Consumer<JobProgressMessage> progressSink
    ) {
        SoeConfigDto config = soeService.getConfig();
        SoeTrackMatcher.Scope scope = SoeTrackMatcher.resolveScope(jobTrackService, preferenceProfileService, explicitTrackId);
        // 公告按来源拉取，多个方向同时匹配时不存在唯一的“当前方向”。
        if (progressSink instanceof MonitorProgress progress) {
            progress.select(scope.tracks().size() == 1 ? scope.tracks().getFirst() : null, 1, 1);
        }
        List<String> effectiveCities = scope.cities(config, explicitTrackId);
        List<SourceItemView> targets = resolveTargetSources(explicitSourceId, effectiveCities);

        int attempted = 0;
        int succeeded = 0;
        int failed = 0;
        int totalScanned = 0;
        int totalNew = 0;
        boolean stoppedEarly = false;
        List<String> errors = new ArrayList<>();
        Map<Long, List<Long>> newJobIdsByTrack = new LinkedHashMap<>();
        List<Long> fallbackNewJobIds = new ArrayList<>();

        emitProgress(progressSink, "START",
                String.format("开始巡检 %d 个央国企官方数据源（目标城市：%s）",
                        targets.size(), effectiveCities.isEmpty() ? "全国" : String.join("、", effectiveCities)),
                0, targets.size());

        for (int i = 0; i < targets.size(); i++) {
            if (stopRequested.getAsBoolean()) {
                stoppedEarly = true;
                break;
            }
            SourceItemView source = targets.get(i);
            attempted++;
            emitProgress(progressSink, "SCANNING",
                    String.format("正在拉取 [%d/%d] %s（%s）", i + 1, targets.size(), source.getName(), source.getOfficialDomain()),
                    i, targets.size());

            SoeCollector collector = findCollector(source.getEngine());
            if (collector == null) {
                failed++;
                String err = "未找到采集引擎: " + source.getEngine();
                errors.add(source.getName() + "：" + err);
                catalogService.recordFailure(source.getId(), err);
                continue;
            }

            try {
                List<CollectedSoeItem> items = collector.collect(source, config, effectiveCities, scope.keywords(), stopRequested);
                UpsertOutcome up = upsertBatch(items, scope.tracks(), scope.profiles(), explicitTrackId);
                totalScanned += items.size();
                totalNew += up.newIds().size();
                fallbackNewJobIds.addAll(up.newIds());
                up.newIdsByTrack().forEach((tid, ids) ->
                        newJobIdsByTrack.computeIfAbsent(tid, k -> new ArrayList<>()).addAll(ids));
                if (stopRequested.getAsBoolean()) {
                    stoppedEarly = true;
                    break;
                }
                succeeded++;
                catalogService.recordSuccess(source.getId(), items.size());
                emitProgress(progressSink, "PROGRESS",
                        String.format("完成 %s：拉取 %d 条，新增 %d 条", source.getName(), items.size(), up.newIds().size()),
                        i + 1, targets.size());
            } catch (Exception e) {
                if (e instanceof InterruptedException) Thread.currentThread().interrupt();
                if (stopRequested.getAsBoolean() || e instanceof InterruptedException) {
                    stoppedEarly = true;
                    break;
                }
                failed++;
                String msg = e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
                boolean autoPaused = catalogService.recordFailure(source.getId(), msg);
                String note = source.getName() + "：" + msg + (autoPaused ? "（连续失败已自动暂停）" : "");
                errors.add(note);
                log.warn("央国企数据源巡检失败 [{}]: {}", source.getId(), msg);
                emitProgress(progressSink, "WARN", note, i + 1, targets.size());
            }
        }

        int expiredCount = 0;
        if (config.isAutoArchiveExpired()) {
            expiredCount = soeService.expireOverdueJobs(LocalDateTime.now());
        }

        // 触发 0-Token 规则预筛打分（覆盖主档案及所有绑定 soe 的轨道）
        if (totalScanned > 0) rescoreSoeJobs(scope.tracks(), scope.profiles());

        // 触发高分新岗即时推送
        if (notificationRhythmService != null && !fallbackNewJobIds.isEmpty()) {
            notificationRhythmService.onPlatformScanCompletedAsync(
                    ScoringModels.PLATFORM_SOE, newJobIdsByTrack, fallbackNewJobIds);
        }

        // 触发报名截止倒计时提醒
        int reminded = checkAndDispatchDeadlineReminders(config);

        stoppedEarly |= stopRequested.getAsBoolean();
        String runSummary = targets.isEmpty() ? "当前没有已启用且可用的央国企数据源"
                : String.format("央国企巡检%s：成功 %d/%d 源，拉取 %d 条，新增 %d 条",
                        stoppedEarly ? "已停止" : "完成", succeeded, attempted, totalScanned, totalNew);
        String summary = runSummary
                + (expiredCount > 0 ? "，沉降过期 " + expiredCount + " 条" : "")
                + (reminded > 0 ? "，发送截止提醒 " + reminded + " 岗" : "");
        emitProgress(progressSink, stoppedEarly ? "STOPPED" : "DONE", summary, targets.size(), targets.size());

        return RunResult.builder()
                .sourcesAttempted(attempted)
                .sourcesSucceeded(succeeded)
                .sourcesFailed(failed)
                .scannedCount(totalScanned)
                .newJobCount(totalNew)
                .expiredCount(expiredCount)
                .deadlineRemindedCount(reminded)
                .stoppedEarly(stoppedEarly)
                .summaryMessage(summary)
                .errors(errors)
                .build();
    }

    public record UpsertOutcome(List<Long> newIds, Map<Long, List<Long>> newIdsByTrack) {}

    void validateTrackSelection(Long trackId) {
        if (trackId != null) SoeTrackMatcher.selectTracks(SoeTrackMatcher.activeTracks(jobTrackService), trackId);
    }

    UpsertOutcome importJobs(List<CollectedSoeItem> items) {
        SoeTrackMatcher.Scope scope = SoeTrackMatcher.resolveScope(jobTrackService, preferenceProfileService, null);
        UpsertOutcome result = upsertBatch(items, scope.tracks(), scope.profiles(), null);
        rescoreSoeJobs(scope.tracks(), scope.profiles());
        return result;
    }

    /**
     * 批量去重入库（供采集器、外部表格导入、公告附件单岗入库复用）。
     * 复扫命中已有 job_key 时严禁修改 updated_at。
     */
    public UpsertOutcome upsertBatch(
            List<CollectedSoeItem> items,
            List<JobTrackEntity> soeBoundTracks,
            Map<Long, ScoringModels.PreferenceProfileDto> profilesByTrack,
            Long explicitTrackId
    ) {
        if (items == null || items.isEmpty() || soeJobMapper == null) {
            return new UpsertOutcome(List.of(), Map.of());
        }
        LocalDateTime now = LocalDateTime.now();
        List<Long> newIds = new ArrayList<>();
        Map<Long, List<Long>> newIdsByTrack = new LinkedHashMap<>();

        ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            for (CollectedSoeItem item : items) {
                if (item == null || item.getJobKey() == null || item.getJobKey().isBlank()) continue;
                List<String> riskFlags = SoeRiskTagDetector.detect(
                        item.getJobName(), item.getJobDescription(),
                        item.getJobLabels() != null ? String.join(" ", item.getJobLabels()) : null);
                List<Long> matchedTracks = trackMatcher.matchTrackIds(item, soeBoundTracks, profilesByTrack, explicitTrackId);
                if (explicitTrackId != null && matchedTracks.isEmpty()) continue;

                SoeJobEntity existing = findExistingJob(item);
                if (existing == null) {
                    SoeJobEntity entity = buildNewEntity(item, riskFlags, matchedTracks, now);
                    soeJobMapper.insert(entity);
                    if (entity.getId() != null) {
                        newIds.add(entity.getId());
                        for (Long tid : matchedTracks) {
                            newIdsByTrack.computeIfAbsent(tid, k -> new ArrayList<>()).add(entity.getId());
                        }
                    }
                } else {
                    refreshExistingJob(existing, item, riskFlags, matchedTracks, now);
                }
            }
            return null;
        });

        return new UpsertOutcome(newIds, newIdsByTrack);
    }

    private SoeJobEntity findExistingJob(CollectedSoeItem item) {
        SoeJobEntity existing = soeJobMapper.selectOne(new QueryWrapper<SoeJobEntity>()
                .eq("job_key", item.getJobKey()).last("LIMIT 1"));
        if (existing != null || item.getLegacyImportKey() == null) return existing;
        SoeJobEntity legacy = soeJobMapper.selectOne(new QueryWrapper<SoeJobEntity>()
                .eq("job_key", item.getLegacyImportKey()).last("LIMIT 1"));
        return legacy != null && SoeTableImportService.matchesLegacyImport(legacy, item) ? legacy : null;
    }

    private void refreshExistingJob(
            SoeJobEntity existing, CollectedSoeItem item, List<String> riskFlags, List<Long> matchedTracks, LocalDateTime now
    ) {
        UpdateWrapper<SoeJobEntity> update = new UpdateWrapper<SoeJobEntity>()
                .eq("id", existing.getId())
                .set("last_seen_at", now)
                .setSql("seen_count = COALESCE(seen_count, 1) + 1");
        LocalDateTime deadline = item.getDeadlineAt();
        LocalDateTime effectiveDeadline = deadline != null ? deadline : existing.getDeadlineAt();
        boolean futureDeadline = deadline != null && deadline.isAfter(now);
        boolean expiredDeadline = effectiveDeadline != null && !effectiveDeadline.isAfter(now);
        boolean staleFolded = Integer.valueOf(BossService.ARCHIVE_STALE_FOLDED).equals(existing.getUserArchived());
        boolean reopen = futureDeadline && SoeService.RECRUITMENT_EXPIRED.equals(existing.getRecruitmentStatus())
                && !Integer.valueOf(BossService.ARCHIVE_MANUAL_CLOSED).equals(existing.getUserArchived())
                && !Integer.valueOf(1).equals(existing.getUserIgnored());
        boolean reopenedFromStale = false;
        // 已过报名截止日的历史公告再次导入时，绝不先错误恢复为 ACTIVE 或写 REOPENED 异动
        if (!expiredDeadline && (reopen || !BossService.OBS_CLOSED_CONFIRMED.equals(existing.getObservationStatus()))) {
            update.set("observation_status", BossService.OBS_ACTIVE);
            if (staleFolded && !Integer.valueOf(1).equals(existing.getUserIgnored())) {
                update.set("user_archived", BossService.ARCHIVE_NONE);
                reopenedFromStale = true;
            }
        }
        if (reopen) {
            update.set("recruitment_status", "在招").set("closed_at", null);
        }
        if (deadline != null) {
            update.set("deadline_at", deadline);
            if (futureDeadline && (reopen || !deadline.equals(existing.getDeadlineAt()))) {
                update.set("deadline_notified_at", null);
            }
        }
        if (item.getSalary() != null && (existing.getSalary() == null || existing.getSalary().isBlank())) {
            update.set("salary", item.getSalary());
        }
        if (item.getJobDescription() != null && (existing.getJobDescription() == null
                || item.getJobDescription().length() > existing.getJobDescription().length())) {
            update.set("job_description", item.getJobDescription());
        }
        if (!riskFlags.isEmpty()) update.set("risk_flags_json", SoeService.toJson(riskFlags));
        if (!matchedTracks.isEmpty()) update.set("track_ids_json", mergeTrackIdsJson(existing.getTrackIdsJson(), matchedTracks));
        if (item.getMatchedKeyword() != null && !item.getMatchedKeyword().isBlank()) {
            update.set("search_keywords", mergeStringJson(existing.getSearchKeywords(), item.getMatchedKeyword()));
        }
        soeJobMapper.update(null, update);
        if (jobChangeLogService != null && (reopen || reopenedFromStale)) {
            try {
                var canonical = com.zeqi.application.scoring.platform.SoePlatformJobAdapter.toCanonical(existing);
                if (canonical != null) {
                    jobChangeLogService.recordManualLifecycleChange(
                            ScoringModels.PLATFORM_SOE,
                            canonical.toScoringView(),
                            JobChangeLogService.TYPE_REOPENED,
                            reopenedFromStale ? BossService.OBS_STALE_ARCHIVED : existing.getObservationStatus(),
                            BossService.OBS_ACTIVE,
                            reopenedFromStale
                                    ? "久未见已收起岗位重新出现并恢复在招"
                                    : "已截止央国企岗位更新报名截止日并恢复在招"
                    );
                }
            } catch (Exception ignored) {
            }
        }
    }

    public int checkAndDispatchDeadlineReminders(SoeConfigDto config) {
        if (notificationRhythmService == null || soeJobMapper == null || config == null || config.getDeadlineRemindDays() <= 0) {
            return 0;
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime upper = now.plusDays(config.getDeadlineRemindDays());
        List<SoeJobEntity> candidates = soeJobMapper.selectList(new QueryWrapper<SoeJobEntity>()
                .eq("observation_status", BossService.OBS_ACTIVE)
                .ne("delivery_status", "已投递")
                .eq("user_ignored", 0)
                .eq("user_archived", 0)
                .isNull("deadline_notified_at")
                .isNotNull("deadline_at")
                .gt("deadline_at", now)
                .le("deadline_at", upper)
                .orderByAsc("deadline_at", "id"));
        if (candidates == null || candidates.isEmpty()) return 0;

        // 筛选 S/A 高分岗位（若无评分快照则暂不打扰，避免把无关低分岗位推给用户）
        List<SoeJobEntity> qualifiedEntities = new ArrayList<>();
        List<BossJobDataEntity> qualifiedViews = new ArrayList<>();
        long defaultTrackId = jobTrackService != null ? jobTrackService.resolveTrackIdOrDefault(null) : JobTrackModels.DEFAULT_TRACK_ID;
        Set<Long> activeTrackIds = new HashSet<>();
        for (JobTrackEntity track : SoeTrackMatcher.activeTracks(jobTrackService)) activeTrackIds.add(track.getId());
        for (SoeJobEntity e : candidates) {
            if (isHighGradeSoeJob(e, activeTrackIds, defaultTrackId)) {
                qualifiedEntities.add(e);
                qualifiedViews.add(SoePlatformJobAdapter.toCanonical(e).toScoringView());
                if (qualifiedEntities.size() == NotificationRhythmService.SOE_DEADLINE_BATCH_SIZE) break;
            }
        }
        if (qualifiedViews.isEmpty()) return 0;

        DispatchSummary summary = notificationRhythmService.dispatchSoeDeadlineReminder(
                qualifiedViews, config.getDeadlineRemindDays(), now);
        if (summary != null && summary.getSentChannels() > 0) {
            ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
                for (SoeJobEntity e : qualifiedEntities) {
                    soeJobMapper.update(null, new UpdateWrapper<SoeJobEntity>()
                            .eq("id", e.getId())
                            .eq("deadline_at", e.getDeadlineAt())
                            .isNull("deadline_notified_at")
                            .set("deadline_notified_at", now));
                }
                return null;
            });
            return qualifiedEntities.size();
        }
        return 0;
    }

    private boolean isHighGradeSoeJob(SoeJobEntity job, Set<Long> activeTrackIds, long defaultTrackId) {
        if (jobEvaluationMapper == null || job.getJobKey() == null) return false;
        List<String> assignedTracks = SoeService.parseStringList(job.getTrackIdsJson());
        List<Long> trackIds = assignedTracks.isEmpty() ? List.of(defaultTrackId) : activeTrackIds.stream()
                .filter(id -> assignedTracks.contains(id.toString())).toList();
        if (trackIds.isEmpty()) return false;
        List<JobEvaluationEntity> evals = jobEvaluationMapper.selectList(new QueryWrapper<JobEvaluationEntity>()
                .eq("platform", ScoringModels.PLATFORM_SOE)
                .eq("job_key", job.getJobKey())
                .in("track_id", trackIds)
                .in("eval_stage", ScoringModels.STAGE_PRE_SCREEN, ScoringModels.STAGE_AI_DEEP)
                .orderByDesc("updated_at", "id"));
        if (evals == null || evals.isEmpty()) return false;
        Map<Long, JobEvaluationEntity> preScreenByTrack = new HashMap<>();
        Map<Long, JobEvaluationEntity> aiByTrack = new HashMap<>();
        for (JobEvaluationEntity ev : evals) {
            if (ScoringModels.STAGE_PRE_SCREEN.equals(ev.getEvalStage())) preScreenByTrack.putIfAbsent(ev.getTrackId(), ev);
            else if (ScoringModels.STAGE_AI_DEEP.equals(ev.getEvalStage())) aiByTrack.putIfAbsent(ev.getTrackId(), ev);
        }
        for (Long id : trackIds) {
            JobEvaluationEntity pre = preScreenByTrack.get(id);
            if (!isCurrentEvaluation(pre)) continue;
            JobEvaluationEntity ai = aiByTrack.get(id);
            if (isHighGrade(pre) || (isCurrentEvaluation(ai)
                    && Objects.equals(pre.getScoringRevision(), ai.getScoringRevision()) && isHighGrade(ai))) {
                return true;
            }
        }
        return false;
    }

    private static boolean isCurrentEvaluation(JobEvaluationEntity evaluation) {
        return evaluation != null && !Integer.valueOf(1).equals(evaluation.getVetoTriggered())
                && !Integer.valueOf(1).equals(evaluation.getStaleFlag());
    }

    private static boolean isHighGrade(JobEvaluationEntity evaluation) {
        return "S".equalsIgnoreCase(evaluation.getGrade()) || "A".equalsIgnoreCase(evaluation.getGrade());
    }

    private void rescoreSoeJobs(
            List<JobTrackEntity> soeBoundTracks,
            Map<Long, ScoringModels.PreferenceProfileDto> profilesByTrack
    ) {
        if (preScreenScoringService == null) return;
        try {
            if (preferenceProfileService != null) {
                ScoringModels.PreferenceProfileDto active = preferenceProfileService.getOrCreateActiveProfile();
                if (active != null) {
                    preScreenScoringService.rescoreJobsConsistent(ScoringModels.PLATFORM_SOE, active);
                }
            }
            for (JobTrackEntity t : soeBoundTracks) {
                ScoringModels.PreferenceProfileDto prof = profilesByTrack.get(t.getId());
                if (prof != null) {
                    preScreenScoringService.rescoreJobsConsistent(ScoringModels.PLATFORM_SOE, prof, t.getId());
                }
            }
        } catch (Exception e) {
            log.warn("央国企采集后触发规则重算失败: {}", e.getMessage());
        }
    }

    private List<SourceItemView> resolveTargetSources(String explicitSourceId, List<String> effectiveCities) {
        if (catalogService == null) return List.of();
        if (explicitSourceId != null && !explicitSourceId.isBlank()) {
            return catalogService.listAllSources(effectiveCities).stream()
                    .filter(s -> explicitSourceId.equals(s.getId()))
                    .toList();
        }
        return catalogService.listRunnableEnabledSources(effectiveCities);
    }

    private SoeCollector findCollector(String engine) {
        if (collectors == null || engine == null) return null;
        for (SoeCollector c : collectors) {
            if (c.supports(engine)) return c;
        }
        return null;
    }

    private static SoeJobEntity buildNewEntity(
            CollectedSoeItem item,
            List<String> riskFlags,
            List<Long> matchedTracks,
            LocalDateTime now
    ) {
        SoeJobEntity e = new SoeJobEntity();
        e.setJobKey(item.getJobKey());
        e.setSourceId(item.getSourceId() != null ? item.getSourceId() : "unknown");
        e.setSourceEngine(item.getSourceEngine() != null ? item.getSourceEngine() : SoeModels.ENGINE_IGUOPIN);
        e.setSourceSubPlatform(item.getSourceSubPlatform() != null ? item.getSourceSubPlatform() : "央国企招聘");
        e.setOfficialDomain(item.getOfficialDomain() != null ? item.getOfficialDomain() : "");
        e.setEntryType(item.getEntryType() != null ? item.getEntryType() : SoeModels.ENTRY_JOB);
        e.setCompanyName(item.getCompanyName());
        e.setGroupName(item.getGroupName());
        e.setCompanyNature(item.getCompanyNature());
        e.setCompanyTier(item.getCompanyTier());
        e.setJobName(item.getJobName());
        e.setRecruitmentType(item.getRecruitmentType() != null ? item.getRecruitmentType() : SoeModels.RECRUIT_GENERAL);
        e.setSalary(item.getSalary());
        e.setLocation(item.getLocation());
        e.setExperience(item.getExperience());
        e.setDegree(item.getDegree());
        e.setMajorRequirements(item.getMajorRequirements());
        e.setJobDescription(item.getJobDescription());
        e.setJobLabels(item.getJobLabels() != null && !item.getJobLabels().isEmpty() ? SoeService.toJson(item.getJobLabels()) : "[]");
        e.setRiskFlagsJson(!riskFlags.isEmpty() ? SoeService.toJson(riskFlags) : "[]");
        e.setJobUrl(item.getJobUrl());
        e.setIndustry(item.getIndustry());
        e.setCompanyScale(item.getCompanyScale());
        e.setCompanyAddress(item.getCompanyAddress());
        e.setIntroduce(item.getIntroduce());
        e.setRecruitmentStatus(item.getRecruitmentStatus() != null ? item.getRecruitmentStatus() : "在招");
        e.setPublishedAt(item.getPublishedAt());
        e.setDeadlineAt(item.getDeadlineAt());
        e.setDeliveryStatus("未投递");
        e.setDeliveredAtUnknown(0);
        e.setFirstSeenAt(now);
        e.setLastSeenAt(now);
        e.setSeenCount(1);
        e.setObservationStatus(BossService.OBS_ACTIVE);
        e.setUserIgnored(0);
        e.setUserArchived(0);
        e.setIsBaseline(0);
        e.setSearchKeywords(item.getMatchedKeyword() != null && !item.getMatchedKeyword().isBlank()
                ? SoeService.toJson(List.of(item.getMatchedKeyword())) : "[]");
        e.setTrackIdsJson(matchedTracks != null && !matchedTracks.isEmpty() ? SoeService.toJson(matchedTracks) : "[]");
        e.setSourceType(item.getSourceType() != null ? item.getSourceType() : "SOURCE_SUBSCRIPTION");
        e.setCreatedAt(now);
        e.setUpdatedAt(now);
        return e;
    }

    private static String mergeTrackIdsJson(String existingJson, List<Long> incoming) {
        LinkedHashSet<Long> set = new LinkedHashSet<>();
        for (String s : SoeService.parseStringList(existingJson)) {
            try { set.add(Long.parseLong(s)); } catch (Exception ignored) {}
        }
        if (incoming != null) set.addAll(incoming);
        return SoeService.toJson(new ArrayList<>(set));
    }

    private static String mergeStringJson(String existingJson, String word) {
        LinkedHashSet<String> set = new LinkedHashSet<>(SoeService.parseStringList(existingJson));
        if (word != null && !word.isBlank()) set.add(word.trim());
        return SoeService.toJson(new ArrayList<>(set));
    }

    private static void emitProgress(Consumer<JobProgressMessage> sink, String type, String message, int current, int total) {
        if (sink == null) return;
        try {
            JobProgressMessage msg = JobProgressMessage.progress("soe", message, current, total);
            msg.setType(type);
            sink.accept(msg);
        } catch (Exception ignored) {}
    }
}
