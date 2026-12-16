package com.zeqi.application.presence;

import com.zeqi.application.presence.PresenceModels.PresenceStatusDto;
import com.zeqi.application.security.LocalAccessGuard;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 在线状态本地控制接口（仅允许本机或已解锁访问密码锁的会话访问）。
 */
@RestController
@RequestMapping("/api/presence")
@RequiredArgsConstructor
public class PresenceController {

    private final PresenceService presenceService;

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "在线状态仅允许本机或已解锁会话查看");
        return ok(presenceService.getStatus());
    }

    @PutMapping("/settings")
    public ResponseEntity<Map<String, Object>> updateSettings(
            HttpServletRequest request,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        LocalAccessGuard.requireLocalAccess(request, "在线状态仅允许本机或已解锁会话修改");
        if (body == null || body.get("mode") == null) {
            return badRequest("请提供有效的 mode 字段（ONLINE 或 OFFLINE）");
        }
        try {
            PresenceStatusDto status = presenceService.updateMode(String.valueOf(body.get("mode")));
            return ok(status);
        } catch (IllegalArgumentException e) {
            return badRequest(e.getMessage());
        }
    }

    @PostMapping("/refresh")
    public ResponseEntity<Map<String, Object>> refresh(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "在线状态仅允许本机或已解锁会话刷新");
        return ok(presenceService.triggerManualRefresh());
    }

    private static ResponseEntity<Map<String, Object>> ok(PresenceStatusDto data) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("data", data);
        return ResponseEntity.ok()
                .cacheControl(CacheControl.noStore())
                .body(resp);
    }

    private static ResponseEntity<Map<String, Object>> badRequest(String message) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", false);
        resp.put("message", message);
        return ResponseEntity.badRequest()
                .cacheControl(CacheControl.noStore())
                .body(resp);
    }
}
