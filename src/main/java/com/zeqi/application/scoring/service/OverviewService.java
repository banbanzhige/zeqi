package com.zeqi.application.scoring.service;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.MarketInsightModels;
import com.zeqi.application.scoring.dto.MarketInsightModels.MarketInsightResponse;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.dto.ScoringModels.RecommendationItemDto;
import com.zeqi.application.scoring.dto.ScoringModels.RecommendationPagedResult;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.worker.manager.PlaywrightManager;
import com.zeqi.worker.scheduler.BossMonitorScheduler;
import com.zeqi.worker.scheduler.Job51MonitorScheduler;
import com.zeqi.worker.scheduler.LiepinMonitorScheduler;
import com.zeqi.worker.scheduler.ZhilianMonitorScheduler;
import com.zeqi.worker.service.BossJobService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 首页「行动指挥台」跨平台聚合总览服务（Phase 5-C 全 4 平台打通）。
 * <p>
 * 设计原则：
 * 1. 平台无关的统一总览模型（platforms[]、priorityItems[]、recentRuns[] 均携带 platform 标识）；
 * 2. Boss直聘 / 猎聘 / 51job / 智联招聘全部开启智能评分（scoringEnabled=true），实时汇总在招数、
 *    待处理 S/A 优质岗、今日投递与风控告警，并公平汇入跨平台优先行动队列；
 * 3. 单次请求完成全量聚合，并提供轻量 {@link #getMonitorStatusSummary()} 供首页轮询 4 平台运行态。
 */
@Slf4j
@Service
public class OverviewService {

    private static final int PRIORITY_JOB_LIMIT = 8;
    private static final int RECENT_RUNS_LIMIT = 8;
    private static final long OVERVIEW_CACHE_TTL_MS = 15_000L;
    private static final int OVERVIEW_CACHE_MAX_ENTRIES = 16;

    private record CachedOverview(String stamp, Map<String, Object> payload, long expiresAtMs) {}

    private final ConcurrentHashMap<Long, CachedOverview> overviewCache = new ConcurrentHashMap<>();

    private final PreferenceProfileService preferenceProfileService;
    private final BossRecommendationService bossRecommendationService;
    private final MarketInsightService marketInsightService;
    private final GeoLocationService geoLocationService;
    private final BossMonitorScheduler bossMonitorScheduler;
    private final BossService bossService;
    private final ConfigService configService;
    private final DataSource dataSource;
    private final PlaywrightManager playwrightManager;

    @Autowired(required = false)
    private ApplicationTrackerService applicationTrackerService;

    @Autowired(required = false)
    private ZhilianMonitorScheduler zhilianMonitorScheduler;

    @Autowired(required = false)
    private LiepinMonitorScheduler liepinMonitorScheduler;

    @Autowired(required = false)
    private Job51MonitorScheduler job51MonitorScheduler;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private ZhilianService zhilianService;

    @Autowired(required = false)
    private LiepinService liepinService;

    @Autowired(required = false)
    private Job51Service job51Service;

    @Autowired(required = false)
    private com.zeqi.application.soe.service.SoeService soeService;

    @Autowired(required = false)
    private com.zeqi.application.soe.service.SoeMonitorScheduler soeMonitorScheduler;

    @Autowired(required = false)
    private com.zeqi.worker.wpin.WpinMonitorScheduler wpinMonitorScheduler;

    @Autowired(required = false)
    private com.zeqi.application.wpin.service.WpinService wpinService;

    @Autowired(required = false)
    private com.zeqi.worker.gxrc.GxrcMonitorScheduler gxrcMonitorScheduler;

    @Autowired(required = false)
    private com.zeqi.application.gxrc.service.GxrcService gxrcService;

    @Autowired(required = false)
    private OptionalPlatformVisibilityService optionalPlatformVisibilityService;

    @Autowired(required = false)
    private JobTrackService jobTrackService;

    @Autowired
    public OverviewService(
            PreferenceProfileService preferenceProfileService,
            BossRecommendationService bossRecommendationService,
            MarketInsightService marketInsightService,
            GeoLocationService geoLocationService,
            BossMonitorScheduler bossMonitorScheduler,
            BossService bossService,
            ConfigService configService,
            @Autowired(required = false) DataSource dataSource,
            @Autowired(required = false) PlaywrightManager playwrightManager
    ) {
        this.preferenceProfileService = preferenceProfileService;
        this.bossRecommendationService = bossRecommendationService;
        this.marketInsightService = marketInsightService;
        this.geoLocationService = geoLocationService;
        this.bossMonitorScheduler = bossMonitorScheduler;
        this.bossService = bossService;
        this.configService = configService;
        this.dataSource = dataSource;
        this.playwrightManager = playwrightManager;
    }

    /** 便于纯内存单元测试使用的轻量构造器 */
    public OverviewService(
            PreferenceProfileService preferenceProfileService,
            BossRecommendationService bossRecommendationService,
            MarketInsightService marketInsightService,
            GeoLocationService geoLocationService,
            BossMonitorScheduler bossMonitorScheduler,
            BossService bossService,
            ConfigService configService
    ) {
        this(preferenceProfileService, bossRecommendationService, marketInsightService,
                geoLocationService, bossMonitorScheduler, bossService, configService, null, null);
    }

    public void setMultiPlatformDependenciesForTesting(
            PlatformJobAdapterRegistry adapterRegistry,
            ZhilianMonitorScheduler zhilianMonitorScheduler,
            LiepinMonitorScheduler liepinMonitorScheduler,
            Job51MonitorScheduler job51MonitorScheduler,
            ZhilianService zhilianService,
            LiepinService liepinService,
            Job51Service job51Service
    ) {
        this.adapterRegistry = adapterRegistry;
        this.zhilianMonitorScheduler = zhilianMonitorScheduler;
        this.liepinMonitorScheduler = liepinMonitorScheduler;
        this.job51MonitorScheduler = job51MonitorScheduler;
        this.zhilianService = zhilianService;
        this.liepinService = liepinService;
        this.job51Service = job51Service;
    }

    public void setApplicationTrackerServiceForTesting(ApplicationTrackerService applicationTrackerService) {
        this.applicationTrackerService = applicationTrackerService;
    }

    private record PlatformSpec(
            String scoringPlatform,
            String cardCode,
            String displayName,
            String shortLabel,
            String href,
            String riskActionHref,
            String tableName,
            String defaultRiskText
    ) {}

    private static final List<PlatformSpec> PLATFORM_SPECS = List.of(
            new PlatformSpec(ScoringModels.PLATFORM_BOSS, "boss", "Boss直聘", "Boss", "/boss",
                    "/boss?tab=config&subtab=monitor", "boss_data", "Boss直聘触发安全验证，定时监控已暂停"),
            new PlatformSpec(ScoringModels.PLATFORM_LIEPIN, "liepin", "猎聘", "猎聘", "/liepin",
                    "/liepin?tab=config", "liepin_data", "猎聘触发安全验证，定时监控已暂停"),
            new PlatformSpec(ScoringModels.PLATFORM_JOB51, "51job", "51job", "51job", "/51job",
                    "/51job?tab=config", "job51_data", "51job 触发安全验证，定时监控已暂停"),
            new PlatformSpec(ScoringModels.PLATFORM_ZHILIAN, "zhilian", "智联招聘", "智联", "/zhilian",
                    "/zhilian?tab=config", "zhilian_data", "智联招聘触发安全验证，定时监控已暂停"),
            new PlatformSpec(ScoringModels.PLATFORM_SOE, "soe", "央国企招聘", "央国企", "/soe",
                    "/soe?tab=config", "soe_data", "央国企招聘部分数据源异常，请检查订阅源状态"),
            new PlatformSpec(ScoringModels.PLATFORM_WPIN, "wpin", "外聘网", "外聘", "/wpin",
                    "/wpin?tab=config", "wpin_data", "外聘网等待完成安全验证"),
            new PlatformSpec(ScoringModels.PLATFORM_GXRC, "gxrc", "广西人才网", "广西人才", "/gxrc",
                    "/gxrc?tab=config", "gxrc_data", "广西人才网触发安全验证，定时监控已暂停")
    );

    private List<PlatformSpec> visiblePlatformSpecs() {
        if (optionalPlatformVisibilityService == null) {
            return PLATFORM_SPECS;
        }
        List<String> hidden = optionalPlatformVisibilityService.getHiddenPlatforms();
        List<PlatformSpec> visible = PLATFORM_SPECS.stream()
                .filter(spec -> !hidden.contains(spec.scoringPlatform()))
                .toList();
        return visible.isEmpty() ? PLATFORM_SPECS : visible;
    }

    public record TaggedPriorityJob(
            String platform,
            String platformLabel,
            RecommendationItemDto job
    ) {}

    /**
     * 轻量监控状态聚合接口（零 DB 扫描，供首页轮询感知任一平台的扫描启停/完成/风控状态变化）。
     */
    public Map<String, Object> getMonitorStatusSummary() {
        Map<String, Object> byPlatform = new LinkedHashMap<>();
        boolean anyRunning = false;
        for (PlatformSpec spec : visiblePlatformSpecs()) {
            Map<String, Object> snap = loadMonitorSnapshot(spec.scoringPlatform(), false);
            Map<String, Object> compact = compactMonitorStatus(snap);
            if (Boolean.TRUE.equals(compact.get("isRunning"))) {
                anyRunning = true;
            }
            byPlatform.put(spec.cardCode(), compact);
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("anyRunning", anyRunning);
        resp.put("platforms", byPlatform);
        resp.put("bossMonitorStatus", byPlatform.get("boss"));
        return resp;
    }

    public void invalidateCache() {
        overviewCache.clear();
    }

    public Map<String, Object> getHomeOverview() {
        return getHomeOverview(null, false);
    }

    public Map<String, Object> getHomeOverview(Long requestedTrackId) {
        return getHomeOverview(requestedTrackId, false);
    }

    public Map<String, Object> getHomeOverview(Long requestedTrackId, boolean forceRefresh) {
        Long trackFilter = (requestedTrackId != null && requestedTrackId > 0) ? requestedTrackId : null;
        boolean cacheEnabled = dataSource != null;
        Long cacheTrackKey = trackFilter != null ? trackFilter : 0L;
        long startVersion = ScoringWriteLock.currentMutationVersion();
        LocalDate today = LocalDate.now();
        String startStamp = cacheEnabled ? buildOverviewCacheStamp(trackFilter, startVersion, today) : null;
        if (cacheEnabled && !forceRefresh) {
            CachedOverview cached = overviewCache.get(cacheTrackKey);
            if (cached != null
                    && cached.stamp().equals(startStamp)
                    && System.currentTimeMillis() < cached.expiresAtMs()) {
                return cached.payload();
            }
        }

        Map<String, Object> computed = computeHomeOverview(trackFilter);
        if (cacheEnabled
                && ScoringWriteLock.currentMutationVersion() == startVersion
                && startStamp.equals(buildOverviewCacheStamp(trackFilter, startVersion, LocalDate.now()))) {
            synchronized (overviewCache) {
                if (overviewCache.size() >= OVERVIEW_CACHE_MAX_ENTRIES) overviewCache.clear();
                overviewCache.put(cacheTrackKey, new CachedOverview(
                        startStamp, computed, System.currentTimeMillis() + OVERVIEW_CACHE_TTL_MS));
            }
        }
        return computed;
    }

    private String buildOverviewCacheStamp(Long trackFilter, long mutationVersion, LocalDate today) {
        StringBuilder sb = new StringBuilder(160);
        sb.append(trackFilter != null ? trackFilter : 0L)
                .append('|').append(mutationVersion)
                .append('|').append(today)
                .append('|').append(playwrightManager != null && playwrightManager.isInitialized());
        for (PlatformSpec spec : PLATFORM_SPECS) {
            Map<String, Object> snap = loadMonitorSnapshot(spec.scoringPlatform(), false);
            sb.append('|').append(spec.cardCode()).append(':')
                    .append(Boolean.TRUE.equals(snap.get("isRunning")) ? '1' : '0')
                    .append(',').append(Boolean.TRUE.equals(snap.get("pausedByRisk")) ? '1' : '0')
                    .append(',').append(Boolean.TRUE.equals(snap.get("pausedByWaterline")) ? '1' : '0')
                    .append(',').append(snap.get("lastScanAt"))
                    .append(',').append(snap.get("currentProgressCurrent"))
                    .append(',').append(snap.get("lastMessage"));
            if (!ScoringModels.PLATFORM_SOE.equals(spec.scoringPlatform())) {
                sb.append(',').append(isPlatformLoggedIn(spec.cardCode()) ? '1' : '0')
                        .append(',').append(isPlatformLoginChecked(spec.cardCode()) ? '1' : '0');
            }
        }
        return sb.toString();
    }

    private Map<String, Object> computeHomeOverview(Long trackFilter) {
        PreferenceProfileDto profile;
        if (trackFilter != null && jobTrackService != null) {
            profile = jobTrackService.getProfileForTrack(trackFilter);
        } else {
            PreferenceProfileDto aggregated = jobTrackService != null ? jobTrackService.resolveProfileForAllTracks() : null;
            profile = aggregated != null
                    ? aggregated
                    : (preferenceProfileService != null ? preferenceProfileService.getOrCreateActiveProfile() : null);
        }
        long defaultTrackId = jobTrackService != null
                ? jobTrackService.resolveTrackIdOrDefault(null)
                : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
        List<String> trackKws = (trackFilter != null && jobTrackService != null)
                ? JobTrackService.resolveTrackKeywords(jobTrackService.getTrackEntityById(trackFilter), profile)
                : Collections.emptyList();
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime cutoff7d = now.minusDays(7);
        int demoteDays = (profile != null && profile.getUnseenDemoteDays() != null) ? profile.getUnseenDemoteDays() : 14;
        LocalDateTime activeRecencyCutoff = now.minusDays(Math.max(1, demoteDays));

        List<PlatformSpec> platformSpecs = visiblePlatformSpecs();
        Map<String, Map<String, Object>> monitorSnapshots = new LinkedHashMap<>();
        Map<String, Map<String, Object>> platformMonitorStatuses = new LinkedHashMap<>();
        for (PlatformSpec spec : platformSpecs) {
            Map<String, Object> snap = loadMonitorSnapshot(spec.scoringPlatform(), true);
            monitorSnapshots.put(spec.scoringPlatform(), snap);
            platformMonitorStatuses.put(spec.cardCode(), compactMonitorStatus(snap));
        }
        Map<String, Object> bossMonitor = monitorSnapshots.getOrDefault(ScoringModels.PLATFORM_BOSS, Collections.emptyMap());

        // 0. 一次性预加载全 6 平台岗位与共享元信息，避免在推荐池/行情/方向统计/投后漏斗间重复全表扫描
        Map<String, List<BossJobDataEntity>> rawRowsByPlatform = new LinkedHashMap<>();
        Map<String, List<BossJobDataEntity>> allCanonicalByPlatform = new LinkedHashMap<>();
        int globalActiveTotal = 0;
        for (PlatformSpec spec : PLATFORM_SPECS) {
            List<BossJobDataEntity> raw = loadPlatformRows(spec.scoringPlatform());
            List<BossJobDataEntity> canonical = MarketInsightService.deduplicateByJobKey(raw);
            rawRowsByPlatform.put(spec.scoringPlatform(), raw);
            allCanonicalByPlatform.put(spec.scoringPlatform(), canonical);
            globalActiveTotal += (int) canonical.stream()
                    .filter(job -> !BossService.isPlatformClosed(job) && !BossService.isUserIgnored(job))
                    .count();
        }

        List<com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto> allTracks = Collections.emptyList();
        Map<Long, List<String>> trackKeywords = Collections.emptyMap();
        if (jobTrackService != null) {
            List<com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto> loadedTracks =
                    jobTrackService.listTracks(null, rawRowsByPlatform);
            if (loadedTracks == null) {
                loadedTracks = jobTrackService.listTracks(null);
            }
            allTracks = loadedTracks != null ? loadedTracks : Collections.emptyList();
            Map<Long, List<String>> loadedKws = jobTrackService.trackKeywordsById();
            trackKeywords = loadedKws != null ? loadedKws : Collections.emptyMap();
        }
        PreferenceProfileDto recProfile = (trackFilter != null && jobTrackService != null)
                ? profile
                : (preferenceProfileService != null ? preferenceProfileService.getOrCreateActiveProfile() : profile);
        Map<String, GeoLocationService.GeoCacheRecord> sharedGeoCache = geoLocationService != null
                ? geoLocationService.loadAllCache()
                : Collections.emptyMap();

        // 1. 平台实时聚合（未投递高优池 + 在招/近7天新增/已投/今日额度 + 平台行动卡 + 运行动态）
        List<TaggedPriorityJob> allPriorityCandidates = new ArrayList<>();
        List<Map<String, Object>> platforms = new ArrayList<>();
        List<Map<String, Object>> alerts = new ArrayList<>();
        List<Map<String, Object>> recentRuns = new ArrayList<>();
        Map<String, List<BossJobDataEntity>> canonicalJobsByPlatform = new LinkedHashMap<>();
        List<String> platformsWithJobs = new ArrayList<>();

        int totalAllPlatformActive = 0;
        int totalAllPlatformJobs = 0;
        int totalRecent7dNew = 0;
        int totalPendingHighGrade = 0;
        int totalPendingHighGradeActiveHr = 0;
        long totalPendingUndelivered = 0L;
        int totalTodayDelivered = 0;
        int activePlatformsDailyLimit = 0;
        int bossDailyLimitFallback = 30;
        int totalDeliveredAllPlatforms = 0;
        int totalGeoExact = 0;
        int totalGeoCount = 0;

        for (PlatformSpec spec : PLATFORM_SPECS) {
            if (!platformSpecs.contains(spec)) continue;

            List<BossJobDataEntity> rawRows = rawRowsByPlatform.getOrDefault(spec.scoringPlatform(), Collections.emptyList());
            List<BossJobDataEntity> canonicalJobs = allCanonicalByPlatform.getOrDefault(spec.scoringPlatform(), Collections.emptyList());

            Map<String, Object> monitor = monitorSnapshots.getOrDefault(spec.scoringPlatform(), Collections.emptyMap());
            boolean isBoss = ScoringModels.PLATFORM_BOSS.equals(spec.scoringPlatform());
            boolean adapterReady = isBoss || (adapterRegistry != null && adapterRegistry.find(spec.scoringPlatform()).isPresent());

            // 1a. 未投递推荐池（复用已加载岗位与方向元数据，跳过全量跨平台匹配）
            RecommendationPagedResult undelivered = queryPlatformUndelivered(
                    spec.scoringPlatform(), adapterReady, trackFilter,
                    canonicalJobs, allTracks, trackKeywords, recProfile);
            List<RecommendationItemDto> undeliveredItems = undelivered != null && undelivered.getItems() != null
                    ? undelivered.getItems() : Collections.emptyList();

            int pendingHighGrade = 0;
            int pendingHighGradeActiveHr = 0;
            for (RecommendationItemDto item : undeliveredItems) {
                if (item == null) continue;
                String g = item.getPreScreen() != null ? item.getPreScreen().getGrade() : null;
                if ("S".equalsIgnoreCase(g) || "A".equalsIgnoreCase(g)) {
                    pendingHighGrade++;
                    if (hasRecentActiveHr(item)) {
                        pendingHighGradeActiveHr++;
                    }
                }
                allPriorityCandidates.add(new TaggedPriorityJob(spec.scoringPlatform(), spec.shortLabel(), item));
            }
            totalPendingHighGrade += pendingHighGrade;
            totalPendingHighGradeActiveHr += pendingHighGradeActiveHr;
            totalPendingUndelivered += undelivered != null ? undelivered.getTotal() : undeliveredItems.size();

            // 1b. 原始岗位行 & 轻量在招/坐标口径（直接基于已加载集合统计，不再逐平台触发整套 MarketInsight 引擎）
            if (trackFilter != null) {
                rawRows = rawRows.stream()
                        .filter(j -> JobTrackService.jobBelongsToTrack(j, trackFilter, defaultTrackId, trackKws))
                        .toList();
                canonicalJobs = MarketInsightService.deduplicateByJobKey(rawRows);
            }

            int platformTotalJobs;
            int platformActiveJobs;
            if (marketInsightService != null && (isBoss || adapterReady) && !canonicalJobs.isEmpty()) {
                List<BossJobDataEntity> marketSampleJobs = canonicalJobs.stream()
                        .filter(j -> j != null
                                && !BossService.isPlatformClosed(j)
                                && !BossService.isUserIgnored(j)
                                && !"已过滤".equals(j.getDeliveryStatus() == null ? "" : j.getDeliveryStatus().trim()))
                        .toList();
                platformTotalJobs = marketSampleJobs.size();
                platformActiveJobs = (int) marketSampleJobs.stream()
                        .filter(j -> MarketInsightService.isCurrentlyActiveJob(j, activeRecencyCutoff, now))
                        .count();
                totalGeoCount += marketSampleJobs.size();
                if (geoLocationService != null
                        && !GeoLocationService.isOverseasPlatform(spec.scoringPlatform(), adapterRegistry)) {
                    for (BossJobDataEntity job : marketSampleJobs) {
                        if (GeoLocationService.isOverseasJobLocation(job)) continue;
                        GeoLocationService.ResolvedGeo resolved = geoLocationService.resolveForJob(job, sharedGeoCache);
                        if (resolved.hasCoordinate() && GeoLocationService.PRECISION_EXACT.equals(resolved.precision())) {
                            totalGeoExact++;
                        }
                    }
                }
            } else if (!canonicalJobs.isEmpty()) {
                platformTotalJobs = canonicalJobs.size();
                platformActiveJobs = (int) canonicalJobs.stream()
                        .filter(j -> !BossService.isPlatformClosed(j) && !BossService.isUserIgnored(j))
                        .count();
            } else {
                platformTotalJobs = isBoss ? 0 : safeTableCount(spec.tableName());
                platformActiveJobs = 0;
            }

            if (!canonicalJobs.isEmpty()) {
                platformsWithJobs.add(spec.scoringPlatform());
                canonicalJobsByPlatform.put(spec.scoringPlatform(), canonicalJobs);
            } else if (platformTotalJobs > 0) {
                platformsWithJobs.add(spec.scoringPlatform());
            }

            int platformDeliveredTotal = (int) rawRows.stream()
                    .filter(j -> "已投递".equals(j.getDeliveryStatus()))
                    .map(BossService::buildBossJobKey)
                    .filter(k -> !k.isBlank())
                    .distinct()
                    .count();
            int platformRecent7dNew = (int) canonicalJobs.stream()
                    .filter(j -> j.getFirstSeenAt() != null && !j.getFirstSeenAt().isBefore(cutoff7d))
                    .filter(j -> !BossService.isBaselineJob(j))
                    .count();

            boolean isSoe = ScoringModels.PLATFORM_SOE.equals(spec.scoringPlatform());
            boolean isWpin = ScoringModels.PLATFORM_WPIN.equals(spec.scoringPlatform());
            boolean isGxrc = ScoringModels.PLATFORM_GXRC.equals(spec.scoringPlatform());
            boolean requiresLogin = !isSoe;
            boolean supportsDeliverLimit = !isSoe && !isWpin && !isGxrc;
            int fallbackTodayDelivered = loadFallbackTodayDelivered(spec.scoringPlatform());
            int platformTodayDelivered = toInt(monitor.get("todayDeliveredCount"), fallbackTodayDelivered);
            int platformDailyLimit = supportsDeliverLimit ? toInt(
                    monitor.get("dailyDeliverLimit"),
                    toInt(monitor.get("dailyGreetLimit"), 30)
            ) : 0;
            if (isBoss) {
                bossDailyLimitFallback = platformDailyLimit;
            }

            boolean loggedIn = !requiresLogin || (monitor.containsKey("isLoggedIn")
                    ? Boolean.TRUE.equals(monitor.get("isLoggedIn"))
                    : isPlatformLoggedIn(spec.cardCode()));
            boolean isRunning = Boolean.TRUE.equals(monitor.get("isRunning"));
            boolean monitorEnabled = Boolean.TRUE.equals(monitor.get("monitorEnabled"));
            boolean autoDeliver = supportsDeliverLimit && (Boolean.TRUE.equals(monitor.get("autoDeliver"))
                    || Boolean.TRUE.equals(monitor.get("autoGreet")));
            boolean pausedByRisk = Boolean.TRUE.equals(monitor.get("pausedByRisk"));

            totalAllPlatformActive += platformActiveJobs;
            totalAllPlatformJobs += platformTotalJobs;
            totalRecent7dNew += platformRecent7dNew;
            totalTodayDelivered += platformTodayDelivered;
            totalDeliveredAllPlatforms += platformDeliveredTotal;
            if (supportsDeliverLimit && (loggedIn || monitorEnabled || platformTodayDelivered > 0 || platformTotalJobs > 0)) {
                activePlatformsDailyLimit += Math.max(1, platformDailyLimit);
            }

            Map<String, Object> platformCard = buildPlatformCard(
                    spec.cardCode(), spec.displayName(), spec.href(), true,
                    loggedIn, requiresLogin, isRunning, monitorEnabled, autoDeliver,
                    pausedByRisk, stringOrNull(monitor.get("pauseReason")),
                    platformTotalJobs, platformActiveJobs, pendingHighGrade,
                    platformTodayDelivered, platformDailyLimit,
                    true, requiresLogin,
                    stringOrNull(monitor.get("currentTaskMode")),
                    stringOrNull(monitor.get("currentProgressMessage")),
                    monitor.get("currentProgressCurrent"),
                    monitor.get("currentProgressTotal"),
                    monitor.get("runningSeconds")
            );
            platformCard.put("pausedByWaterline", Boolean.TRUE.equals(monitor.get("pausedByWaterline")));
            if (monitor.get("pendingQueueCount") instanceof Number n) {
                platformCard.put("pendingQueueCount", n.intValue());
            }
            if (monitor.get("waterlineLimit") instanceof Number n) {
                platformCard.put("waterlineLimit", n.intValue());
            }
            if (monitor.get("waterlineResumeAt") instanceof Number n) {
                platformCard.put("waterlineResumeAt", n.intValue());
            }
            platforms.add(platformCard);

            // 1c. 多平台风控熔断告警
            if (pausedByRisk) {
                Map<String, Object> a = new LinkedHashMap<>();
                a.put("level", "error");
                a.put("platform", spec.scoringPlatform());
                a.put("text", nonBlankOr(stringOrNull(monitor.get("pauseReason")), spec.defaultRiskText()));
                a.put("actionLabel", "去恢复扫描");
                a.put("actionHref", spec.riskActionHref());
                alerts.add(a);
            }

            // 1d. 汇入运行历史
            appendRecentRuns(recentRuns, spec, monitor.get("recentRuns"));
        }

        // 2. 精选跨平台优先处理队列（单平台保持 Boss 原排序；多平台采用跨平台公平排位避免缺少 HR 活跃字段被埋没）
        List<TaggedPriorityJob> selectedPriority = selectCrossPlatformPriorityJobs(allPriorityCandidates, PRIORITY_JOB_LIMIT);
        if (bossRecommendationService != null && !selectedPriority.isEmpty()) {
            Map<String, List<RecommendationItemDto>> selectedByPlatform = new LinkedHashMap<>();
            for (TaggedPriorityJob tagged : selectedPriority) {
                if (tagged.job() != null && (tagged.job().getCrossPlatformMatches() == null || tagged.job().getCrossPlatformMatches().isEmpty())) {
                    selectedByPlatform.computeIfAbsent(tagged.platform(), k -> new ArrayList<>()).add(tagged.job());
                }
            }
            for (Map.Entry<String, List<RecommendationItemDto>> entry : selectedByPlatform.entrySet()) {
                bossRecommendationService.attachCrossPlatformMatchesFromPreloaded(
                        entry.getKey(), entry.getValue(), allCanonicalByPlatform);
            }
        }
        List<Map<String, Object>> priorityItems = new ArrayList<>();
        for (TaggedPriorityJob tagged : selectedPriority) {
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put("platform", tagged.platform());
            wrapped.put("platformLabel", tagged.platformLabel());
            wrapped.put("job", tagged.job());
            priorityItems.add(wrapped);
        }

        // 3. 排序合并后的最近执行记录
        recentRuns.sort((a, b) -> {
            String tA = nonBlankOr(stringOrNull(a.get("finishedAt")), nonBlankOr(stringOrNull(a.get("startedAt")), ""));
            String tB = nonBlankOr(stringOrNull(b.get("finishedAt")), nonBlankOr(stringOrNull(b.get("startedAt")), ""));
            return tB.compareTo(tA);
        });
        if (recentRuns.size() > RECENT_RUNS_LIMIT) {
            recentRuns = new ArrayList<>(recentRuns.subList(0, RECENT_RUNS_LIMIT));
        }

        // 4. 平台接入统计（仅统计需账号登录的商业平台登录态，免登录公开源不虚增账号已登录数）
        int loggedInPlatformCount = (int) platforms.stream()
                .filter(p -> Boolean.TRUE.equals(p.get("isLoggedIn")) && !Boolean.FALSE.equals(p.get("requiresLogin")))
                .count();
        int scoringEnabledPlatformCount = (int) platforms.stream().filter(p -> Boolean.TRUE.equals(p.get("scoringEnabled"))).count();
        int effectiveDailyLimit = activePlatformsDailyLimit > 0 ? activePlatformsDailyLimit : bossDailyLimitFallback;

        // 5. 全局配置缺失告警
        Map<String, String> allConfigs = configService != null ? configService.getAllConfigsAsMap() : Collections.emptyMap();
        boolean preferenceReady = isProfileConfigured(profile);
        boolean aiConfigured = isNonBlank(allConfigs.get("API_KEY"))
                && isNonBlank(allConfigs.get("BASE_URL"))
                && isNonBlank(allConfigs.get("MODEL"));
        boolean amapConfigured = geoLocationService != null
                ? geoLocationService.isAmapKeyConfigured()
                : isNonBlank(allConfigs.get(GeoLocationService.CONFIG_KEY_AMAP_WEB_KEY));

        if (!preferenceReady) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("level", "warn");
            a.put("text", "尚未配置求职意向，完善目标城市与薪资可提升跨平台推荐准确度");
            a.put("actionLabel", "去设置");
            a.put("actionHref", "/preferences");
            alerts.add(a);
        }
        if (!aiConfigured) {
            Map<String, Object> a = new LinkedHashMap<>();
            a.put("level", "info");
            a.put("text", "AI 模型尚未配置，填写 API Key 后可开启智能打招呼与深度分析");
            a.put("actionLabel", "去配置");
            a.put("actionHref", "/env-config");
            alerts.add(a);
        }

        // 6. 求职偏好摘要
        Map<String, Object> profileSummary = new LinkedHashMap<>();
        profileSummary.put("configured", preferenceReady);
        profileSummary.put("homeCity", profile != null ? profile.getHomeCity() : null);
        profileSummary.put("targetRoles", profile != null && profile.getTargetRoles() != null ? profile.getTargetRoles() : Collections.emptyList());
        profileSummary.put("expectedSalaryMinK", profile != null ? profile.getExpectedSalaryMinK() : null);
        profileSummary.put("expectedSalaryMaxK", profile != null ? profile.getExpectedSalaryMaxK() : null);
        profileSummary.put("coreSkills", profile != null && profile.getCoreSkills() != null ? profile.getCoreSkills() : Collections.emptyList());
        profileSummary.put("bonusSkills", profile != null && profile.getBonusSkills() != null ? profile.getBonusSkills() : Collections.emptyList());
        profileSummary.put("preferredDistricts", profile != null && profile.getPreferredDistricts() != null ? profile.getPreferredDistricts() : Collections.emptyList());
        profileSummary.put("dimensionStars", profile != null && profile.getDimensionStars() != null ? profile.getDimensionStars() : Collections.emptyMap());
        profileSummary.put("dimensionWeights", profile != null && profile.getWeights() != null ? profile.getWeights() : Collections.emptyMap());

        // 7. 跨平台行动漏斗 KPI
        Map<String, Object> funnelKpi = new LinkedHashMap<>();
        funnelKpi.put("activeTotalCount", totalAllPlatformActive);
        funnelKpi.put("globalActiveTotalCount", globalActiveTotal);
        funnelKpi.put("totalUniqueJobs", totalAllPlatformJobs);
        funnelKpi.put("recent7dNewCount", totalRecent7dNew);
        funnelKpi.put("pendingHighGradeCount", totalPendingHighGrade);
        funnelKpi.put("pendingHighGradeActiveHrCount", totalPendingHighGradeActiveHr);
        funnelKpi.put("pendingTotalCount", totalPendingUndelivered);
        funnelKpi.put("todayDeliveredCount", totalTodayDelivered);
        funnelKpi.put("dailyGreetLimit", effectiveDailyLimit);
        funnelKpi.put("totalDeliveredCount", totalDeliveredAllPlatforms);
        funnelKpi.put("scoringEnabledPlatformCount", scoringEnabledPlatformCount);
        funnelKpi.put("totalPlatformCount", platforms.size());
        funnelKpi.put("loggedInPlatformCount", loggedInPlatformCount);
        funnelKpi.put("geoExactCount", totalGeoExact);
        funnelKpi.put("geoTotalCount", totalGeoCount);
        funnelKpi.put("amapConfigured", amapConfigured);

        // 8. 跨平台市场风向速览（走轻量纯内存速览聚合，零额外 DB 扫描与地图/异动开销）
        MarketInsightResponse pulseSource = resolveMarketPulseSource(canonicalJobsByPlatform, profile, now);
        MarketInsightModels.OverviewKpi pulseKpi = pulseSource != null ? pulseSource.getKpi() : null;
        MarketInsightModels.SampleMeta pulseMeta = pulseSource != null ? pulseSource.getMeta() : null;

        Map<String, Object> marketPulse = new LinkedHashMap<>();
        marketPulse.put("salaryMedianK", pulseKpi != null ? pulseKpi.getSalaryMedianK() : null);
        marketPulse.put("salaryP25K", pulseKpi != null ? pulseKpi.getSalaryP25K() : null);
        marketPulse.put("salaryP75K", pulseKpi != null ? pulseKpi.getSalaryP75K() : null);
        marketPulse.put("salaryValidCount", pulseKpi != null ? pulseKpi.getSalaryValidCount() : 0);
        marketPulse.put("uniqueJobCount", pulseMeta != null ? pulseMeta.getUniqueJobCount() : 0);
        marketPulse.put("crossPlatformMergedCount", pulseMeta != null ? pulseMeta.getCrossPlatformMergedCount() : 0);
        marketPulse.put("platformCount", pulseMeta != null && pulseMeta.getIncludedPlatforms() != null
                ? pulseMeta.getIncludedPlatforms().size() : platformsWithJobs.size());
        marketPulse.put("sampleConfidence", pulseMeta != null ? pulseMeta.getConfidence() : null);
        marketPulse.put("expectedSalaryMinK", pulseKpi != null ? pulseKpi.getExpectedSalaryMinK() : null);
        marketPulse.put("expectedSalaryMaxK", pulseKpi != null ? pulseKpi.getExpectedSalaryMaxK() : null);
        marketPulse.put("topGapSkills", pulseSource != null && pulseSource.getTopGapSkills() != null
                ? pulseSource.getTopGapSkills().stream().limit(3).toList() : Collections.emptyList());
        marketPulse.put("topDistricts", pulseSource != null && pulseSource.getDistrictStats() != null
                ? pulseSource.getDistrictStats().stream().limit(3).toList() : Collections.emptyList());

        Map<String, Object> applicationPipeline = null;
        if (applicationTrackerService != null) {
            applicationPipeline = applicationTrackerService.getPipelineSummary(null, allCanonicalByPlatform);
            if (applicationPipeline == null) {
                applicationPipeline = applicationTrackerService.getPipelineSummary();
            }
        }

        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("generatedAt", now.toString());
        resp.put("activeTrackId", trackFilter);
        resp.put("tracks", allTracks);
        resp.put("profileSummary", profileSummary);
        resp.put("alerts", alerts);
        resp.put("funnelKpi", funnelKpi);
        resp.put("priorityItems", priorityItems);
        resp.put("platforms", platforms);
        resp.put("marketPulse", marketPulse);
        resp.put("recentRuns", recentRuns);
        resp.put("bossMonitorStatus", compactMonitorStatus(bossMonitor));
        resp.put("platformMonitorStatuses", platformMonitorStatuses);
        resp.put("applicationPipeline", applicationPipeline != null
                ? applicationPipeline
                : Map.of("totalTracked", 0, "activeTotal", 0, "interviewTotal", 0, "repliedCount", 0, "offerCount", 0, "items", List.of()));
        return resp;
    }

    private MarketInsightResponse resolveMarketPulseSource(
            Map<String, List<BossJobDataEntity>> canonicalJobsByPlatform,
            PreferenceProfileDto profile,
            LocalDateTime now
    ) {
        if (marketInsightService == null || canonicalJobsByPlatform == null || canonicalJobsByPlatform.isEmpty()) {
            return null;
        }
        try {
            MarketInsightResponse fastPulse = marketInsightService.analyzeOverviewMarketPulse(
                    canonicalJobsByPlatform, profile, now);
            if (fastPulse != null) {
                return fastPulse;
            }
        } catch (Exception e) {
            log.debug("轻量市场风向聚合失败，回退跨平台引擎: {}", e.getMessage());
        }
        try {
            return marketInsightService.analyzeCrossPlatformJobs(
                    canonicalJobsByPlatform, profile,
                    null, null, null, null, null, null, null,
                    false, 0, false, now,
                    Collections.emptyMap(), Collections.emptyMap(),
                    null, null, false
            );
        } catch (Exception e) {
            log.debug("跨平台合并市场风向失败: {}", e.getMessage());
            return null;
        }
    }

    private RecommendationPagedResult queryPlatformUndelivered(
            String scoringPlatform,
            boolean adapterReady,
            Long trackFilter,
            List<BossJobDataEntity> preloadedCanonicalJobs,
            List<com.zeqi.application.scoring.dto.JobTrackModels.JobTrackDto> preloadedTracks,
            Map<Long, List<String>> preloadedTrackKeywords,
            PreferenceProfileDto preloadedProfile
    ) {
        if (bossRecommendationService == null || !adapterReady) {
            return RecommendationPagedResult.builder()
                    .items(Collections.emptyList())
                    .gradeCounts(Collections.emptyMap())
                    .build();
        }
        try {
            RecommendationPagedResult fast = bossRecommendationService.listPlatformUndeliveredForOverview(
                    scoringPlatform, trackFilter, preloadedCanonicalJobs,
                    preloadedTracks, preloadedTrackKeywords, preloadedProfile
            );
            if (fast != null) {
                return fast;
            }
            if (ScoringModels.PLATFORM_BOSS.equals(scoringPlatform) && trackFilter == null) {
                return bossRecommendationService.listRecommendations(
                        List.of("未投递"),
                        null, null, null, null, null, null,
                        false, null, "DEFAULT", true, false,
                        "score", 1, Integer.MAX_VALUE
                );
            }
            if (trackFilter == null) {
                return bossRecommendationService.listPlatformRecommendations(
                        scoringPlatform,
                        List.of("未投递"),
                        null, null, null, null, null, null,
                        false, null, "DEFAULT", true, false, false, false,
                        "score", 1, Integer.MAX_VALUE, null, null, null
                );
            }
            return bossRecommendationService.listPlatformRecommendations(
                    scoringPlatform,
                    List.of("未投递"),
                    null, null, null, null, null, null,
                    false, null, "DEFAULT", true, false, false, false,
                    "score", 1, Integer.MAX_VALUE, null, null, null, trackFilter
            );
        } catch (Exception e) {
            log.debug("加载平台未投递推荐池失败 (platform={}): {}", scoringPlatform, e.getMessage());
            return RecommendationPagedResult.builder()
                    .items(Collections.emptyList())
                    .gradeCounts(Collections.emptyMap())
                    .build();
        }
    }

    private List<BossJobDataEntity> loadPlatformRows(String scoringPlatform) {
        try {
            if (adapterRegistry != null && adapterRegistry.find(scoringPlatform).isPresent()) {
                List<BossJobDataEntity> list = adapterRegistry.listScoringViews(scoringPlatform);
                return list != null ? list : Collections.emptyList();
            }
            if (ScoringModels.PLATFORM_BOSS.equals(scoringPlatform) && bossService != null) {
                List<BossJobDataEntity> list = bossService.listAllBossJobs();
                return list != null ? list : Collections.emptyList();
            }
        } catch (Exception e) {
            log.debug("读取平台岗位列表失败 (platform={}): {}", scoringPlatform, e.getMessage());
        }
        return Collections.emptyList();
    }

    private int loadFallbackTodayDelivered(String scoringPlatform) {
        try {
            return switch (scoringPlatform) {
                case ScoringModels.PLATFORM_BOSS -> bossService != null ? (int) bossService.countTodayDeliveredJobs() : 0;
                case ScoringModels.PLATFORM_ZHILIAN -> zhilianService != null ? (int) zhilianService.countTodayDeliveredJobs() : 0;
                case ScoringModels.PLATFORM_LIEPIN -> liepinService != null ? (int) liepinService.countTodayDeliveredJobs() : 0;
                case ScoringModels.PLATFORM_JOB51 -> job51Service != null ? (int) job51Service.countTodayDeliveredJobs() : 0;
                case ScoringModels.PLATFORM_SOE -> soeService != null ? (int) soeService.countTodayDeliveredJobs() : 0;
                case ScoringModels.PLATFORM_WPIN -> wpinService != null ? (int) wpinService.countTodayDeliveredJobs() : 0;
                case ScoringModels.PLATFORM_GXRC -> gxrcService != null ? (int) gxrcService.countTodayDeliveredJobs() : 0;
                default -> 0;
            };
        } catch (Exception e) {
            return 0;
        }
    }

    private Map<String, Object> loadMonitorSnapshot(String scoringPlatform, boolean detailed) {
        try {
            Map<String, Object> snap = switch (scoringPlatform) {
                case ScoringModels.PLATFORM_BOSS -> bossMonitorScheduler != null
                        ? (detailed ? bossMonitorScheduler.getStatusSnapshot() : bossMonitorScheduler.getStatusSnapshot(false)) : null;
                case ScoringModels.PLATFORM_ZHILIAN -> zhilianMonitorScheduler != null
                        ? (detailed ? zhilianMonitorScheduler.getStatusSnapshot() : zhilianMonitorScheduler.getStatusSnapshot(false)) : null;
                case ScoringModels.PLATFORM_LIEPIN -> liepinMonitorScheduler != null
                        ? (detailed ? liepinMonitorScheduler.getStatusSnapshot() : liepinMonitorScheduler.getStatusSnapshot(false)) : null;
                case ScoringModels.PLATFORM_JOB51 -> job51MonitorScheduler != null
                        ? (detailed ? job51MonitorScheduler.getStatusSnapshot() : job51MonitorScheduler.getStatusSnapshot(false)) : null;
                case ScoringModels.PLATFORM_SOE -> soeMonitorScheduler != null
                        ? (detailed ? soeMonitorScheduler.getStatusSnapshot() : soeMonitorScheduler.getStatusSnapshot(false)) : null;
                case ScoringModels.PLATFORM_WPIN -> wpinMonitorScheduler != null
                        ? (detailed ? wpinMonitorScheduler.getStatusSnapshot() : wpinMonitorScheduler.getStatusSnapshot(false)) : null;
                case ScoringModels.PLATFORM_GXRC -> gxrcMonitorScheduler != null
                        ? (detailed ? gxrcMonitorScheduler.getStatusSnapshot() : gxrcMonitorScheduler.getStatusSnapshot(false)) : null;
                default -> null;
            };
            return snap != null ? snap : Collections.emptyMap();
        } catch (Exception e) {
            log.debug("读取监控快照失败 (platform={}): {}", scoringPlatform, e.getMessage());
            return Collections.emptyMap();
        }
    }

    private static Map<String, Object> compactMonitorStatus(Map<String, Object> snap) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : List.of("isRunning", "lastScanAt", "pausedByRisk", "lastMessage",
                "currentProgressMessage", "currentProgressCurrent", "currentProgressTotal",
                "pausedByWaterline", "pendingQueueCount", "waterlineLimit", "waterlineResumeAt")) {
            out.put(key, snap.get(key));
        }
        return out;
    }

    private static void appendRecentRuns(List<Map<String, Object>> target, PlatformSpec spec, Object rawRunsObj) {
        if (!(rawRunsObj instanceof List<?> rawList)) {
            return;
        }
        for (Object item : rawList) {
            if (item instanceof BossJobService.RunHistoryItem r) {
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("platform", spec.scoringPlatform());
                row.put("platformLabel", spec.shortLabel());
                row.put("mode", r.mode());
                String modeLabel = "FULL_DELIVERY".equals(r.mode())
                        ? "深度建库"
                        : ("SCHEDULED".equals(r.triggerSource()) ? "定时巡检" : "增量快扫");
                row.put("modeLabel", modeLabel);
                row.put("startedAt", r.startedAt());
                row.put("finishedAt", r.finishedAt());
                row.put("durationSeconds", r.durationSeconds());
                row.put("status", r.status());
                row.put("summaryMessage", r.summaryMessage());
                target.add(row);
            }
        }
    }

    private Map<String, Object> buildPlatformCard(
            String code,
            String name,
            String href,
            boolean scoringEnabled,
            boolean isLoggedIn,
            boolean requiresLogin,
            boolean isRunning,
            boolean monitorEnabled,
            boolean autoGreet,
            boolean pausedByRisk,
            String pauseReason,
            int totalJobs,
            int activeJobs,
            int pendingHighGrade,
            int todayDelivered,
            int dailyGreetLimit,
            boolean supportsQuickScan,
            boolean supportsLoginTrigger,
            String currentTaskMode,
            String currentProgressMessage,
            Object currentProgressCurrent,
            Object currentProgressTotal,
            Object runningSeconds
    ) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("code", code);
        m.put("name", name);
        m.put("href", href);
        m.put("scoringEnabled", scoringEnabled);
        m.put("isLoggedIn", isLoggedIn);
        m.put("requiresLogin", requiresLogin);
        m.put("loginChecked", !requiresLogin || isPlatformLoginChecked(code));
        m.put("savedSession", requiresLogin && isPlatformSavedSession(code));
        m.put("isRunning", isRunning);
        m.put("monitorEnabled", monitorEnabled);
        m.put("autoGreet", autoGreet);
        m.put("pausedByRisk", pausedByRisk);
        m.put("pauseReason", pauseReason);
        m.put("totalJobs", totalJobs);
        m.put("activeJobs", activeJobs);
        m.put("pendingHighGrade", pendingHighGrade);
        m.put("todayDelivered", todayDelivered);
        m.put("dailyGreetLimit", dailyGreetLimit);
        m.put("supportsQuickScan", supportsQuickScan);
        m.put("supportsLoginTrigger", supportsLoginTrigger);
        m.put("currentTaskMode", currentTaskMode);
        m.put("currentProgressMessage", currentProgressMessage);
        m.put("currentProgressCurrent", currentProgressCurrent);
        m.put("currentProgressTotal", currentProgressTotal);
        m.put("runningSeconds", runningSeconds != null ? runningSeconds : 0L);
        return m;
    }

    private boolean isPlatformLoggedIn(String platform) {
        if (playwrightManager == null) return false;
        try {
            return playwrightManager.isLoggedIn(platform);
        } catch (Exception e) {
            return false;
        }
    }

    private boolean isPlatformLoginChecked(String platform) {
        if (playwrightManager == null) return true;
        try {
            return playwrightManager.isLoginChecked(platform);
        } catch (Exception e) {
            return true;
        }
    }

    private boolean isPlatformSavedSession(String platform) {
        if (playwrightManager == null) return false;
        try {
            return playwrightManager.hasSavedSession(platform);
        } catch (Exception e) {
            return false;
        }
    }

    private int safeTableCount(String tableName) {
        if (dataSource == null || tableName == null || !tableName.matches("[a-z0-9_]+")) {
            return 0;
        }
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement();
             ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM " + tableName)) {
            return rs.next() ? rs.getInt(1) : 0;
        } catch (Exception e) {
            return 0;
        }
    }

    /**
     * 跨平台优先队列精选：
     * - 单平台候选时与 {@link #selectPriorityJobs(List, int)} 排序完全一致；
     * - 多平台同时存在候选时，避免缺少 HR 活跃字段的平台（智联/猎聘/51job）被 Boss 低分活跃岗全面压制：
     *   正常在招 > 沉降，S/A > 其他，非明确冷 HR > 明确沉寂 HR，再按「规则分 + 活跃HR微幅加权(+2.5)」降序。
     */
    public static List<TaggedPriorityJob> selectCrossPlatformPriorityJobs(List<TaggedPriorityJob> candidates, int limit) {
        if (candidates == null || candidates.isEmpty() || limit <= 0) {
            return Collections.emptyList();
        }
        List<TaggedPriorityJob> eligible = candidates.stream()
                .filter(Objects::nonNull)
                .filter(t -> t.job() != null && !t.job().isPlatformClosed() && !t.job().isUserIgnored())
                .toList();
        if (eligible.isEmpty()) {
            return Collections.emptyList();
        }
        long distinctPlatforms = eligible.stream().map(TaggedPriorityJob::platform).distinct().count();
        if (distinctPlatforms <= 1) {
            TaggedPriorityJob sample = eligible.get(0);
            List<RecommendationItemDto> sorted = selectPriorityJobs(
                    eligible.stream().map(TaggedPriorityJob::job).toList(), limit);
            return sorted.stream()
                    .map(job -> new TaggedPriorityJob(sample.platform(), sample.platformLabel(), job))
                    .toList();
        }

        return eligible.stream()
                .sorted(Comparator
                        .comparing((TaggedPriorityJob t) -> t.job().isDemotedByUnseen())
                        .thenComparing((TaggedPriorityJob t) -> !isHighGrade(t.job()))
                        .thenComparing((TaggedPriorityJob t) -> isExplicitlyColdHr(t.job()))
                        .thenComparing(
                                (TaggedPriorityJob t) -> crossPlatformPriorityScore(t.job()),
                                Comparator.nullsLast(Comparator.reverseOrder())
                        )
                        .thenComparing(
                                (TaggedPriorityJob t) -> t.job().getParsedSalaryMedianK(),
                                Comparator.nullsLast(Comparator.reverseOrder())
                        ))
                .limit(limit)
                .toList();
    }

    /**
     * 从未投递默认池中精选最值得优先处理的 TOP N 岗位：
     * 正常在招优先于超期沉降；S/A 优质岗优先；同档内优先近期活跃 HR，再按规则分降序。
     */
    public static List<RecommendationItemDto> selectPriorityJobs(List<RecommendationItemDto> candidates, int limit) {
        if (candidates == null || candidates.isEmpty() || limit <= 0) {
            return Collections.emptyList();
        }
        return candidates.stream()
                .filter(Objects::nonNull)
                .filter(j -> !j.isPlatformClosed() && !j.isUserIgnored())
                .sorted(Comparator
                        .comparing(RecommendationItemDto::isDemotedByUnseen)
                        .thenComparing((RecommendationItemDto j) -> !isHighGrade(j))
                        .thenComparing((RecommendationItemDto j) -> !hasRecentActiveHr(j))
                        .thenComparing(
                                (RecommendationItemDto j) -> j.getPreScreen() != null ? j.getPreScreen().getTotalScore() : null,
                                Comparator.nullsLast(Comparator.reverseOrder())
                        )
                        .thenComparing(
                                RecommendationItemDto::getParsedSalaryMedianK,
                                Comparator.nullsLast(Comparator.reverseOrder())
                        ))
                .limit(limit)
                .toList();
    }

    private static Double crossPlatformPriorityScore(RecommendationItemDto job) {
        Double base = job.getPreScreen() != null ? job.getPreScreen().getTotalScore() : null;
        if (base == null) return null;
        return base + (hasRecentActiveHr(job) ? 2.5 : 0.0);
    }

    private static boolean isExplicitlyColdHr(RecommendationItemDto job) {
        String raw = job != null ? job.getHrActiveStatus() : null;
        if (raw == null || raw.isBlank()) return false;
        if (hasRecentActiveHr(job)) return false;
        return raw.contains("月") || raw.contains("年") || raw.contains("半年");
    }

    public static boolean isProfileConfigured(PreferenceProfileDto profile) {
        if (profile == null) return false;
        boolean hasRoles = profile.getTargetRoles() != null && !profile.getTargetRoles().isEmpty();
        boolean hasSkills = profile.getCoreSkills() != null && !profile.getCoreSkills().isEmpty();
        boolean hasCity = isNonBlank(profile.getHomeCity());
        return hasRoles || hasSkills || hasCity;
    }

    private static boolean hasRecentActiveHr(RecommendationItemDto job) {
        return MarketInsightService.isActiveHrStatus(BossService.recentHrStatus(
                job.getHrActiveStatus(), job.getHrStatusObservedAt(), LocalDateTime.now()));
    }

    private static boolean isHighGrade(RecommendationItemDto j) {
        String g = j.getPreScreen() != null ? j.getPreScreen().getGrade() : null;
        return "S".equalsIgnoreCase(g) || "A".equalsIgnoreCase(g);
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String stringOrNull(Object o) {
        if (o == null) return null;
        String s = String.valueOf(o).trim();
        return s.isEmpty() ? null : s;
    }

    private static String nonBlankOr(String s, String fallback) {
        return isNonBlank(s) ? s.trim() : fallback;
    }

    private static int toInt(Object value, int fallback) {
        if (value instanceof Number n) return n.intValue();
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value).trim());
            } catch (Exception ignore) {}
        }
        return fallback;
    }
}
