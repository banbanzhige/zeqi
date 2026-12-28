package com.zeqi.application.backup;

import com.zeqi.application.backup.BackupModels.BackupManifest;
import com.zeqi.application.backup.BackupModels.BackupOverviewDto;
import com.zeqi.application.backup.BackupModels.RestoreApplyDto;
import com.zeqi.application.backup.BackupModels.RestoreInspectDto;
import com.zeqi.application.backup.BackupModels.RollbackBackupSummary;
import com.zeqi.application.backup.BackupModels.SanitizedSummary;
import com.zeqi.application.backup.BackupModels.TableRowSummary;
import com.zeqi.application.backup.BackupZipSupport.ExtractedBundle;
import com.zeqi.application.backup.BackupZipSupport.StagedSourceFile;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.notification.channel.NotificationChannelSender;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.soe.service.SoeMonitorScheduler;
import com.zeqi.application.update.UpdateModels;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.service.Job51JobService;
import com.zeqi.worker.service.LiepinJobService;
import com.zeqi.worker.service.ZhilianJobService;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;
import java.util.stream.Stream;

/**
 * 全局一键数据备份与跨端迁徙核心服务（Issue #26 / T-34）。
 * <p>
 * <ul>
 *     <li>导出：通过 SQLite 原生 {@code VACUUM INTO} 热备一致性快照，默认剥离所有 API Key、推送密钥、代理密码与 Cookie，
 *         并在副本库内执行 {@code VACUUM} 擦除空闲页残留后使用纯 JDK 21 {@code java.util.zip} 打包；</li>
 *     <li>预检：流式接收上传包，防 Zip Slip / 白名单外文件 / 解压炸弹，全量校验 SHA-256 与 SQLite {@code integrity_check}；</li>
 *     <li>恢复：冻结采集与 AI 队列写入互斥，自动生成本机完整回滚包，利用 SQLite 在线恢复 API（{@code restore from}）
 *         安全替换当前库并原子切换附件目录；任意步骤失败自动回滚不损原库。</li>
 * </ul>
 */
@Slf4j
@Service
public class BackupMigrationService {

    public static final String BACKUPS_DIR_NAME = "backups";
    public static final String STAGING_DIR_NAME = ".backup-staging";
    public static final String ROLLBACK_PREFIX = "pre-restore-";
    public static final long MAX_UPLOAD_ZIP_BYTES = 512L * 1024 * 1024;
    static final int MAX_ROLLBACK_BACKUPS = 5;
    static final Duration STAGED_INSPECTION_TTL = Duration.ofMinutes(15);

    private static final DateTimeFormatter TS_FMT = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final ZeQiRuntimeProperties runtimeProperties;
    private final DataSource dataSource;
    private final ObjectProvider<BuildProperties> buildPropertiesProvider;
    private final ObjectProvider<PlatformMonitorCoordinator> monitorCoordinatorProvider;
    private final ObjectProvider<JobAnalysisQueueService> aiQueueServiceProvider;
    private final ObjectProvider<SoeMonitorScheduler> soeMonitorSchedulerProvider;
    private final ObjectProvider<BossJobService> bossJobServiceProvider;
    private final ObjectProvider<LiepinJobService> liepinJobServiceProvider;
    private final ObjectProvider<ZhilianJobService> zhilianJobServiceProvider;
    private final ObjectProvider<Job51JobService> job51JobServiceProvider;
    private final ObjectProvider<List<NotificationChannelSender>> notificationSendersProvider;
    private final String fallbackVersion;
    private final Clock clock;
    private final Supplier<String> busyReasonOverride;
    private final Map<String, Set<String>> channelSecretFieldsOverride;

    private final ReentrantLock restoreLock = new ReentrantLock();
    /** 轻量单槽位预检暂存：每次新上传预检自动替换并清理上一份临时目录，避免堆积磁盘 */
    private final Object stagedSlotLock = new Object();
    private StagedInspection activeStagedInspection;

    /** 仅用于单测注入「库替换后、目录切换前失败」以验证自动回滚闭环 */
    volatile Runnable afterDbRestoreHookForTest;

    public record ExportedZip(Path tempFile, String fileName, long sizeBytes, BackupManifest manifest) {}

    private record StagedInspection(
            String token,
            Path stagingDir,
            ExtractedBundle bundle,
            TableRowSummary rowSummary,
            Instant createdAt,
            Instant expiresAt
    ) {}

    @Autowired
    public BackupMigrationService(
            ZeQiRuntimeProperties runtimeProperties,
            DataSource dataSource,
            ObjectProvider<BuildProperties> buildPropertiesProvider,
            ObjectProvider<PlatformMonitorCoordinator> monitorCoordinatorProvider,
            ObjectProvider<JobAnalysisQueueService> aiQueueServiceProvider,
            ObjectProvider<SoeMonitorScheduler> soeMonitorSchedulerProvider,
            ObjectProvider<BossJobService> bossJobServiceProvider,
            ObjectProvider<LiepinJobService> liepinJobServiceProvider,
            ObjectProvider<ZhilianJobService> zhilianJobServiceProvider,
            ObjectProvider<Job51JobService> job51JobServiceProvider,
            ObjectProvider<List<NotificationChannelSender>> notificationSendersProvider,
            @Value("${spring.info.app.version:1.2.9}") String fallbackVersion
    ) {
        this.runtimeProperties = runtimeProperties;
        this.dataSource = dataSource;
        this.buildPropertiesProvider = buildPropertiesProvider;
        this.monitorCoordinatorProvider = monitorCoordinatorProvider;
        this.aiQueueServiceProvider = aiQueueServiceProvider;
        this.soeMonitorSchedulerProvider = soeMonitorSchedulerProvider;
        this.bossJobServiceProvider = bossJobServiceProvider;
        this.liepinJobServiceProvider = liepinJobServiceProvider;
        this.zhilianJobServiceProvider = zhilianJobServiceProvider;
        this.job51JobServiceProvider = job51JobServiceProvider;
        this.notificationSendersProvider = notificationSendersProvider;
        this.fallbackVersion = fallbackVersion;
        this.clock = Clock.systemUTC();
        this.busyReasonOverride = null;
        this.channelSecretFieldsOverride = null;
    }

    /** 单元测试专用构造函数 */
    BackupMigrationService(
            ZeQiRuntimeProperties runtimeProperties,
            DataSource dataSource,
            String version,
            Clock clock,
            Supplier<String> busyReasonOverride
    ) {
        this(runtimeProperties, dataSource, version, clock, busyReasonOverride, null);
    }

    /** 单元测试专用构造函数（支持注入通道敏感字段清单） */
    BackupMigrationService(
            ZeQiRuntimeProperties runtimeProperties,
            DataSource dataSource,
            String version,
            Clock clock,
            Supplier<String> busyReasonOverride,
            Map<String, Set<String>> channelSecretFieldsOverride
    ) {
        this.runtimeProperties = runtimeProperties;
        this.dataSource = dataSource;
        this.buildPropertiesProvider = null;
        this.monitorCoordinatorProvider = null;
        this.aiQueueServiceProvider = null;
        this.soeMonitorSchedulerProvider = null;
        this.bossJobServiceProvider = null;
        this.liepinJobServiceProvider = null;
        this.zhilianJobServiceProvider = null;
        this.job51JobServiceProvider = null;
        this.notificationSendersProvider = null;
        this.fallbackVersion = version;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.busyReasonOverride = busyReasonOverride;
        this.channelSecretFieldsOverride = channelSecretFieldsOverride;
    }

    public BackupOverviewDto getOverview() throws IOException {
        Path dbFile = resolveActiveDatabasePath();
        long dbSize = Files.isRegularFile(dbFile) ? Files.size(dbFile) : 0L;
        List<StagedSourceFile> resumes = BackupZipSupport.collectDirectoryFiles(runtimeProperties.resolveResumeDir(), "resumes");
        List<StagedSourceFile> bossResumes = BackupZipSupport.collectDirectoryFiles(runtimeProperties.resolveBossResumeDir(), "boss/resume");
        List<StagedSourceFile> intelImages = BackupZipSupport.collectDirectoryFiles(runtimeProperties.resolveIntelImageDir(), "intel-images");

        long totalBytes = dbSize
                + sumSizes(resumes)
                + sumSizes(bossResumes)
                + sumSizes(intelImages);

        Path dataRoot = runtimeProperties.resolveDataRoot();
        Path backupDir = resolveBackupsDir();
        return BackupOverviewDto.builder()
                .success(true)
                .appVersion(resolveCurrentVersion())
                .runMode(runtimeProperties.getResolvedRunMode().name())
                .dataRootDisplay(formatDisplayPath(dataRoot))
                .backupDirDisplay(formatDisplayPath(backupDir))
                .dbSizeBytes(dbSize)
                .resumeFileCount(resumes.size())
                .bossResumeFileCount(bossResumes.size())
                .intelImageFileCount(intelImages.size())
                .totalEstimatedBytes(totalBytes)
                .busyReason(resolveBusyReason())
                .recentRollbackBackups(listRecentRollbackBackups(backupDir))
                .build();
    }

    /**
     * 导出完整迁徙包至临时 ZIP 文件（调用方流式输出后在 finally 中删除 {@link ExportedZip#tempFile()}）。
     */
    public ExportedZip exportBackup(boolean includeSecrets) throws IOException {
        Path stagingRoot = resolveStagingRoot();
        Files.createDirectories(stagingRoot);
        Path workDir = Files.createTempDirectory(stagingRoot, "export-");
        Path outZip = Files.createTempFile(stagingRoot, "zeqi-export-", ".zip");
        try {
            BackupManifest manifest = buildBackupBundleIntoZip(workDir, outZip, includeSecrets);
            String ver = resolveCurrentVersion().replaceAll("[^0-9A-Za-z._-]", "_");
            String ts = LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault()).format(TS_FMT);
            String suffix = includeSecrets ? "-with-secrets" : "";
            String fileName = "zeqi-backup-v" + ver + "-" + ts + suffix + ".zip";
            return new ExportedZip(outZip, fileName, Files.size(outZip), manifest);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(outZip);
            throw e;
        } finally {
            deleteDirectoryQuietly(workDir);
        }
    }

    /**
     * 第 1 步（只读预检）：接收上传的迁徙包 ZIP，完成防 Zip Slip 解压、SHA-256 全量校验与 SQLite 完整性校验。
     */
    public RestoreInspectDto inspectBackup(InputStream zipInputStream) throws IOException {
        evictExpiredInspections();
        Path stagingRoot = resolveStagingRoot();
        Files.createDirectories(stagingRoot);

        String token = UUID.randomUUID().toString().replace("-", "");
        Path inspectDir = stagingRoot.resolve("inspect-" + token);
        Files.createDirectories(inspectDir);
        Path uploadedZip = inspectDir.resolve("upload.zip");
        Path extractedDir = inspectDir.resolve("extracted");

        try {
            copyBounded(zipInputStream, uploadedZip, MAX_UPLOAD_ZIP_BYTES);
            ExtractedBundle bundle = BackupZipSupport.extractAndVerifyZip(uploadedZip, extractedDir);
            // 上传原包已完成校验与解压，删除原 ZIP 降低磁盘占用
            Files.deleteIfExists(uploadedZip);

            Path stagedDb = bundle.extractedFiles().get(BackupModels.DB_ENTRY);
            TableRowSummary rowSummary = BackupDatabaseSanitizer.verifyDatabaseSnapshot(stagedDb);

            BackupManifest manifest = bundle.manifest();
            String currentVer = resolveCurrentVersion();
            String sourceVer = manifest.getAppVersion() != null && !manifest.getAppVersion().isBlank()
                    ? UpdateModels.normalizeVersion(manifest.getAppVersion())
                    : "unknown";

            boolean compatible = true;
            String versionWarning = null;
            List<String> warnings = new ArrayList<>();
            if (UpdateModels.isValidVersion(sourceVer) && UpdateModels.isValidVersion(currentVer)) {
                int cmp = UpdateModels.compareVersions(sourceVer, currentVer);
                if (cmp > 0) {
                    compatible = false;
                    versionWarning = "该备份包来自更新版本（v" + sourceVer + "），高于当前版本（v" + currentVer
                            + "），强行恢复可能存在字段差异，建议先升级择栖后再恢复。";
                    warnings.add(versionWarning);
                }
            }
            if (!manifest.isIncludeSecrets()) {
                warnings.add("该备份包为安全脱敏包：不含平台登录 Cookie、AI API Key 与消息推送密钥，恢复后需按需重新扫码登录及填写密钥。");
            } else {
                warnings.add("该备份包包含导出的 AI 与推送配置密钥（不含浏览器登录态），恢复后请妥善保管并及时清理本地备份文件。");
            }

            int resumeCount = 0;
            int bossResumeCount = 0;
            int intelImageCount = 0;
            long dbSizeBytes = Files.size(stagedDb);
            for (String p : bundle.extractedFiles().keySet()) {
                if (p.startsWith("resumes/")) resumeCount++;
                else if (p.startsWith("boss/resume/")) bossResumeCount++;
                else if (p.startsWith("intel-images/")) intelImageCount++;
            }

            String busy = resolveBusyReason();
            if (busy != null) {
                warnings.add("当前检测到后台任务正在运行：" + busy);
            }

            Instant now = clock.instant();
            Instant expiresAt = now.plus(STAGED_INSPECTION_TTL);
            replaceStagedInspection(new StagedInspection(token, inspectDir, bundle, rowSummary, now, expiresAt));

            return RestoreInspectDto.builder()
                    .success(true)
                    .message("备份包完整性与数据库校验通过，请核对摘要后确认恢复。")
                    .inspectToken(token)
                    .expiresAt(expiresAt.toString())
                    .schemaVersion(manifest.getSchemaVersion())
                    .appVersion(sourceVer)
                    .currentAppVersion(currentVer)
                    .versionCompatible(compatible)
                    .versionWarning(versionWarning)
                    .exportedAt(manifest.getExportedAt())
                    .sourceOs(manifest.getSourceOs())
                    .sourceRunMode(manifest.getSourceRunMode())
                    .includeSecrets(manifest.isIncludeSecrets())
                    .fileCount(bundle.extractedFiles().size())
                    .dbSizeBytes(dbSizeBytes)
                    .resumeFileCount(resumeCount)
                    .bossResumeFileCount(bossResumeCount)
                    .intelImageFileCount(intelImageCount)
                    .totalSizeBytes(bundle.totalBytes())
                    .tableRowSummary(rowSummary)
                    .busyReason(busy)
                    .warnings(warnings)
                    .build();
        } catch (IOException | RuntimeException e) {
            deleteDirectoryQuietly(inspectDir);
            throw e;
        }
    }

    /**
     * 第 2 步（确认恢复）：校验预检令牌、冻结并发任务、自动留存本机完整回滚包、原子切换库与附件目录；
     * 任一步异常即自动回滚至恢复前状态，绝不损坏原库。
     */
    public RestoreApplyDto applyRestore(String inspectToken) throws IOException {
        if (inspectToken == null || inspectToken.isBlank()) {
            throw new IllegalArgumentException("缺少有效的预检令牌，请先上传并校验备份包");
        }
        evictExpiredInspections();
        if (!restoreLock.tryLock()) {
            throw new BusyTaskException("已有备份或恢复任务正在执行中，请稍候再试");
        }

        boolean frozen = false;
        boolean keepFrozenAfterSuccess = false;
        PlatformMonitorCoordinator coordinator = monitorCoordinatorProvider != null
                ? monitorCoordinatorProvider.getIfAvailable()
                : null;
        StagedInspection staged = null;
        Path rollbackTempDir = null;

        try {
            staged = getValidStagedInspection(inspectToken.trim());
            if (staged == null) {
                throw new IllegalArgumentException("预检结果已过期或不存在，请重新选择备份包进行校验");
            }

            if (coordinator != null) {
                if (!coordinator.tryFreezeMaintenance()) {
                    throw new BusyTaskException("当前有招聘平台采集、投递或 AI 分析任务正在执行，请等待完成后再恢复备份");
                }
                frozen = true;
            }
            String busy = resolveBusyReason();
            if (busy != null) {
                throw new BusyTaskException(busy);
            }

            // 1. 先完整热备当前本地数据作为可回滚副本（含全部原配置密钥与本机路径，防止恢复后反悔丢数据）
            Path backupsDir = resolveBackupsDir();
            Files.createDirectories(backupsDir);
            String ts = LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault()).format(TS_FMT);
            String rollbackFileName = ROLLBACK_PREFIX + ts + "-" + UUID.randomUUID().toString().substring(0, 8) + ".zip";
            Path rollbackZip = backupsDir.resolve(rollbackFileName);
            rollbackTempDir = Files.createTempDirectory(resolveStagingRoot(), "rollback-work-");

            Path rollbackLiveDbSnapshot = rollbackTempDir.resolve("live-pre-restore.db");
            snapshotLiveDatabase(rollbackLiveDbSnapshot);
            buildBackupBundleIntoZipWithSnapshot(rollbackLiveDbSnapshot, rollbackTempDir, rollbackZip, true, true);
            rotateRollbackBackups(backupsDir);
            log.info("恢复前已自动创建本机热备回滚包: {}", rollbackZip);

            // 2. 准备目录切换与数据库在线恢复（支持全链路自动回滚）
            Path stagedDb = staged.bundle().extractedFiles().get(BackupModels.DB_ENTRY);
            String opTag = UUID.randomUUID().toString().substring(0, 8);
            Map<Path, Path> swappedOldDirs = new LinkedHashMap<>();
            boolean dbRestored = false;

            try {
                restoreLiveDatabaseFromSnapshot(stagedDb);
                dbRestored = true;

                Runnable hook = this.afterDbRestoreHookForTest;
                if (hook != null) {
                    hook.run();
                }

                replaceManagedDirectory(
                        runtimeProperties.resolveResumeDir(),
                        staged.bundle().extractedFiles(),
                        "resumes/",
                        opTag,
                        swappedOldDirs
                );
                replaceManagedDirectory(
                        runtimeProperties.resolveBossResumeDir(),
                        staged.bundle().extractedFiles(),
                        "boss/resume/",
                        opTag,
                        swappedOldDirs
                );
                replaceManagedDirectory(
                        runtimeProperties.resolveIntelImageDir(),
                        staged.bundle().extractedFiles(),
                        "intel-images/",
                        opTag,
                        swappedOldDirs
                );

                // 全部成功：清理切换前旧目录备份（回滚 ZIP 永久保留在 backups/ 下）
                for (Path oldBackupDir : swappedOldDirs.values()) {
                    deleteDirectoryQuietly(oldBackupDir);
                }

                clearStagedInspectionIfMatches(staged.token());
                keepFrozenAfterSuccess = true;

                String restoredVer = staged.bundle().manifest().getAppVersion();
                boolean includeSecrets = staged.bundle().manifest().isIncludeSecrets();
                String rollbackRelPath = formatRelativeToDataRoot(rollbackZip);
                String msg = "数据恢复成功，已自动在 " + rollbackRelPath + " 留存恢复前的本机热备回滚副本，并已保持后台任务冻结以防内存旧配置写脏新库。"
                        + "请立即重启择栖应用（Docker 请执行 docker compose restart），确保所有内存配置与定时计划完整刷新生效"
                        + (includeSecrets ? "。" : "；由于该备份为安全脱敏包，重启后请按需重新扫码登录平台并填写 AI/推送密钥。");

                log.info("迁徙包恢复完成: version={}, files={}, rollback={}",
                        restoredVer, staged.bundle().extractedFiles().size(), rollbackRelPath);

                return RestoreApplyDto.builder()
                        .success(true)
                        .message(msg)
                        .rollbackBackupFileName(rollbackFileName)
                        .rollbackBackupPath(rollbackRelPath)
                        .restoredFilesCount(staged.bundle().extractedFiles().size())
                        .restoredVersion(restoredVer)
                        .includeSecrets(includeSecrets)
                        .restartRecommended(true)
                        .rolledBack(false)
                        .build();
            } catch (Exception restoreEx) {
                log.error("恢复迁徙包过程中发生异常，正在自动回滚原库与原数据目录: {}", restoreEx.getMessage(), restoreEx);
                rollbackDirectories(swappedOldDirs);
                if (dbRestored) {
                    try {
                        restoreLiveDatabaseFromSnapshot(rollbackLiveDbSnapshot);
                        log.info("已成功将活跃 SQLite 数据库自动回滚至恢复前快照");
                    } catch (Exception rbEx) {
                        log.error("自动回滚数据库快照失败（请使用 {} 手动恢复）: {}", rollbackZip, rbEx.getMessage(), rbEx);
                        restoreEx.addSuppressed(rbEx);
                    }
                }
                throw new RestoreFailedAndRolledBackException(
                        "恢复失败，已自动回滚保留原有数据（本机回滚副本：" + formatRelativeToDataRoot(rollbackZip)
                                + "）。失败原因：" + restoreEx.getMessage(),
                        restoreEx
                );
            }
        } finally {
            deleteDirectoryQuietly(rollbackTempDir);
            // 恢复成功后保持维护冻结态直到用户重启（防内存旧配置写脏新库）；仅在失败回滚或前置拒绝时解冻并恢复 AI 调度
            if (frozen && !keepFrozenAfterSuccess) {
                coordinator.unfreezeMaintenance();
                JobAnalysisQueueService queue = aiQueueServiceProvider != null
                        ? aiQueueServiceProvider.getIfAvailable()
                        : null;
                if (queue != null) {
                    try {
                        queue.resumeDispatchAfterMaintenance();
                    } catch (RuntimeException e) {
                        log.warn("恢复 AI 队列调度失败: {}", e.getMessage());
                    }
                }
            }
            restoreLock.unlock();
        }
    }

    @PreDestroy
    public void cleanupOnShutdown() {
        replaceStagedInspection(null);
        deleteDirectoryQuietly(resolveStagingRoot());
    }

    private BackupManifest buildBackupBundleIntoZip(Path workDir, Path outputZip, boolean includeSecrets) throws IOException {
        Path rawSnapshot = workDir.resolve("zeqi-snapshot.db");
        snapshotLiveDatabase(rawSnapshot);
        return buildBackupBundleIntoZipWithSnapshot(rawSnapshot, workDir, outputZip, includeSecrets, false);
    }

    private BackupManifest buildBackupBundleIntoZipWithSnapshot(
            Path rawSnapshot,
            Path workDir,
            Path outputZip,
            boolean includeSecrets,
            boolean preserveMachineLocalPaths
    ) throws IOException {
        Path dbCopyForPack = workDir.resolve("pack-zeqi.db");
        Files.copy(rawSnapshot, dbCopyForPack, StandardCopyOption.REPLACE_EXISTING);

        SanitizedSummary sanitized = BackupDatabaseSanitizer.sanitizeAndFinalizeSnapshot(
                dbCopyForPack,
                includeSecrets,
                preserveMachineLocalPaths,
                resolveChannelSecretFieldsByType()
        );

        List<StagedSourceFile> files = new ArrayList<>();
        files.add(new StagedSourceFile(BackupModels.DB_ENTRY, dbCopyForPack));
        files.addAll(BackupZipSupport.collectDirectoryFiles(runtimeProperties.resolveResumeDir(), "resumes"));
        files.addAll(BackupZipSupport.collectDirectoryFiles(runtimeProperties.resolveBossResumeDir(), "boss/resume"));
        files.addAll(BackupZipSupport.collectDirectoryFiles(runtimeProperties.resolveIntelImageDir(), "intel-images"));

        BackupManifest manifest = BackupManifest.builder()
                .schemaVersion(BackupModels.SUPPORTED_SCHEMA_VERSION)
                .appVersion(resolveCurrentVersion())
                .exportedAt(clock.instant().toString())
                .sourceOs(System.getProperty("os.name", "unknown"))
                .sourceRunMode(runtimeProperties.getResolvedRunMode().name())
                .includeSecrets(includeSecrets)
                .sanitizedSummary(sanitized)
                .build();

        return BackupZipSupport.writeBundleZip(outputZip, manifest, files);
    }

    /**
     * 使用 SQLite 原生 {@code VACUUM INTO} 热备当前运行中的数据库（严格支持 WAL 事务一致性，严禁直接 Files.copy）。
     */
    private void snapshotLiveDatabase(Path targetSnapshotFile) throws IOException {
        Files.createDirectories(targetSnapshotFile.getParent());
        Files.deleteIfExists(targetSnapshotFile);
        String targetPath = targetSnapshotFile.toAbsolutePath().normalize().toString().replace('\\', '/');
        try (Connection conn = dataSource.getConnection()) {
            // PRAGMA busy_timeout 返回单行结果集，必须先关闭该 Statement 再执行 VACUUM INTO，避免 SQLite 报错 SQL statements in progress
            try (Statement pragmaStmt = conn.createStatement()) {
                pragmaStmt.execute("PRAGMA busy_timeout = 5000");
            }
            try (PreparedStatement ps = conn.prepareStatement("VACUUM INTO ?")) {
                ps.setString(1, targetPath);
                ps.execute();
            }
        } catch (SQLException e) {
            throw new IOException("执行 SQLite VACUUM INTO 热备失败: " + e.getMessage(), e);
        }
        if (!Files.isRegularFile(targetSnapshotFile) || Files.size(targetSnapshotFile) == 0) {
            throw new IOException("SQLite 热备快照文件为空或未生成");
        }
    }

    /**
     * 使用 SQLite 在线备份 API（{@code restore from}）将校验通过的快照原子写回活跃数据库，
     * 兼容 Windows / macOS / Linux 下开启 HikariCP 与 WAL 模式的实时文件锁场景。
     */
    private void restoreLiveDatabaseFromSnapshot(Path snapshotDb) throws IOException {
        if (!Files.isRegularFile(snapshotDb)) {
            throw new IOException("待恢复数据库快照不存在");
        }
        evictIdlePoolConnections();
        String sourcePath = snapshotDb.toAbsolutePath().normalize().toString().replace('\\', '/');
        try (Connection conn = dataSource.getConnection()) {
            try (Statement pragmaStmt = conn.createStatement()) {
                pragmaStmt.execute("PRAGMA busy_timeout = 10000");
            }
            try (Statement stmt = conn.createStatement()) {
                stmt.executeUpdate("restore from " + sourcePath);
                try (ResultSet rs = stmt.executeQuery("PRAGMA integrity_check")) {
                    if (!rs.next() || !"ok".equalsIgnoreCase(rs.getString(1))) {
                        throw new IOException("恢复后数据库完整性校验失败");
                    }
                }
                try {
                    stmt.execute("PRAGMA journal_mode = WAL");
                    stmt.execute("PRAGMA wal_checkpoint(TRUNCATE)");
                } catch (SQLException ignored) {
                    // 某些只读/内存测试库可能忽略 WAL 设置
                }
            }
        } catch (SQLException e) {
            throw new IOException("写回恢复数据库失败: " + e.getMessage(), e);
        } finally {
            evictIdlePoolConnections();
        }
    }

    private void evictIdlePoolConnections() {
        if (dataSource instanceof HikariDataSource hk && hk.getHikariPoolMXBean() != null) {
            try {
                hk.getHikariPoolMXBean().softEvictConnections();
            } catch (Exception ignored) {
            }
        }
    }

    private void replaceManagedDirectory(
            Path targetDir,
            Map<String, Path> extractedFiles,
            String prefix,
            String opTag,
            Map<Path, Path> swappedOldDirs
    ) throws IOException {
        Path normalizedTarget = targetDir.toAbsolutePath().normalize();
        Path parent = normalizedTarget.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }

        // 先将目标目录内的待写入文件装配至同级临时目录，再原子切换，避免写一半失败破坏原目录
        Path incomingDir = (parent != null ? parent : normalizedTarget)
                .resolve("." + normalizedTarget.getFileName() + ".incoming-" + opTag);
        deleteDirectoryQuietly(incomingDir);
        Files.createDirectories(incomingDir);

        try {
            for (Map.Entry<String, Path> entry : extractedFiles.entrySet()) {
                String zipPath = entry.getKey();
                if (!zipPath.startsWith(prefix)) {
                    continue;
                }
                String rel = zipPath.substring(prefix.length());
                if (rel.isEmpty()) {
                    continue;
                }
                Path dest = BackupZipSupport.resolveInside(incomingDir, rel);
                Files.createDirectories(dest.getParent());
                Files.copy(entry.getValue(), dest, StandardCopyOption.REPLACE_EXISTING);
            }

            Path oldBackupDir = (parent != null ? parent : normalizedTarget)
                    .resolve("." + normalizedTarget.getFileName() + ".pre-restore-" + opTag);
            deleteDirectoryQuietly(oldBackupDir);
            if (Files.exists(normalizedTarget, LinkOption.NOFOLLOW_LINKS)) {
                Files.move(normalizedTarget, oldBackupDir, StandardCopyOption.REPLACE_EXISTING);
                swappedOldDirs.put(normalizedTarget, oldBackupDir);
            } else {
                swappedOldDirs.put(normalizedTarget, null);
            }
            Files.move(incomingDir, normalizedTarget, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            deleteDirectoryQuietly(incomingDir);
        }
    }

    private void rollbackDirectories(Map<Path, Path> swappedOldDirs) {
        for (Map.Entry<Path, Path> entry : swappedOldDirs.entrySet()) {
            Path targetDir = entry.getKey();
            Path oldBackupDir = entry.getValue();
            try {
                deleteDirectoryQuietly(targetDir);
                if (oldBackupDir != null && Files.exists(oldBackupDir, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(oldBackupDir, targetDir, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                log.error("回滚目录 {} 失败: {}", targetDir, e.getMessage());
            }
        }
    }

    public String resolveBusyReason() {
        if (busyReasonOverride != null) {
            return busyReasonOverride.get();
        }
        PlatformMonitorCoordinator coordinator = monitorCoordinatorProvider != null
                ? monitorCoordinatorProvider.getIfAvailable()
                : null;
        if (coordinator != null && coordinator.hasDeliveries()) {
            return "仍有投递在排队或核对结果，请等待收尾后再恢复备份";
        }
        if (coordinator != null && coordinator.hasActiveRuns()) {
            return "招聘平台任务正在运行或保存结果，请等待完成后再恢复备份";
        }
        SoeMonitorScheduler soe = soeMonitorSchedulerProvider != null ? soeMonitorSchedulerProvider.getIfAvailable() : null;
        if (soe != null && soe.isRunning()) return "央国企招聘巡检任务正在运行中，请先停止或等待完成后再恢复";
        BossJobService boss = bossJobServiceProvider != null ? bossJobServiceProvider.getIfAvailable() : null;
        if (boss != null && boss.isRunning()) return "Boss 直聘采集任务正在运行中，请先停止或等待完成后再恢复";
        LiepinJobService liepin = liepinJobServiceProvider != null ? liepinJobServiceProvider.getIfAvailable() : null;
        if (liepin != null && liepin.isRunning()) return "猎聘采集任务正在运行中，请先停止或等待完成后再恢复";
        ZhilianJobService zhilian = zhilianJobServiceProvider != null ? zhilianJobServiceProvider.getIfAvailable() : null;
        if (zhilian != null && zhilian.isRunning()) return "智联招聘采集任务正在运行中，请先停止或等待完成后再恢复";
        Job51JobService job51 = job51JobServiceProvider != null ? job51JobServiceProvider.getIfAvailable() : null;
        if (job51 != null && job51.isRunning()) return "51job 采集任务正在运行中，请先停止或等待完成后再恢复";

        JobAnalysisQueueService aiQueue = aiQueueServiceProvider != null ? aiQueueServiceProvider.getIfAvailable() : null;
        if (aiQueue != null) {
            var summary = aiQueue.getQueueSummary();
            if (summary != null && summary.getRunning() > 0) {
                return "当前有 " + summary.getRunning() + " 个 AI 深度研判任务正在分析中，请稍候完成后再恢复";
            }
        }
        return null;
    }

    public String resolveCurrentVersion() {
        BuildProperties bp = buildPropertiesProvider != null ? buildPropertiesProvider.getIfAvailable() : null;
        if (bp != null && bp.getVersion() != null && !bp.getVersion().isBlank()) {
            return UpdateModels.normalizeVersion(bp.getVersion());
        }
        return UpdateModels.normalizeVersion(fallbackVersion);
    }

    private Path resolveActiveDatabasePath() throws IOException {
        if (dataSource == null) {
            return runtimeProperties.resolveDbFile();
        }
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement();
             ResultSet rows = statement.executeQuery("PRAGMA database_list")) {
            while (rows.next()) {
                if ("main".equals(rows.getString("name"))) {
                    String name = rows.getString("file");
                    if (name != null && !name.isBlank()) {
                        return Path.of(name).toAbsolutePath().normalize();
                    }
                    break;
                }
            }
        } catch (SQLException e) {
            throw new IOException("无法确认当前 SQLite 数据库路径: " + e.getMessage(), e);
        }
        return runtimeProperties.resolveDbFile();
    }

    Path resolveBackupsDir() {
        if (runtimeProperties.hasExplicitDataDir()) {
            return runtimeProperties.resolveDataRoot().resolve(BACKUPS_DIR_NAME).toAbsolutePath().normalize();
        }
        return runtimeProperties.resolveWorkDir().resolve("data").resolve(BACKUPS_DIR_NAME).toAbsolutePath().normalize();
    }

    private Path resolveStagingRoot() {
        if (runtimeProperties.hasExplicitDataDir()) {
            return runtimeProperties.resolveDataRoot().resolve(STAGING_DIR_NAME).toAbsolutePath().normalize();
        }
        return runtimeProperties.resolveWorkDir().resolve("data").resolve(STAGING_DIR_NAME).toAbsolutePath().normalize();
    }

    private Map<String, Set<String>> resolveChannelSecretFieldsByType() {
        if (channelSecretFieldsOverride != null) {
            return channelSecretFieldsOverride;
        }
        List<NotificationChannelSender> senders = notificationSendersProvider != null
                ? notificationSendersProvider.getIfAvailable()
                : null;
        if (senders == null || senders.isEmpty()) {
            return Map.of();
        }
        Map<String, Set<String>> map = new LinkedHashMap<>();
        for (NotificationChannelSender sender : senders) {
            if (sender == null || sender.channelType() == null || sender.channelType().isBlank()) {
                continue;
            }
            Set<String> raw = sender.secretFieldNames();
            if (raw == null || raw.isEmpty()) {
                continue;
            }
            Set<String> normalized = new HashSet<>();
            for (String field : raw) {
                if (field != null && !field.isBlank()) {
                    normalized.add(field);
                    normalized.add(field.toLowerCase(Locale.ROOT));
                }
            }
            map.put(sender.channelType().trim().toUpperCase(Locale.ROOT), normalized);
        }
        return map;
    }

    private String formatRelativeToDataRoot(Path file) {
        Path root = runtimeProperties.resolveDataRoot();
        Path abs = file.toAbsolutePath().normalize();
        if (abs.startsWith(root)) {
            return root.relativize(abs).toString().replace('\\', '/');
        }
        return abs.getFileName().toString();
    }

    private String formatDisplayPath(Path path) {
        if (runtimeProperties.getResolvedRunMode() == ZeQiRuntimeProperties.RunMode.SERVER) {
            Path root = runtimeProperties.resolveDataRoot();
            if (path.equals(root)) {
                return "/data";
            }
            if (path.startsWith(root)) {
                return "/data/" + root.relativize(path).toString().replace('\\', '/');
            }
        }
        return path.toString();
    }

    private List<RollbackBackupSummary> listRecentRollbackBackups(Path backupDir) {
        List<RollbackBackupSummary> list = new ArrayList<>();
        if (!Files.isDirectory(backupDir)) {
            return list;
        }
        try (Stream<Path> s = Files.list(backupDir)) {
            List<Path> matched = s
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(ROLLBACK_PREFIX) && n.endsWith(".zip");
                    })
                    .sorted(Comparator.comparingLong(BackupMigrationService::safeLastModified).reversed())
                    .limit(MAX_ROLLBACK_BACKUPS)
                    .toList();
            for (Path p : matched) {
                list.add(RollbackBackupSummary.builder()
                        .fileName(p.getFileName().toString())
                        .sizeBytes(Files.size(p))
                        .createdAt(Instant.ofEpochMilli(safeLastModified(p)).toString())
                        .build());
            }
        } catch (IOException ignored) {
        }
        return list;
    }

    private void rotateRollbackBackups(Path backupDir) {
        try (Stream<Path> s = Files.list(backupDir)) {
            List<Path> old = s
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(ROLLBACK_PREFIX) && n.endsWith(".zip");
                    })
                    .sorted(Comparator.comparingLong(BackupMigrationService::safeLastModified).reversed())
                    .skip(MAX_ROLLBACK_BACKUPS)
                    .toList();
            for (Path p : old) {
                Files.deleteIfExists(p);
            }
        } catch (IOException ignored) {
        }
    }

    private void evictExpiredInspections() {
        StagedInspection expired = null;
        synchronized (stagedSlotLock) {
            if (activeStagedInspection != null && activeStagedInspection.expiresAt().isBefore(clock.instant())) {
                expired = activeStagedInspection;
                activeStagedInspection = null;
            }
        }
        if (expired != null) {
            deleteDirectoryQuietly(expired.stagingDir());
        }
    }

    private void replaceStagedInspection(StagedInspection next) {
        StagedInspection previous;
        synchronized (stagedSlotLock) {
            previous = activeStagedInspection;
            activeStagedInspection = next;
        }
        if (previous != null) {
            deleteDirectoryQuietly(previous.stagingDir());
        }
    }

    private StagedInspection getValidStagedInspection(String token) {
        StagedInspection expired = null;
        StagedInspection matched = null;
        synchronized (stagedSlotLock) {
            if (activeStagedInspection != null) {
                if (activeStagedInspection.expiresAt().isBefore(clock.instant())) {
                    expired = activeStagedInspection;
                    activeStagedInspection = null;
                } else if (activeStagedInspection.token().equals(token)) {
                    matched = activeStagedInspection;
                }
            }
        }
        if (expired != null) {
            deleteDirectoryQuietly(expired.stagingDir());
        }
        return matched;
    }

    private void clearStagedInspectionIfMatches(String token) {
        StagedInspection removed = null;
        synchronized (stagedSlotLock) {
            if (activeStagedInspection != null && activeStagedInspection.token().equals(token)) {
                removed = activeStagedInspection;
                activeStagedInspection = null;
            }
        }
        if (removed != null) {
            deleteDirectoryQuietly(removed.stagingDir());
        }
    }

    private static void copyBounded(InputStream in, Path target, long maxBytes) throws IOException {
        long written = 0L;
        byte[] buf = new byte[64 * 1024];
        try (OutputStream out = Files.newOutputStream(target)) {
            int n;
            while ((n = in.read(buf)) >= 0) {
                if (n > 0) {
                    written += n;
                    if (written > maxBytes) {
                        throw new IOException("上传备份包超过允许体积上限（最大 " + (maxBytes / (1024 * 1024)) + " MB）");
                    }
                    out.write(buf, 0, n);
                }
            }
        }
        if (written == 0L) {
            throw new IOException("上传的备份文件为空");
        }
    }

    private static long sumSizes(List<StagedSourceFile> files) throws IOException {
        long sum = 0L;
        for (StagedSourceFile f : files) {
            sum += Files.size(f.sourceFile());
        }
        return sum;
    }

    private static long safeLastModified(Path p) {
        try {
            return Files.getLastModifiedTime(p).toMillis();
        } catch (IOException e) {
            return 0L;
        }
    }

    static void deleteDirectoryQuietly(Path dir) {
        if (dir == null || !Files.exists(dir, LinkOption.NOFOLLOW_LINKS)) {
            return;
        }
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            try {
                Files.deleteIfExists(dir);
            } catch (IOException ignored) {
            }
            return;
        }
        try (Stream<Path> walk = Files.walk(dir)) {
            walk.sorted(Comparator.reverseOrder()).forEach(p -> {
                try {
                    Files.deleteIfExists(p);
                } catch (IOException ignored) {
                }
            });
        } catch (IOException ignored) {
        }
    }

    public static class BusyTaskException extends IllegalStateException {
        public BusyTaskException(String message) {
            super(message);
        }
    }

    public static class RestoreFailedAndRolledBackException extends IOException {
        public RestoreFailedAndRolledBackException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
