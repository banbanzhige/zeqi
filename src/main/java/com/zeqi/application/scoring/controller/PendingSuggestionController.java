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
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.List;
import java.util.Map;

/**
 * 待确认建议接口：系统只生成建议，用户确认才生效，可撤销。
 * 包括「建议加入黑名单」（HR 回复不合适后）与「建议跳过」（AI 判定完全不匹配后）。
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
