package com.zeqi.application.scoring.controller;

import com.zeqi.application.scoring.service.ResumeResolutionService.PreviewSelection;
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
@CrossOrigin(origins = "*")
@RequestMapping("/api/scoring/{platform}/batch-deliver")
@RequiredArgsConstructor
public class ManualBatchDeliverController {

    private final ManualBatchDeliverService batchDeliverService;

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
            BatchDeliverSnapshot snapshot = batchDeliverService.startBatch(platform, items, runId);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "snapshot", snapshot,
                    "message", "已启动后台串行批量投递队列（共 " + snapshot.total() + " 岗）"
            ));
        } catch (IllegalArgumentException | IllegalStateException e) {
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
            if (!(elem instanceof Map<?, ?> map)) continue;
            Long jobId = parseOptionalLong(map.get("jobId"));
            if (jobId == null) continue;
            String jobName = parseOptionalString(map.get("jobName"));
            String companyName = parseOptionalString(map.get("companyName"));
            String salary = parseOptionalString(map.get("salary"));
            String customGreeting = parseOptionalString(map.get("customGreeting"));
            Boolean sendImgResume = parseOptionalBoolean(map.get("sendImgResume"));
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
