package com.zeqi.application.init;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.CommandLineRunner;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Only fresh databases receive the bundled page settings; upgrades retain user data. */
@Slf4j
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
@RequiredArgsConstructor
public class DefaultPageConfigInitializer implements CommandLineRunner {
    private static final List<String> TABLES = List.of(
            "boss_config", "liepin_config", "job51_config", "zhilian_config", "ai", "boss_blacklist");
    private static final List<String> OLD_BOSS_DEMO_ROLES = List.of("大模型", "Python", "Golang", "Java");
    private static final String OLD_BOSS_DEMO = "[\"大模型\",\"Python\",\"Golang\",\"Java\"]";
    private static final Map<String, String> OLD_DEMO_KEYWORDS = Map.of(
            "boss_config", OLD_BOSS_DEMO,
            "liepin_config", OLD_BOSS_DEMO,
            "job51_config", "[\"java\", \"python\", \"go\", \"golang\", \"大模型\", \"软件工程师\"]",
            "zhilian_config", "[\"大模型\",\"Java\",\"Python\",\"Golang\"]");
    private static final Set<String> LEGACY_FACTORY_BLACKLIST = Set.of(
            "job:视觉", "job:设计", "job:外包", "job:现场", "job:驻场", "job:劳务派遣", "recruiter:猎头");
    private final JdbcTemplate jdbc;
    private final ObjectMapper objectMapper;
    private final JobTrackService jobTrackService;
    private final PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private com.zeqi.application.service.BossService bossService;

    @Override
    public void run(String... args) {
        boolean clearLegacySalary = ScoringWriteLock.executeInWriteTransaction(
                transactionManager, null, this::initializePageSettings);
        if (jobTrackService == null) return;
        if (clearLegacySalary) {
            try {
                jobTrackService.clearLegacyFactorySalaryOnBlankBaseline();
            } catch (Exception e) {
                log.warn("清理空白默认基线残留高薪默认值失败: {}", e.getMessage());
            }
        }
        try {
            jobTrackService.retireBlankBaselineIfRealTrackExists();
        } catch (Exception e) {
            log.warn("启动清理空白默认基线轨道时跳过: {}", e.getMessage());
        }
        try {
            Map<Long, PreferenceProfileDto> dirtyTracks = jobTrackService.sanitizeLegacyDirtyTagData();
            int cleanedBlacklist = 0;
            if (bossService != null) {
                cleanedBlacklist = ScoringWriteLock.executeInWriteTransaction(
                        transactionManager, null, bossService::sanitizeLegacyCompositeBlacklist);
            }
            if (preScreenScoringService != null) {
                if (cleanedBlacklist > 0) {
                    // 全局黑名单拆词清洗影响所有求职方向，逐方向独立隔离重算，单方向异常不阻断其余方向
                    for (var track : jobTrackService.listTrackEntities()) {
                        if (track == null || track.getId() == null) continue;
                        try {
                            PreferenceProfileDto trackProfile = dirtyTracks.getOrDefault(
                                    track.getId(), jobTrackService.getProfileForTrack(track.getId()));
                            if (dirtyTracks.containsKey(track.getId())) {
                                preScreenScoringService.markAiDeepReportsStaleForTrack(track.getId());
                            }
                            if (trackProfile != null) {
                                preScreenScoringService.rescoreAllPlatforms(trackProfile, track.getId());
                            }
                        } catch (Exception trackErr) {
                            log.warn("启动清洗黑名单后刷新求职方向(trackId={})评分失败: {}", track.getId(), trackErr.getMessage());
                        }
                    }
                } else if (!dirtyTracks.isEmpty()) {
                    for (Map.Entry<Long, PreferenceProfileDto> entry : dirtyTracks.entrySet()) {
                        try {
                            preScreenScoringService.markAiDeepReportsStaleForTrack(entry.getKey());
                            preScreenScoringService.rescoreAllPlatforms(entry.getValue(), entry.getKey());
                        } catch (Exception trackErr) {
                            log.warn("启动清洗粘连标签后刷新求职方向(trackId={})评分失败: {}", entry.getKey(), trackErr.getMessage());
                        }
                    }
                }
            }
        } catch (Exception e) {
            log.warn("启动幂等清洗历史粘连标签与黑名单数据时跳过: {}", e.getMessage());
        }
    }

    private boolean initializePageSettings() {
        jdbc.execute("CREATE TABLE IF NOT EXISTS default_page_config_seed (id INTEGER PRIMARY KEY)");
        if (jdbc.queryForObject("SELECT COUNT(*) FROM default_page_config_seed WHERE id = 1", Integer.class) > 0) {
            retireLegacyDemoOnce();
            boolean clearedSalary = retireLegacySalaryDefaultsOnce();
            retireLegacyFactoryBlacklistOnce();
            return clearedSalary;
        }
        boolean fresh = true;
        for (String table : TABLES) {
            if (jdbc.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class) > 0) {
                fresh = false;
            }
        }
        if (fresh) {
            Map<String, List<Map<String, Object>>> defaults;
            try (var input = new ClassPathResource("defaults/page-config.json").getInputStream()) {
                defaults = objectMapper.readValue(input, new TypeReference<>() {});
            } catch (IOException e) {
                throw new IllegalStateException("读取出厂页面配置失败", e);
            }
            if (!defaults.keySet().equals(Set.copyOf(TABLES))) {
                throw new IllegalStateException("默认页面配置的表范围不正确");
            }
            for (String table : TABLES) {
                var columns = columnsOf(table);
                for (Map<String, Object> row : defaults.get(table)) {
                    if (row.isEmpty() || !columns.containsAll(row.keySet())
                            || row.keySet().stream().anyMatch(k -> !k.matches("[a-z_]+"))) {
                        throw new IllegalStateException("默认页面配置字段不正确: " + table);
                    }
                    var names = List.copyOf(row.keySet());
                    String placeholders = String.join(",", java.util.Collections.nCopies(names.size(), "?"));
                    jdbc.update("INSERT INTO " + table + " (" + String.join(",", names)
                            + ") VALUES (" + placeholders + ")", names.stream().map(row::get).toArray());
                }
            }
            log.info("已加载默认页面配置（四个平台、AI内容、Boss黑名单）");
        } else {
            log.info("检测到已有页面配置，保留用户设置，不加载项目默认值");
        }
        // Remember even skipped installations, so a deliberately cleared blacklist stays empty.
        jdbc.update("INSERT INTO default_page_config_seed (id) VALUES (1), (2), (3), (4)");
        return false;
    }

    private void retireLegacyFactoryBlacklistOnce() {
        if (jdbc.update("INSERT OR IGNORE INTO default_page_config_seed (id) VALUES (4)") != 1) return;
        Set<String> cols = columnsOf("boss_blacklist");
        if (!cols.containsAll(Set.of("id", "type", "value"))) return;
        boolean hasTimestamps = cols.containsAll(Set.of("created_at", "updated_at"));
        String sql = hasTimestamps
                ? "SELECT id, type, value, created_at, updated_at FROM boss_blacklist WHERE type IN ('job', 'recruiter')"
                : "SELECT id, type, value FROM boss_blacklist WHERE type IN ('job', 'recruiter')";
        List<Map<String, Object>> rows = jdbc.queryForList(sql);
        if (rows.size() != LEGACY_FACTORY_BLACKLIST.size()) return;

        List<Long> idsToDelete = new java.util.ArrayList<>(rows.size());
        Set<String> matched = new java.util.HashSet<>();
        for (Map<String, Object> row : rows) {
            String type = row.get("type") != null ? row.get("type").toString().trim() : "";
            String value = row.get("value") != null ? row.get("value").toString().trim() : "";
            String key = type + ":" + value;
            if (!LEGACY_FACTORY_BLACKLIST.contains(key)) return;
            if (hasTimestamps) {
                Object createdAt = row.get("created_at");
                Object updatedAt = row.get("updated_at");
                if (createdAt != null && updatedAt != null && !createdAt.toString().equals(updatedAt.toString())) {
                    return;
                }
            }
            if (!(row.get("id") instanceof Number num)) return;
            matched.add(key);
            idsToDelete.add(num.longValue());
        }
        if (matched.size() != LEGACY_FACTORY_BLACKLIST.size()) return;

        String placeholders = String.join(",", java.util.Collections.nCopies(idsToDelete.size(), "?"));
        jdbc.update("DELETE FROM boss_blacklist WHERE id IN (" + placeholders + ")", idsToDelete.toArray());
        log.info("已清理未改动的出厂默认黑名单（{} 条），保留全部公司黑名单与用户自建项", idsToDelete.size());
    }

    private boolean retireLegacySalaryDefaultsOnce() {
        if (jdbc.update("INSERT OR IGNORE INTO default_page_config_seed (id) VALUES (3)") != 1) return false;
        Set<String> bossCols = columnsOf("boss_config");
        if (bossCols.containsAll(Set.of("salary", "expected_salary_min", "expected_salary_max", "created_at", "updated_at"))) {
            jdbc.update("""
                    UPDATE boss_config
                    SET salary = '[不限]', expected_salary_min = NULL, expected_salary_max = NULL
                    WHERE salary = '[20-50K]' AND expected_salary_min = 15 AND expected_salary_max = 30
                      AND created_at = updated_at
                    """);
            if (bossCols.contains("industry")) {
                jdbc.update("""
                        UPDATE boss_config SET industry = '[不限]'
                        WHERE industry = '[互联网,互联网/AI,电子商务,计算机软件]' AND created_at = updated_at
                        """);
            }
            if (bossCols.contains("experience")) {
                jdbc.update("""
                        UPDATE boss_config SET experience = '[不限]'
                        WHERE experience = '[3-5年,5-10年]' AND created_at = updated_at
                        """);
            }
            if (bossCols.contains("scale")) {
                jdbc.update("""
                        UPDATE boss_config SET scale = '[不限]'
                        WHERE scale = '[20-99人,100-499人,500-999人,1000-9999人,10000人以上]' AND created_at = updated_at
                        """);
            }
        }
        Set<String> liepinCols = columnsOf("liepin_config");
        if (liepinCols.containsAll(Set.of("salary_code", "created_at", "updated_at"))) {
            jdbc.update("UPDATE liepin_config SET salary_code = '' WHERE salary_code = '15$30' AND created_at = updated_at");
        }
        Set<String> zhilianCols = columnsOf("zhilian_config");
        if (zhilianCols.containsAll(Set.of("salary", "created_at", "updated_at"))) {
            jdbc.update("UPDATE zhilian_config SET salary = '' WHERE salary = '20000,40000' AND created_at = updated_at");
        }
        return true;
    }

    private void retireLegacyDemoOnce() {
        // Mark the migration in the same transaction as its changes.
        if (jdbc.update("INSERT OR IGNORE INTO default_page_config_seed (id) VALUES (2)") != 1) return;
        Set<String> demoColumns = Set.of("keywords", "created_at", "updated_at");
        if (!columnsOf("boss_config").containsAll(demoColumns)) return;
        int matchingBossConfigs = jdbc.queryForObject("""
                SELECT COUNT(*) FROM boss_config WHERE keywords = ? AND created_at = updated_at
                """, Integer.class, OLD_BOSS_DEMO);
        if (matchingBossConfigs != 1 || jobTrackService == null || !jobTrackService.retireUnusedDefaultDemo(OLD_BOSS_DEMO_ROLES)) return;
        for (Map.Entry<String, String> entry : OLD_DEMO_KEYWORDS.entrySet()) {
            if (!columnsOf(entry.getKey()).containsAll(demoColumns)) continue;
            jdbc.update("UPDATE " + entry.getKey() + " SET keywords = '[]' WHERE keywords = ? AND created_at = updated_at",
                    entry.getValue());
        }
        log.info("已移除未使用的出厂示例求职方向");
    }

    private Set<String> columnsOf(String table) {
        return Set.copyOf(jdbc.query("PRAGMA table_info(" + table + ")", (rs, index) -> rs.getString("name")));
    }
}
