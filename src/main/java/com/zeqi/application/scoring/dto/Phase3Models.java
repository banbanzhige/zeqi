package com.zeqi.application.scoring.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Phase 3：AI 参谋两段式深度研判、联网公司背调缓存、按需面试腹稿与异步队列 DTO 模型定义
 */
public final class Phase3Models {

    private Phase3Models() {}

    public static final String VERDICT_GO = "GO";
    public static final String VERDICT_VERIFY = "VERIFY";
    public static final String VERDICT_BACKUP = "BACKUP";
    public static final String VERDICT_SKIP = "SKIP";

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EvidenceItemDto {
        private String dimension;      // 关联维度 key（可选，如 company_stability / project_funding / industry_outlook）
        private String title;
        private String url;            // 仅允许通过白名单校验的真实 http(s) URL，未校验通过一律置空
        private String snippet;
        private String publishedDate;
        private String sourceName;
        private String queryTopic;     // COMPANY_PROFILE / RISK_REPUTATION / INDUSTRY_OUTLOOK / AI_CITED / LLM_NATIVE
        private boolean verified;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RedFlagDto {
        private String severity;       // HIGH / MEDIUM / LOW
        private String category;       // 舆情 / 空置 / 薪资 / 作息 / 外包 / 稳定性 / 其他
        private String title;
        private String detail;
        private String sourceUrl;      // 经白名单校验的真实链接，否则为 null
        private boolean verified;      // 风险事实已经核验。仅有可点击来源仍属于待核实线索。
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class InterviewQuestionDto {
        private String category;
        private String question;
        private String purpose;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class EntryAngleDto {
        private String jdNeed;         // JD 痛点/核心诉求
        private String cvProof;        // 严格锚定用户真实简历的证明点（零编造）
        private String pitchAngle;     // 切入与表达策略
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class MarketSalaryBenchmarkDto {
        private String scopeLabel;     // 如：南宁 ·「AI」在招样本
        private int sampleCount;
        private Double p25K;
        private Double p50K;
        private Double p75K;
        private Double jobMedianK;
        private Double percentileRank; // 0.0 ~ 1.0，越高表示该岗薪资在本地越靠前
        private String summary;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PlatformCompanyCardDto {
        private String platform;               // 来源平台（如 zhilian）
        private String sourceLabel;            // 展示标签（如 智联公司主页与职Q职场名片）
        private String companyNumber;          // 平台公开企业编号（如 CZ120160390）
        private String companyProfileUrl;      // 平台公司主页公开链接
        private String communityUrl;           // 平台职场社区/点评页公开链接（如 zq.zhaopin.com）
        private String reliableScore;          // 平台靠谱分（如 4.3）
        private String creditSummary;          // 认证说明（如 智联 x 芝麻企业信用 联合认证）
        @Builder.Default
        private List<String> creditTags = new ArrayList<>();
        private String workScheduleSummary;    // 工作时间/休假/加班标签（如 09:00 ~ 18:00 · 周末双休）
        private String locateTime;             // 平台入驻时长（如 已入驻20年11个月）
        private Integer interviewInviteCount;  // 平台累计发出面邀次数
        private String businessStatus;         // 工商经营状态（如 存续）
        private String businessType;           // 企业类型
        private String establishedDate;        // 成立时间
        private String registeredCapital;      // 注册资本
        @Builder.Default
        private List<String> welfareTags = new ArrayList<>();
        private Double overallRating;          // 综合评分（5分制，如 4.2）
        private Integer reviewCount;           // 员工点评总数
        @Builder.Default
        private Map<String, Integer> dimensionRatings = new LinkedHashMap<>(); // 六维满意度百分比
        private Integer interviewCount;        // 面试经验总数
        private Double interviewDifficulty;    // 面试难度值（5分制，如 2.8）
        private Integer questionCount;         // 公司问答总数
        private Integer salarySampleCount;     // 员工分享薪资样本数
        @Builder.Default
        private List<String> reviewSamples = new ArrayList<>();
        @Builder.Default
        private List<String> interviewSamples = new ArrayList<>();
        @Builder.Default
        private List<String> salarySamples = new ArrayList<>();
        private String fetchedAt;              // 抓取日期（YYYY-MM-DD）
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CompanySnapshotDto {
        private String companyName;
        private String legalEntityName;
        private String industry;
        private String cityHint;
        private String businessSummary;
        private String fundingAndScale;
        private String reputationSummary;
        private boolean webSearchEnabled;
        private String searchProvider;
        private Integer cacheVersion;
        private boolean fromCache;
        private LocalDateTime updatedAt;
        private LocalDateTime expiresAt;
        private String userNotes;
        private LocalDateTime userNotesUpdatedAt;
        /** 若本报告复用了跨平台缺行业共享缓存，记录实际来源缓存的 research_key，便于版本失效精准联动 */
        private String sourceResearchKey;
        /** 平台公开企业名片与面试口碑（如智联公司主页靠谱分/作息/工商 + 职Q评分/员工点评/真实面经） */
        private PlatformCompanyCardDto platformCard;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AiSignalsDto {
        // Stage 1 新增：参谋级行动结论、岗位原型、AI vs 初筛纠偏、本地市场水位与 CV↔JD 切入点
        private String actionVerdict;          // GO / VERIFY / BACKUP / SKIP
        private String actionVerdictLabel;     // 优先立刻投 / 可投·先核实 / 保底备选 / 建议跳过
        private String jobArchetype;           // 岗位真实原型（如：真自研 AI 应用岗 / 挂名 AI 实则销售）
        private String executiveVerdict;       // 2-3 句说人话的顾问总评
        private Double preScreenScore;         // 本次研判时的 P2 规则初筛分
        private String preScreenGrade;         // 本次研判时的 P2 规则等级
        private Double scoreDelta;             // AI总分 - 初筛总分
        private String scoreDeltaReason;       // AI 相对规则初筛纠偏的原因说明
        private MarketSalaryBenchmarkDto marketBenchmark;
        @Builder.Default
        private List<EntryAngleDto> entryAngles = new ArrayList<>();
        @Builder.Default
        private List<String> gapMitigations = new ArrayList<>();
        private String negotiationAnchor;      // 谈薪锚点与首轮沟通核实底线

        // 原有核心信号（完全保留向后兼容）
        private String vacancyDiagnosis;
        private String companyMatrixDiagnosis;
        @Builder.Default
        private List<String> skillGaps = new ArrayList<>();
        @Builder.Default
        private List<String> highlights = new ArrayList<>();
        @Builder.Default
        private List<EvidenceItemDto> evidences = new ArrayList<>();
        private boolean webSearchEnabled;
        private String searchProvider;
        @Builder.Default
        private List<String> warnings = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ProsConsPayload {
        @Builder.Default
        private List<String> pros = new ArrayList<>();
        @Builder.Default
        private List<String> cons = new ArrayList<>();
    }

    // ==================== Stage 2：按需面试攻略与 STAR 腹稿 ====================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PredictedQuestionDto {
        private String category;       // 核心技术 / 业务场景 / 架构成本 / 动机与稳定性
        private String question;
        private String whyAsked;       // 面试官背后想考察什么
        private String answerStrategy; // 破题思路与高分答法
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class StarScriptDto {
        private String title;
        private String targetCompetency;
        private String situation;
        private String task;
        private String action;
        private String resultGuide;    // 严格零编造：若简历有量化指标则引用，无则标明待补充真实指标提示
        private String avoidPitfall;   // 讲述时避坑提醒
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class WeaknessDefenseDto {
        private String weakness;       // 简历短板/转型/空窗/缺某工具
        private String likelyFollowUp; // 面试官可能的尖锐追问
        private String defenseScript;  // 诚实且有说服力的化解话术
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class InterviewPrepPackDto {
        private LocalDateTime generatedAt;
        private LocalDateTime sourceAnalyzedAt;
        private Long sourceScoringRevision;
        private boolean stale;
        private String modelUsed;
        private String promptVersion;
        private String openingPitch;   // 针对该岗定制的 30~60 秒开场自我介绍框架
        @Builder.Default
        private List<PredictedQuestionDto> predictedQuestions = new ArrayList<>();
        @Builder.Default
        private List<StarScriptDto> starScripts = new ArrayList<>();
        @Builder.Default
        private List<WeaknessDefenseDto> weaknessDefenses = new ArrayList<>();
        @Builder.Default
        private List<InterviewQuestionDto> reverseQuestions = new ArrayList<>();
        private String salaryNegotiationScript;
        private String markdownBrief;  // 一键复制的完整 Markdown 备考包
    }

    // ==================== Stage 3：一岗一策「简历微调与导出」（严格零编造） ====================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ResumeRewriteItemDto {
        private String section;          // 所属模块（如：核心项目经历 / 技能栈 / 工作履历）
        private String projectName;      // R3 锚定到的原简历真实项目块名称（非项目改写时留空）
        private String originalFocus;    // 当前简历原表述要点或薄弱侧重
        private String suggestedRewrite; // 建议改写后的表述（严禁虚构，缺指标以 [待补充真实数据，如：...] 占位）
        private String rationale;        // 改写意图（对应 JD 哪条诉求）
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ResumeKeywordAlignmentDto {
        private String keyword;          // JD 核心关键词 / 技能词
        private String status;           // MATCHED（已命中）/ EMPHASIZE（已有基础建议突出）/ GAP（真实缺口严禁虚构）
        private String actionHint;       // 针对该关键词的具体操作建议
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ResumeTailorPackDto {
        private LocalDateTime generatedAt;
        private LocalDateTime sourceAnalyzedAt;
        private Long sourceScoringRevision;
        private String sourceJobInputHash;
        private LocalDateTime sourceResumeUpdatedAt;
        private boolean explicitSourceResume;
        private boolean stale;
        private String modelUsed;
        private String promptVersion;
        private Long sourceResumeId;            // R3 记录本次微调所基于的简历档案 ID
        private String sourceResumeTitle;       // R3 记录本次微调所基于的简历档案版本名
        private String targetPositioning;  // 一句话投递定位
        private String tailoredSummary;    // 供投递前复核的「个人优势 / 总结」草稿
        @Builder.Default
        private List<String> priorityOrder = new ArrayList<>();              // 推荐前置展示的真实经历/技能排序
        @Builder.Default
        private List<ResumeRewriteItemDto> rewriteSuggestions = new ArrayList<>(); // 逐条改写对照
        @Builder.Default
        private List<ResumeKeywordAlignmentDto> keywordAlignments = new ArrayList<>(); // JD 关键词对齐矩阵
        @Builder.Default
        private List<String> trimSuggestions = new ArrayList<>();            // 建议精简/弱化的无关内容
        private String markdownExport;           // 一键复制 / 导出 .md 的完整 Markdown 定制微调方案
        private String tailoredResumeMarkdown;   // R3 合并微调方案后的岗位定制版完整简历 Markdown（可直接导出/纯净打印 PDF）
    }

    // ==================== 队列任务与 AI 参谋决策池 ====================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AnalysisTaskDto {
        private Long id;
        private String platform;
        private Long sourceRowId;
        private String jobKey;
        private Long trackId;
        private String companyName;
        private String jobName;
        private String status;         // QUEUED / COLLECTING / ANALYZING / DONE / FAILED / CANCELLED
        private Integer priority;
        private String taskSource;
        private boolean forceRefreshCompany;
        private String errorMessage;
        private Integer retryCount;
        private LocalDateTime createdAt;
        private LocalDateTime startedAt;
        private LocalDateTime finishedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class QueueSummaryDto {
        private int queued;
        private int running;
        private int done;
        private int failed;
        private int cancelled;
        private int activeTotal;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AiAdvisorPolicyDto {
        private boolean autoEnabled;
        private String autoRule;
        private Integer autoMinScore;
        @Builder.Default
        private List<String> autoGrades = new ArrayList<>(); // 如 ["S", "A"] 或 ["S"]
        /** 每日 AI 研判上限：0 表示不限，正整数表示自定义上限（默认 10） */
        private Integer dailyLimit;
        /** AI 深度研判队列并发数（范围 1-32，默认 1） */
        private Integer concurrency;
        private boolean onlyUndelivered;
        private int todayAnalyzedCount;
        private int todayQuotaUsed;
        private int eligibleUnanalyzedCount;
        @Builder.Default
        private List<Long> eligibleJobIds = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AiAdvisorPoolItemDto {
        private Long jobId;
        private String jobKey;
        private Long trackId;
        private String jobName;
        private String companyName;
        private String salary;
        private String location;
        private String industry;
        private String financingStage;
        private String companyScale;
        private String experience;
        private String degree;
        private String deliveryStatus;
        private String observationStatus;
        private boolean platformClosed;
        private boolean userIgnored;
        private boolean userArchived;
        private boolean staleArchived;
        private boolean restorable;
        private boolean favoredInOtherTrack;
        private boolean evaluated;
        private Double aiScore;
        private String aiGrade;
        private Double preScore;
        private String preGrade;
        private Double scoreDelta;
        private String actionVerdict;
        private String actionVerdictLabel;
        private String jobArchetype;
        private String executiveVerdict;
        private int redFlagCount;
        private int highRedFlagCount;
        private boolean hasInterviewPrep;
        private boolean hasResumeTailor;
        private boolean stale;
        private LocalDateTime analyzedAt;
        private AnalysisTaskDto activeTask;
        private AnalysisTaskDto lastFailedTask;
        private ApplicationTrackerDto tracker;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class RejectionReviewDto {
        /** 止步轮次：SCREENING | WRITTEN_TEST | ROUND_1 | ROUND_2 | FINAL | HR_SALARY | GHOSTED | OTHER */
        private String stoppedRound;
        private String stoppedRoundLabel;
        @Builder.Default
        private List<String> reasonTags = new ArrayList<>();
        /** 被问倒的高频题或追问卡点 */
        private String stumbledQuestions;
        /** 核心短板与下轮改进动作 */
        private String reflectionSummary;
        private String updatedAt;

        public boolean hasContent() {
            return (stoppedRound != null && !stoppedRound.isBlank())
                    || (reasonTags != null && !reasonTags.isEmpty())
                    || (stumbledQuestions != null && !stumbledQuestions.isBlank())
                    || (reflectionSummary != null && !reflectionSummary.isBlank());
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ApplicationTrackerDto {
        private Long id;
        private String platform;
        private String jobKey;
        private Long sourceRowId;
        private String companyName;
        private String jobName;
        private String salary;
        private String stage;
        private String stageLabel;
        private String resumeSentStatus;
        private String resumeSentLabel;
        private String interviewRound;
        private String nextActionAt;
        private String salaryNotes;
        private String userNotes;
        private RejectionReviewDto rejectionReview;
        private boolean hasInterviewPrep;
        private boolean manualStageLocked;
        private String stageUpdatedSource;
        private LocalDateTime appliedAt;
        private LocalDateTime stageUpdatedAt;
        private LocalDateTime updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class AiDeepReportDto {
        private Long jobId;
        private String jobKey;
        private String companyName;
        private String jobName;
        private boolean evaluated;
        private ScoringModels.EvaluationSummaryDto summary;
        private ScoringModels.EvaluationSummaryDto preScreenSummary; // 供 10 维雷达图叠加规则初筛轮廓
        private String modelUsed;
        private String promptVersion;
        private Integer companyCacheVersion;
        private Integer latestCompanyCacheVersion;
        private boolean companyCacheStale;
        private boolean webSearchEnabled;
        private String searchProvider;
        private AiSignalsDto signals;
        private CompanySnapshotDto companySnapshot;
        private String companyUserNotes;
        private LocalDateTime companyUserNotesUpdatedAt;
        @Builder.Default
        private List<String> pros = new ArrayList<>();
        @Builder.Default
        private List<String> cons = new ArrayList<>();
        @Builder.Default
        private List<RedFlagDto> redFlags = new ArrayList<>();
        @Builder.Default
        private List<EvidenceItemDto> evidences = new ArrayList<>();
        @Builder.Default
        private List<InterviewQuestionDto> interviewQuestions = new ArrayList<>();
        private InterviewPrepPackDto interviewPrep; // Stage 2 按需生成并持久化
        private ResumeTailorPackDto resumeTailor;   // Stage 3 按需一岗一策简历微调与导出
        private String tailoredGreeting;
        private AnalysisTaskDto activeTask;
        private ApplicationTrackerDto tracker;
        private boolean aiConfigured;
        private boolean searchConfigured;
        private String configuredSearchProvider;
        // M3（T-10）：一手情报计数、未重评标记与最近增量重评 Score Diff
        private int intelCount;
        private boolean hasUnappliedIntel;
        private int evaluationHistoryCount;
        private M3DecisionModels.ScoreDiffDto latestScoreDiff;
    }
}
