package com.zeqi.application.mcp;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 轻量内存 MCP 会话注册表（上限 64 条、30 分钟空闲淘汰）。
 */
@Component
public class McpSessionRegistry {

    private static final int MAX_SESSIONS = 64;
    private static final Duration IDLE_TTL = Duration.ofMinutes(30);

    private final Clock clock;
    private final Map<String, McpSession> sessions = new ConcurrentHashMap<>();

    @Autowired
    public McpSessionRegistry() {
        this(Clock.systemUTC());
    }

    McpSessionRegistry(Clock clock) {
        this.clock = clock != null ? clock : Clock.systemUTC();
    }

    public static final class McpSession {
        private final String id;
        private final String protocolVersion;
        private final String clientName;
        private final String clientVersion;
        private final Instant createdAt;
        private volatile Instant lastSeenAt;

        public McpSession(String id, String protocolVersion, String clientName, String clientVersion, Instant now) {
            this.id = id;
            this.protocolVersion = protocolVersion;
            this.clientName = clientName;
            this.clientVersion = clientVersion;
            this.createdAt = now;
            this.lastSeenAt = now;
        }

        public String id() { return id; }
        public String protocolVersion() { return protocolVersion; }
        public String clientName() { return clientName; }
        public String clientVersion() { return clientVersion; }
        public Instant createdAt() { return createdAt; }
        public Instant lastSeenAt() { return lastSeenAt; }
        void touch(Instant now) { this.lastSeenAt = now; }
    }

    public McpSession create(String protocolVersion, String clientName, String clientVersion) {
        evictExpired();
        if (sessions.size() >= MAX_SESSIONS) {
            sessions.values().stream()
                    .min(Comparator.comparing(McpSession::lastSeenAt))
                    .ifPresent(oldest -> sessions.remove(oldest.id()));
        }
        Instant now = clock.instant();
        String id = UUID.randomUUID().toString();
        McpSession session = new McpSession(id, protocolVersion, clientName, clientVersion, now);
        sessions.put(id, session);
        return session;
    }

    public Optional<McpSession> findAndTouch(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return Optional.empty();
        McpSession session = sessions.get(sessionId.trim());
        if (session == null) return Optional.empty();
        Instant now = clock.instant();
        if (Duration.between(session.lastSeenAt(), now).compareTo(IDLE_TTL) > 0) {
            sessions.remove(sessionId.trim());
            return Optional.empty();
        }
        session.touch(now);
        return Optional.of(session);
    }

    public boolean remove(String sessionId) {
        if (sessionId == null || sessionId.isBlank()) return false;
        return sessions.remove(sessionId.trim()) != null;
    }

    public void clearAll() {
        sessions.clear();
    }

    public int activeCount() {
        evictExpired();
        return sessions.size();
    }

    private void evictExpired() {
        Instant now = clock.instant();
        sessions.entrySet().removeIf(e -> Duration.between(e.getValue().lastSeenAt(), now).compareTo(IDLE_TTL) > 0);
    }
}
