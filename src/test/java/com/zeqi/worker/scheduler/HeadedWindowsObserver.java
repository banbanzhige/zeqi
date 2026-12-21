package com.zeqi.worker.scheduler;

import java.awt.*;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import javax.swing.JFrame;
import javax.swing.SwingUtilities;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Windows 有头用例专用观测器（纯 Java + tasklist + 原生 AWT 遮盖层，不依赖 PowerShell）。
 * 仅采样测试 JVM 新拉起的受控 Chromium 进程树 WorkingSet 与 CPU，不混入用户宿主机其他浏览器。
 */
final class HeadedWindowsObserver implements AutoCloseable {
    static {
        // 确保测试 JVM 启用原生窗口能力以构造真实遮挡窗，不依赖外部 PowerShell/notepad。
        if (System.getProperty("java.awt.headless") == null) {
            System.setProperty("java.awt.headless", "false");
        }
    }

    private static final Pattern CSV_ROW = Pattern.compile(
            "^\"[^\"]*\",\"(\\d+)\",\"[^\"]*\",\"[^\"]*\",\"([^\"]+)\"\\s*$");

    private ProcessHandle root;
    private java.nio.file.Path executablePath;
    private Set<Long> ignoredPids = Set.of();
    private volatile JFrame coverWindow;

    void bind(ProcessHandle browser, java.nio.file.Path executablePath, Set<Long> ignoredPids) {
        assertNotNull(browser, "必须提供受控 Chromium 主进程句柄");
        assertTrue(browser.isAlive(), "受控 Chromium 主进程未运行");
        this.root = browser;
        this.executablePath = executablePath;
        this.ignoredPids = ignoredPids != null ? Set.copyOf(ignoredPids) : Set.of();
    }

    String cover(int left, int top, int width, int height) throws Exception {
        if (GraphicsEnvironment.isHeadless()) {
            return "HEADLESS_SKIP";
        }
        int safeW = Math.max(width, 320);
        int safeH = Math.max(height, 240);
        SwingUtilities.invokeAndWait(() -> {
            disposeCoverOnEdt();
            JFrame frame = new JFrame("ZeQi local window cover");
            frame.setUndecorated(true);
            frame.setAlwaysOnTop(true);
            frame.setBounds(left, top, safeW, safeH);
            frame.setVisible(true);
            frame.toFront();
            coverWindow = frame;
        });
        Thread.sleep(350);
        return coverWindow != null && coverWindow.isShowing() ? "COVERED" : "UNCOVERED";
    }

    void uncover() throws Exception {
        if (GraphicsEnvironment.isHeadless()) return;
        SwingUtilities.invokeAndWait(this::disposeCoverOnEdt);
        Thread.sleep(200);
    }

    private void disposeCoverOnEdt() {
        if (coverWindow != null) {
            coverWindow.setVisible(false);
            coverWindow.dispose();
            coverWindow = null;
        }
    }

    private long sampleWorkingSetBytes(Map<Long, Long> cpu) throws IOException, InterruptedException {
        assertNotNull(root, "尚未绑定受控 Chromium 主进程");
        assertTrue(root.isAlive(), "受控 Chromium 主进程已退出");
        Set<Long> pids = new HashSet<>();
        try (var tree = Stream.concat(Stream.of(root), Stream.concat(root.descendants(),
                ProcessHandle.current().descendants().filter(p -> !ignoredPids.contains(p.pid())
                        && p.info().command().map(cmd -> {
                            try { return java.nio.file.Path.of(cmd).toRealPath().equals(executablePath); }
                            catch (IOException e) { return java.nio.file.Path.of(cmd).equals(executablePath); }
                        }).orElse(false))))) {
            tree.forEach(p -> {
                if (pids.add(p.pid())) {
                    p.info().totalCpuDuration().ifPresent(d -> cpu.put(p.pid(), d.toMillis()));
                }
            });
        }
        Process p = new ProcessBuilder("tasklist", "/FO", "CSV", "/NH")
                .redirectErrorStream(true)
                .start();
        long totalKb = 0;
        try (var reader = new BufferedReader(new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                Matcher m = CSV_ROW.matcher(line);
                if (!m.matches()) continue;
                long pid = Long.parseLong(m.group(1));
                if (!pids.contains(pid)) continue;
                String digits = m.group(2).replaceAll("[^0-9]", "");
                if (!digits.isEmpty()) {
                    totalKb += Long.parseLong(digits);
                }
            }
        }
        p.waitFor();
        return totalKb * 1024L;
    }

    record Stats(double idleMiB, double peakMiB, long cpuMillis, double cpuPercent, int samples) {}

    Stats measure(Runnable action) throws Exception {
        var cpu = new HashMap<Long, Long>();
        long idle = sampleWorkingSetBytes(cpu);
        long before = cpu.values().stream().mapToLong(Long::longValue).sum();
        long start = System.nanoTime();
        var running = new AtomicBoolean(true);
        try (var sampler = Executors.newVirtualThreadPerTaskExecutor()) {
            var read = sampler.submit(() -> {
                long peak = idle;
                int count = 0;
                do {
                    peak = Math.max(peak, sampleWorkingSetBytes(cpu));
                    count++;
                    Thread.sleep(120);
                } while (running.get());
                long used = Math.max(0L, cpu.values().stream().mapToLong(Long::longValue).sum() - before);
                long wall = Math.max(1L, Duration.ofNanos(System.nanoTime() - start).toMillis());
                assertTrue(cpu.containsKey(root.pid()), "未取得受控进程的 CPU 时间");
                return new Stats(idle / 1048576.0, peak / 1048576.0, used,
                        100.0 * used / wall / Runtime.getRuntime().availableProcessors(), count);
            });
            try { action.run(); } finally { running.set(false); }
            return read.get();
        }
    }

    @Override
    public void close() throws Exception {
        uncover();
    }
}
