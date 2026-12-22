package com.zeqi.worker.service;

import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.worker.service.BossJobService.RunHistoryItem;
import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.DependsOn;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Set;

/** 只保留每个平台最近 20 轮的时间、枚举和数量。原始文案可能包含账号信息，禁止保存。 */
@Service
@Slf4j
@DependsOn("scoringSchemaInitializer")
public class ScanHistory {
    private final JdbcTemplate jdbc;
    private static final DateTimeFormatter DATE = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    private static final Set<String> MODES = Set.of("FULL_DELIVERY", "MONITOR_SCAN", "MANUAL_SCAN", "SCAN");
    private static final Set<String> TRIGGERS = Set.of("SCHEDULED", "MANUAL", "MONITOR", "TIMER", "FULL_DELIVERY");
    private static final Set<String> RESULTS = Set.of("SUCCESS", "COMPLETED", "STOPPED", "FAILED", "LOGIN_EXPIRED",
            "RISK_PAUSED", "SKIPPED", "CANCELLED", "PARTIAL", "ACCOUNT_MISMATCH");

    public ScanHistory(DataSource dataSource) {
        this.jdbc = new JdbcTemplate(dataSource);
    }

    private static String safe(Set<String> allowed, String value) {
        return value != null && allowed.contains(value) ? value : "UNKNOWN";
    }

    public void record(String platform, RunHistoryItem item) {
        if (item == null) return;
        try {
            String start = LocalDateTime.parse(item.startedAt(), DATE).format(DATE);
            String finish = LocalDateTime.parse(item.finishedAt(), DATE).format(DATE);
            ScoringWriteLock.LOCK.lock();
            try {
                jdbc.update("""
                        INSERT INTO monitor_run_history(platform,mode,trigger_source,status,started_at,finished_at,
                            duration_seconds,scanned,new_jobs,qualified,delivered) VALUES (?,?,?,?,?,?,?,?,?,?,?)
                        """, platform, safe(MODES, item.mode()), safe(TRIGGERS, item.triggerSource()),
                        safe(RESULTS, item.status()), start, finish, item.durationSeconds(), item.scannedCount(),
                        item.newJobCount(), item.qualifiedNewJobCount(), item.deliveredCount());
            } finally { ScoringWriteLock.LOCK.unlock(); }
        } catch (RuntimeException ex) {
            log.warn("本轮采集历史未能保存，平台 {}，错误类型 {}", platform, ex.getClass().getSimpleName());
        }
    }

    public List<RunHistoryItem> recent(String platform) {
        return jdbc.query("SELECT * FROM monitor_run_history WHERE platform=? ORDER BY id DESC LIMIT 20",
                (rs, row) -> new RunHistoryItem(rs.getString("mode"), rs.getString("trigger_source"),
                        rs.getString("status"), rs.getString("started_at"), rs.getString("finished_at"),
                        rs.getLong("duration_seconds"), rs.getInt("scanned"), rs.getInt("new_jobs"),
                        rs.getInt("qualified"), rs.getInt("delivered"),
                        "查看 " + rs.getInt("scanned") + " 个岗位，新增 " + rs.getInt("new_jobs") + " 个"), platform);
    }

    /** 修改间隔后沿用最近一轮的完成时间，静默时段内只顺延到下一个可用窗口。 */
    public static LocalDateTime afterEdit(LocalDateTime now, int warmupSeconds, Integer minutes, String hours,
                                          RunHistoryItem last) {
        return com.zeqi.worker.scheduler.PlatformMonitorCoordinator.nextActiveTime(
                hours, now, initialDue(now, warmupSeconds, minutes, last));
    }

    /** 重启后保留本轮间隔。错过多轮也只安排一次，不回放历史操作。 */
    public static LocalDateTime initialDue(LocalDateTime now, int initialDelay, Integer minutes, RunHistoryItem last) {
        var first = now.plusSeconds(initialDelay);
        if (last == null || minutes == null || minutes <= 0) return first;
        try {
            var finished = LocalDateTime.parse(last.finishedAt(), DATE);
            if (finished.isAfter(now)) return first;
            var due = finished.plusMinutes(minutes);
            return due.isAfter(first) ? due : first;
        } catch (RuntimeException badDate) { return first; }
    }
}
