package com.zeqi.application.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.entity.Job51ConfigEntity;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.entity.Job51OptionEntity;
import com.zeqi.application.mapper.Job51ConfigMapper;
import com.zeqi.application.mapper.Job51Mapper;
import com.zeqi.application.mapper.Job51OptionMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.scoring.platform.Job51PlatformJobAdapter;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.PlatformCommFetcher;
import com.zeqi.application.util.JobLabels;
import com.zeqi.worker.job51.Job51;
import com.zeqi.worker.job51.Job51Config;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.sql.Types;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

/**
 * 51job（前程无忧）数据服务（Phase 5-B3 升级版）：
 * 统一管理 51job 配置、观测生命周期 Upsert、复扫异动日志、PlatformAttemptBudget 持久化预算与投递状态写回。
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class Job51Service {
    private final Job51ConfigMapper job51ConfigMapper;
    private final Job51OptionMapper job51OptionMapper;
    private final Job51Mapper job51Mapper;
    private final DataSource dataSource;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    public record UpsertObservationResult(
            Job51Entity entity,
            boolean isNew,
            boolean changed,
            boolean linkRepaired
    ) {
        public UpsertObservationResult(Job51Entity entity, boolean isNew, boolean changed) {
            this(entity, isNew, changed, false);
        }
    }

    // ==================== 配置读写 ====================

    /** 获取第一条配置（通常只有一条） */
    public Job51ConfigEntity getFirstConfig() {
        QueryWrapper<Job51ConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.orderByAsc("id");
        wrapper.last("LIMIT 1");
        return job51ConfigMapper.selectOne(wrapper);
    }

    /** 从专表构建 Job51Config（默认纯采集模式 autoDeliver=false） */
    public Job51Config loadJob51Config() {
        Job51ConfigEntity entity = getFirstConfig();
        Job51Config config = new Job51Config();
        if (entity == null) {
            log.warn("job51_config 表为空，使用默认纯采集空配置");
            config.setKeywords(new ArrayList<>());
            config.setJobArea(new ArrayList<>());
            config.setSalary(new ArrayList<>());
            config.setAutoDeliver(Boolean.FALSE);
            config.setMonitorEnabled(Boolean.FALSE);
            return config;
        }

        config.setKeywords(com.zeqi.application.scoring.service.PreferenceProfileService
                .splitAndCleanTagList(parseListString(entity.getKeywords())));

        List<String> areaInputs = parseListString(entity.getJobArea());
        List<String> areaCodes = new ArrayList<>();
        for (String input : areaInputs) {
            if (input == null || input.isBlank() || "不限".equals(input.trim()) || "全国".equals(input.trim())) continue;
            String code = normalizeOptionCode("jobArea", input);
            if (code != null && !code.isBlank() && !"0".equals(code)) {
                areaCodes.add(code);
            }
        }
        config.setJobArea(areaCodes);

        List<String> salaryInputs = parseListString(entity.getSalary());
        List<String> salaryCodes = new ArrayList<>();
        for (String input : salaryInputs) {
            if (input == null || input.isBlank() || "不限".equals(input.trim())) continue;
            String code = normalizeOptionCode("salary", input);
            if (code != null && !code.isBlank()) {
                salaryCodes.add(code);
            }
        }
        config.setSalary(salaryCodes);

        // Phase 5：默认安全纯采集模式（auto_deliver == 1 才允许自动投递）
        config.setAutoDeliver(Integer.valueOf(1).equals(entity.getAutoDeliver()));
        config.setMonitorEnabled(Integer.valueOf(1).equals(entity.getMonitorEnabled()));
        config.setMonitorIntervalMinutes(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorIntervalMinutes(entity.getMonitorIntervalMinutes()));
        config.setMonitorActiveHours(nonBlankOr(entity.getMonitorActiveHours(), Job51Config.DEFAULT_MONITOR_ACTIVE_HOURS));
        config.setMonitorMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(entity.getMonitorMaxScan()));
        config.setFullMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(entity.getFullMaxScan()));
        int safeDailyDetail = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(entity.getMonitorDailyDetailLimit(), true);
        config.setMonitorDailyDetailLimit(safeDailyDetail);
        config.setMonitorDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                entity.getMonitorDetailClickLimit(), true, safeDailyDetail));
        config.setFullDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                entity.getFullDetailClickLimit(), true, safeDailyDetail));
        config.setFullRefreshExisting(Integer.valueOf(1).equals(entity.getFullRefreshExisting()));
        config.setMonitorDetailCooldownHours(com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(entity.getMonitorDetailCooldownHours()));
        config.setMonitorRescanGrades(parseRescanGrades(entity.getMonitorRescanGrades()));
        config.setDailyDeliverLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDeliverLimit(entity.getDailyDeliverLimit()));
        config.setEnableExpectFeed(Integer.valueOf(1).equals(entity.getEnableExpectFeed()));
        config.setEnableKeywordSearch(!Integer.valueOf(0).equals(entity.getEnableKeywordSearch()));
        int safePendingLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(entity.getPendingQueueLimit());
        config.setPendingQueueLimit(safePendingLimit);
        config.setPendingQueueResumeLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueResumeLimit(
                entity.getPendingQueueResumeLimit(), safePendingLimit));
        return config;
    }

    private static int positiveOr(Integer v, int fallback, int min) {
        return (v == null || v < min) ? fallback : v;
    }

    private static int nonNegativeOr(Integer v, int fallback) {
        return (v == null || v < 0) ? fallback : v;
    }

    private static String nonBlankOr(String v, String fallback) {
        return (v == null || v.trim().isEmpty()) ? fallback : v.trim();
    }

    private static List<String> parseRescanGrades(String raw) {
        if (raw == null) return List.of("S", "A");
        String s = raw.trim();
        if (s.isEmpty() || "NONE".equalsIgnoreCase(s)) return Collections.emptyList();
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        List<String> valid = List.of("S", "A", "B", "C", "D");
        Set<String> parsed = Arrays.stream(s.split("[,，、;；\\s]+"))
                .map(t -> t.replace("\"", "").replace("'", "").trim().toUpperCase(Locale.ROOT))
                .filter(valid::contains)
                .collect(Collectors.toSet());
        if (parsed.isEmpty()) return List.of("S", "A");
        return valid.stream().filter(parsed::contains).toList();
    }

    public List<String> parseListString(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new ArrayList<>();
        String s = raw.trim().replace('，', ',');

        if (s.startsWith("[") && s.endsWith("]")) {
            try {
                String content = s.substring(1, s.length() - 1).trim();
                if (content.isEmpty()) return new ArrayList<>();

                List<String> result = new ArrayList<>();
                boolean inQuotes = false;
                StringBuilder current = new StringBuilder();
                for (int i = 0; i < content.length(); i++) {
                    char c = content.charAt(i);
                    if (c == '"' && (i == 0 || content.charAt(i - 1) != '\\')) {
                        inQuotes = !inQuotes;
                    } else if (c == ',' && !inQuotes) {
                        String token = cleanToken(current.toString());
                        if (!token.isEmpty()) result.add(token);
                        current = new StringBuilder();
                    } else {
                        current.append(c);
                    }
                }
                String token = cleanToken(current.toString());
                if (!token.isEmpty()) result.add(token);
                return result;
            } catch (Exception e) {
                log.warn("解析 JSON 数组失败，尝试简单分割: {}", e.getMessage());
            }
        }

        return Arrays.stream(s.split(","))
                .map(String::trim)
                .filter(str -> !str.isEmpty())
                .collect(Collectors.toList());
    }

    private static String cleanToken(String raw) {
        String token = raw == null ? "" : raw.trim();
        if (token.length() >= 2 && ((token.startsWith("\"") && token.endsWith("\""))
                || (token.startsWith("'") && token.endsWith("'")))) {
            token = token.substring(1, token.length() - 1);
        }
        return token.replace("\\\"", "\"").trim();
    }

    // ==================== 选项相关 ====================

    public List<Job51OptionEntity> getOptionsByType(String type) {
        if (job51OptionMapper == null) return Collections.emptyList();
        QueryWrapper<Job51OptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.orderByAsc("sort_order", "id");
        return job51OptionMapper.selectList(wrapper);
    }

    /** 按类型和输入（代码或名称，兼容“市”后缀）归一化为代码 */
    public String normalizeOptionCode(String type, String input) {
        if (input == null || input.trim().isEmpty()) return "";
        if (job51OptionMapper == null) return input.trim();
        String v = input.trim();
        QueryWrapper<Job51OptionEntity> byCode = new QueryWrapper<>();
        byCode.eq("type", type).eq("code", v);
        if ("jobArea".equals(type)) byCode.orderByAsc("id").last("LIMIT 1");
        Job51OptionEntity c = job51OptionMapper.selectOne(byCode);
        if (c != null) return c.getCode();

        QueryWrapper<Job51OptionEntity> byName = new QueryWrapper<>();
        byName.eq("type", type).eq("name", v);
        Job51OptionEntity n = job51OptionMapper.selectOne(byName);
        if (n != null) return n.getCode();

        if ("jobArea".equals(type) && v.endsWith("市") && v.length() > 1) {
            String trimmed = v.substring(0, v.length() - 1);
            QueryWrapper<Job51OptionEntity> byTrimmed = new QueryWrapper<>();
            byTrimmed.eq("type", type).eq("name", trimmed);
            Job51OptionEntity t = job51OptionMapper.selectOne(byTrimmed);
            if (t != null) return t.getCode();
        }
        return v;
    }

    // ==================== 表初始化与配置持久化 ====================

    @PostConstruct
    public void ensureJob51OptionTableAndData() {
        ensureJob51OptionTable();
        ensureJob51CityOptions();
        ensureJob51DataTable();
    }

    /**
     * 启动时幂等补全 51job 官方城市地区编码字典（源自官方 area_array_c.js，共 64 城，绝不覆盖已有记录）。
     */
    public void ensureJob51CityOptions() {
        if (dataSource == null) return;
        String[][] officialAreas = {
                {"不限", "0"}, {"北京", "010000"}, {"上海", "020000"}, {"广州", "030200"}, {"深圳", "040000"},
                {"武汉", "180200"}, {"西安", "200200"}, {"杭州", "080200"}, {"南京", "070200"}, {"成都", "090200"},
                {"重庆", "060000"}, {"东莞", "030800"}, {"大连", "230300"}, {"沈阳", "230200"}, {"苏州", "070300"},
                {"昆明", "250200"}, {"长沙", "190200"}, {"合肥", "150200"}, {"宁波", "080300"}, {"郑州", "170200"},
                {"天津", "050000"}, {"青岛", "120300"}, {"济南", "120200"}, {"哈尔滨", "220200"}, {"长春", "240200"},
                {"南宁", "140200"}, {"桂林", "140300"}, {"柳州", "140400"},
                {"福州", "110200"}, {"厦门", "110300"}, {"南昌", "130200"}, {"太原", "210200"}, {"石家庄", "160200"},
                {"贵阳", "260200"}, {"海口", "100200"}, {"三亚", "100300"}, {"兰州", "270200"}, {"乌鲁木齐", "310200"},
                {"呼和浩特", "280200"}, {"银川", "290200"}, {"西宁", "320200"}, {"拉萨", "300200"},
                {"佛山", "030600"}, {"无锡", "070400"}, {"珠海", "030500"}, {"常州", "070500"}, {"温州", "080400"},
                {"泉州", "110400"}, {"烟台", "120400"}, {"南通", "070900"}, {"徐州", "071100"}, {"惠州", "030300"},
                {"中山", "030700"}, {"嘉兴", "080700"}, {"绍兴", "080500"}, {"金华", "080600"}, {"洛阳", "170300"},
                {"保定", "160400"}, {"廊坊", "160300"}, {"唐山", "160500"}, {"芜湖", "150300"},
                {"香港", "330000"}, {"澳门", "340000"}, {"台湾", "350000"}
        };
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            Set<String> existingNames = new HashSet<>();
            Set<String> existingCodes = new HashSet<>();
            try (var rs = stmt.executeQuery("SELECT name, code FROM job51_option WHERE type = 'jobArea'")) {
                while (rs.next()) {
                    String name = rs.getString(1);
                    String code = rs.getString(2);
                    if (nonBlank(name)) existingNames.add(name.trim().replaceFirst("市$", ""));
                    if (nonBlank(code)) existingCodes.add(code.trim());
                }
            }
            int added = 0;
            String nowStr = LocalDateTime.now().toString();
            try (var ps = conn.prepareStatement(
                    "INSERT INTO job51_option (type, name, code, sort_order, created_at, updated_at) VALUES ('jobArea', ?, ?, ?, ?, ?)")) {
                for (int i = 0; i < officialAreas.length; i++) {
                    String name = officialAreas[i][0];
                    String code = officialAreas[i][1];
                    if (existingNames.contains(name) || existingCodes.contains(code)) continue;
                    ps.setString(1, name);
                    ps.setString(2, code);
                    ps.setInt(3, i + 1);
                    ps.setString(4, nowStr);
                    ps.setString(5, nowStr);
                    ps.addBatch();
                    existingNames.add(name);
                    existingCodes.add(code);
                    added++;
                }
                if (added > 0) {
                    ps.executeBatch();
                    log.info("已幂等补全 51job 地区字典 {} 条（现覆盖主要省会与二三线城市）", added);
                }
            }
        } catch (Exception e) {
            log.debug("补全 51job 地区字典跳过: {}", e.getMessage());
        }
    }

    private void ensureJob51OptionTable() {
        if (dataSource == null) return;
        String createSql = "CREATE TABLE IF NOT EXISTS job51_option (" +
                " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " type VARCHAR(50)," +
                " name VARCHAR(100)," +
                " code VARCHAR(100)," +
                " sort_order INTEGER," +
                " created_at DATETIME," +
                " updated_at DATETIME" +
                ")";
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(createSql);
        } catch (Exception e) {
            log.warn("创建 job51_option 表失败: {}", e.getMessage());
        }
    }

    public Job51ConfigEntity updateConfig(Job51ConfigEntity config) {
        if (config == null) return null;
        return saveOrUpdateFirstSelective(config);
    }

    /** 保存或选择性更新第一条配置（涵盖全部 P5 监控与安全开关字段，统一强制硬上限裁剪） */
    public Job51ConfigEntity saveOrUpdateFirstSelective(Job51ConfigEntity incoming) {
        Job51ConfigEntity first = getFirstConfig();
        LocalDateTime now = LocalDateTime.now();
        if (first == null) {
            Job51ConfigEntity toInsert = new Job51ConfigEntity();
            toInsert.setKeywords(incoming.getKeywords());
            toInsert.setJobArea(incoming.getJobArea());
            toInsert.setSalary(incoming.getSalary());
            toInsert.setAutoDeliver(incoming.getAutoDeliver() != null ? incoming.getAutoDeliver() : 0);
            toInsert.setMonitorEnabled(incoming.getMonitorEnabled() != null ? incoming.getMonitorEnabled() : 0);
            toInsert.setMonitorIntervalMinutes(incoming.getMonitorIntervalMinutes());
            toInsert.setMonitorActiveHours(nonBlank(incoming.getMonitorActiveHours()) ? incoming.getMonitorActiveHours() : Job51Config.DEFAULT_MONITOR_ACTIVE_HOURS);
            toInsert.setMonitorMaxScan(incoming.getMonitorMaxScan());
            toInsert.setFullMaxScan(incoming.getFullMaxScan());
            toInsert.setMonitorDetailClickLimit(incoming.getMonitorDetailClickLimit());
            toInsert.setFullDetailClickLimit(incoming.getFullDetailClickLimit());
            toInsert.setFullRefreshExisting(incoming.getFullRefreshExisting());
            toInsert.setMonitorDailyDetailLimit(incoming.getMonitorDailyDetailLimit());
            toInsert.setMonitorDetailCooldownHours(incoming.getMonitorDetailCooldownHours());
            toInsert.setMonitorRescanGrades(nonBlank(incoming.getMonitorRescanGrades()) ? incoming.getMonitorRescanGrades() : "S,A");
            toInsert.setDailyDeliverLimit(incoming.getDailyDeliverLimit());
            toInsert.setManualBatchDeliverLimit(incoming.getManualBatchDeliverLimit());
            toInsert.setEnableExpectFeed(incoming.getEnableExpectFeed());
            toInsert.setEnableKeywordSearch(incoming.getEnableKeywordSearch());
            toInsert.setPendingQueueLimit(incoming.getPendingQueueLimit());
            toInsert.setPendingQueueResumeLimit(incoming.getPendingQueueResumeLimit());
            sanitizeJob51CollectionLimits(toInsert);
            toInsert.setCreatedAt(now);
            toInsert.setUpdatedAt(now);
            job51ConfigMapper.insert(toInsert);
            return getFirstConfig();
        }
        if (incoming.getKeywords() != null) first.setKeywords(incoming.getKeywords());
        if (incoming.getJobArea() != null) first.setJobArea(incoming.getJobArea());
        if (incoming.getSalary() != null) first.setSalary(incoming.getSalary());
        if (incoming.getAutoDeliver() != null) first.setAutoDeliver(incoming.getAutoDeliver());
        if (incoming.getMonitorEnabled() != null) first.setMonitorEnabled(incoming.getMonitorEnabled());
        if (incoming.getMonitorIntervalMinutes() != null) first.setMonitorIntervalMinutes(incoming.getMonitorIntervalMinutes());
        if (incoming.getMonitorActiveHours() != null) first.setMonitorActiveHours(incoming.getMonitorActiveHours());
        if (incoming.getMonitorMaxScan() != null) first.setMonitorMaxScan(incoming.getMonitorMaxScan());
        if (incoming.getFullMaxScan() != null) first.setFullMaxScan(incoming.getFullMaxScan());
        if (incoming.getMonitorDetailClickLimit() != null) first.setMonitorDetailClickLimit(incoming.getMonitorDetailClickLimit());
        if (incoming.getFullDetailClickLimit() != null) first.setFullDetailClickLimit(incoming.getFullDetailClickLimit());
        if (incoming.getFullRefreshExisting() != null) first.setFullRefreshExisting(incoming.getFullRefreshExisting());
        if (incoming.getMonitorDailyDetailLimit() != null) first.setMonitorDailyDetailLimit(incoming.getMonitorDailyDetailLimit());
        if (incoming.getMonitorDetailCooldownHours() != null) first.setMonitorDetailCooldownHours(incoming.getMonitorDetailCooldownHours());
        if (incoming.getMonitorRescanGrades() != null) first.setMonitorRescanGrades(incoming.getMonitorRescanGrades());
        if (incoming.getDailyDeliverLimit() != null) first.setDailyDeliverLimit(incoming.getDailyDeliverLimit());
        if (incoming.getManualBatchDeliverLimit() != null) first.setManualBatchDeliverLimit(incoming.getManualBatchDeliverLimit());
        if (incoming.getEnableExpectFeed() != null) first.setEnableExpectFeed(incoming.getEnableExpectFeed());
        if (incoming.getEnableKeywordSearch() != null) first.setEnableKeywordSearch(incoming.getEnableKeywordSearch());
        if (incoming.getPendingQueueLimit() != null) first.setPendingQueueLimit(incoming.getPendingQueueLimit());
        if (incoming.getPendingQueueResumeLimit() != null) first.setPendingQueueResumeLimit(incoming.getPendingQueueResumeLimit());
        sanitizeJob51CollectionLimits(first);
        first.setUpdatedAt(now);
        job51ConfigMapper.updateById(first);
        return job51ConfigMapper.selectById(first.getId());
    }

    public static void sanitizeJob51CollectionLimits(Job51ConfigEntity target) {
        if (target == null) return;
        int safeDaily = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(target.getMonitorDailyDetailLimit(), true);
        target.setMonitorIntervalMinutes(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorIntervalMinutes(target.getMonitorIntervalMinutes()));
        target.setMonitorMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(target.getMonitorMaxScan()));
        target.setFullMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(target.getFullMaxScan()));
        target.setMonitorDailyDetailLimit(safeDaily);
        target.setMonitorDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                target.getMonitorDetailClickLimit(), true, safeDaily));
        target.setFullDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                target.getFullDetailClickLimit(), true, safeDaily));
        target.setFullRefreshExisting(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(target.getFullRefreshExisting()));
        target.setMonitorDetailCooldownHours(com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(target.getMonitorDetailCooldownHours()));
        target.setDailyDeliverLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDeliverLimit(target.getDailyDeliverLimit()));
        target.setManualBatchDeliverLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampManualBatchDeliverLimit(target.getManualBatchDeliverLimit()));
        target.setEnableExpectFeed(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(target.getEnableExpectFeed()));
        target.setEnableKeywordSearch(target.getEnableKeywordSearch() == null ? 1 : com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(target.getEnableKeywordSearch()));
        int safePendingLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(target.getPendingQueueLimit());
        target.setPendingQueueLimit(safePendingLimit);
        target.setPendingQueueResumeLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueResumeLimit(
                target.getPendingQueueResumeLimit(), safePendingLimit));
    }

    // ==================== 51job 岗位数据表、观测 Upsert 与持久化预算 ====================

    /** 创建 job51_data 表（如不存在） */
    public void ensureJob51DataTable() {
        if (dataSource == null) return;
        String createSql = "CREATE TABLE IF NOT EXISTS job51_data (" +
                " job_id            BIGINT PRIMARY KEY," +
                " job_title         VARCHAR(200)," +
                " job_link          VARCHAR(300)," +
                " job_salary_text   VARCHAR(100)," +
                " job_area          VARCHAR(100)," +
                " job_edu_req       VARCHAR(50)," +
                " job_exp_req       VARCHAR(50)," +
                " job_publish_time  VARCHAR(50)," +
                " comp_id           BIGINT," +
                " comp_name         VARCHAR(200)," +
                " comp_industry     VARCHAR(100)," +
                " comp_scale        VARCHAR(50)," +
                " hr_id             VARCHAR(64)," +
                " hr_name           VARCHAR(50)," +
                " hr_title          VARCHAR(100)," +
                " delivered         INTEGER DEFAULT 0," +
                " create_time       TEXT," +
                " update_time       TEXT" +
                ")";
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(createSql);
            try { stmt.execute("ALTER TABLE job51_data ADD COLUMN delivered INTEGER DEFAULT 0"); } catch (Exception ignored) {}
            try { stmt.execute("ALTER TABLE job51_data DROP COLUMN account_id"); } catch (Exception ignored) {}
            log.info("确保 job51_data 表已存在");
        } catch (Exception e) {
            log.warn("创建 job51_data 表失败: {}", e.getMessage());
        }
    }

    public Job51Entity getJob51ById(Long jobId) {
        if (jobId == null || job51Mapper == null) return null;
        return job51Mapper.selectById(jobId);
    }

    public long countAllJobs() {
        if (job51Mapper == null) return 0L;
        Long c = job51Mapper.selectCount(null);
        return c != null ? c : 0L;
    }

    public long countTodayDeliveredJobs() {
        return countDeliveredOn(LocalDate.now());
    }

    private long countDeliveredOn(LocalDate day) {
        if (job51Mapper == null) return 0L;
        Long c = job51Mapper.selectCount(
                new QueryWrapper<Job51Entity>()
                        .and(w -> w.eq("delivery_status", "已投递").or().eq("delivered", 1))
                        .isNotNull("delivered_at")
                        .apply(
                                "date(CASE WHEN typeof(delivered_at) IN ('integer', 'real') " +
                                "THEN datetime(CASE WHEN ABS(delivered_at) >= 100000000000 THEN delivered_at / 1000.0 ELSE delivered_at END, 'unixepoch', 'localtime') " +
                                "ELSE delivered_at END) = {0}",
                                day.toString()
                        )
        );
        return c != null ? c : 0L;
    }

    public void recordDeliverAttempt() {
        reserveDeliverAttempt(Long.MAX_VALUE);
    }

    public long countTodayDeliverAttempts() {
        LocalDate today = LocalDate.now();
        if (dataSource == null) return countDeliveredOn(today);
        return PlatformAttemptBudget.count(dataSource, ScoringModels.PLATFORM_JOB51,
                PlatformAttemptBudget.Kind.DELIVERY, today, () -> countDeliveredOn(today));
    }

    public boolean reserveDeliverAttempt(long limit) {
        if (limit <= 0) return false;
        LocalDate today = LocalDate.now();
        if (dataSource == null) return countDeliveredOn(today) < limit;
        return PlatformAttemptBudget.reserve(dataSource, ScoringModels.PLATFORM_JOB51,
                PlatformAttemptBudget.Kind.DELIVERY, today, limit, () -> countDeliveredOn(today));
    }

    public long countTodayDetailFetches() {
        LocalDate today = LocalDate.now();
        if (dataSource == null) return countDetailRowsOn(today);
        return PlatformAttemptBudget.count(dataSource, ScoringModels.PLATFORM_JOB51,
                PlatformAttemptBudget.Kind.DETAIL, today, () -> countDetailRowsOn(today));
    }

    public boolean reserveDetailAttempt(int limit) {
        if (limit <= 0) return false;
        LocalDate today = LocalDate.now();
        if (dataSource == null) return countDetailRowsOn(today) < limit;
        return PlatformAttemptBudget.reserve(dataSource, ScoringModels.PLATFORM_JOB51,
                PlatformAttemptBudget.Kind.DETAIL, today, limit, () -> countDetailRowsOn(today));
    }

    private long countDetailRowsOn(LocalDate day) {
        if (job51Mapper == null) return 0L;
        Long c = job51Mapper.selectCount(
                new QueryWrapper<Job51Entity>()
                        .apply("date(last_detail_fetched_at) = {0}", day.toString())
        );
        return c != null ? c : 0L;
    }

    /**
     * 观测生命周期 Upsert（以 job_id 主键精确匹配，绝不串岗；列表入库绝不占用详情日预算）。
     */
    public UpsertObservationResult upsertObservedJob(Job51Entity incoming, String sourceKeyword, boolean markBaseline) {
        // 收藏列表对账也持有此锁，按岗位键的查询和插入必须在同一临界区。
        ScoringWriteLock.LOCK.lock();
        try {
            return upsertObservedJobLocked(incoming, sourceKeyword, markBaseline);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    private UpsertObservationResult upsertObservedJobLocked(Job51Entity incoming, String sourceKeyword, boolean markBaseline) {
        if (incoming == null || incoming.getJobId() == null || job51Mapper == null) return null;
        sanitizeIncomingAreaAndMeta(incoming);
        LocalDateTime now = LocalDateTime.now();
        String nowIso = now.toString();
        Job51Entity existing = job51Mapper.selectById(incoming.getJobId());

        if (existing == null) {
            Long originalJobId = incoming.getJobId();
            incoming.setFirstSeenAt(now);
            incoming.setLastSeenAt(now);
            incoming.setSeenCount(1);
            incoming.setObservationStatus("ACTIVE");
            incoming.setUserIgnored(0);
            incoming.setUserArchived(0);
            incoming.setIsBaseline(markBaseline ? 1 : 0);
            incoming.setSourceType(CanonicalJob.normalizeSourceType(incoming.getSourceType()));
            if (incoming.getIsPlatformFavorite() == null) {
                incoming.setIsPlatformFavorite(0);
            }
            if (nonBlank(incoming.getHrActiveStatus()) && incoming.getHrStatusObservedAt() == null) {
                incoming.setHrStatusObservedAt(now);
            }
            if ("已投递".equals(incoming.getDeliveryStatus())) {
                incoming.setDelivered(1);
                if (incoming.getDeliveredAt() == null) {
                    incoming.setDeliveredAtUnknown(1);
                }
            }
            if (incoming.getDelivered() == null) incoming.setDelivered(0);
            if (incoming.getDeliveryStatus() == null || incoming.getDeliveryStatus().isBlank()) {
                incoming.setDeliveryStatus(Integer.valueOf(1).equals(incoming.getDelivered()) ? "已投递" : "未投递");
            }
            if (incoming.getDeliveredAtUnknown() == null) incoming.setDeliveredAtUnknown(0);
            if (sourceKeyword != null && !sourceKeyword.isBlank()) {
                incoming.setSearchKeywords(mergeSearchKeywords(null, sourceKeyword));
            }
            if (incoming.getCreateTime() == null || incoming.getCreateTime().isBlank()) {
                incoming.setCreateTime(nowIso);
            }
            incoming.setJobLink(com.zeqi.worker.job51.Job51.normalizeJobLink(incoming.getJobLink(), originalJobId));
            incoming.setUpdateTime(nowIso);
            job51Mapper.insert(incoming);
            incoming.setJobId(originalJobId);
            return new UpsertObservationResult(incoming, true, false, false);
        }

        Job51Entity update = new Job51Entity();
        update.setJobId(existing.getJobId());
        update.setLastSeenAt(now);
        update.setSeenCount((existing.getSeenCount() != null ? existing.getSeenCount() : 1) + 1);
        if (existing.getFirstSeenAt() == null) {
            LocalDateTime legacyCreated = parseLegacyDateTime(existing.getCreateTime());
            update.setFirstSeenAt(legacyCreated != null ? legacyCreated : now);
        }
        if (sourceKeyword != null && !sourceKeyword.isBlank()) {
            update.setSearchKeywords(mergeSearchKeywords(existing.getSearchKeywords(), sourceKeyword));
            if (CanonicalJob.SOURCE_PLATFORM_EXPECT_FEED.equals(existing.getSourceType())) {
                update.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
            }
        }
        if (nonBlank(incoming.getTrackIdsJson())) {
            update.setTrackIdsJson(com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJsonList(
                    existing.getTrackIdsJson(), incoming.getTrackIdsJson()));
        }
        if (nonBlank(incoming.getSourceExpectId()) && !nonBlank(existing.getSourceExpectId())) {
            update.setSourceExpectId(incoming.getSourceExpectId().trim());
        }
        if (nonBlank(incoming.getSourceExpectLabel()) && !nonBlank(existing.getSourceExpectLabel())) {
            update.setSourceExpectLabel(incoming.getSourceExpectLabel().trim());
        }
        String curObs = existing.getObservationStatus() != null ? existing.getObservationStatus().trim() : "";
        boolean staleFolded = Integer.valueOf(BossService.ARCHIVE_STALE_FOLDED).equals(existing.getUserArchived());
        if (!Integer.valueOf(1).equals(existing.getUserIgnored())
                && !Integer.valueOf(BossService.ARCHIVE_MANUAL_CLOSED).equals(existing.getUserArchived())
                && !"CLOSED_CONFIRMED".equalsIgnoreCase(curObs)) {
            update.setObservationStatus("ACTIVE");
            if (staleFolded) {
                update.setUserArchived(BossService.ARCHIVE_NONE);
            }
        }

        if (nonBlank(incoming.getJobTitle())) update.setJobTitle(incoming.getJobTitle().trim());
        boolean linkRepaired = applyBetterJobLink(existing, update, incoming.getJobLink())
                && com.zeqi.worker.job51.Job51.isLegacyPlaceholderDetailUrl(existing.getJobLink());
        if (nonBlank(incoming.getJobSalaryText())) update.setJobSalaryText(incoming.getJobSalaryText().trim());
        boolean existingAreaDirty = com.zeqi.worker.job51.Job51.isDirtyJobArea(existing.getJobArea());
        boolean existingDistDirty = com.zeqi.worker.job51.Job51.isDirtyBusinessDistrict(existing.getBusinessDistrict());
        boolean clearDistrictToNull = false;
        boolean clearLabelsToNull = false;
        if (nonBlank(incoming.getJobArea())) {
            String cleanArea = incoming.getJobArea().trim();
            update.setJobArea(cleanArea);
            String derivedDist = com.zeqi.worker.job51.Job51.extractDistrictFromArea(cleanArea);
            if (nonBlank(derivedDist) && (!nonBlank(existing.getBusinessDistrict()) || existingAreaDirty || existingDistDirty)) {
                update.setBusinessDistrict(derivedDist);
            } else if (existingDistDirty && !nonBlank(incoming.getBusinessDistrict())) {
                clearDistrictToNull = true;
            }
        } else if (existingDistDirty && !nonBlank(incoming.getBusinessDistrict())) {
            String derivedDist = nonBlank(existing.getJobArea()) && !existingAreaDirty
                    ? com.zeqi.worker.job51.Job51.extractDistrictFromArea(existing.getJobArea())
                    : null;
            if (nonBlank(derivedDist)) {
                update.setBusinessDistrict(derivedDist);
            } else {
                clearDistrictToNull = true;
            }
        }
        if (nonBlank(incoming.getJobEduReq())) update.setJobEduReq(incoming.getJobEduReq().trim());
        if (nonBlank(incoming.getJobExpReq())) update.setJobExpReq(incoming.getJobExpReq().trim());
        if (nonBlank(incoming.getJobPublishTime())) update.setJobPublishTime(incoming.getJobPublishTime().trim());
        if (incoming.getCompId() != null && existing.getCompId() == null) update.setCompId(incoming.getCompId());
        if (nonBlank(incoming.getCompName()) && !nonBlank(existing.getCompName())) update.setCompName(incoming.getCompName().trim());
        if (nonBlank(incoming.getCompIndustry()) && !nonBlank(existing.getCompIndustry())) update.setCompIndustry(incoming.getCompIndustry().trim());
        if (nonBlank(incoming.getCompScale()) && !nonBlank(existing.getCompScale())) update.setCompScale(incoming.getCompScale().trim());
        if (nonBlank(incoming.getFinancingStage()) && !nonBlank(existing.getFinancingStage())) update.setFinancingStage(incoming.getFinancingStage().trim());
        if (nonBlank(incoming.getHrId()) && !nonBlank(existing.getHrId())) update.setHrId(incoming.getHrId().trim());
        if (nonBlank(incoming.getHrName()) && !nonBlank(existing.getHrName())) update.setHrName(incoming.getHrName().trim());
        if (nonBlank(incoming.getHrTitle()) && !nonBlank(existing.getHrTitle())) update.setHrTitle(incoming.getHrTitle().trim());
        if (nonBlank(incoming.getHrActiveStatus())) {
            update.setHrActiveStatus(incoming.getHrActiveStatus().trim());
            update.setHrStatusObservedAt(now);
        }
        if (nonBlank(incoming.getBusinessDistrict())
                && !com.zeqi.worker.job51.Job51.isDirtyBusinessDistrict(incoming.getBusinessDistrict())
                && (!nonBlank(existing.getBusinessDistrict()) || existingDistDirty)) {
            update.setBusinessDistrict(incoming.getBusinessDistrict().trim());
            clearDistrictToNull = false;
        }
        if (incoming.getLongitude() != null && incoming.getLatitude() != null
                && (existing.getLongitude() == null || existing.getLatitude() == null)) {
            update.setLongitude(incoming.getLongitude());
            update.setLatitude(incoming.getLatitude());
            if (nonBlank(incoming.getGeoSource())) update.setGeoSource(incoming.getGeoSource().trim());
        }
        String effectiveExp = nonBlank(incoming.getJobExpReq()) ? incoming.getJobExpReq().trim() : existing.getJobExpReq();
        String effectiveEdu = nonBlank(incoming.getJobEduReq()) ? incoming.getJobEduReq().trim() : existing.getJobEduReq();
        if (nonBlank(incoming.getJobLabels())) {
            String merged = JobLabels.mergeJson(existing.getJobLabels(), incoming.getJobLabels());
            merged = com.zeqi.worker.job51.Job51.stripRedundantMetaLabelsJson(merged, effectiveExp, effectiveEdu);
            if (nonBlank(merged)) {
                update.setJobLabels(merged);
            } else if (nonBlank(existing.getJobLabels())) {
                clearLabelsToNull = true;
            }
        } else if (nonBlank(existing.getJobLabels())
                && com.zeqi.worker.job51.Job51.mayContainRedundantMetaLabel(existing.getJobLabels(), effectiveExp, effectiveEdu)) {
            String cleaned = com.zeqi.worker.job51.Job51.stripRedundantMetaLabelsJson(existing.getJobLabels(), effectiveExp, effectiveEdu);
            if (!Objects.equals(cleaned, existing.getJobLabels())) {
                if (nonBlank(cleaned)) update.setJobLabels(cleaned);
                else clearLabelsToNull = true;
            }
        }
        if (nonBlank(incoming.getCompanyAddress()) && !nonBlank(existing.getCompanyAddress())) {
            update.setCompanyAddress(incoming.getCompanyAddress().trim());
        }
        if (nonBlank(incoming.getJobDescription()) && !nonBlank(existing.getJobDescription())) {
            update.setJobDescription(incoming.getJobDescription().trim());
        }
        if ("已投递".equals(incoming.getDeliveryStatus())
                && !"已投递".equals(existing.getDeliveryStatus())
                && !Integer.valueOf(1).equals(existing.getDelivered())) {
            update.setDelivered(1);
            update.setDeliveryStatus("已投递");
            if (existing.getDeliveredAt() == null) {
                update.setDeliveredAtUnknown(1);
            }
        }
        // 监控复扫仅刷新观测字段与缺失补全，严禁修改 update_time
        job51Mapper.updateById(update);
        if (clearDistrictToNull || clearLabelsToNull) {
            job51Mapper.update(null, new UpdateWrapper<Job51Entity>()
                    .eq("job_id", existing.getJobId())
                    .set(clearDistrictToNull, "business_district", null)
                    .set(clearLabelsToNull, "job_labels", null));
        }

        Job51Entity refreshed = job51Mapper.selectById(existing.getJobId());
        Job51Entity effectiveAfter = refreshed != null ? refreshed : existing;
        boolean anyChanged = false;
        if (jobChangeLogService != null) {
            try {
                var beforeView = Job51PlatformJobAdapter.toCanonical(existing).toScoringView();
                var afterView = Job51PlatformJobAdapter.toCanonical(effectiveAfter).toScoringView();
                var changes = jobChangeLogService.detectAndRecordChanges(ScoringModels.PLATFORM_JOB51, beforeView, afterView, now);
                if (!changes.isEmpty()) anyChanged = true;
            } catch (Exception ex) {
                log.debug("记录 51job 复扫异动失败: {}", ex.getMessage());
            }
        }
        return new UpsertObservationResult(effectiveAfter, false, anyChanged, linkRepaired);
    }

    public void updateDetailFields(
            Long jobId,
            String jobDescription,
            String companyAddress,
            String introduce,
            String jobLabels
    ) {
        updateDetailFields(jobId, jobDescription, companyAddress, introduce, jobLabels, null, null, null, null, null);
    }

    public void updateDetailFields(
            Long jobId,
            String jobDescription,
            String companyAddress,
            String introduce,
            String jobLabels,
            String jobLink,
            String salaryText,
            String jobArea,
            String hrName,
            String hrTitle
    ) {
        updateDetailFields(jobId, jobDescription, companyAddress, introduce, jobLabels,
                jobLink, salaryText, jobArea, hrName, hrTitle, null);
    }

    public void updateDetailFields(
            Long jobId,
            String jobDescription,
            String companyAddress,
            String introduce,
            String jobLabels,
            String jobLink,
            String salaryText,
            String jobArea,
            String hrName,
            String hrTitle,
            String hrActiveStatus
    ) {
        updateDetailFields(jobId, jobDescription, companyAddress, introduce, jobLabels,
                jobLink, salaryText, jobArea, hrName, hrTitle, hrActiveStatus, null, null);
    }

    public void updateDetailFields(
            Long jobId,
            String jobDescription,
            String companyAddress,
            String introduce,
            String jobLabels,
            String jobLink,
            String salaryText,
            String jobArea,
            String hrName,
            String hrTitle,
            String hrActiveStatus,
            String jobExpReq,
            String jobEduReq
    ) {
        if (jobId == null || job51Mapper == null) return;
        LocalDateTime now = LocalDateTime.now();
        Job51Entity existing = job51Mapper.selectById(jobId);
        Job51Entity upd = new Job51Entity();
        upd.setJobId(jobId);

        String resolvedArea = nonBlank(jobArea) ? jobArea.trim() : null;
        String resolvedExp = nonBlank(jobExpReq) ? jobExpReq.trim() : null;
        String resolvedEdu = nonBlank(jobEduReq) ? jobEduReq.trim() : null;
        if (resolvedArea != null && com.zeqi.worker.job51.Job51.isDirtyJobArea(resolvedArea)) {
            var parsed = com.zeqi.worker.job51.Job51.parseDetailMsgMeta(resolvedArea);
            resolvedArea = parsed.area();
            if (resolvedExp == null) resolvedExp = parsed.experience();
            if (resolvedEdu == null) resolvedEdu = parsed.degree();
        }
        if (existing != null && com.zeqi.worker.job51.Job51.isDirtyJobArea(existing.getJobArea())) {
            var existingParsed = com.zeqi.worker.job51.Job51.parseDetailMsgMeta(existing.getJobArea());
            if (resolvedArea == null) resolvedArea = existingParsed.area();
            if (resolvedExp == null) resolvedExp = existingParsed.experience();
            if (resolvedEdu == null) resolvedEdu = existingParsed.degree();
        }

        boolean hasDetailPayload = false;
        boolean clearAreaToNull = false;
        boolean clearDistrictToNull = false;
        boolean clearLabelsToNull = false;
        if (nonBlank(jobDescription)) { upd.setJobDescription(jobDescription.trim()); hasDetailPayload = true; }
        if (nonBlank(companyAddress)) { upd.setCompanyAddress(companyAddress.trim()); hasDetailPayload = true; }
        if (nonBlank(introduce)) { upd.setIntroduce(introduce.trim()); hasDetailPayload = true; }
        String effectiveExpForLabels = nonBlank(resolvedExp) ? resolvedExp : (existing != null ? existing.getJobExpReq() : null);
        String effectiveEduForLabels = nonBlank(resolvedEdu) ? resolvedEdu : (existing != null ? existing.getJobEduReq() : null);
        if (nonBlank(jobLabels)) {
            String merged = JobLabels.mergeJson(existing != null ? existing.getJobLabels() : null, jobLabels);
            merged = com.zeqi.worker.job51.Job51.stripRedundantMetaLabelsJson(merged, effectiveExpForLabels, effectiveEduForLabels);
            if (nonBlank(merged)) {
                upd.setJobLabels(merged);
                hasDetailPayload = true;
            } else if (existing != null && nonBlank(existing.getJobLabels())) {
                clearLabelsToNull = true;
                hasDetailPayload = true;
            }
        } else if (existing != null && nonBlank(existing.getJobLabels())
                && com.zeqi.worker.job51.Job51.mayContainRedundantMetaLabel(existing.getJobLabels(), effectiveExpForLabels, effectiveEduForLabels)) {
            String cleaned = com.zeqi.worker.job51.Job51.stripRedundantMetaLabelsJson(
                    existing.getJobLabels(), effectiveExpForLabels, effectiveEduForLabels);
            if (!Objects.equals(cleaned, existing.getJobLabels())) {
                if (nonBlank(cleaned)) upd.setJobLabels(cleaned);
                else clearLabelsToNull = true;
            }
        }
        if (existing != null) {
            applyBetterJobLink(existing, upd, jobLink);
            if (nonBlank(salaryText) && !nonBlank(existing.getJobSalaryText())) {
                upd.setJobSalaryText(salaryText.trim());
            }
            boolean existingAreaDirty = com.zeqi.worker.job51.Job51.isDirtyJobArea(existing.getJobArea());
            boolean existingDistDirty = com.zeqi.worker.job51.Job51.isDirtyBusinessDistrict(existing.getBusinessDistrict());
            String finalAreaForDist = existingAreaDirty ? resolvedArea : existing.getJobArea();
            if (nonBlank(resolvedArea) && (!nonBlank(existing.getJobArea()) || existingAreaDirty)) {
                upd.setJobArea(resolvedArea);
                finalAreaForDist = resolvedArea;
            } else if (existingAreaDirty && !nonBlank(resolvedArea)) {
                clearAreaToNull = true;
                finalAreaForDist = null;
            }
            String derivedDist = nonBlank(finalAreaForDist)
                    ? com.zeqi.worker.job51.Job51.extractDistrictFromArea(finalAreaForDist)
                    : null;
            if (nonBlank(derivedDist) && (!nonBlank(existing.getBusinessDistrict()) || existingAreaDirty || existingDistDirty)) {
                upd.setBusinessDistrict(derivedDist);
            } else if (existingDistDirty) {
                clearDistrictToNull = true;
            }
            if (nonBlank(resolvedExp) && !nonBlank(existing.getJobExpReq())) {
                upd.setJobExpReq(resolvedExp);
            }
            if (nonBlank(resolvedEdu) && !nonBlank(existing.getJobEduReq())) {
                upd.setJobEduReq(resolvedEdu);
            }
            if (nonBlank(hrName) && !nonBlank(existing.getHrName())) upd.setHrName(hrName.trim());
            if (nonBlank(hrTitle) && !nonBlank(existing.getHrTitle())) upd.setHrTitle(hrTitle.trim());
            if (nonBlank(hrActiveStatus)) {
                upd.setHrActiveStatus(hrActiveStatus.trim());
                upd.setHrStatusObservedAt(now);
            }
        } else {
            String normalizedLink = com.zeqi.worker.job51.Job51.normalizeJobLink(jobLink, jobId);
            if (nonBlank(normalizedLink)) upd.setJobLink(normalizedLink);
        }
        upd.setLastDetailFetchedAt(now);
        if (hasDetailPayload) {
            upd.setLastVerifiedActiveAt(now);
            if (existing != null && BossService.OBS_UNSEEN_RECENTLY.equalsIgnoreCase(existing.getObservationStatus())) {
                upd.setObservationStatus(BossService.OBS_ACTIVE);
            }
        }
        // 详情补抓仅更新内容、规范链接与观测时间，严禁修改 update_time
        job51Mapper.updateById(upd);
        if (clearAreaToNull || clearDistrictToNull || clearLabelsToNull) {
            job51Mapper.update(null, new UpdateWrapper<Job51Entity>()
                    .eq("job_id", jobId)
                    .set(clearAreaToNull, "job_area", null)
                    .set(clearDistrictToNull, "business_district", null)
                    .set(clearLabelsToNull, "job_labels", null));
        }

        if (jobChangeLogService != null && existing != null && nonBlank(existing.getJobDescription()) && nonBlank(jobDescription)) {
            try {
                Job51Entity after = job51Mapper.selectById(jobId);
                if (after != null) {
                    var beforeView = Job51PlatformJobAdapter.toCanonical(existing).toScoringView();
                    var afterView = Job51PlatformJobAdapter.toCanonical(after).toScoringView();
                    jobChangeLogService.detectAndRecordChanges(ScoringModels.PLATFORM_JOB51, beforeView, afterView, now);
                }
            } catch (Exception ex) {
                log.debug("记录 51job 详情复扫 JD 异动失败: {}", ex.getMessage());
            }
        }
    }

    /** 仅当 incomingLink 规范化后归属同一岗位且优于库中现有链接时升级 job_link（严禁修改 update_time）。 */
    public boolean repairJobLinkIfBetter(Long jobId, String incomingLink) {
        if (job51Mapper == null || jobId == null) return false;
        Job51Entity existing = job51Mapper.selectById(jobId);
        if (existing == null) return false;
        Job51Entity upd = new Job51Entity();
        upd.setJobId(jobId);
        if (!applyBetterJobLink(existing, upd, incomingLink)) {
            return false;
        }
        job51Mapper.updateById(upd);
        return true;
    }

    /** 查询库内仍在招、缺 JD 正文且未在冷却期内的历史 51job 岗位，供扫描余量按预算稳健补抓。 */
    public List<Job51Entity> listActiveJobsMissingDetail(LocalDateTime cooldownCutoff, int limit) {
        if (job51Mapper == null || limit <= 0) return Collections.emptyList();
        int scanCap = Math.max(limit * 4, 120);
        QueryWrapper<Job51Entity> qw = new QueryWrapper<Job51Entity>()
                .and(w -> w.isNull("job_description").or().apply("TRIM(job_description) = ''"))
                .and(w -> w.isNull("user_ignored").or().eq("user_ignored", 0))
                .and(w -> w.isNull("user_archived").or().eq("user_archived", BossService.ARCHIVE_NONE))
                .and(w -> w.isNull("observation_status").or().notIn("observation_status",
                        BossService.OBS_CLOSED_CONFIRMED, BossService.OBS_STALE_ARCHIVED, BossService.OBS_IGNORED))
                .last("ORDER BY COALESCE(last_seen_at, first_seen_at, create_time) DESC LIMIT " + scanCap);
        List<Job51Entity> rows = job51Mapper.selectList(qw);
        if (rows == null || rows.isEmpty()) return Collections.emptyList();
        return rows.stream()
                .filter(j -> j != null && j.getJobId() != null)
                .filter(j -> cooldownCutoff == null
                        || j.getLastDetailFetchedAt() == null
                        || j.getLastDetailFetchedAt().isBefore(cooldownCutoff))
                .limit(limit)
                .toList();
    }

    private static boolean applyBetterJobLink(Job51Entity existing, Job51Entity update, String incomingLink) {
        if (existing == null || update == null || existing.getJobId() == null) return false;
        String normalized = com.zeqi.worker.job51.Job51.normalizeJobLink(incomingLink, existing.getJobId());
        if (nonBlank(normalized)
                && com.zeqi.worker.job51.Job51.isBetterJobLink(normalized, existing.getJobLink(), existing.getJobId())) {
            update.setJobLink(normalized);
            return true;
        }
        return false;
    }

    public void touchDetailAttempted(Long jobId) {
        if (jobId == null || job51Mapper == null) return;
        LocalDateTime now = LocalDateTime.now();
        Job51Entity upd = new Job51Entity();
        upd.setJobId(jobId);
        upd.setLastDetailFetchedAt(now);
        job51Mapper.updateById(upd);
    }

    public List<Job51Entity> listAllJob51Jobs() {
        if (job51Mapper == null) return Collections.emptyList();
        List<Job51Entity> rows = job51Mapper.selectList(null);
        return rows != null ? rows : Collections.emptyList();
    }

    public void insertJob51Job(Job51Entity entity) {
        if (job51Mapper == null || entity == null || entity.getJobId() == null) return;
        Long originalJobId = entity.getJobId();
        LocalDateTime now = LocalDateTime.now();
        String nowIso = now.toString();
        if (entity.getFirstSeenAt() == null) entity.setFirstSeenAt(now);
        if (entity.getLastSeenAt() == null) entity.setLastSeenAt(now);
        if (entity.getSeenCount() == null) entity.setSeenCount(1);
        if (entity.getUserIgnored() == null) entity.setUserIgnored(0);
        if (entity.getUserArchived() == null) entity.setUserArchived(0);
        if (entity.getIsBaseline() == null) entity.setIsBaseline(0);
        if (entity.getDelivered() == null) entity.setDelivered(0);
        if (entity.getDeliveredAtUnknown() == null) entity.setDeliveredAtUnknown(0);
        if (entity.getDeliveryStatus() == null || entity.getDeliveryStatus().isBlank()) {
            entity.setDeliveryStatus("未投递");
        }
        if (entity.getSourceType() == null || entity.getSourceType().isBlank()) {
            entity.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        }
        if (entity.getIsPlatformFavorite() == null) entity.setIsPlatformFavorite(0);
        entity.setJobLink(com.zeqi.worker.job51.Job51.normalizeJobLink(entity.getJobLink(), originalJobId));
        if (entity.getCreateTime() == null || entity.getCreateTime().isBlank()) entity.setCreateTime(nowIso);
        if (entity.getUpdateTime() == null || entity.getUpdateTime().isBlank()) entity.setUpdateTime(nowIso);
        job51Mapper.insert(entity);
        entity.setJobId(originalJobId);
    }

    /** 标记或取消 51job 平台收藏状态（绝不修改 update_time 与投递状态）。 */
    public void markJob51JobFavorite(Long jobId, boolean favorite) {
        if (job51Mapper == null || jobId == null) return;
        job51Mapper.update(null, new UpdateWrapper<Job51Entity>()
                .eq("job_id", jobId)
                .set("is_platform_favorite", favorite ? 1 : 0));
    }

    /** 标记 51job 收藏/同步岗位已在平台关闭停招（绝不修改 update_time 与投递状态）。 */
    public boolean markJob51JobClosedWithoutTouchingUpdatedAt(Long jobId) {
        if (job51Mapper == null || jobId == null) return false;
        return job51Mapper.update(null, new UpdateWrapper<Job51Entity>()
                .eq("job_id", jobId)
                .set("observation_status", BossService.OBS_CLOSED_CONFIRMED)
                .set("recruitment_status", "已关闭")
                .setSql("user_archived = CASE WHEN COALESCE(user_archived, 0) = 2 THEN 0 ELSE COALESCE(user_archived, 0) END")
                .setSql("closed_at = COALESCE(closed_at, {0})", LocalDateTime.now().toString())) > 0;
    }

    public void reopenJob51JobWithoutTouchingUpdatedAt(Long jobId) {
        if (job51Mapper == null || jobId == null) return;
        job51Mapper.update(null, new UpdateWrapper<Job51Entity>()
                .eq("job_id", jobId)
                .eq("observation_status", BossService.OBS_CLOSED_CONFIRMED)
                .set("observation_status", BossService.OBS_ACTIVE)
                .set("recruitment_status", "在招")
                .set("closed_at", null));
    }

    public void replaceExpectationSourceId(String derivedId, String platformId) {
        if (job51Mapper == null) return;
        job51Mapper.update(null, new UpdateWrapper<Job51Entity>()
                .eq("source_expect_id", derivedId).set("source_expect_id", platformId));
    }

    /** 迁移某条 51job 自选期望已采岗位的轨道归属（绝不修改 update_time）。 */
    public int reassignExpectationJobsTrack(String expectId, Long oldTrackId, Long newTrackId) {
        if (job51Mapper == null || expectId == null || expectId.isBlank() || newTrackId == null) return 0;
        String newJson = "[" + newTrackId + "]";
        UpdateWrapper<Job51Entity> uw = new UpdateWrapper<Job51Entity>()
                .eq("source_expect_id", expectId.trim())
                .set("track_ids_json", newJson);
        if (oldTrackId == null) {
            uw.and(w -> w.isNull("track_ids_json").or().eq("track_ids_json", "").or().eq("track_ids_json", "[]"));
        } else {
            String oldJson = "[" + oldTrackId + "]";
            uw.and(w -> w.isNull("track_ids_json").or().eq("track_ids_json", "")
                    .or().eq("track_ids_json", "[]").or().eq("track_ids_json", oldJson));
        }
        return job51Mapper.update(null, uw);
    }

    /** 仅当 51job 老岗缺失来源期望标签时补充记录（绝不覆盖 source_type，绝不修改 update_time）。 */
    public void backfillJob51JobSourceExpectIfMissing(Long jobId, String expectId, String expectLabel) {
        if (job51Mapper == null || jobId == null) return;
        Job51Entity existing = job51Mapper.selectById(jobId);
        if (existing == null) return;
        Job51Entity upd = new Job51Entity();
        upd.setJobId(jobId);
        boolean changed = false;
        if (nonBlank(expectId) && !nonBlank(existing.getSourceExpectId())) {
            upd.setSourceExpectId(expectId.trim());
            changed = true;
        }
        if (nonBlank(expectLabel) && !nonBlank(existing.getSourceExpectLabel())) {
            upd.setSourceExpectLabel(expectLabel.trim());
            changed = true;
        }
        if (changed) job51Mapper.updateById(upd);
    }

    /** 51job 收藏补抓缺失详情：只补齐空缺字段，绝不覆盖已有正文、绝不修改 update_time 与投递状态。 */
    public void fillMissingFavoriteJobDetail(Long jobId, PlatformCommFetcher.FetchedJobDetail detail) {
        if (job51Mapper == null || jobId == null || detail == null) return;
        Job51Entity existing = job51Mapper.selectById(jobId);
        if (existing == null) return;
        LocalDateTime now = LocalDateTime.now();
        Job51Entity upd = new Job51Entity();
        upd.setJobId(jobId);
        boolean changed = false;
        if (applyBetterJobLink(existing, upd, detail.jobUrl())) {
            changed = true;
        }
        if (nonBlank(detail.jobDescription()) && !nonBlank(existing.getJobDescription())) {
            upd.setJobDescription(detail.jobDescription().trim());
            upd.setLastDetailFetchedAt(now);
            changed = true;
        }
        if (nonBlank(detail.jobName()) && (!nonBlank(existing.getJobTitle()) || "51job收藏岗位".equals(existing.getJobTitle()))) {
            upd.setJobTitle(detail.jobName().trim());
            changed = true;
        }
        if (nonBlank(detail.companyName()) && (!nonBlank(existing.getCompName()) || "未知公司".equals(existing.getCompName()))) {
            upd.setCompName(detail.companyName().trim());
            changed = true;
        }
        String resolvedLoc = nonBlank(detail.location()) ? detail.location().trim() : null;
        String resolvedExp = nonBlank(detail.experience()) ? detail.experience().trim() : null;
        String resolvedEdu = nonBlank(detail.degree()) ? detail.degree().trim() : null;
        if (nonBlank(resolvedLoc) && com.zeqi.worker.job51.Job51.isDirtyJobArea(resolvedLoc)) {
            var parsed = com.zeqi.worker.job51.Job51.parseDetailMsgMeta(resolvedLoc);
            resolvedLoc = parsed.area();
            if (!nonBlank(resolvedExp)) resolvedExp = parsed.experience();
            if (!nonBlank(resolvedEdu)) resolvedEdu = parsed.degree();
        }
        if (nonBlank(detail.salary()) && !nonBlank(existing.getJobSalaryText())) { upd.setJobSalaryText(detail.salary().trim()); changed = true; }
        boolean existingAreaDirty = com.zeqi.worker.job51.Job51.isDirtyJobArea(existing.getJobArea());
        boolean existingDistDirty = com.zeqi.worker.job51.Job51.isDirtyBusinessDistrict(existing.getBusinessDistrict());
        boolean clearDistToNull = false;
        if (nonBlank(resolvedLoc) && (!nonBlank(existing.getJobArea()) || existingAreaDirty)) {
            upd.setJobArea(resolvedLoc);
            String derivedDist = com.zeqi.worker.job51.Job51.extractDistrictFromArea(resolvedLoc);
            if (nonBlank(derivedDist) && (!nonBlank(existing.getBusinessDistrict()) || existingAreaDirty || existingDistDirty)) {
                upd.setBusinessDistrict(derivedDist);
            } else if (existingDistDirty) {
                clearDistToNull = true;
            }
            changed = true;
        }
        if (nonBlank(resolvedExp) && !nonBlank(existing.getJobExpReq())) { upd.setJobExpReq(resolvedExp); changed = true; }
        if (nonBlank(resolvedEdu) && !nonBlank(existing.getJobEduReq())) { upd.setJobEduReq(resolvedEdu); changed = true; }
        if (nonBlank(detail.industry()) && !nonBlank(existing.getCompIndustry())) { upd.setCompIndustry(detail.industry().trim()); changed = true; }
        if (nonBlank(detail.companyScale()) && !nonBlank(existing.getCompScale())) { upd.setCompScale(detail.companyScale().trim()); changed = true; }
        if (nonBlank(detail.financingStage()) && !nonBlank(existing.getFinancingStage())) { upd.setFinancingStage(detail.financingStage().trim()); changed = true; }
        if (nonBlank(detail.companyAddress()) && !nonBlank(existing.getCompanyAddress())) { upd.setCompanyAddress(detail.companyAddress().trim()); changed = true; }
        if (nonBlank(detail.hrName()) && !nonBlank(existing.getHrName())) { upd.setHrName(detail.hrName().trim()); changed = true; }
        if (nonBlank(detail.hrPosition()) && !nonBlank(existing.getHrTitle())) { upd.setHrTitle(detail.hrPosition().trim()); changed = true; }
        if (nonBlank(detail.hrActiveStatus()) && !nonBlank(existing.getHrActiveStatus())) {
            upd.setHrActiveStatus(detail.hrActiveStatus().trim());
            if (existing.getHrStatusObservedAt() == null) upd.setHrStatusObservedAt(now);
            changed = true;
        }
        String effectiveExp = nonBlank(resolvedExp) ? resolvedExp : existing.getJobExpReq();
        String effectiveEdu = nonBlank(resolvedEdu) ? resolvedEdu : existing.getJobEduReq();
        if (nonBlank(detail.jobLabels()) && !nonBlank(existing.getJobLabels())) {
            String merged = JobLabels.mergeJson(existing.getJobLabels(), detail.jobLabels());
            merged = com.zeqi.worker.job51.Job51.stripRedundantMetaLabelsJson(merged, effectiveExp, effectiveEdu);
            if (nonBlank(merged)) {
                upd.setJobLabels(merged);
                changed = true;
            }
        }
        if (changed) job51Mapper.updateById(upd);
        if (clearDistToNull) {
            job51Mapper.update(null, new UpdateWrapper<Job51Entity>()
                    .eq("job_id", jobId)
                    .set("business_district", null));
        }
    }

    private static String mergeSearchKeywords(String existing, String keyword) {
        if (keyword == null || keyword.isBlank()) return existing;
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (existing != null && !existing.isBlank()) {
            for (String part : existing.split("[,，]")) {
                String clean = part.trim();
                if (!clean.isEmpty()) set.add(clean);
            }
        }
        set.add(keyword.trim());
        return String.join(",", set);
    }

    private static void sanitizeIncomingAreaAndMeta(Job51Entity incoming) {
        if (incoming == null) return;
        if (nonBlank(incoming.getJobArea()) && com.zeqi.worker.job51.Job51.isDirtyJobArea(incoming.getJobArea())) {
            var parsed = com.zeqi.worker.job51.Job51.parseDetailMsgMeta(incoming.getJobArea());
            incoming.setJobArea(parsed.area());
            if (nonBlank(parsed.experience()) && !nonBlank(incoming.getJobExpReq())) {
                incoming.setJobExpReq(parsed.experience());
            }
            if (nonBlank(parsed.degree()) && !nonBlank(incoming.getJobEduReq())) {
                incoming.setJobEduReq(parsed.degree());
            }
        }
        if (com.zeqi.worker.job51.Job51.isDirtyBusinessDistrict(incoming.getBusinessDistrict())) {
            incoming.setBusinessDistrict(nonBlank(incoming.getJobArea())
                    ? com.zeqi.worker.job51.Job51.extractDistrictFromArea(incoming.getJobArea())
                    : null);
        } else if (!nonBlank(incoming.getBusinessDistrict()) && nonBlank(incoming.getJobArea())) {
            incoming.setBusinessDistrict(com.zeqi.worker.job51.Job51.extractDistrictFromArea(incoming.getJobArea()));
        }
        if (nonBlank(incoming.getJobLabels())) {
            incoming.setJobLabels(com.zeqi.worker.job51.Job51.stripRedundantMetaLabelsJson(
                    incoming.getJobLabels(), incoming.getJobExpReq(), incoming.getJobEduReq()));
        }
    }

    private static boolean nonBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    /** 批量插入（兼容旧调用），默认 delivered=0 */
    public void batchInsertIfNotExists(List<Job51Entity> entities) {
        if (entities == null || entities.isEmpty()) return;
        for (Job51Entity e : entities) {
            if (e != null && e.getJobId() != null) {
                upsertObservedJob(e, null, false);
            }
        }
    }

    /** 解析 51job 搜索接口返回 JSON，并批量保存（兼容旧调用） */
    public void parseAndPersistJob51SearchJson(String json) {
        List<Job51Entity> entities = Job51.parseSearchApiJson(json);
        if (!entities.isEmpty()) {
            batchInsertIfNotExists(entities);
        }
    }

    // ==================== 投递状态写回 ====================

    /** 将指定 jobId 标记为今日已投递（写 delivered_at 并清 delivered_at_unknown） */
    public void markDelivered(Long jobId) {
        if (jobId == null) return;
        try {
            if (job51Mapper != null) {
                Job51Entity existing = job51Mapper.selectById(jobId);
                if (existing != null) {
                    LocalDateTime now = LocalDateTime.now();
                    Job51Entity update = new Job51Entity();
                    update.setJobId(jobId);
                    update.setDelivered(1);
                    update.setDeliveryStatus("已投递");
                    update.setDeliveredAt(now);
                    update.setDeliveredAtUnknown(0);
                    update.setCreateTime(existing.getCreateTime());
                    update.setUpdateTime(now.toString());
                    job51Mapper.updateById(update);
                    return;
                }
            }
            if (dataSource != null) {
                try (Connection conn = dataSource.getConnection();
                     PreparedStatement ps = conn.prepareStatement(
                             "UPDATE job51_data SET delivered=1, delivery_status='已投递', delivered_at=?, delivered_at_unknown=0, update_time=? WHERE job_id=?")) {
                    String nowIso = LocalDateTime.now().toString();
                    ps.setString(1, nowIso);
                    ps.setString(2, nowIso);
                    ps.setLong(3, jobId);
                    ps.executeUpdate();
                }
            }
        } catch (Exception e) {
            log.warn("标记 51job 已投递失败 job_id={}: {}", jobId, e.getMessage());
        }
    }

    /**
     * 同步官网已处于「已申请/已投递」的历史状态：不写入今天 delivered_at，并标记 delivered_at_unknown=1，
     * 避免重启迁移误用 update_time 回填为今天新投递占用日额度。
     */
    public void syncAlreadyDelivered(Long jobId) {
        if (jobId == null) return;
        try {
            if (job51Mapper != null) {
                Job51Entity existing = job51Mapper.selectById(jobId);
                if (existing != null) {
                    Job51Entity update = new Job51Entity();
                    update.setJobId(jobId);
                    update.setDelivered(1);
                    update.setDeliveryStatus("已投递");
                    if (existing.getDeliveredAt() == null) {
                        update.setDeliveredAtUnknown(1);
                    }
                    update.setCreateTime(existing.getCreateTime());
                    job51Mapper.updateById(update);
                }
            }
        } catch (Exception e) {
            log.warn("同步 51job 历史已投递状态失败 job_id={}: {}", jobId, e.getMessage());
        }
    }

    /** 批量标记为已投递 */
    public void markDeliveredBatch(Collection<Long> jobIds) {
        if (jobIds == null || jobIds.isEmpty()) return;
        for (Long id : jobIds) {
            markDelivered(id);
        }
    }

    // ==================== 投递分析与列表（保留兼容旧接口） ====================

    public static class SalaryInfo {
        public Integer minK;
        public Integer maxK;
        public Integer months;
        public Double medianK;
        public Long annualTotal;
    }

    /** 统一复用 P5 多平台薪资解析器 */
    public static SalaryInfo parseSalary(String salaryText) {
        BossService.SalaryInfo unified = BossService.parseSalary(salaryText);
        if (unified == null) return null;
        SalaryInfo info = new SalaryInfo();
        info.minK = unified.minK;
        info.maxK = unified.maxK;
        info.months = unified.months;
        info.medianK = unified.medianK;
        info.annualTotal = unified.annualTotal;
        return info;
    }

    public static class NameValue { public String name; public long value; public NameValue() {} public NameValue(String name, long value) { this.name = name; this.value = value; } }
    public static class BucketValue { public String bucket; public long value; public BucketValue() {} public BucketValue(String bucket, long value) { this.bucket = bucket; this.value = value; } }
    public static class Charts {
        public List<NameValue> byStatus;
        public List<NameValue> byCity;
        public List<NameValue> byIndustry;
        public List<NameValue> byCompany;
        public List<NameValue> byExperience;
        public List<NameValue> byDegree;
        public List<BucketValue> salaryBuckets;
        public List<NameValue> dailyTrend;
    }
    public static class Kpi { public long total; public long delivered; public long pending; public long filtered; public long failed; public Double avgMonthlyK; }
    public static class StatsResponse { public Kpi kpi; public Charts charts; }

    public static class Job51Row {
        public Long jobId;
        public String companyName;
        public String jobName;
        public String salary;
        public String location;
        public String experience;
        public String degree;
        public String hrName;
        public String deliveryStatus;
        public String jobUrl;
        public String publishTime;
        public String createdAt;
        public String industry;
        public String companyScale;
    }
    public static class PagedResult51 {
        public List<Job51Row> items;
        public long total;
        public int page;
        public int size;
    }

    public StatsResponse getJob51Stats(
            List<String> statuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword
    ) {
        StatsResponse resp = new StatsResponse();
        resp.kpi = new Kpi();
        Charts charts = new Charts();
        charts.byStatus = new ArrayList<>();
        charts.byCity = new ArrayList<>();
        charts.byIndustry = new ArrayList<>();
        charts.byCompany = new ArrayList<>();
        charts.byExperience = new ArrayList<>();
        charts.byDegree = new ArrayList<>();
        charts.salaryBuckets = new ArrayList<>();
        charts.dailyTrend = new ArrayList<>();

        try {
            QueryWrapper<Job51Entity> wrapper = new QueryWrapper<>();
            if (statuses != null && !statuses.isEmpty()) {
                List<Integer> deliveredVals = new ArrayList<>();
                if (statuses.contains("已投递")) deliveredVals.add(1);
                if (statuses.contains("未投递")) deliveredVals.add(0);
                if (!deliveredVals.isEmpty()) wrapper.in("delivered", deliveredVals);
            }
            if (location != null && !location.trim().isEmpty()) wrapper.eq("job_area", location.trim());
            if (experience != null && !experience.trim().isEmpty()) wrapper.eq("job_exp_req", experience.trim());
            if (degree != null && !degree.trim().isEmpty()) wrapper.eq("job_edu_req", degree.trim());
            if (keyword != null && !keyword.trim().isEmpty()) {
                String kw = keyword.trim();
                wrapper.and(w -> w.like("comp_name", kw).or().like("job_title", kw).or().like("hr_name", kw));
            }
            wrapper.orderByDesc("update_time");

            List<Job51Entity> all = job51Mapper.selectList(wrapper);
            List<Job51Entity> filtered = new ArrayList<>();
            double sumMedian = 0.0; long countMedian = 0;
            List<Double> medians = new ArrayList<>();
            for (Job51Entity e : all) {
                SalaryInfo info = parseSalary(e.getJobSalaryText());
                boolean passSalary;
                if (minK == null && maxK == null) passSalary = true;
                else {
                    if (info == null || info.medianK == null) passSalary = false;
                    else {
                        boolean ok = true;
                        if (minK != null) ok &= (info.medianK >= minK);
                        if (maxK != null) ok &= (info.medianK <= maxK);
                        passSalary = ok;
                    }
                }
                if (passSalary) {
                    filtered.add(e);
                    if (info != null && info.medianK != null) { sumMedian += info.medianK; countMedian++; medians.add(info.medianK); }
                }
            }

            resp.kpi.total = filtered.size();
            resp.kpi.delivered = filtered.stream().filter(e -> Integer.valueOf(1).equals(e.getDelivered()) || "已投递".equals(e.getDeliveryStatus())).count();
            resp.kpi.pending = resp.kpi.total - resp.kpi.delivered;
            resp.kpi.filtered = 0;
            resp.kpi.failed = 0;
            resp.kpi.avgMonthlyK = countMedian > 0 ? Math.round((sumMedian / countMedian) * 100.0) / 100.0 : null;

            Map<String, Long> byStatus = filtered.stream()
                    .collect(Collectors.groupingBy(e -> (Integer.valueOf(1).equals(e.getDelivered()) || "已投递".equals(e.getDeliveryStatus())) ? "已投递" : "未投递", Collectors.counting()));
            byStatus.forEach((k, v) -> charts.byStatus.add(new NameValue(nullSafe(k), v)));

            filtered.stream().collect(Collectors.groupingBy(e -> nullSafe(e.getJobArea()), Collectors.counting()))
                    .entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(10)
                    .forEach(en -> charts.byCity.add(new NameValue(en.getKey(), en.getValue())));

            filtered.stream().collect(Collectors.groupingBy(e -> nullSafe(e.getCompIndustry()), Collectors.counting()))
                    .entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(10)
                    .forEach(en -> charts.byIndustry.add(new NameValue(en.getKey(), en.getValue())));

            filtered.stream().collect(Collectors.groupingBy(e -> nullSafe(e.getCompName()), Collectors.counting()))
                    .entrySet().stream().sorted((a, b) -> Long.compare(b.getValue(), a.getValue())).limit(10)
                    .forEach(en -> charts.byCompany.add(new NameValue(en.getKey(), en.getValue())));

            filtered.stream().collect(Collectors.groupingBy(e -> nullSafe(e.getJobExpReq()), Collectors.counting()))
                    .forEach((k, v) -> charts.byExperience.add(new NameValue(k, v)));

            filtered.stream().collect(Collectors.groupingBy(e -> nullSafe(e.getJobEduReq()), Collectors.counting()))
                    .forEach((k, v) -> charts.byDegree.add(new NameValue(k, v)));

            filtered.stream().collect(Collectors.groupingBy(e -> {
                String t = e.getCreateTime();
                if (t == null || t.length() < 10) return "未知";
                return t.substring(0, 10);
            }, Collectors.counting()))
                    .entrySet().stream().sorted(Map.Entry.comparingByKey())
                    .forEach(en -> charts.dailyTrend.add(new NameValue(en.getKey(), en.getValue())));

            long b0_10 = 0, b10_15 = 0, b15_20 = 0, b20_top = 0, b_ge_top = 0;
            double maxMedian = 0.0;
            for (double m : medians) { if (m > maxMedian) maxMedian = m; }
            int topEdge = (int) Math.ceil(maxMedian / 5.0) * 5;
            if (topEdge <= 20) topEdge = 25;
            for (double m : medians) {
                if (m < 10) b0_10++;
                else if (m < 15) b10_15++;
                else if (m < 20) b15_20++;
                else if (m < topEdge) b20_top++;
                else b_ge_top++;
            }
            charts.salaryBuckets.add(new BucketValue("0-10K", b0_10));
            charts.salaryBuckets.add(new BucketValue("10-15K", b10_15));
            charts.salaryBuckets.add(new BucketValue("15-20K", b15_20));
            charts.salaryBuckets.add(new BucketValue("20-" + topEdge + "K", b20_top));
            charts.salaryBuckets.add(new BucketValue(">=" + topEdge + "K", b_ge_top));

            resp.charts = charts;
            return resp;
        } catch (Exception e) {
            resp.charts = charts;
            return resp;
        }
    }

    public PagedResult51 listJob51(
            List<String> statuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            int page,
            int size
    ) {
        if (page <= 0) page = 1;
        if (size <= 0) size = 20;

        QueryWrapper<Job51Entity> wrapper = new QueryWrapper<>();
        if (statuses != null && !statuses.isEmpty()) {
            List<Integer> deliveredVals = new ArrayList<>();
            if (statuses.contains("已投递")) deliveredVals.add(1);
            if (statuses.contains("未投递")) deliveredVals.add(0);
            if (!deliveredVals.isEmpty()) wrapper.in("delivered", deliveredVals);
        }
        if (location != null && !location.trim().isEmpty()) wrapper.eq("job_area", location.trim());
        if (experience != null && !experience.trim().isEmpty()) wrapper.eq("job_exp_req", experience.trim());
        if (degree != null && !degree.trim().isEmpty()) wrapper.eq("job_edu_req", degree.trim());
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            wrapper.and(w -> w.like("comp_name", kw).or().like("job_title", kw).or().like("hr_name", kw));
        }
        wrapper.orderByDesc("update_time");

        List<Job51Entity> all = job51Mapper.selectList(wrapper);
        List<Job51Entity> filtered = new ArrayList<>();
        for (Job51Entity e : all) {
            if (minK == null && maxK == null) {
                filtered.add(e);
            } else {
                SalaryInfo info = parseSalary(e.getJobSalaryText());
                if (info == null || info.medianK == null) continue;
                boolean ok = true;
                if (minK != null) ok &= (info.medianK >= minK);
                if (maxK != null) ok &= (info.medianK <= maxK);
                if (ok) filtered.add(e);
            }
        }

        int total = filtered.size();
        int from = Math.max(0, (page - 1) * size);
        int to = Math.min(total, from + size);
        List<Job51Entity> pageItems = from >= to ? Collections.emptyList() : filtered.subList(from, to);

        List<Job51Row> rows = new ArrayList<>();
        for (Job51Entity e : pageItems) {
            Job51Row r = new Job51Row();
            r.jobId = e.getJobId();
            r.companyName = e.getCompName();
            r.jobName = e.getJobTitle();
            r.salary = e.getJobSalaryText();
            r.location = e.getJobArea();
            r.experience = e.getJobExpReq();
            r.degree = e.getJobEduReq();
            r.hrName = e.getHrName();
            r.deliveryStatus = (Integer.valueOf(1).equals(e.getDelivered()) || "已投递".equals(e.getDeliveryStatus())) ? "已投递" : "未投递";
            r.jobUrl = e.getJobLink();
            r.publishTime = e.getJobPublishTime();
            r.createdAt = e.getCreateTime();
            r.industry = e.getCompIndustry();
            r.companyScale = e.getCompScale();
            rows.add(r);
        }

        PagedResult51 result = new PagedResult51();
        result.items = rows;
        result.total = total;
        result.page = page;
        result.size = size;
        return result;
    }

    private String nullSafe(String s) { return (s == null || s.isEmpty()) ? "未知" : s; }

    static LocalDateTime parseLegacyDateTime(String raw) {
        if (raw == null || raw.isBlank()) return null;
        String t = raw.trim();
        try {
            return LocalDateTime.parse(t);
        } catch (Exception ignored) {}
        try {
            return LocalDateTime.parse(t.replace(' ', 'T'));
        } catch (Exception ignored) {}
        try {
            if (t.length() >= 10) {
                return LocalDate.parse(t.substring(0, 10)).atStartOfDay();
            }
        } catch (Exception ignored) {}
        return null;
    }

    public Map<String, Object> reloadJob51Data() {
        Map<String, Object> resp = new HashMap<>();
        Connection conn = null;
        try {
            conn = dataSource.getConnection();
            try (Statement st = conn.createStatement()) {
                try { st.execute("PRAGMA wal_checkpoint(TRUNCATE)"); } catch (Exception ignore) {}
                try { st.execute("VACUUM"); } catch (Exception ignore) {}
            }
            long total = scalarCount(conn, "SELECT COUNT(*) FROM job51_data");
            resp.put("success", true);
            resp.put("message", "刷新完成");
            resp.put("total", total);
        } catch (Exception e) {
            resp.put("success", false);
            resp.put("message", "刷新失败: " + e.getMessage());
        } finally {
            try { if (conn != null) conn.close(); } catch (Exception ignore) {}
        }
        return resp;
    }

    private long scalarCount(Connection conn, String sql) {
        try (Statement st = conn.createStatement(); var rs = st.executeQuery(sql)) {
            if (rs.next()) return rs.getLong(1);
        } catch (Exception ignore) {}
        return 0L;
    }
    /** 任务中心只更新巡检三项。禁止读出整份平台设置再覆盖同期修改的简历、筛选或自动联系选项。 */
    public void updateMonitorPlan(Integer enabled, Integer minutes, String hours) {
        var existing = getFirstConfig();
        if (existing == null) {
            var first = new Job51ConfigEntity();
            first.setMonitorEnabled(enabled);
            first.setMonitorIntervalMinutes(minutes);
            first.setMonitorActiveHours(hours);
            saveOrUpdateFirstSelective(first);
            return;
        }
        var patch = new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<Job51ConfigEntity>()
                .eq("id", existing.getId())
                .set(enabled != null, "monitor_enabled", enabled)
                .set(minutes != null, "monitor_interval_minutes", minutes)
                .set(hours != null, "monitor_active_hours", hours);
        if (job51ConfigMapper.update(null, patch) != 1) throw new IllegalStateException("巡检计划已变化，请刷新后重试");
    }
}
