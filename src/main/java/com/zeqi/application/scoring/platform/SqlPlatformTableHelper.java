package com.zeqi.application.scoring.platform;

import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.service.BossService;
import lombok.extern.slf4j.Slf4j;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 智联 / 猎聘 / 51job 共享的 SQLite 观测状态、地理回填与投递状态更新工具。
 * <p>
 * 严格遵循与 Boss 一致的语义红线：
 * 1. 更新观测状态/地理坐标时绝不修改 update_time 与 delivery_status；
 * 2. 平台已确认关闭的岗位不会因「忽略 -> 恢复」而复活为 ACTIVE。
 */
@Slf4j
public final class SqlPlatformTableHelper {

    private static final DateTimeFormatter SPACE_DT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    private SqlPlatformTableHelper() {}

    static boolean updateObservationStatus(DataSource dataSource, String table, String pkCol, Long id, String status) {
        if (dataSource == null || id == null || status == null) return false;
        if (!BossService.OBS_ACTIVE.equals(status)
                && !BossService.OBS_UNSEEN_RECENTLY.equals(status)
                && !BossService.OBS_CLOSED_CONFIRMED.equals(status)
                && !BossService.OBS_STALE_ARCHIVED.equals(status)
                && !BossService.OBS_IGNORED.equals(status)) {
            return false;
        }
        try (Connection conn = dataSource.getConnection()) {
            String curObs;
            String curRecruit;
            try (PreparedStatement q = conn.prepareStatement(
                    "SELECT observation_status, recruitment_status FROM " + table + " WHERE " + pkCol + " = ?")) {
                q.setLong(1, id);
                try (ResultSet rs = q.executeQuery()) {
                    if (!rs.next()) return false;
                    curObs = rs.getString(1);
                    curRecruit = rs.getString(2);
                }
            }
            boolean platformClosed = BossService.OBS_CLOSED_CONFIRMED.equals(curObs)
                    || BossService.isClosedRecruitmentStatus(curRecruit);

            if (BossService.OBS_IGNORED.equals(status)) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + table + " SET user_ignored = 1 WHERE " + pkCol + " = ?")) {
                    ps.setLong(1, id);
                    return ps.executeUpdate() > 0;
                }
            }
            if (BossService.OBS_ACTIVE.equals(status)) {
                String nextObs = platformClosed ? BossService.OBS_CLOSED_CONFIRMED : BossService.OBS_ACTIVE;
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + table + " SET user_ignored = 0, user_archived = 0, observation_status = ? WHERE " + pkCol + " = ?")) {
                    ps.setString(1, nextObs);
                    ps.setLong(2, id);
                    return ps.executeUpdate() > 0;
                }
            }
            if (BossService.OBS_CLOSED_CONFIRMED.equals(status)) {
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + table + " SET user_archived = 1 WHERE " + pkCol + " = ?")) {
                    ps.setLong(1, id);
                    return ps.executeUpdate() > 0;
                }
            }
            if (BossService.OBS_STALE_ARCHIVED.equals(status)) {
                if (platformClosed) return false;
                try (PreparedStatement ps = conn.prepareStatement(
                        "UPDATE " + table + " SET user_archived = 2 WHERE " + pkCol + " = ?")) {
                    ps.setLong(1, id);
                    return ps.executeUpdate() > 0;
                }
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "UPDATE " + table + " SET observation_status = ? WHERE " + pkCol + " = ?")) {
                ps.setString(1, status);
                ps.setLong(2, id);
                return ps.executeUpdate() > 0;
            }
        } catch (Exception e) {
            log.warn("更新 {} 观测状态失败 ({}={}, status={}): {}", table, pkCol, id, status, e.getMessage());
            return false;
        }
    }

    public record PriorObservationState(
            Long id,
            String observationStatus,
            int userIgnored,
            int userArchived,
            Integer appliedUserIgnored,
            Integer appliedUserArchived,
            String appliedObservationStatus
    ) {
        public PriorObservationState(Long id, String observationStatus, int userIgnored, int userArchived) {
            this(id, observationStatus, userIgnored, userArchived, null, null, null);
        }
    }

    public record BatchObservationResult(
            List<Long> updatedIds,
            List<PriorObservationState> previousStates
    ) {
        public static BatchObservationResult empty() {
            return new BatchObservationResult(List.of(), List.of());
        }
    }

    /**
     * 单事务批量更新岗位观测/忽略/手动归档状态，仅返回本次实际发生状态变更的岗位 ID（绝不修改 updated_at / update_time）。
     * <p>
     * 语义红线：
     * - CLOSED_CONFIRMED：仅对未客观停招且未手动归档的岗位设置 user_archived = 1（保留原 observation_status 与历史观测记录，支持随时撤销）；
     * - IGNORED：仅对未客观停招、未手动归档且未忽略的岗位设置 user_ignored = 1；
     * - ACTIVE：仅恢复已手动归档或已忽略的岗位（清除 user_archived 与 user_ignored；若平台客观已停招则保持 CLOSED_CONFIRMED 拒绝复活）。
     */
    public static List<Long> batchUpdateObservationStatus(
            DataSource dataSource,
            String table,
            String pkCol,
            List<Long> ids,
            String status
    ) {
        return batchUpdateObservationStatusDetailed(dataSource, table, pkCol, ids, status).updatedIds();
    }

    /**
     * 单事务批量更新岗位观测/忽略/手动归档状态，并返回变更前的精确状态快照以支持原样撤销。
     * 数据库写入异常时显式抛出 {@link IllegalStateException}，绝不静默吞错。
     */
    public static BatchObservationResult batchUpdateObservationStatusDetailed(
            DataSource dataSource,
            String table,
            String pkCol,
            List<Long> ids,
            String status
    ) {
        if (dataSource == null || ids == null || ids.isEmpty() || status == null) return BatchObservationResult.empty();
        if (!BossService.OBS_ACTIVE.equals(status)
                && !BossService.OBS_UNSEEN_RECENTLY.equals(status)
                && !BossService.OBS_CLOSED_CONFIRMED.equals(status)
                && !BossService.OBS_STALE_ARCHIVED.equals(status)
                && !BossService.OBS_IGNORED.equals(status)) {
            return BatchObservationResult.empty();
        }
        Set<Long> uniqueSet = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id != null && id > 0) uniqueSet.add(id);
        }
        if (uniqueSet.isEmpty()) return BatchObservationResult.empty();
        List<Long> uniqueIds = new ArrayList<>(uniqueSet);

        ScoringWriteLock.LOCK.lock();
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement prime = conn.prepareStatement(
                        "UPDATE " + table + " SET " + pkCol + " = " + pkCol + " WHERE 1 = 0")) {
                    prime.executeUpdate();
                }
                List<Long> updatedIds = new ArrayList<>();
                List<PriorObservationState> previousStates = new ArrayList<>();
                final int chunkSize = 400;
                for (int offset = 0; offset < uniqueIds.size(); offset += chunkSize) {
                    List<Long> chunk = uniqueIds.subList(offset, Math.min(offset + chunkSize, uniqueIds.size()));
                    Map<Long, RowObsState> states = loadObsStates(conn, table, pkCol, chunk);
                    if (states.isEmpty()) continue;

                    if (BossService.OBS_CLOSED_CONFIRMED.equals(status)) {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE " + table + " SET user_archived = 1 WHERE " + pkCol + " = ?")) {
                            for (Long id : chunk) {
                                RowObsState st = states.get(id);
                                if (st == null || st.objectivePlatformClosed()
                                        || st.userArchived() == BossService.ARCHIVE_MANUAL_CLOSED) continue;
                                ps.setLong(1, id);
                                if (ps.executeUpdate() > 0) {
                                    updatedIds.add(id);
                                    previousStates.add(st.toPrior(id, st.userIgnored() ? 1 : 0, BossService.ARCHIVE_MANUAL_CLOSED, null));
                                }
                            }
                        }
                    } else if (BossService.OBS_STALE_ARCHIVED.equals(status)) {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE " + table + " SET user_archived = 2 WHERE " + pkCol + " = ?")) {
                            for (Long id : chunk) {
                                RowObsState st = states.get(id);
                                if (st == null || st.objectivePlatformClosed()
                                        || st.userArchived() > BossService.ARCHIVE_NONE || st.userIgnored()) continue;
                                ps.setLong(1, id);
                                if (ps.executeUpdate() > 0) {
                                    updatedIds.add(id);
                                    previousStates.add(st.toPrior(id, st.userIgnored() ? 1 : 0, BossService.ARCHIVE_STALE_FOLDED, null));
                                }
                            }
                        }
                    } else if (BossService.OBS_IGNORED.equals(status)) {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE " + table + " SET user_ignored = 1 WHERE " + pkCol + " = ?")) {
                            for (Long id : chunk) {
                                RowObsState st = states.get(id);
                                if (st == null || st.objectivePlatformClosed()
                                        || st.userArchived() > BossService.ARCHIVE_NONE || st.userIgnored()) continue;
                                ps.setLong(1, id);
                                if (ps.executeUpdate() > 0) {
                                    updatedIds.add(id);
                                    previousStates.add(st.toPrior(id, 1, st.userArchived(), null));
                                }
                            }
                        }
                    } else if (BossService.OBS_ACTIVE.equals(status)) {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE " + table + " SET user_ignored = 0, user_archived = 0, observation_status = ? WHERE " + pkCol + " = ?")) {
                            for (Long id : chunk) {
                                RowObsState st = states.get(id);
                                if (st == null || (st.userArchived() == BossService.ARCHIVE_NONE && !st.userIgnored())) continue;
                                String nextObs = st.objectivePlatformClosed()
                                        ? BossService.OBS_CLOSED_CONFIRMED : BossService.OBS_ACTIVE;
                                ps.setString(1, nextObs);
                                ps.setLong(2, id);
                                if (ps.executeUpdate() > 0) {
                                    updatedIds.add(id);
                                    previousStates.add(st.toPrior(id, 0, BossService.ARCHIVE_NONE, nextObs));
                                }
                            }
                        }
                    } else {
                        try (PreparedStatement ps = conn.prepareStatement(
                                "UPDATE " + table + " SET observation_status = ? WHERE " + pkCol + " = ?")) {
                            for (Long id : chunk) {
                                RowObsState st = states.get(id);
                                if (st == null || status.equals(st.obsStatus())) continue;
                                ps.setString(1, status);
                                ps.setLong(2, id);
                                if (ps.executeUpdate() > 0) {
                                    updatedIds.add(id);
                                    previousStates.add(st.toPrior(id, st.userIgnored() ? 1 : 0, st.userArchived(), status));
                                }
                            }
                        }
                    }
                }
                conn.commit();
                if (!updatedIds.isEmpty()) {
                    ScoringWriteLock.markDataMutated();
                }
                return new BatchObservationResult(updatedIds, previousStates);
            } catch (Exception e) {
                try {
                    conn.rollback();
                } catch (Exception ignored) {
                }
                log.error("批量更新 {} 观测状态失败 (count={}, status={}): {}", table, uniqueIds.size(), status, e.getMessage());
                throw new IllegalStateException("批量更新岗位状态失败，数据库写入异常，请稍后重试", e);
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (Exception ignored) {
                }
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.error("批量更新 {} 观测状态打开连接失败 (count={}, status={}): {}", table, uniqueIds.size(), status, e.getMessage());
            throw new IllegalStateException("批量更新岗位状态失败，数据库连接异常，请稍后重试", e);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /**
     * 按变更前状态快照原样恢复岗位观测/忽略/归档状态（单事务执行，绝不修改 updated_at / update_time，
     * 避免原已忽略或已软收起的岗位在撤销时错误回到推荐池；若期间已变为平台客观停招则拒绝复活）。
     */
    public static List<Long> restoreObservationStates(
            DataSource dataSource,
            String table,
            String pkCol,
            List<PriorObservationState> priorStates
    ) {
        if (dataSource == null || priorStates == null || priorStates.isEmpty()) return List.of();
        Map<Long, PriorObservationState> dedup = new LinkedHashMap<>();
        for (PriorObservationState st : priorStates) {
            if (st != null && st.id() != null && st.id() > 0) {
                dedup.putIfAbsent(st.id(), st);
            }
        }
        if (dedup.isEmpty()) return List.of();
        List<Long> uniqueIds = new ArrayList<>(dedup.keySet());

        ScoringWriteLock.LOCK.lock();
        try (Connection conn = dataSource.getConnection()) {
            boolean originalAutoCommit = conn.getAutoCommit();
            conn.setAutoCommit(false);
            try {
                try (PreparedStatement prime = conn.prepareStatement(
                        "UPDATE " + table + " SET " + pkCol + " = " + pkCol + " WHERE 1 = 0")) {
                    prime.executeUpdate();
                }
                List<Long> restoredIds = new ArrayList<>();
                final int chunkSize = 400;
                for (int offset = 0; offset < uniqueIds.size(); offset += chunkSize) {
                    List<Long> chunk = uniqueIds.subList(offset, Math.min(offset + chunkSize, uniqueIds.size()));
                    Map<Long, RowObsState> currentStates = loadObsStates(conn, table, pkCol, chunk);
                    if (currentStates.isEmpty()) continue;

                    try (PreparedStatement ps = conn.prepareStatement(
                            "UPDATE " + table + " SET user_ignored = ?, user_archived = ?, observation_status = ? WHERE " + pkCol + " = ?")) {
                        for (Long id : chunk) {
                            RowObsState cur = currentStates.get(id);
                            PriorObservationState target = dedup.get(id);
                            if (cur == null || target == null) continue;
                            // 并发/后续操作保护：若该行在批操作之后已被用户改为其他归档/忽略/观测状态（如软收起后又手动标停招），跳过撤销防止覆盖新操作
                            if (target.appliedUserArchived() != null && cur.userArchived() != target.appliedUserArchived()) {
                                continue;
                            }
                            if (target.appliedUserIgnored() != null && (cur.userIgnored() ? 1 : 0) != target.appliedUserIgnored()) {
                                continue;
                            }
                            if (target.appliedObservationStatus() != null
                                    && !target.appliedObservationStatus().equals(cur.obsStatus())) {
                                continue;
                            }
                            if (cur.objectivePlatformClosed()) {
                                continue;
                            }
                            int nextIgnored = target.userIgnored() == 1 ? 1 : 0;
                            int nextArchived = (target.userArchived() == BossService.ARCHIVE_MANUAL_CLOSED
                                    || target.userArchived() == BossService.ARCHIVE_STALE_FOLDED)
                                    ? target.userArchived() : BossService.ARCHIVE_NONE;
                            String rawTargetObs = target.observationStatus();
                            String safeTargetObs = (BossService.OBS_ACTIVE.equals(rawTargetObs)
                                    || BossService.OBS_UNSEEN_RECENTLY.equals(rawTargetObs)
                                    || BossService.OBS_CLOSED_CONFIRMED.equals(rawTargetObs)
                                    || BossService.OBS_IGNORED.equals(rawTargetObs))
                                    ? rawTargetObs : BossService.OBS_ACTIVE;
                            ps.setInt(1, nextIgnored);
                            ps.setInt(2, nextArchived);
                            ps.setString(3, safeTargetObs);
                            ps.setLong(4, id);
                            if (ps.executeUpdate() > 0) {
                                restoredIds.add(id);
                            }
                        }
                    }
                }
                conn.commit();
                if (!restoredIds.isEmpty()) {
                    ScoringWriteLock.markDataMutated();
                }
                return restoredIds;
            } catch (Exception e) {
                try {
                    conn.rollback();
                } catch (Exception ignored) {
                }
                log.error("撤销恢复 {} 观测状态失败 (count={}): {}", table, uniqueIds.size(), e.getMessage());
                throw new IllegalStateException("撤销岗位状态失败，数据库写入异常，请稍后重试", e);
            } finally {
                try {
                    conn.setAutoCommit(originalAutoCommit);
                } catch (Exception ignored) {
                }
            }
        } catch (IllegalStateException e) {
            throw e;
        } catch (Exception e) {
            log.error("撤销恢复 {} 观测状态打开连接失败 (count={}): {}", table, uniqueIds.size(), e.getMessage());
            throw new IllegalStateException("撤销岗位状态失败，数据库连接异常，请稍后重试", e);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    private record RowObsState(
            String obsStatus,
            boolean objectivePlatformClosed,
            boolean userIgnored,
            int userArchived
    ) {
        PriorObservationState toPrior(Long id, Integer appliedIgnored, Integer appliedArchived, String appliedObs) {
            return new PriorObservationState(id, obsStatus, userIgnored ? 1 : 0, userArchived,
                    appliedIgnored, appliedArchived, appliedObs);
        }
    }

    private static Map<Long, RowObsState> loadObsStates(
            Connection conn, String table, String pkCol, List<Long> chunk
    ) throws Exception {
        StringBuilder placeholders = new StringBuilder();
        for (int i = 0; i < chunk.size(); i++) {
            if (i > 0) placeholders.append(',');
            placeholders.append('?');
        }
        String sql = "SELECT " + pkCol + ", observation_status, recruitment_status, "
                + "COALESCE(user_ignored, 0), COALESCE(user_archived, 0) FROM " + table
                + " WHERE " + pkCol + " IN (" + placeholders + ")";
        Map<Long, RowObsState> map = new LinkedHashMap<>();
        try (PreparedStatement q = conn.prepareStatement(sql)) {
            for (int i = 0; i < chunk.size(); i++) {
                q.setLong(i + 1, chunk.get(i));
            }
            try (ResultSet rs = q.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong(1);
                    String curObs = rs.getString(2);
                    String curRecruit = rs.getString(3);
                    boolean ignored = rs.getInt(4) == 1 || BossService.OBS_IGNORED.equals(curObs);
                    int archived = rs.getInt(5);
                    boolean objClosed = BossService.OBS_CLOSED_CONFIRMED.equals(curObs)
                            || BossService.isClosedRecruitmentStatus(curRecruit);
                    map.put(id, new RowObsState(curObs, objClosed, ignored, archived));
                }
            }
        }
        return map;
    }

    /**
     * 实测原岗详情页确认已停招/下线后，客观写入 CLOSED_CONFIRMED 与 closed_at（绝不修改 updated_at / update_time）。
     */
    public static boolean markObjectivePlatformClosed(
            DataSource dataSource, String table, String pkCol, Long id
    ) {
        if (dataSource == null || id == null) return false;
        String nowStr = LocalDateTime.now().toString();
        String sql = "UPDATE " + table + " SET "
                + "observation_status = '" + BossService.OBS_CLOSED_CONFIRMED + "', "
                + "recruitment_status = '已关闭', "
                + "user_archived = CASE WHEN COALESCE(user_archived, 0) = 2 THEN 0 ELSE COALESCE(user_archived, 0) END, "
                + "closed_at = COALESCE(closed_at, ?) "
                + "WHERE " + pkCol + " = ?";
        ScoringWriteLock.LOCK.lock();
        try {
            int updated = new JdbcTemplate(dataSource).update(sql, nowStr, id);
            if (updated > 0) ScoringWriteLock.markDataMutated();
            return updated > 0;
        } catch (Exception e) {
            log.warn("写入 {} 客观停招状态失败 ({}={}): {}", table, pkCol, id, e.getMessage());
            return false;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /**
     * 实测原岗详情页确认「仍在招」后，同步写入详情冷却时间（last_detail_fetched_at）与独立在招实测时间（last_verified_active_at），
     * 并更新最新详情字段。
     * <p>
     * 重要红线：
     * 1. 绝不修改 updated_at / update_time 与投递状态；
     * 2. 绝不覆写列表扫描时间 last_seen_at / first_seen_at，避免单岗核验污染同关键词其他岗位的“近期是否列表复扫过”判定；
     * 3. 失败尝试只写 last_detail_fetched_at，仅本方法（实测明确确认在招）写 last_verified_active_at，彻底杜绝失败尝试误续鲜。
     */
    public static boolean recordVerifiedActiveObservation(
            DataSource dataSource,
            String table,
            String pkCol,
            String salaryCol,
            String expCol,
            String degCol,
            Long id,
            String salary,
            String experience,
            String degree,
            String hrActiveStatus,
            String jobDescription,
            LocalDateTime observedAt
    ) {
        if (dataSource == null || id == null) return false;
        String ts = (observedAt != null ? observedAt : LocalDateTime.now()).toString();
        String sal = salary != null ? salary.trim() : "";
        String exp = experience != null ? experience.trim() : "";
        String deg = degree != null ? degree.trim() : "";
        String hr = hrActiveStatus != null ? hrActiveStatus.trim() : "";
        String jd = jobDescription != null ? jobDescription.trim() : "";

        boolean hasVerifiedCol = hasColumn(dataSource, table, "last_verified_active_at");
        String verifiedColClause = hasVerifiedCol ? "last_verified_active_at = ?, " : "";
        String sql = "UPDATE " + table + " SET "
                + "last_detail_fetched_at = ?, "
                + verifiedColClause
                + "seen_count = COALESCE(seen_count, 0) + 1, "
                + "observation_status = '" + BossService.OBS_ACTIVE + "', "
                + "closed_at = NULL, "
                + "user_archived = CASE WHEN COALESCE(user_archived, 0) = 2 THEN 0 ELSE COALESCE(user_archived, 0) END, "
                + "recruitment_status = CASE "
                + "  WHEN recruitment_status LIKE '%关闭%' OR recruitment_status LIKE '%暂停%' "
                + "    OR recruitment_status LIKE '%下线%' OR recruitment_status LIKE '%停止%' "
                + "    OR recruitment_status LIKE '%结束%' OR recruitment_status LIKE '%失效%' "
                + "  THEN '在招' ELSE recruitment_status END, "
                + "hr_status_observed_at = CASE WHEN NULLIF(?, '') IS NOT NULL THEN ? ELSE hr_status_observed_at END, "
                + "hr_active_status = COALESCE(NULLIF(?, ''), hr_active_status), "
                + salaryCol + " = COALESCE(NULLIF(?, ''), " + salaryCol + "), "
                + expCol + " = COALESCE(NULLIF(?, ''), " + expCol + "), "
                + degCol + " = COALESCE(NULLIF(?, ''), " + degCol + "), "
                + "job_description = CASE WHEN NULLIF(?, '') IS NOT NULL THEN ? ELSE job_description END "
                + "WHERE " + pkCol + " = ?";
        ScoringWriteLock.LOCK.lock();
        try {
            Object[] params = hasVerifiedCol
                    ? new Object[]{ts, ts, hr, ts, hr, sal, exp, deg, jd, jd, id}
                    : new Object[]{ts, hr, ts, hr, sal, exp, deg, jd, jd, id};
            int updated = new JdbcTemplate(dataSource).update(sql, params);
            if (updated > 0) ScoringWriteLock.markDataMutated();
            return updated > 0;
        } catch (Exception e) {
            log.warn("刷新 {} 实测在招观测失败 ({}={}): {}", table, pkCol, id, e.getMessage());
            return false;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public static boolean hasColumn(DataSource dataSource, String table, String columnName) {
        if (dataSource == null || table == null || columnName == null) return false;
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement("PRAGMA table_info('" + table + "')");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (columnName.equalsIgnoreCase(rs.getString("name"))) {
                    return true;
                }
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    static int refreshObservationStaleness(DataSource dataSource, String table, int warnDays) {
        if (dataSource == null) return 0;
        int safeDays = Math.max(1, warnDays);
        String cutoff = LocalDateTime.now().minusDays(safeDays).toString();
        // 央国企 soe_data 无详情核验列，仅按 last_seen_at 刷新；其余 5 商业平台按 max(last_seen_at, last_verified_active_at) 刷新，绝不混入失败尝试 last_detail_fetched_at
        boolean hasVerifiedCol = hasColumn(dataSource, table, "last_verified_active_at");
        String effectiveFreshExpr = hasVerifiedCol
                ? "CASE "
                        + "WHEN last_verified_active_at IS NOT NULL AND TRIM(last_verified_active_at) <> '' "
                        + "  AND (last_seen_at IS NULL OR TRIM(last_seen_at) = '' OR last_verified_active_at > last_seen_at) "
                        + "THEN last_verified_active_at ELSE last_seen_at END"
                : "last_seen_at";
        String markUnseenSql = "UPDATE " + table + " SET observation_status = '" + BossService.OBS_UNSEEN_RECENTLY + "' " +
                "WHERE COALESCE(observation_status, '" + BossService.OBS_ACTIVE + "') = '" + BossService.OBS_ACTIVE + "' " +
                "AND COALESCE(user_ignored, 0) = 0 AND COALESCE(user_archived, 0) = 0 " +
                "AND (" + effectiveFreshExpr + ") IS NOT NULL AND TRIM(" + effectiveFreshExpr + ") <> '' " +
                "AND (" + effectiveFreshExpr + ") < ?";
        String restoreActiveSql = "UPDATE " + table + " SET observation_status = '" + BossService.OBS_ACTIVE + "' " +
                "WHERE observation_status = '" + BossService.OBS_UNSEEN_RECENTLY + "' " +
                "AND COALESCE(user_ignored, 0) = 0 AND COALESCE(user_archived, 0) = 0 " +
                "AND (" + effectiveFreshExpr + ") IS NOT NULL AND TRIM(" + effectiveFreshExpr + ") <> '' " +
                "AND (" + effectiveFreshExpr + ") >= ?";
        try {
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            return jdbc.update(markUnseenSql, cutoff) + jdbc.update(restoreActiveSql, cutoff);
        } catch (Exception e) {
            log.warn("刷新 {} 观测过期状态失败: {}", table, e.getMessage());
            return 0;
        }
    }

    /**
     * 轻量查询单平台原生收藏岗位的 jobKey -> 首次发现时间，仅扫描 is_platform_favorite=1 或 PLATFORM_FAVORITE 行，绝不读取大字段 JD。
     */
    public static Map<String, LocalDateTime> listPlatformFavoriteTimes(
            DataSource dataSource,
            String sql
    ) {
        if (dataSource == null || sql == null || sql.isBlank()) return Map.of();
        Map<String, LocalDateTime> out = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                String key = rs.getString(1);
                if (key == null || key.isBlank()) continue;
                LocalDateTime firstSeen = parseFlexibleDateTime(rs.getString(2));
                LocalDateTime created = parseFlexibleDateTime(rs.getString(3));
                out.putIfAbsent(key.trim(), firstSeen != null ? firstSeen : created);
            }
        } catch (Exception e) {
            log.debug("轻量查询平台原生收藏失败: {}", e.getMessage());
        }
        return out;
    }

    static boolean updateGeoFields(
            DataSource dataSource,
            String table,
            String pkCol,
            Long id,
            Double longitude,
            Double latitude,
            String businessDistrict,
            String geoSource
    ) {
        if (dataSource == null || id == null || longitude == null || latitude == null) {
            return false;
        }
        String trimmedBiz = businessDistrict != null ? businessDistrict.trim() : "";
        String src = (geoSource != null && !geoSource.isBlank()) ? geoSource.trim() : "AMAP_GEOCODE";
        String sql = "UPDATE " + table + " SET " +
                "longitude = ?, latitude = ?, " +
                "business_district = COALESCE(NULLIF(business_district, ''), NULLIF(?, '')), " +
                "geo_source = ? " +
                "WHERE " + pkCol + " = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setDouble(1, longitude);
            ps.setDouble(2, latitude);
            ps.setString(3, trimmedBiz);
            ps.setString(4, src);
            ps.setLong(5, id);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("回填 {} 地理坐标失败 ({}={}): {}", table, pkCol, id, e.getMessage());
            return false;
        }
    }

    static boolean attachTrackId(DataSource dataSource, String table, String pkCol, Long id, Long trackId) {
        if (dataSource == null || id == null || trackId == null || trackId <= 0) return false;
        try (Connection conn = dataSource.getConnection()) {
            String existing;
            try (PreparedStatement q = conn.prepareStatement("SELECT track_ids_json FROM " + table + " WHERE " + pkCol + " = ?")) {
                q.setLong(1, id);
                try (ResultSet rs = q.executeQuery()) {
                    if (!rs.next()) return false;
                    existing = rs.getString(1);
                }
            }
            String merged = com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(existing, trackId);
            if (merged == null || merged.equals(existing)) {
                return true;
            }
            try (PreparedStatement ps = conn.prepareStatement("UPDATE " + table + " SET track_ids_json = ? WHERE " + pkCol + " = ?")) {
                ps.setString(1, merged);
                ps.setLong(2, id);
                return ps.executeUpdate() > 0;
            }
        } catch (Exception e) {
            log.warn("补充 {} 岗位方向归属失败 ({}={}, trackId={}): {}", table, pkCol, id, trackId, e.getMessage());
            return false;
        }
    }

    static boolean markDelivered(DataSource dataSource, String table, String pkCol, Long id, boolean hasDeliveredFlag) {
        if (dataSource == null || id == null) return false;
        String now = LocalDateTime.now().toString();
        String sql = hasDeliveredFlag
                ? "UPDATE " + table + " SET delivered = 1, delivery_status = '已投递', delivered_at = ?, delivered_at_unknown = 0, update_time = ? WHERE " + pkCol + " = ?"
                : "UPDATE " + table + " SET delivery_status = '已投递', delivered_at = ?, delivered_at_unknown = 0, update_time = ? WHERE " + pkCol + " = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, now);
            ps.setString(2, now);
            ps.setLong(3, id);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("更新 {} 已投递状态失败 ({}={}): {}", table, pkCol, id, e.getMessage());
            return false;
        }
    }

    static boolean unmarkDelivered(DataSource dataSource, String table, String pkCol, Long id, boolean hasDeliveredFlag) {
        if (dataSource == null || id == null) return false;
        String now = LocalDateTime.now().toString();
        String sql = hasDeliveredFlag
                ? "UPDATE " + table + " SET delivered = 0, delivery_status = '未投递', delivered_at = NULL, delivered_at_unknown = 0, update_time = ? WHERE " + pkCol + " = ?"
                : "UPDATE " + table + " SET delivery_status = '未投递', delivered_at = NULL, delivered_at_unknown = 0, update_time = ? WHERE " + pkCol + " = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, now);
            ps.setLong(2, id);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("撤销 {} 已投递状态失败 ({}={}): {}", table, pkCol, id, e.getMessage());
            return false;
        }
    }

    static String resolveDeliveryStatus(String deliveryStatus, Integer deliveredFlag) {
        String trimmed = deliveryStatus != null ? deliveryStatus.trim() : "";
        // 兼容旧版猎聘/51job 仅写入 delivered=1 而未更新新增默认列 delivery_status='未投递' 的情况
        if (Integer.valueOf(1).equals(deliveredFlag) && (trimmed.isEmpty() || "未投递".equals(trimmed))) {
            return "已投递";
        }
        if (!trimmed.isEmpty()) {
            return trimmed;
        }
        return "未投递";
    }

    public record JobLinkStatusView(boolean linkInvalid, String note, boolean zhilianHasImChat) {
        public static final JobLinkStatusView NONE = new JobLinkStatusView(false, null, false);
    }

    /**
     * 持久化本地岗位原链接失效（如 404）证据；通过 JdbcTemplate 参与当前 Spring 事务（避免 SQLite 跨连接自锁），
     * 仅写入独立轻量表，绝不修改各平台主表 updated_at/update_time 或用户归档状态。
     */
    public static void upsertJobLinkInvalid(DataSource dataSource, String rawPlatform, Long sourceRowId, String note) {
        if (dataSource == null || sourceRowId == null || rawPlatform == null || rawPlatform.isBlank()) return;
        String platform = com.zeqi.application.scoring.dto.ScoringModels.normalizePlatform(rawPlatform);
        String cleanNote = note != null && !note.isBlank()
                ? (note.trim().length() > 200 ? note.trim().substring(0, 200) : note.trim())
                : "原平台岗位链接返回 404（页面不存在），未能确认停招，请前往原平台核对";
        String now = LocalDateTime.now().toString();
        String upsertSql = """
                INSERT INTO job_link_status (platform, source_row_id, status, note, checked_at)
                VALUES (?, ?, 'LINK_INVALID', ?, ?)
                ON CONFLICT(platform, source_row_id) DO UPDATE SET
                    status = 'LINK_INVALID',
                    note = excluded.note,
                    checked_at = excluded.checked_at
                """;
        ScoringWriteLock.LOCK.lock();
        try {
            JdbcTemplate jdbc = new JdbcTemplate(dataSource);
            try {
                jdbc.update(upsertSql, platform, sourceRowId, cleanNote, now);
            } catch (Exception firstErr) {
                String msg = firstErr.getMessage() != null ? firstErr.getMessage().toLowerCase(java.util.Locale.ROOT) : "";
                if (msg.contains("no such table")) {
                    jdbc.execute("""
                            CREATE TABLE IF NOT EXISTS job_link_status (
                                platform TEXT NOT NULL,
                                source_row_id INTEGER NOT NULL,
                                status TEXT NOT NULL,
                                note TEXT,
                                checked_at TEXT,
                                PRIMARY KEY (platform, source_row_id)
                            )
                            """);
                    jdbc.update(upsertSql, platform, sourceRowId, cleanNote, now);
                } else {
                    throw firstErr;
                }
            }
        } catch (Exception e) {
            log.warn("写入 job_link_status 失败 (platform={}, rowId={}): {}", platform, sourceRowId, e.getMessage());
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /** 实测原页恢复可访问（STATUS_SUCCESS）、客观停招（STATUS_CLOSED）或智联编号自愈时清除原链失效标记。 */
    public static void clearJobLinkInvalid(DataSource dataSource, String rawPlatform, Long sourceRowId) {
        if (dataSource == null || sourceRowId == null || rawPlatform == null || rawPlatform.isBlank()) return;
        String platform = com.zeqi.application.scoring.dto.ScoringModels.normalizePlatform(rawPlatform);
        ScoringWriteLock.LOCK.lock();
        try {
            new JdbcTemplate(dataSource).update(
                    "DELETE FROM job_link_status WHERE platform = ? AND source_row_id = ?",
                    platform, sourceRowId);
        } catch (Exception e) {
            log.debug("清理 job_link_status 跳过 (platform={}, rowId={}): {}", platform, sourceRowId, e.getMessage());
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    private static boolean isZhilianImSnapshotRow(int hasIm, String rawSource, String externalUrl) {
        if (hasIm == 1) return true;
        if ("ZHILIAN_IM".equalsIgnoreCase(rawSource) || "ZHILIAN_IM_DELIVERED".equalsIgnoreCase(rawSource)) {
            return true;
        }
        return externalUrl != null && externalUrl.toLowerCase(java.util.Locale.ROOT).contains("/im");
    }

    private static boolean isSnapshotLinkInvalidApplicableToLocalJob(
            String platform, String availStatus, String externalJobKey, String externalUrl
    ) {
        if (!"LINK_INVALID".equalsIgnoreCase(availStatus)) return false;
        if (com.zeqi.application.scoring.dto.ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
            // 仅快照侧残缺纯数字键（无合法 CC...J... 编号）导致的 LINK_INVALID 只代表快照自身编号不全，绝不能污染本地合法直链岗位
            return ZhilianJobKey.isValidDetailJobNumber(externalJobKey)
                    || ZhilianJobKey.extractDetailNumberFromUrl(externalUrl) != null;
        }
        return true;
    }

    /** 按单岗 (platform, source_row_id) 精准查询原链失效态与智联 IM 聊天标记，避免单岗抽屉全表扫描。 */
    public static JobLinkStatusView loadJobLinkStatusForJob(DataSource dataSource, String rawPlatform, Long sourceRowId) {
        if (dataSource == null || sourceRowId == null || rawPlatform == null || rawPlatform.isBlank()) {
            return JobLinkStatusView.NONE;
        }
        String platform = com.zeqi.application.scoring.dto.ScoringModels.normalizePlatform(rawPlatform);
        boolean invalid = false;
        String note = null;
        boolean hasImChat = false;
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT status, note FROM job_link_status WHERE platform = ? AND source_row_id = ?")) {
                ps.setString(1, platform);
                ps.setLong(2, sourceRowId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        if ("LINK_INVALID".equalsIgnoreCase(rs.getString(1))) {
                            invalid = true;
                            String n = rs.getString(2);
                            if (n != null && !n.isBlank()) note = n.trim();
                        }
                    }
                }
            } catch (Exception ignored) {
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT job_availability_status, job_availability_note, has_im_chat, raw_source, external_url, external_job_key "
                            + "FROM platform_comm_snapshot WHERE platform = ? AND matched_source_row_id = ?")) {
                ps.setString(1, platform);
                ps.setLong(2, sourceRowId);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String avail = rs.getString(1);
                        String n = rs.getString(2);
                        int hasIm = rs.getInt(3);
                        String rawSource = rs.getString(4);
                        String extUrl = rs.getString(5);
                        String extJobKey = rs.getString(6);
                        if (isSnapshotLinkInvalidApplicableToLocalJob(platform, avail, extJobKey, extUrl)) {
                            invalid = true;
                            if (note == null && n != null && !n.isBlank()) note = n.trim();
                        }
                        if (isZhilianImSnapshotRow(hasIm, rawSource, extUrl)) {
                            hasImChat = true;
                        }
                    }
                }
            } catch (Exception ignored) {
            }
        } catch (Exception e) {
            log.debug("读取单岗 {} #{} job_link_status 跳过: {}", platform, sourceRowId, e.getMessage());
            return JobLinkStatusView.NONE;
        }
        if (!invalid && !hasImChat) return JobLinkStatusView.NONE;
        return new JobLinkStatusView(invalid, invalid ? note : null, hasImChat);
    }

    /**
     * 批量加载某平台已核验的链接失效状态与智联 IM 聊天标记（同时兜底兼容仅写入 platform_comm_snapshot 的历史库）。
     */
    public static Map<Long, JobLinkStatusView> loadJobLinkStatusMap(DataSource dataSource, String rawPlatform) {
        if (dataSource == null || rawPlatform == null || rawPlatform.isBlank()) return Map.of();
        String platform = com.zeqi.application.scoring.dto.ScoringModels.normalizePlatform(rawPlatform);
        Map<Long, Boolean> invalidMap = new LinkedHashMap<>();
        Map<Long, String> noteMap = new LinkedHashMap<>();
        Map<Long, Boolean> imMap = new LinkedHashMap<>();
        try (Connection conn = dataSource.getConnection()) {
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT source_row_id, status, note FROM job_link_status WHERE platform = ?")) {
                ps.setString(1, platform);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long rowId = rs.getLong(1);
                        String st = rs.getString(2);
                        String note = rs.getString(3);
                        if ("LINK_INVALID".equalsIgnoreCase(st)) {
                            invalidMap.put(rowId, true);
                            if (note != null && !note.isBlank()) noteMap.put(rowId, note.trim());
                        }
                    }
                }
            } catch (Exception ignored) {
                // 轻量单测库可能未建 job_link_status 表
            }
            try (PreparedStatement ps = conn.prepareStatement(
                    "SELECT matched_source_row_id, job_availability_status, job_availability_note, has_im_chat, raw_source, external_url, external_job_key "
                            + "FROM platform_comm_snapshot WHERE platform = ? AND matched_source_row_id IS NOT NULL")) {
                ps.setString(1, platform);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        long rowId = rs.getLong(1);
                        String avail = rs.getString(2);
                        String note = rs.getString(3);
                        int hasIm = rs.getInt(4);
                        String rawSource = rs.getString(5);
                        String extUrl = rs.getString(6);
                        String extJobKey = rs.getString(7);
                        if (isSnapshotLinkInvalidApplicableToLocalJob(platform, avail, extJobKey, extUrl)) {
                            invalidMap.put(rowId, true);
                            if (note != null && !note.isBlank() && !noteMap.containsKey(rowId)) {
                                noteMap.put(rowId, note.trim());
                            }
                        }
                        if (isZhilianImSnapshotRow(hasIm, rawSource, extUrl)) {
                            imMap.put(rowId, true);
                        }
                    }
                }
            } catch (Exception ignored) {
                // 轻量单测库可能未建 platform_comm_snapshot 表
            }
        } catch (Exception e) {
            log.debug("读取 {} job_link_status 跳过: {}", platform, e.getMessage());
            return Map.of();
        }
        if (invalidMap.isEmpty() && imMap.isEmpty()) return Map.of();
        Set<Long> allIds = new LinkedHashSet<>();
        allIds.addAll(invalidMap.keySet());
        allIds.addAll(imMap.keySet());
        Map<Long, JobLinkStatusView> out = new LinkedHashMap<>();
        for (Long rowId : allIds) {
            boolean inv = Boolean.TRUE.equals(invalidMap.get(rowId));
            out.put(rowId, new JobLinkStatusView(inv, inv ? noteMap.get(rowId) : null, Boolean.TRUE.equals(imMap.get(rowId))));
        }
        return out;
    }

    /**
     * 统一解析列表/探索/抽屉的失效回退外链：仅智联在链接确认 404、编号畸形或客观/手动硬停招时回退至 IM 或求职进展，
     * 不误伤久未见软收起，也不改写其他平台详情直链。
     */
    public static String resolveFallbackExternalUrl(
            String rawPlatform,
            String jobUrl,
            boolean linkInvalid,
            boolean objectiveClosed,
            boolean hardManualClosed,
            boolean zhilianHasImChat
    ) {
        String platform = com.zeqi.application.scoring.dto.ScoringModels.normalizePlatform(rawPlatform);
        if (!com.zeqi.application.scoring.dto.ScoringModels.PLATFORM_ZHILIAN.equals(platform)) {
            return null;
        }
        boolean broken = ZhilianJobKey.isBrokenDetailUrl(jobUrl);
        if (!linkInvalid && !objectiveClosed && !hardManualClosed && !broken) {
            return null;
        }
        return zhilianHasImChat ? "https://i.zhaopin.com/im" : "https://i.zhaopin.com/schedule";
    }

    static LocalDateTime parseFlexibleDateTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String s = raw.trim();
        try {
            return LocalDateTime.parse(s);
        } catch (Exception ignored) {}
        try {
            if (s.length() >= 19) {
                return LocalDateTime.parse(s.substring(0, 19).replace('T', ' '), SPACE_DT);
            }
        } catch (Exception ignored) {}
        try {
            if (s.chars().allMatch(Character::isDigit) && s.length() >= 10) {
                long v = Long.parseLong(s);
                long millis = s.length() >= 13 ? v : v * 1000L;
                return LocalDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneId.systemDefault());
            }
        } catch (Exception ignored) {}
        return null;
    }
}
