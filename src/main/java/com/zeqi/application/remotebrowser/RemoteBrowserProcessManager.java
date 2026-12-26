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
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 容器内远程浏览器投屏进程（x11vnc + websockify）按需懒启动与空闲自动回收管理器。
 * <p>
 * <ul>
 *     <li>严禁对外暴露 VNC/noVNC 端口：x11vnc 仅监听 IPv4 回环 127.0.0.1:5900（显式附带 {@code -localhost -no6}），
 *         websockify 仅监听 127.0.0.1:6080，拒绝静默复用非受管端口监听进程；</li>
 *     <li>按需拉起：未打开远程扫码画布时不启动 x11vnc 与 websockify；</li>
 *     <li>空闲 15 分钟自动回收：使用独立轻量守护线程巡检，不阻塞 Spring 公共单线程调度器，
 *         且仅停止投屏进程，绝不关闭 Xvfb 与正在后台抓岗的 Chromium。</li>
 * </ul>
 */
@Slf4j
@Service
public class RemoteBrowserProcessManager {

    static final int DEFAULT_MAX_CONCURRENT_CONNECTIONS = 4;
    private static final Pattern DISPLAY_NUM_PATTERN = Pattern.compile("^:([0-9]+)(?:\\.[0-9]+)?$");

    private final ZeQiRuntimeProperties runtimeProperties;
    private final Clock clock;
    private final int maxConcurrentConnections;
    private final BooleanSupplier displayReadyProbe;
    private final Object processLock = new Object();
    private final AtomicInteger activeConnections = new AtomicInteger(0);
    private final AtomicLong lastActivityMs = new AtomicLong(0L);

    private volatile ScheduledExecutorService idleReaper;
    private volatile boolean shuttingDown = false;
    private volatile Process x11vncProcess;
    private volatile Process websockifyProcess;

    @Autowired
    public RemoteBrowserProcessManager(ZeQiRuntimeProperties runtimeProperties) {
        this(runtimeProperties, Clock.systemUTC(), DEFAULT_MAX_CONCURRENT_CONNECTIONS, null);
    }

    RemoteBrowserProcessManager(ZeQiRuntimeProperties runtimeProperties, Clock clock) {
        this(runtimeProperties, clock, DEFAULT_MAX_CONCURRENT_CONNECTIONS, null);
    }

    RemoteBrowserProcessManager(
            ZeQiRuntimeProperties runtimeProperties,
            Clock clock,
            int maxConcurrentConnections
    ) {
        this(runtimeProperties, clock, maxConcurrentConnections, null);
    }

    RemoteBrowserProcessManager(
            ZeQiRuntimeProperties runtimeProperties,
            Clock clock,
            int maxConcurrentConnections,
            BooleanSupplier displayReadyProbe
    ) {
        this.runtimeProperties = runtimeProperties != null ? runtimeProperties : new ZeQiRuntimeProperties();
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.maxConcurrentConnections = Math.max(1, maxConcurrentConnections);
        this.displayReadyProbe = displayReadyProbe != null
                ? displayReadyProbe
                : () -> isDisplaySocketReady(this.runtimeProperties);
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
        return runtimeProperties.isRemoteBrowserActive()
                && isViewerReady()
                && isDisplayReady();
    }

    public boolean isViewerReady() {
        Path novncRoot = resolveNovncRoot();
        Path vncHtml = novncRoot.resolve("vnc.html");
        return Files.isDirectory(novncRoot)
                && Files.isRegularFile(vncHtml)
                && Files.isReadable(vncHtml);
    }

    public boolean isDisplayReady() {
        return displayReadyProbe.getAsBoolean();
    }

    public static boolean isDisplaySocketReady(ZeQiRuntimeProperties props) {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("linux")) {
            return true;
        }
        String display = (props != null && props.getRemoteBrowser() != null
                && props.getRemoteBrowser().getDisplay() != null
                && !props.getRemoteBrowser().getDisplay().isBlank())
                ? props.getRemoteBrowser().getDisplay().trim()
                : ":99";
        Matcher m = DISPLAY_NUM_PATTERN.matcher(display);
        if (!m.matches()) {
            return false;
        }
        return Files.exists(Path.of("/tmp/.X11-unix/X" + m.group(1)));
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
        if (shuttingDown) {
            return false;
        }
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

    /**
     * 无锁读取当前受控投屏进程存活状态，避免启动阻塞期间拖慢状态查询接口。
     */
    public boolean isStreamingActive() {
        return isAlive(x11vncProcess) && isAlive(websockifyProcess);
    }

    /**
     * 按需拉起本机 IPv4 回环 x11vnc + websockify 并等待端口就绪。
     */
    public void ensureStreamingReady() throws IOException {
        if (shuttingDown) {
            throw new IllegalStateException("远程浏览器投屏服务正在关闭");
        }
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
            if (shuttingDown) {
                throw new IllegalStateException("远程浏览器投屏服务正在关闭");
            }
            touchActivity();
            boolean startedX11vnc = false;
            if (!isAlive(x11vncProcess)) {
                verifyLinuxXvfbSocketReady(display);
                // 禁止静默复用非本进程管理的端口占用者，防止 --network=host 或端口冲突时桥接到未知本机服务
                if (isPortOpen(vncHost, vncPort, 200)) {
                    throw new IOException("本地 VNC 端口 " + vncHost + ":" + vncPort + " 已被其他进程占用，拒绝静默复用");
                }
                log.info("按需启动容器内回环 x11vnc (display={}, listen={}:{})", display, vncHost, vncPort);
                ProcessBuilder pb = new ProcessBuilder(buildX11vncCommand(display, vncHost, vncPort));
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                Process launched = pb.start();
                x11vncProcess = launched;
                startedX11vnc = true;
                if (!waitForPort(vncHost, vncPort, 5000, launched)) {
                    stopProcessQuietly(launched);
                    x11vncProcess = null;
                    throw new IOException("x11vnc 启动超时，请确认 Xvfb (" + display + ") 正常运行");
                }
            }

            if (!isAlive(websockifyProcess)) {
                if (isPortOpen(wsHost, wsPort, 200)) {
                    if (startedX11vnc) {
                        stopProcessQuietly(x11vncProcess);
                        x11vncProcess = null;
                    }
                    throw new IOException("本地 websockify 端口 " + wsHost + ":" + wsPort + " 已被其他进程占用，拒绝静默复用");
                }
                log.info("按需启动容器内回环 websockify ({}:{} -> {}:{})", wsHost, wsPort, vncHost, vncPort);
                ProcessBuilder pb = new ProcessBuilder(
                        "websockify",
                        wsHost + ":" + wsPort,
                        vncHost + ":" + vncPort
                );
                pb.redirectErrorStream(true);
                pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
                Process launched;
                try {
                    launched = pb.start();
                    websockifyProcess = launched;
                } catch (IOException e) {
                    if (startedX11vnc) {
                        stopProcessQuietly(x11vncProcess);
                        x11vncProcess = null;
                    }
                    throw e;
                }
                if (!waitForPort(wsHost, wsPort, 5000, launched)) {
                    stopProcessQuietly(launched);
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

    private static void verifyLinuxXvfbSocketReady(String display) throws IOException {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (!os.contains("linux")) {
            return;
        }
        Matcher m = DISPLAY_NUM_PATTERN.matcher(display != null ? display.trim() : "");
        if (!m.matches()) {
            return;
        }
        Path socketPath = Path.of("/tmp/.X11-unix/X" + m.group(1));
        if (!Files.exists(socketPath)) {
            throw new IOException("容器内虚拟显示 Xvfb (" + display + ") 未运行或已退出，请重启容器并检查日志");
        }
    }

    /**
     * 定期检查投屏空闲时长：闲置超过 idleTimeoutMinutes（默认 15 分钟）自动停止 x11vnc 与 websockify，
     * 绝不关闭 Xvfb 或正在后台抓岗的 Chromium。
     */
    public void stopStreamingIfIdle() {
        if (shuttingDown || !runtimeProperties.isRemoteBrowserActive()) {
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
        shuttingDown = true;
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
        boolean viewerReady = active && isViewerReady();
        boolean displayReady = active && isDisplayReady();
        boolean available = viewerReady && displayReady;
        ZeQiRuntimeProperties.RemoteBrowserProperties cfg = runtimeProperties.getRemoteBrowser();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("success", true);
        out.put("available", available);
        out.put("enabled", active);
        out.put("viewerReady", viewerReady);
        out.put("displayReady", displayReady);
        out.put("runMode", runtimeProperties.getResolvedRunMode().name());
        out.put("streamingActive", active && isStreamingActive());
        out.put("activeConnections", activeConnections.get());
        out.put("idleTimeoutMinutes", getIdleTimeoutMinutes());
        out.put("screenResolution", cfg != null ? cfg.getScreenResolution() : "1366x860x24");
        out.put("sandboxDisabled", runtimeProperties.getBrowser() != null && runtimeProperties.getBrowser().isNoSandbox());
        out.put("viewerUrl", available ? "/remote-browser/vnc.html?path=api/remote-browser/ws&autoconnect=1&resize=scale&show_dot=1&reconnect=0" : null);
        out.put("wsPath", available ? "/api/remote-browser/ws" : null);
        return out;
    }

    void attachProcessesForTest(Process x11vnc, Process websockify) {
        synchronized (processLock) {
            this.x11vncProcess = x11vnc;
            this.websockifyProcess = websockify;
        }
    }

    private void stopStreamingLocked() {
        Process ws = this.websockifyProcess;
        this.websockifyProcess = null;
        if (ws != null) {
            stopProcessQuietly(ws);
        }
        Process vnc = this.x11vncProcess;
        this.x11vncProcess = null;
        if (vnc != null) {
            stopProcessQuietly(vnc);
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

    private boolean waitForPort(String host, int port, long maxWaitMs, Process proc) {
        long deadlineNanos = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(maxWaitMs);
        while (System.nanoTime() < deadlineNanos) {
            if (shuttingDown || (proc != null && !proc.isAlive())) {
                return false;
            }
            if (isPortOpen(host, port, 250)) {
                return !shuttingDown && (proc == null || proc.isAlive());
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
        return !shuttingDown && (proc == null || proc.isAlive()) && isPortOpen(host, port, 250);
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
