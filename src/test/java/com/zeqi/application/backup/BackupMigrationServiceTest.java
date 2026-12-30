package com.zeqi.application.backup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.backup.BackupModels.BackupManifest;
import com.zeqi.application.backup.BackupModels.ManifestFileEntry;
import com.zeqi.application.backup.BackupModels.RestoreApplyDto;
import com.zeqi.application.backup.BackupModels.RestoreInspectDto;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.security.LocalAccessGuard;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.web.server.ResponseStatusException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;

/**
 * Issue #26 全局一键数据备份与跨端迁徙包核心单测：
 * - VACUUM INTO WAL 热备一致性
 * - 默认脱敏清空 API Key / 推送密钥 / 代理密码 / Cookie（并物理擦除空闲页）且不含 browser-data / auth-lock.json / mcp-server.json
 * - 显式含密钥导出仍剥离 Cookie 与认证锁文件
 * - Zip Slip / 白名单外路径 / 篡改 SHA-256 / 损坏 DB 拦截
 * - 完整导出 -> 清空 -> 预检 -> 恢复闭环（HikariCP + WAL）
 * - 恢复中途失败自动回滚保留原库与原附件目录
 * - 忙碌互斥拦截与 LocalAccessGuard 鉴权守卫
 */
class BackupMigrationServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void exportSanitizesSecretsStripsWalAndExcludesLocalAuthAndBrowserProfiles(@TempDir Path tempDir) throws Exception {
        Path dataRoot = tempDir.resolve("zeqi data 中文目录");
        try (HikariDataSource ds = createSeededWalDataSource(dataRoot)) {
            seedSampleAssetsAndSensitiveFiles(dataRoot);
            ZeQiRuntimeProperties props = runtimeProps(dataRoot, "server");
            BackupMigrationService service = new BackupMigrationService(
                    props,
                    ds,
                    "1.2.9",
                    Clock.fixed(Instant.parse("2026-12-28T03:00:00Z"), ZoneOffset.UTC),
                    () -> null,
                    Map.of(
                            "WECOM", Set.of("webhookUrl"),
                            "EMAIL_SMTP", Set.of("password", "customSmtpCred")
                    )
            );

            // 写入一条 WAL 事务（未主动 checkpoint），验证 VACUUM INTO 能一致捕获 WAL 内容
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("INSERT INTO boss_data (id, job_name, company_name) VALUES (2, 'WAL测试岗位', '热备验证科技')");
            }

            // 1. 默认脱敏导出（includeSecrets = false）
            BackupMigrationService.ExportedZip exported = service.exportBackup(false);
            try {
                assertTrue(Files.isRegularFile(exported.tempFile()));
                assertFalse(exported.manifest().isIncludeSecrets());

                Set<String> entryNames = new HashSet<>();
                byte[] extractedDbBytes = null;
                try (ZipFile zf = new ZipFile(exported.tempFile().toFile())) {
                    Enumeration<? extends ZipEntry> entries = zf.entries();
                    while (entries.hasMoreElements()) {
                        ZipEntry e = entries.nextElement();
                        assertFalse(e.getName().contains("\\"), "ZIP 路径必须统一正斜杠: " + e.getName());
                        entryNames.add(e.getName());
                        if (BackupModels.DB_ENTRY.equals(e.getName())) {
                            try (InputStream in = zf.getInputStream(e)) {
                                extractedDbBytes = in.readAllBytes();
                            }
                        }
                    }
                }

                // 必含项检查
                assertTrue(entryNames.contains("manifest.json"));
                assertTrue(entryNames.contains("db/zeqi.db"));
                assertTrue(entryNames.contains("resumes/master.pdf"));
                assertTrue(entryNames.contains("boss/resume/card.png"));
                assertTrue(entryNames.contains("intel-images/interview.png"));

                // 红线排除项检查
                assertFalse(entryNames.stream().anyMatch(n -> n.contains("auth-lock")));
                assertFalse(entryNames.stream().anyMatch(n -> n.contains("auth-sessions")));
                assertFalse(entryNames.stream().anyMatch(n -> n.contains("mcp-server")));
                assertFalse(entryNames.stream().anyMatch(n -> n.contains("browser-data")));

                // 物理字节级断言：VACUUM 已擦除 SQLite 空闲页中的明文密钥残片
                assertNotNull(extractedDbBytes);
                String rawDbLatin1 = new String(extractedDbBytes, StandardCharsets.ISO_8859_1);
                assertFalse(rawDbLatin1.contains("sk-live-secret-999"), "导出库字节中不得残留 AI API Key");
                assertFalse(rawDbLatin1.contains("TopSecretProxyPass"), "导出库字节中不得残留代理密码");
                assertFalse(rawDbLatin1.contains("wecom-secret-key-888"), "导出库字节中不得残留企业微信 Webhook 密钥");
                assertFalse(rawDbLatin1.contains("boss-session-cookie-xyz"), "导出库字节中不得残留平台 Cookie");
                assertFalse(rawDbLatin1.contains("amap-secret-777"), "导出库字节中不得残留高德 Key");
                assertFalse(rawDbLatin1.contains("smtp-secret-456"), "导出库字节中不得残留 SMTP 通道密钥");
                assertFalse(rawDbLatin1.contains("C:/Custom/Chrome/chrome.exe"), "导出库应清空跨系统失效的 BROWSER_CUSTOM_PATH");
                assertFalse(rawDbLatin1.contains("Bearer gw-secret-header-token"), "导出库字节中不得残留 customHeaders Authorization 凭据");
                assertFalse(rawDbLatin1.contains("corp_sid=header-cookie-secret"), "导出库字节中不得残留 customHeaders Cookie 凭据");

                // SQL 级检查：WAL 新写入岗位完整保留，业务字典保留，敏感字段均已清空
                Path inspectDb = tempDir.resolve("check-sanitized.db");
                Files.write(inspectDb, extractedDbBytes);
                try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + inspectDb.toString().replace('\\', '/'));
                     Statement s = c.createStatement()) {
                    assertEquals(2L, queryLong(s, "SELECT COUNT(*) FROM boss_data"));
                    assertEquals(0L, queryLong(s, "SELECT COUNT(*) FROM cookie"));
                    assertEquals("", queryString(s, "SELECT api_key FROM ai_provider_profile WHERE id = 'p1'"));
                    assertEquals("http://127.0.0.1:7897", queryString(s, "SELECT proxy_url FROM ai_provider_profile WHERE id = 'p1'"));
                    String extraJson = queryString(s, "SELECT extra_params_json FROM ai_provider_profile WHERE id = 'p1'");
                    assertFalse(extraJson.contains("customHeaders"), "默认脱敏应移除 extra_params_json 中的 customHeaders");
                    assertTrue(extraJson.contains("modelMetaOverrides"), "默认脱敏应保留 modelMetaOverrides 等非敏感配置");
                    assertEquals("", queryString(s, "SELECT config_value FROM config WHERE config_key = 'API_KEY'"));
                    assertEquals("", queryString(s, "SELECT config_value FROM config WHERE config_key = 'AMAP_WEB_KEY'"));
                    assertEquals("", queryString(s, "SELECT config_value FROM config WHERE config_key = 'BROWSER_CUSTOM_PATH'"));
                    assertEquals("BUNDLED_FIRST", queryString(s, "SELECT config_value FROM config WHERE config_key = 'BROWSER_ENGINE_MODE'"));
                    assertEquals("http://proxy.internal:8080", queryString(s, "SELECT config_value FROM config WHERE config_key = 'AI_PROXY'"));
                    assertEquals("zh-CN", queryString(s, "SELECT config_value FROM config WHERE config_key = 'UI_LANG'"));
                    assertEquals(0L, queryLong(s, "SELECT enabled FROM notification_channel WHERE id = 1"));
                    String notifJson = queryString(s, "SELECT config_json FROM notification_channel WHERE id = 1");
                    assertFalse(notifJson.contains("wecom-secret-key-888"));
                    assertEquals(0L, queryLong(s, "SELECT enabled FROM notification_channel WHERE id = 2"));
                    String smtpJson = queryString(s, "SELECT config_json FROM notification_channel WHERE id = 2");
                    assertFalse(smtpJson.contains("smtp-secret-456"));
                    assertEquals("delete", queryString(s, "PRAGMA journal_mode").toLowerCase());
                }
            } finally {
                Files.deleteIfExists(exported.tempFile());
            }

            // 2. 显式含密钥导出（includeSecrets = true）：保留 AI/推送密钥，但仍剥离 Cookie 与认证锁文件
            BackupMigrationService.ExportedZip exportedWithSecrets = service.exportBackup(true);
            try {
                assertTrue(exportedWithSecrets.manifest().isIncludeSecrets());
                Path inspectDb = tempDir.resolve("check-with-secrets.db");
                try (ZipFile zf = new ZipFile(exportedWithSecrets.tempFile().toFile())) {
                    assertNull(zf.getEntry("auth-lock.json"));
                    try (InputStream in = zf.getInputStream(zf.getEntry(BackupModels.DB_ENTRY))) {
                        Files.write(inspectDb, in.readAllBytes());
                    }
                }
                try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + inspectDb.toString().replace('\\', '/'));
                     Statement s = c.createStatement()) {
                    assertEquals(0L, queryLong(s, "SELECT COUNT(*) FROM cookie"), "即使含密钥导出也绝不打包平台 Cookie");
                    assertEquals("sk-live-secret-999", queryString(s, "SELECT api_key FROM ai_provider_profile WHERE id = 'p1'"));
                    assertEquals("amap-secret-777", queryString(s, "SELECT config_value FROM config WHERE config_key = 'AMAP_WEB_KEY'"));
                }
            } finally {
                Files.deleteIfExists(exportedWithSecrets.tempFile());
            }
        }
    }

    @Test
    void inspectRejectsZipSlipDisallowedPathTamperedSha256AndCorruptedDb(@TempDir Path tempDir) throws Exception {
        Path dataRoot = tempDir.resolve("data");
        try (HikariDataSource ds = createSeededWalDataSource(dataRoot)) {
            seedSampleAssetsAndSensitiveFiles(dataRoot);
            BackupMigrationService service = new BackupMigrationService(
                    runtimeProps(dataRoot, "desktop"), ds, "1.2.9", Clock.systemUTC(), () -> null);

            // 1. Zip Slip 恶意路径
            byte[] slipZip = buildRawZip(List.of(
                    new String[]{"../escape.txt", "evil"},
                    new String[]{"manifest.json", "{}"}
            ));
            IOException slipEx = assertThrows(IOException.class,
                    () -> service.inspectBackup(new ByteArrayInputStream(slipZip)));
            assertTrue(slipEx.getMessage().contains("Zip Slip") || slipEx.getMessage().contains("穿越"));

            // 2. 非白名单路径（如试图覆盖 auth-lock.json）
            byte[] badWhitelistZip = buildRawZip(List.of(
                    new String[]{"auth-lock.json", "{\"hack\":true}"},
                    new String[]{"manifest.json", "{}"}
            ));
            IOException wlEx = assertThrows(IOException.class,
                    () -> service.inspectBackup(new ByteArrayInputStream(badWhitelistZip)));
            assertTrue(wlEx.getMessage().contains("白名单"));

            // 3. 篡改 SHA-256 拦截
            BackupMigrationService.ExportedZip valid = service.exportBackup(false);
            try {
                byte[] tamperedZip = tamperEntryInZip(valid.tempFile(), "resumes/master.pdf", "TAMPERED_BYTES".getBytes(StandardCharsets.UTF_8));
                IOException hashEx = assertThrows(IOException.class,
                        () -> service.inspectBackup(new ByteArrayInputStream(tamperedZip)));
                assertTrue(hashEx.getMessage().contains("SHA-256") || hashEx.getMessage().contains("体积校验失败"));
            } finally {
                Files.deleteIfExists(valid.tempFile());
            }

            // 4. 损坏的 SQLite 数据库（即使 manifest 的 SHA-256 合法也必须被 integrity_check 拦下）
            byte[] fakeDb = "NOT_A_VALID_SQLITE_DATABASE_HEADER_00000000000000000000000000000000000000000000000000000000000000000000".getBytes(StandardCharsets.UTF_8);
            Path fakeDbFile = tempDir.resolve("fake.db");
            Files.write(fakeDbFile, fakeDb);
            String fakeSha = BackupZipSupport.sha256Hex(fakeDbFile);
            BackupManifest badManifest = BackupManifest.builder()
                    .schemaVersion(1)
                    .appVersion("1.2.9")
                    .exportedAt(Instant.now().toString())
                    .sourceOs("Linux")
                    .sourceRunMode("SERVER")
                    .includeSecrets(false)
                    .files(List.of(ManifestFileEntry.builder()
                            .path(BackupModels.DB_ENTRY)
                            .size(fakeDb.length)
                            .sha256(fakeSha)
                            .build()))
                    .build();
            byte[] corruptedDbZip = buildRawZipBytes(List.of(
                    new Object[]{BackupModels.MANIFEST_ENTRY, MAPPER.writeValueAsBytes(badManifest)},
                    new Object[]{BackupModels.DB_ENTRY, fakeDb}
            ));
            IOException dbEx = assertThrows(IOException.class,
                    () -> service.inspectBackup(new ByteArrayInputStream(corruptedDbZip)));
            assertTrue(dbEx.getMessage().contains("损坏") || dbEx.getMessage().contains("integrity_check"));
        }
    }

    @Test
    void fullExportModifyInspectRestoreRoundTripAndAutomaticRollbackOnFailure(@TempDir Path tempDir) throws Exception {
        // 故意使用含空格与中文的 macOS/Windows 典型数据目录，验证 SQLiteConnection.getDatabase().restore(...) 兼容空格路径
        Path dataRoot = tempDir.resolve("Application Support").resolve("ZeQi data 中文目录");
        try (HikariDataSource ds = createSeededWalDataSource(dataRoot)) {
            seedSampleAssetsAndSensitiveFiles(dataRoot);
            ZeQiRuntimeProperties props = runtimeProps(dataRoot, "server");
            AtomicReference<String> busyRef = new AtomicReference<>(null);
            BackupMigrationService service = new BackupMigrationService(
                    props, ds, "1.2.10", Clock.systemUTC(), busyRef::get);

            // 1. 导出备份包
            BackupMigrationService.ExportedZip exported = service.exportBackup(false);
            byte[] backupBytes = Files.readAllBytes(exported.tempFile());
            Files.deleteIfExists(exported.tempFile());

            // 2. 模拟数据被修改/清空（换机或误删场景）
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM boss_data");
                s.executeUpdate("INSERT INTO boss_data (id, job_name, company_name) VALUES (99, '恢复前临时岗位', '待覆盖公司')");
            }
            Files.writeString(props.resolveResumeDir().resolve("master.pdf"), "NEW_UNWANTED_CONTENT", StandardCharsets.UTF_8);
            Files.deleteIfExists(props.resolveIntelImageDir().resolve("interview.png"));

            // 3. 预检备份包
            RestoreInspectDto inspected = service.inspectBackup(new ByteArrayInputStream(backupBytes));
            assertTrue(inspected.isSuccess());
            assertNotNull(inspected.getInspectToken());
            assertTrue(inspected.isVersionCompatible());
            assertEquals(1L, inspected.getTableRowSummary().getJobsCount());
            assertEquals(1, inspected.getResumeFileCount());
            assertEquals(1, inspected.getBossResumeFileCount());
            assertEquals(1, inspected.getIntelImageFileCount());

            // 4. 忙碌状态下必须拒绝恢复（409 互斥）
            busyRef.set("Boss 直聘采集任务正在运行中");
            assertThrows(BackupMigrationService.BusyTaskException.class,
                    () -> service.applyRestore(inspected.getInspectToken()));
            busyRef.set(null);

            // 5. 注入中途失败钩子，同时验证恢复期间并发 inspectBackup 被互斥拦截、自动回滚成功返回 rolledBack=true
            AtomicReference<Exception> concurrentInspectErr = new AtomicReference<>();
            service.afterDbRestoreHookForTest = () -> {
                Thread t = new Thread(() -> {
                    try {
                        service.inspectBackup(new ByteArrayInputStream(backupBytes));
                    } catch (Exception ex) {
                        concurrentInspectErr.set(ex);
                    }
                });
                t.start();
                try {
                    t.join(5000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
                throw new RuntimeException("模拟磁盘写入中断");
            };
            BackupMigrationService.RestoreFailedAndRolledBackException rbSuccessEx = assertThrows(
                    BackupMigrationService.RestoreFailedAndRolledBackException.class,
                    () -> service.applyRestore(inspected.getInspectToken()));
            service.afterDbRestoreHookForTest = null;
            assertTrue(rbSuccessEx.isRolledBack(), "自动回滚全部成功时应标记 rolledBack=true");
            assertInstanceOf(BackupMigrationService.BusyTaskException.class, concurrentInspectErr.get(),
                    "恢复执行期间并发预检必须返回 BusyTaskException，严禁删掉正在恢复的暂存目录");

            // 断言自动回滚后仍保留恢复前的临时数据与附件
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                assertEquals("恢复前临时岗位", queryString(s, "SELECT job_name FROM boss_data WHERE id = 99"));
            }
            assertEquals("NEW_UNWANTED_CONTENT", Files.readString(props.resolveResumeDir().resolve("master.pdf"), StandardCharsets.UTF_8));

            // 5b. 模拟回滚阶段也失败时，必须如实返回 rolledBack=false 并提示使用回滚包手动恢复
            service.afterDbRestoreHookForTest = () -> {
                throw new RuntimeException("模拟恢复中途异常");
            };
            service.beforeRollbackDbHookForTest = () -> {
                throw new RuntimeException("模拟回滚写库异常");
            };
            BackupMigrationService.RestoreFailedAndRolledBackException rbFailEx = assertThrows(
                    BackupMigrationService.RestoreFailedAndRolledBackException.class,
                    () -> service.applyRestore(inspected.getInspectToken()));
            service.afterDbRestoreHookForTest = null;
            service.beforeRollbackDbHookForTest = null;
            assertFalse(rbFailEx.isRolledBack(), "数据库回滚失败时严禁误报 rolledBack=true");
            assertTrue(rbFailEx.getMessage().contains("手动恢复"), "回滚失败应提示使用回滚副本手动恢复");

            // 6. 正常执行恢复闭环（带空格目录路径）
            RestoreApplyDto applied = service.applyRestore(inspected.getInspectToken());
            assertTrue(applied.isSuccess());
            assertTrue(applied.isRestartRecommended());
            assertFalse(applied.isRolledBack());
            assertNotNull(applied.getRollbackBackupFileName());
            Path rollbackFile = dataRoot.resolve(BackupMigrationService.BACKUPS_DIR_NAME).resolve(applied.getRollbackBackupFileName());
            assertTrue(Files.isRegularFile(rollbackFile), "恢复前必须自动保留本机热备回滚副本");

            // 验证原岗位、简历与情报截图 100% 完好恢复，且本机 auth-lock.json 未被破坏
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                assertEquals(1L, queryLong(s, "SELECT COUNT(*) FROM boss_data"));
                assertEquals("资深架构师", queryString(s, "SELECT job_name FROM boss_data WHERE id = 1"));
            }
            assertEquals("PDF_MASTER_RESUME_BYTES", Files.readString(props.resolveResumeDir().resolve("master.pdf"), StandardCharsets.UTF_8));
            assertEquals("BOSS_CARD_PNG", Files.readString(props.resolveBossResumeDir().resolve("card.png"), StandardCharsets.UTF_8));
            assertEquals("INTEL_SHOT_PNG", Files.readString(props.resolveIntelImageDir().resolve("interview.png"), StandardCharsets.UTF_8));
            assertTrue(Files.isRegularFile(props.resolveAuthLockFile()), "恢复业务数据绝不得破坏本机访问密码锁");

            // 7. 恢复成功后 /overview 应持久暴露 restartRequiredPending=true，且导出/预检被阻止直到重启
            var postOverview = service.getOverview();
            assertTrue(postOverview.isRestartRequiredPending(), "恢复成功后应向前端暴露待重启冻结态");
            assertNotNull(postOverview.getBusyReason());
            assertTrue(postOverview.getBusyReason().contains("重启"));
            assertThrows(BackupMigrationService.BusyTaskException.class, () -> service.exportBackup(false));
            assertThrows(BackupMigrationService.BusyTaskException.class,
                    () -> service.inspectBackup(new ByteArrayInputStream(backupBytes)));
        }
    }

    @Test
    void controllerEnforcesLocalAccessGuardAuthVerifiedSessionAndSameOriginHeader(@TempDir Path tempDir) throws Exception {
        Path dataRoot = tempDir.resolve("auth-check");
        try (HikariDataSource ds = createSeededWalDataSource(dataRoot)) {
            BackupMigrationService service = new BackupMigrationService(
                    runtimeProps(dataRoot, "server"), ds, "1.2.10", Clock.systemUTC(), () -> null);
            BackupMigrationController controller = new BackupMigrationController(service);

            // 远端未认证请求一律 403
            MockHttpServletRequest remoteUnauth = new MockHttpServletRequest("GET", "/api/backup/overview");
            remoteUnauth.setServerName("nas.example.com");
            remoteUnauth.setRemoteAddr("192.168.1.50");
            assertThrows(ResponseStatusException.class, () -> controller.overview(remoteUnauth));

            // 经过 AccessAuthFilter 认证的 NAS 会话放行
            MockHttpServletRequest remoteAuthed = new MockHttpServletRequest("GET", "/api/backup/overview");
            remoteAuthed.setServerName("nas.example.com");
            remoteAuthed.setRemoteAddr("192.168.1.50");
            remoteAuthed.setAttribute(LocalAccessGuard.AUTH_VERIFIED_ATTR, Boolean.TRUE);
            var resp = controller.overview(remoteAuthed);
            assertEquals(200, resp.getStatusCode().value());
            assertNotNull(resp.getBody());
            assertTrue(resp.getBody().isSuccess());

            // 即使本机回环请求，缺少 X-ZeQi-Request: 1 自定义头也必须被写接口 403 拦截（防跨站静默诱导导出/恢复）
            MockHttpServletRequest localNoCsrfExport = new MockHttpServletRequest("POST", "/api/backup/export");
            localNoCsrfExport.setServerName("127.0.0.1");
            localNoCsrfExport.setRemoteAddr("127.0.0.1");
            assertEquals(403, controller.exportBackup(false, localNoCsrfExport).getStatusCode().value());

            MockHttpServletRequest localNoCsrfRestore = new MockHttpServletRequest("POST", "/api/backup/restore");
            localNoCsrfRestore.setServerName("127.0.0.1");
            localNoCsrfRestore.setRemoteAddr("127.0.0.1");
            assertEquals(403, controller.applyRestore(Map.of("inspectToken", "x", "confirmed", true), localNoCsrfRestore)
                    .getStatusCode().value());
        }
    }

    private static ZeQiRuntimeProperties runtimeProps(Path dataRoot, String runMode) {
        ZeQiRuntimeProperties props = new ZeQiRuntimeProperties();
        props.setRunMode(runMode);
        props.setDataDir(dataRoot.toString());
        return props;
    }

    private static HikariDataSource createSeededWalDataSource(Path dataRoot) throws Exception {
        Path dbFile = dataRoot.resolve("db").resolve("zeqi.db");
        Files.createDirectories(dbFile.getParent());
        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl("jdbc:sqlite:" + dbFile.toAbsolutePath().normalize().toString().replace('\\', '/') + "?busy_timeout=5000&journal_mode=WAL");
        cfg.setDriverClassName("org.sqlite.JDBC");
        cfg.setMaximumPoolSize(4);
        HikariDataSource ds = new HikariDataSource(cfg);

        try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
            s.execute("PRAGMA journal_mode = WAL");
            s.execute("CREATE TABLE config (id INTEGER PRIMARY KEY AUTOINCREMENT, config_key TEXT UNIQUE, config_value TEXT)");
            s.execute("CREATE TABLE boss_config (id INTEGER PRIMARY KEY, keywords TEXT)");
            s.execute("CREATE TABLE boss_data (id INTEGER PRIMARY KEY, job_name TEXT, company_name TEXT)");
            s.execute("CREATE TABLE cookie (id INTEGER PRIMARY KEY AUTOINCREMENT, platform TEXT, cookie_value TEXT)");
            s.execute("CREATE TABLE ai_provider_profile (id TEXT PRIMARY KEY, name TEXT, api_key TEXT, proxy_url TEXT, extra_params_json TEXT)");
            s.execute("CREATE TABLE notification_channel (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT, channel_type TEXT, enabled INTEGER, config_json TEXT)");
            s.execute("CREATE TABLE user_resume (id INTEGER PRIMARY KEY AUTOINCREMENT, title TEXT)");
            s.execute("CREATE TABLE job_track (id INTEGER PRIMARY KEY AUTOINCREMENT, name TEXT)");
            s.execute("CREATE TABLE job_intel_log (id INTEGER PRIMARY KEY AUTOINCREMENT, summary TEXT)");
            s.execute("CREATE TABLE job_application_tracker (id INTEGER PRIMARY KEY AUTOINCREMENT, status TEXT)");

            s.executeUpdate("INSERT INTO boss_config (id, keywords) VALUES (1, 'Java')");
            s.executeUpdate("INSERT INTO boss_data (id, job_name, company_name) VALUES (1, '资深架构师', '择栖科技')");
            s.executeUpdate("INSERT INTO cookie (platform, cookie_value) VALUES ('boss', 'boss-session-cookie-xyz')");
            s.executeUpdate("INSERT INTO ai_provider_profile (id, name, api_key, proxy_url, extra_params_json) VALUES ('p1', 'Main', 'sk-live-secret-999', 'http://alice:TopSecretProxyPass@127.0.0.1:7897', '{\"customHeaders\":{\"Authorization\":\"Bearer gw-secret-header-token\",\"Cookie\":\"corp_sid=header-cookie-secret\"},\"modelMetaOverrides\":{\"gpt-4o\":{\"maxContext\":128000}}}')");
            s.executeUpdate("INSERT INTO config (config_key, config_value) VALUES ('API_KEY', 'sk-live-secret-999')");
            s.executeUpdate("INSERT INTO config (config_key, config_value) VALUES ('AMAP_WEB_KEY', 'amap-secret-777')");
            s.executeUpdate("INSERT INTO config (config_key, config_value) VALUES ('AI_PROXY', 'http://bob:TopSecretProxyPass@proxy.internal:8080')");
            s.executeUpdate("INSERT INTO config (config_key, config_value) VALUES ('BROWSER_CUSTOM_PATH', 'C:/Custom/Chrome/chrome.exe')");
            s.executeUpdate("INSERT INTO config (config_key, config_value) VALUES ('BROWSER_ENGINE_MODE', 'CUSTOM')");
            s.executeUpdate("INSERT INTO config (config_key, config_value) VALUES ('UI_LANG', 'zh-CN')");
            s.executeUpdate("INSERT INTO notification_channel (id, name, channel_type, enabled, config_json) VALUES (1, '企微', 'WECOM', 1, '{\"webhookUrl\":\"https://qyapi.weixin.qq.com/cgi-bin/webhook/send?key=wecom-secret-key-888\",\"titlePrefix\":\"ZeQi\"}')");
            s.executeUpdate("INSERT INTO notification_channel (id, name, channel_type, enabled, config_json) VALUES (2, '邮件', 'EMAIL_SMTP', 1, '{\"host\":\"smtp.example.com\",\"customSmtpCred\":\"smtp-secret-456\"}')");
            s.executeUpdate("INSERT INTO user_resume (title) VALUES ('后端主简历')");
            s.executeUpdate("INSERT INTO job_track (name) VALUES ('Java架构')");
            s.executeUpdate("INSERT INTO job_intel_log (summary) VALUES ('一面复盘')");
            s.executeUpdate("INSERT INTO job_application_tracker (status) VALUES ('INTERVIEW')");
        }
        return ds;
    }

    private static void seedSampleAssetsAndSensitiveFiles(Path dataRoot) throws IOException {
        Files.createDirectories(dataRoot.resolve("resumes"));
        Files.createDirectories(dataRoot.resolve("boss").resolve("resume"));
        Files.createDirectories(dataRoot.resolve("intel-images"));
        Files.createDirectories(dataRoot.resolve("browser-data"));

        Files.writeString(dataRoot.resolve("resumes").resolve("master.pdf"), "PDF_MASTER_RESUME_BYTES", StandardCharsets.UTF_8);
        Files.writeString(dataRoot.resolve("boss").resolve("resume").resolve("card.png"), "BOSS_CARD_PNG", StandardCharsets.UTF_8);
        Files.writeString(dataRoot.resolve("intel-images").resolve("interview.png"), "INTEL_SHOT_PNG", StandardCharsets.UTF_8);

        // 敏感本地运行文件：必须永不进入备份包
        Files.writeString(dataRoot.resolve("auth-lock.json"), "{\"hash\":\"secret\"}", StandardCharsets.UTF_8);
        Files.writeString(dataRoot.resolve(".auth-sessions.json"), "{\"sessions\":[]}", StandardCharsets.UTF_8);
        Files.writeString(dataRoot.resolve("mcp-server.json"), "{\"tokenHash\":\"secret\"}", StandardCharsets.UTF_8);
        Files.writeString(dataRoot.resolve("browser-data").resolve("Cookies"), "BINARY_COOKIE_STORE", StandardCharsets.UTF_8);
    }

    private static byte[] buildRawZip(List<String[]> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (String[] pair : entries) {
                zos.putNextEntry(new ZipEntry(pair[0]));
                zos.write(pair[1].getBytes(StandardCharsets.UTF_8));
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[] buildRawZipBytes(List<Object[]> entries) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipOutputStream zos = new ZipOutputStream(baos)) {
            for (Object[] pair : entries) {
                zos.putNextEntry(new ZipEntry((String) pair[0]));
                zos.write((byte[]) pair[1]);
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static byte[] tamperEntryInZip(Path sourceZip, String targetEntry, byte[] newContent) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream();
        try (ZipFile zf = new ZipFile(sourceZip.toFile());
             ZipOutputStream zos = new ZipOutputStream(baos)) {
            Enumeration<? extends ZipEntry> entries = zf.entries();
            while (entries.hasMoreElements()) {
                ZipEntry e = entries.nextElement();
                zos.putNextEntry(new ZipEntry(e.getName()));
                if (targetEntry.equals(e.getName())) {
                    zos.write(newContent);
                } else {
                    try (InputStream in = zf.getInputStream(e)) {
                        in.transferTo(zos);
                    }
                }
                zos.closeEntry();
            }
        }
        return baos.toByteArray();
    }

    private static long queryLong(Statement s, String sql) throws Exception {
        try (ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    private static String queryString(Statement s, String sql) throws Exception {
        try (ResultSet rs = s.executeQuery(sql)) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }
}
