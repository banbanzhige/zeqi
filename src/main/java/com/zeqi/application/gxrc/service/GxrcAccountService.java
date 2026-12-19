package com.zeqi.application.gxrc.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.service.PlatformSyncSession;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.Instant;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** 只有明确确认换号时才移动账号专属状态。岗位、个人星标、本地简历文件与求职方向始终保留。 */
@Service
public class GxrcAccountService {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> ACCOUNT_TABLES = List.of(
            "platform_expectation_binding", "platform_expectation_sync_state",
            "platform_comm_snapshot", "comm_reply_draft", "platform_comm_sync_state", "job_application_tracker");
    private static final String JOB_FIELDS = "job_key,is_platform_favorite,platform_favorited_at,delivery_status,"
            + "delivered_at,delivered_at_precision,delivered_at_unknown,source_expect_id,source_expect_label";
    private final JdbcTemplate jdbc;
    private final PlatformTransactionManager transactions;
    private final AtomicReference<Pending> pending = new AtomicReference<>();
    private record Pending(String token, String from, String to, PlatformSyncSession session, Instant expires) {}

    public GxrcAccountService(JdbcTemplate jdbc, PlatformTransactionManager transactions) {
        this.jdbc = jdbc;
        this.transactions = transactions;
    }

    private String owner() {
        return jdbc.query("SELECT account_fingerprint FROM gxrc_config WHERE id=1",
                rs -> rs.next() ? rs.getString(1) : null);
    }

    public String prepare(String fingerprint, PlatformSyncSession session) {
        session.check();
        String from = owner();
        if (from == null || from.isBlank() || from.equals(fingerprint)) return null;
        if (fingerprint == null || fingerprint.length() != 64) throw new IllegalStateException("未核实当前账号");
        String token = UUID.randomUUID().toString();
        pending.set(new Pending(token, from, fingerprint, session, Instant.now().plusSeconds(120)));
        return token;
    }

    public void confirm(String token, String verifiedFingerprint) {
        Pending request = pending.get();
        if (request == null || !request.token().equals(token) || !request.to().equals(verifiedFingerprint)
                || !Instant.now().isBefore(request.expires()) || !pending.compareAndSet(request, null)) {
            throw new IllegalStateException("账号已变化或确认过期，请重新核对后切换");
        }
        ScoringWriteLock.executeInWriteTransaction(transactions, null, () -> {
            request.session().check();
            if (!request.from().equals(owner())) throw new IllegalStateException("账号已变化，请重新核对");
            archive(request.from());
            restore(request.to());
            if (jdbc.update("UPDATE gxrc_config SET account_fingerprint=?,monitor_enabled=0,enable_expect_feed=0 "
                    + "WHERE id=1 AND account_fingerprint=?", request.to(), request.from()) != 1) {
                throw new IllegalStateException("账号状态已变化，切换未生效");
            }
            return true;
        }, ignored -> PlatformSyncSession.invalidate("gxrc"));
    }

    private void archive(String owner) {
        save(owner, "gxrc_data", "SELECT " + JOB_FIELDS + " FROM gxrc_data WHERE is_platform_favorite=1 "
                + "OR platform_favorited_at IS NOT NULL OR delivery_status<>'未投递' OR delivered_at IS NOT NULL "
                + "OR source_expect_id IS NOT NULL OR source_expect_label IS NOT NULL");
        jdbc.update("""
                UPDATE gxrc_data SET is_platform_favorite=0, platform_favorited_at=NULL, delivery_status='未投递',
                    delivered_at=NULL, delivered_at_precision=NULL, delivered_at_unknown=0,
                    source_expect_id=NULL, source_expect_label=NULL
                WHERE is_platform_favorite=1 OR platform_favorited_at IS NOT NULL OR delivery_status<>'未投递'
                    OR delivered_at IS NOT NULL OR source_expect_id IS NOT NULL OR source_expect_label IS NOT NULL
                """);
        // 旧母版仍在本地可用，但不再作为新账号的同步目标。
        save(owner, "user_resume", "SELECT id FROM user_resume WHERE platform_sync_source='gxrc'");
        jdbc.update("UPDATE user_resume SET platform_sync_source=NULL WHERE platform_sync_source='gxrc'");
        for (String table : ACCOUNT_TABLES) {
            save(owner, table, "SELECT * FROM " + table + " WHERE platform='gxrc'");
            jdbc.update("DELETE FROM " + table + " WHERE platform='gxrc'");
        }
    }

    private void save(String owner, String table, String query) {
        List<Map<String,Object>> rows = jdbc.queryForList(query);
        if (rows.isEmpty()) return;
        try {
            jdbc.update("INSERT OR REPLACE INTO gxrc_account_state(owner,kind,rows_json) VALUES(?,?,?)",
                    owner, table, JSON.writeValueAsString(rows));
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException("旧账号记录无法保存，已取消切换");
        }
    }

    private void restore(String owner) {
        for (Map<String,Object> entry : jdbc.queryForList(
                "SELECT kind,rows_json FROM gxrc_account_state WHERE owner=?", owner)) {
            String kind = (String) entry.get("kind");
            List<Map<String,Object>> rows;
            try {
                rows = JSON.readValue((String)entry.get("rows_json"), new TypeReference<>() {});
            } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
                throw new IllegalStateException("原账号记录无法读取，已取消切换");
            }
            if ("gxrc_data".equals(kind)) {
                for (var row : rows) {
                    jdbc.update("""
                            UPDATE gxrc_data SET is_platform_favorite=?,platform_favorited_at=?,delivery_status=?,
                                delivered_at=?,delivered_at_precision=?,delivered_at_unknown=?,
                                source_expect_id=?,source_expect_label=? WHERE job_key=?
                            """, row.get("is_platform_favorite"), row.get("platform_favorited_at"), row.get("delivery_status"),
                            row.get("delivered_at"), row.get("delivered_at_precision"), row.get("delivered_at_unknown"),
                            row.get("source_expect_id"), row.get("source_expect_label"), row.get("job_key"));
                }
            } else if ("user_resume".equals(kind)) {
                for (var row : rows) jdbc.update("UPDATE user_resume SET platform_sync_source='gxrc' "
                        + "WHERE id=? AND platform_sync_source IS NULL AND (target_platform IS NULL OR target_platform='gxrc')", row.get("id"));
            } else if (ACCOUNT_TABLES.contains(kind)) {
                // 表名与列名来自固定白名单和实际表结构，不接受归档正文中的 SQL 标识符。
                List<String> columns = jdbc.query("PRAGMA table_info(" + kind + ")", (rs, n) -> rs.getString("name"));
                for (var row : rows) {
                    if (!"gxrc".equals(row.get("platform")) || !columns.containsAll(row.keySet()))
                        throw new IllegalStateException("账号记录与当前版本不兼容，已取消切换");
                    List<String> fields = columns.stream().filter(row::containsKey).toList();
                    String placeholders = String.join(",", Collections.nCopies(fields.size(), "?"));
                    jdbc.update("INSERT INTO " + kind + "(" + String.join(",",fields) + ") VALUES(" + placeholders + ")",
                            fields.stream().map(row::get).toArray());
                }
            } else throw new IllegalStateException("未知的账号记录类型，已取消切换");
        }
        jdbc.update("DELETE FROM gxrc_account_state WHERE owner=?", owner);
    }
}
