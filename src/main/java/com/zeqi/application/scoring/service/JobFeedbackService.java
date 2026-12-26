package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobApplicationTrackerEntity;
import com.zeqi.application.scoring.entity.JobFeedbackEntity;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobApplicationTrackerMapper;
import com.zeqi.application.scoring.mapper.JobFeedbackMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.util.*;

/**
 * M3（Issue #5）：忽略/拉黑原因回流与轻量可解释调优建议服务（0-Key、纯本地聚合，绝不做黑盒自动改权重）。
 */
@Slf4j
@Service
public class JobFeedbackService {

    public static final String ACTION_IGNORE = "IGNORE";
    public static final String ACTION_BLACKLIST_COMPANY = "BLACKLIST_COMPANY";

    public static final String REASON_SALARY_LOW = "SALARY_LOW";
    public static final String REASON_ROLE_MISMATCH = "ROLE_MISMATCH";
    public static final String REASON_LOCATION_BAD = "LOCATION_BAD";
    public static final String REASON_COMPANY_RISK = "COMPANY_RISK";
    public static final String REASON_THRESHOLD_MISMATCH = "THRESHOLD_MISMATCH";
    public static final String REASON_OTHER = "OTHER";

    public static final String SUGGEST_RAISE_HARD_FLOOR = "RAISE_HARD_FLOOR";
    public static final String SUGGEST_ADD_EXCLUDE_KEYWORD = "ADD_EXCLUDE_KEYWORD";
    public static final String SUGGEST_ENABLE_OUTSOURCE_VETO = "ENABLE_OUTSOURCE_VETO";
    public static final String SUGGEST_INFO = "INFO";

    private static final int MIN_ROLE_MISMATCH_NEGATIVES = 8;
    private static final int MIN_BACKGROUND_JOBS = 10;
    private static final int MIN_CANDIDATE_NEG_HITS = 3;
    private static final double MIN_CONTRAST_LIFT = 2.0;
    private static final double MAX_BACKGROUND_RATE = 0.20;
    private static final int MIN_THRESHOLD_MISMATCH_HITS = 5;

    private static final Map<String, String> REASON_LABELS = new LinkedHashMap<>();
    static {
        REASON_LABELS.put(REASON_SALARY_LOW, "薪资偏低 / 福利不及预期");
        REASON_LABELS.put(REASON_ROLE_MISMATCH, "岗位方向或技能不符");
        REASON_LABELS.put(REASON_LOCATION_BAD, "城市或通勤不合适");
        REASON_LABELS.put(REASON_COMPANY_RISK, "公司性质 / 外包 / 避坑");
        REASON_LABELS.put(REASON_THRESHOLD_MISMATCH, "学历或经验门槛不符");
        REASON_LABELS.put(REASON_OTHER, "其他原因");
    }

    /** 常见非技能型拒岗高频特征短词（0-Key 本地兜底候选，最终统一经真实排雷匹配器核验） */
    private static final List<String> COMMON_PITFALL_TERMS = List.of(
            "高压电工", "低压电工", "高压", "低压", "弱电", "强电", "电工证", "登高", "高处作业", "特种作业",
            "视频监控", "安防监控", "门禁", "消防", "机房", "驻场", "出差", "外派", "倒班", "夜班",
            "三班倒", "两班倒", "轮班", "值班", "单休", "大小周", "电销", "电话销售", "网销", "地推",
            "客服", "售后", "物业", "搬运", "装卸", "司机", "驾驶证", "自带车", "培训贷", "招生",
            "课程顾问", "催收", "保险代理", "房产中介", "劳务派遣", "外包", "驻外", "出国", "销售"
    );

    /** 岗位标签中常见的福利/通用属性停用词，避免被误提为排雷建议 */
    private static final Set<String> LABEL_STOP_WORDS = Set.of(
            "五险一金", "六险一金", "双休", "周末双休", "年底双薪", "年终奖", "绩效奖金", "全勤奖",
            "带薪年假", "补充医疗保险", "定期体检", "员工旅游", "节日福利", "股票期权", "餐补", "房补",
            "交通补助", "通讯补贴", "高温补贴", "加班补助", "包吃", "包住", "包吃包住", "免费班车",
            "弹性工作", "岗位晋升", "技能培训", "专业培训", "不限", "经验不限", "学历不限", "无需经验",
            "全职", "兼职", "实习", "校招", "社招", "应届生", "在校生", "大专", "本科", "硕士", "博士",
            "高中", "中专", "中技", "初中", "1年以内", "1-3年", "3-5年", "5-10年", "10年以上",
            "急聘", "急招", "直招", "平台推荐", "高回复率", "高薪", "待遇优厚", "氛围好", "大平台"
    );

    private final JobFeedbackMapper feedbackMapper;
    private final PlatformJobAdapterRegistry adapterRegistry;
    private final PreferenceProfileService preferenceProfileService;
    private final JobTrackService jobTrackService;

    @Autowired(required = false)
    private StarredJobService starredJobService;

    @Autowired(required = false)
    private JobApplicationTrackerMapper applicationTrackerMapper;

    @Autowired(required = false)
    private BossService bossService;

    @Autowired
    public JobFeedbackService(
            @Autowired(required = false) JobFeedbackMapper feedbackMapper,
            @Autowired(required = false) PlatformJobAdapterRegistry adapterRegistry,
            @Autowired(required = false) PreferenceProfileService preferenceProfileService,
            @Autowired(required = false) JobTrackService jobTrackService
    ) {
        this.feedbackMapper = feedbackMapper;
        this.adapterRegistry = adapterRegistry;
        this.preferenceProfileService = preferenceProfileService;
        this.jobTrackService = jobTrackService;
    }

    public void setProtectionServicesForTesting(
            StarredJobService starredJobService,
            JobApplicationTrackerMapper applicationTrackerMapper
    ) {
        this.starredJobService = starredJobService;
        this.applicationTrackerMapper = applicationTrackerMapper;
    }

    public void setBossServiceForTesting(BossService bossService) {
        this.bossService = bossService;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FeedbackRecordRequest {
        private String platform;
        private Long jobId;
        private String jobKey;
        private Long trackId;
        private String actionType;
        private String reasonCode;
        private String reasonNote;
        private String companyName;
        private String jobName;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ReasonStatDto {
        private String code;
        private String label;
        private int count;
        private double share;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NameCountDto {
        private String name;
        private int count;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TuningSuggestionDto {
        private String id;
        private String title;
        private String detail;
        private String actionType;
        private String suggestedValue;
        private String actionLabel;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class FeedbackInsightsDto {
        private int days;
        private Long trackId;
        private int totalCount;
        private int ignoreCount;
        private int blacklistCount;
        private List<ReasonStatDto> reasonDistribution;
        private List<NameCountDto> topIndustries;
        private List<NameCountDto> topScales;
        private List<NameCountDto> salaryBands;
        private List<TuningSuggestionDto> suggestions;
    }

    public static String normalizeReasonCode(String raw) {
        if (raw == null || raw.isBlank()) return REASON_OTHER;
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return REASON_LABELS.containsKey(up) ? up : REASON_OTHER;
    }

    public static String reasonLabel(String code) {
        return REASON_LABELS.getOrDefault(normalizeReasonCode(code), "其他原因");
    }

    public static String normalizeActionType(String raw) {
        if (raw != null && ACTION_BLACKLIST_COMPANY.equalsIgnoreCase(raw.trim())) {
            return ACTION_BLACKLIST_COMPANY;
        }
        return ACTION_IGNORE;
    }

    public JobFeedbackEntity recordFeedback(FeedbackRecordRequest req) {
        if (feedbackMapper == null || req == null) return null;
        String platform = safeNormalizePlatform(req.getPlatform());
        String actionType = normalizeActionType(req.getActionType());
        String reasonCode = normalizeReasonCode(req.getReasonCode());
        String reasonNote = clampNullable(req.getReasonNote(), 300);

        CanonicalJob job = resolveCanonicalJob(platform, req.getJobId(), req.getJobKey());
        String jobKey = job != null && isNonBlank(job.getJobKey())
                ? job.getJobKey().trim()
                : (isNonBlank(req.getJobKey()) ? req.getJobKey().trim()
                : (req.getJobId() != null ? platform + ":id:" + req.getJobId()
                : (isNonBlank(req.getCompanyName()) ? "company:" + req.getCompanyName().trim() : "unknown")));

        String companyName = job != null && isNonBlank(job.getCompanyName())
                ? job.getCompanyName().trim() : clampNullable(req.getCompanyName(), 120);
        String jobName = job != null && isNonBlank(job.getJobName())
                ? job.getJobName().trim() : clampNullable(req.getJobName(), 120);
        String industry = job != null ? clampNullable(job.getIndustry(), 80) : null;
        String scale = job != null ? clampNullable(job.getCompanyScale(), 60) : null;
        Double salaryMedianK = resolveSalaryMedianK(job != null ? job.getSalary() : null);

        Long trackId = req.getTrackId() != null && req.getTrackId() > 0 ? req.getTrackId() : null;
        // 在「全部方向」视图操作且岗位仅归属唯一求职方向时，自动补全 trackId，减少无方向归属反馈。
        if (trackId == null && job != null && isNonBlank(job.getTrackIdsJson())) {
            List<Long> ownerTracks = JobTrackService.parseTrackIds(job.getTrackIdsJson());
            if (ownerTracks.size() == 1) {
                trackId = ownerTracks.get(0);
            }
        }

        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.LOCK.lock();
        try {
            // 10 分钟内对同一岗位同一动作补选/改选原因时直接就地更新，避免重复计数
            List<JobFeedbackEntity> recent = feedbackMapper.selectList(
                    new QueryWrapper<JobFeedbackEntity>()
                            .eq("platform", platform)
                            .eq("job_key", jobKey)
                            .eq("action_type", actionType)
                            .eq(trackId != null, "track_id", trackId)
                            .isNull(trackId == null, "track_id")
                            .ge("created_at", now.minusMinutes(10))
                            .orderByDesc("id"));
            if (recent != null && !recent.isEmpty()) {
                JobFeedbackEntity existing = recent.getFirst();
                existing.setReasonCode(reasonCode);
                if (reasonNote != null) existing.setReasonNote(reasonNote);
                if (companyName != null && !isNonBlank(existing.getCompanyName())) existing.setCompanyName(companyName);
                if (jobName != null && !isNonBlank(existing.getJobName())) existing.setJobName(jobName);
                if (industry != null && !isNonBlank(existing.getIndustry())) existing.setIndustry(industry);
                if (scale != null && !isNonBlank(existing.getCompanyScale())) existing.setCompanyScale(scale);
                if (salaryMedianK != null && existing.getSalaryMedianK() == null) existing.setSalaryMedianK(salaryMedianK);
                feedbackMapper.updateById(existing);
                return existing;
            }

            JobFeedbackEntity entity = new JobFeedbackEntity();
            entity.setPlatform(platform);
            entity.setJobKey(jobKey);
            entity.setSourceRowId(req.getJobId());
            entity.setTrackId(trackId);
            entity.setActionType(actionType);
            entity.setReasonCode(reasonCode);
            entity.setReasonNote(reasonNote);
            entity.setCompanyName(companyName);
            entity.setJobName(jobName);
            entity.setIndustry(industry);
            entity.setCompanyScale(scale);
            entity.setSalaryMedianK(salaryMedianK);
            entity.setCreatedAt(now);
            feedbackMapper.insert(entity);
            return entity;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public FeedbackInsightsDto getInsights(int rawDays, Long trackId) {
        int days = Math.max(7, Math.min(180, rawDays <= 0 ? 30 : rawDays));
        if (feedbackMapper == null) {
            return emptyInsights(days, trackId);
        }
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime since = now.minusDays(days);
        TrackWorkspaceCheck trackCheck = checkMultiTrackWorkspace();
        boolean multiTrackWorkspace = trackCheck.multiTrack();

        QueryWrapper<JobFeedbackEntity> qw = new QueryWrapper<JobFeedbackEntity>()
                .ge("created_at", since)
                .orderByDesc("created_at");
        if (trackId != null && trackId > 0) {
            if (multiTrackWorkspace) {
                // 多求职方向下严格按 track_id 隔离，防止不同方向或全局 NULL 反馈交叉污染调优建议。
                qw.eq("track_id", trackId);
            } else {
                qw.and(w -> w.eq("track_id", trackId).or().isNull("track_id"));
            }
        }
        List<JobFeedbackEntity> rawRows = feedbackMapper.selectList(qw);
        if (rawRows == null || rawRows.isEmpty()) {
            return emptyInsights(days, trackId);
        }

        // 按 (platform, job_key) 去重，保留最近一次反馈，避免同一岗位重复操作放大计数。
        List<JobFeedbackEntity> rows = deduplicateFeedbackRows(rawRows);
        if (rows.isEmpty()) {
            return emptyInsights(days, trackId);
        }

        int total = rows.size();
        int ignoreCount = 0;
        int blacklistCount = 0;
        Map<String, Integer> reasonCounts = new LinkedHashMap<>();
        for (String code : REASON_LABELS.keySet()) {
            reasonCounts.put(code, 0);
        }
        Map<String, Integer> industryCounts = new HashMap<>();
        Map<String, Integer> scaleCounts = new HashMap<>();
        Map<String, Integer> salaryBandCounts = new LinkedHashMap<>();
        salaryBandCounts.put("≤10K", 0);
        salaryBandCounts.put("10-15K", 0);
        salaryBandCounts.put("15-20K", 0);
        salaryBandCounts.put("20-30K", 0);
        salaryBandCounts.put(">30K", 0);

        List<Double> salaryLowSamples = new ArrayList<>();
        for (JobFeedbackEntity row : rows) {
            if (ACTION_BLACKLIST_COMPANY.equalsIgnoreCase(row.getActionType())) blacklistCount++;
            else ignoreCount++;

            String rc = normalizeReasonCode(row.getReasonCode());
            reasonCounts.merge(rc, 1, Integer::sum);

            if (isNonBlank(row.getIndustry())) {
                industryCounts.merge(row.getIndustry().trim(), 1, Integer::sum);
            }
            if (isNonBlank(row.getCompanyScale())) {
                scaleCounts.merge(row.getCompanyScale().trim(), 1, Integer::sum);
            }
            if (row.getSalaryMedianK() != null && row.getSalaryMedianK() > 0) {
                double sal = row.getSalaryMedianK();
                String band = sal <= 10.0 ? "≤10K"
                        : sal <= 15.0 ? "10-15K"
                        : sal <= 20.0 ? "15-20K"
                        : sal <= 30.0 ? "20-30K"
                        : ">30K";
                salaryBandCounts.merge(band, 1, Integer::sum);
                if (REASON_SALARY_LOW.equals(rc)) {
                    salaryLowSamples.add(sal);
                }
            }
        }

        List<ReasonStatDto> reasonStats = reasonCounts.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .map(e -> ReasonStatDto.builder()
                        .code(e.getKey())
                        .label(reasonLabel(e.getKey()))
                        .count(e.getValue())
                        .share(Math.round((e.getValue() * 1000.0) / total) / 1000.0)
                        .build())
                .toList();

        List<NameCountDto> topIndustries = topN(industryCounts, 5);
        List<NameCountDto> topScales = topN(scaleCounts, 5);
        List<NameCountDto> salaryBands = salaryBandCounts.entrySet().stream()
                .filter(e -> e.getValue() > 0)
                .map(e -> new NameCountDto(e.getKey(), e.getValue()))
                .toList();

        List<TuningSuggestionDto> suggestions;
        // 多方向工作区未指定具体 trackId（如全局汇总视图）或方向列表读取失败时，只展示只读统计画像，不生成跨方向混合的可执行调优建议。
        if (trackCheck.failed() || (multiTrackWorkspace && (trackId == null || trackId <= 0))) {
            suggestions = Collections.emptyList();
        } else {
            ProfileLoadResult profileResult = loadProfileWithStatus(trackId);
            suggestions = buildDeterministicSuggestions(
                    days, now, since, trackId, multiTrackWorkspace, rows, reasonStats, reasonCounts,
                    salaryLowSamples, industryCounts.keySet(), profileResult.profile(), profileResult.failed());
        }

        return FeedbackInsightsDto.builder()
                .days(days)
                .trackId(trackId)
                .totalCount(total)
                .ignoreCount(ignoreCount)
                .blacklistCount(blacklistCount)
                .reasonDistribution(reasonStats)
                .topIndustries(topIndustries)
                .topScales(topScales)
                .salaryBands(salaryBands)
                .suggestions(suggestions)
                .build();
    }

    private List<TuningSuggestionDto> buildDeterministicSuggestions(
            int days,
            LocalDateTime now,
            LocalDateTime since,
            Long trackId,
            boolean multiTrackWorkspace,
            List<JobFeedbackEntity> dedupedRows,
            List<ReasonStatDto> reasonStats,
            Map<String, Integer> reasonCounts,
            List<Double> salaryLowSamples,
            Set<String> observedIndustries,
            PreferenceProfileDto profile,
            boolean profileLoadFailed
    ) {
        List<TuningSuggestionDto> out = new ArrayList<>();
        Integer currentFloor = profile != null ? profile.getHardFloorSalaryK() : null;
        boolean outsourceVetoOn = profile != null && profile.getHardVetoRules() != null
                && profile.getHardVetoRules().isVetoOutsource();

        // 建议 1：因薪资偏低多次忽略 -> 建议提高硬底薪
        int salaryLowCount = reasonCounts.getOrDefault(REASON_SALARY_LOW, 0);
        if (salaryLowCount >= 3 && !salaryLowSamples.isEmpty()) {
            Collections.sort(salaryLowSamples);
            int p75Idx = Math.min(salaryLowSamples.size() - 1, (int) Math.floor(salaryLowSamples.size() * 0.75));
            int rejectedCapK = Math.max(1, (int) Math.round(salaryLowSamples.get(p75Idx)));
            int suggestedFloor = Math.min(200, rejectedCapK + 1);
            if (currentFloor == null || suggestedFloor > currentFloor) {
                out.add(TuningSuggestionDto.builder()
                        .id("raise-hard-floor-" + suggestedFloor)
                        .title("提高最低可接受底薪至 " + suggestedFloor + "K")
                        .detail(String.format("近 %d 天因「薪资偏低」忽略 %d 个岗位（多数 ≤ %dK），调高硬底薪可直接在初筛过滤低薪岗。",
                                days, salaryLowCount, rejectedCapK))
                        .actionType(SUGGEST_RAISE_HARD_FLOOR)
                        .suggestedValue(String.valueOf(suggestedFloor))
                        .actionLabel("一键调至 " + suggestedFloor + "K")
                        .build());
            }
        }

        // 建议 2：多次因公司避坑忽略/拉黑 -> 开启外包红线（不再按行业直接建议排雷词）
        int companyRiskCount = reasonCounts.getOrDefault(REASON_COMPANY_RISK, 0);
        if (companyRiskCount >= 2 && !outsourceVetoOn && out.size() < 3) {
            out.add(TuningSuggestionDto.builder()
                    .id("enable-outsource-veto")
                    .title("开启「外包 / 驻场一票否决」红线")
                    .detail(String.format("近 %d 天因「公司性质 / 外包 / 避坑」拒绝了 %d 个岗位，开启外包红线后系统会自动将外包/驻场降档沉底。",
                            days, companyRiskCount))
                    .actionType(SUGGEST_ENABLE_OUTSOURCE_VETO)
                    .suggestedValue("true")
                    .actionLabel("一键开启外包红线")
                    .build());
        }

        // 建议 3：基于「岗位方向或技能不符」拒岗内容，经三样本对比与真实排雷匹配器核验后推荐特征排雷词（最多 2 条）
        int roleMismatchCount = reasonCounts.getOrDefault(REASON_ROLE_MISMATCH, 0);
        if (!profileLoadFailed && profile != null && roleMismatchCount >= MIN_ROLE_MISMATCH_NEGATIVES && out.size() < 3) {
            int maxKwSlots = Math.min(2, 3 - out.size());
            out.addAll(buildRoleMismatchKeywordSuggestions(
                    days, now, since, trackId, multiTrackWorkspace, dedupedRows, observedIndustries, profile, maxKwSlots));
        }

        // 建议 4：学历或经验门槛高频不符 -> 仅温和提醒核对筛选（不直接一键开启严格学历一票否决）
        int thresholdCount = reasonCounts.getOrDefault(REASON_THRESHOLD_MISMATCH, 0);
        if (thresholdCount >= MIN_THRESHOLD_MISMATCH_HITS && isTopTwoReason(reasonStats, REASON_THRESHOLD_MISMATCH) && out.size() < 3) {
            out.add(TuningSuggestionDto.builder()
                    .id("review-threshold-mismatch")
                    .title("建议核对学历与经验筛选门槛")
                    .detail(String.format("近 %d 天因「学历或经验门槛不符」忽略了 %d 个岗位，可前往「薪资与筛选」检查岗位学历筛选、经验筛选及本人学历设置。",
                            days, thresholdCount))
                    .actionType(SUGGEST_INFO)
                    .suggestedValue("filters")
                    .actionLabel("前往核对筛选")
                    .build());
        }

        // 建议 5（兜底提示）：通勤/地点高频不符
        int locBadCount = reasonCounts.getOrDefault(REASON_LOCATION_BAD, 0);
        if (locBadCount >= 3 && out.size() < 3) {
            out.add(TuningSuggestionDto.builder()
                    .id("review-districts")
                    .title("建议收紧目标城市或意向商圈")
                    .detail(String.format("近 %d 天因「城市或通勤不合适」忽略了 %d 个岗位，可在上方补充精准意向商圈或调高「通勤与地点」权重。",
                            days, locBadCount))
                    .actionType(SUGGEST_INFO)
                    .suggestedValue("filters")
                    .actionLabel("前往上方调整")
                    .build());
        }

        return out.size() > 3 ? out.subList(0, 3) : out;
    }

    private record JobTextSample(CanonicalJob job, List<String> labels, String haystackLower) {}

    private record CandidateEvaluation(
            String term,
            int negHits,
            int bgHits,
            double negRate,
            double bgRate,
            double lift,
            List<String> affectedTitles
    ) {}

    private List<TuningSuggestionDto> buildRoleMismatchKeywordSuggestions(
            int days,
            LocalDateTime now,
            LocalDateTime since,
            Long trackId,
            boolean multiTrackWorkspace,
            List<JobFeedbackEntity> dedupedRows,
            Set<String> observedIndustries,
            PreferenceProfileDto profile,
            int maxSuggestions
    ) {
        if (adapterRegistry == null || maxSuggestions <= 0) {
            return Collections.emptyList();
        }

        Set<String> roleMismatchCompositeKeys = new LinkedHashSet<>();
        Set<String> feedbackPlatforms = new LinkedHashSet<>();
        for (JobFeedbackEntity row : dedupedRows) {
            if (!REASON_ROLE_MISMATCH.equals(normalizeReasonCode(row.getReasonCode()))) continue;
            if (!isNonBlank(row.getJobKey())) continue;
            String plat = safeNormalizePlatform(row.getPlatform());
            feedbackPlatforms.add(plat);
            roleMismatchCompositeKeys.add(compositeKey(plat, row.getJobKey()));
        }
        if (roleMismatchCompositeKeys.size() < MIN_ROLE_MISMATCH_NEGATIVES) {
            return Collections.emptyList();
        }

        // 正向保护与受影响统计必须覆盖当前方向全部相关平台（防止在智联拒岗、在 Boss 收藏被跨平台误伤）；
        // 任一依赖数据读取异常时，本轮必须 Fail-Closed 停止生成排雷词建议，绝不将未知状态描述为零误伤。
        LinkedHashMap<String, PlatformJobAdapter> adaptersByPlatform = resolveRelatedAdapters(trackId, feedbackPlatforms);
        if (adaptersByPlatform == null || adaptersByPlatform.isEmpty()) {
            return Collections.emptyList();
        }

        Set<String> trackedPositiveKeys = loadTrackedPositiveCompositeKeys(trackId);
        if (trackedPositiveKeys == null) {
            return Collections.emptyList();
        }
        List<JobTextSample> negativePool = new ArrayList<>();
        List<JobTextSample> positivePool = new ArrayList<>();
        List<JobTextSample> backgroundPool = new ArrayList<>();

        for (Map.Entry<String, PlatformJobAdapter> entry : adaptersByPlatform.entrySet()) {
            String platform = entry.getKey();
            PlatformJobAdapter adapter = entry.getValue();
            List<CanonicalJob> jobs;
            try {
                jobs = adapter.listAllJobs();
            } catch (Exception e) {
                log.warn("读取平台 {} 岗位失败，为避免正向保护漏检已暂停本轮排雷词建议: {}", platform, e.getMessage());
                return Collections.emptyList();
            }
            if (jobs == null || jobs.isEmpty()) continue;

            Set<String> starredKeys = Collections.emptySet();
            if (starredJobService != null) {
                try {
                    Map<String, LocalDateTime> starMap = starredJobService.loadStarredTimeMap(platform);
                    if (starMap != null) starredKeys = starMap.keySet();
                } catch (Exception e) {
                    log.warn("读取平台 {} 收藏保护数据失败，为避免正向保护漏检已暂停本轮排雷词建议: {}", platform, e.getMessage());
                    return Collections.emptyList();
                }
            }

            for (CanonicalJob job : jobs) {
                if (job == null || !isNonBlank(job.getJobKey())) continue;
                String key = job.getJobKey().trim();
                String ck = compositeKey(platform, key);
                boolean inTrack = belongsToTrack(job, trackId, multiTrackWorkspace);

                boolean isPositiveProtected = starredKeys.contains(key)
                        || CanonicalJob.isPlatformFavorite(job.getIsPlatformFavorite(), job.getSourceType())
                        || isDeliveredJob(job)
                        || trackedPositiveKeys.contains(ck);

                // 正向保护样本跨全相关平台生效：只要当前方向可见或属于用户已收藏/已投递/已跟进，均受零误伤保护。
                if (isPositiveProtected && (inTrack || trackId == null || trackId <= 0 || !hasExplicitOtherTrack(job, trackId))) {
                    positivePool.add(toJobTextSample(job));
                    continue;
                }

                if (!inTrack) continue;

                if (roleMismatchCompositeKeys.contains(ck)) {
                    // 已撤销忽略恢复至在招状态的岗位不再作为有效负样本。
                    if (isStillIgnoredOrClosed(job)) {
                        negativePool.add(toJobTextSample(job));
                    }
                    continue;
                }

                if (isActiveBackgroundJob(job, since, now, profile)) {
                    backgroundPool.add(toJobTextSample(job));
                }
            }
        }

        if (negativePool.size() < MIN_ROLE_MISMATCH_NEGATIVES || backgroundPool.size() < MIN_BACKGROUND_JOBS) {
            return Collections.emptyList();
        }

        BossService.BlacklistSnapshot globalBlacklist = loadGlobalBlacklistForSuggestions();
        Set<String> whitelistLower = buildUserProtectedTermsLower(profile, observedIndustries, globalBlacklist);
        List<String> userCoreAndRoleLower = buildUserRoleAndSkillLowerList(profile);
        List<String> activeExcludeRules = buildActiveExcludeRules(profile, globalBlacklist);

        // 从有效负样本中提取候选词（岗位原生标签先按统一标签规则拆分再逐词验证，确保推荐核验与落库评分完全一致）。
        Map<String, String> candidatesByLower = new LinkedHashMap<>();
        List<CrossIndustrySkillCatalog.SkillDefinition> activeSkills = CrossIndustrySkillCatalog.activeSkills();
        for (JobTextSample neg : negativePool) {
            for (String splitLabel : PreferenceProfileService.splitAndCleanTagList(neg.labels())) {
                String clean = cleanCandidateTerm(splitLabel);
                if (clean != null && !isBlockedCandidate(clean, whitelistLower, userCoreAndRoleLower, activeExcludeRules)) {
                    candidatesByLower.putIfAbsent(clean.toLowerCase(Locale.ROOT), clean);
                }
            }
            for (String pitfall : COMMON_PITFALL_TERMS) {
                for (String splitPitfall : PreferenceProfileService.splitAndCleanTagList(List.of(pitfall))) {
                    if (PreScreenScoringService.matchesExcludeKeyword(neg.haystackLower(), splitPitfall)
                            && !isBlockedCandidate(splitPitfall, whitelistLower, userCoreAndRoleLower, activeExcludeRules)) {
                        candidatesByLower.putIfAbsent(splitPitfall.toLowerCase(Locale.ROOT), splitPitfall);
                    }
                }
            }
            for (CrossIndustrySkillCatalog.SkillDefinition skill : activeSkills) {
                String rawCanon = skill.canonical();
                if (rawCanon == null || rawCanon.isBlank()) continue;
                for (String canon : PreferenceProfileService.splitAndCleanTagList(List.of(rawCanon))) {
                    if (canon.length() < 2 || canon.length() > 14) continue;
                    if (PreScreenScoringService.matchesExcludeKeyword(neg.haystackLower(), canon)
                            && !isBlockedCandidate(canon, whitelistLower, userCoreAndRoleLower, activeExcludeRules)) {
                        candidatesByLower.putIfAbsent(canon.toLowerCase(Locale.ROOT), canon);
                    }
                }
            }
        }

        if (candidatesByLower.isEmpty()) {
            return Collections.emptyList();
        }

        int negTotal = negativePool.size();
        int bgTotal = backgroundPool.size();
        List<CandidateEvaluation> qualified = new ArrayList<>();

        for (String term : candidatesByLower.values()) {
            int negHits = 0;
            for (JobTextSample neg : negativePool) {
                if (PreScreenScoringService.matchesExcludeKeyword(neg.haystackLower(), term)) {
                    negHits++;
                }
            }
            if (negHits < MIN_CANDIDATE_NEG_HITS) continue;

            boolean hitsPositive = false;
            for (JobTextSample pos : positivePool) {
                if (PreScreenScoringService.matchesExcludeKeyword(pos.haystackLower(), term)) {
                    hitsPositive = true;
                    break;
                }
            }
            if (hitsPositive) continue;

            int bgHits = 0;
            List<String> sampleTitles = new ArrayList<>(2);
            for (JobTextSample bg : backgroundPool) {
                if (PreScreenScoringService.matchesExcludeKeyword(bg.haystackLower(), term)) {
                    bgHits++;
                    if (sampleTitles.size() < 2 && isNonBlank(bg.job().getJobName())) {
                        String title = bg.job().getJobName().trim();
                        if (!sampleTitles.contains(title)) {
                            sampleTitles.add(title);
                        }
                    }
                }
            }

            double negRate = (double) negHits / negTotal;
            double bgRate = (double) bgHits / bgTotal;
            if (bgRate > MAX_BACKGROUND_RATE) continue;
            if (negRate < bgRate * MIN_CONTRAST_LIFT) continue;

            double lift = (negRate + 0.01) / (bgRate + 0.01);
            qualified.add(new CandidateEvaluation(term, negHits, bgHits, negRate, bgRate, lift, sampleTitles));
        }

        if (qualified.isEmpty()) {
            return Collections.emptyList();
        }

        qualified.sort(Comparator
                .comparingInt(CandidateEvaluation::negHits).reversed()
                .thenComparing(Comparator.comparingDouble(CandidateEvaluation::lift).reversed())
                .thenComparing(Comparator.comparingInt((CandidateEvaluation c) -> c.term().length()).reversed()));

        List<TuningSuggestionDto> results = new ArrayList<>();
        List<String> chosenLower = new ArrayList<>();
        for (CandidateEvaluation eval : qualified) {
            if (results.size() >= maxSuggestions) break;
            String termLower = eval.term().toLowerCase(Locale.ROOT);
            boolean overlapsChosen = chosenLower.stream()
                    .anyMatch(prev -> prev.contains(termLower) || termLower.contains(prev));
            if (overlapsChosen) continue;
            chosenLower.add(termLower);

            String impactPart;
            if (eval.bgHits() == 0) {
                impactPart = "当前在招岗位中暂无受影响岗位，已收藏及已投递岗位均未命中。";
            } else if (!eval.affectedTitles().isEmpty()) {
                impactPart = String.format("当前在招岗位中有 %d 个会受影响（如：%s），已收藏及已投递岗位均未命中。",
                        eval.bgHits(), String.join("、", eval.affectedTitles()));
            } else {
                impactPart = String.format("当前在招岗位中有 %d 个会受影响，已收藏及已投递岗位均未命中。", eval.bgHits());
            }

            results.add(TuningSuggestionDto.builder()
                    .id("exclude-content-" + eval.term())
                    .title("考虑将「" + eval.term() + "」加入排雷词")
                    .detail(String.format("近 %d 天因「岗位方向或技能不符」忽略的 %d 个岗位中，有 %d 个提到「%s」；%s",
                            days, negTotal, eval.negHits(), eval.term(), impactPart))
                    .actionType(SUGGEST_ADD_EXCLUDE_KEYWORD)
                    .suggestedValue(eval.term())
                    .actionLabel("加入排雷词")
                    .build());
        }
        return results;
    }

    private LinkedHashMap<String, PlatformJobAdapter> resolveRelatedAdapters(Long trackId, Set<String> feedbackPlatforms) {
        LinkedHashMap<String, PlatformJobAdapter> map = new LinkedHashMap<>();
        List<PlatformJobAdapter> registered;
        try {
            registered = adapterRegistry.listAllAdapters();
        } catch (Exception e) {
            log.warn("读取已注册平台适配器列表失败，已暂停本轮排雷词建议: {}", e.getMessage());
            return null;
        }
        if (registered != null && !registered.isEmpty()) {
            for (PlatformJobAdapter adapter : registered) {
                if (adapter != null && isNonBlank(adapter.platform())) {
                    map.putIfAbsent(safeNormalizePlatform(adapter.platform()), adapter);
                }
            }
        }
        // 兼容仅 stub find(platform) 的单测场景，并补齐当前轨道配置平台
        Set<String> extraPlatforms = new LinkedHashSet<>(feedbackPlatforms);
        if (trackId != null && trackId > 0 && jobTrackService != null) {
            try {
                JobTrackEntity track = jobTrackService.listTrackEntities().stream()
                        .filter(t -> trackId.equals(t.getId()))
                        .findFirst()
                        .orElse(null);
                if (track != null) {
                    extraPlatforms.addAll(JobTrackService.resolveStoredPlatforms(track.getPlatformsJson()));
                }
            } catch (Exception e) {
                log.warn("读取求职方向 {} 关联平台配置失败，为避免正向保护漏检已暂停本轮排雷词建议: {}", trackId, e.getMessage());
                return null;
            }
        }
        for (String p : extraPlatforms) {
            String norm = safeNormalizePlatform(p);
            if (!map.containsKey(norm)) {
                Optional<PlatformJobAdapter> found = adapterRegistry.find(norm);
                if (found.isEmpty()) {
                    log.warn("相关平台 {} 适配器缺失，为避免正向保护漏检已暂停本轮排雷词建议", norm);
                    return null;
                }
                map.put(norm, found.get());
            }
        }
        return map;
    }

    private Set<String> loadTrackedPositiveCompositeKeys(Long trackId) {
        if (applicationTrackerMapper == null) return Collections.emptySet();
        try {
            QueryWrapper<JobApplicationTrackerEntity> qw = new QueryWrapper<JobApplicationTrackerEntity>()
                    .select("platform", "job_key", "track_id")
                    .isNull("removed_at");
            List<JobApplicationTrackerEntity> tracked = applicationTrackerMapper.selectList(qw);
            if (tracked == null || tracked.isEmpty()) return Collections.emptySet();
            Set<String> keys = new HashSet<>();
            for (JobApplicationTrackerEntity item : tracked) {
                if (item == null || !isNonBlank(item.getJobKey())) continue;
                if (trackId != null && trackId > 0 && item.getTrackId() != null && !trackId.equals(item.getTrackId())) {
                    continue;
                }
                keys.add(compositeKey(safeNormalizePlatform(item.getPlatform()), item.getJobKey()));
            }
            return keys;
        } catch (Exception e) {
            log.warn("读取投后跟进正向保护样本失败，为避免正向保护漏检已暂停本轮排雷词建议: {}", e.getMessage());
            return null;
        }
    }

    private record TrackWorkspaceCheck(boolean multiTrack, boolean failed) {}

    private TrackWorkspaceCheck checkMultiTrackWorkspace() {
        if (jobTrackService == null) return new TrackWorkspaceCheck(false, false);
        try {
            List<JobTrackEntity> tracks = jobTrackService.listTrackEntities();
            return new TrackWorkspaceCheck(tracks != null && tracks.size() > 1, false);
        } catch (Exception e) {
            log.warn("读取求职方向列表失败，为避免跨方向串扰已暂停本轮调优建议: {}", e.getMessage());
            return new TrackWorkspaceCheck(false, true);
        }
    }

    private static List<JobFeedbackEntity> deduplicateFeedbackRows(List<JobFeedbackEntity> rows) {
        Map<String, JobFeedbackEntity> latestByJob = new LinkedHashMap<>();
        int fallbackIdx = 0;
        for (JobFeedbackEntity row : rows) {
            if (row == null) continue;
            String key = isNonBlank(row.getJobKey())
                    ? compositeKey(safeNormalizePlatform(row.getPlatform()), row.getJobKey())
                    : ("anon:" + (row.getId() != null ? row.getId() : ("idx-" + fallbackIdx++)));
            latestByJob.putIfAbsent(key, row);
        }
        return new ArrayList<>(latestByJob.values());
    }

    private static JobTextSample toJobTextSample(CanonicalJob job) {
        List<String> labels = PreScreenScoringService.parseStringList(job.getJobLabels());
        String haystack = PreScreenScoringService.buildExcludeHaystack(
                job.getCompanyName(), job.getJobName(), job.getJobDescription(), job.getIndustry(), labels);
        return new JobTextSample(job, labels, haystack);
    }

    private static boolean belongsToTrack(CanonicalJob job, Long trackId, boolean multiTrackWorkspace) {
        if (trackId == null || trackId <= 0) return true;
        List<Long> ids = JobTrackService.parseTrackIds(job.getTrackIdsJson());
        if (ids.isEmpty()) {
            return !multiTrackWorkspace;
        }
        return ids.contains(trackId);
    }

    private static boolean hasExplicitOtherTrack(CanonicalJob job, Long trackId) {
        if (trackId == null || trackId <= 0) return false;
        List<Long> ids = JobTrackService.parseTrackIds(job.getTrackIdsJson());
        return !ids.isEmpty() && !ids.contains(trackId);
    }

    private static boolean isDeliveredJob(CanonicalJob job) {
        String status = job.getDeliveryStatus();
        if (!isNonBlank(status)) return false;
        String trimmed = status.trim();
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if ("未投递".equals(trimmed) || "NOT_DELIVERED".equals(upper) || "NONE".equals(upper)
                || "FAILED".equals(upper) || trimmed.contains("失败")) {
            return false;
        }
        return trimmed.contains("已投") || trimmed.contains("已打招呼") || trimmed.contains("已沟通")
                || trimmed.contains("成功") || "DELIVERED".equals(upper) || "SENT".equals(upper);
    }

    private static boolean isStillIgnoredOrClosed(CanonicalJob job) {
        if (job == null) return false;
        BossJobDataEntity view = job.toScoringView();
        if (BossService.isUserIgnored(view) || BossService.isPlatformClosed(view) || job.getClosedAt() != null) {
            return true;
        }
        String obs = job.getObservationStatus() != null ? job.getObservationStatus().trim().toUpperCase(Locale.ROOT) : "";
        if (BossService.OBS_IGNORED.equals(obs)
                || BossService.OBS_CLOSED_CONFIRMED.equals(obs)
                || BossService.OBS_STALE_ARCHIVED.equals(obs)
                || "CLOSED".equals(obs)
                || "ARCHIVED".equals(obs)) {
            return true;
        }
        // 当测试或历史数据未显式写 userIgnored 字段（为 null 且无 ACTIVE 状态）时默认视为仍有效；
        // 一旦明确恢复为 userIgnored = 0 且状态为 ACTIVE，则不再计为有效负样本。
        if (Integer.valueOf(0).equals(job.getUserIgnored()) && (obs.isEmpty() || BossService.OBS_ACTIVE.equals(obs))) {
            return false;
        }
        return job.getUserIgnored() == null;
    }

    /**
     * 复用现有岗位生命周期规则判断在招背景样本，统一排除 CLOSED_CONFIRMED、STALE_ARCHIVED、
     * UNSEEN_RECENTLY、IGNORED 与 user_archived=1/2（手动停招归档及久未见软收起）。
     */
    private static boolean isActiveBackgroundJob(
            CanonicalJob job,
            LocalDateTime since,
            LocalDateTime now,
            PreferenceProfileDto profile
    ) {
        if (job == null) return false;
        if (job.getClosedAt() != null) return false;
        String obs = job.getObservationStatus() != null ? job.getObservationStatus().trim().toUpperCase(Locale.ROOT) : "";
        if (BossService.OBS_IGNORED.equals(obs)
                || BossService.OBS_CLOSED_CONFIRMED.equals(obs)
                || BossService.OBS_STALE_ARCHIVED.equals(obs)
                || BossService.OBS_UNSEEN_RECENTLY.equals(obs)
                || "CLOSED".equals(obs)
                || "ARCHIVED".equals(obs)) {
            return false;
        }
        BossJobDataEntity view = job.toScoringView();
        if (BossService.isManuallyArchived(view) || BossService.isUserIgnored(view) || BossService.isObjectivePlatformClosed(view)) {
            return false;
        }
        int unseenWarnDays = (profile != null && profile.getUnseenWarnDays() != null && profile.getUnseenWarnDays() > 0)
                ? profile.getUnseenWarnDays()
                : 7;
        String effectiveStatus = BossService.resolveEffectiveObservationStatus(view, unseenWarnDays, now);
        if (!BossService.OBS_ACTIVE.equals(effectiveStatus)) {
            return false;
        }
        LocalDateTime latest = CanonicalJob.latestObservation(job.getLastSeenAt(), job.getFirstSeenAt(), job.getCreatedAt());
        return latest == null || !latest.isBefore(since);
    }

    private BossService.BlacklistSnapshot loadGlobalBlacklistForSuggestions() {
        if (bossService == null) return BossService.BlacklistSnapshot.EMPTY;
        try {
            BossService.BlacklistSnapshot snap = BossService.fetchLiveBlacklistSnapshot(bossService);
            return snap != null ? snap : BossService.BlacklistSnapshot.EMPTY;
        } catch (Exception e) {
            log.warn("读取全局黑名单用于过滤调优建议失败（降级仅参考方向排雷词）: {}", e.getMessage());
            return BossService.BlacklistSnapshot.EMPTY;
        }
    }

    private static List<String> buildActiveExcludeRules(
            PreferenceProfileDto profile,
            BossService.BlacklistSnapshot globalBlacklist
    ) {
        Map<String, String> dedup = new LinkedHashMap<>();
        if (profile != null && profile.getExcludeKeywords() != null) {
            for (String kw : PreferenceProfileService.splitAndCleanTagList(profile.getExcludeKeywords())) {
                dedup.putIfAbsent(kw.toLowerCase(Locale.ROOT), kw);
            }
        }
        if (globalBlacklist != null) {
            for (String raw : globalBlacklist.jobs()) {
                for (String part : BossService.splitBlacklistInput("job", raw)) {
                    dedup.putIfAbsent(part.toLowerCase(Locale.ROOT), part);
                }
            }
            for (String raw : globalBlacklist.jobContents()) {
                for (String part : BossService.splitBlacklistInput("job_content", raw)) {
                    dedup.putIfAbsent(part.toLowerCase(Locale.ROOT), part);
                }
            }
        }
        return new ArrayList<>(dedup.values());
    }

    private static Set<String> buildUserProtectedTermsLower(
            PreferenceProfileDto profile,
            Set<String> observedIndustries,
            BossService.BlacklistSnapshot globalBlacklist
    ) {
        Set<String> protectedLower = new HashSet<>();
        if (observedIndustries != null) {
            for (String ind : observedIndustries) {
                if (isNonBlank(ind)) protectedLower.add(ind.trim().toLowerCase(Locale.ROOT));
            }
        }
        if (globalBlacklist != null) {
            for (String raw : globalBlacklist.jobs()) {
                addAllLower(protectedLower, BossService.splitBlacklistInput("job", raw));
            }
            for (String raw : globalBlacklist.jobContents()) {
                addAllLower(protectedLower, BossService.splitBlacklistInput("job_content", raw));
            }
        }
        if (profile == null) return protectedLower;

        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getTargetRoles()));
        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getCoreSkills()));
        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getBonusSkills()));
        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getExcludeKeywords()));
        addAllLower(protectedLower, profile.getPreferredIndustries());
        addAllLower(protectedLower, PreferenceProfileService.splitAndCleanTagList(profile.getPreferredDistricts()));
        if (isNonBlank(profile.getHomeCity())) {
            protectedLower.add(profile.getHomeCity().trim().toLowerCase(Locale.ROOT));
        }

        // 将用户核心/加分技能在词库中的同义别名一并加入保护白名单
        Map<String, List<String>> aliasMap = CrossIndustrySkillCatalog.currentSnapshot().aliasesByCanonicalLower();
        for (String skill : PreferenceProfileService.splitAndCleanTagList(profile.getCoreSkills())) {
            addAllLower(protectedLower, aliasMap.get(skill.toLowerCase(Locale.ROOT)));
        }
        for (String skill : PreferenceProfileService.splitAndCleanTagList(profile.getBonusSkills())) {
            addAllLower(protectedLower, aliasMap.get(skill.toLowerCase(Locale.ROOT)));
        }
        return protectedLower;
    }

    private static List<String> buildUserRoleAndSkillLowerList(PreferenceProfileDto profile) {
        if (profile == null) return Collections.emptyList();
        List<String> terms = new ArrayList<>();
        for (String r : PreferenceProfileService.splitAndCleanTagList(profile.getTargetRoles())) {
            terms.add(r.toLowerCase(Locale.ROOT));
        }
        for (String s : PreferenceProfileService.splitAndCleanTagList(profile.getCoreSkills())) {
            terms.add(s.toLowerCase(Locale.ROOT));
        }
        return terms;
    }

    private static void addAllLower(Set<String> target, Collection<String> items) {
        if (items == null) return;
        for (String item : items) {
            if (isNonBlank(item)) {
                target.add(item.trim().toLowerCase(Locale.ROOT));
            }
        }
    }

    private static String cleanCandidateTerm(String raw) {
        if (!isNonBlank(raw)) return null;
        String t = raw.trim();
        if (t.length() < 2 || t.length() > 14) return null;
        if (LABEL_STOP_WORDS.contains(t)) return null;
        if (t.matches("^[0-9.\\-+~至kK万千元月薪年人以上下]+$")) return null;
        if (t.contains("人以上") || t.contains("轮") || t.endsWith("年经验")) return null;
        return t;
    }

    private static boolean isBlockedCandidate(
            String term,
            Set<String> whitelistLower,
            List<String> userCoreAndRoleLower,
            List<String> activeExcludeRules
    ) {
        String lower = term.trim().toLowerCase(Locale.ROOT);
        if (lower.length() < 2) return true;
        if (LABEL_STOP_WORDS.contains(term.trim())) return true;
        if (whitelistLower.contains(lower)) return true;
        // 若候选词本身已被全局黑名单（岗位标题/正文）或当前方向排雷词按同一匹配器覆盖（如已有 DPU 时不再推荐 DPU硬盘），跳过重复建议。
        if (activeExcludeRules != null) {
            for (String existingRule : activeExcludeRules) {
                if (PreScreenScoringService.matchesExcludeKeyword(lower, existingRule)) {
                    return true;
                }
            }
        }
        // 若候选词本身就是用户目标岗位名或核心技能的一部分（如「运维」之于「运维工程师」），严禁推荐排雷。
        for (String userTerm : userCoreAndRoleLower) {
            if (userTerm.contains(lower)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isTopTwoReason(List<ReasonStatDto> reasonStats, String reasonCode) {
        if (reasonStats == null || reasonStats.isEmpty()) return false;
        int limit = Math.min(2, reasonStats.size());
        for (int i = 0; i < limit; i++) {
            if (reasonCode.equals(reasonStats.get(i).getCode())) {
                return true;
            }
        }
        return false;
    }

    private static String compositeKey(String platform, String jobKey) {
        return platform + "|" + jobKey.trim();
    }

    private record ProfileLoadResult(PreferenceProfileDto profile, boolean failed) {}

    private ProfileLoadResult loadProfileWithStatus(Long trackId) {
        try {
            if (trackId != null && trackId > 0 && jobTrackService != null) {
                PreferenceProfileDto profile = jobTrackService.getProfileForTrack(trackId);
                return new ProfileLoadResult(profile, profile == null);
            }
            if (preferenceProfileService != null) {
                PreferenceProfileDto profile = preferenceProfileService.getOrCreateActiveProfile();
                return new ProfileLoadResult(profile, profile == null);
            }
            return new ProfileLoadResult(null, false);
        } catch (Exception e) {
            log.warn("读取求职偏好档案失败，为避免漏掉用户正向白名单保护已暂停排雷词建议: {}", e.getMessage());
            return new ProfileLoadResult(null, true);
        }
    }

    private CanonicalJob resolveCanonicalJob(String platform, Long jobId, String jobKey) {
        if (adapterRegistry == null) return null;
        PlatformJobAdapter adapter = adapterRegistry.find(platform).orElse(null);
        if (adapter == null) return null;
        try {
            if (jobId != null && jobId > 0) {
                CanonicalJob byId = adapter.getJobById(jobId);
                if (byId != null) return byId;
            }
            if (isNonBlank(jobKey)) {
                return adapter.getJobByKey(jobKey.trim());
            }
        } catch (Exception ignored) {}
        return null;
    }

    private static Double resolveSalaryMedianK(String salaryText) {
        if (!isNonBlank(salaryText)) return null;
        BossService.MonthlySalaryRange range = BossService.parseMonthlySalaryRange(salaryText);
        if (range == null) return null;
        double mid = (range.minK() + range.maxK()) / 2.0;
        return mid > 0 ? Math.round(mid * 10.0) / 10.0 : null;
    }

    private static List<NameCountDto> topN(Map<String, Integer> map, int limit) {
        return map.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(limit)
                .map(e -> new NameCountDto(e.getKey(), e.getValue()))
                .toList();
    }

    private static FeedbackInsightsDto emptyInsights(int days, Long trackId) {
        return FeedbackInsightsDto.builder()
                .days(days)
                .trackId(trackId)
                .totalCount(0)
                .ignoreCount(0)
                .blacklistCount(0)
                .reasonDistribution(List.of())
                .topIndustries(List.of())
                .topScales(List.of())
                .salaryBands(List.of())
                .suggestions(List.of())
                .build();
    }

    private static String safeNormalizePlatform(String raw) {
        if (raw == null || raw.isBlank()) return ScoringModels.PLATFORM_BOSS;
        try {
            return ScoringModels.normalizePlatform(raw);
        } catch (Exception e) {
            return ScoringModels.PLATFORM_BOSS;
        }
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String clampNullable(String s, int maxLen) {
        if (s == null) return null;
        String t = s.trim();
        if (t.isEmpty()) return null;
        return t.length() <= maxLen ? t : t.substring(0, maxLen);
    }
}
