package com.zeqi.application.scoring.dto;

import java.util.List;

/**
 * T-18（P2）：平台自选求职期望与收藏同步统一 DTO 定义。
 */
public final class PlatformExpectationModels {

    private PlatformExpectationModels() {}

    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_EMPTY = "EMPTY";
    public static final String STATUS_NOT_LOGGED_IN = "NOT_LOGGED_IN";
    public static final String STATUS_RISK_PAUSED = "RISK_PAUSED";
    public static final String STATUS_UNSUPPORTED = "UNSUPPORTED";
    public static final String STATUS_ERROR = "ERROR";

    /** 平台只读探测返回的原始自选求职期望项 */
    public record DetectedExpectation(
            String expectId,
            String expectLabel,
            String positionName,
            String positionCode,
            String cityName,
            String cityCode,
            String salaryDesc,
            Integer salaryMinK,
            Integer salaryMaxK,
            String matchingFeedPath
    ) {
        public DetectedExpectation(String expectId, String expectLabel, String positionName, String positionCode,
                                   String cityName, String cityCode, String salaryDesc, Integer salaryMinK, Integer salaryMaxK) {
            this(expectId, expectLabel, positionName, positionCode, cityName, cityCode, salaryDesc, salaryMinK, salaryMaxK, null);
        }
    }

    /** 平台自选期望探测结果 */
    public record ExpectationDetectionResult(
            String platform,
            String status,
            String message,
            List<DetectedExpectation> expectations,
            boolean authoritativeComplete
    ) {
        public ExpectationDetectionResult(String platform, String status, String message,
                                          List<DetectedExpectation> expectations) {
            this(platform, status, message, expectations, false);
        }

        public static ExpectationDetectionResult success(String platform, String message, List<DetectedExpectation> items) {
            return success(platform, message, items, false);
        }

        public static ExpectationDetectionResult success(String platform, String message,
                                                         List<DetectedExpectation> items, boolean authoritativeComplete) {
            List<DetectedExpectation> safe = items != null ? items : List.of();
            String st = safe.isEmpty() ? STATUS_EMPTY : STATUS_SUCCESS;
            return new ExpectationDetectionResult(platform, st, message, safe, authoritativeComplete && items != null);
        }

        public static ExpectationDetectionResult ofError(String platform, String status, String message) {
            return new ExpectationDetectionResult(platform, status, message, List.of());
        }
    }

    /** 返回给前端的平台期望绑定条目 */
    public record ExpectationBindingDto(
            Long id,
            String platform,
            String expectId,
            String expectLabel,
            String positionName,
            String positionCode,
            String cityName,
            String cityCode,
            String salaryDesc,
            Integer salaryMinK,
            Integer salaryMaxK,
            Long trackId,
            String trackName,
            Long suggestedTrackId,
            String suggestedTrackName,
            boolean enabled,
            boolean removedOnPlatform,
            boolean dismissed,
            String lastDetectedAt
    ) {}

    /** 平台期望同步态快照 */
    public record ExpectationSyncStateDto(
            String platform,
            String lastSyncedAt,
            String lastStatus,
            String lastMessage,
            int detectedCount,
            boolean autoEnabledOnce
    ) {}

    /** 列表/探测统一返回包 */
    public record ExpectationOverviewResponse(
            String platform,
            boolean supported,
            boolean enableExpectFeed,
            boolean enableKeywordSearch,
            boolean autoEnabledNow,
            ExpectationSyncStateDto syncState,
            List<ExpectationBindingDto> expectations,
            String message,
            boolean skipped
    ) {}

    /** 同步开始、排队或取消时通知工作台切换过渡加载态。 */
    public record ExpectationSyncStateChanged(String platform, boolean syncing) {}

    /** 同步入库后通知工作台重新读取，事件携带平台、结果状态与是否首次自动开启推荐流。 */
    public record ExpectationSyncCompleted(String platform, String status, int detectedCount, boolean autoEnabledNow) {
        public ExpectationSyncCompleted(String platform, String status, int detectedCount) {
            this(platform, status, detectedCount, false);
        }
    }

    /** 更新单条期望绑定请求 */
    public record UpdateExpectationBindingRequest(
            Long trackId,
            Boolean clearTrack,
            Boolean enabled
    ) {}

    /** 平台收藏/感兴趣列表抓取单条结果 */
    public record PlatformFavoriteItem(
            String externalJobKey,
            String encryptUserId,
            String jobName,
            String companyName,
            String salary,
            String location,
            String experience,
            String degree,
            String industry,
            String companyScale,
            String financingStage,
            String hrName,
            String hrPosition,
            String hrActiveStatus,
            String jobUrl,
            String jobLabels,
            boolean platformClosed,
            boolean platformActiveConfirmed,
            String favoritedAt,
            boolean delivered
    ) {
        public PlatformFavoriteItem(
                String externalJobKey, String encryptUserId, String jobName, String companyName,
                String salary, String location, String experience, String degree, String industry,
                String companyScale, String financingStage, String hrName, String hrPosition,
                String hrActiveStatus, String jobUrl, String jobLabels, boolean platformClosed,
                boolean platformActiveConfirmed, String favoritedAt
        ) {
            this(externalJobKey, encryptUserId, jobName, companyName, salary, location, experience, degree,
                    industry, companyScale, financingStage, hrName, hrPosition, hrActiveStatus,
                    jobUrl, jobLabels, platformClosed, platformActiveConfirmed, favoritedAt, false);
        }

        public PlatformFavoriteItem(
                String externalJobKey, String encryptUserId, String jobName, String companyName,
                String salary, String location, String experience, String degree, String industry,
                String companyScale, String financingStage, String hrName, String hrPosition,
                String hrActiveStatus, String jobUrl, String jobLabels, boolean platformClosed,
                boolean platformActiveConfirmed
        ) {
            this(externalJobKey, encryptUserId, jobName, companyName, salary, location, experience, degree,
                    industry, companyScale, financingStage, hrName, hrPosition, hrActiveStatus,
                    jobUrl, jobLabels, platformClosed, platformActiveConfirmed, null);
        }

        public PlatformFavoriteItem(
                String externalJobKey, String encryptUserId, String jobName, String companyName,
                String salary, String location, String experience, String degree, String industry,
                String companyScale, String financingStage, String hrName, String hrPosition,
                String hrActiveStatus, String jobUrl, String jobLabels, boolean platformClosed
        ) {
            this(externalJobKey, encryptUserId, jobName, companyName, salary, location, experience, degree,
                    industry, companyScale, financingStage, hrName, hrPosition, hrActiveStatus,
                    jobUrl, jobLabels, platformClosed, false, null);
        }

        public PlatformFavoriteItem(
                String externalJobKey,
                String encryptUserId,
                String jobName,
                String companyName,
                String salary,
                String location,
                String experience,
                String degree,
                String industry,
                String companyScale,
                String financingStage,
                String hrName,
                String hrPosition,
                String hrActiveStatus,
                String jobUrl,
                String jobLabels
        ) {
            this(externalJobKey, encryptUserId, jobName, companyName, salary, location,
                    experience, degree, industry, companyScale, financingStage,
                    hrName, hrPosition, hrActiveStatus, jobUrl, jobLabels, false, false, null);
        }
    }

    /** 平台收藏列表只读拉取结果。confirmedApiOk 表示接口已确认读到末页，可用于取消收藏对账。 */
    public record FavoriteListFetchResult(
            String platform,
            String status,
            String message,
            List<PlatformFavoriteItem> items,
            boolean truncated,
            boolean confirmedApiOk
    ) {
        public FavoriteListFetchResult(String platform, String status, String message, List<PlatformFavoriteItem> items) {
            this(platform, status, message, items, false, false);
        }

        public static FavoriteListFetchResult success(String platform, String message, List<PlatformFavoriteItem> items) {
            return new FavoriteListFetchResult(platform, STATUS_SUCCESS, message, items != null ? items : List.of());
        }

        public static FavoriteListFetchResult ofError(String platform, String status, String message) {
            return new FavoriteListFetchResult(platform, status, message, List.of());
        }
    }

    /** 收藏同步完成汇总 */
    public record FavoriteSyncResponse(
            boolean success,
            String platform,
            String status,
            String message,
            int totalFetched,
            int newlyInserted,
            int existingMarked,
            int detailsBackfilled,
            int remainingMissingDetails,
            int scoredCount
    ) {}
}
