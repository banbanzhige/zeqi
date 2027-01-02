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
import com.zeqi.application.notification.service.NotificationRhythmService;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.JobAvailabilityVerifyService;
import com.zeqi.application.scoring.service.OnboardingTaskService;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.soe.service.SoeMonitorScheduler;
import com.zeqi.application.update.UpdateModels;
import com.zeqi.worker.gxrc.GxrcMonitorScheduler;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import com.zeqi.worker.service.BossJobService;
import com.zeqi.worker.service.Job51JobService;
import com.zeqi.worker.service.LiepinJobService;
import com.zeqi.worker.service.ZhilianJobService;
import com.zeqi.worker.wpin.WpinMonitorScheduler;
import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.sqlite.SQLiteConnection;
import org.sqlite.SQLiteErrorCode;

import javax.sql.DataSource;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.file.AtomicMoveNotSupportedException;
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
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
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
    private final ObjectProvider<WpinMonitorScheduler> wpinMonitorSchedulerProvider;
    private final ObjectProvider<GxrcMonitorScheduler> gxrcMonitorSchedulerProvider;
    private final ObjectProvider<PlatformCommSyncService> commSyncServiceProvider;
    private final ObjectProvider<JobAvailabilityVerifyService> availabilityVerifyServiceProvider;
    private final ObjectProvider<OnboardingTaskService> onboardingTaskServiceProvider;
    private final ObjectProvider<NotificationRhythmService> notificationRhythmServiceProvider;
    private final ObjectProvider<PreScreenScoringService> preScreenScoringServiceProvider;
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
    /** 恢复成功后保持冻结待重启标记，刷新页面后仍可通过 /overview 清晰提示用户重启 */
    private volatile boolean restoreCompletedPendingRestart = false;
    /** 自动回滚未能完整完成时保持维护冻结并记录首个完好回滚包路径，防止后台继续写脏同时允许用户直接重传回滚包自救 */
    private volatile String rollbackIncompleteBackupPath = null;
    /** 轻量单槽位预检暂存：每次新上传预检自动替换并清理上一份临时目录，避免堆积磁盘 */
    private final Object stagedSlotLock = new Object();
    private StagedInspection activeStagedInspection;

    /** 仅用于单测注入「SQLite restore() 已成功写回、后置 integrity_check 执行前」异常以验证精准回滚 */
    volatile Runnable afterRawDbRestoreBeforeCheckHookForTest;
    /** 仅用于单测注入「库替换后、目录切换前失败」以验证自动回滚闭环 */
    volatile Runnable afterDbRestoreHookForTest;
    /** 仅用于单测注入「回滚阶段也失败」以验证 rolledBack=false 准确上报与冻结保持 */
    volatile Runnable beforeRollbackDbHookForTest;
    /** 仅用于单测注入「导出拍完 DB 快照后、打包简历附件前」并发替换简历场景 */
    volatile Runnable afterDbSnapshotBeforePackHookForTest;
    /** 仅用于单测覆盖打包上限以验证超限拦截而无需写 256 MiB 物理文件 */
    volatile BackupZipSupport.ZipLimits zipLimitsOverrideForTest;
    /** 仅用于单测注入协调器以验证冻结保持行为 */
    volatile PlatformMonitorCoordinator coordinatorOverrideForTest;
    /** 仅用于单测注入 AI 队列、初筛重算与核验服务以验证真实判忙与自救逻辑 */
    volatile JobAnalysisQueueService aiQueueOverrideForTest;
    volatile PreScreenScoringService preScreenScoringOverrideForTest;
    volatile JobAvailabilityVerifyService availabilityVerifyOverrideForTest;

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
            ObjectProvider<WpinMonitorScheduler> wpinMonitorSchedulerProvider,
            ObjectProvider<GxrcMonitorScheduler> gxrcMonitorSchedulerProvider,
            ObjectProvider<PlatformCommSyncService> commSyncServiceProvider,
            ObjectProvider<JobAvailabilityVerifyService> availabilityVerifyServiceProvider,
            ObjectProvider<OnboardingTaskService> onboardingTaskServiceProvider,
            ObjectProvider<NotificationRhythmService> notificationRhythmServiceProvider,
            ObjectProvider<PreScreenScoringService> preScreenScoringServiceProvider,
            ObjectProvider<BossJobService> bossJobServiceProvider,
            ObjectProvider<LiepinJobService> liepinJobServiceProvider,
            ObjectProvider<ZhilianJobService> zhilianJobServiceProvider,
            ObjectProvider<Job51JobService> job51JobServiceProvider,
            ObjectProvider<List<NotificationChannelSender>> notificationSendersProvider,
            @Value("${spring.info.app.version:}") String fallbackVersion
    ) {
        this.runtimeProperties = runtimeProperties;
        this.dataSource = dataSource;
        this.buildPropertiesProvider = buildPropertiesProvider;
        this.monitorCoordinatorProvider = monitorCoordinatorProvider;
        this.aiQueueServiceProvider = aiQueueServiceProvider;
        this.soeMonitorSchedulerProvider = soeMonitorSchedulerProvider;
        this.wpinMonitorSchedulerProvider = wpinMonitorSchedulerProvider;
        this.gxrcMonitorSchedulerProvider = gxrcMonitorSchedulerProvider;
        this.commSyncServiceProvider = commSyncServiceProvider;
        this.availabilityVerifyServiceProvider = availabilityVerifyServiceProvider;
        this.onboardingTaskServiceProvider = onboardingTaskServiceProvider;
        this.notificationRhythmServiceProvider = notificationRhythmServiceProvider;
        this.preScreenScoringServiceProvider = preScreenScoringServiceProvider;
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
        this.wpinMonitorSchedulerProvider = null;
        this.gxrcMonitorSchedulerProvider = null;
        this.commSyncServiceProvider = null;
        this.availabilityVerifyServiceProvider = null;
        this.onboardingTaskServiceProvider = null;
        this.notificationRhythmServiceProvider = null;
        this.preScreenScoringServiceProvider = null;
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
                .restartRequiredPending(restoreCompletedPendingRestart)
                .rollbackIncompletePendingRecovery(rollbackIncompleteBackupPath != null)
                .rollbackIncompleteBackupPath(rollbackIncompleteBackupPath)
                .recentRollbackBackups(listRecentRollbackBackups(backupDir))
                .build();
    }

    /**
     * 导出完整迁徙包至临时 ZIP 文件（调用方流式输出后在 finally 中删除 {@link ExportedZip#tempFile()}）。
     * 与恢复互斥，防止恢复执行期间或恢复待重启/回滚异常窗口导出半态数据。
     */
    public ExportedZip exportBackup(boolean includeSecrets) throws IOException {
        if (restoreCompletedPendingRestart) {
            throw new BusyTaskException("数据已恢复完成，请先重启择栖应用刷新内存配置后再导出备份");
        }
        if (rollbackIncompleteBackupPath != null) {
            throw new BusyTaskException("上次恢复自动回滚未完整完成，当前已冻结保护数据；请先使用回滚副本（"
                    + rollbackIncompleteBackupPath + "）完成恢复后再导出");
        }
        if (!restoreLock.tryLock()) {
            throw new BusyTaskException("当前正在执行备份预检或数据恢复，请稍候再导出");
        }
        try {
            if (restoreCompletedPendingRestart) {
                throw new BusyTaskException("数据已恢复完成，请先重启择栖应用刷新内存配置后再导出备份");
            }
            if (rollbackIncompleteBackupPath != null) {
                throw new BusyTaskException("上次恢复自动回滚未完整完成，当前已冻结保护数据；请先使用回滚副本（"
                        + rollbackIncompleteBackupPath + "）完成恢复后再导出");
            }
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
        } finally {
            restoreLock.unlock();
        }
    }

    /**
     * 第 1 步（只读预检）：接收上传的迁徙包 ZIP，完成防 Zip Slip 解压、SHA-256 全量校验与 SQLite 完整性校验。
     * 与 {@link #applyRestore} 共享互斥锁，防止恢复执行中覆盖或删除正在使用的单槽位暂存目录。
     */
    public RestoreInspectDto inspectBackup(InputStream zipInputStream) throws IOException {
        if (restoreCompletedPendingRestart) {
            throw new BusyTaskException("数据已恢复完成，请先重启择栖应用后再进行新的校验或恢复");
        }
        if (!restoreLock.tryLock()) {
            throw new BusyTaskException("当前已有备份校验或数据恢复任务正在执行，请稍候再试");
        }
        try {
            if (restoreCompletedPendingRestart) {
                throw new BusyTaskException("数据已恢复完成，请先重启择栖应用后再进行新的校验或恢复");
            }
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
                    warnings.add("该备份包为安全脱敏包：不含平台登录 Cookie、AI API Key、自定义请求头与消息推送密钥，恢复后需按需重新扫码登录及填写密钥。");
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

                Map<String, String> expectedResumeFiles = BackupDatabaseSanitizer.readExpectedResumeFileHashes(stagedDb);
                int missingResumeFiles = 0;
                for (String expectedPath : expectedResumeFiles.keySet()) {
                    if (!bundle.extractedFiles().containsKey(expectedPath)) {
                        missingResumeFiles++;
                    }
                }
                if (missingResumeFiles > 0) {
                    warnings.add("该备份包有 " + missingResumeFiles + " 份简历未附带本地原件文件（简历正文与解析记录仍已保留），恢复后如需下载原件请按需重新上传。");
                }

                String busy = resolveBusyReason();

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
        } finally {
            restoreLock.unlock();
        }
    }

    /**
     * 取消并立即清理指定预检令牌对应的暂存解压目录（防止 NAS 长期留存可读简历与含密钥快照）。
     * 仅在导出/恢复正在占用锁时返回 {@code false}；获取锁后按令牌匹配清理（绝不误删其他会话的新令牌），
     * 若指定令牌已过期或已被回收则按幂等完成返回 {@code true}。
     */
    public boolean cancelStagedInspection(String inspectToken) {
        if (inspectToken == null || inspectToken.isBlank()) {
            return true;
        }
        if (!restoreLock.tryLock()) {
            return false;
        }
        try {
            clearStagedInspectionIfMatches(inspectToken.trim());
            return true;
        } finally {
            restoreLock.unlock();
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
        if (!restoreLock.tryLock()) {
            throw new BusyTaskException("已有备份或恢复任务正在执行中，请稍候再试");
        }

        boolean frozen = false;
        boolean recoveringFromIncompleteRollback = (rollbackIncompleteBackupPath != null);
        boolean keepFrozen = recoveringFromIncompleteRollback;
        PlatformMonitorCoordinator coordinator = resolveCoordinator();
        StagedInspection staged = null;
        Path rollbackTempDir = null;
        Path rollbackTempZip = null;

        try {
            evictExpiredInspections();
            if (restoreCompletedPendingRestart) {
                throw new BusyTaskException("数据已恢复完成，当前后台任务已冻结，请先重启择栖应用后再操作");
            }
            staged = getValidStagedInspection(inspectToken.trim());
            if (staged == null) {
                throw new IllegalArgumentException("预检结果已过期或不存在，请重新选择备份包进行校验");
            }

            if (coordinator != null) {
                if (recoveringFromIncompleteRollback && coordinator.isMaintenanceFrozen()) {
                    frozen = true;
                } else {
                    if (!coordinator.tryFreezeMaintenance()) {
                        throw new BusyTaskException("当前有招聘平台采集、投递或 AI 分析任务正在执行，请等待完成后再恢复备份");
                    }
                    frozen = true;
                }
            }
            String busy = resolveBusyReason();
            if (busy != null) {
                throw new BusyTaskException(busy);
            }

            // 1. 留存当前本地快照：普通恢复时创建正式热备回滚包并轮转；处于回滚失败自救阶段时当前库已不完整，仅留存临时快照用于本轮回退，严禁覆盖或淘汰最初完好的回滚包
            Path backupsDir = resolveBackupsDir();
            Files.createDirectories(backupsDir);
            rollbackTempDir = Files.createTempDirectory(resolveStagingRoot(), "rollback-work-");
            Path rollbackLiveDbSnapshot = rollbackTempDir.resolve("live-pre-restore.db");
            snapshotLiveDatabase(rollbackLiveDbSnapshot);

            String rollbackFileName = null;
            Path rollbackZip = null;
            String preservedIntactRollbackRelPath = rollbackIncompleteBackupPath;
            if (!recoveringFromIncompleteRollback) {
                String ts = LocalDateTime.ofInstant(clock.instant(), ZoneId.systemDefault()).format(TS_FMT);
                rollbackFileName = ROLLBACK_PREFIX + ts + "-" + UUID.randomUUID().toString().substring(0, 8) + ".zip";
                rollbackZip = backupsDir.resolve(rollbackFileName);
                rollbackTempZip = backupsDir.resolve("." + rollbackFileName + ".tmp");
                buildBackupBundleIntoZipWithSnapshot(rollbackLiveDbSnapshot, rollbackTempDir, rollbackTempZip, true, true, null);
                moveReplacingAtomically(rollbackTempZip, rollbackZip);
                rollbackTempZip = null;
                rotateRollbackBackups(backupsDir);
                log.info("恢复前已自动创建本机热备回滚包: {}", rollbackZip);
            } else {
                log.info("当前处于回滚失败自救模式，跳过正式回滚包写入以保护最初完好副本: {}", preservedIntactRollbackRelPath);
            }

            // 2. 准备目录切换与数据库在线恢复（支持全链路自动回滚）
            Path stagedDb = staged.bundle().extractedFiles().get(BackupModels.DB_ENTRY);
            String opTag = UUID.randomUUID().toString().substring(0, 8);
            Map<Path, Path> swappedOldDirs = new LinkedHashMap<>();
            AtomicBoolean dbRestored = new AtomicBoolean(false);

            try {
                restoreLiveDatabaseFromSnapshot(stagedDb, dbRestored);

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
                rollbackIncompleteBackupPath = null;
                keepFrozen = true;
                restoreCompletedPendingRestart = true;

                String restoredVer = staged.bundle().manifest().getAppVersion();
                boolean includeSecrets = staged.bundle().manifest().isIncludeSecrets();
                String rollbackRelPath = rollbackZip != null
                        ? formatRelativeToDataRoot(rollbackZip)
                        : preservedIntactRollbackRelPath;
                String effectiveRollbackFileName = rollbackFileName;
                if (effectiveRollbackFileName == null && preservedIntactRollbackRelPath != null) {
                    int slash = Math.max(preservedIntactRollbackRelPath.lastIndexOf('/'), preservedIntactRollbackRelPath.lastIndexOf('\\'));
                    effectiveRollbackFileName = slash >= 0
                            ? preservedIntactRollbackRelPath.substring(slash + 1)
                            : preservedIntactRollbackRelPath;
                }
                String restartGuide = runtimeProperties.getResolvedRunMode() == ZeQiRuntimeProperties.RunMode.SERVER
                        ? "请立即重启择栖服务（在 NAS / 容器管理面板点击重启，或执行 docker compose restart）"
                        : "请立即关闭并重新打开择栖桌面应用";
                String msg = (recoveringFromIncompleteRollback
                        ? "自救恢复成功，已用所选备份包完成替换，并已保持后台任务冻结以保护新数据。"
                        : "数据恢复成功，已自动留存恢复前的本机完整回滚副本，并已暂停后台任务防止旧内存配置写脏新库。")
                        + restartGuide + "，确保所有配置与定时计划完整刷新生效"
                        + (includeSecrets ? "。" : "；由于该备份为安全脱敏包，重启后请按需重新扫码登录平台并填写 AI/推送密钥。");

                log.info("迁徙包恢复完成: version={}, files={}, rollback={}",
                        restoredVer, staged.bundle().extractedFiles().size(), rollbackRelPath);

                return RestoreApplyDto.builder()
                        .success(true)
                        .message(msg)
                        .rollbackBackupFileName(effectiveRollbackFileName)
                        .rollbackBackupPath(rollbackRelPath)
                        .restoredFilesCount(staged.bundle().extractedFiles().size())
                        .restoredVersion(restoredVer)
                        .includeSecrets(includeSecrets)
                        .restartRecommended(true)
                        .rolledBack(false)
                        .build();
            } catch (Exception restoreEx) {
                log.error("恢复迁徙包过程中发生异常，正在自动回滚原库与原数据目录: {}", restoreEx.getMessage(), restoreEx);
                boolean dirsRolledBack = rollbackDirectories(swappedOldDirs);
                boolean dbMutated = dbRestored.get();
                boolean dbRolledBack = !dbMutated;
                if (dbMutated) {
                    try {
                        Runnable rbHook = this.beforeRollbackDbHookForTest;
                        if (rbHook != null) {
                            rbHook.run();
                        }
                        restoreLiveDatabaseFromSnapshot(rollbackLiveDbSnapshot, null);
                        dbRolledBack = true;
                        log.info("已成功将活跃 SQLite 数据库自动回滚至恢复前快照");
                    } catch (Exception rbEx) {
                        log.error("自动回滚数据库快照失败（请使用 {} 手动恢复）: {}",
                                rollbackZip != null ? rollbackZip : preservedIntactRollbackRelPath, rbEx.getMessage(), rbEx);
                        restoreEx.addSuppressed(rbEx);
                    }
                }
                boolean fullyRolledBack = dirsRolledBack && dbRolledBack;
                String rollbackRelPath = rollbackZip != null
                        ? formatRelativeToDataRoot(rollbackZip)
                        : preservedIntactRollbackRelPath;
                String recoveryGuidePath = rollbackIncompleteBackupPath != null ? rollbackIncompleteBackupPath : rollbackRelPath;
                boolean effectiveRolledBack = fullyRolledBack && !recoveringFromIncompleteRollback;
                if (!effectiveRolledBack) {
                    keepFrozen = true;
                    if (rollbackIncompleteBackupPath == null && rollbackRelPath != null) {
                        rollbackIncompleteBackupPath = rollbackRelPath;
                    }
                }
                String errorMsg;
                if (recoveringFromIncompleteRollback) {
                    errorMsg = "自救恢复未能完成，后台采集、投递与 AI 任务仍保持冻结以防写入脏数据。"
                            + "最初留存的完好回滚副本（" + recoveryGuidePath
                            + "）已受保护未被删除，请排查磁盘或权限问题后继续选择该回滚副本重试，或先停止应用后手动恢复。失败原因："
                            + restoreEx.getMessage();
                } else if (fullyRolledBack) {
                    errorMsg = "恢复失败，已自动回滚保留原有数据（本机回滚副本：" + rollbackRelPath + "）。失败原因：" + restoreEx.getMessage();
                } else {
                    errorMsg = "恢复失败且自动回滚未能完整完成，后台采集、投递与 AI 任务已保持冻结以防继续写入脏数据。"
                            + "请直接在本页重新选择恢复前自动留存的完整回滚副本（" + recoveryGuidePath
                            + "）校验并恢复，或先停止应用再按该回滚包手动恢复。失败原因：" + restoreEx.getMessage();
                }
                throw new RestoreFailedAndRolledBackException(errorMsg, restoreEx, effectiveRolledBack);
            }
        } finally {
            if (rollbackTempZip != null) {
                try {
                    Files.deleteIfExists(rollbackTempZip);
                } catch (IOException ignored) {
                }
            }
            deleteDirectoryQuietly(rollbackTempDir);
            // 仅在未开始替换或确认全部回滚成功（且原本不处于回滚异常冻结态）时解冻并恢复 AI 调度；回滚不完整或恢复成功待重启时必须保持维护冻结
            if (frozen && !keepFrozen && coordinator != null) {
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

    /** 启动时清理异常关机/崩溃可能遗留的暂存解压目录，防止 NAS/桌面长期保留可读快照。 */
    @PostConstruct
    public void cleanupOrphanedStagingOnStartup() {
        deleteDirectoryQuietly(resolveStagingRoot());
    }

    /** 复用 Spring 定时调度每 5 分钟非阻塞清理已过期的预检暂存目录（用户关闭网页未点取消时自动回收磁盘与敏感副本）。 */
    @Scheduled(fixedDelay = 300_000, initialDelay = 300_000)
    public void cleanupExpiredStagingPeriodically() {
        if (!restoreLock.tryLock()) {
            return;
        }
        try {
            evictExpiredInspections();
        } finally {
            restoreLock.unlock();
        }
    }

    @PreDestroy
    public void cleanupOnShutdown() {
        replaceStagedInspection(null);
        deleteDirectoryQuietly(resolveStagingRoot());
    }

    private PlatformMonitorCoordinator resolveCoordinator() {
        if (coordinatorOverrideForTest != null) {
            return coordinatorOverrideForTest;
        }
        return monitorCoordinatorProvider != null ? monitorCoordinatorProvider.getIfAvailable() : null;
    }

    /**
     * 导出拍快照前的简历目录 SHA-256 基线：用于精确区分「导出窗口内并发替换/新增/删除」（必须中止）与
     * 「导出前就已静止存在的历史漂移或缺件」（如复制简历时原件缺失回退写入的 source.md、用户曾手动删除的原件），
     * 既不在刚发生漂移后误拦导出，也不被保留旧文件修改时间的并发替换绕过。
     */
    private record ResumeConsistencyBaseline(Map<String, String> preSnapshotHashesByZipPath) {}

    private ResumeConsistencyBaseline captureResumeConsistencyBaseline() throws IOException {
        Map<String, String> hashes = new HashMap<>();
        for (StagedSourceFile f : BackupZipSupport.collectDirectoryFiles(runtimeProperties.resolveResumeDir(), "resumes")) {
            try {
                hashes.put(f.zipPath(), BackupZipSupport.sha256Hex(f.sourceFile()).toLowerCase(Locale.ROOT));
            } catch (java.nio.file.NoSuchFileException e) {
                throw new BusyTaskException("导出期间检测到简历原件发生变更（" + f.zipPath()
                        + " 在采集基线时被移除），已中止本次导出以确保一致性，请稍后重试");
            }
        }
        return new ResumeConsistencyBaseline(hashes);
    }

    private BackupManifest buildBackupBundleIntoZip(Path workDir, Path outputZip, boolean includeSecrets) throws IOException {
        ResumeConsistencyBaseline baseline = captureResumeConsistencyBaseline();
        // 排空采样前已落盘但尚未提交 SQLite 事务的简历写锁，确保其新摘要已进入快照库（锁内无 I/O，零长耗时阻塞）
        ScoringWriteLock.LOCK.lock();
        ScoringWriteLock.LOCK.unlock();
        Path rawSnapshot = workDir.resolve("zeqi-snapshot.db");
        snapshotLiveDatabase(rawSnapshot);
        Runnable hook = this.afterDbSnapshotBeforePackHookForTest;
        if (hook != null) {
            hook.run();
        }
        return buildBackupBundleIntoZipWithSnapshot(rawSnapshot, workDir, outputZip, includeSecrets, false, baseline);
    }

    private BackupManifest buildBackupBundleIntoZipWithSnapshot(
            Path rawSnapshot,
            Path workDir,
            Path outputZip,
            boolean includeSecrets,
            boolean preserveMachineLocalPaths,
            ResumeConsistencyBaseline resumeBaseline
    ) throws IOException {
        boolean verifyResumeConsistency = resumeBaseline != null;
        Path dbCopyForPack = workDir.resolve("pack-zeqi.db");
        Files.copy(rawSnapshot, dbCopyForPack, StandardCopyOption.REPLACE_EXISTING);

        SanitizedSummary sanitized = BackupDatabaseSanitizer.sanitizeAndFinalizeSnapshot(
                dbCopyForPack,
                includeSecrets,
                preserveMachineLocalPaths,
                resolveChannelSecretFieldsByType()
        );

        Map<String, String> expectedResumeHashes = verifyResumeConsistency
                ? BackupDatabaseSanitizer.readExpectedResumeFileHashes(dbCopyForPack)
                : Map.of();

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

        BackupManifest written = BackupZipSupport.writeBundleZip(outputZip, manifest, files, zipLimitsOverrideForTest);
        if (verifyResumeConsistency && !expectedResumeHashes.isEmpty()) {
            Map<String, String> packedHashes = new HashMap<>();
            if (written.getFiles() != null) {
                for (BackupModels.ManifestFileEntry entry : written.getFiles()) {
                    if (entry != null && entry.getPath() != null && entry.getSha256() != null) {
                        packedHashes.put(entry.getPath(), entry.getSha256().toLowerCase(Locale.ROOT));
                    }
                }
            }
            int preExistingDrift = 0;
            for (Map.Entry<String, String> expected : expectedResumeHashes.entrySet()) {
                String zipPath = expected.getKey();
                String actual = packedHashes.get(zipPath);
                if (actual == null || !expected.getValue().equals(actual)) {
                    String preSha = resumeBaseline.preSnapshotHashesByZipPath().get(zipPath);
                    if (java.util.Objects.equals(preSha, actual)) {
                        preExistingDrift++;
                        continue;
                    }
                    Files.deleteIfExists(outputZip);
                    throw new BusyTaskException("导出期间检测到简历原件发生变更（" + zipPath
                            + " 与数据库快照摘要不一致），已中止本次导出以确保一致性，请稍后重试");
                }
            }
            if (preExistingDrift > 0) {
                log.warn("导出备份时发现 {} 份简历原件在导出前就已缺失或与库内摘要不一致（非导出期间改动），已按磁盘现状打包", preExistingDrift);
            }
        }
        return written;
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
     * 通过 {@link SQLiteConnection#getDatabase()}{@code .restore(...)} 直接调用 SQLite 在线备份 API 将校验通过的快照原子写回活跃库：
     * <ul>
     *     <li>绕过 {@code ExtendedCommand$RestoreCommand} 按空白切分参数的正则限制，完美兼容 macOS {@code Application Support} 等含空格/中文路径；</li>
     *     <li>显式指定 {@code sleepTimeMillis=100, nTimeouts=50, pagesPerStep=100} 锁等待策略，并持有 {@link ScoringWriteLock#LOCK} 防止并发写库冲突；</li>
     *     <li>仅在 {@code restore(...)} 返回 {@code SQLITE_OK} 的瞬间立即置位 {@code dbMutated}，随后再执行 {@code PRAGMA integrity_check} 与 WAL 设置，
     *         确保后置校验失败时必定触发回滚，而 {@code restore()} 本身未成功时不触发多余回滚。</li>
     * </ul>
     */
    private void restoreLiveDatabaseFromSnapshot(Path snapshotDb, AtomicBoolean dbMutated) throws IOException {
        if (!Files.isRegularFile(snapshotDb)) {
            throw new IOException("待恢复数据库快照不存在");
        }
        ScoringWriteLock.LOCK.lock();
        try {
            evictIdlePoolConnections();
            String sourcePath = snapshotDb.toAbsolutePath().normalize().toString().replace('\\', '/');
            try (Connection conn = dataSource.getConnection()) {
                try (Statement pragmaStmt = conn.createStatement()) {
                    pragmaStmt.execute("PRAGMA busy_timeout = 10000");
                }
                SQLiteConnection sqliteConn = conn.unwrap(SQLiteConnection.class);
                int rc = sqliteConn.getDatabase().restore("main", sourcePath, null, 100, 50, 100);
                if (rc != SQLiteErrorCode.SQLITE_OK.code) {
                    throw new IOException("SQLite 在线恢复返回非成功状态码（code=" + rc + "）");
                }
                if (dbMutated != null) {
                    dbMutated.set(true);
                }
                ScoringWriteLock.markDataMutated();
                if (dbMutated != null) {
                    Runnable postRawHook = this.afterRawDbRestoreBeforeCheckHookForTest;
                    if (postRawHook != null) {
                        postRawHook.run();
                    }
                }
                try (Statement stmt = conn.createStatement()) {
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
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    private static void moveReplacingAtomically(Path source, Path target) throws IOException {
        try {
            Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
            Files.move(source, target, StandardCopyOption.REPLACE_EXISTING);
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
                Files.copy(entry.getValue(), dest);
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

    private boolean rollbackDirectories(Map<Path, Path> swappedOldDirs) {
        boolean allSucceeded = true;
        for (Map.Entry<Path, Path> entry : swappedOldDirs.entrySet()) {
            Path targetDir = entry.getKey();
            Path oldBackupDir = entry.getValue();
            try {
                deleteDirectoryQuietly(targetDir);
                if (Files.exists(targetDir, LinkOption.NOFOLLOW_LINKS)) {
                    log.error("回滚目录 {} 时未能清理残留目录", targetDir);
                    allSucceeded = false;
                    continue;
                }
                if (oldBackupDir != null && Files.exists(oldBackupDir, LinkOption.NOFOLLOW_LINKS)) {
                    Files.move(oldBackupDir, targetDir, StandardCopyOption.REPLACE_EXISTING);
                }
            } catch (Exception e) {
                log.error("回滚目录 {} 失败: {}", targetDir, e.getMessage());
                allSucceeded = false;
            }
        }
        return allSucceeded;
    }

    public String resolveBusyReason() {
        if (restoreCompletedPendingRestart) {
            return "数据已恢复完成，当前后台任务已冻结以保护新数据；请先重启择栖应用后再继续操作";
        }
        if (busyReasonOverride != null) {
            return busyReasonOverride.get();
        }
        PlatformMonitorCoordinator coordinator = resolveCoordinator();
        if (coordinator != null && coordinator.hasDeliveries()) {
            return "仍有投递在排队或核对结果，请等待收尾后再恢复备份";
        }
        if (coordinator != null && coordinator.hasActiveRuns()) {
            return "招聘平台任务正在运行或保存结果，请等待完成后再恢复备份";
        }
        SoeMonitorScheduler soe = soeMonitorSchedulerProvider != null ? soeMonitorSchedulerProvider.getIfAvailable() : null;
        if (soe != null && soe.isRunning()) return "央国企招聘巡检任务正在运行中，请先停止或等待完成后再恢复";
        WpinMonitorScheduler wpin = wpinMonitorSchedulerProvider != null ? wpinMonitorSchedulerProvider.getIfAvailable() : null;
        if (wpin != null && wpin.isRunning()) return "外聘网采集任务正在运行中，请先停止或等待完成后再恢复";
        GxrcMonitorScheduler gxrc = gxrcMonitorSchedulerProvider != null ? gxrcMonitorSchedulerProvider.getIfAvailable() : null;
        if (gxrc != null && gxrc.isRunning()) return "广西人才网采集任务正在运行中，请先停止或等待完成后再恢复";
        BossJobService boss = bossJobServiceProvider != null ? bossJobServiceProvider.getIfAvailable() : null;
        if (boss != null && boss.isRunning()) return "Boss 直聘采集任务正在运行中，请先停止或等待完成后再恢复";
        LiepinJobService liepin = liepinJobServiceProvider != null ? liepinJobServiceProvider.getIfAvailable() : null;
        if (liepin != null && liepin.isRunning()) return "猎聘采集任务正在运行中，请先停止或等待完成后再恢复";
        ZhilianJobService zhilian = zhilianJobServiceProvider != null ? zhilianJobServiceProvider.getIfAvailable() : null;
        if (zhilian != null && zhilian.isRunning()) return "智联招聘采集任务正在运行中，请先停止或等待完成后再恢复";
        Job51JobService job51 = job51JobServiceProvider != null ? job51JobServiceProvider.getIfAvailable() : null;
        if (job51 != null && job51.isRunning()) return "51job 采集任务正在运行中，请先停止或等待完成后再恢复";

        PlatformCommSyncService commSync = commSyncServiceProvider != null ? commSyncServiceProvider.getIfAvailable() : null;
        if (commSync != null && (commSync.isSyncRunning() || commSync.isDetailFetchRunning())) {
            return "跨平台沟通记录或岗位详情补拉任务正在运行中，请等待完成后再恢复";
        }
        JobAvailabilityVerifyService verifyService = availabilityVerifyOverrideForTest != null
                ? availabilityVerifyOverrideForTest
                : (availabilityVerifyServiceProvider != null ? availabilityVerifyServiceProvider.getIfAvailable() : null);
        if (verifyService != null && verifyService.hasRunningVerification()) {
            return "岗位在招状态核验任务正在运行中，请等待完成或先停止后再恢复";
        }
        PreScreenScoringService preScreen = preScreenScoringOverrideForTest != null
                ? preScreenScoringOverrideForTest
                : (preScreenScoringServiceProvider != null ? preScreenScoringServiceProvider.getIfAvailable() : null);
        if (preScreen != null && preScreen.isRescoringInProgress()) {
            return "后台正在按最新偏好批量重算岗位匹配分，请稍候完成后再恢复";
        }
        OnboardingTaskService onboarding = onboardingTaskServiceProvider != null
                ? onboardingTaskServiceProvider.getIfAvailable()
                : null;
        if (onboarding != null) {
            var snap = onboarding.getSnapshot();
            if (snap != null) {
                boolean resumeBusy = snap.resumeSyncs() != null
                        && snap.resumeSyncs().values().stream().anyMatch(t -> t != null && t.running());
                boolean smartFillBusy = snap.smartFill() != null && snap.smartFill().running();
                if (resumeBusy || smartFillBusy) {
                    return "简历同步或智能建轨分析任务正在运行中，请等待完成后再恢复";
                }
            }
        }
        NotificationRhythmService rhythm = notificationRhythmServiceProvider != null
                ? notificationRhythmServiceProvider.getIfAvailable()
                : null;
        if (rhythm != null && rhythm.isDeliveryInFlight()) {
            return "定时推送简报或平台告警正在发送汇总中，请稍候完成后再恢复";
        }

        JobAnalysisQueueService aiQueue = aiQueueOverrideForTest != null
                ? aiQueueOverrideForTest
                : (aiQueueServiceProvider != null ? aiQueueServiceProvider.getIfAvailable() : null);
        if (aiQueue != null) {
            if (rollbackIncompleteBackupPath != null) {
                int inFlight = aiQueue.getInFlightWorkerCount();
                if (inFlight > 0) {
                    return "当前有 " + inFlight + " 个 AI 深度研判任务正在分析中，请稍候完成后再恢复";
                }
            } else {
                var summary = aiQueue.getQueueSummary();
                if (summary != null && summary.getRunning() > 0) {
                    return "当前有 " + summary.getRunning() + " 个 AI 深度研判任务正在分析中，请稍候完成后再恢复";
                }
            }
        }
        return null;
    }

    public String resolveCurrentVersion() {
        BuildProperties bp = buildPropertiesProvider != null ? buildPropertiesProvider.getIfAvailable() : null;
        if (bp != null && bp.getVersion() != null && !bp.getVersion().isBlank()) {
            return UpdateModels.normalizeVersion(bp.getVersion());
        }
        if (fallbackVersion != null && !fallbackVersion.isBlank()) {
            return UpdateModels.normalizeVersion(fallbackVersion);
        }
        String implVersion = BackupMigrationService.class.getPackage() != null
                ? BackupMigrationService.class.getPackage().getImplementationVersion()
                : null;
        if (implVersion != null && !implVersion.isBlank()) {
            return UpdateModels.normalizeVersion(implVersion);
        }
        return "unknown";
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
        String protectedPath = rollbackIncompleteBackupPath;
        String protectedFileName = null;
        if (protectedPath != null && !protectedPath.isBlank()) {
            int slash = Math.max(protectedPath.lastIndexOf('/'), protectedPath.lastIndexOf('\\'));
            protectedFileName = slash >= 0 ? protectedPath.substring(slash + 1) : protectedPath;
        }
        final String pinnedName = protectedFileName;
        try (Stream<Path> s = Files.list(backupDir)) {
            List<Path> old = s
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.startsWith(ROLLBACK_PREFIX) && n.endsWith(".zip");
                    })
                    .filter(p -> pinnedName == null || !pinnedName.equals(p.getFileName().toString()))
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

    private boolean clearStagedInspectionIfMatches(String token) {
        StagedInspection removed = null;
        synchronized (stagedSlotLock) {
            if (activeStagedInspection != null && activeStagedInspection.token().equals(token)) {
                removed = activeStagedInspection;
                activeStagedInspection = null;
            }
        }
        if (removed != null) {
            deleteDirectoryQuietly(removed.stagingDir());
            return true;
        }
        return false;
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
        private final boolean rolledBack;

        public RestoreFailedAndRolledBackException(String message, Throwable cause, boolean rolledBack) {
            super(message, cause);
            this.rolledBack = rolledBack;
        }

        public boolean isRolledBack() {
            return rolledBack;
        }
    }
}
