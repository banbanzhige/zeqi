package com.zeqi.application.toolfacade;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ExploreSearchModels;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.M3DecisionModels;
import com.zeqi.application.scoring.dto.MarketInsightModels;
import com.zeqi.application.scoring.dto.Phase3Models;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.CompanyResearchCacheEntity;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.UserStarredJobEntity;
import com.zeqi.application.scoring.mapper.CompanyResearchCacheMapper;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.PlatformMonitorPlugin;
import com.zeqi.application.scoring.platform.PlatformMonitorPluginRegistry;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.BossRecommendationService;
import com.zeqi.application.scoring.service.CompanyResearchService;
import com.zeqi.application.scoring.service.ExploreSearchService;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobFeedbackService;
import com.zeqi.application.scoring.service.JobIntelService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.MarketInsightService;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import com.zeqi.application.scoring.service.StarredJobService;
import com.zeqi.application.scoring.service.UserResumeService;
import com.zeqi.application.service.BossService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.regex.Pattern;

/**
 * 择栖（ZeQi）传输无关共享意图工具门面（9 大核心「查 · 择 · 研」工具）。
 * <p>
 * 当前服务于本地 MCP Server（{@code /api/mcp}），并预留给后续 {@code v1.3.0} 内置
 * LangChain4j 智能体直接包装复用，确保查询口径、脱敏防线、风控护栏与跨平台 {@code job_ref} 语义单一真相。
 */
@Slf4j
@Service
public class ZeQiToolFacade {

    public static final String TOOL_MARKET_INSIGHTS = "zeqi_market_insights";
    public static final String TOOL_LIST_TRACKS = "zeqi_list_tracks";
    public static final String TOOL_LIST_JOBS = "zeqi_list_jobs";
    public static final String TOOL_GET_JOB_DETAIL = "zeqi_get_job_detail";
    public static final String TOOL_GET_RESUME = "zeqi_get_resume";
    public static final String TOOL_GET_DAILY_STATUS = "zeqi_get_daily_status";
    public static final String TOOL_EXPLORE_JOBS = "zeqi_explore_jobs";
    public static final String TOOL_SAVE_JOB_INTEL = "zeqi_save_job_intel";
    public static final String TOOL_SAVE_RESUME_ADVICE = "zeqi_save_resume_advice";

    private static final DateTimeFormatter COMM_TS_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm");

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private MarketInsightService marketInsightService;

    @Autowired(required = false)
    private ExploreSearchService exploreSearchService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private JobEvaluationMapper evaluationMapper;

    @Autowired(required = false)
    private StarredJobService starredJobService;

    @Autowired(required = false)
    private ApplicationTrackerService trackerService;

    @Autowired(required = false)
    private JobApplicationTrackerMapper trackerMapper;

    @Autowired(required = false)
    private PlatformCommSyncService commSyncService;

    @Autowired(required = false)
    private JobFeedbackService jobFeedbackService;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired(required = false)
    private JobIntelService jobIntelService;

    @Autowired(required = false)
    private CompanyResearchService companyResearchService;

    @Autowired(required = false)
    private CompanyResearchCacheMapper companyResearchCacheMapper;

    @Autowired(required = false)
    private JobAnalysisQueueService analysisQueueService;

    @Autowired(required = false)
    private UserResumeService userResumeService;

    @Autowired(required = false)
    private ResumeResolutionService resumeResolutionService;

    @Autowired(required = false)
    private PlatformMonitorPluginRegistry monitorPluginRegistry;

    /** 可选的外部实网探索冷却检查钩子（由 MCP 协议层注入 30s 节流保护） */
    private volatile Runnable liveExploreRateLimiter;

    public void setLiveExploreRateLimiter(Runnable liveExploreRateLimiter) {
        this.liveExploreRateLimiter = liveExploreRateLimiter;
    }

    // ==================== 测试注入钩子 ====================

    public void setAdapterRegistryForTesting(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    public void setMarketInsightServiceForTesting(MarketInsightService marketInsightService) {
        this.marketInsightService = marketInsightService;
    }

    public void setExploreSearchServiceForTesting(ExploreSearchService exploreSearchService) {
        this.exploreSearchService = exploreSearchService;
    }

    public void setJobTrackServiceForTesting(JobTrackService jobTrackService) {
        this.jobTrackService = jobTrackService;
    }

    public void setPreferenceProfileServiceForTesting(PreferenceProfileService preferenceProfileService) {
        this.preferenceProfileService = preferenceProfileService;
    }

    public void setEvaluationMapperForTesting(JobEvaluationMapper evaluationMapper) {
        this.evaluationMapper = evaluationMapper;
    }

    public void setStarredJobServiceForTesting(StarredJobService starredJobService) {
        this.starredJobService = starredJobService;
    }

    public void setTrackerServiceForTesting(ApplicationTrackerService trackerService) {
        this.trackerService = trackerService;
    }

    public void setTrackerMapperForTesting(JobApplicationTrackerMapper trackerMapper) {
        this.trackerMapper = trackerMapper;
    }

    public void setCommSyncServiceForTesting(PlatformCommSyncService commSyncService) {
        this.commSyncService = commSyncService;
    }

    public void setJobFeedbackServiceForTesting(JobFeedbackService jobFeedbackService) {
        this.jobFeedbackService = jobFeedbackService;
    }

    public void setJobChangeLogServiceForTesting(JobChangeLogService jobChangeLogService) {
        this.jobChangeLogService = jobChangeLogService;
    }

    public void setJobIntelServiceForTesting(JobIntelService jobIntelService) {
        this.jobIntelService = jobIntelService;
    }

    public void setCompanyResearchServiceForTesting(CompanyResearchService companyResearchService) {
        this.companyResearchService = companyResearchService;
    }

    public void setCompanyResearchCacheMapperForTesting(CompanyResearchCacheMapper companyResearchCacheMapper) {
        this.companyResearchCacheMapper = companyResearchCacheMapper;
    }

    public void setAnalysisQueueServiceForTesting(JobAnalysisQueueService analysisQueueService) {
        this.analysisQueueService = analysisQueueService;
    }

    public void setUserResumeServiceForTesting(UserResumeService userResumeService) {
        this.userResumeService = userResumeService;
    }

    public void setResumeResolutionServiceForTesting(ResumeResolutionService resumeResolutionService) {
        this.resumeResolutionService = resumeResolutionService;
    }

    public void setMonitorPluginRegistryForTesting(PlatformMonitorPluginRegistry monitorPluginRegistry) {
        this.monitorPluginRegistry = monitorPluginRegistry;
    }

    // ==================== 1. 查：市场行情摸底 ====================

    public Map<String, Object> marketInsights(String city, String trackOrKeyword, String platform) {
        if (marketInsightService == null) {
            throw new IllegalStateException("市场行情服务尚未就绪");
        }
        String normCity = ZeQiToolModels.trimToNull(city);
        String rawTrackOrKw = ZeQiToolModels.trimToNull(trackOrKeyword);
        String normPlatform = ZeQiToolModels.trimToNull(platform);
        String platformOrAll = normPlatform == null || "all".equalsIgnoreCase(normPlatform)
                ? "all"
                : ScoringModels.normalizePlatform(normPlatform);

        Long resolvedTrackId = null;
        String resolvedKeyword = null;
        if (rawTrackOrKw != null) {
            Long parsedId = parsePositiveLong(rawTrackOrKw);
            if (parsedId != null && (jobTrackService == null || jobTrackService.getTrackEntityById(parsedId) != null)) {
                resolvedTrackId = parsedId;
            } else {
                Long matchedTrackId = findTrackIdByName(rawTrackOrKw);
                if (matchedTrackId != null) {
                    resolvedTrackId = matchedTrackId;
                } else {
                    resolvedKeyword = rawTrackOrKw;
                }
            }
        }

        MarketInsightService.InsightSampleBundle bundle = marketInsightService.collectSampleBundle(
                platformOrAll,
                null,
                null,
                normCity,
                null,
                null,
                null,
                null,
                resolvedKeyword,
                false,
                90,
                false,
                null,
                null,
                false,
                resolvedTrackId,
                null
        );
        MarketInsightModels.MarketInsightResponse resp = bundle != null ? bundle.response() : null;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("query", Map.of(
                "city", normCity != null ? normCity : "全部城市",
                "trackId", resolvedTrackId != null ? resolvedTrackId : 0L,
                "keyword", resolvedKeyword != null ? resolvedKeyword : "",
                "platform", platformOrAll
        ));
        if (resp == null) {
            out.put("sampleCount", 0);
            out.put("message", "暂无匹配的本地岗位样本，可先执行采集或使用 zeqi_explore_jobs 获取实时样本");
            return out;
        }

        if (resp.getMeta() != null) {
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("uniqueJobCount", resp.getMeta().getUniqueJobCount());
            meta.put("activeJobCount", resp.getMeta().getActiveJobCount());
            meta.put("salaryValidCount", resp.getMeta().getSalaryValidCount());
            meta.put("crossPlatform", resp.getMeta().isCrossPlatform());
            meta.put("includedPlatforms", resp.getMeta().getIncludedPlatforms());
            meta.put("confidence", resp.getMeta().getConfidence());
            out.put("meta", meta);
        }
        if (resp.getKpi() != null) {
            Map<String, Object> kpi = new LinkedHashMap<>();
            kpi.put("uniqueJobs", resp.getKpi().getUniqueJobs());
            kpi.put("activeJobs", resp.getKpi().getActiveJobs());
            kpi.put("salaryP25K", resp.getKpi().getSalaryP25K());
            kpi.put("salaryMedianK", resp.getKpi().getSalaryMedianK());
            kpi.put("salaryP75K", resp.getKpi().getSalaryP75K());
            kpi.put("salaryAvgK", resp.getKpi().getSalaryAvgK());
            kpi.put("salaryValidCount", resp.getKpi().getSalaryValidCount());
            kpi.put("expectedSalaryMinK", resp.getKpi().getExpectedSalaryMinK());
            kpi.put("expectedSalaryMaxK", resp.getKpi().getExpectedSalaryMaxK());
            kpi.put("activeHrRatioPct", resp.getKpi().getActiveHrRatioPct());
            out.put("kpi", kpi);
        }

        List<MarketInsightModels.SkillFrequencyItem> skills = resp.getTopSkills() != null ? resp.getTopSkills() : List.of();
        out.put("topSkills", skills.size() > 20 ? skills.subList(0, 20) : skills);
        out.put("topGapSkills", resp.getTopGapSkills() != null ? resp.getTopGapSkills() : List.of());
        out.put("platformComparison", resp.getPlatformBreakdown() != null ? resp.getPlatformBreakdown() : List.of());
        out.put("experienceStats", resp.getExperienceStats() != null ? resp.getExperienceStats() : List.of());
        out.put("degreeBreakdown", resp.getDegreeBreakdown() != null ? resp.getDegreeBreakdown() : List.of());
        out.put("salaryHistogram", resp.getSalaryHistogram() != null ? resp.getSalaryHistogram() : List.of());
        List<MarketInsightModels.ActiveCompanyItem> activeCompanies =
                resp.getTopActiveCompanies() != null ? resp.getTopActiveCompanies() : List.of();
        out.put("topActiveCompanies", activeCompanies.size() > 10 ? activeCompanies.subList(0, 10) : activeCompanies);
        return out;
    }

    // ==================== 2. 择：列出求职方向与权重配置 ====================

    public Map<String, Object> listTracks(boolean includeDisabled) {
        if (jobTrackService == null) {
            throw new IllegalStateException("求职方向服务尚未就绪");
        }
        List<JobTrackModels.JobTrackDto> tracks = jobTrackService.listTracks(null);
        List<Map<String, Object>> items = new ArrayList<>();
        for (JobTrackModels.JobTrackDto track : tracks) {
            if (track == null) continue;
            if (!includeDisabled && !track.isEnabled()) continue;
            ScoringModels.PreferenceProfileDto profile = safeGetProfileForTrack(track.getId());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("trackId", track.getId());
            row.put("name", track.getName());
            row.put("enabled", track.isEnabled());
            row.put("isDefault", track.isDefault());
            row.put("priority", track.getPriority());
            row.put("quotaWeight", track.getQuotaWeight());
            row.put("platforms", track.getPlatforms() != null ? track.getPlatforms() : List.of());
            row.put("searchKeywords", track.getSearchKeywords() != null ? track.getSearchKeywords() : List.of());
            row.put("homeCity", track.getHomeCity());
            row.put("expectedSalaryMinK", track.getExpectedSalaryMinK());
            row.put("expectedSalaryMaxK", track.getExpectedSalaryMaxK());
            row.put("resumeId", track.getResumeId());
            row.put("resumeTitle", track.getResumeId() != null ? anonymousResumeLabel(track.getResumeId(), "MASTER") : null);
            row.put("matchedJobCount", track.getMatchedJobCount());
            row.put("sGradeCount", track.getSGradeCount());
            row.put("aGradeCount", track.getAGradeCount());
            if (profile != null) {
                Map<String, Object> pref = new LinkedHashMap<>();
                pref.put("presetMode", profile.getPresetMode());
                pref.put("targetRoles", profile.getTargetRoles());
                pref.put("targetLevels", profile.getTargetLevels());
                pref.put("coreSkills", profile.getCoreSkills());
                pref.put("bonusSkills", profile.getBonusSkills());
                pref.put("excludeKeywords", profile.getExcludeKeywords());
                pref.put("hardFloorSalaryK", profile.getHardFloorSalaryK());
                pref.put("preferredDistricts", profile.getPreferredDistricts());
                pref.put("remotePreference", profile.getRemotePreference());
                pref.put("subjectiveRatio", profile.getSubjectiveRatio());
                pref.put("dimensionStars", profile.getDimensionStars());
                pref.put("weights", profile.getWeights());
                pref.put("hardVetoRules", profile.getHardVetoRules());
                row.put("preference", pref);
            }
            items.add(row);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", items.size());
        out.put("tracks", items);
        return out;
    }

    // ==================== 3. 择：分页列出精简岗位摘要 ====================

    public Map<String, Object> listJobs(
            Long trackId,
            String platform,
            String minGrade,
            String status,
            String keyword,
            String company,
            String sortBy,
            Integer limit,
            Integer offset
    ) {
        if (adapterRegistry == null) {
            throw new IllegalStateException("平台岗位适配器尚未就绪");
        }
        int safeLimit = ZeQiToolModels.clamp(limit, ZeQiToolModels.DEFAULT_JOB_LIST_LIMIT, 1, ZeQiToolModels.MAX_JOB_LIST_LIMIT);
        int safeOffset = Math.max(0, offset != null ? offset : 0);
        String normPlatform = ZeQiToolModels.trimToNull(platform);
        String targetPlatform = normPlatform == null || "all".equalsIgnoreCase(normPlatform)
                ? null
                : ScoringModels.normalizePlatform(normPlatform);
        String normMinGrade = normalizeGradeOrNull(minGrade);
        String normStatus = ZeQiToolModels.trimToNull(status) == null
                ? "ACTIVE"
                : status.trim().toUpperCase(Locale.ROOT);
        String normKeyword = ZeQiToolModels.trimToNull(keyword);
        String normCompany = ZeQiToolModels.trimToNull(company);
        String normSort = ZeQiToolModels.trimToNull(sortBy) == null
                ? "score"
                : sortBy.trim().toLowerCase(Locale.ROOT);

        requireValidTrackIfExplicit(trackId);
        long defaultTrackId = jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : JobTrackModels.DEFAULT_TRACK_ID;
        long effectiveTrackId = trackId != null ? trackId : defaultTrackId;
        List<String> trackKeywords = resolveTrackKeywordsQuietly(trackId != null ? effectiveTrackId : null);

        List<PlatformJobAdapter> adapters = targetPlatform != null
                ? List.of(adapterRegistry.getRequired(targetPlatform))
                : adapterRegistry.listAllAdapters();

        Map<String, UserStarredJobEntity> starredMap = starredJobService != null
                ? starredJobService.loadAllStarredByCompositeKey()
                : Collections.emptyMap();
        Map<String, JobApplicationTrackerEntity> trackerMap = loadAllActiveTrackersByCompositeKey();
        Map<String, EvalPair> evalMap = loadEvalPairsForTrack(targetPlatform, effectiveTrackId);

        List<JobCandidateRow> matched = new ArrayList<>();
        for (PlatformJobAdapter adapter : adapters) {
            String p = adapter.platform();
            BossService.BlacklistSnapshot blacklist = PlatformJobAdapter.blacklistSnapshotOf(adapter);
            List<CanonicalJob> rawJobs = adapter.listAllJobs();
            if (rawJobs == null || rawJobs.isEmpty()) continue;
            List<CanonicalJob> deduped = CanonicalJob.deduplicateByJobKey(
                    rawJobs,
                    j -> nonBlankKey(j, p),
                    j -> CanonicalJob.latestObservation(j.getLastSeenAt(), j.getFirstSeenAt(), j.getCreatedAt()),
                    CanonicalJob::getId
            );
            for (CanonicalJob job : deduped) {
                if (job == null) continue;
                BossJobDataEntity view = job.toScoringView();
                if (trackId != null && trackId > 0
                        && !JobTrackService.jobBelongsToTrack(view, effectiveTrackId, defaultTrackId, trackKeywords)) {
                    continue;
                }
                if (!"IGNORED".equals(normStatus) && !"ALL".equals(normStatus)) {
                    if (!BossRecommendationService.liveBlacklistHits(view, blacklist).isEmpty()) {
                        continue;
                    }
                }

                String jobKey = nonBlankKey(job, p);
                String compositeKey = p + ":" + jobKey;
                boolean starred = starredMap.containsKey(StarredJobService.compositeKey(p, jobKey));
                JobApplicationTrackerEntity tracker = trackerMap.get(compositeKey);
                String derivedStatus = deriveJobStatus(job, starred, tracker);
                if (!matchesStatusFilter(normStatus, derivedStatus, job, starred, tracker)) {
                    continue;
                }
                if (normKeyword != null && !matchesKeyword(job, normKeyword)) {
                    continue;
                }
                if (normCompany != null && !containsIgnoreCase(job.getCompanyName(), normCompany)) {
                    continue;
                }

                EvalPair evalPair = evalMap.get(compositeKey);
                JobEvaluationEntity primaryEval = evalPair != null ? evalPair.primary() : null;
                String grade = primaryEval != null ? primaryEval.getGrade() : null;
                if (normMinGrade != null && gradeRank(grade) < gradeRank(normMinGrade)) {
                    continue;
                }
                matched.add(new JobCandidateRow(p, jobKey, job, evalPair, starred, tracker, derivedStatus));
            }
        }

        Comparator<JobCandidateRow> comparator = switch (normSort) {
            case "latest" -> Comparator.comparing(
                    (JobCandidateRow r) -> CanonicalJob.latestObservation(
                            r.job.getLastSeenAt(), r.job.getFirstSeenAt(), r.job.getCreatedAt()),
                    Comparator.nullsLast(Comparator.reverseOrder()));
            default -> Comparator.comparingDouble((JobCandidateRow r) -> r.primaryScore()).reversed()
                    .thenComparing(
                            r -> CanonicalJob.latestObservation(
                                    r.job.getLastSeenAt(), r.job.getFirstSeenAt(), r.job.getCreatedAt()),
                            Comparator.nullsLast(Comparator.reverseOrder()));
        };
        matched.sort(comparator);

        int total = matched.size();
        int from = Math.min(safeOffset, total);
        int to = Math.min(from + safeLimit, total);
        List<Map<String, Object>> pageItems = new ArrayList<>();
        for (int i = from; i < to; i++) {
            pageItems.add(toCompactJobSummary(matched.get(i)));
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", total);
        out.put("limit", safeLimit);
        out.put("offset", safeOffset);
        out.put("hasMore", to < total);
        out.put("trackId", effectiveTrackId);
        out.put("statusFilter", normStatus);
        out.put("items", pageItems);
        return out;
    }

    // ==================== 4. 择 / 研：单个岗位完整详情 ====================

    public Map<String, Object> getJobDetail(
            String jobRef,
            String platform,
            Long jobId,
            String jobKey,
            Long trackId,
            ToolExecutionContext ctx
    ) {
        JobRefParser.ResolvedJob resolved = JobRefParser.resolve(adapterRegistry, jobRef, platform, jobId, jobKey);
        String p = resolved.platform();
        CanonicalJob job = resolved.job();
        String key = nonBlankKey(job, p);
        long effectiveTrackId = resolveEffectiveTrackId(trackId);
        boolean sanitizeNotes = ctx == null || ctx.sanitizeNotesOutput();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("jobRef", resolved.jobRef());
        out.put("platform", p);
        out.put("platformLabel", ScoringModels.platformLabel(p));
        out.put("jobId", job.getId());
        out.put("jobKey", key);
        out.put("trackId", effectiveTrackId);

        Map<String, Object> basic = new LinkedHashMap<>();
        basic.put("title", job.getJobName());
        basic.put("company", job.getCompanyName());
        basic.put("salary", job.getSalary());
        basic.put("location", job.getLocation());
        basic.put("district", job.getBusinessDistrict());
        basic.put("companyAddress", job.getCompanyAddress());
        basic.put("experience", job.getExperience());
        basic.put("degree", job.getDegree());
        basic.put("industry", job.getIndustry());
        basic.put("financingStage", job.getFinancingStage());
        basic.put("companyScale", job.getCompanyScale());
        basic.put("hrName", job.getHrName());
        basic.put("hrPosition", job.getHrPosition());
        basic.put("hrActiveStatus", job.getHrActiveStatus());
        basic.put("deliveryStatus", job.getDeliveryStatus());
        basic.put("observationStatus", job.getObservationStatus());
        basic.put("recruitmentStatus", job.getRecruitmentStatus());
        basic.put("jobLabels", job.getJobLabels());
        basic.put("jobUrl", job.getJobUrl());
        basic.put("firstSeenAt", job.getFirstSeenAt());
        basic.put("lastSeenAt", job.getLastSeenAt());
        basic.put("seenCount", job.getSeenCount());
        if (job.getDeadlineAt() != null) basic.put("deadlineAt", job.getDeadlineAt());
        if (job.getRecruitmentType() != null) basic.put("recruitmentType", job.getRecruitmentType());
        if (job.getMajorRequirements() != null) basic.put("majorRequirements", job.getMajorRequirements());
        out.put("job", basic);
        out.put("jobDescription", ZeQiToolModels.truncateChars(job.getJobDescription(), ZeQiToolModels.MAX_JD_DETAIL_CHARS));

        // 10 维打分拆解（严格按目标 track_id 隔离，绝不跨方向补分）
        EvalPair evalPair = loadSingleJobEvalPair(p, key, effectiveTrackId);
        if (evalPair != null && evalPair.preScreen != null) {
            out.put("preScreenEvaluation", buildEvaluationDetailMap(evalPair.preScreen, false, sanitizeNotes));
        }
        if (evalPair != null && evalPair.aiDeep != null) {
            out.put("aiDeepEvaluation", buildEvaluationDetailMap(evalPair.aiDeep, true, sanitizeNotes));
        }
        JobEvaluationEntity primary = evalPair != null ? evalPair.primary() : null;
        if (primary != null) {
            out.put("unknownDimensionCount", countUnknownDimensions(primary));
            out.put("coverageRatio", primary.getCoverageRatio() != null ? primary.getCoverageRatio() : 0.0);
        }

        // 异动历史（薪资涨跌 / 门槛变化 / 急招 / 停招 / JD 改动）
        if (jobChangeLogService != null) {
            List<ScoringModels.JobChangeItemDto> changes = jobChangeLogService.loadChangesForJob(p, key, 20);
            out.put("changeHistory", changes != null ? changes : List.of());
        } else {
            out.put("changeHistory", List.of());
        }

        // 已有“一岗一档”一手情报（含嵌套 structuredFacts 统一构建脱敏 DTO，严禁原对象直出）
        if (jobIntelService != null) {
            List<M3DecisionModels.JobIntelLogDto> logs = jobIntelService.listIntelLogs(p, key);
            List<Map<String, Object>> intelItems = new ArrayList<>();
            for (M3DecisionModels.JobIntelLogDto item : logs) {
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("id", item.getId());
                m.put("sourceType", item.getSourceType());
                m.put("sourceTypeLabel", item.getSourceTypeLabel());
                m.put("title", maybeSanitize(item.getTitle(), sanitizeNotes));
                m.put("content", maybeSanitize(item.getContent(), sanitizeNotes));
                m.put("structuredFacts", sanitizeStructuredFacts(item.getStructuredFacts(), sanitizeNotes));
                m.put("createdAt", item.getCreatedAt());
                intelItems.add(m);
            }
            out.put("intelLogs", intelItems);
            out.put("mergedStructuredFacts", sanitizeStructuredFacts(JobIntelService.mergeStructuredFacts(logs), sanitizeNotes));
        } else {
            out.put("intelLogs", List.of());
        }

        // 公司背调缓存摘要（嵌套 snapshot.userNotes 与 redFlags 统一构建脱敏输出 DTO）
        CompanyResearchCacheEntity companyCache = findCompanyCacheForJob(job, evalPair != null ? evalPair.aiDeep : null);
        if (companyCache != null) {
            Map<String, Object> cacheMap = new LinkedHashMap<>();
            cacheMap.put("companyName", companyCache.getCompanyName());
            cacheMap.put("legalEntityName", companyCache.getLegalEntityName());
            cacheMap.put("updatedAt", companyCache.getUpdatedAt());
            cacheMap.put("snapshot", sanitizeCompanySnapshot(CompanyResearchService.parseSnapshot(companyCache.getSnapshotJson()), sanitizeNotes));
            cacheMap.put("redFlags", sanitizeRedFlags(CompanyResearchService.parseRedFlags(companyCache.getRedFlagsJson()), sanitizeNotes));
            cacheMap.put("userNotes", maybeSanitize(companyCache.getUserNotes(), sanitizeNotes));
            out.put("companyResearch", cacheMap);
        }

        // 投后跟进状态
        if (trackerService != null) {
            Phase3Models.ApplicationTrackerDto tracker = trackerService.getTrackerByJobKey(p, key);
            if (tracker != null) {
                Map<String, Object> t = new LinkedHashMap<>();
                t.put("stage", tracker.getStage());
                t.put("stageLabel", tracker.getStageLabel());
                t.put("resumeSentStatus", tracker.getResumeSentStatus());
                t.put("interviewRound", tracker.getInterviewRound());
                t.put("nextActionAt", tracker.getNextActionAt());
                t.put("salaryNotes", maybeSanitize(tracker.getSalaryNotes(), sanitizeNotes));
                t.put("userNotes", maybeSanitize(tracker.getUserNotes(), sanitizeNotes));
                t.put("appliedAt", tracker.getAppliedAt());
                out.put("tracker", t);
            }
        }

        // 星标状态（复用 StarredJobService.compositeKey 竖线键格式）
        if (starredJobService != null) {
            Map<String, UserStarredJobEntity> starredMap = starredJobService.loadAllStarredByCompositeKey();
            UserStarredJobEntity starred = starredMap.get(StarredJobService.compositeKey(p, key));
            out.put("starred", starred != null);
            if (starred != null && starred.getNote() != null && !starred.getNote().isBlank()) {
                out.put("starNote", maybeSanitize(starred.getNote(), sanitizeNotes));
            }
        }

        // 已有定制简历建议摘要（匿名标识防文件名泄露）
        if (userResumeService != null && job.getId() != null) {
            var existingTailored = userResumeService.findTailoredResumeForJob(p, job.getId(), effectiveTrackId);
            if (existingTailored != null) {
                Map<String, Object> tail = new LinkedHashMap<>();
                tail.put("savedResumeId", existingTailored.getId());
                tail.put("title", anonymousResumeLabel(existingTailored.getId(), existingTailored.getResumeKind()));
                tail.put("updatedAt", existingTailored.getUpdatedAt());
                out.put("existingResumeAdvice", tail);
            }
        }

        return out;
    }

    // ==================== 5. 择 / 研：强制脱敏简历快照 ====================

    public Map<String, Object> getResume(Long trackId) {
        if (userResumeService == null) {
            throw new IllegalStateException("简历中心服务尚未就绪");
        }
        // 显式指定 track_id 时严格校验方向存在性，绝不静默回退到默认母版
        requireValidTrackIfExplicit(trackId);
        Long resolvedResumeId = null;
        String resolvedSource = "ACTIVE_RESUME";

        if (trackId != null) {
            if (resumeResolutionService != null) {
                try {
                    ResumeResolutionService.ResolvedResumeSnapshot snap = resumeResolutionService.resolve(
                            ResumeResolutionService.ResumeContext.forJobAndTrack(null, null, trackId, null, null));
                    if (snap != null && snap.resumeId() != null) {
                        resolvedResumeId = snap.resumeId();
                        resolvedSource = snap.source();
                    }
                } catch (Exception e) {
                    log.debug("按 trackId={} 解析简历快照回退默认母版: {}", trackId, e.getMessage());
                }
            }
            if (resolvedResumeId == null && jobTrackService != null) {
                JobTrackEntity track = jobTrackService.getTrackEntityById(trackId);
                if (track != null && track.getResumeId() != null) {
                    resolvedResumeId = track.getResumeId();
                    resolvedSource = ResumeResolutionService.SOURCE_TRACK_BOUND;
                }
            }
        }

        if (resolvedResumeId == null) {
            resolvedResumeId = userResumeService.getCurrentProfileActiveResumeId();
            if (resolvedResumeId != null) {
                resolvedSource = ResumeResolutionService.SOURCE_ACTIVE_RESUME;
            }
        }
        if (resolvedResumeId == null) {
            resolvedResumeId = userResumeService.resolveGlobalDefaultMasterResumeId(true);
            resolvedSource = "DEFAULT_MASTER";
        }
        if (resolvedResumeId == null) {
            throw new IllegalArgumentException("尚未上传或创建本地简历母版，请先在择栖「简历中心」上传或创建一份简历");
        }

        UserResumeService.ResumeDetailResult detail = userResumeService.getResumeDetail(resolvedResumeId);
        if (detail == null || detail.resume() == null) {
            throw new IllegalArgumentException("未找到对应简历档案：resumeId=" + resolvedResumeId);
        }

        // 硬安全红线：与 ResumeTailorService 对齐，优先读取最新编辑的 structuredMarkdown；
        // 若用户已手动编辑（含主动清空）过正文，则以当前 structuredMarkdown 为唯一真相，绝不回退旧 sanitizedText；
        // 先剥离自动生成的档案名首行标题（# <resumeTitle>），再强制执行完整脱敏，绝不暴露未脱敏原文、文件路径或原始文件名
        String rawResumeTitle = detail.resume().getTitle();
        String rawFileBaseName = stripFileExtension(detail.resume().getFileName());
        String rawBaseText;
        if (detail.resume().isManuallyEditedText()) {
            rawBaseText = detail.draft() != null ? safe(detail.draft().getStructuredMarkdown()) : "";
        } else {
            rawBaseText = firstNonBlank(
                    detail.draft() != null ? detail.draft().getStructuredMarkdown() : null,
                    detail.sanitizedText(),
                    detail.summaryText()
            );
        }
        String headingStrippedText = stripAutoTitleHeading(rawBaseText, rawResumeTitle, rawFileBaseName);
        ResumeSanitizer.SanitizeReport textReport =
                ResumeSanitizer.sanitizeResumeWithReportForExternalAi(headingStrippedText, rawResumeTitle);

        String cleanedSummary = stripAutoTitleHeading(safe(detail.summaryText()), rawResumeTitle, rawFileBaseName);
        String sanitizedSummary = ResumeSanitizer
                .sanitizeResumeWithReportForExternalAi(cleanedSummary, rawResumeTitle)
                .sanitizedText();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("hardSanitized", true);
        out.put("resumeId", detail.resume().getId());
        // 对外一律使用匿名档案标识，避免文件名派生的简历标题（如「张三_求职简历」）泄露真实姓名
        out.put("title", anonymousResumeLabel(detail.resume().getId(), detail.resume().getResumeKind()));
        out.put("resumeKind", detail.resume().getResumeKind());
        out.put("trackId", trackId);
        out.put("resolvedSource", resolvedSource);
        out.put("roleTags", sanitizeStringList(detail.resume().getRoleTags()));
        out.put("summaryText", sanitizedSummary);
        out.put("draft", sanitizeDraft(detail.draft(), rawResumeTitle, rawFileBaseName));
        out.put("sanitizedText", ZeQiToolModels.truncateChars(textReport.sanitizedText(), 14000));
        out.put("sanitizeSummary", textReport.summary());
        out.put("updatedAt", detail.resume().getUpdatedAt());
        return out;
    }

    // ==================== 6. 择 / 日常：每日求职态势总览 ====================

    public Map<String, Object> getDailyStatus(Integer silentDays, Integer limit, ToolExecutionContext ctx) {
        int safeSilentDays = ZeQiToolModels.clamp(silentDays, 3, 1, 30);
        int safeLimit = ZeQiToolModels.clamp(limit, ZeQiToolModels.DEFAULT_DAILY_LIST_LIMIT, 1, ZeQiToolModels.MAX_DAILY_LIST_LIMIT);
        boolean sanitizeNotes = ctx == null || ctx.sanitizeNotesOutput();

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("generatedAt", LocalDateTime.now());

        // 1. 投递漏斗统计
        if (trackerService != null) {
            Map<String, Object> pipeline = new LinkedHashMap<>(trackerService.getPipelineSummary());
            Object rawItems = pipeline.get("items");
            if (rawItems instanceof List<?> list) {
                List<Map<String, Object>> sanitizedItems = new ArrayList<>();
                for (Object obj : list) {
                    if (obj instanceof Phase3Models.ApplicationTrackerDto dto) {
                        Map<String, Object> item = new LinkedHashMap<>();
                        item.put("jobRef", JobRefParser.format(dto.getPlatform(), dto.getJobKey(), dto.getSourceRowId()));
                        item.put("platform", dto.getPlatform());
                        item.put("company", dto.getCompanyName());
                        item.put("title", dto.getJobName());
                        item.put("salary", dto.getSalary());
                        item.put("stage", dto.getStage());
                        item.put("stageLabel", dto.getStageLabel());
                        item.put("interviewRound", dto.getInterviewRound());
                        item.put("nextActionAt", dto.getNextActionAt());
                        item.put("userNotes", maybeSanitize(dto.getUserNotes(), sanitizeNotes));
                        sanitizedItems.add(item);
                    }
                }
                pipeline.put("items", sanitizedItems);
            }
            out.put("pipeline", pipeline);
        }

        // 2. 沟通动态：待我回复 & 沉默超时
        if (commSyncService != null) {
            M3DecisionModels.OffersBadgeSummaryDto badge = commSyncService.getBadgeSummary();
            out.put("commsBadge", badge);

            PlatformCommSyncService.SnapshotFeedResult feed = commSyncService.loadSnapshotFeed(null, "ALL");
            List<Map<String, Object>> awaitingYou = new ArrayList<>();
            List<Map<String, Object>> silentThreads = new ArrayList<>();
            LocalDateTime silentCutoff = LocalDateTime.now().minusDays(safeSilentDays);

            if (feed != null && feed.items() != null) {
                for (M3DecisionModels.PlatformCommSnapshotDto dto : feed.items()) {
                    if (dto == null || dto.isSuspectedNoise()) continue;
                    // 已忽略、已结束或已拒绝的收尾会话不得重新进入待回复或沉默提醒
                    if (PlatformCommSyncService.CLAIM_DISMISSED.equals(dto.getClaimStatus())
                            || PlatformCommSyncService.FOLLOWUP_DONE.equals(dto.getFollowupState())
                            || PlatformCommSyncService.COMM_REJECTED.equals(dto.getCommStatus())) {
                        continue;
                    }
                    boolean needsReply = PlatformCommSyncService.FOLLOWUP_AWAITING_YOU.equals(dto.getFollowupState())
                            || PlatformCommSyncService.FOLLOWUP_NEEDS_HUMAN.equals(dto.getFollowupState())
                            || PlatformCommSyncService.COMM_INTERVIEW_INVITED.equals(dto.getCommStatus())
                            || dto.getUnreadCount() > 0;
                    if (needsReply && awaitingYou.size() < safeLimit) {
                        awaitingYou.add(toCompactCommItem(dto, sanitizeNotes));
                    } else if ((PlatformCommSyncService.FOLLOWUP_FOLLOWUP_DUE.equals(dto.getFollowupState())
                            || PlatformCommSyncService.FOLLOWUP_AWAITING_HR.equals(dto.getFollowupState()))
                            && silentThreads.size() < safeLimit) {
                        LocalDateTime lastAct = parseCommTime(dto.getLastActivityAt());
                        boolean isSilent = PlatformCommSyncService.FOLLOWUP_FOLLOWUP_DUE.equals(dto.getFollowupState())
                                ? (lastAct == null || !lastAct.isAfter(silentCutoff))
                                : (lastAct != null && lastAct.isBefore(silentCutoff));
                        if (isSilent) {
                            silentThreads.add(toCompactCommItem(dto, sanitizeNotes));
                        }
                    }
                }
            }
            out.put("awaitingReply", awaitingYou);
            out.put("silentThreads", silentThreads);
            out.put("silentThresholdDays", safeSilentDays);
        }

        // 3. 即将到期的央国企截止提醒（未来 7 天内）
        out.put("upcomingDeadlines", collectUpcomingSoeDeadlines(7, safeLimit));

        // 4. 近 30 天常拒原因 Top 3
        if (jobFeedbackService != null) {
            JobFeedbackService.FeedbackInsightsDto insights = jobFeedbackService.getInsights(30, null);
            if (insights != null) {
                Map<String, Object> fb = new LinkedHashMap<>();
                fb.put("totalCount", insights.getTotalCount());
                List<JobFeedbackService.ReasonStatDto> reasons = insights.getReasonDistribution() != null
                        ? insights.getReasonDistribution() : List.of();
                fb.put("topReasons", reasons.size() > 3 ? reasons.subList(0, 3) : reasons);
                out.put("recentFeedbackSummary", fb);
            }
        }

        // 5. 7 平台健康与任务中心概览（严禁输出 Cookie 或凭证）
        if (monitorPluginRegistry != null) {
            List<Map<String, Object>> platforms = new ArrayList<>();
            for (PlatformMonitorPlugin plugin : monitorPluginRegistry.all()) {
                Map<String, Object> status = plugin.queueStatus();
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("platform", plugin.platform());
                row.put("label", ScoringModels.platformLabel(plugin.platform()));
                row.put("healthWarning", plugin.inspectHealth().orElse(null));
                if (status != null) {
                    copyIfPresent(status, row, "enabled");
                    copyIfPresent(status, row, "running");
                    copyIfPresent(status, row, "loggedIn");
                    copyIfPresent(status, row, "pausedByRisk");
                    copyIfPresent(status, row, "pausedByWaterline");
                    copyIfPresent(status, row, "pauseReason");
                    copyIfPresent(status, row, "nextRunAt");
                    copyIfPresent(status, row, "lastRunStatus");
                }
                platforms.add(row);
            }
            out.put("platformHealth", platforms);
        }

        return out;
    }

    // ==================== 7. 查（L1）：受控额度只读探索寻岗 ====================

    public Map<String, Object> exploreJobs(
            String city,
            String keyword,
            String company,
            List<String> platforms,
            Boolean live,
            Long trackId,
            ToolExecutionContext ctx
    ) {
        if (ctx != null) {
            ctx.requireWriteAllowed(TOOL_EXPLORE_JOBS);
        }
        if (exploreSearchService == null) {
            throw new IllegalStateException("探索寻岗服务尚未就绪");
        }
        String normKeyword = ZeQiToolModels.trimToNull(keyword);
        String normCompany = ZeQiToolModels.trimToNull(company);
        String normCity = ZeQiToolModels.trimToNull(city);
        if (normKeyword == null && normCompany == null) {
            throw new IllegalArgumentException("请至少提供 keyword（岗位关键词）或 company（目标公司名）之一");
        }
        requireValidTrackIfExplicit(trackId);

        boolean liveRequested = Boolean.TRUE.equals(live);

        List<String> requestedPlatforms = new ArrayList<>();
        if (platforms != null) {
            for (String p : platforms) {
                if (p != null && !p.isBlank()) {
                    String norm = ScoringModels.normalizePlatform(p);
                    if (!requestedPlatforms.contains(norm)) {
                        requestedPlatforms.add(norm);
                    }
                }
            }
        }

        // 无论是否显式指定 platforms，live=true 时均先执行平台就绪筛选：
        // 区分已就绪平台、未登录、风控冷却中与不支持实时探索；若无任何就绪平台则绝不消耗 30 秒实网冷却。
        List<String> readyLivePlatforms = new ArrayList<>();
        Set<String> executedPlatforms = new LinkedHashSet<>();
        Set<String> notLoggedInPlatforms = new LinkedHashSet<>();
        Set<String> riskCooldownPlatforms = new LinkedHashSet<>();
        Set<String> skippedPlatforms = new LinkedHashSet<>();
        Set<String> failedPlatforms = new LinkedHashSet<>();
        String liveSkippedReason = null;

        if (liveRequested) {
            List<ExploreSearchModels.PlatformReadinessDto> readiness = exploreSearchService.listPlatformReadiness();
            Map<String, ExploreSearchModels.PlatformReadinessDto> readinessByPlatform = new LinkedHashMap<>();
            if (readiness != null) {
                for (ExploreSearchModels.PlatformReadinessDto r : readiness) {
                    if (r != null && r.getPlatform() != null && !r.getPlatform().isBlank()) {
                        readinessByPlatform.put(ScoringModels.normalizePlatform(r.getPlatform()), r);
                    }
                }
            }
            if (requestedPlatforms.isEmpty()) {
                for (ExploreSearchModels.PlatformReadinessDto r : readinessByPlatform.values()) {
                    if (!r.isSupportsLiveSearch()) continue;
                    String p = ScoringModels.normalizePlatform(r.getPlatform());
                    if (r.isReadyForLiveSearch()) {
                        readyLivePlatforms.add(p);
                    } else if (r.isRiskCooldown()) {
                        riskCooldownPlatforms.add(p);
                    } else if (r.isRequiresLogin() && !r.isLoggedIn()) {
                        notLoggedInPlatforms.add(p);
                    } else {
                        skippedPlatforms.add(p);
                    }
                }
                if (readyLivePlatforms.isEmpty()) {
                    liveSkippedReason = "当前没有已就绪的实时探索平台（请先登录对应招聘平台或等待风控冷却结束），本次仅返回本机已有样本，未消耗探索冷却额度";
                }
            } else {
                for (String p : requestedPlatforms) {
                    ExploreSearchModels.PlatformReadinessDto r = readinessByPlatform.get(p);
                    if (r != null && r.isSupportsLiveSearch() && r.isReadyForLiveSearch()) {
                        readyLivePlatforms.add(p);
                    } else if (r == null) {
                        skippedPlatforms.add(p);
                    } else if (!r.isSupportsLiveSearch()) {
                        skippedPlatforms.add(p);
                    } else if (r.isRiskCooldown()) {
                        riskCooldownPlatforms.add(p);
                    } else if (r.isRequiresLogin() && !r.isLoggedIn()) {
                        notLoggedInPlatforms.add(p);
                    } else {
                        skippedPlatforms.add(p);
                    }
                }
                if (readyLivePlatforms.isEmpty()) {
                    liveSkippedReason = buildExploreSkipSummary(
                            notLoggedInPlatforms, riskCooldownPlatforms, skippedPlatforms, true);
                } else if (readyLivePlatforms.size() < requestedPlatforms.size()) {
                    liveSkippedReason = buildExploreSkipSummary(
                            notLoggedInPlatforms, riskCooldownPlatforms, skippedPlatforms, false);
                }
            }
        }

        boolean effectiveLive = liveRequested && !readyLivePlatforms.isEmpty();
        if (effectiveLive && liveExploreRateLimiter != null) {
            liveExploreRateLimiter.run();
        }

        // 硬风控红线：maxPerPlatform 恒为 null，绝不向外部暴露自定义抓量/翻页/跳冷却参数
        ExploreSearchModels.TargetedSearchRequest req = ExploreSearchModels.TargetedSearchRequest.builder()
                .city(normCity)
                .role(normKeyword)
                .company(normCompany)
                .trackId(trackId)
                .liveSearch(effectiveLive)
                .platforms(effectiveLive ? readyLivePlatforms : List.of())
                .maxPerPlatform(null)
                .build();

        ExploreSearchModels.TargetedSearchResponse resp = exploreSearchService.search(req);
        if (effectiveLive && resp != null && resp.getPlatformStatuses() != null) {
            Set<String> targetSet = new LinkedHashSet<>(readyLivePlatforms);
            for (ExploreSearchModels.PlatformSearchStatusDto st : resp.getPlatformStatuses()) {
                if (st == null || st.getPlatform() == null) continue;
                String normP = ScoringModels.normalizePlatform(st.getPlatform());
                if (!targetSet.contains(normP)) continue;
                String status = st.getStatus();
                if (ExploreSearchModels.STATUS_SUCCESS.equals(status)) {
                    executedPlatforms.add(normP);
                } else if (ExploreSearchModels.STATUS_NOT_LOGGED_IN.equals(status)) {
                    notLoggedInPlatforms.add(normP);
                } else if (ExploreSearchModels.STATUS_RISK_COOLDOWN.equals(status)) {
                    riskCooldownPlatforms.add(normP);
                } else if (ExploreSearchModels.STATUS_ERROR.equals(status)
                        || ExploreSearchModels.STATUS_VERIFY_REQUIRED.equals(status)) {
                    failedPlatforms.add(normP);
                } else {
                    skippedPlatforms.add(normP);
                }
            }
        }
        boolean liveActuallyExecuted = effectiveLive && !executedPlatforms.isEmpty();
        List<Map<String, Object>> compactItems = new ArrayList<>();
        if (resp != null && resp.getItems() != null) {
            int maxItems = Math.min(resp.getItems().size(), 30);
            for (int i = 0; i < maxItems; i++) {
                ExploreSearchModels.ExploreJobItemDto it = resp.getItems().get(i);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("jobRef", JobRefParser.format(it.getPlatform(), it.getJobKey(), it.getLocalRowId()));
                m.put("platform", it.getPlatform());
                m.put("platformLabel", it.getPlatformLabel());
                m.put("title", it.getJobName());
                m.put("company", it.getCompanyName());
                m.put("salary", it.getSalary());
                m.put("location", it.getLocation());
                m.put("district", it.getDistrict());
                m.put("experience", it.getExperience());
                m.put("degree", it.getDegree());
                m.put("sourceOrigin", it.getSourceOrigin());
                m.put("localExists", it.isLocalExists());
                m.put("previewScore", it.getPreviewScore());
                m.put("previewGrade", it.getPreviewGrade());
                m.put("previewVetoed", it.isPreviewVetoed());
                m.put("outsourceSuspect", it.isOutsourceSuspect());
                m.put("starred", it.isStarred());
                compactItems.add(m);
            }
        }

        Map<String, Object> liveOutcome = new LinkedHashMap<>();
        liveOutcome.put("executed", new ArrayList<>(executedPlatforms));
        liveOutcome.put("notLoggedIn", new ArrayList<>(notLoggedInPlatforms));
        liveOutcome.put("riskCooldown", new ArrayList<>(riskCooldownPlatforms));
        liveOutcome.put("skipped", new ArrayList<>(skippedPlatforms));
        liveOutcome.put("failed", new ArrayList<>(failedPlatforms));

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("liveSearchRequested", liveRequested);
        out.put("liveSearch", liveActuallyExecuted);
        out.put("liveSearchExecuted", liveActuallyExecuted);
        out.put("liveOutcome", liveOutcome);
        if (liveSkippedReason != null) {
            out.put("liveSearchSkippedReason", liveSkippedReason);
        }
        out.put("query", resp != null ? resp.getSearchQueryText() : (normCompany != null ? normCompany : normKeyword));
        out.put("city", normCity);
        out.put("platformStatuses", resp != null ? resp.getPlatformStatuses() : List.of());
        out.put("analytics", resp != null ? resp.getAnalytics() : null);
        out.put("totalReturned", compactItems.size());
        out.put("items", compactItems);
        return out;
    }

    // ==================== 8. 研（L1）：一手情报回写 + 可选增量重评 ====================

    public Map<String, Object> saveJobIntel(
            String jobRef,
            String platform,
            Long jobId,
            String jobKey,
            String sourceType,
            String title,
            String content,
            M3DecisionModels.StructuredIntelFactsDto structuredFacts,
            String companyNote,
            Boolean triggerReeval,
            Long trackId,
            ToolExecutionContext ctx
    ) {
        if (ctx != null) {
            ctx.requireWriteAllowed(TOOL_SAVE_JOB_INTEL);
        }
        if (jobIntelService == null) {
            throw new IllegalStateException("岗位情报服务尚未就绪");
        }
        JobRefParser.ResolvedJob resolved = JobRefParser.resolve(adapterRegistry, jobRef, platform, jobId, jobKey);
        CanonicalJob job = resolved.job();
        if (job.getId() == null) {
            throw new IllegalArgumentException("目标岗位缺少本地行 ID，无法写入情报");
        }
        String normContent = ZeQiToolModels.trimToNull(content);
        if (normContent == null && (structuredFacts == null || structuredFacts.isEmpty())) {
            throw new IllegalArgumentException("请至少提供 content（情报正文）或 structured_facts（结构化情报）");
        }
        if (normContent != null && normContent.length() > ZeQiToolModels.MAX_INTEL_CONTENT_CHARS) {
            throw new IllegalArgumentException("情报正文超出长度上限（最多 " + ZeQiToolModels.MAX_INTEL_CONTENT_CHARS + " 字）");
        }

        String normSourceType = M3DecisionModels.normalizeSourceType(sourceType);
        String rawTitle = ZeQiToolModels.trimToNull(title);
        String taggedTitle = rawTitle == null
                ? "[MCP] " + M3DecisionModels.sourceTypeLabel(normSourceType)
                : (rawTitle.startsWith("[MCP]") ? rawTitle : "[MCP] " + rawTitle);

        if (structuredFacts != null && structuredFacts.getWorkSchedule() != null) {
            structuredFacts.setWorkSchedule(M3DecisionModels.normalizeWorkSchedule(structuredFacts.getWorkSchedule()));
        }

        long effectiveTrackId = resolveEffectiveTrackId(trackId);
        M3DecisionModels.IntelUpsertRequest req = M3DecisionModels.IntelUpsertRequest.builder()
                .sourceType(normSourceType)
                .title(taggedTitle)
                .content(normContent != null ? normContent : "")
                .structuredFacts(structuredFacts)
                .triggerReeval(triggerReeval)
                .trackId(effectiveTrackId)
                .build();

        M3DecisionModels.JobIntelLogDto saved = jobIntelService.addIntelLog(resolved.platform(), job.getId(), req);

        boolean companyNoteSaved = false;
        String normCompanyNote = ZeQiToolModels.trimToNull(companyNote);
        if (normCompanyNote != null && companyResearchService != null
                && job.getCompanyName() != null && !job.getCompanyName().isBlank()) {
            try {
                companyResearchService.saveUserNotes(
                        job.getCompanyName(),
                        job.getIndustry(),
                        job.getLocation(),
                        normCompanyNote
                );
                companyNoteSaved = true;
            } catch (Exception e) {
                log.warn("MCP 回写公司背调备注失败（已保留岗位情报）: {}", e.getMessage());
            }
        }

        boolean wantReeval = triggerReeval == null || Boolean.TRUE.equals(triggerReeval);
        boolean reevalQueued = false;
        String reevalReason = "NOT_REQUESTED";
        if (wantReeval) {
            if (analysisQueueService == null) {
                reevalReason = "QUEUE_UNAVAILABLE";
            } else {
                try {
                    JobAnalysisQueueService.EnqueueResult enq = analysisQueueService.enqueueJobs(
                            resolved.platform(), List.of(job.getId()), false, effectiveTrackId);
                    reevalQueued = enq != null && enq.queuedTasks() != null && !enq.queuedTasks().isEmpty();
                    reevalReason = reevalQueued
                            ? "QUEUED"
                            : (enq != null && enq.skippedDuplicateCount() > 0 ? "ALREADY_IN_QUEUE" : "SKIPPED");
                } catch (IllegalStateException e) {
                    // 0-Key 模式：本机未配 AI Key 时情报正常落盘，优雅跳过增量重评
                    reevalReason = "NO_LOCAL_AI_KEY";
                } catch (Exception e) {
                    reevalReason = "ENQUEUE_SKIPPED: " + e.getMessage();
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("saved", true);
        out.put("jobRef", resolved.jobRef());
        out.put("intelId", saved != null ? saved.getId() : null);
        out.put("title", taggedTitle);
        out.put("sourceType", normSourceType);
        out.put("companyNoteSaved", companyNoteSaved);
        out.put("reevalQueued", reevalQueued);
        out.put("reevalReason", reevalReason);
        return out;
    }

    // ==================== 9. 研（L1）：简历改写建议与开场白回写 ====================

    public Map<String, Object> saveResumeAdvice(
            String jobRef,
            String platform,
            Long jobId,
            String jobKey,
            Long trackId,
            Long parentResumeId,
            String positioningSummary,
            String tailoredSummary,
            List<Phase3Models.ResumeKeywordAlignmentDto> keywordAlignments,
            List<Phase3Models.ResumeRewriteItemDto> rewriteItems,
            List<String> sectionOrderTips,
            List<String> trimSuggestions,
            String tailoredGreeting,
            String tailoredMarkdown,
            ToolExecutionContext ctx
    ) {
        if (ctx != null) {
            ctx.requireWriteAllowed(TOOL_SAVE_RESUME_ADVICE);
        }
        if (userResumeService == null) {
            throw new IllegalStateException("简历中心服务尚未就绪");
        }
        JobRefParser.ResolvedJob resolved = JobRefParser.resolve(adapterRegistry, jobRef, platform, jobId, jobKey);
        CanonicalJob job = resolved.job();
        if (job.getId() == null) {
            throw new IllegalArgumentException("目标岗位缺少本地行 ID，无法回写简历建议");
        }

        boolean hasAnyAdvice = ZeQiToolModels.trimToNull(positioningSummary) != null
                || ZeQiToolModels.trimToNull(tailoredSummary) != null
                || ZeQiToolModels.trimToNull(tailoredGreeting) != null
                || ZeQiToolModels.trimToNull(tailoredMarkdown) != null
                || (rewriteItems != null && !rewriteItems.isEmpty())
                || (keywordAlignments != null && !keywordAlignments.isEmpty());
        if (!hasAnyAdvice) {
            throw new IllegalArgumentException("请至少提供改写建议（rewrite_items）、关键词对齐、定位策略或开场白之一");
        }

        long effectiveTrackId = resolveEffectiveTrackId(trackId);

        // 增量合并保护（Fail-Closed）：先严格读取同岗同方向已有定制优化档案；
        // 读取失败时直接终止写入，绝不吞错覆盖用户既有改写清单、手改开场白或原绑定母版
        var existingEntity = userResumeService.findTailoredResumeForJob(resolved.platform(), job.getId(), effectiveTrackId);
        UserResumeService.ResumeDetailResult existingDetail = null;
        Long safeOverwriteId = null;
        if (existingEntity != null) {
            if (!ResumeModels.KIND_TAILORED.equalsIgnoreCase(existingEntity.getResumeKind())) {
                throw new IllegalStateException("该岗位关联的既有档案类型异常，已终止回写以防覆盖母版简历");
            }
            safeOverwriteId = existingEntity.getId();
            try {
                existingDetail = userResumeService.getResumeDetail(existingEntity.getId());
            } catch (Exception e) {
                throw new IllegalStateException("读取已有岗位优化建议详情失败，已终止局部回写以防覆盖既有成果：" + e.getMessage(), e);
            }
            if (existingDetail == null || existingDetail.resume() == null) {
                throw new IllegalStateException("已有岗位优化建议详情不可读取，已终止局部回写以防覆盖既有成果");
            }
        }
        ResumeModels.ResumeTailorWorkbenchDto prevReport = existingDetail != null ? existingDetail.tailorReport() : null;

        // 母版绑定保护（Fail-Closed）：
        // 1. 显式指定 parent_resume_id 时严格校验存在且为有效母版（禁止自身引用或定制版作为母版）；
        // 2. 未显式指定且原档案已绑定母版时，必须读取并校验原母版，读取异常或已不存在时直接终止写入，绝不自动改绑到其他母版。
        Long resolvedParentId;
        UserResumeService.ResumeDetailResult parentDetail;
        if (parentResumeId != null) {
            if (parentResumeId <= 0) {
                throw new IllegalArgumentException("无效的来源母版简历参数：parent_resume_id=" + parentResumeId);
            }
            if (safeOverwriteId != null && Objects.equals(parentResumeId, safeOverwriteId)) {
                throw new IllegalArgumentException("来源母版不能指向当前岗位优化建议自身：parent_resume_id=" + parentResumeId);
            }
            resolvedParentId = parentResumeId;
            try {
                parentDetail = userResumeService.getResumeDetail(resolvedParentId);
            } catch (NoSuchElementException e) {
                throw new IllegalArgumentException("指定的来源母版简历不存在：parent_resume_id=" + resolvedParentId, e);
            } catch (Exception e) {
                throw new IllegalStateException("读取指定的来源母版简历失败，已终止回写：" + e.getMessage(), e);
            }
            requireMasterResume(resolvedParentId, safeOverwriteId, parentDetail);
        } else {
            Long snapshotParentId = existingDetail != null && existingDetail.resume() != null
                    && existingDetail.resume().getParentResumeId() != null
                    && existingDetail.resume().getParentResumeId() > 0
                    ? existingDetail.resume().getParentResumeId()
                    : (existingEntity != null && existingEntity.getParentResumeId() != null && existingEntity.getParentResumeId() > 0
                    ? existingEntity.getParentResumeId()
                    : (prevReport != null && prevReport.getSourceResumeId() != null && prevReport.getSourceResumeId() > 0
                    ? prevReport.getSourceResumeId() : null));
            if (snapshotParentId != null) {
                try {
                    parentDetail = userResumeService.getResumeDetail(snapshotParentId);
                } catch (NoSuchElementException e) {
                    throw new IllegalStateException(
                            "既有岗位优化建议绑定的原母版（parent_resume_id=" + snapshotParentId
                                    + "）已不存在，已终止回写；如需改绑新母版请显式传入 parent_resume_id", e);
                } catch (Exception e) {
                    throw new IllegalStateException(
                            "读取既有岗位优化建议绑定的原母版（parent_resume_id=" + snapshotParentId
                                    + "）失败，已终止回写以防母版错绑：" + e.getMessage(), e);
                }
                if (parentDetail == null || parentDetail.resume() == null) {
                    throw new IllegalStateException(
                            "既有岗位优化建议绑定的原母版（parent_resume_id=" + snapshotParentId
                                    + "）不可读取，已终止回写以防母版错绑");
                }
                requireMasterResume(snapshotParentId, safeOverwriteId, parentDetail);
                resolvedParentId = snapshotParentId;
            } else {
                resolvedParentId = resolveParentMasterResumeId(null, effectiveTrackId);
                if (resolvedParentId == null) {
                    throw new IllegalArgumentException("尚未找到可用的本地简历母版，请先在择栖「简历中心」上传或创建一份母版简历");
                }
                try {
                    parentDetail = userResumeService.getResumeDetail(resolvedParentId);
                } catch (NoSuchElementException e) {
                    throw new IllegalArgumentException("指定的来源母版简历不存在：parent_resume_id=" + resolvedParentId, e);
                } catch (Exception e) {
                    throw new IllegalStateException("读取来源母版简历失败，已终止回写：" + e.getMessage(), e);
                }
                requireMasterResume(resolvedParentId, safeOverwriteId, parentDetail);
            }
        }

        boolean existingTextManuallyEdited = existingDetail != null
                && existingDetail.resume() != null
                && existingDetail.resume().isManuallyEditedText();
        boolean existingProfileManuallyEdited = existingDetail != null
                && existingDetail.resume() != null
                && existingDetail.resume().isManuallyEditedProfile();

        String mergedPositioning = firstNonBlank(positioningSummary, prevReport != null ? prevReport.getTargetPositioning() : null);
        String mergedSummary = firstNonBlank(tailoredSummary, prevReport != null ? prevReport.getTailoredSummary() : null);
        // 优先保留用户手动编辑（含主动清空）后的当前开场白，绝不把手动编辑回滚或将已清空的开场白复活
        String existingSummaryField = existingDetail != null ? safe(existingDetail.summaryText()) : "";
        String prevReportGreeting = prevReport != null ? safe(prevReport.getTailoredGreeting()) : "";
        String prevReportSummary = prevReport != null ? safe(prevReport.getTailoredSummary()) : "";
        String preservedGreeting;
        if (existingProfileManuallyEdited) {
            preservedGreeting = existingSummaryField;
        } else if (!existingSummaryField.isEmpty()) {
            boolean summaryWasFallbackOnly = prevReportGreeting.isEmpty()
                    && !prevReportSummary.isEmpty()
                    && existingSummaryField.equals(prevReportSummary);
            preservedGreeting = summaryWasFallbackOnly ? "" : existingSummaryField;
        } else {
            preservedGreeting = prevReportGreeting;
        }
        String mergedGreeting = firstNonBlank(tailoredGreeting, preservedGreeting);

        List<Phase3Models.ResumeRewriteItemDto> mergedRewrites = (rewriteItems != null && !rewriteItems.isEmpty())
                ? rewriteItems
                : (prevReport != null && prevReport.getRewriteSuggestions() != null ? prevReport.getRewriteSuggestions() : List.of());
        List<Phase3Models.ResumeKeywordAlignmentDto> mergedAlignments = (keywordAlignments != null && !keywordAlignments.isEmpty())
                ? keywordAlignments
                : (prevReport != null && prevReport.getKeywordAlignments() != null ? prevReport.getKeywordAlignments() : List.of());
        List<String> mergedOrder = (sectionOrderTips != null && !sectionOrderTips.isEmpty())
                ? sectionOrderTips
                : (prevReport != null && prevReport.getPriorityOrder() != null ? prevReport.getPriorityOrder() : List.of());
        List<String> mergedTrims = (trimSuggestions != null && !trimSuggestions.isEmpty())
                ? trimSuggestions
                : (prevReport != null && prevReport.getTrimSuggestions() != null ? prevReport.getTrimSuggestions() : List.of());

        // 优先保留用户最新编辑（含主动清空）的 structuredMarkdown，防止局部回写复活旧 AI 稿或回退手改内容
        String explicitMarkdown = ZeQiToolModels.trimToNull(tailoredMarkdown);
        boolean allowBlankMarkdown = false;
        String safeMarkdown;
        if (explicitMarkdown != null) {
            safeMarkdown = explicitMarkdown;
        } else if (existingTextManuallyEdited) {
            safeMarkdown = existingDetail.draft() != null ? safe(existingDetail.draft().getStructuredMarkdown()) : "";
            allowBlankMarkdown = safeMarkdown.isEmpty();
        } else {
            String prevMarkdown = firstNonBlank(
                    existingDetail != null && existingDetail.draft() != null ? existingDetail.draft().getStructuredMarkdown() : null,
                    existingDetail != null ? existingDetail.sanitizedText() : null,
                    prevReport != null ? prevReport.getTailoredMarkdown() : null
            );
            safeMarkdown = prevMarkdown.isEmpty()
                    ? buildFallbackAdviceMarkdown(
                            job, mergedPositioning, mergedSummary, mergedAlignments, mergedRewrites, mergedGreeting)
                    : prevMarkdown;
        }

        ResumeModels.ResumeTailorWorkbenchDto report = ResumeModels.ResumeTailorWorkbenchDto.builder()
                .sourceResumeId(resolvedParentId)
                .sourceResumeTitle(parentDetail.resume().getTitle())
                .sourceResumeUpdatedAt(parentDetail.resume().getUpdatedAt())
                .targetPlatform(resolved.platform())
                .targetJobId(job.getId())
                .targetTrackId(effectiveTrackId)
                .targetJobTitle(job.getJobName())
                .targetCompanyName(job.getCompanyName())
                .targetSalary(job.getSalary())
                .targetLocation(job.getLocation())
                .modelUsed("mcp-external")
                .generatedAt(LocalDateTime.now())
                .targetPositioning(mergedPositioning)
                .tailoredSummary(mergedSummary)
                .tailoredGreeting(mergedGreeting)
                .tailoredMarkdown(safeMarkdown)
                .priorityOrder(new ArrayList<>(mergedOrder))
                .rewriteSuggestions(new ArrayList<>(mergedRewrites))
                .keywordAlignments(new ArrayList<>(mergedAlignments))
                .trimSuggestions(new ArrayList<>(mergedTrims))
                .warnings(new ArrayList<>(List.of("本优化建议由外部 AI 客户端经本地 MCP 增量回写，仅保存在「AI 岗位优化建议」，未改动原始母版简历")))
                .build();

        String snapshotTitle = existingDetail != null && existingDetail.resume() != null
                ? existingDetail.resume().getTitle()
                : (existingEntity != null ? existingEntity.getTitle() : null);
        String suggestionTitle = (snapshotTitle != null && !snapshotTitle.isBlank())
                ? snapshotTitle
                : buildSuggestionTitle(job);
        // 与 ResumeTailorService.java:551 严格对齐：summaryText 优先存专属开场白；若用户主动清空则保持为空不再用摘要回填
        String greetingForSummaryField = !mergedGreeting.isEmpty()
                ? mergedGreeting
                : (existingProfileManuallyEdited ? "" : mergedSummary);
        ResumeModels.SaveTailoredResumeRequest saveReq = ResumeModels.SaveTailoredResumeRequest.builder()
                .title(suggestionTitle)
                .targetPlatform(resolved.platform())
                .targetJobId(job.getId())
                .targetTrackId(effectiveTrackId)
                .targetJobTitle(job.getJobName())
                .targetCompanyName(job.getCompanyName())
                .tailoredMarkdown(safeMarkdown)
                .summaryText(greetingForSummaryField)
                .autoRenderImage(false)
                .overwriteResumeId(safeOverwriteId)
                .expectedUpdatedAt(existingDetail != null && existingDetail.resume() != null
                        ? existingDetail.resume().getUpdatedAt() : null)
                .rejectIfExisting(safeOverwriteId == null)
                .preserveExistingMetadata(safeOverwriteId != null)
                .allowBlankMarkdown(allowBlankMarkdown)
                .tailorReport(report)
                .build();

        try {
            UserResumeService.ResumeDetailResult saved = userResumeService.saveJobSuggestion(resolvedParentId, saveReq);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("saved", true);
            out.put("mergedWithExisting", safeOverwriteId != null);
            out.put("jobRef", resolved.jobRef());
            out.put("savedResumeId", saved != null && saved.resume() != null ? saved.resume().getId() : null);
            out.put("parentResumeId", resolvedParentId);
            out.put("masterUntouched", true);
            out.put("title", anonymousResumeLabel(
                    saved != null && saved.resume() != null ? saved.resume().getId() : safeOverwriteId,
                    ResumeModels.KIND_TAILORED));
            out.put("rewriteCount", mergedRewrites.size());
            out.put("keywordAlignmentCount", mergedAlignments.size());
            out.put("hasTailoredGreeting", !mergedGreeting.isEmpty());
            out.put("message", safeOverwriteId != null
                    ? "已增量合并回写至择栖「简历中心 → AI 岗位优化建议」（保留未改动字段），可在桌面端核对勾选并复用开场白"
                    : "已回写至择栖「简历中心 → AI 岗位优化建议」，可在桌面端核对勾选并在打招呼时复用开场白");
            return out;
        } catch (IllegalArgumentException | IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            throw new IllegalStateException("保存岗位简历优化建议失败：" + e.getMessage(), e);
        }
    }

    // ==================== 内部辅助方法 ====================

    private record EvalPair(JobEvaluationEntity preScreen, JobEvaluationEntity aiDeep) {
        JobEvaluationEntity primary() {
            return aiDeep != null ? aiDeep : preScreen;
        }
    }

    private record JobCandidateRow(
            String platform,
            String jobKey,
            CanonicalJob job,
            EvalPair evalPair,
            boolean starred,
            JobApplicationTrackerEntity tracker,
            String derivedStatus
    ) {
        double primaryScore() {
            JobEvaluationEntity primary = evalPair != null ? evalPair.primary() : null;
            return primary != null && primary.getTotalScore() != null ? primary.getTotalScore() : -1.0;
        }
    }

    private Map<String, Object> toCompactJobSummary(JobCandidateRow row) {
        JobEvaluationEntity primary = row.evalPair != null ? row.evalPair.primary() : null;
        JobEvaluationEntity pre = row.evalPair != null ? row.evalPair.preScreen : null;
        JobEvaluationEntity ai = row.evalPair != null ? row.evalPair.aiDeep : null;

        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jobRef", JobRefParser.format(row.platform, row.jobKey, row.job.getId()));
        m.put("platform", row.platform);
        m.put("platformLabel", ScoringModels.platformLabel(row.platform));
        m.put("jobId", row.job.getId());
        m.put("title", row.job.getJobName());
        m.put("company", row.job.getCompanyName());
        m.put("salary", row.job.getSalary());
        m.put("location", row.job.getLocation());
        m.put("district", row.job.getBusinessDistrict());
        m.put("experience", row.job.getExperience());
        m.put("degree", row.job.getDegree());
        m.put("totalScore", primary != null ? primary.getTotalScore() : null);
        m.put("grade", primary != null ? primary.getGrade() : null);
        m.put("evalStage", primary != null ? primary.getEvalStage() : null);
        m.put("ruleScore", pre != null ? pre.getTotalScore() : null);
        m.put("ruleGrade", pre != null ? pre.getGrade() : null);
        m.put("aiScore", ai != null ? ai.getTotalScore() : null);
        m.put("aiGrade", ai != null ? ai.getGrade() : null);
        m.put("unknownDimensionCount", primary != null ? countUnknownDimensions(primary) : ScoringModels.ALL_DIMENSION_KEYS.size());
        Double coverage = primary != null ? primary.getCoverageRatio() : null;
        m.put("coverageRatio", coverage != null ? coverage : 0.0);
        m.put("vetoTriggered", primary != null && Integer.valueOf(1).equals(primary.getVetoTriggered()));
        if (primary != null && Integer.valueOf(1).equals(primary.getVetoTriggered())) {
            m.put("vetoReasons", PreScreenScoringService.parseStringList(primary.getVetoReasonsJson()));
        }
        m.put("starred", row.starred);
        m.put("status", row.derivedStatus);
        m.put("trackerStage", row.tracker != null ? row.tracker.getStage() : null);
        m.put("hrActiveStatus", row.job.getHrActiveStatus());
        m.put("lastSeenAt", CanonicalJob.latestObservation(row.job.getLastSeenAt(), row.job.getFirstSeenAt(), row.job.getCreatedAt()));
        return m;
    }

    private Map<String, Object> buildEvaluationDetailMap(JobEvaluationEntity eval, boolean isAiDeep, boolean sanitizeNotes) {
        Map<String, ScoringModels.DimensionScore> dims = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
        List<String> unknownKeys = new ArrayList<>();
        for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
            ScoringModels.DimensionScore d = dims.get(key);
            if (d == null || ScoringModels.STATUS_UNKNOWN.equalsIgnoreCase(d.getStatus()) || d.getScore() == null) {
                unknownKeys.add(key);
            }
        }
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("evalStage", eval.getEvalStage());
        m.put("totalScore", eval.getTotalScore());
        m.put("subjectiveScore", eval.getSubjectiveScore());
        m.put("objectiveScore", eval.getObjectiveScore());
        m.put("riskPenalty", eval.getRiskPenalty());
        m.put("grade", eval.getGrade());
        m.put("quadrantLabel", eval.getQuadrantLabel());
        m.put("vetoTriggered", Integer.valueOf(1).equals(eval.getVetoTriggered()));
        m.put("vetoReasons", PreScreenScoringService.parseStringList(eval.getVetoReasonsJson()));
        m.put("coverageRatio", eval.getCoverageRatio() != null ? eval.getCoverageRatio() : 0.0);
        m.put("unknownDimensionCount", unknownKeys.size());
        m.put("unknownDimensions", unknownKeys);
        m.put("recommendReasons", PreScreenScoringService.parseStringList(eval.getRecommendReasonsJson()));
        m.put("dimensions", dims);
        m.put("stale", Integer.valueOf(1).equals(eval.getStaleFlag()));
        m.put("analyzedAt", eval.getAnalyzedAt());
        if (isAiDeep) {
            m.put("modelUsed", eval.getModelUsed());
            m.put("tailoredGreeting", maybeSanitize(eval.getTailoredGreeting(), sanitizeNotes));
            putParsedJsonIfPresent(m, "prosCons", eval.getProsConsJson());
            putParsedJsonIfPresent(m, "redFlags", eval.getRedFlagsJson());
            putParsedJsonIfPresent(m, "interviewQuestions", eval.getInterviewQuestionsJson());
        }
        return m;
    }

    private static void putParsedJsonIfPresent(Map<String, Object> target, String key, String json) {
        if (json == null || json.isBlank()) return;
        try {
            target.put(key, ZeQiToolModels.JSON.readValue(json, Object.class));
        } catch (Exception ignore) {
            // 忽略损坏的历史 JSON
        }
    }

    private static int countUnknownDimensions(JobEvaluationEntity eval) {
        if (eval == null) return ScoringModels.ALL_DIMENSION_KEYS.size();
        Map<String, ScoringModels.DimensionScore> dims = PreScreenScoringService.parseDimensions(eval.getDimensionScoresJson());
        if (dims.isEmpty()) {
            if (eval.getCoverageRatio() != null) {
                int scored = (int) Math.round(eval.getCoverageRatio() * ScoringModels.ALL_DIMENSION_KEYS.size());
                return Math.max(0, Math.min(ScoringModels.ALL_DIMENSION_KEYS.size(), ScoringModels.ALL_DIMENSION_KEYS.size() - scored));
            }
            return ScoringModels.ALL_DIMENSION_KEYS.size();
        }
        int unknown = 0;
        for (String key : ScoringModels.ALL_DIMENSION_KEYS) {
            ScoringModels.DimensionScore d = dims.get(key);
            if (d == null || ScoringModels.STATUS_UNKNOWN.equalsIgnoreCase(d.getStatus()) || d.getScore() == null) {
                unknown++;
            }
        }
        return unknown;
    }

    private Map<String, EvalPair> loadEvalPairsForTrack(String platformFilter, long trackId) {
        if (evaluationMapper == null) return Collections.emptyMap();
        // 严格按 track_id 隔离评分，严禁跨方向兜底借用其他方向的评分或 AI 报告
        QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<JobEvaluationEntity>()
                .eq("track_id", trackId);
        if (platformFilter != null) {
            qw.eq("platform", platformFilter);
        }
        List<JobEvaluationEntity> rows = evaluationMapper.selectList(qw);
        Map<String, JobEvaluationEntity> preByKey = new HashMap<>();
        Map<String, JobEvaluationEntity> aiByKey = new HashMap<>();
        for (JobEvaluationEntity e : rows) {
            if (e == null || e.getJobKey() == null || !Objects.equals(e.getTrackId(), trackId)) continue;
            String ck = ScoringModels.normalizePlatform(e.getPlatform()) + ":" + e.getJobKey();
            if (ScoringModels.STAGE_AI_DEEP.equals(e.getEvalStage())) {
                aiByKey.put(ck, e);
            } else {
                preByKey.put(ck, e);
            }
        }
        Set<String> allKeys = new HashSet<>(preByKey.keySet());
        allKeys.addAll(aiByKey.keySet());
        Map<String, EvalPair> out = new HashMap<>();
        for (String ck : allKeys) {
            out.put(ck, new EvalPair(preByKey.get(ck), aiByKey.get(ck)));
        }
        return out;
    }

    private EvalPair loadSingleJobEvalPair(String platform, String jobKey, long trackId) {
        if (evaluationMapper == null) return null;
        // 严格按 (platform, job_key, track_id) 隔离评分，缺失即诚实返回 null
        QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<JobEvaluationEntity>()
                .eq("platform", platform)
                .eq("job_key", jobKey)
                .eq("track_id", trackId);
        List<JobEvaluationEntity> rows = evaluationMapper.selectList(qw);
        JobEvaluationEntity pre = null;
        JobEvaluationEntity ai = null;
        for (JobEvaluationEntity e : rows) {
            if (e == null || !Objects.equals(e.getTrackId(), trackId)) continue;
            if (ScoringModels.STAGE_AI_DEEP.equals(e.getEvalStage())) {
                ai = e;
            } else {
                pre = e;
            }
        }
        return (pre == null && ai == null) ? null : new EvalPair(pre, ai);
    }

    private Map<String, JobApplicationTrackerEntity> loadAllActiveTrackersByCompositeKey() {
        if (trackerMapper == null) return Collections.emptyMap();
        List<JobApplicationTrackerEntity> rows = trackerMapper.selectList(
                new QueryWrapper<JobApplicationTrackerEntity>().isNull("removed_at"));
        Map<String, JobApplicationTrackerEntity> out = new HashMap<>();
        for (JobApplicationTrackerEntity row : rows) {
            if (row == null || row.getJobKey() == null) continue;
            String ck = ScoringModels.normalizePlatform(row.getPlatform()) + ":" + row.getJobKey();
            out.putIfAbsent(ck, row);
        }
        return out;
    }

    private CompanyResearchCacheEntity findCompanyCacheForJob(CanonicalJob job, JobEvaluationEntity aiEval) {
        if (aiEval != null && aiEval.getCompanyResearchKey() != null && !aiEval.getCompanyResearchKey().isBlank()
                && companyResearchService != null) {
            CompanyResearchCacheEntity hit = companyResearchService.findCachedEntity(aiEval.getCompanyResearchKey());
            if (hit != null) return hit;
        }
        if (companyResearchCacheMapper != null && job.getCompanyName() != null && !job.getCompanyName().isBlank()) {
            String normalized = CompanyResearchService.normalizeCompanyName(job.getCompanyName());
            if (!normalized.isBlank()) {
                List<CompanyResearchCacheEntity> hits = companyResearchCacheMapper.selectList(
                        new QueryWrapper<CompanyResearchCacheEntity>()
                                .eq("company_name", normalized)
                                .orderByDesc("updated_at")
                                .last("LIMIT 1"));
                if (!hits.isEmpty()) return hits.get(0);
            }
        }
        return null;
    }

    private List<Map<String, Object>> collectUpcomingSoeDeadlines(int withinDays, int limit) {
        if (adapterRegistry == null) return List.of();
        Optional<PlatformJobAdapter> soeOpt = adapterRegistry.find(ScoringModels.PLATFORM_SOE);
        if (soeOpt.isEmpty()) return List.of();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime cutoff = now.plusDays(withinDays);
        List<CanonicalJob> jobs = soeOpt.get().listAllJobs();
        if (jobs == null || jobs.isEmpty()) return List.of();

        return jobs.stream()
                .filter(Objects::nonNull)
                .filter(j -> j.getDeadlineAt() != null && !j.getDeadlineAt().isBefore(now) && !j.getDeadlineAt().isAfter(cutoff))
                .filter(j -> !Integer.valueOf(1).equals(j.getUserIgnored()))
                .sorted(Comparator.comparing(CanonicalJob::getDeadlineAt))
                .limit(limit)
                .map(j -> {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("jobRef", JobRefParser.format(ScoringModels.PLATFORM_SOE, j.getJobKey(), j.getId()));
                    m.put("title", j.getJobName());
                    m.put("company", j.getCompanyName());
                    m.put("deadlineAt", j.getDeadlineAt());
                    m.put("daysLeft", Duration.between(now, j.getDeadlineAt()).toDays());
                    return m;
                })
                .toList();
    }

    private Map<String, Object> toCompactCommItem(M3DecisionModels.PlatformCommSnapshotDto dto, boolean sanitizeNotes) {
        Map<String, Object> m = new LinkedHashMap<>();
        if (dto.getMatchedJobKey() != null && !dto.getMatchedJobKey().isBlank()) {
            m.put("jobRef", JobRefParser.format(dto.getPlatform(), dto.getMatchedJobKey(), dto.getMatchedSourceRowId()));
        }
        m.put("platform", dto.getPlatform());
        m.put("company", dto.getCompanyName());
        m.put("title", dto.getJobName());
        m.put("hrName", dto.getHrName());
        m.put("commStatus", dto.getCommStatus());
        m.put("followupState", dto.getFollowupState());
        m.put("unreadCount", dto.getUnreadCount());
        m.put("cardType", dto.getCardType());
        m.put("lastActivityAt", dto.getLastActivityAt());
        m.put("lastMessagePreview", maybeSanitize(dto.getLastMessagePreview(), sanitizeNotes));
        return m;
    }

    private Map<String, Object> sanitizeDraft(
            ResumeModels.ParsedResumeDraftDto draft,
            String rawResumeTitle,
            String rawFileBaseName
    ) {
        if (draft == null) return null;
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("userDegree", ResumeSanitizer.sanitizeField(safe(draft.getUserDegree())));
        d.put("yearsOfExperience", draft.getYearsOfExperience());
        d.put("homeCity", ResumeSanitizer.sanitizeField(safe(draft.getHomeCity())));
        d.put("expectedSalaryMinK", draft.getExpectedSalaryMinK());
        d.put("expectedSalaryMaxK", draft.getExpectedSalaryMaxK());
        d.put("suggestedTargetLevels", sanitizeStringList(draft.getSuggestedTargetLevels()));
        d.put("suggestedTargetRoles", sanitizeStringList(draft.getSuggestedTargetRoles()));
        d.put("coreSkills", sanitizeStringList(draft.getCoreSkills()));
        d.put("bonusSkills", sanitizeStringList(draft.getBonusSkills()));
        String cleanedDraftSummary = stripAutoTitleHeading(safe(draft.getSummaryText()), rawResumeTitle, rawFileBaseName);
        d.put("summaryText", ResumeSanitizer.sanitizeResumeWithReportForExternalAi(cleanedDraftSummary, rawResumeTitle).sanitizedText());

        List<Map<String, Object>> projects = new ArrayList<>();
        if (draft.getProjects() != null) {
            for (ResumeModels.ParsedResumeProjectDto p : draft.getProjects()) {
                if (p == null) continue;
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("name", ResumeSanitizer.sanitizeField(safe(p.getName())));
                pm.put("period", ResumeSanitizer.sanitizeField(safe(p.getPeriod())));
                pm.put("role", ResumeSanitizer.sanitizeField(safe(p.getRole())));
                pm.put("techStack", sanitizeStringList(p.getTechStack()));
                pm.put("highlights", sanitizeStringList(p.getHighlights()));
                projects.add(pm);
            }
        }
        d.put("projects", projects);
        return d;
    }

    private static String stripFileExtension(String fileName) {
        String s = safe(fileName);
        if (s.isEmpty()) return "";
        int dot = s.lastIndexOf('.');
        return dot > 0 ? s.substring(0, dot).trim() : s;
    }

    private static String stripAutoTitleHeading(String text, String rawTitle, String rawFileBase) {
        if (text == null || text.isBlank()) return "";
        String current = text.strip();
        Set<String> candidates = new LinkedHashSet<>();
        if (rawTitle != null && !rawTitle.isBlank()) candidates.add(rawTitle.strip());
        if (rawFileBase != null && !rawFileBase.isBlank()) candidates.add(rawFileBase.strip());
        for (String candidate : candidates) {
            String quoted = Pattern.quote(candidate);
            current = current.replaceAll("(?m)^\\h*#+\\h*" + quoted + "\\h*(?:\\r?\\n|$)", "");
            current = current.replaceAll("(?<=^|[。；;，,\\s])#+\\h*" + quoted + "\\h*", "");
        }
        return current.strip();
    }

    private static String buildExploreSkipSummary(
            Set<String> notLoggedIn,
            Set<String> riskCooldown,
            Set<String> skipped,
            boolean allSkipped
    ) {
        List<String> parts = new ArrayList<>();
        if (!notLoggedIn.isEmpty()) {
            parts.add("未登录：" + joinPlatformLabels(notLoggedIn));
        }
        if (!riskCooldown.isEmpty()) {
            parts.add("风控冷却中：" + joinPlatformLabels(riskCooldown));
        }
        if (!skipped.isEmpty()) {
            parts.add("不支持或未就绪：" + joinPlatformLabels(skipped));
        }
        String detail = parts.isEmpty() ? "" : "（" + String.join("；", parts) + "）";
        return allSkipped
                ? "指定平台均未就绪" + detail + "，本次仅返回本机已有样本，未消耗探索冷却额度"
                : "部分指定平台未就绪已跳过" + detail + "，仅对已就绪平台执行实时探索";
    }

    private static String joinPlatformLabels(Collection<String> platforms) {
        List<String> labels = new ArrayList<>();
        for (String p : platforms) {
            labels.add(ScoringModels.platformLabel(p));
        }
        return String.join("、", labels);
    }

    private static List<String> sanitizeStringList(List<String> list) {
        if (list == null || list.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(list.size());
        for (String item : list) {
            if (item != null && !item.isBlank()) {
                out.add(ResumeSanitizer.sanitizeField(item));
            }
        }
        return out;
    }

    private static String maybeSanitize(String raw, boolean sanitize) {
        if (raw == null || raw.isBlank()) return raw;
        return sanitize ? ResumeSanitizer.sanitizeField(raw) : raw;
    }

    private static String anonymousResumeLabel(Long resumeId, String resumeKind) {
        boolean isTailored = ResumeModels.KIND_TAILORED.equalsIgnoreCase(resumeKind);
        String prefix = isTailored ? "岗位优化建议" : "母版简历";
        return resumeId != null ? prefix + " #" + resumeId : prefix;
    }

    private static Map<String, Object> sanitizeStructuredFacts(
            M3DecisionModels.StructuredIntelFactsDto src,
            boolean sanitize
    ) {
        if (src == null || src.isEmpty()) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        if (src.getMonthlySalaryK() != null) m.put("monthlySalaryK", src.getMonthlySalaryK());
        if (src.getSalaryMonths() != null) m.put("salaryMonths", src.getSalaryMonths());
        if (src.getAnnualBonusK() != null) m.put("annualBonusK", src.getAnnualBonusK());
        if (src.getProbationDiscountPct() != null) m.put("probationDiscountPct", src.getProbationDiscountPct());
        if (src.getProbationMonths() != null) m.put("probationMonths", src.getProbationMonths());
        if (src.getWorkSchedule() != null) m.put("workSchedule", maybeSanitize(src.getWorkSchedule(), sanitize));
        if (src.getWeeklyWorkHours() != null) m.put("weeklyWorkHours", src.getWeeklyWorkHours());
        if (src.getCommuteMinutesOneWay() != null) m.put("commuteMinutesOneWay", src.getCommuteMinutesOneWay());
        if (src.getTeamSize() != null) m.put("teamSize", maybeSanitize(src.getTeamSize(), sanitize));
        if (src.getReportTo() != null) m.put("reportTo", maybeSanitize(src.getReportTo(), sanitize));
        if (src.getConversionRate() != null) m.put("conversionRate", maybeSanitize(src.getConversionRate(), sanitize));
        if (src.getBenefitsSummary() != null) m.put("benefitsSummary", maybeSanitize(src.getBenefitsSummary(), sanitize));
        if (src.getOfferDeadline() != null) m.put("offerDeadline", maybeSanitize(src.getOfferDeadline(), sanitize));
        if (src.getOtherTerms() != null) m.put("otherTerms", maybeSanitize(src.getOtherTerms(), sanitize));
        return m;
    }

    private static Map<String, Object> sanitizeCompanySnapshot(
            Phase3Models.CompanySnapshotDto snap,
            boolean sanitize
    ) {
        if (snap == null) return null;
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("companyName", snap.getCompanyName());
        m.put("legalEntityName", snap.getLegalEntityName());
        m.put("industry", snap.getIndustry());
        m.put("cityHint", snap.getCityHint());
        m.put("businessSummary", maybeSanitize(snap.getBusinessSummary(), sanitize));
        m.put("fundingAndScale", maybeSanitize(snap.getFundingAndScale(), sanitize));
        m.put("reputationSummary", maybeSanitize(snap.getReputationSummary(), sanitize));
        m.put("webSearchEnabled", snap.isWebSearchEnabled());
        m.put("searchProvider", snap.getSearchProvider());
        m.put("updatedAt", snap.getUpdatedAt());
        if (snap.getUserNotes() != null && !snap.getUserNotes().isBlank()) {
            m.put("userNotes", maybeSanitize(snap.getUserNotes(), sanitize));
        }
        return m;
    }

    private static List<Map<String, Object>> sanitizeRedFlags(
            List<Phase3Models.RedFlagDto> flags,
            boolean sanitize
    ) {
        if (flags == null || flags.isEmpty()) return List.of();
        List<Map<String, Object>> out = new ArrayList<>(flags.size());
        for (Phase3Models.RedFlagDto f : flags) {
            if (f == null) continue;
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("severity", f.getSeverity());
            m.put("category", f.getCategory());
            m.put("title", maybeSanitize(f.getTitle(), sanitize));
            m.put("detail", maybeSanitize(f.getDetail(), sanitize));
            m.put("sourceUrl", f.getSourceUrl());
            m.put("verified", f.isVerified());
            out.add(m);
        }
        return out;
    }

    private static String firstNonBlank(String... candidates) {
        if (candidates == null) return "";
        for (String c : candidates) {
            if (c != null && !c.isBlank()) {
                return c.trim();
            }
        }
        return "";
    }

    private static void requireMasterResume(
            Long candidateId,
            Long selfTailoredId,
            UserResumeService.ResumeDetailResult detail
    ) {
        if (detail == null || detail.resume() == null) {
            throw new IllegalArgumentException("指定的来源母版简历不存在：parent_resume_id=" + candidateId);
        }
        if (selfTailoredId != null && Objects.equals(candidateId, selfTailoredId)) {
            throw new IllegalArgumentException("来源母版不能指向当前岗位优化建议自身：parent_resume_id=" + candidateId);
        }
        String kind = detail.resume().getResumeKind();
        if (ResumeModels.KIND_TAILORED.equalsIgnoreCase(kind)
                || (kind != null && !kind.isBlank() && !ResumeModels.KIND_MASTER.equalsIgnoreCase(kind))) {
            throw new IllegalArgumentException(
                    "来源档案必须为母版简历（MASTER），禁止将岗位定制版设为母版：parent_resume_id=" + candidateId);
        }
    }

    private Long resolveParentMasterResumeId(Long explicitParentId, long trackId) {
        if (explicitParentId != null && explicitParentId > 0) {
            return explicitParentId;
        }
        if (jobTrackService != null) {
            JobTrackEntity track = jobTrackService.getTrackEntityById(trackId);
            if (track != null && track.getResumeId() != null) {
                return track.getResumeId();
            }
        }
        if (userResumeService != null) {
            Long activeId = userResumeService.getCurrentProfileActiveResumeId();
            if (activeId != null) return activeId;
            return userResumeService.resolveGlobalDefaultMasterResumeId(true);
        }
        return null;
    }

    private static String buildSuggestionTitle(CanonicalJob job) {
        String company = safe(job.getCompanyName());
        String role = safe(job.getJobName());
        if (!company.isEmpty() && !role.isEmpty()) {
            return company + " · " + role + "（MCP优化建议）";
        }
        return (!role.isEmpty() ? role : "目标岗位") + "（MCP优化建议）";
    }

    private static String buildFallbackAdviceMarkdown(
            CanonicalJob job,
            String positioning,
            String summary,
            List<Phase3Models.ResumeKeywordAlignmentDto> alignments,
            List<Phase3Models.ResumeRewriteItemDto> rewrites,
            String greeting
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("# ").append(safe(job.getCompanyName())).append(" · ").append(safe(job.getJobName())).append(" 简历优化建议\n\n");
        if (positioning != null && !positioning.isBlank()) {
            sb.append("## 投递定位\n").append(positioning.trim()).append("\n\n");
        }
        if (summary != null && !summary.isBlank()) {
            sb.append("## 个人优势摘要建议\n").append(summary.trim()).append("\n\n");
        }
        if (!alignments.isEmpty()) {
            sb.append("## JD 关键词对齐\n");
            for (Phase3Models.ResumeKeywordAlignmentDto a : alignments) {
                if (a == null) continue;
                sb.append("- **").append(safe(a.getKeyword())).append("** [").append(safe(a.getStatus())).append("]：")
                        .append(safe(a.getActionHint())).append("\n");
            }
            sb.append("\n");
        }
        if (!rewrites.isEmpty()) {
            sb.append("## 逐条改写对照清单\n");
            for (Phase3Models.ResumeRewriteItemDto r : rewrites) {
                if (r == null) continue;
                sb.append("- **").append(safe(r.getSection()));
                if (r.getProjectName() != null && !r.getProjectName().isBlank()) {
                    sb.append(" / ").append(r.getProjectName().trim());
                }
                sb.append("**\n");
                if (r.getOriginalFocus() != null && !r.getOriginalFocus().isBlank()) {
                    sb.append("  - 原表述：").append(r.getOriginalFocus().trim()).append("\n");
                }
                if (r.getSuggestedRewrite() != null && !r.getSuggestedRewrite().isBlank()) {
                    sb.append("  - 建议改写：").append(r.getSuggestedRewrite().trim()).append("\n");
                }
                if (r.getRationale() != null && !r.getRationale().isBlank()) {
                    sb.append("  - 意图：").append(r.getRationale().trim()).append("\n");
                }
            }
            sb.append("\n");
        }
        if (greeting != null && !greeting.isBlank()) {
            sb.append("## 专属开场白\n").append(greeting.trim()).append("\n");
        }
        return sb.toString().trim();
    }

    private void requireValidTrackIfExplicit(Long requestedTrackId) {
        if (requestedTrackId == null) return;
        if (requestedTrackId <= 0) {
            throw new IllegalArgumentException("无效的求职方向参数：track_id=" + requestedTrackId);
        }
        if (jobTrackService != null && jobTrackService.getTrackEntityById(requestedTrackId) == null) {
            throw new IllegalArgumentException("指定的求职方向不存在：track_id=" + requestedTrackId);
        }
    }

    private long resolveEffectiveTrackId(Long requestedTrackId) {
        if (requestedTrackId != null) {
            requireValidTrackIfExplicit(requestedTrackId);
            return requestedTrackId;
        }
        if (jobTrackService != null) return jobTrackService.resolveTrackIdOrDefault(null);
        return JobTrackModels.DEFAULT_TRACK_ID;
    }

    private ScoringModels.PreferenceProfileDto safeGetProfileForTrack(Long trackId) {
        try {
            if (jobTrackService != null && trackId != null) {
                return jobTrackService.getProfileForTrack(trackId);
            }
            if (preferenceProfileService != null) {
                return preferenceProfileService.getOrCreateActiveProfile();
            }
        } catch (Exception ignore) {}
        return null;
    }

    private List<String> resolveTrackKeywordsQuietly(Long trackId) {
        if (trackId == null || jobTrackService == null) return List.of();
        try {
            JobTrackEntity track = jobTrackService.getTrackEntityById(trackId);
            if (track == null) return List.of();
            return JobTrackService.resolveTrackKeywords(track, jobTrackService.getProfileForTrack(trackId));
        } catch (Exception e) {
            return List.of();
        }
    }

    private Long findTrackIdByName(String raw) {
        if (jobTrackService == null || raw == null || raw.isBlank()) return null;
        String target = raw.trim().toLowerCase(Locale.ROOT);
        for (JobTrackEntity t : jobTrackService.listTrackEntities()) {
            if (t != null && t.getName() != null && t.getName().trim().toLowerCase(Locale.ROOT).equals(target)) {
                return t.getId();
            }
        }
        return null;
    }

    private static String deriveJobStatus(CanonicalJob job, boolean starred, JobApplicationTrackerEntity tracker) {
        if (Integer.valueOf(1).equals(job.getUserIgnored()) || BossService.OBS_IGNORED.equals(job.getObservationStatus())) {
            return "IGNORED";
        }
        if (BossService.OBS_CLOSED_CONFIRMED.equals(job.getObservationStatus())
                || BossService.isClosedRecruitmentStatus(job.getRecruitmentStatus())) {
            return "CLOSED";
        }
        if (tracker != null && tracker.getStage() != null) {
            return tracker.getStage().toUpperCase(Locale.ROOT);
        }
        if (PlatformJobAdapter.isDeliveredStatus(job.getDeliveryStatus())) {
            return "APPLIED";
        }
        return starred ? "STARRED" : "NEW";
    }

    private static boolean matchesStatusFilter(
            String filter,
            String derivedStatus,
            CanonicalJob job,
            boolean starred,
            JobApplicationTrackerEntity tracker
    ) {
        return switch (filter) {
            case "ALL" -> true;
            case "ACTIVE" -> !"IGNORED".equals(derivedStatus) && !"CLOSED".equals(derivedStatus)
                    && (job.getUserArchived() == null || job.getUserArchived() <= BossService.ARCHIVE_NONE);
            case "NEW", "UNAPPLIED", "PENDING" -> !"IGNORED".equals(derivedStatus) && !"CLOSED".equals(derivedStatus)
                    && tracker == null && !PlatformJobAdapter.isDeliveredStatus(job.getDeliveryStatus())
                    && (job.getUserArchived() == null || job.getUserArchived() <= BossService.ARCHIVE_NONE);
            case "STARRED" -> starred && !"IGNORED".equals(derivedStatus);
            case "APPLIED" -> PlatformJobAdapter.isDeliveredStatus(job.getDeliveryStatus())
                    || (tracker != null && !ApplicationTrackerService.STAGE_REJECTED.equals(tracker.getStage())
                    && !ApplicationTrackerService.STAGE_WITHDRAWN.equals(tracker.getStage()));
            case "INTERVIEWING" -> tracker != null && (ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED.equals(tracker.getStage())
                    || ApplicationTrackerService.STAGE_INTERVIEWING.equals(tracker.getStage()));
            case "OFFER" -> tracker != null && ApplicationTrackerService.STAGE_OFFER.equals(tracker.getStage());
            case "IGNORED" -> "IGNORED".equals(derivedStatus);
            default -> filter.equalsIgnoreCase(derivedStatus);
        };
    }

    private static boolean matchesKeyword(CanonicalJob job, String keyword) {
        return containsIgnoreCase(job.getJobName(), keyword)
                || containsIgnoreCase(job.getCompanyName(), keyword)
                || containsIgnoreCase(job.getJobLabels(), keyword)
                || containsIgnoreCase(job.getJobDescription(), keyword)
                || containsIgnoreCase(job.getLocation(), keyword);
    }

    private static boolean containsIgnoreCase(String text, String needle) {
        if (text == null || needle == null) return false;
        return text.toLowerCase(Locale.ROOT).contains(needle.toLowerCase(Locale.ROOT));
    }

    private static String normalizeGradeOrNull(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "S", "A", "B", "C", "D" -> up;
            default -> throw new IllegalArgumentException("无效的分档参数 min_grade（仅支持 S / A / B / C / D）：" + raw);
        };
    }

    private static int gradeRank(String grade) {
        if (grade == null) return 0;
        return switch (grade.trim().toUpperCase(Locale.ROOT)) {
            case "S" -> 5;
            case "A" -> 4;
            case "B" -> 3;
            case "C" -> 2;
            case "D" -> 1;
            default -> 0;
        };
    }

    private static String nonBlankKey(CanonicalJob job, String platform) {
        if (job.getJobKey() != null && !job.getJobKey().isBlank()) return job.getJobKey().trim();
        return job.getId() != null ? platform + ":id:" + job.getId() : "";
    }

    private static Long parsePositiveLong(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            long v = Long.parseLong(raw.trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static LocalDateTime parseCommTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        try {
            return LocalDateTime.parse(raw.trim(), COMM_TS_FMT);
        } catch (Exception e) {
            try {
                return LocalDateTime.parse(raw.trim());
            } catch (Exception ignore) {
                return null;
            }
        }
    }

    private static void copyIfPresent(Map<String, Object> src, Map<String, Object> dst, String key) {
        if (src.containsKey(key)) {
            dst.put(key, src.get(key));
        }
    }

    private static String safe(String s) {
        return s == null ? "" : s.trim();
    }
}
