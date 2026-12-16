package com.zeqi.application.presence;

import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * 在线状态核心数据模型（纯二态：ONLINE / OFFLINE，未选择前为 UNSET 等效离线）。
 */
public final class PresenceModels {

    public static final String PLACEHOLDER_SID = "00000000-0000-4000-8000-000000000000";

    private PresenceModels() {
    }

    public enum PresenceMode {
        UNSET,
        ONLINE,
        OFFLINE;

        /** 读取数据库历史值：旧版 INVISIBLE 平滑折算为 OFFLINE。 */
        public static PresenceMode parseStored(String raw) {
            if (raw == null || raw.isBlank()) {
                return UNSET;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "ONLINE" -> ONLINE;
                case "OFFLINE", "INVISIBLE" -> OFFLINE;
                default -> UNSET;
            };
        }

        /** 解析用户显式提交的切换请求，仅接受 ONLINE 或 OFFLINE。 */
        public static PresenceMode parseUserSelection(String raw) {
            if (raw == null || raw.isBlank()) {
                throw new IllegalArgumentException("在线状态模式不能为空，仅支持 ONLINE 或 OFFLINE");
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "ONLINE" -> ONLINE;
                case "OFFLINE" -> OFFLINE;
                default -> throw new IllegalArgumentException("不支持的在线状态模式，仅支持 ONLINE 或 OFFLINE");
            };
        }
    }

    public enum SyncState {
        OFFLINE,
        NOT_CONFIGURED,
        DEV_SKIPPED,
        DISABLED_BY_MANIFEST,
        PENDING,
        OK,
        UNREACHABLE
    }

    /**
     * 唯一允许发送的 5 字段环境载荷（严格白名单、确定性 JSON 序列化，确保预览与实际报文逐字节一致）。
     */
    public record PresencePayload(String sid, String v, String os, String arch, String dist) {

        public String toWireJson() {
            return "{\"sid\":\"" + escapeJson(sid)
                    + "\",\"v\":\"" + escapeJson(v)
                    + "\",\"os\":\"" + escapeJson(os)
                    + "\",\"arch\":\"" + escapeJson(arch)
                    + "\",\"dist\":\"" + escapeJson(dist) + "\"}";
        }

        public int byteLength() {
            return toWireJson().getBytes(StandardCharsets.UTF_8).length;
        }

        private static String escapeJson(String value) {
            if (value == null) return "";
            StringBuilder sb = new StringBuilder(value.length());
            for (int i = 0; i < value.length(); i++) {
                char c = value.charAt(i);
                if (c == '"' || c == '\\') {
                    sb.append('\\').append(c);
                } else if (c >= 0x20) {
                    sb.append(c);
                }
            }
            return sb.toString();
        }
    }

    public record PresenceStatusDto(
            String mode,
            String syncState,
            Integer onlineCount,
            Integer windowMinutes,
            String endpointHost,
            String previewPayloadJson,
            int payloadBytes,
            String updatedAt,
            String lastSyncAt,
            boolean canRefresh,
            int refreshCooldownSeconds
    ) {
    }

    public record HeartbeatTransportResult(
            boolean ok,
            int statusCode,
            Integer onlineCount,
            Integer windowMinutes
    ) {
        public static HeartbeatTransportResult success(int onlineCount, int windowMinutes) {
            return new HeartbeatTransportResult(true, 200, onlineCount, windowMinutes);
        }

        public static HeartbeatTransportResult failure(int statusCode) {
            return new HeartbeatTransportResult(false, statusCode, null, null);
        }
    }
}
