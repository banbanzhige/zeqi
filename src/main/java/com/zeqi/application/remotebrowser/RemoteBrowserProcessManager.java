package com.zeqi.application.remotebrowser;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Clock;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 容器内远程浏览器投屏进程（x11vnc + websockify）按需懒启动与空闲自动回收管理器。
 * <p>
 * <ul>
 *     <li>严禁对外暴露 VNC/noVNC 端口：x11vnc 仅监听 127.0.0.1:5900，websockify 仅监听 127.0.0.1:6080；</li>
 *     <li>按需拉起：未打开远程扫码画布时不启动 x11vnc 与 websockify；</li>
 *     <li>空闲 15 分钟自动回收：仅停止投屏进程，绝不关闭 Xvfb 与正在后台抓岗的 Chromium。</li>
 * </ul>
 */
@Slf4j
@Service
public class RemoteBrowserProcessManager {

    private final ZeQiRuntimeProperties runtimeProperties;
    private final Clock clock;
    private final Object processLock = new Object();
    private final AtomicInteger activeConnections = new AtomicInteger(0);
    private final AtomicLong lastActivityMs = new AtomicLong(0L);

    private Process x11vncProcess;
    private Process websockifyProcess;

    @Autowired
    public RemoteBrowserProcessManager(ZeQiRuntimeProperties runtimeProperties) {
        this(runtimeProperties, Clock.systemUTC());
    }

    RemoteBrowserProcessManager(ZeQiRuntimeProperties runtimeProperties, Clock clock) {
        this.runtimeProperties = runtimeProperties != null ? runtimeProperties : new ZeQiRuntimeProperties();
        this.clock = clock != null ? clock : Clock.systemUTC();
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
        String host = (cfg != null && cfg.getWebsockifyHost() != null && !cfg.getWebsockifyHost().isBlank())
                ? cfg.getWebsockifyHost().trim()
                : "127.0.0.1";
        int port = (cfg != null && cfg.getWebsockifyPort() > 0) ? cfg.getWebsockifyPort() : 6080;
        return "ws://" + host + ":" + port;
    }

    public int getIdleTimeoutMinutes() {
        ZeQiRuntimeProperties.RemoteBrowserProperties cfg = runtimeProperties.getRemoteBrowser();
        return (cfg != null && cfg.getIdleTimeoutMinutes() > 0) ? cfg.getIdleTimeoutMinutes() : 15;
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
     * 按需拉起本机回环 x11vnc + websockify 并等待端口就绪。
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
            if (!isAlive(x11vncProcess) && !isPortOpen(vncHost, vncPort, 200)) {
                log.info("按需启动容器内回环 x11vnc (display={}, listen={}:{})", display, vncHost, vncPort);
                ProcessBuilder pb = new ProcessBuilder(
                        "x11vnc",
                        "-display", display,
                        "-listen", vncHost,
                        "-rfbport", String.valueOf(vncPort),
                        "-forever",
                        "-shared",
                        "-nopw",
                        "-noxdamage",
                        "-xkb",
                        "-quiet"
                );
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                x11vncProcess = pb.start();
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
                websockifyProcess = pb.start();
                if (!waitForPort(wsHost, wsPort, 5000, websockifyProcess)) {
                    stopProcessQuietly(websockifyProcess);
                    websockifyProcess = null;
                    throw new IOException("websockify 启动超时，无法建立本地 VNC 隧道");
                }
            }
        }
    }

    /**
     * 定期检查投屏空闲时长：闲置超过 idleTimeoutMinutes（默认 15 分钟）自动停止 x11vnc 与 websockify，
     * 绝不关闭 Xvfb 或正在后台抓岗的 Chromium。
     */
    @Scheduled(fixedDelay = 30_000)
    public void stopStreamingIfIdle() {
        if (!runtimeProperties.isRemoteBrowserActive()) {
            return;
        }
        long idleLimitMs = TimeUnit.MINUTES.toMillis(getIdleTimeoutMinutes());
        long last = lastActivityMs.get();
        if (last <= 0L) {
            return;
        }
        long idleMs = clock.millis() - last;
        if (idleMs < idleLimitMs) {
            return;
        }
        synchronized (processLock) {
            if (!isAlive(x11vncProcess) && !isAlive(websockifyProcess)) {
                return;
            }
            if (activeConnections.get() > 0 && (clock.millis() - lastActivityMs.get()) < idleLimitMs) {
                return;
            }
            log.info("远程浏览器画布已空闲 {} 分钟（当前连接数 {}），自动停止 x11vnc/websockify 投屏进程（保留 Xvfb 与后台抓岗）",
                    TimeUnit.MILLISECONDS.toMinutes(idleMs), activeConnections.get());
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

    private static String normalizeLoopbackHost(String raw) {
        if (raw == null || raw.isBlank()) {
            return "127.0.0.1";
        }
        String trimmed = raw.trim();
        if ("127.0.0.1".equals(trimmed) || "localhost".equalsIgnoreCase(trimmed) || "::1".equals(trimmed)) {
            return trimmed;
        }
        // 安全防线：无论外部如何误配，强制收敛至回环地址，杜绝容器内裸露 VNC/websockify 端口
        log.warn("检测到非回环投屏监听地址 {}，出于安全红线已强制收口为 127.0.0.1", trimmed);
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
        try {
            p.destroy();
            if (!p.waitFor(3, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            p.destroyForcibly();
        } catch (Exception ignored) {
        }
    }
}
