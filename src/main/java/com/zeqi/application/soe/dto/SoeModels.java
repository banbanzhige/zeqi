package com.zeqi.application.soe.dto;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 央国企招聘（soe）领域 DTO 与常量定义。
 */
public final class SoeModels {

    private SoeModels() {}

    public static final String ENTRY_JOB = "JOB";
    public static final String ENTRY_NOTICE = "NOTICE";

    public static final String RECRUIT_CAMPUS = "CAMPUS";
    public static final String RECRUIT_SOCIAL = "SOCIAL";
    public static final String RECRUIT_INTERN = "INTERN";
    public static final String RECRUIT_GENERAL = "GENERAL";

    public static final String ENGINE_IGUOPIN = "IGUOPIN";
    public static final String ENGINE_NCSS_24365 = "NCSS_24365";
    public static final String ENGINE_BEISEN_ZHIYE = "BEISEN_ZHIYE";
    public static final String ENGINE_DAYEE_WECRUIT = "DAYEE_WECRUIT";
    public static final String ENGINE_HTML_NOTICE = "HTML_NOTICE";
    public static final String ENGINE_RSS_FEED = "RSS_FEED";
    public static final String ENGINE_FILE_IMPORT = "FILE_IMPORT";

    public static final String TIER_CENTRAL_SOE = "CENTRAL_SOE";
    public static final String TIER_PROVINCIAL_SOE = "PROVINCIAL_SOE";
    public static final String TIER_MUNICIPAL_SOE = "MUNICIPAL_SOE";
    public static final String TIER_STATE_BANK = "STATE_BANK";
    public static final String TIER_PUBLIC_INSTITUTION = "PUBLIC_INSTITUTION";
    public static final String TIER_OTHER = "OTHER";

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SoeConfigDto {
        private boolean monitorEnabled;
        private int monitorIntervalMinutes;
        private String monitorActiveHours;
        @Builder.Default
        private List<String> targetCities = new ArrayList<>();
        private boolean iguopinCityWideFetch;
        private boolean iguopinKeywordFetch;
        private boolean ncssIncludeUnclassified;
        private boolean ncssIncludePrivate;
        @Builder.Default
        private List<String> recruitmentTypes = new ArrayList<>();
        private int iguopinMaxScanPerCity;
        private int iguopinMaxScanPerKeyword;
        private int ncssMaxScanPerCity;
        private int atsMaxJobsPerSource;
        private int deadlineRemindDays;
        private boolean autoArchiveExpired;
        private String catalogRemoteUrl;
        private LocalDateTime updatedAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CatalogSourceDef {
        private String id;
        private String name;
        private String engine;
        private String tier; // L1_OFFICIAL_AGGREGATOR / L2_ENTERPRISE_ATS / L4_OFFICIAL_NOTICE
        private String tenant;
        private String groupName;
        private String companyNature;
        private String companyTier;
        private String industry;
        private String province;
        private String officialDomain;
        private String homeUrl;
        private String listUrl;
        private String linkRegex;
        private String baseUrl;
        private boolean defaultEnabled;
        /** 省市/省级汇总公告源默认允许随定位省份自动勾选；单家企业官网公告源可显式设为 false（仍标同省推荐但不自动开启） */
        private Boolean autoEnableByProvince;
        private boolean supportsKeywordQuery;
        private String description;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class OfficialPortalDef {
        private String id;
        private String name;
        private String groupName;
        private String industry;
        private String officialDomain;
        private String url;
        private String note;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class CalendarMilestoneDef {
        private String months;
        private String title;
        private String category;
        private String targetAudience;
        private String tip;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SourceCatalogFile {
        private String catalogVersion;
        @Builder.Default
        private List<CatalogSourceDef> sources = new ArrayList<>();
        @Builder.Default
        private List<OfficialPortalDef> officialPortals = new ArrayList<>();
        @Builder.Default
        private List<CalendarMilestoneDef> calendarMilestones = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class SourceItemView {
        private String id;
        private String name;
        private String engine;
        private String tier;
        private String tenant;
        private String groupName;
        private String companyNature;
        private String companyTier;
        private String industry;
        private String province;
        private String officialDomain;
        private String homeUrl;
        private String listUrl;
        private String description;
        private boolean custom;
        private boolean enabled;
        private boolean recommendedByCity;
        private boolean autoPaused;
        private int consecutiveFailures;
        private int lastFetchedCount;
        private LocalDateTime lastAttemptAt;
        private LocalDateTime lastSuccessAt;
        private String lastError;
    }

    // ==================== SOE-M3：表格导入与公告/附件按简历筛岗 DTO ====================

    public static final String ELIGIBILITY_ELIGIBLE = "ELIGIBLE";
    public static final String ELIGIBILITY_MAYBE = "MAYBE";
    public static final String ELIGIBILITY_INELIGIBLE = "INELIGIBLE";

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ExtractedSoeRowDto {
        private int rowIndex;
        private String positionCode;
        private String companyName;
        private String jobName;
        private String location;
        private String degree;
        private String effectiveDegree;
        private String majorRequirements;
        private String experience;
        private String salary;
        private String headCount;
        private String deadlineText;
        private String jobUrl;
        private String recruitmentType;
        private String notes;
        @Builder.Default
        private List<String> riskFlags = new ArrayList<>();
        private String eligibility;
        private int matchScore;
        @Builder.Default
        private List<String> matchReasons = new ArrayList<>();
        @Builder.Default
        private List<String> mismatchReasons = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TableImportResultDto {
        private String sourceName;
        private int totalRows;
        private int importedNewCount;
        private int updatedExistingCount;
        private int skippedRowCount;
        @Builder.Default
        private List<String> warnings = new ArrayList<>();
        @Builder.Default
        private List<String> sampleTitles = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class NoticeScreenResultDto {
        private String sourceTitle;
        private String sourceUrl;
        private String officialDomain;
        private String extractionMode;
        private boolean aiUsed;
        private boolean aiAvailable;
        private int totalCount;
        private int eligibleCount;
        private int maybeCount;
        private int ineligibleCount;
        private String userProfileSummary;
        @Builder.Default
        private List<String> attachmentLinks = new ArrayList<>();
        @Builder.Default
        private List<String> warnings = new ArrayList<>();
        @Builder.Default
        private List<ExtractedSoeRowDto> rows = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class NoticeImportSelectedRequest {
        private String sourceTitle;
        private String sourceUrl;
        private String officialDomain;
        @Builder.Default
        private List<ExtractedSoeRowDto> rows = new ArrayList<>();
    }
}
