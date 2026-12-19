package com.zeqi.application.diagnostics;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.diagnostics.BrowserDiagnosticsService.DiagnosticEvent;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.time.Duration;
import java.util.*;

/** 跨启动只保留固定事件类型和统计字段，绝不序列化原始摘要、页面内容或凭证。写盘使用独立快照，不占用事件队列锁。 */
final class DeliveryHistory {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int LIMIT = 300;
    private static final long RETENTION = Duration.ofDays(3).toMillis();
    private static final Set<String> PLATFORMS = Set.of("boss", "zhilian", "liepin", "51job", "wpin", "gxrc");
    private static final Set<String> COUNTERS = Set.of("index", "elapsedMs", "total", "processed", "success",
            "skipped", "failed", "remaining", "consecutiveFailures", "matchedLocal", "unmatchedLocal", "deliveryBackfilled",
            "fetched", "feedbackItems", "talkDelivered", "talkChatOnly", "mergedCount", "parsedItems",
            "reasonCode", "beforeImgCount", "afterImgCount", "rootFound", "statusDelivered", "uploadRespSeen",
            "localPreview");
    private static final Set<String> DETAILED_CODES = Set.of(
            "BATCH_ITEM_START", "BATCH_ITEM_SUCCESS", "BATCH_ITEM_SKIPPED", "BATCH_STOP_REQUESTED",
            "JOB51_DETAIL_OPEN", "JOB51_APPLY_START", "JOB51_RECEIPT_WAIT", "JOB51_PAGE_CHANGED",
            "JOB51_RESPONSE_UNAVAILABLE", "JOB51_APPLY_EXTERNAL_APPLY", "JOB51_APPLY_CONFIRMED_SUCCESS",
            "JOB51_APPLY_ALREADY_APPLIED", "JOB51_APPLY_HISTORY_CONFIRMED",
            "ZHILIAN_APPLY_CONTINUE_CHAT_SKIP", "ZHILIAN_APPLY_ALREADY_APPLIED",
            "ZHILIAN_APPLY_CONFIRMED_SUCCESS", "ZHILIAN_APPLY_REGISTRATION_CLOSED",
            "ZHILIAN_COMM_SYNC_SUCCESS", "JOB51_COMM_SYNC_SUCCESS",
            "LIEPIN_CLOSED_SKIP", "LIEPIN_CHAT_UNAVAILABLE", "LIEPIN_ACTIONS_MISSING");

    // 基础模式只记录汇总和异常。逐项进度与页面采样仅供详细排查。
    static boolean basicCode(String code) {
        return switch (code) {
            case "BATCH_DELIVER_COMPLETED", "BATCH_DELIVER_CIRCUIT_BROKEN", "BATCH_DELIVER_STOPPED",
                    "BATCH_ITEM_FAILED", "BATCH_ITEM_UNCONFIRMED", "BATCH_ITEM_TIMEOUT",
                    "COMM_INGEST_SUMMARY", "ZHILIAN_COMM_SYNC_MISSING_LIST", "ZHILIAN_COMM_SYNC_UNPARSED",
                    "JOB51_COMM_SYNC_MISSING_LIST", "JOB51_COMM_SYNC_UNPARSED",
                    "JOB51_APPLY_UNCONFIRMED", "JOB51_APPLY_BLOCKED", "JOB51_APPLY_EXCEPTION",
                    "JOB51_APPLY_NO_BUTTON", "JOB51_APPLY_WRONG_JOB_PAGE", "JOB51_APPLY_EXPLICIT_FAILURE",
                    "ZHILIAN_APPLY_NO_BUTTON", "ZHILIAN_APPLY_BLOCKED", "ZHILIAN_APPLY_UNCONFIRMED",
                    "ZHILIAN_APPLY_EXCEPTION", "ZHILIAN_APPLY_DETAIL_MISMATCH", "ZHILIAN_APPLY_EXPLICIT_FAILURE",
                    "BOSS_IMAGE_UNCONFIRMED", "FAVORITE_SYNC_SUMMARY", "FAVORITE_JD_AUTO_SKIP" -> true;
            default -> false;
        };
    }

    record Entry(long epochMillis, String platform, String category, String level, String code, Map<String,Object> meta) {}

    private final Path file;
    private final Object flushLock = new Object();
    private boolean dirty;
    private final Deque<Entry> entries = new ArrayDeque<>();

    DeliveryHistory(Path root) {
        file = root.resolve("diagnostics").resolve("delivery-history.json");
    }

    private static Entry filtered(Entry raw, long now) {
        if (raw == null || raw.epochMillis() < now - RETENTION || raw.epochMillis() > now
                || raw.platform() == null || !PLATFORMS.contains(raw.platform())
                || raw.code() == null || (!basicCode(raw.code()) && !DETAILED_CODES.contains(raw.code()))
                || !("DELIVER_DIAG".equals(raw.category()) || "COMM_SYNC_DIAG".equals(raw.category()))) return null;
        return new Entry(raw.epochMillis(), raw.platform(), raw.category(),
                "WARN".equals(raw.level()) ? "WARN" : "INFO", raw.code(), counters(raw.meta()));
    }

    static Map<String, Object> counters(Map<String, Object> meta) {
        Map<String,Object> counts = new LinkedHashMap<>();
        if (meta != null) {
            meta.forEach((key, value) -> {
                if (COUNTERS.contains(key) && value instanceof Number number
                        && number.longValue() >= 0 && number.longValue() <= 86_400_000) {
                    counts.put(key, number.longValue());
                }
            });
        }
        return Map.copyOf(counts);
    }

    private boolean safeDirectory() {
        for (Path dir = file.getParent(); dir != null; dir = dir.getParent()) {
            if (Files.exists(dir, LinkOption.NOFOLLOW_LINKS) && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return false;
        }
        return true;
    }

    DiagnosticMode startupMode(DiagnosticMode fallback) {
        Path preference = file.resolveSibling("mode.txt");
        try {
            if (!safeDirectory()) return DiagnosticMode.OFF;
            if (Files.notExists(preference, LinkOption.NOFOLLOW_LINKS)) return fallback;
            if (!Files.isRegularFile(preference, LinkOption.NOFOLLOW_LINKS) || Files.size(preference) > 32) {
                return DiagnosticMode.OFF;
            }
            return switch (Files.readString(preference).trim()) {
                case "OFF" -> DiagnosticMode.OFF;
                case "BASIC" -> DiagnosticMode.BASIC;
                case "DEFAULT" -> fallback;
                default -> DiagnosticMode.OFF;
            };
        } catch (IOException | RuntimeException ignored) {
            return DiagnosticMode.OFF;
        }
    }

    // 仅保存关闭、基础或跟随版本。详细模式绝不随更新迁移至正式版。
    void savePreference(DiagnosticMode mode) throws IOException {
        String value = mode == DiagnosticMode.DETAILED ? "DEFAULT" : mode.name();
        write(file.resolveSibling("mode.txt"), value.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }

    synchronized List<Entry> read() {
        try {
            if (!safeDirectory() || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                    || Files.size(file) > 512 * 1024) return List.of();
            long now = System.currentTimeMillis();
            Entry[] prior = JSON.readValue(Files.readAllBytes(file), Entry[].class);
            for (Entry raw : prior) {
                Entry entry = filtered(raw, now);
                if (entry == null) continue;
                if (entries.size() >= LIMIT) entries.removeFirst();
                entries.addLast(entry);
            }
            dirty = entries.size() != prior.length;
        } catch (IOException | RuntimeException ignored) {
            // 异常或不可写的诊断目录不能阻断启动。
        }
        return List.copyOf(entries);
    }

    synchronized void restrictTo(DiagnosticMode mode) {
        if (mode != DiagnosticMode.DETAILED) {
            dirty |= entries.removeIf(entry -> mode == DiagnosticMode.OFF || !basicCode(entry.code()));
        }
    }

    synchronized void append(DiagnosticEvent event) {
        try {
            long now = System.currentTimeMillis();
            Entry entry = filtered(new Entry(event.epochMillis(), event.platform(), event.category(),
                    event.level(), event.code(), event.meta()), now);
            if (entry == null) return;
            while (!entries.isEmpty() && (entries.size() >= LIMIT || entries.getFirst().epochMillis() < now - RETENTION)) {
                entries.removeFirst();
            }
            entries.addLast(entry);
            dirty = true;
        } catch (RuntimeException ignored) {
            // 无效事件不影响业务。
        }
    }

    void flush() {
        synchronized (flushLock) {
            List<Entry> snapshot;
            synchronized (this) {
                if (!dirty) return;
                snapshot = List.copyOf(entries);
                dirty = false;
            }
            try {
                write(file, JSON.writeValueAsBytes(snapshot));
            } catch (IOException | RuntimeException ignored) {
                // 保留内存记录，下次有新事件时再重试。
            }
        }
    }

    private void write(Path target, byte[] bytes) throws IOException {
        if (!safeDirectory() || Files.isSymbolicLink(target)) throw new IOException("诊断目录不可写");
        Files.createDirectories(file.getParent());
        Path temp = Files.createTempFile(file.getParent(), "history-", ".tmp");
        try {
            Files.write(temp, bytes);
            Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }
}
