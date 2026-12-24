package com.zeqi.application.scoring.controller;

import com.zeqi.application.scoring.entity.PendingSuggestionEntity;
import com.zeqi.application.scoring.service.PendingSuggestionService;
import com.zeqi.application.security.LocalAccessGuard;
import jakarta.servlet.http.HttpServletRequest;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 待确认建议接口：只生成建议，用户确认才生效，可撤销。
 * 生成入口全部纯本地、用户手动触发：扫描本地已同步快照、手动标记已拒绝、
 * 手动标记建议跳过。不挂投递/打招呼/沟通同步/采集路径，不新增平台请求。
 */
@RestController
@RequestMapping("/api/suggestions")
@RequiredArgsConstructor
public class PendingSuggestionController {

    private final PendingSuggestionService suggestionService;

    @ModelAttribute
    void requireAccess(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "请先解锁择栖再查看待确认建议");
    }

    @ExceptionHandler({IllegalArgumentException.class, IllegalStateException.class})
    ResponseEntity<Map<String, Object>> invalid(RuntimeException e) {
        return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
    }

    /** 手动触发：只读本地已同步快照（REJECTED）生成黑名单建议，不触发同步。 */
    @PostMapping("/scan-local-rejections")
    public Map<String, Object> scanLocalRejections() {
        return Map.of("success", true, "created", suggestionService.scanLocalRejections());
    }

    /** 手动标记某公司已拒绝，生成「建议加入黑名单」待确认项。 */
    @PostMapping("/manual-blacklist")
    public PendingSuggestionEntity manualBlacklist(@RequestBody(required = false) Map<String, String> body) {
        if (body == null) body = Map.of();
        PendingSuggestionEntity created = suggestionService.suggestBlacklistFromRejection(
                body.get("platform"), body.get("companyName"), body.get("jobKey"),
                body.get("jobName"), body.get("note"));
        if (created == null) {
            throw new IllegalStateException("未生成建议：公司为空、已在黑名单或已有同类建议（含已忽略）");
        }
        return created;
    }

    /** 手动标记「建议跳过」某岗位，纯本地，不影响投递。 */
    @PostMapping("/manual-skip")
    public PendingSuggestionEntity manualSkip(@RequestBody(required = false) Map<String, String> body) {
        if (body == null) body = Map.of();
        PendingSuggestionEntity created = suggestionService.suggestSkipManually(
                body.get("platform"), body.get("companyName"), body.get("jobKey"),
                body.get("jobName"), body.get("note"));
        if (created == null) {
            throw new IllegalStateException("未生成建议：公司与岗位都为空，或已有同类建议（含已忽略）");
        }
        return created;
    }

    @GetMapping("/pending")
    public List<PendingSuggestionEntity> listPending() {
        return suggestionService.listPending();
    }

    @PostMapping("/{id}/confirm")
    public PendingSuggestionEntity confirm(@PathVariable Long id) {
        return suggestionService.confirm(id);
    }

    @PostMapping("/{id}/dismiss")
    public PendingSuggestionEntity dismiss(@PathVariable Long id) {
        return suggestionService.dismiss(id);
    }

    @PostMapping("/{id}/undo")
    public PendingSuggestionEntity undo(@PathVariable Long id) {
        return suggestionService.undo(id);
    }
}
