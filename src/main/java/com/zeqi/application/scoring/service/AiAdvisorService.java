package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.Phase3Models;
import com.zeqi.application.scoring.dto.Phase3Models.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 「AI 参谋」决策池查询与自动/手动双通道入池策略服务。
 * <p>
 * 负责：
 * 1. 维护自动研判入池条件（规则初筛 S / S+A 级、仅未投递、每日额度上限）并持久化到 config 表；
 * 2. 聚合所有已研判及排队中/近期失败的 Boss 岗位，按行动结论优先级（优先投 → 先核实 → 保底 → 跳过）产出决策池；
 * 3. 在增量扫描结束或用户点击「一键扫描未分析 S/A 岗入队」时，安全限额送入 JobAnalysisQueueService。
 */
@Slf4j
@Service
public class AiAdvisorService {

    public static final String CFG_AUTO_ENABLED = "AI_ADVISOR_AUTO_ENABLED";
    public static final String CFG_AUTO_RULE = "AI_ADVISOR_AUTO_RULE";
    public static final String CFG_AUTO_MIN_SCORE = "AI_ADVISOR_AUTO_MIN_SCORE";
    public static final String CFG_AUTO_GRADES = "AI_ADVISOR_AUTO_GRADES";
    public static final String CFG_DAILY_LIMIT = "AI_ADVISOR_DAILY_LIMIT";
    public static final String CFG_CONCURRENCY = "AI_ADVISOR_CONCURRENCY";
    public static final String CFG_ONLY_UNDELIVERED = "AI_ADVISOR_ONLY_UNDELIVERED";
    public static final String CFG_SCORING_STYLE = "AI_ADVISOR_SCORING_STYLE";
    public static final String CFG_STAGE1_PROMPT = "AI_ADVISOR_STAGE1_PROMPT";
    public static final String CFG_STAGE2_PROMPT = "AI_ADVISOR_STAGE2_PROMPT";

    public static final int DEFAULT_DAILY_LIMIT = 10;
    public static final int UNLIMITED_DAILY_LIMIT = 0;
    public static final int SOFT_WARN_DAILY_LIMIT = 50;
    public static final int DEFAULT_CONCURRENCY = 1;
    public static final int MIN_CONCURRENCY = 1;
    public static final int SOFT_WARN_CONCURRENCY = 5;
    public static final int MAX_CONCURRENCY = 32;
    private static final int POLICY_PREVIEW_ELIGIBLE_CAP = 500;

    private final ConfigService configService;
    private final BossService bossService;
    private final JobEvaluationMapper evaluationMapper;
    private final JobAnalysisQueueService jobAnalysisQueueService;
    private final AiDeepAnalysisService aiDeepAnalysisService;
    private final WebSearchService webSearchService;

    @Autowired(required = false)
    private ApplicationTrackerService applicationTrackerService;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    private long resolveDefaultTrackId() {
        return jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
    }

    public void setApplicationTrackerServiceForTesting(ApplicationTrackerService applicationTrackerService) {
        this.applicationTrackerService = applicationTrackerService;
    }

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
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

    private Set<String> loadBlackCompanies(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.getRequired(p).getBlackCompanies();
        }
        return bossService != null ? bossService.getBlackCompanies() : Set.of();
    }

    private Set<String> loadBlackJobs(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.getRequired(p).getBlackJobs();
        }
        return bossService != null ? bossService.getBlackJobs() : Set.of();
    }

    private Set<String> loadBlackRecruiters(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.getRequired(p).getBlackRecruiters();
        }
        return bossService != null ? bossService.getBlackRecruiters() : Set.of();
    }

    @Autowired
    public AiAdvisorService(
            ConfigService configService,
            BossService bossService,
            JobEvaluationMapper evaluationMapper,
            JobAnalysisQueueService jobAnalysisQueueService,
            AiDeepAnalysisService aiDeepAnalysisService,
            WebSearchService webSearchService
    ) {
        this.configService = configService;
        this.bossService = bossService;
        this.evaluationMapper = evaluationMapper;
        this.jobAnalysisQueueService = jobAnalysisQueueService;
        this.aiDeepAnalysisService = aiDeepAnalysisService;
        this.webSearchService = webSearchService;
    }

    /** 计划页只读取策略、额度和模型可用性，无须加载整个平台的岗位池。 */
    public Map<String, Object> planSummary() {
        int used = jobAnalysisQueueService.advisorQuotaUsed(LocalDateTime.now());
        return Map.of("success", true, "configured", aiDeepAnalysisService.isAiConfigured(),
                "policy", AiAdvisorPolicyDto.builder()
                        .autoEnabled(parseBool(configService.getConfigValue(CFG_AUTO_ENABLED), false))
                        .autoRule("SCORE".equals(configService.getConfigValue(CFG_AUTO_RULE)) ? "SCORE" : "GRADE")
                        .autoMinScore(configuredMinScore())
                        .autoGrades(parseGrades(configService.getConfigValue(CFG_AUTO_GRADES)))
                        .dailyLimit(parseDailyLimit(configService.getConfigValue(CFG_DAILY_LIMIT)))
                        .concurrency(parseConcurrency(configService.getConfigValue(CFG_CONCURRENCY)))
                        .onlyUndelivered(parseBool(configService.getConfigValue(CFG_ONLY_UNDELIVERED), true))
                        .todayQuotaUsed(used).build());
    }

    public AiAdvisorPolicyDto getPolicy() {
        return getPolicy(ScoringModels.PLATFORM_BOSS, null);
    }

    public AiAdvisorPolicyDto getPolicy(String platform) {
        return getPolicy(platform, null, null);
    }

    public AiAdvisorPolicyDto getPolicy(String platform, Long trackId) {
        return getPolicy(platform, null, trackId);
    }

    private AiAdvisorPolicyDto getPolicy(String platform, List<Long> candidateJobIds, Long requestedTrackId) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        boolean autoEnabled = parseBool(configService != null ? configService.getConfigValue(CFG_AUTO_ENABLED) : null, false);
        List<String> autoGrades = parseGrades(configService != null ? configService.getConfigValue(CFG_AUTO_GRADES) : null);
        boolean byScore = configService != null && "SCORE".equals(configService.getConfigValue(CFG_AUTO_RULE));
        int minScore = configuredMinScore();
        int dailyLimit = parseDailyLimit(configService != null ? configService.getConfigValue(CFG_DAILY_LIMIT) : null);
        int concurrency = parseConcurrency(configService != null ? configService.getConfigValue(CFG_CONCURRENCY) : null);
        boolean onlyUndelivered = parseBool(configService != null ? configService.getConfigValue(CFG_ONLY_UNDELIVERED) : null, true);

        long effectiveTrackId = (requestedTrackId != null && requestedTrackId > 0) ? requestedTrackId : resolveDefaultTrackId();
        Map<String, JobEvaluationEntity> preMap = loadStageMap(normPlatform, ScoringModels.STAGE_PRE_SCREEN, effectiveTrackId);
        Map<String, JobEvaluationEntity> aiMap = loadStageMap(normPlatform, ScoringModels.STAGE_AI_DEEP, effectiveTrackId);
        Set<String> activeKeys = loadActiveTaskJobKeys(normPlatform, effectiveTrackId);

        int todayAnalyzed = countTodayAnalyzed(aiMap.values());
        List<Long> eligibleIds = findEligibleJobIds(normPlatform, autoGrades, byScore ? minScore : null, onlyUndelivered, preMap, aiMap, activeKeys, candidateJobIds, requestedTrackId);

        return AiAdvisorPolicyDto.builder()
                .autoEnabled(autoEnabled)
                .autoGrades(autoGrades)
                .autoRule(byScore ? "SCORE" : "GRADE")
                .autoMinScore(minScore)
                .dailyLimit(dailyLimit)
                .concurrency(concurrency)
                .onlyUndelivered(onlyUndelivered)
                .todayAnalyzedCount(todayAnalyzed)
                .todayQuotaUsed(jobAnalysisQueueService != null ? jobAnalysisQueueService.advisorQuotaUsed(LocalDateTime.now()) : todayAnalyzed)
                .eligibleUnanalyzedCount(eligibleIds.size())
                .eligibleJobIds(eligibleIds.size() > POLICY_PREVIEW_ELIGIBLE_CAP
                        ? new ArrayList<>(eligibleIds.subList(0, POLICY_PREVIEW_ELIGIBLE_CAP))
                        : eligibleIds)
                .build();
    }

    public AiAdvisorPolicyDto savePolicy(AiAdvisorPolicyDto req) {
        return savePolicy(ScoringModels.PLATFORM_BOSS, req);
    }

    public AiAdvisorPolicyDto savePolicy(String platform, AiAdvisorPolicyDto req) {
        if (req == null) {
            return getPolicy(platform);
        }
        List<String> normalizedGrades = normalizeGradesList(req.getAutoGrades());
        Integer concurrency = req.getConcurrency();

        if (configService != null) {
            Map<String, String> map = new LinkedHashMap<>();
            map.put(CFG_AUTO_ENABLED, req.isAutoEnabled() ? "1" : "0");
            if (req.getAutoRule() != null) {
                if (!Set.of("GRADE", "SCORE").contains(req.getAutoRule())) throw new IllegalArgumentException("请选择等级或分数");
                map.put(CFG_AUTO_RULE, req.getAutoRule());
            }
            if (req.getAutoMinScore() != null) {
                if (req.getAutoMinScore() < 0 || req.getAutoMinScore() > 100) throw new IllegalArgumentException("规则分须在 0～100 之间");
                map.put(CFG_AUTO_MIN_SCORE, req.getAutoMinScore().toString());
            }
            map.put(CFG_AUTO_GRADES, String.join(",", normalizedGrades));
            map.put(CFG_ONLY_UNDELIVERED, req.isOnlyUndelivered() ? "1" : "0");
            if (req.getDailyLimit() != null) {
                map.put(CFG_DAILY_LIMIT, String.valueOf(normalizeDailyLimit(req.getDailyLimit())));
            }
            if (concurrency != null) {
                int normalizedConcurrency = clampConcurrency(concurrency);
                map.put(CFG_CONCURRENCY, String.valueOf(normalizedConcurrency));
                configService.batchUpdateConfigs(map, () -> {
                    if (jobAnalysisQueueService != null) jobAnalysisQueueService.setConcurrency(normalizedConcurrency);
                });
            } else {
                configService.batchUpdateConfigs(map);
            }
        } else if (jobAnalysisQueueService != null && concurrency != null) {
            jobAnalysisQueueService.setConcurrency(concurrency);
        }
        return getPolicy(platform);
    }

    /**
     * 读取「AI 参谋」高级提示词与打分风格配置（同时下发各风格默认模板与受保护契约说明，便于前端透明查看与安全微调）。
     */
    public Map<String, Object> getPromptConfig() {
        String scoringStyle = AiDeepAnalysisService.normalizeScoringStyle(
                configService != null ? configService.getConfigValue(CFG_SCORING_STYLE) : null
        );
        String stage1Custom = safePromptStr(configService != null ? configService.getConfigValue(CFG_STAGE1_PROMPT) : null);
        String stage2Custom = safePromptStr(configService != null ? configService.getConfigValue(CFG_STAGE2_PROMPT) : null);

        Map<String, String> stage1Presets = new LinkedHashMap<>();
        stage1Presets.put("STRICT", AiDeepAnalysisService.defaultStage1StrategyPrompt("STRICT"));
        stage1Presets.put("BALANCED", AiDeepAnalysisService.defaultStage1StrategyPrompt("BALANCED"));
        stage1Presets.put("EXPLORE", AiDeepAnalysisService.defaultStage1StrategyPrompt("EXPLORE"));

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("scoringStyle", scoringStyle);
        resp.put("stage1CustomPrompt", stage1Custom);
        resp.put("stage2CustomPrompt", stage2Custom);
        resp.put("stage1UsingCustom", !stage1Custom.isBlank());
        resp.put("stage2UsingCustom", !stage2Custom.isBlank());
        resp.put("defaultStage1Prompt", stage1Presets.get(scoringStyle));
        resp.put("defaultStage1Presets", stage1Presets);
        resp.put("defaultStage2Prompt", AiDeepAnalysisService.defaultStage2StrategyPrompt());
        resp.put("protectedContractNote",
                "系统会在你自定义的策略提示词之后，自动追加受保护的「10 维雷达图字段键 + URL 溯源白名单防幻觉铁律 + JSON 结构契约」，因此你可以放心修改打分严苛度、暗坑标准、行业偏好或面试辅导风格，绝不会破坏雷达图与报告解析。");
        return resp;
    }

    /**
     * 保存「AI 参谋」高级提示词与打分风格配置（留空自定义提示词即自动回退到系统内置默认策略）。
     */
    public Map<String, Object> savePromptConfig(Map<String, Object> body) {
        if (configService != null && body != null) {
            Map<String, String> map = new LinkedHashMap<>();
            if (body.get("scoringStyle") instanceof String style) {
                map.put(CFG_SCORING_STYLE, AiDeepAnalysisService.normalizeScoringStyle(style));
            }
            if (body.get("stage1CustomPrompt") instanceof String stage1) map.put(CFG_STAGE1_PROMPT, clampPrompt(stage1));
            if (body.get("stage2CustomPrompt") instanceof String stage2) map.put(CFG_STAGE2_PROMPT, clampPrompt(stage2));
            if (!map.isEmpty()) configService.batchUpdateConfigs(map);
        }
        Map<String, Object> updated = getPromptConfig();
        updated.put("message", "已保存 AI 参谋高级提示词设置（下次点击「重评此岗」或「重新生成面试攻略」立即生效）");
        return updated;
    }

    private static String safePromptStr(String s) {
        return s == null ? "" : s.trim();
    }

    private static String clampPrompt(String s) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() > 4000 ? t.substring(0, 4000) : t;
    }

    /**
     * 获取「AI 参谋」完整决策池数据（已研判岗位 + 排队/运行中任务 + 近期失败任务 + 策略与统计）。
     */
    public Map<String, Object> getAdvisorPool() {
        return getAdvisorPool(ScoringModels.PLATFORM_BOSS, null);
    }

    public Map<String, Object> getAdvisorPool(String platform) {
        return getAdvisorPool(platform, null);
    }

    public Map<String, Object> getAdvisorPool(String platform, Long requestedTrackId) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        Long trackFilter = (requestedTrackId != null && requestedTrackId > 0) ? requestedTrackId : null;
        long defaultTrackId = resolveDefaultTrackId();
        Map<Long, List<String>> keywordsByTrack = jobTrackService != null ? jobTrackService.trackKeywordsById() : Map.of();
        List<BossJobDataEntity> allJobs = MarketInsightService.deduplicateByJobKey(loadPlatformJobs(normPlatform));
        Map<String, BossJobDataEntity> jobByKey = new LinkedHashMap<>();
        Map<Long, BossJobDataEntity> jobById = new LinkedHashMap<>();
        Map<String, List<Long>> tracksByJobKey = new HashMap<>();
        for (BossJobDataEntity job : allJobs) {
            if (job == null) continue;
            String key = BossService.buildBossJobKey(job);
            if (key.isBlank()) continue;
            List<Long> tracks = JobTrackService.matchingTrackIds(job, defaultTrackId, keywordsByTrack);
            if (trackFilter != null) {
                if (!tracks.contains(trackFilter)) continue;
                tracks = List.of(trackFilter);
            }
            jobByKey.putIfAbsent(key, job);
            tracksByJobKey.put(key, tracks);
            if (job.getId() != null) jobById.putIfAbsent(job.getId(), job);
        }

        Map<String, List<JobEvaluationEntity>> preByJob = groupMatchingEvaluations(
                normPlatform, ScoringModels.STAGE_PRE_SCREEN, trackFilter, tracksByJobKey, defaultTrackId);
        Map<String, List<JobEvaluationEntity>> aiByJob = groupMatchingEvaluations(
                normPlatform, ScoringModels.STAGE_AI_DEEP, trackFilter, tracksByJobKey, defaultTrackId);
        Map<String, ApplicationTrackerDto> trackerMap = applicationTrackerService != null
                ? applicationTrackerService.loadTrackerMap(normPlatform) : Collections.emptyMap();

        List<AnalysisTaskDto> recentTasks = jobAnalysisQueueService != null
                ? jobAnalysisQueueService.listRecentTasks(60) : List.of();
        Map<String, List<AnalysisTaskDto>> activeTaskByKey = new LinkedHashMap<>();
        Map<String, List<AnalysisTaskDto>> failedTaskByKey = new LinkedHashMap<>();
        if (jobAnalysisQueueService != null) {
            for (AnalysisTaskDto task : jobAnalysisQueueService.listActiveTasks()) {
                addPoolTask(task, normPlatform, tracksByJobKey, defaultTrackId, activeTaskByKey);
            }
        }
        for (AnalysisTaskDto task : recentTasks) {
            if (JobAnalysisQueueService.STATUS_FAILED.equals(task.getStatus())) {
                addPoolTask(task, normPlatform, tracksByJobKey, defaultTrackId, failedTaskByKey);
            }
        }

        // 收集所有应出现在 AI 参谋池中的 jobKey（已研判 ∪ 活动任务 ∪ 已加入投后跟进 ∪ 未研判但最近失败的任务）
        Set<String> poolKeys = new LinkedHashSet<>();
        poolKeys.addAll(activeTaskByKey.keySet());
        poolKeys.addAll(aiByJob.keySet());
        poolKeys.addAll(trackerMap.keySet());
        for (String fk : failedTaskByKey.keySet()) {
            if (!aiByJob.containsKey(fk)) {
                poolKeys.add(fk);
            }
        }

        Set<String> favoredInOtherTracks = trackFilter != null
                ? loadFavoredInOtherTracks(normPlatform, trackFilter, defaultTrackId, poolKeys)
                : Set.of();

        List<AiAdvisorPoolItemDto> items = new ArrayList<>();
        List<AiAdvisorPoolItemDto> inactiveItems = new ArrayList<>();
        int countEvaluated = 0;
        int countGo = 0, countVerify = 0, countBackup = 0, countSkip = 0, countActive = 0, countPrep = 0, countTailor = 0;
        int countTracked = 0, countInterview = 0;

        for (String jk : poolKeys) {
            List<JobEvaluationEntity> preChoices = preByJob.getOrDefault(jk, List.of());
            JobEvaluationEntity aiEval = bestEvaluation(aiByJob.getOrDefault(jk, List.of()));
            List<AnalysisTaskDto> activeChoices = activeTaskByKey.getOrDefault(jk, List.of());
            List<AnalysisTaskDto> failedChoices = failedTaskByKey.getOrDefault(jk, List.of());
            JobEvaluationEntity bestPre = bestEvaluation(preChoices);
            List<Long> matchedTracks = tracksByJobKey.getOrDefault(jk, List.of());
            Long trackId = aiEval != null ? Long.valueOf(trackOrDefault(aiEval.getTrackId(), defaultTrackId))
                    : !activeChoices.isEmpty() ? Long.valueOf(trackOrDefault(activeChoices.getFirst().getTrackId(), defaultTrackId))
                    : !failedChoices.isEmpty() ? Long.valueOf(trackOrDefault(failedChoices.getFirst().getTrackId(), defaultTrackId))
                    : bestPre != null ? Long.valueOf(trackOrDefault(bestPre.getTrackId(), defaultTrackId))
                    : matchedTracks.isEmpty() ? null : matchedTracks.getFirst();
            JobEvaluationEntity preEval = preChoices.stream()
                    .filter(e -> Objects.equals(trackId, trackOrDefault(e.getTrackId(), defaultTrackId))).findFirst().orElse(null);
            AnalysisTaskDto activeTask = poolTaskForTrack(activeChoices, trackId, defaultTrackId);
            AnalysisTaskDto failedTask = activeTask == null ? poolTaskForTrack(failedChoices, trackId, defaultTrackId) : null;
            ApplicationTrackerDto tracker = trackerMap.get(jk);

            BossJobDataEntity job = jobByKey.get(jk);
            if (job == null && aiEval != null && aiEval.getSourceRowId() != null) {
                job = jobById.get(aiEval.getSourceRowId());
            }
            if (job == null && activeTask != null && activeTask.getSourceRowId() != null) {
                job = jobById.get(activeTask.getSourceRowId());
            }
            if (job == null && tracker != null && tracker.getSourceRowId() != null) {
                job = jobById.get(tracker.getSourceRowId());
            }
            if (job == null && failedTask != null && failedTask.getSourceRowId() != null) {
                job = jobById.get(failedTask.getSourceRowId());
            }
            if (job == null) continue;

            boolean userIgnored = BossService.isUserIgnored(job);
            boolean userArchived = BossService.isManuallyArchived(job);
            boolean platformClosed = BossService.isPlatformClosed(job);
            boolean hardPlatformClosed = BossService.OBS_CLOSED_CONFIRMED.equals(job.getObservationStatus())
                    || BossService.isClosedRecruitmentStatus(job.getRecruitmentStatus());
            boolean inactive = userIgnored || platformClosed;
            boolean restorable = (userIgnored || userArchived) && !hardPlatformClosed;

            boolean evaluated = aiEval != null;
            AiSignalsDto signals = evaluated ? AiDeepAnalysisService.parseSignals(aiEval.getSignalsJson()) : null;
            List<RedFlagDto> redFlags = evaluated ? CompanyResearchService.parseRedFlags(aiEval.getRedFlagsJson()) : Collections.emptyList();
            int highFlags = evaluated && Objects.equals(AiDeepAnalysisService.researchKeyForJob(job), aiEval.getCompanyResearchKey())
                    ? AiDeepAnalysisService.countSourcedHighRiskFlags(redFlags)
                    : 0;

            Double aiScore = evaluated ? aiEval.getTotalScore() : null;
            String aiGrade = evaluated ? aiEval.getGrade() : null;
            Double preScore = preEval != null ? preEval.getTotalScore() : (signals != null ? signals.getPreScreenScore() : null);
            String preGrade = preEval != null ? preEval.getGrade() : (signals != null ? signals.getPreScreenGrade() : null);
            Double scoreDelta = (aiScore != null && preScore != null) ? ScoringAggregator.round1(aiScore - preScore) : null;

            String verdict = null;
            String verdictLabel = "待研判";
            if (evaluated) {
                verdict = AiDeepAnalysisService.resolveActionVerdict(signals != null ? signals.getActionVerdict() : null,
                        aiScore, Integer.valueOf(1).equals(aiEval.getVetoTriggered()), highFlags > 0);
                verdictLabel = AiDeepAnalysisService.verdictLabel(verdict);
            }

            boolean hasPrep = evaluated && AiDeepAnalysisService.parseInterviewPrep(aiEval.getInterviewPrepJson()) != null;
            boolean hasTailor = evaluated && AiDeepAnalysisService.parseResumeTailor(aiEval.getResumeTailorJson()) != null;

            AiAdvisorPoolItemDto dto = AiAdvisorPoolItemDto.builder()
                    .jobId(job.getId())
                    .jobKey(jk)
                    .trackId(trackId)
                    .jobName(job.getJobName())
                    .companyName(job.getCompanyName())
                    .salary(job.getSalary())
                    .location(job.getLocation())
                    .industry(job.getIndustry())
                    .financingStage(job.getFinancingStage())
                    .companyScale(job.getCompanyScale())
                    .experience(job.getExperience())
                    .degree(job.getDegree())
                    .deliveryStatus(job.getDeliveryStatus())
                    .observationStatus(job.getObservationStatus())
                    .platformClosed(platformClosed)
                    .userIgnored(userIgnored)
                    .userArchived(userArchived)
                    .staleArchived(BossService.isStaleArchived(job))
                    .restorable(restorable)
                    .favoredInOtherTrack(favoredInOtherTracks.contains(jk))
                    .evaluated(evaluated)
                    .aiScore(aiScore)
                    .aiGrade(aiGrade)
                    .preScore(preScore)
                    .preGrade(preGrade)
                    .scoreDelta(scoreDelta)
                    .actionVerdict(verdict)
                    .actionVerdictLabel(verdictLabel)
                    .jobArchetype(signals != null ? signals.getJobArchetype() : null)
                    .executiveVerdict(signals != null ? signals.getExecutiveVerdict() : null)
                    .redFlagCount(redFlags.size())
                    .highRedFlagCount(highFlags)
                    .hasInterviewPrep(hasPrep)
                    .hasResumeTailor(hasTailor)
                    .stale(evaluated && Integer.valueOf(1).equals(aiEval.getStaleFlag()))
                    .analyzedAt(evaluated ? aiEval.getAnalyzedAt() : null)
                    .activeTask(activeTask)
                    .lastFailedTask(failedTask)
                    .tracker(tracker)
                    .build();

            if (inactive) {
                inactiveItems.add(dto);
                continue;
            }

            if (evaluated) {
                countEvaluated++;
                switch (verdict) {
                    case Phase3Models.VERDICT_GO -> countGo++;
                    case Phase3Models.VERDICT_VERIFY -> countVerify++;
                    case Phase3Models.VERDICT_BACKUP -> countBackup++;
                    case Phase3Models.VERDICT_SKIP -> countSkip++;
                    default -> {}
                }
            }
            if (activeTask != null) countActive++;
            if (hasPrep) countPrep++;
            if (hasTailor) countTailor++;
            if (tracker != null) {
                if (ApplicationTrackerService.ACTIVE_STAGES.contains(tracker.getStage())
                        || ApplicationTrackerService.STAGE_OFFER.equals(tracker.getStage())) {
                    countTracked++;
                }
                if (ApplicationTrackerService.INTERVIEW_STAGES.contains(tracker.getStage())) {
                    countInterview++;
                }
            }
            items.add(dto);
        }

        items.sort((a, b) -> {
            // 1. 正在队列中运行的未研判任务优先置顶，方便实时观察进度
            int runA = (!a.isEvaluated() && a.getActiveTask() != null) ? 0 : 1;
            int runB = (!b.isEvaluated() && b.getActiveTask() != null) ? 0 : 1;
            if (runA != runB) return Integer.compare(runA, runB);

            // 2. 已研判岗位按行动结论优先级（GO -> VERIFY -> BACKUP -> SKIP）排
            int vpA = verdictPriority(a.getActionVerdict(), a.isEvaluated());
            int vpB = verdictPriority(b.getActionVerdict(), b.isEvaluated());
            if (vpA != vpB) return Integer.compare(vpA, vpB);

            // 3. 同结论内按 AI 总分降序
            double sA = a.getAiScore() != null ? a.getAiScore() : -1.0;
            double sB = b.getAiScore() != null ? b.getAiScore() : -1.0;
            if (Double.compare(sB, sA) != 0) return Double.compare(sB, sA);

            LocalDateTime tA = a.getAnalyzedAt();
            LocalDateTime tB = b.getAnalyzedAt();
            if (tA != null && tB != null) return tB.compareTo(tA);
            return Long.compare(b.getJobId() != null ? b.getJobId() : 0L, a.getJobId() != null ? a.getJobId() : 0L);
        });

        inactiveItems.sort((a, b) -> {
            LocalDateTime tA = a.getAnalyzedAt();
            LocalDateTime tB = b.getAnalyzedAt();
            if (tA != null && tB != null) return tB.compareTo(tA);
            if (tA != null) return -1;
            if (tB != null) return 1;
            return Long.compare(b.getJobId() != null ? b.getJobId() : 0L, a.getJobId() != null ? a.getJobId() : 0L);
        });

        AiAdvisorPolicyDto policy = getPolicy(normPlatform, null, trackFilter);
        Map<String, Object> counts = new LinkedHashMap<>();
        counts.put("total", items.size());
        counts.put("evaluated", countEvaluated);
        counts.put("GO", countGo);
        counts.put("VERIFY", countVerify);
        counts.put("BACKUP", countBackup);
        counts.put("SKIP", countSkip);
        counts.put("active", countActive);
        counts.put("interviewPrep", countPrep);
        counts.put("resumeTailor", countTailor);
        counts.put("tracked", countTracked);
        counts.put("interviewing", countInterview);
        counts.put("inactive", inactiveItems.size());

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("platform", normPlatform);
        resp.put("activeTrackId", trackFilter);
        if (jobTrackService != null) {
            resp.put("tracks", jobTrackService.listTracks(normPlatform));
        }
        resp.put("policy", policy);
        resp.put("items", items);
        resp.put("inactiveItems", inactiveItems);
        resp.put("counts", counts);
        resp.put("queueSummary", jobAnalysisQueueService != null ? jobAnalysisQueueService.getQueueSummary() : QueueSummaryDto.builder().build());
        resp.put("aiConfigured", aiDeepAnalysisService != null && aiDeepAnalysisService.isAiConfigured());
        resp.put("webSearchEnabled", webSearchService != null && webSearchService.isConfigured());
        resp.put("webSearchProvider", webSearchService != null ? webSearchService.getConfiguredProvider() : WebSearchService.PROVIDER_NONE);
        return resp;
    }

    /**
     * 按当前自动研判条件批量入队（支持扫描后自动触发，或用户点击「一键扫描未分析 S/A 岗入队」）。
     */
    public Map<String, Object> enqueueEligibleJobs(boolean onlyWhenAutoEnabled, Integer overrideLimit) {
        return enqueueEligibleJobs(ScoringModels.PLATFORM_BOSS, onlyWhenAutoEnabled, overrideLimit, null, null);
    }

    public Map<String, Object> enqueueEligibleJobs(String platform, boolean onlyWhenAutoEnabled, Integer overrideLimit) {
        return enqueueEligibleJobs(platform, onlyWhenAutoEnabled, overrideLimit, null, null);
    }

    public Map<String, Object> enqueueEligibleJobs(String platform, boolean onlyWhenAutoEnabled, Integer overrideLimit, Long trackId) {
        return enqueueEligibleJobs(platform, onlyWhenAutoEnabled, overrideLimit, null, trackId);
    }

    public Map<String, Object> enqueueNewJobsFromScan(List<Long> newJobIds) {
        return enqueueNewJobsFromScan(ScoringModels.PLATFORM_BOSS, newJobIds, null);
    }

    public Map<String, Object> enqueueNewJobsFromScan(String platform, List<Long> newJobIds) {
        return enqueueNewJobsFromScan(platform, newJobIds, null);
    }

    public Map<String, Object> enqueueNewJobsFromScan(String platform, List<Long> newJobIds, Long trackId) {
        if (newJobIds == null || newJobIds.isEmpty()) {
            return Map.of("success", true, "queuedCount", 0);
        }
        return enqueueEligibleJobs(platform, true, null, newJobIds, trackId);
    }

    public Map<String, Object> enqueueEligibleNewJobs(String platform, List<Long> newJobIds, Long trackId) {
        if (newJobIds == null || newJobIds.isEmpty()) {
            return Map.of("success", true, "queuedCount", 0, "message", "本轮无新发现岗位，跳过自动研判入池");
        }
        return enqueueEligibleJobs(platform, true, null, newJobIds, trackId);
    }

    public Map<String, Object> enqueueEligibleNewJobs(String platform, List<Long> newJobIds) {
        return enqueueEligibleNewJobs(platform, newJobIds, null);
    }

    private Map<String, Object> enqueueEligibleJobs(String platform, boolean onlyWhenAutoEnabled, Integer overrideLimit, List<Long> candidateJobIds, Long requestedTrackId) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        Map<String, Object> resp = new LinkedHashMap<>();
        AiAdvisorPolicyDto policy = getPolicy(normPlatform, candidateJobIds, requestedTrackId);

        if (onlyWhenAutoEnabled && !policy.isAutoEnabled()) {
            resp.put("success", true);
            resp.put("queuedCount", 0);
            resp.put("message", "自动研判入池未开启，跳过自动入队");
            return resp;
        }
        if (aiDeepAnalysisService == null || !aiDeepAnalysisService.isAiConfigured()) {
            resp.put("success", false);
            resp.put("queuedCount", 0);
            resp.put("message", "AI 模型尚未配置，请先在「设置 → 环境配置」填写 API 信息");
            return resp;
        }

        int cap = overrideLimit != null && overrideLimit > 0
                ? overrideLimit
                : Integer.MAX_VALUE;

        long effectiveTrackId = (requestedTrackId != null && requestedTrackId > 0) ? requestedTrackId : resolveDefaultTrackId();
        Map<String, JobEvaluationEntity> preMap = loadStageMap(normPlatform, ScoringModels.STAGE_PRE_SCREEN, effectiveTrackId);
        Map<String, JobEvaluationEntity> aiMap = loadStageMap(normPlatform, ScoringModels.STAGE_AI_DEEP, effectiveTrackId);
        Set<String> activeKeys = loadActiveTaskJobKeys(normPlatform, effectiveTrackId);
        List<Long> eligible = findEligibleJobIds(
                normPlatform, policy.getAutoGrades(), "SCORE".equals(policy.getAutoRule()) ? policy.getAutoMinScore() : null, policy.isOnlyUndelivered(),
                preMap, aiMap, activeKeys, candidateJobIds, requestedTrackId
        );
        String threshold = "SCORE".equals(policy.getAutoRule()) ? "规则分至少 " + policy.getAutoMinScore()
                : String.join("/", policy.getAutoGrades()) + " 级";
        if (eligible == null || eligible.isEmpty()) {
            resp.put("success", true);
            resp.put("queuedCount", 0);
            resp.put("policy", policy);
            resp.put("message", "当前没有符合条件（" + threshold + "）且待分析的岗位");
            return resp;
        }

        int effectiveDailyLimit = policy.getDailyLimit() != null ? policy.getDailyLimit() : DEFAULT_DAILY_LIMIT;
        JobAnalysisQueueService.EnqueueResult result = jobAnalysisQueueService.enqueueAdvisorJobs(normPlatform, eligible, effectiveDailyLimit, cap, requestedTrackId, onlyWhenAutoEnabled);

        resp.put("success", true);
        resp.put("queuedCount", result.queuedTasks().size());
        resp.put("skippedDuplicateCount", result.skippedDuplicateCount());
        resp.put("tasks", result.queuedTasks());
        resp.put("summary", jobAnalysisQueueService.getQueueSummary());
        resp.put("policy", getPolicy(normPlatform, candidateJobIds, requestedTrackId));
        String quotaLabel = effectiveDailyLimit <= 0
                ? "今日额度不限"
                : "受今日额度上限 " + effectiveDailyLimit + " 保护";
        resp.put("message", result.queuedTasks().isEmpty()
                ? result.message()
                : String.format("已将 %d 个符合条件（%s）的岗位加入研判队列（%s）",
                        result.queuedTasks().size(), threshold, quotaLabel));
        log.info("AI 参谋条件入池: platform={}, trackId={}, autoTrigger={}, queued={}, eligibleTotal={}, grades={}",
                normPlatform, requestedTrackId, onlyWhenAutoEnabled, result.queuedTasks().size(), eligible.size(), policy.getAutoGrades());
        return resp;
    }

    private List<Long> findEligibleJobIds(
            String normPlatform,
            List<String> autoGrades,
            Integer minScore,
            boolean onlyUndelivered,
            Map<String, JobEvaluationEntity> preMap,
            Map<String, JobEvaluationEntity> aiMap,
            Set<String> activeKeys,
            List<Long> candidateJobIds,
            Long requestedTrackId
    ) {
        if (autoGrades == null || autoGrades.isEmpty()) return Collections.emptyList();
        Set<String> gradeSet = new HashSet<>(autoGrades);
        List<BossJobDataEntity> candidates = candidateJobIds == null
                ? loadPlatformJobs(normPlatform)
                : candidateJobIds.stream().distinct().map(id -> loadPlatformJobById(normPlatform, id)).filter(Objects::nonNull).toList();
        List<BossJobDataEntity> allJobs = MarketInsightService.deduplicateByJobKey(candidates);
        if (requestedTrackId != null && requestedTrackId > 0 && jobTrackService != null && candidateJobIds == null) {
            long defaultTrackId = resolveDefaultTrackId();
            var trackEntity = jobTrackService.getTrackEntityById(requestedTrackId);
            var trackProfile = jobTrackService.getProfileForTrack(requestedTrackId);
            List<String> trackKws = JobTrackService.resolveTrackKeywords(trackEntity, trackProfile);
            allJobs = allJobs.stream()
                    .filter(j -> JobTrackService.jobBelongsToTrack(j, requestedTrackId, defaultTrackId, trackKws))
                    .toList();
        }
        Set<String> blackCompanies = loadBlackCompanies(normPlatform);
        Set<String> blackJobs = loadBlackJobs(normPlatform);
        Set<String> blackRecruiters = loadBlackRecruiters(normPlatform);

        List<Map.Entry<Long, Double>> scored = new ArrayList<>();
        for (BossJobDataEntity job : allJobs) {
            if (job == null || job.getId() == null) continue;
            if (BossService.isPlatformClosed(job) || BossService.isUserIgnored(job)) {
                continue;
            }
            if (!BossRecommendationService.liveBlacklistHits(job, blackCompanies, blackJobs, blackRecruiters).isEmpty()) continue;
            if (onlyUndelivered && !"未投递".equals(job.getDeliveryStatus())) {
                continue;
            }
            String jk = BossService.buildBossJobKey(job);
            if (jk.isBlank() || aiMap.containsKey(jk) || activeKeys.contains(jk)) {
                continue;
            }
            JobEvaluationEntity pre = preMap.get(jk);
            if (pre == null || Integer.valueOf(1).equals(pre.getVetoTriggered())) {
                continue;
            }
            String grade = pre.getGrade() != null ? pre.getGrade().trim().toUpperCase(Locale.ROOT) : "";
            if (minScore != null ? pre.getTotalScore() == null || !Double.isFinite(pre.getTotalScore())
                    || pre.getTotalScore() < minScore : !gradeSet.contains(grade)) {
                continue;
            }
            double score = pre.getTotalScore() != null ? pre.getTotalScore() : 0.0;
            scored.add(Map.entry(job.getId(), score));
        }

        scored.sort((a, b) -> Double.compare(b.getValue(), a.getValue()));
        List<Long> ids = new ArrayList<>(scored.size());
        for (var e : scored) ids.add(e.getKey());
        return ids;
    }

    private Map<String, List<JobEvaluationEntity>> groupMatchingEvaluations(
            String platform, String stage, Long trackFilter, Map<String, List<Long>> tracksByJob, long defaultTrackId
    ) {
        Map<String, List<JobEvaluationEntity>> grouped = new LinkedHashMap<>();
        for (JobEvaluationEntity evaluation : loadStageRows(platform, stage, trackFilter)) {
            String jobKey = evaluation.getJobKey();
            if (tracksByJob.getOrDefault(jobKey, List.of()).contains(trackOrDefault(evaluation.getTrackId(), defaultTrackId))) {
                grouped.computeIfAbsent(jobKey, key -> new ArrayList<>()).add(evaluation);
            }
        }
        return grouped;
    }

    private Set<String> loadFavoredInOtherTracks(String platform, long selectedTrackId, long defaultTrackId,
                                                Set<String> poolKeys) {
        if (evaluationMapper == null || poolKeys.isEmpty()) return Set.of();
        var query = new QueryWrapper<JobEvaluationEntity>()
                .select("job_key", "track_id", "eval_stage", "total_score", "veto_triggered", "signals_json")
                .eq("platform", platform)
                .and(track -> track.ne("track_id", selectedTrackId).or().isNull("track_id"))
                .and(stage -> stage.eq("eval_stage", ScoringModels.STAGE_AI_DEEP)
                        .or(pre -> pre.eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN).in("grade", "S", "A")));

        Set<String> favored = new HashSet<>();
        Set<String> aiEvaluatedTrackKeys = new HashSet<>();
        List<JobEvaluationEntity> preScreenCandidates = new ArrayList<>();
        for (JobEvaluationEntity evaluation : evaluationMapper.selectList(query)) {
            String jobKey = evaluation.getJobKey();
            long evalTrackId = trackOrDefault(evaluation.getTrackId(), defaultTrackId);
            if (evalTrackId == selectedTrackId || !poolKeys.contains(jobKey)) continue;
            if (ScoringModels.STAGE_PRE_SCREEN.equals(evaluation.getEvalStage())) {
                if (!Integer.valueOf(1).equals(evaluation.getVetoTriggered())) {
                    preScreenCandidates.add(evaluation);
                }
                continue;
            }

            aiEvaluatedTrackKeys.add(jobKey + "#" + evalTrackId);
            if (favored.contains(jobKey)) continue;
            AiSignalsDto signals = AiDeepAnalysisService.parseSignals(evaluation.getSignalsJson());
            // 高危证据会将 GO 调整为 VERIFY，这两种结论都应保留。
            String verdict = AiDeepAnalysisService.resolveActionVerdict(
                    signals != null ? signals.getActionVerdict() : null, evaluation.getTotalScore(),
                    Integer.valueOf(1).equals(evaluation.getVetoTriggered()), false);
            if (!Phase3Models.VERDICT_SKIP.equals(verdict)) favored.add(jobKey);
        }
        for (JobEvaluationEntity pre : preScreenCandidates) {
            String jobKey = pre.getJobKey();
            long evalTrackId = trackOrDefault(pre.getTrackId(), defaultTrackId);
            if (favored.contains(jobKey) || aiEvaluatedTrackKeys.contains(jobKey + "#" + evalTrackId)) continue;
            favored.add(jobKey);
        }
        return favored;
    }

    private static JobEvaluationEntity bestEvaluation(List<JobEvaluationEntity> evaluations) {
        return evaluations.stream().max(Comparator.comparingDouble(
                evaluation -> evaluation.getTotalScore() != null ? evaluation.getTotalScore() : -1)).orElse(null);
    }

    private static long trackOrDefault(Long trackId, long defaultTrackId) {
        return trackId != null && trackId > 0 ? trackId : defaultTrackId;
    }

    private static AnalysisTaskDto poolTaskForTrack(List<AnalysisTaskDto> tasks, Long trackId, long defaultTrackId) {
        return tasks.stream().filter(task -> Objects.equals(trackId, trackOrDefault(task.getTrackId(), defaultTrackId)))
                .findFirst().orElse(null);
    }

    private static void addPoolTask(AnalysisTaskDto task, String platform, Map<String, List<Long>> tracksByJob,
                                    long defaultTrackId, Map<String, List<AnalysisTaskDto>> tasks) {
        if (platform.equals(ScoringModels.normalizePlatform(task.getPlatform()))
                && tracksByJob.getOrDefault(task.getJobKey(), List.of()).contains(trackOrDefault(task.getTrackId(), defaultTrackId))) {
            tasks.computeIfAbsent(task.getJobKey(), key -> new ArrayList<>()).add(task);
        }
    }

    private List<JobEvaluationEntity> loadStageRows(String platform, String stage, Long trackFilter) {
        if (evaluationMapper == null) return List.of();
        QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<JobEvaluationEntity>()
                .eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("eval_stage", stage);
        if (trackFilter != null && trackFilter > 0) {
            qw.eq("track_id", trackFilter);
        }
        List<JobEvaluationEntity> rows = evaluationMapper.selectList(qw);
        return rows != null ? rows : List.of();
    }

    private Map<String, JobEvaluationEntity> loadStageMap(String platform, String stage, Long trackFilter) {
        List<JobEvaluationEntity> rows = loadStageRows(platform, stage, trackFilter);
        Map<String, JobEvaluationEntity> map = new LinkedHashMap<>();
        if (rows != null) {
            for (JobEvaluationEntity r : rows) {
                if (r == null || r.getJobKey() == null || r.getJobKey().isBlank()) continue;
                JobEvaluationEntity prev = map.get(r.getJobKey());
                if (prev == null) {
                    map.put(r.getJobKey(), r);
                } else {
                    double prevScore = prev.getTotalScore() != null ? prev.getTotalScore() : -1;
                    double curScore = r.getTotalScore() != null ? r.getTotalScore() : -1;
                    if (curScore > prevScore) map.put(r.getJobKey(), r);
                }
            }
        }
        return map;
    }

    private Set<String> loadActiveTaskJobKeys(String normPlatform, Long trackFilter) {
        Set<String> keys = new HashSet<>();
        if (jobAnalysisQueueService == null) return keys;
        for (AnalysisTaskDto t : jobAnalysisQueueService.listActiveTasks()) {
            if (t.getJobKey() != null && normPlatform.equals(ScoringModels.normalizePlatform(t.getPlatform()))
                    && (trackFilter == null || Objects.equals(trackFilter, t.getTrackId() != null ? t.getTrackId() : resolveDefaultTrackId()))) {
                keys.add(t.getJobKey());
            }
        }
        return keys;
    }

    private int countTodayAnalyzed(Collection<JobEvaluationEntity> evals) {
        LocalDate today = LocalDate.now();
        int count = 0;
        for (JobEvaluationEntity e : evals) {
            if (e != null && e.getAnalyzedAt() != null && today.equals(e.getAnalyzedAt().toLocalDate())) {
                count++;
            }
        }
        return count;
    }

    private static int verdictPriority(String verdict, boolean evaluated) {
        if (!evaluated || verdict == null) return 5;
        return switch (verdict.trim().toUpperCase(Locale.ROOT)) {
            case Phase3Models.VERDICT_GO -> 1;
            case Phase3Models.VERDICT_VERIFY -> 2;
            case Phase3Models.VERDICT_BACKUP -> 3;
            case Phase3Models.VERDICT_SKIP -> 4;
            default -> 5;
        };
    }

    private int configuredMinScore() {
        if (configService == null) return 85;
        try {
            return Math.clamp(Integer.parseInt(configService.getConfigValue(CFG_AUTO_MIN_SCORE)), 0, 100);
        } catch (NumberFormatException ignored) { return 85; }
    }

    /** 入队后可能改了开关、阈值、屏蔽或投递状态。复核单岗，排除自身占用，不扫描历史库。 */
    boolean stillAuthorized(String platform, Long track, Long jobId, String key) {
        if (configService == null || !parseBool(configService.getConfigValue(CFG_AUTO_ENABLED), false)
                || aiDeepAnalysisService == null || !aiDeepAnalysisService.isAiConfigured()) return false;
        if (jobTrackService != null && !jobTrackService.hasExecutableTrack(platform, track)) return false;
        var rows = evaluationMapper.selectList(new QueryWrapper<JobEvaluationEntity>().eq("platform", platform)
                .eq("track_id", track).eq("job_key", key)
                .in("eval_stage", ScoringModels.STAGE_PRE_SCREEN, ScoringModels.STAGE_AI_DEEP));
        var pre = new HashMap<String, JobEvaluationEntity>();
        for (var row : rows) {
            if (ScoringModels.STAGE_AI_DEEP.equals(row.getEvalStage())) return false;
            pre.put(key, row);
        }
        return findEligibleJobIds(platform, parseGrades(configService.getConfigValue(CFG_AUTO_GRADES)),
                "SCORE".equals(configService.getConfigValue(CFG_AUTO_RULE)) ? configuredMinScore() : null,
                parseBool(configService.getConfigValue(CFG_ONLY_UNDELIVERED), true), pre, Map.of(), Set.of(),
                List.of(jobId), track).contains(jobId);
    }

    private static boolean parseBool(String raw, boolean fallback) {
        if (raw == null || raw.isBlank()) return fallback;
        String t = raw.trim().toLowerCase(Locale.ROOT);
        if ("1".equals(t) || "true".equals(t) || "yes".equals(t) || "on".equals(t)) return true;
        if ("0".equals(t) || "false".equals(t) || "no".equals(t) || "off".equals(t)) return false;
        return fallback;
    }

    private static List<String> parseGrades(String raw) {
        if (raw == null || raw.isBlank()) return List.of("S", "A");
        List<String> list = Arrays.stream(raw.split(","))
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .filter(s -> Set.of("S", "A", "B").contains(s))
                .distinct()
                .toList();
        return list.isEmpty() ? List.of("S", "A") : list;
    }

    private static List<String> normalizeGradesList(List<String> raw) {
        if (raw == null || raw.isEmpty()) return List.of("S", "A");
        List<String> list = raw.stream()
                .filter(Objects::nonNull)
                .map(s -> s.trim().toUpperCase(Locale.ROOT))
                .filter(s -> Set.of("S", "A", "B").contains(s))
                .distinct()
                .toList();
        return list.isEmpty() ? List.of("S", "A") : list;
    }

    public static int parseDailyLimit(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_DAILY_LIMIT;
        try {
            return normalizeDailyLimit(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return DEFAULT_DAILY_LIMIT;
        }
    }

    public static int normalizeDailyLimit(int value) {
        return value < 0 ? DEFAULT_DAILY_LIMIT : Math.min(1_000_000, value);
    }

    public static int parseConcurrency(String raw) {
        if (raw == null || raw.isBlank()) return DEFAULT_CONCURRENCY;
        try {
            return clampConcurrency(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return DEFAULT_CONCURRENCY;
        }
    }

    public static int clampConcurrency(int value) {
        return Math.max(MIN_CONCURRENCY, Math.min(MAX_CONCURRENCY, value));
    }
}
