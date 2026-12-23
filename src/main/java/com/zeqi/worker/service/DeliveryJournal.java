package com.zeqi.worker.service;

import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import javax.sql.DataSource;
import java.sql.SQLException;
import java.time.Instant;
import java.util.List;
import java.util.function.Supplier;

import static com.zeqi.worker.service.ManualBatchDeliverService.*;

/** 本机投递记录。没有可执行的请求体，启动恢复永不调用招聘平台。 */
final class DeliveryJournal {
    private static final int WRITE_RETRY_ATTEMPTS = 5;
    private final JdbcTemplate db;
    private final TransactionTemplate transaction;
    private static final String COLUMNS = """
            SELECT rowid,request_id,run_id,item_id,platform,job_id,job_key,track_id,position,
                   status,image_status,result_code,acknowledged,job_closed,created_at,updated_at,confirmation
            FROM manual_deliver_queue_record
            """;
    private static final String ACTION = """
            (status='UNCONFIRMED' OR (acknowledged=0 AND (status='FAILED'
              OR image_status IN ('FAILED','UNCONFIRMED') OR result_code IN ('LOGIN','RISK'))))
            """;
    private static final RowMapper<DeliveryRecord> ROW = (rs, n) -> new DeliveryRecord(
            rs.getLong("rowid"), rs.getString("request_id"), rs.getString("run_id"), rs.getString("item_id"),
            rs.getString("platform"), rs.getLong("job_id"), rs.getString("job_key"),
            rs.getObject("track_id") == null ? null : rs.getLong("track_id"), rs.getInt("position"), rs.getString("status"),
            rs.getString("image_status"), rs.getString("result_code"), rs.getBoolean("acknowledged"),
            rs.getBoolean("job_closed"), rs.getString("created_at"), rs.getString("updated_at"),
            rs.getString("confirmation"));

    DeliveryJournal(DataSource source) {
        db = new JdbcTemplate(source);
        transaction = new TransactionTemplate(new DataSourceTransactionManager(source));
        try (var connection = source.getConnection(); var statement = connection.createStatement()) {
            ScoringSchemaInitializer.ensureDeliveryJournal(statement);
        } catch (SQLException failure) {
            throw new IllegalStateException("投递记录初始化失败", failure);
        }
        runWrite(() -> {
            transaction.executeWithoutResult(tx -> {
                var now = Instant.now().toString();
                db.update("""
                        UPDATE manual_deliver_queue_record SET status='SKIPPED',result_code='RESTART',updated_at=?
                        WHERE status='PENDING'
                        """, now);
                db.update("""
                        UPDATE manual_deliver_queue_record SET status='UNCONFIRMED',result_code='RESTART',updated_at=?
                        WHERE status='SENDING'
                        """, now);
            });
            return null;
        });
    }

    /** 与评分/AI 共用单机 SQLite 写锁并做有限忙重试，避免并发写入撞出瞬时 SQLITE_BUSY。 */
    private <T> T runWrite(Supplier<T> action) {
        ScoringWriteLock.LOCK.lock();
        try {
            for (int attempt = 1; ; attempt++) {
                try {
                    return action.get();
                } catch (RuntimeException e) {
                    if (!ScoringWriteLock.isSqliteBusyException(e) || attempt >= WRITE_RETRY_ATTEMPTS) {
                        throw e;
                    }
                    try {
                        Thread.sleep(20L * attempt);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw e;
                    }
                }
            }
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    void accept(List<DeliveryRecord> rows) {
        runWrite(() -> {
            transaction.executeWithoutResult(tx -> db.batchUpdate("""
                    INSERT INTO manual_deliver_queue_record
                      (request_id,run_id,item_id,platform,job_id,job_key,track_id,position,status,created_at,updated_at,confirmation)
                    VALUES (?,?,?,?,?,?,?,?,'PENDING',?,?,?)
                    """, rows, rows.size(), (ps, row) -> {
                ps.setString(1, row.requestId());
                ps.setString(2, row.runId());
                ps.setString(3, row.itemId());
                ps.setString(4, row.platform());
                ps.setLong(5, row.jobId());
                ps.setString(6, row.jobKey());
                ps.setObject(7, row.trackId());
                ps.setInt(8, row.position());
                ps.setString(9, row.createdAt());
                ps.setString(10, row.updatedAt());
                ps.setString(11, row.confirmation());
            }));
            return null;
        });
    }

    void transition(DeliveryRecord r, String previous) {
        int affected = runWrite(() -> db.update("""
                UPDATE manual_deliver_queue_record
                SET status=?,image_status=?,result_code=?,job_closed=?,updated_at=?
                WHERE platform=? AND run_id=? AND item_id=? AND status=?
                """, r.status(), r.imageResumeStatus(), r.resultCode(), r.jobClosed(), r.updatedAt(),
                r.platform(), r.runId(), r.itemId(), previous));
        if (affected != 1) throw new IllegalStateException("投递记录已变化，请先核对本轮结果");
    }

    /** 同一次在途投递超时后若拿到确定回执，仅按精确 (platform, run_id, item_id) 与预期原态纠正，绝不波及历史或已人工核对记录。 */
    boolean reconcileLateReceipt(DeliveryRecord next, String expectedStatus, String expectedImageStatus) {
        int affected = runWrite(() -> {
            if (expectedImageStatus != null) {
                return db.update("""
                        UPDATE manual_deliver_queue_record
                        SET status=?,image_status=?,result_code=?,job_closed=?,updated_at=?
                        WHERE platform=? AND run_id=? AND item_id=? AND status=? AND image_status=?
                        """, next.status(), next.imageResumeStatus(), next.resultCode(), next.jobClosed(), next.updatedAt(),
                        next.platform(), next.runId(), next.itemId(), expectedStatus, expectedImageStatus);
            }
            return db.update("""
                    UPDATE manual_deliver_queue_record
                    SET status=?,image_status=?,result_code=?,job_closed=?,updated_at=?
                    WHERE platform=? AND run_id=? AND item_id=? AND status=?
                    """, next.status(), next.imageResumeStatus(), next.resultCode(), next.jobClosed(), next.updatedAt(),
                    next.platform(), next.runId(), next.itemId(), expectedStatus);
        });
        return affected == 1;
    }

    boolean blocked(String platform, String key, long jobId) {
        return Boolean.TRUE.equals(db.queryForObject("""
                SELECT EXISTS(SELECT 1 FROM manual_deliver_queue_record
                    WHERE platform=? AND status='UNCONFIRMED' AND (job_key=? OR job_id=?))
                """, Boolean.class, platform, key, jobId));
    }

    DeliveryRecord request(String id) {
        return db.query(COLUMNS + " WHERE request_id=?", ROW, id).stream().findFirst().orElse(null);
    }

    List<DeliveryRecord> run(String platform, String run) {
        return db.query(COLUMNS + " WHERE platform=? AND run_id=? ORDER BY position", ROW, platform, run);
    }

    List<DeliveryRecord> recent(long before, int limit, boolean issues) {
        return db.query(COLUMNS + " WHERE rowid < ? " + (issues ? "AND " + ACTION : "")
                + " ORDER BY rowid DESC LIMIT ?", ROW, before > 0 ? before : Long.MAX_VALUE,
                Math.max(1, Math.min(100, limit)));
    }

    int actionCount() {
        return db.queryForObject("SELECT COUNT(*) FROM manual_deliver_queue_record WHERE " + ACTION, Integer.class);
    }

    DeliveryRecord find(String platform, String itemId) {
        return db.query(COLUMNS + " WHERE platform=? AND item_id=?", ROW, platform, itemId)
                .stream().findFirst().orElseThrow(() -> new IllegalArgumentException("找不到这条投递记录"));
    }

    void acknowledge(String platform, String itemId) {
        int affected = runWrite(() -> db.update("""
                UPDATE manual_deliver_queue_record SET acknowledged=1
                WHERE platform=? AND item_id=? AND status NOT IN ('PENDING','SENDING','UNCONFIRMED')
                """, platform, itemId));
        if (affected != 1) throw new IllegalStateException("请先核对整条投递的结果");
    }

    void reconcile(DeliveryRecord r, boolean sent) {
        int affected = runWrite(() -> db.update("""
                UPDATE manual_deliver_queue_record SET status=?, result_code='REVIEWED', acknowledged=1,updated_at=?
                WHERE platform=? AND item_id=? AND status='UNCONFIRMED'
                """, sent ? "SUCCESS" : "SKIPPED", Instant.now().toString(), r.platform(), r.itemId()));
        if (affected != 1) {
            throw new IllegalStateException("该项已核对，请刷新记录");
        }
    }
}
