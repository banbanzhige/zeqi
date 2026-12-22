package com.zeqi.application.mcp;

import com.zeqi.application.toolfacade.ToolRiskLevel;
import org.springframework.stereotype.Component;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 本地 MCP 调用 200 条内存环形审计日志（零 SQLite 写锁、零明文 Token、零简历原文留存）。
 */
@Component
public class McpAuditRingBuffer {

    private static final int CAPACITY = 200;

    private final Deque<AuditEntry> entries = new ArrayDeque<>(CAPACITY);
    private final AtomicLong idSeq = new AtomicLong(0);

    public record AuditEntry(
            long id,
            String timestamp,
            String sessionShortId,
            String method,
            String toolName,
            String riskLevel,
            boolean sanitized,
            long elapsedMs,
            String status,
            List<String> argKeys,
            String errorHint
    ) {}

    public synchronized void record(
            String sessionId,
            String method,
            String toolName,
            ToolRiskLevel riskLevel,
            boolean sanitized,
            long elapsedMs,
            String status,
            Collection<String> argKeys,
            String errorHint
    ) {
        if (entries.size() >= CAPACITY) {
            entries.pollFirst();
        }
        String shortSession = (sessionId == null || sessionId.isBlank())
                ? "stateless"
                : sessionId.substring(0, Math.min(8, sessionId.length()));
        List<String> safeKeys = argKeys == null ? List.of() : argKeys.stream()
                .filter(Objects::nonNull)
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .limit(12)
                .toList();
        String safeHint = errorHint == null ? null : (errorHint.length() > 160 ? errorHint.substring(0, 160) : errorHint);

        entries.addLast(new AuditEntry(
                idSeq.incrementAndGet(),
                Instant.now().toString(),
                shortSession,
                method != null ? method : "",
                toolName,
                riskLevel != null ? riskLevel.name() : null,
                sanitized,
                Math.max(0L, elapsedMs),
                status != null ? status : "OK",
                safeKeys,
                safeHint
        ));
    }

    public synchronized List<AuditEntry> listRecent(int limit) {
        int safeLimit = Math.max(1, Math.min(CAPACITY, limit));
        List<AuditEntry> out = new ArrayList<>(Math.min(safeLimit, entries.size()));
        Iterator<AuditEntry> it = entries.descendingIterator();
        while (it.hasNext() && out.size() < safeLimit) {
            out.add(it.next());
        }
        return out;
    }

    public synchronized void clear() {
        entries.clear();
    }
}
