package com.zeqi.application.remotebrowser;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 容器内远程浏览器投屏进程（x11vnc + websockify）按需懒启动与空闲自动回收管理器。
 * <p>
 * <ul>
 *     <li>严禁对外暴露 VNC/noVNC 端口：x11vnc 仅监听 IPv4 回环 127.0.0.1:5900（显式附带 {@code -localhost -no6}），
 *         websockify 仅监听 127.0.0.1:6080；</li>
 *     <li>按需拉起：未打开远程扫码画布时不启动 x11vnc 与 websockify；</li>
 *     <li>空闲 15 分钟自动回收：使用独立轻量守护线程巡检，不阻塞 Spring 公共单线程调度器，
 *         且仅停止投屏进程，绝不关闭 Xvfb 与正在后台抓岗的 Chromium。</li>
 * </ul>
 */
@Slf4j
@Service
public class RemoteBrowserProcessManager {

    static final int DEFAULT_MAX_CONCURRENT_CONNECTIONS = 4;

    private final ZeQiRuntimeProperties runtimeProperties;
    private final Clock clock;
    private final int maxConcurrentConnections;
    private final Object processLock = new Object();
    private final AtomicInteger activeConnections = new AtomicInteger(0);
    private final AtomicLong lastActivityMs = new AtomicLong(0L);

    private volatile ScheduledExecutorService idleReaper;
    private Process x11vncProcess;
    private Process websockifyProcess;

    @Autowired
    public RemoteBrowserProcessManager(ZeQiRuntimeProperties runtimeProperties) {
        this(runtimeProperties, Clock.systemUTC(), DEFAULT_MAX_CONCURRENT_CONNECTIONS);
    }

    RemoteBrowserProcessManager(ZeQiRuntimeProperties runtimeProperties, Clock clock) {
        this(runtimeProperties, clock, DEFAULT_MAX_CONCURRENT_CONNECTIONS);
    }

    RemoteBrowserProcessManager(
            ZeQiRuntimeProperties runtimeProperties,
            Clock clock,
            int maxConcurrentConnections
    ) {
        this.runtimeProperties = runtimeProperties != null ? runtimeProperties : new ZeQiRuntimeProperties();
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.maxConcurrentConnections = Math.max(1, maxConcurrentConnections);
    }

    @PostConstruct
    void startIdleReaperIfActive() {
        if (!runtimeProperties.isRemoteBrowserActive()) {
            return;
        }
        ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "remote-browser-idle-reaper");
            t.setDaemon(true);
            return t;
        });
        executor.scheduleWithFixedDelay(() -> {
            try {
                stopStreamingIfIdle();
            } catch (Exception e) {
                log.debug("远程浏览器空闲回收检查异常: {}", e.getMessage());
            }
        }, 30, 30, TimeUnit.SECONDS);
        this.idleReaper = executor;
    }

    public boolean isAvailable() {
        if (!runtimeProperties.isRemoteBrowserActive()) {
            return false;
        }
        Path novncRoot = resolveNovncRoot();
        return Files.isDirectory(novncRoot);
    }

    public Path resolveNovncRoot() {
        String raw = runtimeProperties.getRemoteBrowser() != null
                ? runtimeProperties.getRemoteBrowser().getNovncDir()
                : "/usr/share/novnc";
        if (raw == null || raw.isBlank()) {
            raw = "/usr/share/novnc";
        }
        return Paths.get(raw.trim()).toAbsolutePath().normalize();
    }

    public String getWebsockifyTargetUri() {
        ZeQiRuntimeProperties.RemoteBrowserProperties cfg = runtimeProperties.getRemoteBrowser();
        String host = normalizeLoopbackHost(cfg != null ? cfg.getWebsockifyHost() : null);
        int port = (cfg != null && cfg.getWebsockifyPort() > 0) ? cfg.getWebsockifyPort() : 6080;
        return "ws://" + host + ":" + port;
    }

    public int getIdleTimeoutMinutes() {
        ZeQiRuntimeProperties.RemoteBrowserProperties cfg = runtimeProperties.getRemoteBrowser();
        return (cfg != null && cfg.getIdleTimeoutMinutes() > 0) ? cfg.getIdleTimeoutMinutes() : 15;
    }

    public int getMaxConcurrentConnections() {
        return maxConcurrentConnections;
    }

    /**
     * 原子申请一个远程浏览器画布并发连接槽位，超限时返回 {@code false} 防连接耗尽。
     */
    public boolean tryAcquireConnectionSlot() {
        while (true) {
            int current = activeConnections.get();
            if (current >= maxConcurrentConnections) {
                return false;
            }
            if (activeConnections.compareAndSet(current, current + 1)) {
                touchActivity();
                return true;
            }
        }
    }

    public int onClientConnected() {
        touchActivity();
        return activeConnections.incrementAndGet();
    }

    public int onClientDisconnected() {
        touchActivity();
        return activeConnections.updateAndGet(cur -> Math.max(0, cur - 1));
    }

    public void touchActivity() {
        lastActivityMs.set(clock.millis());
    }

    public int getActiveConnectionCount() {
        return activeConnections.get();
    }

    public boolean isStreamingActive() {
        synchronized (processLock) {
            return isAlive(x11vncProcess) && isAlive(websockifyProcess);
        }
    }

    /**
     * 按需拉起本机 IPv4 回环 x11vnc + websockify 并等待端口就绪。
     */
    public void ensureStreamingReady() throws IOException {
        if (!runtimeProperties.isRemoteBrowserActive()) {
            throw new IllegalStateException("当前非 SERVER 远程浏览器模式，未启用投屏服务");
        }
        ZeQiRuntimeProperties.RemoteBrowserProperties cfg = runtimeProperties.getRemoteBrowser();
        String display = (cfg.getDisplay() != null && !cfg.getDisplay().isBlank()) ? cfg.getDisplay().trim() : ":99";
        String vncHost = normalizeLoopbackHost(cfg.getVncHost());
        int vncPort = cfg.getVncPort() > 0 ? cfg.getVncPort() : 5900;
        String wsHost = normalizeLoopbackHost(cfg.getWebsockifyHost());
        int wsPort = cfg.getWebsockifyPort() > 0 ? cfg.getWebsockifyPort() : 6080;

        synchronized (processLock) {
            touchActivity();
            boolean startedX11vnc = false;
            if (!isAlive(x11vncProcess) && !isPortOpen(vncHost, vncPort, 200)) {
                log.info("按需启动容器内回环 x11vnc (display={}, listen={}:{})", display, vncHost, vncPort);
                ProcessBuilder pb = new ProcessBuilder(buildX11vncCommand(display, vncHost, vncPort));
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                x11vncProcess = pb.start();
                startedX11vnc = true;
                if (!waitForPort(vncHost, vncPort, 5000, x11vncProcess)) {
                    stopProcessQuietly(x11vncProcess);
                    x11vncProcess = null;
                    throw new IOException("x11vnc 启动超时，请确认 Xvfb (" + display + ") 正常运行");
                }
            }

            if (!isAlive(websockifyProcess) && !isPortOpen(wsHost, wsPort, 200)) {
                log.info("按需启动容器内回环 websockify ({}:{} -> {}:{})", wsHost, wsPort, vncHost, vncPort);
                ProcessBuilder pb = new ProcessBuilder(
                        "websockify",
                        wsHost + ":" + wsPort,
                        vncHost + ":" + vncPort
                );
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                try {
                    websockifyProcess = pb.start();
                } catch (IOException e) {
                    if (startedX11vnc) {
                        stopProcessQuietly(x11vncProcess);
                        x11vncProcess = null;
                    }
                    throw e;
                }
                if (!waitForPort(wsHost, wsPort, 5000, websockifyProcess)) {
                    stopProcessQuietly(websockifyProcess);
                    websockifyProcess = null;
                    if (startedX11vnc) {
                        stopProcessQuietly(x11vncProcess);
                        x11vncProcess = null;
                    }
                    throw new IOException("websockify 启动超时，无法建立本地 VNC 隧道");
                }
            }
            touchActivity();
        }
    }

    static List<String> buildX11vncCommand(String display, String vncHost, int vncPort) {
        return List.of(
                "x11vnc",
                "-display", display,
                "-localhost",
                "-no6",
                "-listen", vncHost,
                "-rfbport", String.valueOf(vncPort),
                "-forever",
                "-shared",
                "-nopw",
                "-noxdamage",
                "-xkb",
                "-quiet"
        );
    }

    /**
     * 定期检查投屏空闲时长：闲置超过 idleTimeoutMinutes（默认 15 分钟）自动停止 x11vnc 与 websockify，
     * 绝不关闭 Xvfb 或正在后台抓岗的 Chromium。
     */
    public void stopStreamingIfIdle() {
        if (!runtimeProperties.isRemoteBrowserActive()) {
            return;
        }
        long idleLimitMs = TimeUnit.MINUTES.toMillis(getIdleTimeoutMinutes());
        long last = lastActivityMs.get();
        if (last <= 0L) {
            return;
        }
        if ((clock.millis() - last) < idleLimitMs) {
            return;
        }
        synchronized (processLock) {
            if (!isAlive(x11vncProcess) && !isAlive(websockifyProcess)) {
                return;
            }
            // 锁内无条件复核最新活动时间，防止新连接刚通过 ensureStreamingReady() 拉起进程即被误杀
            long freshIdleMs = clock.millis() - lastActivityMs.get();
            if (freshIdleMs < idleLimitMs) {
                return;
            }
            log.info("远程浏览器画布已空闲 {} 分钟（当前连接数 {}），自动停止 x11vnc/websockify 投屏进程（保留 Xvfb 与后台抓岗）",
                    TimeUnit.MILLISECONDS.toMinutes(freshIdleMs), activeConnections.get());
            stopStreamingLocked();
        }
    }

    public void stopStreamingNow() {
        synchronized (processLock) {
            stopStreamingLocked();
        }
    }

    @PreDestroy
    public void shutdown() {
        ScheduledExecutorService executor = this.idleReaper;
        this.idleReaper = null;
        if (executor != null) {
            executor.shutdownNow();
        }
        synchronized (processLock) {
            stopStreamingLocked();
        }
    }

    public Map<String, Object> getStatusSnapshot() {
        boolean active = runtimeProperties.isRemoteBrowserActive();
        boolean novncReady = active && Files.isDirectory(resolveNovncRoot());
        ZeQiRuntimeProperties.RemoteBrowserProperties cfg = runtimeProperties.getRemoteBrowser();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("available", novncReady);
        out.put("enabled", active);
        out.put("runMode", runtimeProperties.getResolvedRunMode().name());
        out.put("streamingActive", active && isStreamingActive());
        out.put("activeConnections", activeConnections.get());
        out.put("idleTimeoutMinutes", getIdleTimeoutMinutes());
        out.put("screenResolution", cfg != null ? cfg.getScreenResolution() : "1366x860x24");
        out.put("sandboxDisabled", runtimeProperties.getBrowser() != null && runtimeProperties.getBrowser().isNoSandbox());
        out.put("viewerUrl", novncReady ? "/remote-browser/vnc.html?path=api/remote-browser/ws&autoconnect=1&resize=scale&show_dot=1&reconnect=0" : null);
        out.put("wsPath", novncReady ? "/api/remote-browser/ws" : null);
        return out;
    }

    void attachProcessesForTest(Process x11vnc, Process websockify) {
        synchronized (processLock) {
            this.x11vncProcess = x11vnc;
            this.websockifyProcess = websockify;
        }
    }

    private void stopStreamingLocked() {
        if (websockifyProcess != null) {
            stopProcessQuietly(websockifyProcess);
            websockifyProcess = null;
        }
        if (x11vncProcess != null) {
            stopProcessQuietly(x11vncProcess);
            x11vncProcess = null;
        }
    }

    static String normalizeLoopbackHost(String raw) {
        if (raw == null || raw.isBlank()) {
            return "127.0.0.1";
        }
        String trimmed = raw.trim();
        if ("127.0.0.1".equals(trimmed) || "localhost".equalsIgnoreCase(trimmed)) {
            return "127.0.0.1";
        }
        // 安全防线：无论外部如何误配（含 IPv6 或非回环地址），强制收敛至 127.0.0.1，
        // 避免 x11vnc -listen 参数异常、ws://::1 未加括号崩溃或双栈暴露
        log.warn("检测到非 IPv4 回环投屏监听地址 {}，出于安全红线已强制收口为 127.0.0.1", trimmed);
        return "127.0.0.1";
    }

    private static boolean isAlive(Process p) {
        return p != null && p.isAlive();
    }

    private static boolean isPortOpen(String host, int port, int timeoutMs) {
        try (Socket socket = new Socket()) {
            socket.connect(new InetSocketAddress(host, port), timeoutMs);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static boolean waitForPort(String host, int port, long maxWaitMs, Process proc) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        while (System.currentTimeMillis() < deadline) {
            if (isPortOpen(host, port, 250)) {
                return true;
            }
            if (proc != null && !proc.isAlive()) {
                return false;
            }
            try {
                Thread.sleep(100);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return isPortOpen(host, port, 250);
    }

    private static void stopProcessQuietly(Process p) {
        if (p == null) {
            return;
        }
        List<ProcessHandle> descendants = List.of();
        try {
            descendants = p.descendants().toList();
        } catch (Exception ignored) {
        }
        try {
            for (ProcessHandle child : descendants) {
                try {
                    child.destroy();
                } catch (Exception ignored) {
                }
            }
            p.destroy();
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                for (ProcessHandle child : descendants) {
                    try {
                        if (child.isAlive()) {
                            child.destroyForcibly();
                        }
                    } catch (Exception ignored) {
                    }
                }
                p.destroyForcibly();
                p.waitFor(2, TimeUnit.SECONDS);
            } else {
                for (ProcessHandle child : descendants) {
                    try {
                        if (child.isAlive()) {
                            child.destroyForcibly();
                        }
                    } catch (Exception ignored) {
                    }
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            for (ProcessHandle child : descendants) {
                try {
                    if (child.isAlive()) {
                        child.destroyForcibly();
                    }
                } catch (Exception ignored) {
                }
            }
            p.destroyForcibly();
        } catch (Exception ignored) {
        }
    }
}
