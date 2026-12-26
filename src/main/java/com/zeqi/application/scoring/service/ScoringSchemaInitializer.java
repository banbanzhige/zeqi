package com.zeqi.application.scoring.service;

import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 评分与观测系统的 SQLite 幂等建表/补列初始化器。
 * <p>
 * 关键约束：
 * 1. 旧 boss_data 历史记录的 last_seen_at 保持 NULL，严禁使用 updated_at 回填，
 *    避免将历史投递修改时间误当作监控在招观测时间。
 * 2. 兼容老版本 db/zeqi.db，可反复执行且不覆盖用户已有数据。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class ScoringSchemaInitializer {

    private final DataSource dataSource;

    @PostConstruct
    public void ensureSchema() {
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            try { stmt.execute("PRAGMA busy_timeout = 5000"); } catch (SQLException ignore) {}
            ensureBossObservationColumns(stmt);
            ensureMultiPlatformTablesAndColumns(stmt);
            ensureDeliveryJournal(stmt);
            ensureScanHistory(stmt);
            stmt.executeUpdate("CREATE TABLE IF NOT EXISTS boss_detail_budget (day TEXT PRIMARY KEY, attempts INTEGER NOT NULL)");
            stmt.executeUpdate("CREATE TABLE IF NOT EXISTS boss_detail_cursor (scope TEXT PRIMARY KEY, next_index INTEGER NOT NULL)");
            stmt.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS platform_risk_cooldown (
                        platform TEXT PRIMARY KEY,
                        last_paused_at_ms INTEGER NOT NULL
                    )
                    """);
            var cooldownCols = loadTableColumns(stmt, "platform_risk_cooldown");
            addColumnIfMissing(stmt, cooldownCols, "platform_risk_cooldown", "cooldown_until_ms", "INTEGER");
            addColumnIfMissing(stmt, cooldownCols, "platform_risk_cooldown", "pause_reason", "TEXT");
            stmt.executeUpdate("""
                    CREATE TABLE IF NOT EXISTS platform_attempt_budget (
                        platform TEXT NOT NULL,
                        kind TEXT NOT NULL,
                        day TEXT NOT NULL,
                        attempts INTEGER NOT NULL,
                        PRIMARY KEY (platform, kind, day)
                    )
                    """);
            ensurePreferenceProfileTable(stmt);
            ensureUserResumeTable(stmt);
            ensureBossConfigResumeColumns(stmt);
            ensureJobEvaluationTable(stmt);
            ensureJobAnalysisTaskTable(stmt);
            ensureCompanyResearchCacheTable(stmt);
            ensureGeoCacheTable(stmt);
            ensureJobChangeLogTable(stmt);
            ensureApplicationTrackerTable(stmt);
            ensureJobTrackTable(conn, stmt);
            backfillLegacyTrackMembership(stmt);
            ensureNotificationTables(conn, stmt);
            ensureM3IntelAndHistoryTables(stmt);
            ensurePlatformCommTables(stmt);
            ensurePlatformExpectationTables(stmt);
            ensureSkillCatalogTable(stmt);
            ensureSoeTables(stmt);
            ensureJobFeedbackTable(stmt);
            ensureWpinTables(stmt);
            ensureGxrcTables(stmt);
            ensureExploreAndStarTables(stmt);
        } catch (SQLException e) {
            throw new IllegalStateException("初始化评分与观测数据库表失败", e);
        }
    }

    /** 仅存投递核对凭据，不存招呼语、图片、简历或平台返回正文。 */
    public static void ensureScanHistory(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS monitor_run_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT, platform TEXT NOT NULL, mode TEXT NOT NULL,
                    trigger_source TEXT NOT NULL, status TEXT NOT NULL, started_at TEXT NOT NULL,
                    finished_at TEXT NOT NULL, duration_seconds INTEGER NOT NULL, scanned INTEGER NOT NULL,
                    new_jobs INTEGER NOT NULL, qualified INTEGER NOT NULL, delivered INTEGER NOT NULL
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_monitor_run_history ON monitor_run_history(platform, id DESC)");
        stmt.executeUpdate("""
                CREATE TRIGGER IF NOT EXISTS trim_monitor_run_history AFTER INSERT ON monitor_run_history
                BEGIN
                    DELETE FROM monitor_run_history WHERE platform = NEW.platform AND id <= (
                        SELECT id FROM monitor_run_history WHERE platform = NEW.platform ORDER BY id DESC LIMIT 1 OFFSET 20
                    );
                END
                """);
    }

    public static void ensureDeliveryJournal(Statement stmt) throws SQLException {
        String table = "manual_deliver_queue_record";
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS manual_deliver_queue_record (
                  request_id TEXT PRIMARY KEY, run_id TEXT NOT NULL, item_id TEXT NOT NULL,
                  platform TEXT NOT NULL, job_id INTEGER NOT NULL, status TEXT NOT NULL,
                  created_at TEXT NOT NULL, updated_at TEXT NOT NULL
                )
                """);
        var columns = loadTableColumns(stmt, table);
        addColumnIfMissing(stmt, columns, table, "job_key", "TEXT");
        addColumnIfMissing(stmt, columns, table, "track_id", "INTEGER");
        addColumnIfMissing(stmt, columns, table, "position", "INTEGER NOT NULL DEFAULT 1");
        addColumnIfMissing(stmt, columns, table, "confirmation", "TEXT");
        addColumnIfMissing(stmt, columns, table, "image_status", "TEXT");
        addColumnIfMissing(stmt, columns, table, "result_code", "TEXT");
        addColumnIfMissing(stmt, columns, table, "acknowledged", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, columns, table, "job_closed", "INTEGER NOT NULL DEFAULT 0");
        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS idx_manual_delivery_item ON manual_deliver_queue_record(item_id)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_manual_delivery_run ON manual_deliver_queue_record(platform,run_id,position)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_manual_delivery_target ON manual_deliver_queue_record(platform,status,job_key)");
        // 仅裁剪已终结且无需人工核对的历史记录（保留最近 500 条已结算记录，绝不删待核对/未读异常项）。
        stmt.executeUpdate("""
                CREATE TRIGGER IF NOT EXISTS trim_manual_deliver_queue_record AFTER INSERT ON manual_deliver_queue_record
                BEGIN
                    DELETE FROM manual_deliver_queue_record
                    WHERE status NOT IN ('PENDING','SENDING','UNCONFIRMED')
                      AND (acknowledged = 1 OR (status <> 'FAILED'
                           AND COALESCE(image_status,'') NOT IN ('FAILED','UNCONFIRMED')
                           AND COALESCE(result_code,'') NOT IN ('LOGIN','RISK')))
                      AND rowid <= (
                        SELECT rowid FROM manual_deliver_queue_record
                        WHERE status NOT IN ('PENDING','SENDING','UNCONFIRMED')
                          AND (acknowledged = 1 OR (status <> 'FAILED'
                               AND COALESCE(image_status,'') NOT IN ('FAILED','UNCONFIRMED')
                               AND COALESCE(result_code,'') NOT IN ('LOGIN','RISK')))
                        ORDER BY rowid DESC LIMIT 1 OFFSET 500
                    );
                END
                """);
    }

    public static void ensureBossObservationColumns(Statement stmt) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('boss_data')")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        if (cols.isEmpty()) {
            return;
        }
        if (!cols.contains("first_seen_at")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN first_seen_at TEXT");
            stmt.executeUpdate("UPDATE boss_data SET first_seen_at = created_at WHERE first_seen_at IS NULL AND created_at IS NOT NULL");
            log.info("已为 boss_data 补充 first_seen_at 列并回填历史 created_at");
        }
        if (!cols.contains("last_seen_at")) {
            // 故意留空，等待首次监控扫描命中后再写入真实观测时间
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN last_seen_at TEXT");
            log.info("已为 boss_data 补充 last_seen_at 列（历史记录保持空值，等待监控首次命中）");
        }
        if (!cols.contains("seen_count")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN seen_count INTEGER NOT NULL DEFAULT 1");
            log.info("已为 boss_data 补充 seen_count 列");
        }
        if (!cols.contains("observation_status")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN observation_status TEXT NOT NULL DEFAULT 'ACTIVE'");
            stmt.executeUpdate("UPDATE boss_data SET observation_status = 'CLOSED_CONFIRMED' " +
                    "WHERE recruitment_status IS NOT NULL AND (" +
                    "recruitment_status LIKE '%暂停%' OR recruitment_status LIKE '%关闭%' " +
                    "OR recruitment_status LIKE '%下线%' OR recruitment_status LIKE '%停止%' OR recruitment_status LIKE '%结束%')");
            log.info("已为 boss_data 补充 observation_status 列");
        }
        if (!cols.contains("job_labels")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN job_labels TEXT");
            log.info("已为 boss_data 补充 job_labels 列");
        }
        if (!cols.contains("user_ignored")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN user_ignored INTEGER NOT NULL DEFAULT 0");
            stmt.executeUpdate("UPDATE boss_data SET user_ignored = 1, " +
                    "observation_status = CASE " +
                    "  WHEN recruitment_status IS NOT NULL AND (" +
                    "    recruitment_status LIKE '%暂停%' OR recruitment_status LIKE '%关闭%' " +
                    "    OR recruitment_status LIKE '%下线%' OR recruitment_status LIKE '%停止%' OR recruitment_status LIKE '%结束%') " +
                    "  THEN 'CLOSED_CONFIRMED' ELSE 'ACTIVE' END " +
                    "WHERE observation_status = 'IGNORED'");
            log.info("已为 boss_data 补充 user_ignored 列并解耦历史忽略状态");
        }
        if (!cols.contains("longitude")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN longitude REAL");
            log.info("已为 boss_data 补充 longitude 列");
        }
        if (!cols.contains("latitude")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN latitude REAL");
            log.info("已为 boss_data 补充 latitude 列");
        }
        if (!cols.contains("business_district")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN business_district TEXT");
            log.info("已为 boss_data 补充 business_district 列");
        }
        if (!cols.contains("geo_source")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN geo_source TEXT");
            log.info("已为 boss_data 补充 geo_source 列");
        }
        if (!cols.contains("last_detail_fetched_at")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN last_detail_fetched_at TEXT");
            // 已有完整 JD 的老岗位回填最近一次获取时间，避免上线后首轮复扫扎堆重复点击详情触发风控
            if (cols.contains("job_description")) {
                stmt.executeUpdate("UPDATE boss_data SET last_detail_fetched_at = COALESCE(last_seen_at, created_at) " +
                        "WHERE last_detail_fetched_at IS NULL AND job_description IS NOT NULL AND TRIM(job_description) <> ''");
            }
            log.info("已为 boss_data 补充 last_detail_fetched_at 列");
        }
        if (!cols.contains("last_verified_active_at")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN last_verified_active_at TEXT");
            log.info("已为 boss_data 补充 last_verified_active_at 列（独立记录实测确认仍在招时间）");
        }
        if (!cols.contains("closed_at")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN closed_at TEXT");
            log.info("已为 boss_data 补充 closed_at 列");
        }
        if (!cols.contains("is_baseline")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN is_baseline INTEGER NOT NULL DEFAULT 0");
            // 将历史建库首日（最早入库日期）的一批存量岗位标记为基线，避免把历史存量误判为“今日新出热岗”
            int marked = stmt.executeUpdate(
                    "UPDATE boss_data SET is_baseline = 1 " +
                    "WHERE substr(COALESCE(first_seen_at, created_at), 1, 10) = (" +
                    "  SELECT MIN(substr(COALESCE(first_seen_at, created_at), 1, 10)) " +
                    "  FROM boss_data WHERE COALESCE(first_seen_at, created_at) IS NOT NULL" +
                    ")"
            );
            log.info("已为 boss_data 补充 is_baseline 列，回填建库基线存量 {} 条", marked);
        }
        if (!cols.contains("user_archived")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN user_archived INTEGER NOT NULL DEFAULT 0");
            boolean hasChanges;
            try (ResultSet rs = stmt.executeQuery("SELECT 1 FROM sqlite_master WHERE name = 'job_change_log' AND type = 'table'")) {
                hasChanges = rs.next();
            }
            if (hasChanges) {
                stmt.executeUpdate("""
                        UPDATE boss_data SET user_archived = 1,
                            observation_status = CASE
                                WHEN recruitment_status LIKE '%暂停%' OR recruitment_status LIKE '%关闭%'
                                     OR recruitment_status LIKE '%下线%' OR recruitment_status LIKE '%停止%'
                                     OR recruitment_status LIKE '%结束%'
                                THEN observation_status ELSE 'ACTIVE' END
                        WHERE observation_status = 'CLOSED_CONFIRMED' AND EXISTS (
                            SELECT 1 FROM job_change_log
                            WHERE platform = 'boss' AND source_row_id = boss_data.id
                              AND new_value = '已停招（手动归档）'
                        )
                        """);
            }
        }
        if (!cols.contains("hr_status_observed_at")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN hr_status_observed_at TEXT");
            if (cols.contains("hr_active_status")) {
                stmt.executeUpdate("UPDATE boss_data SET hr_status_observed_at = last_detail_fetched_at "
                        + "WHERE TRIM(COALESCE(hr_active_status, '')) <> ''");
            }
        }
        if (!cols.contains("search_keywords")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN search_keywords TEXT");
            log.info("已为 boss_data 补充 search_keywords 列（用于按抓取搜索词维度筛选与对比）");
        }
        if (!cols.contains("track_ids_json")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN track_ids_json TEXT");
            log.info("已为 boss_data 补充 track_ids_json 列（用于记录命中的求职岗位轨道 ID）");
        }
        if (!cols.contains("source_type")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN source_type TEXT NOT NULL DEFAULT 'KEYWORD_SEARCH'");
            log.info("已为 boss_data 补充 source_type 列（默认 KEYWORD_SEARCH）");
        }
        if (!cols.contains("source_expect_id")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN source_expect_id TEXT");
        }
        if (!cols.contains("source_expect_label")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN source_expect_label TEXT");
        }
        if (!cols.contains("is_platform_favorite")) {
            stmt.executeUpdate("ALTER TABLE boss_data ADD COLUMN is_platform_favorite INTEGER NOT NULL DEFAULT 0");
        }
    }

    /**
     * Phase 5：为智联 / 猎聘 / 51job 数据表与配置表幂等补齐统一观测、详情、地理与纯采集监控列，
     * 100% 兼容老库老数据。
     */
    public static void ensureMultiPlatformTablesAndColumns(Statement stmt) throws SQLException {
        ensurePlatformDataExtensionColumns(stmt, "zhilian_data", false);
        ensurePlatformDataExtensionColumns(stmt, "liepin_data", true);
        ensurePlatformDataExtensionColumns(stmt, "job51_data", true);

        ensurePlatformConfigExtensionColumns(stmt, "zhilian_config");
        ensurePlatformConfigExtensionColumns(stmt, "liepin_config");
        ensurePlatformConfigExtensionColumns(stmt, "job51_config");
    }

    private static Set<String> loadTableColumns(Statement stmt, String tableName) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('" + tableName + "')")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        return cols;
    }

    private static void addColumnIfMissing(Statement stmt, Set<String> cols, String table, String col, String ddlType) throws SQLException {
        if (!cols.contains(col)) {
            stmt.executeUpdate("ALTER TABLE " + table + " ADD COLUMN " + col + " " + ddlType);
            cols.add(col);
        }
    }

    private static void ensurePlatformDataExtensionColumns(Statement stmt, String table, boolean hasDeliveredFlag) throws SQLException {
        Set<String> cols = loadTableColumns(stmt, table);
        if (cols.isEmpty()) {
            return;
        }
        if ("zhilian_data".equals(table)) {
            addColumnIfMissing(stmt, cols, table, "industry", "TEXT");
            addColumnIfMissing(stmt, cols, table, "company_scale", "TEXT");
            addColumnIfMissing(stmt, cols, table, "company_number", "TEXT");
            addColumnIfMissing(stmt, cols, table, "hr_name", "TEXT");
            addColumnIfMissing(stmt, cols, table, "hr_title", "TEXT");
            addColumnIfMissing(stmt, cols, table, "jd_complete", "INTEGER");
        }
        addColumnIfMissing(stmt, cols, table, "delivery_status", "TEXT DEFAULT '未投递'");
        if (hasDeliveredFlag && cols.contains("delivered")) {
            // 幂等同步历史 delivered=1 记录（防止早期迁移漏同步 delivery_status 或 delivered_at）
            stmt.executeUpdate(
                    "UPDATE " + table + " SET delivery_status = '已投递' " +
                    "WHERE delivered = 1 AND (delivery_status IS NULL OR TRIM(delivery_status) = '' OR delivery_status = '未投递')"
            );
        }
        addColumnIfMissing(stmt, cols, table, "delivered_at", "TEXT");
        addColumnIfMissing(stmt, cols, table, "delivered_at_unknown", "INTEGER NOT NULL DEFAULT 0");
        if (cols.contains("update_time")) {
            String deliveredPredicate = (hasDeliveredFlag && cols.contains("delivered"))
                    ? "(delivery_status = '已投递' OR delivered = 1)"
                    : "delivery_status = '已投递'";
            stmt.executeUpdate(
                    "UPDATE " + table + " SET delivered_at = CASE " +
                    "WHEN typeof(update_time) IN ('integer', 'real') THEN " +
                    "  datetime(CASE WHEN ABS(update_time) >= 100000000000 THEN update_time / 1000.0 ELSE update_time END, 'unixepoch', 'localtime') " +
                    "WHEN typeof(update_time) = 'text' AND update_time GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*' AND update_time NOT GLOB '*[^0-9]*' THEN " +
                    "  datetime(CASE WHEN CAST(update_time AS INTEGER) >= 100000000000 THEN CAST(update_time AS REAL) / 1000.0 ELSE CAST(update_time AS REAL) END, 'unixepoch', 'localtime') " +
                    "ELSE update_time END " +
                    "WHERE " + deliveredPredicate + " AND delivered_at IS NULL " +
                    "AND delivered_at_unknown = 0 AND update_time IS NOT NULL"
            );
        }

        addColumnIfMissing(stmt, cols, table, "financing_stage", "TEXT");
        addColumnIfMissing(stmt, cols, table, "company_address", "TEXT");
        addColumnIfMissing(stmt, cols, table, "introduce", "TEXT");
        addColumnIfMissing(stmt, cols, table, "hr_active_status", "TEXT");
        addColumnIfMissing(stmt, cols, table, "hr_status_observed_at", "TEXT");
        addColumnIfMissing(stmt, cols, table, "job_description", "TEXT");
        addColumnIfMissing(stmt, cols, table, "job_labels", "TEXT");
        addColumnIfMissing(stmt, cols, table, "recruitment_status", "TEXT");

        boolean addedFirstSeen = !cols.contains("first_seen_at");
        addColumnIfMissing(stmt, cols, table, "first_seen_at", "TEXT");
        if (addedFirstSeen && cols.contains("create_time")) {
            // 兼容旧版猎聘/智联表用 INTEGER 毫秒时间戳写入 create_time：转为标准日期时间字符串，避免 MyBatis LocalDateTime 反序列化失败
            stmt.executeUpdate(
                    "UPDATE " + table + " SET first_seen_at = CASE " +
                    "WHEN typeof(create_time) IN ('integer', 'real') THEN " +
                    "  datetime(CASE WHEN ABS(create_time) >= 100000000000 THEN create_time / 1000.0 ELSE create_time END, 'unixepoch', 'localtime') " +
                    "WHEN typeof(create_time) = 'text' AND create_time GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*' AND create_time NOT GLOB '*[^0-9]*' THEN " +
                    "  datetime(CASE WHEN CAST(create_time AS INTEGER) >= 100000000000 THEN CAST(create_time AS REAL) / 1000.0 ELSE CAST(create_time AS REAL) END, 'unixepoch', 'localtime') " +
                    "ELSE create_time END " +
                    "WHERE first_seen_at IS NULL AND create_time IS NOT NULL"
            );
        }
        // 幂等自愈：清洗早期迁移已复制到 TEXT 列中的纯数字时间戳，防止历史库升级后读取异常
        stmt.executeUpdate(
                "UPDATE " + table + " SET first_seen_at = " +
                "  datetime(CASE WHEN CAST(first_seen_at AS INTEGER) >= 100000000000 THEN CAST(first_seen_at AS REAL) / 1000.0 ELSE CAST(first_seen_at AS REAL) END, 'unixepoch', 'localtime') " +
                "WHERE first_seen_at IS NOT NULL AND (" +
                "  typeof(first_seen_at) IN ('integer', 'real') " +
                "  OR (first_seen_at GLOB '[0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9][0-9]*' AND first_seen_at NOT GLOB '*[^0-9]*')" +
                ")"
        );
        // last_seen_at 故意留空，等待首次增量观测命中后再写入真实时间
        addColumnIfMissing(stmt, cols, table, "last_seen_at", "TEXT");
        addColumnIfMissing(stmt, cols, table, "seen_count", "INTEGER NOT NULL DEFAULT 1");
        addColumnIfMissing(stmt, cols, table, "observation_status", "TEXT NOT NULL DEFAULT 'ACTIVE'");
        addColumnIfMissing(stmt, cols, table, "user_ignored", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, cols, table, "user_archived", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, cols, table, "is_baseline", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, cols, table, "last_detail_fetched_at", "TEXT");
        addColumnIfMissing(stmt, cols, table, "last_verified_active_at", "TEXT");
        addColumnIfMissing(stmt, cols, table, "closed_at", "TEXT");
        addColumnIfMissing(stmt, cols, table, "search_keywords", "TEXT");
        addColumnIfMissing(stmt, cols, table, "track_ids_json", "TEXT");
        addColumnIfMissing(stmt, cols, table, "source_type", "TEXT NOT NULL DEFAULT 'KEYWORD_SEARCH'");
        addColumnIfMissing(stmt, cols, table, "source_expect_id", "TEXT");
        addColumnIfMissing(stmt, cols, table, "source_expect_label", "TEXT");
        addColumnIfMissing(stmt, cols, table, "is_platform_favorite", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, cols, table, "longitude", "REAL");
        addColumnIfMissing(stmt, cols, table, "latitude", "REAL");
        addColumnIfMissing(stmt, cols, table, "business_district", "TEXT");
        addColumnIfMissing(stmt, cols, table, "geo_source", "TEXT");
        if ("job51_data".equals(table) && cols.contains("job_id") && cols.contains("job_link")) {
            // 幂等自愈：将历史遗留的 we.51job.com/pc/jobdetail 空白占位链接批量升级为官方 jobs.51job.com/all/<id>.html，
            // 并对同步修复且仍缺 JD 的记录清除旧失败冷却（严禁修改 update_time）。
            int repairedLinks = stmt.executeUpdate(
                    "UPDATE job51_data " +
                    "SET job_link = 'https://jobs.51job.com/all/' || job_id || '.html', " +
                    "    last_detail_fetched_at = CASE " +
                    "      WHEN job_description IS NULL OR TRIM(job_description) = '' THEN NULL " +
                    "      ELSE last_detail_fetched_at " +
                    "    END " +
                    "WHERE job_id IS NOT NULL AND job_id > 0 " +
                    "  AND (job_link IS NULL OR TRIM(job_link) = '' OR LOWER(job_link) LIKE '%/pc/jobdetail%')"
            );
            if (repairedLinks > 0) {
                log.info("已自动修复 {} 条 51job 历史占位详情链接并解除空 JD 冷却", repairedLinks);
            }
            sanitizeLegacyJob51AreaAndMeta(stmt);
        }
    }

    /**
     * 幂等自愈：清洗历史 51job 脏 `job_area` / 脏 `business_district`（含换行、竖线、空白拼接、RPO 客户公司前缀及 `.textContent` 无缝粘连串），
     * 拆分回填干净地区、商圈、经验、学历并去除重复标签；流式筛选变更行后单事务批提交，绝不修改 `update_time` 或投递状态。
     */
    private static void sanitizeLegacyJob51AreaAndMeta(Statement stmt) throws SQLException {
        Set<String> cols = loadTableColumns(stmt, "job51_data");
        if (!cols.contains("job_id") || !cols.contains("job_area")
                || !cols.contains("job_exp_req") || !cols.contains("job_edu_req")) {
            return;
        }
        boolean hasDistrict = cols.contains("business_district");
        boolean hasLabels = cols.contains("job_labels");
        record CleanUpdate(long jobId, String area, String district, String exp, String edu, String labels) {}
        List<CleanUpdate> updates = new ArrayList<>();
        String sql = "SELECT job_id, job_area, "
                + (hasDistrict ? "business_district" : "NULL") + ", "
                + "job_exp_req, job_edu_req, "
                + (hasLabels ? "job_labels" : "NULL")
                + " FROM job51_data WHERE job_id IS NOT NULL";
        try (ResultSet rs = stmt.executeQuery(sql)) {
            while (rs.next()) {
                long jobId = rs.getLong(1);
                String area = rs.getString(2);
                String district = rs.getString(3);
                String exp = rs.getString(4);
                String edu = rs.getString(5);
                String labels = rs.getString(6);

                boolean dirtyArea = com.zeqi.worker.job51.Job51.isDirtyJobArea(area);
                boolean dirtyDistrict = hasDistrict && com.zeqi.worker.job51.Job51.isDirtyBusinessDistrict(district);
                String nextArea = area;
                String nextDist = district;
                String nextExp = exp;
                String nextEdu = edu;
                boolean changed = false;

                if (dirtyArea) {
                    var parsed = com.zeqi.worker.job51.Job51.parseDetailMsgMeta(area);
                    if (!java.util.Objects.equals(parsed.area(), area)) {
                        nextArea = parsed.area();
                        changed = true;
                    }
                    if ((nextExp == null || nextExp.isBlank()) && parsed.experience() != null) {
                        nextExp = parsed.experience();
                        changed = true;
                    }
                    if ((nextEdu == null || nextEdu.isBlank()) && parsed.degree() != null) {
                        nextEdu = parsed.degree();
                        changed = true;
                    }
                }
                if (hasDistrict) {
                    if (dirtyDistrict) {
                        String derived = (nextArea != null && !nextArea.isBlank())
                                ? com.zeqi.worker.job51.Job51.extractDistrictFromArea(nextArea)
                                : null;
                        if (!java.util.Objects.equals(derived, nextDist)) {
                            nextDist = derived;
                            changed = true;
                        }
                    } else if (dirtyArea && nextArea != null && !nextArea.isBlank()
                            && (nextDist == null || nextDist.isBlank())) {
                        String derived = com.zeqi.worker.job51.Job51.extractDistrictFromArea(nextArea);
                        if (derived != null && !derived.equals(nextDist)) {
                            nextDist = derived;
                            changed = true;
                        }
                    }
                }
                String nextLabels = labels;
                if (hasLabels && com.zeqi.worker.job51.Job51.mayContainRedundantMetaLabel(labels, nextExp, nextEdu)) {
                    String cleanedLabels = com.zeqi.worker.job51.Job51.stripRedundantMetaLabelsJson(
                            labels, nextExp, nextEdu);
                    if (!java.util.Objects.equals(cleanedLabels, labels)) {
                        nextLabels = cleanedLabels;
                        changed = true;
                    }
                }
                if (changed) {
                    updates.add(new CleanUpdate(jobId, nextArea, nextDist, nextExp, nextEdu, nextLabels));
                }
            }
        }
        if (updates.isEmpty()) return;

        Connection conn = stmt.getConnection();
        String updateSql = "UPDATE job51_data SET job_area = ?, job_exp_req = ?, job_edu_req = ?"
                + (hasDistrict ? ", business_district = ?" : "")
                + (hasLabels ? ", job_labels = ?" : "")
                + " WHERE job_id = ?";
        boolean prevAutoCommit = conn.getAutoCommit();
        if (prevAutoCommit) {
            conn.setAutoCommit(false);
        }
        try (java.sql.PreparedStatement ps = conn.prepareStatement(updateSql)) {
            for (CleanUpdate u : updates) {
                int idx = 1;
                ps.setString(idx++, u.area());
                ps.setString(idx++, u.exp());
                ps.setString(idx++, u.edu());
                if (hasDistrict) ps.setString(idx++, u.district());
                if (hasLabels) ps.setString(idx++, u.labels());
                ps.setLong(idx, u.jobId());
                ps.addBatch();
            }
            ps.executeBatch();
            if (prevAutoCommit) {
                conn.commit();
            }
        } catch (SQLException ex) {
            if (prevAutoCommit) {
                try { conn.rollback(); } catch (SQLException ignored) {}
            }
            throw ex;
        } finally {
            if (prevAutoCommit) {
                try { conn.setAutoCommit(true); } catch (SQLException ignored) {}
            }
        }
        log.info("已自动清洗 {} 条 51job 历史脏地区/商圈/经验/学历/重复标签元信息（未修改 update_time）", updates.size());
    }

    private static void ensurePlatformConfigExtensionColumns(Statement stmt, String table) throws SQLException {
        Set<String> cols = loadTableColumns(stmt, table);
        if (cols.isEmpty()) {
            return;
        }
        addColumnIfMissing(stmt, cols, table, "auto_deliver", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, cols, table, "monitor_enabled", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, cols, table, "monitor_interval_minutes", "INTEGER NOT NULL DEFAULT 30");
        addColumnIfMissing(stmt, cols, table, "monitor_active_hours", "TEXT DEFAULT '09:00-21:00'");
        addColumnIfMissing(stmt, cols, table, "monitor_max_scan", "INTEGER NOT NULL DEFAULT 40");
        addColumnIfMissing(stmt, cols, table, "full_max_scan", "INTEGER NOT NULL DEFAULT 120");
        addColumnIfMissing(stmt, cols, table, "monitor_detail_click_limit", "INTEGER NOT NULL DEFAULT 15");
        addColumnIfMissing(stmt, cols, table, "full_detail_click_limit", "INTEGER NOT NULL DEFAULT 60");
        addColumnIfMissing(stmt, cols, table, "full_refresh_existing", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, cols, table, "monitor_daily_detail_limit", "INTEGER NOT NULL DEFAULT 150");
        addColumnIfMissing(stmt, cols, table, "monitor_detail_cooldown_hours", "INTEGER NOT NULL DEFAULT 24");
        addColumnIfMissing(stmt, cols, table, "monitor_rescan_grades", "TEXT DEFAULT 'S,A'");
        addColumnIfMissing(stmt, cols, table, "daily_deliver_limit", "INTEGER NOT NULL DEFAULT 30");
        addColumnIfMissing(stmt, cols, table, "manual_batch_deliver_limit", "INTEGER NOT NULL DEFAULT 10");
        addColumnIfMissing(stmt, cols, table, "enable_expect_feed", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, cols, table, "enable_keyword_search", "INTEGER NOT NULL DEFAULT 1");
        addColumnIfMissing(stmt, cols, table, "pending_queue_limit", "INTEGER NOT NULL DEFAULT 120");
        addColumnIfMissing(stmt, cols, table, "pending_queue_resume_limit", "INTEGER NOT NULL DEFAULT 90");
    }

    private void ensurePreferenceProfileTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS user_preference_profile (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    is_active INTEGER NOT NULL DEFAULT 1,
                    preset_mode TEXT NOT NULL DEFAULT 'BALANCED',
                    profile_input_hash TEXT,
                    scoring_revision INTEGER NOT NULL DEFAULT 1,
                    target_roles_json TEXT,
                    target_level TEXT DEFAULT '[]',
                    core_skills_json TEXT,
                    bonus_skills_json TEXT,
                    resume_text TEXT,
                    expected_salary_min_k INTEGER,
                    expected_salary_max_k INTEGER,
                    hard_floor_salary_k INTEGER,
                    home_city TEXT,
                    preferred_districts_json TEXT,
                    remote_preference TEXT DEFAULT 'ANY',
                    subjective_ratio REAL NOT NULL DEFAULT 0.55,
                    weights_json TEXT,
                    dimension_stars_json TEXT,
                    hard_veto_rules_json TEXT,
                    unseen_warn_days INTEGER NOT NULL DEFAULT 7,
                    unseen_demote_days INTEGER NOT NULL DEFAULT 14,
                    sync_with_boss_config INTEGER NOT NULL DEFAULT 1,
                    preferred_industries_json TEXT,
                    preferred_scales_json TEXT,
                    preferred_stages_json TEXT,
                    preferred_degrees_json TEXT,
                    preferred_experiences_json TEXT,
                    job_type TEXT DEFAULT '全职',
                    filter_dead_hr INTEGER NOT NULL DEFAULT 1,
                    user_degree TEXT,
                    exclude_keywords_json TEXT,
                    active_resume_id INTEGER,
                    greeting_introduce TEXT,
                    created_at TEXT,
                    updated_at TEXT
                )
                """);

        // 幂等为已存在的 user_preference_profile 补齐新增列
        Set<String> cols = new HashSet<>();
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('user_preference_profile')")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        if (!cols.contains("dimension_stars_json")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN dimension_stars_json TEXT");
        }
        if (!cols.contains("scoring_revision")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN scoring_revision INTEGER NOT NULL DEFAULT 1");
        }
        if (!cols.contains("sync_with_boss_config")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN sync_with_boss_config INTEGER NOT NULL DEFAULT 1");
        }
        if (!cols.contains("preferred_industries_json")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN preferred_industries_json TEXT");
        }
        if (!cols.contains("preferred_scales_json")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN preferred_scales_json TEXT");
        }
        if (!cols.contains("preferred_stages_json")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN preferred_stages_json TEXT");
        }
        if (!cols.contains("preferred_degrees_json")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN preferred_degrees_json TEXT");
        }
        if (!cols.contains("preferred_experiences_json")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN preferred_experiences_json TEXT");
        }
        if (!cols.contains("job_type")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN job_type TEXT DEFAULT '全职'");
        }
        if (!cols.contains("filter_dead_hr")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN filter_dead_hr INTEGER NOT NULL DEFAULT 1");
        }
        if (!cols.contains("user_degree")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN user_degree TEXT");
        }
        if (!cols.contains("exclude_keywords_json")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN exclude_keywords_json TEXT");
        }
        if (!cols.contains("active_resume_id")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN active_resume_id INTEGER");
        }
        if (!cols.contains("greeting_introduce")) {
            stmt.executeUpdate("ALTER TABLE user_preference_profile ADD COLUMN greeting_introduce TEXT");
        }
    }

    private void ensureUserResumeTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS user_resume (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    title TEXT NOT NULL,
                    file_name TEXT NOT NULL,
                    file_ext TEXT NOT NULL,
                    file_size INTEGER NOT NULL DEFAULT 0,
                    page_count INTEGER,
                    file_sha256 TEXT NOT NULL,
                    relative_path TEXT NOT NULL,
                    image_relative_path TEXT,
                    role_tags_json TEXT,
                    resume_kind TEXT NOT NULL DEFAULT 'MASTER',
                    parent_resume_id INTEGER,
                    platform_sync_source TEXT,
                    target_platform TEXT,
                    target_job_id INTEGER,
                    target_job_title TEXT,
                    target_company_name TEXT,
                    tailor_report_json TEXT,
                    extraction_status TEXT NOT NULL DEFAULT 'OK',
                    parse_mode TEXT NOT NULL DEFAULT 'LOCAL_RULE',
                    model_used TEXT,
                    raw_text TEXT,
                    sanitized_text TEXT,
                    structured_markdown TEXT,
                    summary_text TEXT,
                    parsed_profile_json TEXT,
                    masked_count INTEGER NOT NULL DEFAULT 0,
                    is_active INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT,
                    updated_at TEXT
                )
                """);
        Set<String> cols = new HashSet<>();
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('user_resume')")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        if (!cols.contains("image_relative_path")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN image_relative_path TEXT");
        }
        if (!cols.contains("role_tags_json")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN role_tags_json TEXT");
        }
        if (!cols.contains("resume_kind")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN resume_kind TEXT NOT NULL DEFAULT 'MASTER'");
        }
        if (!cols.contains("parent_resume_id")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN parent_resume_id INTEGER");
        }
        if (!cols.contains("target_platform")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN target_platform TEXT");
        }
        addColumnIfMissing(stmt, cols, "user_resume", "platform_resume_identity", "TEXT");
        if (!cols.contains("platform_sync_source")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN platform_sync_source TEXT");
            // 旧版同步同时写入平台、固定文件名和母版类型。本地同名上传没有平台标记。
            stmt.executeUpdate("""
                    UPDATE user_resume SET platform_sync_source = target_platform
                    WHERE target_platform IN ('boss', 'zhilian', 'liepin', 'job51')
                      AND file_name = target_platform || '-online-resume.md'
                      AND COALESCE(resume_kind, 'MASTER') = 'MASTER'
                      AND parent_resume_id IS NULL
                    """);
        }
        if (!cols.contains("target_job_id")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN target_job_id INTEGER");
        }
        if (!cols.contains("target_job_title")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN target_job_title TEXT");
        }
        if (!cols.contains("target_company_name")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN target_company_name TEXT");
        }
        if (!cols.contains("tailor_report_json")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN tailor_report_json TEXT");
        }
        if (!cols.contains("target_track_id")) {
            stmt.executeUpdate("ALTER TABLE user_resume ADD COLUMN target_track_id INTEGER");
        }
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_user_resume_active ON user_resume (is_active, updated_at)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_user_resume_sha256 ON user_resume (file_sha256)");
        stmt.executeUpdate("""
                CREATE INDEX IF NOT EXISTS idx_user_resume_kind_job_track
                ON user_resume (resume_kind, target_platform, target_job_id, target_track_id)
                """);
        ensureResumeTailorDismissalTable(stmt);
    }

    private void ensureResumeTailorDismissalTable(Statement stmt) throws SQLException {
        String table = "resume_tailor_dismissal";
        Set<String> columns = loadTableColumns(stmt, table);
        String create = """
                CREATE TABLE IF NOT EXISTS resume_tailor_dismissal (
                    platform TEXT NOT NULL,
                    job_id INTEGER NOT NULL,
                    target_track_id INTEGER
                )
                """;
        if (columns.contains("job_id") && !columns.contains("target_track_id")) {
            stmt.execute("SAVEPOINT migrate_tailor_dismissals");
            try {
                stmt.executeUpdate("ALTER TABLE resume_tailor_dismissal RENAME TO resume_tailor_dismissal_legacy");
                stmt.executeUpdate(create);
                stmt.executeUpdate("""
                        INSERT INTO resume_tailor_dismissal (platform, job_id)
                        SELECT platform, job_id FROM resume_tailor_dismissal_legacy
                        """);
                stmt.executeUpdate("DROP TABLE resume_tailor_dismissal_legacy");
                stmt.execute("RELEASE migrate_tailor_dismissals");
            } catch (SQLException e) {
                stmt.execute("ROLLBACK TO migrate_tailor_dismissals");
                stmt.execute("RELEASE migrate_tailor_dismissals");
                throw e;
            }
        } else {
            stmt.executeUpdate(create);
        }
        stmt.executeUpdate("""
                CREATE UNIQUE INDEX IF NOT EXISTS uk_resume_tailor_dismissal_scope
                ON resume_tailor_dismissal (platform, job_id, coalesce(target_track_id, 0))
                """);
    }

    private void ensureBossConfigResumeColumns(Statement stmt) throws SQLException {
        Set<String> cols = new HashSet<>();
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('boss_config')")) {
            while (rs.next()) {
                cols.add(rs.getString("name"));
            }
        }
        if (cols.isEmpty()) {
            return;
        }
        if (!cols.contains("default_resume_id")) {
            stmt.executeUpdate("ALTER TABLE boss_config ADD COLUMN default_resume_id INTEGER");
        }
    }

    private void ensureJobEvaluationTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS job_evaluation (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    source_row_id INTEGER,
                    job_key TEXT NOT NULL,
                    company_name TEXT,
                    eval_stage TEXT NOT NULL,
                    total_score REAL,
                    subjective_score REAL,
                    objective_score REAL,
                    risk_penalty REAL NOT NULL DEFAULT 0,
                    grade TEXT,
                    quadrant_label TEXT,
                    veto_triggered INTEGER NOT NULL DEFAULT 0,
                    veto_reasons_json TEXT,
                    coverage_ratio REAL,
                    overall_confidence TEXT,
                    recommend_reasons_json TEXT,
                    dimension_scores_json TEXT,
                    signals_json TEXT,
                    red_flags_json TEXT,
                    pros_cons_json TEXT,
                    interview_questions_json TEXT,
                    interview_prep_json TEXT,
                    resume_tailor_json TEXT,
                    company_snapshot_json TEXT,
                    tailored_greeting TEXT,
                    profile_input_hash TEXT,
                    scoring_revision INTEGER,
                    company_cache_version INTEGER,
                    company_research_key TEXT,
                    stale_flag INTEGER NOT NULL DEFAULT 0,
                    model_used TEXT,
                    prompt_version TEXT,
                    analyzed_at TEXT,
                    created_at TEXT,
                    updated_at TEXT
                )
                """);
        boolean hasScoringRevision = false;
        boolean hasInterviewPrepJson = false;
        boolean hasResumeTailorJson = false;
        boolean hasAiResumeInputHash = false;
        boolean hasAiIntelInputHash = false;
        boolean hasCompanyResearchKey = false;
        boolean hasTrackId = false;
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('job_evaluation')")) {
            while (rs.next()) {
                String col = rs.getString("name");
                if ("scoring_revision".equals(col)) hasScoringRevision = true;
                if ("interview_prep_json".equals(col)) hasInterviewPrepJson = true;
                if ("resume_tailor_json".equals(col)) hasResumeTailorJson = true;
                if ("ai_resume_input_hash".equals(col)) hasAiResumeInputHash = true;
                if ("ai_intel_input_hash".equals(col)) hasAiIntelInputHash = true;
                if ("company_research_key".equals(col)) hasCompanyResearchKey = true;
                if ("track_id".equals(col)) hasTrackId = true;
            }
        }
        if (!hasScoringRevision) {
            stmt.executeUpdate("ALTER TABLE job_evaluation ADD COLUMN scoring_revision INTEGER");
        }
        if (!hasInterviewPrepJson) {
            stmt.executeUpdate("ALTER TABLE job_evaluation ADD COLUMN interview_prep_json TEXT");
            log.info("已为 job_evaluation 补充 interview_prep_json 列（用于存储 Stage 2 按需面试攻略与 STAR 腹稿）");
        }
        if (!hasAiResumeInputHash) {
            stmt.executeUpdate("ALTER TABLE job_evaluation ADD COLUMN ai_resume_input_hash TEXT");
        }
        if (!hasAiIntelInputHash) {
            stmt.executeUpdate("ALTER TABLE job_evaluation ADD COLUMN ai_intel_input_hash TEXT");
        }
        if (!hasResumeTailorJson) {
            stmt.executeUpdate("ALTER TABLE job_evaluation ADD COLUMN resume_tailor_json TEXT");
            log.info("已为 job_evaluation 补充 resume_tailor_json 列（用于存储一岗一策按需简历微调与导出方案）");
        }
        if (!hasCompanyResearchKey) {
            stmt.executeUpdate("ALTER TABLE job_evaluation ADD COLUMN company_research_key TEXT");
        }
        if (!hasTrackId) {
            stmt.executeUpdate("ALTER TABLE job_evaluation ADD COLUMN track_id INTEGER NOT NULL DEFAULT 1");
            log.info("已为 job_evaluation 补充 track_id 列（支持同岗多求职轨道独立评分）");
        }
        // 旧报告使用的是只按公司名复用的历史资料，保留报告并提示重评。
        stmt.executeUpdate("""
                UPDATE job_evaluation SET stale_flag = 1
                WHERE eval_stage = 'AI_DEEP' AND company_research_key IS NULL AND stale_flag = 0
                """);
        stmt.executeUpdate("DROP INDEX IF EXISTS uk_job_eval_key_stage");
        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_job_eval_key_stage_track ON job_evaluation(platform, job_key, eval_stage, track_id)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_job_eval_source ON job_evaluation(platform, source_row_id, eval_stage)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_job_eval_stage_score ON job_evaluation(platform, eval_stage, total_score DESC)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_job_eval_track_stage_score ON job_evaluation(platform, track_id, eval_stage, total_score DESC)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_job_eval_research_key ON job_evaluation(company_research_key, eval_stage)");
    }

    private void ensureJobAnalysisTaskTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS job_analysis_task (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    source_row_id INTEGER,
                    job_key TEXT NOT NULL,
                    company_name TEXT,
                    job_name TEXT,
                    status TEXT NOT NULL DEFAULT 'QUEUED',
                    priority INTEGER NOT NULL DEFAULT 0,
                    force_refresh_company INTEGER NOT NULL DEFAULT 0,
                    error_message TEXT,
                    retry_count INTEGER NOT NULL DEFAULT 0,
                    created_at TEXT,
                    started_at TEXT,
                    last_attempt_at TEXT,
                    finished_at TEXT
                )
                """);
        boolean hasLastAttemptAt = false;
        boolean hasTaskTrackId = false;
        boolean hasTaskSource = false;
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('job_analysis_task')")) {
            while (rs.next()) {
                String col = rs.getString("name");
                if ("last_attempt_at".equals(col)) hasLastAttemptAt = true;
                if ("track_id".equals(col)) hasTaskTrackId = true;
                if ("task_source".equals(col)) hasTaskSource = true;
            }
        }
        if (!hasLastAttemptAt) {
            stmt.executeUpdate("ALTER TABLE job_analysis_task ADD COLUMN last_attempt_at TEXT");
            stmt.executeUpdate("UPDATE job_analysis_task SET last_attempt_at = started_at WHERE started_at IS NOT NULL");
        }
        if (!hasTaskSource) {
            stmt.executeUpdate("ALTER TABLE job_analysis_task ADD COLUMN task_source TEXT NOT NULL DEFAULT 'LEGACY'");
        }
        if (!hasTaskTrackId) {
            stmt.executeUpdate("ALTER TABLE job_analysis_task ADD COLUMN track_id INTEGER NOT NULL DEFAULT 1");
        }
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_analysis_task_status ON job_analysis_task(status, priority DESC, created_at ASC)");
    }

    private void ensureCompanyResearchCacheTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS company_research_cache (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    company_name TEXT NOT NULL,
                    research_key TEXT,
                    legal_entity_name TEXT,
                    industry TEXT,
                    city_hint TEXT,
                    cache_version INTEGER NOT NULL DEFAULT 1,
                    snapshot_json TEXT,
                    evidences_json TEXT,
                    red_flags_json TEXT,
                    user_notes TEXT,
                    user_notes_updated_at TEXT,
                    updated_at TEXT,
                    expires_at TEXT
                )
                """);
        boolean hasResearchKey = false;
        boolean hasUserNotes = false;
        boolean hasUserNotesUpdatedAt = false;
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('company_research_cache')")) {
            while (rs.next()) {
                String col = rs.getString("name");
                if ("research_key".equals(col)) hasResearchKey = true;
                if ("user_notes".equals(col)) hasUserNotes = true;
                if ("user_notes_updated_at".equals(col)) hasUserNotesUpdatedAt = true;
            }
        }
        if (!hasResearchKey) stmt.executeUpdate("ALTER TABLE company_research_cache ADD COLUMN research_key TEXT");
        if (!hasUserNotes) stmt.executeUpdate("ALTER TABLE company_research_cache ADD COLUMN user_notes TEXT");
        if (!hasUserNotesUpdatedAt) stmt.executeUpdate("ALTER TABLE company_research_cache ADD COLUMN user_notes_updated_at TEXT");
        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_company_research_key ON company_research_cache(research_key)");
        stmt.executeUpdate("DROP INDEX IF EXISTS uk_company_cache_name");
    }

    private void ensureGeoCacheTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS geo_cache (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    query_key TEXT NOT NULL,
                    city_hint TEXT,
                    longitude REAL,
                    latitude REAL,
                    formatted_address TEXT,
                    district TEXT,
                    business_district TEXT,
                    geo_source TEXT NOT NULL DEFAULT 'AMAP_GEOCODE',
                    status TEXT NOT NULL DEFAULT 'OK',
                    updated_at TEXT
                )
                """);
        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_geo_cache_query ON geo_cache(query_key)");
    }

    private void ensureJobChangeLogTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS job_change_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    source_row_id INTEGER,
                    job_key TEXT NOT NULL,
                    company_name TEXT,
                    job_name TEXT,
                    field_name TEXT NOT NULL,
                    change_type TEXT NOT NULL,
                    old_value TEXT,
                    new_value TEXT,
                    summary TEXT,
                    detected_at TEXT NOT NULL
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_change_log_job ON job_change_log(platform, job_key, detected_at DESC)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_change_log_recent ON job_change_log(platform, detected_at DESC)");
    }

    private void ensureApplicationTrackerTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS job_application_tracker (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    job_key TEXT NOT NULL,
                    source_row_id INTEGER,
                    company_name TEXT,
                    job_name TEXT,
                    stage TEXT NOT NULL DEFAULT 'APPLIED',
                    interview_round TEXT,
                    next_action_at TEXT,
                    salary_notes TEXT,
                    user_notes TEXT,
                    applied_at TEXT,
                    stage_updated_at TEXT,
                    removed_at TEXT,
                    resume_sent_status TEXT,
                    manual_stage_locked INTEGER NOT NULL DEFAULT 0,
                    stage_updated_source TEXT,
                    rejection_review_json TEXT,
                    created_at TEXT,
                    updated_at TEXT
                )
                """);
        boolean hasRemovedAt = false;
        boolean hasTrackerTrackId = false;
        boolean hasResumeSentStatus = false;
        boolean hasManualStageLocked = false;
        boolean hasStageUpdatedSource = false;
        boolean hasRejectionReviewJson = false;
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('job_application_tracker')")) {
            while (rs.next()) {
                String col = rs.getString("name");
                if ("removed_at".equals(col)) hasRemovedAt = true;
                if ("track_id".equals(col)) hasTrackerTrackId = true;
                if ("resume_sent_status".equals(col)) hasResumeSentStatus = true;
                if ("manual_stage_locked".equals(col)) hasManualStageLocked = true;
                if ("stage_updated_source".equals(col)) hasStageUpdatedSource = true;
                if ("rejection_review_json".equals(col)) hasRejectionReviewJson = true;
            }
        }
        if (!hasRemovedAt) stmt.executeUpdate("ALTER TABLE job_application_tracker ADD COLUMN removed_at TEXT");
        if (!hasTrackerTrackId) stmt.executeUpdate("ALTER TABLE job_application_tracker ADD COLUMN track_id INTEGER");
        if (!hasResumeSentStatus) stmt.executeUpdate("ALTER TABLE job_application_tracker ADD COLUMN resume_sent_status TEXT");
        if (!hasManualStageLocked) stmt.executeUpdate("ALTER TABLE job_application_tracker ADD COLUMN manual_stage_locked INTEGER NOT NULL DEFAULT 0");
        if (!hasStageUpdatedSource) stmt.executeUpdate("ALTER TABLE job_application_tracker ADD COLUMN stage_updated_source TEXT");
        if (!hasRejectionReviewJson) stmt.executeUpdate("ALTER TABLE job_application_tracker ADD COLUMN rejection_review_json TEXT");
        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_app_tracker_platform_key ON job_application_tracker(platform, job_key)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_app_tracker_stage ON job_application_tracker(platform, stage, updated_at DESC)");
    }

    /**
     * M1.5：创建「求职岗位（job_track）」中枢表并无损迁移存量单偏好档案为默认 Track #1。
     */
    private void ensureJobTrackTable(Connection conn, Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS job_track (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    color_tag TEXT NOT NULL DEFAULT 'celadon',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    is_default INTEGER NOT NULL DEFAULT 0,
                    priority INTEGER NOT NULL DEFAULT 100,
                    quota_weight INTEGER NOT NULL DEFAULT 1,
                    resume_id INTEGER,
                    profile_id INTEGER NOT NULL,
                    platforms_json TEXT NOT NULL DEFAULT '["boss"]',
                    search_keywords_json TEXT,
                    say_hi_override TEXT,
                    auto_greet INTEGER NOT NULL DEFAULT 0,
                    last_run_at TEXT,
                    created_at TEXT,
                    updated_at TEXT
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_job_track_enabled_prio ON job_track (enabled, priority ASC, id ASC)");
        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_job_track_profile ON job_track (profile_id)");

        long trackCount = 0;
        try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM job_track")) {
            if (rs.next()) trackCount = rs.getLong(1);
        }
        if (trackCount > 0) {
            return;
        }

        // 若存量库已有 user_preference_profile，自动包装为默认求职岗位 Track #1，实现单岗用户零感无损升级
        Long profileId = null;
        String targetRolesJson = null;
        Long activeResumeId = null;
        String createdAt = null;
        String updatedAt = null;
        try (ResultSet rs = stmt.executeQuery(
                "SELECT id, target_roles_json, active_resume_id, created_at, updated_at " +
                "FROM user_preference_profile ORDER BY is_active DESC, id ASC LIMIT 1")) {
            if (rs.next()) {
                profileId = rs.getLong("id");
                targetRolesJson = rs.getString("target_roles_json");
                long rid = rs.getLong("active_resume_id");
                activeResumeId = rs.wasNull() ? null : rid;
                createdAt = rs.getString("created_at");
                updatedAt = rs.getString("updated_at");
            }
        }
        if (profileId == null) {
            return;
        }

        if (activeResumeId != null && loadTableColumns(stmt, "boss_config").contains("default_resume_id")) {
            try (ResultSet rs = stmt.executeQuery("SELECT default_resume_id FROM boss_config ORDER BY id LIMIT 1")) {
                if (rs.next()) {
                    long bossResumeId = rs.getLong(1);
                    if (bossResumeId > 0 && bossResumeId != activeResumeId) activeResumeId = null;
                }
            }
        }
        String defaultName = inferFirstRoleName(targetRolesJson);
        String platformsJson = inferActivePlatformsJson(stmt);
        String nowIso = java.time.LocalDateTime.now().toString();
        String insertSql = """
                INSERT INTO job_track (
                    id, name, color_tag, enabled, is_default, priority, quota_weight,
                    resume_id, profile_id, platforms_json, search_keywords_json,
                    say_hi_override, auto_greet, created_at, updated_at
                ) VALUES (1, ?, 'celadon', 1, 1, 100, 1, ?, ?, ?, ?, NULL, 0, ?, ?)
                """;
        try (java.sql.PreparedStatement ps = conn.prepareStatement(insertSql)) {
            ps.setString(1, defaultName);
            if (activeResumeId != null && activeResumeId > 0) {
                ps.setLong(2, activeResumeId);
            } else {
                ps.setNull(2, java.sql.Types.INTEGER);
            }
            ps.setLong(3, profileId);
            ps.setString(4, platformsJson);
            ps.setString(5, targetRolesJson);
            ps.setString(6, createdAt != null && !createdAt.isBlank() ? createdAt : nowIso);
            ps.setString(7, updatedAt != null && !updatedAt.isBlank() ? updatedAt : nowIso);
            ps.executeUpdate();
        }
        log.info("已将存量活跃偏好 (profileId={}) 无损迁移为默认求职岗位 Track #1「{}」", profileId, defaultName);

    }

    private void backfillLegacyTrackMembership(Statement stmt) throws SQLException {
        long defaultTrackId;
        try (ResultSet rs = stmt.executeQuery("SELECT id FROM job_track ORDER BY is_default DESC, priority, id LIMIT 1")) {
            if (!rs.next()) return;
            defaultTrackId = rs.getLong(1);
        }
        for (String table : new String[]{"boss_data", "liepin_data", "zhilian_data", "job51_data"}) {
            if (!loadTableColumns(stmt, table).contains("track_ids_json")) continue;
            stmt.executeUpdate("UPDATE " + table + " SET track_ids_json = '[" + defaultTrackId
                    + "]' WHERE track_ids_json IS NULL OR TRIM(track_ids_json) = ''");
        }
    }

    private static String inferFirstRoleName(String targetRolesJson) {
        if (targetRolesJson == null || targetRolesJson.isBlank()) {
            return "默认求职岗位";
        }
        try {
            org.json.JSONArray arr = new org.json.JSONArray(targetRolesJson.trim());
            for (int i = 0; i < arr.length(); i++) {
                String item = arr.optString(i, "").trim();
                if (!item.isEmpty()) {
                    return item.length() > 24 ? item.substring(0, 24).trim() : item;
                }
            }
        } catch (Exception ignore) {
            String first = targetRolesJson.split("[,，、;；\\n]")[0].replace("[", "").replace("]", "").replace("\"", "").trim();
            if (!first.isEmpty()) {
                return first.length() > 24 ? first.substring(0, 24).trim() : first;
            }
        }
        return "默认求职岗位";
    }

    private static String inferActivePlatformsJson(Statement stmt) {
        org.json.JSONArray platforms = new org.json.JSONArray();
        platforms.put("boss");
        String[][] extras = {
                {"liepin", "liepin_data", "liepin_config"},
                {"job51", "job51_data", "job51_config"},
                {"zhilian", "zhilian_data", "zhilian_config"}
        };
        for (String[] pair : extras) {
            boolean active = false;
            try {
                if (!loadTableColumns(stmt, pair[1]).isEmpty()) {
                    try (ResultSet rs = stmt.executeQuery("SELECT 1 FROM " + pair[1] + " LIMIT 1")) {
                        if (rs.next()) active = true;
                    }
                }
            } catch (SQLException ignore) {}
            if (!active) {
                try {
                    Set<String> cfgCols = loadTableColumns(stmt, pair[2]);
                    if (cfgCols.contains("monitor_enabled")) {
                        try (ResultSet rs = stmt.executeQuery("SELECT 1 FROM " + pair[2] + " WHERE monitor_enabled = 1 LIMIT 1")) {
                            if (rs.next()) active = true;
                        }
                    }
                } catch (SQLException ignore) {}
            }
            if (active) platforms.put(pair[0]);
        }
        return platforms.toString();
    }

    /**
     * M2-B：初始化个人级多通道推送配置表（notification_channel）与发送/去重日志表（notification_delivery_log），
     * 并将存量企业微信 HOOK_URL / BOT_IS_SEND 无损迁移为首条 WECOM 通道。
     */
    private void ensureNotificationTables(Connection conn, Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS notification_channel (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    name TEXT NOT NULL,
                    channel_type TEXT NOT NULL,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    config_json TEXT NOT NULL DEFAULT '{}',
                    event_scopes_json TEXT NOT NULL DEFAULT '["INSTANT_HIGH_SCORE","DAILY_DIGEST","SYSTEM_ALERT"]',
                    privacy_mode TEXT NOT NULL DEFAULT 'FULL',
                    last_test_status TEXT,
                    last_test_message TEXT,
                    last_test_at TEXT,
                    created_at TEXT,
                    updated_at TEXT
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_notify_channel_enabled ON notification_channel (enabled, id ASC)");

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS notification_delivery_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    event_type TEXT NOT NULL,
                    dedup_key TEXT,
                    channel_id INTEGER,
                    channel_name TEXT,
                    channel_type TEXT,
                    title TEXT,
                    summary TEXT,
                    status TEXT NOT NULL,
                    error_message TEXT,
                    created_at TEXT NOT NULL
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_notify_log_created ON notification_delivery_log (created_at DESC, id DESC)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_notify_log_dedup ON notification_delivery_log (dedup_key, status, created_at DESC)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_notify_log_event_created ON notification_delivery_log (event_type, status, created_at DESC)");

        // 存量企业微信 HOOK_URL 无损迁移（仅当通道表为空且尚未迁移标记）
        long existingCount = 0;
        try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM notification_channel")) {
            if (rs.next()) existingCount = rs.getLong(1);
        }
        if (existingCount > 0) {
            return;
        }
        if (loadTableColumns(stmt, "config").isEmpty()) {
            return;
        }
        String legacyHook = null;
        String legacySend = null;
        String migratedFlag = null;
        try (ResultSet rs = stmt.executeQuery(
                "SELECT config_key, config_value FROM config WHERE config_key IN ('HOOK_URL', 'BOT_IS_SEND', 'NOTIFY_LEGACY_WECOM_MIGRATED')")) {
            while (rs.next()) {
                String k = rs.getString("config_key");
                String v = rs.getString("config_value");
                if ("HOOK_URL".equals(k)) legacyHook = v;
                else if ("BOT_IS_SEND".equals(k)) legacySend = v;
                else if ("NOTIFY_LEGACY_WECOM_MIGRATED".equals(k)) migratedFlag = v;
            }
        } catch (SQLException ignore) {}

        if ("1".equals(migratedFlag) || legacyHook == null || legacyHook.isBlank()) {
            return;
        }
        boolean enabled = "1".equals(legacySend) || "true".equalsIgnoreCase(legacySend);
        org.json.JSONObject cfgJson = new org.json.JSONObject();
        cfgJson.put("webhookUrl", legacyHook.trim());
        String nowIso = java.time.LocalDateTime.now().toString();
        String insertChannel = """
                INSERT INTO notification_channel (
                    name, channel_type, enabled, config_json, event_scopes_json, privacy_mode, created_at, updated_at
                ) VALUES (?, 'WECOM', ?, ?, '["INSTANT_HIGH_SCORE","DAILY_DIGEST","SYSTEM_ALERT"]', 'FULL', ?, ?)
                """;
        try (java.sql.PreparedStatement ps = conn.prepareStatement(insertChannel)) {
            ps.setString(1, "企业微信机器人（已自动迁移）");
            ps.setInt(2, enabled ? 1 : 0);
            ps.setString(3, cfgJson.toString());
            ps.setString(4, nowIso);
            ps.setString(5, nowIso);
            ps.executeUpdate();
        }
        try (java.sql.PreparedStatement ps = conn.prepareStatement(
                "INSERT OR REPLACE INTO config (config_key, config_value, config_type, category, description, created_at, updated_at) " +
                "VALUES ('NOTIFY_LEGACY_WECOM_MIGRATED', '1', 'string', 'custom', '存量企微已迁移至多通道通知表', ?, ?)")) {
            ps.setString(1, nowIso);
            ps.setString(2, nowIso);
            ps.executeUpdate();
        } catch (SQLException ignore) {}
        log.info("已将存量企业微信 HOOK_URL 无损迁移至 notification_channel（enabled={}）", enabled);
    }

    /**
     * M3：初始化一手情报日志表（job_intel_log）与 AI 深度评估历史版本快照表（job_evaluation_history）。
     * 平台无关，按 (platform, job_key) 锚定全 4 平台，支持引导式反问核查、增量重评 Score Diff 与谈薪决策。
     */
    private void ensureM3IntelAndHistoryTables(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS job_intel_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    job_key TEXT NOT NULL,
                    source_row_id INTEGER,
                    source_type TEXT NOT NULL DEFAULT 'HR_CHAT',
                    title TEXT,
                    content TEXT,
                    qa_answers_json TEXT,
                    structured_facts_json TEXT,
                    images_json TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);
        Set<String> intelCols = new HashSet<>();
        try (ResultSet rs = stmt.executeQuery("PRAGMA table_info('job_intel_log')")) {
            while (rs.next()) {
                intelCols.add(rs.getString("name"));
            }
        }
        if (!intelCols.contains("images_json")) {
            stmt.executeUpdate("ALTER TABLE job_intel_log ADD COLUMN images_json TEXT");
            log.info("已为 job_intel_log 补充 images_json 列（支持一手情报贴图附件）");
        }
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_job_intel_platform_key ON job_intel_log (platform, job_key, created_at ASC, id ASC)");

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS job_evaluation_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    job_key TEXT NOT NULL,
                    track_id INTEGER NOT NULL DEFAULT 1,
                    revision_no INTEGER NOT NULL,
                    trigger_reason TEXT NOT NULL DEFAULT 'AI_DEEP',
                    intel_count INTEGER NOT NULL DEFAULT 0,
                    total_score REAL,
                    subjective_score REAL,
                    objective_score REAL,
                    risk_penalty REAL,
                    grade TEXT,
                    quadrant_label TEXT,
                    coverage_ratio REAL,
                    dimension_scores_json TEXT,
                    red_flags_json TEXT,
                    interview_questions_json TEXT,
                    delta_summary_json TEXT,
                    model_used TEXT,
                    analyzed_at TEXT,
                    created_at TEXT NOT NULL
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_job_eval_hist_key ON job_evaluation_history (platform, job_key, track_id, revision_no DESC)");
    }

    /**
     * T-16：初始化跨平台只读沟通与投递进展快照表（platform_comm_snapshot）与平台同步状态表（platform_comm_sync_state）。
     * 全程仅存本地、绝不自动外发大模型；BuildCleanTemplateDb 白名单机制会自动清零这两张个人业务表。
     */
    private void ensurePlatformCommTables(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS platform_comm_snapshot (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    external_thread_key TEXT NOT NULL,
                    external_job_key TEXT,
                    matched_job_key TEXT,
                    matched_source_row_id INTEGER,
                    company_name TEXT,
                    job_name TEXT,
                    salary_text TEXT,
                    hr_name TEXT,
                    hr_title TEXT,
                    comm_status TEXT NOT NULL DEFAULT 'APPLIED',
                    comm_status_label TEXT,
                    unread_count INTEGER NOT NULL DEFAULT 0,
                    last_message_preview TEXT,
                    last_message_from_hr INTEGER NOT NULL DEFAULT 0,
                    last_activity_at TEXT,
                    last_activity_label TEXT,
                    external_url TEXT,
                    claim_status TEXT NOT NULL DEFAULT 'PENDING',
                    raw_source TEXT,
                    has_im_chat INTEGER NOT NULL DEFAULT 0,
                    card_type TEXT NOT NULL DEFAULT 'NONE',
                    followup_state TEXT NOT NULL DEFAULT 'NONE',
                    manual_followup_locked INTEGER NOT NULL DEFAULT 0,
                    last_synced_at TEXT NOT NULL,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);
        Set<String> commCols = loadTableColumns(stmt, "platform_comm_snapshot");
        boolean addedInviteAcked = !commCols.contains("invite_acked");
        boolean addedInterviewEventKey = !commCols.contains("interview_event_key");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "delivery_event_id", "TEXT");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "has_im_chat", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "card_type", "TEXT NOT NULL DEFAULT 'NONE'");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "followup_state", "TEXT NOT NULL DEFAULT 'NONE'");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "manual_followup_locked", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "job_availability_status", "TEXT NOT NULL DEFAULT 'UNKNOWN'");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "job_availability_note", "TEXT");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "job_availability_checked_at", "TEXT");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "invite_acked", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "interview_evidence", "TEXT");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "interview_event_key", "TEXT");
        addColumnIfMissing(stmt, commCols, "platform_comm_snapshot", "interview_event_at", "TEXT");
        if (addedInviteAcked || addedInterviewEventKey) {
            backfillLegacyAckedInterviewSnapshots(stmt);
        }
        stmt.executeUpdate("""
                UPDATE platform_comm_snapshot
                SET last_message_from_hr = -1,
                    followup_state = CASE
                        WHEN manual_followup_locked = 0 AND followup_state IN ('AWAITING_HR', 'FOLLOWUP_DUE') THEN 'NONE'
                        ELSE followup_state
                    END
                WHERE raw_source = 'LIEPIN_IM_DOM' AND last_message_from_hr = 0 AND COALESCE(unread_count, 0) = 0
                """);

        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_platform_comm_thread ON platform_comm_snapshot (platform, external_thread_key)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_platform_comm_match ON platform_comm_snapshot (platform, matched_job_key, last_synced_at DESC)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_platform_comm_row ON platform_comm_snapshot (platform, matched_source_row_id)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_platform_comm_claim ON platform_comm_snapshot (claim_status, updated_at DESC)");

        // 平台无关的本地岗位原链失效状态表（绝不修改各平台主表 updated_at/update_time，也不受手动归档/取消归档影响）
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS job_link_status (
                    platform TEXT NOT NULL,
                    source_row_id INTEGER NOT NULL,
                    status TEXT NOT NULL,
                    note TEXT,
                    checked_at TEXT,
                    PRIMARY KEY (platform, source_row_id)
                )
                """);
        stmt.executeUpdate("""
                INSERT OR IGNORE INTO job_link_status (platform, source_row_id, status, note, checked_at)
                SELECT LOWER(TRIM(platform)), matched_source_row_id, 'LINK_INVALID',
                       job_availability_note, COALESCE(job_availability_checked_at, updated_at)
                FROM platform_comm_snapshot
                WHERE matched_source_row_id IS NOT NULL
                  AND UPPER(TRIM(COALESCE(job_availability_status, ''))) = 'LINK_INVALID'
                  AND (
                      LOWER(TRIM(platform)) <> 'zhilian'
                      OR UPPER(COALESCE(external_job_key, '')) LIKE 'CC%J%'
                      OR UPPER(COALESCE(external_url, '')) LIKE '%/JOBDETAIL/CC%J%'
                  )
                """);

        // M4（Issue #2A）：AI 沟通回复草稿本地表（纯个人业务表，绝不入 BuildCleanTemplateDb 保留白名单）
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS comm_reply_draft (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    snapshot_id INTEGER NOT NULL,
                    platform TEXT NOT NULL,
                    external_thread_key TEXT NOT NULL,
                    context_paste TEXT,
                    draft_text TEXT NOT NULL,
                    strategy_notes TEXT,
                    risk_tags_json TEXT,
                    is_risky INTEGER NOT NULL DEFAULT 0,
                    model_used TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_comm_draft_snapshot ON comm_reply_draft (snapshot_id, updated_at DESC)");

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS platform_comm_sync_state (
                    platform TEXT PRIMARY KEY,
                    last_synced_at TEXT,
                    last_status TEXT,
                    last_message TEXT,
                    fetched_count INTEGER NOT NULL DEFAULT 0,
                    unread_total INTEGER NOT NULL DEFAULT 0,
                    auto_advanced_count INTEGER NOT NULL DEFAULT 0,
                    pending_inbox_count INTEGER NOT NULL DEFAULT 0,
                    updated_at TEXT NOT NULL
                )
                """);
    }

    /**
     * T-18（P2）：初始化跨平台自选求职期望映射表（platform_expectation_binding）与同步状态表（platform_expectation_sync_state）。
     * 均属个人业务表，BuildCleanTemplateDb 白名单机制会自动清零，绝不泄露隐私。
     */
    private void ensurePlatformExpectationTables(Statement stmt) throws SQLException {
        // 同时确保 boss_config 也补齐来源通道开关列（兼容仅执行 ScoringSchemaInitializer 的测试库）
        Set<String> bossCfgCols = loadTableColumns(stmt, "boss_config");
        if (!bossCfgCols.isEmpty()) {
            addColumnIfMissing(stmt, bossCfgCols, "boss_config", "enable_expect_feed", "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(stmt, bossCfgCols, "boss_config", "enable_keyword_search", "INTEGER NOT NULL DEFAULT 1");
            addColumnIfMissing(stmt, bossCfgCols, "boss_config", "pending_queue_limit", "INTEGER NOT NULL DEFAULT 120");
            addColumnIfMissing(stmt, bossCfgCols, "boss_config", "pending_queue_resume_limit", "INTEGER NOT NULL DEFAULT 90");
            addColumnIfMissing(stmt, bossCfgCols, "boss_config", "manual_batch_deliver_limit", "INTEGER NOT NULL DEFAULT 10");
        }

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS platform_expectation_binding (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    expect_id TEXT NOT NULL,
                    expect_label TEXT NOT NULL,
                    position_name TEXT,
                    position_code TEXT,
                    city_name TEXT,
                    city_code TEXT,
                    salary_desc TEXT,
                    salary_min_k INTEGER,
                    salary_max_k INTEGER,
                    matching_feed_path TEXT,
                    track_id INTEGER,
                    enabled INTEGER NOT NULL DEFAULT 1,
                    removed_on_platform INTEGER NOT NULL DEFAULT 0,
                    dismissed INTEGER NOT NULL DEFAULT 0,
                    manual_bound INTEGER DEFAULT 0,
                    last_detected_at TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);
        Set<String> bindingCols = loadTableColumns(stmt, "platform_expectation_binding");
        if (!bindingCols.isEmpty()) {
            addColumnIfMissing(stmt, bindingCols, "platform_expectation_binding", "dismissed", "INTEGER NOT NULL DEFAULT 0");
            addColumnIfMissing(stmt, bindingCols, "platform_expectation_binding", "manual_bound", "INTEGER DEFAULT 0");
            addColumnIfMissing(stmt, bindingCols, "platform_expectation_binding", "matching_feed_path", "TEXT");
        }
        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_platform_expectation_binding ON platform_expectation_binding (platform, expect_id)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_platform_expectation_track ON platform_expectation_binding (platform, track_id, enabled)");

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS platform_expectation_sync_state (
                    platform TEXT PRIMARY KEY,
                    last_synced_at TEXT,
                    last_status TEXT,
                    last_message TEXT,
                    detected_count INTEGER NOT NULL DEFAULT 0,
                    auto_enabled_once INTEGER NOT NULL DEFAULT 0,
                    updated_at TEXT NOT NULL
                )
                """);
    }

    /**
     * T-20：跨行业技能词库用户增量/覆盖层表（user_skill_catalog_entry）。
     * 仅存个人新增、对内置词的别名微调或停用标记；内置基准层位于 skill-catalog-builtin.json，
     * 本表属个人偏好表，BuildCleanTemplateDb 白名单机制会自动清零，模板库天然纯净。
     */
    private void ensureSkillCatalogTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS user_skill_catalog_entry (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    skill_key TEXT NOT NULL UNIQUE,
                    canonical TEXT NOT NULL,
                    category TEXT NOT NULL,
                    aliases_json TEXT NOT NULL,
                    source TEXT NOT NULL DEFAULT 'USER_ADDED',
                    enabled INTEGER NOT NULL DEFAULT 1,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_user_skill_catalog_cat ON user_skill_catalog_entry (category, enabled)");
    }

    /**
     * T-23：央国企招聘（soe）第 5 免登录平台核心表：
     * - soe_data：岗位与公告主表（不污染 updated_at，支持截止自动沉降）
     * - soe_config：单行低频巡检与拉取配置表
     * - soe_source_subscription：用户订阅勾选、自定义北森/大易/RSS 与单源健康熔断态
     * - soe_catalog_override：在线刷新目录缓存（不覆盖用户订阅）
     * 上述表均为个人业务表，不加入 BuildCleanTemplateDb 字典表白名单。
     */
    private void ensureSoeTables(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS soe_data (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    job_key TEXT NOT NULL UNIQUE,
                    source_id TEXT NOT NULL,
                    source_engine TEXT NOT NULL,
                    source_sub_platform TEXT NOT NULL,
                    official_domain TEXT NOT NULL,
                    entry_type TEXT NOT NULL DEFAULT 'JOB',
                    company_name TEXT NOT NULL,
                    group_name TEXT,
                    company_nature TEXT,
                    company_tier TEXT,
                    job_name TEXT NOT NULL,
                    recruitment_type TEXT,
                    salary TEXT,
                    location TEXT,
                    experience TEXT,
                    degree TEXT,
                    major_requirements TEXT,
                    job_description TEXT,
                    job_labels TEXT,
                    risk_flags_json TEXT,
                    job_url TEXT NOT NULL,
                    industry TEXT,
                    company_scale TEXT,
                    company_address TEXT,
                    introduce TEXT,
                    recruitment_status TEXT,
                    published_at TEXT,
                    deadline_at TEXT,
                    delivery_status TEXT NOT NULL DEFAULT '未投递',
                    delivered_at TEXT,
                    delivered_at_unknown INTEGER NOT NULL DEFAULT 0,
                    first_seen_at TEXT,
                    last_seen_at TEXT,
                    seen_count INTEGER NOT NULL DEFAULT 1,
                    observation_status TEXT NOT NULL DEFAULT 'ACTIVE',
                    user_ignored INTEGER NOT NULL DEFAULT 0,
                    user_archived INTEGER NOT NULL DEFAULT 0,
                    is_baseline INTEGER NOT NULL DEFAULT 0,
                    closed_at TEXT,
                    search_keywords TEXT,
                    track_ids_json TEXT,
                    source_type TEXT NOT NULL DEFAULT 'KEYWORD_SEARCH',
                    longitude REAL,
                    latitude REAL,
                    business_district TEXT,
                    geo_source TEXT,
                    deadline_notified_at TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_soe_data_source ON soe_data (source_id)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_soe_data_obs_deadline ON soe_data (observation_status, deadline_at)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_soe_data_entry_recruit ON soe_data (entry_type, recruitment_type)");

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS soe_config (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    monitor_enabled INTEGER NOT NULL DEFAULT 0,
                    monitor_interval_minutes INTEGER NOT NULL DEFAULT 360,
                    monitor_active_hours TEXT NOT NULL DEFAULT '08:00-22:00',
                    target_cities_json TEXT NOT NULL DEFAULT '[]',
                    iguopin_city_wide_fetch INTEGER NOT NULL DEFAULT 1,
                    iguopin_keyword_fetch INTEGER NOT NULL DEFAULT 0,
                    ncss_include_unclassified INTEGER NOT NULL DEFAULT 1,
                    ncss_include_private INTEGER NOT NULL DEFAULT 0,
                    recruitment_types_json TEXT NOT NULL DEFAULT '["CAMPUS","SOCIAL","INTERN","GENERAL"]',
                    iguopin_max_scan_per_city INTEGER NOT NULL DEFAULT 120,
                    iguopin_max_scan_per_keyword INTEGER NOT NULL DEFAULT 60,
                    ncss_max_scan_per_city INTEGER NOT NULL DEFAULT 80,
                    ats_max_jobs_per_source INTEGER NOT NULL DEFAULT 200,
                    deadline_remind_days INTEGER NOT NULL DEFAULT 3,
                    auto_archive_expired INTEGER NOT NULL DEFAULT 1,
                    catalog_remote_url TEXT,
                    updated_at TEXT
                )
                """);

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS soe_source_subscription (
                    source_id TEXT PRIMARY KEY,
                    enabled INTEGER NOT NULL DEFAULT 0,
                    is_custom INTEGER NOT NULL DEFAULT 0,
                    custom_name TEXT,
                    custom_engine TEXT,
                    custom_tenant TEXT,
                    custom_url TEXT,
                    custom_industry TEXT,
                    custom_province TEXT,
                    last_attempt_at TEXT,
                    last_success_at TEXT,
                    last_fetched_count INTEGER NOT NULL DEFAULT 0,
                    consecutive_failures INTEGER NOT NULL DEFAULT 0,
                    auto_paused INTEGER NOT NULL DEFAULT 0,
                    last_error TEXT,
                    updated_at TEXT
                )
                """);

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS soe_catalog_override (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    catalog_version TEXT NOT NULL,
                    catalog_json TEXT NOT NULL,
                    source_url TEXT,
                    refreshed_at TEXT NOT NULL
                )
                """);
    }

    private void ensureJobFeedbackTable(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS job_feedback_log (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    job_key TEXT NOT NULL,
                    source_row_id INTEGER,
                    track_id INTEGER,
                    action_type TEXT NOT NULL,
                    reason_code TEXT NOT NULL,
                    reason_note TEXT,
                    company_name TEXT,
                    job_name TEXT,
                    industry TEXT,
                    company_scale TEXT,
                    salary_median_k REAL,
                    created_at TEXT NOT NULL
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_job_feedback_created ON job_feedback_log (created_at DESC)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_job_feedback_reason ON job_feedback_log (reason_code, created_at DESC)");
    }

    /**
     * M6：初始化第 6 平台「外聘网（wpin）」岗位与配置表（个人业务表，绝不入 BuildCleanTemplateDb 保留白名单）。
     */
    private void ensureWpinTables(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS wpin_data (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    job_key TEXT NOT NULL UNIQUE,
                    external_job_id TEXT NOT NULL,
                    job_name TEXT NOT NULL,
                    company_name TEXT,
                    salary TEXT,
                    location TEXT,
                    country_region TEXT,
                    experience TEXT,
                    degree TEXT,
                    industry TEXT,
                    company_scale TEXT,
                    company_nature TEXT,
                    company_address TEXT,
                    job_description TEXT,
                    job_labels TEXT,
                    visa_support TEXT,
                    welfare_tags_json TEXT,
                    risk_flags_json TEXT,
                    source_url TEXT,
                    published_at TEXT,
                    recruitment_status TEXT,
                    hr_active_status TEXT,
                    hr_status_observed_at TEXT,
                    delivery_status TEXT DEFAULT '未投递',
                    delivered_at TEXT,
                    delivered_at_unknown INTEGER DEFAULT 0,
                    first_seen_at TEXT,
                    last_seen_at TEXT,
                    seen_count INTEGER DEFAULT 1,
                    observation_status TEXT DEFAULT 'ACTIVE',
                    user_ignored INTEGER DEFAULT 0,
                    user_archived INTEGER DEFAULT 0,
                    is_baseline INTEGER DEFAULT 0,
                    closed_at TEXT,
                    last_detail_fetched_at TEXT,
                    last_verified_active_at TEXT,
                    search_keywords TEXT,
                    track_ids_json TEXT,
                    source_type TEXT DEFAULT 'KEYWORD',
                    created_at TEXT,
                    updated_at TEXT
                )
                """);
        Set<String> wpinDataCols = loadTableColumns(stmt, "wpin_data");
        addColumnIfMissing(stmt, wpinDataCols, "wpin_data", "recruitment_status", "TEXT");
        addColumnIfMissing(stmt, wpinDataCols, "wpin_data", "company_nature", "TEXT");
        addColumnIfMissing(stmt, wpinDataCols, "wpin_data", "hr_active_status", "TEXT");
        boolean addedWpinHrObserved = !wpinDataCols.contains("hr_status_observed_at");
        addColumnIfMissing(stmt, wpinDataCols, "wpin_data", "hr_status_observed_at", "TEXT");
        if (addedWpinHrObserved && wpinDataCols.contains("hr_active_status")) {
            String fallbackTsExpr = wpinDataCols.contains("last_detail_fetched_at")
                    ? "COALESCE(last_detail_fetched_at, last_seen_at)"
                    : "last_seen_at";
            stmt.executeUpdate("UPDATE wpin_data SET hr_status_observed_at = " + fallbackTsExpr
                    + " WHERE TRIM(COALESCE(hr_active_status, '')) <> '' AND hr_status_observed_at IS NULL");
        }
        addColumnIfMissing(stmt, wpinDataCols, "wpin_data", "last_verified_active_at", "TEXT");
        addColumnIfMissing(stmt, wpinDataCols, "wpin_data", "is_platform_favorite", "INTEGER DEFAULT 0");
        addColumnIfMissing(stmt, wpinDataCols, "wpin_data", "source_expect_id", "TEXT");
        addColumnIfMissing(stmt, wpinDataCols, "wpin_data", "source_expect_label", "TEXT");
        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_wpin_job_key ON wpin_data (job_key)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_wpin_region ON wpin_data (country_region, last_seen_at DESC)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_wpin_obs ON wpin_data (observation_status, user_ignored, user_archived)");

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS wpin_config (
                    id INTEGER PRIMARY KEY,
                    monitor_enabled INTEGER NOT NULL DEFAULT 0,
                    monitor_interval_minutes INTEGER NOT NULL DEFAULT 120,
                    monitor_active_hours TEXT DEFAULT '08:00-23:00',
                    keywords_json TEXT DEFAULT '[]',
                    target_regions_json TEXT DEFAULT '[]',
                    max_jobs_per_keyword INTEGER NOT NULL DEFAULT 60,
                    detail_budget_per_run INTEGER NOT NULL DEFAULT 30,
                    daily_detail_budget INTEGER NOT NULL DEFAULT 150,
                    daily_detail_used INTEGER NOT NULL DEFAULT 0,
                    daily_detail_date TEXT,
                    pending_queue_limit INTEGER NOT NULL DEFAULT 0,
                    pending_queue_resume_limit INTEGER NOT NULL DEFAULT 0,
                    enable_expect_feed INTEGER NOT NULL DEFAULT 0,
                    enable_keyword_search INTEGER NOT NULL DEFAULT 1,
                    monitor_max_scan INTEGER NOT NULL DEFAULT 40,
                    full_max_scan INTEGER NOT NULL DEFAULT 100,
                    manual_batch_deliver_limit INTEGER NOT NULL DEFAULT 10,
                    updated_at TEXT
                )
                """);
        Set<String> wpinCfgCols = loadTableColumns(stmt, "wpin_config");
        addColumnIfMissing(stmt, wpinCfgCols, "wpin_config", "enable_expect_feed", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, wpinCfgCols, "wpin_config", "enable_keyword_search", "INTEGER NOT NULL DEFAULT 1");
        addColumnIfMissing(stmt, wpinCfgCols, "wpin_config", "monitor_max_scan", "INTEGER NOT NULL DEFAULT 40");
        addColumnIfMissing(stmt, wpinCfgCols, "wpin_config", "full_max_scan", "INTEGER NOT NULL DEFAULT 100");
        addColumnIfMissing(stmt, wpinCfgCols, "wpin_config", "manual_batch_deliver_limit", "INTEGER NOT NULL DEFAULT 10");
    }

    /**
     * M1.3：初始化第 7 平台「广西人才网（gxrc）」岗位与配置表（个人业务表，绝不入 BuildCleanTemplateDb 保留白名单）。
     */
    private void ensureGxrcTables(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS gxrc_data (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    job_key TEXT NOT NULL UNIQUE,
                    external_job_id TEXT NOT NULL,
                    numeric_position_id TEXT,
                    numeric_enterprise_id TEXT,
                    enterprise_guid TEXT,
                    job_name TEXT NOT NULL,
                    company_name TEXT NOT NULL,
                    salary TEXT,
                    city_code TEXT,
                    district_code TEXT,
                    location TEXT,
                    experience TEXT,
                    degree TEXT,
                    industry TEXT,
                    company_scale TEXT,
                    company_nature TEXT,
                    company_address TEXT,
                    introduce TEXT,
                    job_description TEXT,
                    job_labels TEXT,
                    welfare_tags_json TEXT,
                    major_requirements TEXT,
                    recruitment_type TEXT,
                    source_url TEXT NOT NULL,
                    published_at TEXT,
                    jd_complete INTEGER NOT NULL DEFAULT 0,
                    recruitment_status TEXT,
                    hr_name TEXT,
                    hr_active_status TEXT,
                    hr_status_observed_at TEXT,
                    longitude REAL,
                    latitude REAL,
                    business_district TEXT,
                    geo_source TEXT,
                    is_platform_favorite INTEGER NOT NULL DEFAULT 0,
                    platform_favorited_at TEXT,
                    source_expect_id TEXT,
                    source_expect_label TEXT,
                    delivery_status TEXT NOT NULL DEFAULT '未投递',
                    delivered_at TEXT,
                    delivered_at_precision TEXT,
                    delivered_at_unknown INTEGER NOT NULL DEFAULT 0,
                    first_seen_at TEXT,
                    last_seen_at TEXT,
                    seen_count INTEGER NOT NULL DEFAULT 1,
                    observation_status TEXT NOT NULL DEFAULT 'ACTIVE',
                    user_ignored INTEGER NOT NULL DEFAULT 0,
                    user_archived INTEGER NOT NULL DEFAULT 0,
                    is_baseline INTEGER NOT NULL DEFAULT 0,
                    closed_at TEXT,
                    last_detail_fetched_at TEXT,
                    last_verified_active_at TEXT,
                    search_keywords TEXT,
                    track_ids_json TEXT,
                    source_type TEXT NOT NULL DEFAULT 'KEYWORD_SEARCH',
                    created_at TEXT NOT NULL,
                    updated_at TEXT
                )
                """);
        Set<String> gxrcDataCols = loadTableColumns(stmt, "gxrc_data");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "contact_address", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "numeric_position_id", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "numeric_enterprise_id", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "enterprise_guid", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "city_code", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "district_code", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "company_nature", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "introduce", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "welfare_tags_json", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "major_requirements", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "recruitment_type", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "jd_complete", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "recruitment_status", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "hr_name", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "hr_active_status", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "hr_status_observed_at", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "longitude", "REAL");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "latitude", "REAL");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "business_district", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "geo_source", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "is_platform_favorite", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "platform_favorited_at", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "source_expect_id", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "source_expect_label", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "delivered_at_precision", "TEXT");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "delivered_at_unknown", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, gxrcDataCols, "gxrc_data", "last_verified_active_at", "TEXT");
        stmt.executeUpdate("CREATE UNIQUE INDEX IF NOT EXISTS uk_gxrc_job_key ON gxrc_data (job_key)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_gxrc_data_external_id ON gxrc_data (external_job_id)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_gxrc_data_obs_status ON gxrc_data (observation_status, user_ignored, user_archived)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_gxrc_data_favorite ON gxrc_data (is_platform_favorite)");

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS gxrc_config (
                    id INTEGER PRIMARY KEY CHECK (id = 1),
                    monitor_enabled INTEGER NOT NULL DEFAULT 0,
                    monitor_interval_minutes INTEGER NOT NULL DEFAULT 60,
                    monitor_active_hours TEXT NOT NULL DEFAULT '08:00-22:00',
                    keywords_json TEXT NOT NULL DEFAULT '[]',
                    target_cities_json TEXT NOT NULL DEFAULT '[]',
                    target_districts_json TEXT NOT NULL DEFAULT '[]',
                    order_type INTEGER NOT NULL DEFAULT 2,
                    work_property INTEGER NOT NULL DEFAULT 0,
                    salary_codes_json TEXT NOT NULL DEFAULT '[]',
                    degree_code INTEGER NOT NULL DEFAULT 0,
                    work_age TEXT NOT NULL DEFAULT '',
                    first_day TEXT NOT NULL DEFAULT '',
                    enterprise_properties_json TEXT NOT NULL DEFAULT '[]',
                    welfares_json TEXT NOT NULL DEFAULT '[]',
                    employee_numbers_json TEXT NOT NULL DEFAULT '[]',
                    emergency_only INTEGER NOT NULL DEFAULT 0,
                    only_online_hr INTEGER NOT NULL DEFAULT 0,
                    max_jobs_per_keyword INTEGER NOT NULL DEFAULT 60,
                    detail_budget_per_run INTEGER NOT NULL DEFAULT 30,
                    daily_detail_budget INTEGER NOT NULL DEFAULT 150,
                    daily_detail_used INTEGER NOT NULL DEFAULT 0,
                    daily_detail_date TEXT,
                    pending_queue_limit INTEGER NOT NULL DEFAULT 150,
                    pending_queue_resume_limit INTEGER NOT NULL DEFAULT 100,
                    enable_expect_feed INTEGER NOT NULL DEFAULT 0,
                    enable_keyword_search INTEGER NOT NULL DEFAULT 1,
                    monitor_max_scan INTEGER NOT NULL DEFAULT 60,
                    full_max_scan INTEGER NOT NULL DEFAULT 120,
                    account_fingerprint TEXT,
                    updated_at TEXT
                )
                """);
        Set<String> gxrcCfgCols = loadTableColumns(stmt, "gxrc_config");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "target_districts_json", "TEXT NOT NULL DEFAULT '[]'");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "order_type", "INTEGER NOT NULL DEFAULT 2");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "work_property", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "salary_codes_json", "TEXT NOT NULL DEFAULT '[]'");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "degree_code", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "work_age", "TEXT NOT NULL DEFAULT ''");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "first_day", "TEXT NOT NULL DEFAULT ''");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "enterprise_properties_json", "TEXT NOT NULL DEFAULT '[]'");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "welfares_json", "TEXT NOT NULL DEFAULT '[]'");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "employee_numbers_json", "TEXT NOT NULL DEFAULT '[]'");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "emergency_only", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "only_online_hr", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "enable_expect_feed", "INTEGER NOT NULL DEFAULT 0");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "enable_keyword_search", "INTEGER NOT NULL DEFAULT 1");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "monitor_max_scan", "INTEGER NOT NULL DEFAULT 60");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "full_max_scan", "INTEGER NOT NULL DEFAULT 120");
        addColumnIfMissing(stmt, gxrcCfgCols, "gxrc_config", "account_fingerprint", "TEXT");
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS gxrc_account_state (
                    owner TEXT NOT NULL,
                    kind TEXT NOT NULL,
                    rows_json TEXT NOT NULL,
                    PRIMARY KEY (owner, kind)
                )
                """);
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS gxrc_scan_baseline (
                    scope_hash TEXT PRIMARY KEY,
                    completed_at TEXT NOT NULL
                )
                """);
    }

    /**
     * T-44 / T-46：初始化全站跨平台星标关注表与定向寻岗最近搜索历史表（个人业务表，绝不入 BuildCleanTemplateDb 保留白名单）。
     */
    private void ensureExploreAndStarTables(Statement stmt) throws SQLException {
        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS user_starred_job (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    platform TEXT NOT NULL,
                    job_key TEXT NOT NULL,
                    source_row_id INTEGER,
                    company_name TEXT,
                    job_name TEXT,
                    salary TEXT,
                    location TEXT,
                    job_url TEXT,
                    track_id INTEGER,
                    origin_type TEXT NOT NULL DEFAULT 'PLATFORM_LIST',
                    note TEXT,
                    created_at TEXT NOT NULL,
                    updated_at TEXT NOT NULL,
                    UNIQUE (platform, job_key)
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_starred_created ON user_starred_job (created_at DESC)");
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_starred_platform_row ON user_starred_job (platform, source_row_id)");

        stmt.executeUpdate("""
                CREATE TABLE IF NOT EXISTS targeted_search_history (
                    id INTEGER PRIMARY KEY AUTOINCREMENT,
                    company_query TEXT,
                    role_query TEXT,
                    city_query TEXT,
                    track_id INTEGER,
                    selected_platforms_json TEXT,
                    local_hit_count INTEGER NOT NULL DEFAULT 0,
                    live_hit_count INTEGER NOT NULL DEFAULT 0,
                    last_searched_at TEXT NOT NULL,
                    created_at TEXT NOT NULL
                )
                """);
        stmt.executeUpdate("CREATE INDEX IF NOT EXISTS idx_tsh_last_searched ON targeted_search_history (last_searched_at DESC)");
    }

    /**
     * 旧库首次升级补齐 invite_acked / interview_event_key 列时，一次性将“已登记可解析面试排期”或“已进入面试中/终态”
     * 的历史 INTERVIEW_INVITED 快照回填为 invite_acked = 1，避免旧一面时间过后被普通聊天回复误重亮提醒。
     */
    private void backfillLegacyAckedInterviewSnapshots(Statement stmt) throws SQLException {
        List<Long> idsToAck = new ArrayList<>();
        try (ResultSet rs = stmt.executeQuery("""
                SELECT s.id, t.stage, t.next_action_at
                FROM platform_comm_snapshot s
                INNER JOIN job_application_tracker t
                        ON t.platform = s.platform
                       AND t.job_key = s.matched_job_key
                WHERE s.comm_status = 'INTERVIEW_INVITED'
                  AND COALESCE(s.invite_acked, 0) = 0
                  AND s.interview_event_key IS NULL
                  AND t.removed_at IS NULL
                  AND t.stage IN ('INTERVIEW_SCHEDULED', 'INTERVIEWING', 'OFFER', 'REJECTED', 'WITHDRAWN')
                """)) {
            while (rs.next()) {
                long snapId = rs.getLong(1);
                String stage = rs.getString(2);
                String nextActionAt = rs.getString(3);
                if (ApplicationTrackerService.STAGE_INTERVIEW_SCHEDULED.equals(stage)) {
                    if (ApplicationTrackerService.parseFlexibleDateTime(nextActionAt) != null) {
                        idsToAck.add(snapId);
                    }
                } else {
                    idsToAck.add(snapId);
                }
            }
        }
        if (idsToAck.isEmpty()) {
            return;
        }
        for (int offset = 0; offset < idsToAck.size(); offset += 500) {
            List<Long> slice = idsToAck.subList(offset, Math.min(offset + 500, idsToAck.size()));
            String inClause = slice.stream().map(String::valueOf).collect(java.util.stream.Collectors.joining(","));
            // 同步冻结迁移当时的 last_activity_at 到 interview_event_at 作为历史确认基准，避免后续普通聊天推进覆盖基准
            stmt.executeUpdate("UPDATE platform_comm_snapshot SET invite_acked = 1, "
                    + "interview_event_at = COALESCE(interview_event_at, last_activity_at) "
                    + "WHERE id IN (" + inClause + ") AND COALESCE(invite_acked, 0) = 0");
        }
    }
}
