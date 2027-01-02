package com.zeqi.application.backup;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.backup.BackupModels.BackupManifest;
import com.zeqi.application.backup.BackupModels.ManifestFileEntry;
import com.zeqi.application.backup.BackupModels.RestoreApplyDto;
import com.zeqi.application.backup.BackupModels.RestoreInspectDto;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.notification.dto.NotificationModels;
import com.zeqi.application.notification.service.NotificationDispatchService;
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.JobAvailabilityVerifyService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.security.AuthLockService;
import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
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
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.Enumeration;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();
            mockMvc.perform(post("/api/backup/export")
                            .with(r -> {
                                r.setServerName("127.0.0.1");
                                r.setRemoteAddr("127.0.0.1");
                                return r;
                            }))
                    .andExpect(status().isForbidden());

            MockHttpServletRequest localNoCsrfRestore = new MockHttpServletRequest("POST", "/api/backup/restore");
            localNoCsrfRestore.setServerName("127.0.0.1");
            localNoCsrfRestore.setRemoteAddr("127.0.0.1");
            assertEquals(403, controller.applyRestore(Map.of("inspectToken", "x", "confirmed", true), localNoCsrfRestore)
                    .getStatusCode().value());

            // 真实 Spring MVC 异步流式下载验收（回归 B1）：必须返回 200 有效 ZIP 且流式完成后清理临时 ZIP
            MvcResult asyncStart = mockMvc.perform(post("/api/backup/export")
                            .header(AuthLockService.CSRF_HEADER_NAME, AuthLockService.CSRF_HEADER_VALUE)
                            .with(r -> {
                                r.setServerName("127.0.0.1");
                                r.setRemoteAddr("127.0.0.1");
                                return r;
                            }))
                    .andExpect(request().asyncStarted())
                    .andReturn();
            MvcResult finished = mockMvc.perform(asyncDispatch(asyncStart))
                    .andExpect(status().isOk())
                    .andReturn();
            byte[] downloadedZip = finished.getResponse().getContentAsByteArray();
            assertTrue(downloadedZip.length > 100, "导出下载接口必须返回非空 ZIP 字节流");
            assertEquals((byte) 'P', downloadedZip[0]);
            assertEquals((byte) 'K', downloadedZip[1]);

            // 收到的 ZIP 必须可被 inspectBackup 完整校验通过
            RestoreInspectDto reInspected = service.inspectBackup(new ByteArrayInputStream(downloadedZip));
            assertTrue(reInspected.isSuccess());
            assertTrue(service.cancelStagedInspection(reInspected.getInspectToken()));

            // 确认暂存目录内无遗留 zeqi-export-*.zip 临时文件
            Path stagingRoot = dataRoot.resolve(BackupMigrationService.STAGING_DIR_NAME);
            if (Files.isDirectory(stagingRoot)) {
                try (Stream<Path> files = Files.list(stagingRoot)) {
                    assertEquals(0L, files.filter(p -> p.getFileName().toString().startsWith("zeqi-export-")).count(),
                            "流式下载完成后必须自动删除暂存 ZIP");
                }
            }
        }
    }

    @Test
    void postRestoreIntegrityFailureRollsBackDbAndIncompleteRollbackKeepsMaintenanceFrozenUntilRecovered(@TempDir Path tempDir) throws Exception {
        Path dataRoot = tempDir.resolve("rollback-freeze-check");
        try (HikariDataSource ds = createSeededWalDataSource(dataRoot)) {
            seedSampleAssetsAndSensitiveFiles(dataRoot);
            ZeQiRuntimeProperties props = runtimeProps(dataRoot, "server");
            PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();
            BackupMigrationService service = new BackupMigrationService(
                    props, ds, "1.2.11", Clock.systemUTC(), () -> null);
            service.coordinatorOverrideForTest = coordinator;

            BackupMigrationService.ExportedZip exported = service.exportBackup(false);
            byte[] backupBytes = Files.readAllBytes(exported.tempFile());
            Files.deleteIfExists(exported.tempFile());

            // 覆盖当前库岗位 ID 为 99（备份中为 1）
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM boss_data");
                s.executeUpdate("INSERT INTO boss_data (id, job_name, company_name) VALUES (99, '原库岗位99', '原库公司')");
            }
            RestoreInspectDto inspected = service.inspectBackup(new ByteArrayInputStream(backupBytes));

            // 回归 B2：SQLite restore() 已写回后，在 PRAGMA integrity_check 之前抛异常，必须真实回滚原库 ID=99
            service.afterRawDbRestoreBeforeCheckHookForTest = () -> {
                throw new RuntimeException("模拟 PRAGMA integrity_check 异常");
            };
            BackupMigrationService.RestoreFailedAndRolledBackException b2Ex = assertThrows(
                    BackupMigrationService.RestoreFailedAndRolledBackException.class,
                    () -> service.applyRestore(inspected.getInspectToken()));
            service.afterRawDbRestoreBeforeCheckHookForTest = null;
            assertTrue(b2Ex.isRolledBack(), "自动回滚成功应报告 rolledBack=true");
            assertFalse(coordinator.isMaintenanceFrozen(), "全部回滚成功应解除维护冻结");
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                assertEquals(1L, queryLong(s, "SELECT COUNT(*) FROM boss_data"));
                assertEquals(99L, queryLong(s, "SELECT id FROM boss_data"));
            }

            // 回归 B3 + R2：恢复与回滚先后失败时，必须保持维护冻结且禁止 AI/简报/核验继续写入，同时允许用户直接重传回滚包恢复
            service.afterDbRestoreHookForTest = () -> {
                throw new RuntimeException("模拟目录切换异常");
            };
            service.beforeRollbackDbHookForTest = () -> {
                throw new RuntimeException("模拟数据库回滚异常");
            };
            BackupMigrationService.RestoreFailedAndRolledBackException b3Ex = assertThrows(
                    BackupMigrationService.RestoreFailedAndRolledBackException.class,
                    () -> service.applyRestore(inspected.getInspectToken()));
            service.afterDbRestoreHookForTest = null;
            service.beforeRollbackDbHookForTest = null;
            assertFalse(b3Ex.isRolledBack(), "回滚失败必须如实报告 rolledBack=false");
            assertTrue(coordinator.isMaintenanceFrozen(), "自动回滚失败后严禁解除维护冻结");
            assertFalse(coordinator.tryAcquireAnalysisSlot(), "回滚失败冻结态下不得领取新的 AI 任务");

            // 验证 R2：定时简报与手动在招核验均遵守维护冻结
            NotificationDispatchService dispatchMock = mock(NotificationDispatchService.class);
            NotificationRhythmService rhythmService = new NotificationRhythmService(dispatchMock, null, null, null, null);
            rhythmService.setMonitorCoordinatorForTesting(coordinator);
            assertNull(rhythmService.processScheduledDigestTick(LocalDateTime.now()));
            JobAvailabilityVerifyService verifyService = new JobAvailabilityVerifyService(null, null);
            verifyService.setMonitorCoordinatorForTesting(coordinator);
            assertThrows(IllegalStateException.class,
                    () -> verifyService.startVerification("soe", new JobAvailabilityVerifyService.VerifyStartRequest()));

            // 验证概览向前端透出回滚失败保护状态与回滚包路径，且此时仍可上传回滚包完成恢复（不陷入死局）
            var overviewAfterFail = service.getOverview();
            assertTrue(overviewAfterFail.isRollbackIncompletePendingRecovery());
            assertNotNull(overviewAfterFail.getRollbackIncompleteBackupPath());
            assertThrows(BackupMigrationService.BusyTaskException.class, () -> service.exportBackup(false));

            Path rollbackZipFile = dataRoot.resolve(overviewAfterFail.getRollbackIncompleteBackupPath());
            assertTrue(Files.isRegularFile(rollbackZipFile));
            RestoreInspectDto rollbackInspected = service.inspectBackup(Files.newInputStream(rollbackZipFile));
            assertTrue(rollbackInspected.isSuccess());
            RestoreApplyDto recovered = service.applyRestore(rollbackInspected.getInspectToken());
            assertTrue(recovered.isSuccess());
            assertTrue(coordinator.isMaintenanceFrozen(), "自救恢复成功后应保持待重启冻结");
            var overviewAfterRecover = service.getOverview();
            assertFalse(overviewAfterRecover.isRollbackIncompletePendingRecovery());
            assertTrue(overviewAfterRecover.isRestartRequiredPending());
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                assertEquals(99L, queryLong(s, "SELECT id FROM boss_data"), "使用回滚包自救恢复后应找回原库岗位 99");
            }
        }
    }

    @Test
    void proxyPasswordsWithAtSignStrippedLimitsEnforcedResumeDriftAbortedAndExpiredStagingProtected(@TempDir Path tempDir) throws Exception {
        Path dataRoot = tempDir.resolve("security-limits-check");
        try (HikariDataSource ds = createSeededWalDataSource(dataRoot)) {
            seedSampleAssetsAndSensitiveFiles(dataRoot);
            // 回归 B6：密码含未编码 '@' 的全局代理与模型专属代理都不得明文残留
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("UPDATE config SET config_value = 'http://test:p@ss@proxy.example:8080' WHERE config_key = 'AI_PROXY'");
                s.executeUpdate("UPDATE ai_provider_profile SET proxy_url = 'http://alice:m@gic@127.0.0.1:7897' WHERE id = 'p1'");
            }
            // 同步补齐带 file_sha256 的简历表结构以验证 B5
            Path resumeFile = dataRoot.resolve("resumes").resolve("master.pdf");
            String initialResumeSha = BackupZipSupport.sha256Hex(resumeFile);
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.execute("ALTER TABLE user_resume ADD COLUMN relative_path TEXT");
                s.execute("ALTER TABLE user_resume ADD COLUMN file_sha256 TEXT");
                s.executeUpdate("UPDATE user_resume SET relative_path = 'master.pdf', file_sha256 = '" + initialResumeSha + "'");
            }

            ZeQiRuntimeProperties props = runtimeProps(dataRoot, "server");
            AtomicReference<Instant> nowRef = new AtomicReference<>(Instant.parse("2026-12-31T08:00:00Z"));
            Clock mutableClock = new Clock() {
                @Override public ZoneId getZone() { return ZoneOffset.UTC; }
                @Override public Clock withZone(ZoneId zone) { return this; }
                @Override public Instant instant() { return nowRef.get(); }
            };
            BackupMigrationService service = new BackupMigrationService(
                    props, ds, "1.2.11", mutableClock, () -> null);

            // 1. 验证 B6：导出后数据库明文字节中零代理密码残留，且两处均被清空
            BackupMigrationService.ExportedZip exported = service.exportBackup(false);
            byte[] validZipBytes = Files.readAllBytes(exported.tempFile());
            Files.deleteIfExists(exported.tempFile());
            try (ZipFile zf = new ZipFile(Files.write(tempDir.resolve("b6.zip"), validZipBytes).toFile())) {
                byte[] dbBytes = zf.getInputStream(zf.getEntry(BackupModels.DB_ENTRY)).readAllBytes();
                String raw = new String(dbBytes, StandardCharsets.ISO_8859_1);
                assertFalse(raw.contains("p@ss"), "全局代理密码不得明文残留");
                assertFalse(raw.contains("m@gic"), "模型专属代理密码不得明文残留");
                Path checkDb = tempDir.resolve("b6-check.db");
                Files.write(checkDb, dbBytes);
                try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + checkDb.toString().replace('\\', '/'));
                     Statement s = c.createStatement()) {
                    assertEquals("", queryString(s, "SELECT config_value FROM config WHERE config_key = 'AI_PROXY'"));
                    assertEquals("", queryString(s, "SELECT proxy_url FROM ai_provider_profile WHERE id = 'p1'"));
                }
            }

            // 2. 验证 B5：拍完数据库快照后磁盘简历被替换为新版本 -> 中止导出防止错配
            service.afterDbSnapshotBeforePackHookForTest = () -> {
                try {
                    Files.writeString(resumeFile, "REPLACED_CONCURRENT_RESUME_CONTENT", StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            };
            assertThrows(BackupMigrationService.BusyTaskException.class, () -> service.exportBackup(false));
            service.afterDbSnapshotBeforePackHookForTest = null;
            Files.writeString(resumeFile, "PDF_MASTER_RESUME_BYTES", StandardCharsets.UTF_8);

            // 3. 验证 B4 + R8：写端超限时，导出和恢复前回滚包均被拒绝、不留残缺回滚文件且不覆盖原库
            service.zipLimitsOverrideForTest = new BackupZipSupport.ZipLimits(10_000, 4 * 1024 * 1024, 1024, 1024 * 1024, 1024 * 1024);
            assertThrows(IOException.class, () -> service.exportBackup(false));
            RestoreInspectDto inspectedForB4 = service.inspectBackup(new ByteArrayInputStream(validZipBytes));
            assertThrows(IOException.class, () -> service.applyRestore(inspectedForB4.getInspectToken()));
            assertTrue(service.getOverview().getRecentRollbackBackups().isEmpty(), "写失败的回滚包不得进入可用回滚列表");
            service.zipLimitsOverrideForTest = null;

            // 4. 验证 R3 + R4：过期后定时清理可回收暂存目录；但恢复已抢锁执行时并发提交不会在锁外删掉正在使用的暂存目录
            RestoreInspectDto inspectedForR4 = service.inspectBackup(new ByteArrayInputStream(validZipBytes));
            AtomicReference<Exception> secondCallerErr = new AtomicReference<>();
            service.afterDbRestoreHookForTest = () -> {
                // 模拟首线程已进入恢复期间，时钟跨过 15 分钟 TTL，第二个线程并发提交 applyRestore
                nowRef.set(nowRef.get().plus(Duration.ofMinutes(20)));
                Thread second = new Thread(() -> {
                    try {
                        service.applyRestore(inspectedForR4.getInspectToken());
                    } catch (Exception ex) {
                        secondCallerErr.set(ex);
                    }
                });
                second.start();
                try {
                    second.join(5000);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            };
            RestoreApplyDto r4Applied = service.applyRestore(inspectedForR4.getInspectToken());
            service.afterDbRestoreHookForTest = null;
            assertTrue(r4Applied.isSuccess(), "并发过期请求不得在锁外删掉正在恢复的附件目录");
            assertInstanceOf(BackupMigrationService.BusyTaskException.class, secondCallerErr.get());

            // 5. 验证 R3 定时清理：新服务实例中过期暂存目录在 cleanupExpiredStagingPeriodically 执行后立即被回收
            BackupMigrationService service2 = new BackupMigrationService(
                    props, ds, "1.2.11", mutableClock, () -> null);
            RestoreInspectDto expInspect = service2.inspectBackup(new ByteArrayInputStream(validZipBytes));
            Path expDir = dataRoot.resolve(BackupMigrationService.STAGING_DIR_NAME).resolve("inspect-" + expInspect.getInspectToken());
            assertTrue(Files.isDirectory(expDir));
            nowRef.set(nowRef.get().plus(Duration.ofMinutes(20)));
            service2.cleanupExpiredStagingPeriodically();
            assertFalse(Files.exists(expDir), "定时清理应回收已过期的预检暂存目录");
        }
    }

    @Test
    void caseInsensitiveFileCollisionRejectedOnCaseInsensitiveFs(@TempDir Path tempDir) throws Exception {
        // 回归 R5：Windows/macOS 大小写不敏感文件系统上，ZIP 内同时存在 Master.pdf 与 master.pdf 必须显式拒绝
        Path probeUpper = tempDir.resolve("CaseProbe.txt");
        Path probeLower = tempDir.resolve("caseprobe.txt");
        Files.writeString(probeUpper, "A", StandardCharsets.UTF_8);
        boolean caseInsensitiveFs = Files.exists(probeLower);
        if (!caseInsensitiveFs) {
            return;
        }
        byte[] dupZip = buildRawZip(List.of(
                new String[]{"resumes/Master.pdf", "CONTENT_A"},
                new String[]{"resumes/master.pdf", "CONTENT_B"},
                new String[]{"manifest.json", "{}"}
        ));
        Path zipPath = tempDir.resolve("case-collision.zip");
        Files.write(zipPath, dupZip);
        IOException ex = assertThrows(IOException.class,
                () -> BackupZipSupport.extractAndVerifyZip(zipPath, tempDir.resolve("out")));
        assertTrue(ex.getMessage().contains("大小写冲突"));
    }

    @Test
    void recoveryRetriesPreserveOriginalIntactRollbackAndIgnoreStaleImportedAiRows(@TempDir Path tempDir) throws Exception {
        Path dataRoot = tempDir.resolve("recovery-rotation-check");
        try (HikariDataSource ds = createSeededWalDataSource(dataRoot)) {
            seedSampleAssetsAndSensitiveFiles(dataRoot);
            ZeQiRuntimeProperties props = runtimeProps(dataRoot, "server");
            PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();

            // 模拟导入脏库后表里残留 1 条 ANALYZING 记录，但本机实际在途工作线程为 0
            JobAnalysisQueueService aiQueueMock = mock(JobAnalysisQueueService.class);
            when(aiQueueMock.getQueueSummary()).thenReturn(
                    com.zeqi.application.scoring.dto.Phase3Models.QueueSummaryDto.builder().running(1).activeTotal(1).build());
            when(aiQueueMock.getInFlightWorkerCount()).thenReturn(0);

            BackupMigrationService service = new BackupMigrationService(
                    props, ds, "1.2.11", Clock.systemUTC(), null);
            service.coordinatorOverrideForTest = coordinator;

            // 先在未接管 aiQueueMock 前导出含岗位 ID=1 的迁徙包，再将当前原库改为岗位 ID=99
            BackupMigrationService.ExportedZip exported = service.exportBackup(false);
            byte[] incomingZip = Files.readAllBytes(exported.tempFile());
            Files.deleteIfExists(exported.tempFile());

            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM boss_data");
                s.executeUpdate("INSERT INTO boss_data (id, job_name, company_name) VALUES (99, '原库岗位99', '原库公司')");
            }

            // 首次恢复 + 自动回滚同时失败，进入冻结自救态并记录唯一完好的原始回滚包
            RestoreInspectDto firstInspect = service.inspectBackup(new ByteArrayInputStream(incomingZip));
            service.afterDbRestoreHookForTest = () -> { throw new RuntimeException("模拟目录切换失败"); };
            service.beforeRollbackDbHookForTest = () -> { throw new RuntimeException("模拟回滚库失败"); };
            BackupMigrationService.RestoreFailedAndRolledBackException firstEx = assertThrows(
                    BackupMigrationService.RestoreFailedAndRolledBackException.class,
                    () -> service.applyRestore(firstInspect.getInspectToken()));
            service.beforeRollbackDbHookForTest = null;
            assertFalse(firstEx.isRolledBack());
            assertTrue(coordinator.isMaintenanceFrozen());

            String intactRelPath = service.getOverview().getRollbackIncompleteBackupPath();
            assertNotNull(intactRelPath);
            Path intactZip = dataRoot.resolve(intactRelPath);
            assertTrue(Files.isRegularFile(intactZip));

            // 回归 P2-4 (B3)：挂载存在表内死行 running=1、但本机 inFlight=0 的 AI 队列，自救阶段不得被误拦
            service.aiQueueOverrideForTest = aiQueueMock;
            assertNull(service.resolveBusyReason(), "冻结自救阶段表内残留的历史 ANALYZING 行不得阻断在线自救");

            // 回归 P1-1 (B3)：连续 5 次使用原始完好回滚包重试均失败，原始回滚包必须保持完好且不生成脏回滚包顶出轮转
            for (int i = 0; i < 5; i++) {
                RestoreInspectDto retryInspect = service.inspectBackup(Files.newInputStream(intactZip));
                assertTrue(retryInspect.isSuccess());
                BackupMigrationService.RestoreFailedAndRolledBackException retryEx = assertThrows(
                        BackupMigrationService.RestoreFailedAndRolledBackException.class,
                        () -> service.applyRestore(retryInspect.getInspectToken()));
                assertFalse(retryEx.isRolledBack(), "自救重试失败不得误报已回滚完好");
                assertTrue(retryEx.getMessage().contains(intactRelPath), "错误指引必须始终指向最初完好回滚包");
                assertTrue(coordinator.isMaintenanceFrozen());
            }

            assertTrue(Files.isRegularFile(intactZip), "连续重试 5 次失败后最初完好回滚包绝不可被轮转删除");
            Path backupsDir = dataRoot.resolve(BackupMigrationService.BACKUPS_DIR_NAME);
            try (Stream<Path> s = Files.list(backupsDir)) {
                List<Path> rollbacks = s.filter(p -> p.getFileName().toString().startsWith(BackupMigrationService.ROLLBACK_PREFIX))
                        .toList();
                assertEquals(1, rollbacks.size(), "自救失败重试不得把脏库写入正式回滚包列表");
            }

            // 故障排除后第 6 次使用同一完好回滚包成功恢复原库岗位 99
            service.afterDbRestoreHookForTest = null;
            RestoreInspectDto finalInspect = service.inspectBackup(Files.newInputStream(intactZip));
            RestoreApplyDto ok = service.applyRestore(finalInspect.getInspectToken());
            assertTrue(ok.isSuccess());
            assertEquals(intactRelPath, ok.getRollbackBackupPath());
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                assertEquals(99L, queryLong(s, "SELECT id FROM boss_data"), "自救完成后必须完整找回原库岗位 99");
            }
        }
    }

    @Test
    void proxyHashAndQueryTokenStrippedPlatformSyncResumeVerifiedRescoringAndInstantPushGuarded(@TempDir Path tempDir) throws Exception {
        Path dataRoot = tempDir.resolve("security-sync-busy-check");
        try (HikariDataSource ds = createSeededWalDataSource(dataRoot)) {
            seedSampleAssetsAndSensitiveFiles(dataRoot);
            // 回归 P1-3 (B6)：含未编码 '#' 的代理密码与带 ?token=... 的自定义模型代理都不得残留
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("UPDATE config SET config_value = 'http://bob:p#ssSecret@proxy.internal:8080' WHERE config_key = 'AI_PROXY'");
                s.executeUpdate("UPDATE ai_provider_profile SET proxy_url = 'https://proxy.example.com:8443/v1?token=super-secret-tok#frag' WHERE id = 'p1'");
            }
            // 回归 P2-5 (B5)：平台同步简历同样落盘 source.md 并保存 file_sha256，并发变更必须中止导出
            Path syncedResumeFile = dataRoot.resolve("resumes").resolve("1").resolve("source.md");
            Files.createDirectories(syncedResumeFile.getParent());
            Files.writeString(syncedResumeFile, "# BOSS 同步简历 v1", StandardCharsets.UTF_8);
            String syncedSha = BackupZipSupport.sha256Hex(syncedResumeFile);
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.execute("ALTER TABLE user_resume ADD COLUMN relative_path TEXT");
                s.execute("ALTER TABLE user_resume ADD COLUMN file_sha256 TEXT");
                s.execute("ALTER TABLE user_resume ADD COLUMN platform_sync_source TEXT");
                s.executeUpdate("UPDATE user_resume SET relative_path = '1/source.md', file_sha256 = '"
                        + syncedSha + "', platform_sync_source = 'boss'");
            }

            ZeQiRuntimeProperties props = runtimeProps(dataRoot, "server");
            BackupMigrationService service = new BackupMigrationService(
                    props, ds, "1.2.11", Clock.systemUTC(), null);

            // 1. B6：验证原始 ZIP 内数据库字节中无凭据明文残留
            BackupMigrationService.ExportedZip exported = service.exportBackup(false);
            byte[] zipBytes = Files.readAllBytes(exported.tempFile());
            Files.deleteIfExists(exported.tempFile());
            try (ZipFile zf = new ZipFile(Files.write(tempDir.resolve("b6-v2.zip"), zipBytes).toFile())) {
                byte[] dbBytes = zf.getInputStream(zf.getEntry(BackupModels.DB_ENTRY)).readAllBytes();
                String raw = new String(dbBytes, StandardCharsets.ISO_8859_1);
                assertFalse(raw.contains("p#ssSecret"), "含 # 的代理密码不得明文残留");
                assertFalse(raw.contains("super-secret-tok"), "自定义代理 URL 的 ?token= 参数不得明文残留");
                Path checkDb = tempDir.resolve("b6-v2.db");
                Files.write(checkDb, dbBytes);
                try (Connection c = DriverManager.getConnection("jdbc:sqlite:" + checkDb.toString().replace('\\', '/'));
                     Statement s = c.createStatement()) {
                    assertEquals("", queryString(s, "SELECT config_value FROM config WHERE config_key = 'AI_PROXY'"));
                    assertEquals("https://proxy.example.com:8443",
                            queryString(s, "SELECT proxy_url FROM ai_provider_profile WHERE id = 'p1'"));
                }
            }

            // 2. B5：平台同步简历在快照后被并发覆盖 -> 必须中止导出
            service.afterDbSnapshotBeforePackHookForTest = () -> {
                try {
                    Files.writeString(syncedResumeFile, "# BOSS 同步简历 v2 (并发变更)", StandardCharsets.UTF_8);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            };
            assertThrows(BackupMigrationService.BusyTaskException.class, () -> service.exportBackup(false));
            service.afterDbSnapshotBeforePackHookForTest = null;

            // 3. Risk #5 + P3-9 (R6)：初筛重算进行中阻塞恢复，且预检静态 warnings 不混入瞬时忙碌文案
            PreScreenScoringService preScreenMock = mock(PreScreenScoringService.class);
            when(preScreenMock.isRescoringInProgress()).thenReturn(true);
            service.preScreenScoringOverrideForTest = preScreenMock;
            RestoreInspectDto busyInspect = service.inspectBackup(new ByteArrayInputStream(zipBytes));
            assertNotNull(busyInspect.getBusyReason());
            assertTrue(busyInspect.getBusyReason().contains("重算"));
            assertTrue(busyInspect.getWarnings().stream().noneMatch(w -> w.contains("后台任务正在运行")),
                    "预检静态 warnings 不应固化瞬时忙碌状态");
            assertThrows(BackupMigrationService.BusyTaskException.class,
                    () -> service.applyRestore(busyInspect.getInspectToken()));
            when(preScreenMock.isRescoringInProgress()).thenReturn(false);
            assertNull(service.resolveBusyReason());

            // 4. Risk #4 尾巴 + P1 手动简报：维护冻结期间即时推送、告警、截止提醒与手动简报均立即跳过；手动简报发送在途时 isDeliveryInFlight=true
            PlatformMonitorCoordinator frozenCoord = new PlatformMonitorCoordinator();
            assertTrue(frozenCoord.tryFreezeMaintenance());
            NotificationDispatchService dispatchMock = mock(NotificationDispatchService.class);
            NotificationRhythmService rhythm = new NotificationRhythmService(dispatchMock, null, null, null, null);
            rhythm.setMonitorCoordinatorForTesting(frozenCoord);
            assertTrue(rhythm.evaluateAndPushNewJobs("boss", Map.of(1L, List.of(10L)), List.of(), LocalDateTime.now()).isSkipped());
            assertTrue(rhythm.evaluateAndPushAiUpgrade("boss", new BossJobDataEntity(), new JobEvaluationEntity(), 1L, LocalDateTime.now()).isSkipped());
            assertTrue(rhythm.sendPlatformAlert("boss", NotificationModels.EVENT_LOGIN_EXPIRED, "expired", LocalDateTime.now()).isSkipped());
            assertTrue(rhythm.dispatchSoeDeadlineReminder(List.of(new BossJobDataEntity()), 3, LocalDateTime.now()).isSkipped());
            assertTrue(rhythm.sendDailyDigestNow().isSkipped(), "维护冻结时手动简报必须被拦截");
            verify(dispatchMock, never()).dispatch(any());
            verify(dispatchMock, never()).dispatch(any(), org.mockito.ArgumentMatchers.anyBoolean());
            assertFalse(rhythm.isDeliveryInFlight());

            // 反向验证：手动简报在发送通道中途暂停时 isDeliveryInFlight() 必须返回 true，发送完成后归零
            PlatformMonitorCoordinator liveCoord = new PlatformMonitorCoordinator();
            NotificationDispatchService liveDispatch = mock(NotificationDispatchService.class);
            NotificationModels.NotificationPolicyDto policy = NotificationModels.NotificationPolicyDto.builder()
                    .enabled(true).digestEnabled(true).digestTimes(List.of("09:00")).build();
            when(liveDispatch.readStoredPolicy()).thenReturn(policy);
            CountDownLatch manualInFlight = new CountDownLatch(1);
            CountDownLatch releaseManual = new CountDownLatch(1);
            when(liveDispatch.dispatch(any(), org.mockito.ArgumentMatchers.eq(true))).thenAnswer(inv -> {
                manualInFlight.countDown();
                releaseManual.await(5, TimeUnit.SECONDS);
                return NotificationModels.DispatchSummary.builder().sentChannels(1).outcomes(List.of()).build();
            });
            NotificationRhythmService liveRhythm = new NotificationRhythmService(liveDispatch, null, null, null, null);
            liveRhythm.setMonitorCoordinatorForTesting(liveCoord);
            Thread manualThread = new Thread(liveRhythm::sendDailyDigestNow);
            manualThread.start();
            assertTrue(manualInFlight.await(5, TimeUnit.SECONDS), "手动简报应进入分发阶段");
            assertTrue(liveRhythm.isDeliveryInFlight(), "手动简报发送中途必须向恢复判忙报告在途状态");
            releaseManual.countDown();
            manualThread.join(5000);
            assertFalse(liveRhythm.isDeliveryInFlight(), "手动简报结束后在途计数必须释放");

            // 5. P3-4：过期令牌取消幂等返回 true，且传入旧令牌绝不误删另一会话的新预检暂存
            RestoreInspectDto activeInspect = service.inspectBackup(new ByteArrayInputStream(zipBytes));
            Path activeDir = dataRoot.resolve(BackupMigrationService.STAGING_DIR_NAME)
                    .resolve("inspect-" + activeInspect.getInspectToken());
            assertTrue(Files.isDirectory(activeDir));
            assertTrue(service.cancelStagedInspection("expired-or-absent-token"), "已过期或不存在的令牌取消应幂等返回 true");
            assertTrue(Files.isDirectory(activeDir), "取消旧令牌绝不可误删当前活跃的另一份预检暂存");
            assertTrue(service.cancelStagedInspection(activeInspect.getInspectToken()));
            assertFalse(Files.exists(activeDir));
        }
    }

    @Test
    void synchronousSoeVerificationBlocksRestoreUntilFinishedPreventingCrossDbOverwrite(@TempDir Path tempDir) throws Exception {
        // 回归 P1-2 (R2)：恢复前已进入同步央国企核验的线程必须与 hasRunningVerification 互斥，避免旧线程写脏新库
        Path dataRoot = tempDir.resolve("soe-verify-race-check");
        try (HikariDataSource ds = createSeededWalDataSource(dataRoot)) {
            seedSampleAssetsAndSensitiveFiles(dataRoot);
            ZeQiRuntimeProperties props = runtimeProps(dataRoot, "server");
            PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();

            BackupMigrationService service = new BackupMigrationService(
                    props, ds, "1.2.11", Clock.systemUTC(), null);
            service.coordinatorOverrideForTest = coordinator;

            // 先生成新库备份包（岗位 ID=8，2035 年截止，ACTIVE）
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.executeUpdate("DELETE FROM boss_data");
                s.executeUpdate("INSERT INTO boss_data (id, job_name, company_name) VALUES (8, '新库2035岗', '新公司')");
            }
            BackupMigrationService.ExportedZip exported = service.exportBackup(false);
            byte[] newDbZip = Files.readAllBytes(exported.tempFile());
            Files.deleteIfExists(exported.tempFile());

            // 模拟旧库岗位 ID=8 已过 2020 年截止日，核验读到旧岗位后在写库前暂停
            CountDownLatch verifyEntered = new CountDownLatch(1);
            CountDownLatch releaseVerify = new CountDownLatch(1);
            AtomicBoolean restoreCompleted = new AtomicBoolean(false);
            AtomicBoolean wroteAfterRestore = new AtomicBoolean(false);

            BossJobDataEntity oldExpiredJob = new BossJobDataEntity();
            oldExpiredJob.setId(8L);
            oldExpiredJob.setJobName("旧库2020过期岗");
            oldExpiredJob.setCompanyName("旧公司");
            oldExpiredJob.setDeadlineAt(LocalDateTime.of(2020, 1, 1, 0, 0));

            PlatformJobAdapter soeAdapterMock = mock(PlatformJobAdapter.class);
            when(soeAdapterMock.platform()).thenReturn(ScoringModels.PLATFORM_SOE);
            when(soeAdapterMock.markObjectivePlatformClosed(8L)).thenAnswer(inv -> {
                verifyEntered.countDown();
                releaseVerify.await(5, TimeUnit.SECONDS);
                if (restoreCompleted.get()) {
                    wroteAfterRestore.set(true);
                }
                return true;
            });
            PlatformJobAdapterRegistry registryMock = mock(PlatformJobAdapterRegistry.class);
            when(registryMock.getRequired(ScoringModels.PLATFORM_SOE)).thenReturn(soeAdapterMock);
            when(registryMock.getScoringViewById(ScoringModels.PLATFORM_SOE, 8L)).thenReturn(oldExpiredJob);

            JobAvailabilityVerifyService verifyService = new JobAvailabilityVerifyService(registryMock, null);
            verifyService.setMonitorCoordinatorForTesting(coordinator);
            service.availabilityVerifyOverrideForTest = verifyService;

            RestoreInspectDto inspected = service.inspectBackup(new ByteArrayInputStream(newDbZip));

            JobAvailabilityVerifyService.VerifyStartRequest req = new JobAvailabilityVerifyService.VerifyStartRequest();
            req.setMode("IDS");
            req.setIds(List.of(8L));

            Thread verifyThread = new Thread(() -> verifyService.startVerification(ScoringModels.PLATFORM_SOE, req));
            verifyThread.start();
            assertTrue(verifyEntered.await(5, TimeUnit.SECONDS), "核验线程应进入写库临界区");

            AtomicReference<Throwable> restoreErr = new AtomicReference<>();
            Thread restoreThread = new Thread(() -> {
                try {
                    RestoreApplyDto applied = service.applyRestore(inspected.getInspectToken());
                    assertTrue(applied.isSuccess());
                    restoreCompleted.set(true);
                } catch (Throwable t) {
                    restoreErr.set(t);
                }
            });
            restoreThread.start();

            // 稍等确认恢复线程被 hasRunningVerification 阻塞，尚未切库
            Thread.sleep(150);
            assertFalse(restoreCompleted.get(), "同步核验尚未结束前绝不可完成切库");

            releaseVerify.countDown();
            verifyThread.join(5000);
            restoreThread.join(5000);

            assertNull(restoreErr.get(), () -> "恢复不应失败: " + restoreErr.get());
            assertTrue(restoreCompleted.get(), "核验结束后恢复应顺利完成");
            assertFalse(wroteAfterRestore.get(), "旧核验线程绝不可在恢复完成后再写脏新库");
        }
    }

    @Test
    void preScreenScoringSkipsWritesWhileMaintenanceFrozenAndControllerHandlesCommittedIoError() {
        PlatformMonitorCoordinator coordinator = new PlatformMonitorCoordinator();
        assertTrue(coordinator.tryFreezeMaintenance());

        com.zeqi.application.service.BossService bossMock = mock(com.zeqi.application.service.BossService.class);
        com.zeqi.application.scoring.mapper.JobEvaluationMapper evalMapperMock =
                mock(com.zeqi.application.scoring.mapper.JobEvaluationMapper.class);
        com.zeqi.application.scoring.service.PreScreenScoringService scoringService =
                new com.zeqi.application.scoring.service.PreScreenScoringService(bossMock, evalMapperMock);
        scoringService.setMonitorCoordinatorForTesting(coordinator);

        ScoringModels.PreferenceProfileDto profile = ScoringModels.PreferenceProfileDto.builder()
                .id(1L)
                .scoringRevision(1L)
                .build();
        var summary = scoringService.rescoreBossJobsConsistent(profile);
        assertEquals(0, summary.syncedNow(), "维护冻结期 rescoreJobsConsistent 必须直接跳过");
        assertFalse(summary.asyncInProgress(), "维护冻结期不得调度后台重算任务");
        assertEquals(0, scoringService.markAiDeepReportsStaleForTrack(1L),
                "维护冻结期 runInWriteLockTransaction 必须直接跳过写库");
        org.mockito.Mockito.verifyNoInteractions(evalMapperMock);

        BackupMigrationController controller = new BackupMigrationController(mock(BackupMigrationService.class));
        jakarta.servlet.http.HttpServletResponse committedResp = mock(jakarta.servlet.http.HttpServletResponse.class);
        when(committedResp.isCommitted()).thenReturn(true);
        assertNull(controller.handleIoError(new IOException("broken pipe"), committedResp),
                "流式响应已提交时发生 IOException 必须静默返回 null 防二次报错");

        jakarta.servlet.http.HttpServletResponse uncommittedResp = mock(jakarta.servlet.http.HttpServletResponse.class);
        when(uncommittedResp.isCommitted()).thenReturn(false);
        var jsonErr = controller.handleIoError(new IOException("disk full"), uncommittedResp);
        assertNotNull(jsonErr);
        assertEquals(500, jsonErr.getStatusCode().value());
        assertEquals(org.springframework.http.MediaType.APPLICATION_JSON, jsonErr.getHeaders().getContentType());
        verify(uncommittedResp).resetBuffer();
    }

    @Test
    void exportToleratesPreExistingResumeDriftAndRestoresCleanlyUnderSpaceChinesePathWhileAbortingConcurrentChange(
            @TempDir Path tempDir
    ) throws Exception {
        Path sourceRoot = tempDir.resolve("Application Support").resolve("ZeQi 导出源目录");
        Path targetRoot = tempDir.resolve("Application Support").resolve("ZeQi 恢复目标目录");
        byte[] exportedZipBytes;

        try (HikariDataSource ds = createSeededWalDataSource(sourceRoot)) {
            seedSampleAssetsAndSensitiveFiles(sourceRoot);
            Path resumeFile = sourceRoot.resolve("resumes").resolve("master.pdf");
            String actualDiskSha = BackupZipSupport.sha256Hex(resumeFile);
            String staleSha = "a".repeat(64);
            try (Connection c = ds.getConnection(); Statement s = c.createStatement()) {
                s.execute("ALTER TABLE user_resume ADD COLUMN relative_path TEXT");
                s.execute("ALTER TABLE user_resume ADD COLUMN file_sha256 TEXT");
                // 历史/刚发生的静止漂移（无 2 分钟冷却锁死：即使文件时间戳就是当前时刻也应立即可导出）
                s.executeUpdate("UPDATE user_resume SET relative_path = 'master.pdf', file_sha256 = '" + staleSha + "'");
                // 历史缺件：库内仍登记但磁盘原件早已不存在
                s.executeUpdate("INSERT INTO user_resume (title, relative_path, file_sha256) VALUES ('已删原件', '42/source.md', '"
                        + "b".repeat(64) + "')");
            }

            BackupMigrationService service = new BackupMigrationService(
                    runtimeProps(sourceRoot, "server"), ds, "1.2.11", Clock.systemUTC(), () -> null);

            BackupMigrationService.ExportedZip exported = service.exportBackup(false);
            exportedZipBytes = Files.readAllBytes(exported.tempFile());
            assertTrue(exportedZipBytes.length > 0, "导出前已静止存在的漂移/缺件不得阻断导出");
            Files.deleteIfExists(exported.tempFile());

            // 导出窗口内并发替换原件——即使攻击者/工具故意把 mtime 伪造回 2 小时前，SHA-256 基线对比仍必须精准拦截
            service.afterDbSnapshotBeforePackHookForTest = () -> {
                try {
                    Files.writeString(resumeFile, "REPLACED_DURING_EXPORT_WITH_OLD_MTIME", StandardCharsets.UTF_8);
                    Files.setLastModifiedTime(resumeFile, java.nio.file.attribute.FileTime.fromMillis(
                            System.currentTimeMillis() - Duration.ofHours(2).toMillis()));
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            };
            assertThrows(BackupMigrationService.BusyTaskException.class, () -> service.exportBackup(false));

            // 导出窗口内并发删除拍快照前仍存在的原件同样必须中止
            Files.writeString(resumeFile, "PDF_MASTER_RESUME_BYTES", StandardCharsets.UTF_8);
            assertEquals(actualDiskSha, BackupZipSupport.sha256Hex(resumeFile));
            service.afterDbSnapshotBeforePackHookForTest = () -> {
                try {
                    Files.deleteIfExists(resumeFile);
                } catch (IOException e) {
                    throw new RuntimeException(e);
                }
            };
            assertThrows(BackupMigrationService.BusyTaskException.class, () -> service.exportBackup(false));
            service.afterDbSnapshotBeforePackHookForTest = null;
        }

        // 含空格与中文路径下的预检 + 恢复全链路校验
        try (HikariDataSource targetDs = createSeededWalDataSource(targetRoot)) {
            BackupMigrationService targetService = new BackupMigrationService(
                    runtimeProps(targetRoot, "server"), targetDs, "1.2.11", Clock.systemUTC(), () -> null);
            RestoreInspectDto inspected = targetService.inspectBackup(new ByteArrayInputStream(exportedZipBytes));
            assertTrue(inspected.isSuccess());
            assertEquals(2L, inspected.getTableRowSummary().getResumesCount());
            assertTrue(inspected.getWarnings().stream().anyMatch(w -> w.contains("1 份简历未附带本地原件文件")),
                    "恢复预检应仅提示真正缺件的 1 份简历，不误报原件仍在磁盘的摘要漂移: " + inspected.getWarnings());

            RestoreApplyDto applied = targetService.applyRestore(inspected.getInspectToken());
            assertTrue(applied.isSuccess());
            assertEquals("PDF_MASTER_RESUME_BYTES",
                    Files.readString(targetRoot.resolve("resumes").resolve("master.pdf"), StandardCharsets.UTF_8));
        }
    }

    @Test
    void ioErrorBeforeFirstStreamedByteOverwritesZipHeadersWithCleanJsonErrorInMockMvc(@TempDir Path tempDir) throws Exception {
        // 模拟 exportBackup 返回后、StreamingResponseBody 后台线程打开文件前临时 ZIP 已被外部清理
        Path vanishedZip = tempDir.resolve("vanished-before-stream.zip");
        long staleZipSize = 4096L;
        BackupManifest manifest = BackupManifest.builder()
                .schemaVersion(BackupModels.SUPPORTED_SCHEMA_VERSION)
                .appVersion("1.2.11")
                .files(List.of(ManifestFileEntry.builder().path(BackupModels.DB_ENTRY).size(1024L).sha256("0".repeat(64)).build()))
                .build();
        BackupMigrationService serviceMock = mock(BackupMigrationService.class);
        when(serviceMock.exportBackup(false)).thenReturn(
                new BackupMigrationService.ExportedZip(vanishedZip, "zeqi-backup-v1.2.11.zip", staleZipSize, manifest));

        BackupMigrationController controller = new BackupMigrationController(serviceMock);
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller)
                .addFilter((req, res, chain) -> {
                    ((jakarta.servlet.http.HttpServletResponse) res).setHeader("Access-Control-Allow-Origin", "http://127.0.0.1:3000");
                    chain.doFilter(req, res);
                })
                .build();

        MvcResult asyncStart = mockMvc.perform(post("/api/backup/export")
                        .header(AuthLockService.CSRF_HEADER_NAME, AuthLockService.CSRF_HEADER_VALUE)
                        .with(r -> {
                            r.setServerName("127.0.0.1");
                            r.setRemoteAddr("127.0.0.1");
                            return r;
                        }))
                .andExpect(request().asyncStarted())
                .andReturn();

        // 1. 验证真实 Servlet 容器（如 Tomcat AsyncContext.dispatch 复用同一未提交 Response 实例）下的残留 ZIP 头覆盖
        var initialContainerResp = asyncStart.getResponse();
        assertEquals("application/zip", initialContainerResp.getContentType());
        assertEquals(staleZipSize, initialContainerResp.getContentLengthLong());
        assertTrue(String.valueOf(initialContainerResp.getHeader(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION))
                .startsWith("attachment"));

        var directErr = controller.handleIoError(new IOException("temp zip vanished"), initialContainerResp);
        assertNotNull(directErr);
        assertEquals(500, directErr.getStatusCode().value());
        assertTrue(initialContainerResp.getContentType().startsWith("application/json"),
                "复用同一未提交 Response 时必须将 Content-Type 从 application/zip 覆盖为 application/json");
        assertEquals("inline", initialContainerResp.getHeader(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION),
                "复用同一未提交 Response 时必须将 attachment 下载头覆盖为 inline");
        assertEquals(directErr.getBody().length, initialContainerResp.getContentLengthLong(),
                "复用同一未提交 Response 时必须将旧 ZIP Content-Length 覆盖为精确 JSON 字节数");
        assertEquals("http://127.0.0.1:3000", initialContainerResp.getHeader("Access-Control-Allow-Origin"),
                "不得误清前置过滤器写入的 CORS 响应头");

        // 2. 验证完整 Spring MVC WebAsyncManager -> asyncDispatch -> @ExceptionHandler(IOException) 链路
        MvcResult finished = mockMvc.perform(asyncDispatch(asyncStart))
                .andExpect(status().isInternalServerError())
                .andReturn();

        var httpResp = finished.getResponse();
        byte[] errBytes = httpResp.getContentAsByteArray();
        assertTrue(httpResp.getContentType() != null && httpResp.getContentType().startsWith("application/json"),
                "异步分发错误响应必须为 application/json，实际: " + httpResp.getContentType());
        String finalDisp = httpResp.getHeader(org.springframework.http.HttpHeaders.CONTENT_DISPOSITION);
        assertTrue(finalDisp == null || !finalDisp.toLowerCase().contains("attachment"),
                "异步分发错误响应不得携带 attachment 下载头");
        assertEquals(errBytes.length, httpResp.getContentLengthLong(),
                "Content-Length 必须精确匹配 JSON 报错体字节数，不得残留 ZIP 大小或非法 -1");
        assertEquals("http://127.0.0.1:3000", httpResp.getHeader("Access-Control-Allow-Origin"),
                "不得误清前置过滤器写入的 CORS 响应头");
        Map<?, ?> parsed = new ObjectMapper().readValue(errBytes, Map.class);
        assertEquals(Boolean.FALSE, parsed.get("success"));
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
