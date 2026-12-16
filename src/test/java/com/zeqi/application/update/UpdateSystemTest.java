package com.zeqi.application.update;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zeqi.application.config.CorsConfig;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.update.UpdateModels.ManifestComponent;
import com.zeqi.application.update.UpdateModels.PendingUpdateDescriptor;
import com.zeqi.application.update.UpdateModels.UpdateManifest;
import com.zeqi.application.update.UpdateModels.UpdateStatusDto;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.sqlite.SQLiteDataSource;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.Signature;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.options;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class UpdateSystemTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void ed25519VerifyAcceptsValidSignatureAndRejectsTampering() throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] payload = "{\"version\":\"1.4.1\"}".getBytes(StandardCharsets.UTF_8);
        String sig = signBase64(kp.getPrivate(), payload);

        assertTrue(UpdateTrustAnchor.verifyEd25519Base64(kp.getPublic(), payload, sig));

        byte[] tampered = "{\"version\":\"1.4.2\"}".getBytes(StandardCharsets.UTF_8);
        assertFalse(UpdateTrustAnchor.verifyEd25519Base64(kp.getPublic(), tampered, sig));
        assertFalse(UpdateTrustAnchor.verifyEd25519Base64(kp.getPublic(), payload, "invalid-base64!"));

        // 校验生产公钥可正常解码与还原
        byte[] rawProd = UpdateTrustAnchor.extractRawPublicKey(UpdateTrustAnchor.productionPublicKey());
        assertEquals(32, rawProd.length);
        assertEquals(UpdateTrustAnchor.PRODUCTION_PUBLIC_KEY_BASE64, Base64.getEncoder().encodeToString(rawProd));
    }

    @Test
    void versionComparisonHandlesSemverAndPrerelease() {
        assertTrue(UpdateModels.compareVersions("1.4.1", "1.4.0") > 0);
        assertTrue(UpdateModels.compareVersions("v1.10.0", "1.4.9") > 0);
        assertTrue(UpdateModels.compareVersions("1.4.0", "1.4.0-rc1") > 0);
        assertEquals(0, UpdateModels.compareVersions("v1.4.0", "1.4.0"));
        assertTrue(UpdateModels.compareVersions("1.3.9", "1.4.0") < 0);
        assertTrue(UpdateModels.compareVersions("1.4.1-rc.10", "1.4.1-rc.9") > 0);
        assertTrue(UpdateModels.compareVersions("1.4.1-rc.9", "1.4.1-rc.beta") < 0);
        assertEquals(0, UpdateModels.compareVersions("1.4.1+2026.12", "1.4.1+other"));
        assertTrue(UpdateModels.isValidVersion("v1.4.1-rc.10+build-1"));
        assertFalse(UpdateModels.isValidVersion("1.4.1-rc.01"));
    }

    @Test
    void targetWhitelistRejectsTraversalDataDirAndUnknownPaths() {
        ManifestComponent dataTarget = ManifestComponent.builder()
                .kind("file").target("data/zeqi.db").sha256("a".repeat(64)).size(10).build();
        assertThrows(IOException.class, () -> UpdateService.validateTargetWhitelist("evil", dataTarget));

        ManifestComponent traversal = ManifestComponent.builder()
                .kind("file").target("../ZeQi.exe").sha256("a".repeat(64)).size(10).build();
        assertThrows(IOException.class, () -> UpdateService.validateTargetWhitelist("evil", traversal));

        ManifestComponent goodApp = ManifestComponent.builder()
                .kind("file").target("app/zeqi.jar").sha256("a".repeat(64)).size(10).build();
        assertDoesNotThrow(() -> UpdateService.validateTargetWhitelist("app", goodApp));
    }

    @Test
    void fullCheckDownloadMirrorFallbackBackupAndApplyFlow(@TempDir(factory = UpdateSystemTest.RealPathTempDir.class) Path tempDir) throws Exception {
        // 1. 构造模拟便携目录与带活跃 WAL 的 SQLite 库
        Path workDir = tempDir.resolve("ZeQi-Portable");
        Path dataDir = workDir.resolve("data");
        Files.createDirectories(workDir.resolve("app"));
        Files.createDirectories(workDir.resolve("runtime").resolve("patchright-driver"));
        Files.createDirectories(workDir.resolve("runtime/patchright-driver/package"));
        Files.writeString(workDir.resolve("runtime/patchright-driver/package/cli.js"), "driver-fixture");
        Files.createDirectories(dataDir.resolve("db"));

        Files.writeString(workDir.resolve("app").resolve("zeqi.jar"), "OLD-JAR-140", StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("runtime").resolve("patchright-driver").resolve(".version"), "1.62.1", StandardCharsets.UTF_8);
        Path dbFile = dataDir.resolve("db").resolve("zeqi.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toString().replace('\\', '/'));
             Statement s = c.createStatement()) {
            s.execute("PRAGMA journal_mode=WAL");
            s.execute("CREATE TABLE user_note (id INT, note TEXT)");
            s.execute("INSERT INTO user_note VALUES (1, 'keep-my-resume-safe')");
        }

        // 2. 构造本地模拟 Release HTTP 服务（镜像 1 故意返回 500，镜像 2 支持 Range 断点续传）
        byte[] newJarBytes = ("NEW-JAR-141-" + "X".repeat(8192)).getBytes(StandardCharsets.UTF_8);
        String newJarSha = UpdateTrustAnchor.sha256Hex(newJarBytes);
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        int port = server.getAddress().getPort();
        String baseUrl = "http://127.0.0.1:" + port;

        Map<String, ManifestComponent> comps = new LinkedHashMap<>();
        comps.put("app", ManifestComponent.builder()
                .version("1.4.1")
                .kind("file")
                .target("app/zeqi.jar")
                .asset("zeqi-app-v1.4.1.jar")
                .size(newJarBytes.length)
                .sha256(newJarSha)
                .build());
        // patchright 版本未变（1.62.1），应被自动跳过零下载
        comps.put("patchright", ManifestComponent.builder()
                .version("1.62.1")
                .kind("zip-dir")
                .target("runtime/patchright-driver")
                .asset("zeqi-patchright-v1.62.1.zip")
                .size(5000000)
                .sha256("b".repeat(64))
                .build());

        UpdateManifest manifest = UpdateManifest.builder()
                .schemaVersion(1)
                .version("1.4.1")
                .publishedAt("2026-12-01T00:00:00Z")
                .minShellVersion("1.1.0")
                .releasePageUrl("https://github.com/banbanzhige/zeqi/releases/tag/v1.4.1")
                .fullPackageUrl("https://github.com/banbanzhige/zeqi/releases/download/v1.4.1/full.zip")
                .highlights(List.of("修复选择器并加速启动"))
                .mirrors(List.of(
                        baseUrl + "/broken-mirror/{tag}/{asset}",
                        baseUrl + "/good-mirror/{tag}/{asset}"
                ))
                .components(comps)
                .build();
        byte[] manifestBytes = MAPPER.writeValueAsBytes(manifest);
        String sigBase64 = signBase64(kp.getPrivate(), manifestBytes);

        server.createContext("/manifest.json", ex -> {
            ex.sendResponseHeaders(200, manifestBytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(manifestBytes);
            }
        });
        server.createContext("/manifest.json.sig", ex -> {
            byte[] b = sigBase64.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(b);
            }
        });
        server.createContext("/broken-mirror/v1.4.1/zeqi-app-v1.4.1.jar", ex -> {
            ex.sendResponseHeaders(500, -1);
            ex.close();
        });
        AtomicInteger rangeRequests = new AtomicInteger(0);
        AtomicInteger fullRequests = new AtomicInteger(0);
        server.createContext("/good-mirror/v1.4.1/zeqi-app-v1.4.1.jar", ex -> {
            String range = ex.getRequestHeaders().getFirst("Range");
            if (range != null && range.startsWith("bytes=")) {
                rangeRequests.incrementAndGet();
                int start = Integer.parseInt(range.substring("bytes=".length(), range.indexOf('-')));
                int len = newJarBytes.length - start;
                ex.getResponseHeaders().add("Content-Range", "bytes " + start + "-" + (newJarBytes.length - 1) + "/" + newJarBytes.length);
                ex.sendResponseHeaders(206, len);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(newJarBytes, start, len);
                }
            } else {
                fullRequests.incrementAndGet();
                ex.sendResponseHeaders(200, newJarBytes.length);
                try (OutputStream os = ex.getResponseBody()) {
                    os.write(newJarBytes);
                }
            }
        });
        server.start();

        try {
            ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
            props.setRunMode("desktop");
            props.setDataDir(dataDir.toString());
            props.getUpdate().setManifestUrl(baseUrl + "/manifest.json");
            props.getUpdate().setManifestSigUrl(baseUrl + "/manifest.json.sig");
            props.getUpdate().setShellVersion("1.1.0");
            props.getUpdate().setUpdaterProtocol(1);

            AtomicInteger triggeredExitCode = new AtomicInteger(-1);
            AtomicReference<String> busyReason = new AtomicReference<>(null);
            UpdateService service = new UpdateService(
                    props,
                    workDir,
                    "1.4.0",
                    kp.getPublic(),
                    new UpdateMirrorDownloader(true),
                    triggeredExitCode::set,
                    busyReason::get
            );
            service.overridePlatformForTest("win", "x64");

            // 换源后不兼容的分片需要在同一有效镜像从零重试。
            Path stagingDir = dataDir.resolve(".updater").resolve("staging").resolve("1.4.1");
            Files.createDirectories(stagingDir);
            Files.write(stagingDir.resolve("zeqi-app-v1.4.1.jar.part"), new byte[1024]);

            // Check 更新：仅应检测出 app 变化，跳过未变的 patchright
            UpdateStatusDto checked = service.checkForUpdates(true);
            assertEquals("AVAILABLE", checked.getState());
            assertTrue(checked.isUpdateAvailable());
            assertTrue(checked.isAutoApplySupported());
            assertEquals(1, checked.getChangedComponents().size());
            assertEquals("app", checked.getChangedComponents().get(0).getId());
            assertEquals(newJarBytes.length, checked.getTotalDownloadBytes());
            props.getUpdate().setUpdaterProtocol(0);
            assertFalse(service.getStatus().isAutoApplySupported());
            props.getUpdate().setUpdaterProtocol(1);
            props.getUpdate().setEnabled(false);
            assertFalse(service.getStatus().isAutoApplySupported(), "总更新开关关闭时绝不能宣称支持自动应用更新");
            props.getUpdate().setEnabled(true);

            // 触发异步下载并等待 READY_TO_APPLY
            service.startDownload();
            long deadline = System.currentTimeMillis() + 10_000;
            UpdateStatusDto status = service.getStatus();
            while (System.currentTimeMillis() < deadline && !"READY_TO_APPLY".equals(status.getState())) {
                assertNotEquals("ERROR", status.getState(), "unexpected error: " + status.getErrorMessage());
                Thread.sleep(50);
                status = service.getStatus();
            }
            assertEquals("READY_TO_APPLY", status.getState());
            assertEquals(100, status.getProgressPercent());
            assertTrue(rangeRequests.get() >= 1, "应命中 Range 断点续传");
            assertEquals(1, fullRequests.get(), "最后一个有效源应重新下载完整文件");

            // 有活跃抓岗任务时必须拦截应用更新
            busyReason.set("Boss 直聘采集任务正在运行中");
            assertThrows(UpdateService.BusyTaskException.class, () -> service.applyUpdate("NOW"));
            assertEquals(-1, triggeredExitCode.get());

            // 释放忙碌后应用更新：应自动 VACUUM INTO 备份 DB、写出 pending-update.json 并触发退出码 42
            busyReason.set(null);
            Map<String, Object> applyResp = service.applyUpdate("NOW");
            assertEquals(true, applyResp.get("success"));
            assertEquals(UpdateTrustAnchor.EXIT_CODE_APPLY_UPDATE, triggeredExitCode.get());

            Path pendingFile = dataDir.resolve(".updater").resolve("pending-update.json");
            assertTrue(Files.isRegularFile(pendingFile));
            PendingUpdateDescriptor pending = MAPPER.readValue(pendingFile.toFile(), PendingUpdateDescriptor.class);
            assertEquals("1.4.1", pending.getTargetVersion());
            assertNotNull(pending.getDbBackupPath());

            Path backupDb = dataDir.resolve(pending.getDbBackupPath());
            assertTrue(Files.isRegularFile(backupDb));
            try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + backupDb.toString().replace('\\', '/'));
                 Statement s = c.createStatement();
                 ResultSet rs = s.executeQuery("SELECT note FROM user_note WHERE id = 1")) {
                assertTrue(rs.next());
                assertEquals("keep-my-resume-safe", rs.getString(1));
            }
            service.shutdownExecutors();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void backupRotationKeepsAtMostFivePreUpdateSnapshots(@TempDir(factory = UpdateSystemTest.RealPathTempDir.class) Path tempDir) throws Exception {
        Path workDir = tempDir.resolve("ZeQi");
        Path dataDir = workDir.resolve("data");
        Files.createDirectories(dataDir.resolve("db"));
        Files.createDirectories(dataDir.resolve("backups"));
        Path dbFile = dataDir.resolve("db").resolve("zeqi.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toString().replace('\\', '/'));
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t (id INT)");
        }
        for (int i = 1; i <= 6; i++) {
            Path old = dataDir.resolve("backups").resolve("zeqi-pre-v1.0." + i + "-2026010" + i + "-000000.db");
            Files.writeString(old, "old-" + i);
            Files.setLastModifiedTime(old, java.nio.file.attribute.FileTime.fromMillis(1000L * i));
        }

        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setRunMode("desktop");
        props.setDataDir(dataDir.toString());
        UpdateService service = new UpdateService(
                props, workDir, "1.4.0",
                UpdateTrustAnchor.productionPublicKey(),
                new UpdateMirrorDownloader(true),
                code -> {},
                () -> null
        );

        Path created = service.backupDatabaseBeforeUpdate("1.4.0");
        assertNotNull(created);
        long count;
        try (var stream = Files.list(dataDir.resolve("backups"))) {
            count = stream.filter(p -> p.getFileName().toString().startsWith("zeqi-pre-")).count();
        }
        assertEquals(UpdateService.MAX_PRE_UPDATE_BACKUPS, count);
        service.shutdownExecutors();
    }

    @Test
    void checkFallsBackAfterAnInvalidManifestSignaturePair(@TempDir(factory = UpdateSystemTest.RealPathTempDir.class) Path tempDir) throws Exception {
        var props = new ZeQiRuntimeProperties();
        props.setDataDir(tempDir.toString());
        String mirror = "https://mirror.example.test";
        props.getUpdate().setManifestMirrors(List.of(mirror));
        var key = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        byte[] manifest = MAPPER.writeValueAsBytes(UpdateManifest.builder().schemaVersion(1).version("1.4.1")
                .components(Map.of("app", ManifestComponent.builder().kind("file").target("app/zeqi.jar")
                        .asset("app.jar").sha256("a".repeat(64)).size(1).build())).build());
        byte[] signature = signBase64(key.getPrivate(), manifest).getBytes(StandardCharsets.UTF_8);
        var tried = new java.util.ArrayList<String>();
        var downloader = new UpdateMirrorDownloader() {
            @Override
            byte[] fetchBytes(String url, int maxBytes, String proxy) throws IOException {
                if (url.startsWith(mirror)) {
                    tried.add("mirror:" + maxBytes);
                    return maxBytes == MAX_SIGNATURE_BYTES ? signature : "{}".getBytes(StandardCharsets.UTF_8);
                }
                if (url.equals(props.getUpdate().getManifestUrl()) || url.equals(props.getUpdate().getManifestSigUrl())) {
                    tried.add("primary:" + maxBytes);
                    return maxBytes == MAX_SIGNATURE_BYTES ? signature : manifest;
                }
                throw new IOException("unexpected source in test");
            }
        };
        var service = new UpdateService(props, tempDir, "1.4.0", key.getPublic(), downloader, code -> {}, () -> null);
        try {
            assertEquals("1.4.1", service.checkForUpdates(true).getLatestVersion());
            assertEquals(List.of("mirror:524288", "mirror:4096", "primary:524288", "primary:4096"), tried);
        } finally {
            service.shutdownExecutors();
        }
    }

    @Test
    void updateWritesRequireTrustedOriginAndExplicitIntent() throws Exception {
        var runtime = new ZeQiRuntimeProperties();
        runtime.setRunMode("desktop");
        var service = mock(UpdateService.class);
        var mvc = MockMvcBuilders.standaloneSetup(new UpdateController(service, runtime))
                .addFilters(new CorsConfig().corsFilter(runtime)).build();
        String route = "/api/system/update/apply";
        mvc.perform(options(route).header("Host", "127.0.0.1:9527")
                .header("Origin", "http://127.0.0.1:4000")
                .header("Access-Control-Request-Method", "POST")
                .header("Access-Control-Request-Headers", "X-ZeQi-Request")
                .with(request -> { request.setServerName("127.0.0.1"); request.setServerPort(9527); return request; }))
                .andExpect(status().isForbidden());
        mvc.perform(post(route).header("Host", "127.0.0.1:9527"))
                .andExpect(status().isForbidden());
        mvc.perform(post(route).header("Host", "127.0.0.1:9527").header("X-ZeQi-Request", "1"))
                .andExpect(status().isBadRequest());
        mvc.perform(post(route).header("Host", "127.0.0.1:9527").header("X-ZeQi-Request", "1")
                .contentType("application/json").content("{\"mode\":\"unknown\"}"))
                .andExpect(status().isBadRequest());
        verifyNoInteractions(service);
    }

    @Test
    void maintenanceChecksAndClaimsShareTheSameReservation() {
        var coordinator = new PlatformMonitorCoordinator();
        assertTrue(coordinator.tryAcquireAnalysisSlot());
        assertFalse(coordinator.tryFreezeMaintenance());
        coordinator.releaseAnalysisSlot();
        assertTrue(coordinator.tryAcquireBrowserSlot("boss"));
        assertFalse(coordinator.tryFreezeMaintenance());
        coordinator.releaseBrowserSlot("boss");
        assertTrue(coordinator.tryFreezeMaintenance());
        assertFalse(coordinator.tryAcquireAnalysisSlot());
        assertFalse(coordinator.tryAcquireBrowserSlot("boss"));
        coordinator.unfreezeMaintenance();
        assertTrue(coordinator.tryAcquireAnalysisSlot());
        coordinator.releaseAnalysisSlot();
    }

    @Test
    void backupUsesTheLiveDatasourceFile(@TempDir(factory = UpdateSystemTest.RealPathTempDir.class) Path tempDir) throws Exception {
        Path db = tempDir.resolve("custom location.db");
        var source = new SQLiteDataSource();
        source.setUrl("jdbc:sqlite:" + db.toString().replace('\\', '/'));
        var props = new ZeQiRuntimeProperties();
        props.setDataDir(tempDir.resolve("data").toString());
        var service = new UpdateService(props, tempDir, "1.4.0", UpdateTrustAnchor.productionPublicKey(),
                new UpdateMirrorDownloader(true), code -> {}, () -> null, source);
        try (var writer = source.getConnection(); var stmt = writer.createStatement()) {
            stmt.execute("PRAGMA journal_mode=WAL");
            stmt.execute("CREATE TABLE markers (name TEXT)");
            stmt.execute("INSERT INTO markers VALUES ('saved')");
            Path backup = service.backupDatabaseBeforeUpdate("1.4.0");
            try (var reader = DriverManager.getConnection("jdbc:sqlite:" + backup); var query = reader.createStatement();
                 var rows = query.executeQuery("SELECT name FROM markers")) {
                assertTrue(rows.next());
                assertEquals("saved", rows.getString(1));
            }
        } finally {
            service.shutdownExecutors();
        }
    }

    @Test
    void stalledResponseTimesOutAndCancellationClosesTheActiveBody(@TempDir(factory = UpdateSystemTest.RealPathTempDir.class) Path tempDir) throws Exception {
        byte[] content = "test update bytes".getBytes(StandardCharsets.UTF_8);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(executor);
            server.createContext("/slow", exchange -> {
                try (exchange) {
                    exchange.sendResponseHeaders(200, content.length);
                    var out = exchange.getResponseBody();
                    out.write(content[0]);
                    out.flush();
                    entered.countDown();
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
            server.createContext("/good", exchange -> {
                try (exchange) {
                    // 此用例只测停传回退。备用源可忽略 Range 并返回整份内容。
                    exchange.sendResponseHeaders(200, content.length);
                    exchange.getResponseBody().write(content);
                }
            });
            server.start();
            try {
                String base = "http://127.0.0.1:" + server.getAddress().getPort();
                String sha = UpdateTrustAnchor.sha256Hex(content);
                Path target = tempDir.resolve("fallback.jar");
                var downloader = new UpdateMirrorDownloader(true, Duration.ofMillis(250));
                assertTimeoutPreemptively(Duration.ofSeconds(4), () -> downloader.downloadFileWithFallback(
                        List.of(base + "/slow", base + "/good"), target, content.length, sha,
                        null, new UpdateMirrorDownloader.Transfer(), null));
                assertArrayEquals(content, Files.readAllBytes(target));

                var transfer = new UpdateMirrorDownloader.Transfer();
                var slow = new UpdateMirrorDownloader(true, Duration.ofSeconds(30));
                var finished = executor.submit(() -> assertThrows(UpdateMirrorDownloader.CancelledException.class,
                        () -> slow.downloadFileWithFallback(List.of(base + "/slow"), tempDir.resolve("cancel.jar"),
                                content.length, sha, null, transfer, null)));
                assertTrue(entered.await(4, TimeUnit.SECONDS));
                transfer.cancel();
                finished.get(3, TimeUnit.SECONDS);
                assertFalse(Files.exists(tempDir.resolve("cancel.jar")));
            } finally {
                release.countDown();
                server.stop(0);
            }
        }
    }

    @Test
    void updatePathsRejectsWindowsJunctionsAndAllowsNormalPaths(@TempDir(factory = UpdateSystemTest.RealPathTempDir.class) Path tempDir) throws Exception {
        Path work = tempDir.resolve("work");
        Path outside = tempDir.resolve("outside");
        Files.createDirectories(work);
        Files.createDirectories(outside);

        Path normal = work.resolve("staging").resolve("app.jar");
        assertEquals(normal.toAbsolutePath().normalize(), UpdatePaths.inside(work, normal));

        if (!System.getProperty("os.name", "").toLowerCase(java.util.Locale.ROOT).contains("win")) {
            return;
        }
        assertTrue(UpdatePaths.isNonRedirectingWindowsReparsePoint(work));

        Path junction = work.resolve("staging-link");
        Process proc = new ProcessBuilder("cmd", "/c", "mklink", "/J", junction.toString(), outside.toString())
                .redirectErrorStream(true)
                .start();
        assertEquals(0, proc.waitFor(), "mklink /J should succeed");
        try {
            assertFalse(UpdatePaths.isNonRedirectingWindowsReparsePoint(junction));
            assertThrows(IOException.class, () -> UpdatePaths.checked(junction));
            assertThrows(IOException.class, () -> UpdatePaths.inside(work, junction.resolve("escape.jar")));

            // 目标删除形成悬空联接点时，也不能被误判为「尚不存在的新建路径」
            Files.delete(outside);
            assertThrows(IOException.class, () -> UpdatePaths.checked(junction));
        } finally {
            Files.deleteIfExists(junction);
        }
    }

    @Test
    void zipBundleWhitelistAndEndToEndFlow(@TempDir(factory = UpdateSystemTest.RealPathTempDir.class) Path tempDir) throws Exception {
        List<String> standardEntries = List.of(
                "app/zeqi.jar",
                "app/template/zeqi.db",
                "LICENSE",
                "NOTICE",
                "THIRD_PARTY_NOTICES.md",
                "runtime/patchright-driver"
        );
        ManifestComponent valid = ManifestComponent.builder()
                .version("1.5.0")
                .kind("zip-bundle")
                .target(".")
                .asset("zeqi-update-v1.5.0.zip")
                .allowedEntries(standardEntries)
                .sha256("a".repeat(64))
                .size(1024)
                .build();
        assertDoesNotThrow(() -> UpdateService.validateTargetWhitelist("bundle", valid));

        // 非根目录 / 空列表 / 非法条目 / 重复目标 / 跨组件目标冲突均必须拒绝
        assertThrows(IOException.class, () -> UpdateService.validateTargetWhitelist("bundle", ManifestComponent.builder()
                .kind("zip-bundle").target("app").allowedEntries(List.of("app/zeqi.jar")).sha256("a".repeat(64)).size(10).build()));
        assertThrows(IOException.class, () -> UpdateService.validateTargetWhitelist("bundle", ManifestComponent.builder()
                .kind("zip-bundle").target(".").allowedEntries(List.of()).sha256("a".repeat(64)).size(10).build()));
        assertThrows(IOException.class, () -> UpdateService.validateTargetWhitelist("bundle", ManifestComponent.builder()
                .kind("zip-bundle").target(".").allowedEntries(List.of("data/zeqi.db")).sha256("a".repeat(64)).size(10).build()));
        assertThrows(IOException.class, () -> UpdateService.validateTargetWhitelist("bundle", ManifestComponent.builder()
                .kind("zip-bundle").target(".").allowedEntries(List.of("ZeQi.exe")).sha256("a".repeat(64)).size(10).build()));

        UpdateManifest dupManifest = UpdateManifest.builder()
                .schemaVersion(1).version("1.5.0")
                .components(Map.of("bundle", ManifestComponent.builder()
                        .version("1.5.0").kind("zip-bundle").target(".").asset("zeqi-update-v1.5.0.zip")
                        .allowedEntries(List.of("app/zeqi.jar", "app/zeqi.jar")).sha256("a".repeat(64)).size(10).build()))
                .build();
        assertThrows(IOException.class, () -> UpdateService.validateManifest(dupManifest));

        Map<String, ManifestComponent> colliding = new LinkedHashMap<>();
        colliding.put("bundle", valid);
        colliding.put("app", ManifestComponent.builder()
                .version("1.5.0").kind("file").target("app/zeqi.jar").asset("zeqi-app-v1.5.0.jar")
                .sha256("b".repeat(64)).size(10).build());
        UpdateManifest collisionManifest = UpdateManifest.builder()
                .schemaVersion(1).version("1.5.0").components(colliding).build();
        assertThrows(IOException.class, () -> UpdateService.validateManifest(collisionManifest));

        // 完整 check -> download -> READY_TO_APPLY -> pending-update.json 交接
        Path workDir = tempDir.resolve("ZeQi-Bundle");
        Path dataDir = workDir.resolve("data");
        Files.createDirectories(workDir.resolve("app/template"));
        Files.createDirectories(workDir.resolve("runtime/patchright-driver/package"));
        Files.createDirectories(dataDir.resolve("db"));
        Files.writeString(workDir.resolve("app/zeqi.jar"), "OLD-JAR", StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("app/template/zeqi.db"), "OLD-TPL", StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("LICENSE"), "OLD-LIC", StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("NOTICE"), "OLD-NOT", StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("THIRD_PARTY_NOTICES.md"), "OLD-TPN", StandardCharsets.UTF_8);
        Files.writeString(workDir.resolve("runtime/patchright-driver/package/cli.js"), "old-cli", StandardCharsets.UTF_8);
        Path dbFile = dataDir.resolve("db/zeqi.db");
        try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + dbFile.toString().replace('\\', '/'));
             Statement s = c.createStatement()) {
            s.execute("CREATE TABLE t (id INT)");
        }

        byte[] bundleBytes = ("BUNDLE-150-" + "Z".repeat(4096)).getBytes(StandardCharsets.UTF_8);
        String bundleSha = UpdateTrustAnchor.sha256Hex(bundleBytes);
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
        UpdateManifest manifest = UpdateManifest.builder()
                .schemaVersion(1)
                .version("1.5.0")
                .publishedAt("2026-12-05T00:00:00Z")
                .minShellVersion("1.1.0")
                .releasePageUrl("https://github.com/banbanzhige/zeqi/releases/tag/v1.5.0")
                .fullPackageUrl("https://github.com/banbanzhige/zeqi/releases/download/v1.5.0/full.zip")
                .highlights(List.of("单包热更新"))
                .mirrors(List.of(baseUrl + "/{tag}/{asset}"))
                .components(Map.of("bundle", ManifestComponent.builder()
                        .version("1.5.0")
                        .kind("zip-bundle")
                        .target(".")
                        .asset("zeqi-update-v1.5.0.zip")
                        .allowedEntries(standardEntries)
                        .size(bundleBytes.length)
                        .sha256(bundleSha)
                        .build()))
                .build();
        byte[] manifestBytes = MAPPER.writeValueAsBytes(manifest);
        String sigBase64 = signBase64(kp.getPrivate(), manifestBytes);
        server.createContext("/manifest.json", ex -> {
            ex.sendResponseHeaders(200, manifestBytes.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(manifestBytes); }
        });
        server.createContext("/manifest.json.sig", ex -> {
            byte[] b = sigBase64.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(b); }
        });
        server.createContext("/v1.5.0/zeqi-update-v1.5.0.zip", ex -> {
            ex.sendResponseHeaders(200, bundleBytes.length);
            try (OutputStream os = ex.getResponseBody()) { os.write(bundleBytes); }
        });
        server.start();
        try {
            ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
            props.setRunMode("desktop");
            props.setDataDir(dataDir.toString());
            props.getUpdate().setManifestUrl(baseUrl + "/manifest.json");
            props.getUpdate().setManifestSigUrl(baseUrl + "/manifest.json.sig");
            props.getUpdate().setShellVersion("1.1.5");
            props.getUpdate().setUpdaterProtocol(1);

            AtomicInteger exitCode = new AtomicInteger(-1);
            UpdateService service = new UpdateService(
                    props, workDir, "1.1.5", kp.getPublic(),
                    new UpdateMirrorDownloader(true), exitCode::set, () -> null
            );
            service.overridePlatformForTest("win", "x64");
            UpdateStatusDto checked = service.checkForUpdates(true);
            assertEquals("AVAILABLE", checked.getState());
            assertEquals(1, checked.getChangedComponents().size());
            assertEquals("bundle", checked.getChangedComponents().get(0).getId());
            assertEquals("应用增量更新包（程序、模板与驱动）", checked.getChangedComponents().get(0).getLabel());
            assertEquals(bundleBytes.length, checked.getTotalDownloadBytes());

            service.startDownload();
            long deadline = System.currentTimeMillis() + 10_000;
            UpdateStatusDto status = service.getStatus();
            while (System.currentTimeMillis() < deadline && !"READY_TO_APPLY".equals(status.getState())) {
                assertNotEquals("ERROR", status.getState(), status.getErrorMessage());
                Thread.sleep(40);
                status = service.getStatus();
            }
            assertEquals("READY_TO_APPLY", status.getState());

            service.applyUpdate("NOW");
            assertEquals(UpdateTrustAnchor.EXIT_CODE_APPLY_UPDATE, exitCode.get());
            PendingUpdateDescriptor pending = MAPPER.readValue(
                    dataDir.resolve(".updater/pending-update.json").toFile(), PendingUpdateDescriptor.class);
            assertEquals(1, pending.getComponents().size());
            assertEquals("zip-bundle", pending.getComponents().get(0).getKind());
            assertEquals(standardEntries, pending.getComponents().get(0).getAllowedEntries());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void verifiedManifestAppliesPresenceOverridesWhileForgedSignatureIsRejected(@TempDir(factory = RealPathTempDir.class) Path workDir) throws Exception {
        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        UpdateManifest manifest = UpdateManifest.builder()
                .schemaVersion(1)
                .version("1.2.2")
                .presenceEndpoint("https://presence-backup.example")
                .presenceEnabled(false)
                .components(Map.of(
                        "app",
                        ManifestComponent.builder()
                                .kind("file")
                                .target("app/zeqi.jar")
                                .asset("zeqi.jar")
                                .sha256("a".repeat(64))
                                .size(1234)
                                .build()
                ))
                .build();
        byte[] manifestBytes = MAPPER.writeValueAsBytes(manifest);
        String validSig = signBase64(kp.getPrivate(), manifestBytes);
        AtomicReference<String> servedSig = new AtomicReference<>("ZmFrZS1zaWduYXR1cmU=");

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/manifest.json", ex -> {
            ex.sendResponseHeaders(200, manifestBytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(manifestBytes);
            }
        });
        server.createContext("/manifest.json.sig", ex -> {
            byte[] b = servedSig.get().getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(b);
            }
        });
        server.start();

        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
            props.setDataDir(workDir.resolve("data").toString());
            props.getUpdate().setEnabled(true);
            props.getUpdate().setManifestUrl(base + "/manifest.json");
            props.getUpdate().setManifestSigUrl(base + "/manifest.json.sig");

            ConfigService mockConfig = mock(ConfigService.class);
            @SuppressWarnings("unchecked")
            org.springframework.beans.factory.ObjectProvider<ConfigService> cfgProvider =
                    mock(org.springframework.beans.factory.ObjectProvider.class);
            org.mockito.Mockito.when(cfgProvider.getIfAvailable()).thenReturn(mockConfig);

            UpdateService service = new UpdateService(
                    props, workDir, "1.2.1", kp.getPublic(),
                    new UpdateMirrorDownloader(true), code -> {}, () -> null, null, cfgProvider
            );

            // 伪造签名必须拒绝，不得调用 applyVerifiedPresenceManifest
            UpdateStatusDto bad = service.checkForUpdates(true);
            assertEquals("ERROR", bad.getState());
            org.mockito.Mockito.verify(mockConfig, org.mockito.Mockito.never())
                    .applyVerifiedPresenceManifest(org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());

            // 合法 Ed25519 签名通过后回写在线状态覆写
            servedSig.set(validSig);
            UpdateStatusDto ok = service.checkForUpdates(true);
            assertEquals("AVAILABLE", ok.getState());
            org.mockito.Mockito.verify(mockConfig).applyVerifiedPresenceManifest("https://presence-backup.example", Boolean.FALSE);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void macOsAppBundleAllowsUpdateCheckWithoutAutoApplyAndProvidesDmgLink(
            @TempDir(factory = UpdateSystemTest.RealPathTempDir.class) Path tempDir) throws Exception {
        Path bundleRes = tempDir.resolve("ZeQi.app").resolve("Contents").resolve("Resources");
        Path dataDir = tempDir.resolve("UserData");
        Files.createDirectories(bundleRes.resolve("app"));
        Files.writeString(bundleRes.resolve("app").resolve("zeqi.jar"), "OLD-MAC-JAR", StandardCharsets.UTF_8);

        KeyPair kp = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        UpdateManifest manifest = UpdateManifest.builder()
                .schemaVersion(1)
                .version("1.3.0")
                .publishedAt("2026-12-16T04:00:00Z")
                .minShellVersion("1.1.0")
                .releasePageUrl("https://github.com/banbanzhige/zeqi/releases/tag/v1.3.0")
                .fullPackageUrl("https://github.com/banbanzhige/zeqi/releases/download/v1.3.0/ZeQi-Portable-Full-v1.3.0-win-x64.zip")
                .highlights(List.of("新增醒目更新提醒", "优化多平台体验"))
                .components(Map.of(
                        "bundle", ManifestComponent.builder()
                                .version("1.3.0").kind("zip-bundle").target(".")
                                .asset("zeqi-update-v1.3.0.zip")
                                .allowedEntries(List.of("app/zeqi.jar"))
                                .size(1024).sha256("a".repeat(64)).build()
                ))
                .build();
        byte[] manifestBytes = MAPPER.writeValueAsBytes(manifest);
        String sig = signBase64(kp.getPrivate(), manifestBytes);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/manifest.json", ex -> {
            ex.sendResponseHeaders(200, manifestBytes.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(manifestBytes);
            }
        });
        server.createContext("/manifest.json.sig", ex -> {
            byte[] b = sig.getBytes(StandardCharsets.UTF_8);
            ex.sendResponseHeaders(200, b.length);
            try (OutputStream os = ex.getResponseBody()) {
                os.write(b);
            }
        });
        server.start();

        try {
            String base = "http://127.0.0.1:" + server.getAddress().getPort();
            ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
            props.setRunMode("desktop");
            props.setDataDir(dataDir.toString());
            props.getUpdate().setEnabled(true);
            props.getUpdate().setAutoCheck(true);
            props.getUpdate().setUpdaterProtocol(0);
            props.getUpdate().setShellVersion("1.2.1");
            props.getUpdate().setManifestUrl(base + "/manifest.json");
            props.getUpdate().setManifestSigUrl(base + "/manifest.json.sig");

            // 1. Apple Silicon (mac/arm64)
            UpdateService armMac = new UpdateService(
                    props, bundleRes, "1.2.1", kp.getPublic(),
                    new UpdateMirrorDownloader(true), code -> {}, () -> null
            );
            armMac.overridePlatformForTest("mac", "arm64");
            UpdateStatusDto armStatus = armMac.checkForUpdates(true);
            assertEquals("AVAILABLE", armStatus.getState());
            assertTrue(armStatus.isUpdateAvailable());
            assertTrue(armStatus.isAutoCheckEnabled());
            assertFalse(armStatus.isAutoApplySupported());
            assertFalse(armStatus.isShellUpgradeRequired());
            assertEquals("mac", armStatus.getPlatformOs());
            assertEquals("arm64", armStatus.getPlatformArch());
            assertEquals(
                    "https://github.com/banbanzhige/zeqi/releases/download/v1.3.0/ZeQi-v1.3.0-mac-arm64.dmg",
                    armStatus.getRecommendedDownloadUrl()
            );
            assertTrue(Files.exists(dataDir.resolve(".updater").resolve("last-check.txt")));
            assertFalse(Files.exists(bundleRes.resolve(".updater")));

            // 2. Intel Mac (mac/x64) 安全指向 Release 发布页，避免无 Intel 资产时 404
            UpdateService intelMac = new UpdateService(
                    props, bundleRes, "1.2.1", kp.getPublic(),
                    new UpdateMirrorDownloader(true), code -> {}, () -> null
            );
            intelMac.overridePlatformForTest("mac", "x64");
            UpdateStatusDto intelStatus = intelMac.checkForUpdates(true);
            assertEquals("https://github.com/banbanzhige/zeqi/releases/tag/v1.3.0", intelStatus.getRecommendedDownloadUrl());
        } finally {
            server.stop(0);
        }
    }

    private static String signBase64(PrivateKey privateKey, byte[] payload) throws Exception {
        Signature sig = Signature.getInstance("Ed25519");
        sig.initSign(privateKey);
        sig.update(payload);
        return Base64.getEncoder().encodeToString(sig.sign());
    }
    /** macOS 的 $TMPDIR 位于 /var -> /private/var 软链之下，更新路径守卫拒绝任何符号链接祖先。 */
    static final class RealPathTempDir implements org.junit.jupiter.api.io.TempDirFactory {
        @Override
        public java.nio.file.Path createTempDirectory(
                org.junit.jupiter.api.extension.AnnotatedElementContext annotatedElement,
                org.junit.jupiter.api.extension.ExtensionContext context) throws java.io.IOException {
            return java.nio.file.Files.createTempDirectory("junit-").toRealPath();
        }
    }
}
