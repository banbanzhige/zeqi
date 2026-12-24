package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.Phase3Models.ResumeKeywordAlignmentDto;
import com.zeqi.application.scoring.dto.Phase3Models.ResumeRewriteItemDto;
import com.zeqi.application.scoring.dto.Phase3Models.ResumeTailorPackDto;
import com.zeqi.application.scoring.dto.Phase3Models.CompanySnapshotDto;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeDraftDto;
import com.zeqi.application.scoring.dto.ResumeModels.ParsedResumeProjectDto;
import com.zeqi.application.scoring.dto.ResumeModels.ResumeSummaryDto;
import com.zeqi.application.scoring.dto.ResumeModels.ResumeTailorWorkbenchDto;
import com.zeqi.application.scoring.dto.ResumeModels.TailorJobCandidateDto;
import com.zeqi.application.scoring.dto.ResumeModels.TailorResumeRequest;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.AiService;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import lombok.extern.slf4j.Slf4j;
import org.json.JSONArray;
import org.json.JSONObject;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 简历中心「AI 岗位定制工作台」服务：
 * - 允许用户任选简历库中的某份母版 + 任意已采集岗位（或手动粘贴站外 JD）+ 可选侧重说明；
 * - 严格基于脱敏后的真实简历与结构化项目块，零编造生成改写对照、关键词对齐、完整可编辑定制版 Markdown 及专属开场白。
 */
@Slf4j
@Service
public class ResumeTailorService {

    private static final int LLM_TIMEOUT_SECONDS = 120;
    private static final int REPAIR_TIMEOUT_SECONDS = 60;
    private static final ObjectMapper TAILOR_MAPPER = new ObjectMapper().registerModule(new JavaTimeModule());

    @FunctionalInterface
    public interface LlmCaller {
        AiService.AiChatResult call(String systemPrompt, String userPrompt, boolean expectJson, int timeoutSeconds);
    }

    private final UserResumeService userResumeService;
    private final AiService aiService;
    private final ConfigService configService;

    @Autowired(required = false)
    private BossService bossService;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private JobEvaluationMapper evaluationMapper;

    @Autowired(required = false)
    private CompanyResearchService companyResearchService;

    public static class SuggestionSaveException extends RuntimeException {
        private final ResumeTailorWorkbenchDto result;

        SuggestionSaveException(ResumeTailorWorkbenchDto result, Exception cause) {
            super("已生成优化建议，保存失败。可以重试保存本次结果", cause);
            this.result = result;
        }

        public ResumeTailorWorkbenchDto result() {
            return result;
        }
    }

    private volatile LlmCaller llmCaller;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private AiDeepAnalysisService aiDeepAnalysisService;

    private record SuggestionKey(String platform, Long jobId, Long trackId) {}

    @Autowired
    public ResumeTailorService(
            UserResumeService userResumeService,
            AiService aiService,
            ConfigService configService
    ) {
        this.userResumeService = userResumeService;
        this.aiService = aiService;
        this.configService = configService;
        this.llmCaller = aiService != null ? aiService::sendChatCompletion : null;
    }

    public void setLlmCaller(LlmCaller llmCaller) {
        this.llmCaller = llmCaller;
    }

    public boolean isAiConfigured() {
        if (configService == null) {
            return llmCaller != null;
        }
        try {
            String baseUrl = configService.getConfigValue("BASE_URL");
            String apiKey = configService.getConfigValue("API_KEY");
            String model = configService.getConfigValue("MODEL");
            return baseUrl != null && !baseUrl.isBlank()
                    && apiKey != null && !apiKey.isBlank()
                    && model != null && !model.isBlank();
        } catch (Exception e) {
            return false;
        }
    }

    /**
     * 获取供简历中心「AI 岗位定制」下拉检索的岗位候选清单（优先高评分/已研判/有 JD 岗位，并标记是否已有定制版简历）。
     */
    public List<TailorJobCandidateDto> listTailorJobCandidates(String platform, String query, int requestedLimit) {
        return listTailorJobCandidates(platform, query, requestedLimit, null, null);
    }

    public List<TailorJobCandidateDto> listTailorJobCandidates(
            String platform, String query, int requestedLimit, String pinPlatform, Long pinJobId
    ) {
        int limit = Math.max(10, Math.min(120, requestedLimit > 0 ? requestedLimit : 60));
        String normPlatform = (platform == null || platform.isBlank() || "all".equalsIgnoreCase(platform.trim()))
                ? "all"
                : ScoringModels.normalizePlatform(platform);
        String q = query != null ? query.trim().toLowerCase(Locale.ROOT) : "";

        // 预加载已有岗位定制版简历映射 (platform:jobId -> ResumeSummaryDto)
        Map<SuggestionKey, ResumeSummaryDto> tailoredByJob = new HashMap<>();
        for (ResumeSummaryDto r : userResumeService.listResumes()) {
            if (ResumeModels.KIND_TAILORED.equalsIgnoreCase(r.getResumeKind())
                    && r.getTargetJobId() != null && r.getTargetJobId() > 0) {
                String p = r.getTargetPlatform() != null && !r.getTargetPlatform().isBlank()
                        ? ScoringModels.normalizePlatform(r.getTargetPlatform())
                        : ScoringModels.PLATFORM_BOSS;
                tailoredByJob.putIfAbsent(new SuggestionKey(p, r.getTargetJobId(), r.getTargetTrackId()), r);
            }
        }

        List<String> platformsToScan = "all".equals(normPlatform)
                ? ScoringModels.ALL_PLATFORMS
                : List.of(normPlatform);

        Long defaultTrackId = jobTrackService != null ? jobTrackService.resolveTrackIdOrDefault(null) : null;
        Set<Long> existingTracks = jobTrackService == null ? Set.of() : jobTrackService.listTrackEntities()
                .stream().map(JobTrackEntity::getId).collect(java.util.stream.Collectors.toSet());
        List<TailorJobCandidateDto> candidates = new ArrayList<>();
        for (String p : platformsToScan) {
            List<BossJobDataEntity> jobs = loadPlatformJobs(p);
            if (jobs.isEmpty()) {
                continue;
            }
            Map<Long, JobEvaluationEntity> bestEvalByRowId = loadLatestEvaluationsByRowId(p);
            for (BossJobDataEntity job : jobs) {
                if (job == null || job.getId() == null) continue;
                if (Integer.valueOf(1).equals(job.getUserIgnored()) || Integer.valueOf(1).equals(job.getUserArchived())) {
                    continue;
                }
                String jobName = safe(job.getJobName());
                String companyName = safe(job.getCompanyName());
                String location = safe(job.getLocation());
                if (!q.isEmpty()) {
                    boolean matched = jobName.toLowerCase(Locale.ROOT).contains(q)
                            || companyName.toLowerCase(Locale.ROOT).contains(q)
                            || location.toLowerCase(Locale.ROOT).contains(q)
                            || String.valueOf(job.getId()).equals(q);
                    if (!matched) continue;
                }
                JobEvaluationEntity eval = bestEvalByRowId.get(job.getId());
                Long trackId = candidateTrackId(job, eval, defaultTrackId, existingTracks);
                ResumeSummaryDto existingTailored = tailoredByJob.get(new SuggestionKey(p, job.getId(), trackId));
                candidates.add(toJobCandidate(p, job, eval, trackId, existingTailored));
            }
        }

        candidates.sort(Comparator
                .comparing((TailorJobCandidateDto c) -> c.getExistingTailoredResumeId() != null ? 0 : 1)
                .thenComparingInt(c -> gradeOrder(c.getGrade()))
                .thenComparing(c -> c.getTotalScore() != null ? -c.getTotalScore() : 0.0)
                .thenComparing(c -> c.isHasJobDescription() ? 0 : 1)
                .thenComparing(c -> c.getJobId() != null ? -c.getJobId() : 0L));

        if (pinJobId != null && pinJobId > 0) {
            String pinnedPlatform = ScoringModels.normalizePlatform(pinPlatform);
            TailorJobCandidateDto pinned = candidates.stream()
                    .filter(c -> pinnedPlatform.equals(c.getPlatform()) && pinJobId.equals(c.getJobId()))
                    .findFirst().orElse(null);
            if (pinned != null) {
                candidates.remove(pinned);
                candidates.addFirst(pinned);
            } else {
                BossJobDataEntity pinnedJob = loadPlatformJobById(pinnedPlatform, pinJobId);
                if (pinnedJob != null) {
                    JobEvaluationEntity pinnedEval = loadLatestEvaluationsByRowId(pinnedPlatform).get(pinJobId);
                    Long trackId = candidateTrackId(pinnedJob, pinnedEval, defaultTrackId, existingTracks);
                    candidates.addFirst(toJobCandidate(pinnedPlatform, pinnedJob, pinnedEval, trackId,
                            tailoredByJob.get(new SuggestionKey(pinnedPlatform, pinJobId, trackId))));
                }
            }
        }
        return candidates.size() <= limit ? candidates : candidates.subList(0, limit);
    }

    private static Long candidateTrackId(BossJobDataEntity job, JobEvaluationEntity eval,
                                         Long defaultTrackId, Set<Long> existingTracks) {
        if (defaultTrackId == null) return null;
        List<Long> matched = JobTrackService.parseTrackIds(job.getTrackIdsJson());
        Long evalTrack = eval != null ? eval.getTrackId() : null;
        if (evalTrack != null && existingTracks.contains(evalTrack)
                && (matched.contains(evalTrack) || (matched.isEmpty() && defaultTrackId.equals(evalTrack)))) {
            return evalTrack;
        }
        return matched.stream().filter(existingTracks::contains).findFirst().orElse(defaultTrackId);
    }

    private static TailorJobCandidateDto toJobCandidate(
            String platform, BossJobDataEntity job, JobEvaluationEntity eval, Long trackId, ResumeSummaryDto existingTailored
    ) {
        if (trackId != null && eval != null && !trackId.equals(eval.getTrackId())) eval = null;
        return TailorJobCandidateDto.builder()
                .platform(platform)
                .jobId(job.getId())
                .trackId(trackId)
                .jobName(safe(job.getJobName()))
                .companyName(safe(job.getCompanyName()))
                .salary(safe(job.getSalary()))
                .location(safe(job.getLocation()))
                .grade(eval != null ? eval.getGrade() : null)
                .totalScore(eval != null ? eval.getTotalScore() : null)
                .hasAiReport(eval != null && "AI_DEEP".equalsIgnoreCase(eval.getEvalStage()))
                .hasJobDescription(safe(job.getJobDescription()).length() >= 15)
                .existingTailoredResumeId(existingTailored != null ? existingTailored.getId() : null)
                .existingTailoredResumeTitle(existingTailored != null ? existingTailored.getTitle() : null)
                .build();
    }

    /**
     * 幂等同步历史「AI 参谋 → ③ 简历微调与导出」记录至简历中心定制库（避免老数据孤立在 job_evaluation 表中）。
     * 已同步过的岗位会自动跳过，不会重复创建或覆盖用户在简历中心手工修改后的版本。
     */
    public int syncMissingAdvisorTailors() {
        if (evaluationMapper == null || userResumeService == null) {
            return 0;
        }
        try {
            List<JobEvaluationEntity> rows = evaluationMapper.selectList(
                    new QueryWrapper<JobEvaluationEntity>()
                            .isNotNull("resume_tailor_json")
                            .ne("resume_tailor_json", "")
                            .isNotNull("source_row_id")
                            .orderByDesc("updated_at", "id")
            );
            if (rows == null || rows.isEmpty()) {
                return 0;
            }
            int imported = 0;
            Map<Long, java.util.Optional<String>> fingerprints = new HashMap<>();
            for (JobEvaluationEntity eval : rows) {
                if (eval.getSourceRowId() == null || eval.getSourceRowId() <= 0 || Integer.valueOf(1).equals(eval.getStaleFlag())) continue;
                String plat = ScoringModels.normalizePlatform(eval.getPlatform());
                Long trackId = jobTrackService != null ? eval.getTrackId() : null;
                if (trackId != null && jobTrackService.getTrackEntityById(trackId) == null) continue;
                if (trackId != null && aiDeepAnalysisService != null) {
                    String current = fingerprints.computeIfAbsent(trackId, id ->
                            java.util.Optional.ofNullable(aiDeepAnalysisService.currentMotherResumeFingerprint(id))).orElse(null);
                    if (!Objects.equals(current, eval.getAiResumeInputHash())) continue;
                }
                if (userResumeService.findTailoredResumeForJob(plat, eval.getSourceRowId(), trackId) != null) {
                    continue;
                }
                ResumeTailorPackDto pack = parseTailorPackQuietly(eval.getResumeTailorJson());
                if (pack == null || pack.isStale() || !hasStructuredAdvice(pack)) continue;
                if (pack.getSourceResumeId() != null && pack.getSourceResumeUpdatedAt() != null
                        && !userResumeService.matchesResumeVersion(pack.getSourceResumeId(), pack.getSourceResumeUpdatedAt())) continue;
                String md = safe(pack.getTailoredResumeMarkdown());
                if (md.isBlank() || (pack.getSourceAnalyzedAt() != null && !Objects.equals(pack.getSourceAnalyzedAt(), eval.getAnalyzedAt()))) continue;

                BossJobDataEntity job = loadPlatformJobById(plat, eval.getSourceRowId());
                if (job == null || (pack.getSourceJobInputHash() != null
                        && !pack.getSourceJobInputHash().equals(AiDeepAnalysisService.resumeTailorJobInputHash(job)))) continue;
                if (pack.getSourceResumeUpdatedAt() != null
                        && !userResumeService.matchesResumeVersion(pack.getSourceResumeId(), pack.getSourceResumeUpdatedAt())) continue;
                String jobName = job != null && !safe(job.getJobName()).isBlank()
                        ? safe(job.getJobName())
                        : (pack.getTargetPositioning() != null && !pack.getTargetPositioning().isBlank()
                        ? pack.getTargetPositioning()
                        : "岗位 #" + eval.getSourceRowId());
                String companyName = job != null && !safe(job.getCompanyName()).isBlank()
                        ? safe(job.getCompanyName())
                        : safe(eval.getCompanyName());
                String summary = pack.isExplicitSourceResume() ? "" : safe(eval.getTailoredGreeting());

                ResumeTailorWorkbenchDto importedReport = ResumeTailorWorkbenchDto.builder()
                        .sourceResumeId(pack.getSourceResumeId())
                        .sourceResumeTitle(pack.getSourceResumeTitle())
                        .sourceResumeUpdatedAt(pack.getSourceResumeUpdatedAt())
                        .sourceJobInputHash(pack.getSourceJobInputHash())
                        .targetPlatform(plat)
                        .targetJobId(eval.getSourceRowId())
                        .targetTrackId(trackId)
                        .targetJobTitle(jobName)
                        .targetCompanyName(companyName)
                        .targetSalary(job != null ? safe(job.getSalary()) : "")
                        .targetLocation(job != null ? safe(job.getLocation()) : "")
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

                if (userResumeService.importJobSuggestion(
                        pack.getSourceResumeId(),
                        ResumeModels.SaveTailoredResumeRequest.builder()
                                .targetPlatform(plat)
                                .targetJobId(eval.getSourceRowId())
                        .targetTrackId(trackId)
                                .targetJobTitle(jobName)
                                .targetCompanyName(companyName)
                                .tailoredMarkdown(md)
                                .summaryText(summary)
                                .autoRenderImage(false)
                                .tailorReport(importedReport)
                                .build()
                )) imported++;
            }
            if (imported > 0) {
                log.info("已自动回填 {} 份历史 AI 参谋简历微调记录至简历中心定制库", imported);
            }
            return imported;
        } catch (Exception e) {
            log.debug("同步历史 AI 参谋微调记录跳过: {}", e.getMessage());
            return 0;
        }
    }

    private static boolean hasStructuredAdvice(ResumeTailorPackDto pack) {
        return (pack.getRewriteSuggestions() != null && pack.getRewriteSuggestions().stream()
                .anyMatch(item -> item != null && !safe(item.getSuggestedRewrite()).isBlank()))
                || (pack.getKeywordAlignments() != null && pack.getKeywordAlignments().stream()
                .anyMatch(item -> item != null && !safe(item.getKeyword()).isBlank()));
    }

    private static ResumeTailorPackDto parseTailorPackQuietly(String json) {
        if (json == null || json.isBlank()) return null;
        try {
            return TAILOR_MAPPER.readValue(json, ResumeTailorPackDto.class);
        } catch (Exception e) {
            return null;
        }
    }

    /**
     * 基于指定简历母版与目标岗位（或外部粘贴 JD）调用 AI 生成「岗位定制简历优化方案」。
     */
    public ResumeTailorWorkbenchDto tailorResume(Long resumeId, TailorResumeRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("请提供目标岗位或 JD 内容");
        }
        UserResumeService.ResumeDetailResult detail = userResumeService.getResumeDetail(resumeId);
        ResumeSummaryDto resumeSummary = detail.resume();
        ParsedResumeDraftDto draft = detail.draft();

        String sourceResumeMd = ResumeSanitizer.sanitizeResumeForTailoring(firstNonBlank(
                draft != null ? draft.getStructuredMarkdown() : null,
                detail.sanitizedText(),
                detail.summaryText()
        ), resumeSummary.getTitle());
        if (sourceResumeMd.isBlank()) {
            throw new IllegalArgumentException("当前选中的简历没有可用正文（例如纯图片简历），请先选择包含文字/结构化内容的简历母版，或在「正文编辑」页补充正文");
        }

        String targetPlatform;
        Long targetJobId = null;
        Long targetTrackId = null;
        String targetJobTitle;
        String targetCompanyName;
        String targetSalary = "";
        String targetLocation = "";
        String targetExperience = "";
        String targetDegree = "";
        String targetIndustry = "";
        String jdText;
        String jobInputHash = null;
        String stage1Context = "";

        if (req.getJobId() != null && req.getJobId() > 0) {
            targetPlatform = ScoringModels.normalizePlatform(req.getPlatform());
            BossJobDataEntity job = loadPlatformJobById(targetPlatform, req.getJobId());
            if (job == null) {
                throw new IllegalArgumentException("未找到对应岗位（platform=" + targetPlatform + ", id=" + req.getJobId() + "）");
            }
            targetJobId = job.getId();
            jobInputHash = AiDeepAnalysisService.resumeTailorJobInputHash(job);
            targetJobTitle = safe(job.getJobName());
            targetCompanyName = safe(job.getCompanyName());
            targetSalary = safe(job.getSalary());
            targetLocation = safe(job.getLocation());
            targetExperience = safe(job.getExperience());
            targetDegree = safe(job.getDegree());
            targetIndustry = safe(job.getIndustry());
            jdText = firstNonBlank(job.getJobDescription(), job.getJobLabels(), job.getJobName());
            if (req.getCustomJdText() != null && !req.getCustomJdText().isBlank()) {
                jdText = req.getCustomJdText().trim();
            }
            if (req.getTrackId() != null && jobTrackService != null) {
                targetTrackId = jobTrackService.requireTrackEntity(req.getTrackId()).getId();
            } else {
                targetTrackId = req.getTrackId();
            }
            stage1Context = loadStage1SummaryHint(targetPlatform, job, targetTrackId);
        } else {
            targetPlatform = "custom";
            targetJobTitle = safe(req.getCustomJobTitle());
            targetCompanyName = safe(req.getCustomCompanyName());
            jdText = safe(req.getCustomJdText());
            if (jdText.length() < 15) {
                throw new IllegalArgumentException("请选择本地岗位，或粘贴至少 15 字的目标岗位 JD 内容");
            }
            if (targetJobTitle.isBlank()) {
                targetJobTitle = "目标岗位";
            }
        }

        if (llmCaller == null) {
            throw new IllegalStateException("AI 调用组件未初始化，请先在「设置 → AI 模型」完成配置");
        }
        if (configService != null && !isAiConfigured()) {
            throw new IllegalStateException("尚未配置可用的 AI 模型（Base URL / API Key / Model），请先前往「设置 → AI 模型」配置后再使用 AI 岗位定制");
        }

        String focusNote = req.getUserFocusNote() != null
                ? ResumeSanitizer.sanitizeForExternalAi(req.getUserFocusNote().trim())
                : "";
        List<ParsedResumeProjectDto> projects = draft != null && draft.getProjects() != null
                ? draft.getProjects()
                : Collections.emptyList();

        String sysPrompt = buildSystemPrompt();
        String userPrompt = buildUserPrompt(
                draft,
                sourceResumeMd,
                projects,
                targetJobTitle,
                targetCompanyName,
                targetSalary,
                targetLocation,
                targetExperience,
                targetDegree,
                targetIndustry,
                jdText,
                stage1Context,
                focusNote
        );

        AiService.AiChatResult chatResult = llmCaller.call(sysPrompt, userPrompt, true, LLM_TIMEOUT_SECONDS);
        JSONObject root = parseOrRepairJson(chatResult.content());

        String targetPositioning = ResumeSanitizer.sanitizeForExternalAi(cleanStr(root.optString("targetPositioning", ""), 140));
        String tailoredSummary = ResumeSanitizer.sanitizeForExternalAi(cleanStr(root.optString("tailoredSummary", ""), 500));
        String tailoredGreeting = ResumeSanitizer.sanitizeForExternalAi(cleanStr(root.optString("tailoredGreeting", ""), 420));
        List<String> priorityOrder = readStringArray(root.optJSONArray("priorityOrder"), 6, 180);
        List<ResumeRewriteItemDto> rewrites = readRewriteItems(root.optJSONArray("rewriteSuggestions"));
        List<ResumeKeywordAlignmentDto> alignments = readKeywordAlignments(root.optJSONArray("keywordAlignments"));
        List<String> trims = readStringArray(root.optJSONArray("trimSuggestions"), 5, 180);

        String tailoredMarkdown = ResumeSanitizer.sanitizeForExternalAi(
                cleanStr(root.optString("tailoredMarkdown", ""), ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN)
        );
        List<String> warnings = new ArrayList<>();
        if (tailoredGreeting.isBlank() && !tailoredSummary.isBlank()) {
            tailoredGreeting = "您好，看到贵司招聘" + targetJobTitle + "岗位，非常契合我的经历。" + tailoredSummary;
        }
        if (jdText.length() < 30 && targetJobId != null) {
            warnings.add("该岗位尚未抓取完整 JD 详情，本次主要依据岗位标题与基础条件生成优化建议；建议补充完整 JD 后再次优化效果更佳");
        }

        ResumeTailorWorkbenchDto dto = ResumeTailorWorkbenchDto.builder()
                .sourceResumeId(resumeId)
                .sourceResumeTitle(resumeSummary.getTitle())
                .sourceResumeUpdatedAt(resumeSummary.getUpdatedAt())
                .sourceJobInputHash(jobInputHash)
                .targetPlatform(targetPlatform)
                .targetJobId(targetJobId)
                .targetTrackId(targetTrackId)
                .targetJobTitle(targetJobTitle)
                .targetCompanyName(targetCompanyName)
                .targetSalary(targetSalary)
                .targetLocation(targetLocation)
                .modelUsed(chatResult.modelUsed())
                .generatedAt(LocalDateTime.now())
                .targetPositioning(targetPositioning)
                .tailoredSummary(tailoredSummary)
                .tailoredGreeting(tailoredGreeting)
                .priorityOrder(priorityOrder)
                .rewriteSuggestions(rewrites)
                .keywordAlignments(alignments)
                .trimSuggestions(trims)
                .warnings(warnings)
                .build();

        if (tailoredMarkdown.length() < 80) {
            String synthesized = buildSynthesizedTailoredResumeMarkdown(dto, draft, sourceResumeMd);
            tailoredMarkdown = !synthesized.isBlank() ? synthesized : buildAdviceChecklistMarkdown(dto);
        }
        dto.setTailoredMarkdown(tailoredMarkdown);

        return saveGeneratedSuggestion(resumeId, dto);
    }

    public ResumeTailorWorkbenchDto saveGeneratedSuggestion(Long resumeId, ResumeTailorWorkbenchDto dto) {
        if (dto == null || !Objects.equals(resumeId, dto.getSourceResumeId())) {
            throw new IllegalArgumentException("优化建议与所选母版不一致，请重新选择");
        }
        try {
            var saved = userResumeService.saveJobSuggestion(
                    resumeId,
                    ResumeModels.SaveTailoredResumeRequest.builder()
                            .targetPlatform(dto.getTargetPlatform())
                            .targetJobId(dto.getTargetJobId())
                            .targetTrackId(dto.getTargetTrackId())
                            .targetJobTitle(dto.getTargetJobTitle())
                            .targetCompanyName(dto.getTargetCompanyName())
                            .tailoredMarkdown(dto.getTailoredMarkdown())
                            .summaryText(dto.getTailoredGreeting())
                            .autoRenderImage(false)
                            .tailorReport(dto)
                            .build()
            );
            dto.setSavedResumeId(saved.resume().getId());
        } catch (Exception e) {
            log.warn("AI 岗位优化建议保存失败 (resumeId={}, jobId={}): {}", resumeId, dto.getTargetJobId(), e.getMessage());
            throw new SuggestionSaveException(dto, e);
        }

        log.info("已保存 AI 岗位优化建议: resumeId={}, savedId={}, platform={}, jobId={}",
                resumeId, dto.getSavedResumeId(), dto.getTargetPlatform(), dto.getTargetJobId());
        return dto;
    }

    /**
     * 将结构化岗位优化建议整理为干净的可复制 Markdown 清单（便于用户粘贴到 Word / 备忘录逐条对照修改）。
     */
    public static String buildAdviceChecklistMarkdown(ResumeTailorWorkbenchDto dto) {
        if (dto == null) return "";
        StringBuilder sb = new StringBuilder();
        String title = (dto.getTargetCompanyName() != null && !dto.getTargetCompanyName().isBlank()
                ? dto.getTargetCompanyName() + " · " : "")
                + (dto.getTargetJobTitle() != null && !dto.getTargetJobTitle().isBlank()
                ? dto.getTargetJobTitle() : "目标岗位");
        sb.append("# ").append(title).append(" · 简历优化建议清单\n\n");
        if (dto.getTargetPositioning() != null && !dto.getTargetPositioning().isBlank()) {
            sb.append("> **建议投递定位**：").append(dto.getTargetPositioning()).append("\n\n");
        }
        if (dto.getTailoredSummary() != null && !dto.getTailoredSummary().isBlank()) {
            sb.append("## 个人优势总结参考\n").append(dto.getTailoredSummary()).append("\n\n");
        }
        if (dto.getKeywordAlignments() != null && !dto.getKeywordAlignments().isEmpty()) {
            sb.append("## JD 关键词对齐诊断\n");
            for (ResumeKeywordAlignmentDto ka : dto.getKeywordAlignments()) {
                String tag = "MATCHED".equals(ka.getStatus()) ? "[已命中]"
                        : "GAP".equals(ka.getStatus()) ? "[真实缺口]" : "[建议强化]";
                sb.append("- ").append(tag).append(" **").append(ka.getKeyword()).append("**");
                if (ka.getActionHint() != null && !ka.getActionHint().isBlank()) {
                    sb.append("：").append(ka.getActionHint());
                }
                sb.append("\n");
            }
            sb.append("\n");
        }
        if (dto.getRewriteSuggestions() != null && !dto.getRewriteSuggestions().isEmpty()) {
            sb.append("## 逐条改写对照建议\n");
            int idx = 1;
            for (ResumeRewriteItemDto rw : dto.getRewriteSuggestions()) {
                sb.append("### ").append(idx++).append(". [").append(safe(rw.getSection())).append("]");
                if (rw.getProjectName() != null && !rw.getProjectName().isBlank()) {
                    sb.append(" ").append(rw.getProjectName());
                }
                sb.append("\n");
                if (rw.getOriginalFocus() != null && !rw.getOriginalFocus().isBlank()) {
                    sb.append("- **原表述要点**：").append(rw.getOriginalFocus()).append("\n");
                }
                sb.append("- **建议改写参考**：").append(rw.getSuggestedRewrite()).append("\n");
                if (rw.getRationale() != null && !rw.getRationale().isBlank()) {
                    sb.append("- **对齐 JD 理由**：").append(rw.getRationale()).append("\n");
                }
                sb.append("\n");
            }
        }
        if (dto.getPriorityOrder() != null && !dto.getPriorityOrder().isEmpty()) {
            sb.append("## 建议前置展示顺序\n");
            for (int i = 0; i < dto.getPriorityOrder().size(); i++) {
                sb.append(i + 1).append(". ").append(dto.getPriorityOrder().get(i)).append("\n");
            }
            sb.append("\n");
        }
        if (dto.getTrimSuggestions() != null && !dto.getTrimSuggestions().isEmpty()) {
            sb.append("## 建议弱化 / 精简内容\n");
            for (String trim : dto.getTrimSuggestions()) {
                sb.append("- ").append(trim).append("\n");
            }
            sb.append("\n");
        }
        if (dto.getTailoredGreeting() != null && !dto.getTailoredGreeting().isBlank()) {
            sb.append("## 专属打招呼开场白\n").append(dto.getTailoredGreeting()).append("\n");
        }
        return truncate(sb.toString().trim(), ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN);
    }

    private JSONObject parseOrRepairJson(String rawContent) {
        try {
            JSONObject obj = AiService.extractJsonObject(rawContent);
            validateTailorOutput(obj);
            return obj;
        } catch (Exception firstErr) {
            log.warn("简历定制工作台 JSON 解析失败，尝试一次修复: {}", firstErr.getMessage());
            String repairSys = "你是严格的 JSON 修复器。仅输出一个合法的 JSON 对象，不要附加任何解释或 Markdown 代码块。";
            String repairUser = "请将以下简历定制方案修复为严格合法的单个 JSON 对象，完整保留原有业务字段与正文，绝不编造经历：\n\n"
                    + truncate(rawContent, 14000);
            try {
                AiService.AiChatResult repaired = llmCaller.call(repairSys, repairUser, true, REPAIR_TIMEOUT_SECONDS);
                JSONObject obj = AiService.extractJsonObject(repaired.content());
                validateTailorOutput(obj);
                return obj;
            } catch (Exception secondErr) {
                throw new IllegalStateException("AI 返回的简历定制结果格式异常，请稍后重试：" + secondErr.getMessage(), secondErr);
            }
        }
    }

    private static void validateTailorOutput(JSONObject root) {
        if (root == null) {
            throw new IllegalArgumentException("JSON 为空");
        }
        boolean hasSummary = !root.optString("tailoredSummary", "").trim().isEmpty();
        boolean hasMd = !root.optString("tailoredMarkdown", "").trim().isEmpty();
        boolean hasRewrites = root.optJSONArray("rewriteSuggestions") != null && root.optJSONArray("rewriteSuggestions").length() > 0;
        if (!hasSummary && !hasMd && !hasRewrites) {
            throw new IllegalArgumentException("缺少定制摘要、改写建议与定制正文");
        }
    }

    private static String buildSystemPrompt() {
        return """
                你是「择栖 ZeQi」简历中心的资深求职顾问与简历优化专家。
                你的任务：严格以用户提供的脱敏简历母版和真实项目块为唯一事实来源，针对目标岗位 JD 输出一份清晰、具体、可落地的「简历优化建议方案」（供用户在自己的简历工具中逐条对照修改，无需重新排版整份简历）。

                【必须严格遵守的硬约束】
                1. 严格零编造铁律：严禁虚构用户简历中没有出现过的公司、项目、职级、学历、证书、工具或数字指标；若某段真实经历契合 JD 但原文缺少量化结果，必须用 `[待补充真实数据，如：转化率/GMV/效率提升%]` 显式占位，由用户自行核实填写。
                2. 隐私保护：保留原文中的 `[已脱敏xxx]` 占位符，绝不臆测或还原姓名、手机号、邮箱、微信或住址。
                3. 建议务必可执行：每条改写建议必须明确指出「改哪个板块 / 哪个真实项目」「原表述有什么问题」「建议改成什么参考说法」「对应 JD 哪条诉求」。
                4. tailoredGreeting 是一条可直接发给 Boss/HR 的第一人称精炼开场白（120~240 字，自然真诚不套话，紧扣岗位核心诉求 + 1~2 个真实业绩锚点）。

                请严格只返回一个合法 JSON 对象（不要输出 Markdown 代码块标记或多余说明）：
                {
                  "targetPositioning": "针对该岗的一句话投递定位 / 简历主标题建议(<=70字)",
                  "tailoredSummary": "建议放在简历顶部的「个人优势/个人总结」参考段落(150~280字，严格基于真实经历)",
                  "tailoredGreeting": "可直接用于 Boss/HR 首次打招呼的定制开场白(120~240字)",
                  "priorityOrder": [
                    "建议在简历中最前置展示的第1条真实经历/能力主线及理由(<=120字)"
                  ],
                  "rewriteSuggestions": [
                    {
                      "section": "个人优势|核心技能|项目经历|工作履历",
                      "projectName": "若针对某条真实项目块提建议，原样填写项目名称；否则填空字符串",
                      "originalFocus": "母版原表述要点或偏泛之处(<=140字)",
                      "suggestedRewrite": "针对该岗位优化后的参考改写表述，缺指标处用 [待补充真实数据] 占位(<=260字)",
                      "rationale": "对齐 JD 哪项核心要求、为何更能打动筛选官(<=120字)"
                    }
                  ],
                  "keywordAlignments": [
                    {
                      "keyword": "JD 核心能力词/关键词(<=32字)",
                      "status": "MATCHED|EMPHASIZE|GAP",
                      "actionHint": "如何在简历中突出，或真实缺口如何如实应对(<=100字)"
                    }
                  ],
                  "trimSuggestions": [
                    "建议弱化/精简的一条与目标岗位弱相关的内容及原因(<=120字)"
                  ]
                }
                """;
    }

    private static String buildUserPrompt(
            ParsedResumeDraftDto draft,
            String sourceResumeMd,
            List<ParsedResumeProjectDto> projects,
            String targetJobTitle,
            String targetCompanyName,
            String targetSalary,
            String targetLocation,
            String targetExperience,
            String targetDegree,
            String targetIndustry,
            String jdText,
            String stage1Context,
            String focusNote
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 一、求职者脱敏简历母版（唯一事实来源，严禁编造）\n");
        if (draft != null) {
            if (draft.getUserDegree() != null && !draft.getUserDegree().isBlank()) {
                sb.append("- 最高学历：").append(ResumeSanitizer.sanitizeField(draft.getUserDegree())).append("\n");
            }
            if (draft.getYearsOfExperience() != null) {
                sb.append("- 工作年限：").append(draft.getYearsOfExperience()).append(" 年\n");
            }
            if (draft.getCoreSkills() != null && !draft.getCoreSkills().isEmpty()) {
                sb.append("- 核心技能：").append(ResumeSanitizer.joinSanitizedFields(draft.getCoreSkills(), "、")).append("\n");
            }
            if (draft.getBonusSkills() != null && !draft.getBonusSkills().isEmpty()) {
                sb.append("- 加分技能：").append(ResumeSanitizer.joinSanitizedFields(draft.getBonusSkills(), "、")).append("\n");
            }
        }
        sb.append("- 脱敏简历正文：\n").append(truncate(sourceResumeMd, 5200)).append("\n\n");

        if (projects != null && !projects.isEmpty()) {
            sb.append("### 一·B、结构化真实项目块（改写项目经历时请优先原样锚定项目名称）\n");
            int idx = 1;
            for (ParsedResumeProjectDto p : projects) {
                if (p == null || p.getName() == null || p.getName().isBlank()) continue;
                sb.append(idx++).append(". ").append(ResumeSanitizer.sanitizeField(p.getName()));
                if (p.getRole() != null && !p.getRole().isBlank()) sb.append(" | 角色：").append(ResumeSanitizer.sanitizeField(p.getRole()));
                if (p.getPeriod() != null && !p.getPeriod().isBlank()) sb.append(" | 时间：").append(ResumeSanitizer.sanitizeField(p.getPeriod()));
                sb.append("\n");
                if (p.getTechStack() != null && !p.getTechStack().isEmpty()) {
                    sb.append("   - 关键词：").append(ResumeSanitizer.joinSanitizedFields(p.getTechStack(), "、")).append("\n");
                }
                if (p.getHighlights() != null && !p.getHighlights().isEmpty()) {
                    sb.append("   - 真实亮点：").append(ResumeSanitizer.joinSanitizedFields(p.getHighlights(), "；")).append("\n");
                }
            }
            sb.append("\n");
        }

        sb.append("### 二、目标岗位信息与完整 JD\n");
        sb.append("- 岗位名称：").append(targetJobTitle).append("\n");
        if (!targetCompanyName.isBlank()) sb.append("- 目标公司：").append(targetCompanyName).append("\n");
        if (!targetSalary.isBlank()) sb.append("- 薪资范围：").append(targetSalary).append("\n");
        if (!targetLocation.isBlank()) sb.append("- 工作地点：").append(targetLocation).append("\n");
        if (!targetExperience.isBlank() || !targetDegree.isBlank()) {
            sb.append("- 经验/学历要求：").append(targetExperience).append(" / ").append(targetDegree).append("\n");
        }
        if (!targetIndustry.isBlank()) sb.append("- 行业：").append(targetIndustry).append("\n");
        sb.append("- 岗位 JD：\n").append(truncate(jdText, 3200)).append("\n\n");

        if (!stage1Context.isBlank()) {
            sb.append("### 三、已有 AI 参谋研判参考\n").append(stage1Context).append("\n\n");
        }
        if (!focusNote.isBlank()) {
            sb.append("### 四、求职者额外侧重要求（在零编造前提下重点回应）\n").append(truncate(focusNote, 400)).append("\n");
        }
        return ResumeSanitizer.sanitizeField(sb.toString());
    }

    /**
     * 判断存储的正文是否仅为旧版「优化建议清单」而非完整定制版简历。
     */
    public static boolean isChecklistOnlyMarkdown(String markdown) {
        if (markdown == null || markdown.isBlank()) return true;
        String trimmed = markdown.trim();
        int firstNewline = trimmed.indexOf('\n');
        String firstLine = firstNewline >= 0 ? trimmed.substring(0, firstNewline) : trimmed;
        return firstLine.startsWith("# ") && firstLine.contains("简历优化建议清单");
    }

    /**
     * 判断未手工编辑的定制版正文是否仍属于早期拼接形态（含「母版已脱敏底稿」「请合并至对应履历位置」、仅建议清单，
     * 或历史缓存中残留未净化的 AI 指导口吻/元批注），读取时可 0-Token 自动升级为纯净可投递版本并安全回写落库。
     */
    public static boolean needsLegacySynthesisUpgrade(String markdown) {
        if (isChecklistOnlyMarkdown(markdown)) return true;
        return markdown.contains("母版已脱敏底稿")
                || markdown.contains("请合并至对应履历位置")
                || markdown.contains("**定制优化表述**：")
                || AiDeepAnalysisService.containsAiAdviceBoilerplate(markdown);
    }

    /**
     * 可选能力：调用 AI 将来源母版完整履历与本岗结构化改写建议零编造融合为一篇自然连贯、可直接投递的纯净简历 Markdown，
     * 落盘至当前定制版简历正文（标记为已编辑，后续读取不再覆盖）。
     */
    public UserResumeService.ResumeDetailResult composeTailoredMarkdownWithAi(
            Long tailoredResumeId,
            ResumeModels.ComposeTailoredMarkdownRequest req
    ) throws java.io.IOException {
        if (tailoredResumeId == null || tailoredResumeId <= 0) {
            throw new IllegalArgumentException("请提供有效的定制版简历 ID");
        }
        UserResumeService.ResumeDetailResult detail = userResumeService.getResumeDetail(tailoredResumeId);
        ResumeSummaryDto summary = detail.resume();
        if (!ResumeModels.KIND_TAILORED.equalsIgnoreCase(summary.getResumeKind())) {
            throw new IllegalArgumentException("仅支持对「AI 岗位优化」定制记录执行 AI 融合润色");
        }
        ResumeTailorWorkbenchDto report = detail.tailorReport();
        if (report == null) {
            throw new IllegalArgumentException("当前优化记录缺少结构化改写方案，请先重新生成优化建议");
        }
        if (llmCaller == null) {
            throw new IllegalStateException("AI 调用组件未初始化，请先在「设置 → AI 模型」完成配置");
        }
        if (configService != null && !isAiConfigured()) {
            throw new IllegalStateException("尚未配置可用的 AI 模型（Base URL / API Key / Model），请先前往「设置 → AI 模型」配置后再使用 AI 融合润色");
        }

        // 读取母版脱敏全文与结构化画像作为唯一事实真源
        UserResumeService.ResumeDetailResult parentDetail = null;
        Long parentId = summary.getParentResumeId() != null ? summary.getParentResumeId() : report.getSourceResumeId();
        if (parentId != null && parentId > 0) {
            try {
                parentDetail = userResumeService.getResumeDetail(parentId);
            } catch (Exception ignored) {
                parentDetail = null;
            }
        }
        ParsedResumeDraftDto sourceDraft = parentDetail != null ? parentDetail.draft() : detail.draft();
        String sourceTitle = parentDetail != null ? parentDetail.resume().getTitle() : summary.getTitle();
        String rawSourceMd = firstNonBlank(
                sourceDraft != null ? sourceDraft.getStructuredMarkdown() : null,
                parentDetail != null ? parentDetail.sanitizedText() : null,
                detail.draft() != null ? detail.draft().getStructuredMarkdown() : null,
                detail.sanitizedText()
        );
        String sanitizedSourceMd = ResumeSanitizer.sanitizeResumeForTailoring(rawSourceMd, sourceTitle);
        if (sanitizedSourceMd.isBlank()) {
            throw new IllegalArgumentException("未找到可用的来源母版正文，请先完善原版简历正文后再执行融合润色");
        }

        List<ResumeRewriteItemDto> allRewrites = report.getRewriteSuggestions() != null
                ? report.getRewriteSuggestions() : Collections.emptyList();
        List<ResumeRewriteItemDto> selectedRewrites = new ArrayList<>();
        if (req != null && req.getAdoptedIndexes() != null && !req.getAdoptedIndexes().isEmpty()) {
            for (Integer idx : req.getAdoptedIndexes()) {
                if (idx != null && idx >= 0 && idx < allRewrites.size()) {
                    ResumeRewriteItemDto item = allRewrites.get(idx);
                    if (item != null && !safe(item.getSuggestedRewrite()).isBlank()) {
                        selectedRewrites.add(item);
                    }
                }
            }
        }
        if (selectedRewrites.isEmpty()) {
            for (ResumeRewriteItemDto item : allRewrites) {
                if (item != null && !safe(item.getSuggestedRewrite()).isBlank()) {
                    selectedRewrites.add(item);
                }
            }
        }

        String userInstruction = req != null && req.getUserInstruction() != null
                ? ResumeSanitizer.sanitizeForExternalAi(req.getUserInstruction().trim())
                : "";
        String sysPrompt = buildComposeSystemPrompt();
        String userPrompt = buildComposeUserPrompt(report, sourceDraft, sanitizedSourceMd, selectedRewrites, userInstruction);

        AiService.AiChatResult chatResult = llmCaller.call(sysPrompt, userPrompt, false, LLM_TIMEOUT_SECONDS);
        String composed = cleanComposedResumeMarkdown(chatResult != null ? chatResult.content() : "");
        composed = truncate(ResumeSanitizer.sanitizeForExternalAi(composed), ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN);
        if (composed.length() < 60) {
            throw new IllegalStateException("AI 生成的定制成稿内容过短，已保留原内容，请稍后重试");
        }

        UserResumeService.ResumeDetailResult updated = userResumeService.updateResumeContent(
                tailoredResumeId,
                ResumeModels.UpdateResumeContentRequest.builder()
                        .structuredMarkdown(composed)
                        .build()
        );
        log.info("已完成 AI 零编造融合定制版完整简历: resumeId={}, model={}, len={}",
                tailoredResumeId, chatResult != null ? chatResult.modelUsed() : "", composed.length());
        return updated;
    }

    private static String buildComposeSystemPrompt() {
        return """
                你是「择栖 ZeQi」的资深简历执笔顾问。
                你的任务：将【求职者脱敏母版简历】与【本岗优化建议】融合改写为一篇**结构清晰、自然流畅、可直接导出 PDF 投递给 HR 的中文 Markdown 完整简历**。

                【严禁违反的硬性底线】
                1. 严格零编造：只能基于母版中的真实公司、职位、时间、学历、项目和技能重组表达；严禁虚构任何未出现过的经历、证书、数字或「真实缺口(GAP)」技能；缺少量化数字时保留 `[待补充真实数据，如：...]` 占位符。
                2. 严禁出现修改建议或底稿痕迹：输出正文必须是一份干净的正式简历，**绝对不要**出现「修改建议」「原表述」「建议改写」「定制优化表述」「请合并至对应履历位置」「母版底稿」「已为您优化」等解释性前后缀，不要重复罗列同一段经历的新旧两个版本。
                3. 严禁泄露或臆造隐私：保留原文中的 `[已脱敏姓名]` / `[已脱敏手机号]` 等占位符（若原文未含联系方式则不要写“请补回联系方式”之类的提示语，由导出抬头自动补齐）。
                4. 通用清晰排版：
                   - 顶部一行 `# 个人简历 · <针对本岗的精炼定位>`，下一行用 `> 求职意向：... | 学历：... | 意向城市：...`（仅写已有真实字段，不要把目标公司名写进简历抬头）；
                   - 依次用标准 `## ` 组织真实存在的板块（如 `## 个人优势`、`## 核心技能`、`## 工作经历`、`## 核心项目经历`、`## 教育背景`、`## 荣誉证书` 等，严格贴合求职者真实行业，不要强行套用无关栏目）；
                   - 只输出纯 Markdown 简历正文，不要输出 ```markdown 代码块标记或额外说明。
                """;
    }

    private static String buildComposeUserPrompt(
            ResumeTailorWorkbenchDto report,
            ParsedResumeDraftDto sourceDraft,
            String sanitizedSourceMd,
            List<ResumeRewriteItemDto> selectedRewrites,
            String userInstruction
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("### 一、求职者脱敏母版简历（唯一事实来源，所有公司/时间/学历/项目必须以此为准）\n");
        if (sourceDraft != null) {
            if (sourceDraft.getUserDegree() != null && !sourceDraft.getUserDegree().isBlank()) {
                sb.append("- 学历：").append(ResumeSanitizer.sanitizeField(sourceDraft.getUserDegree())).append("\n");
            }
            if (sourceDraft.getHomeCity() != null && !sourceDraft.getHomeCity().isBlank()) {
                sb.append("- 意向城市：").append(ResumeSanitizer.sanitizeField(sourceDraft.getHomeCity())).append("\n");
            }
            if (sourceDraft.getCoreSkills() != null && !sourceDraft.getCoreSkills().isEmpty()) {
                sb.append("- 真实核心技能：").append(ResumeSanitizer.joinSanitizedFields(sourceDraft.getCoreSkills(), "、")).append("\n");
            }
            if (sourceDraft.getBonusSkills() != null && !sourceDraft.getBonusSkills().isEmpty()) {
                sb.append("- 真实加分技能：").append(ResumeSanitizer.joinSanitizedFields(sourceDraft.getBonusSkills(), "、")).append("\n");
            }
        }
        sb.append("- 母版完整正文：\n").append(truncate(sanitizedSourceMd, 6000)).append("\n\n");

        sb.append("### 二、目标岗位与待融入的定制优化要点\n");
        sb.append("- 目标岗位：").append(safe(report.getTargetJobTitle())).append("\n");
        if (!safe(report.getTargetPositioning()).isBlank()) {
            sb.append("- 建议定位标题：").append(report.getTargetPositioning().trim()).append("\n");
        }
        if (!safe(report.getTailoredSummary()).isBlank()) {
            sb.append("- 定制个人优势参考：").append(report.getTailoredSummary().trim()).append("\n");
        }
        if (report.getKeywordAlignments() != null && !report.getKeywordAlignments().isEmpty()) {
            List<String> highlightKws = new ArrayList<>();
            List<String> gapKws = new ArrayList<>();
            for (ResumeKeywordAlignmentDto kw : report.getKeywordAlignments()) {
                if (kw == null || safe(kw.getKeyword()).isBlank()) continue;
                if ("GAP".equalsIgnoreCase(kw.getStatus())) {
                    gapKws.add(kw.getKeyword().trim());
                } else {
                    highlightKws.add(kw.getKeyword().trim());
                }
            }
            if (!highlightKws.isEmpty()) {
                sb.append("- 可前置突出的真实匹配关键词：").append(String.join("、", highlightKws)).append("\n");
            }
            if (!gapKws.isEmpty()) {
                sb.append("- 真实缺口词（严禁写入简历）：").append(String.join("、", gapKws)).append("\n");
            }
        }
        if (report.getPriorityOrder() != null && !report.getPriorityOrder().isEmpty()) {
            sb.append("- 建议前置展示顺序：").append(String.join("；", report.getPriorityOrder())).append("\n");
        }
        if (!selectedRewrites.isEmpty()) {
            sb.append("- 请自然融入对应经历/项目中的改写要点（替换旧表述，绝不新旧重复）：\n");
            int idx = 1;
            for (ResumeRewriteItemDto rw : selectedRewrites) {
                sb.append("  ").append(idx++).append(". [").append(safe(rw.getSection()));
                if (!safe(rw.getProjectName()).isBlank()) sb.append(" · ").append(rw.getProjectName().trim());
                sb.append("] ").append(rw.getSuggestedRewrite().trim()).append("\n");
            }
        }
        if (report.getTrimSuggestions() != null && !report.getTrimSuggestions().isEmpty()) {
            sb.append("- 建议适度弱化/精简的内容：").append(String.join("；", report.getTrimSuggestions())).append("\n");
        }
        if (!userInstruction.isBlank()) {
            sb.append("\n### 三、求职者补充要求\n").append(truncate(userInstruction, 400)).append("\n");
        }
        return ResumeSanitizer.sanitizeField(sb.toString());
    }

    static String cleanComposedResumeMarkdown(String raw) {
        if (raw == null) return "";
        String text = raw.replace("\r\n", "\n").replace('\r', '\n').trim();
        if (text.startsWith("```")) {
            int firstNl = text.indexOf('\n');
            if (firstNl > 0) {
                text = text.substring(firstNl + 1);
            }
            if (text.endsWith("```")) {
                text = text.substring(0, text.length() - 3);
            }
            text = text.trim();
        }
        // 若模型在 H1 前输出了简短礼貌开场白（如“以下是融合后的简历：”），定位首个一级标题截净
        int h1Idx = text.indexOf("\n# ");
        if (!text.startsWith("# ") && h1Idx > 0 && h1Idx < 120) {
            text = text.substring(h1Idx + 1).trim();
        }
        return text;
    }

    /**
     * 零编造、0-Token 将结构化岗位优化建议与来源原版简历合并为「岗位定制版完整简历 Markdown」，
     * 与「AI 参谋 → 简历优化与导出」共用同一合成内核，支持一键预览、打印存 PDF、导出 .md 与渲染图片简历。
     */
    public static String buildSynthesizedTailoredResumeMarkdown(
            ResumeTailorWorkbenchDto report,
            ParsedResumeDraftDto sourceDraft,
            String sourceSanitizedText
    ) {
        if (report == null) return "";
        BossJobDataEntity job = new BossJobDataEntity();
        job.setCompanyName(safe(report.getTargetCompanyName()));
        job.setJobName(safe(report.getTargetJobTitle()));

        ScoringModels.PreferenceProfileDto profile = null;
        List<ParsedResumeProjectDto> projects = Collections.emptyList();
        if (sourceDraft != null) {
            profile = ScoringModels.PreferenceProfileDto.builder()
                    .userDegree(safe(sourceDraft.getUserDegree()))
                    .homeCity(safe(sourceDraft.getHomeCity()))
                    .coreSkills(sourceDraft.getCoreSkills() != null ? sourceDraft.getCoreSkills() : Collections.emptyList())
                    .bonusSkills(sourceDraft.getBonusSkills() != null ? sourceDraft.getBonusSkills() : Collections.emptyList())
                    .build();
            if (sourceDraft.getProjects() != null) {
                projects = sourceDraft.getProjects();
            }
        }

        ResumeTailorPackDto pack = ResumeTailorPackDto.builder()
                .targetPositioning(report.getTargetPositioning())
                .tailoredSummary(report.getTailoredSummary())
                .priorityOrder(report.getPriorityOrder() != null ? report.getPriorityOrder() : Collections.emptyList())
                .rewriteSuggestions(report.getRewriteSuggestions() != null ? report.getRewriteSuggestions() : Collections.emptyList())
                .keywordAlignments(report.getKeywordAlignments() != null ? report.getKeywordAlignments() : Collections.emptyList())
                .trimSuggestions(report.getTrimSuggestions() != null ? report.getTrimSuggestions() : Collections.emptyList())
                .build();

        String cleanSource = sourceSanitizedText != null ? sourceSanitizedText.trim() : "";
        String synthesized = AiDeepAnalysisService.buildTailoredResumeMarkdown(job, profile, cleanSource, pack, projects);
        return truncate(ResumeSanitizer.sanitizeForExternalAi(synthesized), ResumeModels.MAX_STRUCTURED_MARKDOWN_LEN);
    }

    private List<BossJobDataEntity> loadPlatformJobs(String platform) {
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            List<BossJobDataEntity> list = adapterRegistry.listScoringViews(p);
            return list != null ? list : Collections.emptyList();
        }
        if (ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null) {
            List<BossJobDataEntity> list = bossService.listAllBossJobs();
            return list != null ? list : Collections.emptyList();
        }
        return Collections.emptyList();
    }

    private BossJobDataEntity loadPlatformJobById(String platform, Long id) {
        if (id == null) return null;
        String p = ScoringModels.normalizePlatform(platform);
        if (adapterRegistry != null && adapterRegistry.find(p).isPresent()) {
            return adapterRegistry.getScoringViewById(p, id);
        }
        return ScoringModels.PLATFORM_BOSS.equals(p) && bossService != null
                ? bossService.getBossJobById(id)
                : null;
    }

    private Map<Long, JobEvaluationEntity> loadLatestEvaluationsByRowId(String platform) {
        Map<Long, JobEvaluationEntity> out = new HashMap<>();
        if (evaluationMapper == null) return out;
        try {
            List<JobEvaluationEntity> rows = evaluationMapper.selectList(
                    new QueryWrapper<JobEvaluationEntity>()
                            .eq("platform", platform)
                            .isNotNull("source_row_id")
                            .orderByDesc("updated_at", "id")
            );
            if (rows == null) return out;
            for (JobEvaluationEntity row : rows) {
                if (row.getSourceRowId() == null) continue;
                JobEvaluationEntity prev = out.get(row.getSourceRowId());
                if (prev == null || ("AI_DEEP".equalsIgnoreCase(row.getEvalStage()) && !"AI_DEEP".equalsIgnoreCase(prev.getEvalStage()))) {
                    out.put(row.getSourceRowId(), row);
                }
            }
        } catch (Exception e) {
            log.debug("读取岗位评估摘要失败 (platform={}): {}", platform, e.getMessage());
        }
        return out;
    }

    private String loadStage1SummaryHint(String platform, BossJobDataEntity job, Long trackId) {
        if (evaluationMapper == null || (trackId == null && jobTrackService != null)) return "";
        try {
            JobEvaluationEntity eval = evaluationMapper.selectOne(
                    new QueryWrapper<JobEvaluationEntity>()
                            .eq("platform", platform)
                            .eq("source_row_id", job.getId())
                            .eq(trackId != null, "track_id", trackId)
                            .eq("eval_stage", "AI_DEEP")
                            .orderByDesc("updated_at", "id")
                            .last("LIMIT 1")
            );
            if (eval == null || Integer.valueOf(1).equals(eval.getStaleFlag())) return "";
            StringBuilder sb = new StringBuilder();
            if (eval.getTotalScore() != null) {
                sb.append("- AI 深度评分：").append(eval.getTotalScore()).append("（").append(safe(eval.getGrade())).append(" 级）\n");
            }
            CompanySnapshotDto snapshot = CompanyResearchService.parseSnapshot(eval.getCompanySnapshotJson());
            var current = companyResearchService != null
                    ? companyResearchService.findCachedEntity(AiDeepAnalysisService.researchKeyForJob(job)) : null;
            if (AiDeepAnalysisService.allowsStageOneProse(current != null ? current.getUserNotes() : null, snapshot)
                    && eval.getSignalsJson() != null && !eval.getSignalsJson().isBlank()) {
                sb.append("- 研判信号摘要：").append(truncate(ResumeSanitizer.sanitizeField(eval.getSignalsJson()), 800));
            }
            return sb.toString();
        } catch (Exception e) {
            return "";
        }
    }

    private static List<ResumeRewriteItemDto> readRewriteItems(JSONArray arr) {
        List<ResumeRewriteItemDto> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length() && out.size() < 8; i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String suggested = ResumeSanitizer.sanitizeForExternalAi(cleanStr(o.optString("suggestedRewrite", ""), 420));
            if (suggested.isBlank()) continue;
            out.add(ResumeRewriteItemDto.builder()
                    .section(cleanStr(o.optString("section", "项目经历"), 32))
                    .projectName(ResumeSanitizer.sanitizeField(cleanStr(o.optString("projectName", ""), 80)))
                    .originalFocus(ResumeSanitizer.sanitizeForExternalAi(cleanStr(o.optString("originalFocus", ""), 220)))
                    .suggestedRewrite(suggested)
                    .rationale(cleanStr(o.optString("rationale", ""), 200))
                    .build());
        }
        return out;
    }

    private static List<ResumeKeywordAlignmentDto> readKeywordAlignments(JSONArray arr) {
        List<ResumeKeywordAlignmentDto> out = new ArrayList<>();
        if (arr == null) return out;
        Set<String> seen = new LinkedHashSet<>();
        for (int i = 0; i < arr.length() && out.size() < 16; i++) {
            JSONObject o = arr.optJSONObject(i);
            if (o == null) continue;
            String kw = cleanStr(o.optString("keyword", ""), 48);
            if (kw.isBlank() || !seen.add(kw.toLowerCase(Locale.ROOT))) continue;
            String rawStatus = Objects.toString(o.optString("status", ""), "").trim().toUpperCase(Locale.ROOT);
            String status = switch (rawStatus) {
                case "MATCHED", "已命中" -> "MATCHED";
                case "EMPHASIZE", "可强化", "建议突出" -> "EMPHASIZE";
                case "GAP", "未命中", "缺口", "真实缺口" -> "GAP";
                default -> "EMPHASIZE";
            };
            out.add(ResumeKeywordAlignmentDto.builder()
                    .keyword(kw)
                    .status(status)
                    .actionHint(cleanStr(o.optString("actionHint", ""), 160))
                    .build());
        }
        return out;
    }

    private static List<String> readStringArray(JSONArray arr, int maxItems, int maxLen) {
        List<String> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length() && out.size() < maxItems; i++) {
            String s = ResumeSanitizer.sanitizeForExternalAi(cleanStr(arr.optString(i, ""), maxLen));
            if (!s.isBlank()) out.add(s);
        }
        return out;
    }

    private static int gradeOrder(String grade) {
        if (grade == null) return 6;
        return switch (grade.trim().toUpperCase(Locale.ROOT)) {
            case "S" -> 0;
            case "A" -> 1;
            case "B" -> 2;
            case "C" -> 3;
            case "D" -> 4;
            default -> 5;
        };
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }

    private static String cleanStr(String s, int maxLen) {
        if (s == null) return "";
        String trimmed = s.trim();
        return trimmed.length() <= maxLen ? trimmed : trimmed.substring(0, maxLen).trim();
    }

    private static String truncate(String s, int maxLen) {
        if (s == null) return "";
        return s.length() <= maxLen ? s : s.substring(0, maxLen);
    }
}
