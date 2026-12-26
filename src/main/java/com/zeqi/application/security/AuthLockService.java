package com.zeqi.application.security;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.AsyncContext;
import jakarta.servlet.AsyncEvent;
import jakarta.servlet.AsyncListener;
import jakarta.servlet.http.Cookie;
import jakarta.servlet.http.HttpServletRequest;
import lombok.Data;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.event.ContextClosedEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.ResponseCookie;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 择栖（ZeQi）全端统一 Web 访问密码锁服务（纯 JDK 21 零重依赖）。
 * <p>
 * 核心能力：
 * <ul>
 *     <li>密码采用 {@code PBKDF2WithHmacSHA256}（210,000 次迭代 + 16 字节随机盐）存储于独立文件 {@code auth-lock.json}（0600 权限），
 *         与业务 SQLite 库物理隔离且不进入脱敏模板库白名单；</li>
 *     <li>配置文件存在但损坏/不可读时严格 Fail-Closed 保持锁定保护，绝不静默降级为免密或未初始化；</li>
 *     <li>所有配置变更均采用“先构造候选状态并原子写盘，成功后才提交内存状态并撤销旧会话与活跃 SSE 长连接”事务顺序；</li>
 *     <li>支持桌面端（DEV / DESKTOP）默认免密、手动开关，以及服务端（SERVER / NAS）默认强制开启与一次性初始化口令（{@code setup-token.txt}）归属确认；</li>
 *     <li>支持 3 种零数据丢失本地重置方式：删除 {@code auth-lock.json}、放置 {@code reset-password.txt}（启动生效后自动销毁）、
 *         以及环境变量 {@code ZEQI_ACCESS_PASSWORD} / {@code ZEQI_RESET_PASSWORD}（采用独立随机盐 PBKDF2 指纹对比防普通重启覆盖网页改密）；</li>
 *     <li>会话 Cookie（{@code HttpOnly; SameSite=Lax}）仅落盘 Token 的 SHA-256 哈希，支持 7 天免重复输入与服务端/浏览器 Cookie 同步滑动续期；</li>
 *     <li>登录与服务端首启设密口令均内置单 IP + 全局双维度防暴力破解锁定。</li>
 * </ul>
 */
@Slf4j
@Service
public class AuthLockService {

    public static final String SESSION_COOKIE_NAME = "ZEQI_SESSION";
    public static final String CSRF_HEADER_NAME = "X-ZeQi-Request";
    public static final String CSRF_HEADER_VALUE = "1";

    public static final int MIN_PASSWORD_LENGTH = 8;
    public static final int MAX_PASSWORD_LENGTH = 64;

    private static final String PBKDF2_ALGORITHM = "PBKDF2WithHmacSHA256";
    static final int DEFAULT_PBKDF2_ITERATIONS = 210_000;
    private static final int MIN_VALID_PBKDF2_ITERATIONS = 10_000;
    private static final int PBKDF2_KEY_BITS = 256;
    private static final int SALT_BYTES = 16;
    private static final int SESSION_TOKEN_BYTES = 32;

    private static final int MAX_IP_FAILURES = 5;
    private static final int MAX_GLOBAL_FAILURES = 15;
    private static final Duration LOCKOUT_DURATION = Duration.ofMinutes(5);
    private static final Duration SESSION_ONLY_TTL = Duration.ofHours(24);
    private static final Duration SLIDING_REFRESH_THRESHOLD = Duration.ofMinutes(30);
    private static final int MAX_ACTIVE_SESSIONS = 32;
    private static final long MAX_RESET_FILE_BYTES = 4096;

    private static final String UNLOCKED_STREAM_KEY = "__unlocked__";
    private static final char[] SETUP_TOKEN_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789".toCharArray();

    private static final Set<PosixFilePermission> OWNER_READ_WRITE = EnumSet.of(
            PosixFilePermission.OWNER_READ,
            PosixFilePermission.OWNER_WRITE
    );

    private static final ObjectMapper MAPPER = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);

    private final ZeQiRuntimeProperties runtimeProperties;
    private final Clock clock;
    private final int pbkdf2Iterations;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Object stateLock = new Object();

    private AuthLockState lockState = new AuthLockState();
    private boolean configCorrupted = false;
    private String activeSetupToken = null;
    private final Map<String, SessionRecord> sessions = new LinkedHashMap<>();
    private final Map<String, FailureTracker> ipFailures = new LinkedHashMap<>();
    private FailureTracker globalFailures = new FailureTracker();
    private final ConcurrentHashMap<String, Set<AsyncContext>> activeAsyncStreams = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Set<AutoCloseable>> activeSessionCloseables = new ConcurrentHashMap<>();
    private volatile boolean initialized;
    private volatile boolean shuttingDown = false;

    @Autowired
    public AuthLockService(ZeQiRuntimeProperties runtimeProperties) {
        this(runtimeProperties, Clock.systemUTC(), DEFAULT_PBKDF2_ITERATIONS);
    }

    AuthLockService(ZeQiRuntimeProperties runtimeProperties, Clock clock, int pbkdf2Iterations) {
        this.runtimeProperties = runtimeProperties != null ? runtimeProperties : new ZeQiRuntimeProperties();
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.pbkdf2Iterations = Math.max(MIN_VALID_PBKDF2_ITERATIONS, pbkdf2Iterations);
    }

    @PostConstruct
    public void initialize() {
        synchronized (stateLock) {
            loadLockStateLocked();

            applyLocalResetFileIfPresentLocked();
            applyEnvResetIfRequestedLocked();
            applyEnvPasswordIfChangedLocked();

            if (!configCorrupted) {
                loadSessionsLocked();
                pruneExpiredSessionsLocked();
            } else {
                sessions.clear();
            }

            syncSetupTokenLocked();

            if (isAuthDisabledByConfig()) {
                log.warn("警告：已通过 ZEQI_AUTH_MODE=off 显式关闭内置访问密码锁，请确保实例仅在可信内网或已由反向代理提供强身份认证！");
            } else if (configCorrupted) {
                log.error("访问密码配置文件 {} 损坏或不可读取，已保持锁定保护模式；请删除 {} 或放置 {} 重启恢复",
                        runtimeProperties.resolveAuthLockFile().getFileName(),
                        runtimeProperties.resolveAuthLockFile().getFileName(),
                        runtimeProperties.resolveAuthResetFile().getFileName());
            } else if (isSetupRequiredLocked()) {
                log.info("访问密码锁已就绪（mode={}）：尚未设置访问密码，首次打开工作台将引导完成初始设密",
                        runtimeProperties.getResolvedRunMode().name());
            } else if (isLockActiveLocked()) {
                log.info("访问密码锁已启用（mode={}, sessions={}）",
                        runtimeProperties.getResolvedRunMode().name(), sessions.size());
            }
            initialized = true;
        }
    }

    private void ensureInitializedLocked() {
        if (!initialized) {
            initialize();
        }
    }

    public boolean isAuthDisabledByConfig() {
        String raw = runtimeProperties.getAuth() != null ? runtimeProperties.getAuth().getMode() : "";
        if (raw == null) return false;
        String m = raw.trim().toLowerCase(Locale.ROOT);
        return "off".equals(m) || "disabled".equals(m) || "false".equals(m);
    }

    public boolean isLockRequiredByMode() {
        if (isAuthDisabledByConfig()) {
            return false;
        }
        String raw = runtimeProperties.getAuth() != null ? runtimeProperties.getAuth().getMode() : "";
        if (raw != null) {
            String m = raw.trim().toLowerCase(Locale.ROOT);
            if ("required".equals(m) || "on".equals(m) || "true".equals(m)) {
                return true;
            }
        }
        return runtimeProperties.getResolvedRunMode() == ZeQiRuntimeProperties.RunMode.SERVER;
    }

    public boolean isServerMode() {
        return runtimeProperties.getResolvedRunMode() == ZeQiRuntimeProperties.RunMode.SERVER;
    }

    public boolean isTrustProxyEnabled() {
        return runtimeProperties.getAuth() != null && runtimeProperties.getAuth().isTrustProxy();
    }

    public int getSessionTtlDays() {
        int raw = runtimeProperties.getAuth() != null ? runtimeProperties.getAuth().getSessionTtlDays() : 7;
        return Math.max(1, Math.min(90, raw));
    }

    public boolean isConfigCorrupted() {
        synchronized (stateLock) {
            ensureInitializedLocked();
            return !isAuthDisabledByConfig() && configCorrupted;
        }
    }

    public boolean isLockActive() {
        synchronized (stateLock) {
            ensureInitializedLocked();
            return isLockActiveLocked();
        }
    }

    public boolean isSetupRequired() {
        synchronized (stateLock) {
            ensureInitializedLocked();
            return isSetupRequiredLocked();
        }
    }

    private boolean isPasswordConfiguredLocked() {
        return !configCorrupted
                && lockState.getSaltBase64() != null && !lockState.getSaltBase64().isBlank()
                && lockState.getHashBase64() != null && !lockState.getHashBase64().isBlank();
    }

    private boolean isLockActiveLocked() {
        if (isAuthDisabledByConfig()) {
            return false;
        }
        return configCorrupted || isLockRequiredByMode() || lockState.isEnabled();
    }

    private boolean isSetupRequiredLocked() {
        if (isAuthDisabledByConfig() || configCorrupted) {
            return false;
        }
        return isLockActiveLocked() && !isPasswordConfiguredLocked();
    }

    private boolean isSetupTokenRequiredLocked() {
        return isSetupRequiredLocked() && isServerMode();
    }

    public AuthStatusDto getStatus(HttpServletRequest request) {
        String rawToken = extractSessionToken(request);
        List<String> revoked = new ArrayList<>();
        AuthStatusDto dto;
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (!configCorrupted) {
                revoked.addAll(pruneExpiredSessionsLocked());
            }
            boolean corrupted = !isAuthDisabledByConfig() && configCorrupted;
            boolean active = isLockActiveLocked();
            boolean configured = isPasswordConfiguredLocked();
            boolean setupRequired = !corrupted && active && !configured;
            boolean authenticated = !corrupted
                    && (!active || (configured && validateSessionTokenLocked(rawToken, false, revoked).authenticated()));
            dto = buildStatusLocked(active, configured, setupRequired, authenticated, corrupted);
        }
        revokeAsyncStreamsForSessions(revoked);
        return dto;
    }

    public AuthStatusDto getStatusAssumingAuthenticated() {
        List<String> revoked = new ArrayList<>();
        AuthStatusDto dto;
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (!configCorrupted) {
                revoked.addAll(pruneExpiredSessionsLocked());
            }
            boolean corrupted = !isAuthDisabledByConfig() && configCorrupted;
            boolean active = isLockActiveLocked();
            boolean configured = isPasswordConfiguredLocked();
            boolean setupRequired = !corrupted && active && !configured;
            dto = buildStatusLocked(active, configured, setupRequired, !corrupted, corrupted);
        }
        revokeAsyncStreamsForSessions(revoked);
        return dto;
    }

    private AuthStatusDto buildStatusLocked(
            boolean active,
            boolean configured,
            boolean setupRequired,
            boolean authenticated,
            boolean corrupted
    ) {
        int visibleSessions = (!corrupted && (authenticated || !active)) ? sessions.size() : 0;
        boolean setupTokenRequired = !corrupted && setupRequired && isServerMode();
        return new AuthStatusDto(
                runtimeProperties.getResolvedRunMode().name(),
                active,
                isLockRequiredByMode(),
                isAuthDisabledByConfig(),
                configured,
                setupRequired,
                authenticated,
                !corrupted && active && !isLockRequiredByMode(),
                MIN_PASSWORD_LENGTH,
                MAX_PASSWORD_LENGTH,
                getSessionTtlDays(),
                visibleSessions,
                runtimeProperties.resolveAuthLockFile().getFileName().toString(),
                runtimeProperties.resolveAuthResetFile().getFileName().toString(),
                corrupted,
                setupTokenRequired,
                runtimeProperties.resolveAuthSetupTokenFile().getFileName().toString()
        );
    }

    public boolean authenticateRequest(HttpServletRequest request) {
        return authenticateRequestWithDetails(request, true).authenticated();
    }

    public AuthRequestOutcome authenticateRequestWithDetails(HttpServletRequest request, boolean allowSlidingRefresh) {
        return authenticateRawTokenWithDetails(extractSessionToken(request), allowSlidingRefresh);
    }

    /**
     * 基于原始 Cookie 请求头校验当前会话（供 WebSocket 握手复用密码锁鉴权）。
     */
    public AuthRequestOutcome authenticateCookieHeader(String cookieHeader) {
        return authenticateRawTokenWithDetails(extractSessionTokenFromHeader(cookieHeader), false);
    }

    private AuthRequestOutcome authenticateRawTokenWithDetails(String rawToken, boolean allowSlidingRefresh) {
        List<String> revoked = new ArrayList<>();
        AuthRequestOutcome outcome;
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (isAuthDisabledByConfig()) {
                return AuthRequestOutcome.unlocked();
            }
            if (configCorrupted) {
                return AuthRequestOutcome.unauthenticated();
            }
            if (!isLockActiveLocked()) {
                return AuthRequestOutcome.unlocked();
            }
            if (!isPasswordConfiguredLocked() || rawToken == null || rawToken.isBlank()) {
                return AuthRequestOutcome.unauthenticated();
            }
            outcome = validateSessionTokenLocked(rawToken, allowSlidingRefresh, revoked);
        }
        revokeAsyncStreamsForSessions(revoked);
        return outcome;
    }

    static String extractSessionTokenFromHeader(String cookieHeader) {
        if (cookieHeader == null || cookieHeader.isBlank()) {
            return null;
        }
        String[] parts = cookieHeader.split(";");
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String name = part.substring(0, eq).trim();
            if (SESSION_COOKIE_NAME.equals(name)) {
                String value = part.substring(eq + 1).trim();
                if (!value.isEmpty()) {
                    return value;
                }
            }
        }
        return null;
    }

    /**
     * 定期清理已自然过期的会话，并同步关闭其尚未断开的 SSE / 异步长连接。
     */
    @Scheduled(fixedDelay = 60_000)
    public void evictExpiredSessionsAndStreams() {
        List<String> revoked;
        synchronized (stateLock) {
            if (!initialized || configCorrupted || isAuthDisabledByConfig() || !isLockActiveLocked()) {
                return;
            }
            revoked = pruneExpiredSessionsLocked();
        }
        revokeAsyncStreamsForSessions(revoked);
    }

    public boolean resolveCurrentSessionRememberMe(HttpServletRequest request, boolean fallback) {
        String rawToken = extractSessionToken(request);
        if (rawToken == null || rawToken.isBlank()) {
            return fallback;
        }
        String tokenHash = sha256Hex(rawToken);
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (configCorrupted) {
                return fallback;
            }
            SessionRecord record = sessions.get(tokenHash);
            if (record != null
                    && record.getEpoch() == lockState.getSessionEpoch()
                    && record.getExpiresAtMs() > clock.millis()) {
                return record.isRememberMe();
            }
            return fallback;
        }
    }

    /**
     * 登记当前已通过鉴权（或桌面免密态）的 Servlet 异步/SSE 长连接，用于会话注销或改密时同步撤销。
     */
    public void registerAsyncStream(String sessionTokenHash, AsyncContext asyncContext) {
        if (asyncContext == null) {
            return;
        }
        if (shuttingDown) {
            completeAsyncQuietly(asyncContext);
            return;
        }
        String key = (sessionTokenHash != null && !sessionTokenHash.isBlank())
                ? sessionTokenHash
                : UNLOCKED_STREAM_KEY;
        activeAsyncStreams.compute(key, (k, existing) -> {
            Set<AsyncContext> bucket = existing != null ? existing : ConcurrentHashMap.newKeySet();
            bucket.add(asyncContext);
            return bucket;
        });
        if (shuttingDown) {
            removeAsyncStream(key, asyncContext);
            completeAsyncQuietly(asyncContext);
            return;
        }
        try {
            asyncContext.addListener(new AsyncListener() {
                private void cleanup() {
                    removeAsyncStream(key, asyncContext);
                }

                @Override
                public void onComplete(AsyncEvent event) {
                    cleanup();
                }

                @Override
                public void onTimeout(AsyncEvent event) {
                    cleanup();
                }

                @Override
                public void onError(AsyncEvent event) {
                    cleanup();
                }

                @Override
                public void onStartAsync(AsyncEvent event) {
                    // no-op
                }
            });
        } catch (Exception e) {
            removeAsyncStream(key, asyncContext);
            return;
        }

        if (!isStreamKeyStillAuthorized(key)) {
            removeAsyncStream(key, asyncContext);
            completeAsyncQuietly(asyncContext);
        }
    }

    private boolean isStreamKeyStillAuthorized(String key) {
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (isAuthDisabledByConfig()) {
                return true;
            }
            if (configCorrupted) {
                return false;
            }
            if (!isLockActiveLocked()) {
                return true;
            }
            if (UNLOCKED_STREAM_KEY.equals(key)) {
                return false;
            }
            SessionRecord record = sessions.get(key);
            return record != null
                    && record.getEpoch() == lockState.getSessionEpoch()
                    && record.getExpiresAtMs() > clock.millis();
        }
    }

    private void removeAsyncStream(String key, AsyncContext ctx) {
        activeAsyncStreams.computeIfPresent(key, (k, bucket) -> {
            bucket.remove(ctx);
            return bucket.isEmpty() ? null : bucket;
        });
    }

    private void revokeAsyncStreamsForSessions(List<String> sessionTokenHashes) {
        if (sessionTokenHashes == null || sessionTokenHashes.isEmpty()) {
            return;
        }
        for (String hash : sessionTokenHashes) {
            revokeAsyncStreamsForSession(hash);
        }
    }

    /**
     * 登记与当前会话绑定的可关闭长连接（如远程浏览器 WebSocket 隧道），
     * 在锁屏、改密、下线全部设备、会话过期或超上限踢出时立即关闭。
     *
     * @return 取消登记句柄（连接自然关闭时调用以释放引用）
     */
    public AutoCloseable registerSessionCloseable(String sessionTokenHash, AutoCloseable resource) {
        if (resource == null) {
            return () -> {};
        }
        if (shuttingDown) {
            closeQuietly(resource);
            return () -> {};
        }
        String key = (sessionTokenHash != null && !sessionTokenHash.isBlank())
                ? sessionTokenHash
                : UNLOCKED_STREAM_KEY;
        activeSessionCloseables.compute(key, (k, existing) -> {
            Set<AutoCloseable> bucket = existing != null ? existing : ConcurrentHashMap.newKeySet();
            bucket.add(resource);
            return bucket;
        });

        if (shuttingDown || !isStreamKeyStillAuthorized(key)) {
            removeSessionCloseable(key, resource);
            closeQuietly(resource);
            return () -> {};
        }
        return () -> removeSessionCloseable(key, resource);
    }

    private void removeSessionCloseable(String key, AutoCloseable resource) {
        activeSessionCloseables.computeIfPresent(key, (k, bucket) -> {
            bucket.remove(resource);
            return bucket.isEmpty() ? null : bucket;
        });
    }

    private static void closeQuietly(AutoCloseable resource) {
        if (resource == null) {
            return;
        }
        try {
            resource.close();
        } catch (Exception ignored) {
        }
    }

    private void revokeAsyncStreamsForSession(String sessionTokenHash) {
        if (sessionTokenHash == null || sessionTokenHash.isBlank()) {
            return;
        }
        Set<AsyncContext> contexts = activeAsyncStreams.remove(sessionTokenHash);
        if (contexts != null && !contexts.isEmpty()) {
            for (AsyncContext ctx : contexts) {
                completeAsyncQuietly(ctx);
            }
        }
        Set<AutoCloseable> closeables = activeSessionCloseables.remove(sessionTokenHash);
        if (closeables != null && !closeables.isEmpty()) {
            for (AutoCloseable resource : closeables) {
                closeQuietly(resource);
            }
        }
    }

    /**
     * 在 Spring 容器停机最早阶段（{@link ContextClosedEvent}，早于 Tomcat {@code WebServerGracefulShutdownLifecycle}）
     * 主动释放所有活跃内存 SSE 异步流与远程画布 WebSocket，避免永不超时的 {@code SseEmitter(0L)} 阻塞优雅停机直至被容器强杀；
     * 仅断开内存通道，绝不清除磁盘持久化登录会话，确保重启后免重新输入密码。
     */
    @EventListener(ContextClosedEvent.class)
    public void onApplicationContextClosed() {
        shuttingDown = true;
        int released = revokeAllAsyncStreams();
        if (released > 0) {
            log.info("停机阶段已提前释放 {} 条活跃 SSE/WebSocket 长连接，确保优雅停机与浏览器/数据库正常收尾", released);
        }
    }

    private int revokeAllAsyncStreams() {
        int released = 0;
        List<AsyncContext> toClose = new ArrayList<>();
        for (String key : List.copyOf(activeAsyncStreams.keySet())) {
            Set<AsyncContext> contexts = activeAsyncStreams.remove(key);
            if (contexts != null) {
                toClose.addAll(contexts);
            }
        }
        for (AsyncContext ctx : toClose) {
            completeAsyncQuietly(ctx);
            released++;
        }
        List<AutoCloseable> resourcesToClose = new ArrayList<>();
        for (String key : List.copyOf(activeSessionCloseables.keySet())) {
            Set<AutoCloseable> closeables = activeSessionCloseables.remove(key);
            if (closeables != null) {
                resourcesToClose.addAll(closeables);
            }
        }
        for (AutoCloseable resource : resourcesToClose) {
            closeQuietly(resource);
            released++;
        }
        return released;
    }

    private static void completeAsyncQuietly(AsyncContext ctx) {
        try {
            ctx.complete();
        } catch (Exception ignored) {
            // 连接可能已先由客户端或容器关闭
        }
    }

    public SetupOutcome setupInitialPassword(String newPassword, boolean rememberMe, String setupToken, String clientKey) {
        String normalizedClient = (clientKey == null || clientKey.isBlank()) ? "unknown" : clientKey.trim();
        SetupOutcome outcome;
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (isAuthDisabledByConfig()) {
                throw new IllegalStateException("当前环境已通过 ZEQI_AUTH_MODE=off 关闭内置密码锁");
            }
            if (configCorrupted) {
                throw new IllegalStateException(buildCorruptedRecoveryMessage());
            }
            if (isPasswordConfiguredLocked() && isLockActiveLocked()) {
                throw new IllegalStateException("访问密码已完成初始化，请直接输入密码登录");
            }
            if (isSetupTokenRequiredLocked()) {
                long retryAfter = getLockoutRemainingSecondsLocked(normalizedClient);
                if (retryAfter > 0) {
                    return SetupOutcome.lockedOut(retryAfter);
                }
                if (setupToken == null || setupToken.isBlank()) {
                    throw new IllegalArgumentException("请输入服务端一次性初始化口令（可在容器日志或 "
                            + runtimeProperties.resolveAuthSetupTokenFile().getFileName() + " 中查看）");
                }
                if (!verifySetupTokenLocked(setupToken)) {
                    FailureOutcome failure = recordFailureLocked(normalizedClient);
                    if (failure.lockoutSeconds() > 0) {
                        log.warn("服务端初始化口令连续验证失败，已临时锁定 {} 秒（client={}）",
                                failure.lockoutSeconds(), normalizedClient);
                        return SetupOutcome.lockedOut(failure.lockoutSeconds());
                    }
                    return SetupOutcome.invalidToken(failure.remainingAttempts());
                }
            }

            validatePasswordPolicy(newPassword);

            AuthLockState nextState = buildNewPasswordStateLocked(newPassword, true, true, false, null);
            persistLockStateOrThrow(nextState);

            this.lockState = nextState;
            this.configCorrupted = false;
            this.sessions.clear();
            clearAllFailuresLocked();
            clearSetupTokenLocked();
            String token = issueSessionLocked(rememberMe);
            log.info("已完成访问密码初始设置（mode={}, rememberMe={}）",
                    runtimeProperties.getResolvedRunMode().name(), rememberMe);
            outcome = SetupOutcome.success(token, rememberMe);
        }
        revokeAllAsyncStreams();
        return outcome;
    }

    public AuthActionResult enableLock(String newPassword, boolean rememberMe) {
        validatePasswordPolicy(newPassword);
        AuthActionResult result;
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (isAuthDisabledByConfig()) {
                throw new IllegalStateException("当前环境已通过 ZEQI_AUTH_MODE=off 关闭内置密码锁");
            }
            if (configCorrupted) {
                throw new IllegalStateException(buildCorruptedRecoveryMessage());
            }
            if (isLockActiveLocked() && isPasswordConfiguredLocked()) {
                throw new IllegalStateException("访问密码锁已处于开启状态，如需调整请使用修改密码");
            }
            AuthLockState nextState = buildNewPasswordStateLocked(newPassword, true, true, false, null);
            persistLockStateOrThrow(nextState);

            this.lockState = nextState;
            this.configCorrupted = false;
            this.sessions.clear();
            clearAllFailuresLocked();
            clearSetupTokenLocked();
            String token = issueSessionLocked(rememberMe);
            log.info("已开启访问密码锁（mode={}）", runtimeProperties.getResolvedRunMode().name());
            result = new AuthActionResult(token, rememberMe);
        }
        revokeAllAsyncStreams();
        return result;
    }

    public LoginOutcome login(String password, boolean rememberMe, String clientKey) {
        String normalizedClient = (clientKey == null || clientKey.isBlank()) ? "unknown" : clientKey.trim();
        List<String> revoked = new ArrayList<>();
        LoginOutcome outcome;
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (isAuthDisabledByConfig()) {
                return LoginOutcome.success(null, false);
            }
            if (configCorrupted) {
                return LoginOutcome.corrupted();
            }
            if (!isLockActiveLocked()) {
                return LoginOutcome.success(null, false);
            }
            if (!isPasswordConfiguredLocked()) {
                return LoginOutcome.needsSetup();
            }

            long retryAfter = getLockoutRemainingSecondsLocked(normalizedClient);
            if (retryAfter > 0) {
                return LoginOutcome.lockedOut(retryAfter);
            }

            if (password == null || password.isEmpty() || !verifyPasswordLocked(password)) {
                FailureOutcome failure = recordFailureLocked(normalizedClient);
                if (failure.lockoutSeconds() > 0) {
                    log.warn("访问密码连续验证失败，已临时锁定 {} 秒（client={}）", failure.lockoutSeconds(), normalizedClient);
                    return LoginOutcome.lockedOut(failure.lockoutSeconds());
                }
                return LoginOutcome.invalidCredentials(failure.remainingAttempts());
            }

            clearFailuresLocked(normalizedClient);
            String token = issueSessionLocked(rememberMe, revoked);
            outcome = LoginOutcome.success(token, rememberMe);
        }
        revokeAsyncStreamsForSessions(revoked);
        return outcome;
    }

    public void disableLock(String currentPassword) {
        boolean revoked = false;
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (configCorrupted) {
                throw new IllegalStateException(buildCorruptedRecoveryMessage());
            }
            if (isLockRequiredByMode()) {
                throw new IllegalStateException("当前服务端模式默认强制启用访问密码锁；如前方已有反代鉴权，请显式配置 ZEQI_AUTH_MODE=off");
            }
            if (!isLockActiveLocked()) {
                return;
            }
            if (isPasswordConfiguredLocked() && (currentPassword == null || !verifyPasswordLocked(currentPassword))) {
                throw new IllegalArgumentException("当前密码不正确，无法关闭密码锁");
            }

            AuthLockState nextState = lockState.copy();
            nextState.setEnabled(false);
            nextState.setSaltBase64(null);
            nextState.setHashBase64(null);
            nextState.setSessionEpoch(lockState.getSessionEpoch() + 1);
            nextState.setUpdatedAt(Instant.now(clock).toString());
            persistLockStateOrThrow(nextState);

            this.lockState = nextState;
            this.sessions.clear();
            clearAllFailuresLocked();
            persistSessionsLocked();
            revoked = true;
            log.info("已关闭访问密码锁并注销全部活跃会话");
        }
        if (revoked) {
            revokeAllAsyncStreams();
        }
    }

    public AuthActionResult changePassword(String currentPassword, String newPassword, boolean rememberMe) {
        validatePasswordPolicy(newPassword);
        AuthActionResult result;
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (isAuthDisabledByConfig()) {
                throw new IllegalStateException("当前环境已通过 ZEQI_AUTH_MODE=off 关闭内置密码锁");
            }
            if (configCorrupted) {
                throw new IllegalStateException(buildCorruptedRecoveryMessage());
            }
            if (!isPasswordConfiguredLocked()) {
                throw new IllegalStateException("尚未设置访问密码，请先完成初始设置");
            }
            if (currentPassword == null || !verifyPasswordLocked(currentPassword)) {
                throw new IllegalArgumentException("当前密码不正确");
            }
            if (verifyPasswordLocked(newPassword)) {
                throw new IllegalArgumentException("新密码不能与当前密码相同");
            }
            AuthLockState nextState = buildNewPasswordStateLocked(newPassword, true, true, false, null);
            persistLockStateOrThrow(nextState);

            this.lockState = nextState;
            this.sessions.clear();
            clearAllFailuresLocked();
            String newToken = issueSessionLocked(rememberMe);
            log.info("已修改访问密码，旧设备会话已全部失效");
            result = new AuthActionResult(newToken, rememberMe);
        }
        revokeAllAsyncStreams();
        return result;
    }

    public void logoutCurrentSession(HttpServletRequest request) {
        String rawToken = extractSessionToken(request);
        if (rawToken == null || rawToken.isBlank()) {
            return;
        }
        String hash = sha256Hex(rawToken);
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (sessions.remove(hash) != null) {
                persistSessionsLocked();
            }
        }
        revokeAsyncStreamsForSession(hash);
    }

    public void logoutAllSessions() {
        synchronized (stateLock) {
            ensureInitializedLocked();
            if (configCorrupted) {
                throw new IllegalStateException(buildCorruptedRecoveryMessage());
            }
            AuthLockState nextState = lockState.copy();
            nextState.setSessionEpoch(lockState.getSessionEpoch() + 1);
            nextState.setUpdatedAt(Instant.now(clock).toString());
            persistLockStateOrThrow(nextState);

            this.lockState = nextState;
            this.sessions.clear();
            persistSessionsLocked();
            log.info("已注销全部登录设备会话");
        }
        revokeAllAsyncStreams();
    }

    public ResponseCookie buildSessionCookie(String rawToken, boolean rememberMe, HttpServletRequest request) {
        ResponseCookie.ResponseCookieBuilder builder = ResponseCookie.from(SESSION_COOKIE_NAME, rawToken)
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .secure(isRequestHttps(request));
        if (rememberMe) {
            builder.maxAge(Duration.ofDays(getSessionTtlDays()));
        }
        return builder.build();
    }

    public ResponseCookie buildClearSessionCookie(HttpServletRequest request) {
        return ResponseCookie.from(SESSION_COOKIE_NAME, "")
                .httpOnly(true)
                .sameSite("Lax")
                .path("/")
                .secure(isRequestHttps(request))
                .maxAge(Duration.ZERO)
                .build();
    }

    public String resolveClientIp(HttpServletRequest request) {
        if (request == null) {
            return "unknown";
        }
        if (isTrustProxyEnabled()) {
            String xff = request.getHeader("X-Forwarded-For");
            if (xff != null && !xff.isBlank()) {
                String first = xff.split(",")[0].trim();
                if (!first.isEmpty() && first.length() <= 64) {
                    return first;
                }
            }
            String realIp = request.getHeader("X-Real-IP");
            if (realIp != null && !realIp.isBlank() && realIp.trim().length() <= 64) {
                return realIp.trim();
            }
        }
        String remote = request.getRemoteAddr();
        return (remote != null && !remote.isBlank()) ? remote.trim() : "unknown";
    }

    public static String extractSessionToken(HttpServletRequest request) {
        if (request == null) {
            return null;
        }
        Cookie[] cookies = request.getCookies();
        if (cookies == null) {
            return null;
        }
        for (Cookie cookie : cookies) {
            if (cookie != null && SESSION_COOKIE_NAME.equals(cookie.getName())) {
                String val = cookie.getValue();
                if (val != null && !val.isBlank()) {
                    return val.trim();
                }
            }
        }
        return null;
    }

    public static boolean isRequestHttps(HttpServletRequest request) {
        if (request == null) {
            return false;
        }
        if (request.isSecure()) {
            return true;
        }
        String proto = request.getHeader("X-Forwarded-Proto");
        if (proto != null) {
            String first = proto.split(",")[0].trim();
            return "https".equalsIgnoreCase(first);
        }
        return false;
    }

    public static void validatePasswordPolicy(String password) {
        if (password == null || password.isEmpty()) {
            throw new IllegalArgumentException("请输入访问密码");
        }
        if (password.isBlank()) {
            throw new IllegalArgumentException("访问密码不能全部为空格");
        }
        if (password.length() < MIN_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("访问密码长度至少为 " + MIN_PASSWORD_LENGTH + " 位");
        }
        if (password.length() > MAX_PASSWORD_LENGTH) {
            throw new IllegalArgumentException("访问密码长度不能超过 " + MAX_PASSWORD_LENGTH + " 位");
        }
        for (int i = 0; i < password.length(); i++) {
            char c = password.charAt(i);
            if (c == '\r' || c == '\n' || c == '\0') {
                throw new IllegalArgumentException("访问密码不能包含换行或控制字符");
            }
        }
    }

    // ==================== 内部实现 ====================

    private String buildCorruptedRecoveryMessage() {
        return "访问密码配置文件 " + runtimeProperties.resolveAuthLockFile().getFileName()
                + " 已损坏或无法读取，已保持锁定保护；请删除该文件或放置 "
                + runtimeProperties.resolveAuthResetFile().getFileName() + " 并重启恢复";
    }

    private AuthLockState buildNewPasswordStateLocked(
            String rawPassword,
            boolean enable,
            boolean bumpEpoch,
            boolean updateEnvFingerprint,
            String envRawPassword
    ) {
        AuthLockState next = lockState.copy();
        byte[] salt = new byte[SALT_BYTES];
        secureRandom.nextBytes(salt);
        byte[] hash = derivePbkdf2(rawPassword, salt, pbkdf2Iterations);

        next.setVersion(1);
        next.setEnabled(enable);
        next.setAlgorithm(PBKDF2_ALGORITHM);
        next.setIterations(pbkdf2Iterations);
        next.setSaltBase64(Base64.getEncoder().encodeToString(salt));
        next.setHashBase64(Base64.getEncoder().encodeToString(hash));
        if (updateEnvFingerprint && envRawPassword != null) {
            byte[] envSalt = new byte[SALT_BYTES];
            secureRandom.nextBytes(envSalt);
            byte[] envHash = derivePbkdf2(envRawPassword, envSalt, pbkdf2Iterations);
            next.setEnvSaltBase64(Base64.getEncoder().encodeToString(envSalt));
            next.setEnvHashBase64(Base64.getEncoder().encodeToString(envHash));
            next.setEnvIterations(pbkdf2Iterations);
        }
        if (bumpEpoch) {
            next.setSessionEpoch(lockState.getSessionEpoch() + 1);
        }
        next.setUpdatedAt(Instant.now(clock).toString());
        return next;
    }

    private boolean verifyPasswordLocked(String candidate) {
        if (!isPasswordConfiguredLocked() || candidate == null) {
            return false;
        }
        return verifyPbkdf2(candidate, lockState.getSaltBase64(), lockState.getHashBase64(), lockState.getIterations());
    }

    private boolean matchesAppliedEnvPasswordLocked(String candidate) {
        if (candidate == null
                || lockState.getEnvSaltBase64() == null || lockState.getEnvSaltBase64().isBlank()
                || lockState.getEnvHashBase64() == null || lockState.getEnvHashBase64().isBlank()) {
            return false;
        }
        return verifyPbkdf2(candidate, lockState.getEnvSaltBase64(), lockState.getEnvHashBase64(), lockState.getEnvIterations());
    }

    private boolean verifyPbkdf2(String candidate, String saltBase64, String hashBase64, int storedIterations) {
        try {
            byte[] salt = Base64.getDecoder().decode(saltBase64);
            byte[] expected = Base64.getDecoder().decode(hashBase64);
            int iterations = storedIterations >= MIN_VALID_PBKDF2_ITERATIONS ? storedIterations : DEFAULT_PBKDF2_ITERATIONS;
            byte[] computed = derivePbkdf2(candidate, salt, iterations);
            return MessageDigest.isEqual(computed, expected);
        } catch (Exception e) {
            return false;
        }
    }

    private byte[] derivePbkdf2(String password, byte[] salt, int iterations) {
        PBEKeySpec spec = new PBEKeySpec(password.toCharArray(), salt, iterations, PBKDF2_KEY_BITS);
        try {
            SecretKeyFactory skf = SecretKeyFactory.getInstance(PBKDF2_ALGORITHM);
            return skf.generateSecret(spec).getEncoded();
        } catch (Exception e) {
            throw new IllegalStateException("计算访问密码哈希失败", e);
        } finally {
            spec.clearPassword();
        }
    }

    private void syncSetupTokenLocked() {
        Path tokenFile = runtimeProperties.resolveAuthSetupTokenFile();
        if (!isSetupTokenRequiredLocked()) {
            clearSetupTokenLocked();
            return;
        }
        String token = generateSetupToken();
        this.activeSetupToken = token;
        try {
            writeOwnerOnlyBytes(tokenFile, (token + System.lineSeparator()).getBytes(StandardCharsets.UTF_8));
        } catch (IOException e) {
            log.warn("写入服务端初始化口令文件 {} 失败（请直接查看下方日志中的一次性口令）: {}",
                    tokenFile.getFileName(), e.getMessage());
        }
        log.info("======================================================================");
        log.info("[择栖 ZeQi] 服务端首次访问密码初始化口令（一次性有效）: {}", token);
        log.info("也可在数据目录查看 {}；完成首次设密后该文件将自动销毁。", tokenFile.getFileName());
        log.info("======================================================================");
    }

    private void clearSetupTokenLocked() {
        this.activeSetupToken = null;
        Path tokenFile = runtimeProperties.resolveAuthSetupTokenFile();
        try {
            if (Files.exists(tokenFile, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(tokenFile)) {
                Files.deleteIfExists(tokenFile);
            }
        } catch (IOException e) {
            log.debug("清理初始化口令文件失败: {}", e.getMessage());
        }
    }

    private String generateSetupToken() {
        StringBuilder sb = new StringBuilder("ZEQI-");
        for (int g = 0; g < 3; g++) {
            if (g > 0) sb.append('-');
            for (int i = 0; i < 4; i++) {
                sb.append(SETUP_TOKEN_ALPHABET[secureRandom.nextInt(SETUP_TOKEN_ALPHABET.length)]);
            }
        }
        return sb.toString();
    }

    private boolean verifySetupTokenLocked(String candidate) {
        if (activeSetupToken == null || activeSetupToken.isBlank() || candidate == null) {
            return false;
        }
        String normalized = candidate.trim().toUpperCase(Locale.ROOT);
        return MessageDigest.isEqual(
                normalized.getBytes(StandardCharsets.UTF_8),
                activeSetupToken.getBytes(StandardCharsets.UTF_8)
        );
    }

    private String issueSessionLocked(boolean rememberMe) {
        return issueSessionLocked(rememberMe, null);
    }

    private String issueSessionLocked(boolean rememberMe, List<String> revokedOut) {
        List<String> expired = pruneExpiredSessionsLocked();
        if (revokedOut != null) {
            revokedOut.addAll(expired);
        }
        byte[] raw = new byte[SESSION_TOKEN_BYTES];
        secureRandom.nextBytes(raw);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
        String tokenHash = sha256Hex(token);
        long nowMs = clock.millis();
        long ttlMs = rememberMe
                ? Duration.ofDays(getSessionTtlDays()).toMillis()
                : SESSION_ONLY_TTL.toMillis();

        SessionRecord record = new SessionRecord();
        record.setEpoch(lockState.getSessionEpoch());
        record.setRememberMe(rememberMe);
        record.setCreatedAtMs(nowMs);
        record.setLastSeenAtMs(nowMs);
        record.setExpiresAtMs(nowMs + ttlMs);
        sessions.put(tokenHash, record);

        List<String> evicted = evictOverflowSessionsLocked();
        if (revokedOut != null) {
            revokedOut.addAll(evicted);
        }
        persistSessionsLocked();
        return token;
    }

    private AuthRequestOutcome validateSessionTokenLocked(
            String rawToken,
            boolean touchAndRefresh,
            List<String> revokedOut
    ) {
        if (rawToken == null || rawToken.isBlank()) {
            return AuthRequestOutcome.unauthenticated();
        }
        String tokenHash = sha256Hex(rawToken);
        SessionRecord record = sessions.get(tokenHash);
        if (record == null) {
            return AuthRequestOutcome.unauthenticated();
        }
        long nowMs = clock.millis();
        if (record.getEpoch() != lockState.getSessionEpoch() || record.getExpiresAtMs() <= nowMs) {
            sessions.remove(tokenHash);
            if (revokedOut != null) {
                revokedOut.add(tokenHash);
            }
            persistSessionsLocked();
            return AuthRequestOutcome.unauthenticated();
        }
        boolean cookieNeedsRefresh = false;
        if (touchAndRefresh && record.isRememberMe()) {
            if (nowMs - record.getLastSeenAtMs() >= SLIDING_REFRESH_THRESHOLD.toMillis()) {
                record.setLastSeenAtMs(nowMs);
                record.setExpiresAtMs(nowMs + Duration.ofDays(getSessionTtlDays()).toMillis());
                persistSessionsLocked();
                cookieNeedsRefresh = true;
            }
        }
        return new AuthRequestOutcome(true, tokenHash, rawToken, cookieNeedsRefresh, record.isRememberMe());
    }

    private List<String> pruneExpiredSessionsLocked() {
        long nowMs = clock.millis();
        long currentEpoch = lockState.getSessionEpoch();
        List<String> removed = new ArrayList<>();
        var iterator = sessions.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, SessionRecord> entry = iterator.next();
            SessionRecord r = entry.getValue();
            if (r == null || r.getEpoch() != currentEpoch || r.getExpiresAtMs() <= nowMs) {
                removed.add(entry.getKey());
                iterator.remove();
            }
        }
        if (!removed.isEmpty()) {
            persistSessionsLocked();
        }
        return removed;
    }

    private List<String> evictOverflowSessionsLocked() {
        List<String> evicted = new ArrayList<>();
        while (sessions.size() > MAX_ACTIVE_SESSIONS) {
            String oldestKey = sessions.entrySet().stream()
                    .min(Comparator.comparingLong(e -> e.getValue().getLastSeenAtMs()))
                    .map(Map.Entry::getKey)
                    .orElse(null);
            if (oldestKey == null) break;
            sessions.remove(oldestKey);
            evicted.add(oldestKey);
        }
        return evicted;
    }

    private long getLockoutRemainingSecondsLocked(String clientKey) {
        long nowMs = clock.millis();
        long remainingMs = 0;
        if (globalFailures.lockedUntilMs > nowMs) {
            remainingMs = Math.max(remainingMs, globalFailures.lockedUntilMs - nowMs);
        }
        FailureTracker ipTracker = ipFailures.get(clientKey);
        if (ipTracker != null && ipTracker.lockedUntilMs > nowMs) {
            remainingMs = Math.max(remainingMs, ipTracker.lockedUntilMs - nowMs);
        }
        return remainingMs > 0 ? (remainingMs + 999) / 1000 : 0;
    }

    private FailureOutcome recordFailureLocked(String clientKey) {
        long nowMs = clock.millis();
        if (globalFailures.lockedUntilMs <= nowMs && globalFailures.lockedUntilMs > 0) {
            globalFailures.failures = 0;
            globalFailures.lockedUntilMs = 0;
        }
        FailureTracker ipTracker = ipFailures.computeIfAbsent(clientKey, k -> new FailureTracker());
        if (ipTracker.lockedUntilMs <= nowMs && ipTracker.lockedUntilMs > 0) {
            ipTracker.failures = 0;
            ipTracker.lockedUntilMs = 0;
        }

        ipTracker.failures++;
        globalFailures.failures++;

        long lockoutSeconds = 0;
        if (ipTracker.failures >= MAX_IP_FAILURES) {
            ipTracker.lockedUntilMs = nowMs + LOCKOUT_DURATION.toMillis();
            ipTracker.failures = 0;
            lockoutSeconds = LOCKOUT_DURATION.toSeconds();
        }
        if (globalFailures.failures >= MAX_GLOBAL_FAILURES) {
            globalFailures.lockedUntilMs = nowMs + LOCKOUT_DURATION.toMillis();
            globalFailures.failures = 0;
            lockoutSeconds = Math.max(lockoutSeconds, LOCKOUT_DURATION.toSeconds());
        }

        if (ipFailures.size() > 256) {
            ipFailures.entrySet().removeIf(e -> e.getValue().lockedUntilMs <= nowMs && e.getValue().failures == 0);
        }

        int remaining = lockoutSeconds > 0 ? 0 : Math.max(0, MAX_IP_FAILURES - ipTracker.failures);
        return new FailureOutcome(remaining, lockoutSeconds);
    }

    private void clearFailuresLocked(String clientKey) {
        ipFailures.remove(clientKey);
        globalFailures.failures = 0;
        globalFailures.lockedUntilMs = 0;
    }

    private void clearAllFailuresLocked() {
        ipFailures.clear();
        globalFailures = new FailureTracker();
    }

    private void applyLocalResetFileIfPresentLocked() {
        Path resetFile = runtimeProperties.resolveAuthResetFile();
        try {
            if (!Files.exists(resetFile, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            if (Files.isSymbolicLink(resetFile) || !Files.isRegularFile(resetFile, LinkOption.NOFOLLOW_LINKS)) {
                log.warn("忽略非常规密码重置文件: {}", resetFile.getFileName());
                return;
            }
            if (Files.size(resetFile) > MAX_RESET_FILE_BYTES) {
                log.warn("密码重置文件过大（超过 4KB），已拒绝应用并安全删除");
                Files.deleteIfExists(resetFile);
                return;
            }

            String content = Files.readString(resetFile, StandardCharsets.UTF_8);
            // 无论后续校验是否通过，立即删除重置文件杜绝明文密码在磁盘残留
            Files.deleteIfExists(resetFile);

            String firstLine = extractFirstLine(content);
            if (firstLine.isBlank() || "OFF".equalsIgnoreCase(firstLine.trim())) {
                AuthLockState nextState = new AuthLockState();
                nextState.setEnabled(false);
                nextState.setSessionEpoch(lockState.getSessionEpoch() + 1);
                nextState.setUpdatedAt(Instant.now(clock).toString());
                persistLockStateOrThrow(nextState);

                this.lockState = nextState;
                this.configCorrupted = false;
                this.sessions.clear();
                clearAllFailuresLocked();
                persistSessionsLocked();
                log.info("已通过本地 {} 重置访问密码锁状态并自动清理该文件", resetFile.getFileName());
                return;
            }

            try {
                validatePasswordPolicy(firstLine);
                AuthLockState nextState = buildNewPasswordStateLocked(firstLine, true, true, false, null);
                persistLockStateOrThrow(nextState);

                this.lockState = nextState;
                this.configCorrupted = false;
                this.sessions.clear();
                clearAllFailuresLocked();
                persistSessionsLocked();
                log.info("已通过本地 {} 更新访问密码（全端旧会话已失效），并自动清理明文重置文件", resetFile.getFileName());
            } catch (IllegalArgumentException e) {
                log.warn("本地 {} 中的新密码不符合规则（{}），已安全删除该文件且保留原密码",
                        resetFile.getFileName(), e.getMessage());
            }
        } catch (IOException | AuthStatePersistenceException e) {
            log.warn("应用本地密码重置文件失败: {}", e.getMessage());
        }
    }

    private void applyEnvResetIfRequestedLocked() {
        if (runtimeProperties.getAuth() == null || !runtimeProperties.getAuth().isResetPassword()) {
            return;
        }
        try {
            AuthLockState nextState = new AuthLockState();
            nextState.setEnabled(false);
            nextState.setSessionEpoch(lockState.getSessionEpoch() + 1);
            nextState.setUpdatedAt(Instant.now(clock).toString());
            persistLockStateOrThrow(nextState);

            this.lockState = nextState;
            this.configCorrupted = false;
            this.sessions.clear();
            clearAllFailuresLocked();
            persistSessionsLocked();
            log.warn("已按 ZEQI_RESET_PASSWORD=true 重置访问密码，请尽快移除该环境变量以免下次重启再次重置");
        } catch (AuthStatePersistenceException e) {
            log.error("执行 ZEQI_RESET_PASSWORD 重置写盘失败: {}", e.getMessage());
        }
    }

    private void applyEnvPasswordIfChangedLocked() {
        if (configCorrupted || isAuthDisabledByConfig() || runtimeProperties.getAuth() == null) {
            return;
        }
        String rawEnvPwd = runtimeProperties.getAuth().getAccessPassword();
        if (rawEnvPwd == null || rawEnvPwd.isEmpty()) {
            return;
        }
        if (matchesAppliedEnvPasswordLocked(rawEnvPwd) && isPasswordConfiguredLocked()) {
            // 环境变量未变化，保留用户在网页端新修改的密码
            return;
        }
        try {
            validatePasswordPolicy(rawEnvPwd);
        } catch (IllegalArgumentException e) {
            log.warn("环境变量 ZEQI_ACCESS_PASSWORD 不符合密码规则（{}），已忽略", e.getMessage());
            return;
        }
        try {
            AuthLockState nextState = buildNewPasswordStateLocked(rawEnvPwd, true, true, true, rawEnvPwd);
            persistLockStateOrThrow(nextState);

            this.lockState = nextState;
            this.configCorrupted = false;
            this.sessions.clear();
            clearAllFailuresLocked();
            persistSessionsLocked();
            log.info("已从环境变量 ZEQI_ACCESS_PASSWORD 初始化/更新访问密码（后续网页改密不会被未变动的旧环境变量覆盖；建议启动后移除明文环境变量）");
        } catch (AuthStatePersistenceException e) {
            log.error("应用环境变量 ZEQI_ACCESS_PASSWORD 写盘失败: {}", e.getMessage());
        }
    }

    private void loadLockStateLocked() {
        Path file = runtimeProperties.resolveAuthLockFile();
        lockState = new AuthLockState();
        configCorrupted = false;
        try {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                configCorrupted = true;
                log.error("访问密码配置文件非常规文件（符号链接或目录），已保持锁定保护状态");
                return;
            }
            JsonNode root = MAPPER.readTree(Files.readAllBytes(file));
            if (!isRawLockJsonValid(root)) {
                configCorrupted = true;
                log.error("访问密码配置文件缺少必需字段或字段类型异常，已保持锁定保护状态");
                return;
            }
            AuthLockState loaded = MAPPER.treeToValue(root, AuthLockState.class);
            if (!isLoadedStateStructurallyValid(loaded)) {
                configCorrupted = true;
                log.error("访问密码配置文件结构异常或哈希字段缺失，已保持锁定保护状态");
                return;
            }
            lockState = loaded;
        } catch (Exception e) {
            configCorrupted = true;
            log.error("读取访问密码配置失败，已保持锁定保护状态: {}", e.getMessage());
        }
    }

    private static boolean isRawLockJsonValid(JsonNode root) {
        if (root == null || !root.isObject()) {
            return false;
        }
        JsonNode versionNode = root.get("version");
        JsonNode enabledNode = root.get("enabled");
        JsonNode epochNode = root.get("sessionEpoch");
        JsonNode updatedAtNode = root.get("updatedAt");
        if (versionNode == null || !versionNode.isIntegralNumber() || versionNode.intValue() <= 0) {
            return false;
        }
        if (enabledNode == null || !enabledNode.isBoolean()) {
            return false;
        }
        if (epochNode == null || !epochNode.isIntegralNumber() || epochNode.longValue() <= 0) {
            return false;
        }
        if (updatedAtNode == null || !updatedAtNode.isTextual() || updatedAtNode.asText().isBlank()) {
            return false;
        }
        if (enabledNode.booleanValue()) {
            JsonNode iterationsNode = root.get("iterations");
            JsonNode saltNode = root.get("saltBase64");
            JsonNode hashNode = root.get("hashBase64");
            if (iterationsNode == null || !iterationsNode.isIntegralNumber()
                    || iterationsNode.intValue() < MIN_VALID_PBKDF2_ITERATIONS) {
                return false;
            }
            if (saltNode == null || !saltNode.isTextual() || saltNode.asText().isBlank()
                    || hashNode == null || !hashNode.isTextual() || hashNode.asText().isBlank()) {
                return false;
            }
        }
        return true;
    }

    private static boolean isLoadedStateStructurallyValid(AuthLockState state) {
        if (state == null || state.getVersion() <= 0 || state.getSessionEpoch() <= 0) {
            return false;
        }
        boolean hasSalt = state.getSaltBase64() != null && !state.getSaltBase64().isBlank();
        boolean hasHash = state.getHashBase64() != null && !state.getHashBase64().isBlank();
        boolean hasEnvSalt = state.getEnvSaltBase64() != null && !state.getEnvSaltBase64().isBlank();
        boolean hasEnvHash = state.getEnvHashBase64() != null && !state.getEnvHashBase64().isBlank();
        if (hasEnvSalt != hasEnvHash) {
            return false;
        }
        if (hasEnvSalt && (!isValidNonEmptyBase64(state.getEnvSaltBase64())
                || !isValidNonEmptyBase64(state.getEnvHashBase64()))) {
            return false;
        }
        if (state.isEnabled()) {
            if (!hasSalt || !hasHash || state.getIterations() < MIN_VALID_PBKDF2_ITERATIONS) {
                return false;
            }
            return isValidNonEmptyBase64(state.getSaltBase64()) && isValidNonEmptyBase64(state.getHashBase64());
        }
        if (hasSalt != hasHash) {
            return false;
        }
        if (hasSalt) {
            return isValidNonEmptyBase64(state.getSaltBase64()) && isValidNonEmptyBase64(state.getHashBase64());
        }
        return true;
    }

    private static boolean isValidNonEmptyBase64(String value) {
        try {
            byte[] decoded = Base64.getDecoder().decode(value);
            return decoded.length > 0;
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private void persistLockStateOrThrow(AuthLockState candidate) {
        Path file = runtimeProperties.resolveAuthLockFile();
        try {
            writeOwnerOnlyJson(file, candidate);
        } catch (IOException e) {
            throw new AuthStatePersistenceException("保存访问密码配置失败，请检查数据目录写入权限: " + e.getMessage(), e);
        }
    }

    private void loadSessionsLocked() {
        sessions.clear();
        Path file = runtimeProperties.resolveAuthSessionsFile();
        try {
            if (!Files.exists(file, LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(file)
                    || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                return;
            }
            SessionStore loaded = MAPPER.readValue(Files.readAllBytes(file), SessionStore.class);
            if (loaded != null && loaded.getSessions() != null) {
                sessions.putAll(loaded.getSessions());
            }
        } catch (Exception e) {
            log.debug("读取持久化会话表失败（将重新登录）: {}", e.getMessage());
        }
    }

    private void persistSessionsLocked() {
        Path file = runtimeProperties.resolveAuthSessionsFile();
        SessionStore store = new SessionStore();
        Map<String, SessionRecord> persistentOnly = new LinkedHashMap<>();
        long nowMs = clock.millis();
        long epoch = lockState.getSessionEpoch();
        for (Map.Entry<String, SessionRecord> entry : sessions.entrySet()) {
            SessionRecord r = entry.getValue();
            if (r != null && r.isRememberMe() && r.getEpoch() == epoch && r.getExpiresAtMs() > nowMs) {
                persistentOnly.put(entry.getKey(), r);
            }
        }
        store.setSessions(persistentOnly);
        try {
            if (persistentOnly.isEmpty()) {
                if (Files.exists(file, LinkOption.NOFOLLOW_LINKS) && !Files.isSymbolicLink(file)) {
                    Files.deleteIfExists(file);
                }
                return;
            }
            writeOwnerOnlyJson(file, store);
        } catch (IOException e) {
            log.debug("持久化会话表失败（不影响内存会话）: {}", e.getMessage());
        }
    }

    private static void writeOwnerOnlyJson(Path target, Object payload) throws IOException {
        writeOwnerOnlyBytes(target, MAPPER.writeValueAsBytes(payload));
    }

    private static void writeOwnerOnlyBytes(Path target, byte[] bytes) throws IOException {
        Path parent = target.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS)
                && (Files.isSymbolicLink(target) || Files.isDirectory(target, LinkOption.NOFOLLOW_LINKS))) {
            throw new IOException("拒绝写入符号链接或目录目标");
        }
        Path temp = Files.createTempFile(parent != null ? parent : Path.of("."), ".zeqi-auth-", ".tmp");
        try {
            Files.write(temp, bytes);
            try {
                Files.setPosixFilePermissions(temp, OWNER_READ_WRITE);
            } catch (UnsupportedOperationException | IOException ignored) {
                // Windows 文件系统不支持 POSIX 权限，跳过
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    private static String extractFirstLine(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        String cleaned = text.startsWith("\uFEFF") ? text.substring(1) : text;
        int cr = cleaned.indexOf('\r');
        int lf = cleaned.indexOf('\n');
        int end = cleaned.length();
        if (cr >= 0) end = Math.min(end, cr);
        if (lf >= 0) end = Math.min(end, lf);
        return cleaned.substring(0, end);
    }

    static String sha256Hex(String input) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(md.digest(input.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 计算失败", e);
        }
    }

    // ==================== DTO / 内部状态模型 ====================

    public static class AuthStatePersistenceException extends RuntimeException {
        public AuthStatePersistenceException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class AuthLockState {
        private int version = 1;
        private boolean enabled;
        private String algorithm = PBKDF2_ALGORITHM;
        private int iterations = DEFAULT_PBKDF2_ITERATIONS;
        private String saltBase64;
        private String hashBase64;
        private String envSaltBase64;
        private String envHashBase64;
        private int envIterations;
        private long sessionEpoch = 1L;
        private String updatedAt;

        AuthLockState copy() {
            AuthLockState c = new AuthLockState();
            c.version = this.version;
            c.enabled = this.enabled;
            c.algorithm = this.algorithm;
            c.iterations = this.iterations;
            c.saltBase64 = this.saltBase64;
            c.hashBase64 = this.hashBase64;
            c.envSaltBase64 = this.envSaltBase64;
            c.envHashBase64 = this.envHashBase64;
            c.envIterations = this.envIterations;
            c.sessionEpoch = this.sessionEpoch;
            c.updatedAt = this.updatedAt;
            return c;
        }
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class SessionStore {
        private Map<String, SessionRecord> sessions = new LinkedHashMap<>();
    }

    @Data
    @JsonIgnoreProperties(ignoreUnknown = true)
    static class SessionRecord {
        private long epoch;
        private boolean rememberMe;
        private long createdAtMs;
        private long lastSeenAtMs;
        private long expiresAtMs;
    }

    private static final class FailureTracker {
        int failures;
        long lockedUntilMs;
    }

    private record FailureOutcome(int remainingAttempts, long lockoutSeconds) {
    }

    public record AuthActionResult(String sessionToken, boolean rememberMe) {
    }

    public record AuthRequestOutcome(
            boolean authenticated,
            String sessionTokenHash,
            String rawToken,
            boolean cookieNeedsRefresh,
            boolean rememberMe
    ) {
        static AuthRequestOutcome unauthenticated() {
            return new AuthRequestOutcome(false, null, null, false, false);
        }

        static AuthRequestOutcome unlocked() {
            return new AuthRequestOutcome(true, null, null, false, false);
        }
    }

    public record SetupOutcome(
            boolean success,
            boolean invalidToken,
            boolean lockedOut,
            long retryAfterSeconds,
            int remainingAttempts,
            String sessionToken,
            boolean rememberMe
    ) {
        static SetupOutcome success(String token, boolean rememberMe) {
            return new SetupOutcome(true, false, false, 0, MAX_IP_FAILURES, token, rememberMe);
        }

        static SetupOutcome invalidToken(int remainingAttempts) {
            return new SetupOutcome(false, true, false, 0, remainingAttempts, null, false);
        }

        static SetupOutcome lockedOut(long retryAfterSeconds) {
            return new SetupOutcome(false, false, true, retryAfterSeconds, 0, null, false);
        }
    }

    public record LoginOutcome(
            boolean success,
            boolean setupRequired,
            boolean configCorrupted,
            boolean lockedOut,
            long retryAfterSeconds,
            int remainingAttempts,
            String sessionToken,
            boolean rememberMe
    ) {
        static LoginOutcome success(String token, boolean rememberMe) {
            return new LoginOutcome(true, false, false, false, 0, MAX_IP_FAILURES, token, rememberMe);
        }

        static LoginOutcome needsSetup() {
            return new LoginOutcome(false, true, false, false, 0, MAX_IP_FAILURES, null, false);
        }

        static LoginOutcome corrupted() {
            return new LoginOutcome(false, false, true, false, 0, 0, null, false);
        }

        static LoginOutcome lockedOut(long retryAfterSeconds) {
            return new LoginOutcome(false, false, false, true, retryAfterSeconds, 0, null, false);
        }

        static LoginOutcome invalidCredentials(int remainingAttempts) {
            return new LoginOutcome(false, false, false, false, 0, remainingAttempts, null, false);
        }
    }

    public record AuthStatusDto(
            String runMode,
            boolean lockEnabled,
            boolean lockRequired,
            boolean authDisabledByEnv,
            boolean passwordConfigured,
            boolean setupRequired,
            boolean authenticated,
            boolean canDisableInUi,
            int minPasswordLength,
            int maxPasswordLength,
            int sessionTtlDays,
            int activeSessionCount,
            String lockFileName,
            String resetFileName,
            boolean configCorrupted,
            boolean setupTokenRequired,
            String setupTokenFileName
    ) {
    }
}
