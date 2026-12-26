package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.Job51ConfigEntity;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.entity.LiepinConfigEntity;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import static com.zeqi.application.scoring.dto.PlatformExpectationModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationSyncStateEntity;
import com.zeqi.application.scoring.mapper.PlatformExpectationBindingMapper;
import com.zeqi.application.scoring.mapper.PlatformExpectationSyncStateMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.LiepinJobKey;
import com.zeqi.application.scoring.platform.ZhilianJobKey;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.gxrc.GxrcJobKey;
import com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto;
import com.zeqi.application.gxrc.entity.GxrcJobEntity;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.wpin.dto.WpinModels.WpinConfigDto;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import com.zeqi.worker.comm.PlaywrightPlatformCommFetcher;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;

import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * T-18（P2）：跨平台自选求职期望管理与收藏同步核心服务。
 * <p>
 * 已拍板工程与体验原则（方案 A）：
 * 1. 登录后首次同步或距上次同步超过 6 小时自动静默刷新平台自选期望，不抢占运行中的采集任务；
 * 2. 首次探测到 ≥1 条平台期望时自动开启该平台 enable_expect_feed=1（后续若用户手动关闭，绝不再擅自打开）；
 * 3. 智能匹配已有轨道但不擅自新建一堆轨道：仅有单个默认主岗时自动预绑主岗，已有多轨道时仅在唯一高置信命中时自动预绑，
 *    其余新期望保留待归属并提供「一键建轨 / 下拉选轨」；
 * 4. 平台侧修改期望仅刷新本表元数据，绝不覆盖用户本地精调的 10 维权重或简历绑定；
 *    平台侧删除期望仅标 removed_on_platform=1 并停用采集，绝不删本地轨道或历史岗位/评分/笔记；
 * 5. 收藏同步采用两阶段：列表层全量 0 点击标 is_platform_favorite=1（绝不改 updated_at），
 *    单次最多补抓 15 条缺 JD 收藏岗且严格受当日共享详情总桶约束。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class PlatformExpectationService {

    public static final long AUTO_SYNC_COOLDOWN_HOURS = 6L;
    /** 上次探测返回 EMPTY（0 条期望）时使用较短冷却，避免新配期望或修复升级后被锁死 6 小时 */
    public static final long AUTO_SYNC_EMPTY_COOLDOWN_MINUTES = 15L;
    public static final long AUTO_SYNC_FAILURE_COOLDOWN_MINUTES = 4L;
    public static final int FAVORITE_MAX_DETAIL_BACKFILL_PER_SYNC = 30;
    /** 收藏岗位对用户价值高，独立预留每日保底详情补抓额度（常规每日桶耗尽时仍可按风控节奏继续补齐收藏 JD） */
    public static final int FAVORITE_DAILY_RESERVED_DETAIL_QUOTA = 60;
    private static final DateTimeFormatter DT_FMT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private final ConcurrentHashMap<String, AtomicInteger> favoriteReservedBudgetByDay = new ConcurrentHashMap<>();

    private final PlatformExpectationBindingMapper bindingMapper;
    private final PlatformExpectationSyncStateMapper syncStateMapper;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private BossService bossService;

    @Autowired(required = false)
    private Job51Service job51Service;

    @Autowired(required = false)
    private LiepinService liepinService;

    @Autowired(required = false)
    private ZhilianService zhilianService;

    @Autowired(required = false)
    private WpinService wpinService;

    @Autowired(required = false)
    private GxrcService gxrcService;

    @Autowired(required = false)
    private List<PlatformExpectationProvider> expectationProviders = List.of();

    @Autowired(required = false)
    private List<PlatformFavoriteSyncer> favoriteSyncers = List.of();

    @Autowired(required = false)
    private PlatformCommFetcher commFetcher;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private com.zeqi.worker.scheduler.PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private DataSource dataSource;

    @Autowired(required = false)
    private com.zeqi.application.diagnostics.BrowserDiagnosticsService diagnosticsService;

    @Autowired(required = false)
    private com.zeqi.application.service.PlatformRiskCooldown platformRiskCooldown;

    @Autowired
    private ApplicationEventPublisher eventPublisher;

    private final ConcurrentHashMap<String, AtomicBoolean> detectingByPlatform = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Long> pendingAutoSyncTokenByPlatform = new ConcurrentHashMap<>();
    private final java.util.concurrent.atomic.AtomicLong autoSyncTokenSeq = new java.util.concurrent.atomic.AtomicLong(0L);
    private final ConcurrentHashMap<String, AtomicBoolean> favSyncingByPlatform = new ConcurrentHashMap<>();

    // ==================== 单元测试注入钩子 ====================

    public void setJobTrackServiceForTesting(JobTrackService jobTrackService) {
        this.jobTrackService = jobTrackService;
    }

    public void setPreferenceProfileServiceForTesting(PreferenceProfileService preferenceProfileService) {
        this.preferenceProfileService = preferenceProfileService;
    }

    public void setPreScreenScoringServiceForTesting(PreScreenScoringService preScreenScoringService) {
        this.preScreenScoringService = preScreenScoringService;
    }

    public void setBossServiceForTesting(BossService bossService) {
        this.bossService = bossService;
    }

    public void setDiagnosticsServiceForTesting(com.zeqi.application.diagnostics.BrowserDiagnosticsService diagnosticsService) {
        this.diagnosticsService = diagnosticsService;
    }

    public void setPlatformRiskCooldownForTesting(com.zeqi.application.service.PlatformRiskCooldown platformRiskCooldown) {
        this.platformRiskCooldown = platformRiskCooldown;
    }

    public void setZhilianServiceForTesting(ZhilianService zhilianService) {
        this.zhilianService = zhilianService;
    }

    public void setLiepinServiceForTesting(LiepinService liepinService) {
        this.liepinService = liepinService;
    }

    public void setJob51ServiceForTesting(Job51Service job51Service) {
        this.job51Service = job51Service;
    }

    public void setGxrcServiceForTesting(GxrcService gxrcService) {
        this.gxrcService = gxrcService;
    }

    public void setDataSourceForTesting(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    public void setExpectationProvidersForTesting(List<PlatformExpectationProvider> providers) {
        this.expectationProviders = providers != null ? providers : List.of();
    }

    public void setFavoriteSyncersForTesting(List<PlatformFavoriteSyncer> syncers) {
        this.favoriteSyncers = syncers != null ? syncers : List.of();
    }

    public void setCommFetcherForTesting(PlatformCommFetcher commFetcher) {
        this.commFetcher = commFetcher;
    }

    // ==================== 查询与登录节流判断 ====================

    public boolean supportsExpectationDetection(String rawPlatform) {
        return findExpectationProvider(ScoringModels.normalizePlatform(rawPlatform)) != null;
    }

    public boolean supportsFavoriteSync(String rawPlatform) {
        return findFavoriteSyncer(ScoringModels.normalizePlatform(rawPlatform)) != null;
    }

    /**
     * 判断该平台在登录态就绪时是否需要静默自动同步自选期望：
     * - 风控或异常等同步失败后冷却 4 分钟，未登录导致的失败在重新登录后可立即重试；
     * - 上次探测为空（STATUS_EMPTY，0 条期望）时冷却 15 分钟，避免新添期望或重启后被 6 小时冷却锁死；
     * - 从未成功同步过，或距离上次成功同步已超过 6 小时，允许自动同步。
     */
    public boolean shouldAutoSyncOnLogin(String rawPlatform) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (!supportsExpectationDetection(platform)) {
            return false;
        }
        // [PIT-12] 平台处于风控/账户受限冷却期内时，严禁登录后自动开只读页拉取自选期望，避免反复刺激受限账号（2026-12-26 真机实证）
        if (platformRiskCooldown != null && platformRiskCooldown.isActive(platform, java.time.Instant.now())) {
            return false;
        }
        PlatformExpectationSyncStateEntity state = syncStateMapper.selectById(platform);
        if (state == null) {
            return true;
        }
        LocalDateTime now = LocalDateTime.now();
        String lastStatus = state.getLastStatus();
        boolean lastFailed = lastStatus != null && !lastStatus.isBlank()
                && !STATUS_SUCCESS.equals(lastStatus) && !STATUS_EMPTY.equals(lastStatus)
                && !STATUS_NOT_LOGGED_IN.equals(lastStatus);
        if (lastFailed && state.getUpdatedAt() != null) {
            long failedElapsedSec = Math.max(0L, Duration.between(state.getUpdatedAt(), now).getSeconds());
            if (failedElapsedSec < AUTO_SYNC_FAILURE_COOLDOWN_MINUTES * 60L) {
                return false;
            }
        }
        if (state.getLastSyncedAt() == null) {
            return true;
        }
        if (STATUS_EMPTY.equals(lastStatus)) {
            long emptyElapsedMinutes = Math.max(0L, Duration.between(state.getLastSyncedAt(), now).toMinutes());
            return emptyElapsedMinutes >= AUTO_SYNC_EMPTY_COOLDOWN_MINUTES;
        }
        long elapsedHours = Duration.between(state.getLastSyncedAt(), now).toHours();
        return elapsedHours >= AUTO_SYNC_COOLDOWN_HOURS;
    }

    public boolean isPlatformSyncing(String rawPlatform) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        AtomicBoolean active = detectingByPlatform.get(platform);
        return (active != null && active.get()) || pendingAutoSyncTokenByPlatform.containsKey(platform);
    }

    public List<String> getSyncingPlatforms() {
        List<String> result = new ArrayList<>();
        for (String platform : ScoringModels.ALL_PLATFORMS) {
            if (isPlatformSyncing(platform)) {
                result.add(platform);
            }
        }
        return result;
    }

    /** 标记某平台已进入登录后自动同步排队窗口，向前端推送过渡加载态并返回本次排程令牌。 */
    public long markAutoSyncPending(String rawPlatform) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        long token = autoSyncTokenSeq.incrementAndGet();
        pendingAutoSyncTokenByPlatform.put(platform, token);
        publishSyncState(platform, true);
        return token;
    }

    /** 清理指定令牌对应的自动同步排队标记；若该平台未在执行实际同步，则通知前端结束加载态。 */
    public void clearAutoSyncPending(String rawPlatform, long token) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        boolean removed = pendingAutoSyncTokenByPlatform.remove(platform, token);
        if (removed && !isPlatformSyncing(platform)) {
            publishSyncState(platform, false);
        }
    }

    private void publishSyncState(String platform, boolean syncing) {
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new ExpectationSyncStateChanged(platform, syncing));
        }
    }

    public ExpectationOverviewResponse getOverview(String rawPlatform) {
        return buildOverview(ScoringModels.normalizePlatform(rawPlatform), false, null);
    }

    /**
     * 查询某平台下当前启用且未在平台移除的期望（按轨道过滤，供 Boss/多平台采集器消费）。
     */
    public List<PlatformExpectationBindingEntity> listActiveBindingsForExecution(String rawPlatform, Long trackId) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        QueryWrapper<PlatformExpectationBindingEntity> qw = new QueryWrapper<PlatformExpectationBindingEntity>()
                .eq("platform", platform)
                .eq("enabled", 1)
                .eq("removed_on_platform", 0)
                .orderByAsc("id");
        if (trackId != null) {
            qw.eq("track_id", trackId);
        }
        List<PlatformExpectationBindingEntity> rows = bindingMapper.selectList(qw);
        return rows != null ? rows : List.of();
    }

    // ==================== 探测与对账 ====================

    public ExpectationOverviewResponse detectAndSync(String rawPlatform, boolean autoTriggered) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        PlatformExpectationProvider provider = findExpectationProvider(platform);
        if (provider == null) {
            return buildOverview(platform, false, "该平台暂未接入自选期望自动探测");
        }
        if (autoTriggered && platformRiskCooldown != null && platformRiskCooldown.isActive(platform, java.time.Instant.now())) {
            String reason = platformRiskCooldown.getActiveState(platform, java.time.Instant.now())
                    .map(com.zeqi.application.service.PlatformRiskCooldown.CooldownState::pauseReason)
                    .filter(s -> s != null && !s.isBlank())
                    .orElse("该平台当前处于风控冷却期内，已暂停自动同步自选求职期望");
            return buildOverview(platform, false, reason);
        }
        if (autoTriggered && !shouldAutoSyncOnLogin(platform)) {
            return buildOverview(platform, false, "6 小时内已同步过平台自选期望，沿用本地缓存");
        }
        if (monitorCoordinator != null && (monitorCoordinator.isBrowserInUse() || monitorCoordinator.isAccountBusy(platform))) {
            return buildOverview(platform, false, "当前正在执行采集任务，请待本轮扫描结束或先停止任务后再同步平台期望", true);
        }
        AtomicBoolean guard = detectingByPlatform.computeIfAbsent(platform, k -> new AtomicBoolean(false));
        if (!guard.compareAndSet(false, true)) {
            return buildOverview(platform, false, "正在同步该平台自选求职期望，请稍候", true);
        }
        pendingAutoSyncTokenByPlatform.remove(platform);
        publishSyncState(platform, true);
        ExpectationOverviewResponse overview;
        String syncStatus = STATUS_ERROR;
        int detectedCount = 0;
        boolean autoEnabledNow = false;
        var session = PlatformSyncSession.capture(platform);
        try {
            ExpectationDetectionResult detected = provider.detectExpectations(platform);
            if (detected == null) {
                detected = ExpectationDetectionResult.ofError(platform, STATUS_ERROR, "未能读取到平台自选求职期望");
            }
            ReconcileOutcome outcome = reconcileDetectedExpectations(platform, detected, session);
            autoEnabledNow = outcome.autoEnabledNow();
            overview = buildOverview(platform, autoEnabledNow, outcome.message());
            ExpectationSyncStateDto state = overview.syncState();
            if (state != null && state.lastStatus() != null) {
                syncStatus = state.lastStatus();
            }
            detectedCount = outcome.detectedCount();
        } catch (Exception e) {
            log.warn("探测平台 {} 自选求职期望异常: {}", platform, e.getMessage());
            recordSyncFailure(session, platform, STATUS_ERROR, "同步失败：" + (e.getMessage() != null ? e.getMessage() : "网络或页面异常"));
            overview = buildOverview(platform, false, "同步平台自选期望失败，请确认登录状态后重试");
        } finally {
            guard.set(false);
        }
        if (eventPublisher != null) {
            eventPublisher.publishEvent(new ExpectationSyncCompleted(platform, syncStatus, detectedCount, autoEnabledNow));
        }
        return overview;
    }

    public record ReconcileOutcome(boolean autoEnabledNow, int detectedCount, String message) {}

    /**
     * 核心对账逻辑（纯数据库操作，可独立单测）。
     * <p>
     * 方向中心化升级规则：
     * 1. 用户在招聘平台上提前选好的求职期望，默认自动导入为择栖可见可选的「求职方向（JobTrack）」；
     * 2. 跨平台同名方向自动归并至同一轨道并补充挂载当前平台，绝不重复建多份；
     * 3. 保留用户既有自定义方向（如 ai）不覆盖；若用户手动删除/关闭某导入方向（dismissed=1），下次同步绝不强行重建；
     * 4. 平台侧删除期望仅标 removed_on_platform=1 并停采，绝不删除本地方向与历史岗位。
     */
    public ReconcileOutcome reconcileDetectedExpectations(String rawPlatform, ExpectationDetectionResult result) {
        return reconcileDetectedExpectations(rawPlatform, result, PlatformSyncSession.capture(rawPlatform));
    }

    private ReconcileOutcome reconcileDetectedExpectations(String rawPlatform, ExpectationDetectionResult result, PlatformSyncSession session) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (result == null) {
            return new ReconcileOutcome(false, 0, "未返回探测结果");
        }
        String status = result.status() != null ? result.status() : STATUS_ERROR;
        if (!STATUS_SUCCESS.equals(status) && !STATUS_EMPTY.equals(status)) {
            recordSyncFailure(session, platform, status, result.message());
            return new ReconcileOutcome(false, 0, result.message());
        }

        List<DetectedExpectation> detected = dedupeDetected(result.expectations());
        boolean authoritative = result.authoritativeComplete() && result.expectations() != null
                && detected.size() == result.expectations().size();
        if (result.expectations() == null || detected.isEmpty() != STATUS_EMPTY.equals(status)
                || (detected.isEmpty() && !authoritative)) {
            String message = "平台返回的期望列表无效，请稍后重试";
            recordSyncFailure(session, platform, STATUS_ERROR, message);
            return new ReconcileOutcome(false, 0, message);
        }
        LocalDateTime now = LocalDateTime.now();

        record AppliedExpectations(Set<Long> tracksToRescore, ReconcileOutcome outcome) {}
        AppliedExpectations applied = ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeWriteLock, () -> {
            session.check();
            List<PlatformExpectationBindingEntity> existingRows = bindingMapper.selectList(
                    new QueryWrapper<PlatformExpectationBindingEntity>().eq("platform", platform));
            Map<String, String> cities = loadExpectationCities(platform, existingRows, detected);
            ExpectationMatches matches = matchExpectationBindings(platform, existingRows, detected, cities);
            List<JobTrackEntity> workingTracks = detected.isEmpty() ? List.of() : new ArrayList<>(loadTracks());
            Map<Long, JobTrackEntity> trackById = toTrackMap(workingTracks);
            Map<Long, String> trackCityCache = new HashMap<>();
            Set<Long> tracksToRescore = new LinkedHashSet<>();
            int createdTrackCount = 0;
            Set<Long> seenRows = new HashSet<>(matches.ambiguousRowIds());
            for (DetectedExpectation item : detected) {
                String expectId = item.expectId().trim();
                if (matches.ambiguousIncomingIds().contains(expectId)) continue;
                PlatformExpectationBindingEntity existing = matches.byIncomingId().get(expectId);
                String cityName = expectationCityName(item.cityName(), item.cityCode(), cities);
                ResolvedImport resolved = resolveExpectationImport(
                        platform, item, cityName, existing, workingTracks, trackById, trackCityCache);
                if (resolved.createdTrack()) createdTrackCount++;
                if (existing != null) {
                    seenRows.add(existing.getId());
                    String previousId = existing.getExpectId().trim();
                    boolean sameId = expectId.equals(previousId);
                    existing.setExpectLabel(buildExpectLabel(item));
                    existing.setPositionName(trimNullable(item.positionName()));
                    existing.setPositionCode(trimNullable(item.positionCode()));
                    existing.setCityName(cityName);
                    existing.setCityCode(trimNullable(item.cityCode()));
                    existing.setSalaryDesc(trimNullable(item.salaryDesc()));
                    existing.setSalaryMinK(item.salaryMinK());
                    existing.setSalaryMaxK(item.salaryMaxK());
                    if (authoritative || item.matchingFeedPath() != null) {
                        existing.setMatchingFeedPath(item.matchingFeedPath());
                    }
                    existing.setRemovedOnPlatform(0);
                    existing.setLastDetectedAt(now);
                    existing.setUpdatedAt(now);
                    // 若刚完成了旧默认轨解绑迁移或自动补绑，写入目标轨道 ID；绝不覆盖用户手动停用或 dismissed
                    boolean changedBinding = resolved.targetTrackId() != null
                            && !resolved.targetTrackId().equals(existing.getTrackId());
                    if (changedBinding) {
                        existing.setTrackId(resolved.targetTrackId());
                    }
                    if (!sameId && (isLegacyWpinExpectationId(platform, previousId)
                            || (isDerivedExpectationId(platform, previousId) && !isDerivedExpectationId(platform, expectId)))) {
                        existing.setExpectId(expectId);
                        promoteExpectationSourceId(platform, previousId, expectId);
                    }
                    bindingMapper.updateById(existing);
                    if (changedBinding && resolved.migratedFromTrackId() != null
                            && reassignPlatformExpectationJobsTrack(platform, expectId,
                                    resolved.migratedFromTrackId(), resolved.targetTrackId()) > 0) {
                        tracksToRescore.add(resolved.targetTrackId());
                    }
                } else {
                    PlatformExpectationBindingEntity created = new PlatformExpectationBindingEntity();
                    created.setPlatform(platform);
                    created.setExpectId(expectId);
                    created.setExpectLabel(buildExpectLabel(item));
                    created.setPositionName(trimNullable(item.positionName()));
                    created.setPositionCode(trimNullable(item.positionCode()));
                    created.setCityName(cityName);
                    created.setCityCode(trimNullable(item.cityCode()));
                    created.setSalaryDesc(trimNullable(item.salaryDesc()));
                    created.setSalaryMinK(item.salaryMinK());
                    created.setSalaryMaxK(item.salaryMaxK());
                    created.setMatchingFeedPath(item.matchingFeedPath());
                    created.setTrackId(resolved.targetTrackId());
                    created.setEnabled(1);
                    created.setRemovedOnPlatform(0);
                    created.setDismissed(0);
                    created.setLastDetectedAt(now);
                    created.setCreatedAt(now);
                    created.setUpdatedAt(now);
                    bindingMapper.insert(created);
                }

                // 已有绑定方向若本地薪资为空，再次同步拿到平台期望薪资时温和回填（绝不覆盖用户已填薪资）
                Long activeBoundTrackId = null;
                if (existing != null) {
                    if (Integer.valueOf(1).equals(existing.getEnabled()) && !Integer.valueOf(1).equals(existing.getDismissed())) {
                        activeBoundTrackId = existing.getTrackId();
                    }
                } else {
                    activeBoundTrackId = resolved.targetTrackId();
                }
                if (!resolved.createdTrack() && activeBoundTrackId != null
                        && backfillBlankTrackSalary(activeBoundTrackId, item.salaryMinK(), item.salaryMaxK(), trackById)) {
                    tracksToRescore.add(activeBoundTrackId);
                }
            }

            // 平台侧已移除的旧期望：只标 removed_on_platform=1 并自动停用采集，绝不删除本地轨道与历史数据
            if (authoritative && existingRows != null) {
                for (PlatformExpectationBindingEntity row : existingRows) {
                    if (!seenRows.contains(row.getId()) && !Integer.valueOf(1).equals(row.getRemovedOnPlatform())) {
                        bindingMapper.update(null, new UpdateWrapper<PlatformExpectationBindingEntity>()
                                .eq("id", row.getId()).set("removed_on_platform", 1));
                    }
                }
            }

            // 同步状态更新与“首次探测自动启用 enable_expect_feed”保护
            PlatformExpectationSyncStateEntity state = syncStateMapper.selectById(platform);
            boolean alreadyAutoEnabled = state != null && Integer.valueOf(1).equals(state.getAutoEnabledOnce());
            boolean autoEnabledNow = !detected.isEmpty() && !alreadyAutoEnabled;
            if (autoEnabledNow) enablePlatformExpectFeed(platform);
            if (ScoringModels.PLATFORM_GXRC.equals(platform) && !detected.isEmpty() && gxrcService != null) {
                backfillGxrcRegionsFromDetected(detected);
            }
            int nextAutoEnabledOnce = alreadyAutoEnabled || autoEnabledNow ? 1 : 0;

            String summaryMsg = buildSyncSummaryMessage(detected.size(), createdTrackCount, autoEnabledNow, result.message());
            if ((ScoringModels.PLATFORM_WPIN.equals(platform) || ScoringModels.PLATFORM_GXRC.equals(platform))
                    && !authoritative) {
                summaryMsg += "。部分简历未完整读取，已保留原有期望绑定。";
            }

            if (state == null) {
                state = new PlatformExpectationSyncStateEntity();
                state.setPlatform(platform);
                state.setLastSyncedAt(now);
                state.setLastStatus(status);
                state.setLastMessage(summaryMsg);
                state.setDetectedCount(detected.size());
                state.setAutoEnabledOnce(nextAutoEnabledOnce);
                state.setUpdatedAt(now);
                syncStateMapper.insert(state);
            } else {
                state.setLastSyncedAt(now);
                state.setLastStatus(status);
                state.setLastMessage(summaryMsg);
                state.setDetectedCount(detected.size());
                state.setAutoEnabledOnce(nextAutoEnabledOnce);
                state.setUpdatedAt(now);
                syncStateMapper.updateById(state);
            }
            return new AppliedExpectations(tracksToRescore, new ReconcileOutcome(autoEnabledNow, detected.size(), summaryMsg));
        });

        if (preScreenScoringService != null && jobTrackService != null) {
            for (Long tid : applied.tracksToRescore()) {
                try {
                    ScoringModels.PreferenceProfileDto profile = jobTrackService.getProfileForTrack(tid);
                    if (profile != null) {
                        preScreenScoringService.rescoreJobsConsistent(platform, profile, tid);
                    }
                } catch (Exception e) {
                    log.debug("迁移自选期望岗位后重算新方向 {} 预筛分失败（忽略）: {}", tid, e.getMessage());
                }
            }
        }

        return applied.outcome();
    }

    private record ResolvedImport(Long targetTrackId, Long migratedFromTrackId, boolean createdTrack) {}

    private ResolvedImport resolveExpectationImport(String platform, DetectedExpectation item, String cityName,
            PlatformExpectationBindingEntity existing, List<JobTrackEntity> tracks, Map<Long, JobTrackEntity> trackById,
            Map<Long, String> trackCityCache) {
        if (existing != null && (Integer.valueOf(1).equals(existing.getDismissed())
                || Integer.valueOf(0).equals(existing.getEnabled())
                || Integer.valueOf(1).equals(existing.getManualBound())
                || !item.expectId().trim().equals(existing.getExpectId().trim()))) {
            return new ResolvedImport(null, null, false);
        }

        Long existingTrackId = existing != null ? existing.getTrackId() : null;
        JobTrackEntity existingTrack = existingTrackId != null ? trackById.get(existingTrackId) : null;
        boolean legacyDefault = existingTrack != null && Integer.valueOf(1).equals(existingTrack.getIsDefault())
                && !isTrackNameCompatibleWithExpectation(existingTrack, item, cityName);
        boolean cityConflict = existingTrack != null
                && !isTrackCityCompatibleWithExpectation(existingTrack, cityName, trackCityCache);
        if (existingTrack != null && !legacyDefault && !cityConflict) {
            return new ResolvedImport(existingTrackId, null, false);
        }

        // 仅历史默认轨纠偏（legacyDefault）且非明确城市变更（!cityConflict）时才回迁历史岗位归属；
        // 即便原方向本身是带城市后缀的默认方向（如「产品经理·上海」），期望改到其他城市时也必须保留原城市历史岗位归属。
        Long migratedFrom = (legacyDefault && !cityConflict) ? existingTrackId : null;
        JobTrackEntity matched = findTrackMatchingExpectationName(item, cityName, tracks, trackCityCache);
        if (matched != null && matched.getId() != null) {
            if (jobTrackService != null) jobTrackService.ensureTrackBoundToPlatform(matched.getId(), platform);
            return new ResolvedImport(matched.getId(), migratedFrom, false);
        }
        if (jobTrackService == null) return new ResolvedImport(existingTrackId, null, false);

        JobTrackModels.JobTrackDto created = createTrackAndPopulateProfile(platform, item.positionName(),
                buildExpectLabel(item), cityName, item.salaryMinK(), item.salaryMaxK(), tracks);
        if (created == null || created.getId() == null) return new ResolvedImport(existingTrackId, null, false);
        JobTrackEntity track = new JobTrackEntity();
        track.setId(created.getId());
        track.setName(created.getName());
        track.setProfileId(created.getProfileId());
        track.setEnabled(1);
        track.setIsDefault(0);
        tracks.add(track);
        trackById.put(track.getId(), track);
        String createdCity = trimNullable(created.getHomeCity());
        if (createdCity == null) createdCity = trimNullable(cityName);
        if (trackCityCache != null && createdCity != null) {
            trackCityCache.put(track.getId(), createdCity);
        }
        return new ResolvedImport(track.getId(), migratedFrom, true);
    }

    private static String buildSyncSummaryMessage(int detectedCount, int createdTracks, boolean autoEnabledNow, String fallbackMsg) {
        if (detectedCount <= 0) {
            return fallbackMsg != null && !fallbackMsg.isBlank() ? fallbackMsg : "当前账号暂未配置平台自选求职期望";
        }
        StringBuilder sb = new StringBuilder("已同步 ").append(detectedCount).append(" 条平台自选方向");
        if (createdTracks > 0) {
            sb.append("（已自动导入 ").append(createdTracks).append(" 个求职方向，顶部立即可选）");
        }
        if (autoEnabledNow) {
            sb.append("，并已自动启用「平台自选期望流」优先采集");
        }
        return sb.toString();
    }

    // ==================== 绑定更新与一键建轨 ====================

    public ExpectationBindingDto updateBinding(Long id, UpdateExpectationBindingRequest req) {
        return updateBinding(null, id, req);
    }

    public ExpectationBindingDto updateBinding(String expectedPlatform, Long id, UpdateExpectationBindingRequest req) {
        if (id == null) throw new IllegalArgumentException("期望绑定 ID 不能为空");
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeWriteLock,
                () -> updateBindingLocked(expectedPlatform, id, req));
    }

    private ExpectationBindingDto updateBindingLocked(String expectedPlatform, Long id, UpdateExpectationBindingRequest req) {
        PlatformExpectationBindingEntity existing = bindingMapper.selectById(id);
        if (existing == null) throw new IllegalArgumentException("未找到对应的平台自选期望记录");
        if (expectedPlatform != null && !expectedPlatform.isBlank()) {
            String normalizedExpected = ScoringModels.normalizePlatform(expectedPlatform);
            String actualPlatform = ScoringModels.normalizePlatform(existing.getPlatform());
            if (!normalizedExpected.equals(actualPlatform)) {
                throw new IllegalArgumentException("该自选期望不属于当前平台，请刷新页面后重试");
            }
        }
        if (req == null) return toDto(existing, loadTrackMap(), loadTracks());

        boolean removed = Integer.valueOf(1).equals(existing.getRemovedOnPlatform());
        UpdateWrapper<PlatformExpectationBindingEntity> uw = new UpdateWrapper<PlatformExpectationBindingEntity>()
                .eq("id", id)
                .set("updated_at", LocalDateTime.now());

        if (Boolean.TRUE.equals(req.clearTrack())) {
            uw.set("track_id", null).set("manual_bound", 1);
        } else if (req.trackId() != null) {
            if (jobTrackService != null && jobTrackService.getTrackEntityById(req.trackId()) == null) {
                throw new IllegalArgumentException("目标求职岗位轨道不存在");
            }
            uw.set("track_id", req.trackId()).set("manual_bound", 1);
            uw.set("dismissed", 0);
        }
        if (req.enabled() != null) {
            if (Boolean.TRUE.equals(req.enabled()) && removed) {
                throw new IllegalArgumentException("该期望已在招聘平台删除，无法重新启用采集");
            }
            uw.set("enabled", Boolean.TRUE.equals(req.enabled()) ? 1 : 0);
            if (Boolean.TRUE.equals(req.enabled())) {
                uw.set("dismissed", 0);
            }
        }
        bindingMapper.update(null, uw);
        PlatformExpectationBindingEntity refreshed = bindingMapper.selectById(id);
        // 启用或改绑期望时，确保目标轨道已挂载当前平台，避免采集时漏扫
        if (refreshed != null && refreshed.getTrackId() != null
                && Integer.valueOf(1).equals(refreshed.getEnabled())
                && jobTrackService != null) {
            jobTrackService.ensureTrackBoundToPlatform(refreshed.getTrackId(), refreshed.getPlatform());
        }
        return toDto(refreshed, loadTrackMap(), loadTracks());
    }

    public record CreateTrackFromExpectationResult(
            JobTrackModels.JobTrackDto track,
            ExpectationBindingDto binding
    ) {}

    /**
     * 从单条平台自选期望一键创建（或恢复导入）择栖求职岗位轨道，并自动绑定。
     */
    public CreateTrackFromExpectationResult createTrackFromExpectation(Long bindingId) {
        return createTrackFromExpectation(null, bindingId);
    }

    public CreateTrackFromExpectationResult createTrackFromExpectation(String expectedPlatform, Long bindingId) {
        if (bindingId == null) throw new IllegalArgumentException("期望绑定 ID 不能为空");
        if (jobTrackService == null) throw new IllegalStateException("求职岗位服务未就绪");
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeWriteLock,
                () -> createTrackFromExpectationLocked(expectedPlatform, bindingId));
    }

    private CreateTrackFromExpectationResult createTrackFromExpectationLocked(String expectedPlatform, Long bindingId) {
        PlatformExpectationBindingEntity binding = bindingMapper.selectById(bindingId);
        if (binding == null) throw new IllegalArgumentException("未找到对应的平台自选期望记录");
        if (expectedPlatform != null && !expectedPlatform.isBlank()) {
            String normalizedExpected = ScoringModels.normalizePlatform(expectedPlatform);
            String actualPlatform = ScoringModels.normalizePlatform(binding.getPlatform());
            if (!normalizedExpected.equals(actualPlatform)) {
                throw new IllegalArgumentException("该自选期望不属于当前平台，请刷新页面后重试");
            }
        }

        JobTrackModels.JobTrackDto createdTrack = createTrackAndPopulateProfile(
                ScoringModels.normalizePlatform(binding.getPlatform()),
                binding.getPositionName(),
                binding.getExpectLabel(),
                binding.getCityName(),
                binding.getSalaryMinK(),
                binding.getSalaryMaxK(),
                loadTracks()
        );

        if (createdTrack != null && createdTrack.getId() != null) {
            boolean removed = Integer.valueOf(1).equals(binding.getRemovedOnPlatform());
            bindingMapper.update(null, new UpdateWrapper<PlatformExpectationBindingEntity>()
                    .eq("id", binding.getId())
                    .set("track_id", createdTrack.getId())
                    .set("manual_bound", 1)
                    .set("dismissed", 0)
                    .set(!removed, "enabled", 1)
                    .set("updated_at", LocalDateTime.now()));
        }

        PlatformExpectationBindingEntity refreshed = bindingMapper.selectById(binding.getId());
        return new CreateTrackFromExpectationResult(createdTrack, toDto(refreshed, loadTrackMap(), loadTracks()));
    }

    private JobTrackModels.JobTrackDto createTrackAndPopulateProfile(
            String platform,
            String positionName,
            String expectLabel,
            String cityName,
            Integer salaryMinK,
            Integer salaryMaxK,
            List<JobTrackEntity> existingTracks
    ) {
        String baseName = firstNonBlank(positionName, expectLabel, "平台自选方向");
        String trackName = buildUniqueTrackName(baseName, cityName, existingTracks);
        List<String> keywords = new ArrayList<>();
        if (positionName != null && !positionName.isBlank()) {
            keywords.add(positionName.trim());
        }

        JobTrackModels.CreateJobTrackRequest createReq = JobTrackModels.CreateJobTrackRequest.builder()
                .name(trackName)
                .enabled(true)
                .platforms(List.of(ScoringModels.normalizePlatform(platform)))
                .searchKeywords(keywords)
                .inheritBaseline(true)
                .applyResumeDraft(false)
                .autoGreet(false)
                .build();

        JobTrackModels.JobTrackDto createdTrack = jobTrackService.createTrack(createReq);

        // 仅在刚新建的轨道档案上写入期望城市与薪资，绝不影响任何已有轨道
        if (preferenceProfileService != null && createdTrack != null && createdTrack.getProfileId() != null) {
            ScoringModels.PreferenceProfileDto profile = preferenceProfileService.getProfileById(createdTrack.getProfileId());
            if (profile != null) {
                boolean changed = false;
                String inheritedCity = trimNullable(profile.getHomeCity());
                String effectiveCity = trimNullable(cityName);
                if (effectiveCity == null && inheritedCity == null) {
                    effectiveCity = inferConsensusCityFromExistingTracks(existingTracks);
                }
                if (effectiveCity != null && !effectiveCity.equals(inheritedCity)) {
                    profile.setHomeCity(effectiveCity);
                    profile.setPreferredDistricts(new ArrayList<>());
                    changed = true;
                }
                if (salaryMinK != null && salaryMinK > 0) {
                    profile.setExpectedSalaryMinK(salaryMinK);
                    changed = true;
                }
                if (salaryMaxK != null && salaryMaxK > 0) {
                    int maxK = salaryMinK != null ? Math.max(salaryMinK, salaryMaxK) : salaryMaxK;
                    profile.setExpectedSalaryMaxK(maxK);
                    changed = true;
                }
                if (changed) {
                    preferenceProfileService.saveProfileById(createdTrack.getProfileId(), profile, false);
                    createdTrack = jobTrackService.getTrackDto(createdTrack.getId());
                }
            }
        }
        return createdTrack;
    }

    /**
     * 仅在已绑定方向本地未设置任何期望薪资（下限与上限均为空）时，温和回填平台期望薪资；
     * 若用户已手动配置过薪资（下限或上限任一已填），绝不覆盖。
     */
    private boolean backfillBlankTrackSalary(
            Long trackId,
            Integer salaryMinK,
            Integer salaryMaxK,
            Map<Long, JobTrackEntity> trackById
    ) {
        if (trackId == null || preferenceProfileService == null) return false;
        boolean incomingMin = salaryMinK != null && salaryMinK > 0;
        boolean incomingMax = salaryMaxK != null && salaryMaxK > 0;
        if (!incomingMin && !incomingMax) return false;

        JobTrackEntity track = trackById != null ? trackById.get(trackId) : null;
        if (track == null && jobTrackService != null) {
            track = jobTrackService.getTrackEntityById(trackId);
        }
        if (track == null || track.getProfileId() == null) return false;

        ScoringModels.PreferenceProfileDto profile = preferenceProfileService.getProfileById(track.getProfileId());
        if (profile == null) return false;
        boolean hasExistingMin = profile.getExpectedSalaryMinK() != null && profile.getExpectedSalaryMinK() > 0;
        boolean hasExistingMax = profile.getExpectedSalaryMaxK() != null && profile.getExpectedSalaryMaxK() > 0;
        if (hasExistingMin || hasExistingMax) return false;

        if (incomingMin) {
            profile.setExpectedSalaryMinK(salaryMinK);
        }
        if (incomingMax) {
            int maxK = incomingMin ? Math.max(salaryMinK, salaryMaxK) : salaryMaxK;
            profile.setExpectedSalaryMaxK(maxK);
        }
        preferenceProfileService.saveProfileById(track.getProfileId(), profile, false);
        return true;
    }

    /**
     * 平台意向和默认档案均未提供城市时，可从已启用的非默认方向补齐一致的城市。
     */
    private String inferConsensusCityFromExistingTracks(List<JobTrackEntity> existingTracks) {
        if (preferenceProfileService == null || existingTracks == null || existingTracks.isEmpty()) {
            return null;
        }
        Set<String> cities = new LinkedHashSet<>();
        for (JobTrackEntity track : existingTracks) {
            if (track == null || Integer.valueOf(1).equals(track.getIsDefault())
                    || Integer.valueOf(0).equals(track.getEnabled()) || track.getProfileId() == null) {
                continue;
            }
            ScoringModels.PreferenceProfileDto prof = preferenceProfileService.getProfileById(track.getProfileId());
            String city = prof != null ? trimNullable(prof.getHomeCity()) : null;
            if (city == null || "全国".equals(city) || "不限".equals(city)) {
                continue;
            }
            cities.add(city);
            if (cities.size() > 1) {
                return null;
            }
        }
        return cities.size() == 1 ? cities.iterator().next() : null;
    }

    // ==================== 收藏 / 感兴趣两阶段同步 ====================

    public FavoriteSyncResponse syncFavorites(String rawPlatform) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        PlatformFavoriteSyncer syncer = findFavoriteSyncer(platform);
        if (syncer == null) {
            return new FavoriteSyncResponse(false, platform, STATUS_UNSUPPORTED, "该平台暂未接入收藏同步", 0, 0, 0, 0, 0, 0);
        }
        if (monitorCoordinator != null && (monitorCoordinator.isBrowserInUse() || monitorCoordinator.isAccountBusy(platform))) {
            return new FavoriteSyncResponse(false, platform, STATUS_ERROR,
                    "当前正在执行采集任务，请待本轮扫描结束或先停止任务后再同步收藏", 0, 0, 0, 0, 0, 0);
        }
        AtomicBoolean guard = favSyncingByPlatform.computeIfAbsent(platform, k -> new AtomicBoolean(false));
        if (!guard.compareAndSet(false, true)) {
            return new FavoriteSyncResponse(false, platform, STATUS_ERROR, "正在同步收藏岗位，请稍候", 0, 0, 0, 0, 0, 0);
        }
        try {
            var session = PlatformSyncSession.capture(platform);
            FavoriteListFetchResult fetched = syncer.fetchFavoriteList(platform);
            if (fetched == null) {
                return new FavoriteSyncResponse(false, platform, STATUS_ERROR, "未获取到收藏列表", 0, 0, 0, 0, 0, 0);
            }
            if (!STATUS_SUCCESS.equals(fetched.status())) {
                return new FavoriteSyncResponse(false, platform, fetched.status(),
                        firstNonBlank(fetched.message(), "同步收藏失败"), 0, 0, 0, 0, 0, 0);
            }
            if (ScoringModels.PLATFORM_BOSS.equals(platform)) {
                return reconcileBossFavorites(fetched.items(), fetched.confirmedApiOk(), fetched.truncated());
            }
            return reconcilePlatformFavorites(platform, fetched.items(), fetched.confirmedApiOk(), fetched.truncated(), session);
        } catch (Exception e) {
            log.warn("同步平台 {} 收藏岗位异常: {}", platform, e.getMessage());
            return new FavoriteSyncResponse(false, platform, STATUS_ERROR, "同步收藏失败：" + (e.getMessage() != null ? e.getMessage() : "异常"), 0, 0, 0, 0, 0, 0);
        } finally {
            guard.set(false);
        }
    }

    /**
     * Boss 收藏两阶段同步（可独立单测）：
     * 阶段 1：列表层全量入库/打标 is_platform_favorite=1，已有完整 JD 老岗 0 点击且绝不改 updated_at；
     * 阶段 2：单次最多补抓 15 条缺 JD 的收藏岗，且严格受当日共享详情总桶约束；
     * 完成后触发本地 10 维规则初筛。
     */
    public FavoriteSyncResponse reconcileBossFavorites(List<PlatformFavoriteItem> rawItems) {
        return reconcileBossFavorites(rawItems, false, false);
    }

    private FavoriteSyncResponse reconcileBossFavorites(
            List<PlatformFavoriteItem> rawItems, boolean confirmedApiOk, boolean truncated
    ) {
        if (bossService == null) {
            return new FavoriteSyncResponse(false, ScoringModels.PLATFORM_BOSS, STATUS_ERROR, "Boss 数据服务未就绪", 0, 0, 0, 0, 0, 0);
        }
        List<PlatformFavoriteItem> items = rawItems != null ? rawItems : List.of();
        boolean canRemove = confirmedApiOk && !truncated && rawItems != null
                && items.stream().allMatch(item -> item != null && trimNullable(item.externalJobKey()) != null);
        long defaultTrackId = jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : JobTrackModels.DEFAULT_TRACK_ID;
        BossFavoriteListChanges changes = ScoringWriteLock.executeInWriteTransaction(transactionManager,
                this::primeWriteLock, () -> applyBossFavoriteSnapshot(items, "[" + defaultTrackId + "]", canRemove));
        List<BossBackfillCandidate> missingJdQueue = changes.missingJdQueue();
        Set<Long> touchedRowIds = changes.touchedRowIds();
        int newlyInserted = changes.newlyInserted();
        int existingMarked = changes.existingMarked();
        int closedSkipped = changes.closedSkipped();
        if (items.isEmpty() && !truncated) {
            return new FavoriteSyncResponse(true, ScoringModels.PLATFORM_BOSS, STATUS_SUCCESS,
                    canRemove ? "当前账号「感兴趣/收藏」列表为空" : "未能确认完整收藏列表",
                    0, 0, 0, 0, 0, 0);
        }

        // 阶段 2：受限补抓缺失 JD（单次最多 30 条；优先消耗共享日桶，耗尽后自动启用收藏专属每日保底额度）
        int detailsBackfilled = 0;
        int detailsClosedInStage2 = 0;
        int detailsFailed = 0;
        boolean stoppedByBudget = false;
        boolean stoppedByAuthOrRisk = false;
        if (!missingJdQueue.isEmpty() && commFetcher != null) {
            BossConfigEntity bossCfg = bossService.getFirstConfig();
            int dailyLimit = CollectionLimitPolicy.clampDailyDetailLimit(
                    bossCfg != null ? bossCfg.getMonitorDailyDetailLimit() : null, false);
            LocalDate today = LocalDate.now();
            // 公平轮转：优先补抓从未尝试过的收藏岗，失败岗位按最旧尝试时间排后，避免坏岗长期占满前排配额
            missingJdQueue.sort(Comparator.comparing(BossBackfillCandidate::detailAttemptedAt,
                    Comparator.nullsFirst(Comparator.naturalOrder())));
            int backfillLimit = CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                    ? missingJdQueue.size()
                    : FAVORITE_MAX_DETAIL_BACKFILL_PER_SYNC;
            int cap = Math.min(backfillLimit, missingJdQueue.size());
            for (int i = 0; i < cap; i++) {
                BossBackfillCandidate cand = missingJdQueue.get(i);
                if (!reserveFavoriteDetailAttempt(ScoringModels.PLATFORM_BOSS, today, dailyLimit,
                        () -> bossService.reserveDetailAttempt(today, dailyLimit))) {
                    stoppedByBudget = true;
                    break;
                }
                PlatformCommFetcher.FetchedJobDetail detail = commFetcher.fetchSingleJobDetail(
                        ScoringModels.PLATFORM_BOSS, cand.item().jobUrl(), cand.item().externalJobKey());
                if (detail == null) {
                    bossService.touchBossDetailAttempted(cand.rowId());
                    detailsFailed++;
                    continue;
                }
                if (PlatformCommFetcher.STATUS_NOT_LOGGED_IN.equals(detail.status())
                        || PlatformCommFetcher.STATUS_RISK_PAUSED.equals(detail.status())) {
                    stoppedByAuthOrRisk = true;
                    break;
                }
                if (PlatformCommFetcher.STATUS_BROWSER_BUSY.equals(detail.status())
                        || PlatformCommFetcher.STATUS_QUOTA_EXHAUSTED.equals(detail.status())) {
                    break;
                }
                String eid = cand.item().externalJobKey().trim();
                String detailJobId = trimNullable(detail.externalJobKey());
                String detailRecruiterId = trimNullable(detail.encryptUserId());
                boolean ambiguousId = changes.ambiguousEncryptIds().contains(eid);
                if ((detailJobId != null && !eid.equals(detailJobId))
                        || (cand.recruiterId() != null && detailRecruiterId != null
                            && !cand.recruiterId().equals(detailRecruiterId))
                        || (ambiguousId && (cand.recruiterId() == null || detailRecruiterId == null))) {
                    bossService.touchBossDetailAttempted(cand.rowId());
                    detailsFailed++;
                    continue;
                }
                if (PlatformCommFetcher.STATUS_CLOSED.equals(detail.status())) {
                    bossService.markBossJobClosedWithoutTouchingUpdatedAt(cand.rowId());
                    bossService.touchBossDetailAttempted(cand.rowId());
                    detailsClosedInStage2++;
                    closedSkipped++;
                    continue;
                }
                if (PlatformCommFetcher.STATUS_SUCCESS.equals(detail.status())
                        && trimNullable(detail.jobDescription()) != null) {
                    bossService.fillMissingFavoriteJobDetail(cand.rowId(), detail);
                    detailsBackfilled++;
                    touchedRowIds.add(cand.rowId());
                } else {
                    bossService.touchBossDetailAttempted(cand.rowId());
                    detailsFailed++;
                }
            }
        }

        // 触发本地 10 维规则初筛（0 AI 消耗）
        int scoredCount = 0;
        if (!touchedRowIds.isEmpty() && preScreenScoringService != null && preferenceProfileService != null) {
            try {
                ScoringModels.PreferenceProfileDto activeProfile = preferenceProfileService.getOrCreateActiveProfile();
                for (Long rowId : touchedRowIds) {
                    scoredCount += preScreenScoringService.rescoreJob(ScoringModels.PLATFORM_BOSS, rowId, activeProfile);
                }
            } catch (Exception e) {
                log.debug("收藏同步后触发本地规则初筛失败（忽略）: {}", e.getMessage());
            }
        }

        int remainingMissing = Math.max(0, missingJdQueue.size() - detailsBackfilled - detailsClosedInStage2);
        StringBuilder msg = new StringBuilder();
        if (truncated) {
            msg.append("已同步最近 ").append(items.size()).append(" 条收藏，平台仍有更多收藏未继续翻页");
        } else if (canRemove) {
            msg.append("已同步 ").append(items.size()).append(" 条平台收藏");
        } else {
            msg.append("已同步识别到的 ").append(items.size()).append(" 条收藏，未能确认完整列表");
        }
        msg.append("（新入库 ").append(newlyInserted).append(" 条，老岗打标 ").append(existingMarked)
                .append(" 条，补抓 JD ").append(detailsBackfilled).append(" 条");
        if (closedSkipped > 0) {
            msg.append("，其中 ").append(closedSkipped).append(" 条原岗已停招/关闭已跳过补抓");
        }
        msg.append("）");
        if (stoppedByAuthOrRisk) {
            msg.append("；补抓途中遇到登录失效或安全验证已提前停止");
        } else if (stoppedByBudget) {
            msg.append("；今日详情配额与收藏保底额度均已用完，其余 ").append(remainingMissing).append(" 条可在明日同步收藏或点开单个岗位按需拉取");
        } else if (!CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                && missingJdQueue.size() > FAVORITE_MAX_DETAIL_BACKFILL_PER_SYNC && remainingMissing > 0) {
            msg.append("；为保护账号单次最多补抓 ").append(FAVORITE_MAX_DETAIL_BACKFILL_PER_SYNC)
                    .append(" 条，其余 ").append(remainingMissing).append(" 条已入库列表，可再次同步收藏继续补抓或点开岗位自动补拉");
        } else if (remainingMissing > 0) {
            msg.append("；其余 ").append(remainingMissing).append(" 条暂未读到完整 JD，可打开原岗位链接查看");
        }

        int remainingDeferred = Math.max(0, missingJdQueue.size() - detailsBackfilled - detailsClosedInStage2 - detailsFailed);
        recordFavoriteSyncSummaryDiag(
                ScoringModels.PLATFORM_BOSS, items.size(), missingJdQueue.size(),
                detailsBackfilled, closedSkipped, detailsFailed, remainingDeferred);

        return new FavoriteSyncResponse(
                true,
                ScoringModels.PLATFORM_BOSS,
                STATUS_SUCCESS,
                msg.toString(),
                items.size(),
                newlyInserted,
                existingMarked,
                detailsBackfilled,
                remainingMissing,
                scoredCount
        );
    }

    private record BossBackfillCandidate(Long rowId, PlatformFavoriteItem item, String recruiterId,
                                         LocalDateTime detailAttemptedAt) {}

    private record BossFavoriteListChanges(int newlyInserted, int existingMarked, int closedSkipped,
            List<BossBackfillCandidate> missingJdQueue, Set<Long> touchedRowIds, Set<String> ambiguousEncryptIds) {}

    private BossFavoriteListChanges applyBossFavoriteSnapshot(
            List<PlatformFavoriteItem> items, String defaultTrackJson, boolean canRemove) {
        List<BossJobDataEntity> storedJobs = bossService.listAllBossJobs();
        Map<String, BossJobDataEntity> byJobKey = new HashMap<>();
        Map<String, List<BossJobDataEntity>> byEncryptId = new HashMap<>();
        for (BossJobDataEntity row : storedJobs) {
            if (row == null) continue;
            String key = BossService.buildBossJobKey(row);
            if (!key.isBlank()) byJobKey.putIfAbsent(key, row);
            if (row.getEncryptId() != null && !row.getEncryptId().isBlank()) {
                byEncryptId.computeIfAbsent(row.getEncryptId().trim(), keyId -> new ArrayList<>()).add(row);
            }
        }

        List<BossBackfillCandidate> missingJdQueue = new ArrayList<>();
        Set<Long> touchedRowIds = new LinkedHashSet<>();

        int newlyInserted = 0;
        Set<Long> matchedFavoriteRows = new HashSet<>();
        Set<String> ambiguousFavoriteIds = new HashSet<>();
        int existingMarked = 0;
        int closedSkipped = 0;

        for (PlatformFavoriteItem item : items) {
            if (item == null || item.externalJobKey() == null || item.externalJobKey().isBlank()) continue;
            String eid = item.externalJobKey().trim();
            String uid = trimNullable(item.encryptUserId());
            String exactKey = BossService.buildBossJobKey(eid, uid, null);
            List<BossJobDataEntity> sameJobId = byEncryptId.getOrDefault(eid, List.of());
            BossJobDataEntity existing;
            if (uid == null) {
                if (sameJobId.size() > 1) {
                    ambiguousFavoriteIds.add(eid);
                    continue;
                }
                existing = sameJobId.isEmpty() ? null : sameJobId.getFirst();
            } else {
                existing = byJobKey.get(exactKey);
                if (existing == null) {
                    List<BossJobDataEntity> legacyRows = sameJobId.stream()
                            .filter(row -> trimNullable(row.getEncryptUserId()) == null).limit(2).toList();
                    if (legacyRows.size() == 1 && !matchedFavoriteRows.contains(legacyRows.getFirst().getId())) {
                        existing = legacyRows.getFirst();
                    }
                }
            }

            if (existing != null && existing.getId() != null) {
                if (!matchedFavoriteRows.add(existing.getId())) continue;
                bossService.markBossJobFavorite(existing.getId(), true);
                existingMarked++;
                if (item.platformClosed()) {
                    bossService.markBossJobClosedWithoutTouchingUpdatedAt(existing.getId());
                    closedSkipped++;
                } else if (BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(existing.getObservationStatus())) {
                    closedSkipped++;
                } else if (existing.getJobDescription() == null || existing.getJobDescription().isBlank()) {
                    missingJdQueue.add(new BossBackfillCandidate(existing.getId(), item,
                            uid != null ? uid : trimNullable(existing.getEncryptUserId()),
                            existing.getLastDetailFetchedAt()));
                }
            } else {
                BossJobDataEntity entity = new BossJobDataEntity();
                entity.setEncryptId(eid);
                entity.setEncryptUserId(uid);
                entity.setJobName(firstNonBlank(item.jobName(), "Boss收藏岗位"));
                entity.setCompanyName(firstNonBlank(item.companyName(), "未知公司"));
                entity.setSalary(trimNullable(item.salary()));
                entity.setLocation(trimNullable(item.location()));
                entity.setExperience(trimNullable(item.experience()));
                entity.setDegree(trimNullable(item.degree()));
                entity.setIndustry(trimNullable(item.industry()));
                entity.setCompanyScale(trimNullable(item.companyScale()));
                entity.setFinancingStage(trimNullable(item.financingStage()));
                entity.setHrName(trimNullable(item.hrName()));
                entity.setHrPosition(trimNullable(item.hrPosition()));
                entity.setHrActiveStatus(trimNullable(item.hrActiveStatus()));
                entity.setJobLabels(trimNullable(item.jobLabels()));
                entity.setJobUrl(firstNonBlank(item.jobUrl(), "https://www.zhipin.com/job_detail/" + eid + ".html"));
                entity.setDeliveryStatus("未投递");
                if (item.platformClosed()) {
                    entity.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
                    entity.setRecruitmentStatus("已关闭");
                    entity.setClosedAt(LocalDateTime.now());
                } else {
                    entity.setObservationStatus(BossService.OBS_ACTIVE);
                }
                entity.setIsBaseline(0);
                entity.setTrackIdsJson(defaultTrackJson);
                entity.setSourceType(CanonicalJob.SOURCE_PLATFORM_FAVORITE);
                entity.setIsPlatformFavorite(1);
                if (bossService.insertBossJob(entity) && entity.getId() != null) {
                    byEncryptId.computeIfAbsent(eid, keyId -> new ArrayList<>()).add(entity);
                    matchedFavoriteRows.add(entity.getId());
                    byJobKey.put(BossService.buildBossJobKey(entity), entity);
                    newlyInserted++;
                    touchedRowIds.add(entity.getId());
                    if (item.platformClosed()) {
                        closedSkipped++;
                    } else {
                        missingJdQueue.add(new BossBackfillCandidate(entity.getId(), item, uid, null));
                    }
                }
            }
        }

        if (canRemove) {
            for (BossJobDataEntity row : storedJobs) {
                if (row != null && row.getId() != null
                        && Integer.valueOf(1).equals(row.getIsPlatformFavorite())
                        && !matchedFavoriteRows.contains(row.getId())
                        && !ambiguousFavoriteIds.contains(trimNullable(row.getEncryptId()))) {
                    bossService.markBossJobFavorite(row.getId(), false);
                }
            }
        }
        Set<String> ambiguousEncryptIds = new HashSet<>();
        byEncryptId.forEach((id, rows) -> {
            if (rows.size() > 1) ambiguousEncryptIds.add(id);
        });
        return new BossFavoriteListChanges(newlyInserted, existingMarked, closedSkipped,
                missingJdQueue, touchedRowIds, ambiguousEncryptIds);
    }

    private record StoredFavoriteRow(Long rowId, String externalKey, boolean favorite, boolean closed,
                                     boolean hasJd, LocalDateTime detailAttemptedAt) {}

    private record GenericBackfillCandidate(StoredFavoriteRow row, PlatformFavoriteItem item) {}

    private record FavoriteListChanges(List<GenericBackfillCandidate> detailQueue, Set<Long> touchedRowIds,
                                       int newlyInserted, int existingMarked, int closedSkipped) {}

    private interface NonBossFavoriteStore {
        boolean isReady();
        List<StoredFavoriteRow> loadAll();
        String normalizeKey(String rawKey);
        Long insertFavoriteJob(PlatformFavoriteItem item, String normalizedKey, String defaultTrackJson);
        void markFavorite(Long rowId, boolean favorite);
        default void markFavorite(Long rowId, boolean favorite, String favoritedAt) {
            markFavorite(rowId, favorite);
        }
        default void refreshExistingFavoriteMeta(Long rowId, PlatformFavoriteItem item) {}
        void markClosed(Long rowId);
        void reopen(Long rowId);
        void touchDetailAttempted(Long rowId);
        void fillMissingDetail(Long rowId, PlatformCommFetcher.FetchedJobDetail detail);
        int resolveDailyDetailLimit();
        boolean reserveDetailAttempt(int dailyLimit);
    }

    /**
     * 多平台收藏两阶段对账入口（智联 / 猎聘 / 51job；Boss 仍走专属 encryptId+encryptUserId 双键路径）。
     */
    public FavoriteSyncResponse reconcilePlatformFavorites(
            String rawPlatform,
            List<PlatformFavoriteItem> rawItems,
            boolean confirmedApiOk,
            boolean truncated
    ) {
        return reconcilePlatformFavorites(rawPlatform, rawItems, confirmedApiOk, truncated, PlatformSyncSession.capture(rawPlatform));
    }

    private FavoriteSyncResponse reconcilePlatformFavorites(String rawPlatform, List<PlatformFavoriteItem> rawItems,
                                                            boolean confirmedApiOk, boolean truncated, PlatformSyncSession session) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        if (ScoringModels.PLATFORM_BOSS.equals(platform)) {
            return reconcileBossFavorites(rawItems, confirmedApiOk, truncated);
        }
        NonBossFavoriteStore store = buildNonBossFavoriteStore(platform);
        if (store == null) {
            return new FavoriteSyncResponse(false, platform, STATUS_UNSUPPORTED, "暂不支持该平台的收藏同步", 0, 0, 0, 0, 0, 0);
        }
        if (!store.isReady()) {
            return new FavoriteSyncResponse(false, platform, STATUS_ERROR,
                    ScoringModels.platformLabel(platform) + " 数据服务未就绪", 0, 0, 0, 0, 0, 0);
        }

        List<PlatformFavoriteItem> items = rawItems != null ? rawItems : List.of();
        boolean canRemove = confirmedApiOk && !truncated && rawItems != null
                && items.stream().allMatch(it -> it != null && store.normalizeKey(it.externalJobKey()) != null);

        long defaultTrackId = jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : JobTrackModels.DEFAULT_TRACK_ID;
        String defaultTrackJson = "[" + defaultTrackId + "]";
        FavoriteListChanges changes = ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeWriteLock,
                () -> {
                    session.check();
                    return applyFavoriteSnapshot(platform, store, items, defaultTrackJson, canRemove);
                });
        List<GenericBackfillCandidate> missingJdQueue = changes.detailQueue();
        Set<Long> touchedRowIds = changes.touchedRowIds();
        int newlyInserted = changes.newlyInserted();
        int existingMarked = changes.existingMarked();
        int closedSkipped = changes.closedSkipped();

        if (items.isEmpty() && !truncated) {
            return new FavoriteSyncResponse(true, platform, STATUS_SUCCESS,
                    canRemove ? "当前账号「收藏」列表为空" : "未能确认完整收藏列表",
                    0, 0, 0, 0, 0, 0);
        }

        int detailsBackfilled = 0;
        int detailsClosedInStage2 = 0;
        int detailsFailed = 0;
        boolean stoppedByBudget = false;
        boolean stoppedByAuthOrRisk = false;
        if (!missingJdQueue.isEmpty() && commFetcher != null) {
            int dailyLimit = store.resolveDailyDetailLimit();
            LocalDate today = LocalDate.now();
            missingJdQueue.sort(Comparator.comparing(candidate -> candidate.row().detailAttemptedAt(),
                    Comparator.nullsFirst(Comparator.naturalOrder())));
            int backfillLimit = CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                    ? missingJdQueue.size()
                    : FAVORITE_MAX_DETAIL_BACKFILL_PER_SYNC;
            int cap = Math.min(backfillLimit, missingJdQueue.size());
            for (int i = 0; i < cap; i++) {
                session.check();
                GenericBackfillCandidate candidate = missingJdQueue.get(i);
                if (!reserveFavoriteDetailAttempt(platform, today, dailyLimit, () -> store.reserveDetailAttempt(dailyLimit))) {
                    stoppedByBudget = true;
                    break;
                }
                StoredFavoriteRow row = candidate.row();
                PlatformCommFetcher.FetchedJobDetail detail = commFetcher.fetchSingleJobDetail(
                        platform, candidate.item().jobUrl(), row.externalKey());
                session.check();
                if (detail != null && (PlatformCommFetcher.STATUS_NOT_LOGGED_IN.equals(detail.status())
                        || PlatformCommFetcher.STATUS_RISK_PAUSED.equals(detail.status()))) {
                    stoppedByAuthOrRisk = true;
                    break;
                }
                if (detail != null && (PlatformCommFetcher.STATUS_BROWSER_BUSY.equals(detail.status())
                        || PlatformCommFetcher.STATUS_QUOTA_EXHAUSTED.equals(detail.status()))) {
                    break;
                }
                String detailKey = detail != null ? store.normalizeKey(detail.externalJobKey()) : null;
                boolean sameJob = PlaywrightPlatformCommFetcher.isMatchingPlatformDetailKey(platform, row.externalKey(), detailKey);
                if (detail != null && PlatformCommFetcher.STATUS_CLOSED.equals(detail.status())
                        && (detailKey == null || sameJob)) {
                    store.markClosed(row.rowId());
                    store.touchDetailAttempted(row.rowId());
                    detailsClosedInStage2++;
                    closedSkipped++;
                } else if (detail != null && sameJob && PlatformCommFetcher.STATUS_SUCCESS.equals(detail.status())
                        && trimNullable(detail.jobDescription()) != null) {
                    ScoringWriteLock.executeInWriteTransaction(transactionManager, this::primeWriteLock, () -> {
                        store.fillMissingDetail(row.rowId(), detail);
                        store.reopen(row.rowId());
                        return null;
                    });
                    detailsBackfilled++;
                    touchedRowIds.add(row.rowId());
                } else {
                    store.touchDetailAttempted(row.rowId());
                    detailsFailed++;
                }
            }
        }

        int scoredCount = 0;
        if (!touchedRowIds.isEmpty() && preScreenScoringService != null && preferenceProfileService != null) {
            try {
                ScoringModels.PreferenceProfileDto activeProfile = preferenceProfileService.getOrCreateActiveProfile();
                for (Long rowId : touchedRowIds) {
                    scoredCount += preScreenScoringService.rescoreJob(platform, rowId, activeProfile);
                }
            } catch (Exception e) {
                log.debug("{} 收藏同步后触发本地规则初筛失败（忽略）: {}", platform, e.getMessage());
            }
        }

        int remainingMissing = Math.max(0, missingJdQueue.size() - detailsBackfilled - detailsClosedInStage2);
        StringBuilder msg = new StringBuilder();
        if (truncated) {
            msg.append("已同步最近 ").append(items.size()).append(" 条收藏，平台仍有更多收藏未继续翻页");
        } else {
            msg.append("已同步 ").append(items.size()).append(" 条平台收藏");
        }
        msg.append("（新入库 ").append(newlyInserted).append(" 条，老岗打标 ").append(existingMarked)
                .append(" 条，补抓 JD ").append(detailsBackfilled).append(" 条");
        if (closedSkipped > 0) {
            msg.append("，其中 ").append(closedSkipped).append(" 条原岗已停招/关闭已跳过补抓");
        }
        msg.append("）");
        if (stoppedByAuthOrRisk) {
            msg.append("；补抓途中遇到登录失效或安全验证已提前停止");
        } else if (stoppedByBudget) {
            msg.append("；今日详情配额与收藏保底额度均已用完，其余 ").append(remainingMissing).append(" 条可在明日同步收藏或点开单个岗位按需拉取");
        } else if (!CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()
                && missingJdQueue.size() > FAVORITE_MAX_DETAIL_BACKFILL_PER_SYNC && remainingMissing > 0) {
            msg.append("；为保护账号单次最多补抓 ").append(FAVORITE_MAX_DETAIL_BACKFILL_PER_SYNC)
                    .append(" 条，其余 ").append(remainingMissing).append(" 条已入库列表，可再次同步收藏继续补抓或点开岗位自动补拉");
        } else if (remainingMissing > 0) {
            msg.append("；其余 ").append(remainingMissing).append(" 条暂未读到完整 JD，可打开原岗位链接查看");
        }

        int remainingDeferred = Math.max(0, missingJdQueue.size() - detailsBackfilled - detailsClosedInStage2 - detailsFailed);
        recordFavoriteSyncSummaryDiag(
                platform, items.size(), missingJdQueue.size(),
                detailsBackfilled, closedSkipped, detailsFailed, remainingDeferred);

        return new FavoriteSyncResponse(
                true, platform, STATUS_SUCCESS, msg.toString(),
                items.size(), newlyInserted, existingMarked, detailsBackfilled, remainingMissing, scoredCount
        );
    }

    private void recordFavoriteSyncSummaryDiag(
            String platform, int totalFetched, int missingCount,
            int backfilled, int closedSkipped, int failedCount, int remainingDeferred
    ) {
        if (diagnosticsService == null || !diagnosticsService.isEnabled()) return;
        try {
            String diagPlatform = ScoringModels.PLATFORM_JOB51.equals(platform) ? "51job" : platform;
            Map<String, Object> meta = new LinkedHashMap<>();
            meta.put("total", totalFetched);
            meta.put("processed", missingCount);
            meta.put("success", backfilled);
            meta.put("skipped", closedSkipped);
            meta.put("failed", Math.max(0, failedCount));
            meta.put("remaining", Math.max(0, remainingDeferred));
            diagnosticsService.record(
                    diagPlatform,
                    com.zeqi.application.diagnostics.BrowserDiagnosticsService.CAT_COMM_SYNC_DIAG,
                    "INFO",
                    "FAVORITE_SYNC_SUMMARY",
                    diagPlatform + " 收藏同步汇总（收藏=" + totalFetched + "，待补=" + missingCount
                            + "，补齐=" + backfilled + "，失败=" + Math.max(0, failedCount)
                            + "，待后续=" + Math.max(0, remainingDeferred) + "）",
                    meta
            );
        } catch (Exception ignored) {
        }
    }

    /**
     * 为收藏同步预留详情补抓额度：
     * - 若用户显式将每日详情上限设得极低（&lt; 20，如 0 或 1），严格尊重用户的低配额限制，不绕过上限；
     * - 正常档位（保守 100 / 均衡 150 / 深度 240 等）优先消耗常规每日详情桶，耗尽后自动回退至每平台每日独立保底额度
     *   （{@link #FAVORITE_DAILY_RESERVED_DETAIL_QUOTA}，且不超过 {@code dailyLimit}），并持久化到 SQLite（重启不清零）。
     */
    public boolean reserveFavoriteDetailAttempt(
            String platform,
            LocalDate day,
            int dailyLimit,
            BooleanSupplier primaryBudgetReserver
    ) {
        if (dailyLimit <= 0 && !CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()) {
            return false;
        }
        if (primaryBudgetReserver != null && primaryBudgetReserver.getAsBoolean()) {
            return true;
        }
        if (CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled()) {
            return true;
        }
        if (dailyLimit < 20) {
            return false;
        }
        int effectiveReservedQuota = Math.min(FAVORITE_DAILY_RESERVED_DETAIL_QUOTA, dailyLimit);
        LocalDate effectiveDay = day != null ? day : LocalDate.now();
        String normPlatform = ScoringModels.normalizePlatform(platform);
        if (dataSource != null) {
            String dbKey = "fav_reserved:" + normPlatform + ":" + effectiveDay;
            ScoringWriteLock.LOCK.lock();
            try {
                int updated = new JdbcTemplate(dataSource).update("""
                        INSERT INTO boss_detail_budget (day, attempts) VALUES (?, 1)
                        ON CONFLICT(day) DO UPDATE SET attempts = attempts + 1 WHERE attempts < ?
                        """, dbKey, effectiveReservedQuota);
                return updated == 1;
            } catch (Exception ex) {
                log.warn("持久化收藏保底额度失败，为保护账号安全本次跳过扣减: platform={}, err={}", normPlatform, ex.getMessage());
                return false;
            } finally {
                ScoringWriteLock.LOCK.unlock();
            }
        }
        String daySuffix = ":" + effectiveDay;
        String key = normPlatform + daySuffix;
        favoriteReservedBudgetByDay.keySet().removeIf(existing -> !existing.endsWith(daySuffix));
        AtomicInteger counter = favoriteReservedBudgetByDay.computeIfAbsent(key, ignored -> new AtomicInteger(0));
        while (true) {
            int cur = counter.get();
            if (cur >= effectiveReservedQuota) {
                return false;
            }
            if (counter.compareAndSet(cur, cur + 1)) {
                return true;
            }
        }
    }

    /**
     * 供打开缺 JD 收藏岗抽屉时的自动只读补拉校验并扣减每日/收藏保底配额（全平台统一入口）。
     */
    public boolean reserveDetailAttemptForAutoFavoriteJd(String rawPlatform) {
        String platform = ScoringModels.normalizePlatform(rawPlatform);
        LocalDate today = LocalDate.now();
        if (ScoringModels.PLATFORM_BOSS.equals(platform)) {
            if (bossService == null) return false;
            BossConfigEntity cfg = bossService.getFirstConfig();
            int dailyLimit = CollectionLimitPolicy.clampDailyDetailLimit(
                    cfg != null ? cfg.getMonitorDailyDetailLimit() : null, false);
            return reserveFavoriteDetailAttempt(platform, today, dailyLimit,
                    () -> bossService.reserveDetailAttempt(today, dailyLimit));
        }
        NonBossFavoriteStore store = buildNonBossFavoriteStore(platform);
        if (store == null || !store.isReady()) return false;
        int dailyLimit = store.resolveDailyDetailLimit();
        return reserveFavoriteDetailAttempt(platform, today, dailyLimit,
                () -> store.reserveDetailAttempt(dailyLimit));
    }

    private FavoriteListChanges applyFavoriteSnapshot(String platform, NonBossFavoriteStore store,
            List<PlatformFavoriteItem> items, String defaultTrackJson, boolean canRemove) {
        List<StoredFavoriteRow> storedRows = store.loadAll();
        Map<String, StoredFavoriteRow> byKey = new HashMap<>();
        for (StoredFavoriteRow row : storedRows) {
            if (row.rowId() != null && row.externalKey() != null) {
                byKey.putIfAbsent(row.externalKey(), row);
            }
        }
        List<GenericBackfillCandidate> detailQueue = new ArrayList<>();
        Set<Long> touchedRowIds = new LinkedHashSet<>();
        Set<Long> matchedIds = new HashSet<>();
        Set<Long> ambiguousIds = new HashSet<>();
        int newlyInserted = 0;
        int existingMarked = 0;
        int closedSkipped = 0;
        for (PlatformFavoriteItem item : items) {
            if (item == null) continue;
            String key = store.normalizeKey(item.externalJobKey());
            if (key == null) continue;
            StoredFavoriteRow row = byKey.get(key);
            if (row == null && ScoringModels.PLATFORM_LIEPIN.equals(platform)) {
                List<StoredFavoriteRow> aliases = LiepinJobKey.aliasesOf(Long.parseLong(key)).stream()
                        .map(id -> byKey.get(id.toString())).filter(Objects::nonNull).toList();
                if (aliases.size() > 1) {
                    // 无法唯一归属的别名保留原标记，防止错入库或误取消。
                    aliases.forEach(alias -> ambiguousIds.add(alias.rowId()));
                    continue;
                }
                if (!aliases.isEmpty()) row = aliases.getFirst();
            }
            if (row == null) {
                Long rowId = store.insertFavoriteJob(item, key, defaultTrackJson);
                if (rowId == null) continue;
                row = new StoredFavoriteRow(rowId, key, true, item.platformClosed(), false, null);
                byKey.put(key, row);
                matchedIds.add(rowId);
                touchedRowIds.add(rowId);
                newlyInserted++;
            } else {
                if (!matchedIds.add(row.rowId())) continue;
                store.markFavorite(row.rowId(), true, item.favoritedAt());
                store.refreshExistingFavoriteMeta(row.rowId(), item);
                if (ScoringModels.PLATFORM_GXRC.equals(platform) && item.delivered() && gxrcService != null) {
                    gxrcService.backfillHistoricalDelivery(row.rowId(), null, GxrcService.PRECISION_UNKNOWN);
                }
                existingMarked++;
            }
            if (item.platformClosed()) {
                if (!row.closed()) store.markClosed(row.rowId());
                closedSkipped++;
                continue;
            }
            if (row.closed() && item.platformActiveConfirmed()) {
                store.reopen(row.rowId());
                touchedRowIds.add(row.rowId());
            }
            if (!row.hasJd()) {
                detailQueue.add(new GenericBackfillCandidate(row, item));
            } else if (row.closed() && !item.platformActiveConfirmed()) {
                closedSkipped++;
            }
        }
        if (canRemove) {
            for (StoredFavoriteRow row : storedRows) {
                if (row.rowId() != null && row.favorite() && !matchedIds.contains(row.rowId())
                        && !ambiguousIds.contains(row.rowId())) {
                    store.markFavorite(row.rowId(), false);
                }
            }
        }
        return new FavoriteListChanges(detailQueue, touchedRowIds, newlyInserted, existingMarked, closedSkipped);
    }

    private NonBossFavoriteStore buildNonBossFavoriteStore(String platform) {
        return switch (platform) {
            case ScoringModels.PLATFORM_ZHILIAN -> new NonBossFavoriteStore() {
                @Override public boolean isReady() { return zhilianService != null; }
                @Override public List<StoredFavoriteRow> loadAll() {
                    return zhilianService.listAllZhilianJobs().stream()
                            .filter(Objects::nonNull)
                            .map(r -> new StoredFavoriteRow(
                                    r.getId(),
                                    trimNullable(r.getJobId()),
                                    Integer.valueOf(1).equals(r.getIsPlatformFavorite()),
                                    BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(r.getObservationStatus()),
                                    r.getJobDescription() != null && !r.getJobDescription().isBlank(),
                                    r.getLastDetailFetchedAt()
                            )).toList();
                }
                @Override public String normalizeKey(String rawKey) { return trimNullable(rawKey); }
                @Override public Long insertFavoriteJob(PlatformFavoriteItem item, String key, String defaultTrackJson) {
                    ZhilianJobDataEntity e = new ZhilianJobDataEntity();
                    e.setJobId(key);
                    e.setJobTitle(firstNonBlank(item.jobName(), "智联收藏岗位"));
                    e.setCompanyName(firstNonBlank(item.companyName(), "未知公司"));
                    e.setSalary(trimNullable(item.salary()));
                    e.setLocation(trimNullable(item.location()));
                    e.setExperience(trimNullable(item.experience()));
                    e.setDegree(trimNullable(item.degree()));
                    e.setIndustry(trimNullable(item.industry()));
                    e.setCompanyScale(trimNullable(item.companyScale()));
                    e.setFinancingStage(trimNullable(item.financingStage()));
                    e.setHrName(trimNullable(item.hrName()));
                    e.setHrTitle(trimNullable(item.hrPosition()));
                    e.setHrActiveStatus(trimNullable(item.hrActiveStatus()));
                    e.setJobLabels(trimNullable(item.jobLabels()));
                    String validZhilianUrl = ZhilianJobKey.extractDetailNumberFromUrl(item.jobUrl()) != null
                            ? item.jobUrl().trim() : null;
                    e.setJobLink(trimNullable(firstNonBlank(validZhilianUrl, ZhilianJobKey.canonicalDetailUrl(key))));
                    e.setDeliveryStatus("未投递");
                    if (item.platformClosed()) {
                        e.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
                        e.setRecruitmentStatus("已关闭");
                        e.setClosedAt(LocalDateTime.now());
                    } else {
                        e.setObservationStatus(BossService.OBS_ACTIVE);
                    }
                    e.setTrackIdsJson(defaultTrackJson);
                    e.setSourceType(CanonicalJob.SOURCE_PLATFORM_FAVORITE);
                    e.setIsPlatformFavorite(1);
                    zhilianService.insertZhilianJob(e);
                    return e.getId();
                }
                @Override public void markFavorite(Long rowId, boolean fav) { zhilianService.markZhilianJobFavorite(rowId, fav); }
                @Override public void markClosed(Long rowId) { zhilianService.markZhilianJobClosedWithoutTouchingUpdatedAt(rowId); }
                @Override public void reopen(Long rowId) { zhilianService.reopenZhilianJobWithoutTouchingUpdatedAt(rowId); }
                @Override public void touchDetailAttempted(Long rowId) { zhilianService.touchDetailAttempted(rowId); }
                @Override public void fillMissingDetail(Long rowId, PlatformCommFetcher.FetchedJobDetail d) {
                    zhilianService.fillMissingFavoriteJobDetail(rowId, d);
                }
                @Override public int resolveDailyDetailLimit() {
                    ZhilianConfigEntity cfg = zhilianService.getFirstConfig();
                    return CollectionLimitPolicy.clampDailyDetailLimit(cfg != null ? cfg.getMonitorDailyDetailLimit() : null, true);
                }
                @Override public boolean reserveDetailAttempt(int dailyLimit) {
                    return zhilianService.reserveDetailAttempt(dailyLimit);
                }
            };
            case ScoringModels.PLATFORM_LIEPIN -> new NonBossFavoriteStore() {
                @Override public boolean isReady() { return liepinService != null; }
                @Override public List<StoredFavoriteRow> loadAll() {
                    return liepinService.listAllLiepinJobs().stream()
                            .filter(r -> r != null && r.getJobId() != null)
                            .map(r -> new StoredFavoriteRow(
                                    r.getJobId(),
                                    String.valueOf(r.getJobId()),
                                    Integer.valueOf(1).equals(r.getIsPlatformFavorite()),
                                    BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(r.getObservationStatus()),
                                    r.getJobDescription() != null && !r.getJobDescription().isBlank(),
                                    r.getLastDetailFetchedAt()
                            )).toList();
                }
                @Override public String normalizeKey(String rawKey) {
                    Long id = parsePositiveLong(rawKey);
                    return id != null ? String.valueOf(id) : null;
                }
                @Override public Long insertFavoriteJob(PlatformFavoriteItem item, String key, String defaultTrackJson) {
                    Long jobId = parsePositiveLong(key);
                    if (jobId == null) return null;
                    LiepinEntity e = new LiepinEntity();
                    e.setJobId(jobId);
                    e.setJobTitle(firstNonBlank(item.jobName(), "猎聘收藏岗位"));
                    e.setCompName(firstNonBlank(item.companyName(), "未知公司"));
                    e.setJobSalaryText(trimNullable(item.salary()));
                    e.setJobArea(trimNullable(item.location()));
                    e.setJobExpReq(trimNullable(item.experience()));
                    e.setJobEduReq(trimNullable(item.degree()));
                    e.setCompIndustry(trimNullable(item.industry()));
                    e.setCompScale(trimNullable(item.companyScale()));
                    e.setFinancingStage(trimNullable(item.financingStage()));
                    e.setHrName(trimNullable(item.hrName()));
                    e.setHrTitle(trimNullable(item.hrPosition()));
                    e.setHrActiveStatus(trimNullable(item.hrActiveStatus()));
                    e.setJobLabels(trimNullable(item.jobLabels()));
                    e.setJobLink(firstNonBlank(item.jobUrl(), "https://www.liepin.com/job/" + jobId + ".shtml"));
                    e.setDelivered(0);
                    e.setDeliveryStatus("未投递");
                    if (item.platformClosed()) {
                        e.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
                        e.setRecruitmentStatus("已关闭");
                        e.setClosedAt(LocalDateTime.now());
                    } else {
                        e.setObservationStatus(BossService.OBS_ACTIVE);
                    }
                    e.setTrackIdsJson(defaultTrackJson);
                    e.setSourceType(CanonicalJob.SOURCE_PLATFORM_FAVORITE);
                    e.setIsPlatformFavorite(1);
                    liepinService.insertLiepinJob(e);
                    return jobId;
                }
                @Override public void markFavorite(Long rowId, boolean fav) { liepinService.markLiepinJobFavorite(rowId, fav); }
                @Override public void markClosed(Long rowId) { liepinService.markLiepinJobClosedWithoutTouchingUpdatedAt(rowId); }
                @Override public void reopen(Long rowId) { liepinService.reopenLiepinJobWithoutTouchingUpdatedAt(rowId); }
                @Override public void touchDetailAttempted(Long rowId) { liepinService.touchDetailAttempted(rowId); }
                @Override public void fillMissingDetail(Long rowId, PlatformCommFetcher.FetchedJobDetail d) {
                    liepinService.fillMissingFavoriteJobDetail(rowId, d);
                }
                @Override public int resolveDailyDetailLimit() {
                    LiepinConfigEntity cfg = liepinService.getFirstConfig();
                    return CollectionLimitPolicy.clampDailyDetailLimit(cfg != null ? cfg.getMonitorDailyDetailLimit() : null, true);
                }
                @Override public boolean reserveDetailAttempt(int dailyLimit) {
                    return liepinService.reserveDetailAttempt(dailyLimit);
                }
            };
            case ScoringModels.PLATFORM_JOB51 -> new NonBossFavoriteStore() {
                @Override public boolean isReady() { return job51Service != null; }
                @Override public List<StoredFavoriteRow> loadAll() {
                    return job51Service.listAllJob51Jobs().stream()
                            .filter(r -> r != null && r.getJobId() != null)
                            .map(r -> new StoredFavoriteRow(
                                    r.getJobId(),
                                    String.valueOf(r.getJobId()),
                                    Integer.valueOf(1).equals(r.getIsPlatformFavorite()),
                                    BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(r.getObservationStatus()),
                                    r.getJobDescription() != null && !r.getJobDescription().isBlank(),
                                    r.getLastDetailFetchedAt()
                            )).toList();
                }
                @Override public String normalizeKey(String rawKey) {
                    Long id = parsePositiveLong(rawKey);
                    return id != null ? String.valueOf(id) : null;
                }
                @Override public Long insertFavoriteJob(PlatformFavoriteItem item, String key, String defaultTrackJson) {
                    Long jobId = parsePositiveLong(key);
                    if (jobId == null) return null;
                    Job51Entity e = new Job51Entity();
                    e.setJobId(jobId);
                    e.setJobTitle(firstNonBlank(item.jobName(), "51job收藏岗位"));
                    e.setCompName(firstNonBlank(item.companyName(), "未知公司"));
                    e.setJobSalaryText(trimNullable(item.salary()));
                    e.setJobArea(trimNullable(item.location()));
                    e.setJobExpReq(trimNullable(item.experience()));
                    e.setJobEduReq(trimNullable(item.degree()));
                    e.setCompIndustry(trimNullable(item.industry()));
                    e.setCompScale(trimNullable(item.companyScale()));
                    e.setFinancingStage(trimNullable(item.financingStage()));
                    e.setHrName(trimNullable(item.hrName()));
                    e.setHrTitle(trimNullable(item.hrPosition()));
                    e.setHrActiveStatus(trimNullable(item.hrActiveStatus()));
                    e.setJobLabels(trimNullable(item.jobLabels()));
                    e.setJobLink(com.zeqi.worker.job51.Job51.normalizeJobLink(item.jobUrl(), jobId));
                    e.setDelivered(0);
                    e.setDeliveryStatus("未投递");
                    if (item.platformClosed()) {
                        e.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
                        e.setRecruitmentStatus("已关闭");
                        e.setClosedAt(LocalDateTime.now());
                    } else {
                        e.setObservationStatus(BossService.OBS_ACTIVE);
                    }
                    e.setTrackIdsJson(defaultTrackJson);
                    e.setSourceType(CanonicalJob.SOURCE_PLATFORM_FAVORITE);
                    e.setIsPlatformFavorite(1);
                    job51Service.insertJob51Job(e);
                    return jobId;
                }
                @Override public void markFavorite(Long rowId, boolean fav) { job51Service.markJob51JobFavorite(rowId, fav); }
                @Override public void refreshExistingFavoriteMeta(Long rowId, PlatformFavoriteItem item) {
                    if (item != null) job51Service.repairJobLinkIfBetter(rowId, item.jobUrl());
                }
                @Override public void markClosed(Long rowId) { job51Service.markJob51JobClosedWithoutTouchingUpdatedAt(rowId); }
                @Override public void reopen(Long rowId) { job51Service.reopenJob51JobWithoutTouchingUpdatedAt(rowId); }
                @Override public void touchDetailAttempted(Long rowId) { job51Service.touchDetailAttempted(rowId); }
                @Override public void fillMissingDetail(Long rowId, PlatformCommFetcher.FetchedJobDetail d) {
                    job51Service.fillMissingFavoriteJobDetail(rowId, d);
                }
                @Override public int resolveDailyDetailLimit() {
                    Job51ConfigEntity cfg = job51Service.getFirstConfig();
                    return CollectionLimitPolicy.clampDailyDetailLimit(cfg != null ? cfg.getMonitorDailyDetailLimit() : null, true);
                }
                @Override public boolean reserveDetailAttempt(int dailyLimit) {
                    return job51Service.reserveDetailAttempt(dailyLimit);
                }
            };
            case ScoringModels.PLATFORM_WPIN -> new NonBossFavoriteStore() {
                @Override public boolean isReady() { return wpinService != null; }
                @Override public List<StoredFavoriteRow> loadAll() {
                    return wpinService.listAllJobs().stream()
                            .filter(r -> r != null && r.getId() != null && r.getExternalJobId() != null && !r.getExternalJobId().isBlank())
                            .map(r -> new StoredFavoriteRow(
                                    r.getId(),
                                    r.getExternalJobId().trim(),
                                    Integer.valueOf(1).equals(r.getIsPlatformFavorite()),
                                    BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(r.getObservationStatus())
                                            || BossService.isClosedRecruitmentStatus(r.getRecruitmentStatus()),
                                    r.getJobDescription() != null && !r.getJobDescription().isBlank(),
                                    r.getLastDetailFetchedAt()
                            )).toList();
                }
                @Override public String normalizeKey(String rawKey) {
                    if (rawKey == null) return null;
                    String cleaned = rawKey.trim().replaceFirst("^wpin:", "");
                    return cleaned.matches("\\d{1,18}") ? cleaned : null;
                }
                @Override public Long insertFavoriteJob(PlatformFavoriteItem item, String key, String defaultTrackJson) {
                    WpinJobEntity e = new WpinJobEntity();
                    e.setExternalJobId(key);
                    e.setJobKey("wpin:" + key);
                    e.setJobName(firstNonBlank(item.jobName(), "外聘网收藏岗位"));
                    e.setCompanyName(firstNonBlank(item.companyName(), "未知公司"));
                    e.setSalary(trimNullable(item.salary()));
                    e.setLocation(trimNullable(item.location()));
                    e.setExperience(trimNullable(item.experience()));
                    e.setDegree(trimNullable(item.degree()));
                    e.setIndustry(trimNullable(item.industry()));
                    e.setCompanyScale(trimNullable(item.companyScale()));
                    e.setHrActiveStatus(trimNullable(item.hrActiveStatus()));
                    e.setJobLabels(trimNullable(item.jobLabels()));
                    e.setSourceUrl(firstNonBlank(item.jobUrl(), "https://www.wpinjobs.com/jobs/jobs-show-" + key + "-.htm"));
                    e.setDeliveryStatus("未投递");
                    if (item.platformClosed()) {
                        e.setObservationStatus(BossService.OBS_CLOSED_CONFIRMED);
                        e.setRecruitmentStatus("已关闭");
                        e.setClosedAt(LocalDateTime.now());
                    } else {
                        e.setObservationStatus(BossService.OBS_ACTIVE);
                    }
                    e.setSourceType(CanonicalJob.SOURCE_PLATFORM_FAVORITE);
                    e.setIsPlatformFavorite(1);
                    List<Long> trackIds = JobTrackService.parseTrackIds(defaultTrackJson);
                    var outcome = wpinService.upsertJob(e, false, trackIds, null);
                    return outcome.entity() != null ? outcome.entity().getId() : null;
                }
                @Override public void markFavorite(Long rowId, boolean fav) { wpinService.markJobFavorite(rowId, fav); }
                @Override public void markClosed(Long rowId) { wpinService.markJobClosedWithoutTouchingUpdatedAt(rowId); }
                @Override public void reopen(Long rowId) { wpinService.reopenJobWithoutTouchingUpdatedAt(rowId); }
                @Override public void touchDetailAttempted(Long rowId) { wpinService.touchDetailAttempted(rowId); }
                @Override public void fillMissingDetail(Long rowId, PlatformCommFetcher.FetchedJobDetail d) {
                    wpinService.fillMissingFavoriteJobDetail(rowId, d);
                }
                @Override public int resolveDailyDetailLimit() {
                    WpinConfigDto cfg = wpinService.getConfig();
                    return cfg.getDailyDetailBudget();
                }
                @Override public boolean reserveDetailAttempt(int dailyLimit) {
                    return wpinService.reserveDetailAttempt(dailyLimit);
                }
            };
            case ScoringModels.PLATFORM_GXRC -> new NonBossFavoriteStore() {
                @Override public boolean isReady() { return gxrcService != null; }
                @Override public List<StoredFavoriteRow> loadAll() {
                    return gxrcService.listAllJobs().stream()
                            .filter(r -> r != null && r.getId() != null)
                            .map(r -> {
                                String hex = GxrcJobKey.extractGuidHex(firstNonBlank(r.getJobKey(), r.getExternalJobId()));
                                return new StoredFavoriteRow(
                                        r.getId(),
                                        hex != null ? GxrcJobKey.PREFIX + hex : null,
                                        Integer.valueOf(1).equals(r.getIsPlatformFavorite()),
                                        BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(r.getObservationStatus())
                                                || BossService.isClosedRecruitmentStatus(r.getRecruitmentStatus()),
                                        Integer.valueOf(1).equals(r.getJdComplete())
                                                && r.getJobDescription() != null && !r.getJobDescription().isBlank(),
                                        r.getLastDetailFetchedAt()
                                );
                            })
                            .filter(r -> r.externalKey() != null)
                            .toList();
                }
                @Override public String normalizeKey(String rawKey) {
                    return GxrcJobKey.normalize(rawKey);
                }
                @Override public Long insertFavoriteJob(PlatformFavoriteItem item, String key, String defaultTrackJson) {
                    String guidHex = GxrcJobKey.extractGuidHex(key);
                    if (guidHex == null) return null;
                    GxrcJobEntity e = new GxrcJobEntity();
                    e.setExternalJobId(guidHex);
                    e.setJobKey(GxrcJobKey.PREFIX + guidHex);
                    e.setEnterpriseGuid(GxrcJobKey.extractGuidHex(item.encryptUserId()));
                    e.setJobName(firstNonBlank(item.jobName(), "广西人才网收藏岗位"));
                    e.setCompanyName(firstNonBlank(item.companyName(), "未知公司"));
                    e.setSalary(trimNullable(item.salary()));
                    e.setLocation(trimNullable(item.location()));
                    e.setExperience(trimNullable(item.experience()));
                    e.setDegree(trimNullable(item.degree()));
                    e.setIndustry(trimNullable(item.industry()));
                    e.setCompanyScale(trimNullable(item.companyScale()));
                    e.setCompanyNature(trimNullable(item.financingStage()));
                    e.setJobLabels(trimNullable(item.jobLabels()));
                    e.setSourceUrl(GxrcJobKey.canonicalDetailUrl(guidHex));
                    e.setDeliveryStatus(item.delivered() ? "已投递" : "未投递");
                    if (item.delivered()) {
                        e.setDeliveredAtUnknown(1);
                        e.setDeliveredAtPrecision(GxrcService.PRECISION_UNKNOWN);
                    }
                    e.setObservationStatus(BossService.OBS_ACTIVE);
                    e.setSourceType(CanonicalJob.SOURCE_PLATFORM_FAVORITE);
                    e.setIsPlatformFavorite(1);
                    e.setPlatformFavoritedAt(trimNullable(item.favoritedAt()));
                    List<Long> trackIds = JobTrackService.parseTrackIds(defaultTrackJson);
                    var outcome = gxrcService.upsertJob(e, false, trackIds, null);
                    return outcome != null && outcome.entity() != null ? outcome.entity().getId() : null;
                }
                @Override public void markFavorite(Long rowId, boolean fav) { gxrcService.markJobFavorite(rowId, fav); }
                @Override public void markFavorite(Long rowId, boolean fav, String favoritedAt) {
                    gxrcService.markJobFavorite(rowId, fav, favoritedAt);
                }
                @Override public void markClosed(Long rowId) { gxrcService.markJobClosedWithoutTouchingUpdatedAt(rowId); }
                @Override public void reopen(Long rowId) { gxrcService.reopenJobWithoutTouchingUpdatedAt(rowId); }
                @Override public void touchDetailAttempted(Long rowId) { gxrcService.touchDetailAttempted(rowId); }
                @Override public void fillMissingDetail(Long rowId, PlatformCommFetcher.FetchedJobDetail d) {
                    gxrcService.fillMissingFavoriteJobDetail(rowId, d);
                }
                @Override public int resolveDailyDetailLimit() {
                    GxrcConfigDto cfg = gxrcService.getConfig();
                    return cfg.getDailyDetailBudget();
                }
                @Override public boolean reserveDetailAttempt(int dailyLimit) {
                    return gxrcService.reserveDetailAttempt(dailyLimit);
                }
            };
            default -> null;
        };
    }

    private int reassignPlatformExpectationJobsTrack(String platform, String expectId, Long oldTrackId, Long newTrackId) {
        return switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> bossService != null
                    ? bossService.reassignExpectationJobsTrack(expectId, oldTrackId, newTrackId) : 0;
            case ScoringModels.PLATFORM_ZHILIAN -> zhilianService != null
                    ? zhilianService.reassignExpectationJobsTrack(expectId, oldTrackId, newTrackId) : 0;
            case ScoringModels.PLATFORM_LIEPIN -> liepinService != null
                    ? liepinService.reassignExpectationJobsTrack(expectId, oldTrackId, newTrackId) : 0;
            case ScoringModels.PLATFORM_JOB51 -> job51Service != null
                    ? job51Service.reassignExpectationJobsTrack(expectId, oldTrackId, newTrackId) : 0;
            case ScoringModels.PLATFORM_WPIN -> wpinService != null
                    ? wpinService.reassignExpectationJobsTrack(expectId, oldTrackId, newTrackId) : 0;
            case ScoringModels.PLATFORM_GXRC -> gxrcService != null
                    ? gxrcService.reassignExpectationJobsTrack(expectId, oldTrackId, newTrackId) : 0;
            default -> 0;
        };
    }

    private void promoteExpectationSourceId(String platform, String derivedId, String platformId) {
        switch (platform) {
            case ScoringModels.PLATFORM_ZHILIAN -> {
                if (zhilianService != null) zhilianService.replaceExpectationSourceId(derivedId, platformId);
            }
            case ScoringModels.PLATFORM_LIEPIN -> {
                if (liepinService != null) liepinService.replaceExpectationSourceId(derivedId, platformId);
            }
            case ScoringModels.PLATFORM_JOB51 -> {
                if (job51Service != null) job51Service.replaceExpectationSourceId(derivedId, platformId);
            }
            case ScoringModels.PLATFORM_WPIN -> {
                if (wpinService != null) wpinService.replaceExpectationSourceId(derivedId, platformId);
            }
            case ScoringModels.PLATFORM_GXRC -> {
                if (gxrcService != null) gxrcService.replaceExpectationSourceId(derivedId, platformId);
            }
            default -> {}
        }
    }

    private static Long parsePositiveLong(String raw) {
        if (raw == null) return null;
        String trimmed = raw.trim();
        if (trimmed.isEmpty() || !trimmed.matches("\\d{1,18}")) return null;
        try {
            long v = Long.parseLong(trimmed);
            return v > 0 ? v : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    // ==================== 内部辅助 ====================

    private ExpectationOverviewResponse buildOverview(String platform, boolean autoEnabledNow, String overrideMsg) {
        return buildOverview(platform, autoEnabledNow, overrideMsg, false);
    }

    private ExpectationOverviewResponse buildOverview(String platform, boolean autoEnabledNow, String overrideMsg, boolean skipped) {
        List<PlatformExpectationBindingEntity> rows = bindingMapper.selectList(
                new QueryWrapper<PlatformExpectationBindingEntity>()
                        .eq("platform", platform)
                        .orderByAsc("removed_on_platform")
                        .orderByAsc("id")
        );
        List<JobTrackEntity> tracks = loadTracks();
        Map<Long, JobTrackEntity> trackMap = toTrackMap(tracks);
        List<ExpectationBindingDto> dtos = new ArrayList<>();
        if (rows != null) {
            for (PlatformExpectationBindingEntity row : rows) {
                dtos.add(toDto(row, trackMap, tracks));
            }
        }
        PlatformExpectationSyncStateEntity state = syncStateMapper.selectById(platform);
        ExpectationSyncStateDto stateDto = state == null ? null : new ExpectationSyncStateDto(
                state.getPlatform(),
                state.getLastSyncedAt() != null ? state.getLastSyncedAt().format(DT_FMT) : null,
                state.getLastStatus(),
                state.getLastMessage(),
                state.getDetectedCount() != null ? state.getDetectedCount() : 0,
                Integer.valueOf(1).equals(state.getAutoEnabledOnce())
        );

        boolean[] flags = readPlatformSourceFlags(platform);
        String msg = overrideMsg != null ? overrideMsg : (stateDto != null ? stateDto.lastMessage() : null);
        return new ExpectationOverviewResponse(
                platform,
                supportsExpectationDetection(platform),
                flags[0],
                flags[1],
                autoEnabledNow,
                stateDto,
                dtos,
                msg,
                skipped
        );
    }

    private ExpectationBindingDto toDto(
            PlatformExpectationBindingEntity row,
            Map<Long, JobTrackEntity> trackMap,
            List<JobTrackEntity> allTracks
    ) {
        JobTrackEntity bound = row.getTrackId() != null ? trackMap.get(row.getTrackId()) : null;
        JobTrackEntity suggested = bound == null ? suggestTrack(row, allTracks) : null;
        return new ExpectationBindingDto(
                row.getId(),
                row.getPlatform(),
                row.getExpectId(),
                row.getExpectLabel(),
                row.getPositionName(),
                row.getPositionCode(),
                row.getCityName(),
                row.getCityCode(),
                row.getSalaryDesc(),
                row.getSalaryMinK(),
                row.getSalaryMaxK(),
                bound != null ? bound.getId() : null,
                bound != null ? bound.getName() : null,
                suggested != null ? suggested.getId() : null,
                suggested != null ? suggested.getName() : null,
                Integer.valueOf(1).equals(row.getEnabled()) && !Integer.valueOf(1).equals(row.getRemovedOnPlatform()),
                Integer.valueOf(1).equals(row.getRemovedOnPlatform()),
                Integer.valueOf(1).equals(row.getDismissed()),
                row.getLastDetectedAt() != null ? row.getLastDetectedAt().format(DT_FMT) : null
        );
    }

    /**
     * 按方向名称与城市兼容度查找已有轨道：
     * - 支持跨平台同岗同城合并（如 Boss 与智联均有「运维工程师·南宁」时归入同一轨道）；
     * - 同岗不同城（已有轨道明确设了具体国内城市且非「全国」，而新期望城市不同）绝不误合并，避免第二城岗位被扣跨城低分；
     * - 仅比对轨道名本身，绝不因某轨道搜索词包含泛词而误把全新自选方向塞入旧轨道。
     */
    private JobTrackEntity findTrackMatchingExpectationName(
            DetectedExpectation item,
            String cityName,
            List<JobTrackEntity> tracks,
            Map<Long, String> trackCityCache
    ) {
        if (item == null || tracks == null || tracks.isEmpty()) return null;
        String expCity = normalizeComparableCity(cityName);
        JobTrackEntity fallbackMatch = null;
        for (JobTrackEntity track : tracks) {
            if (!isTrackNameCompatibleWithExpectation(track, item, cityName)) {
                continue;
            }
            if (!isTrackCityCompatibleWithExpectation(track, cityName, trackCityCache)) {
                // 轨道与新期望均指定了明确城市且不同，拒绝合并以免第二城岗位被误判跨城扣分
                continue;
            }
            String trackCity = normalizeComparableCity(resolveTrackHomeCity(track, trackCityCache));
            if (!expCity.isEmpty() && !trackCity.isEmpty() && trackCity.equals(expCity)) {
                return track;
            }
            if (fallbackMatch == null) {
                fallbackMatch = track;
            }
        }
        return fallbackMatch;
    }

    private boolean isTrackCityCompatibleWithExpectation(
            JobTrackEntity track,
            String cityName,
            Map<Long, String> trackCityCache
    ) {
        String expCity = normalizeComparableCity(cityName);
        if (expCity.isEmpty()) return true;
        String trackCity = normalizeComparableCity(resolveTrackHomeCity(track, trackCityCache));
        if (trackCity.isEmpty()) return true;
        return trackCity.equals(expCity);
    }

    private String resolveTrackHomeCity(JobTrackEntity track, Map<Long, String> trackCityCache) {
        if (track == null) return "";
        if (trackCityCache != null && track.getId() != null && trackCityCache.containsKey(track.getId())) {
            return trackCityCache.get(track.getId());
        }
        String resolved = "";
        if (preferenceProfileService != null && track.getProfileId() != null) {
            try {
                ScoringModels.PreferenceProfileDto prof = preferenceProfileService.getProfileById(track.getProfileId());
                if (prof != null && prof.getHomeCity() != null) {
                    resolved = prof.getHomeCity().trim();
                }
            } catch (Exception ignored) {
                // 忽略单条档案读取异常，退回名称匹配
            }
        }
        if (trackCityCache != null && track.getId() != null) {
            trackCityCache.put(track.getId(), resolved);
        }
        return resolved;
    }

    private static String normalizeComparableCity(String rawCity) {
        if (rawCity == null || rawCity.isBlank()) return "";
        String trimmed = rawCity.trim();
        if (PreferenceProfileService.isNationwideCity(trimmed)) return "";
        if (trimmed.endsWith("市") && trimmed.length() > 1) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        return trimmed.toLowerCase(Locale.ROOT);
    }

    private static boolean isTrackNameCompatibleWithExpectation(JobTrackEntity track, DetectedExpectation item, String cityName) {
        if (track == null || item == null) return false;
        String trackName = normalizeMatchText(track.getName());
        String pos = normalizeMatchText(firstNonBlank(item.positionName(), item.expectLabel()));
        if (trackName.isEmpty() || pos.isEmpty()) return false;
        if (trackName.equals(pos)) return true;
        String city = normalizeMatchText(cityName != null ? cityName.replace("市", "") : null);
        if (!city.isEmpty() && trackName.equals(pos + city)) {
            return true;
        }
        return false;
    }

    private JobTrackEntity suggestTrack(PlatformExpectationBindingEntity binding, List<JobTrackEntity> tracks) {
        if (binding == null || tracks == null || tracks.isEmpty()) return null;
        String pos = normalizeMatchText(firstNonBlank(binding.getPositionName(), binding.getExpectLabel()));
        if (pos.isEmpty()) return null;
        JobTrackEntity best = null;
        int bestScore = 0;
        for (JobTrackEntity track : tracks) {
            int score = computeTrackMatchScore(pos, binding.getCityName(), track);
            if (score > bestScore) {
                bestScore = score;
                best = track;
            }
        }
        return bestScore >= 2 ? best : null;
    }

    private int computeTrackMatchScore(String normalizedPos, String cityName, JobTrackEntity track) {
        int score = 0;
        String trackName = normalizeMatchText(track.getName());
        if (!trackName.isEmpty()) {
            if (trackName.equals(normalizedPos)) score += 6;
            else if (trackName.contains(normalizedPos) || normalizedPos.contains(trackName)) score += 4;
            else if (hasTokenOverlap(normalizedPos, trackName)) score += 2;
        }
        for (String kw : JobTrackService.parseStringList(track.getSearchKeywordsJson())) {
            String nk = normalizeMatchText(kw);
            if (nk.isEmpty()) continue;
            if (nk.equals(normalizedPos)) {
                score += 5;
                break;
            }
            if (nk.contains(normalizedPos) || normalizedPos.contains(nk)) {
                score += 3;
                break;
            }
        }
        if (score > 0 && cityName != null && !cityName.isBlank() && preferenceProfileService != null && track.getProfileId() != null) {
            try {
                var prof = preferenceProfileService.getProfileById(track.getProfileId());
                if (prof != null && prof.getHomeCity() != null && !prof.getHomeCity().isBlank()) {
                    String c1 = cityName.replace("市", "").trim();
                    String c2 = prof.getHomeCity().replace("市", "").trim();
                    if (c1.equals(c2)) score += 1;
                }
            } catch (Exception ignored) {}
        }
        return score;
    }

    private static boolean hasTokenOverlap(String a, String b) {
        if (a.length() < 2 || b.length() < 2) return false;
        int hits = 0;
        for (int i = 0; i <= a.length() - 2; i++) {
            String bigram = a.substring(i, i + 2);
            if (b.contains(bigram)) hits++;
        }
        return hits >= 2;
    }

    private static String normalizeMatchText(String raw) {
        if (raw == null) return "";
        return raw.trim().toLowerCase(Locale.ROOT).replaceAll("[\\s·•・/\\\\|()（）\\-_]+", "");
    }

    private String buildUniqueTrackName(String baseName, String cityName, List<JobTrackEntity> tracks) {
        Set<String> existingNames = new HashSet<>();
        List<JobTrackEntity> source = tracks != null ? tracks : loadTracks();
        for (JobTrackEntity t : source) {
            if (t.getName() != null) existingNames.add(t.getName().trim().toLowerCase(Locale.ROOT));
        }
        String candidate = baseName.trim();
        if (candidate.length() > 28) candidate = candidate.substring(0, 28);
        if (!existingNames.contains(candidate.toLowerCase(Locale.ROOT))) {
            return candidate;
        }
        if (cityName != null && !cityName.isBlank()) {
            String withCity = candidate + "·" + cityName.replace("市", "").trim();
            if (withCity.length() > 32) withCity = withCity.substring(0, 32);
            if (!existingNames.contains(withCity.toLowerCase(Locale.ROOT))) {
                return withCity;
            }
        }
        for (int i = 2; i <= 9; i++) {
            String numbered = candidate + " " + i;
            if (!existingNames.contains(numbered.toLowerCase(Locale.ROOT))) {
                return numbered;
            }
        }
        return candidate;
    }

    private boolean[] readPlatformSourceFlags(String platform) {
        boolean expectFeed = false;
        boolean keywordSearch = true;
        switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> {
                BossConfigEntity cfg = bossService != null ? bossService.getFirstConfig() : null;
                if (cfg != null) {
                    expectFeed = Integer.valueOf(1).equals(cfg.getEnableExpectFeed());
                    keywordSearch = !Integer.valueOf(0).equals(cfg.getEnableKeywordSearch());
                }
            }
            case ScoringModels.PLATFORM_ZHILIAN -> {
                ZhilianConfigEntity cfg = zhilianService != null ? zhilianService.getFirstConfig() : null;
                if (cfg != null) {
                    expectFeed = Integer.valueOf(1).equals(cfg.getEnableExpectFeed());
                    keywordSearch = !Integer.valueOf(0).equals(cfg.getEnableKeywordSearch());
                }
            }
            case ScoringModels.PLATFORM_LIEPIN -> {
                LiepinConfigEntity cfg = liepinService != null ? liepinService.getFirstConfig() : null;
                if (cfg != null) {
                    expectFeed = Integer.valueOf(1).equals(cfg.getEnableExpectFeed());
                    keywordSearch = !Integer.valueOf(0).equals(cfg.getEnableKeywordSearch());
                }
            }
            case ScoringModels.PLATFORM_JOB51 -> {
                Job51ConfigEntity cfg = job51Service != null ? job51Service.getFirstConfig() : null;
                if (cfg != null) {
                    expectFeed = Integer.valueOf(1).equals(cfg.getEnableExpectFeed());
                    keywordSearch = !Integer.valueOf(0).equals(cfg.getEnableKeywordSearch());
                }
            }
            case ScoringModels.PLATFORM_WPIN -> {
                if (wpinService != null) {
                    WpinConfigDto cfg = wpinService.getConfig();
                    expectFeed = cfg.isEnableExpectFeed();
                    keywordSearch = cfg.isEnableKeywordSearch();
                }
            }
            case ScoringModels.PLATFORM_GXRC -> {
                if (gxrcService != null) {
                    GxrcConfigDto cfg = gxrcService.getConfig();
                    expectFeed = cfg.isEnableExpectFeed();
                    keywordSearch = cfg.isEnableKeywordSearch();
                }
            }
            default -> {}
        }
        return new boolean[]{expectFeed, keywordSearch};
    }

    private void enablePlatformExpectFeed(String platform) {
        try {
            switch (platform) {
                case ScoringModels.PLATFORM_BOSS -> {
                    if (bossService != null) {
                        BossConfigEntity patch = new BossConfigEntity();
                        patch.setEnableExpectFeed(1);
                        bossService.saveOrUpdateFirstSelective(patch);
                    }
                }
                case ScoringModels.PLATFORM_ZHILIAN -> {
                    if (zhilianService != null) {
                        ZhilianConfigEntity patch = new ZhilianConfigEntity();
                        patch.setEnableExpectFeed(1);
                        zhilianService.saveOrUpdateFirstSelective(patch);
                    }
                }
                case ScoringModels.PLATFORM_LIEPIN -> {
                    if (liepinService != null) {
                        LiepinConfigEntity patch = new LiepinConfigEntity();
                        patch.setEnableExpectFeed(1);
                        liepinService.saveOrUpdateFirstSelective(patch);
                    }
                }
                case ScoringModels.PLATFORM_JOB51 -> {
                    if (job51Service != null) {
                        Job51ConfigEntity patch = new Job51ConfigEntity();
                        patch.setEnableExpectFeed(1);
                        job51Service.saveOrUpdateFirstSelective(patch);
                    }
                }
                case ScoringModels.PLATFORM_WPIN -> {
                    if (wpinService != null) {
                        wpinService.enableExpectFeedOnly();
                    }
                }
                case ScoringModels.PLATFORM_GXRC -> {
                    if (gxrcService != null) {
                        gxrcService.enableExpectFeedOnly();
                    }
                }
                default -> {}
            }
        } catch (Exception e) {
            log.warn("自动启用 {} 平台自选期望流失败（忽略）: {}", platform, e.getMessage());
        }
    }

    private void backfillGxrcRegionsFromDetected(List<DetectedExpectation> detected) {
        if (gxrcService == null || detected == null || detected.isEmpty()) return;
        LinkedHashSet<String> regionTokens = new LinkedHashSet<>();
        for (DetectedExpectation item : detected) {
            if (item == null) continue;
            String code = trimNullable(item.cityCode());
            if (code != null) {
                for (String part : code.split("[,，、;；]+")) {
                    String p = part.trim();
                    if (!p.isEmpty() && !p.matches("0+")) regionTokens.add(p);
                }
            }
            String name = trimNullable(item.cityName());
            if (name != null) {
                for (String part : name.split("[,，、;；]+")) {
                    String p = part.trim();
                    if (!p.isEmpty() && !"不限".equals(p)) regionTokens.add(p);
                }
            }
        }
        if (regionTokens.isEmpty()) return;
        try {
            gxrcService.backfillEmptyTargetRegionsFromExpectations(new ArrayList<>(regionTokens));
        } catch (Exception e) {
            log.debug("回填广西人才网期望地区到空平台配置失败（忽略）: {}", e.getMessage());
        }
    }

    private void recordSyncFailure(PlatformSyncSession session, String platform, String status, String message) {
        ScoringWriteLock.LOCK.lock();
        try {
            if (!session.current()) return;
            LocalDateTime now = LocalDateTime.now();
            PlatformExpectationSyncStateEntity state = syncStateMapper.selectById(platform);
            if (state == null) {
                state = new PlatformExpectationSyncStateEntity();
                state.setPlatform(platform);
                state.setLastStatus(status);
                state.setLastMessage(message);
                state.setDetectedCount(0);
                state.setAutoEnabledOnce(0);
                state.setUpdatedAt(now);
                syncStateMapper.insert(state);
            } else {
                state.setLastStatus(status);
                state.setLastMessage(message);
                state.setUpdatedAt(now);
                syncStateMapper.updateById(state);
            }
        } catch (Exception ignored) {
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    private void primeWriteLock() {
        syncStateMapper.update(null, new UpdateWrapper<PlatformExpectationSyncStateEntity>()
                .eq("platform", "__lock_probe__")
                .set("updated_at", LocalDateTime.now()));
    }

    private PlatformExpectationProvider findExpectationProvider(String platform) {
        if (expectationProviders == null) return null;
        for (PlatformExpectationProvider p : expectationProviders) {
            if (p != null && p.supportsExpectationDetection(platform)) {
                return p;
            }
        }
        return null;
    }

    private PlatformFavoriteSyncer findFavoriteSyncer(String platform) {
        if (favoriteSyncers == null) return null;
        for (PlatformFavoriteSyncer s : favoriteSyncers) {
            if (s != null && s.supportsFavoriteSync(platform)) {
                return s;
            }
        }
        return null;
    }

    private List<JobTrackEntity> loadTracks() {
        return jobTrackService != null ? jobTrackService.listTrackEntities() : List.of();
    }

    private Map<Long, JobTrackEntity> loadTrackMap() {
        return toTrackMap(loadTracks());
    }

    private static Map<Long, JobTrackEntity> toTrackMap(List<JobTrackEntity> tracks) {
        Map<Long, JobTrackEntity> map = new LinkedHashMap<>();
        if (tracks != null) {
            for (JobTrackEntity t : tracks) {
                if (t.getId() != null) map.put(t.getId(), t);
            }
        }
        return map;
    }

    private static List<DetectedExpectation> dedupeDetected(List<DetectedExpectation> items) {
        if (items == null || items.isEmpty()) return List.of();
        Map<String, DetectedExpectation> map = new LinkedHashMap<>();
        for (DetectedExpectation item : items) {
            if (item == null || item.expectId() == null || item.expectId().isBlank()) continue;
            map.putIfAbsent(item.expectId().trim(), item);
        }
        return new ArrayList<>(map.values());
    }

    private record ExpectationIdentity(String position, String city) {
        static ExpectationIdentity of(String position, String city) {
            String normalizedCity = normalizeIdentity(city);
            if (normalizedCity.length() > 1 && normalizedCity.endsWith("市")) {
                normalizedCity = normalizedCity.substring(0, normalizedCity.length() - 1);
            }
            return new ExpectationIdentity(normalizeIdentity(position), normalizedCity);
        }

        private static String normalizeIdentity(String text) {
            return text == null ? "" : text.strip().replaceAll("\\s+", " ").toLowerCase(Locale.ROOT);
        }
    }

    private record ExpectationMatches(Map<String, PlatformExpectationBindingEntity> byIncomingId,
                                      Set<Long> ambiguousRowIds, Set<String> ambiguousIncomingIds) {}

    private static boolean isDerivedExpectationId(String platform, String id) {
        return id.startsWith(platform + ":") && id.contains("@");
    }

    private static boolean isLegacyWpinExpectationId(String platform, String id) {
        return ScoringModels.PLATFORM_WPIN.equals(platform)
                && (id.startsWith("match:/personal/jobs_matching_list/") || id.matches("wpin:[0-9]+:[0-9]+"));
    }

    private static boolean matchesLegacyWpinExpectation(String previousId, String incomingId) {
        if (!isLegacyWpinExpectationId(ScoringModels.PLATFORM_WPIN, previousId)) return false;
        if (previousId.startsWith("match:")) return true;
        return incomingId.startsWith(previousId.substring(0, previousId.lastIndexOf(':') + 1));
    }

    private Map<String, String> loadExpectationCities(String platform, List<PlatformExpectationBindingEntity> rows,
                                                     List<DetectedExpectation> detected) {
        boolean needsLookup = detected.stream().anyMatch(item -> hasCityCodeInsteadOfName(item.cityName(), item.cityCode()))
                || (rows != null && rows.stream().anyMatch(row -> hasCityCodeInsteadOfName(row.getCityName(), row.getCityCode())));
        if (!needsLookup) return Map.of();
        Map<String, String> cities = new HashMap<>();
        if (ScoringModels.PLATFORM_JOB51.equals(platform) && job51Service != null) {
            var options = job51Service.getOptionsByType("jobArea");
            if (options != null) options.forEach(option -> putExpectationCity(cities, option.getCode(), option.getName()));
        } else if (ScoringModels.PLATFORM_LIEPIN.equals(platform) && liepinService != null) {
            var options = liepinService.getOptionsByType("city");
            if (options != null) options.forEach(option -> putExpectationCity(cities, option.getCode(), option.getName()));
        } else if (ScoringModels.PLATFORM_GXRC.equals(platform)) {
            putExpectationCity(cities, com.zeqi.worker.gxrc.GxrcDictionaries.ALL_GUANGXI_CODE,
                    com.zeqi.worker.gxrc.GxrcDictionaries.ALL_GUANGXI_NAME);
            for (var city : com.zeqi.worker.gxrc.GxrcDictionaries.listCities()) {
                putExpectationCity(cities, city.code(), city.name());
                for (var dist : city.districts()) {
                    putExpectationCity(cities, dist.code(), city.name() + "·" + dist.name());
                }
            }
        }
        return cities;
    }

    private static void putExpectationCity(Map<String, String> cities, String rawCode, String rawName) {
        String code = trimNullable(rawCode);
        String name = trimNullable(rawName);
        if (code != null && name != null) cities.putIfAbsent(code, name);
    }

    private static boolean hasCityCodeInsteadOfName(String cityName, String cityCode) {
        String name = trimNullable(cityName);
        return name == null ? trimNullable(cityCode) != null : name.matches("[0-9]+");
    }

    private static String expectationCityName(String cityName, String cityCode, Map<String, String> cities) {
        String name = trimNullable(cityName);
        if (name != null) return cities.getOrDefault(name, name);
        String code = trimNullable(cityCode);
        return code != null ? cities.get(code) : null;
    }

    private static ExpectationMatches matchExpectationBindings(String platform,
            List<PlatformExpectationBindingEntity> rows, List<DetectedExpectation> detected, Map<String, String> cities) {
        Map<String, PlatformExpectationBindingEntity> matches = new HashMap<>();
        Set<Long> ambiguousRows = new HashSet<>();
        Set<String> ambiguousIncoming = new HashSet<>();
        if (rows == null) return new ExpectationMatches(matches, ambiguousRows, ambiguousIncoming);
        Set<String> incomingIds = new HashSet<>();
        Map<ExpectationIdentity, Integer> incomingByIdentity = new HashMap<>();
        for (DetectedExpectation item : detected) {
            incomingIds.add(item.expectId().trim());
            incomingByIdentity.merge(ExpectationIdentity.of(item.positionName(), expectationCityName(item.cityName(), item.cityCode(), cities)), 1, Integer::sum);
        }
        Map<ExpectationIdentity, List<PlatformExpectationBindingEntity>> unmatchedByIdentity = new HashMap<>();
        for (PlatformExpectationBindingEntity row : rows) {
            String id = trimNullable(row.getExpectId());
            if (id == null) continue;
            if (incomingIds.contains(id)) {
                matches.put(id, row);
            } else if (!ScoringModels.PLATFORM_BOSS.equals(platform)) {
                var identity = ExpectationIdentity.of(row.getPositionName(), expectationCityName(row.getCityName(), row.getCityCode(), cities));
                unmatchedByIdentity.computeIfAbsent(identity, key -> new ArrayList<>()).add(row);
            }
        }
        for (DetectedExpectation item : detected) {
            String id = item.expectId().trim();
            if (matches.containsKey(id)) continue;
            var identity = ExpectationIdentity.of(item.positionName(), expectationCityName(item.cityName(), item.cityCode(), cities));
            boolean wpin = ScoringModels.PLATFORM_WPIN.equals(platform);
            if (identity.position().isBlank() || (!wpin && identity.city().isBlank())) continue;
            boolean derived = isDerivedExpectationId(platform, id);
            List<PlatformExpectationBindingEntity> candidates = unmatchedByIdentity.getOrDefault(identity, List.of())
                    .stream().filter(row -> wpin ? matchesLegacyWpinExpectation(row.getExpectId().trim(), id)
                            : derived || isDerivedExpectationId(platform, row.getExpectId().trim())).toList();
            boolean uniqueIncoming = incomingByIdentity.get(identity) == 1;
            if (wpin && candidates.size() == 1 && !uniqueIncoming) {
                String previousId = candidates.getFirst().getExpectId().trim();
                uniqueIncoming = detected.stream()
                        .filter(other -> matchesLegacyWpinExpectation(previousId, other.expectId())
                                && identity.equals(ExpectationIdentity.of(other.positionName(), other.cityName())))
                        .limit(2).count() == 1;
            }
            if (candidates.size() == 1 && uniqueIncoming) {
                matches.put(id, candidates.getFirst());
            } else if (!candidates.isEmpty()) {
                candidates.forEach(row -> ambiguousRows.add(row.getId()));
                if (derived || wpin) ambiguousIncoming.add(id);
            }
        }
        return new ExpectationMatches(matches, ambiguousRows, ambiguousIncoming);
    }

    private static String buildExpectLabel(DetectedExpectation item) {
        if (item.expectLabel() != null && !item.expectLabel().isBlank()) {
            return item.expectLabel().trim();
        }
        String pos = trimNullable(item.positionName());
        String city = trimNullable(item.cityName());
        if (pos != null && city != null) return pos + " · " + city;
        if (pos != null) return pos;
        return "自选期望 #" + item.expectId();
    }

    private static String trimNullable(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (v != null && !v.isBlank()) return v.trim();
        }
        return "";
    }
}
