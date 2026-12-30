package com.zeqi.application.backup;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * 全局一键数据备份与跨端迁徙包（T-34 / Issue #26）数据模型。
 */
public final class BackupModels {

    public static final int SUPPORTED_SCHEMA_VERSION = 1;
    public static final String MANIFEST_ENTRY = "manifest.json";
    public static final String DB_ENTRY = "db/zeqi.db";

    private BackupModels() {
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ManifestFileEntry {
        private String path;
        private long size;
        private String sha256;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class SanitizedSummary {
        private int cookiesCleared;
        private int aiKeysCleared;
        private int customHeadersCleared;
        private int configSecretsCleared;
        private int notificationSecretsCleared;
        private int proxyCredentialsStripped;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class BackupManifest {
        private int schemaVersion;
        private String appVersion;
        private String exportedAt;
        private String sourceOs;
        private String sourceRunMode;
        private boolean includeSecrets;
        private SanitizedSummary sanitizedSummary;
        @Builder.Default
        private List<ManifestFileEntry> files = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RollbackBackupSummary {
        private String fileName;
        private long sizeBytes;
        private String createdAt;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class BackupOverviewDto {
        private boolean success;
        private String appVersion;
        private String runMode;
        private String dataRootDisplay;
        private String backupDirDisplay;
        private long dbSizeBytes;
        private int resumeFileCount;
        private int bossResumeFileCount;
        private int intelImageFileCount;
        private long totalEstimatedBytes;
        private String busyReason;
        private boolean restartRequiredPending;
        @Builder.Default
        private List<RollbackBackupSummary> recentRollbackBackups = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class TableRowSummary {
        private long jobsCount;
        private long resumesCount;
        private long tracksCount;
        private long intelLogsCount;
        private long trackerCount;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RestoreInspectDto {
        private boolean success;
        private String message;
        private String inspectToken;
        private String expiresAt;
        private int schemaVersion;
        private String appVersion;
        private String currentAppVersion;
        private boolean versionCompatible;
        private String versionWarning;
        private String exportedAt;
        private String sourceOs;
        private String sourceRunMode;
        private boolean includeSecrets;
        private int fileCount;
        private long dbSizeBytes;
        private int resumeFileCount;
        private int bossResumeFileCount;
        private int intelImageFileCount;
        private long totalSizeBytes;
        private TableRowSummary tableRowSummary;
        private String busyReason;
        @Builder.Default
        private List<String> warnings = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class RestoreApplyDto {
        private boolean success;
        private String message;
        private String rollbackBackupFileName;
        private String rollbackBackupPath;
        private int restoredFilesCount;
        private String restoredVersion;
        private boolean includeSecrets;
        private boolean restartRecommended;
        private boolean rolledBack;
    }
}
