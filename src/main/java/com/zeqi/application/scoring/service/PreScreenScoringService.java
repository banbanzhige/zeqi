package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.*;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.UserPreferenceProfileMapper;
import com.zeqi.application.scoring.entity.UserPreferenceProfileEntity;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntSupplier;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * 本地确定性规则预筛选打分引擎（0 AI Token，毫秒级重算）。
 * <p>
 * 严格遵循 v2.0 规范：
 * 1. 只认真计算本地有硬信号的维度，project_funding / industry_outlook 及无依据维度诚实标为 UNKNOWN；
 * 2. 同一负面信号只归口一处扣分（宽薪资归 A3、大小周归 A5、独立风险归 riskPenalty），杜绝双重惩罚；
 * 3. 只修改权重时直接基于已存分项 JSON 毫秒级重算，零 AI 调用、零重解析；
 * 4. 所有写库重算统一经由已保存偏好版本校验 + 单写锁 + 单事务原子提交 + SQLITE_BUSY 整事务重试，
 *    杜绝旧任务覆盖新偏好与 SQLITE_BUSY_SNAPSHOT 冲突；
 * 5. 偏好输入改变时重算本地 PRE_SCREEN，并将受影响的 AI_DEEP 报告标为 stale_flag = 1（绝不覆盖 AI 分项）。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PreScreenScoringService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    public static final String PRE_SCREEN_VERSION = "pre-v3.4";
    /** 同步整库原子重算上限；超出时交由单一后台串行线程整库原子完成，杜绝半新半旧混排 */
    public static final int SYNC_RESCORE_LIMIT = 2000;
    private static final int MAX_SQLITE_RETRY_ATTEMPTS = 5;

    /** 全局串行写入锁，彻底避免并行请求争抢 SQLite 单写锁（与 Phase 3 写库共用） */
    private static final ReentrantLock WRITE_LOCK = ScoringWriteLock.LOCK;
    private static final ExecutorService DEFAULT_RESCORE_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "prescreen-rescore-worker");
        t.setDaemon(true);
        return t;
    });
    private static final List<String> NEGATION_PREFIXES = List.of(
            "非", "不是", "并非", "绝非", "无", "无需", "不用", "不需要", "不要求", "无要求",
            "不接受", "不涉及", "拒绝", "谢绝", "严禁", "免", "不含", "非属", "不属",
            "不搞", "不做", "不安排", "无须", "不需", "没有", "禁止", "杜绝",
            "不提供", "未提供", "没有提供", "不享受", "不发", "不发放", "不缴纳", "不承担", "不支持", "不允许",
            "不能", "不可", "无法", "不"
    );
    private static final List<String> VENDOR_MANAGEMENT_VERBS = List.of(
            "管理", "对接", "协调", "统筹", "评估", "评审", "引入", "审核", "监督",
            "监控", "管控", "配合", "沟通", "协同", "考核", "合作", "指导", "跟进", "选型", "采购", "招采"
    );
    private static final List<String> VENDOR_NOUNS = List.of(
            "供应商", "厂商", "服务商", "合作方", "伙伴", "采购", "质量", "管理"
    );

    private final BossService bossService;
    private final JobEvaluationMapper evaluationMapper;

    @Autowired
    private UserPreferenceProfileMapper profileMapper;

    @Autowired
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    public void setJobTrackServiceForTesting(JobTrackService jobTrackService) {
        this.jobTrackService = jobTrackService;
    }

    private long resolveDefaultTrackId() {
        return jobTrackService != null ? jobTrackService.resolveTrackIdOrDefault(null) : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
    }

    public void setJobChangeLogService(JobChangeLogService jobChangeLogService) {
        this.jobChangeLogService = jobChangeLogService;
    }

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    private List<BossJobDataEntity> loadPlatformScoringViews(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.listScoringViews(p);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.listAllBossJobs() : Collections.emptyList();
    }

    private List<BossJobDataEntity> loadTrackScoringViews(String platform, PreferenceProfileDto profile, long trackId) {
        List<BossJobDataEntity> jobs = loadPlatformScoringViews(platform);
        if (jobTrackService == null) return jobs;
        var track = jobTrackService.getTrackEntityById(trackId);
        if (track == null || !Objects.equals(track.getProfileId(), profile.getId())) return List.of();
        long defaultTrackId = resolveDefaultTrackId();
        List<String> keywords = JobTrackService.resolveTrackKeywords(track, profile);
        return jobs.stream().filter(job -> JobTrackService.jobBelongsToTrack(job, trackId, defaultTrackId, keywords)).toList();
    }

    private void refreshPlatformStaleness(String platform, int warnDays) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            adapterRegistry.getRequired(p).refreshObservationStaleness(warnDays);
        } else if (ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null) {
            bossService.refreshObservationStaleness(warnDays);
        }
    }

    private BossService.BlacklistSnapshot loadBlacklistSnapshot(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return PlatformJobAdapter.blacklistSnapshotOf(adapterRegistry.getRequired(p));
        }
        return BossService.fetchLiveBlacklistSnapshot(bossService);
    }

    private final Map<Long, PendingRescore> pendingRescores = new ConcurrentHashMap<>();
    private volatile ExecutorService rescoreExecutor = DEFAULT_RESCORE_EXECUTOR;

    private record PendingRescore(long revision) {}

    public record RescoreSummary(int syncedNow, int deferredCount, int totalJobs, boolean asyncInProgress) {}

    public boolean isRescoringInProgress() {
        return !pendingRescores.isEmpty();
    }

    public boolean isRescoringInProgress(long trackId) {
        return pendingRescores.containsKey(trackId);
    }

    /** Allows deterministic scheduling in regression tests. */
    public void setRescoreExecutorForTesting(ExecutorService executor) {
        this.rescoreExecutor = executor;
    }

    public static boolean isEvaluationCurrent(JobEvaluationEntity eval, PreferenceProfileDto profile) {
        return isEvaluationCurrent(eval, profile, profile.getScoringRevision());
    }

    private static boolean isEvaluationCurrent(JobEvaluationEntity eval, PreferenceProfileDto profile, Long revision) {
        return eval != null
                && !Integer.valueOf(1).equals(eval.getStaleFlag())
                && PRE_SCREEN_VERSION.equals(eval.getPromptVersion())
                && (eval.getAnalyzedAt() == null || !eval.getAnalyzedAt().toLocalDate().isBefore(java.time.LocalDate.now()))
                && Objects.equals(revision, eval.getScoringRevision())
                && Objects.equals(profile.getProfileInputHash(), eval.getProfileInputHash());
    }

    private boolean isCurrentProfile(PreferenceProfileDto profile) {
        if (profileMapper == null) return true; // Isolated scoring tests omit persistence.
        UserPreferenceProfileEntity saved = profile.getId() == null ? null : profileMapper.selectById(profile.getId());
        return saved != null && Objects.equals(saved.getScoringRevision(), profile.getScoringRevision());
    }

    /**
     * 同公司本地有效在招岗位薪资分布上下文（用于辅助评估岗位核心度）。
     * 采用中点分位且要求至少 3 个存在薪资差异的样本，防止 2 个同薪岗互相误判为“前 30%”。
     */
    public record CompanyPeerStats(int activeCount, List<Double> sortedMedians) {
        public Double salaryPercentile(Double medianK) {
            if (medianK == null || sortedMedians == null || sortedMedians.size() < 3) return null;
            double min = sortedMedians.get(0);
            double max = sortedMedians.get(sortedMedians.size() - 1);
            if (max - min <= 0.01) {
                // 所有样本薪资完全相同，无法区分高低位，返回中性空值
                return null;
            }
            long strictlyLess = 0;
            long equal = 0;
            for (Double m : sortedMedians) {
                if (m < medianK - 0.0001) strictlyLess++;
                else if (Math.abs(m - medianK) <= 0.0001) equal++;
            }
            return (strictlyLess + 0.5 * equal) / sortedMedians.size();
        }
    }

    /** Updates compatible AI reports independently of the completeness of the pre-screen snapshot. */
    public int recalculateWeightsOnly(PreferenceProfileDto profile) {
        Long trackFilter = jobTrackService != null ? resolveDefaultTrackId() : null;
        return recalculateWeightsOnlyInternal(profile, trackFilter);
    }

    public int recalculateWeightsOnly(PreferenceProfileDto profile, long trackId) {
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        return recalculateWeightsOnlyInternal(profile, effectiveTrackId);
    }

    private int recalculateWeightsOnlyInternal(PreferenceProfileDto profile, Long trackFilter) {
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            List<JobEvaluationEntity> evaluations = trackFilter != null
                    ? evaluationMapper.selectList(new QueryWrapper<JobEvaluationEntity>().eq("track_id", trackFilter))
                    : evaluationMapper.selectList(null);
            Map<String, JobEvaluationEntity> bossScores = new HashMap<>();
            for (JobEvaluationEntity evaluation : evaluations) {
                if (ScoringModels.PLATFORM_BOSS.equals(evaluation.getPlatform())
                        && ScoringModels.STAGE_PRE_SCREEN.equals(evaluation.getEvalStage())) {
                    bossScores.put(evaluation.getJobKey(), evaluation);
                }
            }
            Long previousRevision = profile.getScoringRevision() == null ? null : profile.getScoringRevision() - 1;
            boolean completePreScreen = true;
            List<BossJobDataEntity> bossJobs = trackFilter == null ? bossService.listAllBossJobs()
                    : loadTrackScoringViews(ScoringModels.PLATFORM_BOSS, profile, trackFilter);
            for (BossJobDataEntity job : bossJobs) {
                String key = BossService.buildBossJobKey(job);
                if (key.isBlank()) continue;
                JobEvaluationEntity evaluation = bossScores.get(key);
                if ((!isEvaluationCurrent(evaluation, profile, previousRevision) && !isEvaluationCurrent(evaluation, profile))
                        || parseDimensions(evaluation.getDimensionScoresJson()).isEmpty()) {
                    completePreScreen = false;
                    break;
                }
            }

            LocalDateTime now = LocalDateTime.now();
            int updated = 0;
            for (JobEvaluationEntity evaluation : evaluations) {
                boolean aiDeep = ScoringModels.STAGE_AI_DEEP.equals(evaluation.getEvalStage());
                if (aiDeep && (Integer.valueOf(1).equals(evaluation.getStaleFlag())
                        || !Objects.equals(evaluation.getProfileInputHash(), profile.getProfileInputHash()))) continue;
                if (!completePreScreen && !aiDeep) continue;
                Map<String, DimensionScore> dimensions = parseDimensions(evaluation.getDimensionScoresJson());
                if (dimensions.isEmpty()) continue;
                ScoreAggregationResult score = reweightEvaluation(evaluation, dimensions, profile);
                evaluation.setTotalScore(score.getTotalScore());
                evaluation.setSubjectiveScore(score.getSubjectiveScore());
                evaluation.setObjectiveScore(score.getObjectiveScore());
                evaluation.setRiskPenalty(score.getRiskPenalty());
                evaluation.setGrade(score.getGrade());
                evaluation.setQuadrantLabel(score.getQuadrantLabel());
                evaluation.setCoverageRatio(score.getCoverageRatio());
                evaluation.setOverallConfidence(score.getOverallConfidence());
                if (aiDeep || ScoringModels.STAGE_PRE_SCREEN.equals(evaluation.getEvalStage())) {
                    evaluation.setScoringRevision(profile.getScoringRevision());
                }
                evaluation.setUpdatedAt(now);
                evaluationMapper.updateById(evaluation);
                updated++;
            }
            // 返回 0 让调用方在预筛快照不完整时执行整库重算。
            return completePreScreen ? updated : 0;
        });
    }

    public static ScoreAggregationResult reweightEvaluation(JobEvaluationEntity evaluation, Map<String, DimensionScore> dimensions, PreferenceProfileDto profile) {
        String gradeCap = ScoringAggregator.inferGradeCapFromRiskNotes(parseStringList(evaluation.getRedFlagsJson()));
        return ScoringAggregator.aggregate(
                dimensions, profile.getWeights(),
                evaluation.getRiskPenalty() != null ? evaluation.getRiskPenalty() : 0,
                Integer.valueOf(1).equals(evaluation.getVetoTriggered()),
                parseStringList(evaluation.getVetoReasonsJson()), evaluation.getEvalStage(), gradeCap);
    }

    public int markAiDeepReportsStale(PreferenceProfileDto profile) {
        return markAiDeepReportsStale(profile, resolveDefaultTrackId());
    }

    public int markAiDeepReportsStale(PreferenceProfileDto profile, long trackId) {
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            UpdateWrapper<JobEvaluationEntity> update = new UpdateWrapper<>();
            update.eq("eval_stage", ScoringModels.STAGE_AI_DEEP)
                    .eq("track_id", effectiveTrackId)
                    .and(where -> where.isNull("profile_input_hash")
                            .or().ne("profile_input_hash", profile.getProfileInputHash()))
                    .set("stale_flag", 1)
                    .set("updated_at", LocalDateTime.now());
            return evaluationMapper.update(null, update);
        });
    }

    /**
     * 当某方向绑定（或跟随默认）的母版简历内容更新时，直接将该方向未过期的 AI_DEEP 报告标记为 stale_flag = 1，
     * 避免因 user_preference_profile 未变化导致 profile_input_hash 仍一致而漏标过期。
     */
    public int markAiDeepReportsStaleForTrack(long trackId) {
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        return runInWriteLockTransaction(() -> {
            UpdateWrapper<JobEvaluationEntity> update = new UpdateWrapper<>();
            update.eq("eval_stage", ScoringModels.STAGE_AI_DEEP)
                    .eq("track_id", effectiveTrackId)
                    .and(where -> where.isNull("stale_flag").or().ne("stale_flag", 1))
                    .set("stale_flag", 1)
                    .set("updated_at", LocalDateTime.now());
            return evaluationMapper.update(null, update);
        });
    }

    public int rescoreAllBossJobs(PreferenceProfileDto profile) {
        return rescoreAllJobs(ScoringModels.PLATFORM_BOSS, profile, resolveDefaultTrackId());
    }

    public int rescoreAllJobs(String platform, PreferenceProfileDto profile) {
        return rescoreAllJobs(platform, profile, resolveDefaultTrackId());
    }

    public int rescoreAllJobs(String platform, PreferenceProfileDto profile, long trackId) {
        return rescoreAllJobs(platform, profile, trackId, false);
    }

    /** 采集完成后允许先用独立快照计算。已有事务和大批次保留原逐条计算写回路径。 */
    public int rescoreAfterScan(String platform, PreferenceProfileDto profile, Long trackId) {
        return rescoreAllJobs(platform, profile, trackId == null ? 0L : trackId, true);
    }

    private int rescoreAllJobs(String platform, PreferenceProfileDto profile, long trackId, boolean afterScan) {
        if (profile == null) return 0;
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        String p = ScoringModels.normalizePlatform(platform);
        var prepared = afterScan ? prepareScanScores(p, profile, effectiveTrackId) : null;
        int updated = runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            int warnDays = profile.getUnseenWarnDays() != null ? profile.getUnseenWarnDays() : 7;
            refreshPlatformStaleness(p, warnDays);
            List<BossJobDataEntity> jobs = loadTrackScoringViews(p, profile, effectiveTrackId);
            // 并非所有岗位写入都会递增评分版本。拿到 SQLite 写权并刷新观测状态后，
            // 再核对完整方向、同公司样本、黑名单与近期变化，任何差异均使用最新输入重算。
            if (prepared != null && prepared.version() == ScoringWriteLock.currentMutationVersion()
                    && prepared.time().toLocalDate().equals(LocalDateTime.now().toLocalDate())
                    && prepared.inputs().equals(scoringInputs(p, jobs))) {
                var existing = loadPreScreenMap(p, effectiveTrackId);
                for (var score : prepared.scores()) saveScore(score, existing);
                return prepared.scores().size();
            }
            return executePlatformRescoreBatch(p, jobs, jobs, profile, effectiveTrackId);
        });
        if (updated > 0 && ScoringModels.PLATFORM_BOSS.equals(p)) {
            long revision = revisionOf(profile);
            pendingRescores.computeIfPresent(effectiveTrackId, (id, task) -> task.revision() < revision ? null : task);
        }
        return updated;
    }

    /** 偏好保存或手动重算时，重算全部已注册平台的本地预筛评分 */
    public int rescoreAllPlatforms(PreferenceProfileDto profile) {
        return rescoreAllPlatforms(profile, resolveDefaultTrackId());
    }

    public int rescoreAllPlatforms(PreferenceProfileDto profile, long trackId) {
        if (profile == null) return 0;
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        int total = 0;
        List<String> platforms = adapterRegistry != null
                ? adapterRegistry.listAllAdapters().stream().map(PlatformJobAdapter::platform).toList()
                : List.of(ScoringModels.PLATFORM_BOSS);
        for (String p : platforms) {
            total += rescoreAllJobs(p, profile, effectiveTrackId);
        }
        return total;
    }

    public RescoreSummary rescoreBossJobsConsistent(PreferenceProfileDto profile) {
        return rescoreJobsConsistent(ScoringModels.PLATFORM_BOSS, profile, SYNC_RESCORE_LIMIT, resolveDefaultTrackId());
    }

    public RescoreSummary rescoreBossJobsConsistent(PreferenceProfileDto profile, int syncLimit) {
        return rescoreJobsConsistent(ScoringModels.PLATFORM_BOSS, profile, syncLimit, resolveDefaultTrackId());
    }

    public RescoreSummary rescoreJobsConsistent(String platform, PreferenceProfileDto profile) {
        return rescoreJobsConsistent(platform, profile, SYNC_RESCORE_LIMIT, resolveDefaultTrackId());
    }

    public RescoreSummary rescoreJobsConsistent(String platform, PreferenceProfileDto profile, long trackId) {
        return rescoreJobsConsistent(platform, profile, SYNC_RESCORE_LIMIT, trackId);
    }

    public RescoreSummary rescoreJobsConsistent(String platform, PreferenceProfileDto profile, int syncLimit) {
        return rescoreJobsConsistent(platform, profile, syncLimit, resolveDefaultTrackId());
    }

    public RescoreSummary rescoreJobsConsistent(String platform, PreferenceProfileDto profile, int syncLimit, long trackId) {
        if (profile == null || !isCurrentProfile(profile)) return new RescoreSummary(0, 0, 0, false);
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        String p = ScoringModels.normalizePlatform(platform);
        int total = loadTrackScoringViews(p, profile, effectiveTrackId).size();
        int limit = syncLimit > 0 ? syncLimit : SYNC_RESCORE_LIMIT;
        if (total <= limit) {
            int updated = total == 0 ? 0 : rescoreAllJobs(p, profile, effectiveTrackId);
            return new RescoreSummary(updated, 0, total, false);
        }

        if (!ScoringModels.PLATFORM_BOSS.equals(p)) {
            int updated = rescoreAllJobs(p, profile, effectiveTrackId);
            return new RescoreSummary(updated, 0, total, false);
        }

        PendingRescore request = new PendingRescore(revisionOf(profile));
        PendingRescore scheduled = pendingRescores.compute(effectiveTrackId, (id, previous) ->
                previous != null && previous.revision() >= request.revision() ? previous : request);
        if (scheduled != request) return new RescoreSummary(0, total, total, true);

        try {
            rescoreExecutor.submit(() -> {
                try {
                    if (pendingRescores.get(effectiveTrackId) == request) rescoreAllJobs(p, profile, effectiveTrackId);
                } catch (RuntimeException e) {
                    log.warn("后台预筛重算失败（偏好版本 {}）", request.revision(), e);
                } finally {
                    pendingRescores.remove(effectiveTrackId, request);
                }
            });
        } catch (RuntimeException e) {
            pendingRescores.remove(effectiveTrackId, request);
            throw e;
        }
        return new RescoreSummary(0, total, total, true);
    }

    private static long revisionOf(PreferenceProfileDto profile) {
        return profile.getScoringRevision() != null ? profile.getScoringRevision() : 0L;
    }

    public int rescoreCompanyBossJobs(String companyName, PreferenceProfileDto profile) {
        return rescoreCompanyJobs(ScoringModels.PLATFORM_BOSS, companyName, profile, resolveDefaultTrackId());
    }

    public int rescoreCompanyJobs(String platform, String companyName, PreferenceProfileDto profile) {
        return rescoreCompanyJobs(platform, companyName, profile, resolveDefaultTrackId());
    }

    /**
     * 跨所有已配置求职方向重评同一公司的在招与同司薪资分位（避免仅更新默认方向导致其他方向分数过期）。
     */
    public int rescoreCompanyJobsAllTracks(String platform, String companyName, PreferenceProfileDto activeProfile) {
        if (companyName == null || companyName.isBlank()) return 0;
        return rescoreCompaniesJobsAllTracks(platform, List.of(companyName), activeProfile);
    }

    /**
     * 批量跨方向重评多家公司的在招与同司薪资分位：每个求职方向仅加载一次平台轻量视图与预筛快照，
     * 将 N 家公司 × T 个方向的 N×T 次全量加载收敛为 T 次，显著缩短写锁持有时间。
     */
    public int rescoreCompaniesJobsAllTracks(String platform, Collection<String> companyNames, PreferenceProfileDto activeProfile) {
        if (companyNames == null || companyNames.isEmpty()) return 0;
        Set<String> companyKeys = new LinkedHashSet<>();
        for (String name : companyNames) {
            String key = normalizeCompanyKey(name);
            if (!key.isEmpty()) companyKeys.add(key);
        }
        if (companyKeys.isEmpty()) return 0;
        String p = ScoringModels.normalizePlatform(platform);
        if (jobTrackService == null) {
            return rescoreCompaniesJobs(p, companyKeys, activeProfile, resolveDefaultTrackId());
        }
        int updated = 0;
        for (var track : jobTrackService.listTrackEntities()) {
            PreferenceProfileDto trackProfile = jobTrackService.getProfileForTrack(track.getId());
            if (trackProfile != null) {
                updated += rescoreCompaniesJobs(p, companyKeys, trackProfile, track.getId());
            }
        }
        return updated;
    }

    public int rescoreCompanyJobs(String platform, String companyName, PreferenceProfileDto profile, long trackId) {
        if (profile == null || companyName == null || companyName.isBlank()) return 0;
        String companyKey = normalizeCompanyKey(companyName);
        if (companyKey.isEmpty()) return 0;
        return rescoreCompaniesJobs(platform, Set.of(companyKey), profile, trackId);
    }

    private int rescoreCompaniesJobs(String platform, Set<String> companyKeys, PreferenceProfileDto profile, long trackId) {
        if (profile == null || companyKeys == null || companyKeys.isEmpty()) return 0;
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        String p = ScoringModels.normalizePlatform(platform);
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            List<BossJobDataEntity> jobs = loadTrackScoringViews(p, profile, effectiveTrackId);
            if (hasIncompatibleSnapshots(jobs, loadPreScreenMap(p, effectiveTrackId), profile)) return 0;
            List<BossJobDataEntity> peers = jobs.stream()
                    .filter(job -> companyKeys.contains(normalizeCompanyKey(job.getCompanyName())))
                    .toList();
            if (peers.isEmpty()) return 0;
            return executePlatformRescoreBatch(p, jobs, peers, profile, effectiveTrackId);
        });
    }

    public int rescoreMissingPreScreenOnly(PreferenceProfileDto profile) {
        return rescoreMissingPreScreenOnly(ScoringModels.PLATFORM_BOSS, profile, resolveDefaultTrackId());
    }

    public int rescoreMissingPreScreenOnly(String platform, PreferenceProfileDto profile) {
        return rescoreMissingPreScreenOnly(platform, profile, resolveDefaultTrackId());
    }

    public int rescoreMissingPreScreenOnly(String platform, PreferenceProfileDto profile, long trackId) {
        if (profile == null) return 0;
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        String p = ScoringModels.normalizePlatform(platform);
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            List<BossJobDataEntity> jobs = loadTrackScoringViews(p, profile, effectiveTrackId);
            Map<String, JobEvaluationEntity> existing = loadPreScreenMap(p, effectiveTrackId);
            if (hasIncompatibleSnapshots(jobs, existing, profile)) return 0;
            List<BossJobDataEntity> missing = jobs.stream()
                    .filter(job -> {
                        String key = BossService.buildBossJobKey(job);
                        return !key.isBlank() && !existing.containsKey(key);
                    })
                    .toList();
            return executePlatformRescoreBatch(p, jobs, missing, profile, effectiveTrackId);
        });
    }

    /** 详情补齐后仅重评目标岗位，并保留各求职方向的偏好与版本。 */
    public int rescoreJob(String platform, long rowId, PreferenceProfileDto activeProfile) {
        String p = ScoringModels.normalizePlatform(platform);
        if (jobTrackService == null) return rescoreJobForTrack(p, rowId, activeProfile, resolveDefaultTrackId());
        int updated = 0;
        for (var track : jobTrackService.listTrackEntities()) {
            updated += rescoreJobForTrack(p, rowId, jobTrackService.getProfileForTrack(track.getId()), track.getId());
        }
        return updated;
    }

    /**
     * 单岗补抓先在写锁外计算不可变分数快照。提交临界区重新核对偏好版本、数据代次和
     * 同方向的岗位集合，旧快照失效时放弃它并按最新输入重算，绝不把一个方向的结果写入另一方向。
     */
    private int rescoreJobForTrack(String platform, long rowId, PreferenceProfileDto profile, long trackId) {
        if (profile == null) return 0;
        if (WRITE_LOCK.isHeldByCurrentThread() || TransactionSynchronizationManager.isActualTransactionActive()) {
            return runInWriteLockTransaction(() -> {
                if (!isCurrentProfile(profile)) return 0;
                String p = ScoringModels.normalizePlatform(platform);
                long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
                List<BossJobDataEntity> jobs = loadTrackScoringViews(p, profile, effectiveTrackId);
                List<BossJobDataEntity> target = jobs.stream().filter(job -> Objects.equals(job.getId(), rowId)).toList();
                return executePlatformRescoreBatch(p, jobs, target, profile, effectiveTrackId);
            });
        }
        try {
            return rescoreJobForTrackOutsideLock(platform, rowId, profile, trackId);
        } catch (RuntimeException e) {
            if (!isSqliteBusyException(e)) throw e;
            // A busy snapshot during the lock-free read falls back to the existing
            // transaction retry path instead of losing the single-job rescore.
            return runInWriteLockTransaction(() -> {
                if (!isCurrentProfile(profile)) return 0;
                String p = ScoringModels.normalizePlatform(platform);
                long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
                List<BossJobDataEntity> jobs = loadTrackScoringViews(p, profile, effectiveTrackId);
                List<BossJobDataEntity> target = jobs.stream().filter(job -> Objects.equals(job.getId(), rowId)).toList();
                return executePlatformRescoreBatch(p, jobs, target, profile, effectiveTrackId);
            });
        }
    }

    private int rescoreJobForTrackOutsideLock(String platform, long rowId, PreferenceProfileDto profile, long trackId) {
        String p = ScoringModels.normalizePlatform(platform);
        long effectiveTrackId = trackId > 0 ? trackId : resolveDefaultTrackId();
        long mutation = ScoringWriteLock.currentMutationVersion();
        LocalDateTime preparedAt = LocalDateTime.now();
        List<BossJobDataEntity> jobs = loadTrackScoringViews(p, profile, effectiveTrackId);
        List<BossJobDataEntity> target = jobs.stream().filter(job -> Objects.equals(job.getId(), rowId)).toList();
        if (target.isEmpty() || !isCurrentProfile(profile)) return 0;
        ScoringInputs inputs = scoringInputs(p, jobs);
        List<JobEvaluationEntity> prepared = new ArrayList<>(1);
        computeBatch(p, inputs, target, profile, effectiveTrackId, preparedAt, prepared::add);
        return runInWriteLockTransaction(() -> {
            if (!isCurrentProfile(profile)) return 0;
            List<BossJobDataEntity> latestJobs = loadTrackScoringViews(p, profile, effectiveTrackId);
            ScoringInputs latestInputs = scoringInputs(p, latestJobs);
            Map<String, JobEvaluationEntity> existing = loadPreScreenMap(p, effectiveTrackId);
            // 采集或偏好在计算期间变更，丢弃旧快照并以当前岗位/方向输入重算。
            if (mutation != ScoringWriteLock.currentMutationVersion()
                    || !preparedAt.toLocalDate().equals(LocalDateTime.now().toLocalDate())
                    || !inputs.equals(latestInputs)) {
                List<BossJobDataEntity> latestTarget = latestJobs.stream()
                        .filter(job -> Objects.equals(job.getId(), rowId)).toList();
                return executePlatformRescoreBatch(p, latestJobs, latestTarget, profile, effectiveTrackId);
            }
            for (JobEvaluationEntity score : prepared) saveScore(score, existing);
            return prepared.size();
        });
    }

    private static boolean hasIncompatibleSnapshots(
            List<BossJobDataEntity> jobs, Map<String, JobEvaluationEntity> existing, PreferenceProfileDto profile) {
        for (BossJobDataEntity job : jobs) {
            JobEvaluationEntity evaluation = existing.get(BossService.buildBossJobKey(job));
            if (evaluation != null && !isEvaluationCurrent(evaluation, profile)) return true;
        }
        return false;
    }

    private int runInWriteLockTransaction(IntSupplier action) {
        WRITE_LOCK.lock();
        try {
            for (int attempt = 1; ; attempt++) {
                try {
                    int updated;
                    if (transactionManager == null) {
                        updated = action.getAsInt();
                    } else {
                        TransactionTemplate transaction = new TransactionTemplate(transactionManager);
                        updated = transaction.execute(status -> {
                            // Acquire the write lock before any reads without touching a real row.
                            evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                                    .setSql("id = id").apply("1 = 0"));
                            return action.getAsInt();
                        });
                    }
                    if (TransactionSynchronizationManager.isActualTransactionActive()
                            && TransactionSynchronizationManager.isSynchronizationActive()) {
                        // A caller's enclosing transaction may still roll back.
                        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                ScoringWriteLock.markDataMutated();
                            }
                        });
                    } else {
                        ScoringWriteLock.markDataMutated();
                    }
                    return updated;
                } catch (RuntimeException e) {
                    if (!isSqliteBusyException(e) || attempt >= MAX_SQLITE_RETRY_ATTEMPTS) throw e;
                    try {
                        Thread.sleep(50L * attempt * attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        } finally {
            WRITE_LOCK.unlock();
        }
    }

    private static boolean isSqliteBusyException(Throwable t) {
        Throwable cur = t;
        int depth = 0;
        while (cur != null && depth < 12) {
            String msg = cur.getMessage();
            if (msg != null) {
                String upper = msg.toUpperCase(Locale.ROOT);
                if (upper.contains("SQLITE_BUSY") || upper.contains("DATABASE IS LOCKED") || upper.contains("DATABASE TABLE IS LOCKED")) {
                    return true;
                }
            }
            cur = cur.getCause();
            depth++;
        }
        return false;
    }

    private record ScoringInputs(List<BossJobDataEntity> jobs, BossService.BlacklistSnapshot blacklist,
                                 Map<String, List<JobChangeItemDto>> changes) {}

    private record PreparedScores(long version, LocalDateTime time, ScoringInputs inputs,
                                  List<JobEvaluationEntity> scores) {}

    private ScoringInputs scoringInputs(String platform, List<BossJobDataEntity> jobs) {
        return new ScoringInputs(jobs, loadBlacklistSnapshot(platform),
                jobChangeLogService == null ? Map.of()
                        : jobChangeLogService.loadRecentChangesByJobKey(platform, 14));
    }

    private PreparedScores prepareScanScores(String platform, PreferenceProfileDto profile, long trackId) {
        if (WRITE_LOCK.isHeldByCurrentThread() || TransactionSynchronizationManager.isActualTransactionActive()) return null;
        try {
            long version = ScoringWriteLock.currentMutationVersion();
            if (!isCurrentProfile(profile)) return null;
            var jobs = loadTrackScoringViews(platform, profile, trackId);
            if (jobs.isEmpty() || jobs.size() > SYNC_RESCORE_LIMIT) return null;
            var inputs = scoringInputs(platform, jobs);
            var scores = new ArrayList<JobEvaluationEntity>(jobs.size());
            LocalDateTime now = LocalDateTime.now();
            computeBatch(platform, inputs, jobs, profile, trackId, now, scores::add);
            return new PreparedScores(version, now, inputs, scores);
        } catch (RuntimeException e) {
            if (!isSqliteBusyException(e)) throw e;
            return null; // 使用原有整事务退避重试。
        }
    }

    private int executePlatformRescoreBatch(
            String platform, List<BossJobDataEntity> allJobsForPeerStats, List<BossJobDataEntity> batchJobs,
            PreferenceProfileDto profile, long trackId
    ) {
        if (batchJobs.isEmpty()) return 0;
        String p = ScoringModels.normalizePlatform(platform);
        var inputs = scoringInputs(p, allJobsForPeerStats);
        var existing = loadPreScreenMap(p, trackId);
        return computeBatch(p, inputs, batchJobs, profile, trackId, LocalDateTime.now(),
                score -> saveScore(score, existing));
    }

    private int computeBatch(String platform, ScoringInputs inputs, List<BossJobDataEntity> batchJobs,
                             PreferenceProfileDto profile, long trackId, LocalDateTime now,
                             java.util.function.Consumer<JobEvaluationEntity> accept) {
        int demoteDays = profile.getUnseenDemoteDays() != null ? profile.getUnseenDemoteDays() : 14;
        var peerStats = buildCompanyPeerStats(inputs.jobs(), demoteDays, now);
        int count = 0;
        for (BossJobDataEntity job : batchJobs) {
            String jobKey = BossService.buildBossJobKey(job);
            if (jobKey.isBlank()) continue;
            CompanyPeerStats peer = job.getCompanyName() == null ? null
                    : peerStats.get(normalizeCompanyKey(job.getCompanyName()));
            JobEvaluationEntity computed = evaluateSingleJob(
                    platform, job, profile, inputs.blacklist(), peer,
                    inputs.changes().getOrDefault(jobKey, Collections.emptyList()), now
            );
            computed.setTrackId(trackId);
            accept.accept(computed);
            count++;
        }
        return count;
    }

    private void saveScore(JobEvaluationEntity computed, Map<String, JobEvaluationEntity> existingByKey) {
        var existing = existingByKey.get(computed.getJobKey());
        // SQLITE_BUSY 回滚后可能重用预计算结果，不能带入上次插入回填的主键。
        computed.setId(existing == null ? null : existing.getId());
        computed.setCreatedAt(existing == null ? computed.getAnalyzedAt() : existing.getCreatedAt());
        if (existing == null) evaluationMapper.insert(computed);
        else evaluationMapper.updateById(computed);
    }

    private Map<String, JobEvaluationEntity> loadPreScreenMap(String platform, long trackId) {
        QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<>();
        qw.eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN)
                .eq("track_id", trackId);
        Map<String, JobEvaluationEntity> existingByKey = new HashMap<>();
        for (JobEvaluationEntity e : evaluationMapper.selectList(qw)) {
            if (e.getJobKey() != null) {
                existingByKey.put(e.getJobKey(), e);
            }
        }
        return existingByKey;
    }

    /**
     * 纯本地评估单条 Boss 岗位（无副作用，可直接供单元测试调用）。
     */
    public JobEvaluationEntity evaluateSingleBossJob(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackRecruiters,
            CompanyPeerStats peerStats,
            LocalDateTime now
    ) {
        return evaluateSingleJob(ScoringModels.PLATFORM_BOSS, job, profile, blackCompanies, blackJobs, blackRecruiters, peerStats, Collections.emptyList(), now);
    }

    public JobEvaluationEntity evaluateSingleBossJob(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackRecruiters,
            CompanyPeerStats peerStats,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now
    ) {
        return evaluateSingleJob(ScoringModels.PLATFORM_BOSS, job, profile, blackCompanies, blackJobs, blackRecruiters, peerStats, recentChanges, now);
    }

    public JobEvaluationEntity evaluateSingleJob(
            String platform,
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            BossService.BlacklistSnapshot blacklist,
            CompanyPeerStats peerStats,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now
    ) {
        return evaluateSingleJob(platform, job, profile, blacklist, peerStats, recentChanges, now,
                isFullDescriptionAvailable(job));
    }

    public JobEvaluationEntity evaluateSingleJob(
            String platform,
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            BossService.BlacklistSnapshot blacklist,
            CompanyPeerStats peerStats,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now,
            boolean fullDescriptionAvailable
    ) {
        BossService.BlacklistSnapshot snap = blacklist != null ? blacklist : BossService.BlacklistSnapshot.EMPTY;
        return evaluateSingleJob(platform, job, profile,
                snap.companies(), snap.jobs(), snap.jobContents(), snap.recruiters(),
                peerStats, recentChanges, now, fullDescriptionAvailable);
    }

    public JobEvaluationEntity evaluateSingleJob(
            String platform,
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackRecruiters,
            CompanyPeerStats peerStats,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now
    ) {
        return evaluateSingleJob(platform, job, profile, blackCompanies, blackJobs, Set.of(), blackRecruiters, peerStats, recentChanges, now);
    }

    public JobEvaluationEntity evaluateSingleJob(
            String platform,
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackJobContents,
            Set<String> blackRecruiters,
            CompanyPeerStats peerStats,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now
    ) {
        return evaluateSingleJob(platform, job, profile, blackCompanies, blackJobs, blackJobContents, blackRecruiters,
                peerStats, recentChanges, now, isFullDescriptionAvailable(job));
    }

    public JobEvaluationEntity evaluateSingleJob(
            String platform,
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackJobContents,
            Set<String> blackRecruiters,
            CompanyPeerStats peerStats,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now,
            boolean fullDescriptionAvailable
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        String jobKey = BossService.buildBossJobKey(job);
        List<String> labels = parseStringList(job.getJobLabels());
        BossService.SalaryInfo salaryInfo = BossService.parseSalary(job.getSalary());

        // 1. 硬红线判定
        List<String> vetoReasons = evaluateHardVetos(
                job, labels, salaryInfo, profile, blackCompanies, blackJobs, blackJobContents, blackRecruiters, fullDescriptionAvailable);
        boolean vetoTriggered = !vetoReasons.isEmpty();

        // 2. 10 维本地打分（无依据诚实标 UNKNOWN）
        Map<String, DimensionScore> dims = new LinkedHashMap<>();
        List<String> reasons = new ArrayList<>();

        DimensionScore dRole = scoreRoleSkillFit(job, labels, profile, reasons, fullDescriptionAvailable);
        DimensionScore dGrowth = scorePersonalGrowthFit(job, labels, profile, reasons);
        DimensionScore dSalary = scoreSalaryFit(job, salaryInfo, profile, reasons);
        DimensionScore dLoc = scoreLocationFit(job, labels, normPlatform, profile, reasons);
        DimensionScore dWelfare = scoreWelfareFit(job, labels, reasons);
        DimensionScore dFreshness = scoreJobFreshness(job, recentChanges, now, reasons);
        DimensionScore dCore = scoreRoleCoreness(job, salaryInfo, peerStats, reasons);
        DimensionScore dStability = scoreCompanyStability(job, profile, reasons);
        DimensionScore dFunding = unknownDimension(
                ScoringModels.DIM_PROJECT_FUNDING,
                "本地数据无法核实部门预算与项目资金，待 AI 深度查证"
        );
        DimensionScore dIndustry = unknownDimension(
                ScoringModels.DIM_INDUSTRY_OUTLOOK,
                "行业中长期景气度需结合最新行业报告，待 AI 深度查证"
        );

        dims.put(dRole.getKey(), dRole);
        dims.put(dGrowth.getKey(), dGrowth);
        dims.put(dSalary.getKey(), dSalary);
        dims.put(dLoc.getKey(), dLoc);
        dims.put(dWelfare.getKey(), dWelfare);
        dims.put(dCore.getKey(), dCore);
        dims.put(dStability.getKey(), dStability);
        dims.put(dFreshness.getKey(), dFreshness);
        dims.put(dFunding.getKey(), dFunding);
        dims.put(dIndustry.getKey(), dIndustry);

        // 3. 独立风险惩罚（与维度内部扣分严格互斥，杜绝双重扣分）
        List<String> riskNotes = new ArrayList<>();
        double riskPenalty = evaluateIndependentRiskPenalty(
                job, labels, normPlatform, profile, now, riskNotes, fullDescriptionAvailable);
        String gradeCap = ScoringAggregator.inferGradeCapFromRiskNotes(riskNotes);

        // 4. 聚合总分与互斥等级（含学历硬门槛等级封顶）
        ScoreAggregationResult agg = ScoringAggregator.aggregate(
                dims, profile.getWeights(), riskPenalty, vetoTriggered, vetoReasons, ScoringModels.STAGE_PRE_SCREEN, gradeCap
        );

        // 整理精简推荐理由（最多 4 条展示在列表首屏）
        List<String> topReasons = new ArrayList<>();
        if (vetoTriggered) {
            topReasons.add("红线：" + vetoReasons.get(0));
        }
        for (String r : reasons) {
            if (topReasons.size() >= 3) break;
            topReasons.add(r);
        }
        if (!riskNotes.isEmpty() && topReasons.size() < 4) {
            topReasons.add("风险：" + riskNotes.get(0));
        }

        JobEvaluationEntity entity = new JobEvaluationEntity();
        entity.setPlatform(normPlatform);
        entity.setSourceRowId(job.getId());
        entity.setJobKey(jobKey);
        entity.setTrackId(com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID);
        entity.setCompanyName(job.getCompanyName());
        entity.setEvalStage(ScoringModels.STAGE_PRE_SCREEN);
        entity.setTotalScore(agg.getTotalScore());
        entity.setSubjectiveScore(agg.getSubjectiveScore());
        entity.setObjectiveScore(agg.getObjectiveScore());
        entity.setRiskPenalty(agg.getRiskPenalty());
        entity.setGrade(agg.getGrade());
        entity.setQuadrantLabel(agg.getQuadrantLabel());
        entity.setVetoTriggered(vetoTriggered ? 1 : 0);
        entity.setVetoReasonsJson(toJson(vetoReasons));
        entity.setCoverageRatio(agg.getCoverageRatio());
        entity.setOverallConfidence(agg.getOverallConfidence());
        entity.setRecommendReasonsJson(toJson(topReasons));
        entity.setDimensionScoresJson(toJson(dims));
        entity.setRedFlagsJson(toJson(riskNotes));
        entity.setProfileInputHash(profile.getProfileInputHash());
        entity.setScoringRevision(profile.getScoringRevision());
        entity.setStaleFlag(0);
        entity.setPromptVersion(PRE_SCREEN_VERSION);
        entity.setAnalyzedAt(now);
        entity.setUpdatedAt(now);
        return entity;
    }

    public static Map<String, CompanyPeerStats> buildCompanyPeerStats(List<BossJobDataEntity> jobs) {
        return buildCompanyPeerStats(jobs, 14, LocalDateTime.now());
    }

    /**
     * 统计同社近期有效在招岗位（排除平台确认关闭、用户忽略及超过沉降窗口未见的旧岗）。
     */
    public static Map<String, CompanyPeerStats> buildCompanyPeerStats(
            List<BossJobDataEntity> jobs,
            int unseenDemoteDays,
            LocalDateTime now
    ) {
        Map<String, List<BossJobDataEntity>> grouped = new HashMap<>();
        LocalDateTime cutoff = (now != null) ? now.minusDays(Math.max(1, unseenDemoteDays)) : null;
        for (BossJobDataEntity j : jobs) {
            if (j.getCompanyName() == null || j.getCompanyName().isBlank()) continue;
            if (BossService.isPlatformClosed(j) || BossService.isUserIgnored(j)) continue;
            LocalDateTime recencyRef = BossService.effectiveLatestObservationAt(j);
            if (recencyRef == null) recencyRef = j.getCreatedAt();
            if (cutoff != null && recencyRef != null && recencyRef.isBefore(cutoff)) continue;
            grouped.computeIfAbsent(normalizeCompanyKey(j.getCompanyName()), k -> new ArrayList<>()).add(j);
        }
        Map<String, CompanyPeerStats> res = new HashMap<>();
        for (Map.Entry<String, List<BossJobDataEntity>> entry : grouped.entrySet()) {
            List<Double> medians = new ArrayList<>();
            for (BossJobDataEntity j : entry.getValue()) {
                BossService.SalaryInfo info = BossService.parseSalary(j.getSalary());
                if (info != null && info.medianK != null) {
                    medians.add(info.medianK);
                }
            }
            Collections.sort(medians);
            res.put(entry.getKey(), new CompanyPeerStats(entry.getValue().size(), medians));
        }
        return res;
    }

    public static String normalizeCompanyKey(String companyName) {
        if (companyName == null) return "";
        return companyName.trim().toLowerCase(Locale.ROOT)
                .replaceAll("[\\s·•・()（）]", "");
    }

    // ==================== 硬红线判定 ====================

    /**
     * 判断当前黑名单与求职方向红线配置是否依赖岗位完整说明正文（JD）：
     * 只要配置了任意「岗位正文严查」黑名单，或开启了外包/猎头代招/单休任一依赖正文的硬红线，
     * 自动投递前就必须具备非空职位说明正文，避免“先投递、后补抓才发现踩雷”。
     */
    public static boolean requiresJobDescriptionForAutoDeliver(
            PreferenceProfileDto profile,
            Set<String> blackJobContents
    ) {
        if (blackJobContents != null && !blackJobContents.isEmpty()) {
            return true;
        }
        if (profile != null && profile.getHardVetoRules() != null) {
            HardVetoRules rules = profile.getHardVetoRules();
            return rules.isVetoOutsource() || rules.isVetoHeadhunter() || rules.isVetoSingleRest();
        }
        return false;
    }

    /**
     * 结合当前岗位字段判断是否依赖完整正文：当开启学历红线且源站结构化学历为空或占位标“不限”时，
     * 同样必须等待完整正文后再做自动投递判定，防止截断摘要漏检硬门槛或误杀“优先”表述。
     */
    public static boolean requiresJobDescriptionForAutoDeliver(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackJobContents
    ) {
        if (requiresJobDescriptionForAutoDeliver(profile, blackJobContents)) {
            return true;
        }
        return job != null
                && profile != null
                && profile.getHardVetoRules() != null
                && profile.getHardVetoRules().isVetoDegreeMismatch()
                && isBlankOrUnrestrictedDegree(job.getDegree());
    }

    /**
     * 自动投递 / 自动打招呼前统一拦截检查（全平台共享同一套口径）：
     * 1. 全局黑名单（公司名 / 岗位标题与标签 / 岗位正文严查 / 招聘者姓名与职位）无条件拦截；
     * 2. 若提供当前求职方向偏好，则用户在该方向主动开启的硬红线（外包/派遣、猎头/代招、底薪、单休、学历）同样自动跳过；
     * 3. 若已启用正文黑名单或依赖正文的硬红线，但当前岗位正文尚未获取，则暂缓自动投递（仅采集入库）。
     */
    public static List<String> evaluateAutoDeliverBlockReasons(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            BossService.BlacklistSnapshot blacklist
    ) {
        return evaluateAutoDeliverBlockReasons(job, profile, blacklist, isFullDescriptionAvailable(job));
    }

    public static List<String> evaluateAutoDeliverBlockReasons(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            BossService.BlacklistSnapshot blacklist,
            boolean fullDescriptionAvailable
    ) {
        BossService.BlacklistSnapshot snap = blacklist != null ? blacklist : BossService.BlacklistSnapshot.EMPTY;
        return evaluateAutoDeliverBlockReasons(job, profile,
                snap.companies(), snap.jobs(), snap.jobContents(), snap.recruiters(), fullDescriptionAvailable);
    }

    public static List<String> evaluateAutoDeliverBlockReasons(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackJobContents,
            Set<String> blackRecruiters
    ) {
        return evaluateAutoDeliverBlockReasons(job, profile,
                blackCompanies, blackJobs, blackJobContents, blackRecruiters, isFullDescriptionAvailable(job));
    }

    public static List<String> evaluateAutoDeliverBlockReasons(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackJobContents,
            Set<String> blackRecruiters,
            boolean fullDescriptionAvailable
    ) {
        if (job == null) return List.of();
        List<String> labels = parseStringList(job.getJobLabels());
        BossService.SalaryInfo salaryInfo = BossService.parseSalary(job.getSalary());
        List<String> reasons = evaluateHardVetos(job, labels, salaryInfo, profile, blackCompanies, blackJobs, blackJobContents, blackRecruiters, fullDescriptionAvailable);
        if (reasons.isEmpty()
                && requiresJobDescriptionForAutoDeliver(job, profile, blackJobContents)
                && (!fullDescriptionAvailable || job.getJobDescription() == null || job.getJobDescription().isBlank())) {
            reasons.add("岗位正文尚未获取，已暂缓自动投递（避免漏检正文黑名单/红线）");
        }
        return reasons;
    }

    private static List<String> evaluateHardVetos(
            BossJobDataEntity job,
            List<String> labels,
            BossService.SalaryInfo salaryInfo,
            PreferenceProfileDto profile,
            Set<String> blackCompanies,
            Set<String> blackJobs,
            Set<String> blackJobContents,
            Set<String> blackRecruiters,
            boolean fullDescriptionAvailable
    ) {
        List<String> reasons = new ArrayList<>();
        // 全局黑名单无条件强制生效
        reasons.addAll(BossRecommendationService.liveBlacklistHits(
                job, blackCompanies, blackJobs, blackJobContents, blackRecruiters));
        if (profile == null) {
            return reasons;
        }
        HardVetoRules rules = profile.getHardVetoRules() != null ? profile.getHardVetoRules() : new HardVetoRules();

        String company = safe(job.getCompanyName());
        String jobName = safe(job.getJobName());
        String hrPos = safe(job.getHrPosition());
        String hrName = safe(job.getHrName());
        String jd = safe(job.getJobDescription());
        String labelsText = labels != null && !labels.isEmpty() ? String.join("\n", labels) : "";

        if (rules.isVetoOutsource()) {
            if (hasPositiveOutsourceSignal(company, jobName, jd + (labelsText.isBlank() ? "" : "\n" + labelsText))) {
                reasons.add("命中外包/驻场/派遣红线");
            }
        }
        if (rules.isVetoHeadhunter()) {
            if (hasPositiveHeadhunterSignal(company, jobName, hrPos, hrName, jd, labelsText)) {
                reasons.add("命中猎头/代招红线");
            }
        }
        if (rules.isVetoBelowFloorSalary() && profile.getHardFloorSalaryK() != null && profile.getHardFloorSalaryK() > 0) {
            if (salaryInfo != null && salaryInfo.maxK != null && salaryInfo.maxK < profile.getHardFloorSalaryK()) {
                reasons.add("薪资上限(" + salaryInfo.maxK + "K)低于底薪红线(" + profile.getHardFloorSalaryK() + "K)");
            }
        }
        if (rules.isVetoSingleRest()) {
            if (containsPositiveTerm(jd, "单休")
                    || containsPositiveTerm(jobName, "单休")
                    || containsPositiveTerm(labelsText, "单休")) {
                reasons.add("明确单休");
            }
        }
        if (rules.isVetoDegreeMismatch()) {
            // 未补全正文时 effectiveJobDegree 会跳过残缺摘要，仅信任结构化学历与标题明确门槛，与展示及扣分保持同一口径
            String reqDeg = effectiveJobDegree(job, fullDescriptionAvailable);
            int degreeGap = compareJobDegreeToUserDegree(reqDeg, profile.getUserDegree());
            if (degreeGap > 0) {
                reasons.add("学历不达标(要求" + reqDeg + " > 本人" + safe(profile.getUserDegree()) + ")");
            }
        }
        return reasons;
    }

    private static final List<String> DISPATCH_NON_EMPLOYMENT_PREFIXES = List.of(
            "出差", "差旅", "公", "海外", "出国", "境外", "任务", "工单", "故障", "车辆", "订单", "调度", "上门", "委", "分"
    );
    private static final List<String> DISPATCH_NON_EMPLOYMENT_SUFFIXES = List.of(
            "学习", "培训", "考察", "交流", "进修", "深造", "出国", "任务", "工单", "工作", "订单", "车辆", "人员去", "师傅", "团队"
    );
    private static final List<String> AGENCY_CHANNEL_SUFFIXES = List.of(
            "渠道", "供应商", "厂商", "服务商", "机构", "合作", "资源", "管理"
    );

    /**
     * 外包/驻场/派遣硬红线判定：
     * 1. 排除否定句式（非外包、无需驻场、不要求驻场、非劳务派遣、非劳务派遣制等）；
     * 2. 排除甲方管理/对接外包供应商等非本岗位用工方式描述（如「甲方直招，负责管理外包供应商」「对接外包团队」）；
     * 3. 统一在完整短语起点判定派遣语义（劳务派遣/人才派遣/派遣制/派遣工等）并规避“出差派遣/派遣学习/工单派遣工作”误杀。
     */
    public static boolean hasPositiveOutsourceSignal(String company, String jobName, String jd) {
        String[] explicitTerms = { "外包", "驻场", "人力外派" };
        String safeCompany = safe(company);
        if (!safeCompany.isBlank()) {
            for (String term : explicitTerms) {
                if (containsPositiveTerm(safeCompany, term)) {
                    return true;
                }
            }
            if (containsEmploymentDispatch(safeCompany, true)) {
                return true;
            }
        }
        String safeTitle = safe(jobName);
        if (!safeTitle.isBlank()) {
            for (String term : explicitTerms) {
                if (containsDirectEmploymentOutsource(safeTitle, term)) {
                    return true;
                }
            }
            if (containsEmploymentDispatch(safeTitle, false)) {
                return true;
            }
        }
        String safeJd = safe(jd);
        if (!safeJd.isBlank()) {
            for (String term : explicitTerms) {
                if (containsDirectEmploymentOutsource(safeJd, term)) {
                    return true;
                }
            }
            if (containsEmploymentDispatch(safeJd, false)) {
                return true;
            }
        }
        return false;
    }

    private static final List<String> COMPOUND_DISPATCH_PREFIXES = List.of(
            "劳务", "人才", "人员", "用工", "员工", "岗位", "项目"
    );

    private static boolean containsEmploymentDispatch(String text, boolean isCompanyName) {
        if (text == null || text.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        String target = "派遣";
        int idx = lower.indexOf(target);
        while (idx >= 0) {
            int end = idx + target.length();
            boolean isCompoundEmployment = idx >= 2
                    && COMPOUND_DISPATCH_PREFIXES.contains(lower.substring(idx - 2, idx));
            int phraseStart = isCompoundEmployment ? idx - 2 : idx;
            boolean negated = isPrecededByNegation(lower, phraseStart);
            boolean vendorCtx = !isCompanyName && isVendorManagementContext(lower, phraseStart, end);
            boolean nonEmploymentCtx = !isCompoundEmployment && isNonEmploymentDispatchContext(lower, idx, end);
            if (!negated && !vendorCtx && !nonEmploymentCtx) {
                return true;
            }
            idx = lower.indexOf(target, end);
        }
        return false;
    }

    private static boolean isNonEmploymentDispatchContext(String lower, int matchStart, int matchEnd) {
        String prefix = lower.substring(Math.max(0, matchStart - 4), matchStart);
        for (String p : DISPATCH_NON_EMPLOYMENT_PREFIXES) {
            if (prefix.endsWith(p)) return true;
        }
        String suffix = lower.substring(matchEnd, Math.min(lower.length(), matchEnd + 5));
        for (String s : DISPATCH_NON_EMPLOYMENT_SUFFIXES) {
            if (suffix.startsWith(s)) return true;
        }
        return false;
    }

    /**
     * 猎头 / 代招硬红线判定（不把“人力资源”泛化写死，避免误杀 HR 求职者）：
     * 1. HR 职位或称呼含 猎头 / 獵頭 / 猎聘顾问 / RPO；
     * 2. 公司名、岗位标题、标签或 JD 含正向 代招 / 猎头 / RPO（自动跳过否定句与企业内部 HR 管理猎头渠道语境）。
     */
    public static boolean hasPositiveHeadhunterSignal(
            String company, String jobName, String hrPos, String hrName, String jd, String labelsText
    ) {
        String recruiterText = (safe(hrPos) + "\n" + safe(hrName)).toLowerCase(Locale.ROOT);
        if (!recruiterText.isBlank()) {
            if (containsPositiveTerm(recruiterText, "猎头")
                    || containsPositiveTerm(recruiterText, "獵頭")
                    || containsPositiveTerm(recruiterText, "猎聘顾问")
                    || containsDirectAgencyToken(recruiterText, "rpo")) {
                return true;
            }
        }
        String[] fields = { safe(company), safe(jobName), safe(labelsText), safe(jd) };
        for (String field : fields) {
            if (field.isBlank()) continue;
            if (containsPositiveProxyHireTerm(field, "代招")
                    || containsPositiveProxyHireTerm(field, "委托招聘")
                    || containsPositiveProxyHireTerm(field, "代理招聘")) {
                return true;
            }
            if (containsDirectAgencyTerm(field, "猎头")
                    || containsDirectAgencyTerm(field, "獵頭")
                    || containsDirectAgencyToken(field, "rpo")) {
                return true;
            }
        }
        return false;
    }

    private static final List<String> PROXY_HIRE_COMPOUND_MODIFIERS = List.of(
            "第三方", "人力资源", "人力", "猎头", "机构", "中介", "外包", "劳务", "委托", "代理", "任何"
    );
    private static final List<String> PROXY_HIRE_NON_RECRUIT_ENDING_WITH_DAI = List.of(
            "现代", "时代", "年代", "世代", "替代", "一代", "二代", "三代", "历代", "换代", "迭代", "当代", "跨代", "以商代"
    );
    private static final Pattern PROXY_HIRE_VENDOR_SUFFIX = Pattern.compile(
            "^(?:供应商|厂商|服务商|合作方|渠道|机构管理|团队管理|公司管理|服务管理)");
    private static final Pattern PROXY_HIRE_DIRECT_MGMT_PREFIX = Pattern.compile(
            "(?:管理|对接|协调|统筹|评估|审核|引入|考核|采购|招采)$");
    private static final Pattern PROXY_HIRE_EXTRA_NEGATION = Pattern.compile("(?:从未|并未|尚未|绝未|未)[\\s:：]*$");

    /**
     * 统一“代招 / 第三方代招 / 委托招聘 / 代理招聘”语义判定（供硬红线、央国企 0-Key 排雷与探索寻岗共用）：
     * 1. 所有代招词统一前移复合修饰（第三方/任何/委托/猎头等）后再判否定（拦截“非第三方代招”“未委托任何第三方代招”“非第三方委托招聘”）；
     * 2. 排除“宁德时代招聘”“新一代招聘”“现代招聘”“替代招标”“代招商”等非代招词误报；
     * 3. 仅在明确“管理/对接代招供应商/渠道”语境下豁免，绝不把岗位标题中的“物业管理/采购专员（代招）”误判为供应商管理。
     */
    public static boolean containsPositiveProxyHireTerm(String text, String term) {
        if (text == null || text.isBlank() || term == null || term.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        String target = term.trim().toLowerCase(Locale.ROOT);
        int idx = lower.indexOf(target);
        while (idx >= 0) {
            int end = idx + target.length();
            if (!isFalsePositiveProxyHireOccurrence(lower, target, idx, end)) {
                int phraseStart = expandProxyHirePhraseStart(lower, idx);
                if (!isProxyHireNegated(lower, phraseStart)
                        && !isProxyHireVendorManagement(lower, phraseStart, end)) {
                    return true;
                }
            }
            idx = lower.indexOf(target, end);
        }
        return false;
    }

    private static boolean isProxyHireNegated(String lower, int phraseStart) {
        if (isPrecededByNegation(lower, phraseStart)) {
            return true;
        }
        String prefix = lower.substring(Math.max(0, phraseStart - 6), phraseStart);
        int sepIdx = Math.max(
                Math.max(prefix.lastIndexOf('，'), prefix.lastIndexOf(',')),
                Math.max(Math.max(prefix.lastIndexOf('。'), prefix.lastIndexOf('；')),
                        Math.max(prefix.lastIndexOf(';'), prefix.lastIndexOf('\n')))
        );
        if (sepIdx >= 0) {
            prefix = prefix.substring(sepIdx + 1);
        }
        return PROXY_HIRE_EXTRA_NEGATION.matcher(prefix).find();
    }

    private static boolean isProxyHireVendorManagement(String lower, int phraseStart, int matchEnd) {
        if (phraseStart > 0) {
            char prev = lower.charAt(phraseStart - 1);
            if (prev == '(' || prev == '（' || prev == '[' || prev == '【') {
                return false;
            }
        }
        String suffix = lower.substring(matchEnd, Math.min(lower.length(), matchEnd + 8));
        if (PROXY_HIRE_VENDOR_SUFFIX.matcher(suffix).find()) {
            return true;
        }
        String immediatePrefix = lower.substring(Math.max(0, phraseStart - 4), phraseStart).trim();
        return PROXY_HIRE_DIRECT_MGMT_PREFIX.matcher(immediatePrefix).find();
    }

    private static boolean isFalsePositiveProxyHireOccurrence(String lower, String target, int matchStart, int matchEnd) {
        if (!"代招".equals(target)) {
            return false;
        }
        if (matchEnd < lower.length()) {
            char next = lower.charAt(matchEnd);
            if (next == '商' || next == '标') {
                return true;
            }
        }
        // 包含当前 matchStart 处的「代」字本身，准确识别「宁德时代招聘」「新一代招聘」「替代招标」等跨词组合
        String endingWithDai = lower.substring(Math.max(0, matchStart - 2), matchStart + 1);
        for (String fp : PROXY_HIRE_NON_RECRUIT_ENDING_WITH_DAI) {
            if (endingWithDai.endsWith(fp)) {
                return true;
            }
        }
        return false;
    }

    private static int expandProxyHirePhraseStart(String lower, int matchStart) {
        int start = matchStart;
        boolean expanded = true;
        while (expanded && start > 0) {
            expanded = false;
            for (String mod : PROXY_HIRE_COMPOUND_MODIFIERS) {
                int len = mod.length();
                if (start >= len && lower.regionMatches(start - len, mod, 0, len)) {
                    start -= len;
                    expanded = true;
                    break;
                }
            }
        }
        return start;
    }

    private static boolean containsDirectAgencyTerm(String text, String term) {
        if (text == null || text.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        String target = term.toLowerCase(Locale.ROOT);
        int idx = lower.indexOf(target);
        while (idx >= 0) {
            int end = idx + target.length();
            if (!isPrecededByNegation(lower, idx)
                    && !isVendorManagementContext(lower, idx, end)
                    && !isAgencyChannelContext(lower, end)) {
                return true;
            }
            idx = lower.indexOf(target, end);
        }
        return false;
    }

    private static boolean containsDirectAgencyToken(String text, String asciiToken) {
        if (text == null || text.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        String target = asciiToken.toLowerCase(Locale.ROOT);
        int hayLen = lower.length();
        int termLen = target.length();
        int idx = lower.indexOf(target);
        while (idx >= 0) {
            int end = idx + termLen;
            boolean leftOk = idx == 0 || !isAsciiAlphaNum(lower.charAt(idx - 1));
            boolean rightOk = end >= hayLen || !isRightBoundaryBlocked(lower.charAt(end));
            if (leftOk && rightOk
                    && !isPrecededByNegation(lower, idx)
                    && !isVendorManagementContext(lower, idx, end)
                    && !isAgencyChannelContext(lower, end)) {
                return true;
            }
            idx = lower.indexOf(target, idx + 1);
        }
        return false;
    }

    private static boolean isAgencyChannelContext(String lower, int matchEnd) {
        String suffix = lower.substring(matchEnd, Math.min(lower.length(), matchEnd + 5));
        for (String s : AGENCY_CHANNEL_SUFFIXES) {
            if (suffix.startsWith(s)) return true;
        }
        return false;
    }

    private static boolean containsDirectEmploymentOutsource(String text, String term) {
        if (text == null || text.isBlank() || term == null || term.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        String target = term.trim().toLowerCase(Locale.ROOT);
        int idx = lower.indexOf(target);
        while (idx >= 0) {
            if (!isPrecededByNegation(lower, idx)
                    && !isVendorManagementContext(lower, idx, idx + target.length())) {
                return true;
            }
            idx = lower.indexOf(target, idx + target.length());
        }
        return false;
    }

    private static boolean isVendorManagementContext(String lower, int matchStart, int matchEnd) {
        // 检查词后紧跟的供应商/管理名词（如：外包供应商、外包厂商、外包服务商、外包管理、外包团队管理）
        String suffix = lower.substring(matchEnd, Math.min(lower.length(), matchEnd + 6));
        for (String noun : VENDOR_NOUNS) {
            if (suffix.startsWith(noun)) {
                return true;
            }
        }
        if (suffix.startsWith("团队管理") || suffix.startsWith("人员管理") || suffix.startsWith("合作管理")) {
            return true;
        }
        // 检查同一分句内词前紧邻的甲方管理/协同动词（如：管理外包团队、对接外包、配合驻场客户、与外包团队协同）
        int windowStart = Math.max(0, matchStart - 10);
        String prefix = lower.substring(windowStart, matchStart);
        int sepIdx = Math.max(
                Math.max(prefix.lastIndexOf('，'), prefix.lastIndexOf(',')),
                Math.max(Math.max(prefix.lastIndexOf('。'), prefix.lastIndexOf('；')),
                        Math.max(prefix.lastIndexOf(';'), prefix.lastIndexOf('\n')))
        );
        if (sepIdx >= 0) {
            prefix = prefix.substring(sepIdx + 1);
        }
        for (String verb : VENDOR_MANAGEMENT_VERBS) {
            if (prefix.contains(verb)) {
                return true;
            }
        }
        if ((prefix.endsWith("与") || prefix.endsWith("和") || prefix.endsWith("对"))
                && (suffix.startsWith("团队") || suffix.startsWith("人员") || suffix.startsWith("开发"))) {
            return true;
        }
        return false;
    }

    /**
     * 判断文本中是否存在未被否定词修饰的关键词出现（如“非外包/无需驻场/无单休/不出差”返回 false）。
     */
    public static boolean containsPositiveTerm(String text, String term) {
        if (text == null || text.isBlank() || term == null || term.isBlank()) return false;
        String lower = text.toLowerCase(Locale.ROOT);
        String target = term.trim().toLowerCase(Locale.ROOT);
        int idx = lower.indexOf(target);
        while (idx >= 0) {
            if (!isPrecededByNegation(lower, idx)) {
                return true;
            }
            idx = lower.indexOf(target, idx + target.length());
        }
        return false;
    }

    private static boolean isPrecededByNegation(String text, int matchStart) {
        if (matchStart <= 0) return false;
        int windowStart = Math.max(0, matchStart - 8);
        String prefix = text.substring(windowStart, matchStart);
        // 若前置窗口内有句号/分号/逗号/换行等分句边界，仅保留当前短语
        int sepIdx = Math.max(
                Math.max(prefix.lastIndexOf('，'), prefix.lastIndexOf(',')),
                Math.max(Math.max(prefix.lastIndexOf('。'), prefix.lastIndexOf('；')),
                        Math.max(prefix.lastIndexOf(';'), prefix.lastIndexOf('\n')))
        );
        if (sepIdx >= 0) {
            prefix = prefix.substring(sepIdx + 1);
        }
        String trimmed = prefix.replaceAll("[\\s:：/、\"'“”‘’()（）\\[\\]【】]+$", "");
        if (trimmed.endsWith("不得不")) {
            return false;
        }
        for (String neg : NEGATION_PREFIXES) {
            if (trimmed.endsWith(neg) || trimmed.contains(neg + "属") || trimmed.contains(neg + "任何")) {
                return true;
            }
        }
        return false;
    }

    /**
     * 技能/岗位词匹配：
     * - 含 ASCII 字母数字的词（如 Java / Go / AI / C++ / RAG）使用 ASCII 词边界，
     *   避免 Java 误命中 JavaScript、AI 误命中 email/detail、Go 误命中 good/golang，
     *   同时允许紧邻中文字符（如「精通Java开发」「AI应用开发」）。
     * - 纯中文词使用精确子串匹配。
     */
    public static boolean matchesTerm(String haystackLower, String rawTerm) {
        if (haystackLower == null || haystackLower.isBlank() || rawTerm == null || rawTerm.isBlank()) return false;
        String term = rawTerm.trim().toLowerCase(Locale.ROOT);
        int termLen = term.length();
        boolean startsAscii = isAsciiAlphaNum(term.charAt(0));
        char last = term.charAt(termLen - 1);
        boolean endsAscii = isAsciiAlphaNum(last);
        boolean endsPlusOrHash = last == '+' || last == '#';
        if (!startsAscii && !endsAscii && !endsPlusOrHash) {
            return haystackLower.contains(term);
        }
        int hayLen = haystackLower.length();
        int idx = haystackLower.indexOf(term);
        while (idx >= 0) {
            boolean leftOk = !startsAscii || idx == 0 || !isAsciiAlphaNum(haystackLower.charAt(idx - 1));
            int end = idx + termLen;
            boolean rightOk = (!endsAscii && !endsPlusOrHash) || end >= hayLen || !isRightBoundaryBlocked(haystackLower.charAt(end));
            if (leftOk && rightOk) {
                return true;
            }
            idx = haystackLower.indexOf(term, idx + 1);
        }
        return false;
    }

    private static boolean isAsciiAlphaNum(char ch) {
        return (ch >= 'a' && ch <= 'z') || (ch >= '0' && ch <= '9');
    }

    private static boolean isRightBoundaryBlocked(char ch) {
        return isAsciiAlphaNum(ch) || ch == '+' || ch == '#';
    }

    // ==================== 9 维本地规则打分 ====================

    private DimensionScore scoreRoleSkillFit(
            BossJobDataEntity job,
            List<String> labels,
            PreferenceProfileDto profile,
            List<String> topReasons,
            boolean fullDescriptionAvailable
    ) {
        List<String> targetRoles = PreferenceProfileService.splitAndCleanTagList(profile.getTargetRoles());
        List<String> coreSkills = PreferenceProfileService.splitAndCleanTagList(profile.getCoreSkills());
        List<String> bonusSkills = PreferenceProfileService.splitAndCleanTagList(profile.getBonusSkills());

        String titleLower = safe(job.getJobName()).toLowerCase(Locale.ROOT);
        String bodyLower = (safe(job.getJobName()) + " " + safe(job.getJobDescription()) + " "
                + safe(job.getMajorRequirements()) + " " + String.join(" ", labels))
                .toLowerCase(Locale.ROOT);

        if (targetRoles.isEmpty() && coreSkills.isEmpty() && bodyLower.isBlank()) {
            return unknownDimension(ScoringModels.DIM_ROLE_SKILL_FIT, "尚未填写目标岗位或核心技能，无法计算技能匹配度");
        }

        double score = 30.0;
        List<String> notes = new ArrayList<>();

        // 1. 目标岗位方向匹配（最多 +32 分，ASCII 词采用边界匹配防子串误命中）
        if (!targetRoles.isEmpty()) {
            int roleHits = 0;
            boolean titleHit = false;
            for (String role : targetRoles) {
                if (matchesTerm(titleLower, role)) {
                    titleHit = true;
                    roleHits += 2;
                } else if (matchesTerm(bodyLower, role)) {
                    roleHits += 1;
                }
            }
            double rolePts = Math.min(32.0, roleHits * 16.0);
            score += rolePts;
            if (titleHit) notes.add("标题直中目标方向");
            else if (roleHits > 0) notes.add("JD关联目标方向");
        } else {
            score += 16.0;
        }

        // 2. 核心技能命中率（最多 +32 分，避免 Java 命中 JavaScript / AI 命中 email 等）
        if (!coreSkills.isEmpty()) {
            int hit = 0;
            List<String> hitNames = new ArrayList<>();
            for (String skill : coreSkills) {
                if (CrossIndustrySkillCatalog.matchesProfileSkill(bodyLower, skill)) {
                    hit++;
                    if (hitNames.size() < 3) hitNames.add(skill);
                }
            }
            double ratio = (double) hit / Math.min(coreSkills.size(), 6);
            double skillPts = Math.min(32.0, ratio * 32.0);
            score += skillPts;
            if (hit > 0) {
                notes.add("核心技能命中 " + hit + "/" + coreSkills.size() + "(" + String.join("/", hitNames) + ")");
                topReasons.add("技能命中 " + hit + "/" + coreSkills.size());
            } else {
                notes.add("未命中设定核心技能");
            }
        } else {
            score += 14.0;
        }

        // 3. 加分技能（最多 +6 分）
        if (!bonusSkills.isEmpty()) {
            long bHit = bonusSkills.stream().filter(s -> CrossIndustrySkillCatalog.matchesProfileSkill(bodyLower, s)).count();
            score += Math.min(6.0, bHit * 3.0);
        }

        // 4. 经验/职级兼容度微调（仅在用户设定了期望职级时参与加减分，未设定期望职级不默认按 SENIOR 扣分）
        List<String> targetLevels = profile.getTargetLevels() != null && !profile.getTargetLevels().isEmpty()
                ? profile.getTargetLevels()
                : (profile.getTargetLevel() != null && !profile.getTargetLevel().isBlank()
                        ? List.of(profile.getTargetLevel().trim())
                        : Collections.emptyList());
        if (!targetLevels.isEmpty()) {
            int minAbsDelta = compareExperienceToTargetLevels(job.getExperience(), targetLevels);
            if (minAbsDelta == 0) {
                score += 4.0;
            } else if (minAbsDelta >= 2) {
                score -= 8.0;
                notes.add("经验要求(" + safe(job.getExperience()) + ")与期望职级跨度较大");
            }
        }

        // 5. 参考全局意向行业偏好（命中加分）
        List<String> prefIndustries = profile.getPreferredIndustries() != null ? profile.getPreferredIndustries() : Collections.emptyList();
        String jobIndustry = safe(job.getIndustry());
        if (!prefIndustries.isEmpty() && !jobIndustry.isBlank()) {
            boolean indHit = prefIndustries.stream().anyMatch(ind ->
                    jobIndustry.contains(ind) || ind.contains(jobIndustry));
            if (indHit) {
                score += 5.0;
                notes.add("命中意向行业(" + jobIndustry + ")");
            }
        }

        // 6. 本人实际学历门槛核查（独立阶梯罚分与等级封顶统一归口至 evaluateIndependentRiskPenalty，此处仅保留说明与标签，杜绝双重扣分）
        String reqDegree = effectiveJobDegree(job, fullDescriptionAvailable);
        int degreeGap = compareJobDegreeToUserDegree(reqDegree, profile.getUserDegree());
        if (degreeGap > 0) {
            notes.add("学历门槛高于本人(" + reqDegree + " > " + safe(profile.getUserDegree()) + ")");
            topReasons.add("学历门槛风险(要" + reqDegree + ")");
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 100.0));
        String confidence = !safe(job.getJobDescription()).isBlank() && (!coreSkills.isEmpty() || !targetRoles.isEmpty())
                ? "HIGH" : "MEDIUM";
        return scoredDimension(
                ScoringModels.DIM_ROLE_SKILL_FIT,
                finalScore,
                confidence,
                notes.isEmpty() ? "基础岗位方向匹配" : String.join("；", notes)
        );
    }

    private DimensionScore scorePersonalGrowthFit(
            BossJobDataEntity job,
            List<String> labels,
            PreferenceProfileDto profile,
            List<String> topReasons
    ) {
        String jd = safe(job.getJobDescription());
        String title = safe(job.getJobName());
        String labelsStr = labels != null && !labels.isEmpty() ? String.join(" ", labels) : "";
        if (jd.length() < 20 && title.isBlank() && labelsStr.isBlank()) {
            return unknownDimension(ScoringModels.DIM_PERSONAL_GROWTH_FIT, "岗位描述信息过少，暂无法判断成长空间");
        }
        String text = (title + " " + jd + " " + labelsStr).toLowerCase(Locale.ROOT);

        double score = 58.0;
        List<String> posHits = new ArrayList<>();
        List<String> negHits = new ArrayList<>();

        String[] positives = {"架构", "从0到1", "0到1", "主导", "技术负责", "高并发", "分布式", "大模型", "llm", "agent", "rag", "自研", "核心系统", "平台化", "带团队", "技术演进"};
        for (String kw : positives) {
            if (matchesTerm(text, kw)) {
                posHits.add(kw);
                score += 6.0;
            }
        }
        // 跨行业通用成长/培训/晋升线索（照顾非研发岗位）
        String[] generalGrowth = {"岗位晋升", "发展空间大", "晋升空间", "技能培训", "专业培训", "系统培训", "导师带教", "管培"};
        int generalHits = 0;
        for (String kw : generalGrowth) {
            if (matchesTerm(text, kw)) {
                posHits.add(kw);
                if (generalHits < 2) {
                    score += 4.0;
                }
                generalHits++;
            }
        }
        String[] negatives = {"外包", "驻场", "打杂", "纯维护", "简单维护", "客服", "电销"};
        for (String kw : negatives) {
            if (containsPositiveTerm(text, kw)) {
                negHits.add(kw);
                score -= 14.0;
            }
        }

        if (posHits.isEmpty() && negHits.isEmpty()) {
            return unknownDimension(ScoringModels.DIM_PERSONAL_GROWTH_FIT, "JD 未体现明确技术/职责成长信号，待 AI 深度分析");
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 15.0, 96.0));
        if (posHits.size() >= 2 && finalScore >= 76.0) {
            topReasons.add("成长线索：" + String.join("/", posHits.subList(0, Math.min(2, posHits.size()))));
        }
        String reason = (!posHits.isEmpty() ? "正向信号：" + String.join("、", posHits.subList(0, Math.min(4, posHits.size()))) : "")
                + (!negHits.isEmpty() ? (posHits.isEmpty() ? "" : "；") + "负向信号：" + String.join("、", negHits) : "");
        return scoredDimension(ScoringModels.DIM_PERSONAL_GROWTH_FIT, finalScore, "MEDIUM", reason);
    }

    private DimensionScore scoreSalaryFit(
            BossJobDataEntity job,
            BossService.SalaryInfo info,
            PreferenceProfileDto profile,
            List<String> topReasons
    ) {
        if (info == null || info.medianK == null) {
            return unknownDimension(ScoringModels.DIM_SALARY_FIT, "薪资标注为面议或无法解析");
        }
        Integer rawMin = profile.getExpectedSalaryMinK();
        Integer rawMax = profile.getExpectedSalaryMaxK();
        boolean hasMin = rawMin != null && rawMin > 0;
        boolean hasMax = rawMax != null && rawMax > 0;
        if (!hasMin && !hasMax) {
            return unknownDimension(ScoringModels.DIM_SALARY_FIT, "尚未设置期望月薪区间，暂不评价薪资匹配度");
        }
        double minExp = hasMin ? rawMin : 0;
        double maxExp = hasMax ? Math.max(minExp, rawMax) : Math.max(minExp + 5.0, minExp * 1.4);
        Integer hardFloor = profile.getHardFloorSalaryK();
        double floor = hardFloor != null && hardFloor > 0 ? hardFloor : (hasMin ? Math.max(1.0, minExp * 0.8) : 0);

        // 折算月均（把 14/15/16 薪折入等价月薪 K）
        double effectiveMonthlyK = info.medianK * (info.months != null ? info.months : 12) / 12.0;
        double score;
        String bandNote;

        if (effectiveMonthlyK < floor) {
            score = 15.0 + (effectiveMonthlyK / floor) * 28.0;
            bandNote = "低于底薪预期";
        } else if (effectiveMonthlyK >= maxExp) {
            double excessRatio = Math.min(1.0, (effectiveMonthlyK - maxExp) / Math.max(5.0, maxExp * 0.4));
            score = 90.0 + excessRatio * 10.0;
            bandNote = effectiveMonthlyK == maxExp ? "达到期望上限" : "高于期望上限";
            topReasons.add((effectiveMonthlyK == maxExp ? "薪资达标(" : "薪资超期望(") + job.getSalary() + ")");
        } else if (!hasMin) {
            score = 70.0 + 20.0 * (effectiveMonthlyK / maxExp);
            bandNote = "位于期望上限内";
            topReasons.add("薪资达标(" + job.getSalary() + ")");
        } else if (effectiveMonthlyK >= minExp) {
            double pos = maxExp > minExp ? (effectiveMonthlyK - minExp) / (maxExp - minExp) : 0.5;
            score = 74.0 + pos * 16.0;
            bandNote = "落入期望区间";
            topReasons.add("薪资达标(" + job.getSalary() + ")");
        } else {
            double pos = minExp > floor ? (effectiveMonthlyK - floor) / (minExp - floor) : 0.5;
            score = 46.0 + pos * 26.0;
            bandNote = "略低于期望下限";
        }

        // 宽薪资跨度只在本维度内部折价，绝不在 riskPenalty 重复扣分
        String spreadNote = "";
        if (info.minK != null && info.maxK != null && info.minK > 0 && ((double) info.maxK / info.minK) >= 1.8) {
            score -= 8.0;
            spreadNote = "；薪资跨度偏宽(" + info.minK + "-" + info.maxK + "K)，已折价8分";
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 100.0));
        String reason = String.format("挂牌 %s（折合月均 %.1fK），%s%s", job.getSalary(), effectiveMonthlyK, bandNote, spreadNote);
        return scoredDimension(ScoringModels.DIM_SALARY_FIT, finalScore, "HIGH", reason);
    }

    private static final String NON_WORK_REMOTE_SUFFIX =
            "(?![ \\t]*(?:进行|参加|完成)?[ \\t]*(?:视频面试|面试|笔试|技术支持|协助|运维|控制|监控))";
    private static final Pattern REMOTE_WORK_PATTERN = Pattern.compile(
            "(?:远程办公|居家办公|远程工作|(?:全|纯|可|支持)远程)" + NON_WORK_REMOTE_SUFFIX + "|\\b(?i:wfh)\\b");
    private static final Pattern HYBRID_WORK_PATTERN = Pattern.compile(
            "(?<!(?:cloud|multi|plug-in|plugin)-)\\bhybrid\\b(?![ \\t-]+(?:"
                    + "(?:video[ \\t]+)?(?:interview|screening|test|assessment)s?"
                    + "|cloud|multi[- \\t]?cloud|app|apps|application|applications|mobile|web|native"
                    + "|architecture|system|systems|infrastructure|network|networks|networking|storage|database|databases|db"
                    + "|deployment|deployments|environment|environments|platform|platforms|solution|solutions|integration|mesh|cluster|clusters"
                    + "|search|retrieval|rag|recommendation|recommendations|index|indexing|query|ai|llm|ml|algorithm|algorithms|engine|engines"
                    + "|compute|computing|core|cores|cache|encryption|graphics|data|pipeline|pipelines"
                    + "|vehicle|vehicles|car|cars|electric|ev|power|powertrain|drive|energy|battery|batteries|solar|fiber|seed|seeds"
                    + "|event|events|conference|conferences|meeting|meetings|classroom|learning|training"
                    + ")\\b)");
    private static final Pattern FULL_REMOTE_WORK_PATTERN = Pattern.compile(
            "(?:全|纯|完全|100[ \\t]*[%％])[ \\t]*远程(?:办公|工作)?+" + NON_WORK_REMOTE_SUFFIX
                    + "|\\b(?:fully[ -]+|100[ \\t]*%[ \\t]*)remote\\b"
                    + "(?![ \\t]+(?:video[ \\t]+)?(?:interview|screening|test|assessment|technical[ \\t]+support))");
    private static final String EN_REMOTE_VERB =
            "(?:support|offer|allow|permit|provide|accept|have|include|enable|consider|adopt|practice|be|become)"
                    + "(?:[ \\t]+(?:or|and)[ \\t]+(?:support|offer|allow|permit|provide|accept|have|include|enable|consider|adopt|practice|be|become))?";
    private static final String EN_REMOTE_TARGET_LEAD =
            "(?:(?:currently|generally|usually|typically|officially|strictly|truly|really|actually)[ \\t]+)*"
                    + "(?:(?:any|a|an|the)[ \\t]+)?"
                    + "(?:(?:remote|wfh|hybrid|onsite|on-site)[ \\t]+or[ \\t]+)?";
    private static final Pattern EN_PREFIX_NEGATION_PATTERN = Pattern.compile(
            "(?:"
                    + "\\b(?:not(?![ \\t]+(?:only|just)\\b)|no|never|without|rather[ \\t]+than|instead[ \\t]+of)\\b[ \\t]+" + EN_REMOTE_TARGET_LEAD
                    + "|\\b(?:(?:do|does|did|will|would|can|could|may|might)[ \\t]+not|don't|doesn't|didn't|won't|wouldn't|can't|cannot|couldn't|never|unable[ \\t]+to|fail(?:s|ed|ing)?[ \\t]+to|refuse(?:s|d)?[ \\t]+to|decline(?:s|d)?[ \\t]+to)\\b[ \\t]+"
                    + "(?:(?:currently|generally|usually|typically|officially|strictly)[ \\t]+)*"
                    + EN_REMOTE_VERB + "[ \\t]+" + EN_REMOTE_TARGET_LEAD
                    + "|\\b(?:(?:is|are|was|were)[ \\t]+(?:not(?![ \\t]+(?:only|just)\\b)|no[ \\t]+longer)|(?:isn't|aren't|wasn't|weren't)(?![ \\t]+(?:only|just)\\b))\\b[ \\t]+"
                    + "(?:(?:currently|strictly|generally|officially)[ \\t]+)*"
                    + "(?:(?:open[ \\t]+to|eligible[ \\t]+for|available[ \\t]+for|suitable[ \\t]+for|supporting|offering|allowing|permitting)[ \\t]+)?"
                    + EN_REMOTE_TARGET_LEAD
                    + "|\\bnon[- \\t]+"
                    + ")$",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EN_SUFFIX_NEGATION_PATTERN = Pattern.compile(
            "^[ \\t]*(?:(?:work(?:ing)?|roles?|positions?|jobs?|options?|arrangements?|schedules?|polic(?:y|ies)|modes?|models?|offices?|opportunit(?:y|ies))[ \\t]+){0,2}"
                    + "(?:"
                    + "(?:is|are|will[ \\t]+be|may[ \\t]+be)[ \\t]+(?:currently[ \\t]+|strictly[ \\t]+|explicitly[ \\t]+)?(?:not(?![ \\t]+(?:only|just)\\b)\\b|no[ \\t]+longer\\b|unavailable\\b|unsupported\\b|disallowed\\b|prohibited\\b|denied\\b)"
                    + "|(?:isn't|aren't)(?![ \\t]+(?:only|just)\\b)\\b"
                    + "|not[ \\t]+(?:available|supported|offered|allowed|permitted|provided|possible|applicable|open)\\b"
                    + "|(?:unavailable|unsupported)\\b"
                    + "|[:：][ \\t]*(?:no|none|n/a|false|不支持|否)\\b"
                    + ")",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern EN_CLAUSE_CONTRAST_BREAK = Pattern.compile("(?i)\\b(?:but|however)\\b");

    private static boolean hasRemoteWorkSignal(String text, Pattern pattern) {
        var matcher = pattern.matcher(text);
        while (matcher.find()) {
            if (!isNegatedRemoteWork(text, matcher.start(), matcher.end())) return true;
        }
        return false;
    }

    private static boolean isNegatedRemoteWork(String text, int matchStart, int matchEnd) {
        if (isPrecededByNegation(text, matchStart)) return true;
        String before = normalizeEnglishApostrophes(extractClauseBefore(text, matchStart));
        if (EN_PREFIX_NEGATION_PATTERN.matcher(before).find()) return true;
        String after = normalizeEnglishApostrophes(extractClauseAfter(text, matchEnd));
        return EN_SUFFIX_NEGATION_PATTERN.matcher(after).find();
    }

    private static String normalizeEnglishApostrophes(String text) {
        if (text == null || text.isEmpty()) return "";
        return text.replace('\u2019', '\'').replace('\u2018', '\'').replace('\u02BC', '\'');
    }

    private static String extractClauseBefore(String text, int matchStart) {
        int start = Math.max(0, matchStart - 64);
        for (int i = matchStart - 1; i >= start; i--) {
            char c = text.charAt(i);
            if (isRemoteClauseBoundary(c) || c == '/' || c == '(' || c == '（' || c == '[' || c == '【') {
                start = i + 1;
                break;
            }
        }
        String slice = text.substring(start, matchStart);
        var contrast = EN_CLAUSE_CONTRAST_BREAK.matcher(slice);
        int lastBreakEnd = -1;
        while (contrast.find()) {
            lastBreakEnd = contrast.end();
        }
        return lastBreakEnd >= 0 ? slice.substring(lastBreakEnd) : slice;
    }

    private static String extractClauseAfter(String text, int matchEnd) {
        int limit = Math.min(text.length(), matchEnd + 64);
        int end = limit;
        for (int i = matchEnd; i < limit; i++) {
            char c = text.charAt(i);
            if (isRemoteClauseBoundary(c) || c == ')' || c == '）' || c == ']' || c == '】') {
                end = i;
                break;
            }
        }
        return text.substring(matchEnd, end);
    }

    private static boolean isRemoteClauseBoundary(char c) {
        return c == '\n' || c == '\r' || c == '.' || c == '!' || c == '?' || c == ';' || c == ','
                || c == '。' || c == '！' || c == '？' || c == '；' || c == '，'
                || c == '|' || c == '—' || c == '–';
    }

    private static boolean listsRemoteLocation(String text) {
        return Arrays.stream(text.split("[/·,，、()（）\\[\\]【】]+"))
                .map(String::trim)
                .anyMatch(segment -> "远程".equals(segment) || "remote".equalsIgnoreCase(segment));
    }

    public static boolean isExplicitlyFullRemote(BossJobDataEntity job) {
        String location = safe(job.getLocation());
        String address = safe(job.getCompanyAddress());
        String text = String.join("\n", location, address, safe(job.getJobName()),
                safe(job.getJobLabels()), safe(job.getJobDescription())).toLowerCase(Locale.ROOT);
        return !isHybridWork(text) && hasFullRemoteSignal(location, address, text);
    }

    private static boolean isHybridWork(String text) {
        return containsPositiveTerm(text, "混合办公") || hasRemoteWorkSignal(text, HYBRID_WORK_PATTERN);
    }

    private static boolean hasFullRemoteSignal(String location, String address, String text) {
        return listsRemoteLocation(location) || listsRemoteLocation(address)
                || "远程办公".equals(location) || "居家办公".equals(location)
                || hasRemoteWorkSignal(text, FULL_REMOTE_WORK_PATTERN);
    }

    private DimensionScore scoreLocationFit(
            BossJobDataEntity job,
            List<String> labels,
            String normPlatform,
            PreferenceProfileDto profile,
            List<String> topReasons
    ) {
        String loc = safe(job.getLocation());
        String addr = safe(job.getCompanyAddress());
        String jd = safe(job.getJobDescription());
        String title = safe(job.getJobName());
        String labelsStr = labels != null ? String.join("\n", labels) : "";
        String homeCity = safe(profile.getHomeCity());
        List<String> districts = profile.getPreferredDistricts() != null ? profile.getPreferredDistricts() : Collections.emptyList();
        List<String> targetRoles = profile.getTargetRoles() != null ? profile.getTargetRoles() : Collections.emptyList();

        String fullLoc = (loc + " " + addr).toLowerCase(Locale.ROOT);
        String remoteContext = String.join("\n", loc, addr, title, labelsStr, jd).toLowerCase(Locale.ROOT);
        boolean isHybrid = isHybridWork(remoteContext);
        boolean isFullRemote = !isHybrid && (hasFullRemoteSignal(loc, addr, remoteContext)
                || hasRemoteWorkSignal(remoteContext, REMOTE_WORK_PATTERN));
        boolean onsiteOnly = "ONSITE_ONLY".equals(profile.getRemotePreference());
        if (loc.isBlank() && addr.isBlank() && (!isFullRemote || onsiteOnly)) {
            return unknownDimension(ScoringModels.DIM_LOCATION_FIT, "岗位未提供城市与办公地址");
        }

        // M5：跨境/海外岗位地点保护——避免用户仅填写国内城市时被误判为 26 分跨城低分
        boolean isOverseasJob = ScoringModels.PLATFORM_WPIN.equals(normPlatform)
                || GeoLocationService.isOverseasJobLocation(job);
        if (isOverseasJob) {
            String regionLabel = OverseasLocationCatalog.extractRegionLabel(loc, addr);
            String displayRegion = regionLabel != null ? regionLabel : (loc.isBlank() ? addr : loc);
            if (OverseasLocationCatalog.matchesUserOverseasIntent(loc, addr, homeCity, districts, targetRoles)) {
                double overseasScore = isFullRemote && !onsiteOnly ? 90.0 : 84.0;
                topReasons.add("海外地点匹配(" + displayRegion + ")");
                return scoredDimension(ScoringModels.DIM_LOCATION_FIT, overseasScore, "HIGH",
                        "命中海外/驻外意向地点（" + displayRegion + "）");
            }
            if (!onsiteOnly && isFullRemote) {
                return scoredDimension(ScoringModels.DIM_LOCATION_FIT, 78.0, "MEDIUM",
                        "海外岗位支持远程办公（" + displayRegion + "）");
            }
            return unknownDimension(ScoringModels.DIM_LOCATION_FIT,
                    "海外/驻外岗位（" + displayRegion + "），你当前仅配置国内常驻城市，不作跨城扣分惩罚");
        }

        double score;
        List<String> notes = new ArrayList<>();
        boolean nationwide = PreferenceProfileService.isNationwideCity(homeCity);

        if (homeCity.isBlank()) {
            score = 72.0;
            if (!fullLoc.isBlank()) notes.add("地点：" + (loc.isBlank() ? addr : loc));
        } else if (nationwide) {
            score = 74.0;
            String displayLoc = loc.isBlank() ? addr : loc;
            notes.add(displayLoc.isBlank() ? "全国不限城市" : "全国不限城市(" + displayLoc + ")");
        } else if (fullLoc.contains(homeCity.toLowerCase(Locale.ROOT))) {
            score = 74.0;
            notes.add("同城(" + homeCity + ")");
        } else if (!onsiteOnly && isFullRemote) {
            score = 76.0;
            notes.add("跨城但支持全远程办公");
        } else if (!onsiteOnly && isHybrid) {
            score = 42.0;
            notes.add("跨城且仅支持混合办公（仍需部分到岗）");
        } else {
            score = 26.0;
            notes.add("与常住城市(" + homeCity + ")不一致");
        }

        String matchedDistrict = null;
        if (!nationwide) {
            for (String d : districts) {
                if (!d.isBlank() && fullLoc.contains(d.toLowerCase(Locale.ROOT))) {
                    matchedDistrict = d;
                    break;
                }
            }
        }
        if (matchedDistrict != null) {
            score += 20.0;
            notes.add("命中意向商圈/区(" + matchedDistrict + ")");
            topReasons.add("商圈匹配(" + matchedDistrict + ")");
        }

        if (!onsiteOnly && (isFullRemote || isHybrid)) {
            if ("PREFER_REMOTE".equals(profile.getRemotePreference())) {
                score += isFullRemote ? 14.0 : 8.0;
                notes.add(isFullRemote ? "符合远程办公偏好" : "支持混合办公");
            } else {
                score += isFullRemote ? 6.0 : 3.0;
                notes.add(isFullRemote ? "支持远程办公" : "支持混合办公");
            }
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 100.0));
        return scoredDimension(ScoringModels.DIM_LOCATION_FIT, finalScore, homeCity.isBlank() ? "LOW" : "HIGH", String.join("；", notes));
    }

    private static boolean hasPositiveBenefit(String[] clauses, String... terms) {
        for (String clause : clauses) {
            if (clause.contains("自理") || clause.contains("自费")) continue;
            for (String term : terms) {
                if (containsPositiveTerm(clause, term)) return true;
            }
        }
        return false;
    }

    private DimensionScore scoreWelfareFit(
            BossJobDataEntity job,
            List<String> labels,
            List<String> topReasons
    ) {
        String text = String.join("\n", safe(job.getJobName()), safe(job.getJobDescription()), String.join("\n", labels))
                .toLowerCase(Locale.ROOT);
        if (text.isBlank()) {
            return unknownDimension(ScoringModels.DIM_WELFARE_FIT, "岗位未披露福利与作息信息");
        }

        double score = 60.0;
        List<String> pos = new ArrayList<>();
        List<String> neg = new ArrayList<>();
        String[] benefitClauses = text.split("[\\n。；;，,、！!？?]+");

        if (hasPositiveBenefit(benefitClauses, "周末双休", "每周双休", "双休")) {
            score += 16; pos.add("双休");
        }
        if (hasPositiveBenefit(benefitClauses, "全额公积金", "六险一金", "六险二金")) {
            score += 14; pos.add("高标准五险一金");
        } else if (hasPositiveBenefit(benefitClauses, "五险一金")) {
            score += 8; pos.add("五险一金");
        }
        if (hasPositiveBenefit(benefitClauses, "弹性")) { score += 8; pos.add("弹性工时"); }
        if (hasPositiveBenefit(benefitClauses, "年终奖", "年底双薪", "年终双薪", "13薪", "14薪", "15薪", "16薪",
                "股票", "期权", "绩效奖金", "项目奖金")) {
            score += 6; pos.add("年终/激励");
        }
        if (hasPositiveBenefit(benefitClauses, "餐补", "餐饮补贴", "餐费补贴", "房补", "住房补贴", "交通补",
                "免费三餐", "通讯补", "通讯津贴", "包食宿", "包吃住", "包吃包住", "免费提供吃住", "提供住宿",
                "免费住宿", "驻外补贴", "海外补贴", "外派津贴", "出差补贴")) {
            score += 6; pos.add("生活/驻外补贴");
        }
        if (hasPositiveBenefit(benefitClauses, "带薪年假", "补充医疗", "定期体检", "境外保险", "海外保险",
                "探亲假", "带薪回国休假")) {
            score += 5; pos.add("年假/保障");
        }
        if (hasPositiveBenefit(benefitClauses, "报销机票", "往返机票", "机票报销", "报销签证", "签证报销",
                "可协助办理工作签证", "正规工签")) {
            score += 6; pos.add("出海配套");
        }

        // 大小周/单休/高压加班只在本维度内扣分，绝不在 riskPenalty 重复扣分
        if (containsPositiveTerm(text, "大小周")) { score -= 20; neg.add("大小周"); }
        if (containsPositiveTerm(text, "单休")) { score -= 35; neg.add("单休"); }
        if (containsPositiveTerm(text, "996") || containsPositiveTerm(text, "高强度加班") || containsPositiveTerm(text, "接受加班")) { score -= 18; neg.add("加班强度信号"); }

        if (pos.isEmpty() && neg.isEmpty()) {
            return unknownDimension(ScoringModels.DIM_WELFARE_FIT, "JD 及标签未提及作息与福利细节");
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 98.0));
        if (pos.size() >= 2 && neg.isEmpty()) {
            topReasons.add("福利：" + String.join("/", pos.subList(0, Math.min(2, pos.size()))));
        }
        String reason = (!pos.isEmpty() ? "亮点：" + String.join("、", pos) : "")
                + (!neg.isEmpty() ? (pos.isEmpty() ? "" : "；") + "扣分：" + String.join("、", neg) : "");
        return scoredDimension(ScoringModels.DIM_WELFARE_FIT, finalScore, "MEDIUM", reason);
    }

    /**
     * 第 10 维：岗位新鲜度与活跃度（A 轴主观匹配，支持 0–10 星权重自由调节）。
     * 综合真实空置挂牌天数、HR 活跃度走势与近 14 天复扫异动（涨薪/放宽门槛/重启/降薪）给出本地确定性评分。
     */
    private DimensionScore scoreJobFreshness(
            BossJobDataEntity job,
            List<JobChangeItemDto> recentChanges,
            LocalDateTime now,
            List<String> topReasons
    ) {
        if (BossService.isObjectivePlatformClosed(job) || BossService.isHardManualArchived(job)) {
            return scoredDimension(ScoringModels.DIM_JOB_FRESHNESS, 10.0, "HIGH", "岗位已停止招聘 / 招满归档");
        }
        if (BossService.isStaleArchived(job)) {
            return scoredDimension(ScoringModels.DIM_JOB_FRESHNESS, 35.0, "MEDIUM", "久未扫描命中已本地软收起（尚未实测停招）");
        }
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        String hrActive = BossService.recentHrStatus(job, refNow);
        int hrRank = JobChangeLogService.hrHeatRank(hrActive);
        boolean veryActiveHr = hrRank >= 4;
        boolean warmHr = hrRank >= 3;
        boolean coldHr = hrRank == 0 || hrRank == 1;

        boolean hasMultiObservation = job.getFirstSeenAt() != null && job.getLastSeenAt() != null;
        LocalDateTime discovered = job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt();
        Long spanDays = discovered != null ? Math.max(1L, Duration.between(discovered, refNow).toDays() + 1L) : null;
        long observedDays = hasMultiObservation
                ? Duration.between(job.getFirstSeenAt(), job.getLastSeenAt()).toDays() + 1L : 0L;
        LocalDateTime published = job.getPublishedAt();
        Long publishAgeDays = (published != null && !published.isAfter(refNow.plusDays(1)))
                ? Math.max(1L, Duration.between(published, refNow).toDays() + 1L) : null;

        if (spanDays == null && publishAgeDays == null && hrRank < 0 && (recentChanges == null || recentChanges.isEmpty())) {
            return unknownDimension(ScoringModels.DIM_JOB_FRESHNESS, "缺少发现时间与 HR 活跃度信息");
        }

        List<String> notes = new ArrayList<>();
        double score = 72.0;
        boolean isBaseline = BossService.isBaselineJob(job);
        boolean platformFresh = BossService.isPlatformMarkedFresh(job);
        // 直接比较真实时间戳而非截断天数，防止 publishAgeDays 与 spanDays 仅差数小时时在一天内来回跳分支
        boolean usePublishDate = publishAgeDays != null && (discovered == null || !published.isAfter(discovered));
        boolean oldByPublishDate = usePublishDate && publishAgeDays >= 30;

        if (usePublishDate) {
            // 存在更早的原始发布时间（如国聘/24365/官网公开岗）：按原发布日如实计分，避免陈年旧岗刚采入就被误判为 90 分新岗
            if (publishAgeDays <= 3) {
                score = 90.0;
                notes.add("原发布" + publishAgeDays + "天内");
            } else if (publishAgeDays <= 7) {
                score = 82.0;
                notes.add("近期发布(" + publishAgeDays + "天前)");
            } else if (publishAgeDays <= 14) {
                score = 72.0;
                notes.add("常规在招(发布" + publishAgeDays + "天前)");
            } else if (publishAgeDays < 30) {
                score = veryActiveHr ? 65.0 : 58.0;
                notes.add("发布距今" + publishAgeDays + "天");
            } else if (publishAgeDays < 90) {
                if (warmHr) {
                    score = 52.0;
                    notes.add("原发布" + publishAgeDays + "天前但HR仍活跃(待甄别)");
                } else if (coldHr) {
                    score = 26.0;
                    notes.add("原发布" + publishAgeDays + "天前且HR偏冷(疑似僵尸)");
                } else {
                    score = 46.0;
                    notes.add("原发布距今" + publishAgeDays + "天(偏旧待核实)");
                }
            } else if (publishAgeDays < 180) {
                score = warmHr ? 42.0 : (coldHr ? 22.0 : 34.0);
                notes.add("原发布距今" + publishAgeDays + "天(较旧岗)");
            } else {
                score = warmHr ? 32.0 : 20.0;
                notes.add("原发布距今" + publishAgeDays + "天(陈年旧岗)");
            }
        } else if (spanDays != null) {
            if (spanDays <= 3) {
                if (!isBaseline) {
                    score = 90.0;
                    notes.add("增量新发现(" + spanDays + "天)");
                } else if (platformFresh) {
                    score = 88.0;
                    notes.add("平台标「最新」(追踪" + spanDays + "天)");
                } else {
                    score = 72.0;
                    notes.add("建库基线(已追踪" + spanDays + "天，原发布日未知)");
                }
            } else if (spanDays <= 7) {
                if (!isBaseline) {
                    score = 82.0;
                    notes.add("近期新岗(" + spanDays + "天)");
                } else if (platformFresh) {
                    score = 82.0;
                    notes.add("平台标「最新」(追踪" + spanDays + "天)");
                } else {
                    score = 72.0;
                    notes.add("建库基线(已追踪" + spanDays + "天，原发布日未知)");
                }
            } else if (spanDays <= 14) {
                score = 72.0;
                notes.add("常规在招(" + spanDays + "天)");
            } else if (observedDays < 30) {
                score = veryActiveHr ? 65.0 : 58.0;
                notes.add("发现距今" + spanDays + "天");
            } else {
                // 长期空置≥30天：区分「HR仍活跃（可能高门槛难招）」与「HR偏冷（疑似僵尸岗）」
                if (warmHr) {
                    score = 52.0;
                    notes.add("长挂" + spanDays + "天但HR仍活跃(待甄别)");
                } else if (coldHr) {
                    score = 26.0;
                    notes.add("持续观测" + observedDays + "天且HR偏冷(疑似僵尸)");
                } else {
                    score = 58.0;
                    notes.add("持续观测" + observedDays + "天，当前 HR 活跃度待确认");
                }
            }
        }

        // HR 活跃度修正
        if (hrRank == 4) {
            score += 8.0;
            notes.add("HR" + hrActive);
        } else if (hrRank == 3) {
            score += 3.0;
            notes.add("HR" + hrActive);
        } else if (hrRank == 1) {
            score -= 12.0;
            notes.add("HR活跃偏低(" + hrActive + ")");
        } else if (hrRank == 0) {
            score -= 24.0;
            notes.add("HR长期不活跃(" + hrActive + ")");
        }

        // 近期复扫异动修正（涨薪/放宽门槛/重启代表诚意与急招，降薪代表预算收缩）
        if (recentChanges != null && !recentChanges.isEmpty()) {
            Set<String> seenTypes = new LinkedHashSet<>();
            for (JobChangeItemDto ch : recentChanges) {
                if (ch == null || ch.getChangeType() == null || !seenTypes.add(ch.getChangeType())) continue;
                switch (ch.getChangeType()) {
                    case JobChangeLogService.TYPE_SALARY_UP -> {
                        score += 12.0;
                        notes.add("复扫捕获涨薪↑");
                        topReasons.add("近期涨薪↑");
                    }
                    case JobChangeLogService.TYPE_REQ_RELAXED -> {
                        score += 10.0;
                        notes.add("复扫捕获门槛放宽");
                        topReasons.add("门槛放宽");
                    }
                    case JobChangeLogService.TYPE_REOPENED -> {
                        score += 8.0;
                        notes.add("停招/沉寂后重启");
                        topReasons.add("重启急招");
                    }
                    case JobChangeLogService.TYPE_HR_WARMED -> {
                        score += 5.0;
                        notes.add("HR近期升温");
                    }
                    case JobChangeLogService.TYPE_SALARY_DOWN -> {
                        score -= 15.0;
                        notes.add("复扫捕获降薪↓");
                    }
                    case JobChangeLogService.TYPE_HR_COOLED -> {
                        score -= 8.0;
                        notes.add("HR近期转冷");
                    }
                    default -> {}
                }
            }
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 10.0, 98.0));
        if (finalScore >= 90.0 && !oldByPublishDate
                && (publishAgeDays == null || publishAgeDays <= 7)
                && spanDays != null && spanDays <= 7 && veryActiveHr && !coldHr && (!isBaseline || platformFresh)) {
            topReasons.add("新出热岗");
        }
        String confidence = usePublishDate
                ? "HIGH"
                : ((isBaseline && !platformFresh && (spanDays == null || spanDays <= 7))
                ? "MEDIUM"
                : (hasMultiObservation && hrRank >= 0 ? "HIGH" : "MEDIUM"));
        return scoredDimension(ScoringModels.DIM_JOB_FRESHNESS, finalScore, confidence,
                notes.isEmpty() ? "综合挂牌时长与 HR 活跃度评估" : String.join("；", notes));
    }

    private DimensionScore scoreRoleCoreness(
            BossJobDataEntity job,
            BossService.SalaryInfo salaryInfo,
            CompanyPeerStats peerStats,
            List<String> topReasons
    ) {
        String hrPos = safe(job.getHrPosition());
        String text = (safe(job.getJobName()) + " " + safe(job.getJobDescription())).toLowerCase(Locale.ROOT);

        double score = 56.0;
        int signalCount = 0;
        List<String> notes = new ArrayList<>();

        if (hrPos.contains("CTO") || hrPos.contains("VP") || hrPos.contains("总监") || hrPos.contains("创始人")
                || hrPos.contains("CEO") || hrPos.contains("首席") || hrPos.contains("负责人") || hrPos.contains("架构师")) {
            score += 20;
            signalCount++;
            notes.add("业务/技术负责人直招(" + hrPos + ")");
            topReasons.add("负责人直招");
        } else if (hrPos.contains("经理") || hrPos.contains("主管") || hrPos.contains("组长") || hrPos.toLowerCase(Locale.ROOT).contains("lead")) {
            score += 10;
            signalCount++;
            notes.add("团队管理层直招(" + hrPos + ")");
        }

        Double percentile = (peerStats != null && salaryInfo != null) ? peerStats.salaryPercentile(salaryInfo.medianK) : null;
        if (percentile != null) {
            signalCount++;
            if (percentile >= 0.7) {
                score += 14;
                notes.add("薪资居同社在招岗前30%(共" + peerStats.activeCount() + "岗)");
            } else if (percentile <= 0.25) {
                score -= 10;
                notes.add("薪资居同社在招岗后25%(共" + peerStats.activeCount() + "岗)");
            } else {
                notes.add("薪资居同社中位(共" + peerStats.activeCount() + "岗)");
            }
        }

        if (text.contains("核心业务") || text.contains("核心团队") || text.contains("主力产品") || text.contains("主航道") || text.contains("商业化")) {
            score += 10;
            signalCount++;
            notes.add("JD提及核心业务/商业化");
        }
        if (containsPositiveTerm(text, "外包") || containsPositiveTerm(text, "驻场")
                || containsPositiveTerm(text, "劳务派遣") || containsPositiveTerm(text, "临时支持")) {
            score -= 26;
            signalCount++;
            notes.add("存在外包/边缘支撑表述");
        }

        if (signalCount == 0) {
            return unknownDimension(ScoringModels.DIM_ROLE_CORENESS, "本地暂无直招职级或同社对比信号，待 AI 深度查证");
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 15.0, 95.0));
        String confidence = signalCount >= 2 ? "MEDIUM" : "LOW";
        return scoredDimension(ScoringModels.DIM_ROLE_CORENESS, finalScore, confidence, String.join("；", notes));
    }

    private static final String SCALE_QUANTITY = "((?:\\d{1,3}(?:[,，]\\d{3})+|\\d+)(?:\\.\\d+)?)"
            + "\\s*([万千]?)\\s*(人(?:员)?|名(?:员工)?|员工)?";
    private static final Pattern SCALE_RANGE_PATTERN = Pattern.compile(SCALE_QUANTITY + "\\s*[-－–—~～至到]\\s*" + SCALE_QUANTITY);
    private static final Pattern SCALE_SINGLE_PATTERN = Pattern.compile(
            "(?:(大于等于|大于|超过|不低于|不少于|至少|少于|小于|不超过|至多|[<>＜＞]=?|[≥≤])\\s*)?"
                    + SCALE_QUANTITY + "(?:\\s*(以上|以下|以内|[+＋](?:人)?))?");

    /**
     * 解析跨平台公司规模人数区间 [min, max]（覆盖 Boss / 智联 / 51job / 猎聘 / 央国企 / 外聘网全部常见格式）。
     */
    public static int[] parseCompanyScaleBounds(String scale) {
        if (scale == null || scale.isBlank()) return null;
        String s = scale.trim();
        var range = SCALE_RANGE_PATTERN.matcher(s);
        if (range.matches()) {
            // “1-2万人”共用末尾单位，“500-1千人”前端点按人数理解。
            String rightUnit = range.group(5);
            boolean usesTrailingUnit = range.group(2).isEmpty() && range.group(3) == null && !rightUnit.isEmpty();
            if (!range.group(2).isEmpty() && rightUnit.isEmpty() && range.group(6) == null) return null;
            String leftUnit = usesTrailingUnit ? rightUnit : range.group(2);
            Integer a = parseHeadcount(range.group(1), leftUnit);
            Integer b = parseHeadcount(range.group(4), rightUnit);
            if (usesTrailingUnit && a != null && b != null && a > b) {
                a = parseHeadcount(range.group(1), "");
            }
            if (a == null || b == null || (usesTrailingUnit && a > b)) return null;
            return new int[]{Math.min(a, b), Math.max(a, b)};
        }
        var single = SCALE_SINGLE_PATTERN.matcher(s);
        if (!single.matches()) return null;
        Integer n = parseHeadcount(single.group(2), single.group(3));
        if (n == null || (single.group(1) != null && single.group(5) != null)) return null;
        String qualifier = single.group(1) != null ? single.group(1) : single.group(5);
        return switch (qualifier == null ? "" : qualifier) {
            case "以上", "+", "＋", "+人", "＋人", "大于等于", "大于", "超过", "不低于", "不少于", "至少",
                    ">", "＞", ">=", "＞=", "≥" -> new int[]{n, Integer.MAX_VALUE};
            case "以下", "少于", "小于", "<", "＜" -> new int[]{0, Math.max(0, n - 1)};
            case "以内", "不超过", "至多", "<=", "＜=", "≤" -> new int[]{0, n};
            default -> new int[]{n, n};
        };
    }

    private static Integer parseHeadcount(String number, String unit) {
        int scale = switch (unit) {
            case "万" -> 4;
            case "千" -> 3;
            default -> 0;
        };
        try {
            return new BigDecimal(number.replace(",", "").replace("，", ""))
                    .scaleByPowerOfTen(scale)
                    .intValueExact();
        } catch (NumberFormatException | ArithmeticException ignored) {
            return null;
        }
    }

    private static boolean scaleBoundsOverlap(int[] a, int[] b) {
        if (a == null || b == null) return false;
        if (a[0] == a[1] || b[0] == b[1]) {
            return a[0] <= b[1] && b[0] <= a[1];
        }
        // 区间采用严格内点重叠，避免 0-20人 与 20-99人、500-1000人 与 1000-9999人 在端点相切误命中
        return a[0] < b[1] && b[0] < a[1];
    }

    private static boolean isUninformativeStage(String stage) {
        if (stage == null || stage.isBlank()) return true;
        String s = stage.trim();
        return s.equals("融资未公开") || s.equals("公开单位") || s.equals("其他") || s.equals("其它") || s.equals("未知");
    }

    static boolean isListedCompanyStage(String stage) {
        return containsPositiveTerm(stage, "上市") && !stage.contains("未上市")
                && !stage.contains("非上市") && !stage.contains("拟上市");
    }

    private static String friendlyTierLabel(String tierHint) {
        if (tierHint == null || tierHint.isBlank()) return "";
        return switch (tierHint.trim().toUpperCase(Locale.ROOT)) {
            case "CENTRAL_SOE" -> "央企";
            case "STATE_BANK" -> "国有银行";
            case "PUBLIC_INSTITUTION" -> "事业单位";
            case "PROVINCIAL_SOE" -> "省属国企";
            case "MUNICIPAL_SOE" -> "市属国企";
            case "OTHER" -> "";
            default -> tierHint.trim();
        };
    }

    private DimensionScore scoreCompanyStability(BossJobDataEntity job, PreferenceProfileDto profile, List<String> topReasons) {
        String stage = safe(job.getFinancingStage());
        String scale = safe(job.getCompanyScale());
        String tierHint = safe(job.getCompanyTier());
        String tierUpper = tierHint.toUpperCase(Locale.ROOT);
        String tierLabel = friendlyTierLabel(tierHint);
        boolean hasUsefulTier = !tierLabel.isBlank();
        boolean hasUsefulStage = !isUninformativeStage(stage);
        int[] scaleBounds = parseCompanyScaleBounds(scale);

        if (!hasUsefulStage && !hasUsefulTier && scaleBounds == null) {
            return unknownDimension(ScoringModels.DIM_COMPANY_STABILITY, "缺少公司融资阶段与规模信息");
        }

        double score = 58.0;
        boolean largeScale = scaleBounds != null && scaleBounds[0] >= 1000;
        boolean listed = isListedCompanyStage(stage);
        if (listed) score = 84.0;
        else if (tierUpper.contains("CENTRAL_SOE") || stage.contains("央企") || stage.contains("中央企业") || tierHint.contains("央企")) score = 84.0;
        else if (tierUpper.contains("STATE_BANK") || stage.contains("国有银行")) score = 82.0;
        else if (tierUpper.contains("PUBLIC_INSTITUTION") || stage.contains("事业单位") || stage.contains("机关")) score = 80.0;
        else if (tierUpper.contains("PROVINCIAL_SOE") || tierUpper.contains("MUNICIPAL_SOE")
                || stage.contains("国有") || stage.contains("国企") || stage.contains("省属") || stage.contains("市属") || tierHint.contains("国企")) score = 78.0;
        else if (stage.contains("D轮") || stage.contains("以上")) score = 78.0;
        else if (stage.contains("C轮")) score = 72.0;
        else if (stage.contains("外商独资") || stage.contains("外资") || stage.contains("外企")) score = 72.0;
        else if (stage.contains("战略融资")) score = 70.0;
        else if (stage.contains("不需要融资")) score = largeScale ? 80.0 : 68.0;
        else if (stage.contains("合资") || stage.contains("港澳台")) score = 68.0;
        else if (stage.contains("B轮")) score = 65.0;
        else if (stage.contains("股份制")) score = 64.0;
        else if (stage.contains("A轮")) score = 56.0;
        else if (stage.contains("天使")) score = 46.0;
        else if (stage.contains("未融资")) score = 48.0;

        if (scaleBounds != null) {
            if (scaleBounds[0] >= 10000) score += 8.0;
            else if (scaleBounds[0] >= 1000) score += 5.0;
            else if (scaleBounds[0] >= 500) score += 2.0;
            else if (scaleBounds[1] <= 20) score -= 10.0;
            else if (scaleBounds[1] <= 50 && scaleBounds[0] <= 1) score -= 4.0;
        }

        // 参考全局偏好中勾选的公司规模/融资阶段（规模同时支持跨平台人数区间重叠匹配）
        List<String> prefNotes = new ArrayList<>();
        if (profile != null && profile.getPreferredScales() != null && scaleBounds != null) {
            boolean scaleMatched = profile.getPreferredScales().stream()
                    .anyMatch(s -> scaleBoundsOverlap(scaleBounds, parseCompanyScaleBounds(s)));
            if (scaleMatched) {
                score += 3.0;
                prefNotes.add("符合偏好规模");
            }
        }
        if (profile != null && profile.getPreferredStages() != null && !profile.getPreferredStages().isEmpty() && hasUsefulStage) {
            if (profile.getPreferredStages().stream().filter(s -> s != null && !s.isBlank())
                    .anyMatch(s -> isListedCompanyStage(s) ? listed : stage.contains(s) || s.contains(stage))) {
                score += 3.0;
                prefNotes.add("符合偏好融资");
            }
        }

        double finalScore = ScoringAggregator.round1(ScoringAggregator.clamp(score, 20.0, 92.0));
        String displayStage = hasUsefulTier && (!hasUsefulStage || "国企".equals(stage) || "国有企业".equals(stage))
                ? tierLabel : (hasUsefulStage ? stage : tierLabel);
        if (finalScore >= 82.0) {
            topReasons.add(displayStage + (scaleBounds == null ? "" : "·" + scale));
        }
        String suffix = prefNotes.isEmpty() ? "" : "；" + String.join("、", prefNotes);
        String reason = String.format("基于基础资料(%s / %s)%s，尚未联网核查财报与舆情",
                displayStage.isBlank() ? (stage.isBlank() ? "融资/性质未知" : stage) : displayStage,
                scaleBounds == null ? "规模未知" : scale,
                suffix);
        return scoredDimension(ScoringModels.DIM_COMPANY_STABILITY, finalScore, "LOW", reason);
    }

    // ==================== 独立风险扣分（绝不与维度重复扣分） ====================

    static boolean freshnessWeighted(PreferenceProfileDto profile) {
        return profile == null || profile.getWeights() == null
                || profile.getWeights().getOrDefault(ScoringModels.DIM_JOB_FRESHNESS, 0.0) > 0.0001;
    }

    /**
     * 构造与负向排雷词完全一致的检索文本（含公司、职位、JD、行业与岗位标签），
     * 字段间以换行分隔，避免前一字段或标签末尾的否定词跨字段影响后一标签。
     */
    public static String buildExcludeHaystack(
            String companyName,
            String jobName,
            String jobDescription,
            String industry,
            List<String> labels
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append(safe(companyName)).append('\n')
                .append(safe(jobName)).append('\n')
                .append(safe(jobDescription)).append('\n')
                .append(safe(industry));
        if (labels != null && !labels.isEmpty()) {
            for (String label : labels) {
                if (label != null && !label.isBlank()) {
                    sb.append('\n').append(label.trim());
                }
            }
        }
        return sb.toString().toLowerCase(Locale.ROOT);
    }

    /**
     * 复用与评分阶段完全一致的排雷词匹配逻辑（同时校验 ASCII 词边界与中文否定前缀保护，覆盖中英及数字词如 996 / RPO / Java）。
     */
    public static boolean matchesExcludeKeyword(String haystackLower, String rawKeyword) {
        if (haystackLower == null || haystackLower.isBlank() || rawKeyword == null || rawKeyword.isBlank()) {
            return false;
        }
        String term = rawKeyword.trim().toLowerCase(Locale.ROOT);
        int termLen = term.length();
        boolean startsAscii = isAsciiAlphaNum(term.charAt(0));
        char last = term.charAt(termLen - 1);
        boolean endsAscii = isAsciiAlphaNum(last);
        boolean endsPlusOrHash = last == '+' || last == '#';
        int hayLen = haystackLower.length();
        int idx = haystackLower.indexOf(term);
        while (idx >= 0) {
            boolean leftOk = !startsAscii || idx == 0 || !isAsciiAlphaNum(haystackLower.charAt(idx - 1));
            int end = idx + termLen;
            boolean rightOk = (!endsAscii && !endsPlusOrHash) || end >= hayLen || !isRightBoundaryBlocked(haystackLower.charAt(end));
            if (leftOk && rightOk && !isPrecededByNegation(haystackLower, idx)) {
                return true;
            }
            idx = haystackLower.indexOf(term, idx + 1);
        }
        return false;
    }

    public static boolean matchesExcludeKeyword(
            String companyName,
            String jobName,
            String jobDescription,
            String industry,
            List<String> labels,
            String rawKeyword
    ) {
        return matchesExcludeKeyword(
                buildExcludeHaystack(companyName, jobName, jobDescription, industry, labels),
                rawKeyword
        );
    }

    private double evaluateIndependentRiskPenalty(
            BossJobDataEntity job,
            List<String> labels,
            String normPlatform,
            PreferenceProfileDto profile,
            LocalDateTime now,
            List<String> riskNotes,
            boolean fullDescriptionAvailable
    ) {
        double penalty = 0.0;

        // 学历硬门槛独立阶梯罚分 + 等级封顶（不与 role_skill_fit 重复扣分）：
        // - 跨 2 档及以上（如本科遇博士/博士后、大专遇硕士/博士）：-24 分，封顶 C 级；
        // - 跨 1 档且为央国企（网申系统铁门槛）：-18 分，封顶 C 级；
        // - 跨 1 档且为商业四平台（保留极少数经验破格空间）：-10 分，封顶 B 级（绝不进 S/A）。
        if (profile != null) {
            String reqDeg = effectiveJobDegree(job, fullDescriptionAvailable);
            int degreeGap = compareJobDegreeToUserDegree(reqDeg, profile.getUserDegree());
            if (degreeGap >= 2) {
                penalty += 24.0;
                riskNotes.add("学历硬门槛严重不符(要求" + reqDeg + " > 本人" + safe(profile.getUserDegree()) + "，封顶C级)");
            } else if (degreeGap == 1) {
                if (ScoringModels.PLATFORM_SOE.equals(normPlatform)) {
                    penalty += 18.0;
                    riskNotes.add("央国企学历硬门槛不符(要求" + reqDeg + " > 本人" + safe(profile.getUserDegree()) + "，封顶C级)");
                } else {
                    penalty += 10.0;
                    riskNotes.add("学历门槛高于本人(要求" + reqDeg + " > 本人" + safe(profile.getUserDegree()) + "，封顶B级)");
                }
            }
        }

        // 注：HR 长期不活跃与挂牌≥30天空置已归口至第 10 维「岗位新鲜度与活跃度」独立打分，
        // 仅在用户将该维度设为 0 星（关闭新鲜度权重）时才保留极端僵尸岗兜底风险扣分，彻底杜绝双重扣分。
        if (!freshnessWeighted(profile)) {
            String hrActive = BossService.recentHrStatus(job, now != null ? now : LocalDateTime.now());
            if (hrActive.contains("年") || hrActive.contains("半年前")) {
                penalty += 10.0;
                riskNotes.add("HR长期不活跃(" + hrActive + ")");
            }
            if (job.getFirstSeenAt() != null && job.getLastSeenAt() != null) {
                long days = Duration.between(job.getFirstSeenAt(), job.getLastSeenAt()).toDays();
                int rank = JobChangeLogService.hrHeatRank(hrActive);
                if (days >= 30 && rank >= 1 && rank < 3
                        && (rank == 1 || hrActive.contains("月") || hrActive.contains("周") || hrActive.contains("超30天"))) {
                    penalty += 6.0;
                    riskNotes.add("持续观测超" + days + "天且HR活跃偏低");
                }
            }
        }

        if (!"NOTICE".equalsIgnoreCase(job.getEntryType())) {
            // 诚实未知：未抓取到 JD 正文时仅表示待补抓，不与“查明正文简略”混淆扣分
            String jdText = safe(job.getJobDescription());
            if (!jdText.isEmpty() && jdText.length() < 30) {
                penalty += 6.0;
                riskNotes.add("岗位描述过于简略");
            }
        }
        LocalDateTime refNow = now != null ? now : LocalDateTime.now();
        if (job.getDeadlineAt() != null && job.getDeadlineAt().isBefore(refNow)) {
            penalty += 12.0;
            riskNotes.add("网申报名已截止");
        }

        // M5：0-Key 驻外/出国求职防坑红线（仅对明确高危红线扣分提醒）
        boolean overseasJob = ScoringModels.PLATFORM_WPIN.equals(normPlatform)
                || GeoLocationService.isOverseasJobLocation(job);
        if (overseasJob) {
            List<OverseasRiskTagDetector.OverseasRiskTag> overseasRisks = OverseasRiskTagDetector.detect(
                    job.getJobName(), job.getCompanyName(), job.getJobDescription(), job.getJobLabels(), true);
            for (OverseasRiskTagDetector.OverseasRiskTag tag : overseasRisks) {
                if ("HIGH".equalsIgnoreCase(tag.severity())) {
                    penalty += 18.0;
                    riskNotes.add(tag.label());
                }
            }
        }

        // 负向排雷词独立于硬红线计分，解除红线后仍保留原扣分；统一清洗去重并覆盖岗位标签。
        List<String> excludes = profile != null
                ? PreferenceProfileService.splitAndCleanTagList(profile.getExcludeKeywords())
                : Collections.emptyList();
        if (!excludes.isEmpty()) {
            String haystack = buildExcludeHaystack(
                    job.getCompanyName(), job.getJobName(), job.getJobDescription(), job.getIndustry(), labels);
            List<String> matched = new ArrayList<>();
            for (String trimmed : excludes) {
                if (matchesExcludeKeyword(haystack, trimmed)) {
                    matched.add(trimmed);
                }
            }
            if (!matched.isEmpty()) {
                penalty += Math.min(16.0, matched.size() * 8.0);
                riskNotes.add(0, "命中排雷词(" + String.join("/", matched.subList(0, Math.min(2, matched.size()))) + ")");
            }
        }

        return Math.min(32.0, penalty);
    }

    private static final Pattern DEGREE_CLAUSE_SPLIT = Pattern.compile("[\\r\\n。；;！？!?，,]+");
    private static final Pattern EXEMPT_OR_PARTIAL_CLAUSE = Pattern.compile(
            "学历不限|不限学历|学历无要求|无学历要求|不作要求|不要求学历|无需学历|放宽|除外"
                    + "|也可报名|亦可报名|均可报名"
                    + "|部分岗位|部分职位|部分专业|个别岗位|少数岗位|其他岗位|其余岗位|不同岗位"
                    + "|服务对象|招收|指导.{0,6}(?:硕士|博士|研究生)");
    private static final Pattern DEGREE_NEGATION_PREFIX = Pattern.compile(
            "(?:不(?:(?:硬性|强制|严格|刻意)(?:要求|需要|限定|限制)?|(?:要求|需要|必|必须|限于|限|用|作|需|设))?"
                    + "|无(?:需|须)?|免|未|并非|绝非|不是|非(?!全日制)|无需|无须|不必|不要|优先(?:考虑|招聘|录用|录取)?)"
                    + "(?:具备|具有|取得|获得|拥有|要求|限定|限制|限制为|符合)?[\\s:：]*$");
    private static final Pattern DEGREE_NEGATION_OR_SOFT_SUFFIX = Pattern.compile(
            "^[\\s)）】]*(?:[(（\\[【]\\s*)?(?:(?:者|人员|毕业生|同学)?(?:优先|更佳|更好|加分)|非必须|并非必须|非硬性(?:要求)?|不作硬性(?:要求)?|不是必须|不强求|也可|亦可|均可|…|\\.\\.\\.)");
    private static final Pattern DEGREE_SERVICE_OBJECT_PREFIX = Pattern.compile(
            "(?:(?:负责|主要|专门|致力于|帮助|协助|从事|承担).{0,6}(?:为|给)|面向|针对|服务于?|辅导|指导|教授|培训|招收|对接)[^要求须需具取获]*$");
    private static final Pattern DEGREE_SERVICE_OBJECT_SUFFIX = Pattern.compile(
            "^(?:的)?(?:学生|学员|群体|人群|客户|求职者|用户|考生)");
    private static final Pattern ALTERNATIVE_CLAUSE_PREFIX = Pattern.compile("^(?:或者|或|亦或)");
    private static final Pattern INTRA_CLAUSE_ALTERNATIVE = Pattern.compile("(?:或者|或|/|、)");
    private static final Pattern INTRA_CLAUSE_CONJUNCTIVE = Pattern.compile("(?:并且|且|并|同时|以及)");
    private static final Pattern HARD_DEGREE_SUFFIX_PATTERN = Pattern.compile(
            "(?:非全日制|全日制|统招|国民教育|国家承认|大学|普通高校)?\\s*"
                    + "(博士(?:后|研究生)?|硕士(?:研究生)?|研究生|本科|大专|专科|高中|中专|中技)"
                    + "(?:(?:或|及|/|、)(?:以上|及以上|博士(?:研究生)?|硕士(?:研究生)?|研究生|本科|大专|专科))*"
                    + "(?:及以上学历|及以上学位|学历及以上|学历学位|以上学历|以上学位|及以上)");
    private static final Pattern HARD_DEGREE_PREFIX_PATTERN = Pattern.compile(
            "(?:(?:最低)?学历(?:要求)?\\s*[:：为须需]?\\s*"
                    + "|(?:具有|具备|取得|获得|要求(?:为)?|须为|需为|限)\\s*(?:非全日制|全日制|统招|大学)?\\s*"
                    + "|(?:非全日制|全日制|统招)(?:大学)?\\s*)"
                    + "(博士(?:研究生)?|硕士(?:研究生)?|研究生|本科|大专|专科|高中|中专|中技)"
                    + "(?:(?:或|及|/|、)(?:博士(?:研究生)?|硕士(?:研究生)?|研究生|本科|大专|专科))*"
                    + "(?:及以上学历|及以上学位|学历及以上|学历学位|以上学历|以上学位|学历|学位|毕业生|及以上|以上|[）)】\\]]|$)");

    private record DegreeSpan(int start, int end, int rank) {}

    public static boolean isBlankOrUnrestrictedDegree(String rawDegree) {
        String raw = safe(rawDegree);
        return raw.isBlank() || raw.contains("不限");
    }

    /**
     * 当源站结构化学历留空或占位填“学历不限”时，从岗位标题/正文提取明确硬性学历门槛：
     * 1. 短语级排除否定（“不硬性要求/不强制要求/无需具备/非必须/并非必须/未取得”等）、软偏好（“优先/也可”）与截断省略号（“…”）；
     * 2. 按括号拆分，避免“必须具备本科及以上学历（有工作经验者优先）”被括号内“优先”误吞，并保留“非全日制”学历定语；
     * 3. 同一短语或同句“或/或者”替代条件取低门槛，并列必要条件（“须取得本科学历，且具有博士学位”）取高门槛。
     */
    public static String extractExplicitHardDegreeFromText(String text) {
        if (text == null || text.isBlank()) return null;
        int effectiveRank = 0;
        for (String rawClause : DEGREE_CLAUSE_SPLIT.split(text)) {
            String clause = rawClause.trim();
            if (clause.isEmpty() || EXEMPT_OR_PARTIAL_CLAUSE.matcher(clause).find()) {
                continue;
            }
            int clauseRank = extractClauseHardDegreeRank(clause);
            if (clauseRank <= 0) {
                continue;
            }
            if (effectiveRank == 0) {
                effectiveRank = clauseRank;
            } else if (ALTERNATIVE_CLAUSE_PREFIX.matcher(clause).find()) {
                effectiveRank = Math.min(effectiveRank, clauseRank);
            } else {
                effectiveRank = Math.max(effectiveRank, clauseRank);
            }
        }
        return degreeLabelForRank(effectiveRank);
    }

    private static int extractClauseHardDegreeRank(String clause) {
        List<DegreeSpan> rawSpans = new ArrayList<>();
        collectPositiveDegreeSpans(HARD_DEGREE_SUFFIX_PATTERN, clause, rawSpans);
        collectPositiveDegreeSpans(HARD_DEGREE_PREFIX_PATTERN, clause, rawSpans);
        if (rawSpans.isEmpty()) return 0;

        rawSpans.sort(Comparator.comparingInt(DegreeSpan::start)
                .thenComparingInt(s -> -(s.end() - s.start())));
        List<DegreeSpan> merged = new ArrayList<>();
        for (DegreeSpan span : rawSpans) {
            if (merged.isEmpty()) {
                merged.add(span);
                continue;
            }
            DegreeSpan last = merged.get(merged.size() - 1);
            if (span.start() < last.end()) {
                // 两套正则命中同一学历短语时合并为更长跨度，取同短语较低起点（保留“本科或硕士”语义）
                merged.set(merged.size() - 1, new DegreeSpan(
                        Math.min(last.start(), span.start()),
                        Math.max(last.end(), span.end()),
                        Math.min(last.rank(), span.rank())));
            } else {
                merged.add(span);
            }
        }

        int acc = merged.get(0).rank();
        for (int i = 1; i < merged.size(); i++) {
            DegreeSpan prev = merged.get(i - 1);
            DegreeSpan curr = merged.get(i);
            String gap = clause.substring(prev.end(), curr.start());
            boolean isAlternative = INTRA_CLAUSE_ALTERNATIVE.matcher(gap).find()
                    && !INTRA_CLAUSE_CONJUNCTIVE.matcher(gap).find();
            acc = isAlternative ? Math.min(acc, curr.rank()) : Math.max(acc, curr.rank());
        }
        return acc;
    }

    private static void collectPositiveDegreeSpans(Pattern pattern, String clause, List<DegreeSpan> out) {
        var matcher = pattern.matcher(clause);
        while (matcher.find()) {
            if (isNegatedOrNonApplicantDegreeMatch(clause, matcher.start(), matcher.end())) {
                continue;
            }
            int rank = minimumJobDegreeRank(matcher.group());
            if (rank > 0) {
                out.add(new DegreeSpan(matcher.start(), matcher.end(), rank));
            }
        }
    }

    private static boolean isNegatedOrNonApplicantDegreeMatch(String clause, int matchStart, int matchEnd) {
        String prefix = clause.substring(0, matchStart);
        String suffix = clause.substring(matchEnd);
        if (DEGREE_NEGATION_PREFIX.matcher(prefix).find()
                || DEGREE_NEGATION_OR_SOFT_SUFFIX.matcher(suffix).find()) {
            return true;
        }
        if (isPrecededByNegation(clause, matchStart)
                && !clause.startsWith("全日制", matchStart)
                && !prefix.endsWith("非全日制")) {
            return true;
        }
        return DEGREE_SERVICE_OBJECT_PREFIX.matcher(prefix).find()
                || DEGREE_SERVICE_OBJECT_SUFFIX.matcher(suffix).find();
    }

    private static String degreeLabelForRank(int rank) {
        return switch (rank) {
            case 5 -> "博士";
            case 4 -> "硕士";
            case 3 -> "本科";
            case 2 -> "大专";
            case 1 -> "高中/中专";
            default -> null;
        };
    }

    private static boolean isPostdocRoleTitle(String title) {
        if (title == null || title.isBlank()) return false;
        if (!title.contains("博士后") && !title.contains("博士生")) return false;
        return !title.contains("管理") && !title.contains("专员") && !title.contains("助理")
                && !title.contains("秘书") && !title.contains("行政") && !title.contains("服务");
    }

    /**
     * 解析岗位有效学历要求（纯读取层动态推导，绝不覆写数据库原始学历）：
     * 1. 源站已给出明确学历（非空且非“不限”）时直接采用；
     * 2. 汇总型招考公告（NOTICE）若源站留空或填占位“学历不限”，统一留空不从长正文硬猜单一门槛（多岗拆筛交由公告附件 0-Key 拆岗）；
     * 3. 普通单岗若源站留空或标“不限”，结合正文与标题提取明确硬性学历门槛，纠偏“挂不限、实高门槛”。
     */
    public static String resolveEffectiveDegree(String rawDegree, String jobName, String jobDescription, String entryType) {
        String raw = safe(rawDegree);
        boolean rawBlank = raw.isBlank();
        boolean rawUnrestricted = !rawBlank && raw.contains("不限");
        if (!rawBlank && !rawUnrestricted) {
            return raw;
        }
        if ("NOTICE".equalsIgnoreCase(safe(entryType))) {
            return "";
        }
        String fromJd = extractExplicitHardDegreeFromText(jobDescription);
        String fromTitle = extractExplicitHardDegreeFromText(jobName);
        int resolvedRank = Math.max(degreeRank(fromJd), degreeRank(fromTitle));
        if (rawBlank && isPostdocRoleTitle(safe(jobName))) {
            resolvedRank = Math.max(resolvedRank, 5);
        }
        if (resolvedRank > 0) {
            return degreeLabelForRank(resolvedRank);
        }
        return raw;
    }

    static boolean isFullDescriptionAvailable(BossJobDataEntity job) {
        return job == null || !Boolean.FALSE.equals(job.getJdComplete());
    }

    /**
     * 解析岗位有效学历要求：优先读明确结构化 degree 字段；留空或标“不限”时结合正文/标题硬门槛纠偏。
     */
    static String effectiveJobDegree(BossJobDataEntity job) {
        return effectiveJobDegree(job, isFullDescriptionAvailable(job));
    }

    static String effectiveJobDegree(BossJobDataEntity job, boolean fullDescriptionAvailable) {
        if (job == null) return "";
        return resolveEffectiveDegree(
                job.getDegree(),
                job.getJobName(),
                fullDescriptionAvailable ? job.getJobDescription() : null,
                job.getEntryType());
    }

    /**
     * 比较岗位学历要求与本人实际学历：返回 >0 表示岗位门槛严格高于本人学历
     */
    public static int compareJobDegreeToUserDegree(String jobDegree, String userDegree) {
        int userRank = degreeRank(userDegree);
        int jobRank = minimumJobDegreeRank(jobDegree);
        if (userRank <= 0 || jobRank <= 0) return 0;
        return jobRank - userRank;
    }

    private static final java.util.regex.Pattern DEGREE_LEVEL = java.util.regex.Pattern.compile(
            "博士(?:后|研究生)?|硕士(?:研究生)?|研究生|本科|大专|专科|高中|中专|中技");

    private static int minimumJobDegreeRank(String degree) {
        if (degree == null || degree.isBlank() || degree.contains("不限")) return 0;
        var levels = DEGREE_LEVEL.matcher(degree);
        int minimum = 0;
        while (levels.find()) {
            int rank = degreeRank(levels.group());
            if (minimum == 0 || rank < minimum) minimum = rank;
        }
        return minimum;
    }

    private static int degreeRank(String degree) {
        if (degree == null || degree.isBlank() || degree.contains("不限")) return 0;
        if (degree.contains("博士")) return 5;
        if (degree.contains("硕士") || degree.contains("研究生")) return 4;
        if (degree.contains("本科")) return 3;
        if (degree.contains("大专") || degree.contains("专科")) return 2;
        if (degree.contains("高中") || degree.contains("中专") || degree.contains("中技")) return 1;
        return 0;
    }

    // ==================== 工具方法 ====================

    private static DimensionScore scoredDimension(String key, double score, String confidence, String reason) {
        DimensionMeta meta = ScoringModels.DIMENSION_META_MAP.get(key);
        return DimensionScore.builder()
                .key(key)
                .label(meta != null ? meta.getLabel() : key)
                .axis(meta != null ? meta.getAxis() : ScoringModels.AXIS_SUBJECTIVE)
                .status(ScoringModels.STATUS_SCORED)
                .score(score)
                .confidence(confidence)
                .reason(reason)
                .build();
    }

    private static DimensionScore unknownDimension(String key, String reason) {
        DimensionMeta meta = ScoringModels.DIMENSION_META_MAP.get(key);
        return DimensionScore.builder()
                .key(key)
                .label(meta != null ? meta.getLabel() : key)
                .axis(meta != null ? meta.getAxis() : ScoringModels.AXIS_OBJECTIVE)
                .status(ScoringModels.STATUS_UNKNOWN)
                .score(null)
                .confidence("UNKNOWN")
                .reason(reason)
                .build();
    }

    private static int compareExperienceToTargetLevels(String expRaw, List<String> targetLevels) {
        if (expRaw == null || expRaw.isBlank()) return -1;
        String s = expRaw.trim();
        if (s.contains("不限") || s.contains("无需") || s.contains("无经验")) return 0;
        int expRank = JobChangeLogService.experienceRank(s);
        if (expRank < 0) return -1;
        int jobLvl = switch (expRank) {
            case 0, 1, 2 -> 1; // 应届/在校/1年以内/1-3年/1-2年以上
            case 3 -> 2;       // 3-5年/3年以上/2-4年
            case 4 -> 3;       // 5-10年/5年以上/5-7年/8年以上
            case 5 -> 4;       // 10年以上
            default -> -1;
        };
        if (jobLvl < 0) return -1;

        if (targetLevels == null || targetLevels.isEmpty()) return -1;
        int minAbs = Integer.MAX_VALUE;
        for (String level : targetLevels) {
            if (level == null || level.isBlank()) continue;
            int userLvl = switch (level.trim()) {
                case "JUNIOR" -> 1;
                case "MID" -> 2;
                case "SENIOR" -> 3;
                case "STAFF_EXPERT", "MANAGER" -> 4;
                default -> -1;
            };
            if (userLvl < 0) continue;
            minAbs = Math.min(minAbs, Math.abs(jobLvl - userLvl));
        }
        return minAbs == Integer.MAX_VALUE ? -1 : minAbs;
    }

    private static boolean containsAny(String text, Set<String> terms) {
        if (text == null || text.isBlank() || terms == null || terms.isEmpty()) return false;
        for (String term : terms) {
            if (term != null && !term.isBlank() && text.contains(term)) return true;
        }
        return false;
    }

    private static Set<String> safeSet(Set<String> s) {
        return s != null ? s : Collections.emptySet();
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    public static Map<String, DimensionScore> parseDimensions(String json) {
        if (json == null || json.isBlank()) return new LinkedHashMap<>();
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    public static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        String trimmed = json.trim();
        if (trimmed.startsWith("[")) {
            try {
                List<String> parsed = MAPPER.readValue(trimmed, new TypeReference<>() {});
                return parsed != null ? parsed : new ArrayList<>();
            } catch (Exception ignored) {
                // fall through to delimited fallback
            }
        }
        // 兼容旧版或非 Boss 平台以逗号/分号分隔写入的标签串（如 "双休,五险一金"）
        List<String> out = new ArrayList<>();
        for (String token : trimmed.split("[,，;；、|]+")) {
            String clean = token.trim();
            if (!clean.isEmpty()) {
                out.add(clean);
            }
        }
        return out;
    }

    private static String toJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return null;
        }
    }
}
