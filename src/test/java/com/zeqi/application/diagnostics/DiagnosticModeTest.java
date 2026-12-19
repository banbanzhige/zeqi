package com.zeqi.application.diagnostics;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.info.BuildProperties;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Optional;
import java.util.Properties;

import static com.zeqi.application.diagnostics.DiagnosticMode.*;
import static org.junit.jupiter.api.Assertions.*;

class DiagnosticModeTest {
    @TempDir Path root;

    private BrowserDiagnosticsService start(String version) {
        var properties = new Properties();
        properties.setProperty("version", version);
        var service = new BrowserDiagnosticsService(null, Optional.of(new BuildProperties(properties)));
        var runtime = new ZeQiRuntimeProperties();
        runtime.setDataDir(root.toString());
        service.restoreHistory(runtime);
        return service;
    }

    @Test
    void onlyBetaDefaultsToDetailed() {
        assertEquals(DETAILED, start("1.1.10-beta.3").mode());
        for (String version : new String[]{"1.1.10", "1.1.10+beta", "1.1.10-rc.1", "", "beta"}) {
            assertEquals(BASIC, start(version).mode());
        }
        assertEquals(BASIC, new BrowserDiagnosticsService(null, Optional.empty()).mode());
    }

    @Test
    void stableNeverInheritsDetailedModeOrProgressFromBeta() throws Exception {
        var beta = start("1.1.10-beta.3");
        beta.setMode(BASIC);
        beta.setMode(DETAILED);
        for (int i = 0; i < 350; i++) {
            beta.record("51job", "DELIVER_DIAG", "INFO", "JOB51_RECEIPT_WAIT", "detail", Map.of("index", i));
        }
        var file = root.resolve("diagnostics/delivery-history.json");
        assertFalse(Files.exists(file));
        beta.flushHistory();
        assertEquals(300, start("1.1.10-beta.4").getEventCount());
        var stable = start("1.1.10");
        assertEquals(BASIC, stable.mode());
        assertEquals(0, stable.getEventCount());
        stable.record("51job", "LOGIN_DIAG", "WARN", "JOB51_LOGIN_API_ERR", "detail", Map.of());
        stable.record("51job", "DELIVER_DIAG", "WARN", "BATCH_ITEM_TIMEOUT", "detail",
                Map.of("elapsedMs", 123, "pagePath", "detail"));
        assertEquals(1, stable.getEventCount());
        var event = stable.getRecentEvents(1).getFirst();
        assertFalse(event.summary().contains("detail"));
        assertEquals(Map.of("elapsedMs", 123L), event.meta());
        stable.flushHistory();
        assertFalse(Files.readString(file).contains("JOB51_RECEIPT_WAIT"));
        stable.setMode(DETAILED);
        assertTrue(stable.isDetailedEnabled());
        assertEquals(BASIC, stable.startupMode());
        assertEquals(BASIC, start("1.1.10").mode());
    }

    @Test
    void offPersistsAndSuppressesWritesEvenOnBeta() throws Exception {
        var service = start("1.1.10");
        service.setMode(OFF);
        service.record("boss", "AUTH_TRANSITION", "WARN", "SESSION_LOST", "test", Map.of());
        service.flushHistory();
        assertEquals(0, service.getEventCount());
        assertFalse(Files.exists(root.resolve("diagnostics/delivery-history.json")));
        service.setMode(DETAILED);
        assertEquals(OFF, service.startupMode());
        assertEquals(OFF, start("1.1.10-beta.3").mode());
        service.setMode(BASIC);
        assertEquals(BASIC, start("1.1.10-beta.3").mode());
    }

    @Test
    void gxrcHonorsDiagnosticWhitelistAndBasicModeRestrictions() throws Exception {
        var stable = start("1.1.10");
        assertEquals(BASIC, stable.mode());
        stable.record("gxrc", "LOGIN_DIAG", "WARN", "GXRC_LOGIN_PROBE", "sensitive detail", Map.of());
        stable.record("gxrc", "COMM_SYNC_DIAG", "INFO", "COMM_INGEST_SUMMARY", "sensitive detail",
                Map.of("fetched", 3, "rawBody", "should-be-dropped"));
        assertEquals(1, stable.getEventCount());
        var ev = stable.getRecentEvents(1).getFirst();
        assertEquals("gxrc", ev.platform());
        assertEquals(Map.of("fetched", 3L), ev.meta());
        stable.flushHistory();
        assertEquals(1, start("1.1.10").getEventCount());
    }

    @Test
    void releaseDiagnosticsCheckerBlocksDbSidecarsSqliteAndNestedTemplatePaths() throws Exception {
        Path script = Path.of("scripts/CheckReleaseDiagnostics.java").toAbsolutePath();
        assertTrue(Files.isRegularFile(script), "CheckReleaseDiagnostics.java 应存在");
        Path classesDir = root.resolve("checker-classes");
        Files.createDirectories(classesDir);

        var compiler = javax.tools.ToolProvider.getSystemJavaCompiler();
        assertNotNull(compiler);
        int rc = compiler.run(null, null, null, "-d", classesDir.toString(), script.toString());
        assertEquals(0, rc, "CheckReleaseDiagnostics.java 编译失败");

        try (var cl = new java.net.URLClassLoader(new java.net.URL[]{classesDir.toUri().toURL()})) {
            Class<?> checker = Class.forName("CheckReleaseDiagnostics", true, cl);
            var checkName = checker.getDeclaredMethod("checkName", String.class, String.class);
            checkName.setAccessible(true);

            // 精确匹配的白名单模板库路径允许通过
            assertDoesNotThrow(() -> checkName.invoke(null, "ZeQi-Portable-Full/app/template/zeqi.db", "ZeQi-Portable-Full/app/template/zeqi.db"));
            assertDoesNotThrow(() -> checkName.invoke(null, "app/template/zeqi.db", "app/template/zeqi.db"));

            // 嵌套伪装路径、JAR 内模板库、WAL/SHM/Journal、sqlite3、.env.* 均必须拦截
            String[][] forbidden = {
                    {"ZeQi-Portable-Full/extra/app/template/zeqi.db", "ZeQi-Portable-Full/app/template/zeqi.db"},
                    {"app/template/zeqi.db", null},
                    {"ZeQi-Portable-Full/app/template/zeqi.db-wal", "ZeQi-Portable-Full/app/template/zeqi.db"},
                    {"ZeQi-Portable-Full/app/template/zeqi.db-shm", "ZeQi-Portable-Full/app/template/zeqi.db"},
                    {"ZeQi-Portable-Full/data/zeqi.db-journal", "ZeQi-Portable-Full/app/template/zeqi.db"},
                    {"ZeQi-Portable-Full/data/user.sqlite", "ZeQi-Portable-Full/app/template/zeqi.db"},
                    {"ZeQi-Portable-Full/data/user.sqlite3", "ZeQi-Portable-Full/app/template/zeqi.db"},
                    {"ZeQi-Portable-Full/.env.local", "ZeQi-Portable-Full/app/template/zeqi.db"},
                    {"BOOT-INF/classes/.env.production", null}
            };
            for (String[] pair : forbidden) {
                var ex = assertThrows(java.lang.reflect.InvocationTargetException.class,
                        () -> checkName.invoke(null, pair[0], pair[1]),
                        "敏感或非法发布文件必须被拦截: " + pair[0]);
                assertInstanceOf(java.io.IOException.class, ex.getCause());
            }
        }
    }
}
