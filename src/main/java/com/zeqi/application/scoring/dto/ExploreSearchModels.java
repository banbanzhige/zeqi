package com.zeqi.application.scoring.dto;

import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * T-44 / T-46 / T-47：探索寻岗、跨平台星标关注、即时综合图表与 AI 方向/岗位透视 DTO 模型。
 */
public final class ExploreSearchModels {

    private ExploreSearchModels() {}

    public static final String ORIGIN_LOCAL = "LOCAL";
    public static final String ORIGIN_LIVE = "LIVE";
    public static final String ORIGIN_BOTH = "BOTH";

    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_LOCAL_ONLY = "LOCAL_ONLY";
    public static final String STATUS_SKIPPED = "SKIPPED";
    public static final String STATUS_NOT_LOGGED_IN = "NOT_LOGGED_IN";
    public static final String STATUS_RISK_COOLDOWN = "RISK_COOLDOWN";
    public static final String STATUS_VERIFY_REQUIRED = "VERIFY_REQUIRED";
    public static final String STATUS_ERROR = "ERROR";

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PlatformReadinessDto {
        private String platform;
        private String displayName;
        private String shortLabel;
        private boolean supportsLiveSearch;
        private boolean requiresLogin;
        private boolean loggedIn;
        private boolean savedSession;
        private boolean riskCooldown;
        private long cooldownRemainSeconds;
        private boolean readyForLiveSearch;
        private String statusText;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TargetedSearchRequest {
        private String company;
        private String role;
        private String city;
        private Long trackId;
        private boolean liveSearch;
        @Builder.Default
        private List<String> platforms = new ArrayList<>();
        private Integer maxPerPlatform;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PlatformSearchStatusDto {
        private String platform;
        private String displayName;
        private String shortLabel;
        private String status;
        private int localHitCount;
        private int liveHitCount;
        private long elapsedMs;
        private String message;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExploreJobItemDto {
        private String platform;
        private String platformLabel;
        private String jobKey;
        private Long localRowId;
        private String externalJobId;
        private String encryptId;
        private String encryptUserId;

        private String companyName;
        private String jobName;
        private String salary;
        private Double parsedSalaryMedianK;
        private String location;
        private String district;
        private String experience;
        private String degree;
        private String rawDegree;
        private String industry;
        private String companyScale;
        private String financingStage;
        private String companyAddress;
        private String hrName;
        private String hrPosition;
        private String hrActiveStatus;
        private String jobDescription;
        private boolean hasFullJd;
        @Builder.Default
        private List<String> jobLabels = new ArrayList<>();
        private String jobUrl;
        private Double longitude;
        private Double latitude;

        /** LOCAL / LIVE / BOTH */
        private String sourceOrigin;
        private boolean localExists;
        private String localDeliveryStatus;
        private String localObservationStatus;
        private boolean localIgnored;
        private boolean localClosed;
        private boolean linkInvalid;
        private String linkInvalidNote;
        private boolean linkFallback;
        private String fallbackExternalUrl;
        private LocalDateTime localFirstSeenAt;
        private LocalDateTime localLastSeenAt;
        private LocalDateTime publishedAt;
        private LocalDateTime deadlineAt;
        private String entryType;
        private Double localScore;
        private String localGrade;

        private boolean starred;
        private LocalDateTime starredAt;

        /** 0-Key 内存即时预览分（不写入数据库） */
        private Double previewScore;
        private String previewGrade;
        private boolean previewVetoed;
        @Builder.Default
        private List<String> previewVetoReasons = new ArrayList<>();
        @Builder.Default
        private List<String> previewReasons = new ArrayList<>();

        /** 排序相关度与噪音标识 */
        private int relevanceRank;
        private boolean exactCompanyMatch;
        private boolean outsourceSuspect;
        private String outsourceHint;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BucketCountDto {
        private String label;
        private int count;
        private double ratio;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class PlatformComparisonDto {
        private String platform;
        private String platformLabel;
        private int jobCount;
        private int salaryValidCount;
        private Double salaryMedianK;
        private Double salaryMinK;
        private Double salaryMaxK;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExploreSearchAnalyticsDto {
        private int totalCount;
        private int platformCount;
        private int localObservedCount;
        private int liveNewCount;
        private int jdCoverageCount;
        private int salaryValidCount;
        private Double salaryP25K;
        private Double salaryMedianK;
        private Double salaryP75K;
        private boolean lowSampleWarning;
        private String lowSampleMessage;
        @Builder.Default
        private List<BucketCountDto> salaryBuckets = new ArrayList<>();
        @Builder.Default
        private List<PlatformComparisonDto> platformComparisons = new ArrayList<>();
        @Builder.Default
        private List<BucketCountDto> experienceBuckets = new ArrayList<>();
        @Builder.Default
        private List<BucketCountDto> degreeBuckets = new ArrayList<>();
        @Builder.Default
        private List<BucketCountDto> topSkills = new ArrayList<>();
        @Builder.Default
        private List<BucketCountDto> topCities = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SearchHistoryItemDto {
        private Long id;
        private String companyQuery;
        private String roleQuery;
        private String cityQuery;
        private Long trackId;
        @Builder.Default
        private List<String> selectedPlatforms = new ArrayList<>();
        private int localHitCount;
        private int liveHitCount;
        private LocalDateTime lastSearchedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TargetedSearchResponse {
        private String company;
        private String role;
        private String city;
        private Long trackId;
        private boolean liveSearch;
        private String searchQueryText;
        @Builder.Default
        private List<PlatformSearchStatusDto> platformStatuses = new ArrayList<>();
        @Builder.Default
        private List<ExploreJobItemDto> items = new ArrayList<>();
        private ExploreSearchAnalyticsDto analytics;
        @Builder.Default
        private List<SearchHistoryItemDto> history = new ArrayList<>();
        private LocalDateTime generatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ToggleStarRequest {
        private String platform;
        private Long sourceRowId;
        private String jobKey;
        private boolean starred;
        private Long trackId;
        private String note;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class IngestAndStarRequest {
        private ExploreJobItemDto candidate;
        private Long trackId;
        private String searchKeyword;
        private String note;
        /** true = 收录并加星标；false = 仅收录到对应平台表不加星标（用于抽样补拉 JD 或展开详情） */
        @Builder.Default
        private boolean star = true;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class StarredJobItemDto {
        private Long starId;
        private String platform;
        private String platformLabel;
        private String jobKey;
        private Long sourceRowId;
        private String companyName;
        private String jobName;
        private String salary;
        private Double parsedSalaryMedianK;
        private String location;
        private String experience;
        private String degree;
        private String jobUrl;
        private String deliveryStatus;
        private String observationStatus;
        private boolean platformClosed;
        private boolean userIgnored;
        private boolean userArchived;
        private boolean staleArchived;
        private boolean linkInvalid;
        private String linkInvalidNote;
        private boolean linkFallback;
        private String fallbackExternalUrl;
        private boolean hasFullJd;
        private boolean hasRecentChanges;
        private int recentChangeCount;
        @Builder.Default
        private List<ScoringModels.JobChangeItemDto> recentChanges = new ArrayList<>();
        private Double score;
        private String grade;
        private Double aiScore;
        private String aiGrade;
        private Long trackId;
        private String originType;
        private String note;
        private boolean localRowExists;
        private LocalDateTime starredAt;
        private LocalDateTime firstSeenAt;
    }

    // ==================== T-47：AI 方向探索与岗位全景透视 ====================

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DirectionExploreRequest {
        private String selfDescription;
        private String preferredCity;
        private boolean includeResume;
        private Long resumeId;
        private Long trackId;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DirectionCardDto {
        private String directionName;
        private String fitSummary;
        @Builder.Default
        private List<String> searchKeywords = new ArrayList<>();
        private String entryThreshold;
        private String pitfallWarning;
        @Builder.Default
        private List<String> suggestedCoreSkills = new ArrayList<>();
        private String suggestedCity;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class DirectionExploreResponse {
        private String overallSummary;
        @Builder.Default
        private List<DirectionCardDto> directions = new ArrayList<>();
        private boolean resumeIncluded;
        private String modelUsed;
        private LocalDateTime generatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExploreAiInsightRequest {
        private String company;
        private String role;
        private String city;
        private Long trackId;
        private String selfDescription;
        private boolean includeResume;
        private Long resumeId;
        /** OVERVIEW | DEEP_JD */
        private String mode;
        private ExploreSearchAnalyticsDto analytics;
        @Builder.Default
        private List<ExploreJobItemDto> items = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ExploreAiInsightResponse {
        /** OVERVIEW | DEEP_JD */
        private String mode;
        private String headline;
        private String marketVerdict;
        private String dailyWorkPlainText;
        @Builder.Default
        private List<String> coreRequirements = new ArrayList<>();
        @Builder.Default
        private List<String> bonusSkills = new ArrayList<>();
        @Builder.Default
        private List<String> hiddenRisks = new ArrayList<>();
        private String personalGapSummary;
        @Builder.Default
        private List<String> prepActionPlan = new ArrayList<>();
        @Builder.Default
        private List<String> interviewTopics = new ArrayList<>();
        private String sampleDisclaimer;
        private int totalSampleCount;
        private int jdSampleCount;
        private boolean resumeIncluded;
        private String modelUsed;
        private LocalDateTime generatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SampleJdFetchRequest {
        private Long trackId;
        private String searchKeyword;
        @Builder.Default
        private List<ExploreJobItemDto> candidates = new ArrayList<>();
        private Integer maxSamples;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SampleJdFetchItemResult {
        private String platform;
        private String jobKey;
        private Long localRowId;
        private String companyName;
        private String jobName;
        private boolean fetched;
        private boolean closed;
        private int jdLength;
        private String message;
        private String jobDescription;
        private String degree;
        private Double localScore;
        private String localGrade;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SampleJdFetchResponse {
        private int attemptedCount;
        private int successCount;
        private int closedCount;
        @Builder.Default
        private List<SampleJdFetchItemResult> results = new ArrayList<>();
    }
}
