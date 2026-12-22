package com.zeqi.application.update;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 择栖（ZeQi）自更新清单、本地已装组件快照、桌面壳交接票据与前端状态 DTO。
 */
public final class UpdateModels {

    public static final int SUPPORTED_SCHEMA_VERSION = 1;

    private UpdateModels() {
    }

    public enum UpdateState {
        IDLE,
        CHECKING,
        UP_TO_DATE,
        AVAILABLE,
        DOWNLOADING,
        READY_TO_APPLY,
        APPLYING,
        SCHEDULED_NEXT_BOOT,
        ERROR
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class UpdateManifest {
        private int schemaVersion;
        private String version;
        private String publishedAt;
        private String minShellVersion;
        /** 可选：macOS 包外覆层独立最低桌面壳版本（缺省时回退 minShellVersion） */
        private String minMacShellVersion;
        private String releasePageUrl;
        private String fullPackageUrl;
        /** 可选：经 Ed25519 验签的在线状态远端采集端点热覆写（仅接受 https://） */
        private String presenceEndpoint;
        /** 可选：经 Ed25519 验签的在线状态紧急熔断开关（false 时静默停发） */
        private Boolean presenceEnabled;
        @Builder.Default
        private List<String> highlights = new ArrayList<>();
        @Builder.Default
        private List<String> mirrors = new ArrayList<>();
        @Builder.Default
        private Map<String, ManifestComponent> components = new LinkedHashMap<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class ManifestComponent {
        private String version;
        /** file | zip-dir | zip-files | zip-bundle | shell-exe */
        private String kind;
        /** 相对便携根目录的安全白名单路径 */
        private String target;
        /** GitHub Release 资产文件名 */
        private String asset;
        /** 可选显式完整 URL（未变动组件可指向历史 Release 资产，避免重复上传） */
        private String url;
        /** kind=zip-files 或 zip-bundle 时生效：允许解压的白名单目标 */
        @Builder.Default
        private List<String> allowedEntries = new ArrayList<>();
        private long size;
        private String sha256;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class InstalledManifest {
        private int schemaVersion;
        private String version;
        private String shellVersion;
        private String updatedAt;
        @Builder.Default
        private Map<String, InstalledComponent> components = new LinkedHashMap<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class InstalledComponent {
        private String version;
        private String sha256;
        private long size;
        private long lastModifiedMillis;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class PendingUpdateDescriptor {
        private int schemaVersion;
        private String fromVersion;
        private String targetVersion;
        private String createdAt;
        /** NOW | NEXT_BOOT */
        private String mode;
        private String manifestBase64;
        private String signatureBase64;
        private String dbBackupPath;
        private String databasePath;
        @Builder.Default
        private List<StagedComponent> components = new ArrayList<>();
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class StagedComponent {
        private String id;
        private String kind;
        private String target;
        /** 相对 dataRoot 的安全路径，如 .updater/staging/1.4.1/zeqi-app-v1.4.1.jar */
        private String stagedRelativePath;
        @Builder.Default
        private List<String> allowedEntries = new ArrayList<>();
        private String sha256;
        private long size;
        private String version;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class LastUpdateOutcome {
        /** SUCCESS | ROLLED_BACK | ERROR */
        private String status;
        private String fromVersion;
        private String targetVersion;
        private String message;
        private String timestamp;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class ComponentDiffItem {
        private String id;
        private String label;
        private String kind;
        private String target;
        private String fromVersion;
        private String toVersion;
        private long size;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    public static class UpdateStatusDto {
        private String state;
        /** 当前运行模式是否支持一键自动热更（Windows 便携或 macOS 包外覆层） */
        private boolean autoApplySupported;
        /** 当前更新模式（portable / overlay / manual） */
        private String updateMode;
        private String runMode;
        /** 当前运行系统大类（win / mac / linux / other） */
        private String platformOs;
        /** 当前 CPU 架构（x64 / arm64 / other） */
        private String platformArch;
        private String currentVersion;
        private String shellVersion;
        private String latestVersion;
        private boolean updateAvailable;
        private boolean shellUpgradeRequired;
        private boolean shellUpgradeOptional;
        private String minShellVersion;
        /** 可选：macOS 包外覆层独立最低桌面壳版本（缺省时回退 minShellVersion） */
        private String minMacShellVersion;
        private String publishedAt;
        private String releasePageUrl;
        private String fullPackageUrl;
        /** 按当前平台推荐的手工/引导下载直链（如 Apple 芯片 Mac 直链 .dmg） */
        private String recommendedDownloadUrl;
        /** 配套按钮文案 */
        private String recommendedDownloadLabel;
        /** 可选：经 Ed25519 验签的在线状态远端采集端点热覆写（仅接受 https://） */
        private String presenceEndpoint;
        /** 可选：经 Ed25519 验签的在线状态紧急熔断开关（false 时静默停发） */
        private Boolean presenceEnabled;
        @Builder.Default
        private List<String> highlights = new ArrayList<>();
        @Builder.Default
        private List<ComponentDiffItem> changedComponents = new ArrayList<>();
        private long totalDownloadBytes;
        private long downloadedBytes;
        private int progressPercent;
        private String currentFile;
        private String checkedAt;
        private String errorMessage;
        private String busyReason;
        private boolean autoCheckEnabled;
        private boolean autoCheckConfigurable;
        private long revision;
        private long serverStartedAt;
        private LastUpdateOutcome lastOutcome;
    }

    /**
     * 语义化版本比较（支持可选 v 前缀与预发布后缀，例如 1.4.0-rc1 < 1.4.0 < 1.4.1 < 1.10.0）。
     */
    public static int compareVersions(String rawA, String rawB) {
        String[] a = precedenceParts(rawA);
        String[] b = precedenceParts(rawB);
        int coreOrder = compareIdentifiers(a[0], b[0], true);
        if (coreOrder != 0) return coreOrder;
        if (a.length == 1 || b.length == 1) return Integer.compare(b.length, a.length);
        return compareIdentifiers(a[1], b[1], false);
    }

    public static boolean isValidVersion(String raw) {
        if (raw == null || raw.isBlank() || raw.trim().matches("[vV]")) return false;
        String[] version = normalizeVersion(raw).split("\\+", 2);
        String[] parts = precedenceParts(raw);
        String[] core = parts[0].split("\\.", -1);
        if (core.length != 3) return false;
        for (String id : core) {
            if (!id.matches("0|[1-9][0-9]*")) return false;
        }
        if (parts.length > 1 && !validIdentifiers(parts[1], true)) return false;
        return version.length == 1 || validIdentifiers(version[1], false);
    }

    private static String[] precedenceParts(String version) {
        return normalizeVersion(version).split("\\+", 2)[0].split("-", 2);
    }

    private static boolean validIdentifiers(String value, boolean prerelease) {
        for (String id : value.split("\\.", -1)) {
            if (!id.matches("[0-9A-Za-z-]+")
                    || (prerelease && numeric(id) && id.length() > 1 && id.startsWith("0"))) return false;
        }
        return true;
    }

    private static int compareIdentifiers(String left, String right, boolean core) {
        String[] a = left.split("\\.");
        String[] b = right.split("\\.");
        for (int i = 0; i < Math.min(a.length, b.length); i++) {
            boolean numericA = numeric(a[i]);
            boolean numericB = numeric(b[i]);
            int order;
            if (core || (numericA && numericB)) {
                order = Integer.compare(a[i].length(), b[i].length());
                if (order == 0) order = a[i].compareTo(b[i]);
            } else if (numericA != numericB) {
                order = numericA ? -1 : 1;
            } else {
                order = a[i].compareTo(b[i]);
            }
            if (order != 0) return order;
        }
        return Integer.compare(a.length, b.length);
    }

    private static boolean numeric(String token) {
        return token.matches("[0-9]+");
    }

    public static String normalizeVersion(String raw) {
        if (raw == null) {
            return "0.0.0";
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("v") || trimmed.startsWith("V")) {
            trimmed = trimmed.substring(1).trim();
        }
        return trimmed.isEmpty() ? "0.0.0" : trimmed;
    }

    public static String formatTag(String version) {
        return "v" + normalizeVersion(version);
    }

    public static String componentDisplayLabel(String id) {
        if (id == null) return "系统组件";
        return switch (id.toLowerCase(Locale.ROOT)) {
            case "bundle" -> "应用增量更新包（程序、模板与驱动）";
            case "app" -> "核心应用（前端与后端）";
            case "template" -> "空白模板数据库";
            case "legal" -> "许可与合规声明";
            case "patchright" -> "浏览器采集驱动";
            case "jre" -> "Java 21 运行时";
            case "node" -> "Node 运行时";
            case "shell" -> "Windows 桌面外壳";
            default -> id;
        };
    }

}
