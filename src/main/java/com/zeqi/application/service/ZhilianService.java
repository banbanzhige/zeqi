package com.zeqi.application.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.zeqi.application.entity.ZhilianConfigEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.entity.ZhilianOptionEntity;
import com.zeqi.application.mapper.ZhilianConfigMapper;
import com.zeqi.application.mapper.ZhilianJobDataMapper;
import com.zeqi.application.mapper.ZhilianOptionMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.PlatformCommFetcher;
import com.zeqi.application.util.JobLabels;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import com.zeqi.worker.zhilian.ZhilianConfig;
import jakarta.annotation.PostConstruct;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.BeanUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;
import java.util.stream.Collectors;

@Service
@Slf4j
@RequiredArgsConstructor
public class ZhilianService {
    private final ZhilianConfigMapper zhilianConfigMapper;
    private final ZhilianOptionMapper zhilianOptionMapper;
    private final ZhilianJobDataMapper zhilianJobDataMapper;
    private final DataSource dataSource;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    public record UpsertObservationResult(
            ZhilianJobDataEntity entity,
            boolean isNew,
            boolean salaryChanged,
            String previousSalary
    ) {}

    public static boolean isMaskedSalary(String salary) {
        return salary != null && (salary.contains("**") || salary.contains("登录"));
    }

    /** 获取第一条配置（通常只有一条） */
    public ZhilianConfigEntity getFirstConfig() {
        QueryWrapper<ZhilianConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.last("LIMIT 1");
        return zhilianConfigMapper.selectOne(wrapper);
    }

    /** 从专表构建 ZhilianConfig */
    public ZhilianConfig loadZhilianConfig() {
        ZhilianConfigEntity entity = getFirstConfig();
        ZhilianConfig config = new ZhilianConfig();
        if (entity == null) {
            log.warn("zhilian_config 表为空，使用默认安全纯采集配置");
            config.setKeywords(new ArrayList<>());
            config.setCityCode("0");
            config.setSalary("0");
            config.setAutoDeliver(Boolean.FALSE);
            config.setMonitorEnabled(Boolean.FALSE);
            return config;
        }

        // 关键词解析：支持逗号或括号列表
        config.setKeywords(com.zeqi.application.scoring.service.PreferenceProfileService
                .splitAndCleanTagList(parseListString(entity.getKeywords())));

        // 城市：中文名映射到代码；缺省、“不限”或“全国”映射为 0
        String city = safeTrim(entity.getCityCode());
        if (city == null || city.isEmpty() || "不限".equals(city) || "全国".equals(city)) {
            config.setCityCode("0");
        } else if (city.chars().allMatch(Character::isDigit)) {
            config.setCityCode(city);
        } else {
            String code = getCodeByTypeAndName("city", city);
            if (code == null) {
                log.warn("智联配置中的城市 {} 未在 zhilian_option 表中找到，回退为 0", city);
                config.setCityCode("0");
            } else {
                config.setCityCode(code);
            }
        }

        // 薪资：缺省或“不限”映射为 0，其它保持原值
        String salary = safeTrim(entity.getSalary());
        if (salary == null || salary.isEmpty() || "不限".equals(salary)) {
            config.setSalary("0");
        } else {
            config.setSalary(salary);
        }

        // Phase 5：默认纯采集模式（auto_deliver == 1 才允许自动投递）
        config.setAutoDeliver(Integer.valueOf(1).equals(entity.getAutoDeliver()));
        config.setMonitorEnabled(Integer.valueOf(1).equals(entity.getMonitorEnabled()));
        config.setMonitorIntervalMinutes(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorIntervalMinutes(entity.getMonitorIntervalMinutes()));
        config.setMonitorActiveHours(nonBlankOr(entity.getMonitorActiveHours(), ZhilianConfig.DEFAULT_MONITOR_ACTIVE_HOURS));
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

    public List<String> parseListString(String raw) {
        if (raw == null || raw.trim().isEmpty()) return new ArrayList<>();
        String s = raw.trim().replace('，', ',');
        if (s.startsWith("[") && s.endsWith("]")) s = s.substring(1, s.length() - 1);
        if (s.trim().isEmpty()) return new ArrayList<>();
        return Arrays.stream(s.split(","))
                .map(String::trim)
                .map(this::stripWrapperQuotes)
                .filter(str -> !str.isEmpty())
                .collect(Collectors.toList());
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

    private static int positiveOr(Integer v, int fallback, int min) {
        if (v == null || v < min) return fallback;
        return v;
    }

    private static int nonNegativeOr(Integer v, int fallback) {
        if (v == null || v < 0) return fallback;
        return v;
    }

    private static String nonBlankOr(String v, String fallback) {
        return (v == null || v.trim().isEmpty()) ? fallback : v.trim();
    }

    private String safeTrim(String s) {
        return s == null ? null : s.trim();
    }

    private String stripWrapperQuotes(String value) {
        if (value == null || value.length() < 2) return value;
        char first = value.charAt(0);
        char last = value.charAt(value.length() - 1);
        if ((first == '"' && last == '"') || (first == '\'' && last == '\'')) {
            return value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    /**
     * 选择性更新：若传入 ID 则按 ID 更新；否则更新第一条记录（不存在则插入）
     */
    public ZhilianConfigEntity updateConfig(ZhilianConfigEntity config) {
        if (config == null) return null;
        if (config.getId() != null) {
            boolean readsStoredDaily = config.getMonitorDailyDetailLimit() == null
                    && (config.getMonitorDetailClickLimit() != null || config.getFullDetailClickLimit() != null);
            ZhilianConfigEntity existing = readsStoredDaily ? zhilianConfigMapper.selectById(config.getId()) : null;
            updateConfigPatch(config, existing, LocalDateTime.now());
            return zhilianConfigMapper.selectById(config.getId());
        }
        return saveOrUpdateFirstSelective(config);
    }

    /**
     * 保存或选择性更新第一条记录（仅覆盖非空字段，新建时默认安全纯采集配置，统一强制硬上限裁剪）
     */
    public ZhilianConfigEntity saveOrUpdateFirstSelective(ZhilianConfigEntity incoming) {
        ZhilianConfigEntity first = getFirstConfig();
        LocalDateTime now = LocalDateTime.now();
        if (first == null) {
            ZhilianConfigEntity toInsert = new ZhilianConfigEntity();
            toInsert.setKeywords(incoming.getKeywords());
            toInsert.setCityCode(incoming.getCityCode());
            toInsert.setSalary(incoming.getSalary());
            toInsert.setAutoDeliver(incoming.getAutoDeliver() != null ? incoming.getAutoDeliver() : 0);
            toInsert.setMonitorEnabled(incoming.getMonitorEnabled() != null ? incoming.getMonitorEnabled() : 0);
            toInsert.setMonitorIntervalMinutes(incoming.getMonitorIntervalMinutes());
            toInsert.setMonitorActiveHours(nonBlankOr(incoming.getMonitorActiveHours(), ZhilianConfig.DEFAULT_MONITOR_ACTIVE_HOURS));
            toInsert.setMonitorMaxScan(incoming.getMonitorMaxScan());
            toInsert.setFullMaxScan(incoming.getFullMaxScan());
            toInsert.setMonitorDetailClickLimit(incoming.getMonitorDetailClickLimit());
            toInsert.setFullDetailClickLimit(incoming.getFullDetailClickLimit());
            toInsert.setFullRefreshExisting(incoming.getFullRefreshExisting());
            toInsert.setMonitorDailyDetailLimit(incoming.getMonitorDailyDetailLimit());
            toInsert.setMonitorDetailCooldownHours(incoming.getMonitorDetailCooldownHours());
            toInsert.setMonitorRescanGrades(nonBlankOr(incoming.getMonitorRescanGrades(), "S,A"));
            toInsert.setDailyDeliverLimit(incoming.getDailyDeliverLimit());
            toInsert.setManualBatchDeliverLimit(incoming.getManualBatchDeliverLimit());
            toInsert.setEnableExpectFeed(incoming.getEnableExpectFeed());
            toInsert.setEnableKeywordSearch(incoming.getEnableKeywordSearch());
            toInsert.setPendingQueueLimit(incoming.getPendingQueueLimit());
            toInsert.setPendingQueueResumeLimit(incoming.getPendingQueueResumeLimit());
            sanitizeZhilianCollectionLimits(toInsert, null);
            toInsert.setCreatedAt(now);
            toInsert.setUpdatedAt(now);
            zhilianConfigMapper.insert(toInsert);
            return getFirstConfig();
        } else {
            ZhilianConfigEntity toUpdate = new ZhilianConfigEntity();
            BeanUtils.copyProperties(incoming, toUpdate, "id", "createdAt", "updatedAt");
            toUpdate.setId(first.getId());
            updateConfigPatch(toUpdate, first, now);
            return zhilianConfigMapper.selectById(first.getId());
        }
    }

    private void updateConfigPatch(ZhilianConfigEntity patch, ZhilianConfigEntity existing, LocalDateTime now) {
        sanitizeCollectionPatch(patch, existing);
        patch.setUpdatedAt(now);
        Integer daily = patch.getMonitorDailyDetailLimit();
        boolean clampMonitorInSql = daily != null && patch.getMonitorDetailClickLimit() == null;
        boolean clampFullInSql = daily != null && patch.getFullDetailClickLimit() == null;
        if (!clampMonitorInSql && !clampFullInSql) {
            zhilianConfigMapper.updateById(patch);
            return;
        }
        UpdateWrapper<ZhilianConfigEntity> update = new UpdateWrapper<ZhilianConfigEntity>().eq("id", patch.getId());
        if (clampMonitorInSql) {
            update.setSql("monitor_detail_click_limit = MIN(monitor_detail_click_limit, {0})",
                    CollectionLimitPolicy.clampMonitorDetailClickLimit(Integer.MAX_VALUE, true, daily));
        }
        if (clampFullInSql) {
            update.setSql("full_detail_click_limit = MIN(full_detail_click_limit, {0})",
                    CollectionLimitPolicy.clampFullDetailClickLimit(Integer.MAX_VALUE, true, daily));
        }
        zhilianConfigMapper.update(patch, update);
    }

    private static void sanitizeCollectionPatch(ZhilianConfigEntity patch, ZhilianConfigEntity existing) {
        if (patch.getMonitorIntervalMinutes() != null) {
            patch.setMonitorIntervalMinutes(CollectionLimitPolicy.clampMonitorIntervalMinutes(patch.getMonitorIntervalMinutes()));
        }
        if (patch.getMonitorMaxScan() != null) {
            patch.setMonitorMaxScan(CollectionLimitPolicy.clampMonitorMaxScan(patch.getMonitorMaxScan()));
        }
        if (patch.getFullMaxScan() != null) {
            patch.setFullMaxScan(CollectionLimitPolicy.clampFullMaxScan(patch.getFullMaxScan()));
        }
        if (patch.getMonitorDetailCooldownHours() != null) {
            patch.setMonitorDetailCooldownHours(CollectionLimitPolicy.clampDetailCooldownHours(patch.getMonitorDetailCooldownHours()));
        }
        if (patch.getDailyDeliverLimit() != null) {
            patch.setDailyDeliverLimit(CollectionLimitPolicy.clampDailyDeliverLimit(patch.getDailyDeliverLimit()));
        }
        if (patch.getManualBatchDeliverLimit() != null) {
            patch.setManualBatchDeliverLimit(CollectionLimitPolicy.clampManualBatchDeliverLimit(patch.getManualBatchDeliverLimit()));
        }
        if (patch.getFullRefreshExisting() != null) {
            patch.setFullRefreshExisting(CollectionLimitPolicy.normalizeBooleanFlag(patch.getFullRefreshExisting()));
        }
        if (patch.getEnableExpectFeed() != null) {
            patch.setEnableExpectFeed(CollectionLimitPolicy.normalizeBooleanFlag(patch.getEnableExpectFeed()));
        }
        if (patch.getEnableKeywordSearch() != null) {
            patch.setEnableKeywordSearch(CollectionLimitPolicy.normalizeBooleanFlag(patch.getEnableKeywordSearch()));
        }
        boolean updatesPendingLimit = patch.getPendingQueueLimit() != null;
        int safePendingLimit = CollectionLimitPolicy.clampPendingQueueLimit(
                updatesPendingLimit ? patch.getPendingQueueLimit()
                        : (existing != null ? existing.getPendingQueueLimit() : null));
        if (updatesPendingLimit) {
            patch.setPendingQueueLimit(safePendingLimit);
            Integer rawResume = patch.getPendingQueueResumeLimit() != null
                    ? patch.getPendingQueueResumeLimit()
                    : (existing != null ? existing.getPendingQueueResumeLimit() : null);
            patch.setPendingQueueResumeLimit(CollectionLimitPolicy.clampPendingQueueResumeLimit(rawResume, safePendingLimit));
        } else if (patch.getPendingQueueResumeLimit() != null) {
            patch.setPendingQueueResumeLimit(CollectionLimitPolicy.clampPendingQueueResumeLimit(
                    patch.getPendingQueueResumeLimit(), safePendingLimit));
        }

        boolean updatesDaily = patch.getMonitorDailyDetailLimit() != null;
        int safeDaily = CollectionLimitPolicy.clampDailyDetailLimit(updatesDaily ? patch.getMonitorDailyDetailLimit()
                : existing != null ? existing.getMonitorDailyDetailLimit() : null, true);
        if (updatesDaily) {
            patch.setMonitorDailyDetailLimit(safeDaily);
        }
        if (patch.getMonitorDetailClickLimit() != null) {
            patch.setMonitorDetailClickLimit(CollectionLimitPolicy.clampMonitorDetailClickLimit(
                    patch.getMonitorDetailClickLimit(), true, safeDaily));
        }
        if (patch.getFullDetailClickLimit() != null) {
            patch.setFullDetailClickLimit(CollectionLimitPolicy.clampFullDetailClickLimit(
                    patch.getFullDetailClickLimit(), true, safeDaily));
        }
    }

    public static void sanitizeZhilianCollectionLimits(ZhilianConfigEntity target, ZhilianConfigEntity fallback) {
        if (target == null) return;
        Integer rawInterval = target.getMonitorIntervalMinutes() != null
                ? target.getMonitorIntervalMinutes() : (fallback != null ? fallback.getMonitorIntervalMinutes() : null);
        Integer rawMaxScan = target.getMonitorMaxScan() != null
                ? target.getMonitorMaxScan() : (fallback != null ? fallback.getMonitorMaxScan() : null);
        Integer rawFullMaxScan = target.getFullMaxScan() != null
                ? target.getFullMaxScan() : (fallback != null ? fallback.getFullMaxScan() : null);
        Integer rawDaily = target.getMonitorDailyDetailLimit() != null
                ? target.getMonitorDailyDetailLimit() : (fallback != null ? fallback.getMonitorDailyDetailLimit() : null);
        Integer rawMonitorDetail = target.getMonitorDetailClickLimit() != null
                ? target.getMonitorDetailClickLimit() : (fallback != null ? fallback.getMonitorDetailClickLimit() : null);
        Integer rawFullDetail = target.getFullDetailClickLimit() != null
                ? target.getFullDetailClickLimit() : (fallback != null ? fallback.getFullDetailClickLimit() : null);
        Integer rawFullRefresh = target.getFullRefreshExisting() != null
                ? target.getFullRefreshExisting() : (fallback != null ? fallback.getFullRefreshExisting() : null);
        Integer rawCooldown = target.getMonitorDetailCooldownHours() != null
                ? target.getMonitorDetailCooldownHours() : (fallback != null ? fallback.getMonitorDetailCooldownHours() : null);
        Integer rawDailyDeliver = target.getDailyDeliverLimit() != null
                ? target.getDailyDeliverLimit() : (fallback != null ? fallback.getDailyDeliverLimit() : null);
        Integer rawManualBatchDeliver = target.getManualBatchDeliverLimit() != null
                ? target.getManualBatchDeliverLimit() : (fallback != null ? fallback.getManualBatchDeliverLimit() : null);
        Integer rawEnableExpect = target.getEnableExpectFeed() != null
                ? target.getEnableExpectFeed() : (fallback != null ? fallback.getEnableExpectFeed() : null);
        Integer rawEnableKeyword = target.getEnableKeywordSearch() != null
                ? target.getEnableKeywordSearch() : (fallback != null ? fallback.getEnableKeywordSearch() : null);
        Integer rawPendingLimit = target.getPendingQueueLimit() != null
                ? target.getPendingQueueLimit() : (fallback != null ? fallback.getPendingQueueLimit() : null);
        Integer rawPendingResume = target.getPendingQueueResumeLimit() != null
                ? target.getPendingQueueResumeLimit() : (fallback != null ? fallback.getPendingQueueResumeLimit() : null);

        int safeDaily = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(rawDaily, true);
        int safePendingLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(rawPendingLimit);
        int safePendingResume = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueResumeLimit(rawPendingResume, safePendingLimit);
        target.setMonitorIntervalMinutes(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorIntervalMinutes(rawInterval));
        target.setMonitorMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(rawMaxScan));
        target.setFullMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(rawFullMaxScan));
        target.setMonitorDailyDetailLimit(safeDaily);
        target.setMonitorDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                rawMonitorDetail, true, safeDaily));
        target.setFullDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                rawFullDetail, true, safeDaily));
        target.setFullRefreshExisting(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(rawFullRefresh));
        target.setMonitorDetailCooldownHours(com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(rawCooldown));
        target.setDailyDeliverLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDeliverLimit(rawDailyDeliver));
        target.setManualBatchDeliverLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampManualBatchDeliverLimit(rawManualBatchDeliver));
        target.setEnableExpectFeed(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(rawEnableExpect));
        target.setEnableKeywordSearch(rawEnableKeyword == null ? 1 : com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(rawEnableKeyword));
        target.setPendingQueueLimit(safePendingLimit);
        target.setPendingQueueResumeLimit(safePendingResume);
    }

    // ========== Option 辅助 ==========

    public List<ZhilianOptionEntity> getOptionsByType(String type) {
        return zhilianOptionMapper.selectList(
                new QueryWrapper<ZhilianOptionEntity>()
                        .eq("type", type)
                        .orderByAsc("sort_order")
        );
    }

    public ZhilianOptionEntity getOptionByTypeAndCode(String type, String code) {
        return zhilianOptionMapper.selectOne(
                new QueryWrapper<ZhilianOptionEntity>()
                        .eq("type", type)
                        .eq("code", code)
                        .last("LIMIT 1")
        );
    }

    public String getCodeByTypeAndName(String type, String name) {
        if (name == null || name.isBlank()) return null;
        String clean = name.trim();
        ZhilianOptionEntity e = zhilianOptionMapper.selectOne(
                new QueryWrapper<ZhilianOptionEntity>()
                        .eq("type", type)
                        .eq("name", clean)
                        .last("LIMIT 1")
        );
        if (e == null && clean.endsWith("市") && clean.length() > 1) {
            e = zhilianOptionMapper.selectOne(
                    new QueryWrapper<ZhilianOptionEntity>()
                            .eq("type", type)
                            .eq("name", clean.substring(0, clean.length() - 1))
                            .last("LIMIT 1")
            );
        }
        return e == null ? null : e.getCode();
    }

    public String getNameByTypeAndCode(String type, String code) {
        ZhilianOptionEntity e = getOptionByTypeAndCode(type, code);
        return e == null ? null : e.getName();
    }

    // ==================== 数据表初始化与数据操作 ====================

    @PostConstruct
    public void ensureZhilianDataTableExists() {
        String createSql = "CREATE TABLE IF NOT EXISTS zhilian_data (" +
                " id INTEGER PRIMARY KEY AUTOINCREMENT," +
                " job_id VARCHAR(64)," +
                " job_title VARCHAR(200)," +
                " job_link VARCHAR(300)," +
                " salary VARCHAR(100)," +
                " location VARCHAR(100)," +
                " experience VARCHAR(100)," +
                " degree VARCHAR(100)," +
                " company_name VARCHAR(200)," +
                " delivery_status VARCHAR(20) DEFAULT '未投递'," +
                " create_time DATETIME," +
                " update_time DATETIME" +
                ")";
        try (Connection conn = dataSource.getConnection(); Statement stmt = conn.createStatement()) {
            stmt.execute(createSql);
            log.info("确保 zhilian_data 表已存在");
        } catch (Exception e) {
            log.warn("创建 zhilian_data 表失败: {}", e.getMessage());
        }
    }

    public ZhilianJobDataEntity getZhilianJobById(Long id) {
        if (id == null) return null;
        return zhilianJobDataMapper.selectById(id);
    }

    public ZhilianJobDataEntity findByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return null;
        return zhilianJobDataMapper.selectOne(
                new QueryWrapper<ZhilianJobDataEntity>()
                        .eq("job_id", jobId.trim())
                        .last("LIMIT 1")
        );
    }

    public ZhilianJobDataEntity findByTitleAndCompany(String jobTitle, String companyName) {
        if (jobTitle == null || jobTitle.isBlank() || companyName == null || companyName.isBlank()) return null;
        return zhilianJobDataMapper.selectOne(
                new QueryWrapper<ZhilianJobDataEntity>()
                        .eq("job_title", jobTitle.trim())
                        .eq("company_name", companyName.trim())
                        .last("LIMIT 1")
        );
    }

    /**
     * 仅匹配同样缺失 job_id 的历史兜底记录（可选附带 location），绝不匹配或覆盖已拥有明确 job_id 的正式岗位。
     */
    public ZhilianJobDataEntity findUnkeyedByTitleCompanyAndLocation(String jobTitle, String companyName, String location) {
        if (jobTitle == null || jobTitle.isBlank() || companyName == null || companyName.isBlank()) return null;
        QueryWrapper<ZhilianJobDataEntity> qw = new QueryWrapper<ZhilianJobDataEntity>()
                .eq("job_title", jobTitle.trim())
                .eq("company_name", companyName.trim())
                .and(w -> w.isNull("job_id").or().eq("job_id", ""));
        if (location != null && !location.isBlank()) {
            qw.eq("location", location.trim());
        }
        qw.last("LIMIT 1");
        return zhilianJobDataMapper.selectOne(qw);
    }

    public boolean existsByJobId(String jobId) {
        return findByJobId(jobId) != null;
    }

    public boolean existsByTitleAndCompany(String jobTitle, String companyName) {
        return findByTitleAndCompany(jobTitle, companyName) != null;
    }

    public long countAllJobs() {
        Long c = zhilianJobDataMapper.selectCount(null);
        return c != null ? c : 0L;
    }

    public long countTodayDeliveredJobs() {
        return countDeliveredOn(LocalDate.now());
    }

    private long countDeliveredOn(LocalDate day) {
        if (zhilianJobDataMapper == null) return 0L;
        Long c = zhilianJobDataMapper.selectCount(
                new QueryWrapper<ZhilianJobDataEntity>()
                        .eq("delivery_status", "已投递")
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
        return PlatformAttemptBudget.count(dataSource, ScoringModels.PLATFORM_ZHILIAN,
                PlatformAttemptBudget.Kind.DELIVERY, today, () -> countDeliveredOn(today));
    }

    public boolean reserveDeliverAttempt(long limit) {
        LocalDate today = LocalDate.now();
        return PlatformAttemptBudget.reserve(dataSource, ScoringModels.PLATFORM_ZHILIAN,
                PlatformAttemptBudget.Kind.DELIVERY, today, limit, () -> countDeliveredOn(today));
    }

    public long countTodayDetailFetches() {
        LocalDate today = LocalDate.now();
        return PlatformAttemptBudget.count(dataSource, ScoringModels.PLATFORM_ZHILIAN,
                PlatformAttemptBudget.Kind.DETAIL, today, () -> countDetailRowsOn(today));
    }

    public boolean reserveDetailAttempt(int limit) {
        LocalDate today = LocalDate.now();
        return PlatformAttemptBudget.reserve(dataSource, ScoringModels.PLATFORM_ZHILIAN,
                PlatformAttemptBudget.Kind.DETAIL, today, limit, () -> countDetailRowsOn(today));
    }

    private long countDetailRowsOn(LocalDate day) {
        if (zhilianJobDataMapper == null) return 0L;
        Long c = zhilianJobDataMapper.selectCount(
                new QueryWrapper<ZhilianJobDataEntity>()
                        .apply("date(last_detail_fetched_at) = {0}", day.toString())
        );
        return c != null ? c : 0L;
    }

    public void insertJob(ZhilianJobDataEntity entity) {
        if (entity == null) return;
        LocalDateTime now = LocalDateTime.now();
        if (entity.getCreateTime() == null) entity.setCreateTime(now);
        entity.setUpdateTime(now);
        if (entity.getFirstSeenAt() == null) entity.setFirstSeenAt(now);
        if (entity.getLastSeenAt() == null) entity.setLastSeenAt(now);
        if (entity.getSeenCount() == null || entity.getSeenCount() < 1) entity.setSeenCount(1);
        if (entity.getObservationStatus() == null || entity.getObservationStatus().isBlank()) {
            entity.setObservationStatus("ACTIVE");
        }
        if (entity.getDeliveryStatus() == null || entity.getDeliveryStatus().isBlank()) {
            entity.setDeliveryStatus("未投递");
        }
        zhilianJobDataMapper.insert(entity);
    }

    /**
     * 观测生命周期 Upsert：新岗入库并记录 first_seen_at/seen_count=1；老岗零重复刷新 last_seen_at/seen_count+1、补全缺失字段并记录薪资异动。
     */
    public UpsertObservationResult upsertObservedJob(ZhilianJobDataEntity incoming, String sourceKeyword, boolean markBaseline) {
        // 收藏列表对账也持有此锁，按岗位键的查询和插入必须在同一临界区。
        ScoringWriteLock.LOCK.lock();
        try {
            return upsertObservedJobLocked(incoming, sourceKeyword, markBaseline);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    private UpsertObservationResult upsertObservedJobLocked(ZhilianJobDataEntity incoming, String sourceKeyword, boolean markBaseline) {
        if (incoming == null) return null;
        String jid = safeTrim(incoming.getJobId());
        String title = safeTrim(incoming.getJobTitle());
        String company = safeTrim(incoming.getCompanyName());
        if ((jid == null || jid.isEmpty()) && (title == null || title.isEmpty())) {
            return null;
        }
        String salary = safeTrim(incoming.getSalary());
        String newSalary = isMaskedSalary(salary) ? null : salary;
        LocalDateTime now = LocalDateTime.now();

        ZhilianJobDataEntity existing = null;
        if (jid != null && !jid.isEmpty()) {
            // 有明确 jobId 时仅按 job_id 精确匹配，严禁回退到 (title, company) 导致同公司同名不同岗被误合并
            existing = findByJobId(jid);
        } else if (title != null && !title.isEmpty() && company != null && !company.isEmpty()) {
            // 缺 jobId 卡片只允许匹配同样缺 job_id（且地点一致）的记录，绝不污染已有明确 job_id 的正式岗位
            existing = findUnkeyedByTitleCompanyAndLocation(title, company, safeTrim(incoming.getLocation()));
        }

        if (existing == null) {
            incoming.setJobId(jid);
            incoming.setJobTitle(title);
            incoming.setCompanyName(company);
            incoming.setSalary(newSalary);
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
            if (sourceKeyword != null && !sourceKeyword.isBlank()) {
                incoming.setSearchKeywords(mergeSearchKeywords(null, sourceKeyword));
            }
            // 注意：列表摘要入库不写入 last_detail_fetched_at，避免列表 JSON 摘要误占「每日详情页点击额度」
            if (nonBlank(incoming.getHrActiveStatus()) && incoming.getHrStatusObservedAt() == null) {
                incoming.setHrStatusObservedAt(now);
            }
            if (incoming.getLongitude() != null && incoming.getLatitude() != null && !nonBlank(incoming.getGeoSource())) {
                incoming.setGeoSource("NATIVE");
            }
            if (incoming.getDeliveryStatus() == null || incoming.getDeliveryStatus().isBlank()) {
                incoming.setDeliveryStatus("未投递");
            } else if ("已投递".equals(incoming.getDeliveryStatus()) && incoming.getDeliveredAt() == null) {
                // 列表接口识别到的历史已投递状态：仅同步状态并标 delivered_at_unknown=1，不写入今日 delivered_at
                incoming.setDeliveredAtUnknown(1);
            }
            incoming.setCreateTime(now);
            incoming.setUpdateTime(now);
            zhilianJobDataMapper.insert(incoming);
            return new UpsertObservationResult(incoming, true, false, null);
        }

        String oldSalary = safeTrim(existing.getSalary());
        boolean salaryChanged = newSalary != null && !newSalary.isEmpty()
                && oldSalary != null && !oldSalary.isEmpty()
                && !oldSalary.equalsIgnoreCase(newSalary);

        ZhilianJobDataEntity update = new ZhilianJobDataEntity();
        update.setId(existing.getId());
        update.setLastSeenAt(now);
        update.setSeenCount((existing.getSeenCount() != null ? existing.getSeenCount() : 1) + 1);
        if (existing.getFirstSeenAt() == null) {
            update.setFirstSeenAt(existing.getCreateTime() != null ? existing.getCreateTime() : now);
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

        // 仅在未被用户忽略或手动确认停招且非平台已确认停招时自动恢复为 ACTIVE；若原为「久未见收起(user_archived=2)」，重新扫到自动复位恢复在招
        String curObs = safeTrim(existing.getObservationStatus());
        boolean staleFolded = Integer.valueOf(BossService.ARCHIVE_STALE_FOLDED).equals(existing.getUserArchived());
        if (!Integer.valueOf(1).equals(existing.getUserIgnored())
                && !Integer.valueOf(BossService.ARCHIVE_MANUAL_CLOSED).equals(existing.getUserArchived())
                && !"CLOSED_CONFIRMED".equalsIgnoreCase(curObs)) {
            update.setObservationStatus("ACTIVE");
            if (staleFolded) {
                update.setUserArchived(BossService.ARCHIVE_NONE);
            }
        }

        // 刷新变动字段并尽量用新采集到的丰富信息补齐空字段
        if (nonBlank(newSalary)) update.setSalary(newSalary);
        if (nonBlank(incoming.getJobLink()) && !nonBlank(existing.getJobLink())) update.setJobLink(incoming.getJobLink().trim());
        if (nonBlank(incoming.getLocation())) update.setLocation(incoming.getLocation().trim());
        if (nonBlank(incoming.getExperience())) update.setExperience(incoming.getExperience().trim());
        if (nonBlank(incoming.getDegree())) update.setDegree(incoming.getDegree().trim());
        if (nonBlank(incoming.getIndustry()) && !nonBlank(existing.getIndustry())) update.setIndustry(incoming.getIndustry().trim());
        if (nonBlank(incoming.getCompanyScale()) && !nonBlank(existing.getCompanyScale())) update.setCompanyScale(incoming.getCompanyScale().trim());
        if (nonBlank(incoming.getCompanyNumber()) && !nonBlank(existing.getCompanyNumber())) update.setCompanyNumber(incoming.getCompanyNumber().trim());
        if (nonBlank(incoming.getFinancingStage()) && !nonBlank(existing.getFinancingStage())) update.setFinancingStage(incoming.getFinancingStage().trim());
        if (nonBlank(incoming.getCompanyAddress()) && !nonBlank(existing.getCompanyAddress())) update.setCompanyAddress(incoming.getCompanyAddress().trim());
        if (nonBlank(incoming.getIntroduce()) && !nonBlank(existing.getIntroduce())) update.setIntroduce(incoming.getIntroduce().trim());
        if (nonBlank(incoming.getHrName()) && !nonBlank(existing.getHrName())) update.setHrName(incoming.getHrName().trim());
        if (nonBlank(incoming.getHrTitle()) && !nonBlank(existing.getHrTitle())) update.setHrTitle(incoming.getHrTitle().trim());
        if (nonBlank(incoming.getHrActiveStatus())) {
            update.setHrActiveStatus(incoming.getHrActiveStatus().trim());
            update.setHrStatusObservedAt(now);
        }
        if (nonBlank(incoming.getJobLabels())) {
            update.setJobLabels(JobLabels.mergeJson(existing.getJobLabels(), incoming.getJobLabels()));
        }
        String cleanIncomingJd = com.zeqi.application.util.JobTextSanitizer.cleanRichText(incoming.getJobDescription());
        String cleanExistingJd = com.zeqi.application.util.JobTextSanitizer.cleanRichText(existing.getJobDescription());
        boolean existingComplete = Integer.valueOf(1).equals(existing.getJdComplete());
        boolean existingIncomplete = Integer.valueOf(0).equals(existing.getJdComplete());
        boolean incomingComplete = Integer.valueOf(1).equals(incoming.getJdComplete());
        boolean incomingIncomplete = Integer.valueOf(0).equals(incoming.getJdComplete());
        if (nonBlank(cleanIncomingJd)) {
            if (!nonBlank(cleanExistingJd)) {
                update.setJobDescription(incoming.getJobDescription().trim());
                if (incoming.getJdComplete() != null) {
                    update.setJdComplete(incoming.getJdComplete());
                }
            } else if (incomingComplete) {
                // 完整正文无条件优先于旧摘要（哪怕更短），避免长摘要覆盖含红线的完整正文
                if (existingIncomplete
                        || (!existingComplete && existing.getLastDetailFetchedAt() == null)
                        || cleanIncomingJd.length() > cleanExistingJd.length()) {
                    update.setJobDescription(incoming.getJobDescription().trim());
                }
                update.setJdComplete(1);
            } else if (incomingIncomplete) {
                // 摘要绝不覆盖已确认完整正文；仅当旧记录也是摘要且新摘要更长时更新摘要并维持 jd_complete=0
                if (existingIncomplete && cleanIncomingJd.length() > cleanExistingJd.length()) {
                    update.setJobDescription(incoming.getJobDescription().trim());
                }
            } else if (!existingIncomplete && cleanIncomingJd.length() > cleanExistingJd.length()) {
                update.setJobDescription(incoming.getJobDescription().trim());
            }
        }
        if (nonBlank(incoming.getBusinessDistrict()) && !nonBlank(existing.getBusinessDistrict())) {
            update.setBusinessDistrict(incoming.getBusinessDistrict().trim());
        }
        if (incoming.getLongitude() != null && incoming.getLatitude() != null
                && (existing.getLongitude() == null || existing.getLatitude() == null)) {
            update.setLongitude(incoming.getLongitude());
            update.setLatitude(incoming.getLatitude());
            update.setGeoSource(nonBlank(incoming.getGeoSource()) ? incoming.getGeoSource().trim() : "NATIVE");
        }
        if ("已投递".equals(incoming.getDeliveryStatus()) && !"已投递".equals(existing.getDeliveryStatus())) {
            update.setDeliveryStatus("已投递");
            if (existing.getDeliveredAt() == null) {
                update.setDeliveredAtUnknown(1);
            }
        }
        if (nonBlank(incoming.getRecruitmentStatus()) && !"CLOSED_CONFIRMED".equalsIgnoreCase(curObs)
                && !BossService.isClosedRecruitmentStatus(existing.getRecruitmentStatus())) {
            update.setRecruitmentStatus(incoming.getRecruitmentStatus().trim());
        }
        // 监控复扫仅刷新观测字段与缺失补全，严禁修改 update_time
        zhilianJobDataMapper.updateById(update);

        ZhilianJobDataEntity refreshed = zhilianJobDataMapper.selectById(existing.getId());
        ZhilianJobDataEntity effectiveAfter = refreshed != null ? refreshed : existing;
        boolean anyChanged = salaryChanged;
        if (jobChangeLogService != null) {
            try {
                var beforeView = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(existing).toScoringView();
                var afterView = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(effectiveAfter).toScoringView();
                var changes = jobChangeLogService.detectAndRecordChanges(ScoringModels.PLATFORM_ZHILIAN, beforeView, afterView, now);
                if (!changes.isEmpty()) anyChanged = true;
            } catch (Exception ex) {
                log.debug("记录智联复扫异动失败: {}", ex.getMessage());
            }
        }

        return new UpsertObservationResult(effectiveAfter, false, anyChanged, oldSalary);
    }

    public void updateDetailFields(Long id, String jobDescription, String companyAddress, String introduce, String hrName, String hrTitle, String jobLabels) {
        updateDetailFields(id, jobDescription, companyAddress, introduce, hrName, hrTitle, jobLabels, null);
    }

    public void updateDetailFields(Long id, String jobDescription, String companyAddress, String introduce, String hrName, String hrTitle, String jobLabels, String financingStage) {
        updateDetailFields(id, jobDescription, companyAddress, introduce, hrName, hrTitle, jobLabels, financingStage, null, null);
    }

    public void updateDetailFields(Long id, String jobDescription, String companyAddress, String introduce, String hrName,
                                   String hrTitle, String jobLabels, String financingStage, String industry, String companyScale) {
        updateDetailFields(id, jobDescription, companyAddress, introduce, hrName, hrTitle, jobLabels, financingStage, industry, companyScale, null);
    }

    public void updateDetailFields(Long id, String jobDescription, String companyAddress, String introduce, String hrName,
                                   String hrTitle, String jobLabels, String financingStage, String industry, String companyScale,
                                   String companyNumber) {
        if (id == null) return;
        ScoringWriteLock.LOCK.lock();
        try {
            updateDetailFieldsLocked(id, jobDescription, companyAddress, introduce, hrName, hrTitle,
                    jobLabels, financingStage, industry, companyScale, companyNumber);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    private void updateDetailFieldsLocked(Long id, String jobDescription, String companyAddress, String introduce, String hrName,
                                          String hrTitle, String jobLabels, String financingStage, String industry, String companyScale,
                                          String companyNumber) {
        LocalDateTime now = LocalDateTime.now();
        ZhilianJobDataEntity existing = zhilianJobDataMapper.selectById(id);
        ZhilianJobDataEntity upd = new ZhilianJobDataEntity();
        upd.setId(id);
        boolean hasDetailPayload = false;
        boolean hasValidJobDescription = nonBlank(com.zeqi.application.util.JobTextSanitizer.cleanRichText(jobDescription));
        if (hasValidJobDescription) {
            upd.setJobDescription(jobDescription.trim());
            upd.setJdComplete(1);
            hasDetailPayload = true;
        }
        if (nonBlank(companyAddress)) { upd.setCompanyAddress(companyAddress.trim()); hasDetailPayload = true; }
        if (nonBlank(com.zeqi.application.util.JobTextSanitizer.cleanRichText(introduce))) { upd.setIntroduce(introduce.trim()); hasDetailPayload = true; }
        if (nonBlank(hrName)) { upd.setHrName(hrName.trim()); hasDetailPayload = true; }
        if (nonBlank(hrTitle)) { upd.setHrTitle(hrTitle.trim()); hasDetailPayload = true; }
        if (nonBlank(jobLabels)) {
            upd.setJobLabels(JobLabels.mergeJson(existing != null ? existing.getJobLabels() : null, jobLabels));
            hasDetailPayload = true;
        }
        if (nonBlank(financingStage) && (existing == null || !nonBlank(existing.getFinancingStage())
                || "其他".equals(existing.getFinancingStage().trim()))) {
            upd.setFinancingStage(financingStage.trim());
            hasDetailPayload = true;
        }
        if (nonBlank(industry) && (existing == null || !nonBlank(existing.getIndustry()))) {
            upd.setIndustry(industry.trim());
            hasDetailPayload = true;
        }
        if (nonBlank(companyScale) && (existing == null || !nonBlank(existing.getCompanyScale()))) {
            upd.setCompanyScale(companyScale.trim());
            hasDetailPayload = true;
        }
        if (nonBlank(companyNumber) && (existing == null || !nonBlank(existing.getCompanyNumber()))) {
            upd.setCompanyNumber(companyNumber.trim());
            hasDetailPayload = true;
        }
        upd.setLastDetailFetchedAt(now);
        if (hasDetailPayload) {
            upd.setLastVerifiedActiveAt(now);
            if (existing != null && BossService.OBS_UNSEEN_RECENTLY.equalsIgnoreCase(existing.getObservationStatus())) {
                upd.setObservationStatus(BossService.OBS_ACTIVE);
            }
        }
        zhilianJobDataMapper.updateById(upd);

        if (jobChangeLogService != null && existing != null
                && nonBlank(com.zeqi.application.util.JobTextSanitizer.cleanRichText(existing.getJobDescription()))
                && hasValidJobDescription) {
            try {
                ZhilianJobDataEntity after = zhilianJobDataMapper.selectById(id);
                if (after != null) {
                    var beforeView = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(existing).toScoringView();
                    var afterView = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(after).toScoringView();
                    jobChangeLogService.detectAndRecordChanges(ScoringModels.PLATFORM_ZHILIAN, beforeView, afterView, now);
                }
            } catch (Exception ex) {
                log.debug("记录智联详情复扫 JD 异动失败: {}", ex.getMessage());
            }
        }
    }

    public void touchDetailAttempted(Long id) {
        if (id == null) return;
        LocalDateTime now = LocalDateTime.now();
        ZhilianJobDataEntity upd = new ZhilianJobDataEntity();
        upd.setId(id);
        upd.setLastDetailFetchedAt(now);
        zhilianJobDataMapper.updateById(upd);
    }

    public List<ZhilianJobDataEntity> listAllZhilianJobs() {
        if (zhilianJobDataMapper == null) return Collections.emptyList();
        List<ZhilianJobDataEntity> rows = zhilianJobDataMapper.selectList(null);
        return rows != null ? rows : Collections.emptyList();
    }

    public void insertZhilianJob(ZhilianJobDataEntity entity) {
        if (zhilianJobDataMapper == null || entity == null) return;
        LocalDateTime now = LocalDateTime.now();
        if (entity.getFirstSeenAt() == null) entity.setFirstSeenAt(now);
        if (entity.getLastSeenAt() == null) entity.setLastSeenAt(now);
        if (entity.getSeenCount() == null) entity.setSeenCount(1);
        if (entity.getUserIgnored() == null) entity.setUserIgnored(0);
        if (entity.getUserArchived() == null) entity.setUserArchived(0);
        if (entity.getIsBaseline() == null) entity.setIsBaseline(0);
        if (entity.getSourceType() == null || entity.getSourceType().isBlank()) {
            entity.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
        }
        if (entity.getIsPlatformFavorite() == null) entity.setIsPlatformFavorite(0);
        if (entity.getDeliveryStatus() == null || entity.getDeliveryStatus().isBlank()) {
            entity.setDeliveryStatus("未投递");
        }
        if (entity.getCreateTime() == null) entity.setCreateTime(now);
        if (entity.getUpdateTime() == null) entity.setUpdateTime(now);
        zhilianJobDataMapper.insert(entity);
    }

    /** 标记或取消智联平台收藏状态（绝不修改 update_time 与投递状态）。 */
    public void markZhilianJobFavorite(Long rowId, boolean favorite) {
        if (zhilianJobDataMapper == null || rowId == null) return;
        zhilianJobDataMapper.update(null, new UpdateWrapper<ZhilianJobDataEntity>()
                .eq("id", rowId)
                .set("is_platform_favorite", favorite ? 1 : 0));
    }

    /** 标记智联收藏/同步岗位已在平台关闭停招（绝不修改 update_time 与投递状态，首次转闭同步记 CLOSED 异动）。 */
    public boolean markZhilianJobClosedWithoutTouchingUpdatedAt(Long rowId) {
        if (zhilianJobDataMapper == null || rowId == null) return false;
        ZhilianJobDataEntity existing = zhilianJobDataMapper.selectById(rowId);
        boolean wasOpen = existing != null
                && !BossService.OBS_CLOSED_CONFIRMED.equals(existing.getObservationStatus())
                && !BossService.isClosedRecruitmentStatus(existing.getRecruitmentStatus());
        boolean updated = zhilianJobDataMapper.update(null, new UpdateWrapper<ZhilianJobDataEntity>()
                .eq("id", rowId)
                .set("observation_status", BossService.OBS_CLOSED_CONFIRMED)
                .set("recruitment_status", "已关闭")
                .setSql("user_archived = CASE WHEN COALESCE(user_archived, 0) = 2 THEN 0 ELSE COALESCE(user_archived, 0) END")
                .setSql("closed_at = COALESCE(closed_at, {0})", LocalDateTime.now().toString())) > 0;
        if (updated && wasOpen && jobChangeLogService != null) {
            try {
                var canonical = com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter.toCanonical(existing);
                if (canonical != null) {
                    String oldRec = nonBlank(existing.getRecruitmentStatus()) ? existing.getRecruitmentStatus().trim() : "招聘中";
                    jobChangeLogService.recordManualLifecycleChange(
                            ScoringModels.PLATFORM_ZHILIAN,
                            canonical.toScoringView(),
                            JobChangeLogService.TYPE_CLOSED,
                            oldRec,
                            "已关闭",
                            "详情核验确认该智联岗位已下线或停止招聘"
                    );
                }
            } catch (Exception e) {
                log.debug("记录智联停招异动失败（忽略）(id={}): {}", rowId, e.getMessage());
            }
        }
        return updated;
    }

    public void reopenZhilianJobWithoutTouchingUpdatedAt(Long rowId) {
        if (zhilianJobDataMapper == null || rowId == null) return;
        zhilianJobDataMapper.update(null, new UpdateWrapper<ZhilianJobDataEntity>()
                .eq("id", rowId)
                .eq("observation_status", BossService.OBS_CLOSED_CONFIRMED)
                .set("observation_status", BossService.OBS_ACTIVE)
                .set("recruitment_status", "在招")
                .set("closed_at", null));
    }

    public void replaceExpectationSourceId(String derivedId, String platformId) {
        if (zhilianJobDataMapper == null) return;
        zhilianJobDataMapper.update(null, new UpdateWrapper<ZhilianJobDataEntity>()
                .eq("source_expect_id", derivedId).set("source_expect_id", platformId));
    }

    /** 迁移某条智联自选期望已采岗位的轨道归属（绝不修改 update_time）。 */
    public int reassignExpectationJobsTrack(String expectId, Long oldTrackId, Long newTrackId) {
        if (zhilianJobDataMapper == null || expectId == null || expectId.isBlank() || newTrackId == null) return 0;
        String newJson = "[" + newTrackId + "]";
        UpdateWrapper<ZhilianJobDataEntity> uw = new UpdateWrapper<ZhilianJobDataEntity>()
                .eq("source_expect_id", expectId.trim())
                .set("track_ids_json", newJson);
        if (oldTrackId == null) {
            uw.and(w -> w.isNull("track_ids_json").or().eq("track_ids_json", "").or().eq("track_ids_json", "[]"));
        } else {
            String oldJson = "[" + oldTrackId + "]";
            uw.and(w -> w.isNull("track_ids_json").or().eq("track_ids_json", "")
                    .or().eq("track_ids_json", "[]").or().eq("track_ids_json", oldJson));
        }
        return zhilianJobDataMapper.update(null, uw);
    }

    /** 仅当智联老岗缺失来源期望标签时补充记录（绝不覆盖 source_type，绝不修改 update_time）。 */
    public void backfillZhilianJobSourceExpectIfMissing(Long rowId, String expectId, String expectLabel) {
        if (zhilianJobDataMapper == null || rowId == null) return;
        ZhilianJobDataEntity existing = zhilianJobDataMapper.selectById(rowId);
        if (existing == null) return;
        ZhilianJobDataEntity upd = new ZhilianJobDataEntity();
        upd.setId(rowId);
        boolean changed = false;
        if (nonBlank(expectId) && !nonBlank(existing.getSourceExpectId())) {
            upd.setSourceExpectId(expectId.trim());
            changed = true;
        }
        if (nonBlank(expectLabel) && !nonBlank(existing.getSourceExpectLabel())) {
            upd.setSourceExpectLabel(expectLabel.trim());
            changed = true;
        }
        if (changed) zhilianJobDataMapper.updateById(upd);
    }

    /** 智联收藏补抓缺失详情：只补齐空缺字段，绝不覆盖已有正文、绝不修改 update_time 与投递状态。 */
    public void fillMissingFavoriteJobDetail(Long rowId, PlatformCommFetcher.FetchedJobDetail detail) {
        if (zhilianJobDataMapper == null || rowId == null || detail == null) return;
        ZhilianJobDataEntity existing = zhilianJobDataMapper.selectById(rowId);
        if (existing == null) return;
        LocalDateTime now = LocalDateTime.now();
        ZhilianJobDataEntity upd = new ZhilianJobDataEntity();
        upd.setId(rowId);
        boolean changed = false;
        boolean hasExistingJd = nonBlank(com.zeqi.application.util.JobTextSanitizer.cleanRichText(existing.getJobDescription()));
        boolean existingSummaryOnly = Integer.valueOf(0).equals(existing.getJdComplete());
        if (nonBlank(com.zeqi.application.util.JobTextSanitizer.cleanRichText(detail.jobDescription()))
                && (!hasExistingJd || existingSummaryOnly)) {
            upd.setJobDescription(detail.jobDescription().trim());
            upd.setJdComplete(1);
            upd.setLastDetailFetchedAt(now);
            changed = true;
        }
        if (nonBlank(detail.jobName()) && (!nonBlank(existing.getJobTitle()) || "智联收藏岗位".equals(existing.getJobTitle()))) {
            upd.setJobTitle(detail.jobName().trim());
            changed = true;
        }
        if (nonBlank(detail.companyName()) && (!nonBlank(existing.getCompanyName()) || "未知公司".equals(existing.getCompanyName()))) {
            upd.setCompanyName(detail.companyName().trim());
            changed = true;
        }
        if (nonBlank(detail.salary()) && !nonBlank(existing.getSalary())) { upd.setSalary(detail.salary().trim()); changed = true; }
        if (nonBlank(detail.location()) && !nonBlank(existing.getLocation())) { upd.setLocation(detail.location().trim()); changed = true; }
        if (nonBlank(detail.experience()) && !nonBlank(existing.getExperience())) { upd.setExperience(detail.experience().trim()); changed = true; }
        if (nonBlank(detail.degree()) && !nonBlank(existing.getDegree())) { upd.setDegree(detail.degree().trim()); changed = true; }
        if (nonBlank(detail.industry()) && !nonBlank(existing.getIndustry())) { upd.setIndustry(detail.industry().trim()); changed = true; }
        if (nonBlank(detail.companyScale()) && !nonBlank(existing.getCompanyScale())) { upd.setCompanyScale(detail.companyScale().trim()); changed = true; }
        if (nonBlank(detail.financingStage()) && !nonBlank(existing.getFinancingStage())) { upd.setFinancingStage(detail.financingStage().trim()); changed = true; }
        if (nonBlank(detail.companyAddress()) && !nonBlank(existing.getCompanyAddress())) { upd.setCompanyAddress(detail.companyAddress().trim()); changed = true; }
        if (nonBlank(detail.hrName()) && !nonBlank(existing.getHrName())) { upd.setHrName(detail.hrName().trim()); changed = true; }
        if (nonBlank(detail.hrPosition()) && !nonBlank(existing.getHrTitle())) { upd.setHrTitle(detail.hrPosition().trim()); changed = true; }
        if (nonBlank(detail.hrActiveStatus()) && !nonBlank(existing.getHrActiveStatus())) {
            upd.setHrActiveStatus(detail.hrActiveStatus().trim());
            if (existing.getHrStatusObservedAt() == null) upd.setHrStatusObservedAt(now);
            changed = true;
        }
        if (nonBlank(detail.jobLabels()) && !nonBlank(existing.getJobLabels())) {
            upd.setJobLabels(JobLabels.mergeJson(existing.getJobLabels(), detail.jobLabels()));
            changed = true;
        }
        if (changed) zhilianJobDataMapper.updateById(upd);
    }

    public void markDeliveredById(Long id) {
        if (id == null) return;
        LocalDateTime now = LocalDateTime.now();
        ZhilianJobDataEntity upd = new ZhilianJobDataEntity();
        upd.setId(id);
        upd.setDeliveryStatus("已投递");
        upd.setDeliveredAt(now);
        upd.setDeliveredAtUnknown(0);
        upd.setUpdateTime(now);
        zhilianJobDataMapper.updateById(upd);
    }

    /** 同步官网已处于「已申请」的历史状态，不写入今天 delivered_at 以免占用今日新投递额度 */
    public void syncAlreadyDeliveredById(Long id) {
        if (id == null) return;
        zhilianJobDataMapper.update(null, new UpdateWrapper<ZhilianJobDataEntity>()
                .eq("id", id)
                .set("delivery_status", "已投递")
                .setSql("delivered_at_unknown = CASE WHEN delivered_at IS NULL THEN 1 ELSE 0 END"));
    }

    public record PeerDeliveredRelation(boolean sameHrDelivered, boolean sameCompanyDelivered) {
    }

    /**
     * 只读检查本地智联库中，同公司或同公司同 HR 是否已有其他已投递岗位（仅返回脱敏布尔标志，用于诊断「继续沟通」成因）。
     */
    public PeerDeliveredRelation findPeerDeliveredRelation(Long excludeId, String hrName, String companyName) {
        if (zhilianJobDataMapper == null || !nonBlank(companyName)) {
            return new PeerDeliveredRelation(false, false);
        }
        try {
            QueryWrapper<ZhilianJobDataEntity> compQw = new QueryWrapper<>();
            compQw.eq("delivery_status", "已投递").eq("company_name", companyName.trim());
            if (excludeId != null) {
                compQw.ne("id", excludeId);
            }
            boolean sameComp = zhilianJobDataMapper.selectCount(compQw) > 0;
            boolean sameHr = false;
            if (sameComp && nonBlank(hrName)) {
                QueryWrapper<ZhilianJobDataEntity> hrQw = new QueryWrapper<>();
                hrQw.eq("delivery_status", "已投递")
                        .eq("company_name", companyName.trim())
                        .eq("hr_name", hrName.trim());
                if (excludeId != null) {
                    hrQw.ne("id", excludeId);
                }
                sameHr = zhilianJobDataMapper.selectCount(hrQw) > 0;
            }
            return new PeerDeliveredRelation(sameHr, sameComp);
        } catch (Exception ignored) {
            return new PeerDeliveredRelation(false, false);
        }
    }

    public void markDeliveredByJobId(String jobId) {
        if (jobId == null || jobId.trim().isEmpty()) return;
        LocalDateTime now = LocalDateTime.now();
        ZhilianJobDataEntity upd = new ZhilianJobDataEntity();
        upd.setDeliveryStatus("已投递");
        upd.setDeliveredAt(now);
        upd.setDeliveredAtUnknown(0);
        upd.setUpdateTime(now);
        UpdateWrapper<ZhilianJobDataEntity> uw = new UpdateWrapper<>();
        uw.eq("job_id", jobId);
        zhilianJobDataMapper.update(upd, uw);
    }

    public void markDeliveredByTitleAndCompany(String jobTitle, String companyName) {
        if (jobTitle == null || companyName == null) return;
        LocalDateTime now = LocalDateTime.now();
        ZhilianJobDataEntity upd = new ZhilianJobDataEntity();
        upd.setDeliveryStatus("已投递");
        upd.setDeliveredAt(now);
        upd.setDeliveredAtUnknown(0);
        upd.setUpdateTime(now);
        UpdateWrapper<ZhilianJobDataEntity> uw = new UpdateWrapper<>();
        uw.eq("job_title", jobTitle).eq("company_name", companyName);
        zhilianJobDataMapper.update(upd, uw);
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

    private static boolean nonBlank(String s) {
        return s != null && !s.trim().isEmpty();
    }

    // ==================== 投递分析（Dashboard）与列表（兼容保留） ====================

    /** 薪资解析结果 */
    public static class SalaryInfo {
        public Integer minK;      // 最小K（单位：K/月）
        public Integer maxK;      // 最大K（单位：K/月）
        public Integer months;    // 月数（默认12）
        public Double medianK;    // 中位数K
        public Long annualTotal;  // 年包（单位：元）
    }

    /** 统一复用 P5 多平台薪资解析器（支持 K / 万 / 千 / 元/月 / 万/年） */
    public static SalaryInfo parseSalary(String salary) {
        BossService.SalaryInfo unified = BossService.parseSalary(salary);
        if (unified == null) return null;
        SalaryInfo info = new SalaryInfo();
        info.minK = unified.minK;
        info.maxK = unified.maxK;
        info.months = unified.months;
        info.medianK = unified.medianK;
        info.annualTotal = unified.annualTotal;
        return info;
    }

    /** KPI 指标 */
    public static class Kpi {
        public long total;
        public long delivered;
        public long pending;
        public long filtered;
        public long failed;
        public Double avgMonthlyK;
    }

    public static class NameValue { public String name; public long value; public NameValue(){} public NameValue(String n,long v){name=n;value=v;} }
    public static class BucketValue { public String bucket; public long value; public BucketValue(){} public BucketValue(String b,long v){bucket=b;value=v;} }

    public static class Charts {
        public List<NameValue> byStatus;
        public List<NameValue> byCity;
        public List<NameValue> byCompany;
        public List<NameValue> byExperience;
        public List<NameValue> byDegree;
        public List<BucketValue> salaryBuckets;
        public List<NameValue> dailyTrend;
    }

    public static class StatsResponse { public Kpi kpi; public Charts charts; }

    public StatsResponse getZhilianStats(
            List<String> statuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword
    ) {
        QueryWrapper<ZhilianJobDataEntity> wrapper = new QueryWrapper<>();
        if (statuses != null && !statuses.isEmpty()) {
            wrapper.in("delivery_status", statuses.stream().filter(Objects::nonNull).map(String::trim).collect(Collectors.toSet()));
        }
        if (location != null && !location.trim().isEmpty()) wrapper.eq("location", location.trim());
        if (experience != null && !experience.trim().isEmpty()) wrapper.eq("experience", experience.trim());
        if (degree != null && !degree.trim().isEmpty()) wrapper.eq("degree", degree.trim());
        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            wrapper.and(w -> w.like("company_name", kw)
                    .or().like("job_title", kw));
        }

        wrapper.orderByDesc("create_time");
        List<ZhilianJobDataEntity> all = zhilianJobDataMapper.selectList(wrapper);

        List<ZhilianJobDataEntity> filtered = new ArrayList<>();
        for (ZhilianJobDataEntity e : all) {
            if (minK == null && maxK == null) {
                filtered.add(e);
            } else {
                SalaryInfo info = parseSalary(e.getSalary());
                if (info == null || info.medianK == null) continue;
                boolean ok = true;
                if (minK != null) ok = ok && (info.medianK >= minK);
                if (maxK != null) ok = ok && (info.medianK <= maxK);
                if (ok) filtered.add(e);
            }
        }

        Kpi kpi = new Kpi();
        kpi.total = filtered.size();
        kpi.delivered = filtered.stream().filter(e -> "已投递".equals(nullSafe(e.getDeliveryStatus()))).count();
        kpi.pending = filtered.stream().filter(e -> "未投递".equals(nullSafe(e.getDeliveryStatus()))).count();
        kpi.filtered = filtered.stream().filter(e -> "已过滤".equals(nullSafe(e.getDeliveryStatus()))).count();
        kpi.failed = filtered.stream().filter(e -> "投递失败".equals(nullSafe(e.getDeliveryStatus()))).count();
        {
            List<Double> medians = new ArrayList<>();
            for (ZhilianJobDataEntity e : filtered) {
                SalaryInfo info = parseSalary(e.getSalary());
                if (info == null || info.medianK == null) continue;
                medians.add(info.medianK);
            }
            kpi.avgMonthlyK = medians.isEmpty() ? null : medians.stream().mapToDouble(d -> d).average().orElse(0.0);
        }

        Charts charts = new Charts();
        charts.byStatus = new ArrayList<>();
        charts.byCity = new ArrayList<>();
        charts.byCompany = new ArrayList<>();
        charts.byExperience = new ArrayList<>();
        charts.byDegree = new ArrayList<>();
        charts.salaryBuckets = new ArrayList<>();
        charts.dailyTrend = new ArrayList<>();

        Map<String, Long> byStatus = filtered.stream()
                .collect(Collectors.groupingBy(e -> nullSafe(e.getDeliveryStatus()), Collectors.counting()));
        byStatus.forEach((k, v) -> charts.byStatus.add(new NameValue(k, v)));

        Map<String, Long> byCity = filtered.stream()
                .filter(e -> e.getLocation() != null && !e.getLocation().trim().isEmpty())
                .collect(Collectors.groupingBy(e -> nullSafe(e.getLocation()), Collectors.counting()));
        byCity.forEach((k, v) -> charts.byCity.add(new NameValue(k, v)));

        Map<String, Long> byCompany = filtered.stream()
                .filter(e -> e.getCompanyName() != null && !e.getCompanyName().trim().isEmpty())
                .collect(Collectors.groupingBy(e -> nullSafe(e.getCompanyName()), Collectors.counting()));
        byCompany.forEach((k, v) -> charts.byCompany.add(new NameValue(k, v)));

        Map<String, Long> byExp = filtered.stream()
                .filter(e -> e.getExperience() != null && !e.getExperience().trim().isEmpty())
                .collect(Collectors.groupingBy(e -> nullSafe(e.getExperience()), Collectors.counting()));
        byExp.forEach((k, v) -> charts.byExperience.add(new NameValue(k, v)));

        Map<String, Long> byDegree = filtered.stream()
                .filter(e -> e.getDegree() != null && !e.getDegree().trim().isEmpty())
                .collect(Collectors.groupingBy(e -> nullSafe(e.getDegree()), Collectors.counting()));
        byDegree.forEach((k, v) -> charts.byDegree.add(new NameValue(k, v)));

        Map<String, Long> byDay = filtered.stream()
                .filter(e -> e.getCreateTime() != null)
                .collect(Collectors.groupingBy(e -> e.getCreateTime().toLocalDate().toString(), Collectors.counting()));
        byDay.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .forEach(en -> charts.dailyTrend.add(new NameValue(en.getKey(), en.getValue())));

        long b0_10 = 0, b10_15 = 0, b15_20 = 0, b20_top = 0, b_ge_top = 0;
        double maxMedian = 0.0;
        List<Double> medians = new ArrayList<>();
        for (ZhilianJobDataEntity e : filtered) {
            SalaryInfo info = parseSalary(e.getSalary());
            if (info == null || info.medianK == null) continue;
            double m = info.medianK;
            medians.add(m);
            if (m > maxMedian) maxMedian = m;
        }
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

        StatsResponse resp = new StatsResponse();
        resp.kpi = kpi;
        resp.charts = charts;
        return resp;
    }

    public PagedResult listZhilianJobs(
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

        QueryWrapper<ZhilianJobDataEntity> wrapper = new QueryWrapper<>();
        if (statuses != null && !statuses.isEmpty()) {
            wrapper.in("delivery_status", statuses.stream().filter(Objects::nonNull).map(String::trim).collect(Collectors.toSet()));
        }
        if (location != null && !location.trim().isEmpty()) wrapper.eq("location", location.trim());
        if (experience != null && !experience.trim().isEmpty()) wrapper.eq("experience", experience.trim());
        if (degree != null && !degree.trim().isEmpty()) wrapper.eq("degree", degree.trim());

        if (keyword != null && !keyword.trim().isEmpty()) {
            String kw = keyword.trim();
            wrapper.and(w -> w.like("company_name", kw)
                    .or().like("job_title", kw));
        }

        wrapper.orderByDesc("create_time");
        List<ZhilianJobDataEntity> all = zhilianJobDataMapper.selectList(wrapper);

        List<ZhilianJobDataEntity> filtered = new ArrayList<>();
        for (ZhilianJobDataEntity e : all) {
            if (minK == null && maxK == null) {
                filtered.add(e);
            } else {
                SalaryInfo info = parseSalary(e.getSalary());
                if (info == null || info.medianK == null) continue;
                boolean ok = true;
                if (minK != null) ok = ok && (info.medianK >= minK);
                if (maxK != null) ok = ok && (info.medianK <= maxK);
                if (ok) filtered.add(e);
            }
        }

        int total = filtered.size();
        int from = Math.max(0, (page - 1) * size);
        int to = Math.min(total, from + size);

        PagedResult pr = new PagedResult();
        pr.items = filtered.subList(from, to);
        pr.total = total;
        pr.page = page;
        pr.size = size;
        return pr;
    }

    public static class PagedResult {
        public List<ZhilianJobDataEntity> items;
        public long total;
        public int page;
        public int size;
    }

    private static String nullSafe(String s) {
        return s == null ? "" : s.trim();
    }
    /** 任务中心只更新巡检三项。禁止读出整份平台设置再覆盖同期修改的简历、筛选或自动联系选项。 */
    public void updateMonitorPlan(Integer enabled, Integer minutes, String hours) {
        var existing = getFirstConfig();
        if (existing == null) {
            var first = new ZhilianConfigEntity();
            first.setMonitorEnabled(enabled);
            first.setMonitorIntervalMinutes(minutes);
            first.setMonitorActiveHours(hours);
            saveOrUpdateFirstSelective(first);
            return;
        }
        var patch = new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<ZhilianConfigEntity>()
                .eq("id", existing.getId())
                .set(enabled != null, "monitor_enabled", enabled)
                .set(minutes != null, "monitor_interval_minutes", minutes)
                .set(hours != null, "monitor_active_hours", hours);
        if (zhilianConfigMapper.update(null, patch) != 1) throw new IllegalStateException("巡检计划已变化，请刷新后重试");
    }
}
