package com.zeqi.application.gxrc.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import com.zeqi.worker.dto.JobProgressMessage;
import com.zeqi.worker.gxrc.GxrcDictionaries;
import com.zeqi.worker.gxrc.GxrcMonitorScheduler;
import com.zeqi.worker.manager.PlaywrightManager;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * 广西人才网（gxrc）第 7 平台 REST 与 SSE 控制器。
 * <p>
 * 首期严格保持纯采集模式（EXTERNAL_LINK_ONLY），不暴露任何应用内投递或批量投递端点。
 */
@Slf4j
@RestController
@RequestMapping("/api/gxrc")
@CrossOrigin(origins = "*")
public class GxrcController {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    @Autowired
    private GxrcService gxrcService;

    @Autowired
    private GxrcMonitorScheduler monitorScheduler;

    @Autowired(required = false)
    private PlaywrightManager playwrightManager;

    private final List<SseEmitter> progressEmitters = new CopyOnWriteArrayList<>();

    private final java.util.function.Consumer<PlaywrightManager.LoginStatusChange> accountListener = change -> {
        if (ScoringModels.PLATFORM_GXRC.equals(change.platform()) && !change.isLoggedIn() && gxrcService != null) {
            gxrcService.invalidateSession();
        }
    };

    @PostConstruct
    void bindBroadcaster() {
        if (playwrightManager != null) playwrightManager.addLoginStatusListener(accountListener);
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
            emitter.send(SseEmitter.event().name("connected").data(Map.of("message", "已连接到广西人才网采集进度推送")));
        } catch (IOException e) {
            log.debug("发送广西人才网 SSE 连接消息失败: {}", e.getMessage());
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
        if (playwrightManager != null) playwrightManager.removeLoginStatusListener(accountListener);
        for (SseEmitter emitter : progressEmitters) {
            try { emitter.complete(); } catch (Exception ignored) {}
        }
        progressEmitters.clear();
    }

    @GetMapping("/config")
    public ResponseEntity<Map<String, Object>> getConfig() {
        GxrcConfigDto cfg = gxrcService.getConfig();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("data", cfg);
        body.put("config", cfg);
        body.put("allGuangxiOption", GxrcDictionaries.allGuangxiOptionMap());
        body.put("cityOptions", GxrcDictionaries.toCityOptionsPayload());
        body.put("filterOptions", GxrcDictionaries.toFilterOptionsPayload());
        return ResponseEntity.ok(body);
    }

    /** 仅从固定公开地址刷新一个已知城市，不携带登录凭据，失败保留内置字典。 */
    @PostMapping("/districts/{cityCode}/refresh")
    public ResponseEntity<Map<String, Object>> refreshDistricts(@PathVariable String cityCode) {
        var city = GxrcDictionaries.resolveCity(cityCode);
        if (city == null || city.leaf() || !city.code().equals(cityCode)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "请选择可查询区县的城市"));
        }
        URI url = URI.create("https://s.gxrc.com/api/Data/District?parentID=" + city.code()
                + "&withCache=true&districtId=0&from=0");
        try (HttpClient client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY)
                .connectTimeout(Duration.ofSeconds(5)).followRedirects(HttpClient.Redirect.NEVER).build()) {
            var request = HttpRequest.newBuilder(url).timeout(Duration.ofSeconds(10)).GET().build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() == 200 && GxrcDictionaries.updateCachedDistricts(city.code(), response.body())) {
                return ResponseEntity.ok(Map.of("success", true, "cityOptions", GxrcDictionaries.toCityOptionsPayload()));
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        } catch (IOException ignored) {
            // 网络不可用时不清空已有地区。
        }
        return ResponseEntity.ok(Map.of("success", false, "message", "区县暂时无法更新，已保留现有选项"));
    }

    @PostMapping("/config")
    public ResponseEntity<Map<String, Object>> saveConfig(@RequestBody(required = false) GxrcConfigDto dto) {
        GxrcConfigDto saved;
        try {
            saved = gxrcService.saveConfig(dto);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
        if (monitorScheduler != null) {
            monitorScheduler.onConfigUpdated(false);
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("message", "广西人才网采集配置已保存");
        body.put("data", saved);
        body.put("config", saved);
        return ResponseEntity.ok(body);
    }

    @GetMapping({"/monitor/status", "/status"})
    public ResponseEntity<Map<String, Object>> getMonitorStatus() {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        if (monitorScheduler != null) {
            body.putAll(monitorScheduler.getStatusSnapshot());
        }
        return ResponseEntity.ok(body);
    }

    @GetMapping("/login-status")
    public ResponseEntity<Map<String, Object>> checkLoginStatus() {
        Map<String, Object> response = new LinkedHashMap<>();
        try {
            boolean isLoggedIn = playwrightManager != null && playwrightManager.isLoggedIn(ScoringModels.PLATFORM_GXRC);
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("savedSession", playwrightManager != null && playwrightManager.hasSavedSession(ScoringModels.PLATFORM_GXRC));
            response.put("loginChecked", playwrightManager == null || playwrightManager.isLoginChecked(ScoringModels.PLATFORM_GXRC));
            response.put("message", isLoggedIn ? "已登录" : "未登录");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("检查广西人才网登录状态失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "检查广西人才网登录状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/login")
    public ResponseEntity<Map<String, Object>> triggerGxrcLogin() {
        Map<String, Object> response = new LinkedHashMap<>();
        if (playwrightManager == null) {
            return ResponseEntity.status(503).body(Map.of("success", false, "message", "浏览器管理器未就绪"));
        }
        try {
            playwrightManager.triggerGxrcLogin();
            boolean alreadyLoggedIn = playwrightManager.isLoggedIn(ScoringModels.PLATFORM_GXRC);
            response.put("success", true);
            response.put("alreadyLoggedIn", alreadyLoggedIn);
            response.put("message", alreadyLoggedIn
                    ? "检测到广西人才网已登录！"
                    : "已在受控浏览器打开广西人才网登录页（支持账号密码 / 手机验证码 / 微信扫码），登录后自动同步状态。");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("触发广西人才网登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translateLoginError(e, "广西人才网"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/login/check")
    public ResponseEntity<Map<String, Object>> refreshLoginStatus() {
        Map<String, Object> response = new LinkedHashMap<>();
        if (playwrightManager == null) {
            return ResponseEntity.status(503).body(Map.of("success", false, "message", "浏览器管理器未就绪"));
        }
        try {
            boolean isLoggedIn = playwrightManager.refreshGxrcLoginStatus();
            response.put("success", true);
            response.put("isLoggedIn", isLoggedIn);
            response.put("savedSession", playwrightManager.hasSavedSession(ScoringModels.PLATFORM_GXRC));
            response.put("loginChecked", playwrightManager.isLoginChecked(ScoringModels.PLATFORM_GXRC));
            response.put("message", isLoggedIn ? "广西人才网登录状态正常" : "当前未登录广西人才网");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("刷新广西人才网登录状态失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "检查广西人才网登录状态失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<Map<String, Object>> logoutGxrc() {
        Map<String, Object> response = new LinkedHashMap<>();
        if (playwrightManager == null) {
            return ResponseEntity.status(503).body(Map.of("success", false, "message", "浏览器管理器未就绪"));
        }
        try {
            if (gxrcService != null) gxrcService.invalidateSession();
            playwrightManager.logout(ScoringModels.PLATFORM_GXRC);
            response.put("success", true);
            response.put("message", "广西人才网已退出登录并清除本机登录状态");
            return ResponseEntity.ok(response);
        } catch (Exception e) {
            log.error("广西人才网退出登录失败", e);
            response.put("success", false);
            response.put("message", UserFriendlyErrorTranslator.translate(e, "退出广西人才网登录失败"));
            return ResponseEntity.internalServerError().body(response);
        }
    }

    @PostMapping({"/monitor/run-once", "/monitor/run-now", "/monitor/scan-now"})
    public ResponseEntity<Map<String, Object>> runOnce(
            @RequestParam(value = "trackId", required = false) Long trackIdParam,
            @RequestBody(required = false) Map<String, Object> payload
    ) {
        Long trackId = resolveTrackId(trackIdParam, payload);
        boolean started = monitorScheduler.runNowAsync(trackId, "MANUAL", false);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", started);
        body.put("message", started
                ? "已启动广西人才网快速增量采集"
                : monitorScheduler.getLastMessageOrDefault("当前无法启动广西人才网采集，请确认已登录且无其他任务占用浏览器"));
        return started ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body);
    }

    @PostMapping({"/start", "/monitor/start"})
    public ResponseEntity<Map<String, Object>> startFullScan(
            @RequestParam(value = "trackId", required = false) Long trackIdParam,
            @RequestBody(required = false) Map<String, Object> payload
    ) {
        Long trackId = resolveTrackId(trackIdParam, payload);
        boolean started = monitorScheduler.runNowAsync(trackId, "MANUAL", true);
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", started);
        body.put("message", started
                ? "已启动广西人才网深度全量采集"
                : monitorScheduler.getLastMessageOrDefault("当前无法启动广西人才网深度采集，请确认已登录且无其他任务占用浏览器"));
        return started ? ResponseEntity.ok(body) : ResponseEntity.badRequest().body(body);
    }

    @PostMapping("/monitor/resume")
    public ResponseEntity<Map<String, Object>> resumeAfterRisk(@RequestBody(required = false) Map<String, Object> payload) {
        monitorScheduler.resumeFromRisk();
        boolean started = monitorScheduler.runNowAsync(null, "MANUAL", false);
        return ResponseEntity.ok(Map.of(
                "success", true,
                "started", started,
                "message", started ? "已解除安全验证暂停并继续采集广西人才网岗位" : "已解除安全验证暂停，可随时点击立即扫描"
        ));
    }

    @PostMapping({"/stop", "/monitor/stop"})
    public ResponseEntity<Map<String, Object>> stop() {
        boolean stopped = monitorScheduler.requestStop();
        return ResponseEntity.ok(Map.of(
                "success", stopped,
                "message", stopped ? "已发送安全停止信号，等待当前页面完成" : "当前无正在运行的广西人才网采集任务"
        ));
    }

    private static Long resolveTrackId(Long queryTrackId, Map<String, Object> payload) {
        if (queryTrackId != null && queryTrackId > 0) return queryTrackId;
        if (payload == null) return null;
        if (payload.get("trackId") instanceof Number n && n.longValue() > 0) return n.longValue();
        if (payload.get("trackIds") instanceof Collection<?> col) {
            for (Object item : col) {
                if (item instanceof Number n && n.longValue() > 0) return n.longValue();
            }
        }
        return null;
    }

    private static boolean isClientDisconnect(Throwable t) {
        Throwable cur = t;
        while (cur != null) {
            if (cur instanceof ClientAbortException || cur instanceof AsyncRequestNotUsableException) return true;
            cur = cur.getCause();
        }
        return false;
    }
}
