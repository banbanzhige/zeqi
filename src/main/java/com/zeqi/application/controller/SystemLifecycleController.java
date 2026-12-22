package com.zeqi.application.controller;

import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.controller.QueueCenterController;
import com.zeqi.worker.service.ManualBatchDeliverService;
import org.springframework.web.bind.annotation.PathVariable;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.SpringApplication;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Map;

/**
 * 桌面壳生命周期控制接口（仅在桌面壳注入随机 {@code ZEQI_SHUTDOWN_TOKEN} 且本机回环访问时生效）。
 * <p>
 * 用于 Tauri 2 托盘点击「退出择栖」时触发 Spring 容器优雅停机，确保 {@code PlaywrightManager.@PreDestroy}
 * 释放 Node driver 与受控浏览器、SQLite WAL 正常落盘后再退出进程。
 */
@Slf4j
@RestController
@RequestMapping("/api/system")
public class SystemLifecycleController {

    public static final String TOKEN_HEADER = "X-ZeQi-Shutdown-Token";

    private final ConfigurableApplicationContext applicationContext;
    private final String expectedToken;
    private final Runnable shutdownAction;

    @Autowired
    public SystemLifecycleController(ConfigurableApplicationContext applicationContext) {
        this(applicationContext, resolveConfiguredToken(), null);
    }

    SystemLifecycleController(
            ConfigurableApplicationContext applicationContext,
            String expectedToken,
            Runnable shutdownAction
    ) {
        this.applicationContext = applicationContext;
        this.expectedToken = expectedToken == null ? "" : expectedToken.trim();
        this.shutdownAction = shutdownAction;
    }

    private ResponseEntity<Map<String, Object>> authorize(String providedToken, HttpServletRequest request) {
        if (expectedToken.isEmpty()) {
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "success", false,
                    "message", "当前运行模式未启用远程优雅停机"
            ));
        }

        String remoteAddr = request != null ? request.getRemoteAddr() : null;
        if (!isLoopbackAddress(remoteAddr)) {
            log.warn("拒绝非回环地址触发优雅停机: remoteAddr={}", remoteAddr);
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "success", false,
                    "message", "仅允许本机回环地址调用停机接口"
            ));
        }

        if (providedToken == null || !constantTimeEquals(expectedToken, providedToken.trim())) {
            log.warn("拒绝无效停机令牌请求");
            return ResponseEntity.status(HttpStatus.FORBIDDEN).body(Map.of(
                    "success", false,
                    "message", "停机令牌校验失败"
            ));
        }

        return null;
    }

    @PostMapping("/shutdown/{action}")
    public ResponseEntity<Map<String, Object>> exitCheck(
            @RequestHeader(value = TOKEN_HEADER, required = false) String providedToken,
            @RequestHeader(value = "X-ZeQi-Exit-Id", required = false) String owner,
            @PathVariable String action, HttpServletRequest request) {
        var denied = authorize(providedToken, request);
        if (denied != null) return denied;
        if (!java.util.Set.of("prepare", "stop", "status", "cancel").contains(action)) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "无效的退出操作"));
        }
        var result = applicationContext.getBean(ManualBatchDeliverService.class).desktopExit(owner, action);
        return switch (result) {
            case READY -> ResponseEntity.ok(Map.of("success", true, "busy", false));
            case BUSY -> ResponseEntity.accepted().body(Map.of("success", true, "busy", true));
            case STALE -> ResponseEntity.status(409).body(Map.of("success", false, "message", "退出请求已失效"));
        };
    }

    @PostMapping("/shutdown")
    public ResponseEntity<Map<String, Object>> shutdown(
            @RequestHeader(value = TOKEN_HEADER, required = false) String providedToken,
            HttpServletRequest request
    ) {
        var denied = authorize(providedToken, request);
        if (denied != null) return denied;
        if (applicationContext != null) {
            var deliveries = applicationContext.getBean(ManualBatchDeliverService.class);
            String owner = request.getHeader("X-ZeQi-Exit-Id");
            boolean direct = owner == null;
            if (direct) owner = "direct-shutdown";
            var state = deliveries.desktopExit(owner, direct ? "direct" : "commit");
            if (state != ManualBatchDeliverService.ExitResult.READY) {
                if (!direct && state == ManualBatchDeliverService.ExitResult.BUSY) {
                    return ResponseEntity.accepted().body(Map.of("success", false, "busy", true));
                }
                return ResponseEntity.status(409).body(Map.of("success", false, "message", "请先确认投递任务已结束"));
            }
        }
        log.info("收到桌面壳优雅停机指令，准备释放浏览器引擎与数据库连接并退出...");
        if (shutdownAction != null) {
            shutdownAction.run();
        } else {
            scheduleGracefulExit(applicationContext, 0);
        }

        return ResponseEntity.ok(Map.of(
                "success", true,
                "message", "正在优雅关闭择栖服务"
        ));
    }

    /**
     * 异步关闭全部 SSE 推送流、优雅销毁 Spring 容器（释放 Playwright 与 SQLite WAL）并以指定退出码结束进程。
     * 退出码 0 表示正常停机；退出码 42 表示移交 Tauri 桌面壳立即应用已校验更新并重启。
     */
    public static void scheduleGracefulExit(ConfigurableApplicationContext applicationContext, int exitCode) {
        Thread exitThread = new Thread(() -> {
            try {
                Thread.sleep(120);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            closeActiveSseStreams(applicationContext);
            try {
                Thread.sleep(60);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            int code = applicationContext != null
                    ? SpringApplication.exit(applicationContext, () -> exitCode)
                    : exitCode;
            System.exit(code);
        }, exitCode == 0 ? "zeqi-graceful-shutdown" : "zeqi-update-restart");
        exitThread.setDaemon(false);
        exitThread.start();
    }

    static void closeActiveSseStreams(ConfigurableApplicationContext ctx) {
        if (ctx == null || !ctx.isActive()) {
            return;
        }
        try {
            ctx.getBeansOfType(QueueCenterController.class, false, false).values().forEach(QueueCenterController::close);
        } catch (Exception e) {
            log.debug("停机关闭任务中心推送失败");
        }
        try {
            ctx.getBeansOfType(JobController.class, false, false).values()
                    .forEach(JobController::closeAllEmitters);
        } catch (Exception e) {
            log.debug("停机关闭 JobController SSE 失败（忽略）: {}", e.getMessage());
        }
        try {
            ctx.getBeansOfType(BossController.class, false, false).values()
                    .forEach(BossController::closeAllEmitters);
        } catch (Exception e) {
            log.debug("停机关闭 BossController SSE 失败（忽略）: {}", e.getMessage());
        }
        try {
            ctx.getBeansOfType(ZhilianController.class, false, false).values()
                    .forEach(ZhilianController::closeAllEmitters);
        } catch (Exception e) {
            log.debug("停机关闭 ZhilianController SSE 失败（忽略）: {}", e.getMessage());
        }
        try {
            ctx.getBeansOfType(LiepinController.class, false, false).values()
                    .forEach(LiepinController::closeAllEmitters);
        } catch (Exception e) {
            log.debug("停机关闭 LiepinController SSE 失败（忽略）: {}", e.getMessage());
        }
        try {
            ctx.getBeansOfType(JobAnalysisQueueService.class, false, false).values()
                    .forEach(JobAnalysisQueueService::closeAllEmitters);
        } catch (Exception e) {
            log.debug("停机关闭 AI 队列 SSE 失败（忽略）: {}", e.getMessage());
        }
        try {
            ctx.getBeansOfType(com.zeqi.worker.wpin.WpinMonitorScheduler.class, false, false).values()
                    .forEach(com.zeqi.worker.wpin.WpinMonitorScheduler::requestStop);
            ctx.getBeansOfType(com.zeqi.worker.gxrc.GxrcMonitorScheduler.class, false, false).values()
                    .forEach(com.zeqi.worker.gxrc.GxrcMonitorScheduler::requestStop);
            ctx.getBeansOfType(com.zeqi.application.soe.service.SoeMonitorScheduler.class, false, false).values()
                    .forEach(com.zeqi.application.soe.service.SoeMonitorScheduler::requestStop);
        } catch (Exception e) {
            log.debug("停机通知只读采集器停止失败（忽略）: {}", e.getMessage());
        }
    }

    private static String resolveConfiguredToken() {
        String prop = System.getProperty("zeqi.shutdown-token");
        if (prop != null && !prop.isBlank()) {
            return prop.trim();
        }
        String env = System.getenv("ZEQI_SHUTDOWN_TOKEN");
        return env != null ? env.trim() : "";
    }

    public static boolean isLoopbackAddress(String addr) {
        if (addr == null || addr.isBlank()) {
            return false;
        }
        try {
            return InetAddress.getByName(addr.trim()).isLoopbackAddress();
        } catch (Exception e) {
            return false;
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        return MessageDigest.isEqual(
                a.getBytes(StandardCharsets.UTF_8),
                b.getBytes(StandardCharsets.UTF_8)
        );
    }
}
