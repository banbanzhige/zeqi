package com.zeqi.application.mcp;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zeqi.application.config.ZeQiRuntimeProperties;
import jakarta.annotation.PostConstruct;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.PosixFilePermission;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 本地 MCP Server 独立配置与高熵 Bearer Token 持久化存储（{@code data/mcp-server.json}）。
 * <p>
 * 安全设计对齐 {@link com.zeqi.application.security.AuthLockService}：
 * <ul>
 *     <li>物理隔离于 SQLite 业务库之外，绝不进入 {@code zeqi.db.template}；删除文件重启即可无损重置回默认关闭态；</li>
 *     <li>磁盘仅存 32 字节随机令牌的 SHA-256 哈希与脱敏前缀，零明文落盘，POSIX 环境下收紧为 0600 权限；</li>
 *     <li>内建恒定时间令牌比对、同 IP 防爆破限流（5 分钟 10 次失败锁定 5 分钟）及实网探索 30 秒全局节流。</li>
 * </ul>
 */
@Slf4j
@Service
public class McpConfigStore {

    public static final String TOKEN_PREFIX = "zq_mcp_";
    private static final int TOKEN_RANDOM_BYTES = 32;
    private static final int AUTH_FAIL_MAX_ATTEMPTS = 10;
    private static final Duration AUTH_FAIL_WINDOW = Duration.ofMinutes(5);
    private static final Duration AUTH_LOCK_DURATION = Duration.ofMinutes(5);
    private static final Duration DEFAULT_LIVE_EXPLORE_COOLDOWN = Duration.ofSeconds(30);

    private static final ObjectMapper MAPPER = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private final ZeQiRuntimeProperties runtimeProperties;
    private final Clock clock;
    private final Duration liveExploreCooldown;
    private final SecureRandom secureRandom = new SecureRandom();
    private final Object stateLock = new Object();

    private final Map<String, AuthFailWindow> failWindows = new ConcurrentHashMap<>();
    private volatile Instant lastLiveExploreAt = null;
    private volatile McpServerConfig state = McpServerConfig.defaults();

    @Autowired
    public McpConfigStore(ZeQiRuntimeProperties runtimeProperties) {
        this(runtimeProperties, Clock.systemUTC(), DEFAULT_LIVE_EXPLORE_COOLDOWN);
    }

    public McpConfigStore(ZeQiRuntimeProperties runtimeProperties, Clock clock, Duration liveExploreCooldown) {
        this.runtimeProperties = runtimeProperties;
        this.clock = clock != null ? clock : Clock.systemUTC();
        this.liveExploreCooldown = liveExploreCooldown != null ? liveExploreCooldown : DEFAULT_LIVE_EXPLORE_COOLDOWN;
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class McpServerConfig {
        private boolean enabled;
        private boolean allowWriteTools;
        @Builder.Default
        private boolean sanitizeNotesOutput = true;
        private boolean allowNonLoopbackInServerMode;
        private String tokenHash;
        private String tokenPrefix;
        private String tokenCreatedAt;
        private String updatedAt;

        public static McpServerConfig defaults() {
            return McpServerConfig.builder()
                    .enabled(false)
                    .allowWriteTools(false)
                    .sanitizeNotesOutput(true)
                    .allowNonLoopbackInServerMode(false)
                    .build();
        }

        public McpServerConfig copy() {
            return McpServerConfig.builder()
                    .enabled(enabled)
                    .allowWriteTools(allowWriteTools)
                    .sanitizeNotesOutput(sanitizeNotesOutput)
                    .allowNonLoopbackInServerMode(allowNonLoopbackInServerMode)
                    .tokenHash(tokenHash)
                    .tokenPrefix(tokenPrefix)
                    .tokenCreatedAt(tokenCreatedAt)
                    .updatedAt(updatedAt)
                    .build();
        }
    }

    @Data
    @Builder
    @NoArgsConstructor
    @AllArgsConstructor
    @JsonIgnoreProperties(ignoreUnknown = true)
    public static class UpdateConfigRequest {
        private Boolean enabled;
        private Boolean allowWriteTools;
        private Boolean sanitizeNotesOutput;
        private Boolean confirmLocalOnlyRisk;
        private Boolean allowNonLoopbackInServerMode;
    }

    public record UpdateOutcome(
            McpServerConfig config,
            String generatedPlainToken
    ) {}

    public enum TokenVerifyResult {
        OK,
        DISABLED,
        RATE_LIMITED,
        UNAUTHORIZED
    }

    public record RateLimitCheck(
            boolean allowed,
            long retryAfterSeconds
    ) {}

    private static final class AuthFailWindow {
        int failures;
        Instant windowStart;
        Instant lockedUntil;
    }

    @PostConstruct
    public void initialize() {
        synchronized (stateLock) {
            Path file = runtimeProperties.resolveMcpConfigFile();
            if (!Files.exists(file)) {
                state = McpServerConfig.defaults();
                return;
            }
            try {
                McpServerConfig loaded = MAPPER.readValue(file.toFile(), McpServerConfig.class);
                state = loaded != null ? loaded : McpServerConfig.defaults();
                if (state.isEnabled() && (state.getTokenHash() == null || state.getTokenHash().isBlank())) {
                    // Fail-Closed：损坏/无哈希配置不得以开启态运行
                    log.warn("检测到 MCP 配置文件缺少有效令牌哈希，已自动降级为关闭态以保护安全");
                    state.setEnabled(false);
                }
            } catch (Exception e) {
                log.warn("读取 MCP 配置文件失败，已 Fail-Closed 保持关闭态: {}", e.getMessage());
                state = McpServerConfig.defaults();
            }
        }
    }

    public McpServerConfig snapshot() {
        return state.copy();
    }

    public boolean isEnabled() {
        McpServerConfig cfg = state;
        return cfg.isEnabled() && cfg.getTokenHash() != null && !cfg.getTokenHash().isBlank();
    }

    public boolean isServerMode() {
        return runtimeProperties.getResolvedRunMode() == ZeQiRuntimeProperties.RunMode.SERVER;
    }

    public ZeQiRuntimeProperties.RunMode getRunMode() {
        return runtimeProperties.getResolvedRunMode();
    }

    public UpdateOutcome updateConfig(UpdateConfigRequest req) {
        if (req == null) {
            throw new IllegalArgumentException("配置请求不能为空");
        }
        synchronized (stateLock) {
            McpServerConfig next = state.copy();
            if (req.getEnabled() != null) {
                next.setEnabled(req.getEnabled());
            }
            if (req.getAllowWriteTools() != null) {
                next.setAllowWriteTools(req.getAllowWriteTools());
            }
            if (req.getSanitizeNotesOutput() != null) {
                boolean wantSanitize = req.getSanitizeNotesOutput();
                if (!wantSanitize && next.isSanitizeNotesOutput() && !Boolean.TRUE.equals(req.getConfirmLocalOnlyRisk())) {
                    throw new IllegalArgumentException(
                            "关闭聊天预览与笔记脱敏前必须完成风险二次确认（confirmLocalOnlyRisk=true）；原简历快照仍永久强制脱敏");
                }
                next.setSanitizeNotesOutput(wantSanitize);
            }
            if (req.getAllowNonLoopbackInServerMode() != null) {
                if (Boolean.TRUE.equals(req.getAllowNonLoopbackInServerMode()) && !isServerMode()) {
                    throw new IllegalArgumentException("桌面/开发模式下仅允许本机回环访问 MCP，不可开启非回环接入");
                }
                next.setAllowNonLoopbackInServerMode(req.getAllowNonLoopbackInServerMode());
            }

            String generatedPlain = null;
            if (next.isEnabled() && (next.getTokenHash() == null || next.getTokenHash().isBlank())) {
                generatedPlain = issueNewTokenInto(next);
            }
            next.setUpdatedAt(clock.instant().toString());
            persistLocked(next);
            state = next;
            return new UpdateOutcome(next.copy(), generatedPlain);
        }
    }

    public UpdateOutcome rotateToken() {
        synchronized (stateLock) {
            McpServerConfig next = state.copy();
            String plain = issueNewTokenInto(next);
            next.setUpdatedAt(clock.instant().toString());
            persistLocked(next);
            state = next;
            failWindows.clear();
            return new UpdateOutcome(next.copy(), plain);
        }
    }

    public TokenVerifyResult verifyBearerToken(String clientIp, String rawBearerToken) {
        McpServerConfig cfg = state;
        if (!cfg.isEnabled() || cfg.getTokenHash() == null || cfg.getTokenHash().isBlank()) {
            return TokenVerifyResult.DISABLED;
        }
        String ipKey = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();
        RateLimitCheck rl = checkRateLimit(ipKey);
        if (!rl.allowed()) {
            return TokenVerifyResult.RATE_LIMITED;
        }
        if (rawBearerToken == null || rawBearerToken.isBlank()) {
            recordAuthFailure(ipKey);
            return TokenVerifyResult.UNAUTHORIZED;
        }
        String candidateHash = sha256Hex(rawBearerToken.trim());
        boolean matched = MessageDigest.isEqual(
                candidateHash.getBytes(StandardCharsets.UTF_8),
                cfg.getTokenHash().getBytes(StandardCharsets.UTF_8)
        );
        if (!matched) {
            recordAuthFailure(ipKey);
            return TokenVerifyResult.UNAUTHORIZED;
        }
        failWindows.remove(ipKey);
        return TokenVerifyResult.OK;
    }

    public long getRetryAfterSeconds(String clientIp) {
        String ipKey = (clientIp == null || clientIp.isBlank()) ? "unknown" : clientIp.trim();
        RateLimitCheck check = checkRateLimit(ipKey);
        return check.allowed() ? 0L : Math.max(1L, check.retryAfterSeconds());
    }

    /**
     * 实网只读探索全局冷却守卫（防外部模型循环连调触发招聘平台风控）。
     */
    public void acquireLiveExplorePermit() {
        if (liveExploreCooldown.isZero() || liveExploreCooldown.isNegative()) {
            return;
        }
        synchronized (stateLock) {
            Instant now = clock.instant();
            if (lastLiveExploreAt != null) {
                Duration elapsed = Duration.between(lastLiveExploreAt, now);
                if (elapsed.compareTo(liveExploreCooldown) < 0) {
                    long remain = Math.max(1L, liveExploreCooldown.minus(elapsed).toSeconds());
                    throw new IllegalStateException(
                            "实网只读探索处于风控冷却中，请在 " + remain + " 秒后重试（可先设 live=false 查询本机已有岗位）");
                }
            }
            lastLiveExploreAt = now;
        }
    }

    private RateLimitCheck checkRateLimit(String ipKey) {
        AuthFailWindow win = failWindows.get(ipKey);
        if (win == null) return new RateLimitCheck(true, 0L);
        Instant now = clock.instant();
        synchronized (win) {
            if (win.lockedUntil != null && now.isBefore(win.lockedUntil)) {
                return new RateLimitCheck(false, Math.max(1L, Duration.between(now, win.lockedUntil).toSeconds()));
            }
            if (win.lockedUntil != null && !now.isBefore(win.lockedUntil)) {
                win.lockedUntil = null;
                win.failures = 0;
                win.windowStart = null;
            }
            return new RateLimitCheck(true, 0L);
        }
    }

    private void recordAuthFailure(String ipKey) {
        Instant now = clock.instant();
        AuthFailWindow win = failWindows.computeIfAbsent(ipKey, k -> new AuthFailWindow());
        synchronized (win) {
            if (win.windowStart == null || Duration.between(win.windowStart, now).compareTo(AUTH_FAIL_WINDOW) > 0) {
                win.windowStart = now;
                win.failures = 1;
            } else {
                win.failures++;
            }
            if (win.failures >= AUTH_FAIL_MAX_ATTEMPTS) {
                win.lockedUntil = now.plus(AUTH_LOCK_DURATION);
                log.warn("MCP 鉴权连续失败 {} 次，已临时锁定来源 IP {} ({} 秒)",
                        win.failures, ipKey, AUTH_LOCK_DURATION.toSeconds());
            }
        }
    }

    private String issueNewTokenInto(McpServerConfig target) {
        byte[] bytes = new byte[TOKEN_RANDOM_BYTES];
        secureRandom.nextBytes(bytes);
        String plain = TOKEN_PREFIX + Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        target.setTokenHash(sha256Hex(plain));
        target.setTokenPrefix(plain.substring(0, Math.min(12, plain.length())) + "...");
        target.setTokenCreatedAt(clock.instant().toString());
        return plain;
    }

    private void persistLocked(McpServerConfig cfg) {
        Path target = runtimeProperties.resolveMcpConfigFile();
        try {
            Path parent = target.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path tmp = target.resolveSibling(target.getFileName().toString() + ".tmp");
            byte[] json = MAPPER.writeValueAsBytes(cfg);
            Files.write(tmp, json);
            hardenFilePermissions(tmp);
            try {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            hardenFilePermissions(target);
        } catch (IOException e) {
            throw new IllegalStateException("保存 MCP 配置文件失败：" + e.getMessage(), e);
        }
    }

    private static void hardenFilePermissions(Path file) {
        try {
            Set<PosixFilePermission> perms = EnumSet.of(
                    PosixFilePermission.OWNER_READ,
                    PosixFilePermission.OWNER_WRITE
            );
            Files.setPosixFilePermissions(file, perms);
        } catch (UnsupportedOperationException | IOException ignored) {
            // Windows 文件系统不支持 POSIX 权限位时静默忽略
        }
    }

    public static String sha256Hex(String raw) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(raw.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(hash.length * 2);
            for (byte b : hash) {
                sb.append(Character.forDigit((b >> 4) & 0xF, 16));
                sb.append(Character.forDigit(b & 0xF, 16));
            }
            return sb.toString();
        } catch (Exception e) {
            throw new IllegalStateException("SHA-256 不可用", e);
        }
    }
}
