package com.zeqi.application.scoring.controller;

import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.security.LocalAccessGuard;
import jakarta.servlet.http.HttpServletRequest;
import com.zeqi.worker.service.ManualBatchDeliverService;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverItemRequest;
import com.zeqi.worker.service.ManualBatchDeliverService.BatchDeliverSnapshot;
import lombok.RequiredArgsConstructor;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 支持站内投递的平台共用的后台批量投递接口。
 */
@RestController
@RequestMapping("/api/scoring/{platform}/batch-deliver")
@RequiredArgsConstructor
public class ManualBatchDeliverController {

    private final ManualBatchDeliverService batchDeliverService;

    @ModelAttribute
    void requireAccess(HttpServletRequest request) {
        LocalAccessGuard.requireLocalAccess(request, "请先解锁择栖再查看投递队列");
    }

    private ResponseEntity<Map<String, Object>> conflict(String platform, IllegalStateException e) {
        return ResponseEntity.status(409).body(Map.of("success", false, "message", e.getMessage(),
                "canWait", e instanceof ManualBatchDeliverService.BrowserBusy,
                "snapshot", batchDeliverService.getStatus(platform)));
    }

    @GetMapping("/status")
    public ResponseEntity<Map<String, Object>> getStatus(@PathVariable String platform) {
        if (!batchDeliverService.isSupportedPlatform(platform)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "当前平台不支持批量确认投递"));
        }
        BatchDeliverSnapshot snapshot = batchDeliverService.getStatus(platform);
        return ResponseEntity.ok(Map.of("success", true, "snapshot", snapshot));
    }

    @PostMapping("/start")
    public ResponseEntity<Map<String, Object>> startBatch(
            @PathVariable String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        if (!batchDeliverService.isSupportedPlatform(platform)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "当前平台不支持批量确认投递"));
        }
        try {
            List<BatchDeliverItemRequest> items = parseItems(body);
            String runId = body == null ? null : parseOptionalString(body.get("runId"));
            BatchDeliverSnapshot snapshot = batchDeliverService.startBatch(platform, items, runId,
                    body != null && Boolean.TRUE.equals(body.get("waitForBrowser")));
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "snapshot", snapshot,
                    "message", "已启动后台串行批量投递队列（共 " + snapshot.total() + " 岗）"
            ));
        } catch (IllegalStateException e) {
            return conflict(platform, e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/enqueue")
    public ResponseEntity<Map<String, Object>> enqueue(
            @PathVariable String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        if (!batchDeliverService.isSupportedPlatform(platform)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "当前平台不支持批量确认投递"));
        }
        try {
            String requestId = body == null ? null : parseOptionalString(body.get("requestId"));
            List<BatchDeliverItemRequest> items = body != null && body.containsKey("jobId")
                    ? parseItems(Map.of("items", List.of(body))) : parseItems(body);
            if (items.size() != 1) throw new IllegalArgumentException("一次受理只允许提交一个岗位");
            var receipt = body != null && Boolean.TRUE.equals(body.get("waitForBrowser"))
                    ? batchDeliverService.enqueue(platform, requestId, items.getFirst(), true)
                    : batchDeliverService.enqueue(platform, requestId, items.getFirst());
            return ResponseEntity.ok(Map.of("success", true, "receipt", receipt));
        } catch (IllegalStateException e) {
            return conflict(platform, e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @GetMapping("/requests/{requestId}")
    public ResponseEntity<Map<String, Object>> getRequest(
            @PathVariable String platform,
            @PathVariable String requestId
    ) {
        if (!batchDeliverService.isSupportedPlatform(platform)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "当前平台不支持批量确认投递"));
        }
        var receipt = batchDeliverService.getRequest(requestId);
        if (receipt == null || !ScoringModels.normalizePlatform(platform).equals(receipt.platform())) {
            return ResponseEntity.ok(Map.of("success", true, "found", false,
                    "message", "暂未确认是否加入，请先核对队列"));
        }
        return ResponseEntity.ok(Map.of("success", true, "found", true, "receipt", receipt));
    }

    @PostMapping("/runs/{runId}/items/{itemId}/wait")
    public ResponseEntity<Map<String, Object>> allowWait(
            @PathVariable String platform, @PathVariable String runId, @PathVariable String itemId) {
        if (!batchDeliverService.isSupportedPlatform(platform)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "当前平台不支持站内投递"));
        }
        try {
            batchDeliverService.allowWait(platform, runId, itemId);
            return ResponseEntity.ok(Map.of("success", true));
        } catch (IllegalStateException e) {
            return conflict(platform, e);
        }
    }

    @DeleteMapping("/runs/{runId}/items/{itemId}")
    public ResponseEntity<Map<String, Object>> cancelItem(
            @PathVariable String platform,
            @PathVariable String runId,
            @PathVariable String itemId
    ) {
        if (!batchDeliverService.isSupportedPlatform(platform)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "当前平台不支持批量确认投递"));
        }
        try {
            var snapshot = batchDeliverService.cancelItem(platform, runId, itemId);
            return ResponseEntity.ok(Map.of("success", true, "snapshot", snapshot));
        } catch (IllegalStateException e) {
            return conflict(platform, e);
        }
    }

    @PostMapping("/items/{itemId}/review")
    public ResponseEntity<Map<String, Object>> review(@PathVariable String platform, @PathVariable String itemId,
                                                       @RequestBody Map<String, String> body) {
        try {
            batchDeliverService.review(platform, itemId, body.get("decision"));
            return ResponseEntity.ok(Map.of("success", true));
        } catch (IllegalStateException e) {
            return conflict(platform, e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stopBatch(
            @PathVariable String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        if (!batchDeliverService.isSupportedPlatform(platform)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "当前平台不支持批量确认投递"));
        }
        String runId = body == null ? null : parseOptionalString(body.get("runId"));
        BatchDeliverSnapshot snapshot = batchDeliverService.stopBatch(platform, runId);
        String message = runId != null && !runId.equals(snapshot.runId()) && snapshot.runId() != null
                ? "当前批次已变更，请查看最新进度"
                : snapshot.stopRequested() ? "已发送停止信号，当前条收尾后将停止队列" : "当前没有运行中的批量投递";
        return ResponseEntity.ok(Map.of(
                "success", true,
                "snapshot", snapshot,
                "message", message
        ));
    }

    @PostMapping("/dismiss")
    public ResponseEntity<Map<String, Object>> dismissFinishedBatch(
            @PathVariable String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        if (!batchDeliverService.isSupportedPlatform(platform)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "当前平台不支持批量确认投递"));
        }
        String runId = body == null ? null : parseOptionalString(body.get("runId"));
        BatchDeliverSnapshot snapshot = batchDeliverService.dismissFinishedRun(platform, runId);
        return ResponseEntity.ok(Map.of("success", true, "snapshot", snapshot));
    }

    private static List<BatchDeliverItemRequest> parseItems(Map<String, Object> body) {
        if (body == null || !(body.get("items") instanceof Collection<?> rawList)) {
            return List.of();
        }
        List<BatchDeliverItemRequest> items = new ArrayList<>();
        for (Object elem : rawList) {
            if (!(elem instanceof Map<?, ?> map)) throw new IllegalArgumentException("无法识别所选岗位");
            Long jobId = parseOptionalLong(map.get("jobId"));
            if (jobId == null) throw new IllegalArgumentException("岗位编号无效，请刷新后核对");
            String jobName = parseOptionalString(map.get("jobName"));
            String companyName = parseOptionalString(map.get("companyName"));
            String salary = parseOptionalString(map.get("salary"));
            String customGreeting = parseOptionalString(map.get("customGreeting"));
            Boolean sendImgResume = parseOptionalBoolean(map.get("sendImgResume"));
            if (map.get("sendImgResume") != null && sendImgResume == null) {
                throw new IllegalArgumentException("请重新确认是否发送图片简历");
            }
            Boolean allowRepeatChat = parseOptionalBoolean(map.get("allowRepeatChat"));
            Long resumeId = parseOptionalLong(map.get("resumeId"));
            Long trackId = parseOptionalLong(map.get("trackId"));
            PreviewSelection expectedResume = parseExpectedResume(map.get("expectedResume"));
            items.add(new BatchDeliverItemRequest(
                    jobId, jobName, companyName, salary,
                    customGreeting, sendImgResume, allowRepeatChat,
                    resumeId, trackId, expectedResume
            ));
        }
        return items;
    }

    private static PreviewSelection parseExpectedResume(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) return null;
        String source = parseOptionalString(map.get("source"));
        if (source == null || source.isBlank()) return null;
        return new PreviewSelection(
                parseOptionalLong(map.get("resumeId")),
                parseOptionalLong(map.get("trackId")),
                source,
                parseOptionalString(map.get("imageSha256"))
        );
    }

    private static Long parseOptionalLong(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Number n) {
            long v = n.longValue();
            return v > 0 ? v : null;
        }
        try {
            long v = Long.parseLong(String.valueOf(raw).trim());
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    private static Boolean parseOptionalBoolean(Object raw) {
        if (raw == null) return null;
        if (raw instanceof Boolean b) return b;
        String s = String.valueOf(raw).trim();
        if ("true".equalsIgnoreCase(s)) return Boolean.TRUE;
        if ("false".equalsIgnoreCase(s)) return Boolean.FALSE;
        return null;
    }

    private static String parseOptionalString(Object raw) {
        if (raw == null) return null;
        String s = String.valueOf(raw).trim();
        return s.isEmpty() ? null : s;
    }
}
