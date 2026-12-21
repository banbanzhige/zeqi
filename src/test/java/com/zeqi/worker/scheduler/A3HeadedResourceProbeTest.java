package com.zeqi.worker.scheduler;

import com.microsoft.playwright.*;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** A3 本机有头资源校准。默认不运行，避免日常测试抢占用户桌面。 */
@EnabledIfEnvironmentVariable(named = "ZEQI_A3_HEADED", matches = "true")
class A3HeadedResourceProbeTest {
    @Test
    void headedCapacityAndWindowStatesProduceLocalEvidence() throws Exception {
        String chrome = System.getenv("BOSS_TEST_CHROME");
        assertTrue(chrome != null && !chrome.isBlank());
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        var httpTasks = Executors.newVirtualThreadPerTaskExecutor();
        server.setExecutor(httpTasks);
        server.createContext("/", exchange -> {
            try (exchange) {
                byte[] body = "<html><body>A3 local headed probe</body></html>".getBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/html; charset=utf-8");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.createContext("/read", exchange -> {
            try (exchange) {
                try { Thread.sleep(180); } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
                byte[] body = "ok".getBytes();
                exchange.getResponseHeaders().set("Content-Type", "text/plain");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            }
        });
        server.start();
        long baseline = chromeWorkingSetMb();
        try (Playwright playwright = Playwright.create(new Playwright.CreateOptions()
                .setEnv(Map.of("PLAYWRIGHT_SKIP_BROWSER_DOWNLOAD", "1")));
             Browser browser = playwright.chromium().launch(new BrowserType.LaunchOptions()
                     .setExecutablePath(Path.of(chrome)).setHeadless(false)
                     .setArgs(List.of("--window-size=1200,850", "--disable-first-run-ui")))) {
            BrowserContext context = browser.newContext();
            int port = server.getAddress().getPort();
            for (int capacity : List.of(1, 2, 3, 6)) {
                List<Page> pages = new ArrayList<>();
                for (int i = 0; i < capacity; i++) pages.add(context.newPage());
                for (Page page : pages) page.navigate("http://127.0.0.1:" + port + "/");
                pages.getFirst().bringToFront();
                long start = System.nanoTime();
                @SuppressWarnings("unchecked")
                List<?> rawElapsed = (List<?>) pages.getFirst().evaluate("async n => { const t=performance.now(); "
                        + "const values=await Promise.all(Array.from({length:n}, async (_, i) => { const s=performance.now(); "
                        + "await fetch('/read?slot=' + i + '&nonce=' + crypto.randomUUID(), {cache:'no-store'}); return performance.now()-s; })); return values; }", capacity);
                List<Double> elapsed = rawElapsed.stream().map(value -> ((Number) value).doubleValue()).toList();
                long duration = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - start);
                long rss = chromeWorkingSetMb();
                System.out.printf("A3_HEADED capacity=%s state=current-tab pages=%d elapsedMs=%d firstMs=%.1f lastMs=%.1f rssDeltaMb=%d%n",
                        capacity == 6 ? "ALL" : capacity, capacity, duration,
                        elapsed.stream().mapToDouble(Double::doubleValue).min().orElse(0),
                        elapsed.stream().mapToDouble(Double::doubleValue).max().orElse(0), rss - baseline);
                for (Page page : pages) page.close();
            }
            Page guide = context.newPage();
            guide.navigate("http://127.0.0.1:" + port + "/controlled-browser-guide");
            Page active = context.newPage();
            Page background = context.newPage();
            active.navigate("http://127.0.0.1:" + port + "/");
            background.navigate("http://127.0.0.1:" + port + "/");
            active.bringToFront();
            System.out.printf("A3_HEADED state=non-active-tab elapsedMs=%.1f rssDeltaMb=%d%n",
                    ((Number) background.evaluate("async () => { const t=performance.now(); await fetch('/read?slot=background-1&nonce=' + crypto.randomUUID(), {cache:'no-store'}); return performance.now()-t; }")).doubleValue(),
                    chromeWorkingSetMb() - baseline);
            Process covered = new ProcessBuilder("notepad.exe").start();
            Thread.sleep(500);
            System.out.printf("A3_HEADED state=covered-window elapsedMs=%.1f rssDeltaMb=%d%n",
                    ((Number) background.evaluate("async () => { const t=performance.now(); await fetch('/read?slot=covered&nonce=' + crypto.randomUUID(), {cache:'no-store'}); return performance.now()-t; }")).doubleValue(),
                    chromeWorkingSetMb() - baseline);
            covered.destroy();
            minimizeChrome();
            double minimizedElapsed = ((Number) active.evaluate("async () => { const t=performance.now(); await fetch('/read?slot=minimized&nonce=' + crypto.randomUUID(), {cache:'no-store'}); return performance.now()-t; }")).doubleValue();
            restoreChrome();
            System.out.printf("A3_HEADED state=minimized-during-request elapsedMs=%.1f rssDeltaMb=%d guideUrl=%s%n",
                    minimizedElapsed,
                    chromeWorkingSetMb() - baseline, guide.url());
            active.close();
            background.close();
            assertTrue(guide.url().contains("/controlled-browser-guide"), "T-52 提醒页不得被采集页误导航");
            guide.close();
            context.close();
        } finally {
            server.stop(0);
            httpTasks.close();
        }
    }

    private static long chromeWorkingSetMb() {
        try {
            Process p = new ProcessBuilder("powershell.exe", "-NoProfile", "-Command",
                    "[math]::Round(((Get-Process chrome -ErrorAction SilentlyContinue | Measure-Object WorkingSet64 -Sum).Sum / 1MB),1)")
                    .redirectErrorStream(true).start();
            try (BufferedReader reader = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                String value = reader.readLine();
                p.waitFor(2, TimeUnit.SECONDS);
                return value == null ? 0 : Math.round(Double.parseDouble(value));
            }
        } catch (Exception ignored) {
            return 0;
        }
    }

    private static void minimizeChrome() {
        String type = "using System; using System.Runtime.InteropServices; public static class A3Win { "
                + "[DllImport(\"user32.dll\")] public static extern bool ShowWindowAsync(IntPtr hWnd, int nCmdShow); }";
        String command = "Add-Type -TypeDefinition '" + type + "'; "
                + "$p=Get-Process chrome | ? MainWindowHandle | select -First 1; "
                + "[A3Win]::ShowWindowAsync($p.MainWindowHandle,6) | Out-Null; "
                ;
        try { new ProcessBuilder("powershell.exe", "-NoProfile", "-Command", command).start().waitFor(3, TimeUnit.SECONDS); }
        catch (Exception ignored) { }
    }

    private static void restoreChrome() {
        String type = "using System; using System.Runtime.InteropServices; public static class A3Win { "
                + "[DllImport(\"user32.dll\")] public static extern bool ShowWindowAsync(IntPtr hWnd, int nCmdShow); }";
        String command = "Add-Type -TypeDefinition '" + type + "'; "
                + "$p=Get-Process chrome | ? MainWindowHandle | select -First 1; "
                + "[A3Win]::ShowWindowAsync($p.MainWindowHandle,9) | Out-Null";
        try { new ProcessBuilder("powershell.exe", "-NoProfile", "-Command", command).start().waitFor(3, TimeUnit.SECONDS); }
        catch (Exception ignored) { }
    }
}
