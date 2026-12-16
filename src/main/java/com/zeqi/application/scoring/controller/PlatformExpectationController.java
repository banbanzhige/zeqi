package com.zeqi.application.scoring.controller;

import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import com.zeqi.application.scoring.service.PlatformExpectationService;
import com.zeqi.application.scoring.service.PlatformExpectationService.CreateTrackFromExpectationResult;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * T-18（P2）：跨平台自选求职期望与收藏同步 REST 控制器。
 */
@Slf4j
@RestController
@RequiredArgsConstructor
public class PlatformExpectationController {

    private final PlatformExpectationService expectationService;

    @ModelAttribute
    void requireLocalPlatformRequest(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "平台意向与收藏同步仅支持本机或已解锁的访问会话");
    }

    @GetMapping("/api/platforms/{platform}/expectations")
    public ResponseEntity<ExpectationOverviewResponse> getExpectations(@PathVariable String platform) {
        return ResponseEntity.ok(expectationService.getOverview(platform));
    }

    @PostMapping("/api/platforms/{platform}/expectations/detect")
    public ResponseEntity<ExpectationOverviewResponse> detectExpectations(@PathVariable String platform) {
        return ResponseEntity.ok(expectationService.detectAndSync(platform, false));
    }

    @PutMapping("/api/platforms/{platform}/expectations/{id}")
    public ResponseEntity<Map<String, Object>> updateExpectationBinding(
            @PathVariable String platform,
            @PathVariable Long id,
            @RequestBody(required = false) UpdateExpectationBindingRequest req
    ) {
        try {
            ExpectationBindingDto updated = expectationService.updateBinding(platform, id, req);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("binding", updated);
            return ResponseEntity.ok(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/api/platforms/{platform}/expectations/{id}/create-track")
    public ResponseEntity<Map<String, Object>> createTrackFromExpectation(
            @PathVariable String platform,
            @PathVariable Long id
    ) {
        try {
            CreateTrackFromExpectationResult res = expectationService.createTrackFromExpectation(platform, id);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("track", res.track());
            body.put("binding", res.binding());
            body.put("message", "已根据平台自选期望创建求职岗位「" + (res.track() != null ? res.track().getName() : "") + "」并完成绑定");
            return ResponseEntity.ok(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.warn("从平台期望一键建轨失败: {}", e.getMessage());
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "创建求职岗位失败，请稍后重试"));
        }
    }

    @PostMapping({"/api/platforms/{platform}/favorites/sync", "/api/{platform}/sync-favorites"})
    public ResponseEntity<FavoriteSyncResponse> syncFavorites(@PathVariable String platform) {
        return ResponseEntity.ok(expectationService.syncFavorites(platform));
    }
}
