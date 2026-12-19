package com.zeqi.application.scoring.dto;

import java.util.List;

/**
 * 跨平台在线简历只读同步 DTO 集合（80/20 平台无关抽象）。
 */
public final class PlatformResumeModels {

    private PlatformResumeModels() {}

    public static final String STATUS_SUCCESS = "SUCCESS";
    public static final String STATUS_EMPTY = "EMPTY";
    public static final String STATUS_NOT_LOGGED_IN = "NOT_LOGGED_IN";
    public static final String STATUS_RISK_PAUSED = "RISK_PAUSED";
    public static final String STATUS_UNSUPPORTED = "UNSUPPORTED";
    public static final String STATUS_ERROR = "ERROR";

    public static final String SOURCE_ONLINE_RESUME = "ONLINE_RESUME";

    /**
     * 平台只读探测在线简历的原始结果（未落库，交由 UserResumeService 统一脱敏、解析与幂等入库）。
     */
    public record PlatformResumeFetchResult(
            String platform,
            String status,
            String message,
            String title,
            String rawText,
            String sourceType,
            List<String> detectedAttachments,
            String sourceIdentity
    ) {
        public PlatformResumeFetchResult(String platform, String status, String message, String title, String rawText,
                                         String sourceType, List<String> detectedAttachments) {
            this(platform, status, message, title, rawText, sourceType, detectedAttachments, null);
        }

        public static PlatformResumeFetchResult success(
                String platform,
                String message,
                String title,
                String rawText,
                List<String> detectedAttachments
        ) {
            return new PlatformResumeFetchResult(
                    platform,
                    STATUS_SUCCESS,
                    message,
                    title,
                    rawText,
                    SOURCE_ONLINE_RESUME,
                    detectedAttachments != null ? List.copyOf(detectedAttachments) : List.of()
            );
        }

        public static PlatformResumeFetchResult ofError(String platform, String status, String message) {
            return new PlatformResumeFetchResult(
                    platform,
                    status,
                    message,
                    null,
                    null,
                    SOURCE_ONLINE_RESUME,
                    List.of()
            );
        }
    }
}
