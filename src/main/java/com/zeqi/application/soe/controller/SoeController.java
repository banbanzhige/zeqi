package com.zeqi.application.soe.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.soe.dto.SoeModels.NoticeImportSelectedRequest;
import com.zeqi.application.soe.dto.SoeModels.NoticeScreenResultDto;
import com.zeqi.application.soe.dto.SoeModels.SoeConfigDto;
import com.zeqi.application.soe.dto.SoeModels.SourceCatalogFile;
import com.zeqi.application.soe.dto.SoeModels.SourceItemView;
import com.zeqi.application.soe.dto.SoeModels.TableImportResultDto;
import com.zeqi.application.soe.service.SoeCityCodes;
import com.zeqi.application.soe.service.SoeMonitorScheduler;
import com.zeqi.application.soe.service.SoeNoticeAttachmentService;
import com.zeqi.application.soe.service.SoeService;
import com.zeqi.application.soe.service.SoeSourceCatalogService;
import com.zeqi.application.soe.service.SoeTableImportService;
import org.springframework.web.multipart.MultipartFile;
import com.zeqi.worker.dto.JobProgressMessage;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.apache.catalina.connector.ClientAbortException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.context.request.async.AsyncRequestNotUsableException;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 央国企招聘（soe）统一控制器：配置、官方源订阅、自定义北森/大易/RSS、在线目录刷新、低频巡检与 SSE 进度。
 */
@Slf4j
@RestController
@RequestMapping("/api/soe")
@CrossOrigin(origins = "*")
public class SoeController {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Autowired
    private SoeService soeService;

    @Autowired
    private SoeSourceCatalogService catalogService;

    @Autowired
    private SoeMonitorScheduler monitorScheduler;

    @Autowired
    private SoeTableImportService tableImportService;

    @Autowired
    private SoeNoticeAttachmentService noticeAttachmentService;

    private final List<SseEmitter> progressEmitters = new CopyOnWriteArrayList<>();

    @PostConstruct
    void bindBroadcaster() {
        if (monitorScheduler != null) {
            monitorScheduler.setDefaultProgressBroadcaster(this::broadcastProgress);
        }
    }

    @GetMapping(value = "/stream", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public SseEmitter streamProgress() {
        SseEmitter emitter = new SseEmitter(0L);
        progressEmitters.add(emitter);
        emitter.onCompletion(() -> progressEmitters.remove(emitter));
        emitter.onTimeout(() -> progressEmitters.remove(emitter));
        emitter.onError(e -> progressEmitters.remove(emitter));
        try {
            emitter.send(SseEmitter.event().name("connected").data(Map.of("message", "已连接到央国企招聘进度推送")));
        } catch (IOException e) {
            log.debug("发送央国企 SSE 连接消息失败: {}", e.getMessage());
        }
        return emitter;
    }

    public void broadcastProgress(JobProgressMessage message) {
        List<SseEmitter> dead = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : progressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("progress").data(OBJECT_MAPPER.writeValueAsString(message)));
            } catch (Exception e) {
                if (isClientDisconnect(e)) {
                    try { emitter.complete(); } catch (Exception ignored) {}
                }
                dead.add(emitter);
            }
        }
        progressEmitters.removeAll(dead);
    }

    @Scheduled(fixedRate = 25000)
    public void sendHeartbeat() {
        if (progressEmitters.isEmpty()) return;
        List<SseEmitter> dead = new CopyOnWriteArrayList<>();
        for (SseEmitter emitter : progressEmitters) {
            try {
                emitter.send(SseEmitter.event().name("ping").data("keepalive"));
            } catch (Exception e) {
                dead.add(emitter);
            }
        }
        progressEmitters.removeAll(dead);
    }

    @PreDestroy
    public void shutdownEmitters() {
        for (SseEmitter emitter : progressEmitters) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
        progressEmitters.clear();
    }

    // ==================== 配置与元数据 ====================

    @GetMapping("/config")
    public ResponseEntity<Map<String, Object>> getConfig() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", soeService.getConfig());
        body.put("inheritedCities", catalogService != null ? catalogService.resolveInheritedCities() : List.of());
        body.put("effectiveCities", catalogService != null ? catalogService.resolveEffectiveTargetCities() : List.of());
        body.put("supportedCities", SoeCityCodes.allSupportedCities());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/config")
    public ResponseEntity<Map<String, Object>> saveConfig(@RequestBody(required = false) SoeConfigDto dto) {
        SoeConfigDto saved;
        try {
            saved = soeService.saveConfig(dto);
            if (monitorScheduler != null) monitorScheduler.onConfigUpdated(saved.isMonitorEnabled());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("message", "央国企招聘配置已保存");
        body.put("data", saved);
        return ResponseEntity.ok(body);
    }

    // ==================== 官方数据源目录与订阅 ====================

    @GetMapping("/sources")
    public ResponseEntity<Map<String, Object>> listSources() {
        SourceCatalogFile catalog = catalogService.loadEffectiveCatalog();
        List<SourceItemView> sources = catalogService.listAllSources();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("catalogVersion", catalog.getCatalogVersion());
        body.put("sources", sources);
        body.put("officialPortals", catalog.getOfficialPortals());
        body.put("calendarMilestones", catalog.getCalendarMilestones());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/sources/subscriptions")
    public ResponseEntity<Map<String, Object>> saveSubscriptions(@RequestBody Map<String, Boolean> enabledMap) {
        catalogService.saveSubscriptions(enabledMap);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("message", "官方数据源订阅已更新");
        body.put("sources", catalogService.listAllSources());
        return ResponseEntity.ok(body);
    }

    @PostMapping("/sources/custom")
    public ResponseEntity<Map<String, Object>> addCustomSource(@RequestBody Map<String, Object> payload) {
        try {
            String engine = stringVal(payload.get("engine"));
            String name = stringVal(payload.get("name"));
            String input = stringVal(payload.get("input"));
            String industry = stringVal(payload.get("industry"));
            String province = stringVal(payload.get("province"));
            SourceItemView created = catalogService.addCustomSource(engine, name, input, industry, province, false);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", "已探测连通并添加自定义官方源「" + created.getName() + "」");
            body.put("source", created);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", e.getMessage() != null ? e.getMessage() : "添加自定义源失败"
            ));
        }
    }

    @DeleteMapping("/sources/custom")
    public ResponseEntity<Map<String, Object>> deleteCustomSource(@RequestParam("sourceId") String sourceId) {
        boolean deleted = catalogService.deleteCustomSource(sourceId);
        return ResponseEntity.ok(Map.of(
                "success", deleted,
                "message", deleted ? "已删除自定义数据源" : "未找到可删除的自定义数据源"
        ));
    }

    @PostMapping("/sources/reset")
    public ResponseEntity<Map<String, Object>> resetSource(@RequestBody Map<String, Object> payload) {
        String sourceId = stringVal(payload.get("sourceId"));
        boolean ok = catalogService.resetSourceCircuitBreaker(sourceId);
        return ResponseEntity.ok(Map.of(
                "success", ok,
                "message", ok ? "已重置该源熔断状态，下次巡检将重新尝试" : "该数据源无需重置或不存在"
        ));
    }

    @PostMapping("/catalog/refresh")
    public ResponseEntity<Map<String, Object>> refreshCatalog(@RequestBody(required = false) Map<String, Object> payload) {
        try {
            String remoteUrl = payload != null ? stringVal(payload.get("remoteUrl")) : null;
            if (remoteUrl == null || remoteUrl.isBlank()) {
                remoteUrl = soeService.getConfig().getCatalogRemoteUrl();
            }
            Map<String, Object> info = catalogService.refreshCatalogOnline(remoteUrl);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", "官方源目录已刷新至 v" + info.get("catalogVersion") + "（保留全部已有订阅）");
            body.putAll(info);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "在线刷新目录失败：" + (e.getMessage() != null ? e.getMessage() : "网络异常")
            ));
        }
    }

    // ==================== 巡检调度与启停 ====================

    @GetMapping("/monitor/status")
    public ResponseEntity<Map<String, Object>> getMonitorStatus() {
        return ResponseEntity.ok(monitorScheduler.getStatusSnapshot());
    }

    @PostMapping({"/monitor/run-now", "/monitor/scan-now", "/start"})
    public ResponseEntity<Map<String, Object>> runNow(@RequestBody(required = false) Map<String, Object> payload) {
        String sourceId = payload != null ? stringVal(payload.get("sourceId")) : null;
        Long trackId = payload != null && payload.get("trackId") instanceof Number n ? n.longValue() : null;
        boolean started;
        try {
            started = monitorScheduler.runNowAsync(sourceId, trackId, "MANUAL");
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
        boolean autoEnabledMonitor = false;
        if (started) {
            try {
                autoEnabledMonitor = soeService.autoEnableMonitorOnFirstScanIfUnconfigured();
            } catch (RuntimeException e) {
                log.warn("首次拉取已启动，自动开启央国企巡检失败: {}", e.getMessage());
            }
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", started);
        body.put("autoEnabledMonitor", autoEnabledMonitor);
        body.put("message", started
                ? (autoEnabledMonitor
                        ? "已启动央国企官方源拉取，并已为你开启每 6 小时自动低频巡检（可随时在「平台配置」关闭）"
                        : "已启动央国企官方源低频巡检（纯 HTTP，不占浏览器）")
                : "已有央国企巡检正在运行或系统处于维护窗口");
        return ResponseEntity.ok(body);
    }

    @PostMapping("/stop")
    public ResponseEntity<Map<String, Object>> stop() {
        boolean stopped = monitorScheduler.requestStop();
        return ResponseEntity.ok(Map.of(
                "success", stopped,
                "message", stopped ? "已发送安全停止信号，等待当前请求结束" : "当前无正在运行的央国企巡检任务"
        ));
    }

    // ==================== SOE-M3：外部表格导入与公告/附件按简历筛岗 ====================

    @PostMapping(value = "/import/table", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> importTable(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "sourceName", required = false) String sourceName
    ) {
        try {
            if (file == null || file.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "请选择要导入的 .xlsx 或 .csv 文件"));
            }
            TableImportResultDto res = tableImportService.importTableFile(file.getBytes(), file.getOriginalFilename(), sourceName);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", String.format("已解析 %d 行，新增入库 %d 岗，更新 %d 岗",
                    res.getTotalRows(), res.getImportedNewCount(), res.getUpdatedExistingCount()));
            body.put("data", res);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", e.getMessage() != null ? e.getMessage() : "导入表格失败"
            ));
        }
    }

    @PostMapping(value = "/notices/screen-attachment", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> screenAttachment(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "noticeJobId", required = false) Long noticeJobId,
            @RequestParam(value = "trackId", required = false) Long trackId,
            @RequestParam(value = "useAi", defaultValue = "false") boolean useAi,
            @RequestParam(value = "userDegree", required = false) String userDegree,
            @RequestParam(value = "userMajor", required = false) String userMajor,
            @RequestParam(value = "targetCity", required = false) String targetCity
    ) {
        try {
            if (file == null || file.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "请上传官方附件岗位表（.xlsx / .csv / .docx / .pdf）"));
            }
            NoticeScreenResultDto res = noticeAttachmentService.screenAttachment(
                    file.getBytes(), file.getOriginalFilename(), noticeJobId, trackId, useAi, userDegree, userMajor, targetCity);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", String.format("已筛完 %d 个岗位：符合 %d 岗，疑似可报 %d 岗，不符合 %d 岗",
                    res.getTotalCount(), res.getEligibleCount(), res.getMaybeCount(), res.getIneligibleCount()));
            body.put("data", res);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", e.getMessage() != null ? e.getMessage() : "附件筛岗失败"
            ));
        }
    }

    @PostMapping("/notices/{jobId}/extract")
    public ResponseEntity<Map<String, Object>> extractNoticeJob(
            @PathVariable("jobId") Long jobId,
            @RequestBody(required = false) Map<String, Object> payload
    ) {
        try {
            boolean useAi = payload != null && Boolean.TRUE.equals(payload.get("useAi"));
            Long trackId = payload != null && payload.get("trackId") instanceof Number n ? n.longValue() : null;
            String userDegree = payload != null ? stringVal(payload.get("userDegree")) : null;
            String userMajor = payload != null ? stringVal(payload.get("userMajor")) : null;
            String targetCity = payload != null ? stringVal(payload.get("targetCity")) : null;
            NoticeScreenResultDto res = noticeAttachmentService.extractFromNoticeJob(jobId, trackId, useAi, userDegree, userMajor, targetCity);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", res.getTotalCount() > 0
                    ? String.format("已提取并筛完 %d 个岗位（符合 %d 岗）", res.getTotalCount(), res.getEligibleCount())
                    : "已读取公告页面，未发现直接内嵌的岗位表格");
            body.put("data", res);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", e.getMessage() != null ? e.getMessage() : "提取公告正文失败"
            ));
        }
    }

    @PostMapping("/notices/import-selected")
    public ResponseEntity<Map<String, Object>> importSelectedFromNotice(@RequestBody NoticeImportSelectedRequest request) {
        try {
            TableImportResultDto res = noticeAttachmentService.importSelectedRows(request);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("message", String.format("已将 %d 个勾选岗位导入央国企列表并完成评分（新增 %d 岗）",
                    res.getTotalRows() - res.getSkippedRowCount(), res.getImportedNewCount()));
            body.put("data", res);
            return ResponseEntity.ok(body);
        } catch (Exception e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", e.getMessage() != null ? e.getMessage() : "导入勾选岗位失败"
            ));
        }
    }

    private static String stringVal(Object v) {
        return v == null ? null : String.valueOf(v).trim();
    }

    private static boolean isClientDisconnect(Throwable e) {
        for (Throwable t = e; t != null; t = t.getCause()) {
            if (t instanceof ClientAbortException || t instanceof AsyncRequestNotUsableException) {
                return true;
            }
        }
        return false;
    }
}
