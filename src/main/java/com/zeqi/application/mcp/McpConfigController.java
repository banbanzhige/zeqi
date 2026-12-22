package com.zeqi.application.mcp;

import com.zeqi.application.security.LocalAccessGuard;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 本地 MCP Server 前端管理接口（{@code /api/mcp/config/**}）。
 * <p>
 * 始终受 {@link com.zeqi.application.security.AccessAuthFilter}（开启密码锁时强制 Session Cookie + CSRF 头）
 * 与 {@link LocalAccessGuard#requireLocalAccess} 保护，严禁经由 MCP Bearer Token 直接访问。
 */
@RestController
@RequestMapping("/api/mcp/config")
@RequiredArgsConstructor
public class McpConfigController {

    private static final String GUARD_MESSAGE = "出于安全考虑，MCP 服务配置仅允许本机或已通过访问密码锁解锁的会话管理";

    private final McpConfigStore configStore;
    private final McpSessionRegistry sessionRegistry;
    private final McpAuditRingBuffer auditRingBuffer;
    private final McpToolCatalog toolCatalog;

    @GetMapping
    public ResponseEntity<Map<String, Object>> getConfig(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, GUARD_MESSAGE);
        return ResponseEntity.ok(buildView(configStore.snapshot(), null));
    }

    @PutMapping
    public ResponseEntity<Map<String, Object>> updateConfig(
            HttpServletRequest request,
            @RequestBody McpConfigStore.UpdateConfigRequest body
    ) {
        LocalAccessGuard.requireLocalAccess(request, GUARD_MESSAGE);
        try {
            McpConfigStore.UpdateOutcome outcome = configStore.updateConfig(body);
            if (!outcome.config().isEnabled()) {
                sessionRegistry.clearAll();
            }
            return ResponseEntity.ok(buildView(outcome.config(), outcome.generatedPlainToken()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/rotate-token")
    public ResponseEntity<Map<String, Object>> rotateToken(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, GUARD_MESSAGE);
        McpConfigStore.UpdateOutcome outcome = configStore.rotateToken();
        sessionRegistry.clearAll();
        return ResponseEntity.ok(buildView(outcome.config(), outcome.generatedPlainToken()));
    }

    @GetMapping("/audit")
    public ResponseEntity<Map<String, Object>> listAudit(
            HttpServletRequest request,
            @RequestParam(name = "limit", defaultValue = "50") int limit
    ) {
        LocalAccessGuard.requireLocalAccess(request, GUARD_MESSAGE);
        List<McpAuditRingBuffer.AuditEntry> entries = auditRingBuffer.listRecent(limit);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("total", entries.size());
        body.put("entries", entries);
        return ResponseEntity.ok(body);
    }

    @DeleteMapping("/audit")
    public ResponseEntity<Map<String, Object>> clearAudit(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, GUARD_MESSAGE);
        auditRingBuffer.clear();
        return ResponseEntity.ok(Map.of("success", true));
    }

    private Map<String, Object> buildView(McpConfigStore.McpServerConfig cfg, String oneTimePlainToken) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("enabled", cfg.isEnabled());
        body.put("allowWriteTools", cfg.isAllowWriteTools());
        body.put("sanitizeNotesOutput", cfg.isSanitizeNotesOutput());
        body.put("hardSanitizeResume", true);
        body.put("allowNonLoopbackInServerMode", cfg.isAllowNonLoopbackInServerMode());
        body.put("hasToken", cfg.getTokenHash() != null && !cfg.getTokenHash().isBlank());
        body.put("tokenPrefix", cfg.getTokenPrefix());
        body.put("tokenCreatedAt", cfg.getTokenCreatedAt());
        body.put("updatedAt", cfg.getUpdatedAt());
        body.put("endpointPath", "/api/mcp");
        body.put("runMode", configStore.getRunMode().name());
        body.put("serverMode", configStore.isServerMode());
        body.put("activeSessionCount", sessionRegistry.activeCount());
        body.put("readOnlyToolCount", toolCatalog.listMcpTools(false).size());
        body.put("readWriteToolCount", toolCatalog.listMcpTools(true).size());
        body.put("promptCount", toolCatalog.listMcpPrompts().size());
        if (oneTimePlainToken != null) {
            body.put("plainToken", oneTimePlainToken);
        }
        return body;
    }
}
