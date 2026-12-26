package com.zeqi.application.scoring.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.zeqi.application.scoring.dto.Phase3Models.ApplicationTrackerDto;
import com.zeqi.application.scoring.dto.Phase3Models.MarketSalaryBenchmarkDto;
import com.zeqi.application.scoring.dto.Phase3Models.RedFlagDto;
import com.zeqi.application.scoring.dto.ScoringModels.DimensionScore;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.*;

/**
 * M3：动态一手情报回填重评（T-10）与谈薪议价 / 多 Offer 决策台（T-11）统一 DTO 模型。
 */
public final class M3DecisionModels {

    private M3DecisionModels() {}

    // ========== 情报来源类型 ==========
    public static final String SOURCE_HR_CHAT = "HR_CHAT";
    public static final String SOURCE_INTERVIEW_ROUND_1 = "INTERVIEW_ROUND_1";
    public static final String SOURCE_INTERVIEW_ROUND_2 = "INTERVIEW_ROUND_2";
    public static final String SOURCE_INTERVIEW_HR = "INTERVIEW_HR";
    public static final String SOURCE_OFFER_TERMS = "OFFER_TERMS";
    public static final String SOURCE_USER_INVESTIGATION = "USER_INVESTIGATION";

    public static final List<String> VALID_SOURCE_TYPES = List.of(
            SOURCE_HR_CHAT,
            SOURCE_INTERVIEW_ROUND_1,
            SOURCE_INTERVIEW_ROUND_2,
            SOURCE_INTERVIEW_HR,
            SOURCE_OFFER_TERMS,
            SOURCE_USER_INVESTIGATION
    );

    // ========== 作息档位 ==========
    public static final String SCHEDULE_965 = "965";
    public static final String SCHEDULE_FLEXIBLE = "FLEXIBLE";
    public static final String SCHEDULE_995 = "995";
    public static final String SCHEDULE_BIG_SMALL = "BIG_SMALL";
    public static final String SCHEDULE_996 = "996";
    public static final String SCHEDULE_OTHER = "OTHER";

    // ========== 决策偏好模式 ==========
    public static final String FOCUS_BALANCED = "BALANCED";
    public static final String FOCUS_CASH_WLB = "CASH_WLB";
    public static final String FOCUS_GROWTH_PLATFORM = "GROWTH_PLATFORM";

    public static String normalizeSourceType(String raw) {
        if (raw == null || raw.isBlank()) return SOURCE_HR_CHAT;
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return VALID_SOURCE_TYPES.contains(up) ? up : SOURCE_USER_INVESTIGATION;
    }

    public static String sourceTypeLabel(String type) {
        return switch (normalizeSourceType(type)) {
            case SOURCE_HR_CHAT -> "HR 沟通";
            case SOURCE_INTERVIEW_ROUND_1 -> "一面反馈";
            case SOURCE_INTERVIEW_ROUND_2 -> "二面 / 总监面";
            case SOURCE_INTERVIEW_HR -> "HR 终面";
            case SOURCE_OFFER_TERMS -> "Offer 条款";
            default -> "一手核实";
        };
    }

    public static String normalizeWorkSchedule(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case "965", "双休", "965双休" -> SCHEDULE_965;
            case "FLEXIBLE", "弹性", "弹性双休" -> SCHEDULE_FLEXIBLE;
            case "995", "双休加班" -> SCHEDULE_995;
            case "BIG_SMALL", "大小周" -> SCHEDULE_BIG_SMALL;
            case "996", "单休" -> SCHEDULE_996;
            default -> SCHEDULE_OTHER;
        };
    }

    public static String workScheduleLabel(String schedule) {
        return workScheduleLabel(schedule, null);
    }

    public static String workScheduleLabel(String schedule, Double weeklyHours) {
        String normalized = normalizeWorkSchedule(schedule);
        if (normalized == null && weeklyHours == null) return "默认按双休 965 估算";
        return switch (normalized != null ? normalized : SCHEDULE_OTHER) {
            case SCHEDULE_965 -> "双休 965" + hoursLabel(weeklyHours, "40");
            case SCHEDULE_FLEXIBLE -> "弹性双休" + hoursLabel(weeklyHours, "42");
            case SCHEDULE_995 -> "双休加班 995" + hoursLabel(weeklyHours, "52.5");
            case SCHEDULE_BIG_SMALL -> "大小周" + hoursLabel(weeklyHours, "52");
            case SCHEDULE_996 -> "单休 / 996" + hoursLabel(weeklyHours, "63");
            default -> "自定义工时" + hoursLabel(weeklyHours, null);
        };
    }

    private static String hoursLabel(Double actual, String estimate) {
        if (actual != null) return "（" + formatWeeklyHours(actual) + "h/周）";
        return estimate == null ? "" : "（约 " + estimate + "h/周）";
    }

    private static String formatWeeklyHours(double hours) {
        double rounded = Math.round(hours * 10.0) / 10.0;
        if (Math.abs(rounded - Math.rint(rounded)) < 1e-9) {
            return String.valueOf((long) Math.rint(rounded));
        }
        return String.format(Locale.ROOT, "%.1f", rounded);
    }

    public static String normalizeFocusMode(String raw) {
        if (raw == null || raw.isBlank()) return FOCUS_BALANCED;
        String up = raw.trim().toUpperCase(Locale.ROOT);
        return switch (up) {
            case FOCUS_CASH_WLB, FOCUS_GROWTH_PLATFORM -> up;
            default -> FOCUS_BALANCED;
        };
    }

    // ==================== T-10：一手情报与增量重评 ====================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class IntelQaAnswerDto {
        private String category;
        private String question;
        private String purpose;
        private String answer;
        private boolean resolved;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class StructuredIntelFactsDto {
        /** 实聊税前月薪（单位 K，如 24.5） */
        private Double monthlySalaryK;
        /** 年度发放月数（如 12 / 14 / 15） */
        private Double salaryMonths;
        /** 额外年终奖/签字费/现金补贴（单位 K） */
        private Double annualBonusK;
        /** 试用期薪资比例（如 100 表示不打折，80 表示打八折） */
        private Integer probationDiscountPct;
        /** 试用期月数（如 3 / 6） */
        private Integer probationMonths;
        /** 965 | FLEXIBLE | 995 | BIG_SMALL | 996 | OTHER */
        private String workSchedule;
        /** 自定义周工时（小时，优先于 schedule 默认估算） */
        private Double weeklyWorkHours;
        /** 单程通勤时间（分钟） */
        private Integer commuteMinutesOneWay;
        /** 团队规模 / 汇报层级 */
        private String teamSize;
        private String reportTo;
        /** 校招/实习转正率或试用期通过口碑 */
        private String conversionRate;
        /** 五险一金基数/比例及福利补充 */
        private String benefitsSummary;
        /** Offer 截止回复时间 */
        private String offerDeadline;
        /** 其他关键条款 */
        private String otherTerms;

        public boolean isEmpty() {
            return monthlySalaryK == null
                    && salaryMonths == null
                    && annualBonusK == null
                    && probationDiscountPct == null
                    && probationMonths == null
                    && (workSchedule == null || workSchedule.isBlank())
                    && weeklyWorkHours == null
                    && commuteMinutesOneWay == null
                    && (teamSize == null || teamSize.isBlank())
                    && (reportTo == null || reportTo.isBlank())
                    && (conversionRate == null || conversionRate.isBlank())
                    && (benefitsSummary == null || benefitsSummary.isBlank())
                    && (offerDeadline == null || offerDeadline.isBlank())
                    && (otherTerms == null || otherTerms.isBlank());
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class IntelImageDto {
        private String fileName;
        private String originalName;
        private String mimeType;
        private long sizeBytes;
        private String url;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class JobIntelLogDto {
        private Long id;
        private String platform;
        private String jobKey;
        private Long sourceRowId;
        private String sourceType;
        private String sourceTypeLabel;
        private String title;
        private String content;
        @Builder.Default
        private List<IntelQaAnswerDto> qaAnswers = new ArrayList<>();
        private StructuredIntelFactsDto structuredFacts;
        @Builder.Default
        private List<IntelImageDto> images = new ArrayList<>();
        private String createdAt;
        private String updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class IntelUpsertRequest {
        private String sourceType;
        private String title;
        private String content;
        private List<IntelQaAnswerDto> qaAnswers;
        private StructuredIntelFactsDto structuredFacts;
        private List<IntelImageDto> images;
        /** 可选：保存后是否立即入队触发 AI 增量重评 */
        private Boolean triggerReeval;
        private Long trackId;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class GuidedQuestionDto {
        private String category;
        private String question;
        private String purpose;
        private boolean fromAi;
        private boolean answered;
        private String latestAnswer;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class DimensionDeltaDto {
        private String key;
        private String label;
        private String previousStatus;
        private String currentStatus;
        private Double previousScore;
        private Double currentScore;
        private Double delta;
        private boolean newlyIlluminated;
        private String currentReason;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ScoreDiffDto {
        private Integer previousRevision;
        private Integer currentRevision;
        private Double previousScore;
        private Double currentScore;
        private Double scoreDelta;
        private String previousGrade;
        private String currentGrade;
        private Double previousCoverageRatio;
        private Double currentCoverageRatio;
        private Double coverageDelta;
        private int newlyIlluminatedCount;
        @Builder.Default
        private List<DimensionDeltaDto> dimensionDeltas = new ArrayList<>();
        @Builder.Default
        private List<String> newRedFlagTitles = new ArrayList<>();
        private int resolvedQuestionCount;
        private String summary;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EvaluationHistoryDto {
        private Long id;
        private Integer revisionNo;
        private String triggerReason;
        private Integer intelCount;
        private Double totalScore;
        private String grade;
        private Double coverageRatio;
        private String modelUsed;
        private String analyzedAt;
        private ScoreDiffDto deltaSummary;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class JobIntelBundleDto {
        private String platform;
        private Long jobId;
        private String jobKey;
        private String companyName;
        private String jobName;
        private Long trackId;
        @Builder.Default
        private List<JobIntelLogDto> logs = new ArrayList<>();
        private StructuredIntelFactsDto mergedFacts;
        @Builder.Default
        private List<GuidedQuestionDto> guidedQuestions = new ArrayList<>();
        @Builder.Default
        private List<EvaluationHistoryDto> history = new ArrayList<>();
        private ScoreDiffDto latestDiff;
        private boolean hasUnappliedIntel;
        private String lastIntelAt;
        private String lastAnalyzedAt;
        private boolean aiConfigured;
    }

    // ==================== T-11：谈薪参考卡 & 多 Offer 决策台 ====================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AiNegotiationAdviceDto {
        private String suggestedQuoteRange;
        private String bottomLine;
        @Builder.Default
        private List<String> alternativeTerms = new ArrayList<>();
        @Builder.Default
        private List<String> riskChecklist = new ArrayList<>();
        private String scriptSummary;
        private String generatedAt;
        private String modelUsed;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NegotiationCardDto {
        private String platform;
        private Long jobId;
        private String jobKey;
        private String companyName;
        private String jobName;
        private String listedSalary;
        /** FIRST_HAND（一手月薪）| LISTED_ESTIMATE（挂牌薪资估算），作息单独取值。 */
        private String compensationSource;
        private StructuredIntelFactsDto confirmedFacts;
        private MarketSalaryBenchmarkDto marketBenchmark;
        private String marketPositionLabel;

        private Double monthlySalaryK;
        private Double salaryMonths;
        private Double annualBonusK;
        private Integer probationDiscountPct;
        private Integer probationMonths;

        /** 首年保守现金总包（万元） */
        private Double annualCashLowWan;
        /** 预期现金年包（万元） */
        private Double annualCashMidWan;
        /** 含高档年终预期现金年包（万元） */
        private Double annualCashHighWan;

        private String workSchedule;
        private String workScheduleLabel;
        private Double weeklyWorkHours;
        private Integer commuteMinutesOneWay;
        /** 周均有效投入耗时（工作 + 往返通勤，小时） */
        private Double effectiveWeeklyHours;
        /** 折算真实有效时薪（含通勤，元/小时） */
        private Double effectiveHourlyWageYuan;
        /** 纯在岗时薪（不含通勤，元/小时） */
        private Double workOnlyHourlyWageYuan;

        @Builder.Default
        private List<String> negotiationTips = new ArrayList<>();
        private String aiNegotiationAnchor;
        private AiNegotiationAdviceDto aiAdvice;
        private boolean aiConfigured;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OfferWorkspaceItemDto {
        private String platform;
        private String platformLabel;
        private Long jobId;
        private String jobKey;
        private Long trackId;
        private String companyName;
        private String jobName;
        private String location;
        private String listedSalary;
        private String stage;
        private String stageLabel;
        private String resumeSentStatus;
        private String resumeSentLabel;
        private String interviewRound;
        private String nextActionAt;
        private String salaryNotes;
        private String userNotes;
        private boolean tracked;

        private Double totalScore;
        private String grade;
        private String evalStage;
        private Double coverageRatio;
        private int intelCount;
        private boolean hasUnappliedIntel;
        private int redFlagCount;
        private ScoreDiffDto latestDiff;

        private Double annualCashMidWan;
        private Double effectiveHourlyWageYuan;
        private String compensationSource;
        private String workScheduleLabel;
        private String updatedAt;
        private String externalUrl;
        private Phase3Models.RejectionReviewDto rejectionReview;
        private ApplicationTrackerDto tracker;
        private PlatformCommSnapshotDto latestComm;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RejectionQuestionDigestDto {
        private String platform;
        private Long jobId;
        private String jobKey;
        private String companyName;
        private String jobName;
        private String stoppedRoundLabel;
        private String questions;
        private String reflection;
        private String updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RejectionReviewSummaryDto {
        private int totalRejected;
        private int reviewedCount;
        @Builder.Default
        private Map<String, Integer> stoppedRoundCounts = new LinkedHashMap<>();
        @Builder.Default
        private Map<String, Integer> reasonTagCounts = new LinkedHashMap<>();
        @Builder.Default
        private List<RejectionQuestionDigestDto> recentDigests = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AiRejectionInsightDto {
        private int sampleCount;
        private String executiveSummary;
        @Builder.Default
        private List<String> commonPatterns = new ArrayList<>();
        @Builder.Default
        private List<String> priorityActions = new ArrayList<>();
        @Builder.Default
        private List<String> questionDrills = new ArrayList<>();
        private String modelUsed;
        private String generatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OfferWorkspaceResponse {
        private int totalCount;
        private int interviewingCount;
        private int offerCount;
        private int repliedCount;
        private int rejectedCount;
        private int intelEnrichedCount;
        private RejectionReviewSummaryDto rejectionSummary;
        @Builder.Default
        private Map<String, Integer> stageCounts = new LinkedHashMap<>();
        @Builder.Default
        private List<OfferWorkspaceItemDto> items = new ArrayList<>();
        private boolean aiConfigured;
        private int totalUnreadCommCount;
        @Builder.Default
        private List<PlatformCommSyncStateDto> commSyncStates = new ArrayList<>();
        @Builder.Default
        private List<PlatformCommSnapshotDto> pendingCommItems = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PlatformCommSnapshotDto {
        private Long id;
        private String platform;
        private String platformLabel;
        private String externalThreadKey;
        private String externalJobKey;
        private String matchedJobKey;
        private Long matchedSourceRowId;
        private boolean matchedLocalJob;
        /** 已关联本地岗位且本地确实存有非空 JD 正文（与 matchedLocalJob 区分） */
        private boolean hasLocalJd;
        /** 原岗在招态：ACTIVE / CLOSED_CONFIRMED / MANUAL_CLOSED / LINK_INVALID / UNKNOWN（绝不把久未见暂收起误标为停招） */
        private String jobAvailabilityStatus;
        private String jobAvailabilityLabel;
        private String jobAvailabilityNote;
        /** externalUrl 是否为可直接访问的单岗详情链接（false 表示仅回退到平台进展/聊天列表页） */
        private boolean hasDirectDetailUrl;
        private String companyName;
        private String jobName;
        private String salaryText;
        private String hrName;
        private String hrTitle;
        private String commStatus;
        private String commStatusLabel;
        private int unreadCount;
        private String lastMessagePreview;
        private boolean lastMessageFromHr;
        private String lastActivityAt;
        private String lastActivityLabel;
        private String externalUrl;
        /** 原平台聊天/沟通入口链接（用于人工一键跳转复制发送，绝不代发） */
        private String chatUrl;
        private String claimStatus;
        private String rawSource;
        /** M4：列表级只读卡片类型（EXCHANGE_CONTACT / RESUME_REQUEST / INTERVIEW_CARD / NONE） */
        private String cardType;
        private String cardTypeLabel;
        /** M4：跟进状态（AWAITING_YOU / AWAITING_HR / FOLLOWUP_DUE / NEEDS_HUMAN / DONE / NONE） */
        private String followupState;
        private String followupStateLabel;
        private boolean manualFollowupLocked;
        private String lastSyncedAt;
        /** 0-Key 轻度降噪：是否命中疑似群发/久远模板问候/用户排除词 */
        private boolean suspectedNoise;
        /** 疑似群发原因（如「疑似群发推广」「超 14 天模板问候」「命中排除词：保险」） */
        private String noiseReason;
        /** 是否命中用户任一活跃求职方向关键词 */
        private boolean matchesTrackKeyword;
        /** 命中的求职方向名（便于高亮置顶） */
        private String matchedTrackName;
        /** 命中的求职方向颜色标识（与总览方向胶囊保持一致） */
        private String matchedTrackColor;
    }

    /**
     * 侧边栏「面试与 Offer」双色分级气泡汇总（纯本地 SQLite 毫秒级聚合，0 浏览器开销）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OffersBadgeSummaryDto {
        /** 未忽略动态中存在未读消息的会话数 */
        private int unreadThreadCount;
        /** 未忽略动态的未读消息总数 */
        private int unreadMessageCount;
        /** 未忽略动态中的面试邀请数 */
        private int interviewInviteCount;
        /** 未来 72 小时内的已排期面试数 */
        private int upcomingInterviewCount;
        /** 高优待处理总数（红气泡口径：未读/邀面试会话 + 近期面试） */
        private int highPriorityCount;
        /** 待认领动态总数 */
        private int pendingCount;
        /** 去除疑似群发后的有效待认领数 */
        private int actionablePendingCount;
        /** 待认领中的疑似群发数 */
        private int suspectedNoiseCount;
        /** M4：待我回复 / 需本人处理的会话数（不依赖平台未读数） */
        private int awaitingReplyCount;
        /** urgent | normal | none */
        private String badgeTone;
        /** 气泡显示数字（urgent 时显示 highPriorityCount，normal 时显示 pendingCount） */
        private int badgeNumber;
        /** 悬停提示明细 */
        private String tooltipSummary;
        private boolean syncRunning;
        private String lastAutoSyncAt;
    }

    /**
     * 平台动态自动只读拉取策略配置（防风控克制模式：默认仅顺风车 + 进页补拉，绝不唤醒休眠平台）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CommAutoSyncConfigDto {
        /** 扫岗完成后热态顺手拉取一次（默认开启） */
        @Builder.Default
        private boolean syncAfterScan = true;
        /** 打开「面试与 Offer」页时对已在线平台静默补拉（默认开启） */
        @Builder.Default
        private boolean syncOnPageOpen = true;
        /** 后台低频定时静默拉取（默认开启；仅检查已在线平台，不唤醒待命平台） */
        @Builder.Default
        private boolean periodicEnabled = true;
        /** 自动拉取最小间隔（分钟，15~240，默认 60） */
        @Builder.Default
        private int intervalMinutes = 60;
        /** 自动定时拉取活跃时段（默认 08:00-23:00，避开深夜） */
        @Builder.Default
        private String activeHours = "08:00-23:00";
        /** 不打扰模式：检测到用户正在操作受控招聘浏览器时自动顺延，空闲后静默后台拉取（默认开启） */
        @Builder.Default
        private boolean avoidInterruptingUser = true;
        private String lastAutoSyncAt;
        private String lastAutoSyncMessage;
    }

    @JsonIgnoreProperties(ignoreUnknown = true)
    public record CommAutoSyncConfigPatch(Boolean syncAfterScan, Boolean syncOnPageOpen, Boolean periodicEnabled,
                                          Integer intervalMinutes, String activeHours, Boolean avoidInterruptingUser) {
        public CommAutoSyncConfigPatch(Boolean syncAfterScan, Boolean syncOnPageOpen, Boolean periodicEnabled,
                                       Integer intervalMinutes, String activeHours) {
            this(syncAfterScan, syncOnPageOpen, periodicEnabled, intervalMinutes, activeHours, null);
        }
    }

    /**
     * 待认领动态批量忽略请求。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BatchDismissCommRequest {
        /** IDS | SUSPECTED_NOISE | STALE_PENDING | ALL_PENDING */
        private String mode;
        private List<Long> ids;
        /** 可选平台过滤（ALL / boss / zhilian / liepin / job51） */
        private String platform;
        /** STALE_PENDING 模式的天数阈值（默认 14 天） */
        private Integer olderThanDays;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PlatformCommSyncStateDto {
        private String platform;
        private String platformLabel;
        private boolean loggedIn;
        private boolean savedSession;
        private String lastSyncedAt;
        private String lastStatus;
        private String lastMessage;
        private int fetchedCount;
        private int unreadTotal;
        /** 实时活跃未读会话数（按当前有效快照统计，与侧栏及 Tab 徽标口径一致） */
        private int unreadThreadCount;
        private int autoAdvancedCount;
        private int pendingInboxCount;
        private long cooldownRemainingSeconds;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PlatformCommSyncResultDto {
        private int syncedPlatformsCount;
        private int totalFetchedCount;
        private int totalAutoAdvancedCount;
        private int totalNewPendingCount;
        private int totalUnreadCount;
        private String summaryMessage;
        @Builder.Default
        private List<PlatformCommSyncStateDto> platformStates = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OfferJobRef {
        private String platform;
        private Long jobId;
        private Long trackId;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OfferCompareItemDto {
        private String compositeId;
        private String platform;
        private String platformLabel;
        private Long jobId;
        private String jobKey;
        private Long trackId;
        private String companyName;
        private String jobName;
        private String location;
        private String stage;
        private String stageLabel;
        private String listedSalary;

        private Double totalScore;
        private String grade;
        private String evalStage;
        private Double coverageRatio;
        private int scoredCount;
        private int totalDimensionCount;
        private Double riskPenalty;
        @Builder.Default
        private Map<String, DimensionScore> dimensions = new LinkedHashMap<>();

        private Double annualCashLowWan;
        private Double annualCashMidWan;
        private Double effectiveHourlyWageYuan;
        private Double workOnlyHourlyWageYuan;
        private String compensationSource;
        private String marketPositionLabel;
        private String workScheduleLabel;
        private Integer commuteMinutesOneWay;
        private String probationSummary;
        private String offerDeadline;

        private int intelCount;
        @Builder.Default
        private List<String> verifiedIntelHighlights = new ArrayList<>();
        @Builder.Default
        private List<String> pros = new ArrayList<>();
        @Builder.Default
        private List<String> cons = new ArrayList<>();
        @Builder.Default
        private List<RedFlagDto> redFlags = new ArrayList<>();
        private ScoreDiffDto latestDiff;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OfferCompareRequest {
        @Builder.Default
        private List<OfferJobRef> items = new ArrayList<>();
        private String focusMode;
        private Boolean useAi;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OfferCompareResponse {
        @Builder.Default
        private List<OfferCompareItemDto> items = new ArrayList<>();
        private OfferDecisionSummaryDto decisionSummary;
        private boolean aiConfigured;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OfferDecisionSummaryDto {
        private String focusMode;
        private String focusModeLabel;
        private String recommendedCompositeId;
        private String recommendedLabel;
        private String cashWinnerLabel;
        private String hourlyWinnerLabel;
        private String scoreWinnerLabel;
        private String lowRiskWinnerLabel;
        @Builder.Default
        private List<String> tradeOffBullets = new ArrayList<>();
        @Builder.Default
        private List<String> blindSpotWarnings = new ArrayList<>();
        private String aiExecutiveReport;
        private String modelUsed;
        private String generatedAt;
    }

    // ==================== M4（Issue #2A + #4 轻版）：沟通跟进参谋 ====================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CommReplyRiskItemDto {
        private String code;
        private String label;
        private String advice;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CommReplyTemplateDto {
        private String code;
        private String title;
        private String description;
        private String draftText;
        private String strategyNotes;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CommReplyDraftDto {
        private Long id;
        private Long snapshotId;
        private String platform;
        private String externalThreadKey;
        private String contextPaste;
        private String draftText;
        private String strategyNotes;
        @Builder.Default
        private List<String> riskTags = new ArrayList<>();
        @Builder.Default
        private List<CommReplyRiskItemDto> riskItems = new ArrayList<>();
        private boolean risky;
        private String modelUsed;
        private String updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CommReplyGenerateRequest {
        private String contextPaste;
        /** 可选用户意图补充（如「想先约下周二下午面试」或「委婉探问薪资带宽」） */
        private String userGoal;
        /** 是否尝试调用大模型（false 或未配 Key 时走 0-Key 内置模板） */
        private Boolean useAi;
        /** 0-Key 模板编码：FOLLOWUP_PROGRESS / CONFIRM_INTERVIEW / DEFER_SALARY */
        private String templateCode;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CommReplySaveRequest {
        private String contextPaste;
        private String draftText;
        private String strategyNotes;
    }
}
