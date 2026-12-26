package com.zeqi.application.mcp;

import com.fasterxml.jackson.core.type.TypeReference;
import com.zeqi.application.scoring.dto.M3DecisionModels;
import com.zeqi.application.scoring.dto.Phase3Models;
import com.zeqi.application.toolfacade.ToolExecutionContext;
import com.zeqi.application.toolfacade.ToolRiskLevel;
import com.zeqi.application.toolfacade.ZeQiToolFacade;
import com.zeqi.application.toolfacade.ZeQiToolModels;
import jakarta.annotation.PostConstruct;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Service;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;

/**
 * 纯 Java 零依赖 MCP Streamable HTTP（JSON-RPC 2.0）协议处理器。
 */
@Slf4j
@Service
public class McpProtocolHandler {

    public static final String DEFAULT_PROTOCOL_VERSION = "2025-06-18";
    private static final List<String> SUPPORTED_PROTOCOL_VERSIONS = List.of(
            "2025-11-25",
            "2025-06-18",
            "2025-03-26",
            "2024-11-05"
    );

    private static final String SERVER_INSTRUCTIONS =
            "择栖（ZeQi）本地求职情报 MCP 服务（查 · 择 · 研）："
                    + "优先使用 zeqi_list_jobs 获取跨平台复合句柄 job_ref（如 boss:<jobKey>），再传给 zeqi_get_job_detail / zeqi_save_job_intel / zeqi_save_resume_advice；"
                    + "zeqi_get_resume 永远返回脱敏简历快照，严禁虚构简历经历或量化数字；本服务永久不提供自动打招呼或自动投递能力。";

    private final McpConfigStore configStore;
    private final McpSessionRegistry sessionRegistry;
    private final McpAuditRingBuffer auditRingBuffer;
    private final McpToolCatalog toolCatalog;
    private final ZeQiToolFacade toolFacade;
    private final String appVersion;

    public McpProtocolHandler(
            McpConfigStore configStore,
            McpSessionRegistry sessionRegistry,
            McpAuditRingBuffer auditRingBuffer,
            McpToolCatalog toolCatalog,
            ZeQiToolFacade toolFacade,
            String fallbackVersion
    ) {
        this(configStore, sessionRegistry, auditRingBuffer, toolCatalog, toolFacade, null, fallbackVersion);
    }

    @Autowired
    public McpProtocolHandler(
            McpConfigStore configStore,
            McpSessionRegistry sessionRegistry,
            McpAuditRingBuffer auditRingBuffer,
            McpToolCatalog toolCatalog,
            ZeQiToolFacade toolFacade,
            ObjectProvider<BuildProperties> buildPropertiesProvider,
            @Value("${spring.info.app.version:1.2.9-beta.1}") String fallbackVersion
    ) {
        this.configStore = configStore;
        this.sessionRegistry = sessionRegistry;
        this.auditRingBuffer = auditRingBuffer;
        this.toolCatalog = toolCatalog;
        this.toolFacade = toolFacade;
        this.appVersion = resolveVersion(buildPropertiesProvider, fallbackVersion);
    }

    private static String resolveVersion(ObjectProvider<BuildProperties> provider, String fallback) {
        BuildProperties bp = provider != null ? provider.getIfAvailable() : null;
        if (bp != null && bp.getVersion() != null && !bp.getVersion().isBlank()) {
            return bp.getVersion().trim();
        }
        return fallback != null && !fallback.isBlank() ? fallback.trim() : "0.0.0";
    }

    @PostConstruct
    public void wireRateLimiter() {
        if (toolFacade != null && configStore != null) {
            toolFacade.setLiveExploreRateLimiter(configStore::acquireLiveExplorePermit);
        }
    }

    public record HandleResult(
            boolean notification,
            Map<String, Object> responseBody,
            String sessionId,
            String protocolVersion
    ) {}

    public HandleResult handle(
            Map<String, Object> rpcRequest,
            String incomingSessionId,
            String incomingProtocolVersion
    ) {
        long startNs = System.nanoTime();
        Object id = rpcRequest.get("id");
        boolean isNotification = !rpcRequest.containsKey("id") || id == null;
        String jsonrpc = asString(rpcRequest.get("jsonrpc"));
        String method = asString(rpcRequest.get("method"));

        if (!"2.0".equals(jsonrpc) || method == null || method.isBlank()) {
            return new HandleResult(
                    false,
                    errorResponse(id, -32600, "Invalid JSON-RPC 2.0 request"),
                    incomingSessionId,
                    resolveProtocol(incomingProtocolVersion)
            );
        }

        if (method.startsWith("notifications/")) {
            auditRingBuffer.record(incomingSessionId, method, null, null, true, elapsedMs(startNs), "OK", List.of(), null);
            return new HandleResult(true, null, incomingSessionId, resolveProtocol(incomingProtocolVersion));
        }

        Map<String, Object> params = asMap(rpcRequest.get("params"));

        return switch (method) {
            case "initialize" -> handleInitialize(id, params, startNs);
            case "ping" -> new HandleResult(
                    false,
                    okResponse(id, Map.of()),
                    incomingSessionId,
                    resolveProtocol(incomingProtocolVersion)
            );
            case "tools/list" -> handleToolsList(id, incomingSessionId, incomingProtocolVersion, startNs);
            case "tools/call" -> handleToolsCall(id, params, incomingSessionId, incomingProtocolVersion, startNs);
            case "prompts/list" -> handlePromptsList(id, incomingSessionId, incomingProtocolVersion, startNs);
            case "prompts/get" -> handlePromptsGet(id, params, incomingSessionId, incomingProtocolVersion, startNs);
            default -> {
                if (isNotification) {
                    yield new HandleResult(true, null, incomingSessionId, resolveProtocol(incomingProtocolVersion));
                }
                auditRingBuffer.record(incomingSessionId, method, null, null, true, elapsedMs(startNs), "ERROR", List.of(), "METHOD_NOT_FOUND");
                yield new HandleResult(
                        false,
                        errorResponse(id, -32601, "Method not found: " + method),
                        incomingSessionId,
                        resolveProtocol(incomingProtocolVersion)
                );
            }
        };
    }

    private HandleResult handleInitialize(Object id, Map<String, Object> params, long startNs) {
        String requested = asString(params.get("protocolVersion"));
        String negotiated = negotiateProtocolVersion(requested);
        Map<String, Object> clientInfo = asMap(params.get("clientInfo"));
        String clientName = asString(clientInfo.get("name"));
        String clientVersion = asString(clientInfo.get("version"));
        McpSessionRegistry.McpSession session = sessionRegistry.create(negotiated, clientName, clientVersion);

        Map<String, Object> capabilities = new LinkedHashMap<>();
        capabilities.put("tools", Map.of("listChanged", true));
        capabilities.put("prompts", Map.of("listChanged", false));

        Map<String, Object> serverInfo = new LinkedHashMap<>();
        serverInfo.put("name", "zeqi-mcp-server");
        serverInfo.put("title", "择栖（ZeQi）本地求职情报 MCP");
        serverInfo.put("version", appVersion);

        Map<String, Object> result = new LinkedHashMap<>();
        result.put("protocolVersion", negotiated);
        result.put("capabilities", capabilities);
        result.put("serverInfo", serverInfo);
        result.put("instructions", SERVER_INSTRUCTIONS);

        auditRingBuffer.record(session.id(), "initialize", null, null, true, elapsedMs(startNs), "OK",
                clientName != null ? List.of("client:" + clientName) : List.of(), null);
        return new HandleResult(false, okResponse(id, result), session.id(), negotiated);
    }

    private HandleResult handleToolsList(Object id, String sessionId, String protocolVersion, long startNs) {
        McpConfigStore.McpServerConfig cfg = configStore.snapshot();
        List<Map<String, Object>> listed = toolCatalog.listMcpTools(cfg.isAllowWriteTools());
        auditRingBuffer.record(sessionId, "tools/list", null, ToolRiskLevel.L0_READ_ONLY, true, elapsedMs(startNs), "OK", List.of(), null);
        return new HandleResult(false, okResponse(id, Map.of("tools", listed)), sessionId, resolveProtocol(protocolVersion));
    }

    private HandleResult handleToolsCall(
            Object id,
            Map<String, Object> params,
            String sessionId,
            String protocolVersion,
            long startNs
    ) {
        String toolName = asString(params.get("name"));
        Object rawArguments = params.get("arguments");
        String resolvedProtocol = resolveProtocol(protocolVersion);
        if (rawArguments != null && !(rawArguments instanceof Map<?, ?>)) {
            return new HandleResult(false, errorResponse(id, -32602, "Invalid parameter: arguments must be an object"), sessionId, resolvedProtocol);
        }
        Map<String, Object> arguments = asMap(rawArguments);

        if (toolName == null || toolName.isBlank()) {
            return new HandleResult(false, errorResponse(id, -32602, "Missing required parameter: name"), sessionId, resolvedProtocol);
        }

        Optional<McpToolCatalog.ToolDefinition> defOpt = toolCatalog.findTool(toolName);
        if (defOpt.isEmpty()) {
            auditRingBuffer.record(sessionId, "tools/call", toolName, null, true, elapsedMs(startNs), "DENIED", arguments.keySet(), "UNKNOWN_TOOL");
            return new HandleResult(false, errorResponse(id, -32602, "Unknown or forbidden MCP tool: " + toolName), sessionId, resolvedProtocol);
        }

        McpToolCatalog.ToolDefinition def = defOpt.get();
        McpConfigStore.McpServerConfig cfg = configStore.snapshot();
        ToolExecutionContext ctx = new ToolExecutionContext(
                ToolExecutionContext.CallerChannel.MCP,
                cfg.isAllowWriteTools(),
                cfg.isSanitizeNotesOutput()
        );
        boolean effectiveSanitized = ZeQiToolFacade.TOOL_GET_RESUME.equals(toolName) || cfg.isSanitizeNotesOutput();

        // 运行时二次硬校验：L0 模式下拒绝一切 L1 工具调用
        if (def.riskLevel() != ToolRiskLevel.L0_READ_ONLY && !cfg.isAllowWriteTools()) {
            String msg = "当前 MCP 处于「仅本地只读」模式，已拒绝调用 " + toolName
                    + "。如需使用请在择栖「设置 → 连接外部 AI 助手（MCP）」开启「允许控量探索与决策回写」。";
            auditRingBuffer.record(sessionId, "tools/call", toolName, def.riskLevel(), effectiveSanitized, elapsedMs(startNs), "DENIED", arguments.keySet(), "WRITE_DISABLED");
            return new HandleResult(false, okResponse(id, toolErrorPayload(msg)), sessionId, resolvedProtocol);
        }

        try {
            Map<String, Object> payload = dispatchTool(toolName, arguments, ctx);
            ZeQiToolModels.ToolCallOutcome outcome = ZeQiToolModels.serializeWithBudget(payload);
            Map<String, Object> toolResult = new LinkedHashMap<>();
            toolResult.put("content", List.of(Map.of("type", "text", "text", outcome.text())));
            if (supportsStructuredContent(resolvedProtocol)) {
                toolResult.put("structuredContent", outcome.structured());
            }
            toolResult.put("isError", false);

            auditRingBuffer.record(sessionId, "tools/call", toolName, def.riskLevel(), effectiveSanitized, elapsedMs(startNs), "OK", arguments.keySet(), null);
            return new HandleResult(false, okResponse(id, toolResult), sessionId, resolvedProtocol);
        } catch (ToolExecutionContext.ToolPermissionDeniedException e) {
            auditRingBuffer.record(sessionId, "tools/call", toolName, def.riskLevel(), effectiveSanitized, elapsedMs(startNs), "DENIED", arguments.keySet(), e.getMessage());
            return new HandleResult(false, okResponse(id, toolErrorPayload(e.getMessage())), sessionId, resolvedProtocol);
        } catch (IllegalArgumentException | IllegalStateException e) {
            auditRingBuffer.record(sessionId, "tools/call", toolName, def.riskLevel(), effectiveSanitized, elapsedMs(startNs), "ERROR", arguments.keySet(), e.getMessage());
            return new HandleResult(false, okResponse(id, toolErrorPayload(e.getMessage())), sessionId, resolvedProtocol);
        } catch (Exception e) {
            log.warn("MCP 工具执行异常: tool={}, err={}", toolName, e.getMessage(), e);
            auditRingBuffer.record(sessionId, "tools/call", toolName, def.riskLevel(), effectiveSanitized, elapsedMs(startNs), "ERROR", arguments.keySet(), e.getClass().getSimpleName());
            return new HandleResult(false, okResponse(id, toolErrorPayload("工具执行失败：" + e.getMessage())), sessionId, resolvedProtocol);
        }
    }

    private Map<String, Object> dispatchTool(String toolName, Map<String, Object> args, ToolExecutionContext ctx) {
        return switch (toolName) {
            case ZeQiToolFacade.TOOL_MARKET_INSIGHTS -> toolFacade.marketInsights(
                    asStrictString(args.get("city"), "city"),
                    asStrictString(args.get("track_or_keyword"), "track_or_keyword"),
                    asStrictString(args.get("platform"), "platform")
            );
            case ZeQiToolFacade.TOOL_LIST_TRACKS -> toolFacade.listTracks(
                    Boolean.TRUE.equals(asStrictBoolean(args.get("include_disabled"), "include_disabled"))
            );
            case ZeQiToolFacade.TOOL_LIST_JOBS -> toolFacade.listJobs(
                    asStrictLong(args.get("track_id"), "track_id"),
                    asStrictString(args.get("platform"), "platform"),
                    asStrictString(args.get("min_grade"), "min_grade"),
                    asStrictString(args.get("status"), "status"),
                    asStrictString(args.get("keyword"), "keyword"),
                    asStrictString(args.get("company"), "company"),
                    asStrictString(args.get("sort_by"), "sort_by"),
                    asStrictInteger(args.get("limit"), "limit"),
                    asStrictInteger(args.get("offset"), "offset")
            );
            case ZeQiToolFacade.TOOL_GET_JOB_DETAIL -> toolFacade.getJobDetail(
                    asStrictString(args.get("job_ref"), "job_ref"),
                    asStrictString(args.get("platform"), "platform"),
                    asStrictLong(args.get("job_id"), "job_id"),
                    asStrictString(args.get("job_key"), "job_key"),
                    asStrictLong(args.get("track_id"), "track_id"),
                    ctx
            );
            case ZeQiToolFacade.TOOL_GET_RESUME -> toolFacade.getResume(
                    asStrictLong(args.get("track_id"), "track_id")
            );
            case ZeQiToolFacade.TOOL_GET_DAILY_STATUS -> toolFacade.getDailyStatus(
                    asStrictInteger(args.get("silent_days"), "silent_days"),
                    asStrictInteger(args.get("limit"), "limit"),
                    ctx
            );
            case ZeQiToolFacade.TOOL_EXPLORE_JOBS -> {
                rejectExploreBypassArgs(args);
                yield toolFacade.exploreJobs(
                        asStrictString(args.get("city"), "city"),
                        asStrictString(args.get("keyword"), "keyword"),
                        asStrictString(args.get("company"), "company"),
                        asStrictStringList(args.get("platforms"), "platforms"),
                        asStrictBoolean(args.get("live"), "live"),
                        asStrictLong(args.get("track_id"), "track_id"),
                        ctx
                );
            }
            case ZeQiToolFacade.TOOL_SAVE_JOB_INTEL -> toolFacade.saveJobIntel(
                    asStrictString(args.get("job_ref"), "job_ref"),
                    asStrictString(args.get("platform"), "platform"),
                    asStrictLong(args.get("job_id"), "job_id"),
                    asStrictString(args.get("job_key"), "job_key"),
                    asStrictString(args.get("source_type"), "source_type"),
                    asStrictString(args.get("title"), "title"),
                    asStrictString(args.get("content"), "content"),
                    convertValue(args.get("structured_facts"), M3DecisionModels.StructuredIntelFactsDto.class),
                    asStrictString(args.get("company_note"), "company_note"),
                    asStrictBoolean(args.get("trigger_reeval"), "trigger_reeval"),
                    asStrictLong(args.get("track_id"), "track_id"),
                    ctx
            );
            case ZeQiToolFacade.TOOL_SAVE_RESUME_ADVICE -> toolFacade.saveResumeAdvice(
                    asStrictString(args.get("job_ref"), "job_ref"),
                    asStrictString(args.get("platform"), "platform"),
                    asStrictLong(args.get("job_id"), "job_id"),
                    asStrictString(args.get("job_key"), "job_key"),
                    asStrictLong(args.get("track_id"), "track_id"),
                    asStrictLong(args.get("parent_resume_id"), "parent_resume_id"),
                    asStrictString(args.get("positioning_summary"), "positioning_summary"),
                    asStrictString(args.get("tailored_summary"), "tailored_summary"),
                    convertList(args.get("keyword_alignments"), new TypeReference<List<Phase3Models.ResumeKeywordAlignmentDto>>() {}),
                    convertList(args.get("rewrite_items"), new TypeReference<List<Phase3Models.ResumeRewriteItemDto>>() {}),
                    asStrictStringList(args.get("section_order_tips"), "section_order_tips"),
                    asStrictStringList(args.get("trim_suggestions"), "trim_suggestions"),
                    asStrictString(args.get("tailored_greeting"), "tailored_greeting"),
                    asStrictString(args.get("tailored_markdown"), "tailored_markdown"),
                    ctx
            );
            default -> throw new IllegalArgumentException("不支持的 MCP 工具：" + toolName);
        };
    }

    private static void rejectExploreBypassArgs(Map<String, Object> args) {
        if (args == null || args.isEmpty()) return;
        Set<String> allowed = Set.of("city", "keyword", "company", "platforms", "live", "track_id");
        for (String key : args.keySet()) {
            if (!allowed.contains(key)) {
                throw new IllegalArgumentException(
                        "zeqi_explore_jobs 不允许传入未授权参数「" + key + "」（严禁绕过平台风控与抓取限额）");
            }
        }
    }

    private HandleResult handlePromptsList(Object id, String sessionId, String protocolVersion, long startNs) {
        auditRingBuffer.record(sessionId, "prompts/list", null, ToolRiskLevel.L0_READ_ONLY, true, elapsedMs(startNs), "OK", List.of(), null);
        return new HandleResult(
                false,
                okResponse(id, Map.of("prompts", toolCatalog.listMcpPrompts())),
                sessionId,
                resolveProtocol(protocolVersion)
        );
    }

    private HandleResult handlePromptsGet(
            Object id,
            Map<String, Object> params,
            String sessionId,
            String protocolVersion,
            long startNs
    ) {
        String name = asString(params.get("name"));
        Map<String, Object> args = asMap(params.get("arguments"));
        String resolved = resolveProtocol(protocolVersion);
        if (name == null || name.isBlank()) {
            return new HandleResult(false, errorResponse(id, -32602, "Missing required parameter: name"), sessionId, resolved);
        }
        try {
            Map<String, Object> rendered = toolCatalog.renderPrompt(name, args);
            auditRingBuffer.record(sessionId, "prompts/get", name, ToolRiskLevel.L0_READ_ONLY, true, elapsedMs(startNs), "OK", args.keySet(), null);
            return new HandleResult(false, okResponse(id, rendered), sessionId, resolved);
        } catch (IllegalArgumentException e) {
            auditRingBuffer.record(sessionId, "prompts/get", name, ToolRiskLevel.L0_READ_ONLY, true, elapsedMs(startNs), "ERROR", args.keySet(), e.getMessage());
            return new HandleResult(false, errorResponse(id, -32602, e.getMessage()), sessionId, resolved);
        }
    }

    private static String negotiateProtocolVersion(String requested) {
        if (requested != null && SUPPORTED_PROTOCOL_VERSIONS.contains(requested.trim())) {
            return requested.trim();
        }
        return DEFAULT_PROTOCOL_VERSION;
    }

    private static String resolveProtocol(String incoming) {
        if (incoming != null && SUPPORTED_PROTOCOL_VERSIONS.contains(incoming.trim())) {
            return incoming.trim();
        }
        return DEFAULT_PROTOCOL_VERSION;
    }

    private static boolean supportsStructuredContent(String protocolVersion) {
        return "2025-06-18".equals(protocolVersion) || "2025-11-25".equals(protocolVersion);
    }

    private static Map<String, Object> okResponse(Object id, Object result) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("result", result);
        return m;
    }

    private static Map<String, Object> errorResponse(Object id, int code, String message) {
        Map<String, Object> err = new LinkedHashMap<>();
        err.put("code", code);
        err.put("message", message);
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("jsonrpc", "2.0");
        m.put("id", id);
        m.put("error", err);
        return m;
    }

    private static Map<String, Object> toolErrorPayload(String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("content", List.of(Map.of("type", "text", "text", message != null ? message : "执行失败")));
        m.put("isError", true);
        return m;
    }

    private static long elapsedMs(long startNs) {
        return (System.nanoTime() - startNs) / 1_000_000L;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object obj) {
        if (obj instanceof Map<?, ?> raw) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                if (entry.getKey() != null) {
                    copy.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            return copy;
        }
        return new LinkedHashMap<>();
    }

    private static String asString(Object obj) {
        if (obj == null) return null;
        return String.valueOf(obj);
    }

    private static String asStrictString(Object obj, String field) {
        if (obj == null) return null;
        if (obj instanceof String s) return s;
        throw new IllegalArgumentException("参数「" + field + "」必须为字符串");
    }

    private static Long asStrictLong(Object obj, String field) {
        if (obj == null) return null;
        if (obj instanceof Byte || obj instanceof Short || obj instanceof Integer || obj instanceof Long) {
            return ((Number) obj).longValue();
        }
        if (obj instanceof BigInteger bi) {
            try {
                return bi.longValueExact();
            } catch (ArithmeticException e) {
                throw new IllegalArgumentException("参数「" + field + "」超出整数范围：" + obj);
            }
        }
        if (obj instanceof BigDecimal bd) {
            if (bd.stripTrailingZeros().scale() > 0) {
                throw new IllegalArgumentException("参数「" + field + "」必须为整数，不能传入小数：" + obj);
            }
            try {
                return bd.longValueExact();
            } catch (ArithmeticException e) {
                throw new IllegalArgumentException("参数「" + field + "」超出整数范围：" + obj);
            }
        }
        if (obj instanceof Number n) {
            double d = n.doubleValue();
            if (!Double.isFinite(d)) {
                throw new IllegalArgumentException("参数「" + field + "」必须为有效整数：" + obj);
            }
            BigDecimal bd = BigDecimal.valueOf(d);
            if (bd.stripTrailingZeros().scale() > 0) {
                throw new IllegalArgumentException("参数「" + field + "」必须为整数，不能传入小数：" + obj);
            }
            try {
                return bd.longValueExact();
            } catch (ArithmeticException e) {
                throw new IllegalArgumentException("参数「" + field + "」超出整数范围：" + obj);
            }
        }
        if (obj instanceof String s) {
            String trimmed = s.trim();
            if (trimmed.isEmpty() || !trimmed.matches("[+-]?\\d+")) {
                throw new IllegalArgumentException("参数「" + field + "」必须为整数：" + obj);
            }
            try {
                return Long.parseLong(trimmed);
            } catch (NumberFormatException e) {
                throw new IllegalArgumentException("参数「" + field + "」超出整数范围：" + obj);
            }
        }
        throw new IllegalArgumentException("参数「" + field + "」必须为整数");
    }

    private static Integer asStrictInteger(Object obj, String field) {
        Long value = asStrictLong(obj, field);
        if (value == null) return null;
        if (value < Integer.MIN_VALUE || value > Integer.MAX_VALUE) {
            throw new IllegalArgumentException("参数「" + field + "」超出 32 位整数范围：" + value);
        }
        return value.intValue();
    }

    private static Boolean asStrictBoolean(Object obj, String field) {
        if (obj == null) return null;
        if (obj instanceof Boolean b) return b;
        if (obj instanceof String s) {
            String trimmed = s.trim().toLowerCase(Locale.ROOT);
            if ("true".equals(trimmed)) return true;
            if ("false".equals(trimmed)) return false;
            throw new IllegalArgumentException("参数「" + field + "」必须为布尔值（true/false）：" + obj);
        }
        throw new IllegalArgumentException("参数「" + field + "」必须为布尔值（true/false）");
    }

    private static List<String> asStrictStringList(Object obj, String field) {
        if (obj == null) return null;
        if (!(obj instanceof List<?> list)) {
            throw new IllegalArgumentException("参数「" + field + "」必须为字符串数组");
        }
        List<String> out = new ArrayList<>();
        for (Object item : list) {
            if (item == null) continue;
            if (!(item instanceof String s)) {
                throw new IllegalArgumentException("参数「" + field + "」的数组元素必须为字符串");
            }
            if (!s.isBlank()) {
                out.add(s.trim());
            }
        }
        return out;
    }

    private static <T> T convertValue(Object raw, Class<T> type) {
        if (raw == null) return null;
        try {
            return ZeQiToolModels.JSON.convertValue(raw, type);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("参数格式不符合预期：" + e.getMessage());
        }
    }

    private static <T> T convertList(Object raw, TypeReference<T> ref) {
        if (raw == null) return null;
        try {
            return ZeQiToolModels.JSON.convertValue(raw, ref);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("列表参数格式不符合预期：" + e.getMessage());
        }
    }
}
