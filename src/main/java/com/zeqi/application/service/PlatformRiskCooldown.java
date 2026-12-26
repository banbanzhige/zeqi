package com.zeqi.application.service;

import com.zeqi.application.diagnostics.BrowserDiagnosticsService;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.time.temporal.ChronoUnit;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

@Service
@DependsOn("scoringSchemaInitializer")
public class PlatformRiskCooldown {
    private static final long DEFAULT_COOLDOWN_MS = Duration.ofHours(CollectionLimitPolicy.RISK_COOLDOWN_HOURS).toMillis();
    private static final long MAX_COOLDOWN_MS = Duration.ofDays(14L).toMillis();
    private static final int MAX_REASON_LENGTH = 240;

    public record CooldownState(Instant pausedAt, Instant cooldownUntil, String pauseReason) {}

    private final JdbcTemplate jdbc;
    private volatile boolean extendedColumnsReady;

    @Autowired(required = false)
    private BrowserDiagnosticsService diagnosticsService;

    public PlatformRiskCooldown(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
        this.extendedColumnsReady = ensureExtendedColumnsIfPossible(dataSource);
    }

    private static boolean ensureExtendedColumnsIfPossible(DataSource dataSource) {
        if (dataSource == null) return false;
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            Set<String> cols = new HashSet<>();
            try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('platform_risk_cooldown')")) {
                while (rs.next()) {
                    cols.add(rs.getString("name"));
                }
            }
            if (cols.isEmpty()) {
                return false;
            }
            if (!cols.contains("cooldown_until_ms")) {
                stmt.executeUpdate("ALTER TABLE platform_risk_cooldown ADD COLUMN cooldown_until_ms INTEGER");
                cols.add("cooldown_until_ms");
            }
            if (!cols.contains("pause_reason")) {
                stmt.executeUpdate("ALTER TABLE platform_risk_cooldown ADD COLUMN pause_reason TEXT");
                cols.add("pause_reason");
            }
            return cols.contains("cooldown_until_ms") && cols.contains("pause_reason");
        } catch (Exception ignored) {
            return false;
        }
    }

    public void recordPause(String platform, Instant pausedAt) {
        recordPause(platform, pausedAt, null, null);
    }

    public void recordPause(String platform, Instant pausedAt, Instant cooldownUntil, String pauseReason) {
        Instant refPaused = pausedAt != null ? pausedAt : Instant.now();
        long pausedMs = refPaused.toEpochMilli();
        long defaultUntilMs = refPaused.plus(CollectionLimitPolicy.RISK_COOLDOWN_HOURS, ChronoUnit.HOURS).toEpochMilli();
        long effectiveUntilMs = defaultUntilMs;
        if (cooldownUntil != null) {
            long requestedMs = cooldownUntil.toEpochMilli();
            long cappedMs = Math.min(requestedMs, pausedMs + MAX_COOLDOWN_MS);
            effectiveUntilMs = Math.max(defaultUntilMs, cappedMs);
        }
        String sanitizedReason = sanitizeReason(pauseReason);

        if (extendedColumnsReady) {
            jdbc.update("""
                    INSERT INTO platform_risk_cooldown (platform, last_paused_at_ms, cooldown_until_ms, pause_reason)
                    VALUES (?, ?, ?, ?)
                    ON CONFLICT(platform) DO UPDATE SET
                        last_paused_at_ms = MAX(platform_risk_cooldown.last_paused_at_ms, excluded.last_paused_at_ms),
                        cooldown_until_ms = MAX(
                            COALESCE(platform_risk_cooldown.cooldown_until_ms, platform_risk_cooldown.last_paused_at_ms + ?),
                            excluded.cooldown_until_ms
                        ),
                        pause_reason = CASE
                            WHEN excluded.pause_reason IS NOT NULL AND excluded.pause_reason <> '' THEN excluded.pause_reason
                            WHEN COALESCE(platform_risk_cooldown.cooldown_until_ms, platform_risk_cooldown.last_paused_at_ms + ?) > excluded.last_paused_at_ms
                                THEN platform_risk_cooldown.pause_reason
                            ELSE NULL
                        END
                    """, platform, pausedMs, effectiveUntilMs, sanitizedReason, DEFAULT_COOLDOWN_MS, DEFAULT_COOLDOWN_MS);
        } else {
            jdbc.update("""
                    INSERT INTO platform_risk_cooldown (platform, last_paused_at_ms) VALUES (?, ?)
                    ON CONFLICT(platform) DO UPDATE SET last_paused_at_ms =
                        MAX(platform_risk_cooldown.last_paused_at_ms, excluded.last_paused_at_ms)
                    """, platform, pausedMs);
        }

        BrowserDiagnosticsService diag = diagnosticsService;
        if (diag != null) {
            try {
                long effectiveHours = Math.max(
                        CollectionLimitPolicy.RISK_COOLDOWN_HOURS,
                        (long) Math.ceil((effectiveUntilMs - pausedMs) / 3_600_000.0)
                );
                Map<String, Object> meta = new LinkedHashMap<>();
                meta.put("cooldownHours", effectiveHours);
                meta.put("dynamicWindow", cooldownUntil != null && effectiveUntilMs > defaultUntilMs);
                diag.record(platform, BrowserDiagnosticsService.CAT_RISK_VERIFY_HIT, "WARN",
                        "RISK_COOLDOWN_PAUSED",
                        sanitizedReason != null ? sanitizedReason : "触发平台风控或安全验证，已自动进入冷却保护期",
                        meta);
            } catch (Exception ignored) {
            }
        }
    }

    public boolean isActive(String platform, Instant now) {
        return getActiveState(platform, now).isPresent();
    }

    public Optional<CooldownState> getActiveState(String platform, Instant now) {
        if (platform == null || platform.isBlank()) {
            return Optional.empty();
        }
        Instant refNow = now != null ? now : Instant.now();
        long nowMs = refNow.toEpochMilli();
        if (extendedColumnsReady) {
            return jdbc.query("""
                    SELECT last_paused_at_ms, cooldown_until_ms, pause_reason
                    FROM platform_risk_cooldown
                    WHERE platform = ?
                    """, rs -> {
                if (!rs.next()) return Optional.empty();
                long pausedMs = rs.getLong(1);
                long untilMs = rs.getObject(2) != null ? rs.getLong(2) : (pausedMs + DEFAULT_COOLDOWN_MS);
                if (untilMs <= nowMs) return Optional.empty();
                String reason = rs.getString(3);
                return Optional.of(new CooldownState(
                        Instant.ofEpochMilli(pausedMs),
                        Instant.ofEpochMilli(untilMs),
                        reason != null && !reason.isBlank() ? reason.trim() : null
                ));
            }, platform);
        }
        long cutoff = refNow.minus(CollectionLimitPolicy.RISK_COOLDOWN_HOURS, ChronoUnit.HOURS).toEpochMilli();
        return jdbc.query("""
                SELECT last_paused_at_ms
                FROM platform_risk_cooldown
                WHERE platform = ? AND last_paused_at_ms > ?
                """, rs -> {
            if (!rs.next()) return Optional.empty();
            long pausedMs = rs.getLong(1);
            return Optional.of(new CooldownState(
                    Instant.ofEpochMilli(pausedMs),
                    Instant.ofEpochMilli(pausedMs + DEFAULT_COOLDOWN_MS),
                    null
            ));
        }, platform, cutoff);
    }

    public void clear(String platform) {
        jdbc.update("DELETE FROM platform_risk_cooldown WHERE platform = ?", platform);
    }

    private static String sanitizeReason(String raw) {
        if (raw == null) return null;
        String clean = raw.replaceAll("[\\r\\n]+", " ").trim();
        if (clean.isEmpty()) return null;
        return clean.length() <= MAX_REASON_LENGTH ? clean : clean.substring(0, MAX_REASON_LENGTH);
    }
}
