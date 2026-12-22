package com.zeqi.application.presence;

import com.zeqi.application.config.ZeQiRuntimeProperties;
import com.zeqi.application.config.ZeQiRuntimeProperties.RunMode;
import com.zeqi.application.presence.PresenceModels.HeartbeatTransportResult;
import com.zeqi.application.presence.PresenceModels.PresenceMode;
import com.zeqi.application.presence.PresenceModels.PresencePayload;
import com.zeqi.application.presence.PresenceModels.PresenceStatusDto;
import com.zeqi.application.presence.PresenceModels.SyncState;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.service.ConfigService.PresenceConfigSnapshot;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.info.BuildProperties;
import org.springframework.stereotype.Service;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * 择栖（ZeQi）客户端在线状态服务。
 * 纯内存临时会话 ID、确认前与离线态物理 0 请求、休眠唤醒补偿、指数退避与 600ms 优雅离场。
 */
@Slf4j
@Service
public class PresenceService {

    static final long SID_ROTATION_MS = 24L * 60 * 60 * 1000;
    static final long REFRESH_COOLDOWN_MS = 60_000L;
    static final long INITIAL_DELAY_SECONDS = 15L;
    static final long TICK_INTERVAL_SECONDS = 60L;
    static final long SLEEP_WAKE_GAP_MS = 120_000L;
    static final long SLEEP_WAKE_STALE_MS = 15L * 60 * 1000;
    static final long JITTER_MILLIS = 30_000L;
    static final long MAX_BACKOFF_MS = 60L * 60 * 1000;

    private static final Pattern VERSION_RE = Pattern.compile("^\\d{1,3}\\.\\d{1,3}\\.\\d{1,3}(?:-[a-z0-9.]{1,16})?$");

    private final ZeQiRuntimeProperties runtimeProperties;
    private final ConfigService configService;
    private final PresenceTransport transport;
    private final Clock clock;
    private final String appVersion;
    private final String osToken;
    private final String archToken;
    private final String distToken;
    private final String explicitEnvEndpoint;
    private final boolean autoSchedule;

    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "zeqi-presence-scheduler");
        t.setDaemon(true);
        return t;
    });
    private final ExecutorService asyncWorker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "zeqi-presence-io");
        t.setDaemon(true);
        return t;
    });

    private final Object modeUpdateLock = new Object();
    private final Object stateLock = new Object();
    private volatile PresenceConfigSnapshot lastKnownConfigSnapshot;
    private PresenceMode mode = PresenceMode.UNSET;
    private String modeUpdatedAt;
    private String activeSid;
    private long sidCreatedAtMs;
    private long heartbeatGeneration;
    private SyncState syncState = SyncState.OFFLINE;
    private Integer onlineCount;
    private Integer windowMinutes;
    private long lastSyncSuccessMs;
    private String lastSyncAtIso;
    private long lastManualRefreshMs;
    private long nextDueMs;
    private long lastTickMs;
    private int consecutiveFailures;
    private volatile boolean shuttingDown;

    @Autowired
    public PresenceService(
            ZeQiRuntimeProperties runtimeProperties,
            ConfigService configService,
            ObjectProvider<BuildProperties> buildPropertiesProvider,
            @Value("${spring.info.app.version:1.2.8-beta.1}") String fallbackVersion
    ) {
        this(
                runtimeProperties,
                configService,
                new PresenceTransport(
                        runtimeProperties.getPresence().getConnectTimeoutMillis(),
                        runtimeProperties.getPresence().getTimeoutMillis(),
                        runtimeProperties.getPresence().getLeaveTimeoutMillis()
                ),
                Clock.systemUTC(),
                resolveVersion(buildPropertiesProvider, fallbackVersion),
                detectOs(),
                detectArch(),
                detectDist(runtimeProperties.getResolvedRunMode()),
                System.getenv("ZEQI_PRESENCE_ENDPOINT"),
                true
        );
    }

    PresenceService(
            ZeQiRuntimeProperties runtimeProperties,
            ConfigService configService,
            PresenceTransport transport,
            Clock clock,
            String appVersion,
            String osToken,
            String archToken,
            String distToken,
            String explicitEnvEndpoint,
            boolean autoSchedule
    ) {
        this.runtimeProperties = runtimeProperties;
        this.configService = configService;
        this.transport = transport;
        this.clock = clock;
        this.appVersion = sanitizeVersion(appVersion);
        this.osToken = osToken;
        this.archToken = archToken;
        this.distToken = distToken;
        this.explicitEnvEndpoint = explicitEnvEndpoint != null ? explicitEnvEndpoint.trim() : "";
        this.autoSchedule = autoSchedule;
        loadInitialModeFromDb();
    }

    private void loadInitialModeFromDb() {
        try {
            PresenceConfigSnapshot snap = configService.getPresenceConfigSnapshot();
            if (snap != null) {
                this.lastKnownConfigSnapshot = snap;
            }
            synchronized (stateLock) {
                this.mode = PresenceMode.parseStored(snap != null ? snap.mode() : null);
                this.modeUpdatedAt = snap != null ? snap.updatedAt() : null;
                this.syncState = this.mode == PresenceMode.ONLINE ? evaluateIdleOnlineState() : SyncState.OFFLINE;
            }
        } catch (Exception e) {
            log.debug("读取在线状态配置失败，默认保持未确认离线态: {}", e.getMessage());
            synchronized (stateLock) {
                this.mode = PresenceMode.UNSET;
                this.syncState = SyncState.OFFLINE;
            }
        }
    }

    @PostConstruct
    public void startScheduler() {
        if (!autoSchedule) {
            return;
        }
        this.lastTickMs = clock.millis();
        scheduler.scheduleAtFixedRate(
                this::safeTick,
                INITIAL_DELAY_SECONDS,
                TICK_INTERVAL_SECONDS,
                TimeUnit.SECONDS
        );
    }

    @PreDestroy
    public void shutdown() {
        shuttingDown = true;
        scheduler.shutdownNow();
        String sidToLeave;
        String endpointToUse = null;
        synchronized (stateLock) {
            sidToLeave = this.activeSid;
            this.activeSid = null;
            this.sidCreatedAtMs = 0L;
            if (this.mode == PresenceMode.ONLINE && sidToLeave != null) {
                EndpointResolution res = resolveEffectiveEndpoint();
                if (res.canSend()) {
                    endpointToUse = res.endpoint();
                }
            }
        }
        if (sidToLeave != null && endpointToUse != null) {
            final String targetEndpoint = endpointToUse;
            final String targetSid = sidToLeave;
            int hardWaitMs = Math.max(100, Math.min(runtimeProperties.getPresence().getLeaveTimeoutMillis(), 600));
            CompletableFuture<Boolean> leaveFuture = CompletableFuture.supplyAsync(
                    () -> transport.sendLeave(targetEndpoint, targetSid),
                    asyncWorker
            );
            try {
                leaveFuture.get(hardWaitMs, TimeUnit.MILLISECONDS);
            } catch (Exception ignored) {
                leaveFuture.cancel(true);
            }
        }
        asyncWorker.shutdownNow();
    }

    public PresenceStatusDto getStatus() {
        long now = clock.millis();
        EndpointResolution endpointRes = resolveEffectiveEndpoint();
        synchronized (stateLock) {
            PresencePayload previewPayload = buildPayloadLocked(now, false);
            String previewJson = previewPayload.toWireJson();
            SyncState effectiveSync = resolveDisplayedSyncStateLocked(endpointRes);
            Integer count = (mode == PresenceMode.ONLINE && effectiveSync == SyncState.OK) ? onlineCount : null;
            Integer win = (mode == PresenceMode.ONLINE && effectiveSync == SyncState.OK) ? windowMinutes : null;
            int cooldownSec = 0;
            if (lastManualRefreshMs > 0) {
                long remain = REFRESH_COOLDOWN_MS - (now - lastManualRefreshMs);
                if (remain > 0) {
                    cooldownSec = (int) Math.ceil(remain / 1000.0);
                }
            }
            boolean canRefresh = mode == PresenceMode.ONLINE && endpointRes.canSend() && cooldownSec == 0;
            return new PresenceStatusDto(
                    mode.name(),
                    effectiveSync.name(),
                    count,
                    win,
                    transport.extractHost(endpointRes.endpoint()),
                    previewJson,
                    previewPayload.byteLength(),
                    modeUpdatedAt,
                    lastSyncAtIso,
                    canRefresh,
                    cooldownSec
            );
        }
    }

    public String previewPayloadJson() {
        synchronized (stateLock) {
            return buildPayloadLocked(clock.millis(), false).toWireJson();
        }
    }

    public PresenceStatusDto updateMode(String requestedMode) {
        PresenceMode next = PresenceMode.parseUserSelection(requestedMode);
        String nowIso = LocalDateTime.now().withNano(0).toString();

        String sidToLeave = null;
        EndpointResolution endpointRes;
        boolean triggerHeartbeat = false;
        PresenceStatusDto statusAfterUpdate;

        synchronized (modeUpdateLock) {
            configService.savePresenceMode(next.name(), nowIso);
            endpointRes = resolveEffectiveEndpoint();

            synchronized (stateLock) {
                PresenceMode prev = this.mode;
                this.mode = next;
                this.modeUpdatedAt = nowIso;
                this.heartbeatGeneration++;

                if (next == PresenceMode.OFFLINE) {
                    if (prev == PresenceMode.ONLINE && this.activeSid != null) {
                        sidToLeave = this.activeSid;
                    }
                    this.activeSid = null;
                    this.sidCreatedAtMs = 0L;
                    this.onlineCount = null;
                    this.windowMinutes = null;
                    this.consecutiveFailures = 0;
                    this.nextDueMs = 0L;
                    this.syncState = SyncState.OFFLINE;
                } else {
                    this.consecutiveFailures = 0;
                    this.nextDueMs = 0L;
                    if (endpointRes.canSend()) {
                        long nowMs = clock.millis();
                        if (prev == PresenceMode.ONLINE && this.activeSid != null && isSidExpiredLocked(nowMs)) {
                            sidToLeave = this.activeSid;
                        }
                        ensureActiveSidLocked(nowMs);
                        this.syncState = SyncState.PENDING;
                        triggerHeartbeat = true;
                    } else {
                        this.syncState = endpointRes.blockedState();
                    }
                }
            }
            statusAfterUpdate = getStatus();
        }

        if (sidToLeave != null && endpointRes.canSend()) {
            final String targetEndpoint = endpointRes.endpoint();
            final String targetSid = sidToLeave;
            if (autoSchedule) {
                asyncWorker.submit(() -> transport.sendLeave(targetEndpoint, targetSid));
            } else {
                transport.sendLeave(targetEndpoint, targetSid);
            }
        }
        if (triggerHeartbeat) {
            if (autoSchedule) {
                asyncWorker.submit(this::executeHeartbeatNow);
            } else {
                executeHeartbeatNow();
            }
            if (!autoSchedule) {
                return getStatus();
            }
        }
        return statusAfterUpdate;
    }

    public PresenceStatusDto triggerManualRefresh() {
        long now = clock.millis();
        EndpointResolution endpointRes = resolveEffectiveEndpoint();
        boolean shouldRun = false;
        synchronized (stateLock) {
            if (mode == PresenceMode.ONLINE && endpointRes.canSend()) {
                if (lastManualRefreshMs == 0 || (now - lastManualRefreshMs) >= REFRESH_COOLDOWN_MS) {
                    lastManualRefreshMs = now;
                    consecutiveFailures = 0;
                    nextDueMs = 0L;
                    heartbeatGeneration++;
                    syncState = SyncState.PENDING;
                    shouldRun = true;
                }
            }
        }
        if (shouldRun) {
            if (autoSchedule) {
                asyncWorker.submit(this::executeHeartbeatNow);
            } else {
                executeHeartbeatNow();
            }
        }
        return getStatus();
    }

    void safeTick() {
        if (shuttingDown) {
            return;
        }
        try {
            long now = clock.millis();
            boolean shouldSend = false;
            synchronized (stateLock) {
                long gap = lastTickMs > 0 ? (now - lastTickMs) : 0L;
                lastTickMs = now;
                if (mode != PresenceMode.ONLINE) {
                    return;
                }
                boolean sleepWakeCatchup = gap > SLEEP_WAKE_GAP_MS
                        && (lastSyncSuccessMs == 0 || (now - lastSyncSuccessMs) >= SLEEP_WAKE_STALE_MS);
                if (sleepWakeCatchup || nextDueMs == 0L || now >= nextDueMs) {
                    shouldSend = true;
                }
            }
            if (shouldSend) {
                executeHeartbeatNow();
            }
        } catch (Exception e) {
            log.debug("在线状态调度周期异常（已静默忽略）: {}", e.getMessage());
        }
    }

    /** 立即执行一次心跳（同步方法，供后台线程或离线单测直接调用）。 */
    void executeHeartbeatNow() {
        if (shuttingDown) {
            return;
        }
        long now = clock.millis();
        EndpointResolution endpointRes = resolveEffectiveEndpoint();
        PresencePayload payload;
        long attemptGeneration;
        String rotatedOutSid = null;

        synchronized (stateLock) {
            if (mode != PresenceMode.ONLINE) {
                return;
            }
            if (!endpointRes.canSend()) {
                this.syncState = endpointRes.blockedState();
                this.onlineCount = null;
                return;
            }
            if (activeSid != null && isSidExpiredLocked(now)) {
                rotatedOutSid = activeSid;
            }
            payload = buildPayloadLocked(now, true);
            attemptGeneration = ++this.heartbeatGeneration;
        }

        if (rotatedOutSid != null && !Objects.equals(rotatedOutSid, payload.sid())) {
            transport.sendLeave(endpointRes.endpoint(), rotatedOutSid);
            if (shuttingDown) {
                return;
            }
        }

        HeartbeatTransportResult result = transport.sendHeartbeat(endpointRes.endpoint(), payload);
        long finishedAt = clock.millis();

        synchronized (stateLock) {
            if (mode != PresenceMode.ONLINE
                    || !Objects.equals(this.activeSid, payload.sid())
                    || this.heartbeatGeneration != attemptGeneration) {
                return;
            }
            if (result.ok()) {
                this.onlineCount = result.onlineCount();
                this.windowMinutes = result.windowMinutes();
                this.syncState = SyncState.OK;
                this.lastSyncSuccessMs = finishedAt;
                this.lastSyncAtIso = Instant.ofEpochMilli(finishedAt).toString();
                this.consecutiveFailures = 0;
                this.nextDueMs = finishedAt + computeNormalIntervalWithJitter();
            } else {
                this.consecutiveFailures = Math.min(this.consecutiveFailures + 1, 10);
                this.syncState = SyncState.UNREACHABLE;
                this.onlineCount = null;
                this.nextDueMs = finishedAt + computeBackoffDelayMs(this.consecutiveFailures);
            }
        }
    }

    String getCurrentInMemorySidForTest() {
        synchronized (stateLock) {
            return activeSid;
        }
    }

    private PresencePayload buildPayloadLocked(long nowMs, boolean createSidIfOnline) {
        String sidToUse = PresenceModels.PLACEHOLDER_SID;
        if (mode == PresenceMode.ONLINE) {
            if (createSidIfOnline) {
                sidToUse = ensureActiveSidLocked(nowMs);
            } else if (activeSid != null && !isSidExpiredLocked(nowMs)) {
                sidToUse = activeSid;
            }
        }
        return new PresencePayload(sidToUse, appVersion, osToken, archToken, distToken);
    }

    private String ensureActiveSidLocked(long nowMs) {
        if (activeSid == null || isSidExpiredLocked(nowMs)) {
            activeSid = UUID.randomUUID().toString();
            sidCreatedAtMs = nowMs;
        }
        return activeSid;
    }

    private boolean isSidExpiredLocked(long nowMs) {
        return sidCreatedAtMs <= 0L || (nowMs - sidCreatedAtMs) >= SID_ROTATION_MS;
    }

    private SyncState resolveDisplayedSyncStateLocked(EndpointResolution res) {
        if (mode != PresenceMode.ONLINE) {
            return SyncState.OFFLINE;
        }
        if (!res.canSend()) {
            return res.blockedState();
        }
        return syncState == SyncState.OFFLINE ? SyncState.PENDING : syncState;
    }

    private SyncState evaluateIdleOnlineState() {
        EndpointResolution res = resolveEffectiveEndpoint();
        return res.canSend() ? SyncState.PENDING : res.blockedState();
    }

    private record EndpointResolution(String endpoint, SyncState blockedState) {
        boolean canSend() {
            return blockedState == null && endpoint != null && !endpoint.isBlank();
        }
    }

    private EndpointResolution resolveEffectiveEndpoint() {
        ZeQiRuntimeProperties.PresenceProperties props = runtimeProperties.getPresence();
        if (props == null || !props.isEnabled()) {
            return new EndpointResolution("", SyncState.NOT_CONFIGURED);
        }
        if (runtimeProperties.getResolvedRunMode() == RunMode.DEV && !props.isAllowInDevMode()) {
            return new EndpointResolution(props.getEndpoint(), SyncState.DEV_SKIPPED);
        }
        if (!explicitEnvEndpoint.isBlank()) {
            return transport.isAllowedEndpoint(explicitEnvEndpoint)
                    ? new EndpointResolution(explicitEnvEndpoint, null)
                    : new EndpointResolution("", SyncState.NOT_CONFIGURED);
        }
        PresenceConfigSnapshot snap;
        try {
            snap = configService.getPresenceConfigSnapshot();
            if (snap != null) {
                this.lastKnownConfigSnapshot = snap;
            }
        } catch (Exception e) {
            PresenceConfigSnapshot cached = this.lastKnownConfigSnapshot;
            if (cached != null && Boolean.FALSE.equals(cached.manifestEnabled())) {
                return new EndpointResolution("", SyncState.DISABLED_BY_MANIFEST);
            }
            log.debug("读取在线状态配置异常，暂缓本次外发以免绕过停发指令: {}", e.getMessage());
            return new EndpointResolution("", SyncState.UNREACHABLE);
        }
        if (snap != null && Boolean.FALSE.equals(snap.manifestEnabled())) {
            return new EndpointResolution("", SyncState.DISABLED_BY_MANIFEST);
        }
        if (snap != null && snap.manifestEndpoint() != null && !snap.manifestEndpoint().isBlank()
                && transport.isAllowedEndpoint(snap.manifestEndpoint())) {
            return new EndpointResolution(snap.manifestEndpoint().trim(), null);
        }
        String fallback = props.getEndpoint() != null ? props.getEndpoint().trim() : "";
        if (transport.isAllowedEndpoint(fallback)) {
            return new EndpointResolution(fallback, null);
        }
        return new EndpointResolution("", SyncState.NOT_CONFIGURED);
    }

    private long computeNormalIntervalWithJitter() {
        int mins = Math.max(1, runtimeProperties.getPresence().getHeartbeatIntervalMinutes());
        long base = mins * 60_000L;
        long jitter = ThreadLocalRandom.current().nextLong(-JITTER_MILLIS, JITTER_MILLIS + 1);
        return Math.max(60_000L, base + jitter);
    }

    long computeBackoffDelayMs(int failures) {
        int baseMins = Math.max(1, runtimeProperties.getPresence().getHeartbeatIntervalMinutes());
        long baseMs = baseMins * 60_000L;
        int shift = Math.max(0, Math.min(failures - 1, 4));
        return Math.min(MAX_BACKOFF_MS, baseMs << shift);
    }

    private static String resolveVersion(ObjectProvider<BuildProperties> provider, String fallback) {
        BuildProperties bp = provider != null ? provider.getIfAvailable() : null;
        if (bp != null && bp.getVersion() != null && !bp.getVersion().isBlank()) {
            return bp.getVersion().trim();
        }
        return fallback != null ? fallback.trim() : "0.0.0";
    }

    static String sanitizeVersion(String raw) {
        if (raw == null) return "0.0.0";
        String s = raw.trim().toLowerCase(Locale.ROOT);
        if (s.startsWith("v")) s = s.substring(1);
        return VERSION_RE.matcher(s).matches() ? s : "0.0.0";
    }

    static String detectOs() {
        String name = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (name.contains("win")) return "win";
        if (name.contains("mac") || name.contains("darwin")) return "mac";
        if (name.contains("linux") || name.contains("nux")) return "linux";
        return "other";
    }

    static String detectArch() {
        String arch = System.getProperty("os.arch", "").toLowerCase(Locale.ROOT);
        if (arch.contains("aarch64") || arch.contains("arm64")) return "arm64";
        if (arch.contains("amd64") || arch.contains("x86_64") || arch.equals("x64")) return "x64";
        return "other";
    }

    static String detectDist(RunMode runMode) {
        if (runMode == RunMode.DESKTOP) {
            return "desktop";
        }
        if (runMode == RunMode.SERVER) {
            boolean docker = "true".equalsIgnoreCase(System.getenv("ZEQI_DOCKER"))
                    || Files.exists(Path.of("/.dockerenv"));
            return docker ? "docker" : "server";
        }
        return "other";
    }
}
