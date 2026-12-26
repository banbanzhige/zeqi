package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.M3DecisionModels;
import com.zeqi.application.scoring.dto.M3DecisionModels.*;
import com.zeqi.application.scoring.dto.Phase3Models.AiSignalsDto;
import com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto;
import com.zeqi.application.scoring.dto.Phase3Models.MarketSalaryBenchmarkDto;
import com.zeqi.application.scoring.dto.Phase3Models.ProsConsPayload;
import com.zeqi.application.scoring.dto.Phase3Models.RedFlagDto;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.DimensionScore;
import com.zeqi.application.scoring.dto.ScoringModels.JobChangeItemDto;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;

/**
 * M3（T-11）：单岗谈薪议价参考卡（0-Key 市场分位 + 有效时薪测算 + 可选 AI 话术）、
 * 「面试与 Offer」跨平台统一跟进工作台与多 Offer 横向决策对比服务。
 */
@Slf4j
@Service
@DependsOn("scoringSchemaInitializer")
public class OfferDecisionService {

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");
    private static final DateTimeFormatter INTEL_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final double WORK_WEEKS_PER_YEAR = 50.0;
    private static final ObjectMapper MAPPER = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private final JobIntelService jobIntelService;
    private final JobApplicationTrackerMapper trackerMapper;
    private final JobEvaluationMapper evaluationMapper;
    private final BossService bossService;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired(required = false)
    private AiService aiService;

    @Autowired(required = false)
    private ConfigService configService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private PlatformCommSyncService platformCommSyncService;

    private volatile AiDeepAnalysisService.LlmCaller llmCallerOverride;

    @Autowired
    public OfferDecisionService(
            JobIntelService jobIntelService,
            @Autowired(required = false) JobApplicationTrackerMapper trackerMapper,
            @Autowired(required = false) JobEvaluationMapper evaluationMapper,
            @Autowired(required = false) BossService bossService
    ) {
        this.jobIntelService = jobIntelService;
        this.trackerMapper = trackerMapper;
        this.evaluationMapper = evaluationMapper;
        this.bossService = bossService;
    }

    public void setAdapterRegistry(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    public void setPlatformCommSyncService(PlatformCommSyncService platformCommSyncService) {
        this.platformCommSyncService = platformCommSyncService;
    }

    public void setLlmCallerForTesting(AiDeepAnalysisService.LlmCaller caller) {
        this.llmCallerOverride = caller;
    }

    public boolean isAiConfigured() {
        if (llmCallerOverride != null) return true;
        if (configService == null) return false;
        return isNonBlank(configService.getConfigValue("BASE_URL"))
                && isNonBlank(configService.getConfigValue("API_KEY"))
                && isNonBlank(configService.getConfigValue("MODEL"));
    }

    private AiService.AiChatResult callLlm(String systemPrompt, String userPrompt, boolean expectJson) {
        String safeUserPrompt = ResumeSanitizer.sanitizeForExternalAi(userPrompt);
        if (llmCallerOverride != null) {
            return llmCallerOverride.call(systemPrompt, safeUserPrompt, expectJson, 90);
        }
        if (aiService == null) {
            throw new IllegalStateException("AI 服务未配置，请先在「设置 → AI 模型」中填写模型接口与密钥");
        }
        return aiService.sendChatCompletion(systemPrompt, safeUserPrompt, expectJson, 90);
    }

    // ==================== 1. 「面试与 Offer」跨平台统一跟进工作台 ====================

    public OfferWorkspaceResponse getOfferWorkspace(String stageFilter) {
        Map<String, Integer> stageCounts = new LinkedHashMap<>();
        for (String st : ApplicationTrackerService.VALID_STAGES) {
            stageCounts.put(st, 0);
        }

        // 1. 读取跨平台投后追踪记录（区分活跃与已主动移出的墓碑记录）
        Map<String, JobApplicationTrackerEntity> trackerByCompKey = new LinkedHashMap<>();
        Map<String, LocalDateTime> removedAtByCompKey = new HashMap<>();
        if (trackerMapper != null) {
            List<JobApplicationTrackerEntity> rows = trackerMapper.selectList(
                    new QueryWrapper<JobApplicationTrackerEntity>()
                            .orderByDesc("updated_at"));
            for (JobApplicationTrackerEntity row : rows) {
                if (row == null || !isNonBlank(row.getJobKey())) continue;
                String ck = ScoringModels.normalizePlatform(row.getPlatform()) + ":" + row.getJobKey();
                if (row.getRemovedAt() == null) {
                    trackerByCompKey.putIfAbsent(ck, row);
                } else {
                    removedAtByCompKey.merge(ck, row.getRemovedAt(),
                            (a, b) -> a.isAfter(b) ? a : b);
                }
            }
        }

        // 2. 读取所有已有“一手情报日志”的岗位（若未被主动移出，或在移出后又补充了新情报，则自动展示）
        Map<String, List<JobIntelLogDto>> intelByCompKey = jobIntelService != null
                ? jobIntelService.loadAllIntelGroupedByCompositeKey() : Collections.emptyMap();

        Set<String> allCompKeys = new LinkedHashSet<>();
        allCompKeys.addAll(trackerByCompKey.keySet());
        for (Map.Entry<String, List<JobIntelLogDto>> entry : intelByCompKey.entrySet()) {
            String ck = entry.getKey();
            if (trackerByCompKey.containsKey(ck)) continue;
            LocalDateTime removedAt = removedAtByCompKey.get(ck);
            if (removedAt != null) {
                String removedStr = removedAt.format(INTEL_TS_FMT);
                String latestIntelTs = entry.getValue().stream()
                        .map(l -> isNonBlank(l.getUpdatedAt()) ? l.getUpdatedAt() : l.getCreatedAt())
                        .filter(OfferDecisionService::isNonBlank)
                        .max(Comparator.naturalOrder())
                        .orElse("");
                if (latestIntelTs.compareTo(removedStr) <= 0) {
                    continue;
                }
            }
            allCompKeys.add(ck);
        }

        Map<String, PlatformCommSnapshotDto> commByCompKey = platformCommSyncService != null
                ? platformCommSyncService.loadLatestCommByCompositeKey() : Collections.emptyMap();
        List<PlatformCommSyncStateDto> commSyncStates = platformCommSyncService != null
                ? platformCommSyncService.loadSyncStates() : Collections.emptyList();
        List<PlatformCommSnapshotDto> pendingCommItems = platformCommSyncService != null
                ? platformCommSyncService.loadPendingInboxItems() : Collections.emptyList();
        int totalUnreadComm = commSyncStates.stream().mapToInt(PlatformCommSyncStateDto::getUnreadTotal).sum();

        if (allCompKeys.isEmpty()) {
            return OfferWorkspaceResponse.builder()
                    .stageCounts(stageCounts)
                    .items(Collections.emptyList())
                    .aiConfigured(isAiConfigured())
                    .totalUnreadCommCount(totalUnreadComm)
                    .commSyncStates(commSyncStates)
                    .pendingCommItems(pendingCommItems)
                    .build();
        }

        // 3. 批量加载涉及平台的岗位与评分快照
        Set<String> platforms = new LinkedHashSet<>();
        for (String ck : allCompKeys) {
            int sep = ck.indexOf(':');
            if (sep > 0) platforms.add(ck.substring(0, sep));
        }
        Map<String, BossJobDataEntity> jobsByCompKey = new HashMap<>();
        for (String p : platforms) {
            for (BossJobDataEntity j : MarketInsightService.deduplicateByJobKey(loadPlatformJobs(p))) {
                String jk = BossService.buildBossJobKey(j);
                if (!jk.isBlank()) jobsByCompKey.put(p + ":" + jk, j);
            }
        }
        Map<String, JobEvaluationEntity> bestEvalByCompKey = loadBestEvaluationsByCompKey(platforms);

        long defaultTrackId = resolveTrackId(null);
        List<OfferWorkspaceItemDto> allItems = new ArrayList<>();
        int intelEnriched = 0;

        for (String ck : allCompKeys) {
            int sep = ck.indexOf(':');
            String p = ck.substring(0, sep);
            String jobKey = ck.substring(sep + 1);
            JobApplicationTrackerEntity tr = trackerByCompKey.get(ck);
            BossJobDataEntity job = jobsByCompKey.get(ck);
            List<JobIntelLogDto> logs = intelByCompKey.getOrDefault(ck, Collections.emptyList());
            PlatformCommSnapshotDto latestComm = commByCompKey.get(ck);
            if (job == null && tr == null) continue;

            String stage = tr != null ? ApplicationTrackerService.normalizeStage(tr.getStage()) : null;
            if (stage != null) {
                stageCounts.merge(stage, 1, Integer::sum);
            }
            if (!logs.isEmpty()) intelEnriched++;

            JobEvaluationEntity eval = bestEvalByCompKey.get(ck);
            long trackId = eval != null && eval.getTrackId() != null ? eval.getTrackId()
                    : (tr != null && tr.getTrackId() != null ? tr.getTrackId() : defaultTrackId);
            StructuredIntelFactsDto mergedFacts = JobIntelService.mergeStructuredFacts(logs);
            CompensationMetrics comp = computeCompensation(job, mergedFacts);

            int redFlagCount = eval != null && isNonBlank(eval.getRedFlagsJson())
                    ? parseRedFlags(eval.getRedFlagsJson()).size() : 0;
            boolean hasUnapplied = JobIntelService.hasUnappliedIntel(logs,
                    eval != null && ScoringModels.STAGE_AI_DEEP.equals(eval.getEvalStage()) ? eval : null);
            ScoreDiffDto latestDiff = jobIntelService != null
                    ? jobIntelService.loadLatestScoreDiff(p, jobKey, trackId) : null;

            String updatedAt = tr != null && tr.getUpdatedAt() != null
                    ? tr.getUpdatedAt().format(TS_FMT)
                    : (!logs.isEmpty() ? logs.get(logs.size() - 1).getUpdatedAt() : null);

            String resumeSentStatus = tr != null ? ApplicationTrackerService.normalizeResumeSentStatus(tr.getResumeSentStatus()) : null;
            String resumeSentLabel = ApplicationTrackerService.resumeSentLabel(resumeSentStatus);
            com.zeqi.application.scoring.dto.Phase3Models.RejectionReviewDto rejectionReview =
                    tr != null ? ApplicationTrackerService.parseRejectionReview(tr.getRejectionReviewJson()) : null;
            ApplicationTrackerDto trackerDto = tr != null ? ApplicationTrackerDto.builder()
                    .id(tr.getId())
                    .platform(p)
                    .jobKey(jobKey)
                    .sourceRowId(job != null ? job.getId() : tr.getSourceRowId())
                    .companyName(job != null ? job.getCompanyName() : tr.getCompanyName())
                    .jobName(job != null ? job.getJobName() : tr.getJobName())
                    .salary(job != null && isNonBlank(job.getSalary())
                            ? job.getSalary()
                            : (latestComm != null && isNonBlank(latestComm.getSalaryText()) ? latestComm.getSalaryText() : null))
                    .stage(stage)
                    .stageLabel(ApplicationTrackerService.stageLabel(p, stage))
                    .resumeSentStatus(resumeSentStatus)
                    .resumeSentLabel(resumeSentLabel)
                    .interviewRound(tr.getInterviewRound())
                    .nextActionAt(tr.getNextActionAt())
                    .salaryNotes(tr.getSalaryNotes())
                    .userNotes(tr.getUserNotes())
                    .rejectionReview(rejectionReview)
                    .manualStageLocked(ApplicationTrackerService.isManualStageLocked(tr))
                    .stageUpdatedSource(tr.getStageUpdatedSource())
                    .appliedAt(tr.getAppliedAt())
                    .stageUpdatedAt(tr.getStageUpdatedAt())
                    .updatedAt(tr.getUpdatedAt())
                    .build() : null;

            allItems.add(OfferWorkspaceItemDto.builder()
                    .platform(p)
                    .platformLabel(ScoringModels.platformLabel(p))
                    .jobId(job != null ? job.getId() : (tr != null ? tr.getSourceRowId() : null))
                    .jobKey(jobKey)
                    .trackId(trackId)
                    .companyName(job != null ? job.getCompanyName() : (tr != null ? tr.getCompanyName() : ""))
                    .jobName(job != null ? job.getJobName() : (tr != null ? tr.getJobName() : ""))
                    .location(job != null ? job.getLocation() : "")
                    .listedSalary(job != null && isNonBlank(job.getSalary())
                            ? job.getSalary()
                            : (latestComm != null && isNonBlank(latestComm.getSalaryText()) ? latestComm.getSalaryText() : ""))
                    .stage(stage)
                    .stageLabel(stage != null ? ApplicationTrackerService.stageLabel(p, stage) : "已有情报（未入轨）")
                    .resumeSentStatus(resumeSentStatus)
                    .resumeSentLabel(resumeSentLabel)
                    .interviewRound(tr != null ? tr.getInterviewRound() : null)
                    .nextActionAt(tr != null ? tr.getNextActionAt() : null)
                    .salaryNotes(tr != null ? tr.getSalaryNotes() : null)
                    .userNotes(tr != null ? tr.getUserNotes() : null)
                    .tracked(tr != null)
                    .totalScore(eval != null ? eval.getTotalScore() : null)
                    .grade(eval != null ? eval.getGrade() : null)
                    .evalStage(eval != null ? eval.getEvalStage() : null)
                    .coverageRatio(eval != null ? eval.getCoverageRatio() : null)
                    .intelCount(logs.size())
                    .hasUnappliedIntel(hasUnapplied)
                    .redFlagCount(redFlagCount)
                    .latestDiff(latestDiff)
                    .annualCashMidWan(comp.annualCashMidWan())
                    .effectiveHourlyWageYuan(comp.effectiveHourlyWageYuan())
                    .compensationSource(comp.source())
                    .workScheduleLabel(comp.workScheduleLabel())
                    .updatedAt(updatedAt)
                    .externalUrl(latestComm != null && isNonBlank(latestComm.getExternalUrl())
                            ? latestComm.getExternalUrl()
                            : (job != null ? job.getJobUrl() : null))
                    .rejectionReview(rejectionReview)
                    .tracker(trackerDto)
                    .latestComm(latestComm)
                    .build());
        }

        // 按重要程度排序：Offer > 面试中/已约面 > 已沟通 > 已有情报 > 已投递 > 已结束（同阶段未读平台动态优先）
        allItems.sort(Comparator
                .comparingInt((OfferWorkspaceItemDto d) -> workspaceStageOrder(d.getStage(), d.getIntelCount()))
                .thenComparingInt(d -> d.getLatestComm() != null && d.getLatestComm().getUnreadCount() > 0 ? 0 : 1)
                .thenComparing(d -> d.getTotalScore() != null ? -d.getTotalScore() : 0.0)
                .thenComparing(d -> d.getUpdatedAt() != null ? d.getUpdatedAt() : "", Comparator.reverseOrder()));

        List<OfferWorkspaceItemDto> filtered = filterWorkspaceByStage(allItems, stageFilter);
        RejectionReviewSummaryDto rejectionSummary = buildRejectionReviewSummary(allItems);

        return OfferWorkspaceResponse.builder()
                .totalCount(allItems.size())
                .interviewingCount(stageCounts.getOrDefault(ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED, 0)
                        + stageCounts.getOrDefault(ApplicationTrackerService.STAGE_INTERVIEWING, 0))
                .offerCount(stageCounts.getOrDefault(ApplicationTrackerService.STAGE_OFFER, 0))
                .repliedCount(stageCounts.getOrDefault(ApplicationTrackerService.STAGE_REPLIED, 0))
                .rejectedCount(stageCounts.getOrDefault(ApplicationTrackerService.STAGE_REJECTED, 0))
                .intelEnrichedCount(intelEnriched)
                .rejectionSummary(rejectionSummary)
                .stageCounts(stageCounts)
                .items(filtered)
                .aiConfigured(isAiConfigured())
                .totalUnreadCommCount(totalUnreadComm)
                .commSyncStates(commSyncStates)
                .pendingCommItems(pendingCommItems)
                .build();
    }

    /**
     * 0-Key 纯本地聚合「未通过」岗位的止步轮次、高频失利归因与历次被问倒问题摘录。
     */
    public static RejectionReviewSummaryDto buildRejectionReviewSummary(List<OfferWorkspaceItemDto> allItems) {
        if (allItems == null || allItems.isEmpty()) {
            return RejectionReviewSummaryDto.builder().build();
        }
        int totalRejected = 0;
        int reviewedCount = 0;
        Map<String, Integer> roundCounts = new LinkedHashMap<>();
        Map<String, Integer> reasonCountsRaw = new HashMap<>();
        List<RejectionQuestionDigestDto> digests = new ArrayList<>();

        for (OfferWorkspaceItemDto item : allItems) {
            if (item == null || !ApplicationTrackerService.STAGE_REJECTED.equals(item.getStage())) {
                continue;
            }
            totalRejected++;
            var review = item.getRejectionReview();
            boolean hasStructured = review != null && review.hasContent();
            boolean hasNotes = isNonBlank(item.getUserNotes());
            if (hasStructured || hasNotes) {
                reviewedCount++;
            }
            if (review != null) {
                String roundLabel = isNonBlank(review.getStoppedRoundLabel())
                        ? review.getStoppedRoundLabel()
                        : ApplicationTrackerService.stoppedRoundLabel(review.getStoppedRound());
                if (isNonBlank(roundLabel)) {
                    roundCounts.merge(roundLabel, 1, Integer::sum);
                }
                if (review.getReasonTags() != null) {
                    for (String tag : review.getReasonTags()) {
                        if (isNonBlank(tag)) {
                            reasonCountsRaw.merge(tag.trim(), 1, Integer::sum);
                        }
                    }
                }
                if (isNonBlank(review.getStumbledQuestions()) || isNonBlank(review.getReflectionSummary())) {
                    digests.add(RejectionQuestionDigestDto.builder()
                            .platform(item.getPlatform())
                            .jobId(item.getJobId())
                            .jobKey(item.getJobKey())
                            .companyName(safe(item.getCompanyName()))
                            .jobName(safe(item.getJobName()))
                            .stoppedRoundLabel(roundLabel)
                            .questions(safe(review.getStumbledQuestions()))
                            .reflection(safe(review.getReflectionSummary()))
                            .updatedAt(isNonBlank(review.getUpdatedAt()) ? review.getUpdatedAt() : item.getUpdatedAt())
                            .build());
                }
            }
        }

        Map<String, Integer> sortedReasons = new LinkedHashMap<>();
        reasonCountsRaw.entrySet().stream()
                .sorted((a, b) -> {
                    int cmp = Integer.compare(b.getValue(), a.getValue());
                    return cmp != 0 ? cmp : a.getKey().compareTo(b.getKey());
                })
                .limit(12)
                .forEach(e -> sortedReasons.put(e.getKey(), e.getValue()));

        digests.sort((a, b) -> safe(b.getUpdatedAt()).compareTo(safe(a.getUpdatedAt())));
        if (digests.size() > 20) {
            digests = new ArrayList<>(digests.subList(0, 20));
        }

        return RejectionReviewSummaryDto.builder()
                .totalRejected(totalRejected)
                .reviewedCount(reviewedCount)
                .stoppedRoundCounts(roundCounts)
                .reasonTagCounts(sortedReasons)
                .recentDigests(digests)
                .build();
    }

    /**
     * 可选 AI 跨岗提炼「面试未通过」共性短板与下轮改进清单（脱敏外发，严格基于用户真实记录，绝不编造经历）。
     */
    public AiRejectionInsightDto generateAiRejectionInsight(Long trackId) {
        if (!isAiConfigured()) {
            throw new IllegalStateException("尚未配置可用的 AI 模型，请先前往「设置 → AI 模型」完成配置（0-Key 复盘记录与错题本导出已可独立使用）");
        }
        OfferWorkspaceResponse workspace = getOfferWorkspace(ApplicationTrackerService.STAGE_REJECTED);
        List<OfferWorkspaceItemDto> rejectedItems = workspace.getItems() == null
                ? Collections.emptyList()
                : workspace.getItems().stream()
                .filter(it -> trackId == null || trackId <= 0 || Objects.equals(trackId, it.getTrackId()))
                .filter(it -> (it.getRejectionReview() != null && it.getRejectionReview().hasContent())
                        || isNonBlank(it.getUserNotes()))
                .limit(20)
                .toList();

        if (rejectedItems.isEmpty()) {
            throw new IllegalArgumentException("当前尚未记录任何「未通过」岗位的复盘内容或笔记，请先在至少 1 个未通过岗位中填写复盘后再使用 AI 提炼");
        }

        StringBuilder userPrompt = new StringBuilder();
        userPrompt.append("### 求职者近期未通过岗位的真实复盘记录（共 ").append(rejectedItems.size()).append(" 份，均已本地脱敏）\n\n");
        int idx = 1;
        for (OfferWorkspaceItemDto item : rejectedItems) {
            var rv = item.getRejectionReview();
            userPrompt.append(idx++).append(". 岗位：").append(safe(item.getJobName()))
                    .append("（平台：").append(safe(item.getPlatformLabel())).append("）");
            if (isNonBlank(item.getListedSalary())) {
                userPrompt.append(" | 挂牌薪资：").append(item.getListedSalary());
            }
            userPrompt.append("\n");
            if (rv != null) {
                if (isNonBlank(rv.getStoppedRoundLabel())) {
                    userPrompt.append("   - 止步轮次：").append(rv.getStoppedRoundLabel()).append("\n");
                }
                if (rv.getReasonTags() != null && !rv.getReasonTags().isEmpty()) {
                    userPrompt.append("   - 失利归因标签：").append(String.join("、", rv.getReasonTags())).append("\n");
                }
                if (isNonBlank(rv.getStumbledQuestions())) {
                    userPrompt.append("   - 被问倒/卡壳问题：").append(cleanStr(rv.getStumbledQuestions(), 400)).append("\n");
                }
                if (isNonBlank(rv.getReflectionSummary())) {
                    userPrompt.append("   - 个人复盘与反思：").append(cleanStr(rv.getReflectionSummary(), 400)).append("\n");
                }
            }
            if (isNonBlank(item.getUserNotes())) {
                userPrompt.append("   - 面试备忘笔记：").append(cleanStr(item.getUserNotes(), 300)).append("\n");
            }
            userPrompt.append("\n");
        }

        String sysPrompt = """
                你是「择栖 ZeQi」的冷静、务实、全行业通用的求职复盘教练。
                请仅基于用户提供的真实未通过复盘记录，帮助求职者客观提炼共性失利模式与可执行改进计划，不要安慰套话、不要制造焦虑、严禁编造记录里未出现的面试题或经历。

                请严格只返回一个合法 JSON 对象（不要输出 Markdown 代码块标记或多余说明）：
                {
                  "executiveSummary": "1~2 句总评，直指当前最影响通过率的 1~2 个关键瓶颈(<=180字)",
                  "commonPatterns": [
                    "从多份记录中提炼出的共性失利规律(<=120字，最多4条)"
                  ],
                  "priorityActions": [
                    "下周立刻可执行的补强行动建议(<=140字，最多5条)"
                  ],
                  "questionDrills": [
                    "基于记录里卡壳问题整理出的针对性演练/准备要点(<=160字，最多5条)"
                  ]
                }
                """;

        AiService.AiChatResult res = callLlm(sysPrompt, userPrompt.toString(), true);
        JSONObject root = parseJsonLenient(res != null ? res.content() : "");
        return AiRejectionInsightDto.builder()
                .sampleCount(rejectedItems.size())
                .executiveSummary(cleanStr(root.optString("executiveSummary", ""), 260))
                .commonPatterns(readStringList(root.optJSONArray("commonPatterns"), 4, 160))
                .priorityActions(readStringList(root.optJSONArray("priorityActions"), 5, 180))
                .questionDrills(readStringList(root.optJSONArray("questionDrills"), 5, 200))
                .modelUsed(res != null ? safe(res.modelUsed()) : "")
                .generatedAt(LocalDateTime.now().format(TS_FMT))
                .build();
    }

    public record CandidateSearchResult(List<Map<String, Object>> items, int removedCount) {}

    public List<Map<String, Object>> searchCandidateJobs(String keyword, int limit) {
        return searchCandidateJobsWithMeta(keyword, limit, false).items();
    }

    public List<Map<String, Object>> searchCandidateJobs(String keyword, int limit, boolean onlyRemoved) {
        return searchCandidateJobsWithMeta(keyword, limit, onlyRemoved).items();
    }

    public CandidateSearchResult searchCandidateJobsWithMeta(String keyword, int limit, boolean onlyRemoved) {
        int safeLimit = Math.max(5, Math.min(40, limit));
        String kw = keyword != null ? keyword.trim().toLowerCase(Locale.ROOT) : "";
        List<String> platforms = adapterRegistry != null
                ? adapterRegistry.listAllAdapters().stream().map(PlatformJobAdapter::platform).toList()
                : List.of(ScoringModels.PLATFORM_BOSS);
        Map<String, JobEvaluationEntity> bestEvals = loadBestEvaluationsByCompKey(new LinkedHashSet<>(platforms));
        Map<String, Boolean> joinedByKey = new HashMap<>();
        Map<String, LocalDateTime> removedAtByKey = new HashMap<>();
        if (trackerMapper != null) {
            for (JobApplicationTrackerEntity row : trackerMapper.selectList(new QueryWrapper<>())) {
                String compKey = ScoringModels.normalizePlatform(row.getPlatform()) + ":" + row.getJobKey();
                boolean active = row.getRemovedAt() == null;
                joinedByKey.put(compKey, active);
                if (!active) {
                    removedAtByKey.merge(compKey, row.getRemovedAt(),
                            (a, b) -> a.isAfter(b) ? a : b);
                }
            }
        }

        int removedCount = 0;
        List<Map<String, Object>> candidates = new ArrayList<>();
        for (String p : platforms) {
            for (BossJobDataEntity job : MarketInsightService.deduplicateByJobKey(loadPlatformJobs(p))) {
                if (job == null || job.getId() == null) continue;
                String jk = BossService.buildBossJobKey(job);
                String compKey = p + ":" + jk;
                Boolean joined = joinedByKey.get(compKey);
                String trackingStatus = joined == null ? null : joined ? "ACTIVE" : "REMOVED";
                boolean removed = "REMOVED".equals(trackingStatus);
                if (!removed && (onlyRemoved || BossService.isUserIgnored(job))) continue;
                if (removed) removedCount++;
                if (!kw.isEmpty()) {
                    String hay = (safe(job.getCompanyName()) + " " + safe(job.getJobName()) + " " + safe(job.getLocation()))
                            .toLowerCase(Locale.ROOT);
                    if (!hay.contains(kw)) continue;
                }
                JobEvaluationEntity eval = bestEvals.get(compKey);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("platform", p);
                item.put("platformLabel", ScoringModels.platformLabel(p));
                item.put("jobId", job.getId());
                item.put("jobKey", jk);
                item.put("companyName", safe(job.getCompanyName()));
                item.put("jobName", safe(job.getJobName()));
                item.put("salary", safe(job.getSalary()));
                item.put("location", safe(job.getLocation()));
                item.put("deliveryStatus", safe(job.getDeliveryStatus()));
                item.put("totalScore", eval != null ? eval.getTotalScore() : null);
                item.put("grade", eval != null ? eval.getGrade() : null);
                item.put("trackId", eval != null ? eval.getTrackId() : resolveTrackId(null));
                item.put("trackingStatus", trackingStatus);
                LocalDateTime removedAt = removedAtByKey.get(compKey);
                if (removedAt != null && "REMOVED".equals(trackingStatus)) {
                    item.put("removedAt", removedAt.format(INTEL_TS_FMT));
                }
                candidates.add(item);
            }
        }
        if (onlyRemoved) {
            candidates.sort((a, b) -> {
                String ra = (String) a.get("removedAt");
                String rb = (String) b.get("removedAt");
                if (ra == null && rb == null) return 0;
                if (ra == null) return 1;
                if (rb == null) return -1;
                return rb.compareTo(ra);
            });
        } else {
            candidates.sort((a, b) -> {
                Double sa = (Double) a.get("totalScore");
                Double sb = (Double) b.get("totalScore");
                if (sa == null && sb == null) return 0;
                if (sa == null) return 1;
                if (sb == null) return -1;
                return Double.compare(sb, sa);
            });
        }
        List<Map<String, Object>> page = candidates.size() > safeLimit ? candidates.subList(0, safeLimit) : candidates;
        return new CandidateSearchResult(page, removedCount);
    }

    /**
     * 将岗位从「面试与 Offer」工作台移出：
     * - purgeIntel = false：仅移出跟进列表（写入/更新 removed_at 墓碑），保留原岗位与已记录的一手情报档案；
     * - purgeIntel = true：永久清空该岗的跟进笔记与全部一手情报记录（同样不删原始平台岗位库）。
     */
    public Map<String, Object> removeFromWorkspace(String platform, Long jobId, boolean purgeIntel) {
        if (jobId == null) {
            throw new IllegalArgumentException("请提供有效的岗位 ID");
        }
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = loadPlatformJobById(p, jobId);
        int purgedIntelCount = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                () -> trackerMapper.update(null, new UpdateWrapper<JobApplicationTrackerEntity>().setSql("id = id").apply("1 = 0")),
                () -> {
                    String jobKey = job != null ? BossService.buildBossJobKey(job) : null;
                    var query = new QueryWrapper<JobApplicationTrackerEntity>().eq("platform", p);
                    JobApplicationTrackerEntity existing = trackerMapper.selectOne(isNonBlank(jobKey)
                            ? query.eq("job_key", jobKey) : query.eq("source_row_id", jobId).last("LIMIT 1"));
                    if (!isNonBlank(jobKey) && existing != null) jobKey = existing.getJobKey();
                    if (!isNonBlank(jobKey)) {
                        throw new IllegalArgumentException("未找到对应" + ScoringModels.platformLabel(p) + "跟进岗位（ID=" + jobId + "）");
                    }

                    LocalDateTime now = LocalDateTime.now();
                    markWorkspaceRemoved(p, jobKey, job, existing, now, purgeIntel);
                    if (!purgeIntel || jobIntelService == null) return 0;
                    JobIntelService.DeletedIntel deleted = jobIntelService.deleteIntelInCurrentTransaction(p, jobKey);
                    jobIntelService.cleanImagesAfterCommit(deleted.images());
                    return deleted.count();
                });

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("removed", true);
        result.put("purgeIntel", purgeIntel);
        result.put("purgedIntelCount", purgedIntelCount);
        result.put("message", purgeIntel
                ? (purgedIntelCount > 0
                        ? "已永久清除跟进记录及 " + purgedIntelCount + " 条一手情报（原平台岗位库不受影响）"
                        : "已永久清除该岗跟进记录（原平台岗位库不受影响）")
                : "已移出跟进列表（原岗位与情报档案已保留，可随时重新加入）");
        return result;
    }

    private void markWorkspaceRemoved(String platform, String jobKey, BossJobDataEntity job,
                                      JobApplicationTrackerEntity existing, LocalDateTime now, boolean purgeIntel) {
        if (existing != null) {
            var update = new UpdateWrapper<JobApplicationTrackerEntity>().eq("id", existing.getId())
                    .set("removed_at", now).set("updated_at", now);
            if (purgeIntel) {
                update.set("interview_round", null).set("next_action_at", null).set("salary_notes", null).set("user_notes", null);
            }
            trackerMapper.update(null, update);
            return;
        }
        var tombstone = new JobApplicationTrackerEntity();
        tombstone.setPlatform(platform);
        tombstone.setJobKey(jobKey);
        tombstone.setSourceRowId(job.getId());
        tombstone.setCompanyName(job.getCompanyName());
        tombstone.setJobName(job.getJobName());
        tombstone.setStage(ApplicationTrackerService.STAGE_WITHDRAWN);
        tombstone.setAppliedAt(now);
        tombstone.setStageUpdatedAt(now);
        tombstone.setRemovedAt(now);
        tombstone.setCreatedAt(now);
        tombstone.setUpdatedAt(now);
        trackerMapper.insert(tombstone);
    }

    // ==================== 2. 单岗谈薪议价参考卡（0-Key + 可选 AI） ====================

    public NegotiationCardDto buildNegotiationCard(String platform, Long jobId, Long requestedTrackId) {
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = loadPlatformJobById(p, jobId);
        if (job == null) {
            throw new IllegalArgumentException("未找到对应" + ScoringModels.platformLabel(p) + "岗位（ID=" + jobId + "）");
        }
        String jobKey = BossService.buildBossJobKey(job);
        long trackId = resolveTrackId(requestedTrackId);

        List<JobIntelLogDto> logs = jobIntelService != null ? jobIntelService.listIntelLogs(p, jobKey) : Collections.emptyList();
        StructuredIntelFactsDto mergedFacts = JobIntelService.mergeStructuredFacts(logs);
        CompensationMetrics comp = computeCompensation(job, mergedFacts);
        MarketSalaryBenchmarkDto benchmark = computeCrossPlatformBenchmark(job);
        String posLabel = resolveMarketPositionLabel(comp.monthlySalaryK(), benchmark);

        List<JobChangeItemDto> recentChanges = jobChangeLogService != null
                ? jobChangeLogService.loadChangesForJob(p, jobKey, 6) : Collections.emptyList();

        JobEvaluationEntity aiEval = findEvaluation(p, jobKey, ScoringModels.STAGE_AI_DEEP, trackId);
        String aiAnchor = null;
        if (aiEval != null && isNonBlank(aiEval.getSignalsJson())) {
            AiSignalsDto sig = AiDeepAnalysisService.parseSignals(aiEval.getSignalsJson());
            if (sig != null && isNonBlank(sig.getNegotiationAnchor())) {
                aiAnchor = sig.getNegotiationAnchor();
            }
        }

        PreferenceProfileDto profile = loadProfileForTrack(trackId);
        List<String> tips = buildDeterministicNegotiationTips(comp, benchmark, profile, recentChanges);

        return NegotiationCardDto.builder()
                .platform(p)
                .jobId(job.getId())
                .jobKey(jobKey)
                .companyName(job.getCompanyName())
                .jobName(job.getJobName())
                .listedSalary(job.getSalary())
                .compensationSource(comp.source())
                .confirmedFacts(mergedFacts)
                .marketBenchmark(benchmark)
                .marketPositionLabel(posLabel)
                .monthlySalaryK(comp.monthlySalaryK())
                .salaryMonths(comp.salaryMonths())
                .annualBonusK(comp.annualBonusK())
                .probationDiscountPct(comp.probationDiscountPct())
                .probationMonths(comp.probationMonths())
                .annualCashLowWan(comp.annualCashLowWan())
                .annualCashMidWan(comp.annualCashMidWan())
                .annualCashHighWan(comp.annualCashHighWan())
                .workSchedule(comp.workSchedule())
                .workScheduleLabel(comp.workScheduleLabel())
                .weeklyWorkHours(comp.weeklyWorkHours())
                .commuteMinutesOneWay(comp.commuteMinutesOneWay())
                .effectiveWeeklyHours(comp.effectiveWeeklyHours())
                .effectiveHourlyWageYuan(comp.effectiveHourlyWageYuan())
                .workOnlyHourlyWageYuan(comp.workOnlyHourlyWageYuan())
                .negotiationTips(tips)
                .aiNegotiationAnchor(aiAnchor)
                .aiConfigured(isAiConfigured())
                .build();
    }

    public AiNegotiationAdviceDto generateAiNegotiationAdvice(String platform, Long jobId, Long requestedTrackId) {
        if (!isAiConfigured()) {
            throw new IllegalStateException("尚未配置 AI 模型，请先在「设置」填写接口后再生成 AI 谈薪策略（本地 0-Key 时薪与市场水位已可用）");
        }
        NegotiationCardDto card = buildNegotiationCard(platform, jobId, requestedTrackId);
        String p = ScoringModels.normalizePlatform(platform);
        BossJobDataEntity job = loadPlatformJobById(p, jobId);
        long trackId = resolveTrackId(requestedTrackId);
        PreferenceProfileDto profile = loadProfileForTrack(trackId);
        JobIntelService.SanitizedIntelContext intelCtx = jobIntelService != null
                ? jobIntelService.buildSanitizedIntelContext(p, card.getJobKey())
                : JobIntelService.SanitizedIntelContext.empty();

        String systemPrompt = """
                你是择栖（ZeQi）的务实谈薪与入职参谋。请严格基于下方提供的本地市场水位、折算有效时薪、求职者脱敏期望与一手情报，给出克制、可落地的谈薪策略，严禁编造任何未给出的市场数据或公司政策。
                只返回一个合法 JSON 对象（不要 Markdown 代码块）：
                {
                  "suggestedQuoteRange": "建议首轮/终面报价区间与理由（<=100字）",
                  "bottomLine": "可接受底线与触发放弃条件（<=90字）",
                  "alternativeTerms": ["除底薪外可争取的替代条款1（如试用期不打折/签字费/职级/年终写进Offer）", "条款2", "条款3"],
                  "riskChecklist": ["签Offer前必须白纸黑字核实的关键项1", "关键项2", "关键项3"],
                  "scriptSummary": "一段可直接参考的礼貌专业谈薪沟通话术（<=220字）"
                }
                """;

        StringBuilder user = new StringBuilder();
        user.append("- 目标岗位：").append(safe(card.getJobName())).append(" @ ").append(safe(card.getCompanyName())).append("\n");
        user.append("- 挂牌薪资：").append(safe(card.getListedSalary())).append(" | 口径：").append(card.getCompensationSource()).append("\n");
        if (card.getMonthlySalaryK() != null) {
            user.append("- 测算现金包：月薪 ").append(card.getMonthlySalaryK()).append("K × ")
                    .append(card.getSalaryMonths()).append("薪");
            if (card.getAnnualBonusK() != null && card.getAnnualBonusK() > 0) {
                user.append(" + 年终/补贴 ").append(card.getAnnualBonusK()).append("K");
            }
            user.append(" ≈ ").append(card.getAnnualCashMidWan()).append(" 万/年（保守 ")
                    .append(card.getAnnualCashLowWan()).append(" 万）\n");
        }
        if (card.getEffectiveHourlyWageYuan() != null) {
            user.append("- 折算有效时薪：").append(card.getEffectiveHourlyWageYuan()).append(" 元/小时（")
                    .append(card.getWorkScheduleLabel()).append("，单程通勤 ")
                    .append(card.getCommuteMinutesOneWay() != null ? card.getCommuteMinutesOneWay() : 0).append(" 分钟）\n");
        }
        if (card.getMarketBenchmark() != null) {
            user.append("- 本地市场水位：").append(card.getMarketBenchmark().getSummary())
                    .append("（").append(safe(card.getMarketPositionLabel())).append("）\n");
        }
        if (profile != null) {
            user.append("- 求职者期望区间：")
                    .append(profile.getExpectedSalaryMinK() != null ? profile.getExpectedSalaryMinK() + "K" : "不限")
                    .append(" ~ ")
                    .append(profile.getExpectedSalaryMaxK() != null ? profile.getExpectedSalaryMaxK() + "K" : "不限")
                    .append("，硬底线：").append(profile.getHardFloorSalaryK() != null ? profile.getHardFloorSalaryK() + "K" : "未设").append("\n");
            if (profile.getCoreSkills() != null && !profile.getCoreSkills().isEmpty()) {
                user.append("- 核心优势技能：").append(ResumeSanitizer.sanitizeForExternalAi(String.join("、", profile.getCoreSkills()))).append("\n");
            }
        }
        if (job != null && isNonBlank(job.getLocation())) {
            user.append("- 城市/行业：").append(safe(job.getLocation())).append(" / ").append(safe(job.getIndustry())).append("\n");
        }
        if (!card.getNegotiationTips().isEmpty()) {
            user.append("- 系统已识别提醒：").append(String.join("；", card.getNegotiationTips())).append("\n");
        }
        JobApplicationTrackerEntity tracker = findTracker(p, card.getJobKey());
        if (tracker != null) {
            if (isNonBlank(tracker.getSalaryNotes())) {
                user.append("- 投后薪资备注（已脱敏）：")
                        .append(ResumeSanitizer.sanitizeForExternalAi(tracker.getSalaryNotes().trim())).append("\n");
            }
            if (isNonBlank(tracker.getUserNotes())) {
                user.append("- 投后人工笔记（已脱敏）：")
                        .append(ResumeSanitizer.sanitizeForExternalAi(tracker.getUserNotes().trim())).append("\n");
            }
        }
        if (intelCtx.logCount() > 0 && isNonBlank(intelCtx.promptBlock())) {
            user.append("\n### 已核实一手情报（已脱敏）\n").append(intelCtx.promptBlock()).append("\n");
        }

        AiService.AiChatResult res = callLlm(systemPrompt, ResumeSanitizer.sanitizeForExternalAi(user.toString()), true);
        JSONObject root = parseJsonLenient(res.content());
        return AiNegotiationAdviceDto.builder()
                .suggestedQuoteRange(cleanStr(root.optString("suggestedQuoteRange", ""), 180))
                .bottomLine(cleanStr(root.optString("bottomLine", ""), 160))
                .alternativeTerms(readStringList(root.optJSONArray("alternativeTerms"), 5, 120))
                .riskChecklist(readStringList(root.optJSONArray("riskChecklist"), 5, 120))
                .scriptSummary(cleanStr(root.optString("scriptSummary", ""), 360))
                .generatedAt(LocalDateTime.now().format(TS_FMT))
                .modelUsed(res.modelUsed())
                .build();
    }

    // ==================== 3. 多 Offer / 意向岗横向对比决策台 ====================

    public OfferCompareResponse compareOffers(OfferCompareRequest req) {
        if (req == null || req.getItems() == null || req.getItems().isEmpty()) {
            throw new IllegalArgumentException("请至少选择 1 个岗位进行对比（建议 2 个及以上）");
        }

        String focusMode = M3DecisionModels.normalizeFocusMode(req.getFocusMode());
        List<OfferCompareItemDto> items = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();

        for (OfferJobRef ref : req.getItems()) {
            if (ref == null || ref.getJobId() == null) continue;
            String p = ScoringModels.normalizePlatform(ref.getPlatform());
            String compId = p + ":" + ref.getJobId();

            BossJobDataEntity job = loadPlatformJobById(p, ref.getJobId());
            if (job == null) continue;
            String jobKey = BossService.buildBossJobKey(job);
            if (jobKey.isBlank() || !seen.add(p + ":" + jobKey)) continue;
            long trackId = resolveTrackId(ref.getTrackId());

            JobEvaluationEntity eval = findBestEvaluationForJob(p, jobKey, trackId);
            Map<String, DimensionScore> dims = eval != null
                    ? PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson())
                    : Collections.emptyMap();
            int scoredCount = (int) dims.values().stream()
                    .filter(d -> d != null && ScoringModels.STATUS_SCORED.equals(d.getStatus()) && d.getScore() != null)
                    .count();

            List<JobIntelLogDto> logs = jobIntelService != null ? jobIntelService.listIntelLogs(p, jobKey) : Collections.emptyList();
            StructuredIntelFactsDto facts = JobIntelService.mergeStructuredFacts(logs);
            CompensationMetrics comp = computeCompensation(job, facts);
            MarketSalaryBenchmarkDto benchmark = computeCrossPlatformBenchmark(job);
            String posLabel = resolveMarketPositionLabel(comp.monthlySalaryK(), benchmark);

            JobApplicationTrackerEntity tr = trackerMapper != null
                    ? trackerMapper.selectOne(new QueryWrapper<JobApplicationTrackerEntity>()
                    .eq("platform", p).eq("job_key", jobKey).isNull("removed_at"))
                    : null;
            String stage = tr != null ? ApplicationTrackerService.normalizeStage(tr.getStage()) : null;

            ProsConsPayload pc = eval != null && isNonBlank(eval.getProsConsJson())
                    ? parseProsCons(eval.getProsConsJson()) : null;
            List<RedFlagDto> redFlags = eval != null && isNonBlank(eval.getRedFlagsJson())
                    ? parseRedFlags(eval.getRedFlagsJson()) : Collections.emptyList();
            ScoreDiffDto latestDiff = jobIntelService != null
                    ? jobIntelService.loadLatestScoreDiff(p, jobKey, trackId) : null;

            String probationSummary = comp.probationDiscountPct() != null
                    ? (comp.probationDiscountPct() >= 100
                    ? "试用期不打折" + (comp.probationMonths() != null ? "（" + comp.probationMonths() + "个月）" : "")
                    : "试用期 " + comp.probationDiscountPct() + "%" + (comp.probationMonths() != null ? "（" + comp.probationMonths() + "个月）" : ""))
                    : "待核实";

            items.add(OfferCompareItemDto.builder()
                    .compositeId(compId)
                    .platform(p)
                    .platformLabel(ScoringModels.platformLabel(p))
                    .jobId(job.getId())
                    .jobKey(jobKey)
                    .trackId(trackId)
                    .companyName(job.getCompanyName())
                    .jobName(job.getJobName())
                    .location(job.getLocation())
                    .stage(stage)
                    .stageLabel(stage != null ? ApplicationTrackerService.stageLabel(stage) : "未入轨")
                    .listedSalary(job.getSalary())
                    .totalScore(eval != null ? eval.getTotalScore() : null)
                    .grade(eval != null ? eval.getGrade() : null)
                    .evalStage(eval != null ? eval.getEvalStage() : null)
                    .coverageRatio(eval != null ? eval.getCoverageRatio() : null)
                    .scoredCount(scoredCount)
                    .totalDimensionCount(ScoringModels.ALL_DIMENSION_KEYS.size())
                    .riskPenalty(eval != null ? eval.getRiskPenalty() : null)
                    .dimensions(dims)
                    .annualCashLowWan(comp.annualCashLowWan())
                    .annualCashMidWan(comp.annualCashMidWan())
                    .effectiveHourlyWageYuan(comp.effectiveHourlyWageYuan())
                    .workOnlyHourlyWageYuan(comp.workOnlyHourlyWageYuan())
                    .compensationSource(comp.source())
                    .marketPositionLabel(posLabel)
                    .workScheduleLabel(comp.workScheduleLabel())
                    .commuteMinutesOneWay(comp.commuteMinutesOneWay())
                    .probationSummary(probationSummary)
                    .offerDeadline(facts != null ? facts.getOfferDeadline() : null)
                    .intelCount(logs.size())
                    .verifiedIntelHighlights(buildIntelHighlights(facts, logs))
                    .pros(pc != null && pc.getPros() != null ? pc.getPros() : Collections.emptyList())
                    .cons(pc != null && pc.getCons() != null ? pc.getCons() : Collections.emptyList())
                    .redFlags(redFlags)
                    .latestDiff(latestDiff)
                    .build());
        }

        if (items.isEmpty()) {
            throw new IllegalArgumentException("未能找到所选对比岗位，请刷新后重试");
        }

        OfferDecisionSummaryDto summary = buildDeterministicDecisionSummary(items, focusMode);
        if (Boolean.TRUE.equals(req.getUseAi())) {
            if (!isAiConfigured()) {
                throw new IllegalStateException("尚未配置 AI 模型，已可使用本地 0-Key 横向权衡结论");
            }
            enrichWithAiDecisionReport(items, summary);
        }

        return OfferCompareResponse.builder()
                .items(items)
                .decisionSummary(summary)
                .aiConfigured(isAiConfigured())
                .build();
    }

    // ==================== 有效时薪与年包计算引擎（0-Key 纯函数） ====================

    public record CompensationMetrics(
            String source,
            Double monthlySalaryK,
            Double salaryMonths,
            Double annualBonusK,
            Integer probationDiscountPct,
            Integer probationMonths,
            Double annualCashLowWan,
            Double annualCashMidWan,
            Double annualCashHighWan,
            String workSchedule,
            String workScheduleLabel,
            Double weeklyWorkHours,
            Integer commuteMinutesOneWay,
            Double effectiveWeeklyHours,
            Double effectiveHourlyWageYuan,
            Double workOnlyHourlyWageYuan
    ) {}

    public static CompensationMetrics computeCompensation(BossJobDataEntity job, StructuredIntelFactsDto facts) {
        boolean firstHandSalary = facts != null && facts.getMonthlySalaryK() != null && facts.getMonthlySalaryK() > 0;
        Double monthlyK = firstHandSalary ? facts.getMonthlySalaryK() : null;
        Double listedMonths = null;
        Double listedAnnualTotalK = null;

        if (job != null && isNonBlank(job.getSalary())) {
            BossService.SalaryInfo si = BossService.parseSalary(job.getSalary());
            if (si != null && si.months != null) listedMonths = si.months.doubleValue();
            if (monthlyK == null && si != null && si.medianK > 0) {
                if (si.annualQuoted) {
                    // 挂牌为年薪口径时先锁定原始年包，待确认发薪月数后再反推月薪，避免仅补填薪数时放大或缩小总包。
                    listedAnnualTotalK = si.medianK * (listedMonths != null ? listedMonths : 12.0);
                } else {
                    monthlyK = si.medianK;
                }
            }
        }

        double salaryMonths = facts != null && facts.getSalaryMonths() != null && facts.getSalaryMonths() > 0
                ? facts.getSalaryMonths()
                : (listedMonths != null ? listedMonths : 12.0);
        if (monthlyK == null && listedAnnualTotalK != null) {
            monthlyK = listedAnnualTotalK / salaryMonths;
        }
        double bonusK = facts != null && facts.getAnnualBonusK() != null ? facts.getAnnualBonusK() : 0.0;
        Integer probPct = facts != null ? facts.getProbationDiscountPct() : null;
        Integer probMonths = facts != null ? facts.getProbationMonths() : null;

        String rawSchedule = facts != null ? facts.getWorkSchedule() : null;
        String normSchedule = isNonBlank(rawSchedule) ? M3DecisionModels.normalizeWorkSchedule(rawSchedule) : M3DecisionModels.SCHEDULE_965;
        boolean firstHandSchedule = isNonBlank(rawSchedule) || (facts != null && facts.getWeeklyWorkHours() != null);
        double weeklyWorkHours = facts != null && facts.getWeeklyWorkHours() != null
                ? facts.getWeeklyWorkHours()
                : defaultWeeklyHours(normSchedule);
        double workDays = defaultWorkDays(normSchedule);
        int commuteOneWay = facts != null && facts.getCommuteMinutesOneWay() != null ? facts.getCommuteMinutesOneWay() : 0;
        double weeklyCommuteHours = (commuteOneWay * 2.0 / 60.0) * workDays;
        double effectiveWeeklyHours = ScoringAggregator.round1(weeklyWorkHours + weeklyCommuteHours);

        Double lowWan = null;
        Double midWan = null;
        Double highWan = null;
        Double effectiveHourly = null;
        Double workOnlyHourly = null;

        if (monthlyK != null && monthlyK > 0) {
            double probDeductK = 0.0;
            if (probPct != null && probPct < 100) {
                int pm = probMonths != null ? probMonths : 3;
                probDeductK = monthlyK * pm * (100 - probPct) / 100.0;
            }
            double lowK = Math.max(0.0, monthlyK * Math.min(12.0, salaryMonths) - probDeductK);
            double midK = Math.max(0.0, monthlyK * salaryMonths + bonusK - probDeductK);
            double highK = Math.max(midK, monthlyK * salaryMonths + bonusK * 1.2 - probDeductK);

            lowWan = round2(lowK / 10.0);
            midWan = round2(midK / 10.0);
            highWan = round2(highK / 10.0);

            if (weeklyWorkHours > 0) {
                workOnlyHourly = ScoringAggregator.round1((midWan * 10000.0) / (weeklyWorkHours * WORK_WEEKS_PER_YEAR));
            }
            if (effectiveWeeklyHours > 0) {
                effectiveHourly = ScoringAggregator.round1((midWan * 10000.0) / (effectiveWeeklyHours * WORK_WEEKS_PER_YEAR));
            }
        }

        // 挂牌月薪只在展示时取整到一位小数，避免年薪折算再乘回薪数时放大误差。
        if (!firstHandSalary && monthlyK != null) monthlyK = ScoringAggregator.round1(monthlyK);
        String source = firstHandSalary ? "FIRST_HAND" : "LISTED_ESTIMATE";
        String scheduleLabel = firstHandSchedule
                ? M3DecisionModels.workScheduleLabel(rawSchedule, facts.getWeeklyWorkHours())
                : "默认双休 965 估算（40h/周）";

        return new CompensationMetrics(
                source, monthlyK, salaryMonths, bonusK, probPct, probMonths,
                lowWan, midWan, highWan, normSchedule, scheduleLabel,
                weeklyWorkHours, commuteOneWay, effectiveWeeklyHours, effectiveHourly, workOnlyHourly
        );
    }

    private static boolean isDefaultScheduleEstimate(String workScheduleLabel) {
        return workScheduleLabel == null || workScheduleLabel.isBlank() || workScheduleLabel.startsWith("默认");
    }

    private static double defaultWeeklyHours(String schedule) {
        return switch (schedule) {
            case M3DecisionModels.SCHEDULE_FLEXIBLE -> 42.0;
            case M3DecisionModels.SCHEDULE_995 -> 52.5;
            case M3DecisionModels.SCHEDULE_BIG_SMALL -> 52.0;
            case M3DecisionModels.SCHEDULE_996 -> 63.0;
            case M3DecisionModels.SCHEDULE_OTHER -> 45.0;
            default -> 40.0;
        };
    }

    private static double defaultWorkDays(String schedule) {
        return switch (schedule) {
            case M3DecisionModels.SCHEDULE_BIG_SMALL -> 5.5;
            case M3DecisionModels.SCHEDULE_996 -> 6.0;
            default -> 5.0;
        };
    }

    // ==================== 决策权衡引擎 ====================

    static OfferDecisionSummaryDto buildDeterministicDecisionSummary(List<OfferCompareItemDto> items, String focusMode) {
        String mode = M3DecisionModels.normalizeFocusMode(focusMode);
        String modeLabel = switch (mode) {
            case M3DecisionModels.FOCUS_CASH_WLB -> "现金回报与 WLB 优先";
            case M3DecisionModels.FOCUS_GROWTH_PLATFORM -> "成长平台与履历增值优先";
            default -> "综合均衡权衡";
        };

        double maxCash = items.stream().map(OfferCompareItemDto::getAnnualCashMidWan).filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue).max().orElse(1.0);
        double maxHourly = items.stream().map(OfferCompareItemDto::getEffectiveHourlyWageYuan).filter(Objects::nonNull)
                .mapToDouble(Double::doubleValue).max().orElse(1.0);

        OfferCompareItemDto bestOverall = null;
        double bestComposite = Double.NEGATIVE_INFINITY;
        for (OfferCompareItemDto it : items) {
            double score = it.getTotalScore() != null ? it.getTotalScore() : 60.0;
            double cashNorm = it.getAnnualCashMidWan() != null && maxCash > 0 ? (it.getAnnualCashMidWan() / maxCash) * 100.0 : 50.0;
            double hourlyNorm = it.getEffectiveHourlyWageYuan() != null && maxHourly > 0 ? (it.getEffectiveHourlyWageYuan() / maxHourly) * 100.0 : 50.0;
            double covNorm = it.getCoverageRatio() != null ? it.getCoverageRatio() * 100.0 : 40.0;
            double welfare = dimScoreOr(it.getDimensions(), "welfare_fit", 60.0);
            double growth = (dimScoreOr(it.getDimensions(), "personal_growth_fit", 60.0)
                    + dimScoreOr(it.getDimensions(), "role_coreness", 60.0)) / 2.0;
            double penalty = it.getRiskPenalty() != null ? it.getRiskPenalty() : 0.0;

            double composite = switch (mode) {
                case M3DecisionModels.FOCUS_CASH_WLB ->
                        hourlyNorm * 0.42 + cashNorm * 0.25 + welfare * 0.18 + score * 0.15 - penalty * 0.8;
                case M3DecisionModels.FOCUS_GROWTH_PLATFORM ->
                        growth * 0.35 + score * 0.40 + covNorm * 0.15 + cashNorm * 0.10 - penalty * 0.8;
                default ->
                        score * 0.42 + hourlyNorm * 0.28 + cashNorm * 0.18 + covNorm * 0.12 - penalty * 0.8;
            };
            if (composite > bestComposite) {
                bestComposite = composite;
                bestOverall = it;
            }
        }

        OfferCompareItemDto cashWin = items.stream()
                .filter(i -> i.getAnnualCashMidWan() != null)
                .max(Comparator.comparingDouble(OfferCompareItemDto::getAnnualCashMidWan)).orElse(null);
        OfferCompareItemDto hourlyWin = items.stream()
                .filter(i -> i.getEffectiveHourlyWageYuan() != null)
                .max(Comparator.comparingDouble(OfferCompareItemDto::getEffectiveHourlyWageYuan)).orElse(null);
        OfferCompareItemDto scoreWin = items.stream()
                .filter(i -> i.getTotalScore() != null)
                .max(Comparator.comparingDouble(OfferCompareItemDto::getTotalScore)).orElse(null);
        OfferCompareItemDto lowRiskWin = items.stream()
                .filter(i -> i.getEvalStage() != null)
                .min(Comparator.comparingInt((OfferCompareItemDto i) -> i.getRedFlags() != null ? i.getRedFlags().size() : 0)
                        .thenComparingDouble(i -> i.getRiskPenalty() != null ? i.getRiskPenalty() : 0.0))
                .orElse(null);

        List<String> tradeOffs = new ArrayList<>();
        if (cashWin != null && hourlyWin != null && !cashWin.getCompositeId().equals(hourlyWin.getCompositeId())) {
            tradeOffs.add(String.format(Locale.ROOT,
                    "年包与时薪出现分化：%s 总包最高（%.1f万/年），但计入作息与通勤后 %s 有效时薪更优（%.0f元/时 vs %.0f元/时）",
                    shortOfferLabel(cashWin), cashWin.getAnnualCashMidWan(),
                    shortOfferLabel(hourlyWin), hourlyWin.getEffectiveHourlyWageYuan(),
                    cashWin.getEffectiveHourlyWageYuan() != null ? cashWin.getEffectiveHourlyWageYuan() : 0.0));
        } else if (cashWin != null && hourlyWin != null) {
            tradeOffs.add(String.format(Locale.ROOT,
                    "%s 在现金总包（%.1f万/年）与折算有效时薪（%.0f元/时）上双领先",
                    shortOfferLabel(cashWin), cashWin.getAnnualCashMidWan(), hourlyWin.getEffectiveHourlyWageYuan()));
        }
        if (scoreWin != null && bestOverall != null && !scoreWin.getCompositeId().equals(bestOverall.getCompositeId())) {
            tradeOffs.add(String.format(Locale.ROOT,
                    "在「%s」倾向下 %s 综合胜出，但 %s 的 10 维匹配总分更高（%.1f 分）",
                    modeLabel, shortOfferLabel(bestOverall), shortOfferLabel(scoreWin), scoreWin.getTotalScore()));
        }
        if (lowRiskWin != null) {
            int rf = lowRiskWin.getRedFlags() != null ? lowRiskWin.getRedFlags().size() : 0;
            tradeOffs.add(String.format(Locale.ROOT, "风险维度最稳健的是 %s（已识别风险提示 %d 条）",
                    shortOfferLabel(lowRiskWin), rf));
        }

        List<String> blindSpots = new ArrayList<>();
        for (OfferCompareItemDto it : items) {
            if (!"FIRST_HAND".equals(it.getCompensationSource())) {
                boolean defaultSchedule = isDefaultScheduleEstimate(it.getWorkScheduleLabel());
                blindSpots.add(shortOfferLabel(it) + (defaultSchedule
                        ? " 仍按挂牌薪资与默认 965 估算，建议先回填一手薪资/作息再拍板"
                        : " 仍按挂牌薪资估算，建议先核实实际薪资和发薪月数再拍板"));
            } else if (it.getCoverageRatio() != null && it.getCoverageRatio() < 0.6) {
                blindSpots.add(String.format(Locale.ROOT, "%s 维度证据覆盖率仅 %d%%，存在较多待核实盲区",
                        shortOfferLabel(it), Math.round(it.getCoverageRatio() * 100)));
            }
        }

        return OfferDecisionSummaryDto.builder()
                .focusMode(mode)
                .focusModeLabel(modeLabel)
                .recommendedCompositeId(bestOverall != null ? bestOverall.getCompositeId() : null)
                .recommendedLabel(bestOverall != null ? shortOfferLabel(bestOverall) : null)
                .cashWinnerLabel(cashWin != null ? shortOfferLabel(cashWin) + "（" + cashWin.getAnnualCashMidWan() + "万）" : "-")
                .hourlyWinnerLabel(hourlyWin != null ? shortOfferLabel(hourlyWin) + "（" + Math.round(hourlyWin.getEffectiveHourlyWageYuan()) + "元/时）" : "-")
                .scoreWinnerLabel(scoreWin != null ? shortOfferLabel(scoreWin) + "（" + scoreWin.getTotalScore() + "分）" : "-")
                .lowRiskWinnerLabel(lowRiskWin != null ? shortOfferLabel(lowRiskWin) : null)
                .tradeOffBullets(tradeOffs)
                .blindSpotWarnings(blindSpots)
                .generatedAt(LocalDateTime.now().format(TS_FMT))
                .build();
    }

    private void enrichWithAiDecisionReport(List<OfferCompareItemDto> items, OfferDecisionSummaryDto summary) {
        String systemPrompt = """
                你是择栖（ZeQi）的入职决策顾问。你只负责把多个候选 Offer / 意向岗的利弊、隐性成本和盲区客观透明地摆到桌面，不替求职者做决定，严禁编造任何未给出的薪资、融资或作息事实。
                请用简洁清晰的中文 Markdown（不超过 550 字）输出 3 个小节：
                ### 1. 核心权衡结论（结合求职者当前偏好模式）
                ### 2. 逐岗最值钱的筹码 vs 最大赌注
                ### 3. 签字前最后必做的核实与议价动作
                """;
        StringBuilder user = new StringBuilder();
        user.append("当前决策侧重：").append(summary.getFocusModeLabel()).append("\n");
        user.append("本地量化排序：综合优先=").append(safe(summary.getRecommendedLabel()))
                .append(" | 年包最高=").append(safe(summary.getCashWinnerLabel()))
                .append(" | 有效时薪最高=").append(safe(summary.getHourlyWinnerLabel()))
                .append(" | 综合分最高=").append(safe(summary.getScoreWinnerLabel())).append("\n\n");

        int idx = 1;
        for (OfferCompareItemDto it : items) {
            user.append("【候选 ").append(idx++).append("】").append(shortOfferLabel(it))
                    .append("（").append(safe(it.getStageLabel())).append("）\n");
            user.append("- 综合评分：").append(it.getTotalScore() != null ? it.getTotalScore() + "分(" + safe(it.getGrade()) + ")" : "未评")
                    .append(" | 证据覆盖率：").append(it.getCoverageRatio() != null ? Math.round(it.getCoverageRatio() * 100) + "%" : "未知").append("\n");
            user.append("- 薪资与时薪：预估年包 ").append(it.getAnnualCashMidWan() != null ? it.getAnnualCashMidWan() + "万" : "未知")
                    .append("（保守 ").append(it.getAnnualCashLowWan() != null ? it.getAnnualCashLowWan() + "万" : "未知")
                    .append("）| 有效时薪 ").append(it.getEffectiveHourlyWageYuan() != null ? it.getEffectiveHourlyWageYuan() + "元/时" : "未知")
                    .append(" | ").append(safe(it.getWorkScheduleLabel()))
                    .append(" | 单程通勤 ").append(it.getCommuteMinutesOneWay() != null ? it.getCommuteMinutesOneWay() + "分钟" : "未填")
                    .append(" | ").append(safe(it.getProbationSummary())).append("\n");
            if (isNonBlank(it.getMarketPositionLabel())) {
                user.append("- 市场水位：").append(it.getMarketPositionLabel()).append("\n");
            }
            if (!it.getVerifiedIntelHighlights().isEmpty()) {
                user.append("- 一手核实要点：")
                        .append(ResumeSanitizer.sanitizeForExternalAi(String.join("；", it.getVerifiedIntelHighlights()))).append("\n");
            }
            JobApplicationTrackerEntity tr = findTracker(it.getPlatform(), it.getJobKey());
            if (tr != null && isNonBlank(tr.getUserNotes())) {
                user.append("- 投后人工笔记（已脱敏）：")
                        .append(ResumeSanitizer.sanitizeForExternalAi(tr.getUserNotes().trim())).append("\n");
            }
            if (!it.getRedFlags().isEmpty()) {
                user.append("- 风险红旗：").append(it.getRedFlags().stream()
                        .map(RedFlagDto::getTitle).filter(OfferDecisionService::isNonBlank).limit(3)
                        .reduce((a, b) -> a + "；" + b).orElse("")).append("\n");
            }
            user.append("\n");
        }

        AiService.AiChatResult res = callLlm(systemPrompt, ResumeSanitizer.sanitizeForExternalAi(user.toString()), false);
        summary.setAiExecutiveReport(res.content() != null ? res.content().trim() : "");
        summary.setModelUsed(res.modelUsed());
        summary.setGeneratedAt(LocalDateTime.now().format(TS_FMT));
    }

    // ==================== 辅助方法 ====================

    private MarketSalaryBenchmarkDto computeCrossPlatformBenchmark(BossJobDataEntity targetJob) {
        if (targetJob == null) return null;
        List<BossJobDataEntity> combined = new ArrayList<>();
        List<String> platforms = adapterRegistry != null
                ? adapterRegistry.listAllAdapters().stream().map(PlatformJobAdapter::platform).toList()
                : List.of(ScoringModels.PLATFORM_BOSS);
        for (String p : platforms) {
            combined.addAll(MarketInsightService.deduplicateByJobKey(loadPlatformJobs(p)));
        }
        return AiDeepAnalysisService.computeLocalMarketBenchmark(targetJob, combined);
    }

    private static String resolveMarketPositionLabel(Double monthlyK, MarketSalaryBenchmarkDto bm) {
        if (monthlyK == null || bm == null || bm.getP50K() == null) {
            return "样本积累中（暂无分位基准）";
        }
        String scope = marketScopeLabel(bm);
        if (bm.getP75K() != null && monthlyK >= bm.getP75K()) {
            return "达到或高于「" + scope + "」P75";
        }
        if (monthlyK >= bm.getP50K()) {
            return "位于「" + scope + "」P50–P75";
        }
        if (bm.getP25K() != null && monthlyK >= bm.getP25K()) {
            return "位于「" + scope + "」P25–P50";
        }
        return "低于「" + scope + "」P25";
    }

    private static String marketScopeLabel(MarketSalaryBenchmarkDto benchmark) {
        return isNonBlank(benchmark.getScopeLabel()) ? benchmark.getScopeLabel() : "在招样本";
    }

    private static List<String> buildDeterministicNegotiationTips(
            CompensationMetrics comp,
            MarketSalaryBenchmarkDto bm,
            PreferenceProfileDto profile,
            List<JobChangeItemDto> changes
    ) {
        List<String> tips = new ArrayList<>();
        if (!"FIRST_HAND".equals(comp.source())) {
            boolean defaultSchedule = isDefaultScheduleEstimate(comp.workScheduleLabel());
            tips.add(defaultSchedule
                    ? "当前按挂牌薪资与双休 965 估算，建议在「一手情报」中补充实聊月薪、发薪月数与作息，以便计算有效时薪。"
                    : "当前按挂牌薪资估算，建议在「一手情报」中补充实聊月薪和发薪月数，以便计算有效时薪。");
        }
        if (comp.monthlySalaryK() != null && bm != null && bm.getP50K() != null) {
            if (comp.monthlySalaryK() < bm.getP50K()) {
                tips.add(String.format(Locale.ROOT,
                        "当前测算月薪 %.1fK 低于「%s」中位数 %.1fK，可参考该样本的 P50–P75（%.1fK~%.1fK）核实谈薪空间。",
                        comp.monthlySalaryK(), marketScopeLabel(bm), bm.getP50K(), bm.getP50K(), bm.getP75K() != null ? bm.getP75K() : bm.getP50K()));
            } else if (bm.getP75K() != null && comp.monthlySalaryK() >= bm.getP75K()) {
                tips.add(String.format(Locale.ROOT,
                        "月薪已达「%s」P75（%.1fK），谈薪重点可放在底薪占比、年终保底条款与试用期薪资。",
                        marketScopeLabel(bm), bm.getP75K()));
            }
        }
        if (comp.probationDiscountPct() != null && comp.probationDiscountPct() < 100) {
            tips.add(String.format(Locale.ROOT,
                    "试用期按正式薪资的 %d%% 发放会降低首年现金收入，建议优先争取 100%% 发放或缩短试用期。",
                    comp.probationDiscountPct()));
        }
        if (M3DecisionModels.SCHEDULE_995.equals(comp.workSchedule())
                || M3DecisionModels.SCHEDULE_BIG_SMALL.equals(comp.workSchedule())
                || M3DecisionModels.SCHEDULE_996.equals(comp.workSchedule())) {
            tips.add("该岗作息强度偏高，对比其他机会时请重点看「折算有效时薪」而非只看月薪数字。");
        }
        if (comp.commuteMinutesOneWay() != null && comp.commuteMinutesOneWay() >= 60) {
            tips.add(String.format(Locale.ROOT,
                    "单程通勤约 %d 分钟（年均在途超 %d 小时），已自动折算进有效时薪成本。",
                    comp.commuteMinutesOneWay(), Math.round(comp.commuteMinutesOneWay() * 2.0 / 60.0 * 250)));
        }
        if (profile != null && profile.getHardFloorSalaryK() != null && comp.monthlySalaryK() != null
                && comp.monthlySalaryK() < profile.getHardFloorSalaryK()) {
            tips.add(String.format(Locale.ROOT,
                    "当前月薪低于你设定的硬底线（%dK），除非成长溢价极高否则建议坚守底线。",
                    profile.getHardFloorSalaryK()));
        }
        boolean hasSalaryRaise = changes != null && changes.stream()
                .anyMatch(c -> c != null && ("SALARY_UP".equals(c.getChangeType()) || "REQUIREMENT_RELAXED".equals(c.getChangeType())));
        if (hasSalaryRaise) {
            tips.add("本地观测到该公司近期对该岗有过涨薪或放宽门槛异动，说明招聘偏急，你有一定议价筹码。");
        }
        return tips;
    }

    private static List<String> buildIntelHighlights(StructuredIntelFactsDto facts, List<JobIntelLogDto> logs) {
        List<String> out = new ArrayList<>();
        if (facts != null) {
            if (isNonBlank(facts.getBenefitsSummary())) out.add("福利：" + facts.getBenefitsSummary());
            if (isNonBlank(facts.getTeamSize())) out.add("团队：" + facts.getTeamSize());
            if (isNonBlank(facts.getReportTo())) out.add("汇报：" + facts.getReportTo());
            if (isNonBlank(facts.getConversionRate())) out.add("转正：" + facts.getConversionRate());
            if (isNonBlank(facts.getOtherTerms())) out.add("条款：" + facts.getOtherTerms());
        }
        if (logs != null) {
            for (JobIntelLogDto l : logs) {
                if (out.size() >= 4) break;
                if (l.getQaAnswers() != null) {
                    for (IntelQaAnswerDto qa : l.getQaAnswers()) {
                        if (qa != null && isNonBlank(qa.getAnswer())) {
                            out.add((isNonBlank(qa.getCategory()) ? qa.getCategory() + "：" : "") + qa.getAnswer().trim());
                            if (out.size() >= 4) break;
                        }
                    }
                }
            }
        }
        return out;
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

    private Map<String, JobEvaluationEntity> loadBestEvaluationsByCompKey(Set<String> platforms) {
        Map<String, JobEvaluationEntity> best = new HashMap<>();
        if (evaluationMapper == null || platforms.isEmpty()) return best;
        List<JobEvaluationEntity> rows = evaluationMapper.selectList(
                new QueryWrapper<JobEvaluationEntity>().in("platform", platforms));
        for (JobEvaluationEntity e : rows) {
            if (e == null || !isNonBlank(e.getJobKey()) || Integer.valueOf(1).equals(e.getStaleFlag())) continue;
            String ck = ScoringModels.normalizePlatform(e.getPlatform()) + ":" + e.getJobKey();
            best.merge(ck, e, OfferDecisionService::preferEvaluation);
        }
        return best;
    }

    private JobEvaluationEntity findBestEvaluationForJob(String platform, String jobKey, long trackId) {
        JobEvaluationEntity ai = findEvaluation(platform, jobKey, ScoringModels.STAGE_AI_DEEP, trackId);
        JobEvaluationEntity pre = findEvaluation(platform, jobKey, ScoringModels.STAGE_PRE_SCREEN, trackId);
        if (ai == null) return pre;
        if (pre == null) return ai;
        LocalDateTime aiTime = ai.getAnalyzedAt() != null ? ai.getAnalyzedAt() : ai.getUpdatedAt();
        LocalDateTime preTime = pre.getAnalyzedAt() != null ? pre.getAnalyzedAt() : pre.getUpdatedAt();
        return preTime != null && (aiTime == null || preTime.isAfter(aiTime)) ? pre : ai;
    }

    private JobEvaluationEntity findEvaluation(String platform, String jobKey, String stage, long trackId) {
        if (evaluationMapper == null || !isNonBlank(jobKey)) return null;
        JobEvaluationEntity evaluation = evaluationMapper.selectOne(new QueryWrapper<JobEvaluationEntity>()
                .eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("job_key", jobKey)
                .eq("eval_stage", stage)
                .eq("track_id", trackId > 0 ? trackId : 1L));
        return evaluation != null && !Integer.valueOf(1).equals(evaluation.getStaleFlag()) ? evaluation : null;
    }

    private static JobEvaluationEntity preferEvaluation(JobEvaluationEntity a, JobEvaluationEntity b) {
        boolean aAi = ScoringModels.STAGE_AI_DEEP.equals(a.getEvalStage());
        boolean bAi = ScoringModels.STAGE_AI_DEEP.equals(b.getEvalStage());
        if (aAi != bAi) return aAi ? a : b;
        double sa = a.getTotalScore() != null ? a.getTotalScore() : -1.0;
        double sb = b.getTotalScore() != null ? b.getTotalScore() : -1.0;
        return sb > sa ? b : a;
    }

    private long resolveTrackId(Long requestedTrackId) {
        if (requestedTrackId != null && requestedTrackId > 0) return requestedTrackId;
        return jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
    }

    private PreferenceProfileDto loadProfileForTrack(long trackId) {
        if (jobTrackService != null) {
            try {
                return jobTrackService.getProfileForTrack(trackId);
            } catch (Exception ignore) {}
        }
        return preferenceProfileService != null ? preferenceProfileService.getOrCreateActiveProfile() : null;
    }

    private static List<OfferWorkspaceItemDto> filterWorkspaceByStage(List<OfferWorkspaceItemDto> all, String stageFilter) {
        if (stageFilter == null || stageFilter.isBlank() || "ALL".equalsIgnoreCase(stageFilter.trim())) {
            return all;
        }
        String f = stageFilter.trim().toUpperCase(Locale.ROOT);
        if ("ACTIVE".equals(f)) {
            return all.stream()
                    .filter(i -> !ApplicationTrackerService.STAGE_REJECTED.equals(i.getStage())
                            && !ApplicationTrackerService.STAGE_WITHDRAWN.equals(i.getStage()))
                    .toList();
        }
        if ("INTERVIEW".equals(f)) {
            return all.stream()
                    .filter(i -> ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED.equals(i.getStage())
                            || ApplicationTrackerService.STAGE_INTERVIEWING.equals(i.getStage()))
                    .toList();
        }
        if ("CLOSED".equals(f)) {
            return all.stream()
                    .filter(i -> ApplicationTrackerService.STAGE_REJECTED.equals(i.getStage())
                            || ApplicationTrackerService.STAGE_WITHDRAWN.equals(i.getStage()))
                    .toList();
        }
        if ("INTEL".equals(f)) {
            return all.stream().filter(i -> i.getIntelCount() > 0).toList();
        }
        return all.stream().filter(i -> f.equals(i.getStage())).toList();
    }

    private static int workspaceStageOrder(String stage, int intelCount) {
        if (ApplicationTrackerService.STAGE_OFFER.equals(stage)) return 1;
        if (ApplicationTrackerService.STAGE_INTERVIEWING.equals(stage)) return 2;
        if (ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED.equals(stage)) return 3;
        if (ApplicationTrackerService.STAGE_REPLIED.equals(stage)) return 4;
        if (intelCount > 0 && stage == null) return 5;
        if (ApplicationTrackerService.STAGE_APPLIED.equals(stage)) return 6;
        return 9;
    }

    private static double dimScoreOr(Map<String, DimensionScore> dims, String key, double fallback) {
        if (dims == null) return fallback;
        DimensionScore d = dims.get(key);
        return d != null && ScoringModels.STATUS_SCORED.equals(d.getStatus()) && d.getScore() != null
                ? d.getScore() : fallback;
    }

    private static String shortOfferLabel(OfferCompareItemDto it) {
        String comp = safe(it.getCompanyName());
        String role = safe(it.getJobName());
        if (comp.length() > 12) comp = comp.substring(0, 12);
        if (role.length() > 14) role = role.substring(0, 14);
        return comp + " · " + role;
    }

    private static JSONObject parseJsonLenient(String raw) {
        if (raw == null || raw.isBlank()) throw new IllegalStateException("AI 返回内容为空");
        String trimmed = raw.trim();
        if (trimmed.startsWith("```")) {
            trimmed = trimmed.replaceAll("^```(?:json)?\\s*", "").replaceAll("\\s*```$", "").trim();
        }
        int start = trimmed.indexOf('{');
        int end = trimmed.lastIndexOf('}');
        if (start >= 0 && end > start) {
            trimmed = trimmed.substring(start, end + 1);
        }
        return new JSONObject(trimmed);
    }

    private static List<String> readStringList(JSONArray arr, int maxItems, int maxLen) {
        if (arr == null) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        for (int i = 0; i < arr.length() && out.size() < maxItems; i++) {
            String s = cleanStr(arr.optString(i, ""), maxLen);
            if (!s.isBlank()) out.add(s);
        }
        return out;
    }

    private static List<RedFlagDto> parseRedFlags(String json) {
        try {
            return MAPPER.readValue(json, new TypeReference<>() {});
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }

    private static ProsConsPayload parseProsCons(String json) {
        try {
            return MAPPER.readValue(json, ProsConsPayload.class);
        } catch (Exception e) {
            return null;
        }
    }

    private JobApplicationTrackerEntity findTracker(String platform, String jobKey) {
        if (trackerMapper == null || !isNonBlank(jobKey)) return null;
        return trackerMapper.selectOne(new QueryWrapper<JobApplicationTrackerEntity>()
                .eq("platform", ScoringModels.normalizePlatform(platform))
                .eq("job_key", jobKey)
                .isNull("removed_at"));
    }

    private static String cleanStr(String s, int maxLen) {
        if (s == null) return "";
        String t = s.trim();
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }

    private static String safe(String s) {
        return s != null ? s.trim() : "";
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
