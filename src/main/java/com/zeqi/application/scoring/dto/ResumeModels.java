package com.zeqi.application.scoring.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 简历档案中心（上传 / 提取 / 脱敏 / 结构化解析）统一 DTO 模型。
 */
public final class ResumeModels {

    public static final String EXT_PDF = "pdf";
    public static final String EXT_DOCX = "docx";
    public static final String EXT_MD = "md";
    public static final String EXT_TXT = "txt";
    public static final String EXT_PNG = "png";
    public static final String EXT_JPG = "jpg";
    public static final String EXT_GIF = "gif";

    public static final String EXTRACT_OK = "OK";
    public static final String EXTRACT_SCANNED_IMAGE_ONLY = "SCANNED_IMAGE_ONLY";
    public static final String EXTRACT_IMAGE_ONLY = "IMAGE_ONLY";
    public static final String EXTRACT_MANUAL = "MANUAL";
    public static final String EXTRACT_FAILED = "FAILED";

    public static final String KIND_MASTER = "MASTER";
    public static final String KIND_TAILORED = "TAILORED";

    public static final String PARSE_AI_STRUCTURED = "AI_STRUCTURED";
    public static final String PARSE_LOCAL_RULE = "LOCAL_RULE";
    public static final String PARSE_RAW_ONLY = "RAW_ONLY";

    // 0 表示本地不设硬性份数上限（全部保存在用户本机磁盘）
    public static final int MAX_RESUME_COUNT = 0;
    public static final int MAX_TAILORED_RESUME_COUNT = 0;
    public static final int MAX_STRUCTURED_MARKDOWN_LEN = 5500;

    private ResumeModels() {}

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SanitizeSummaryDto {
        private int totalMasked;
        private int phoneCount;
        private int emailCount;
        private int idCardCount;
        private int messagingCount;
        private int addressCount;
        private int personalInfoCount;

        public static SanitizeSummaryDto empty() {
            return SanitizeSummaryDto.builder().build();
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ParsedResumeProjectDto {
        private String name;
        private String period;
        private String role;
        @Builder.Default
        private List<String> techStack = new ArrayList<>();
        @Builder.Default
        private List<String> highlights = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ParsedResumeDraftDto {
        private String userDegree;
        private Integer yearsOfExperience;
        @Builder.Default
        private List<String> suggestedTargetLevels = new ArrayList<>();
        @Builder.Default
        private List<String> suggestedTargetRoles = new ArrayList<>();
        @Builder.Default
        private List<String> coreSkills = new ArrayList<>();
        @Builder.Default
        private List<String> bonusSkills = new ArrayList<>();
        private String homeCity;
        private Integer expectedSalaryMinK;
        private Integer expectedSalaryMaxK;
        private String summaryText;
        private String structuredMarkdown;
        @Builder.Default
        private List<ParsedResumeProjectDto> projects = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ResumeSummaryDto {
        private Long id;
        private String title;
        private String fileName;
        private String fileExt;
        private Long fileSize;
        private Integer pageCount;
        private String fileSha256;
        private String extractionStatus;
        private String parseMode;
        private String modelUsed;
        private int maskedCount;
        private boolean active;
        private int rawTextLength;
        private int sanitizedTextLength;
        private int structuredMarkdownLength;
        private String fileUrl;
        private boolean hasSourceFile;
        private boolean hasImageResume;
        private String imageUrl;
        private Long imageSize;
        private boolean imagePredatesSuggestion;
        private String summaryText;
        @Builder.Default
        private List<String> roleTags = new ArrayList<>();
        private int projectCount;
        private String resumeKind;
        private Long parentResumeId;
        private String targetPlatform;
        /** 若本母版由招聘平台在线简历只读同步而来，标识来源平台码（如 boss），否则为空 */
        private String platformSyncSource;
        private Long targetJobId;
        private Long targetTrackId;
        private String targetJobTitle;
        private String targetCompanyName;
        private String targetJobSalary;
        private String targetJobUrl;
        private String targetJobStatusBucket; // PENDING | DELIVERED | INTERVIEW | CLOSED | CUSTOM
        private String targetJobStatusLabel;  // 待投递 | 已投递 | 沟通中 | 已约面 | 面试中 | Offer | 已淘汰 | 岗已停招 | 外部 JD
        private boolean targetJobClosed;
        private boolean hasTailorReport;
        private boolean tailorStale;
        private int rewriteCount;
        private LocalDateTime createdAt;
        private LocalDateTime updatedAt;
        @com.fasterxml.jackson.annotation.JsonIgnore
        private boolean manuallyEditedText;
        @com.fasterxml.jackson.annotation.JsonIgnore
        private boolean manuallyEditedProfile;
    }

    /**
     * 自由编辑简历内容（画像 / 项目块 / 正文 / 简介 / 标签）的统一请求模型。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UpdateResumeContentRequest {
        private String title;
        private String summaryText;
        private List<String> roleTags;
        private ParsedResumeDraftDto draft;
        private String structuredMarkdown;
        private boolean rebuildMarkdownFromDraft;
    }

    /**
     * 新建空白 / 自定义 Markdown 简历模板请求。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class CreateBlankResumeRequest {
        private String title;
        private String structuredMarkdown;
        private String summaryText;
        private List<String> roleTags;
        private ParsedResumeDraftDto draft;
    }

    /**
     * AI 岗位定制工作台请求（支持从本地岗位选择，或粘贴任意外部 JD）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TailorResumeRequest {
        private String platform;
        private Long jobId;
        private Long trackId;
        private String customJobTitle;
        private String customCompanyName;
        private String customJdText;
        private String userFocusNote;
    }

    /**
     * AI 岗位定制工作台输出方案。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ResumeTailorWorkbenchDto {
        private Long savedResumeId;
        private Long sourceResumeId;
        private String sourceResumeTitle;
        private LocalDateTime sourceResumeUpdatedAt;
        private String sourceJobInputHash;
        private String targetPlatform;
        private Long targetJobId;
        private Long targetTrackId;
        private String targetJobTitle;
        private String targetCompanyName;
        private String targetSalary;
        private String targetLocation;
        private String modelUsed;
        private LocalDateTime generatedAt;
        private String targetPositioning;
        private String tailoredSummary;
        private String tailoredGreeting;
        private String tailoredMarkdown;
        @Builder.Default
        private List<String> priorityOrder = new ArrayList<>();
        @Builder.Default
        private List<Phase3Models.ResumeRewriteItemDto> rewriteSuggestions = new ArrayList<>();
        @Builder.Default
        private List<Phase3Models.ResumeKeywordAlignmentDto> keywordAlignments = new ArrayList<>();
        @Builder.Default
        private List<String> trimSuggestions = new ArrayList<>();
        @Builder.Default
        private List<String> warnings = new ArrayList<>();
    }

    /**
     * 将 AI 定制/用户微调结果落盘为独立「岗位定制版」简历档案的请求。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SaveTailoredResumeRequest {
        private String title;
        private String targetPlatform;
        private Long targetJobId;
        private Long targetTrackId;
        private String targetJobTitle;
        private String targetCompanyName;
        private String tailoredMarkdown;
        private String summaryText;
        private List<String> roleTags;
        private boolean autoRenderImage;
        private Long overwriteResumeId;
        private ResumeTailorWorkbenchDto tailorReport;
        /** 可选乐观锁版本：非空时在写事务内校验已有定制档案 updatedAt，版本变化时拒绝覆盖 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        private LocalDateTime expectedUpdatedAt;
        /** 为 true 时若写事务内已存在同岗同方向定制档案则拒绝写入，防新建并发覆盖 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        private boolean rejectIfExisting;
        /** 为 true 时更新已有定制档案保留未显式传入的自定义 roleTags、draft 画像及手动编辑标记 */
        @com.fasterxml.jackson.annotation.JsonIgnore
        private boolean preserveExistingMetadata;
        /** 为 true 时允许保存空白正文（仅用于增量合并时尊重用户手动清空的正文） */
        @com.fasterxml.jackson.annotation.JsonIgnore
        private boolean allowBlankMarkdown;
    }

    /**
     * 仅用于本机渲染图片简历的瞬时抬头联系方式（不落库、不覆盖脱敏正文、绝不外发给 AI）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class LocalContactHeaderDto {
        private String name;
        private String phone;
        private String email;
        private String wechat;
        private String city;

        public boolean hasAny() {
            return (name != null && !name.isBlank())
                    || (phone != null && !phone.isBlank())
                    || (email != null && !email.isBlank())
                    || (wechat != null && !wechat.isBlank())
                    || (city != null && !city.isBlank());
        }
    }

    /**
     * 按当前 Markdown 正文渲染 Boss 图片简历的请求体（可附带仅本次渲染生效的本机抬头资料）。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RenderMarkdownImageRequest {
        private LocalContactHeaderDto contactHeader;
    }

    /**
     * 可选「AI 零编造融合为成稿」请求体：将母版完整履历与已选改写建议平滑整合为干净的定制版完整简历。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ComposeTailoredMarkdownRequest {
        /** 可选：仅采纳的改写建议下标列表（为空时默认综合全部改写建议） */
        private List<Integer> adoptedIndexes;
        /** 可选：用户额外交代的成稿侧重说明 */
        private String userInstruction;
    }

    /**
     * 供简历中心「AI 岗位定制」下拉检索的轻量岗位候选项。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TailorJobCandidateDto {
        private String platform;
        private Long jobId;
        private Long trackId;
        private String jobName;
        private String companyName;
        private String salary;
        private String location;
        private String grade;
        private Double totalScore;
        private boolean hasAiReport;
        private boolean hasJobDescription;
        private Long existingTailoredResumeId;
        private String existingTailoredResumeTitle;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DuplicateResumeHintDto {
        private Long id;
        private String title;
        private String fileName;
        private LocalDateTime createdAt;
    }

    /**
     * 序列化到 user_resume.parsed_profile_json 的内部持久化信封，便于 R2/R3 演进与前端复核重开。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StoredParsePayload {
        private ParsedResumeDraftDto draft;
        private SanitizeSummaryDto sanitizeSummary;
        /** 自由编辑后的正文优先于历史提取内容。 */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        private boolean manuallyEditedText;
        /** 自由编辑后的结构化画像/项目块/简介优先于版本升级自动重提。 */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        private boolean manuallyEditedProfile;
        /** 用户手动重命名过简历标题。 */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        private boolean manuallyEditedTitle;
        /** 用户手动调整过简历方向标签。 */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        private boolean manuallyEditedRoleTags;
        /** 结构化解析器版本号：升级本地/AI 提取逻辑后允许未手工编辑的同哈希简历自动重提画像。 */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_DEFAULT)
        private int parserVersion;
        /** 最近一次自动净化升级定制正文的时间（用于识别旧图片简历已落后于净化后正文，避免误发旧图）。 */
        @com.fasterxml.jackson.annotation.JsonInclude(com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
        private LocalDateTime markdownUpdatedAt;
        @Builder.Default
        private List<String> warnings = new ArrayList<>();
    }

    /**
     * 「平台在线简历 vs 本地母版简历」一致性体检请求。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OnlineResumeCompareRequest {
        /** 可选；为空时自动选取最新的平台同步在线简历 */
        private Long onlineResumeId;
        /** 可选；为空时自动选取活跃或最新的本地上传母版简历 */
        private Long localMasterResumeId;
        @Builder.Default
        private boolean useAi = true;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OnlineSyncCheckItemDto {
        private String section;
        /** HIGH | MEDIUM | INFO */
        private String severity;
        private String gap;
        private String suggestedCopy;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OnlineResumeCompareResponse {
        private Long onlineResumeId;
        private String onlineResumeTitle;
        private String onlinePlatform;
        private Long localMasterResumeId;
        private String localMasterResumeTitle;
        /** AI_ENHANCED | LOCAL_DIFF */
        private String mode;
        private String modelUsed;
        private int consistencyScore;
        private String executiveSummary;
        @Builder.Default
        private List<String> missingCoreSkills = new ArrayList<>();
        @Builder.Default
        private List<String> missingBonusSkills = new ArrayList<>();
        @Builder.Default
        private List<String> missingQuantifiedHighlights = new ArrayList<>();
        @Builder.Default
        private List<String> profileMismatches = new ArrayList<>();
        @Builder.Default
        private List<OnlineSyncCheckItemDto> checklist = new ArrayList<>();
    }

    /**
     * HR 第一眼黄金区（150 字「个人优势」）定向改写请求。
     */
    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OptimizeAdvantageRequest {
        /** 可选目标求职方向 ID（为空时按简历自身主方向优化） */
        private Long trackId;
        @Builder.Default
        private boolean useAi = true;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class AdvantageVersionDto {
        private String label;
        private String styleTag;
        private String text;
        private int charCount;
        @Builder.Default
        private List<String> highlights = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class OptimizeAdvantageResponse {
        private Long resumeId;
        private String resumeTitle;
        private String targetTrackName;
        /** AI_POLISHED | LOCAL_RULE */
        private String mode;
        private String modelUsed;
        private String currentAdvantage;
        private int currentCharCount;
        @Builder.Default
        private List<String> diagnosticChecks = new ArrayList<>();
        @Builder.Default
        private List<AdvantageVersionDto> versions = new ArrayList<>();
    }
}
