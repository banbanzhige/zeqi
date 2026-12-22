package com.zeqi.application.toolfacade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;

import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 共享意图工具序列化、载荷体积护栏与通用辅助工具。
 */
public final class ZeQiToolModels {

    /** 单次工具响应默认 UTF-8 字节硬上限（防海量 JD 撑爆外部客户端上下文） */
    public static final int MAX_TOOL_TEXT_BYTES = 32 * 1024;
    public static final int DEFAULT_JOB_LIST_LIMIT = 20;
    public static final int MAX_JOB_LIST_LIMIT = 50;
    public static final int DEFAULT_DAILY_LIST_LIMIT = 15;
    public static final int MAX_DAILY_LIST_LIMIT = 30;
    public static final int MAX_INTEL_CONTENT_CHARS = 3000;
    public static final int MAX_JD_DETAIL_CHARS = 6000;

    public static final ObjectMapper JSON = new ObjectMapper()
            .registerModule(new JavaTimeModule())
            .disable(SerializationFeature.WRITE_DATES_AS_TIMESTAMPS);

    private ZeQiToolModels() {}

    public record ToolCallOutcome(
            Map<String, Object> structured,
            String text,
            boolean truncated
    ) {}

    public static ToolCallOutcome serializeWithBudget(Map<String, Object> payload) {
        Map<String, Object> safePayload = payload != null ? new LinkedHashMap<>(payload) : new LinkedHashMap<>();
        try {
            String raw = JSON.writeValueAsString(safePayload);
            byte[] bytes = raw.getBytes(StandardCharsets.UTF_8);
            if (bytes.length <= MAX_TOOL_TEXT_BYTES) {
                return new ToolCallOutcome(safePayload, raw, false);
            }
            // 对最终再次 JSON 转义后的总 UTF-8 字节做二分收敛，硬保证最终输出严格 <= MAX_TOOL_TEXT_BYTES
            int lo = 0;
            int hi = raw.length();
            Map<String, Object> bestEnvelope = buildTruncatedEnvelope(bytes.length, "");
            String bestText = JSON.writeValueAsString(bestEnvelope);
            while (lo <= hi) {
                int mid = (lo + hi) >>> 1;
                // 避免拆断 UTF-16 代理对（如扩展汉字或特殊符号）
                int cut = adjustSurrogateBoundary(raw, mid);
                String candidatePreview = raw.substring(0, cut);
                Map<String, Object> env = buildTruncatedEnvelope(bytes.length, candidatePreview);
                String serialized = JSON.writeValueAsString(env);
                if (serialized.getBytes(StandardCharsets.UTF_8).length <= MAX_TOOL_TEXT_BYTES) {
                    bestEnvelope = env;
                    bestText = serialized;
                    lo = mid + 1;
                } else {
                    hi = mid - 1;
                }
            }
            return new ToolCallOutcome(bestEnvelope, bestText, true);
        } catch (Exception e) {
            Map<String, Object> fallback = Map.of("error", "结果序列化失败: " + e.getMessage());
            return new ToolCallOutcome(fallback, "{\"error\":\"结果序列化失败\"}", false);
        }
    }

    private static Map<String, Object> buildTruncatedEnvelope(int originalBytes, String preview) {
        Map<String, Object> truncatedEnvelope = new LinkedHashMap<>();
        truncatedEnvelope.put("truncated", true);
        truncatedEnvelope.put("originalBytes", originalBytes);
        truncatedEnvelope.put("maxBytes", MAX_TOOL_TEXT_BYTES);
        truncatedEnvelope.put("hint", "返回数据超过 32KB 上限已截断，请缩小 limit 或补充筛选条件（如 platform / track_id / min_grade）");
        truncatedEnvelope.put("preview", preview);
        return truncatedEnvelope;
    }

    private static int adjustSurrogateBoundary(String s, int index) {
        if (index <= 0 || index >= s.length()) return Math.max(0, Math.min(index, s.length()));
        if (Character.isLowSurrogate(s.charAt(index)) && Character.isHighSurrogate(s.charAt(index - 1))) {
            return index - 1;
        }
        return index;
    }

    public static String truncateChars(String raw, int maxChars) {
        if (raw == null) return "";
        if (raw.length() <= maxChars) return raw;
        return raw.substring(0, Math.max(0, maxChars)) + "\n...（已按长度上限截断，原长 " + raw.length() + " 字）";
    }

    public static int clamp(Integer raw, int defaultVal, int min, int max) {
        if (raw == null) return defaultVal;
        return Math.max(min, Math.min(max, raw));
    }

    public static String trimToNull(String raw) {
        if (raw == null) return null;
        String t = raw.trim();
        return t.isEmpty() ? null : t;
    }
}
