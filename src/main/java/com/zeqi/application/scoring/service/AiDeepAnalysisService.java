package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.Phase3Models;
import com.zeqi.application.scoring.dto.Phase3Models.*;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeDraftDto;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeProjectDto;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.*;
import com.zeqi.application.scoring.entity.CompanyResearchCacheEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.CompanyResearchService.CompanyResearchContext;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Phase 3：AI 深度岗位后分析引擎（支持 5 合 1 上下文组装、URL 溯源硬校验、0-Key 诚实 UNKNOWN 护栏与 10 维统一聚合）。
 */
@Slf4j
@Service
public class AiDeepAnalysisService {

    public static final String AI_DEEP_PROMPT_VERSION = "ai-deep-v2.1";
    public static final String INTERVIEW_PREP_PROMPT_VERSION = "interview-prep-v1.1";
    public static final String RESUME_TAILOR_PROMPT_VERSION = "resume-tailor-v1.2";
    private static final int LLM_TIMEOUT_SECONDS = 120;
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final Pattern MASK_TOKEN_PATTERN = Pattern.compile("\\[已脱敏[^\\]]+]");

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    @FunctionalInterface
    public interface LlmCaller {
        AiService.AiChatResult call(String systemPrompt, String userPrompt, boolean expectJson, int timeoutSeconds);
    }

    private final AiService aiService;
    private final ConfigService configService;
    private final BossService bossService;
    private final PreferenceProfileService preferenceProfileService;
    private final JobEvaluationMapper evaluationMapper;
    private final CompanyResearchService companyResearchService;
    private final WebSearchService webSearchService;
    private final Set<String> resumeTailorsInProgress = ConcurrentHashMap.newKeySet();

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private ApplicationTrackerService applicationTrackerService;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private JobIntelService jobIntelService;

    public void setJobIntelServiceForTesting(JobIntelService jobIntelService) {
        this.jobIntelService = jobIntelService;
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

    private BossService.BlacklistSnapshot loadBlacklistSnapshot(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return com.zeqi.application.scoring.platform.PlatformJobAdapter.blacklistSnapshotOf(
                    adapterRegistry.getRequired(p));
        }
        return BossService.fetchLiveBlacklistSnapshot(bossService);
    }

    private volatile LlmCaller llmCaller;

    @Autowired(required = false)
    private UserResumeService userResumeService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    public void setJobTrackServiceForTesting(JobTrackService jobTrackService) {
        this.jobTrackService = jobTrackService;
    }

    private long resolveTrackId(Long requestedTrackId) {
        if (requestedTrackId != null) {
            if (jobTrackService != null) jobTrackService.requireTrackEntity(requestedTrackId);
            return requestedTrackId;
        }
        return jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
    }

    private PreferenceProfileDto loadProfileForTrack(Long trackId) {
        if (trackId != null && jobTrackService != null) {
            jobTrackService.requireTrackEntity(trackId);
            return jobTrackService.getProfileForTrack(trackId);
        }
        return preferenceProfileService.getOrCreateActiveProfile();
    }

    @Autowired
    public AiDeepAnalysisService(
            AiService aiService,
            ConfigService configService,
            BossService bossService,
            PreferenceProfileService preferenceProfileService,
            JobEvaluationMapper evaluationMapper,
            CompanyResearchService companyResearchService,
            WebSearchService webSearchService
    ) {
        this.aiService = aiService;
        this.configService = configService;
        this.bossService = bossService;
        this.preferenceProfileService = preferenceProfileService;
        this.evaluationMapper = evaluationMapper;
        this.companyResearchService = companyResearchService;
        this.webSearchService = webSearchService;
        this.llmCaller = aiService != null ? aiService::sendChatCompletion : null;
    }

    /** 便于单元测试注入自定义 LLM 桩 */
    public void setLlmCallerForTesting(LlmCaller caller) {
        this.llmCaller = caller;
    }

    public void setJobChangeLogService(JobChangeLogService jobChangeLogService) {
        this.jobChangeLogService = jobChangeLogService;
    }

    public void setUserResumeServiceForTesting(UserResumeService userResumeService) {
        this.userResumeService = userResumeService;
    }

    public boolean isAiConfigured() {
        if (configService == null) return false;
        return isNonBlank(configService.getConfigValue("BASE_URL"))
                && isNonBlank(configService.getConfigValue("API_KEY"))
                && isNonBlank(configService.getConfigValue("MODEL"));
    }

    /**
     * 供前端透明核查外发前脱敏简历文本（与实际发给 AI 的内容 100% 同源）。
     */
    public Map<String, Object> getSanitizedResumePreview() {
        return getSanitizedResumePreview(null);
    }

    public Map<String, Object> getSanitizedResumePreview(Long requestedTrackId) {
        long trackId = resolveTrackId(requestedTrackId);
        PreferenceProfileDto profile = loadProfileForTrack(trackId);
        MotherResumeFacts facts = loadMotherResumeFacts(profile, trackId, null);
        String sanitized = facts.sanitizedText();
        int maskedCount = 0;
        Matcher m = MASK_TOKEN_PATTERN.matcher(sanitized);
        while (m.find()) maskedCount++;

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("hasResume", !sanitized.isBlank());
        resp.put("rawLength", facts.rawLength());
        resp.put("resumeId", facts.resumeId());
        resp.put("sanitizedLength", sanitized.length());
        resp.put("maskedCount", maskedCount);
        resp.put("sanitizedText", sanitized);
        return resp;
    }

    /**
     * 执行单个 Boss 岗位的 AI 深度评估并原子写入 job_evaluation (eval_stage = AI_DEEP)。
     */
    public JobEvaluationEntity analyzeBossJob(BossJobDataEntity job, CompanyResearchContext researchContext) {
        return analyzeJob(ScoringModels.PLATFORM_BOSS, job, researchContext, null);
    }

    /** 队列可在报告写事务内检查取消状态并提交任务终态。 */
    public JobEvaluationEntity analyzeBossJob(BossJobDataEntity job, CompanyResearchContext researchContext, Runnable beforeReportWrite) {
        return analyzeJob(ScoringModels.PLATFORM_BOSS, job, researchContext, beforeReportWrite);
    }

    public JobEvaluationEntity analyzeJob(String platform, BossJobDataEntity job, CompanyResearchContext researchContext, Runnable beforeReportWrite) {
        return analyzeJob(platform, job, researchContext, beforeReportWrite, null);
    }

    public JobEvaluationEntity analyzeJob(String platform, BossJobDataEntity job, CompanyResearchContext researchContext, Runnable beforeReportWrite, Long requestedTrackId) {
        if (job == null) {
            throw new IllegalArgumentException("目标岗位为空");
        }
        String normPlatform = ScoringModels.normalizePlatform(platform);
        String jobKey = BossService.buildBossJobKey(job);
        if (jobKey.isBlank()) {
            throw new IllegalStateException("岗位缺少有效唯一键，无法生成 AI 深度报告");
        }
        if (llmCaller == null) {
            throw new IllegalStateException("AI 调用组件未初始化");
        }

        long effectiveTrackId = resolveTrackId(requestedTrackId);
        PreferenceProfileDto profile = loadProfileForTrack(effectiveTrackId);
        CompanyResearchService.PlatformCardHint cardHint = new CompanyResearchService.PlatformCardHint(
                normPlatform, job.getPlatformCompanyNumber(), jobKey, job.getJobUrl());
        CompanyResearchContext research = researchContext != null
                ? researchContext
                : companyResearchService.getOrResearchCompany(job.getCompanyName(), job.getIndustry(), job.getLocation(), false, cardHint);
        if (!Objects.equals(researchKeyForJob(job), research.researchKey())) {
            throw new IllegalArgumentException("公司背调与该岗位主体不匹配");
        }

        MotherResumeFacts resume = loadMotherResumeFacts(profile, effectiveTrackId, null);
        LocalContextBundle localCtx = buildLocalContext(normPlatform, job, jobKey, profile, effectiveTrackId, resume.sanitizedText());
        JobIntelService.SanitizedIntelContext intelCtx = jobIntelService != null
                ? jobIntelService.buildSanitizedIntelContext(normPlatform, jobKey)
                : JobIntelService.SanitizedIntelContext.empty();
        boolean hasFirstHandIntel = intelCtx.logCount() > 0;
        String scoringStyle = configService != null ? configService.getConfigValue(AiAdvisorService.CFG_SCORING_STYLE) : null;
        String customStage1 = configService != null ? configService.getConfigValue(AiAdvisorService.CFG_STAGE1_PROMPT) : null;
        String systemPrompt = buildSystemPrompt(research.webSearchEnabled(), scoringStyle, customStage1, hasFirstHandIntel);
        String userPrompt = buildUserPrompt(job, profile, localCtx, research, intelCtx);

        // 发起大模型调用 + 1 次 JSON 修复重试
        AiService.AiChatResult chatResult = llmCaller.call(systemPrompt, userPrompt, true, LLM_TIMEOUT_SECONDS);
        JSONObject parsed = parseOrRepairJson(chatResult.content(), "AI 深度研判",
                root -> validateStageOne(root, research.webSearchEnabled(), intelCtx.supportedExternalDims()));

        // 解析并执行代码级防幻觉与溯源硬校验
        JobEvaluationEntity saved = buildAndPersistEvaluation(
                normPlatform, job, jobKey, profile, localCtx, research, chatResult, parsed,
                beforeReportWrite, effectiveTrackId, resume.fingerprint(), intelCtx);
        log.info("AI 深度评估完成: platform={}, trackId={}, jobId={}, company={}, job={}, total={}, grade={}, model={}, webSearch={}, intelLogs={}",
                normPlatform, effectiveTrackId, job.getId(), job.getCompanyName(), job.getJobName(),
                saved.getTotalScore(), saved.getGrade(), saved.getModelUsed(), research.webSearchEnabled(), intelCtx.logCount());
        return saved;
    }

    /**
     * 读取指定岗位的完整 AI 深度报告 DTO（供抽屉「AI 深度报告」Tab 展示）。
     */
    public AiDeepReportDto getAiReportForBossJob(Long jobId, AnalysisTaskDto activeTask) {
        return getAiReportForJob(ScoringModels.PLATFORM_BOSS, jobId, activeTask, null);
    }

    public AiDeepReportDto getAiReportForJob(String platform, Long jobId, AnalysisTaskDto activeTask) {
        return getAiReportForJob(platform, jobId, activeTask, null);
    }

    public AiDeepReportDto getAiReportForJob(String platform, Long jobId, AnalysisTaskDto activeTask, Long requestedTrackId) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = jobId != null ? loadPlatformJobById(normPlatform, jobId) : null;
        boolean aiConfigured = isAiConfigured();
        boolean searchConfigured = webSearchService != null && webSearchService.isConfigured();
        String configuredProvider = webSearchService != null ? webSearchService.getConfiguredProvider() : WebSearchService.PROVIDER_NONE;

        if (job == null) {
            return AiDeepReportDto.builder()
                    .jobId(jobId)
                    .evaluated(false)
                    .activeTask(activeTask)
                    .aiConfigured(aiConfigured)
                    .searchConfigured(searchConfigured)
                    .configuredSearchProvider(configuredProvider)
                    .build();
        }

        long effectiveTrackId = resolveTrackId(requestedTrackId);
        String jobKey = BossService.buildBossJobKey(job);
        JobEvaluationEntity eval = findExistingAiEvaluation(normPlatform, jobKey, effectiveTrackId);
        JobEvaluationEntity preEval = findExistingPreScreenEvaluation(normPlatform, jobKey, effectiveTrackId);
        EvaluationSummaryDto preSummary = preEval != null ? BossRecommendationService.toSummaryDto(preEval) : null;
        String researchKey = researchKeyForJob(job);
        CompanyResearchCacheEntity latestCache = companyResearchService != null
                ? companyResearchService.findCachedEntity(researchKey) : null;
        Integer latestCacheVer = latestCache != null && latestCache.getCacheVersion() != null && latestCache.getCacheVersion() > 0
                ? latestCache.getCacheVersion() : null;
        String latestUserNotes = latestCache != null && isNonBlank(latestCache.getUserNotes())
                ? latestCache.getUserNotes().trim() : null;
        LocalDateTime latestUserNotesAt = latestCache != null ? latestCache.getUserNotesUpdatedAt() : null;
        ApplicationTrackerDto tracker = applicationTrackerService != null
                ? applicationTrackerService.getTrackerByJobKey(normPlatform, jobKey) : null;
        var intelLogs = jobIntelService != null ? jobIntelService.listIntelLogs(normPlatform, jobKey) : List.<com.zeqi.application.scoring.dto.M3DecisionModels.JobIntelLogDto>of();
        int intelCount = intelLogs.size();
        boolean hasUnappliedIntel = jobIntelService != null && JobIntelService.hasUnappliedIntel(intelLogs, eval);
        List<com.zeqi.application.scoring.dto.M3DecisionModels.EvaluationHistoryDto> historyList = jobIntelService != null
                ? jobIntelService.listEvaluationHistory(normPlatform, jobKey, effectiveTrackId) : Collections.emptyList();
        com.zeqi.application.scoring.dto.M3DecisionModels.ScoreDiffDto latestDiff = historyList.stream()
                .map(com.zeqi.application.scoring.dto.M3DecisionModels.EvaluationHistoryDto::getDeltaSummary)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse(null);

        if (eval == null) {
            CompanySnapshotDto cachedSnap = latestCache != null
                    ? CompanyResearchService.parseSnapshot(latestCache.getSnapshotJson()) : null;
            List<EvidenceItemDto> cachedEvidences = latestCache != null
                    ? CompanyResearchService.parseEvidences(latestCache.getEvidencesJson()) : Collections.emptyList();
            List<RedFlagDto> cachedRedFlags = latestCache != null
                    ? CompanyResearchService.parseRedFlags(latestCache.getRedFlagsJson()) : Collections.emptyList();
            if (cachedSnap != null) {
                cachedSnap.setUserNotes(latestUserNotes);
                cachedSnap.setUserNotesUpdatedAt(latestUserNotesAt);
            }
            return AiDeepReportDto.builder()
                    .jobId(job.getId())
                    .jobKey(jobKey)
                    .companyName(job.getCompanyName())
                    .jobName(job.getJobName())
                    .evaluated(false)
                    .preScreenSummary(preSummary)
                    .latestCompanyCacheVersion(latestCacheVer)
                    .companySnapshot(cachedSnap)
                    .evidences(cachedEvidences)
                    .redFlags(cachedRedFlags)
                    .companyUserNotes(latestUserNotes)
                    .companyUserNotesUpdatedAt(latestUserNotesAt)
                    .activeTask(activeTask)
                    .tracker(tracker)
                    .aiConfigured(aiConfigured)
                    .searchConfigured(searchConfigured)
                    .configuredSearchProvider(configuredProvider)
                    .intelCount(intelCount)
                    .hasUnappliedIntel(hasUnappliedIntel)
                    .evaluationHistoryCount(historyList.size())
                    .latestScoreDiff(latestDiff)
                    .build();
        }

        EvaluationSummaryDto summary = BossRecommendationService.toSummaryDto(eval);
        AiSignalsDto signals = parseSignals(eval.getSignalsJson());
        CompanySnapshotDto snapshot = CompanyResearchService.parseSnapshot(eval.getCompanySnapshotJson());
        ProsConsPayload prosCons = parseProsCons(eval.getProsConsJson());
        List<RedFlagDto> redFlags = CompanyResearchService.parseRedFlags(eval.getRedFlagsJson());
        List<InterviewQuestionDto> questions = parseInterviewQuestions(eval.getInterviewQuestionsJson());
        InterviewPrepPackDto interviewPrep = parseInterviewPrep(eval.getInterviewPrepJson());
        ResumeTailorPackDto resumeTailor = parseResumeTailor(eval.getResumeTailorJson());
        List<EvidenceItemDto> evidences = signals != null && signals.getEvidences() != null
                ? signals.getEvidences() : Collections.emptyList();

        Integer evalCacheVer = eval.getCompanyCacheVersion();
        String sourceCacheKey = CompanyResearchService.reportedCacheSourceKey(snapshot, researchKey);
        CompanyCacheState caches = readCompanyCaches(researchKey, sourceCacheKey, latestCache);
        boolean exactEvidenceAvailable = caches.hasPreferredExactEvidence();
        boolean scopeChanged = !Objects.equals(researchKey, eval.getCompanyResearchKey());
        boolean companyCacheStale = scopeChanged || exactEvidenceAvailable || caches.sourceUpdated(evalCacheVer);
        // 不在界面比较不同来源的版本号。精确证据取代共享证据时显示通用重评提示。
        latestCacheVer = scopeChanged || exactEvidenceAvailable ? null : caches.sourceVersion();
        if (companyCacheStale) summary.setStale(true);
        boolean nativeCitationsChanged = !scopeChanged
                && revalidateNativeReportCitations(signals, snapshot, redFlags, job.getCompanyName());
        if (nativeCitationsChanged) summary.setStale(true);
        if (scopeChanged) {
            snapshot = null;
            evidences = List.of();
            if (signals != null) signals.setEvidences(List.of());
            for (RedFlagDto flag : redFlags) {
                if (flag != null) {
                    flag.setVerified(false);
                    flag.setSourceUrl(null);
                }
            }
        }
        if (signals != null) {
            String verdict = resolveActionVerdict(signals.getActionVerdict(), summary.getTotalScore(),
                    summary.isVetoTriggered(), countSourcedHighRiskFlags(redFlags) > 0);
            signals.setActionVerdict(verdict);
            signals.setActionVerdictLabel(verdictLabel(verdict));
        }
        PreferenceProfileDto profile = loadProfileForTrack(effectiveTrackId);
        MotherResumeFacts resume = loadMotherResumeFacts(profile, effectiveTrackId, null);
        boolean resumeInputsChanged = !Objects.equals(resume.fingerprint(), eval.getAiResumeInputHash());
        boolean reportContextStale = companyCacheStale || nativeCitationsChanged || resumeInputsChanged;
        if (resumeInputsChanged) summary.setStale(true);
        markInterviewPrepStaleness(interviewPrep, eval);
        if (interviewPrep != null && reportContextStale) interviewPrep.setStale(true);
        if (resumeTailor != null) {
            markResumeTailorStaleness(resumeTailor, eval, profile, resumeTailorJobInputHash(job), reportContextStale);
            if (!resumeTailor.isStale()
                    && (!isNonBlank(resumeTailor.getTailoredResumeMarkdown())
                    || ResumeTailorService.needsLegacySynthesisUpgrade(resumeTailor.getTailoredResumeMarkdown()))) {
                String beforeMd = resumeTailor.getTailoredResumeMarkdown();
                String upgradedMd;
                if (!resumeTailor.isExplicitSourceResume()) {
                    if (!isNonBlank(resumeTailor.getSourceResumeTitle())) {
                        resumeTailor.setSourceResumeTitle(resume.title());
                    }
                    upgradedMd = buildTailoredResumeMarkdown(
                            job, profile, resume.sanitizedText(), resumeTailor, resume.projects());
                } else {
                    String conservative = sanitizeTailoredResumeMarkdownInPlace(beforeMd, resumeTailor.getRewriteSuggestions());
                    upgradedMd = UserResumeService.isConservativeSanitizationIntact(beforeMd, conservative) ? conservative : "";
                }
                if (isNonBlank(upgradedMd) && !upgradedMd.equals(beforeMd)) {
                    resumeTailor.setTailoredResumeMarkdown(upgradedMd);
                    persistUpgradedResumeTailorIfUnchanged(eval, resumeTailor);
                }
            }
        }
        boolean webEnabled = !scopeChanged && (signals != null ? signals.isWebSearchEnabled()
                : (snapshot != null && snapshot.isWebSearchEnabled()));
        String usedProvider = webEnabled && signals != null && isNonBlank(signals.getSearchProvider())
                ? signals.getSearchProvider()
                : (snapshot != null ? snapshot.getSearchProvider() : WebSearchService.PROVIDER_NONE);

        if (snapshot != null) {
            snapshot.setUserNotes(latestUserNotes);
            snapshot.setUserNotesUpdatedAt(latestUserNotesAt);
        }

        return AiDeepReportDto.builder()
                .jobId(job.getId())
                .jobKey(jobKey)
                .companyName(job.getCompanyName())
                .jobName(job.getJobName())
                .evaluated(true)
                .summary(summary)
                .preScreenSummary(preSummary)
                .modelUsed(eval.getModelUsed())
                .promptVersion(eval.getPromptVersion())
                .companyCacheVersion(evalCacheVer)
                .latestCompanyCacheVersion(latestCacheVer)
                .companyCacheStale(companyCacheStale)
                .webSearchEnabled(webEnabled)
                .searchProvider(usedProvider)
                .signals(signals)
                .companySnapshot(snapshot)
                .companyUserNotes(latestUserNotes)
                .companyUserNotesUpdatedAt(latestUserNotesAt)
                .pros(prosCons != null && prosCons.getPros() != null ? prosCons.getPros() : Collections.emptyList())
                .cons(prosCons != null && prosCons.getCons() != null ? prosCons.getCons() : Collections.emptyList())
                .redFlags(redFlags)
                .evidences(evidences)
                .interviewQuestions(questions)
                .interviewPrep(interviewPrep)
                .resumeTailor(resumeTailor)
                .tailoredGreeting(eval.getTailoredGreeting())
                .activeTask(activeTask)
                .tracker(tracker)
                .aiConfigured(aiConfigured)
                .searchConfigured(searchConfigured)
                .configuredSearchProvider(configuredProvider)
                .intelCount(intelCount)
                .hasUnappliedIntel(hasUnappliedIntel)
                .evaluationHistoryCount(historyList.size())
                .latestScoreDiff(latestDiff)
                .build();
    }

    /**
     * Stage 2：按需生成「面试攻略与 STAR 腹稿作战包」并持久化到 job_evaluation.interview_prep_json。
     * 只有在用户看中岗位/准备面试时手动触发，避免批量分析时浪费 Token。
     */
    public InterviewPrepPackDto generateInterviewPrepForBossJob(Long jobId, boolean forceRegenerate) {
        return generateInterviewPrepForJob(ScoringModels.PLATFORM_BOSS, jobId, forceRegenerate);
    }

    public InterviewPrepPackDto generateInterviewPrepForJob(String platform, Long jobId, boolean forceRegenerate) {
        return generateInterviewPrepForJob(platform, jobId, forceRegenerate, null);
    }

    public InterviewPrepPackDto generateInterviewPrepForJob(String platform, Long jobId, boolean forceRegenerate, Long requestedTrackId) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        if (jobId == null) {
            throw new IllegalArgumentException("请提供有效的岗位 ID");
        }
        BossJobDataEntity job = loadPlatformJobById(normPlatform, jobId);
        if (job == null) {
            throw new IllegalArgumentException("未找到对应" + ScoringModels.platformLabel(normPlatform) + "岗位（ID=" + jobId + "）");
        }
        long effectiveTrackId = resolveTrackId(requestedTrackId);
        String jobKey = BossService.buildBossJobKey(job);
        String researchKey = researchKeyForJob(job);
        FollowUpInputs inputs = readFollowUpInputs(normPlatform, jobKey, researchKey, effectiveTrackId);
        JobEvaluationEntity eval = inputs.evaluation();
        if (eval == null) {
            throw new IllegalStateException("请先完成该岗位的 Stage 1「AI 深度研判」，再生成专属面试攻略与 STAR 腹稿");
        }
        AiSignalsDto stage1Signals = parseSignals(eval.getSignalsJson());
        CompanySnapshotDto snapshot = CompanyResearchService.parseSnapshot(eval.getCompanySnapshotJson());
        List<RedFlagDto> redFlags = CompanyResearchService.parseRedFlags(eval.getRedFlagsJson());
        boolean reportContextStale = inputs.isCompanyStale(researchKey)
                || revalidateNativeReportCitations(stage1Signals, snapshot, redFlags, job.getCompanyName());

        PreferenceProfileDto profile = loadProfileForTrack(effectiveTrackId);
        MotherResumeFacts resume = loadMotherResumeFacts(profile, effectiveTrackId, null);
        reportContextStale |= !Objects.equals(resume.fingerprint(), eval.getAiResumeInputHash());
        if (!forceRegenerate && isNonBlank(eval.getInterviewPrepJson())) {
            InterviewPrepPackDto cached = parseInterviewPrep(eval.getInterviewPrepJson());
            if (cached != null) {
                markInterviewPrepStaleness(cached, eval);
                if (reportContextStale) cached.setStale(true);
                return cached;
            }
        }
        if (llmCaller == null) {
            throw new IllegalStateException("AI 调用组件未初始化");
        }

        if (Integer.valueOf(1).equals(eval.getStaleFlag()) || reportContextStale
                || !Objects.equals(profile.getProfileInputHash(), eval.getProfileInputHash())
                || !Objects.equals(profile.getScoringRevision(), eval.getScoringRevision())) {
            throw new IllegalStateException("研判依据已变更，请重评该岗位后生成面试攻略");
        }
        LocalContextBundle localCtx = buildLocalContext(normPlatform, job, jobKey, profile, effectiveTrackId, resume.sanitizedText());
        List<InterviewQuestionDto> stage1Questions = parseInterviewQuestions(eval.getInterviewQuestionsJson());
        String companyUserNotes = inputs.companyUserNotes();

        String customStage2 = configService != null ? configService.getConfigValue(AiAdvisorService.CFG_STAGE2_PROMPT) : null;
        String sysPrompt = buildInterviewPrepSystemPrompt(customStage2);
        String userPrompt = buildInterviewPrepUserPrompt(job, profile, localCtx, eval, stage1Signals, snapshot, redFlags, stage1Questions, companyUserNotes);

        AiService.AiChatResult chatResult = llmCaller.call(sysPrompt, userPrompt, true, LLM_TIMEOUT_SECONDS);
        JSONObject root = parseOrRepairJson(chatResult.content(), "面试攻略", AiDeepAnalysisService::validateStageTwo);

        LocalDateTime now = LocalDateTime.now();
        InterviewPrepPackDto pack = parseInterviewPrepResponse(root, job, chatResult.modelUsed(), now, stage1Questions);
        pack.setSourceAnalyzedAt(eval.getAnalyzedAt());
        pack.setSourceScoringRevision(eval.getScoringRevision());
        pack.setMarkdownBrief(buildInterviewPrepMarkdown(job, eval, stage1Signals, pack));

        String prepJson = writeJson(pack);
        if (evaluationMapper != null) {
            ScoringWriteLock.executeInWriteTransaction(
                    transactionManager,
                    () -> evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                            .setSql("id = id").apply("1 = 0")),
                    () -> {
                        JobEvaluationEntity current = findExistingAiEvaluation(normPlatform, jobKey, effectiveTrackId);
                        if (!sameStageOneSnapshot(eval, current)) {
                            throw new IllegalStateException("生成期间岗位研判已更新，请从最新报告重新生成面试攻略");
                        }
                        requireCurrentInputs(profile, current.getCompanyResearchKey(),
                                inputs.sourceKey(), current.getCompanyCacheVersion(), companyUserNotes, effectiveTrackId, resume.fingerprint());
                        evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                                .eq("id", current.getId()).set("interview_prep_json", prepJson).set("updated_at", now));
                        return 1;
                    }
            );
        }
        log.info("Stage 2 面试攻略与 STAR 腹稿生成完成: platform={}, trackId={}, jobId={}, company={}, job={}, questions={}, stars={}",
                normPlatform, effectiveTrackId, job.getId(), job.getCompanyName(), job.getJobName(),
                pack.getPredictedQuestions().size(), pack.getStarScripts().size());
        return pack;
    }

    /**
     * Stage 3：一岗一策按需生成「简历微调与导出方案」并持久化到 job_evaluation.resume_tailor_json。
     * 以脱敏简历为事实来源，结合目标 JD 与 Stage 1 要点提供投递前复核用的草稿。
     */
    public ResumeTailorPackDto generateResumeTailorForBossJob(Long jobId, boolean forceRegenerate) {
        return generateResumeTailorForJob(ScoringModels.PLATFORM_BOSS, jobId, forceRegenerate);
    }

    public ResumeTailorPackDto generateResumeTailorForJob(String platform, Long jobId, boolean forceRegenerate) {
        return generateResumeTailorForJob(platform, jobId, forceRegenerate, null, null);
    }

    public ResumeTailorPackDto generateResumeTailorForJob(String platform, Long jobId, boolean forceRegenerate, Long resumeId) {
        return generateResumeTailorForJob(platform, jobId, forceRegenerate, resumeId, null);
    }

    public ResumeTailorPackDto generateResumeTailorForJob(String platform, Long jobId, boolean forceRegenerate, Long resumeId, Long requestedTrackId) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        if (jobId == null) {
            throw new IllegalArgumentException("请提供有效的岗位 ID");
        }
        BossJobDataEntity job = loadPlatformJobById(normPlatform, jobId);
        if (job == null) {
            throw new IllegalArgumentException("未找到对应" + ScoringModels.platformLabel(normPlatform) + "岗位（ID=" + jobId + "）");
        }
        long effectiveTrackId = resolveTrackId(requestedTrackId);
        String jobKey = BossService.buildBossJobKey(job);
        String lockKey = normPlatform + ":" + jobKey + ":" + effectiveTrackId;
        if (!resumeTailorsInProgress.add(lockKey)) {
            throw new IllegalStateException("该岗位正在生成简历微调方案，请稍后刷新");
        }
        try {
            return generateResumeTailor(normPlatform, job, jobKey, forceRegenerate, resumeId, effectiveTrackId);
        } finally {
            resumeTailorsInProgress.remove(lockKey);
        }
    }

    private ResumeTailorPackDto generateResumeTailor(String normPlatform, BossJobDataEntity job, String jobKey, boolean forceRegenerate, Long explicitResumeId, long effectiveTrackId) {
        String researchKey = researchKeyForJob(job);
        FollowUpInputs inputs = readFollowUpInputs(normPlatform, jobKey, researchKey, effectiveTrackId);
        JobEvaluationEntity eval = inputs.evaluation();
        if (eval == null) {
            throw new IllegalStateException("请先完成该岗位的 Stage 1「AI 深度研判」，再生成专属简历微调方案");
        }
        AiSignalsDto stage1Signals = parseSignals(eval.getSignalsJson());
        CompanySnapshotDto sourceSnapshot = CompanyResearchService.parseSnapshot(eval.getCompanySnapshotJson());
        List<RedFlagDto> redFlags = CompanyResearchService.parseRedFlags(eval.getRedFlagsJson());
        boolean reportContextStale = inputs.isCompanyStale(researchKey)
                || revalidateNativeReportCitations(stage1Signals, sourceSnapshot, redFlags, job.getCompanyName());
        PreferenceProfileDto profile = loadProfileForTrack(effectiveTrackId);
        MotherResumeFacts trackResume = loadMotherResumeFacts(profile, effectiveTrackId, null);
        if (Integer.valueOf(1).equals(eval.getStaleFlag()) || reportContextStale
                || !Objects.equals(trackResume.fingerprint(), eval.getAiResumeInputHash())
                || !Objects.equals(profile.getProfileInputHash(), eval.getProfileInputHash())) {
            throw new IllegalStateException("研判依据已变更，请重评该岗位后生成简历微调方案");
        }

        String jobInputHash = resumeTailorJobInputHash(job);
        boolean explicitSource = explicitResumeId != null;
        MotherResumeFacts chosenResume = explicitSource
                ? loadMotherResumeFacts(profile, effectiveTrackId, explicitResumeId) : trackResume;
        ParsedResumeDraftDto draft = chosenResume.draft();
        PreferenceProfileDto resumeFacts = explicitSource
                ? (draft == null ? PreferenceProfileDto.builder().build() : PreferenceProfileDto.builder()
                        .userDegree(draft.getUserDegree())
                        .homeCity(draft.getHomeCity())
                        .targetRoles(draft.getSuggestedTargetRoles())
                        .coreSkills(draft.getCoreSkills())
                        .bonusSkills(draft.getBonusSkills())
                        .build())
                : profile;
        String sanitizedResume = chosenResume.sanitizedText();
        Long sourceResumeId = chosenResume.resumeId();
        LocalDateTime sourceResumeUpdatedAt = chosenResume.updatedAt();
        if (!forceRegenerate && isNonBlank(eval.getResumeTailorJson())) {
            ResumeTailorPackDto cached = parseResumeTailor(eval.getResumeTailorJson());
            if (cached != null) {
                boolean sameResume = cached.isExplicitSourceResume() == explicitSource
                        && Objects.equals(sourceResumeId, cached.getSourceResumeId());
                markResumeTailorStaleness(cached, eval, profile, jobInputHash, reportContextStale);
                if (!cached.isStale() && sameResume) {
                    if (!isNonBlank(cached.getTailoredResumeMarkdown())
                            || ResumeTailorService.needsLegacySynthesisUpgrade(cached.getTailoredResumeMarkdown())) {
                        String beforeMd = cached.getTailoredResumeMarkdown();
                        String upgradedMd = buildTailoredResumeMarkdown(
                                job, resumeFacts, sanitizedResume, cached, chosenResume.projects());
                        if (isNonBlank(upgradedMd) && !upgradedMd.equals(beforeMd)) {
                            cached.setTailoredResumeMarkdown(upgradedMd);
                            persistUpgradedResumeTailorIfUnchanged(eval, cached);
                        }
                    }
                    return cached;
                }
            }
        }
        if (llmCaller == null) {
            throw new IllegalStateException("AI 调用组件未初始化");
        }

        // 兼容较早版本只重算了 AI 分数、未更新 AI 报告评分版本的记录。
        if (!Objects.equals(profile.getScoringRevision(), eval.getScoringRevision())) {
            Map<String, DimensionScore> dimensions = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
            if (!dimensions.isEmpty()) {
                ScoreAggregationResult score = PreScreenScoringService.reweightEvaluation(eval, dimensions, profile);
                eval.setTotalScore(score.getTotalScore());
                eval.setGrade(score.getGrade());
            }
        }

        List<ParsedResumeProjectDto> structuredProjects = chosenResume.projects();
        // Stage 1 的经历证据来自当时参与研判的简历。显式选择另一份母版时只使用所选母版的事实。
        boolean useStageOneDetails = !explicitSource && allowsStageOneProse(inputs.companyUserNotes(), sourceSnapshot);

        String sysPrompt = buildResumeTailorSystemPrompt();
        String userPrompt = buildResumeTailorUserPrompt(job, resumeFacts, sanitizedResume, structuredProjects, eval,
                useStageOneDetails ? stage1Signals : null, useStageOneDetails ? redFlags : List.of());

        AiService.AiChatResult chatResult = llmCaller.call(sysPrompt, userPrompt, true, LLM_TIMEOUT_SECONDS);
        JSONObject root = parseOrRepairJson(chatResult.content(), "简历微调方案", AiDeepAnalysisService::validateResumeTailor);

        LocalDateTime now = LocalDateTime.now();
        ResumeTailorPackDto pack = parseResumeTailorResponse(root, chatResult.modelUsed(), now);
        pack.setSourceAnalyzedAt(eval.getAnalyzedAt());
        pack.setSourceScoringRevision(profile.getScoringRevision());
        pack.setSourceJobInputHash(jobInputHash);
        pack.setSourceResumeId(sourceResumeId);
        pack.setSourceResumeUpdatedAt(sourceResumeUpdatedAt);
        pack.setExplicitSourceResume(explicitSource);
        pack.setSourceResumeTitle(chosenResume.title());
        pack.setStale(false);
        pack.setMarkdownExport(buildResumeTailorMarkdown(job, eval, stage1Signals, pack));
        pack.setTailoredResumeMarkdown(buildTailoredResumeMarkdown(job, resumeFacts, sanitizedResume, pack, structuredProjects));

        String tailorJson = writeJson(pack);
        if (evaluationMapper != null) {
            ScoringWriteLock.executeInWriteTransaction(
                    transactionManager,
                    () -> evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                            .setSql("id = id").apply("1 = 0")),
                    () -> {
                        JobEvaluationEntity current = findExistingAiEvaluation(normPlatform, jobKey, effectiveTrackId);
                        if (!sameStageOneSnapshot(eval, current)) {
                            throw new IllegalStateException("生成期间岗位研判已更新，请从最新报告重新生成简历微调方案");
                        }
                        requireCurrentInputs(profile, current.getCompanyResearchKey(),
                                inputs.sourceKey(), current.getCompanyCacheVersion(), inputs.companyUserNotes(), effectiveTrackId, trackResume.fingerprint());
                        BossJobDataEntity currentJob = loadPlatformJobById(normPlatform, job.getId());
                        if (currentJob == null || !jobKey.equals(BossService.buildBossJobKey(currentJob))
                                || !jobInputHash.equals(resumeTailorJobInputHash(currentJob))) {
                            throw new IllegalStateException("生成期间岗位信息已更新，请按最新 JD 重新生成简历微调方案");
                        }
                        if (explicitSource && !Objects.equals(chosenResume.fingerprint(),
                                loadMotherResumeFacts(profile, effectiveTrackId, explicitResumeId).fingerprint())) {
                            throw new IllegalStateException("生成期间简历母版已更新，请按最新简历重新生成");
                        }
                        evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                                .eq("id", current.getId()).set("resume_tailor_json", tailorJson).set("updated_at", now));
                        return 1;
                    }
            );
        }
        log.info("Stage 3 一岗一策简历微调方案生成完成: jobId={}, company={}, job={}, rewrites={}, keywords={}",
                job.getId(), job.getCompanyName(), job.getJobName(),
                pack.getRewriteSuggestions().size(), pack.getKeywordAlignments().size());

        // 自动无感同步落盘至「简历中心 → AI 岗位定制版」（同岗位原地更新，同步生成 Boss 配套图片简历）
        autoSyncStage3ToResumeCenter(normPlatform, job, eval, pack, effectiveTrackId);
        return pack;
    }

    private void autoSyncStage3ToResumeCenter(
            String normPlatform,
            BossJobDataEntity job,
            JobEvaluationEntity eval,
            ResumeTailorPackDto pack,
            long effectiveTrackId
    ) {
        if (userResumeService == null || job == null || job.getId() == null || pack == null) {
            return;
        }
        String md = isNonBlank(pack.getTailoredResumeMarkdown())
                ? pack.getTailoredResumeMarkdown()
                : pack.getMarkdownExport();
        if (!isNonBlank(md)) {
            return;
        }
        try {
            Long targetTrackId = jobTrackService != null ? effectiveTrackId : null;
            String summary = !pack.isExplicitSourceResume() && eval != null
                    ? Objects.toString(eval.getTailoredGreeting(), "") : "";
            var reportDto = com.zeqi.application.scoring.dto.ResumeModels.ResumeTailorWorkbenchDto.builder()
                    .sourceResumeId(pack.getSourceResumeId())
                    .sourceResumeTitle(pack.getSourceResumeTitle())
                    .sourceResumeUpdatedAt(pack.getSourceResumeUpdatedAt())
                    .sourceJobInputHash(pack.getSourceJobInputHash())
                    .targetPlatform(normPlatform)
                    .targetJobId(job.getId())
                    .targetTrackId(targetTrackId)
                    .targetJobTitle(safe(job.getJobName()))
                    .targetCompanyName(safe(job.getCompanyName()))
                    .targetSalary(safe(job.getSalary()))
                    .targetLocation(safe(job.getLocation()))
                    .modelUsed(pack.getModelUsed())
                    .generatedAt(pack.getGeneratedAt())
                    .targetPositioning(pack.getTargetPositioning())
                    .tailoredSummary(pack.getTailoredSummary())
                    .tailoredGreeting(summary)
                    .tailoredMarkdown(md)
                    .priorityOrder(pack.getPriorityOrder() != null ? pack.getPriorityOrder() : Collections.emptyList())
                    .rewriteSuggestions(pack.getRewriteSuggestions() != null ? pack.getRewriteSuggestions() : Collections.emptyList())
                    .keywordAlignments(pack.getKeywordAlignments() != null ? pack.getKeywordAlignments() : Collections.emptyList())
                    .trimSuggestions(pack.getTrimSuggestions() != null ? pack.getTrimSuggestions() : Collections.emptyList())
                    .build();
            userResumeService.saveJobSuggestion(
                    pack.getSourceResumeId(),
                    com.zeqi.application.scoring.dto.ResumeModels.SaveTailoredResumeRequest.builder()
                            .targetPlatform(normPlatform)
                            .targetJobId(job.getId())
                            .targetTrackId(targetTrackId)
                            .targetJobTitle(safe(job.getJobName()))
                            .targetCompanyName(safe(job.getCompanyName()))
                            .tailoredMarkdown(md)
                            .summaryText(summary)
                            .autoRenderImage(false)
                            .tailorReport(reportDto)
                            .build()
            );
        } catch (Exception e) {
            log.warn("Stage 3 简历微调结果自动同步至简历中心失败 (platform={}, jobId={}): {}",
                    normPlatform, job.getId(), e.getMessage());
        }
    }

    private JSONObject parseOrRepairJson(String rawContent, String reportName, Consumer<JSONObject> validate) {
        try {
            JSONObject parsed = AiService.extractJsonObject(rawContent);
            validate.accept(parsed);
            return parsed;
        } catch (Exception firstErr) {
            log.warn("{}响应格式或必填字段校验失败，尝试一次修复", reportName);
            String repairSys = "You are a strict JSON formatter. Output ONLY one valid JSON object with no markdown or prose.";
            String repairUser = "请将以下" + reportName + "输出修复为单个 JSON 对象。保留原有业务内容，禁止补造缺失的评分、经历或证据。只返回 JSON。\n\n"
                    + truncate(rawContent, 12000);
            try {
                AiService.AiChatResult repaired = llmCaller.call(repairSys, repairUser, true, 60);
                JSONObject parsed = AiService.extractJsonObject(repaired.content());
                validate.accept(parsed);
                return parsed;
            } catch (Exception invalid) {
                throw new IllegalStateException(reportName + "内容不完整，已保留已有报告", invalid);
            }
        }
    }

    private static void validateStageOne(JSONObject root, boolean webSearchEnabled, Set<String> supportedExternalDims) {
        JSONObject dimensions = root.optJSONObject("dimensions");
        boolean scored = dimensions != null && ScoringModels.ALL_DIMENSION_KEYS.stream()
                .filter(key -> webSearchEnabled || !needsExternalEvidence(key) || supportedExternalDims.contains(key))
                .anyMatch(key -> validScoredDimension(dimensions.optJSONObject(key)));
        if (!scored) throw new IllegalArgumentException("缺少有依据的有效评分维度");
    }

    private static void validateStageTwo(JSONObject root) {
        JSONArray questions = root.optJSONArray("predictedQuestions");
        if (hasText(root, "openingPitch") && questions != null) {
            for (int i = 0; i < questions.length(); i++) {
                JSONObject question = questions.optJSONObject(i);
                if (hasText(question, "question") && hasText(question, "answerStrategy")) return;
            }
        }
        throw new IllegalArgumentException("缺少自我介绍或可演练的预测问答");
    }

    private static void validateResumeTailor(JSONObject root) {
        if (!hasText(root, "tailoredSummary")) {
            throw new IllegalArgumentException("缺少定制版个人优势总结");
        }
        boolean hasKeyword = false;
        JSONArray keywords = root.optJSONArray("keywordAlignments");
        if (keywords != null) {
            for (int i = 0; i < keywords.length(); i++) {
                JSONObject keyword = keywords.optJSONObject(i);
                if (!hasText(keyword, "keyword")) continue;
                if (normalizeKeywordStatus(keyword.optString("status")) == null) {
                    throw new IllegalArgumentException("关键词状态必须是 MATCHED、EMPHASIZE 或 GAP");
                }
                hasKeyword = true;
            }
        }
        if (hasKeyword) return;
        JSONArray rewrites = root.optJSONArray("rewriteSuggestions");
        if (rewrites != null) {
            for (int i = 0; i < rewrites.length(); i++) {
                if (hasText(rewrites.optJSONObject(i), "suggestedRewrite")) return;
            }
        }
        throw new IllegalArgumentException("缺少有效的简历改写对照或关键词对齐建议");
    }

    private static boolean hasText(JSONObject object, String field) {
        return object != null && object.opt(field) instanceof String value && !value.isBlank();
    }

    private static boolean validScoredDimension(JSONObject item) {
        return item != null && "SCORED".equalsIgnoreCase(item.optString("status"))
                && item.opt("score") instanceof Number score && Double.isFinite(score.doubleValue())
                && score.doubleValue() >= 0 && score.doubleValue() <= 100 && hasText(item, "reason");
    }

    private static boolean needsExternalEvidence(String dimension) {
        return ScoringModels.DIM_PROJECT_FUNDING.equals(dimension) || ScoringModels.DIM_INDUSTRY_OUTLOOK.equals(dimension);
    }

    static String researchKeyForJob(BossJobDataEntity job) {
        return CompanyResearchService.companyResearchKey(job.getCompanyName(), job.getIndustry(), job.getLocation());
    }

    private static boolean revalidateNativeReportCitations(
            AiSignalsDto signals, CompanySnapshotDto snapshot, List<RedFlagDto> redFlags, String companyName
    ) {
        if (signals == null || signals.getEvidences() == null) return false;
        boolean nativeSearch = WebSearchService.PROVIDER_LLM_NATIVE.equals(signals.getSearchProvider())
                || (snapshot != null && WebSearchService.PROVIDER_LLM_NATIVE.equals(snapshot.getSearchProvider()));
        return nativeSearch && CompanyResearchService.revalidateNativeCitations(signals.getEvidences(), redFlags, companyName);
    }

    private record CompanyCacheState(
            CompanyResearchCacheEntity exact,
            CompanyResearchCacheEntity source,
            boolean shared
    ) {
        boolean hasPreferredExactEvidence() {
            return shared && CompanyResearchService.hasUsablePublicCache(exact, LocalDateTime.now());
        }

        Integer sourceVersion() {
            Integer version = source != null ? source.getCacheVersion() : null;
            return version != null && version > 0 ? version : null;
        }

        boolean sourceUpdated(Integer usedVersion) {
            Integer latest = sourceVersion();
            return latest != null && latest > Objects.requireNonNullElse(usedVersion, 0);
        }

        String userNotes() {
            return exact != null && exact.getUserNotes() != null ? exact.getUserNotes().trim() : "";
        }
    }

    private CompanyCacheState readCompanyCaches(String exactKey, String sourceKey, CompanyResearchCacheEntity exact) {
        boolean shared = isNonBlank(sourceKey) && !Objects.equals(exactKey, sourceKey);
        CompanyResearchCacheEntity source = shared && companyResearchService != null
                ? companyResearchService.findCachedEntity(sourceKey) : exact;
        return new CompanyCacheState(exact, source, shared);
    }

    private record FollowUpInputs(JobEvaluationEntity evaluation, String sourceKey, CompanyCacheState caches) {
        boolean isCompanyStale(String researchKey) {
            return !Objects.equals(researchKey, evaluation.getCompanyResearchKey())
                    || caches.hasPreferredExactEvidence() || caches.sourceUpdated(evaluation.getCompanyCacheVersion());
        }

        String companyUserNotes() {
            return caches.userNotes();
        }
    }

    private FollowUpInputs readFollowUpInputs(String platform, String jobKey, String researchKey, long trackId) {
        if (transactionManager == null) {
            return findFollowUpInputs(platform, jobKey, researchKey, trackId);
        }
        // 同一 SQLite 读快照中获取报告和备注，保存备注后的新鲜度标记与备注值一起生效。
        return new TransactionTemplate(transactionManager).execute(status -> findFollowUpInputs(platform, jobKey, researchKey, trackId));
    }

    private FollowUpInputs findFollowUpInputs(String platform, String jobKey, String researchKey, long trackId) {
        JobEvaluationEntity eval = findExistingAiEvaluation(platform, jobKey, trackId);
        CompanyResearchCacheEntity exactCompany = companyResearchService != null
                ? companyResearchService.findCachedEntity(researchKey) : null;
        CompanySnapshotDto snapshot = eval != null ? CompanyResearchService.parseSnapshot(eval.getCompanySnapshotJson()) : null;
        String sourceKey = CompanyResearchService.reportedCacheSourceKey(snapshot, researchKey);
        return new FollowUpInputs(eval, sourceKey, readCompanyCaches(researchKey, sourceKey, exactCompany));
    }

    private void requireCurrentInputs(
            PreferenceProfileDto analyzedProfile,
            String exactResearchKey,
            String sourceCacheKey,
            Integer usedVersion,
            String usedUserNotes,
            long trackId,
            String resumeInputHash
    ) {
        PreferenceProfileDto current = loadProfileForTrack(trackId);
        if (!Objects.equals(analyzedProfile.getProfileInputHash(), current.getProfileInputHash())
                || !Objects.equals(analyzedProfile.getScoringRevision(), current.getScoringRevision())) {
            throw new IllegalStateException("生成期间求职意向已更新，请按当前意向重新研判");
        }
        if (!Objects.equals(resumeInputHash, loadMotherResumeFacts(current, trackId, null).fingerprint())) {
            throw new IllegalStateException("生成期间简历母版已更新，请按最新简历重新研判");
        }
        CompanyResearchCacheEntity exactLatest = companyResearchService != null
                ? companyResearchService.findCachedEntity(exactResearchKey) : null;
        CompanyCacheState caches = readCompanyCaches(exactResearchKey, sourceCacheKey, exactLatest);
        if (caches.hasPreferredExactEvidence() || caches.sourceUpdated(usedVersion)) {
            throw new IllegalStateException("生成期间公司背调已更新，请从最新资料重新研判");
        }
        String prevNotes = usedUserNotes != null ? usedUserNotes.trim() : "";
        if (!Objects.equals(prevNotes, caches.userNotes())) {
            throw new IllegalStateException("生成期间公司人工背调备注已更新，请从最新资料重新研判");
        }
    }

    private static boolean sameStageOneSnapshot(JobEvaluationEntity before, JobEvaluationEntity after) {
        return after != null && !Integer.valueOf(1).equals(after.getStaleFlag())
                && Objects.equals(before.getId(), after.getId())
                && Objects.equals(before.getAnalyzedAt(), after.getAnalyzedAt())
                && Objects.equals(before.getProfileInputHash(), after.getProfileInputHash())
                && Objects.equals(before.getScoringRevision(), after.getScoringRevision())
                && Objects.equals(before.getAiResumeInputHash(), after.getAiResumeInputHash())
                && Objects.equals(before.getCompanyResearchKey(), after.getCompanyResearchKey())
                && Objects.equals(before.getCompanyCacheVersion(), after.getCompanyCacheVersion());
    }

    private static void markInterviewPrepStaleness(InterviewPrepPackDto prep, JobEvaluationEntity evaluation) {
        if (prep != null) {
            prep.setStale(Integer.valueOf(1).equals(evaluation.getStaleFlag()) || prep.getSourceAnalyzedAt() == null
                    || !Objects.equals(prep.getSourceAnalyzedAt(), evaluation.getAnalyzedAt())
                    || !Objects.equals(prep.getSourceScoringRevision(), evaluation.getScoringRevision()));
        }
    }

    private void markResumeTailorStaleness(
            ResumeTailorPackDto tailor, JobEvaluationEntity evaluation, PreferenceProfileDto profile,
            String jobInputHash, boolean companyCacheStale
    ) {
        tailor.setStale(companyCacheStale || Integer.valueOf(1).equals(evaluation.getStaleFlag())
                || tailor.getSourceAnalyzedAt() == null
                || !Objects.equals(tailor.getSourceAnalyzedAt(), evaluation.getAnalyzedAt())
                || !Objects.equals(profile.getProfileInputHash(), evaluation.getProfileInputHash())
                || !Objects.equals(tailor.getSourceScoringRevision(), profile.getScoringRevision())
                || !jobInputHash.equals(tailor.getSourceJobInputHash())
                || (tailor.getSourceResumeId() != null && (userResumeService == null
                || !userResumeService.matchesResumeVersion(tailor.getSourceResumeId(), tailor.getSourceResumeUpdatedAt())))
                || !RESUME_TAILOR_PROMPT_VERSION.equals(tailor.getPromptVersion()));
        if (tailor.isStale()) {
            tailor.setMarkdownExport(null);
            tailor.setTailoredResumeMarkdown(null);
        }
    }

    private record MotherResumeFacts(Long resumeId, String title, LocalDateTime updatedAt,
                                     int rawLength, String sanitizedText, String fingerprint, ParsedResumeDraftDto draft) {
        List<ParsedResumeProjectDto> projects() {
            return draft != null && draft.getProjects() != null ? draft.getProjects() : List.of();
        }
    }

    String currentMotherResumeFingerprint(long trackId) {
        return loadMotherResumeFacts(loadProfileForTrack(trackId), trackId, null).fingerprint();
    }

    private MotherResumeFacts loadMotherResumeFacts(PreferenceProfileDto profile, long trackId, Long explicitResumeId) {
        var track = jobTrackService != null ? jobTrackService.requireTrackEntity(trackId) : null;
        Long linkedId = track != null && track.getResumeId() != null ? track.getResumeId()
                : profile != null ? profile.getActiveResumeId() : null;
        Long resumeId = explicitResumeId != null ? explicitResumeId : linkedId;
        if (resumeId == null && userResumeService != null
                && (profile == null || !isNonBlank(profile.getResumeText()))) {
            resumeId = userResumeService.resolveGlobalDefaultMasterResumeId(true);
        }
        var source = userResumeService != null ? userResumeService.readAiResumeSource(resumeId) : null;
        if (explicitResumeId != null) {
            if (source == null) throw new ResumeResolutionService.SelectedResumeMissingException();
            if (ResumeModels.KIND_TAILORED.equalsIgnoreCase(source.kind())) throw new IllegalArgumentException("请选择一份简历母版");
        }
        if (source == null || ResumeModels.KIND_TAILORED.equalsIgnoreCase(source.kind())) {
            String raw = profile != null ? Objects.toString(profile.getResumeText(), "") : "";
            return new MotherResumeFacts(null, null, null, raw.length(), ResumeSanitizer.sanitizeForExternalAi(raw), null, null);
        }
        String raw = Objects.toString(source.text(), "");
        String sanitized = ResumeSanitizer.sanitizeResumeForTailoring(raw, source.title());
        if (explicitResumeId != null && sanitized.isBlank()) {
            throw new IllegalArgumentException("所选简历母版没有可用正文，请换一份简历或先补充正文");
        }
        String fingerprint = inputHash(writeJson(List.of(source.id(), safe(source.title()), raw, safe(source.fileHash()),
                Objects.toString(source.updatedAt(), ""), writeJson(source.draft()))));
        return new MotherResumeFacts(source.id(), source.title(), source.updatedAt(), raw.length(), sanitized, fingerprint, source.draft());
    }

    static boolean allowsStageOneProse(String currentNotes, CompanySnapshotDto snapshot) {
        return !isNonBlank(currentNotes) && (snapshot == null || !isNonBlank(snapshot.getUserNotes()));
    }

    static String resumeTailorJobInputHash(BossJobDataEntity job) {
        String jobInput = writeJson(List.of(safe(job.getJobName()), safe(job.getCompanyName()), safe(job.getSalary()),
                safe(job.getExperience()), safe(job.getDegree()), safe(job.getIndustry()), safe(job.getCompanyScale()),
                safe(job.getLocation()), safe(job.getJobDescription())));
        return inputHash(jobInput);
    }

    private static String inputHash(String input) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }

    private JobEvaluationEntity buildAndPersistEvaluation(
            String normPlatform,
            BossJobDataEntity job,
            String jobKey,
            PreferenceProfileDto profile,
            LocalContextBundle localCtx,
            CompanyResearchContext research,
            AiService.AiChatResult chatResult,
            JSONObject root,
            Runnable beforeReportWrite,
            long trackId,
            String resumeInputHash,
            JobIntelService.SanitizedIntelContext intelCtx
    ) {
        // 1. 允许溯源的真实 URL 白名单（来源于本次真实联网检索或服务端直采的智联公开企业名片/职Q页面）
        Map<String, EvidenceItemDto> verifiedByUrl = new LinkedHashMap<>();
        if (research.evidences() != null) {
            for (EvidenceItemDto ev : research.evidences()) {
                if (ev == null || (!research.webSearchEnabled() && !ev.isVerified())) continue;
                String norm = WebSearchService.normalizeValidHttpUrl(ev.getUrl());
                if (norm != null) {
                    verifiedByUrl.putIfAbsent(norm, ev);
                }
            }
        }

        // 2. 解析并校验 10 个维度分数（若求职者已回填一手情报，允许解锁对应客观维度）
        Map<String, DimensionScore> dimensions = parseAndGuardDimensions(
                root.optJSONObject("dimensions"), research.webSearchEnabled(), intelCtx.supportedExternalDims());

        // 3. 风险扣分（0~20）与本地硬红线继承（黑名单/硬红线绝不被 AI 覆写洗白）
        double riskPenalty = clamp(root.optDouble("riskPenalty", 0.0), 0.0, 20.0);
        VetoState veto = resolveInheritedHardVeto(normPlatform, job, jobKey, profile, trackId);

        // 4. 统一走 ScoringAggregator 聚合（遵守 AI_DEEP 客观覆盖率 <50% 封顶 A 规则，且与 0ms 权重重算完全同源）
        ScoreAggregationResult agg = ScoringAggregator.aggregate(
                dimensions,
                profile.getWeights(),
                riskPenalty,
                veto.triggered(),
                veto.reasons(),
                ScoringModels.STAGE_AI_DEEP
        );

        // 5. 解析推荐理由、优缺点、红旗、证据、面试反问与定制开场白（强制 URL 溯源校验）
        List<String> recommendReasons = readStringArray(root.optJSONArray("recommendReasons"), 6, 80);
        if (recommendReasons.isEmpty()) {
            recommendReasons = buildFallbackRecommendReasons(dimensions, agg);
        }

        List<String> pros = readStringArray(root.optJSONArray("pros"), 6, 140);
        List<String> cons = readStringArray(root.optJSONArray("cons"), 6, 140);
        ProsConsPayload prosCons = ProsConsPayload.builder().pros(pros).cons(cons).build();

        List<RedFlagDto> redFlags = parseAndFilterRedFlags(root.optJSONArray("redFlags"), research.redFlags(), verifiedByUrl, job.getCompanyName());
        List<EvidenceItemDto> evidences = parseAndFilterEvidences(root.optJSONArray("evidences"), verifiedByUrl);
        List<InterviewQuestionDto> interviewQuestions = parseInterviewQuestionsJson(root.optJSONArray("interviewQuestions"));
        CompanySnapshotDto companySnapshot = mergeCompanySnapshot(root.optJSONObject("companySnapshot"), research);

        JSONObject signalsObj = root.optJSONObject("signals");
        String actionVerdict = normalizeActionVerdict(
                firstNonBlank(root.optString("actionVerdict", ""), signalsObj != null ? signalsObj.optString("actionVerdict", "") : ""),
                agg,
                redFlags
        );
        String jobArchetype = cleanStr(
                firstNonBlank(root.optString("jobArchetype", ""), signalsObj != null ? signalsObj.optString("jobArchetype", "") : ""),
                90
        );
        String executiveVerdict = cleanStr(
                firstNonBlank(root.optString("executiveVerdict", ""), signalsObj != null ? signalsObj.optString("executiveVerdict", "") : ""),
                320
        );
        Double preScore = localCtx.preScreenScore();
        Double scoreDelta = preScore != null && agg.getTotalScore() != null
                ? ScoringAggregator.round1(agg.getTotalScore() - preScore) : null;
        String scoreDeltaReason = cleanStr(
                firstNonBlank(root.optString("scoreDeltaReason", ""), signalsObj != null ? signalsObj.optString("scoreDeltaReason", "") : ""),
                240
        );
        List<EntryAngleDto> entryAngles = parseEntryAngles(
                root.optJSONArray("entryAngles") != null
                        ? root.optJSONArray("entryAngles")
                        : (signalsObj != null ? signalsObj.optJSONArray("entryAngles") : null)
        );
        List<String> gapMitigations = readStringArray(
                root.optJSONArray("gapMitigations") != null
                        ? root.optJSONArray("gapMitigations")
                        : (signalsObj != null ? signalsObj.optJSONArray("gapMitigations") : null),
                5, 200
        );
        String negotiationAnchor = cleanStr(
                firstNonBlank(root.optString("negotiationAnchor", ""), signalsObj != null ? signalsObj.optString("negotiationAnchor", "") : ""),
                260
        );

        AiSignalsDto signals = AiSignalsDto.builder()
                .actionVerdict(actionVerdict)
                .actionVerdictLabel(verdictLabel(actionVerdict))
                .jobArchetype(jobArchetype)
                .executiveVerdict(executiveVerdict)
                .preScreenScore(preScore)
                .preScreenGrade(localCtx.preScreenGrade())
                .scoreDelta(scoreDelta)
                .scoreDeltaReason(scoreDeltaReason)
                .marketBenchmark(localCtx.marketBenchmark())
                .entryAngles(entryAngles)
                .gapMitigations(gapMitigations)
                .negotiationAnchor(negotiationAnchor)
                .vacancyDiagnosis(cleanStr(signalsObj != null ? signalsObj.optString("vacancyDiagnosis", "") : "", 260))
                .companyMatrixDiagnosis(cleanStr(signalsObj != null ? signalsObj.optString("companyMatrixDiagnosis", "") : "", 260))
                .skillGaps(readStringArray(signalsObj != null ? signalsObj.optJSONArray("skillGaps") : null, 8, 60))
                .highlights(readStringArray(signalsObj != null ? signalsObj.optJSONArray("highlights") : null, 8, 60))
                .evidences(evidences)
                .webSearchEnabled(research.webSearchEnabled())
                .searchProvider(research.searchProvider())
                .warnings(research.warnings() != null ? new ArrayList<>(research.warnings()) : new ArrayList<>())
                .build();

        String rawGreeting = cleanStr(root.optString("tailoredGreeting", ""), 400);
        String safeGreeting = ResumeSanitizer.sanitize(rawGreeting);
        if (safeGreeting.isBlank()) {
            safeGreeting = buildFallbackGreeting(job, profile);
        }

        LocalDateTime now = LocalDateTime.now();
        JobEvaluationEntity entity = new JobEvaluationEntity();
        entity.setPlatform(normPlatform);
        entity.setSourceRowId(job.getId());
        entity.setJobKey(jobKey);
        entity.setCompanyName(job.getCompanyName());
        entity.setEvalStage(ScoringModels.STAGE_AI_DEEP);
        entity.setTotalScore(agg.getTotalScore());
        entity.setSubjectiveScore(agg.getSubjectiveScore());
        entity.setObjectiveScore(agg.getObjectiveScore());
        entity.setRiskPenalty(agg.getRiskPenalty());
        entity.setGrade(agg.getGrade());
        entity.setQuadrantLabel(agg.getQuadrantLabel());
        entity.setVetoTriggered(agg.isVetoTriggered() ? 1 : 0);
        entity.setVetoReasonsJson(writeJson(agg.getVetoReasons()));
        entity.setCoverageRatio(agg.getCoverageRatio());
        entity.setOverallConfidence(agg.getOverallConfidence());
        entity.setRecommendReasonsJson(writeJson(recommendReasons));
        entity.setDimensionScoresJson(writeJson(dimensions));
        entity.setSignalsJson(writeJson(signals));
        entity.setRedFlagsJson(writeJson(redFlags));
        entity.setProsConsJson(writeJson(prosCons));
        entity.setInterviewQuestionsJson(writeJson(interviewQuestions));
        entity.setCompanySnapshotJson(writeJson(companySnapshot));
        entity.setTailoredGreeting(safeGreeting);
        entity.setProfileInputHash(profile.getProfileInputHash());
        entity.setAiResumeInputHash(resumeInputHash);
        entity.setAiIntelInputHash(intelCtx.inputHash());
        entity.setScoringRevision(profile.getScoringRevision());
        entity.setCompanyCacheVersion(research.cacheVersion());
        entity.setCompanyResearchKey(research.researchKey());
        entity.setStaleFlag(0);
        entity.setTrackId(trackId);
        entity.setModelUsed(chatResult.modelUsed());
        entity.setPromptVersion(AI_DEEP_PROMPT_VERSION);
        entity.setAnalyzedAt(now);
        entity.setUpdatedAt(now);

        return persistAiEvaluation(entity, jobKey, now, profile, research.effectiveCacheKey(), research.userNotes(), beforeReportWrite, trackId, intelCtx);
    }

    private JobEvaluationEntity persistAiEvaluation(JobEvaluationEntity computed, String jobKey, LocalDateTime now,
                                                    PreferenceProfileDto profile, String sourceCacheKey,
                                                    String usedCompanyNotes, Runnable beforeReportWrite, long trackId,
                                                    JobIntelService.SanitizedIntelContext intelCtx) {
        if (evaluationMapper == null) {
            if (beforeReportWrite != null) beforeReportWrite.run();
            return computed;
        }
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                        .setSql("id = id").apply("1 = 0")),
                () -> {
                    requireCurrentInputs(profile, computed.getCompanyResearchKey(), sourceCacheKey,
                            computed.getCompanyCacheVersion(), usedCompanyNotes, trackId, computed.getAiResumeInputHash());
                    if (beforeReportWrite != null) beforeReportWrite.run();
                    JobEvaluationEntity existing = findExistingAiEvaluation(computed.getPlatform(), jobKey, trackId);
                    if (existing == null) {
                        computed.setCreatedAt(now);
                        evaluationMapper.insert(computed);
                    } else {
                        computed.setId(existing.getId());
                        computed.setCreatedAt(existing.getCreatedAt());
                        // 保留已生成的 Stage 2 按需面试攻略与 Stage 3 简历微调方案，避免重跑 Stage 1 时误删用户的定制材料
                        if (!isNonBlank(computed.getInterviewPrepJson()) && isNonBlank(existing.getInterviewPrepJson())) {
                            computed.setInterviewPrepJson(existing.getInterviewPrepJson());
                        }
                        if (!isNonBlank(computed.getResumeTailorJson()) && isNonBlank(existing.getResumeTailorJson())) {
                            computed.setResumeTailorJson(existing.getResumeTailorJson());
                        }
                        evaluationMapper.updateById(computed);
                    }
                    if (jobIntelService != null) {
                        try {
                            int cnt = intelCtx != null ? intelCtx.logCount() : 0;
                            int resolvedCnt = intelCtx != null ? intelCtx.answeredQuestionCount() : 0;
                            jobIntelService.recordEvaluationHistory(existing, computed, cnt, resolvedCnt);
                        } catch (Exception ex) {
                            log.warn("记录 AI 评估历史快照失败（不影响主报告保存）: {}", ex.getMessage());
                        }
                    }
                    return computed;
                }
        );
    }

    private JobEvaluationEntity findExistingAiEvaluation(String platform, String jobKey, long trackId) {
        if (evaluationMapper == null || jobKey == null || jobKey.isBlank()) return null;
        return evaluationMapper.selectOne(new QueryWrapper<JobEvaluationEntity>()
                .eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("job_key", jobKey)
                .eq("eval_stage", ScoringModels.STAGE_AI_DEEP)
                .eq("track_id", trackId));
    }

    private JobEvaluationEntity findExistingPreScreenEvaluation(String platform, String jobKey, long trackId) {
        if (evaluationMapper == null || jobKey == null || jobKey.isBlank()) return null;
        return evaluationMapper.selectOne(new QueryWrapper<JobEvaluationEntity>()
                .eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("job_key", jobKey)
                .eq("eval_stage", ScoringModels.STAGE_PRE_SCREEN)
                .eq("track_id", trackId));
    }

    /**
     * 解析 10 维打分并施加 0-Key 诚实护栏：未联网时严禁捏造 project_funding / industry_outlook 结论。
     */
    static Map<String, DimensionScore> parseAndGuardDimensions(JSONObject dimsObj, boolean webSearchEnabled) {
        return parseAndGuardDimensions(dimsObj, webSearchEnabled, Set.of());
    }

    public static Map<String, DimensionScore> parseAndGuardDimensions(JSONObject dimsObj, boolean webSearchEnabled, Set<String> supportedExternalDims) {
        Map<String, DimensionScore> result = new LinkedHashMap<>();
        for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
            DimensionMeta meta = ScoringModels.DIMENSION_META_MAP.get(key);
            JSONObject item = dimsObj != null ? dimsObj.optJSONObject(key) : null;

            boolean scored = validScoredDimension(item);
            Double scoreVal = scored ? ScoringAggregator.round1(item.optDouble("score")) : null;
            String confidence = normalizeConfidence(item != null ? item.optString("confidence", "") : "", scored);
            String reason = cleanStr(item != null ? item.optString("reason", "") : "", 220);

            // 联网关闭时，只允许本次实际输入中有对应一手证据的客观维度计分。
            if (!webSearchEnabled && needsExternalEvidence(key) && !supportedExternalDims.contains(key)) {
                scored = false;
                scoreVal = null;
                confidence = "UNKNOWN";
                reason = "未开启联网背调，本次一手情报也缺少该维度的对应证据。";
            }

            if (!scored) {
                scoreVal = null;
                confidence = "UNKNOWN";
                if (reason.isBlank()) {
                    reason = "当前暂无足够客观依据支撑打分，诚实标为待查证。";
                }
            }

            result.put(key, DimensionScore.builder()
                    .key(key)
                    .label(meta != null ? meta.getLabel() : key)
                    .axis(meta != null ? meta.getAxis() : ScoringModels.AXIS_OBJECTIVE)
                    .status(scored ? ScoringModels.STATUS_SCORED : ScoringModels.STATUS_UNKNOWN)
                    .score(scoreVal)
                    .confidence(confidence)
                    .reason(reason)
                    .build());
        }
        return result;
    }

    /**
     * 代码级 URL 溯源过滤：只保留在本次真实检索结果白名单中的 URL，其余一律剥离（杜绝 AI 编假网址）。
     */
    static List<EvidenceItemDto> parseAndFilterEvidences(
            JSONArray aiEvidences,
            Map<String, EvidenceItemDto> verifiedByUrl
    ) {
        List<EvidenceItemDto> out = new ArrayList<>();
        Set<String> includedUrls = new LinkedHashSet<>();

        if (aiEvidences != null) {
            for (int i = 0; i < aiEvidences.length(); i++) {
                JSONObject obj = aiEvidences.optJSONObject(i);
                if (obj == null) continue;
                String title = cleanStr(obj.optString("title", ""), 120);
                String snippet = cleanStr(obj.optString("snippet", ""), 260);
                if (title.isBlank() && snippet.isBlank()) continue;

                String rawUrl = WebSearchService.normalizeValidHttpUrl(obj.optString("url", ""));
                EvidenceItemDto matchedReal = rawUrl != null ? verifiedByUrl.get(rawUrl) : null;
                if (matchedReal != null) {
                    if (includedUrls.add(rawUrl)) out.add(matchedReal);
                    continue;
                }

                String dim = cleanStr(obj.optString("dimension", ""), 40);
                out.add(EvidenceItemDto.builder()
                        .dimension(dim)
                        .title(title)
                        .snippet(snippet)
                        .queryTopic("AI_CITED")
                        .verified(false)
                        .build());
            }
        }

        // 补入其余高相关已验证原始搜索来源，方便用户核对全文
        for (EvidenceItemDto real : verifiedByUrl.values()) {
            if (out.size() >= 10) break;
            if (real.getUrl() != null && includedUrls.add(real.getUrl())) {
                out.add(real);
            }
        }
        return out;
    }

    static List<RedFlagDto> parseAndFilterRedFlags(
            JSONArray aiFlags,
            List<RedFlagDto> searchLeads,
            Map<String, EvidenceItemDto> sources,
            String companyName
    ) {
        List<RedFlagDto> out = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        if (aiFlags != null) {
            for (int i = 0; i < aiFlags.length(); i++) {
                JSONObject obj = aiFlags.optJSONObject(i);
                if (obj == null) continue;
                String title = cleanStr(obj.optString("title", ""), 90);
                String detail = cleanStr(obj.optString("detail", ""), 240);
                if (title.isBlank() && detail.isBlank()) continue;

                String safeUrl = CompanyResearchService.supportedRiskSource(obj, sources, companyName);
                String severity = normalizeSeverity(obj.optString("severity", "MEDIUM"));
                String category = cleanStr(obj.optString("category", "其他"), 20);

                String dedupKey = (title + "|" + (safeUrl != null ? safeUrl : "")).toLowerCase(Locale.ROOT);
                if (seenKeys.add(dedupKey)) {
                    out.add(RedFlagDto.builder()
                            .severity(severity)
                            .category(category.isBlank() ? "其他" : category)
                            .title(title.isBlank() ? "潜在风险提示" : title)
                            .detail(detail)
                            .sourceUrl(safeUrl)
                            .verified(false)
                            .build());
                }
            }
        }

        if (searchLeads != null) {
            for (RedFlagDto sf : searchLeads) {
                if (sf == null) continue;
                boolean alreadyCoveredUrl = sf.getSourceUrl() != null
                        && out.stream().anyMatch(f -> sf.getSourceUrl().equals(f.getSourceUrl()));
                if (!alreadyCoveredUrl && out.size() < 8) {
                    out.add(sf);
                }
            }
        }
        return out;
    }

    private record VetoState(boolean triggered, List<String> reasons) {}

    private VetoState resolveInheritedHardVeto(String normPlatform, BossJobDataEntity job, String jobKey, PreferenceProfileDto profile, long trackId) {
        JobEvaluationEntity pre = findExistingPreScreenEvaluation(normPlatform, jobKey, trackId);
        EvaluationSummaryDto checked = BossRecommendationService.applyLiveBlacklistGuard(
                pre != null ? BossRecommendationService.toSummaryDto(pre) : null, job,
                pre != null && PreScreenScoringService.PRE_SCREEN_VERSION.equals(pre.getPromptVersion()),
                true, loadBlacklistSnapshot(normPlatform));
        return checked != null && checked.isVetoTriggered()
                ? new VetoState(true, checked.getVetoReasons()) : new VetoState(false, List.of());
    }

    private record LocalContextBundle(
            String sanitizedResume,
            Long observedDays,
            BossRecommendationService.VacancyStage vacancyStage,
            BossRecommendationService.ResponseHeat responseHeat,
            List<JobChangeItemDto> recentChanges,
            int companyActiveJobCount,
            Double salaryPercentile,
            List<String> companyPeerSamples,
            MarketSalaryBenchmarkDto marketBenchmark,
            Double preScreenScore,
            String preScreenGrade,
            List<String> preScreenReasons
    ) {}

    private LocalContextBundle buildLocalContext(String normPlatform, BossJobDataEntity job, String jobKey, PreferenceProfileDto profile,
                                                 long trackId, String sanitizedResume) {

        LocalDateTime now = LocalDateTime.now();

        Long observedDays = null;
        if (job.getFirstSeenAt() != null && job.getLastSeenAt() != null) {
            observedDays = Math.max(1L, Duration.between(job.getFirstSeenAt(), job.getLastSeenAt()).toDays() + 1L);
        }
        var vacancyStage = BossRecommendationService.evaluateVacancyStage(job, observedDays, now);
        var responseHeat = BossRecommendationService.evaluateResponseHeat(job, observedDays, now);

        List<JobChangeItemDto> changes = jobChangeLogService != null
                ? jobChangeLogService.loadChangesForJob(normPlatform, jobKey, 10)
                : Collections.emptyList();

        JobEvaluationEntity preEval = findExistingPreScreenEvaluation(normPlatform, jobKey, trackId);
        Double preScreenScore = preEval != null ? preEval.getTotalScore() : null;
        String preScreenGrade = preEval != null ? preEval.getGrade() : null;
        List<String> preScreenReasons = preEval != null
                ? PreScreenScoringService.parseStringList(preEval.getRecommendReasonsJson())
                : Collections.emptyList();

        int activeCount = 1;
        Double percentile = null;
        List<String> peerSamples = new ArrayList<>();
        MarketSalaryBenchmarkDto marketBenchmark = null;
        List<BossJobDataEntity> platformJobs = loadPlatformJobs(normPlatform);
        if (!platformJobs.isEmpty()) {
            int demoteDays = profile != null && profile.getUnseenDemoteDays() != null ? profile.getUnseenDemoteDays() : 14;
            List<BossJobDataEntity> allJobs = MarketInsightService.deduplicateByJobKey(platformJobs);
            marketBenchmark = computeLocalMarketBenchmark(job, allJobs);

            if (isNonBlank(job.getCompanyName())) {
                Map<String, PreScreenScoringService.CompanyPeerStats> peerMap =
                        PreScreenScoringService.buildCompanyPeerStats(allJobs, demoteDays, now);
                String companyKey = PreScreenScoringService.normalizeCompanyKey(job.getCompanyName());
                PreScreenScoringService.CompanyPeerStats stats = peerMap.get(companyKey);
                if (stats != null) {
                    activeCount = stats.activeCount();
                    BossService.SalaryInfo sInfo = BossService.parseSalary(job.getSalary());
                    if (sInfo != null) {
                        percentile = stats.salaryPercentile(sInfo.medianK);
                    }
                }
                for (BossJobDataEntity other : allJobs) {
                    if (other == null || Objects.equals(other.getId(), job.getId())) continue;
                    if (BossService.isPlatformClosed(other)) continue;
                    if (!companyKey.equals(PreScreenScoringService.normalizeCompanyKey(other.getCompanyName()))) continue;
                    peerSamples.add(safe(other.getJobName()) + " (" + safe(other.getSalary()) + ")");
                    if (peerSamples.size() >= 6) break;
                }
            }
        }

        return new LocalContextBundle(
                sanitizedResume, observedDays, vacancyStage, responseHeat,
                changes, activeCount, percentile, peerSamples,
                marketBenchmark, preScreenScore, preScreenGrade, preScreenReasons
        );
    }

    /**
     * 基于本地已抓取在招样本计算同城/同搜索词挂牌月薪 P25/P50/P75 水位，
     * 让 AI 评估薪资竞争力与岗位含金量有真实市场锚点而非拍脑袋猜测。
     */
    static MarketSalaryBenchmarkDto computeLocalMarketBenchmark(BossJobDataEntity targetJob, List<BossJobDataEntity> allJobs) {
        if (targetJob == null || allJobs == null || allJobs.isEmpty()) return null;
        String city = extractCity(targetJob.getLocation());
        List<String> jobKws = BossService.parseSearchKeywords(targetJob.getSearchKeywords());
        String primaryKw = !jobKws.isEmpty() ? jobKws.get(0) : "";

        List<Double> cityKwMedians = new ArrayList<>();
        List<Double> cityMedians = new ArrayList<>();
        List<Double> allMedians = new ArrayList<>();

        for (BossJobDataEntity row : allJobs) {
            if (row == null || BossService.isPlatformClosed(row) || BossService.isUserIgnored(row)) continue;
            BossService.SalaryInfo si = BossService.parseSalary(row.getSalary());
            if (si == null || si.medianK <= 0) continue;
            allMedians.add(si.medianK);
            boolean sameCity = !city.isBlank() && city.equals(extractCity(row.getLocation()));
            if (sameCity) {
                cityMedians.add(si.medianK);
                if (!primaryKw.isBlank()) {
                    List<String> rowKws = BossService.parseSearchKeywords(row.getSearchKeywords());
                    if (rowKws.stream().anyMatch(k -> k.equalsIgnoreCase(primaryKw))) {
                        cityKwMedians.add(si.medianK);
                    }
                }
            }
        }

        List<Double> chosen;
        String scopeLabel;
        if (cityKwMedians.size() >= 5) {
            chosen = cityKwMedians;
            scopeLabel = city + " ·「" + primaryKw + "」在招样本";
        } else if (cityMedians.size() >= 3) {
            chosen = cityMedians;
            scopeLabel = city + " · 同城在招样本";
        } else if (allMedians.size() >= 3) {
            chosen = allMedians;
            scopeLabel = "全库在招样本";
        } else {
            return null;
        }

        Collections.sort(chosen);
        double p25 = ScoringAggregator.round1(percentileValue(chosen, 0.25));
        double p50 = ScoringAggregator.round1(percentileValue(chosen, 0.50));
        double p75 = ScoringAggregator.round1(percentileValue(chosen, 0.75));

        BossService.SalaryInfo targetSalary = BossService.parseSalary(targetJob.getSalary());
        Double jobMedianK = targetSalary != null && targetSalary.medianK > 0 ? ScoringAggregator.round1(targetSalary.medianK) : null;
        Double rank = null;
        String summary;
        if (jobMedianK != null) {
            double targetMedian = targetSalary.medianK;
            long below = chosen.stream().filter(v -> v < targetMedian).count();
            long tied = chosen.stream().filter(v -> v == targetMedian).count();
            double midpointRank = (below + 0.5 * tied) / chosen.size();
            rank = ScoringAggregator.round2(midpointRank);
            int topPct = Math.max(1, (int) Math.round((1.0 - midpointRank) * 100));
            String tierText = Double.compare(jobMedianK, p50) == 0 ? "与样本中位数持平"
                    : midpointRank >= 0.75 ? ("处于样本前 " + topPct + "% 高薪梯队")
                    : midpointRank >= 0.50 ? "处于样本中上水位"
                    : midpointRank >= 0.25 ? "处于样本 P25~P50 中下水位"
                    : "低于本地 P25，薪资明显偏低";
            summary = String.format(Locale.ROOT, "%s (n=%d)：P25 %.1fK / P50 %.1fK / P75 %.1fK → 该岗中位 %.1fK，%s",
                    scopeLabel, chosen.size(), p25, p50, p75, jobMedianK, tierText);
        } else {
            summary = String.format(Locale.ROOT, "%s (n=%d)：P25 %.1fK / P50 %.1fK / P75 %.1fK（该岗未解析出明确月薪中位数）",
                    scopeLabel, chosen.size(), p25, p50, p75);
        }

        return MarketSalaryBenchmarkDto.builder()
                .scopeLabel(scopeLabel)
                .sampleCount(chosen.size())
                .p25K(p25)
                .p50K(p50)
                .p75K(p75)
                .jobMedianK(jobMedianK)
                .percentileRank(rank)
                .summary(summary)
                .build();
    }

    private static double percentileValue(List<Double> sorted, double p) {
        if (sorted.isEmpty()) return 0.0;
        if (sorted.size() == 1) return sorted.get(0);
        double idx = p * (sorted.size() - 1);
        int lo = (int) Math.floor(idx);
        int hi = (int) Math.ceil(idx);
        if (lo == hi) return sorted.get(lo);
        return sorted.get(lo) + (sorted.get(hi) - sorted.get(lo)) * (idx - lo);
    }

    public static String normalizeScoringStyle(String raw) {
        if (raw == null || raw.isBlank()) return "STRICT";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if ("BALANCED".equals(u) || "EXPLORE".equals(u)) return u;
        return "STRICT";
    }

    /**
     * Stage 1 可视化/可自定义策略提示词（不含受保护 JSON Schema，用户改写不会破坏雷达图与结构解析）。
     */
    public static String defaultStage1StrategyPrompt(String scoringStyle) {
        String style = normalizeScoringStyle(scoringStyle);
        String personaAndScale = switch (style) {
            case "BALANCED" -> """
                    你是一位客观中立、兼具实战洞察力的资深招聘参谋与职业规划专家。
                    请均衡评估岗位与求职者的双向契合度，既不盲目吹捧，也不因次要短板一棍子打死。

                    一、10 维均衡打分标尺：
                    - 90~100 分（极佳契合）：核心技术与业务诉求高度吻合、薪资明显优于本地中位数、岗位真实核心；
                    - 75~89 分（良好推荐）：核心条件扎实匹配，存在小幅可补齐的框架/行业差异；
                    - 60~74 分（中等可谈）：存在一定妥协（薪资偏平、边界偏宽或需核实作息/团队情况）；
                    - 45~59 分（偏弱/谨慎）：核心职责差距较大、薪资低于预期或隐患较多；
                    - 0~44 分（不匹配/避坑）：伪岗、电销/纯客服伪装研发、严重薪资陷阱或高危负面舆情。""";
            case "EXPLORE" -> """
                    你是一位擅长发掘转型机会与潜力红利的资深职业参谋。
                    求职者愿意主动探索跨界/新赛道机会：对可迁移技能给予合理认可，同时仍须严格识别伪岗、低底薪销售陷阱与严重舆情风险。

                    一、10 维探索机会型打分标尺：
                    - 90~100 分（高潜力机会）：核心能力可快速迁移、赛道成长性强或薪资极具吸引力；
                    - 75~89 分（值得冲刺）：即使部分工具词未完全重合，但底层能力相通、值得投递争取面试；
                    - 60~74 分（可试水备选）：有一定跨度或条件妥协，可先沟通了解真实职责；
                    - 45~59 分（跨度过大/性价比低）：转型成本过高或薪资明显倒挂；
                    - 0~44 分（伪岗/高危避坑）：挂名热点岗实则电销/课程顾问/低质外包、或严重舆情实锤。""";
            default -> """
                    你是一位严格把关、直言不讳、完全站在求职者立场的资深招聘参谋与职业规划专家。
                    你的核心职责不是给所有岗位客套打高分，而是帮助求职者精准识别真正高 ROI 的好机会、拦截伪岗/暗坑，并给出严格锚定求职者真实简历的切入策略。

                    一、严苛 10 维打分标尺（防“水高分”铁律，必须拉开差距）：
                    - 90~100 分（罕见顶配）：硬需求高度咬合、薪资 ≥ 本地 P75 或显著超预期、业务核心度高且无明显硬伤；
                    - 75~89 分（明确优良）：满足绝大部分核心条件，仅存在小幅可补齐缺口或轻微不确定性；
                    - 60~74 分（勉强可用/有妥协）：薪资偏低、技术栈半匹配、岗位边界偏杂、或存在必须提前核实的隐患；
                    - 45~59 分（明显短板/低性价比）：核心职责错配、薪资明显低于底线或本地 P25、或疑似一人顶全队廉价岗；
                    - 0~44 分（伪岗/高危避坑）：挂名热点岗位实则电销/课程顾问/纯客服/编剧内容岗/低质外包驻场、宽薪资带赌提成（跨度 >2 倍）、严重舆情实锤。""";
        };

        return personaAndScale + "\n\n" + """
                二、JD 暗坑识别与行动结论规则：
                - 主动识别常见暗坑：挂名 AI/研发实则销售/客服/编剧/培训招生、兼职伪装全职、薪资跨度过大（>2倍）暗藏低底薪高绩效、外包/驻场未明说、单人承担全公司 IT 杂活、空洞画饼无具体业务场景。
                - actionVerdict 严格四选一：
                  * "GO"（优先立刻投）：综合优质且无致命硬伤，值得立刻花精力定制沟通；
                  * "VERIFY"（可投·先核实）：核心匹配度尚可，但存在 1~2 个必须首轮问清的关键隐患（如团队人数/作息/薪资结构）；
                  * "BACKUP"（保底备选）：食之无味弃之可惜，仅适合作为保底或练手；
                  * "SKIP"（建议跳过）：明显伪岗、方向严重错配或性价比极低，不建议消耗时间。

                三、开场白与切入点风格要求：
                - entryAngles[].cvProof 和 tailoredGreeting 严格锚定求职者脱敏简历里的真实经历与核心技能，绝不编造不存在的项目或指标；
                - tailoredGreeting 为 80~160 字自然真诚的中文 Boss 直聘首条开场白，直接融入最核心的 1~2 个真实切入点，不出现隐私信息、不用廉价模板套话。""";
    }

    private static String buildSystemPrompt(boolean webSearchEnabled, String scoringStyle, String customStrategyPrompt, boolean hasFirstHandIntel) {
        String activeStrategy = (customStrategyPrompt != null && !customStrategyPrompt.isBlank())
                ? customStrategyPrompt.trim()
                : defaultStage1StrategyPrompt(scoringStyle);

        String intelRule = hasFirstHandIntel
                ? "\n5. 一手情报增量重评规则（最高优先级）：用户已补充与 HR/面试官沟通后的一手事实。请基于这些真实一手证据重新评分，点亮原先因缺资料而标 UNKNOWN 的对应维度（例如 WLB、薪资兑现、团队核心度、项目资金等）；在 redFlags 中标出新暴露的风险（如试用期打折/强加班/外包转正难）；同时在 interviewQuestions 中主动淘汰已核实清楚的问题，仅针对仍存疑的盲区生成下一轮（如二面总监/终面HRBP）的新反问。"
                : "";

        return activeStrategy + "\n\n" + """
                ==================== 以下为系统受保护输出契约（必须严格遵守） ====================
                请结合求职者的脱敏背景、目标岗位详情、P2规则初筛基准、本地市场薪资水位、空置与复扫异动轨迹、同社在招矩阵%s，对该岗位做 Stage 1 深度参谋研判，并严格只返回一个合法 JSON 对象（不要输出 Markdown 代码块标记或多余解释）。

                1. 必须完整输出以下 10 个维度（A轴主观5维 + B轴客观5维，供 10 维雷达图渲染），分数范围 0-100：
                   role_skill_fit（岗位技能匹配）、personal_growth_fit（履历增值与跳槽溢价）、salary_fit（薪资匹配）、location_fit（办公地点匹配）、welfare_fit（WLB作息与福利体验）、role_coreness（岗位核心度与地位）、company_stability（公司稳定性）、job_freshness（岗位新鲜度与活跃度）、project_funding（团队资源与项目资金）、industry_outlook（行业未来前景）。
                2. 诚实未知原则：缺乏可靠依据的维度必须设 status="UNKNOWN"、score=null、confidence="UNKNOWN"，严禁编造财报、融资额或裁员新闻。
                3. 链接仅引用【联网背调素材】中的真实 URL。redFlags[].sourceQuote 必须是来源中指向目标公司的原文。风险推断归入待核实线索，无对应原文时 sourceUrl 和 sourceQuote 均填 null。
                4. 风险扣分 riskPenalty 取值 0~20（仅用于独立额外风险，不要与单维低分重复扣分）。%s

                返回 JSON Schema：
                {
                  "actionVerdict": "GO|VERIFY|BACKUP|SKIP",
                  "jobArchetype": "一句话点破该岗真实原型(<=30字)",
                  "executiveVerdict": "2-3句说人话的顾问一锤定音总评：值不值得投、最大亮点与最大赌注(<=180字)",
                  "scoreDeltaReason": "对比P2规则初筛分，说明AI精读JD与简历后为何上调、下调或维持判断(<=140字)",
                  "dimensions": {
                    "<10个维度key>": { "status": "SCORED|UNKNOWN", "score": 0-100或null, "confidence": "HIGH|MEDIUM|LOW|UNKNOWN", "reason": "简明依据(<=100字)" }
                  },
                  "riskPenalty": 0,
                  "recommendReasons": ["核心结论标签1(<=20字)", "标签2", "标签3"],
                  "entryAngles": [
                    { "jdNeed": "JD核心痛点/要求", "cvProof": "求职者简历中对应的真实支撑点(绝不编造)", "pitchAngle": "首轮沟通或简历切入表达角度" }
                  ],
                  "gapMitigations": ["短板诚实化解话术或简历投前微调建议1", "建议2"],
                  "negotiationAnchor": "结合挂牌薪资、本地市场水位与求职者底线，给出首轮报价区间与必核薪资结构(<=160字)",
                  "signals": {
                    "vacancyDiagnosis": "结合空置天数/基线状态/HR活跃度/异动史的招聘真实性判断",
                    "companyMatrixDiagnosis": "结合同社在招岗位数与薪资分位的核心度判断",
                    "skillGaps": ["需提前准备或补齐的点"],
                    "highlights": ["与求职者高度契合的亮点"]
                  },
                  "companySnapshot": {
                    "legalEntityName": "如联网素材中提及则填，否则空字符串",
                    "businessSummary": "公司主营业务与定位简评",
                    "fundingAndScale": "融资、规模与团队资源简评",
                    "reputationSummary": "风评、稳定性与舆情风险简评"
                  },
                  "pros": ["优势1", "优势2", "优势3"],
                  "cons": ["顾虑/风险1", "顾虑/风险2"],
                  "redFlags": [
                    { "severity": "HIGH|MEDIUM|LOW", "category": "舆情|空置|薪资|作息|外包|稳定性|伪岗|其他", "title": "风险标题", "detail": "具体说明", "sourceUrl": "真实链接或null" }
                  ],
                  "evidences": [
                    { "dimension": "维度key", "title": "来源标题", "snippet": "核心摘录", "url": "真实链接或null", "publishedDate": "YYYY-MM-DD或空" }
                  ],
                  "interviewQuestions": [
                    { "category": "业务真实性|团队与汇报|加班与绩效|技术挑战", "question": "具体可问面试官/HR的话术", "purpose": "这句话想核实的隐患" }
                  ],
                  "tailoredGreeting": "针对该岗位量身定制的80-160字中文开场白"
                }
                """.formatted(webSearchEnabled ? "以及真实联网背调素材" : "（本次未开启联网检索）", intelRule);
    }

    private static String buildUserPrompt(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            LocalContextBundle localCtx,
            CompanyResearchContext research,
            JobIntelService.SanitizedIntelContext intelCtx
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 一、求职者脱敏画像与偏好\n");
        if (profile != null) {
            sb.append("- 目标岗位：").append(joinList(profile.getTargetRoles())).append("\n");
            sb.append("- 目标职级：").append(joinList(profile.getTargetLevels())).append(" | 本人学历：").append(safe(profile.getUserDegree())).append("\n");
            sb.append("- 核心技能：").append(joinList(profile.getCoreSkills())).append("\n");
            sb.append("- 加分技能：").append(joinList(profile.getBonusSkills())).append("\n");
            sb.append("- 期望薪资：").append(profile.getExpectedSalaryMinK() != null ? profile.getExpectedSalaryMinK() + "K" : "不限")
                    .append(" ~ ").append(profile.getExpectedSalaryMaxK() != null ? profile.getExpectedSalaryMaxK() + "K" : "不限")
                    .append("（硬底线：").append(profile.getHardFloorSalaryK() != null ? profile.getHardFloorSalaryK() + "K" : "未设").append("）\n");
            String cityLabel = safe(profile.getHomeCity());
            if (PreferenceProfileService.isNationwideCity(cityLabel)) {
                sb.append("- 目标城市与商圈：全国（全国不限城市，国内任意城市均视为地点符合，勿作异地扣分）")
                        .append(" | 远程偏好：").append(safe(profile.getRemotePreference())).append("\n");
            } else {
                sb.append("- 目标城市与商圈：").append(cityLabel)
                        .append(" | 意向商圈：").append(joinList(profile.getPreferredDistricts()))
                        .append(" | 远程偏好：").append(safe(profile.getRemotePreference())).append("\n");
            }
            if (profile.getExcludeKeywords() != null && !profile.getExcludeKeywords().isEmpty()) {
                sb.append("- 个人排雷词：").append(joinList(profile.getExcludeKeywords())).append("\n");
            }
            if (profile.getDimensionStars() != null && !profile.getDimensionStars().isEmpty()) {
                List<String> topFocus = profile.getDimensionStars().entrySet().stream()
                        .filter(e -> e.getValue() != null && e.getValue() >= 7)
                        .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                        .map(e -> {
                            DimensionMeta meta = ScoringModels.DIMENSION_META_MAP.get(e.getKey());
                            return (meta != null ? meta.getLabel() : e.getKey()) + "(" + e.getValue() + "★)";
                        })
                        .toList();
                if (!topFocus.isEmpty()) {
                    sb.append("- 求职者最看重维度：").append(String.join("、", topFocus)).append("\n");
                }
            }
        }
        sb.append("- 脱敏个人经历/简历：\n")
                .append(localCtx.sanitizedResume().isBlank() ? "（求职者暂未填写详细简历正文，请基于核心技能与目标方向评估，切勿捏造项目细节）" : truncate(localCtx.sanitizedResume(), 3600))
                .append("\n\n");

        sb.append("### 二、目标岗位详情\n");
        sb.append("- 岗位名称：").append(safe(job.getJobName())).append("\n");
        sb.append("- 公司名称：").append(safe(job.getCompanyName())).append("\n");
        sb.append("- 薪资范围：").append(safe(job.getSalary())).append("\n");
        sb.append("- 地点/地址：").append(safe(job.getLocation())).append(" | ").append(safe(job.getCompanyAddress())).append("\n");
        sb.append("- 经验/学历：").append(safe(job.getExperience())).append(" / ").append(safe(job.getDegree())).append("\n");
        sb.append("- 行业/融资/规模：").append(safe(job.getIndustry())).append(" / ")
                .append(safe(job.getFinancingStage())).append(" / ").append(safe(job.getCompanyScale())).append("\n");
        sb.append("- 招聘者：").append(safe(job.getHrName())).append("（").append(safe(job.getHrPosition()))
                .append("） | HR活跃状态：").append(safe(job.getHrActiveStatus())).append("\n");
        sb.append("- 岗位标签：").append(joinList(PreScreenScoringService.parseStringList(job.getJobLabels()))).append("\n");
        sb.append("- 公司简介：").append(truncate(safe(job.getIntroduce()), 900)).append("\n");
        sb.append("- 完整 JD：\n").append(truncate(safe(job.getJobDescription()), 2800)).append("\n\n");

        sb.append("### 三、P2 规则初筛基准与本地市场薪资水位\n");
        if (localCtx.preScreenScore() != null) {
            sb.append("- P2 规则初筛参考：").append(String.format(Locale.ROOT, "%.1f 分（%s 级）",
                    localCtx.preScreenScore(), safe(localCtx.preScreenGrade())));
            if (localCtx.preScreenReasons() != null && !localCtx.preScreenReasons().isEmpty()) {
                List<String> sanitizedReasons = localCtx.preScreenReasons().stream()
                        .map(BossRecommendationService::stripBlacklistHitDetail)
                        .toList();
                sb.append(" | 初筛命中点：").append(String.join("；", sanitizedReasons));
            }
            sb.append("\n");
        } else {
            sb.append("- P2 规则初筛参考：暂无规则初筛快照\n");
        }
        if (localCtx.marketBenchmark() != null) {
            sb.append("- 本地市场挂牌薪资参照：").append(localCtx.marketBenchmark().getSummary()).append("\n");
        } else {
            sb.append("- 本地市场挂牌薪资参照：样本不足（<3 条），请结合岗位城市与求职者期望薪资评估\n");
        }

        sb.append("\n### 四、本地观测空置轨迹、复扫异动与同社在招矩阵\n");
        sb.append("- 生命周期阶段：").append(localCtx.vacancyStage().label())
                .append(" | 响应热度：").append(localCtx.responseHeat().label())
                .append(" | 是否建库基线存量：").append(BossService.isBaselineJob(job) ? "是（首批建库基线，首次发现前挂牌时长未知）" : "否（建库后增量新发现）").append("\n");
        sb.append("- 首次发现：").append(formatTime(job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt()))
                .append(" | 最近扫到：").append(formatTime(job.getLastSeenAt()))
                .append(" | 持续观测天数：").append(localCtx.observedDays() != null ? localCtx.observedDays() + "天" : "首日")
                .append(" | 扫到次数：").append(job.getSeenCount() != null ? job.getSeenCount() : 1).append("\n");
        if (localCtx.recentChanges().isEmpty()) {
            sb.append("- 复扫条件异动：暂无薪资/门槛/JD/HR 异动记录\n");
        } else {
            sb.append("- 复扫条件异动记录：\n");
            for (JobChangeItemDto ch : localCtx.recentChanges()) {
                sb.append("  * [").append(formatTime(ch.getDetectedAt())).append("] ")
                        .append(safe(ch.getChangeLabel())).append("：").append(safe(ch.getSummary())).append("\n");
            }
        }
        sb.append("- 本库内该公司当前有效在招数：").append(localCtx.companyActiveJobCount()).append(" 岗\n");
        if (localCtx.salaryPercentile() != null) {
            sb.append("- 该岗位薪资在同社中的相对分位：约前 ").append(Math.round((1.0 - localCtx.salaryPercentile()) * 100)).append("%（分位值 ")
                    .append(String.format(Locale.ROOT, "%.0f%%", localCtx.salaryPercentile() * 100)).append("）\n");
        }
        if (!localCtx.companyPeerSamples().isEmpty()) {
            sb.append("- 同社其他在招样本：").append(String.join("；", localCtx.companyPeerSamples())).append("\n");
        }

        sb.append("\n### 五、联网背调素材\n");
        if (research.webSearchEnabled() && research.evidences() != null && !research.evidences().isEmpty()) {
            sb.append("以下为通过 ").append(WebSearchService.providerDisplayName(research.searchProvider()))
                    .append(" 实时检索到的公开网页素材，请严格基于以下事实研判，并仅引用下方真实 URL：\n");
            if (WebSearchService.PROVIDER_LLM_NATIVE.equals(research.searchProvider()) && research.snapshot() != null) {
                sb.append("检索摘要（请结合下列原始来源核对）：\n");
                sb.append("- 工商主体：").append(safe(research.snapshot().getLegalEntityName())).append("\n");
                sb.append("- 主营定位：").append(safe(research.snapshot().getBusinessSummary())).append("\n");
                sb.append("- 资金与行业：").append(safe(research.snapshot().getFundingAndScale())).append("\n");
                sb.append("- 舆情与社区口碑：").append(safe(research.snapshot().getReputationSummary())).append("\n");
            }
            int idx = 1;
            for (EvidenceItemDto ev : research.evidences()) {
                sb.append("[").append(idx++).append("] 标题：").append(safe(ev.getTitle())).append("\n");
                sb.append("    主题：").append(safe(ev.getQueryTopic()))
                        .append(" | 日期：").append(safe(ev.getPublishedDate()))
                        .append(" | 来源：").append(safe(ev.getSourceName())).append("\n");
                sb.append("    URL：").append(safe(ev.getUrl())).append("\n");
                sb.append("    摘要：").append(truncate(safe(ev.getSnippet()), 320)).append("\n");
            }
        } else if (research.webSearchEnabled() && research.snapshot() != null) {
            sb.append("已通过 ").append(WebSearchService.providerDisplayName(research.searchProvider()))
                    .append(" 执行公司联网背调摘要（无额外逐条 URL 时，evidences[].url 请填 null）：\n");
            sb.append("- 主营定位：").append(safe(research.snapshot().getBusinessSummary())).append("\n");
            sb.append("- 资金与行业：").append(safe(research.snapshot().getFundingAndScale())).append("\n");
            sb.append("- 舆情与社区口碑：").append(safe(research.snapshot().getReputationSummary())).append("\n");
        } else {
            sb.append("【重要护栏】本次未开启外部联网搜索引擎（0-Key 本地优先深度评估模式）。\n");
            sb.append("1. 请基于上述真实简历、完整 JD、本地市场薪资水位、空置异动历史、同社矩阵");
            if (research.snapshot() != null && research.snapshot().getPlatformCard() != null) {
                sb.append("以及下方已采集的【平台公开企业名片与面试口碑】做深入分析；\n");
                sb.append("2. 严禁编造公司财报、融资金额或未在下方列出的外部链接；如引用下方平台名片/职Q的真实 URL，仅限下方列出的精确链接；\n");
            } else {
                sb.append("做深入分析；\n");
                sb.append("2. 严禁编造公司财报、融资金额、裁员传闻或任何外部链接（evidences[].url 与 redFlags[].sourceUrl 必须为 null）；\n");
            }
            if (!intelCtx.supportedExternalDims().isEmpty()) {
                sb.append("3. 仅以下客观维度可引用第七节的对应一手证据：")
                        .append(String.join("、", new TreeSet<>(intelCtx.supportedExternalDims())))
                        .append("。project_funding 与 industry_outlook 如无对应证据，必须标为 status=\"UNKNOWN\"、score=null。\n");
            } else {
                sb.append("3. project_funding（团队资源与项目资金）和 industry_outlook（行业未来前景）必须标为 status=\"UNKNOWN\"、score=null。\n");
            }
        }
        if (research.snapshot() != null && research.snapshot().getPlatformCard() != null) {
            appendPlatformCardPromptSection(sb, research.snapshot().getPlatformCard(), research.evidences());
        }
        if (isNonBlank(research.userNotes())) {
            sb.append("\n### 六、用户人工核实背调备注（高可信度一手信息，已脱敏）\n");
            sb.append("以下为用户在社区/内推/沟通中亲自核实并经本地脱敏的一手补充信息，请高度重视并融入对应维度评分、优缺点、风险提示与反问建议：\n");
            sb.append(truncate(ResumeSanitizer.sanitizeForExternalAi(research.userNotes().trim()), 1500)).append("\n");
        }
        if (intelCtx != null && intelCtx.logCount() > 0 && isNonBlank(intelCtx.promptBlock())) {
            sb.append("\n### 七、求职者一线沟通与面试一手情报（最高可信度证据 · 增量重评）\n");
            sb.append("以下为求职者与 HR/面试官直接沟通并经本地脱敏的一手情报（共 ").append(intelCtx.logCount()).append(" 条记录）。");
            sb.append("请优先依据这些真实事实更新对应维度评分与风险提示，若原反问清单中的问题已被答复，请勿重复提问，改为生成下一轮面试的新问题：\n");
            sb.append(intelCtx.promptBlock()).append("\n");
        }
        return sb.toString();
    }

    private static void appendPlatformCardPromptSection(
            StringBuilder sb,
            PlatformCompanyCardDto card,
            List<EvidenceItemDto> evidences
    ) {
        if (card == null) return;
        sb.append("\n#### 平台公开企业名片与面试口碑（").append(safe(card.getSourceLabel())).append("）\n");
        if (isNonBlank(card.getReliableScore())) {
            sb.append("- 平台靠谱分：").append(card.getReliableScore());
            if (isNonBlank(card.getCreditSummary())) sb.append("（").append(card.getCreditSummary()).append("）");
            sb.append("\n");
        }
        if (card.getCreditTags() != null && !card.getCreditTags().isEmpty()) {
            sb.append("- 企业信用认证标签：").append(String.join("、", card.getCreditTags())).append("\n");
        }
        if (isNonBlank(card.getWorkScheduleSummary()) || isNonBlank(card.getLocateTime()) || card.getInterviewInviteCount() != null) {
            List<String> ops = new ArrayList<>();
            if (isNonBlank(card.getWorkScheduleSummary())) ops.add("作息：" + card.getWorkScheduleSummary());
            if (isNonBlank(card.getLocateTime())) ops.add(card.getLocateTime());
            if (card.getInterviewInviteCount() != null && card.getInterviewInviteCount() > 0) {
                ops.add("累计发面邀 " + card.getInterviewInviteCount() + " 次");
            }
            sb.append("- 招聘与作息信号：").append(String.join(" | ", ops)).append("\n");
        }
        if (isNonBlank(card.getBusinessStatus()) || isNonBlank(card.getEstablishedDate()) || isNonBlank(card.getRegisteredCapital())) {
            List<String> biz = new ArrayList<>();
            if (isNonBlank(card.getBusinessStatus())) biz.add("经营状态：" + card.getBusinessStatus());
            if (isNonBlank(card.getBusinessType())) biz.add(card.getBusinessType());
            if (isNonBlank(card.getEstablishedDate())) biz.add("成立：" + card.getEstablishedDate());
            if (isNonBlank(card.getRegisteredCapital())) biz.add("注册资本：" + card.getRegisteredCapital());
            sb.append("- 工商核验摘要：").append(String.join(" | ", biz)).append("\n");
        }
        if (card.getOverallRating() != null || card.getReviewCount() != null || card.getInterviewCount() != null) {
            List<String> stats = new ArrayList<>();
            if (card.getOverallRating() != null) {
                stats.add(String.format(Locale.ROOT, "职Q综合评分 %.1f/5.0", card.getOverallRating()));
            }
            if (card.getReviewCount() != null && card.getReviewCount() > 0) {
                stats.add("员工点评 " + card.getReviewCount() + " 条");
            }
            if (card.getInterviewCount() != null && card.getInterviewCount() > 0) {
                String diff = card.getInterviewDifficulty() != null
                        ? String.format(Locale.ROOT, "（平均难度 %.1f/5.0）", card.getInterviewDifficulty())
                        : "";
                stats.add("面试经验 " + card.getInterviewCount() + " 条" + diff);
            }
            if (card.getQuestionCount() != null && card.getQuestionCount() > 0) {
                stats.add("问答 " + card.getQuestionCount() + " 条");
            }
            sb.append("- 口碑与面经概览：").append(String.join(" | ", stats)).append("\n");
        }
        if (card.getDimensionRatings() != null && !card.getDimensionRatings().isEmpty()) {
            List<String> dims = new ArrayList<>();
            card.getDimensionRatings().forEach((k, v) -> dims.add(k + " " + v + "%"));
            sb.append("- 六维员工满意度：").append(String.join("、", dims)).append("\n");
        }
        if (card.getReviewSamples() != null && !card.getReviewSamples().isEmpty()) {
            sb.append("- 员工匿名点评精选（已脱敏）：\n");
            for (String sample : card.getReviewSamples()) {
                sb.append("  * ").append(truncate(sample, 150)).append("\n");
            }
        }
        if (card.getInterviewSamples() != null && !card.getInterviewSamples().isEmpty()) {
            sb.append("- 真实面试经验精选（已脱敏）：\n");
            for (String sample : card.getInterviewSamples()) {
                sb.append("  * ").append(truncate(sample, 150)).append("\n");
            }
        }
        if (card.getSalarySamples() != null && !card.getSalarySamples().isEmpty()) {
            sb.append("- 员工分享薪资参考：").append(String.join("；", card.getSalarySamples())).append("\n");
        }
        List<String> urls = new ArrayList<>();
        if (isNonBlank(card.getCompanyProfileUrl())) urls.add(card.getCompanyProfileUrl());
        if (isNonBlank(card.getCommunityUrl())) urls.add(card.getCommunityUrl());
        if (!urls.isEmpty()) {
            sb.append("- 对应官方核验链接（可用于 evidences[].url 或 redFlags[].sourceUrl 精确引用）：")
                    .append(String.join(" | ", urls)).append("\n");
        }
        sb.append("- 使用要求：请结合上述真实公司名片、作息、口碑与面试经验完善 company_stability、welfare_fit、companySnapshot.reputationSummary、redFlags 与 interviewQuestions；匿名样本仅代表部分员工体验，勿夸大为绝对结论。\n");
    }

    private static void appendPlatformCardInterviewPrepSection(StringBuilder sb, PlatformCompanyCardDto card) {
        if (card == null) return;
        List<String> header = new ArrayList<>();
        if (card.getOverallRating() != null) {
            header.add(String.format(Locale.ROOT, "职Q综合 %.1f/5.0", card.getOverallRating()));
        }
        if (card.getInterviewCount() != null && card.getInterviewCount() > 0) {
            String diff = card.getInterviewDifficulty() != null
                    ? String.format(Locale.ROOT, "/难度 %.1f", card.getInterviewDifficulty())
                    : "";
            header.add("面经 " + card.getInterviewCount() + " 条" + diff);
        }
        if (isNonBlank(card.getWorkScheduleSummary())) {
            header.add("作息 " + card.getWorkScheduleSummary());
        }
        if (!header.isEmpty()) {
            sb.append("- 平台企业名片参考（").append(safe(card.getSourceLabel())).append("）：")
                    .append(String.join(" | ", header)).append("\n");
        }
        if (card.getInterviewSamples() != null && !card.getInterviewSamples().isEmpty()) {
            sb.append("- 往期真实面试经验参考（请据此贴近该司真实考察风格设计预测题与反问）：\n");
            for (String sample : card.getInterviewSamples()) {
                sb.append("  * ").append(truncate(sample, 140)).append("\n");
            }
        }
        if (card.getReviewSamples() != null && !card.getReviewSamples().isEmpty()) {
            sb.append("- 员工匿名点评参考（用于提炼反问核实点，勿当绝对定论）：\n");
            for (String sample : card.getReviewSamples().subList(0, Math.min(2, card.getReviewSamples().size()))) {
                sb.append("  * ").append(truncate(sample, 130)).append("\n");
            }
        }
    }

    private static CompanySnapshotDto mergeCompanySnapshot(JSONObject snapObj, CompanyResearchContext research) {
        CompanySnapshotDto base = research.snapshot();
        CompanySnapshotDto.CompanySnapshotDtoBuilder b = CompanySnapshotDto.builder()
                .companyName(research.companyName())
                .industry(base != null ? base.getIndustry() : "")
                .cityHint(base != null ? base.getCityHint() : "")
                .webSearchEnabled(research.webSearchEnabled())
                .searchProvider(research.searchProvider())
                .cacheVersion(research.cacheVersion())
                .fromCache(research.fromCache())
                .updatedAt(research.updatedAt())
                .expiresAt(research.expiresAt())
                .sourceResearchKey(research.effectiveCacheKey())
                .platformCard(base != null ? base.getPlatformCard() : null)
                .userNotes(base != null ? base.getUserNotes() : (isNonBlank(research.userNotes()) ? research.userNotes() : null))
                .userNotesUpdatedAt(base != null ? base.getUserNotesUpdatedAt() : null);

        String legal = snapObj != null ? cleanStr(snapObj.optString("legalEntityName", ""), 80) : "";
        String biz = snapObj != null ? cleanStr(snapObj.optString("businessSummary", ""), 260) : "";
        String fund = snapObj != null ? cleanStr(snapObj.optString("fundingAndScale", ""), 260) : "";
        String rep = snapObj != null ? cleanStr(snapObj.optString("reputationSummary", ""), 260) : "";

        b.legalEntityName(!legal.isBlank() ? legal : (base != null ? base.getLegalEntityName() : ""));
        b.businessSummary(!biz.isBlank() ? biz : (base != null ? base.getBusinessSummary() : ""));
        b.fundingAndScale(!fund.isBlank() ? fund : (base != null ? base.getFundingAndScale() : ""));
        b.reputationSummary(!rep.isBlank() ? rep : (base != null ? base.getReputationSummary() : ""));
        return b.build();
    }

    private static List<InterviewQuestionDto> parseInterviewQuestionsJson(JSONArray arr) {
        if (arr == null) return Collections.emptyList();
        List<InterviewQuestionDto> list = new ArrayList<>();
        for (int i = 0; i < arr.length() && list.size() < 8; i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) {
                String text = cleanStr(arr.optString(i, ""), 180);
                if (!text.isBlank()) {
                    list.add(InterviewQuestionDto.builder().category("核实建议").question(text).purpose("").build());
                }
                continue;
            }
            String q = cleanStr(obj.optString("question", ""), 200);
            if (q.isBlank()) continue;
            list.add(InterviewQuestionDto.builder()
                    .category(cleanStr(obj.optString("category", "核实建议"), 24))
                    .question(q)
                    .purpose(cleanStr(obj.optString("purpose", ""), 160))
                    .build());
        }
        return list;
    }

    private static List<String> buildFallbackRecommendReasons(Map<String, DimensionScore> dims, ScoreAggregationResult agg) {
        List<String> reasons = new ArrayList<>();
        dims.values().stream()
                .filter(d -> ScoringModels.STATUS_SCORED.equals(d.getStatus()) && d.getScore() != null)
                .sorted((a, b) -> Double.compare(b.getScore(), a.getScore()))
                .limit(3)
                .forEach(d -> reasons.add(d.getLabel() + " " + Math.round(d.getScore()) + "分"));
        if (reasons.isEmpty() && agg != null && agg.getQuadrantLabel() != null) {
            reasons.add(agg.getQuadrantLabel());
        }
        return reasons;
    }

    private static String buildFallbackGreeting(BossJobDataEntity job, PreferenceProfileDto profile) {
        String skills = profile != null && profile.getCoreSkills() != null && !profile.getCoreSkills().isEmpty()
                ? String.join("、", profile.getCoreSkills().stream().limit(3).toList())
                : "相关核心技术与项目落地";
        return String.format(
                "您好，看到贵司在招「%s」岗位非常契合我的背景。我在 %s 方向有扎实的一线实战经验，与岗位需求匹配度较高，希望能有机会和您进一步沟通详情！",
                safe(job.getJobName()),
                skills
        );
    }

    public static AiSignalsDto parseSignals(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, AiSignalsDto.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static ProsConsPayload parseProsCons(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return MAPPER.readValue(json, ProsConsPayload.class);
        } catch (Exception e) {
            return null;
        }
    }

    private static List<InterviewQuestionDto> parseInterviewQuestions(String json) {
        if (json == null || json.isBlank()) return Collections.emptyList();
        try {
            return MAPPER.readValue(json, new TypeReference<List<InterviewQuestionDto>>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    public static InterviewPrepPackDto parseInterviewPrep(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            InterviewPrepPackDto pack = MAPPER.readValue(json, InterviewPrepPackDto.class);
            return pack != null && isNonBlank(pack.getOpeningPitch()) && pack.getPredictedQuestions() != null
                    && pack.getPredictedQuestions().stream().anyMatch(q -> q != null
                            && isNonBlank(q.getQuestion()) && isNonBlank(q.getAnswerStrategy())) ? pack : null;
        } catch (Exception e) {
            return null;
        }
    }

    public static ResumeTailorPackDto parseResumeTailor(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            ResumeTailorPackDto pack = MAPPER.readValue(json, ResumeTailorPackDto.class);
            if (pack == null || !isNonBlank(pack.getTailoredSummary())) return null;
            boolean hasRewrite = pack.getRewriteSuggestions() != null
                    && pack.getRewriteSuggestions().stream().anyMatch(r -> r != null && isNonBlank(r.getSuggestedRewrite()));
            boolean hasKeyword = pack.getKeywordAlignments() != null
                    && pack.getKeywordAlignments().stream().anyMatch(k -> k != null && isNonBlank(k.getKeyword()));
            return (hasRewrite || hasKeyword) ? pack : null;
        } catch (Exception e) {
            return null;
        }
    }

    // ==================== Stage 2：按需面试攻略与 STAR 腹稿生成引擎 ====================

    /**
     * Stage 2 可视化/可自定义策略提示词（不含受保护 JSON Schema）。
     */
    public static String defaultStage2StrategyPrompt() {
        return """
                你是一位顶尖的技术/业务面试辅导教练，专门帮求职者把真实经历转化为高命中率的面试腹稿与谈薪脚本。
                请基于求职者脱敏简历、目标岗位完整 JD 与 Stage 1 研判结论，生成一份深度、实战、可直接照着演练的「Stage 2 面试攻略与 STAR 腹稿作战包」。

                辅导风格与严格守则：
                1. 零编造铁律：所有 STAR 腹稿（starScripts）的 S/T/A 必须严格基于求职者简历与核心技能的真实背景提炼，严禁杜撰不存在的公司、头衔或假指标！若简历中缺少精确量化结果，请在 resultGuide 字段中明确写「（面试前请填入你的真实数据：例如……）」引导求职者补齐。
                2. 高度定制：predictedQuestions 必须紧扣该岗位的真实技术栈、业务场景、公司规模和 Stage 1 暴露的薄弱点，禁止给泛泛的“自我介绍一下/你的优缺点是什么”这类水题。
                3. weaknessDefenses 必须直面求职者相对该 JD 的真实短板、转型疑问或资历落差，给出诚实且有说服力的转化话术。
                4. reverseQuestions 结合 Stage 1 红旗隐患、空置/异动特征与同社矩阵，给出高情商但一针见血的反问话术。""";
    }

    private static String buildInterviewPrepSystemPrompt(String customStage2Prompt) {
        String activeStrategy = (customStage2Prompt != null && !customStage2Prompt.isBlank())
                ? customStage2Prompt.trim()
                : defaultStage2StrategyPrompt();
        return activeStrategy + "\n\n" + """
                ==================== 以下为系统受保护输出契约（必须严格遵守） ====================
                请严格只返回一个合法 JSON 对象（不要输出 Markdown 代码块标记或多余解释）：
                {
                  "openingPitch": "针对该岗位定制的 30~60 秒开场自我介绍切入思路与核心口播稿(150~260字)",
                  "predictedQuestions": [
                    { "category": "核心技术|业务场景|架构与成本|动机与稳定性", "question": "高概率面试官问题", "whyAsked": "面试官背后真正想验证的点(<=80字)", "answerStrategy": "高分破题思路与答题结构(<=180字)" }
                  ],
                  "starScripts": [
                    { "title": "STAR 腹稿标题（标明对应 JD 核心诉求）", "targetCompetency": "证明的核心能力", "situation": "S 背景", "task": "T 任务与挑战", "action": "A 关键行动与技术/方案决策", "resultGuide": "R 结果呈现（无精确数据时给出真实填空提示）", "avoidPitfall": "讲述此经历时容易踩的坑(<=80字)" }
                  ],
                  "weaknessDefenses": [
                    { "weakness": "相对该JD的真实短板/疑问", "likelyFollowUp": "面试官可能的尖锐追问", "defenseScript": "诚实且有说服力的化解话术(<=180字)" }
                  ],
                  "reverseQuestions": [
                    { "category": "业务真实性|团队与汇报|加班与绩效|技术挑战", "question": "反问面试官/HR的话术", "purpose": "这句话想核实的隐藏风险" }
                  ],
                  "salaryNegotiationScript": "结合该岗挂牌区间、本地市场水位与求职者底线的谈薪话术脚本与让步底线(120~240字)"
                }
                """;
    }

    private static String buildInterviewPrepUserPrompt(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            LocalContextBundle localCtx,
            JobEvaluationEntity eval,
            AiSignalsDto signals,
            CompanySnapshotDto snapshot,
            List<RedFlagDto> redFlags,
            List<InterviewQuestionDto> stage1Questions,
            String companyUserNotes
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 一、求职者真实背景（脱敏）\n");
        if (profile != null) {
            sb.append("- 目标岗位：").append(joinList(profile.getTargetRoles())).append("\n");
            sb.append("- 核心技能：").append(joinList(profile.getCoreSkills())).append("\n");
            sb.append("- 加分技能：").append(joinList(profile.getBonusSkills())).append("\n");
            sb.append("- 期望薪资：").append(profile.getExpectedSalaryMinK() != null ? profile.getExpectedSalaryMinK() + "K" : "不限")
                    .append("~").append(profile.getExpectedSalaryMaxK() != null ? profile.getExpectedSalaryMaxK() + "K" : "不限")
                    .append("（硬底线：").append(profile.getHardFloorSalaryK() != null ? profile.getHardFloorSalaryK() + "K" : "未设").append("）\n");
        }
        sb.append("- 脱敏简历全文：\n")
                .append(localCtx.sanitizedResume().isBlank() ? "（暂未填写简历正文，请仅围绕上述核心技能设计框架并明确标注待填经历）" : truncate(localCtx.sanitizedResume(), 2600))
                .append("\n\n");

        sb.append("### 二、目标岗位信息与完整 JD\n");
        sb.append("- 岗位：").append(safe(job.getJobName())).append(" | 公司：").append(safe(job.getCompanyName())).append("\n");
        sb.append("- 薪资：").append(safe(job.getSalary())).append(" | 规模/融资：").append(safe(job.getCompanyScale())).append(" / ").append(safe(job.getFinancingStage())).append("\n");
        sb.append("- 行业/地点：").append(safe(job.getIndustry())).append(" / ").append(safe(job.getLocation())).append("\n");
        sb.append("- 完整 JD：\n").append(truncate(safe(job.getJobDescription()), 2600)).append("\n\n");

        sb.append("### 三、Stage 1 深度研判摘要\n");
        sb.append("- AI 评分：").append(eval.getTotalScore()).append("（").append(safe(eval.getGrade())).append(" 级）\n");
        if (signals != null) {
            if (isNonBlank(signals.getJobArchetype())) sb.append("- 岗位原型：").append(signals.getJobArchetype()).append("\n");
            if (isNonBlank(signals.getExecutiveVerdict())) sb.append("- 顾问总评：").append(signals.getExecutiveVerdict()).append("\n");
            if (signals.getMarketBenchmark() != null && isNonBlank(signals.getMarketBenchmark().getSummary())) {
                sb.append("- 本地薪资水位：").append(signals.getMarketBenchmark().getSummary()).append("\n");
            }
            if (signals.getEntryAngles() != null && !signals.getEntryAngles().isEmpty()) {
                sb.append("- 核心切入点：\n");
                for (EntryAngleDto a : signals.getEntryAngles()) {
                    sb.append("  * ").append(safe(a.getJdNeed())).append(" ← ").append(safe(a.getCvProof())).append("\n");
                }
            }
            if (signals.getSkillGaps() != null && !signals.getSkillGaps().isEmpty()) {
                sb.append("- 已识别短板：").append(String.join("、", signals.getSkillGaps())).append("\n");
            }
            if (isNonBlank(signals.getNegotiationAnchor())) {
                sb.append("- 谈薪锚点：").append(signals.getNegotiationAnchor()).append("\n");
            }
        }
        if (snapshot != null && isNonBlank(snapshot.getReputationSummary())) {
            sb.append("- 公司风评摘要：").append(snapshot.getReputationSummary()).append("\n");
        }
        if (snapshot != null && snapshot.getPlatformCard() != null) {
            appendPlatformCardInterviewPrepSection(sb, snapshot.getPlatformCard());
        }
        if (isNonBlank(companyUserNotes)) {
            sb.append("- 用户人工背调备注（一手核实信息，已脱敏）：")
                    .append(truncate(ResumeSanitizer.sanitizeForExternalAi(companyUserNotes.trim()), 1200)).append("\n");
        }
        if (redFlags != null && !redFlags.isEmpty()) {
            sb.append("- 已识别风险红旗：\n");
            for (RedFlagDto rf : redFlags) {
                sb.append("  * [").append(safe(rf.getSeverity())).append("] ").append(safe(rf.getTitle())).append("：").append(safe(rf.getDetail())).append("\n");
            }
        }
        if (stage1Questions != null && !stage1Questions.isEmpty()) {
            sb.append("- Stage 1 初拟反问（请在其基础上进一步打磨深化）：\n");
            for (InterviewQuestionDto q : stage1Questions) {
                sb.append("  * ").append(safe(q.getQuestion())).append("\n");
            }
        }
        return sb.toString();
    }

    private static InterviewPrepPackDto parseInterviewPrepResponse(
            JSONObject root,
            BossJobDataEntity job,
            String modelUsed,
            LocalDateTime now,
            List<InterviewQuestionDto> fallbackReverseQuestions
    ) {
        String openingPitch = ResumeSanitizer.sanitize(cleanStr(root.optString("openingPitch", ""), 600));
        List<PredictedQuestionDto> predicted = new ArrayList<>();
        JSONArray pqArr = root.optJSONArray("predictedQuestions");
        if (pqArr != null) {
            for (int i = 0; i < pqArr.length() && predicted.size() < 8; i++) {
                JSONObject o = pqArr.optJSONObject(i);
                if (o == null) continue;
                String q = cleanStr(o.optString("question", ""), 240);
                if (q.isBlank()) continue;
                predicted.add(PredictedQuestionDto.builder()
                        .category(cleanStr(o.optString("category", "高频必考"), 24))
                        .question(q)
                        .whyAsked(cleanStr(o.optString("whyAsked", ""), 180))
                        .answerStrategy(cleanStr(o.optString("answerStrategy", ""), 360))
                        .build());
            }
        }

        List<StarScriptDto> stars = new ArrayList<>();
        JSONArray stArr = root.optJSONArray("starScripts");
        if (stArr != null) {
            for (int i = 0; i < stArr.length() && stars.size() < 5; i++) {
                JSONObject o = stArr.optJSONObject(i);
                if (o == null) continue;
                String title = cleanStr(o.optString("title", ""), 140);
                String sit = cleanStr(o.optString("situation", ""), 260);
                if (title.isBlank() && sit.isBlank()) continue;
                stars.add(StarScriptDto.builder()
                        .title(title.isBlank() ? ("STAR 项目腹稿 #" + (stars.size() + 1)) : title)
                        .targetCompetency(cleanStr(o.optString("targetCompetency", ""), 90))
                        .situation(sit)
                        .task(cleanStr(o.optString("task", ""), 260))
                        .action(cleanStr(o.optString("action", ""), 360))
                        .resultGuide(cleanStr(o.optString("resultGuide", ""), 260))
                        .avoidPitfall(cleanStr(o.optString("avoidPitfall", ""), 180))
                        .build());
            }
        }

        List<WeaknessDefenseDto> defenses = new ArrayList<>();
        JSONArray wdArr = root.optJSONArray("weaknessDefenses");
        if (wdArr != null) {
            for (int i = 0; i < wdArr.length() && defenses.size() < 5; i++) {
                JSONObject o = wdArr.optJSONObject(i);
                if (o == null) continue;
                String w = cleanStr(o.optString("weakness", ""), 140);
                String d = cleanStr(o.optString("defenseScript", ""), 320);
                if (w.isBlank() && d.isBlank()) continue;
                defenses.add(WeaknessDefenseDto.builder()
                        .weakness(w)
                        .likelyFollowUp(cleanStr(o.optString("likelyFollowUp", ""), 200))
                        .defenseScript(d)
                        .build());
            }
        }

        List<InterviewQuestionDto> reverse = parseInterviewQuestionsJson(root.optJSONArray("reverseQuestions"));
        if (reverse.isEmpty() && fallbackReverseQuestions != null) {
            reverse = new ArrayList<>(fallbackReverseQuestions);
        }

        String salaryScript = cleanStr(root.optString("salaryNegotiationScript", ""), 480);

        return InterviewPrepPackDto.builder()
                .generatedAt(now)
                .modelUsed(modelUsed)
                .promptVersion(INTERVIEW_PREP_PROMPT_VERSION)
                .openingPitch(openingPitch)
                .predictedQuestions(predicted)
                .starScripts(stars)
                .weaknessDefenses(defenses)
                .reverseQuestions(reverse)
                .salaryNegotiationScript(salaryScript)
                .build();
    }

    static String buildInterviewPrepMarkdown(
            BossJobDataEntity job,
            JobEvaluationEntity eval,
            AiSignalsDto signals,
            InterviewPrepPackDto pack
    ) {
        StringBuilder md = new StringBuilder();
        md.append("# 面试作战包：").append(safe(job.getCompanyName())).append(" · ").append(safe(job.getJobName())).append("\n\n");
        md.append("- 挂牌薪资：").append(safe(job.getSalary())).append(" | 地点：").append(safe(job.getLocation())).append("\n");
        if (eval != null && eval.getTotalScore() != null) {
            md.append("- AI 参谋评估：").append(String.format(Locale.ROOT, "%.1f 分（%s 级）", eval.getTotalScore(), safe(eval.getGrade())));
            if (signals != null && isNonBlank(signals.getActionVerdictLabel())) {
                md.append(" · ").append(signals.getActionVerdictLabel());
            }
            md.append("\n");
        }
        if (signals != null && isNonBlank(signals.getExecutiveVerdict())) {
            md.append("\n> **参谋总评**：").append(signals.getExecutiveVerdict()).append("\n");
        }
        if (isNonBlank(pack.getOpeningPitch())) {
            md.append("\n## 1. 定制开场自我介绍（30~60秒）\n\n").append(pack.getOpeningPitch()).append("\n");
        }
        if (!pack.getPredictedQuestions().isEmpty()) {
            md.append("\n## 2. 高频必考题预测与破题思路\n\n");
            int idx = 1;
            for (PredictedQuestionDto q : pack.getPredictedQuestions()) {
                md.append(idx++).append(". **[").append(safe(q.getCategory())).append("] ").append(q.getQuestion()).append("**\n");
                if (isNonBlank(q.getWhyAsked())) md.append("   - 考察意图：").append(q.getWhyAsked()).append("\n");
                if (isNonBlank(q.getAnswerStrategy())) md.append("   - 高分答法：").append(q.getAnswerStrategy()).append("\n");
            }
        }
        if (!pack.getStarScripts().isEmpty()) {
            md.append("\n## 3. 个人专属 STAR 回答腹稿\n\n");
            for (StarScriptDto s : pack.getStarScripts()) {
                md.append("### ").append(s.getTitle()).append("\n");
                if (isNonBlank(s.getTargetCompetency())) md.append("- 证明能力：").append(s.getTargetCompetency()).append("\n");
                md.append("- **S 背景**：").append(s.getSituation()).append("\n");
                md.append("- **T 任务**：").append(s.getTask()).append("\n");
                md.append("- **A 行动**：").append(s.getAction()).append("\n");
                md.append("- **R 结果**：").append(s.getResultGuide()).append("\n");
                if (isNonBlank(s.getAvoidPitfall())) md.append("- ⚠ 避坑提醒：").append(s.getAvoidPitfall()).append("\n");
                md.append("\n");
            }
        }
        if (!pack.getWeaknessDefenses().isEmpty()) {
            md.append("## 4. 短板与薄弱点追问攻防\n\n");
            for (WeaknessDefenseDto w : pack.getWeaknessDefenses()) {
                md.append("- **短板**：").append(w.getWeakness()).append("\n");
                if (isNonBlank(w.getLikelyFollowUp())) md.append("  - 可能追问：").append(w.getLikelyFollowUp()).append("\n");
                md.append("  - 化解话术：").append(w.getDefenseScript()).append("\n");
            }
            md.append("\n");
        }
        if (!pack.getReverseQuestions().isEmpty()) {
            md.append("## 5. 反向考察面试官清单\n\n");
            int idx = 1;
            for (InterviewQuestionDto rq : pack.getReverseQuestions()) {
                md.append(idx++).append(". [").append(safe(rq.getCategory())).append("] ").append(rq.getQuestion());
                if (isNonBlank(rq.getPurpose())) md.append("（核实：").append(rq.getPurpose()).append("）");
                md.append("\n");
            }
            md.append("\n");
        }
        if (isNonBlank(pack.getSalaryNegotiationScript())) {
            md.append("## 6. 谈薪与底线策略\n\n").append(pack.getSalaryNegotiationScript()).append("\n");
        }
        return md.toString().trim();
    }

    // ==================== Stage 3：一岗一策「简历微调与导出」引擎 ====================

    private static String buildResumeTailorSystemPrompt() {
        return """
                你是一位顶尖的技术/业务简历策略顾问，专门帮助求职者针对单个高意向目标岗位做「一岗一策」的投前简历微调，提升 HR 与用人经理 15 秒初筛命中率。
                请基于求职者的脱敏真实简历、目标岗位完整 JD 以及 Stage 1 研判结论，产出结构化、可直接落地的微调方案。

                严格铁律（必须 100% 遵守）：
                1. 零编造底线：严禁替求职者虚构任何未在简历/技能中出现过的公司、职位、学历、项目经历、技术栈或具体数据指标！
                2. 缺失指标占位：需要用量化结果强化说服力、但原简历未给出精确数字时，必须在改写稿中显式使用 `[待补充真实数据，如：日均请求量/响应耗时降幅]` 占位符，绝不可编造百分比或金额。
                3. 只做真实聚焦：通过「术语对齐 JD」「核心相关经历前置排序」「重构价值表达（动作+技术选型+业务产出）」「弱化无关噪音」来放大真实竞争力。
                4. 关键词诚实分级：keywordAlignments 中每项 status 只能是 MATCHED（原简历已明确覆盖）、EMPHASIZE（有真实基础但埋得太深，建议前置或改用 JD 同义词）、GAP（真实缺口，严禁硬塞进简历，给出诚实迁移/补齐建议）。
                5. 成品正文纯净铁律：rewriteSuggestions[].suggestedRewrite 必须直接输出「可原样粘贴进简历正文的成品陈述句」，严禁以“建议…”“可以改为…”“建议保留…”“建议按JD顺序重排…”等指导/批注口吻开头，严禁在末尾附加“对齐JD…”“按真实掌握程度如实写，勿夸大”等元提醒，也不要用外层双引号包裹改写句；一切修改理由、排序建议或注意事项只能写入 rationale 字段。

                ==================== 以下为系统受保护输出契约（必须严格遵守） ====================
                请严格只返回一个合法 JSON 对象（不要输出 Markdown 代码块标记或多余解释）：
                {
                  "targetPositioning": "针对该岗的一句话简历顶部定位标签/主标题(<=80字)",
                  "tailoredSummary": "可直接粘贴替换简历顶部「个人优势/个人总结」的定制版段落(140~280字，严格零编造)",
                  "priorityOrder": [
                    "建议在简历中前置展示的第1条真实项目/能力主线及排序理由(<=120字)",
                    "建议前置展示的第2条主线..."
                  ],
                  "rewriteSuggestions": [
                    {
                      "section": "个人优势|核心技能|项目经历|工作履历",
                      "projectName": "若改写的是下方已解析项目块中的真实项目，请原样填写该项目名称以便精准锚定；非项目类改写填空字符串 \"\"",
                      "originalFocus": "简历当前原表述要点或偏泛的写法(<=140字)",
                      "suggestedRewrite": "可直接粘贴进简历正文的成品改写表述（禁止出现“建议…”“对齐JD…”等指导口吻，缺指标处保留 [待补充真实数据，如：...] 占位，<=260字）",
                      "rationale": "这样改对应 JD 的哪条诉求、为何更能打动筛选官(<=120字)"
                    }
                  ],
                  "keywordAlignments": [
                    {
                      "keyword": "JD 核心关键词或能力项(<=36字)",
                      "status": "MATCHED|EMPHASIZE|GAP",
                      "actionHint": "具体微调落地动作或真实缺口应对建议(<=100字)"
                    }
                  ],
                  "trimSuggestions": [
                    "建议精简或弱化的一条与该岗弱相关的经历/技能及原因(<=120字)"
                  ]
                }
                """;
    }

    private static String buildResumeTailorUserPrompt(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            String sanitizedResume,
            List<ParsedResumeProjectDto> structuredProjects,
            JobEvaluationEntity eval,
            AiSignalsDto signals,
            List<RedFlagDto> redFlags
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 一、求职者脱敏真实简历与核心画像（唯一事实来源，严禁超范围虚构）\n");
        if (profile != null) {
            if (isNonBlank(profile.getUserDegree())) {
                sb.append("- 最高学历：").append(ResumeSanitizer.sanitizeField(profile.getUserDegree())).append("\n");
            }
            sb.append("- 目标岗位：").append(ResumeSanitizer.joinSanitizedFields(profile.getTargetRoles(), "、")).append("\n");
            sb.append("- 核心技能：").append(ResumeSanitizer.joinSanitizedFields(profile.getCoreSkills(), "、")).append("\n");
            sb.append("- 加分技能：").append(ResumeSanitizer.joinSanitizedFields(profile.getBonusSkills(), "、")).append("\n");
        }
        sb.append("- 脱敏简历原文：\n")
                .append(sanitizedResume.isBlank()
                        ? "（暂未填写简历正文，请仅围绕上述核心/加分技能生成结构化微调模板，并用 [待补充真实经历/数据] 标注待填项）"
                        : truncate(sanitizedResume, 5000))
                .append("\n\n");

        if (structuredProjects != null && !structuredProjects.isEmpty()) {
            sb.append("### 一·B、已解析简历结构化项目块（改写项目经历时请优先在 rewriteSuggestions[].projectName 中原样锚定以下真实项目名称）\n");
            int idx = 1;
            for (ParsedResumeProjectDto p : structuredProjects) {
                if (p == null || !isNonBlank(p.getName())) continue;
                sb.append(idx++).append(". 项目名称：").append(ResumeSanitizer.sanitizeField(p.getName()));
                if (isNonBlank(p.getPeriod())) sb.append(" | 时间：").append(ResumeSanitizer.sanitizeField(p.getPeriod()));
                if (isNonBlank(p.getRole())) sb.append(" | 角色：").append(ResumeSanitizer.sanitizeField(p.getRole()));
                sb.append("\n");
                if (p.getTechStack() != null && !p.getTechStack().isEmpty()) {
                    sb.append("   - 技能/工具：").append(ResumeSanitizer.joinSanitizedFields(p.getTechStack(), "、")).append("\n");
                }
                if (p.getHighlights() != null && !p.getHighlights().isEmpty()) {
                    sb.append("   - 原始亮点：").append(ResumeSanitizer.joinSanitizedFields(p.getHighlights(), "；")).append("\n");
                }
            }
            sb.append("\n");
        }

        sb.append("### 二、目标岗位信息与完整 JD\n");
        sb.append("- 岗位：").append(safe(job.getJobName())).append(" | 公司：").append(safe(job.getCompanyName())).append("\n");
        sb.append("- 薪资：").append(safe(job.getSalary())).append(" | 要求：").append(safe(job.getExperience())).append(" / ").append(safe(job.getDegree())).append("\n");
        sb.append("- 行业/规模/地点：").append(safe(job.getIndustry())).append(" / ").append(safe(job.getCompanyScale())).append(" / ").append(safe(job.getLocation())).append("\n");
        sb.append("- 完整 JD：\n").append(truncate(safe(job.getJobDescription()), 2800)).append("\n\n");

        sb.append("### 三、Stage 1 参谋研判要点（供聚焦切入点与回避短板）\n");
        sb.append("- AI 评分：").append(eval.getTotalScore()).append("（").append(safe(eval.getGrade())).append(" 级）\n");
        if (signals != null) {
            if (isNonBlank(signals.getJobArchetype())) sb.append("- 岗位真实原型：").append(signals.getJobArchetype()).append("\n");
            if (isNonBlank(signals.getExecutiveVerdict())) sb.append("- 参谋总评：").append(signals.getExecutiveVerdict()).append("\n");
            if (signals.getEntryAngles() != null && !signals.getEntryAngles().isEmpty()) {
                sb.append("- 已验证 CV↔JD 核心切入点：\n");
                for (EntryAngleDto a : signals.getEntryAngles()) {
                    sb.append("  * JD诉求：").append(safe(a.getJdNeed()))
                            .append(" ← 真实证据：").append(safe(a.getCvProof()))
                            .append(" | 策略：").append(safe(a.getPitchAngle())).append("\n");
                }
            }
            if (signals.getSkillGaps() != null && !signals.getSkillGaps().isEmpty()) {
                sb.append("- 已识别技能缺口（严禁编造）：").append(String.join("、", signals.getSkillGaps())).append("\n");
            }
            if (signals.getGapMitigations() != null && !signals.getGapMitigations().isEmpty()) {
                sb.append("- 短板缓解思路：").append(String.join("；", signals.getGapMitigations())).append("\n");
            }
        }
        if (redFlags != null && !redFlags.isEmpty()) {
            sb.append("- 岗位/公司注意事项（投递时保持清醒）：");
            sb.append(redFlags.stream().limit(3).map(r -> safe(r.getTitle())).filter(s -> !s.isBlank())
                    .collect(java.util.stream.Collectors.joining("、"))).append("\n");
        }
        return ResumeSanitizer.sanitizeField(sb.toString());
    }

    private static ResumeTailorPackDto parseResumeTailorResponse(
            JSONObject root,
            String modelUsed,
            LocalDateTime now
    ) {
        String targetPositioning = ResumeSanitizer.sanitize(cleanStr(root.optString("targetPositioning", ""), 140));
        String tailoredSummary = ResumeSanitizer.sanitize(cleanStr(root.optString("tailoredSummary", ""), 650));
        List<String> priorityOrder = readStringArray(root.optJSONArray("priorityOrder"), 5, 180);

        List<ResumeRewriteItemDto> rewrites = new ArrayList<>();
        JSONArray rwArr = root.optJSONArray("rewriteSuggestions");
        if (rwArr != null) {
            for (int i = 0; i < rwArr.length() && rewrites.size() < 6; i++) {
                JSONObject o = rwArr.optJSONObject(i);
                if (o == null) continue;
                String suggested = ResumeSanitizer.sanitize(cleanStr(o.optString("suggestedRewrite", ""), 420));
                if (suggested.isBlank()) continue;
                rewrites.add(ResumeRewriteItemDto.builder()
                        .section(cleanStr(o.optString("section", "项目经历"), 32))
                        .projectName(ResumeSanitizer.sanitize(cleanStr(o.optString("projectName", ""), 80)))
                        .originalFocus(ResumeSanitizer.sanitize(cleanStr(o.optString("originalFocus", ""), 220)))
                        .suggestedRewrite(suggested)
                        .rationale(cleanStr(o.optString("rationale", ""), 200))
                        .build());
            }
        }

        List<ResumeKeywordAlignmentDto> keywords = new ArrayList<>();
        JSONArray kwArr = root.optJSONArray("keywordAlignments");
        Set<String> seenKw = new LinkedHashSet<>();
        if (kwArr != null) {
            for (int i = 0; i < kwArr.length() && keywords.size() < 14; i++) {
                JSONObject o = kwArr.optJSONObject(i);
                if (o == null) continue;
                String kw = cleanStr(o.optString("keyword", ""), 48);
                if (kw.isBlank() || !seenKw.add(kw.toLowerCase(Locale.ROOT))) continue;
                keywords.add(ResumeKeywordAlignmentDto.builder()
                        .keyword(kw)
                        .status(normalizeKeywordStatus(o.optString("status", "")))
                        .actionHint(cleanStr(o.optString("actionHint", ""), 160))
                        .build());
            }
        }

        List<String> trims = readStringArray(root.optJSONArray("trimSuggestions"), 5, 180);

        return ResumeTailorPackDto.builder()
                .generatedAt(now)
                .modelUsed(modelUsed)
                .promptVersion(RESUME_TAILOR_PROMPT_VERSION)
                .targetPositioning(targetPositioning)
                .tailoredSummary(tailoredSummary)
                .priorityOrder(priorityOrder)
                .rewriteSuggestions(rewrites)
                .keywordAlignments(keywords)
                .trimSuggestions(trims)
                .build();
    }

    private static String normalizeKeywordStatus(String raw) {
        return switch (Objects.toString(raw, "").trim().toUpperCase(Locale.ROOT)) {
            case "MATCHED", "已命中" -> "MATCHED";
            case "EMPHASIZE", "可强化", "建议突出" -> "EMPHASIZE";
            case "GAP", "NOT_MATCHED", "NOT MATCHED", "UNMATCHED", "未命中", "不匹配", "缺口", "真实缺口" -> "GAP";
            default -> null;
        };
    }

    static String buildResumeTailorMarkdown(
            BossJobDataEntity job,
            JobEvaluationEntity eval,
            AiSignalsDto signals,
            ResumeTailorPackDto pack
    ) {
        StringBuilder md = new StringBuilder();
        md.append("# 一岗一策简历微调方案：").append(safe(job.getCompanyName())).append(" · ").append(safe(job.getJobName())).append("\n\n");
        md.append("- 挂牌薪资：").append(safe(job.getSalary())).append(" | 地点：").append(safe(job.getLocation())).append("\n");
        if (eval != null && eval.getTotalScore() != null) {
            md.append("- AI 参谋评估：").append(String.format(Locale.ROOT, "%.1f 分（%s 级）", eval.getTotalScore(), safe(eval.getGrade())));
            if (signals != null && isNonBlank(signals.getActionVerdictLabel())) {
                md.append(" · ").append(signals.getActionVerdictLabel());
            }
            md.append("\n");
        }
        md.append("- 零编造约束，投递前请对照原简历复核。标有 `[待补充真实数据]` 处请填写你的真实数据。\n");

        if (isNonBlank(pack.getTargetPositioning())) {
            md.append("\n## 1. 定制投递定位\n\n> ").append(pack.getTargetPositioning()).append("\n");
        }
        if (isNonBlank(pack.getTailoredSummary())) {
            md.append("\n## 2. 定制版「个人优势 / 个人总结」草稿\n\n").append(pack.getTailoredSummary()).append("\n");
        }
        if (!pack.getPriorityOrder().isEmpty()) {
            md.append("\n## 3. 建议前置展示的经历/技能排序\n\n");
            int idx = 1;
            for (String p : pack.getPriorityOrder()) {
                md.append(idx++).append(". ").append(p).append("\n");
            }
        }
        if (!pack.getKeywordAlignments().isEmpty()) {
            md.append("\n## 4. JD 核心关键词对齐矩阵\n\n");
            md.append("| JD 关键词 | 状态 | 落地建议 |\n");
            md.append("| --- | --- | --- |\n");
            for (ResumeKeywordAlignmentDto kw : pack.getKeywordAlignments()) {
                String statusLabel = switch (safe(kw.getStatus())) {
                    case "MATCHED" -> "已命中";
                    case "GAP" -> "真实缺口（勿虚构）";
                    default -> "建议突出";
                };
                md.append("| ").append(escapeMdCell(kw.getKeyword()))
                        .append(" | ").append(statusLabel)
                        .append(" | ").append(escapeMdCell(kw.getActionHint()))
                        .append(" |\n");
            }
        }
        if (!pack.getRewriteSuggestions().isEmpty()) {
            md.append("\n## 5. 经历与项目表述逐条微调对照\n\n");
            int idx = 1;
            for (ResumeRewriteItemDto item : pack.getRewriteSuggestions()) {
                md.append("### ").append(idx++).append(". [").append(safe(item.getSection())).append("]");
                if (isNonBlank(item.getProjectName())) {
                    md.append(" 锚定项目：").append(item.getProjectName());
                }
                md.append("\n");
                if (isNonBlank(item.getOriginalFocus())) {
                    md.append("- **当前侧重**：").append(item.getOriginalFocus()).append("\n");
                }
                md.append("- **建议改写**：").append(item.getSuggestedRewrite()).append("\n");
                if (isNonBlank(item.getRationale())) {
                    md.append("- **改写意图**：").append(item.getRationale()).append("\n");
                }
                md.append("\n");
            }
        }
        if (!pack.getTrimSuggestions().isEmpty()) {
            md.append("## 6. 建议弱化 / 精简的非核心内容\n\n");
            for (String trim : pack.getTrimSuggestions()) {
                md.append("- ").append(trim).append("\n");
            }
        }
        return md.toString().trim();
    }

    /**
     * R3：将 Stage 3 微调方案与母版结构化项目块/脱敏履历无编造合并为纯净的「岗位定制版完整简历 Markdown」，
     * 去除内部批注与重复章节，仅保留可直接投递的简历正文，支持一键导出 .md、纯净打印 PDF 与渲染图片简历。
     */
    public static String buildTailoredResumeMarkdown(
            BossJobDataEntity job,
            PreferenceProfileDto profile,
            String sanitizedResume,
            ResumeTailorPackDto pack,
            List<ParsedResumeProjectDto> structuredProjects
    ) {
        StringBuilder md = new StringBuilder();
        String rawPositioning = isNonBlank(pack.getTargetPositioning()) ? pack.getTargetPositioning().trim() : "";
        String jobName = job != null && isNonBlank(job.getJobName()) ? job.getJobName().trim() : "";
        final int maxH1PositioningLen = 24;
        String h1Title;
        boolean positioningInMeta = false;
        if (!rawPositioning.isEmpty() && rawPositioning.length() <= maxH1PositioningLen) {
            h1Title = rawPositioning;
        } else if (!jobName.isEmpty()) {
            h1Title = jobName;
            positioningInMeta = !rawPositioning.isEmpty() && !rawPositioning.equals(jobName);
        } else if (!rawPositioning.isEmpty()) {
            h1Title = "求职简历";
            positioningInMeta = true;
        } else {
            h1Title = "求职简历";
        }
        md.append("# 个人简历 · ").append(h1Title).append("\n\n");

        List<String> metaParts = new ArrayList<>();
        if (!jobName.isEmpty()) {
            metaParts.add("求职意向：" + jobName);
        }
        if (profile != null && isNonBlank(profile.getUserDegree())) {
            metaParts.add("学历：" + profile.getUserDegree().trim());
        }
        if (profile != null && isNonBlank(profile.getHomeCity())) {
            metaParts.add("意向城市：" + profile.getHomeCity().trim());
        }
        if (positioningInMeta) {
            metaParts.add("核心定位：" + rawPositioning);
        }
        if (!metaParts.isEmpty()) {
            md.append("> ").append(String.join(" | ", metaParts)).append("\n\n");
        }

        // 预先划分改写建议：已锚定到真实结构化项目的保留原项目归属，其余非项目类/未匹配建议按章节归位，绝不静默丢弃
        List<ResumeRewriteItemDto> allRewrites = pack.getRewriteSuggestions() != null
                ? pack.getRewriteSuggestions() : Collections.emptyList();
        Set<Integer> anchoredRewriteIndexes = new LinkedHashSet<>();
        if (structuredProjects != null && !structuredProjects.isEmpty()) {
            for (ParsedResumeProjectDto proj : structuredProjects) {
                if (proj == null || !isNonBlank(proj.getName())) continue;
                anchoredRewriteIndexes.addAll(findAnchoredRewriteIndexes(proj.getName(), allRewrites));
            }
        }

        List<ResumeRewriteItemDto> summaryRewrites = new ArrayList<>();
        List<ResumeRewriteItemDto> skillRewrites = new ArrayList<>();
        List<ResumeRewriteItemDto> unmatchedProjectRewrites = new ArrayList<>();
        LinkedHashMap<String, List<ResumeRewriteItemDto>> sectionRewrites = new LinkedHashMap<>();
        for (int i = 0; i < allRewrites.size(); i++) {
            if (anchoredRewriteIndexes.contains(i)) continue;
            ResumeRewriteItemDto rw = allRewrites.get(i);
            if (rw == null || !isNonBlank(rw.getSuggestedRewrite())) continue;
            String bucket = classifyRewriteSection(rw.getSection());
            switch (bucket) {
                case "SUMMARY" -> summaryRewrites.add(rw);
                case "SKILLS" -> skillRewrites.add(rw);
                case "PROJECT" -> unmatchedProjectRewrites.add(rw);
                case "OTHER" -> {
                    if (isNonBlank(rw.getProjectName())) {
                        unmatchedProjectRewrites.add(rw);
                    } else {
                        String customKey = isNonBlank(rw.getSection())
                                ? "CUSTOM:" + cleanRewriteSectionHeading(rw.getSection())
                                : "OTHER";
                        sectionRewrites.computeIfAbsent(customKey, k -> new ArrayList<>()).add(rw);
                    }
                }
                default -> sectionRewrites.computeIfAbsent(bucket, k -> new ArrayList<>()).add(rw);
            }
        }

        // 1. 定制版个人优势 / 总结
        String tailoredSummary = isNonBlank(pack.getTailoredSummary())
                ? sanitizeTailoredResumeText(pack.getTailoredSummary()) : "";
        boolean hasSummary = !tailoredSummary.isEmpty() || !summaryRewrites.isEmpty();
        if (hasSummary) {
            md.append("## 个人优势\n\n");
            if (!tailoredSummary.isEmpty()) {
                md.append(tailoredSummary).append("\n");
            }
            for (ResumeRewriteItemDto rw : summaryRewrites) {
                String text = resolveDeliverableRewriteText(rw);
                if (!text.isEmpty() && !isTextAlreadyCovered(text, tailoredSummary)) {
                    md.append("- ").append(text).append("\n");
                }
            }
            md.append("\n");
        }

        // 2. 核心技能（仅基于真实技能，按 JD 命中/建议突出词优先前置排序，绝不添加 GAP 缺口词）
        List<String> orderedSkills = buildPrioritizedRealSkills(profile, pack);
        boolean hasSkills = !orderedSkills.isEmpty() || !skillRewrites.isEmpty();
        if (hasSkills) {
            md.append("## 核心技能\n\n");
            if (!orderedSkills.isEmpty()) {
                md.append(String.join(" · ", orderedSkills)).append("\n");
            }
            for (ResumeRewriteItemDto rw : skillRewrites) {
                String text = resolveDeliverableRewriteText(rw);
                if (!text.isEmpty()) {
                    md.append("- ").append(text).append("\n");
                }
            }
            md.append("\n");
        }

        // 3. 锚定项目块合并改写（优先前置已命中本岗改写建议的真实项目；未匹配到结构化项目的项目类改写也干净纳入）
        List<ParsedResumeProjectDto> orderedProjects = new ArrayList<>();
        if (structuredProjects != null && !structuredProjects.isEmpty()) {
            List<ParsedResumeProjectDto> remainingProjects = new ArrayList<>();
            for (ParsedResumeProjectDto proj : structuredProjects) {
                if (proj == null || !isNonBlank(proj.getName())) continue;
                boolean hasAnchoredRewrite = !findAnchoredRewriteIndexes(proj.getName(), allRewrites).isEmpty();
                if (hasAnchoredRewrite) {
                    orderedProjects.add(proj);
                } else {
                    remainingProjects.add(proj);
                }
            }
            orderedProjects.addAll(remainingProjects);
        }

        boolean hasProjects = !orderedProjects.isEmpty() || !unmatchedProjectRewrites.isEmpty();
        if (hasProjects) {
            md.append("## 核心项目经历\n\n");
            for (ParsedResumeProjectDto proj : orderedProjects) {
                md.append("### ").append(proj.getName().trim());
                if (isNonBlank(proj.getRole())) md.append("（").append(proj.getRole().trim()).append("）");
                if (isNonBlank(proj.getPeriod())) md.append(" · ").append(proj.getPeriod().trim());
                md.append("\n");
                if (proj.getTechStack() != null && !proj.getTechStack().isEmpty()) {
                    md.append("- **涉及技能/工具**：").append(String.join("、", proj.getTechStack())).append("\n");
                }
                List<Integer> matchedIdxs = findAnchoredRewriteIndexes(proj.getName(), allRewrites);
                List<ResumeRewriteItemDto> matchedRewrites = new ArrayList<>();
                for (Integer rwIdx : matchedIdxs) {
                    ResumeRewriteItemDto rw = allRewrites.get(rwIdx);
                    if (rw != null && isNonBlank(rw.getSuggestedRewrite())) {
                        String cleanRewrite = resolveDeliverableRewriteText(rw);
                        if (!cleanRewrite.isEmpty()) {
                            matchedRewrites.add(rw);
                            md.append("- ").append(cleanRewrite).append("\n");
                        }
                    }
                }
                if (proj.getHighlights() != null && !proj.getHighlights().isEmpty()) {
                    for (String h : proj.getHighlights()) {
                        if (isNonBlank(h) && !isHighlightCoveredByRewrites(h, matchedRewrites)) {
                            md.append("- ").append(h.trim()).append("\n");
                        }
                    }
                }
                md.append("\n");
            }
            if (!unmatchedProjectRewrites.isEmpty()) {
                appendGroupedRewrites(md, unmatchedProjectRewrites);
            }
        }

        // 4. 从母版提取未重复的客观事实章节（工作经历、实习经历、教育背景、荣誉证书等），并将非项目类改写无损合并到对应章节
        appendPreservedMotherSections(md, sanitizedResume, hasSummary, hasSkills, hasProjects, sectionRewrites);

        return md.toString().trim();
    }

    private static boolean isTextAlreadyCovered(String candidate, String existing) {
        if (!isNonBlank(candidate) || !isNonBlank(existing)) return false;
        String normC = normalizeCompactText(candidate);
        String normE = normalizeCompactText(existing);
        return !normC.isEmpty() && normE.contains(normC);
    }

    private static void appendGroupedRewrites(StringBuilder md, List<ResumeRewriteItemDto> rewrites) {
        LinkedHashMap<String, List<ResumeRewriteItemDto>> namedGroups = new LinkedHashMap<>();
        List<ResumeRewriteItemDto> unnamed = new ArrayList<>();
        for (ResumeRewriteItemDto rw : rewrites) {
            if (rw == null || !isNonBlank(rw.getSuggestedRewrite())) continue;
            if (isNonBlank(rw.getProjectName())) {
                namedGroups.computeIfAbsent(rw.getProjectName().trim(), k -> new ArrayList<>()).add(rw);
            } else {
                unnamed.add(rw);
            }
        }
        for (Map.Entry<String, List<ResumeRewriteItemDto>> entry : namedGroups.entrySet()) {
            md.append("### ").append(entry.getKey()).append("\n");
            for (ResumeRewriteItemDto rw : entry.getValue()) {
                String cleanRewrite = resolveDeliverableRewriteText(rw);
                if (!cleanRewrite.isEmpty()) {
                    md.append("- ").append(cleanRewrite).append("\n");
                }
            }
            md.append("\n");
        }
        if (!unnamed.isEmpty()) {
            for (ResumeRewriteItemDto rw : unnamed) {
                String cleanRewrite = resolveDeliverableRewriteText(rw);
                if (!cleanRewrite.isEmpty()) {
                    md.append("- ").append(cleanRewrite).append("\n");
                }
            }
            md.append("\n");
        }
    }

    private static final String RESUME_COACHING_VERBS =
            "在|按|保留|改为|改写|显式|突出|强化|优化|调整|补充|补一句|补齐|增加|增添|加入|删除|删去|去掉|弱化|合并|前置|直接|将|把|先写明|写明|用|开篇|优先|聚焦|明确|量化|细化|拆分|精简|强调|说明|体现|描述|重写|完善|新增|整合|提炼";
    private static final Pattern RESUME_ADVICE_LEAD_PATTERN = Pattern.compile(
            "^(?:建议(?:" + RESUME_COACHING_VERBS + ")|可考虑|可以改为|推荐改为|请将|此处建议|改写建议|修改建议|优化建议)"
    );
    private static final Pattern RESUME_ADVICE_BOILERPLATE_LINE_PATTERN = Pattern.compile(
            "^(?:[-•·*]\\s+)?(?:建议(?:" + RESUME_COACHING_VERBS + ")|可考虑|可以改为|推荐改为|请将|此处建议|改写建议|修改建议|优化建议)"
    );
    private static final Pattern PLACEHOLDER_TOKEN_PATTERN = Pattern.compile("\\uE000PH(\\d+)\\uE001");
    private static final Pattern PLACEHOLDER_ONLY_PATTERN = Pattern.compile("^(?:\\s|\\uE000PH\\d+\\uE001|[，,；;。、\\-—:：])+$");
    private static final Pattern RESUME_EDITOR_META_PHRASE_PATTERN = Pattern.compile(
            "对齐\\s*JD|匹配\\s*JD|呼应\\s*JD|贴合\\s*JD|按真实(?:掌握程度|情况)?如实写|勿夸大|切勿夸大|切忌夸大|避免与[“\"][^”\"]{1,16}[”\"]主线并列"
    );
    private static final Pattern QUOTED_CN_SEGMENT_PATTERN = Pattern.compile("“([^”]+)”");
    private static final Pattern QUOTED_EN_SEGMENT_PATTERN = Pattern.compile("\"([^\"]+)\"");
    private static final Pattern NON_CONTENT_QUOTE_CONTEXT_PATTERN = Pattern.compile(
            "(?:对齐\\s*JD|匹配\\s*JD|呼应\\s*JD|贴合\\s*JD|关键词|避免与|不要与|而非|而不是|替代|替换|删去|去掉)\\s*$"
    );
    private static final Pattern TRAILING_EDITOR_NOTE_PATTERN = Pattern.compile(
            "(?:(?:——|--)[\\s]*(?:按真实|请按真实|如实填写|勿夸大|切勿夸大|切忌夸大|注意不要编造).*$|"
                    + "[（(][\\s]*(?:按真实|请按真实|如实填写|勿夸大|切勿夸大|切忌夸大|注意不要编造|对齐\\s*JD)[^）)\\n]*[）)][。.]?$|"
                    + "[，,；;][\\s]*(?:按真实(?:掌握程度|情况)?如实写|请按真实|如实填写|勿夸大|切勿夸大|切忌夸大|注意不要编造|对齐\\s*JD[^。；;\\n]*)[。.]?$)"
    );

    /**
     * 检测自动生成的定制简历 Markdown 是否仍残留未净化的 AI 指导口吻/元批注（如「- 建议…」「对齐JD」「勿夸大」），
     * 用于 0-Token 触发历史缓存的自动升级与回写；刻意避开「建议团队…」等真实业务履历句式，防止误判。
     */
    public static boolean containsAiAdviceBoilerplate(String markdown) {
        if (!isNonBlank(markdown)) return false;
        String[] lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split("\n");
        for (String rawLine : lines) {
            String trimmed = rawLine != null ? rawLine.trim() : "";
            if (trimmed.isEmpty() || trimmed.startsWith("#") || trimmed.startsWith(">")) continue;
            if (RESUME_ADVICE_BOILERPLATE_LINE_PATTERN.matcher(trimmed).find()
                    || RESUME_EDITOR_META_PHRASE_PATTERN.matcher(trimmed).find()) {
                return true;
            }
        }
        return false;
    }

    /**
     * 针对无法按母版重合成的旧定制稿（如显式指定其他母版、母版已删或已变更），原地按行净化残余 AI 指导语并保留真实履历与零编造占位符。
     */
    public static String sanitizeTailoredResumeMarkdownInPlace(String markdown) {
        return sanitizeTailoredResumeMarkdownInPlace(markdown, null);
    }

    public static String sanitizeTailoredResumeMarkdownInPlace(
            String markdown,
            List<ResumeRewriteItemDto> rewrites
    ) {
        if (!isNonBlank(markdown)) return "";
        String[] lines = markdown.replace("\r\n", "\n").replace('\r', '\n').split("\n", -1);
        List<String> outLines = new ArrayList<>(lines.length);
        for (String line : lines) {
            String trimmed = line != null ? line.trim() : "";
            if (!trimmed.isEmpty() && !trimmed.startsWith("#") && !trimmed.startsWith(">")
                    && (RESUME_ADVICE_BOILERPLATE_LINE_PATTERN.matcher(trimmed).find()
                    || RESUME_EDITOR_META_PHRASE_PATTERN.matcher(trimmed).find())) {
                boolean isBullet = trimmed.matches("^[-•·*]\\s+.*");
                String strippedLine = stripBulletPrefix(trimmed);
                String cleaned = sanitizeTailoredResumeText(trimmed);
                if (cleaned.isEmpty() || isRestoredPlaceholderOnly(cleaned)) {
                    String originalFallback = findOriginalFocusFallback(strippedLine, rewrites);
                    if (!originalFallback.isEmpty()) {
                        cleaned = (!cleaned.isEmpty() && !originalFallback.contains(cleaned))
                                ? (originalFallback + " " + cleaned)
                                : originalFallback;
                    }
                }
                if (cleaned.isEmpty()) {
                    continue;
                }
                outLines.add((isBullet ? "- " : "") + cleaned);
            } else {
                outLines.add(line != null ? line : "");
            }
        }
        return String.join("\n", outLines).trim();
    }

    private static String findOriginalFocusFallback(String strippedAdviceLine, List<ResumeRewriteItemDto> rewrites) {
        if (!isNonBlank(strippedAdviceLine) || rewrites == null || rewrites.isEmpty()) return "";
        String normLine = normalizeCompactText(strippedAdviceLine);
        for (ResumeRewriteItemDto rw : rewrites) {
            if (rw == null || !isNonBlank(rw.getSuggestedRewrite()) || !isNonBlank(rw.getOriginalFocus())) continue;
            String normSuggested = normalizeCompactText(stripBulletPrefix(rw.getSuggestedRewrite().trim()));
            if (!normSuggested.isEmpty() && (normSuggested.equals(normLine)
                    || normSuggested.contains(normLine) || normLine.contains(normSuggested))) {
                String fallback = sanitizeTailoredResumeText(rw.getOriginalFocus());
                if (!fallback.isEmpty() && !isRestoredPlaceholderOnly(fallback)) {
                    return fallback;
                }
            }
        }
        return "";
    }

    static String resolveDeliverableRewriteText(ResumeRewriteItemDto rw) {
        if (rw == null || !isNonBlank(rw.getSuggestedRewrite())) return "";
        String cleaned = sanitizeTailoredResumeText(rw.getSuggestedRewrite());
        boolean placeholderOnly = !cleaned.isEmpty() && isRestoredPlaceholderOnly(cleaned);
        if (!cleaned.isEmpty() && !placeholderOnly) {
            return cleaned;
        }
        // 纯编辑建议无法提取成品正文时，安全回退原始履历要点（originalFocus），并保留原占位符
        String fallback = isNonBlank(rw.getOriginalFocus()) ? sanitizeTailoredResumeText(rw.getOriginalFocus()) : "";
        if (!fallback.isEmpty() && !isRestoredPlaceholderOnly(fallback)) {
            if (placeholderOnly && !fallback.contains(cleaned)) {
                return fallback + " " + cleaned;
            }
            return fallback;
        }
        return placeholderOnly ? cleaned : "";
    }

    private static boolean isRestoredPlaceholderOnly(String text) {
        if (!isNonBlank(text)) return false;
        List<String> placeholders = new ArrayList<>();
        String masked = maskProtectedPlaceholders(text.trim(), placeholders);
        return !placeholders.isEmpty() && PLACEHOLDER_ONLY_PATTERN.matcher(masked).matches();
    }

    private void persistUpgradedResumeTailorIfUnchanged(JobEvaluationEntity eval, ResumeTailorPackDto upgradedPack) {
        if (evaluationMapper == null || eval == null || eval.getId() == null || upgradedPack == null) {
            return;
        }
        String prevJson = eval.getResumeTailorJson();
        if (!isNonBlank(prevJson)) {
            return;
        }
        String nextJson = writeJson(upgradedPack);
        if (!isNonBlank(nextJson) || nextJson.equals(prevJson)) {
            return;
        }
        try {
            int affected = ScoringWriteLock.executeInWriteTransaction(
                    transactionManager,
                    () -> evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                            .setSql("id = id").apply("1 = 0")),
                    () -> evaluationMapper.update(null, new UpdateWrapper<JobEvaluationEntity>()
                            .eq("id", eval.getId())
                            .eq("resume_tailor_json", prevJson)
                            .set("resume_tailor_json", nextJson))
            );
            if (affected > 0) {
                eval.setResumeTailorJson(nextJson);
            }
        } catch (Exception e) {
            log.debug("回写已净化的历史简历微调缓存失败（忽略，不影响本次展示）: {}", e.getMessage());
        }
    }

    /**
     * 净化定制简历导出正文中的单条改写文本：
     * - 先锁定并保护完整「[待补充真实数据，如：...]」防编造占位符区间（支持嵌套括号），绝不截断占位符内部冒号；
     * - 兼容历史已缓存或偶发带「建议…：“成品正文”」/「建议按JD顺序重排：…」/多行指导口吻的条目，提取可直接投递的纯正文；
     * - 无法提取成品正文的纯编辑建议返回空串（仅含占位符时完整保留占位符），由上层安全回退原始履历；
     * - 严格放行「建议团队…」等真实业务履历句式，不按“建议”一刀切误删。
     */
    public static String sanitizeTailoredResumeText(String raw) {
        if (!isNonBlank(raw)) return "";
        String normalized = raw.replace("\r\n", "\n").replace('\r', '\n').trim();
        List<String> placeholders = new ArrayList<>();
        String masked = maskProtectedPlaceholders(normalized, placeholders);

        String result;
        if (masked.indexOf('\n') >= 0) {
            result = sanitizeMultilineMaskedText(masked);
        } else {
            result = sanitizeSingleLineMaskedText(masked, 0);
        }
        return restoreProtectedPlaceholders(result, placeholders);
    }

    private static String sanitizeMultilineMaskedText(String masked) {
        String[] rawLines = masked.split("\n");
        List<String> nonEmpty = new ArrayList<>();
        for (String line : rawLines) {
            String t = line != null ? line.trim() : "";
            if (!t.isEmpty()) nonEmpty.add(t);
        }
        if (nonEmpty.isEmpty()) return "";
        if (nonEmpty.size() == 1) {
            return sanitizeSingleLineMaskedText(nonEmpty.get(0), 0);
        }
        // 多行块先尝试整块引号提取（兼容跨行双引号成品正文）
        String firstStripped = stripBulletPrefix(nonEmpty.get(0));
        if (RESUME_ADVICE_LEAD_PATTERN.matcher(firstStripped).find()) {
            String wholeQuoted = extractQuotedResumeSegments(masked, QUOTED_CN_SEGMENT_PATTERN);
            if (wholeQuoted.isEmpty()) {
                wholeQuoted = extractQuotedResumeSegments(masked, QUOTED_EN_SEGMENT_PATTERN);
            }
            if (!wholeQuoted.isEmpty()) {
                return cleanTrailingEditorNotes(wholeQuoted);
            }
        }
        List<String> kept = new ArrayList<>();
        for (String line : nonEmpty) {
            String cleaned = sanitizeSingleLineMaskedText(line, 0);
            if (!cleaned.isEmpty()) {
                kept.add(cleaned);
            }
        }
        return joinDeliverableSegments(kept);
    }

    private static String sanitizeSingleLineMaskedText(String maskedLine, int depth) {
        if (!isNonBlank(maskedLine) || depth > 2) return "";
        String trimmed = stripBulletPrefix(maskedLine.trim());
        if (trimmed.isEmpty()) return "";
        if (!RESUME_ADVICE_LEAD_PATTERN.matcher(trimmed).find()) {
            return cleanTrailingEditorNotes(trimmed);
        }
        // 1. 优先提取被中文双引号（或英文双引号）包裹的改写成品片段，过滤「对齐JD“关键词”」「避免与“某词”并列」类短标签
        String extractedQuoted = extractQuotedResumeSegments(trimmed, QUOTED_CN_SEGMENT_PATTERN);
        if (extractedQuoted.isEmpty()) {
            extractedQuoted = extractQuotedResumeSegments(trimmed, QUOTED_EN_SEGMENT_PATTERN);
        }
        if (!extractedQuoted.isEmpty()) {
            return cleanTrailingEditorNotes(extractedQuoted);
        }
        // 2. 无引号包裹时，仅在括号/占位符外部查找简短指导语后的冒号分隔符（如「建议按JD顺序重排为六组：【Linux与Shell】...」）
        int colonIdx = indexOfFirstColonOutsideBrackets(trimmed);
        if (colonIdx > 0 && colonIdx <= 48) {
            String afterColon = stripBulletPrefix(trimmed.substring(colonIdx + 1).trim());
            boolean hasPlaceholder = PLACEHOLDER_TOKEN_PATTERN.matcher(afterColon).find();
            if (!afterColon.isEmpty() && (afterColon.length() >= 8 || hasPlaceholder)) {
                if (RESUME_ADVICE_LEAD_PATTERN.matcher(afterColon).find()) {
                    return sanitizeSingleLineMaskedText(afterColon, depth + 1);
                }
                return cleanTrailingEditorNotes(afterColon);
            }
        }
        // 3. 既无引号成品也无括号外冒号正文：属于纯编辑指导语（如「建议补充监控项目的实际效果」）；
        // 若内嵌防编造占位符（如「建议补充[待补充真实数据，如：...]」），仅提取完整占位符，其余纯批注清空交由上层回退原始履历
        return extractProtectedPlaceholderTokens(trimmed);
    }

    /** 锁定完整 `[待补充...]` 防编造占位符区间（支持内部嵌套方括号），避免内部冒号/引号/短语被净化误截断。 */
    private static String maskProtectedPlaceholders(String text, List<String> sink) {
        if (text == null || !text.contains("[待补充")) return text == null ? "" : text;
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        int len = text.length();
        while (i < len) {
            if (text.startsWith("[待补充", i)) {
                int depth = 0;
                int j = i;
                while (j < len) {
                    char ch = text.charAt(j);
                    if (ch == '\n') break;
                    if (ch == '[') depth++;
                    else if (ch == ']') {
                        depth--;
                        if (depth == 0) {
                            j++;
                            break;
                        }
                    }
                    j++;
                }
                if (depth == 0 && j > i) {
                    int idx = sink.size();
                    sink.add(text.substring(i, j));
                    out.append('\uE000').append("PH").append(idx).append('\uE001');
                    i = j;
                    continue;
                }
            }
            out.append(text.charAt(i));
            i++;
        }
        return out.toString();
    }

    private static String restoreProtectedPlaceholders(String text, List<String> placeholders) {
        if (text == null || text.isEmpty() || placeholders == null || placeholders.isEmpty()) {
            return text == null ? "" : text;
        }
        Matcher m = PLACEHOLDER_TOKEN_PATTERN.matcher(text);
        StringBuilder sb = new StringBuilder(text.length() + 32);
        while (m.find()) {
            int idx = Integer.parseInt(m.group(1));
            String replacement = (idx >= 0 && idx < placeholders.size()) ? placeholders.get(idx) : "";
            m.appendReplacement(sb, Matcher.quoteReplacement(replacement));
        }
        m.appendTail(sb);
        return sb.toString();
    }

    private static String extractProtectedPlaceholderTokens(String maskedText) {
        Matcher m = PLACEHOLDER_TOKEN_PATTERN.matcher(maskedText);
        List<String> tokens = new ArrayList<>();
        while (m.find()) {
            tokens.add(m.group(0));
        }
        return tokens.isEmpty() ? "" : String.join(" ", tokens);
    }

    private static String joinDeliverableSegments(List<String> kept) {
        if (kept == null || kept.isEmpty()) return "";
        StringBuilder joined = new StringBuilder();
        for (String seg : kept) {
            if (!isNonBlank(seg)) continue;
            if (!joined.isEmpty()) {
                char prevLast = joined.charAt(joined.length() - 1);
                if (prevLast != '；' && prevLast != '。' && prevLast != ';') {
                    joined.append("；");
                }
            }
            joined.append(seg.trim());
        }
        return joined.toString().trim();
    }

    private static String extractQuotedResumeSegments(String text, Pattern quotePattern) {
        Matcher m = quotePattern.matcher(text);
        List<String> kept = new ArrayList<>();
        while (m.find()) {
            String inner = stripBulletPrefix(m.group(1).trim());
            if (inner.length() < 6 && !PLACEHOLDER_TOKEN_PATTERN.matcher(inner).find()) continue;
            int start = m.start();
            String before = text.substring(Math.max(0, start - 16), start).trim();
            if (NON_CONTENT_QUOTE_CONTEXT_PATTERN.matcher(before).find()) {
                continue;
            }
            // 将内部多个 "- " 子项压缩为清晰的中文分号连接，避免破坏外层 Markdown 列表结构
            inner = inner.replaceAll("[；;]\\s*[-•·]\\s+", "；")
                    .replaceAll("\\s*\\r?\\n\\s*[-•·]\\s+", "；")
                    .trim();
            if (!inner.isEmpty()) {
                kept.add(inner);
            }
        }
        return joinDeliverableSegments(kept);
    }

    private static String stripBulletPrefix(String text) {
        return text == null ? "" : text.replaceFirst("^(?:[-•·*]+\\s+)+", "").trim();
    }

    /** 仅查找括号（[] / 【】 / () / （））外部的首个冒号，绝不误切分占位符或括号说明内部的冒号。 */
    private static int indexOfFirstColonOutsideBrackets(String text) {
        if (text == null || text.isEmpty()) return -1;
        int bracketDepth = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '[' || ch == '【' || ch == '(' || ch == '（') {
                bracketDepth++;
            } else if (ch == ']' || ch == '】' || ch == ')' || ch == '）') {
                if (bracketDepth > 0) bracketDepth--;
            } else if (bracketDepth == 0 && (ch == '：' || ch == ':')) {
                return i;
            }
        }
        return -1;
    }

    private static String cleanTrailingEditorNotes(String text) {
        if (text == null || text.isBlank()) return "";
        String current = text.trim();
        for (int i = 0; i < 3; i++) {
            String next = TRAILING_EDITOR_NOTE_PATTERN.matcher(current).replaceFirst("").trim();
            if (next.isEmpty() || next.equals(current)) {
                break;
            }
            current = next;
        }
        return current;
    }

    private static String classifyRewriteSection(String section) {
        if (!isNonBlank(section)) return "OTHER";
        String norm = section.replaceAll("[\\s·•・()（）【】\\[\\]：:_-]+", "").toLowerCase(Locale.ROOT);
        if (norm.contains("个人优势") || norm.contains("个人总结") || norm.contains("自我评价")
                || norm.contains("核心优势") || norm.contains("个人简介") || norm.contains("职业概述")
                || norm.contains("求职总结") || norm.equals("优势") || norm.equals("简介")) {
            return "SUMMARY";
        }
        if (norm.contains("核心技能") || norm.contains("专业技能") || norm.contains("技能特长")
                || norm.contains("技能清单") || norm.contains("技术栈") || norm.contains("擅长技能")
                || norm.equals("技能") || norm.equals("专业能力")) {
            return "SKILLS";
        }
        if (norm.contains("项目经历") || norm.contains("项目经验") || norm.contains("核心项目")
                || norm.contains("代表项目") || norm.contains("主要项目") || norm.equals("项目")) {
            return "PROJECT";
        }
        if (norm.contains("工作经历") || norm.contains("工作履历") || norm.contains("职业经历")
                || norm.contains("任职经历") || norm.contains("实习经历") || norm.contains("工作与实习")
                || norm.equals("工作") || norm.equals("实习") || norm.equals("履历")) {
            return "WORK";
        }
        if (norm.contains("教育背景") || norm.contains("教育经历") || norm.contains("学历背景")
                || norm.contains("校园经历") || norm.contains("在校经历") || norm.equals("教育")) {
            return "EDUCATION";
        }
        if (norm.contains("荣誉") || norm.contains("获奖") || norm.contains("证书")) {
            return "AWARDS";
        }
        return "OTHER";
    }

    private static String cleanRewriteSectionHeading(String rawSection) {
        String cleaned = rawSection.replaceAll("^[#\\s【\\[]+|[】\\]:：\\s]+$", "").trim();
        return cleaned.isEmpty() ? "核心履历亮点" : cleaned;
    }

    private static String headingForRewriteBucket(String bucketKey) {
        if (bucketKey == null) return "核心履历亮点";
        if (bucketKey.startsWith("CUSTOM:")) {
            return cleanRewriteSectionHeading(bucketKey.substring("CUSTOM:".length()));
        }
        return switch (bucketKey) {
            case "WORK" -> "工作经历";
            case "EDUCATION" -> "教育背景";
            case "AWARDS" -> "荣誉证书";
            default -> "核心履历亮点";
        };
    }

    private static boolean isHighlightCoveredByRewrites(String highlight, List<ResumeRewriteItemDto> matchedRewrites) {
        if (!isNonBlank(highlight) || matchedRewrites == null || matchedRewrites.isEmpty()) return false;
        String normH = normalizeCompactText(highlight);
        if (normH.length() < 4) return false;
        for (ResumeRewriteItemDto rw : matchedRewrites) {
            if (rw == null) continue;
            for (String candidate : new String[]{ rw.getOriginalFocus(), sanitizeTailoredResumeText(rw.getSuggestedRewrite()) }) {
                String normC = normalizeCompactText(candidate);
                if (normC.length() < 4) continue;
                if (normC.contains(normH) || normH.contains(normC)) {
                    return true;
                }
                int shared = longestCommonSubstringLen(normH, normC);
                int baseLen = Math.min(normH.length(), normC.length());
                if (shared >= 6 && shared * 2 >= baseLen) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String normalizeCompactText(String raw) {
        if (raw == null) return "";
        return raw.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\p{Punct}，。、；：！？（）【】《》“”‘’·•—-]+", "");
    }

    private static int longestCommonSubstringLen(String a, String b) {
        if (a.isEmpty() || b.isEmpty()) return 0;
        int n = Math.min(a.length(), 160);
        int m = Math.min(b.length(), 160);
        int[] prev = new int[m + 1];
        int best = 0;
        for (int i = 1; i <= n; i++) {
            int[] curr = new int[m + 1];
            char ca = a.charAt(i - 1);
            for (int j = 1; j <= m; j++) {
                if (ca == b.charAt(j - 1)) {
                    curr[j] = prev[j - 1] + 1;
                    if (curr[j] > best) best = curr[j];
                }
            }
            prev = curr;
        }
        return best;
    }

    private static final java.util.regex.Pattern PLAIN_RESUME_HEADING = java.util.regex.Pattern.compile(
            "^[【\\[]?(个人简历|基本信息|个人资料|个人信息|求职意向|联系方式|联系信息|个人优势|个人总结|自我评价|核心优势|个人简介|职业概述|"
                    + "核心技能|专业技能|技能特长|技能清单|技术栈|擅长技能|"
                    + "项目经历|项目经验|核心项目|核心项目经历|代表项目|主要项目|"
                    + "工作经历|工作履历|职业经历|任职经历|实习经历|工作与实习经历|"
                    + "教育背景|教育经历|学历背景|校园经历|在校经历|"
                    + "荣誉奖项|获奖情况|荣誉证书|资格证书|专业证书|证书|语言能力|作品集|出版物|社会实践|培训经历|其他信息)[】\\]]?[:：]?$"
    );

    private static final java.util.regex.Pattern CONTACT_OR_META_SEGMENT = java.util.regex.Pattern.compile(
            "^(?:\\[已脱敏[^\\]]+]|(?:姓名|电话|手机|手机号|联系电话|联系方式|邮箱|电子邮箱|email|e-mail|微信|微信号|wechat|qq|性别|年龄|出生年月|现居|居住地|所在地|城市|意向城市|求职意向|期望职位|期望薪资|政治面貌|籍贯|到岗时间)\\s*[:：].*)$",
            java.util.regex.Pattern.CASE_INSENSITIVE
    );

    private static void appendPreservedMotherSections(
            StringBuilder out,
            String sanitizedResume,
            boolean hasSummary,
            boolean hasSkills,
            boolean hasProjects,
            LinkedHashMap<String, List<ResumeRewriteItemDto>> sectionRewrites
    ) {
        Set<String> consumedBuckets = new LinkedHashSet<>();
        if (isNonBlank(sanitizedResume)) {
            String[] rawLines = sanitizedResume.replace("\r\n", "\n").replace('\r', '\n').split("\n");
            record MotherSection(String title, boolean isH1, List<String> lines) {}
            List<MotherSection> sections = new ArrayList<>();
            String currentTitle = null;
            boolean currentIsH1 = false;
            List<String> currentLines = new ArrayList<>();
            boolean sawH2OrPlainHeading = false;

            for (String rawLine : rawLines) {
                String trimmed = rawLine.trim();
                if (trimmed.matches("^---+$")) {
                    continue;
                }
                boolean isH1Line = trimmed.startsWith("# ") && !trimmed.startsWith("##");
                String detectedHeading = detectMotherSectionHeading(trimmed);
                if (detectedHeading != null) {
                    if (!isH1Line) {
                        sawH2OrPlainHeading = true;
                    }
                    if (currentTitle != null || !currentLines.isEmpty()) {
                        sections.add(new MotherSection(currentTitle, currentIsH1, currentLines));
                    }
                    currentTitle = detectedHeading;
                    currentIsH1 = isH1Line;
                    currentLines = new ArrayList<>();
                    continue;
                }
                currentLines.add(rawLine);
            }
            if (currentTitle != null || !currentLines.isEmpty()) {
                sections.add(new MotherSection(currentTitle, currentIsH1, currentLines));
            }

            if (!sawH2OrPlainHeading) {
                List<String> cleanedPlain = new ArrayList<>();
                for (String rawLine : rawLines) {
                    String t = rawLine.trim();
                    if (t.isEmpty() || t.matches("^---+$")) continue;
                    if (t.startsWith("# ") && !t.startsWith("##")) continue;
                    if (t.contains("[投递前请补回") || isContactOrMetaLine(t)) continue;
                    cleanedPlain.add(t);
                }
                if (!cleanedPlain.isEmpty()) {
                    out.append("## 履历与教育背景\n\n");
                    for (String line : cleanedPlain) {
                        out.append(line).append("\n");
                    }
                    out.append("\n");
                }
            } else {
                for (MotherSection sec : sections) {
                    List<String> body = trimBlankEdges(sec.lines());
                    if (body.isEmpty()) continue;
                    if (shouldSkipMotherSection(sec.title(), sec.isH1(), body, hasSummary, hasSkills, hasProjects)) {
                        continue;
                    }
                    List<String> filteredBody = new ArrayList<>();
                    for (String line : body) {
                        String t = line.trim();
                        if (t.contains("[投递前请补回") || isContactOrMetaLine(t)) continue;
                        filteredBody.add(line);
                    }
                    if (filteredBody.isEmpty()) continue;

                    String bucketKey = resolveMatchingRewriteBucket(sec.title(), sectionRewrites, consumedBuckets);
                    List<ResumeRewriteItemDto> matchedRewrites = bucketKey != null
                            ? sectionRewrites.get(bucketKey)
                            : Collections.emptyList();
                    if (bucketKey != null) {
                        consumedBuckets.add(bucketKey);
                    }

                    if (isNonBlank(sec.title())) {
                        out.append("## ").append(sec.title().trim()).append("\n\n");
                    }
                    if (matchedRewrites.isEmpty()) {
                        for (String line : filteredBody) {
                            out.append(line.stripTrailing()).append("\n");
                        }
                        out.append("\n");
                    } else {
                        appendSectionBodyWithRewrites(out, filteredBody, matchedRewrites);
                    }
                }
            }
        }

        // 将未能合入已有母版章节的非项目类改写，以干净的正式简历板块输出，绝不静默丢弃
        if (sectionRewrites != null && !sectionRewrites.isEmpty()) {
            for (Map.Entry<String, List<ResumeRewriteItemDto>> entry : sectionRewrites.entrySet()) {
                if (consumedBuckets.contains(entry.getKey())) continue;
                List<ResumeRewriteItemDto> items = entry.getValue();
                if (items == null || items.isEmpty()) continue;
                out.append("## ").append(headingForRewriteBucket(entry.getKey())).append("\n\n");
                appendGroupedRewrites(out, items);
            }
        }
    }

    private static String resolveMatchingRewriteBucket(
            String sectionTitle,
            LinkedHashMap<String, List<ResumeRewriteItemDto>> sectionRewrites,
            Set<String> consumedBuckets
    ) {
        if (!isNonBlank(sectionTitle) || sectionRewrites == null || sectionRewrites.isEmpty()) {
            return null;
        }
        String canonical = classifyRewriteSection(sectionTitle);
        if (!"OTHER".equals(canonical) && sectionRewrites.containsKey(canonical) && !consumedBuckets.contains(canonical)) {
            return canonical;
        }
        String customKey = "CUSTOM:" + cleanRewriteSectionHeading(sectionTitle);
        if (sectionRewrites.containsKey(customKey) && !consumedBuckets.contains(customKey)) {
            return customKey;
        }
        return null;
    }

    private static void appendSectionBodyWithRewrites(
            StringBuilder out,
            List<String> body,
            List<ResumeRewriteItemDto> rewrites
    ) {
        Set<Integer> emitted = new LinkedHashSet<>();
        String bodyJoinedLower = String.join("\n", body).toLowerCase(Locale.ROOT);
        for (String line : body) {
            String trimmed = line.trim();
            int hitIdx = -1;
            for (int i = 0; i < rewrites.size(); i++) {
                if (emitted.contains(i)) continue;
                if (isHighlightCoveredByRewrites(trimmed, List.of(rewrites.get(i)))) {
                    hitIdx = i;
                    break;
                }
            }
            if (hitIdx >= 0) {
                emitted.add(hitIdx);
                String cleanRewrite = sanitizeTailoredResumeText(rewrites.get(hitIdx).getSuggestedRewrite());
                if (!cleanRewrite.isEmpty()) {
                    out.append("- ").append(cleanRewrite).append("\n");
                }
            } else {
                out.append(line.stripTrailing()).append("\n");
            }
        }
        for (int i = 0; i < rewrites.size(); i++) {
            if (emitted.contains(i)) continue;
            ResumeRewriteItemDto rw = rewrites.get(i);
            if (isNonBlank(rw.getProjectName())
                    && !bodyJoinedLower.contains(rw.getProjectName().trim().toLowerCase(Locale.ROOT))) {
                out.append("### ").append(rw.getProjectName().trim()).append("\n");
            }
            String cleanRewrite = sanitizeTailoredResumeText(rw.getSuggestedRewrite());
            if (!cleanRewrite.isEmpty()) {
                out.append("- ").append(cleanRewrite).append("\n");
            }
        }
        out.append("\n");
    }

    private static String detectMotherSectionHeading(String trimmedLine) {
        if (trimmedLine.isEmpty()) return null;
        if (trimmedLine.startsWith("# ") && !trimmedLine.startsWith("##")) {
            return trimmedLine.substring(2).trim();
        }
        if (trimmedLine.startsWith("## ") && !trimmedLine.startsWith("###")) {
            return trimmedLine.substring(3).trim();
        }
        if (trimmedLine.length() <= 16 && PLAIN_RESUME_HEADING.matcher(trimmedLine).matches()) {
            return trimmedLine.replaceAll("^[【\\[]|[】\\]]?[:：]?$", "").trim();
        }
        return null;
    }

    private static boolean shouldSkipMotherSection(
            String title,
            boolean isH1,
            List<String> body,
            boolean hasSummary,
            boolean hasSkills,
            boolean hasProjects
    ) {
        if (!isNonBlank(title)) {
            return true;
        }
        if (isPureContactOrMetaBlock(body)) {
            return true;
        }
        String norm = title.replaceAll("[\\s·•・()（）【】\\[\\]：:_-]+", "").toLowerCase(Locale.ROOT);
        if (norm.contains("个人简历") || norm.endsWith("简历") || norm.contains("已脱敏姓名")
                || norm.equals("基本信息") || norm.equals("个人资料") || norm.equals("个人信息")
                || norm.equals("基本资料") || norm.equals("个人概况")
                || norm.equals("求职意向") || norm.equals("联系方式") || norm.equals("联系信息")
                || norm.contains("母版已脱敏底稿") || norm.contains("请合并至对应履历位置")) {
            return true;
        }
        // 母版顶部一级标题（# 姓名 / # 候选人抬头）只承接个人抬头与联系方式，绝不降级成正文二级章节落在个人优势下方
        if (isH1) {
            return true;
        }
        if (hasSummary && (norm.contains("个人优势") || norm.contains("个人总结")
                || norm.contains("自我评价") || norm.contains("核心优势")
                || norm.contains("个人简介") || norm.contains("职业概述"))) {
            return true;
        }
        if (hasSkills && (norm.contains("核心技能") || norm.contains("专业技能")
                || norm.contains("技能特长") || norm.contains("技能清单")
                || norm.contains("技术栈") || norm.contains("擅长技能"))) {
            return true;
        }
        if (hasProjects && (norm.contains("项目经历") || norm.contains("项目经验")
                || norm.contains("核心项目") || norm.contains("代表项目") || norm.contains("主要项目"))) {
            return true;
        }
        return false;
    }

    private static boolean isPureContactOrMetaBlock(List<String> lines) {
        if (lines == null || lines.isEmpty()) return true;
        boolean sawNonBlank = false;
        for (String line : lines) {
            String trimmed = line != null ? line.trim() : "";
            if (trimmed.isEmpty() || trimmed.matches("^---+$")) continue;
            sawNonBlank = true;
            if (!isContactOrMetaLine(trimmed)) {
                return false;
            }
        }
        return sawNonBlank;
    }

    private static boolean isContactOrMetaLine(String rawLine) {
        if (!isNonBlank(rawLine)) return false;
        String cleaned = rawLine.trim()
                .replaceFirst("^[>\\-*•]+\\s*", "")
                .replace("**", "")
                .trim();
        if (cleaned.isEmpty()) return true;
        if (cleaned.contains("[投递前请补回")) return true;
        String[] parts = cleaned.split("\\s*[|｜]\\s*");
        boolean matchedAny = false;
        for (String part : parts) {
            String p = part.trim();
            if (p.isEmpty()) continue;
            if (!CONTACT_OR_META_SEGMENT.matcher(p).matches()) {
                return false;
            }
            matchedAny = true;
        }
        return matchedAny;
    }

    private static List<String> trimBlankEdges(List<String> lines) {
        int start = 0;
        int end = lines.size();
        while (start < end && lines.get(start).trim().isEmpty()) start++;
        while (end > start && lines.get(end - 1).trim().isEmpty()) end--;
        return start >= end ? Collections.emptyList() : lines.subList(start, end);
    }

    private static List<String> buildPrioritizedRealSkills(PreferenceProfileDto profile, ResumeTailorPackDto pack) {
        if (profile == null) return Collections.emptyList();
        LinkedHashMap<String, String> allReal = new LinkedHashMap<>();
        if (profile.getCoreSkills() != null) {
            for (String s : profile.getCoreSkills()) {
                if (isNonBlank(s)) allReal.putIfAbsent(s.trim().toLowerCase(Locale.ROOT), s.trim());
            }
        }
        if (profile.getBonusSkills() != null) {
            for (String s : profile.getBonusSkills()) {
                if (isNonBlank(s)) allReal.putIfAbsent(s.trim().toLowerCase(Locale.ROOT), s.trim());
            }
        }
        if (allReal.isEmpty()) return Collections.emptyList();

        List<String> prioritized = new ArrayList<>();
        Set<String> picked = new LinkedHashSet<>();
        if (pack != null && pack.getKeywordAlignments() != null) {
            for (ResumeKeywordAlignmentDto kw : pack.getKeywordAlignments()) {
                if (kw == null || "GAP".equalsIgnoreCase(kw.getStatus()) || !isNonBlank(kw.getKeyword())) {
                    continue;
                }
                String kwLower = kw.getKeyword().trim().toLowerCase(Locale.ROOT);
                for (Map.Entry<String, String> entry : allReal.entrySet()) {
                    if (!picked.contains(entry.getKey())
                            && (entry.getKey().equals(kwLower) || entry.getKey().contains(kwLower) || kwLower.contains(entry.getKey()))) {
                        prioritized.add(entry.getValue());
                        picked.add(entry.getKey());
                    }
                }
            }
        }
        for (Map.Entry<String, String> entry : allReal.entrySet()) {
            if (!picked.contains(entry.getKey())) {
                prioritized.add(entry.getValue());
            }
        }
        return prioritized;
    }

    private static List<Integer> findAnchoredRewriteIndexes(String projectName, List<ResumeRewriteItemDto> rewrites) {
        List<Integer> matched = new ArrayList<>();
        if (!isNonBlank(projectName) || rewrites == null || rewrites.isEmpty()) {
            return matched;
        }
        String normProj = projectName.trim().toLowerCase(Locale.ROOT);
        for (int i = 0; i < rewrites.size(); i++) {
            ResumeRewriteItemDto rw = rewrites.get(i);
            if (rw == null || !isNonBlank(rw.getSuggestedRewrite())) continue;
            String bucket = classifyRewriteSection(rw.getSection());
            if ("SUMMARY".equals(bucket) || "SKILLS".equals(bucket)
                    || "EDUCATION".equals(bucket) || "AWARDS".equals(bucket)) {
                continue;
            }
            String targetName = rw.getProjectName() != null ? rw.getProjectName().trim().toLowerCase(Locale.ROOT) : "";
            if (!targetName.isEmpty() && (targetName.equals(normProj) || targetName.contains(normProj) || normProj.contains(targetName))) {
                matched.add(i);
            }
        }
        return matched;
    }

    private static String escapeMdCell(String s) {
        if (s == null) return "";
        return s.replace("|", "\\|").replace("\r", " ").replace("\n", " ").trim();
    }

    private static List<EntryAngleDto> parseEntryAngles(JSONArray arr) {
        if (arr == null) return new ArrayList<>();
        List<EntryAngleDto> list = new ArrayList<>();
        for (int i = 0; i < arr.length() && list.size() < 4; i++) {
            JSONObject obj = arr.optJSONObject(i);
            if (obj == null) continue;
            String jdNeed = cleanStr(obj.optString("jdNeed", ""), 140);
            String cvProof = cleanStr(obj.optString("cvProof", ""), 180);
            String pitch = cleanStr(obj.optString("pitchAngle", ""), 180);
            if (jdNeed.isBlank() && cvProof.isBlank()) continue;
            list.add(EntryAngleDto.builder().jdNeed(jdNeed).cvProof(cvProof).pitchAngle(pitch).build());
        }
        return list;
    }

    public static String normalizeActionVerdict(String raw, ScoreAggregationResult agg, List<RedFlagDto> redFlags) {
        return resolveActionVerdict(raw, agg != null ? agg.getTotalScore() : null,
                agg != null && agg.isVetoTriggered(), countSourcedHighRiskFlags(redFlags) > 0);
    }

    static int countSourcedHighRiskFlags(List<RedFlagDto> flags) {
        if (flags == null) return 0;
        return (int) flags.stream().filter(flag -> flag != null
                && "HIGH".equalsIgnoreCase(flag.getSeverity())
                && WebSearchService.normalizeValidHttpUrl(flag.getSourceUrl()) != null).count();
    }

    static String resolveActionVerdict(String raw, Double score, boolean vetoTriggered, boolean hasSourcedHighRisk) {
        if (vetoTriggered) {
            return Phase3Models.VERDICT_SKIP;
        }
        String action = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
        if (!Phase3Models.VERDICT_GO.equals(action) && !Phase3Models.VERDICT_VERIFY.equals(action)
                && !Phase3Models.VERDICT_BACKUP.equals(action) && !Phase3Models.VERDICT_SKIP.equals(action)) {
            double total = score != null ? score : 0.0;
            action = total >= 80.0 ? Phase3Models.VERDICT_GO : total >= 68.0 ? Phase3Models.VERDICT_VERIFY
                    : total >= 56.0 ? Phase3Models.VERDICT_BACKUP : Phase3Models.VERDICT_SKIP;
        }
        return hasSourcedHighRisk && Phase3Models.VERDICT_GO.equals(action) ? Phase3Models.VERDICT_VERIFY : action;
    }

    public static String verdictLabel(String verdict) {
        if (verdict == null) return "待研判";
        return switch (verdict.trim().toUpperCase(Locale.ROOT)) {
            case Phase3Models.VERDICT_GO -> "优先立刻投";
            case Phase3Models.VERDICT_VERIFY -> "可投·先核实";
            case Phase3Models.VERDICT_BACKUP -> "保底备选";
            case Phase3Models.VERDICT_SKIP -> "建议跳过";
            default -> "待研判";
        };
    }

    private static String firstNonBlank(String a, String b) {
        if (a != null && !a.isBlank()) return a.trim();
        return b != null ? b.trim() : "";
    }

    private static List<String> readStringArray(JSONArray arr, int maxItems, int maxLen) {
        if (arr == null) return new ArrayList<>();
        List<String> list = new ArrayList<>();
        for (int i = 0; i < arr.length() && list.size() < maxItems; i++) {
            String s = cleanStr(arr.optString(i, ""), maxLen);
            if (!s.isBlank() && !list.contains(s)) {
                list.add(s);
            }
        }
        return list;
    }

    private static String normalizeConfidence(String raw, boolean scored) {
        if (!scored) return "UNKNOWN";
        if (raw == null) return "MEDIUM";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if ("HIGH".equals(u) || "MEDIUM".equals(u) || "LOW".equals(u)) return u;
        return "MEDIUM";
    }

    private static String normalizeSeverity(String raw) {
        if (raw == null) return "MEDIUM";
        String u = raw.trim().toUpperCase(Locale.ROOT);
        if ("HIGH".equals(u) || "MEDIUM".equals(u) || "LOW".equals(u)) return u;
        return "MEDIUM";
    }

    private static String extractCity(String location) {
        if (location == null || location.isBlank()) return "";
        String[] parts = location.trim().split("[·•・/|\\s,，-]+");
        return parts.length > 0 ? parts[0].replaceAll("市$", "").trim() : "";
    }

    private static String writeJson(Object obj) {
        try {
            return MAPPER.writeValueAsString(obj);
        } catch (Exception e) {
            return "{}";
        }
    }

    private static double clamp(double val, double min, double max) {
        if (Double.isNaN(val) || Double.isInfinite(val)) return min;
        return Math.max(min, Math.min(max, val));
    }

    private static String joinList(List<String> list) {
        if (list == null || list.isEmpty()) return "未填写";
        return String.join("、", list);
    }

    private static String formatTime(LocalDateTime dt) {
        return dt != null ? dt.format(DT_FMT) : "未知";
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String safe(String s) {
        return (s == null || s.isBlank()) ? "未标注" : s.trim();
    }

    private static String cleanStr(String s, int maxLen) {
        if (s == null) return "";
        String cleaned = s.replaceAll("[\\r\\n]+", " ").replaceAll("\\s{2,}", " ").trim();
        return truncate(cleaned, maxLen);
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen) + "...";
    }
}
