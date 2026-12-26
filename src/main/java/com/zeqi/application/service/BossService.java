package com.zeqi.application.service;

import com.baomidou.mybatisplus.core.conditions.query.LambdaQueryWrapper;
import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.toolkit.StringUtils;
import com.zeqi.application.entity.BlacklistEntity;
import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossIndustryEntity;
import com.zeqi.application.entity.BossOptionEntity;
import com.zeqi.application.mapper.BlacklistMapper;
import com.zeqi.application.mapper.BossJobDataMapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.mapper.BossConfigMapper;
import com.zeqi.application.mapper.BossIndustryMapper;
import com.zeqi.application.mapper.BossOptionMapper;
import com.zeqi.application.scoring.dto.ScoringModels.JobChangeItemDto;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.ScoringSchemaInitializer;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.worker.boss.BossConfig;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.ConnectionCallback;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.Statement;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Currency;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Boss数据服务
 * 统一管理所有Boss相关的数据访问和配置加载
 */
@Service
@Slf4j
@RequiredArgsConstructor
public class BossService {

    public static final String NATIONWIDE_CITY_CODE = "100010000";

    public static final String OBS_ACTIVE = "ACTIVE";
    public static final String OBS_UNSEEN_RECENTLY = "UNSEEN_RECENTLY";
    public static final String OBS_CLOSED_CONFIRMED = "CLOSED_CONFIRMED";
    public static final String OBS_STALE_ARCHIVED = "STALE_ARCHIVED";
    public static final String OBS_IGNORED = "IGNORED";

    /** user_archived 语义：0=正常在招，1=用户手动确认停招（锁定不自动复活），2=久未见本地软收起（复现自动恢复在招） */
    public static final int ARCHIVE_NONE = 0;
    public static final int ARCHIVE_MANUAL_CLOSED = 1;
    public static final int ARCHIVE_STALE_FOLDED = 2;

    private final BossOptionMapper bossOptionMapper;
    private final BossIndustryMapper bossIndustryMapper;
    private final BossConfigMapper bossConfigMapper;
    private final BlacklistMapper blacklistMapper;
    private final BossJobDataMapper bossJobDataMapper;
    private final javax.sql.DataSource dataSource;

    /** 为旧数据库补充开关，不覆盖已有配置；新空库也会在首次启动时补齐。 */
    @jakarta.annotation.PostConstruct
    public void ensureRepeatChatColumn() {
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            boolean tableExists = false;
            Set<String> names = new java.util.HashSet<>();
            try (ResultSet columns = statement.executeQuery("PRAGMA table_info('boss_config')")) {
                while (columns.next()) {
                    tableExists = true;
                    names.add(columns.getString("name"));
                }
            }
            if (tableExists && !names.contains("allow_repeat_chat")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN allow_repeat_chat INTEGER NOT NULL DEFAULT 0");
                log.info("已添加Boss重复沟通开关，默认关闭");
            }
            if (tableExists && !names.contains("repeat_chat_messages")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN repeat_chat_messages TEXT");
            }
            if (tableExists && !names.contains("auto_greet")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN auto_greet INTEGER NOT NULL DEFAULT 0");
                log.info("已添加Boss自动打招呼开关，默认关闭");
            }
            if (tableExists && !names.contains("monitor_enabled")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN monitor_enabled INTEGER NOT NULL DEFAULT 0");
                log.info("已添加Boss定时监控开关，默认关闭");
            }
            if (tableExists && !names.contains("monitor_interval_minutes")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN monitor_interval_minutes INTEGER NOT NULL DEFAULT 30");
            }
            if (tableExists && !names.contains("monitor_active_hours")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN monitor_active_hours TEXT NOT NULL DEFAULT '09:00-21:00'");
            }
            if (tableExists && !names.contains("monitor_max_scan")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN monitor_max_scan INTEGER NOT NULL DEFAULT 40");
            }
            if (tableExists && !names.contains("full_max_scan")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN full_max_scan INTEGER NOT NULL DEFAULT 120");
            }
            if (tableExists && !names.contains("monitor_detail_click_limit")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN monitor_detail_click_limit INTEGER NOT NULL DEFAULT 15");
            }
            if (tableExists && !names.contains("full_detail_click_limit")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN full_detail_click_limit INTEGER NOT NULL DEFAULT 60");
            }
            if (tableExists && !names.contains("full_refresh_existing")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN full_refresh_existing INTEGER NOT NULL DEFAULT 0");
            }
            if (tableExists && !names.contains("monitor_daily_detail_limit")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN monitor_daily_detail_limit INTEGER NOT NULL DEFAULT 150");
            }
            if (tableExists && !names.contains("enable_expect_feed")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN enable_expect_feed INTEGER NOT NULL DEFAULT 0");
            }
            if (tableExists && !names.contains("enable_keyword_search")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN enable_keyword_search INTEGER NOT NULL DEFAULT 1");
            }
            if (tableExists && !names.contains("monitor_detail_cooldown_hours")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN monitor_detail_cooldown_hours INTEGER NOT NULL DEFAULT 24");
            }
            if (tableExists && !names.contains("monitor_rescan_grades")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN monitor_rescan_grades TEXT NOT NULL DEFAULT 'S,A'");
            }
            if (tableExists && !names.contains("monitor_prefer_latest_sort")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN monitor_prefer_latest_sort INTEGER NOT NULL DEFAULT 0");
            }
            if (tableExists && !names.contains("daily_greet_limit")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN daily_greet_limit INTEGER NOT NULL DEFAULT 30");
            }
            if (tableExists && !names.contains("manual_batch_deliver_limit")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN manual_batch_deliver_limit INTEGER NOT NULL DEFAULT 10");
            }
            if (tableExists && !names.contains("default_resume_id")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN default_resume_id INTEGER");
            }
            if (tableExists && !names.contains("pending_queue_limit")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN pending_queue_limit INTEGER NOT NULL DEFAULT 120");
            }
            if (tableExists && !names.contains("pending_queue_resume_limit")) {
                statement.executeUpdate("ALTER TABLE boss_config ADD COLUMN pending_queue_resume_limit INTEGER NOT NULL DEFAULT 90");
            }
        } catch (java.sql.SQLException e) {
            throw new IllegalStateException("无法初始化Boss重复沟通配置", e);
        }
    }

    // ==================== Option相关方法 ====================

    /**
     * 根据类型获取选项列表
     */
    public List<BossOptionEntity> getOptionsByType(String type) {
        // 确保数据库存在『不限』选项（code=0），并置顶显示
        // city 与 industry 都需要此默认项
        QueryWrapper<BossOptionEntity> checkWrapper = new QueryWrapper<>();
        checkWrapper.eq("type", type);
        checkWrapper.eq("code", com.zeqi.worker.utils.Constant.UNLIMITED_CODE);
        Long count = bossOptionMapper.selectCount(checkWrapper);
        if (count == null || count == 0) {
            BossOptionEntity unlimited = new BossOptionEntity();
            unlimited.setType(type);
            unlimited.setName("不限");
            unlimited.setCode(com.zeqi.worker.utils.Constant.UNLIMITED_CODE);
            // 置顶显示
            unlimited.setSortOrder(0);
            unlimited.setCreatedAt(java.time.LocalDateTime.now());
            unlimited.setUpdatedAt(java.time.LocalDateTime.now());
            bossOptionMapper.insert(unlimited);
        }

        // Boss 的“全国”是一个实际城市筛选项，不能复用“不限(0)”。
        // code=0 会被构建 URL 时忽略，随后 Boss 会按当前定位城市（常见为北京）搜索。
        if ("city".equals(type)) {
            QueryWrapper<BossOptionEntity> nationwideWrapper = new QueryWrapper<>();
            nationwideWrapper.eq("type", "city");
            nationwideWrapper.eq("code", NATIONWIDE_CITY_CODE);
            Long nationwideCount = bossOptionMapper.selectCount(nationwideWrapper);
            if (nationwideCount == null || nationwideCount == 0) {
                BossOptionEntity nationwide = new BossOptionEntity();
                nationwide.setType("city");
                nationwide.setName("全国");
                nationwide.setCode(NATIONWIDE_CITY_CODE);
                nationwide.setSortOrder(1);
                nationwide.setCreatedAt(LocalDateTime.now());
                nationwide.setUpdatedAt(LocalDateTime.now());
                bossOptionMapper.insert(nationwide);
            }
        }

        // 排序：city/industry 按 sort_order 优先，其次 id；其他类型维持原有 id 升序
        QueryWrapper<BossOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        if ("city".equals(type) || "industry".equals(type)) {
            // SQLite 下可用：ORDER BY sort_order IS NULL, sort_order ASC, id ASC
            wrapper.last("ORDER BY sort_order IS NULL, sort_order ASC, id ASC");
        } else {
            wrapper.orderByAsc("id");
        }
        return bossOptionMapper.selectList(wrapper);
    }

    /**
     * 获取所有选项
     */
    public List<BossOptionEntity> getAllOptions() {
        return bossOptionMapper.selectList(null);
    }

    /**
     * 根据类型和代码获取选项
     */
    public BossOptionEntity getOptionByTypeAndCode(String type, String code) {
        QueryWrapper<BossOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.eq("code", code);
        return bossOptionMapper.selectOne(wrapper);
    }

    /**
     * 根据类型和名称精确查询字典项（未命中返回 null，避免与默认兜底 "0" 混淆）
     */
    public BossOptionEntity findOptionByTypeAndName(String type, String name) {
        if (type == null || name == null || name.isBlank()) return null;
        QueryWrapper<BossOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", type);
        wrapper.eq("name", name.trim());
        return bossOptionMapper.selectOne(wrapper);
    }

    /**
     * 根据类型和名称获取代码
     * 如果找不到，返回默认值 "0"
     */
    public String getCodeByTypeAndName(String type, String name) {
        BossOptionEntity entity = findOptionByTypeAndName(type, name);
        if (entity != null) return entity.getCode();
        if ("city".equals(type) && "全国".equals(name != null ? name.trim() : "")) {
            return NATIONWIDE_CITY_CODE;
        }
        return "0";
    }

    // ==================== City相关方法 ====================

    /**
     * 根据城市名称获取代码（从 boss_option 表中按 type=city 查询）
     * 如果找不到，返回默认值 "0"
     */
    public String getCityCodeByName(String name) {
        QueryWrapper<BossOptionEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("type", "city");
        wrapper.eq("name", name);
        BossOptionEntity entity = bossOptionMapper.selectOne(wrapper);
        if (entity != null) return entity.getCode();
        if ("全国".equals(name != null ? name.trim() : "")) {
            return NATIONWIDE_CITY_CODE;
        }
        return "0";
    }

    // ==================== Industry相关方法 ====================

    /**
     * 获取所有行业
     */
    public List<BossIndustryEntity> getAllIndustries() {
        return bossIndustryMapper.selectList(null);
    }

    /**
     * 根据代码获取行业
     */
    public BossIndustryEntity getIndustryByCode(Integer code) {
        return bossIndustryMapper.selectById(code);
    }

    /**
     * 根据行业名称获取代码
     * 如果找不到，返回默认值 "0"
     */
    public String getIndustryCodeByName(String name) {
        QueryWrapper<BossIndustryEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("name", name);
        BossIndustryEntity entity = bossIndustryMapper.selectOne(wrapper);
        return entity != null ? String.valueOf(entity.getCode()) : "0";
    }

    // ==================== BossConfig相关方法 ====================

    /**
     * 获取所有配置
     */
    public List<BossConfigEntity> getAllConfigs() {
        return bossConfigMapper.selectList(null);
    }

    /**
     * 根据ID获取配置
     */
    public BossConfigEntity getConfigById(Long id) {
        return bossConfigMapper.selectById(id);
    }

    /**
     * 获取第一条配置（通常只有一条）
     */
    public BossConfigEntity getFirstConfig() {
        QueryWrapper<BossConfigEntity> wrapper = new QueryWrapper<>();
        wrapper.last("LIMIT 1");
        return bossConfigMapper.selectOne(wrapper);
    }

    /**
     * 保存配置
     */
    public BossConfigEntity saveConfig(BossConfigEntity config) {
        config.setCreatedAt(LocalDateTime.now());
        config.setUpdatedAt(LocalDateTime.now());
        bossConfigMapper.insert(config);
        return config;
    }

    /**
     * 更新配置
     */
    public BossConfigEntity updateConfig(BossConfigEntity config) {
        boolean clearDefaultResume = config.getDefaultResumeId() != null && config.getDefaultResumeId() <= 0;
        if (clearDefaultResume) {
            config.setDefaultResumeId(null);
        }
        BossConfigEntity stored = config.getId() != null ? bossConfigMapper.selectById(config.getId()) : null;
        mergeExpectedSalary(config, config, stored);
        sanitizeBossCollectionLimits(config, stored != null ? stored : getFirstConfig());
        config.setUpdatedAt(LocalDateTime.now());
        bossConfigMapper.updateById(config);
        if (clearDefaultResume && config.getId() != null) {
            bossConfigMapper.update(null, new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<BossConfigEntity>()
                    .eq("id", config.getId())
                    .set("default_resume_id", null));
        }
        return config;
    }

    /**
     * 保存或更新（优先更新第一条）配置，支持选择性更新（仅覆盖非空字段）。
     * - 若表中已有记录：合并非空字段并更新该记录
     * - 若表为空：插入新记录
     */
    public BossConfigEntity saveOrUpdateFirstSelective(BossConfigEntity partial) {
        BossConfigEntity existing = getFirstConfig();
        LocalDateTime now = LocalDateTime.now();

        if (existing == null) {
            // 表为空，插入新记录并补齐硬上限安全默认值
            mergeExpectedSalary(partial, partial, null);
            sanitizeBossCollectionLimits(partial, null);
            partial.setCreatedAt(now);
            partial.setUpdatedAt(now);
            bossConfigMapper.insert(partial);
            return partial;
        }

        // 选择性合并：仅当请求体字段非空时才覆盖
        if (partial.getSayHi() != null) existing.setSayHi(partial.getSayHi());
        if (partial.getDebugger() != null) existing.setDebugger(partial.getDebugger());
        if (partial.getEnableAi() != null) existing.setEnableAi(partial.getEnableAi());
        if (partial.getFilterDeadHr() != null) existing.setFilterDeadHr(partial.getFilterDeadHr());
        if (partial.getSendImgResume() != null) existing.setSendImgResume(partial.getSendImgResume());
        if (partial.getDefaultResumeId() != null) {
            existing.setDefaultResumeId(partial.getDefaultResumeId() > 0 ? partial.getDefaultResumeId() : null);
        }
        if (partial.getAllowRepeatChat() != null) existing.setAllowRepeatChat(partial.getAllowRepeatChat());
        if (partial.getRepeatChatMessages() != null) existing.setRepeatChatMessages(partial.getRepeatChatMessages());
        if (partial.getWaitTime() != null) existing.setWaitTime(partial.getWaitTime());

        if (partial.getKeywords() != null) existing.setKeywords(partial.getKeywords());
        if (partial.getCityCode() != null) existing.setCityCode(partial.getCityCode());
        if (partial.getIndustry() != null) existing.setIndustry(partial.getIndustry());
        if (partial.getJobType() != null) existing.setJobType(partial.getJobType());
        if (partial.getExperience() != null) existing.setExperience(partial.getExperience());
        if (partial.getDegree() != null) existing.setDegree(partial.getDegree());
        if (partial.getSalary() != null) existing.setSalary(partial.getSalary());
        if (partial.getScale() != null) existing.setScale(partial.getScale());
        if (partial.getStage() != null) existing.setStage(partial.getStage());

        mergeExpectedSalary(existing, partial, existing);

        if (partial.getDeadStatus() != null) existing.setDeadStatus(partial.getDeadStatus());
        if (partial.getAutoGreet() != null) existing.setAutoGreet(partial.getAutoGreet());
        if (partial.getMonitorEnabled() != null) existing.setMonitorEnabled(partial.getMonitorEnabled());
        if (partial.getMonitorIntervalMinutes() != null) existing.setMonitorIntervalMinutes(partial.getMonitorIntervalMinutes());
        if (partial.getMonitorActiveHours() != null) existing.setMonitorActiveHours(partial.getMonitorActiveHours());
        if (partial.getMonitorMaxScan() != null) existing.setMonitorMaxScan(partial.getMonitorMaxScan());
        if (partial.getFullMaxScan() != null) existing.setFullMaxScan(partial.getFullMaxScan());
        if (partial.getMonitorDetailClickLimit() != null) existing.setMonitorDetailClickLimit(partial.getMonitorDetailClickLimit());
        if (partial.getFullDetailClickLimit() != null) existing.setFullDetailClickLimit(partial.getFullDetailClickLimit());
        if (partial.getFullRefreshExisting() != null) {
            existing.setFullRefreshExisting(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(partial.getFullRefreshExisting()));
        }
        if (partial.getMonitorDailyDetailLimit() != null) existing.setMonitorDailyDetailLimit(partial.getMonitorDailyDetailLimit());
        if (partial.getMonitorDetailCooldownHours() != null) existing.setMonitorDetailCooldownHours(partial.getMonitorDetailCooldownHours());
        if (partial.getMonitorRescanGrades() != null) {
            existing.setMonitorRescanGrades(BossConfig.normalizeRescanGradesForStorage(partial.getMonitorRescanGrades()));
        }
        if (partial.getMonitorPreferLatestSort() != null) {
            existing.setMonitorPreferLatestSort(Integer.valueOf(1).equals(partial.getMonitorPreferLatestSort()) ? 1 : 0);
        }
        if (partial.getDailyGreetLimit() != null) existing.setDailyGreetLimit(partial.getDailyGreetLimit());
        if (partial.getManualBatchDeliverLimit() != null) existing.setManualBatchDeliverLimit(partial.getManualBatchDeliverLimit());
        if (partial.getEnableExpectFeed() != null) {
            existing.setEnableExpectFeed(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(partial.getEnableExpectFeed()));
        }
        if (partial.getEnableKeywordSearch() != null) {
            existing.setEnableKeywordSearch(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(partial.getEnableKeywordSearch()));
        }
        if (partial.getPendingQueueLimit() != null) {
            existing.setPendingQueueLimit(partial.getPendingQueueLimit());
        }
        if (partial.getPendingQueueResumeLimit() != null) {
            existing.setPendingQueueResumeLimit(partial.getPendingQueueResumeLimit());
        }

        sanitizeBossCollectionLimits(existing, null);
        existing.setUpdatedAt(now);
        bossConfigMapper.updateById(existing);
        return existing;
    }

    private static void mergeExpectedSalary(BossConfigEntity target, BossConfigEntity incoming, BossConfigEntity stored) {
        target.setExpectedSalaryMin(salaryBoundForUpdate(incoming.getExpectedSalaryMin(),
                stored != null ? stored.getExpectedSalaryMin() : null));
        target.setExpectedSalaryMax(salaryBoundForUpdate(incoming.getExpectedSalaryMax(),
                stored != null ? stored.getExpectedSalaryMax() : null));
    }

    private static Integer salaryBoundForUpdate(Integer incoming, Integer stored) {
        if (incoming == null) return stored;
        return incoming > 0 ? incoming : null;
    }

    /**
     * 统一按 CollectionLimitPolicy 对 Boss 采集与风控数量上限做硬边界裁剪与单轮 ≤ 每日联动。
     */
    public static void sanitizeBossCollectionLimits(BossConfigEntity target, BossConfigEntity fallback) {
        if (target == null) return;
        Integer rawInterval = target.getMonitorIntervalMinutes() != null
                ? target.getMonitorIntervalMinutes()
                : (fallback != null ? fallback.getMonitorIntervalMinutes() : null);
        Integer rawMaxScan = target.getMonitorMaxScan() != null
                ? target.getMonitorMaxScan()
                : (fallback != null ? fallback.getMonitorMaxScan() : null);
        Integer rawFullMaxScan = target.getFullMaxScan() != null
                ? target.getFullMaxScan()
                : (fallback != null ? fallback.getFullMaxScan() : null);
        Integer rawDailyDetail = target.getMonitorDailyDetailLimit() != null
                ? target.getMonitorDailyDetailLimit()
                : (fallback != null ? fallback.getMonitorDailyDetailLimit() : null);
        Integer rawMonitorDetail = target.getMonitorDetailClickLimit() != null
                ? target.getMonitorDetailClickLimit()
                : (fallback != null ? fallback.getMonitorDetailClickLimit() : null);
        Integer rawFullDetail = target.getFullDetailClickLimit() != null
                ? target.getFullDetailClickLimit()
                : (fallback != null ? fallback.getFullDetailClickLimit() : null);
        Integer rawCooldown = target.getMonitorDetailCooldownHours() != null
                ? target.getMonitorDetailCooldownHours()
                : (fallback != null ? fallback.getMonitorDetailCooldownHours() : null);
        Integer rawDailyGreet = target.getDailyGreetLimit() != null
                ? target.getDailyGreetLimit()
                : (fallback != null ? fallback.getDailyGreetLimit() : null);
        Integer rawManualBatchDeliver = target.getManualBatchDeliverLimit() != null
                ? target.getManualBatchDeliverLimit()
                : (fallback != null ? fallback.getManualBatchDeliverLimit() : null);
        Integer rawFullRefresh = target.getFullRefreshExisting() != null
                ? target.getFullRefreshExisting()
                : (fallback != null ? fallback.getFullRefreshExisting() : null);
        Integer rawEnableExpect = target.getEnableExpectFeed() != null
                ? target.getEnableExpectFeed()
                : (fallback != null ? fallback.getEnableExpectFeed() : null);
        Integer rawEnableKeyword = target.getEnableKeywordSearch() != null
                ? target.getEnableKeywordSearch()
                : (fallback != null ? fallback.getEnableKeywordSearch() : null);
        Integer rawPendingLimit = target.getPendingQueueLimit() != null
                ? target.getPendingQueueLimit()
                : (fallback != null ? fallback.getPendingQueueLimit() : null);
        Integer rawPendingResume = target.getPendingQueueResumeLimit() != null
                ? target.getPendingQueueResumeLimit()
                : (fallback != null ? fallback.getPendingQueueResumeLimit() : null);

        int safeDaily = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(rawDailyDetail, false);
        int safePendingLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(rawPendingLimit);
        int safePendingResume = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueResumeLimit(rawPendingResume, safePendingLimit);
        target.setMonitorIntervalMinutes(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorIntervalMinutes(rawInterval));
        target.setMonitorMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(rawMaxScan));
        target.setFullMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(rawFullMaxScan));
        target.setMonitorDailyDetailLimit(safeDaily);
        target.setMonitorDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(rawMonitorDetail, false, safeDaily));
        target.setFullDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(rawFullDetail, false, safeDaily));
        target.setFullRefreshExisting(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(rawFullRefresh));
        target.setMonitorDetailCooldownHours(com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(rawCooldown));
        target.setDailyGreetLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDeliverLimit(rawDailyGreet));
        target.setManualBatchDeliverLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampManualBatchDeliverLimit(rawManualBatchDeliver));
        target.setEnableExpectFeed(com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(rawEnableExpect));
        target.setEnableKeywordSearch(rawEnableKeyword == null ? 1 : com.zeqi.worker.utils.CollectionLimitPolicy.normalizeBooleanFlag(rawEnableKeyword));
        target.setPendingQueueLimit(safePendingLimit);
        target.setPendingQueueResumeLimit(safePendingResume);
    }

    /**
     * 删除配置
     */
    public boolean deleteConfig(Long id) {
        return bossConfigMapper.deleteById(id) > 0;
    }

    // ==================== 配置加载方法 ====================

    /**
     * 加载Boss配置
     * 从配置文件和数据库加载完整的Boss配置
     */
    public BossConfig loadBossConfig() {
        // 直接从数据库 boss_config 加载，并将括号列表解析为集合
        BossConfigEntity entity = getFirstConfig();
        BossConfig config = new BossConfig();

        if (entity == null) {
            log.warn("boss_config 表为空，使用默认空配置");
            return config;
        }

        // 文本与布尔/数值
        config.setSayHi(entity.getSayHi());
        config.setDebugger(entity.getDebugger() != null && entity.getDebugger() == 1);
        config.setEnableAI(entity.getEnableAi() != null && entity.getEnableAi() == 1);
        config.setFilterDeadHR(entity.getFilterDeadHr() != null && entity.getFilterDeadHr() == 1);
        config.setSendImgResume(entity.getSendImgResume() != null && entity.getSendImgResume() == 1);
        config.setDefaultResumeId(entity.getDefaultResumeId());
        config.setAllowRepeatChat(Integer.valueOf(1).equals(entity.getAllowRepeatChat()));
        config.setRepeatChatMessages(entity.getRepeatChatMessages() != null
                ? entity.getRepeatChatMessages() : BossConfig.DEFAULT_REPEAT_CHAT_MESSAGES);
        config.setWaitTime(entity.getWaitTime() != null ? String.valueOf(entity.getWaitTime()) : null);

        // 关键词（允许逗号或括号列表），直接解析为列表
        config.setKeywords(com.zeqi.application.scoring.service.PreferenceProfileService
                .splitAndCleanTagList(parseListString(entity.getKeywords())));

        // 将中文名转换为代码，供 Worker 使用
        // 城市：单值或列表，统一转换为代码列表
        config.setCityCode(toCodes("city", parseListString(entity.getCityCode())));
        // 行业/经验/学历/规模/阶段：名称或代码 -> 统一为代码列表
        config.setIndustry(toCodes("industry", parseListString(entity.getIndustry())));
        config.setExperience(toCodes("experience", parseListString(entity.getExperience())));
        config.setDegree(toCodes("degree", parseListString(entity.getDegree())));
        config.setScale(toCodes("scale", parseListString(entity.getScale())));
        config.setStage(toCodes("stage", parseListString(entity.getStage())));

        // 职位类型：统一转换为代码，若为列表取第一个；为空时使用不限代码
        List<String> jobTypeCodes = toCodes("jobType", parseListString(entity.getJobType()));
        String jobTypeCode = null;
        if (!jobTypeCodes.isEmpty()) {
            jobTypeCode = jobTypeCodes.get(0);
        } else if (entity.getJobType() != null && !entity.getJobType().trim().isEmpty()) {
            BossOptionEntity byCode = getOptionByTypeAndCode("jobType", entity.getJobType());
            jobTypeCode = byCode != null && byCode.getCode() != null
                    ? byCode.getCode()
                    : getCodeByTypeAndName("jobType", entity.getJobType());
        }
        if (jobTypeCode == null || jobTypeCode.trim().isEmpty()) {
            jobTypeCode = com.zeqi.worker.utils.Constant.UNLIMITED_CODE;
        }
        config.setJobType(jobTypeCode);
        // 薪资：名称或代码 -> 统一为代码列表（用于URL逗号拼接）
        config.setSalary(toCodes("salary", parseListString(entity.getSalary())));

        // 期望薪资（min,max）
        if (entity.getExpectedSalaryMin() != null || entity.getExpectedSalaryMax() != null) {
            config.setExpectedSalary(java.util.Arrays.asList(
                    entity.getExpectedSalaryMin() != null ? entity.getExpectedSalaryMin() : 0,
                    entity.getExpectedSalaryMax() != null ? entity.getExpectedSalaryMax() : 0
            ));
        }

        // HR不在线状态（括号列表字符串）
        config.setDeadStatus(parseListString(entity.getDeadStatus()));

        // 监控与自动打招呼开关（统一经 CollectionLimitPolicy 做硬上限裁剪与单轮 ≤ 每日联动）
        config.setAutoGreet(Integer.valueOf(1).equals(entity.getAutoGreet()));
        config.setMonitorEnabled(Integer.valueOf(1).equals(entity.getMonitorEnabled()));
        config.setMonitorIntervalMinutes(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorIntervalMinutes(entity.getMonitorIntervalMinutes()));
        String activeHours = (entity.getMonitorActiveHours() != null && !entity.getMonitorActiveHours().isBlank())
                ? entity.getMonitorActiveHours().trim() : BossConfig.DEFAULT_MONITOR_ACTIVE_HOURS;
        config.setMonitorActiveHours(activeHours);
        config.setMonitorMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorMaxScan(entity.getMonitorMaxScan()));
        config.setFullMaxScan(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullMaxScan(entity.getFullMaxScan()));
        int safeDailyDetailLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDetailLimit(entity.getMonitorDailyDetailLimit(), false);
        config.setMonitorDailyDetailLimit(safeDailyDetailLimit);
        config.setMonitorDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampMonitorDetailClickLimit(
                entity.getMonitorDetailClickLimit(), false, safeDailyDetailLimit));
        config.setFullDetailClickLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampFullDetailClickLimit(
                entity.getFullDetailClickLimit(), false, safeDailyDetailLimit));
        config.setFullRefreshExisting(Integer.valueOf(1).equals(entity.getFullRefreshExisting()));
        config.setMonitorDetailCooldownHours(com.zeqi.worker.utils.CollectionLimitPolicy.clampDetailCooldownHours(entity.getMonitorDetailCooldownHours()));
        config.setMonitorRescanGrades(BossConfig.parseRescanGrades(entity.getMonitorRescanGrades()));
        config.setMonitorPreferLatestSort(Integer.valueOf(1).equals(entity.getMonitorPreferLatestSort()));
        config.setDailyGreetLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampDailyDeliverLimit(entity.getDailyGreetLimit()));
        config.setEnableExpectFeed(Integer.valueOf(1).equals(entity.getEnableExpectFeed()));
        config.setEnableKeywordSearch(!Integer.valueOf(0).equals(entity.getEnableKeywordSearch()));
        int safePendingLimit = com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueLimit(entity.getPendingQueueLimit());
        config.setPendingQueueLimit(safePendingLimit);
        config.setPendingQueueResumeLimit(com.zeqi.worker.utils.CollectionLimitPolicy.clampPendingQueueResumeLimit(
                entity.getPendingQueueResumeLimit(), safePendingLimit));

        log.debug("已从 boss_config 加载Boss配置，并完成括号列表解析");
        return config;
    }

    /**
     * 解析括号列表或逗号分隔的字符串为列表，例如 "[a,b,c]" 或 "a,b,c"。
     * 空值返回空列表。
     */
    public List<String> parseListString(String raw) {
        if (raw == null || raw.trim().isEmpty()) return java.util.Collections.emptyList();
        String s = raw.trim();
        if (s.startsWith("[") && s.endsWith("]")) {
            s = s.substring(1, s.length() - 1);
        }
        if (s.trim().isEmpty()) return java.util.Collections.emptyList();
        return java.util.Arrays.stream(s.split(","))
                .map(String::trim)
                // 去除项内可能存在的双引号，兼容 JSON 数组序列化存储
                .map(str -> str.replaceAll("^\"|\"$", ""))
                .filter(str -> !str.isEmpty())
                .collect(Collectors.toList());
    }

    /**
     * 将列表转换为括号列表字符串，例如 [a,b,c]
     */
    public String toBracketListString(List<String> list) {
        if (list == null || list.isEmpty()) return "";
        return "[" + String.join(",", list) + "]";
    }

    /**
     * 规范化：将传入的代码列表转换为名称列表（若传入已是名称则原样返回）。
     */
    public List<String> toNames(String type, List<String> items) {
        if (items == null || items.isEmpty()) return java.util.Collections.emptyList();
        return items.stream().map(it -> {
            // 若是有效code，直接按code查找并取name
            BossOptionEntity byCode = getOptionByTypeAndCode(type, it);
            if (byCode != null && byCode.getName() != null) {
                return byCode.getName();
            }
            // 否则当作name使用（无需转换）
            return it;
        }).collect(Collectors.toList());
    }

    /**
     * 规范化：将传入的名称列表转换为代码列表（若传入已是代码则原样保留）。
     */
    public List<String> toCodes(String type, List<String> items) {
        if (items == null || items.isEmpty()) return java.util.Collections.emptyList();
        return items.stream().map(it -> {
            // 若是有效code，保留
            BossOptionEntity byCode = getOptionByTypeAndCode(type, it);
            if (byCode != null && byCode.getCode() != null) {
                return byCode.getCode();
            }
            // 否则按name查code
            String code = getCodeByTypeAndName(type, it);
            return code != null ? code : "0";
        }).collect(Collectors.toList());
    }

    /**
     * 统一化城市：将 city 值（可能是 code 或 name 或括号列表）转换为『城市中文名』。
     */
    public String normalizeCityToName(String raw) {
        List<String> list = parseListString(raw);
        String first = list.isEmpty() ? (raw == null ? "" : raw.trim()) : list.get(0);
        if (first.isEmpty()) return "";
        BossOptionEntity byCode = getOptionByTypeAndCode("city", first);
        if (byCode != null && byCode.getName() != null) return byCode.getName();
        // 已是中文名
        return first;
    }

    // ==================== Blacklist相关方法 ====================

    /**
     * 根据类型获取黑名单列表
     *
     * @param type 类型 (company/recruiter/job)
     * @return 黑名单值集合
     */
    public Set<String> getBlacklistByType(String type) {
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(BlacklistEntity::getType, type);
        List<BlacklistEntity> list = blacklistMapper.selectList(wrapper);
        return list.stream()
                .map(BlacklistEntity::getValue)
                .collect(Collectors.toSet());
    }

    /**
     * 获取所有公司黑名单
     */
    public Set<String> getBlackCompanies() {
        return getBlacklistByType("company");
    }

    /**
     * 获取所有招聘者黑名单
     */
    public Set<String> getBlackRecruiters() {
        return getBlacklistByType("recruiter");
    }

    /** 不可变四类全局黑名单快照（公司 / 岗位标题与标签 / 岗位正文严查 / 招聘者姓名与职位），附带单调版本号供并发任务即时刷新。 */
    public record BlacklistSnapshot(
            Set<String> companies,
            Set<String> jobs,
            Set<String> jobContents,
            Set<String> recruiters,
            long version
    ) {
        public static final BlacklistSnapshot EMPTY =
                new BlacklistSnapshot(Set.of(), Set.of(), Set.of(), Set.of(), 0L);

        public BlacklistSnapshot {
            companies = safeCopySet(companies);
            jobs = safeCopySet(jobs);
            jobContents = safeCopySet(jobContents);
            recruiters = safeCopySet(recruiters);
        }

        private static Set<String> safeCopySet(Set<String> src) {
            if (src == null || src.isEmpty()) return Set.of();
            java.util.LinkedHashSet<String> copy = new java.util.LinkedHashSet<>();
            for (String item : src) {
                if (item != null && !item.isBlank()) {
                    copy.add(item);
                }
            }
            return copy.isEmpty() ? Set.of() : Collections.unmodifiableSet(copy);
        }

        public boolean hasJobContentRules() {
            return !jobContents.isEmpty();
        }

        public boolean isEmpty() {
            return companies.isEmpty() && jobs.isEmpty() && jobContents.isEmpty() && recruiters.isEmpty();
        }
    }

    private final AtomicLong blacklistVersion = new AtomicLong(1L);

    public long getBlacklistVersion() {
        return blacklistVersion.get();
    }

    /**
     * 实时读取全部四类全局黑名单快照；任意一类读库异常均直接抛出，交由调用方按 fail-closed 降级处理，绝不静默清空放行。
     */
    public BlacklistSnapshot loadLiveBlacklistSnapshot() {
        long ver = blacklistVersion.get();
        return new BlacklistSnapshot(
                getBlackCompanies(),
                getBlackJobs(),
                getBlackJobContents(),
                getBlackRecruiters(),
                ver
        );
    }

    /**
     * 兼容真实 Spring Bean 与单测 Mockito Mock 的实时快照读取入口：
     * - 真实实例（version > 0）走 loadLiveBlacklistSnapshot()；
     * - Mock 实例（未 stub 版本号返回 0）直接调用四个实时 getter，确保单测中途变更或模拟异常均能即时生效。
     */
    public static BlacklistSnapshot fetchLiveBlacklistSnapshot(BossService bossService) {
        if (bossService == null) return BlacklistSnapshot.EMPTY;
        long ver = bossService.getBlacklistVersion();
        if (ver > 0L) {
            BlacklistSnapshot snap = bossService.loadLiveBlacklistSnapshot();
            if (snap != null) return snap;
        }
        return new BlacklistSnapshot(
                bossService.getBlackCompanies(),
                bossService.getBlackJobs(),
                bossService.getBlackJobContents(),
                bossService.getBlackRecruiters(),
                ver
        );
    }

    /**
     * 获取所有职位黑名单（匹配岗位标题与标签）
     */
    public Set<String> getBlackJobs() {
        return getBlacklistByType("job");
    }

    /**
     * 获取所有岗位正文严查黑名单（匹配岗位标题、标签与职位说明正文，带否定句与英文词边界保护）
     */
    public Set<String> getBlackJobContents() {
        return getBlacklistByType("job_content");
    }

    private static final Pattern BLACKLIST_GENERAL_SPLIT_PATTERN = Pattern.compile("[,，、;；\\r\\n]+");
    /** 公司名称与招聘者姓名/职位可能合法包含英文逗号（如 "Apple, Inc."、"Smith, John"），仅按中文顿号、中文逗号、分号与换行拆分 */
    private static final Pattern BLACKLIST_PRESERVE_ASCII_COMMA_SPLIT_PATTERN = Pattern.compile("[，、;；\\r\\n]+");
    private static final Pattern BLACKLIST_CONTROL_CHARS = Pattern.compile("[\\u0000-\\u0008\\u000B\\u000C\\u000E-\\u001F\\u007F\\u200B-\\u200D\\uFEFF]");
    /** Java String.strip() 不清除 U+00A0/U+2007/U+202F 等不换行空格，统一归一为半角空格后再 strip */
    private static final Pattern BLACKLIST_NBSP_CHARS = Pattern.compile("[\\u00A0\\u2007\\u202F]");

    private static String normalizeBlacklistToken(String raw) {
        if (raw == null) return "";
        String noCtrl = BLACKLIST_CONTROL_CHARS.matcher(raw).replaceAll("");
        return BLACKLIST_NBSP_CHARS.matcher(noCtrl).replaceAll(" ").strip();
    }

    public record BlacklistAddOutcome(List<String> added, List<String> skipped) {
        public boolean hasAdded() {
            return added != null && !added.isEmpty();
        }
    }

    public static String normalizeBlacklistType(String rawType) {
        if (rawType == null || rawType.isBlank()) return "company";
        String normalized = rawType.strip().toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "company", "job", "job_content", "recruiter" -> normalized;
            default -> normalized;
        };
    }

    /**
     * 按黑名单类型拆分多词输入并忽略英文大小写去重（保留首次出现的写法，同时使用 strip 去除全角空格等 Unicode 空白）：
     * - job / job_content：按中英文逗号、中文顿号、中英文分号与换行拆分；
     * - company / recruiter：按中文顿号、中文逗号、中英文分号与换行拆分，保留外企英文名及英文姓名/头衔中的半角逗号。
     */
    public static List<String> splitBlacklistInput(String rawType, String rawValue) {
        if (rawValue == null || rawValue.isBlank()) return List.of();
        String normType = normalizeBlacklistType(rawType);
        Pattern splitter = ("company".equals(normType) || "recruiter".equals(normType))
                ? BLACKLIST_PRESERVE_ASCII_COMMA_SPLIT_PATTERN
                : BLACKLIST_GENERAL_SPLIT_PATTERN;
        java.util.LinkedHashMap<String, String> dedup = new java.util.LinkedHashMap<>();
        for (String part : splitter.split(rawValue)) {
            String clean = normalizeBlacklistToken(part);
            if (clean.isEmpty()) continue;
            dedup.putIfAbsent(clean.toLowerCase(Locale.ROOT), clean);
        }
        return new ArrayList<>(dedup.values());
    }

    /**
     * 添加黑名单（自动拆词并按同类型忽略大小写逐词去重）。
     *
     * @param type  类型
     * @param value 值（可包含多词分隔符）
     * @return 是否至少新增了 1 条
     */
    public boolean addBlacklist(String type, String value) {
        return addBlacklistExpanded(type, value).hasAdded();
    }

    /**
     * 拆分并增量添加黑名单，返回实际新增项与因重复跳过的项。
     */
    public BlacklistAddOutcome addBlacklistExpanded(String type, String value) {
        List<String> terms = splitBlacklistInput(type, value);
        if (terms.isEmpty()) {
            return new BlacklistAddOutcome(List.of(), List.of());
        }
        String normType = normalizeBlacklistType(type);
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(BlacklistEntity::getType, normType);
        List<BlacklistEntity> existing = blacklistMapper.selectList(wrapper);
        Set<String> existingLower = new HashSet<>();
        if (existing != null) {
            for (BlacklistEntity row : existing) {
                if (row == null || row.getValue() == null) continue;
                String v = normalizeBlacklistToken(row.getValue());
                if (!v.isEmpty()) {
                    existingLower.add(v.toLowerCase(Locale.ROOT));
                }
            }
        }

        List<String> added = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        LocalDateTime now = LocalDateTime.now();
        for (String term : terms) {
            String lower = term.toLowerCase(Locale.ROOT);
            if (!existingLower.add(lower)) {
                skipped.add(term);
                continue;
            }
            BlacklistEntity entity = new BlacklistEntity();
            entity.setType(normType);
            entity.setValue(term);
            entity.setCreatedAt(now);
            entity.setUpdatedAt(now);
            if (blacklistMapper.insert(entity) > 0) {
                added.add(term);
            } else {
                skipped.add(term);
            }
        }
        if (!added.isEmpty()) {
            blacklistVersion.incrementAndGet();
        }
        return new BlacklistAddOutcome(List.copyOf(added), List.copyOf(skipped));
    }

    /**
     * 幂等清洗历史存量中的粘连黑名单条目（如「暖通、机电、PLC、NPU」）及同类型大小写重复项：
     * 先按类型拆词补插缺失子词，再删除原粘连/重复旧行，确保升级后立即生效且绝不丢失有效规则。
     *
     * @return 发生拆解或去重清理的旧条目数（0 表示当前库已干净）
     */
    public int sanitizeLegacyCompositeBlacklist() {
        List<BlacklistEntity> all = blacklistMapper.selectList(null);
        if (all == null || all.isEmpty()) return 0;

        Map<String, List<BlacklistEntity>> byType = new java.util.LinkedHashMap<>();
        for (BlacklistEntity row : all) {
            if (row == null) continue;
            String normType = normalizeBlacklistType(row.getType());
            byType.computeIfAbsent(normType, k -> new ArrayList<>()).add(row);
        }

        int cleanedRows = 0;
        LocalDateTime now = LocalDateTime.now();
        for (Map.Entry<String, List<BlacklistEntity>> entry : byType.entrySet()) {
            String type = entry.getKey();
            List<BlacklistEntity> rows = entry.getValue();
            // 优先保留已有独立词的原写法，再补入粘连串拆出的子词
            java.util.LinkedHashMap<String, String> desiredByLower = new java.util.LinkedHashMap<>();
            List<Long> idsToDelete = new ArrayList<>();
            Set<String> keptCleanLower = new HashSet<>();

            for (BlacklistEntity row : rows) {
                String rawVal = row.getValue() != null ? row.getValue() : "";
                List<String> parts = splitBlacklistInput(type, rawVal);
                boolean isSingleClean = parts.size() == 1
                        && parts.get(0).equals(rawVal)
                        && type.equals(row.getType());
                if (isSingleClean) {
                    String lower = parts.get(0).toLowerCase(Locale.ROOT);
                    if (keptCleanLower.add(lower)) {
                        desiredByLower.putIfAbsent(lower, parts.get(0));
                    } else if (row.getId() != null) {
                        // 同类型大小写重复的冗余旧行
                        idsToDelete.add(row.getId());
                    }
                } else {
                    for (String part : parts) {
                        desiredByLower.putIfAbsent(part.toLowerCase(Locale.ROOT), part);
                    }
                    if (row.getId() != null) {
                        idsToDelete.add(row.getId());
                    }
                }
            }

            if (idsToDelete.isEmpty()) continue;

            // 先插入尚未以独立行存在的子词，避免中途异常丢失规则
            for (Map.Entry<String, String> target : desiredByLower.entrySet()) {
                if (keptCleanLower.contains(target.getKey())) continue;
                BlacklistEntity inserted = new BlacklistEntity();
                inserted.setType(type);
                inserted.setValue(target.getValue());
                inserted.setCreatedAt(now);
                inserted.setUpdatedAt(now);
                blacklistMapper.insert(inserted);
                keptCleanLower.add(target.getKey());
            }
            for (Long oldId : idsToDelete) {
                blacklistMapper.deleteById(oldId);
                cleanedRows++;
            }
        }

        if (cleanedRows > 0) {
            blacklistVersion.incrementAndGet();
            log.info("已幂等清洗全局黑名单中的历史粘连/重复条目（清理 {} 条旧记录并拆分为独立子词）", cleanedRows);
        }
        return cleanedRows;
    }

    /**
     * 批量添加黑名单
     *
     * @param type   类型
     * @param values 值集合
     */
    public void addBlacklistBatch(String type, Set<String> values) {
        values.forEach(value -> addBlacklist(type, value));
    }

    /**
     * 删除黑名单
     *
     * @param type  类型
     * @param value 值
     * @return 是否成功
     */
    public boolean removeBlacklist(String type, String value) {
        LambdaQueryWrapper<BlacklistEntity> wrapper = new LambdaQueryWrapper<>();
        wrapper.eq(BlacklistEntity::getType, type)
                .eq(BlacklistEntity::getValue, value);
        boolean removed = blacklistMapper.delete(wrapper) > 0;
        if (removed) {
            blacklistVersion.incrementAndGet();
        }
        return removed;
    }

    /**
     * 获取所有黑名单
     *
     * @return 所有黑名单实体
     */
    public List<BlacklistEntity> getAllBlacklist() {
        return blacklistMapper.selectList(null);
    }

    // ==================== boss_data（岗位数据）相关方法 ====================

    /** 扫描准备和手动刷新时，使用启动迁移补齐历史库的观测列。 */
    public void ensureBossDataColumnOrder() {
        if (dataSource == null) return;
        try (Connection conn = dataSource.getConnection();
             Statement stmt = conn.createStatement()) {
            ScoringSchemaInitializer.ensureBossObservationColumns(stmt);
        } catch (Exception e) {
            log.warn("校验 boss_data 观测列失败：{}", e.getMessage());
        }
    }

    /**
     * 判断岗位是否已存在（相同 encrypt_id AND encrypt_user_id）
     */
    public boolean existsBossJob(String encryptId, String encryptUserId) {
        if (encryptId == null || encryptUserId == null) return false;
        QueryWrapper<BossJobDataEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("encrypt_id", encryptId)
                .eq("encrypt_user_id", encryptUserId)
                .last("LIMIT 1");
        Long count = bossJobDataMapper.selectCount(wrapper);
        return count != null && count > 0;
    }

    /**
     * 仅根据 encrypt_id 判断是否存在（当 encrypt_user_id 缺失时的降级策略）
     */
    public boolean existsBossJobByEncryptId(String encryptId) {
        if (encryptId == null) return false;
        QueryWrapper<BossJobDataEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("encrypt_id", encryptId)
                .last("LIMIT 1");
        Long count = bossJobDataMapper.selectCount(wrapper);
        return count != null && count > 0;
    }

    /**
     * 补充单条岗位的求职方向归属（仅增量合并 track_ids_json，绝不修改 updated_at 或投递状态）。
     */
    public boolean attachTrackId(Long rowId, Long trackId) {
        if (dataSource == null || rowId == null || trackId == null || trackId <= 0) return false;
        try (Connection conn = dataSource.getConnection()) {
            String existing = null;
            try (java.sql.PreparedStatement qps = conn.prepareStatement("SELECT track_ids_json FROM boss_data WHERE id = ?")) {
                qps.setLong(1, rowId);
                try (ResultSet rs = qps.executeQuery()) {
                    if (!rs.next()) return false;
                    existing = rs.getString(1);
                }
            }
            String merged = com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(existing, trackId);
            if (merged == null || merged.equals(existing)) {
                return true;
            }
            try (java.sql.PreparedStatement ps = conn.prepareStatement("UPDATE boss_data SET track_ids_json = ? WHERE id = ?")) {
                ps.setString(1, merged);
                ps.setLong(2, rowId);
                return ps.executeUpdate() > 0;
            }
        } catch (Exception e) {
            log.warn("补充 Boss 岗位方向归属失败 (id={}, trackId={}): {}", rowId, trackId, e.getMessage());
            return false;
        }
    }

    /**
     * 在同一写事务中判重并插入。招聘者未知时仅阻止重复新增，不将详情归给任意一位招聘者。
     */
    public boolean insertBossJob(BossJobDataEntity entity) {
        if (entity == null || entity.getEncryptId() == null || entity.getEncryptId().isBlank()) return false;
        var transactionManager = dataSource == null ? null : new DataSourceTransactionManager(dataSource);
        return ScoringWriteLock.executeInWriteTransaction(transactionManager,
                () -> new JdbcTemplate(dataSource).update("UPDATE boss_data SET id = id WHERE 1 = 0"),
                () -> insertNewBossJob(entity));
    }

    private boolean insertNewBossJob(BossJobDataEntity entity) {
        String encryptId = entity.getEncryptId().trim();
        String recruiterId = entity.getEncryptUserId();
        if (recruiterId != null) recruiterId = recruiterId.trim();
        if (recruiterId == null || recruiterId.isEmpty()) {
            if (existsBossJobByEncryptId(encryptId)) return false;
            recruiterId = null;
        } else if (existsBossJob(encryptId, recruiterId)) {
            return false;
        }
        entity.setEncryptId(encryptId);
        entity.setEncryptUserId(recruiterId);
        LocalDateTime now = LocalDateTime.now();
        entity.setCreatedAt(now);
        entity.setUpdatedAt(now);
        if (entity.getFirstSeenAt() == null) {
            entity.setFirstSeenAt(now);
        }
        if (entity.getLastSeenAt() == null) {
            entity.setLastSeenAt(now);
        }
        if (entity.getSeenCount() == null || entity.getSeenCount() <= 0) {
            entity.setSeenCount(1);
        }
        if (entity.getObservationStatus() == null || entity.getObservationStatus().isBlank()) {
            entity.setObservationStatus(isClosedRecruitmentStatus(entity.getRecruitmentStatus())
                    ? OBS_CLOSED_CONFIRMED : OBS_ACTIVE);
        }
        if (entity.getLastDetailFetchedAt() == null && entity.getJobDescription() != null && !entity.getJobDescription().isBlank()) {
            entity.setLastDetailFetchedAt(now);
        }
        if (OBS_CLOSED_CONFIRMED.equals(entity.getObservationStatus()) && entity.getClosedAt() == null) {
            entity.setClosedAt(now);
        }
        if (entity.getUserIgnored() == null) {
            entity.setUserIgnored(OBS_IGNORED.equals(entity.getObservationStatus()) ? 1 : 0);
        }
        if (entity.getIsBaseline() == null) {
            entity.setIsBaseline(0);
        }
        if (entity.getHrActiveStatus() != null && !entity.getHrActiveStatus().isBlank()) {
            entity.setHrStatusObservedAt(now);
        }
        if (entity.getSourceType() == null || entity.getSourceType().isBlank()) {
            entity.setSourceType(com.zeqi.application.scoring.platform.CanonicalJob.SOURCE_KEYWORD_SEARCH);
        }
        if (entity.getIsPlatformFavorite() == null) {
            entity.setIsPlatformFavorite(0);
        }
        return bossJobDataMapper.insert(entity) > 0;
    }

    /**
     * 生成 Boss 岗位的稳定业务键（对齐现有 encrypt_id + encrypt_user_id 去重语义）
     */
    public static String buildBossJobKey(BossJobDataEntity entity) {
        if (entity == null) return "";
        return buildBossJobKey(entity.getEncryptId(), entity.getEncryptUserId(), entity.getId());
    }

    public static String buildBossJobKey(String encryptId, String encryptUserId, Long fallbackId) {
        String eid = encryptId == null ? "" : encryptId.trim();
        String uid = encryptUserId == null ? "" : encryptUserId.trim();
        if (!eid.isEmpty() && !uid.isEmpty()) {
            return eid + ":" + uid;
        }
        if (!eid.isEmpty()) {
            return eid;
        }
        return fallbackId != null ? "row:" + fallbackId : "";
    }

    public static boolean isClosedRecruitmentStatus(String recruitmentStatus) {
        if (recruitmentStatus == null || recruitmentStatus.isBlank()) return false;
        String s = recruitmentStatus.trim();
        return s.contains("暂停") || s.contains("关闭") || s.contains("下线") || s.contains("停止") || s.contains("结束");
    }

    public static boolean isManuallyArchived(BossJobDataEntity job) {
        return job != null && job.getUserArchived() != null && job.getUserArchived() > ARCHIVE_NONE;
    }

    public static boolean isHardManualArchived(BossJobDataEntity job) {
        return job != null && Integer.valueOf(ARCHIVE_MANUAL_CLOSED).equals(job.getUserArchived());
    }

    public static boolean isStaleArchived(BossJobDataEntity job) {
        return job != null && Integer.valueOf(ARCHIVE_STALE_FOLDED).equals(job.getUserArchived());
    }

    public static boolean isObjectivePlatformClosed(BossJobDataEntity job) {
        if (job == null) return false;
        return OBS_CLOSED_CONFIRMED.equals(job.getObservationStatus())
                || isClosedRecruitmentStatus(job.getRecruitmentStatus());
    }

    public static String recentHrStatus(BossJobDataEntity job, LocalDateTime now) {
        return job == null ? "" : recentHrStatus(job.getHrActiveStatus(), job.getHrStatusObservedAt(), now);
    }

    /**
     * 按真实经过天数对正向 HR 活跃证据做自然阶梯衰减（而非 24h 一刀切归零）：
     * - 刚刚/在线/今日/小时：0~1 天保持高热（rank 4），1~3 天自然降级为「3日内活跃」，3~7 天降级为「本周活跃」，超过 7 天视为过期；
     * - 3日内活跃：0~3 天保持，3~7 天降级为「本周活跃」，超过 7 天视为过期；
     * - 本周活跃 / 近期活跃：0~7 天有效，超过 7 天视为过期；
     * - 已观测到的偏冷状态（2周/本月/数月/半年前等，rank < 3）保留至下次详情刷新。
     */
    public static String recentHrStatus(String status, LocalDateTime observedAt, LocalDateTime now) {
        if (status == null) return "";
        int rank = JobChangeLogService.hrHeatRank(status);
        if (rank < 3) return status;
        if (observedAt == null) return "";
        LocalDateTime reference = now != null ? now : LocalDateTime.now();
        if (observedAt.isBefore(reference.minusDays(7))) {
            return "";
        }
        if (rank == 4) {
            if (!observedAt.isBefore(reference.minusDays(1))) {
                return status;
            }
            if (!observedAt.isBefore(reference.minusDays(3))) {
                return "3日内活跃";
            }
            return "本周活跃";
        }
        if (status.contains("3日")) {
            return !observedAt.isBefore(reference.minusDays(3)) ? status : "本周活跃";
        }
        return status;
    }

    /**
     * 判断该岗位是否曾观测到正向 HR 活跃状态，但观测时间已超过 7 天（或缺失观测时间）需复扫续鲜。
     */
    public static boolean isExpiredPositiveHrStatus(BossJobDataEntity job, LocalDateTime now) {
        if (job == null) return false;
        String raw = job.getHrActiveStatus();
        if (JobChangeLogService.hrHeatRank(raw) < 3) return false;
        return recentHrStatus(raw, job.getHrStatusObservedAt(), now).isEmpty();
    }

    public static boolean isPlatformClosed(BossJobDataEntity job) {
        if (job == null) return false;
        return isManuallyArchived(job) || isObjectivePlatformClosed(job);
    }

    public static boolean isUserIgnored(BossJobDataEntity job) {
        if (job == null) return false;
        return (job.getUserIgnored() != null && job.getUserIgnored() == 1)
                || OBS_IGNORED.equals(job.getObservationStatus());
    }

    public static boolean isBaselineJob(BossJobDataEntity job) {
        return job != null && Integer.valueOf(1).equals(job.getIsBaseline());
    }

    public static boolean isPlatformMarkedFresh(BossJobDataEntity job) {
        if (job == null || job.getRecruitmentStatus() == null) return false;
        String s = job.getRecruitmentStatus().trim();
        return s.contains("最新") || s.contains("新发布");
    }

    /**
     * 返回单个岗位自身最近一次确认在招的观测时间：取列表扫描时间（last_seen_at）与实测确认在招时间（last_verified_active_at）的较新者。
     * 注意：绝不使用含失败尝试的 last_detail_fetched_at，且此值仅用于判断该岗位自身新鲜度，绝不可当作平台/关键词列表复扫时间使用。
     */
    public static LocalDateTime effectiveLatestObservationAt(BossJobDataEntity job) {
        if (job == null) return null;
        LocalDateTime listSeen = job.getLastSeenAt();
        LocalDateTime verifiedActive = job.getLastVerifiedActiveAt();
        if (listSeen != null && verifiedActive != null) {
            return verifiedActive.isAfter(listSeen) ? verifiedActive : listSeen;
        }
        if (listSeen != null) return listSeen;
        return verifiedActive;
    }

    /**
     * 综合客观平台关闭、用户手动归档、久未见本地软收起、用户手动忽略，
     * 以及基于当前 unseenWarnDays 与自身最新观测时间（max(last_seen_at, last_detail_fetched_at)）的新鲜度，
     * 动态推导岗位的有效观测状态：
     * 1. 客观停招与手动确认停招（user_archived=1）优先级最高，返回 CLOSED_CONFIRMED；
     * 2. 久未见本地软收起（user_archived=2）独立返回 STALE_ARCHIVED（不冒充已停招，支持后续勾选实测核验）；
     * 3. 用户手动忽略独立保留；
     * 4. 其余按最新观测时间与当前窗口实时推导 ACTIVE / UNSEEN_RECENTLY（调长或调短窗口均即时生效）。
     */
    public static String resolveEffectiveObservationStatus(BossJobDataEntity job, int unseenWarnDays, LocalDateTime now) {
        if (job == null) return OBS_ACTIVE;
        if (isObjectivePlatformClosed(job) || isHardManualArchived(job)) {
            return OBS_CLOSED_CONFIRMED;
        }
        if (isStaleArchived(job)) {
            return OBS_STALE_ARCHIVED;
        }
        if (isUserIgnored(job)) {
            return OBS_IGNORED;
        }
        LocalDateTime latestObserved = effectiveLatestObservationAt(job);
        if (latestObserved != null && now != null) {
            LocalDateTime cutoff = now.minusDays(Math.max(1, unseenWarnDays));
            return latestObserved.isBefore(cutoff) ? OBS_UNSEEN_RECENTLY : OBS_ACTIVE;
        }
        return OBS_ACTIVE;
    }

    /**
     * 监控/全量扫描再次命中库中已有岗位时，刷新独立观测字段。
     * <p>
     * 严格约束：
     * 1. 绝不修改 updated_at 与 delivery_status，避免昨日已投递岗位被误计入今日打招呼额度；
     * 2. 若本次未拿到招聘状态（空字符串），绝不将已确认关闭（CLOSED_CONFIRMED）洗白为 ACTIVE；
     * 3. 用户手动忽略状态（user_ignored / IGNORED）保持不变；
     * 4. 精准定位唯一记录，避免同 encrypt_id 多招聘者场景下串写多行。
     */
    public int recordBossJobObservation(
            String encryptId,
            String encryptUserId,
            String hrActiveStatus,
            String recruitmentStatus,
            String salary,
            String jobLabels
    ) {
        return recordBossJobObservation(encryptId, encryptUserId, hrActiveStatus, recruitmentStatus, salary, jobLabels, LocalDateTime.now());
    }

    public int recordBossJobObservation(
            String encryptId,
            String encryptUserId,
            String hrActiveStatus,
            String recruitmentStatus,
            String salary,
            String jobLabels,
            LocalDateTime observedAt
    ) {
        if (dataSource == null || encryptId == null || encryptId.isBlank()) {
            return 0;
        }
        LocalDateTime ts = observedAt != null ? observedAt : LocalDateTime.now();
        String isoTs = ts.toString();
        String trimmedRecruit = recruitmentStatus != null ? recruitmentStatus.trim() : "";
        boolean hasExplicitStatus = !trimmedRecruit.isEmpty();
        boolean closed = isClosedRecruitmentStatus(trimmedRecruit);

        String trimmedHrStatus = hrActiveStatus != null ? hrActiveStatus.trim() : "";
        String updateByIdSql = "UPDATE boss_data SET " +
                "first_seen_at = COALESCE(first_seen_at, created_at, ?), " +
                "last_seen_at = ?, " +
                "seen_count = COALESCE(seen_count, 0) + 1, " +
                "observation_status = CASE " +
                "  WHEN ? = 1 THEN '" + OBS_CLOSED_CONFIRMED + "' " +
                "  WHEN observation_status = '" + OBS_IGNORED + "' THEN '" + OBS_IGNORED + "' " +
                "  WHEN ? = 0 AND observation_status = '" + OBS_CLOSED_CONFIRMED + "' THEN '" + OBS_CLOSED_CONFIRMED + "' " +
                "  ELSE '" + OBS_ACTIVE + "' END, " +
                "user_ignored = CASE " +
                "  WHEN observation_status = '" + OBS_IGNORED + "' THEN 1 " +
                "  ELSE COALESCE(user_ignored, 0) END, " +
                "user_archived = CASE " +
                "  WHEN COALESCE(user_archived, 0) = " + ARCHIVE_STALE_FOLDED + " THEN " + ARCHIVE_NONE + " " +
                "  ELSE COALESCE(user_archived, 0) END, " +
                "hr_status_observed_at = CASE WHEN NULLIF(?, '') IS NOT NULL THEN ? ELSE hr_status_observed_at END, " +
                "hr_active_status = COALESCE(NULLIF(?, ''), hr_active_status), " +
                "recruitment_status = COALESCE(NULLIF(?, ''), recruitment_status), " +
                "salary = COALESCE(NULLIF(?, ''), salary), " +
                "job_labels = COALESCE(NULLIF(?, ''), job_labels) " +
                "WHERE id = ?";

        try (Connection conn = dataSource.getConnection()) {
            List<Long> targetIds = resolveObservationTargetIds(conn, encryptId.trim(),
                    encryptUserId != null ? encryptUserId.trim() : "");
            if (targetIds.isEmpty()) {
                return 0;
            }
            int updated = 0;
            try (java.sql.PreparedStatement ps = conn.prepareStatement(updateByIdSql)) {
                for (Long targetId : targetIds) {
                    ps.setString(1, isoTs);
                    ps.setString(2, isoTs);
                    ps.setInt(3, closed ? 1 : 0);
                    ps.setInt(4, hasExplicitStatus ? 1 : 0);
                    ps.setString(5, trimmedHrStatus);
                    ps.setString(6, isoTs);
                    ps.setString(7, trimmedHrStatus);
                    ps.setString(8, trimmedRecruit);
                    ps.setString(9, salary != null ? salary.trim() : "");
                    ps.setString(10, jobLabels != null ? jobLabels.trim() : "");
                    ps.setLong(11, targetId);
                    updated += ps.executeUpdate();
                }
            }
            return updated;
        } catch (Exception e) {
            log.warn("刷新Boss岗位观测记录失败 (encryptId={}): {}", encryptId, e.getMessage());
            return 0;
        }
    }

    /**
     * 当再次扫到老岗位且原记录缺失经纬度或商圈时，安全补全地理坐标（绝不修改 updated_at 与投递状态）。
     */
    public int backfillBossJobGeoIfMissing(
            String encryptId,
            String encryptUserId,
            Double longitude,
            Double latitude,
            String businessDistrict,
            String geoSource
    ) {
        if (dataSource == null || encryptId == null || encryptId.isBlank()) {
            return 0;
        }
        boolean hasCoord = longitude != null && latitude != null;
        String trimmedBiz = businessDistrict != null ? businessDistrict.trim() : "";
        if (!hasCoord && trimmedBiz.isEmpty()) {
            return 0;
        }
        String src = (geoSource != null && !geoSource.isBlank()) ? geoSource.trim() : "BOSS_RAW";
        String sql = "UPDATE boss_data SET " +
                "longitude = COALESCE(longitude, ?), " +
                "latitude = COALESCE(latitude, ?), " +
                "business_district = COALESCE(NULLIF(business_district, ''), NULLIF(?, '')), " +
                "geo_source = CASE WHEN longitude IS NULL AND ? IS NOT NULL THEN ? ELSE COALESCE(NULLIF(geo_source, ''), ?) END " +
                "WHERE id = ?";
        try (Connection conn = dataSource.getConnection()) {
            List<Long> targetIds = resolveObservationTargetIds(conn, encryptId.trim(),
                    encryptUserId != null ? encryptUserId.trim() : "");
            if (targetIds.isEmpty()) return 0;
            int updated = 0;
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                for (Long targetId : targetIds) {
                    if (hasCoord) {
                        ps.setDouble(1, longitude);
                        ps.setDouble(2, latitude);
                        ps.setDouble(4, longitude);
                    } else {
                        ps.setNull(1, java.sql.Types.REAL);
                        ps.setNull(2, java.sql.Types.REAL);
                        ps.setNull(4, java.sql.Types.REAL);
                    }
                    ps.setString(3, trimmedBiz);
                    ps.setString(5, src);
                    ps.setString(6, hasCoord ? src : "");
                    ps.setLong(7, targetId);
                    updated += ps.executeUpdate();
                }
            }
            return updated;
        } catch (Exception e) {
            log.warn("回填Boss岗位地理坐标失败 (encryptId={}): {}", encryptId, e.getMessage());
            return 0;
        }
    }

    /**
     * 按主键 ID 写入地理编码补全后的精准坐标（绝不修改 updated_at 与投递状态）。
     */
    public boolean updateBossJobGeoById(
            Long id,
            String expectedAddress,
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
        String sql = "UPDATE boss_data SET " +
                "longitude = ?, latitude = ?, " +
                "business_district = COALESCE(NULLIF(business_district, ''), NULLIF(?, '')), " +
                "geo_source = ? " +
                "WHERE id = ? AND TRIM(COALESCE(company_address, '')) = ? "
                        + "AND COALESCE(geo_source, '') <> 'BOSS_RAW' "
                        + "AND (longitude IS NULL OR latitude IS NULL OR geo_source = 'AMAP_ESTIMATED')";
        try (Connection conn = dataSource.getConnection();
             java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setDouble(1, longitude);
            ps.setDouble(2, latitude);
            ps.setString(3, trimmedBiz);
            ps.setString(4, src);
            ps.setLong(5, id);
            ps.setString(6, expectedAddress == null ? "" : expectedAddress.trim());
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("写入Boss岗位坐标失败 (id={}): {}", id, e.getMessage());
            return false;
        }
    }

    /**
     * 统计今日已消耗的详情页点击/抓取次数（用于每日低风控详情预算软上限）。
     */
    public int countTodayDetailFetches() {
        return detailAttempts(java.time.LocalDate.now());
    }

    public int detailAttempts(java.time.LocalDate day) {
        if (dataSource == null) return 0;
        return new JdbcTemplate(dataSource).query(
                "SELECT attempts FROM boss_detail_budget WHERE day = ?",
                rs -> rs.next() ? rs.getInt(1) : 0, day.toString());
    }

    public boolean reserveDetailAttempt(java.time.LocalDate day, int limit) {
        if (dataSource == null || limit <= 0) return false;
        return new JdbcTemplate(dataSource).update("""
                INSERT INTO boss_detail_budget (day, attempts) VALUES (?, 1)
                ON CONFLICT(day) DO UPDATE SET attempts = attempts + 1 WHERE attempts < ?
                """, day.toString(), limit) == 1;
    }

    public int getDetailCursor(String scope) {
        return new JdbcTemplate(dataSource).query("SELECT next_index FROM boss_detail_cursor WHERE scope = ?",
                rs -> rs.next() ? rs.getInt(1) : 0, scope);
    }

    public void setDetailCursor(String scope, int index) {
        new JdbcTemplate(dataSource).update("""
                INSERT INTO boss_detail_cursor (scope, next_index) VALUES (?, ?)
                ON CONFLICT(scope) DO UPDATE SET next_index = excluded.next_index
                """, scope, index);
    }

    public static final String UNTAGGED_SOURCE_KEYWORD = "__UNTAGGED__";
    public static final String UNTAGGED_SOURCE_KEYWORD_LABEL = "未标记来源词";

    /**
     * 解析 boss_data.search_keywords（支持 JSON 数组或逗号分隔回退），保持顺序且大小写不敏感去重。
     */
    public static List<String> parseSearchKeywords(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptyList();
        }
        String trimmed = raw.trim();
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        if (trimmed.startsWith("[")) {
            try {
                org.json.JSONArray arr = new org.json.JSONArray(trimmed);
                for (int i = 0; i < arr.length(); i++) {
                    String item = arr.optString(i, null);
                    addUniqueKeyword(out, seen, item);
                }
                return out;
            } catch (Exception ignore) {
                // fall through to CSV split
            }
        }
        for (String part : trimmed.split("[,，、;；|]")) {
            addUniqueKeyword(out, seen, part);
        }
        return out;
    }

    /**
     * 将本次扫描命中的搜索词合并进已有 JSON 数组（保留顺序、大小写不敏感去重）。
     */
    public static String mergeSearchKeywordsJson(String existingRaw, String newKeyword) {
        List<String> list = new ArrayList<>(parseSearchKeywords(existingRaw));
        Set<String> seen = new HashSet<>();
        for (String existing : list) {
            seen.add(existing.toLowerCase(Locale.ROOT));
        }
        addUniqueKeyword(list, seen, newKeyword);
        if (list.isEmpty()) {
            return null;
        }
        org.json.JSONArray arr = new org.json.JSONArray();
        for (String kw : list) {
            arr.put(kw);
        }
        return arr.toString();
    }

    /**
     * 将另一组 JSON/CSV 搜索词合并进已有 JSON 数组。
     */
    public static String mergeSearchKeywordsJsonList(String existingRaw, String incomingRaw) {
        String merged = existingRaw;
        for (String kw : parseSearchKeywords(incomingRaw)) {
            merged = mergeSearchKeywordsJson(merged, kw);
        }
        return merged;
    }

    /**
     * 校验岗位是否命中前端选择的「来源搜索词」筛选（支持 "__UNTAGGED__" / "未标记来源词" 筛选历史未标记存量）。
     */
    public static boolean matchesSourceKeyword(BossJobDataEntity job, String sourceKeyword) {
        if (sourceKeyword == null || sourceKeyword.isBlank()) {
            return true;
        }
        String target = sourceKeyword.trim();
        List<String> kws = job != null ? parseSearchKeywords(job.getSearchKeywords()) : Collections.emptyList();
        if (UNTAGGED_SOURCE_KEYWORD.equalsIgnoreCase(target) || UNTAGGED_SOURCE_KEYWORD_LABEL.equals(target)) {
            return kws.isEmpty();
        }
        String targetLower = target.toLowerCase(Locale.ROOT);
        for (String kw : kws) {
            if (kw.toLowerCase(Locale.ROOT).equals(targetLower)) {
                return true;
            }
        }
        return false;
    }

    private static void addUniqueKeyword(List<String> out, Set<String> seenLower, String raw) {
        if (raw == null) return;
        String clean = raw.trim();
        if (clean.isEmpty()) return;
        if (clean.length() > 64) clean = clean.substring(0, 64);
        String key = clean.toLowerCase(Locale.ROOT);
        if (seenLower.add(key)) {
            out.add(clean);
        }
    }

    /**
     * 两级低风控复扫 · 第一级（列表层 0 点击刷新）：
     * 仅更新 last_seen_at / seen_count / 在招恢复，并顺手补全列表层自带的缺失经纬度、商圈与来源搜索词；
     * 绝不修改 updated_at、delivery_status、last_detail_fetched_at 或已确认关闭/忽略标志。
     */
    public boolean recordBossJobListOnlyObservation(
            Long rowId,
            Double longitude,
            Double latitude,
            String businessDistrict,
            LocalDateTime observedAt
    ) {
        return recordBossJobListOnlyObservation(rowId, longitude, latitude, businessDistrict, observedAt, null);
    }

    public boolean recordBossJobListOnlyObservation(
            Long rowId,
            Double longitude,
            Double latitude,
            String businessDistrict,
            LocalDateTime observedAt,
            String sourceKeyword
    ) {
        return recordBossJobListOnlyObservation(rowId, longitude, latitude, businessDistrict, observedAt, sourceKeyword, null);
    }

    public boolean recordBossJobListOnlyObservation(
            Long rowId,
            Double longitude,
            Double latitude,
            String businessDistrict,
            LocalDateTime observedAt,
            String sourceKeyword,
            Long trackId
    ) {
        return recordBossJobListOnlyObservation(rowId, longitude, latitude, businessDistrict, observedAt, sourceKeyword, trackId, null);
    }

    public boolean recordBossJobListOnlyObservation(
            Long rowId,
            Double longitude,
            Double latitude,
            String businessDistrict,
            LocalDateTime observedAt,
            String sourceKeyword,
            Long trackId,
            String listLabelsJson
    ) {
        if (dataSource == null || rowId == null) return false;
        LocalDateTime ts = observedAt != null ? observedAt : LocalDateTime.now();
        String isoTs = ts.toString();
        boolean hasCoord = longitude != null && latitude != null;
        String biz = businessDistrict != null ? businessDistrict.trim() : "";
        String cleanLabels = listLabelsJson != null ? listLabelsJson.trim() : "";
        String sql = "UPDATE boss_data SET " +
                "first_seen_at = COALESCE(first_seen_at, created_at, ?), " +
                "last_seen_at = ?, " +
                "seen_count = COALESCE(seen_count, 0) + 1, " +
                "observation_status = CASE " +
                "  WHEN observation_status = '" + OBS_IGNORED + "' THEN '" + OBS_IGNORED + "' " +
                "  WHEN observation_status = '" + OBS_CLOSED_CONFIRMED + "' THEN '" + OBS_CLOSED_CONFIRMED + "' " +
                "  ELSE '" + OBS_ACTIVE + "' END, " +
                "longitude = COALESCE(?, longitude), " +
                "latitude = COALESCE(?, latitude), " +
                "business_district = COALESCE(NULLIF(business_district, ''), NULLIF(?, '')), " +
                "geo_source = CASE WHEN ? IS NOT NULL THEN 'BOSS_RAW' ELSE geo_source END, " +
                "search_keywords = COALESCE(?, search_keywords), " +
                "track_ids_json = COALESCE(?, track_ids_json), " +
                "job_labels = COALESCE(NULLIF(job_labels, ''), NULLIF(?, '')) " +
                "WHERE id = ?";
        try (Connection conn = dataSource.getConnection()) {
            String mergedKeywords = null;
            String mergedTrackIds = null;
            boolean needKw = sourceKeyword != null && !sourceKeyword.isBlank();
            boolean needTrack = trackId != null && trackId > 0;
            if (needKw || needTrack) {
                try (java.sql.PreparedStatement qps = conn.prepareStatement("SELECT search_keywords, track_ids_json FROM boss_data WHERE id = ?")) {
                    qps.setLong(1, rowId);
                    try (ResultSet rs = qps.executeQuery()) {
                        boolean hasRow = rs.next();
                        String existingKw = hasRow ? rs.getString(1) : null;
                        String existingTrackIds = hasRow ? rs.getString(2) : null;
                        if (needKw) {
                            mergedKeywords = mergeSearchKeywordsJson(existingKw, sourceKeyword);
                        }
                        if (needTrack) {
                            mergedTrackIds = com.zeqi.application.scoring.service.JobTrackService.mergeTrackIdsJson(existingTrackIds, trackId);
                        }
                    }
                }
            }
            try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, isoTs);
                ps.setString(2, isoTs);
                if (hasCoord) {
                    ps.setDouble(3, longitude);
                    ps.setDouble(4, latitude);
                    ps.setDouble(6, longitude);
                } else {
                    ps.setNull(3, java.sql.Types.REAL);
                    ps.setNull(4, java.sql.Types.REAL);
                    ps.setNull(6, java.sql.Types.REAL);
                }
                ps.setString(5, biz);
                if (mergedKeywords != null) {
                    ps.setString(7, mergedKeywords);
                } else {
                    ps.setNull(7, java.sql.Types.VARCHAR);
                }
                if (mergedTrackIds != null) {
                    ps.setString(8, mergedTrackIds);
                } else {
                    ps.setNull(8, java.sql.Types.VARCHAR);
                }
                ps.setString(9, cleanLabels);
                ps.setLong(10, rowId);
                return ps.executeUpdate() > 0;
            }
        } catch (Exception e) {
            log.warn("列表层零点击刷新观测失败 (id={}): {}", rowId, e.getMessage());
            return false;
        }
    }

    /**
     * 两级低风控复扫 · 第二级（点击详情页后的完整观测同步 + 复扫字段 Diff 记账）：
     * 同步更新 salary / experience / degree / job_description / hr_active_status / recruitment_status / job_labels / geo / last_detail_fetched_at / closed_at，
     * 并通过 JobChangeLogService 记录实质变化（涨薪/降薪/门槛放宽/JD改写/HR升降温/停招/重启）。
     * 严守红线：绝不修改 updated_at 与 delivery_status！
     */
    /** 给已核验的本地岗位补正文，不刷新列表扫描与投递时间，同步刷新在招核验时间，也不覆盖已补齐的正文。 */
    public void fillMissingJobDescription(Long rowId, String description) {
        if (dataSource == null || rowId == null || description == null || description.isBlank()) return;
        String nowIso = LocalDateTime.now().toString();
        boolean hasVerifiedCol = com.zeqi.application.scoring.platform.SqlPlatformTableHelper
                .hasColumn(dataSource, "boss_data", "last_verified_active_at");
        if (hasVerifiedCol) {
            new JdbcTemplate(dataSource).update("""
                    UPDATE boss_data SET
                        job_description = ?,
                        last_detail_fetched_at = ?,
                        last_verified_active_at = ?,
                        observation_status = CASE WHEN observation_status = 'UNSEEN_RECENTLY' THEN 'ACTIVE' ELSE observation_status END
                    WHERE id = ? AND (job_description IS NULL OR TRIM(job_description) = '')
                    """, description.trim(), nowIso, nowIso, rowId);
        } else {
            new JdbcTemplate(dataSource).update("""
                    UPDATE boss_data SET job_description = ?, last_detail_fetched_at = ?
                    WHERE id = ? AND (job_description IS NULL OR TRIM(job_description) = '')
                    """, description.trim(), nowIso, rowId);
        }
    }

    /** 标记或取消平台收藏/感兴趣状态（绝不修改 updated_at 与投递状态，也绝不覆盖首次发现的 source_type）。 */
    public void markBossJobFavorite(Long rowId, boolean favorite) {
        if (dataSource == null || rowId == null) return;
        new JdbcTemplate(dataSource).update(
                "UPDATE boss_data SET is_platform_favorite = ? WHERE id = ?",
                favorite ? 1 : 0, rowId
        );
    }

    /** 标记收藏/同步岗位已在平台关闭停招（绝不修改 updated_at 与投递状态）。 */
    public boolean markBossJobClosedWithoutTouchingUpdatedAt(Long rowId) {
        if (dataSource == null || rowId == null) return false;
        return new JdbcTemplate(dataSource).update("""
                UPDATE boss_data SET
                    observation_status = ?,
                    recruitment_status = '已关闭',
                    user_archived = CASE WHEN COALESCE(user_archived, 0) = 2 THEN 0 ELSE COALESCE(user_archived, 0) END,
                    closed_at = COALESCE(closed_at, ?)
                WHERE id = ?
                """, OBS_CLOSED_CONFIRMED, LocalDateTime.now(), rowId) > 0;
    }

    /** 将某条平台自选期望已采集的岗位归属轨道从旧默认轨迁移到新导入的专属方向轨（绝不修改 updated_at）。 */
    public int reassignExpectationJobsTrack(String expectId, Long oldTrackId, Long newTrackId) {
        if (dataSource == null || expectId == null || expectId.isBlank() || newTrackId == null) return 0;
        String newJson = "[" + newTrackId + "]";
        if (oldTrackId == null) {
            return new JdbcTemplate(dataSource).update(
                    "UPDATE boss_data SET track_ids_json = ? WHERE source_expect_id = ? AND (track_ids_json IS NULL OR TRIM(track_ids_json) = '' OR track_ids_json = '[]')",
                    newJson, expectId.trim()
            );
        }
        String oldJson = "[" + oldTrackId + "]";
        return new JdbcTemplate(dataSource).update(
                "UPDATE boss_data SET track_ids_json = ? WHERE source_expect_id = ? AND (track_ids_json IS NULL OR TRIM(track_ids_json) = '' OR track_ids_json = '[]' OR track_ids_json = ?)",
                newJson, expectId.trim(), oldJson
        );
    }

    /** 仅当老岗缺失来源期望标签时补充记录（绝不覆盖已有 source_type，绝不修改 updated_at）。 */
    public void backfillBossJobSourceExpectIfMissing(Long rowId, String expectId, String expectLabel) {
        if (dataSource == null || rowId == null) return;
        String eid = expectId != null ? expectId.trim() : "";
        String lbl = expectLabel != null ? expectLabel.trim() : "";
        if (eid.isEmpty() && lbl.isEmpty()) return;
        new JdbcTemplate(dataSource).update("""
                UPDATE boss_data SET
                    source_expect_id = COALESCE(NULLIF(source_expect_id, ''), NULLIF(?, '')),
                    source_expect_label = COALESCE(NULLIF(source_expect_label, ''), NULLIF(?, ''))
                WHERE id = ?
                """, eid, lbl, rowId);
    }

    /** 收藏同步补抓缺失详情：只补齐空缺字段，绝不覆盖已有正文、绝不修改 updated_at 与投递状态。 */
    public void fillMissingFavoriteJobDetail(
            Long rowId,
            com.zeqi.application.scoring.service.PlatformCommFetcher.FetchedJobDetail detail
    ) {
        if (dataSource == null || rowId == null || detail == null) return;
        LocalDateTime now = LocalDateTime.now();
        String jd = detail.jobDescription() != null ? detail.jobDescription().trim() : "";
        String hrActive = detail.hrActiveStatus() != null ? detail.hrActiveStatus().trim() : "";
        boolean hasVerifiedCol = com.zeqi.application.scoring.platform.SqlPlatformTableHelper
                .hasColumn(dataSource, "boss_data", "last_verified_active_at");
        if (hasVerifiedCol) {
            new JdbcTemplate(dataSource).update("""
                    UPDATE boss_data SET
                        job_description = COALESCE(NULLIF(TRIM(job_description), ''), NULLIF(?, '')),
                        salary = COALESCE(NULLIF(TRIM(salary), ''), NULLIF(?, '')),
                        location = COALESCE(NULLIF(TRIM(location), ''), NULLIF(?, '')),
                        experience = COALESCE(NULLIF(TRIM(experience), ''), NULLIF(?, '')),
                        degree = COALESCE(NULLIF(TRIM(degree), ''), NULLIF(?, '')),
                        industry = COALESCE(NULLIF(TRIM(industry), ''), NULLIF(?, '')),
                        company_scale = COALESCE(NULLIF(TRIM(company_scale), ''), NULLIF(?, '')),
                        financing_stage = COALESCE(NULLIF(TRIM(financing_stage), ''), NULLIF(?, '')),
                        company_address = COALESCE(NULLIF(TRIM(company_address), ''), NULLIF(?, '')),
                        hr_name = COALESCE(NULLIF(TRIM(hr_name), ''), NULLIF(?, '')),
                        hr_position = COALESCE(NULLIF(TRIM(hr_position), ''), NULLIF(?, '')),
                        hr_active_status = COALESCE(NULLIF(TRIM(hr_active_status), ''), NULLIF(?, '')),
                        hr_status_observed_at = CASE WHEN NULLIF(?, '') IS NOT NULL THEN COALESCE(hr_status_observed_at, ?) ELSE hr_status_observed_at END,
                        job_labels = COALESCE(NULLIF(TRIM(job_labels), ''), NULLIF(?, '')),
                        last_detail_fetched_at = CASE WHEN NULLIF(?, '') IS NOT NULL THEN ? ELSE last_detail_fetched_at END,
                        last_verified_active_at = CASE WHEN NULLIF(?, '') IS NOT NULL THEN ? ELSE last_verified_active_at END,
                        observation_status = CASE WHEN NULLIF(?, '') IS NOT NULL AND observation_status = 'UNSEEN_RECENTLY' THEN 'ACTIVE' ELSE observation_status END
                    WHERE id = ?
                    """,
                    jd,
                    trimOrEmpty(detail.salary()),
                    trimOrEmpty(detail.location()),
                    trimOrEmpty(detail.experience()),
                    trimOrEmpty(detail.degree()),
                    trimOrEmpty(detail.industry()),
                    trimOrEmpty(detail.companyScale()),
                    trimOrEmpty(detail.financingStage()),
                    trimOrEmpty(detail.companyAddress()),
                    trimOrEmpty(detail.hrName()),
                    trimOrEmpty(detail.hrPosition()),
                    hrActive,
                    hrActive,
                    now.toString(),
                    trimOrEmpty(detail.jobLabels()),
                    jd,
                    now.toString(),
                    jd,
                    now.toString(),
                    jd,
                    rowId
            );
            return;
        }
        new JdbcTemplate(dataSource).update("""
                UPDATE boss_data SET
                    job_description = COALESCE(NULLIF(TRIM(job_description), ''), NULLIF(?, '')),
                    salary = COALESCE(NULLIF(TRIM(salary), ''), NULLIF(?, '')),
                    location = COALESCE(NULLIF(TRIM(location), ''), NULLIF(?, '')),
                    experience = COALESCE(NULLIF(TRIM(experience), ''), NULLIF(?, '')),
                    degree = COALESCE(NULLIF(TRIM(degree), ''), NULLIF(?, '')),
                    industry = COALESCE(NULLIF(TRIM(industry), ''), NULLIF(?, '')),
                    company_scale = COALESCE(NULLIF(TRIM(company_scale), ''), NULLIF(?, '')),
                    financing_stage = COALESCE(NULLIF(TRIM(financing_stage), ''), NULLIF(?, '')),
                    company_address = COALESCE(NULLIF(TRIM(company_address), ''), NULLIF(?, '')),
                    hr_name = COALESCE(NULLIF(TRIM(hr_name), ''), NULLIF(?, '')),
                    hr_position = COALESCE(NULLIF(TRIM(hr_position), ''), NULLIF(?, '')),
                    hr_active_status = COALESCE(NULLIF(TRIM(hr_active_status), ''), NULLIF(?, '')),
                    hr_status_observed_at = CASE WHEN NULLIF(?, '') IS NOT NULL THEN COALESCE(hr_status_observed_at, ?) ELSE hr_status_observed_at END,
                    job_labels = COALESCE(NULLIF(TRIM(job_labels), ''), NULLIF(?, '')),
                    last_detail_fetched_at = CASE WHEN NULLIF(?, '') IS NOT NULL THEN ? ELSE last_detail_fetched_at END
                WHERE id = ?
                """,
                jd,
                trimOrEmpty(detail.salary()),
                trimOrEmpty(detail.location()),
                trimOrEmpty(detail.experience()),
                trimOrEmpty(detail.degree()),
                trimOrEmpty(detail.industry()),
                trimOrEmpty(detail.companyScale()),
                trimOrEmpty(detail.financingStage()),
                trimOrEmpty(detail.companyAddress()),
                trimOrEmpty(detail.hrName()),
                trimOrEmpty(detail.hrPosition()),
                hrActive,
                hrActive,
                now.toString(),
                trimOrEmpty(detail.jobLabels()),
                jd,
                now.toString(),
                rowId
        );
    }

    /** 仅记录详情补抓尝试时间（用于失败岗位轮转），绝不刷新 updated_at、在招核验时间或投递状态。 */
    public void touchBossDetailAttempted(Long rowId) {
        if (dataSource == null || rowId == null) return;
        new JdbcTemplate(dataSource).update(
                "UPDATE boss_data SET last_detail_fetched_at = ? WHERE id = ?",
                LocalDateTime.now().toString(), rowId);
    }

    private static String trimOrEmpty(String s) {
        return s == null ? "" : s.trim();
    }

    public List<JobChangeItemDto> recordBossJobDetailObservationWithDiff(
            BossJobDataEntity fresh,
            JobChangeLogService changeLogService,
            LocalDateTime observedAt
    ) {
        return recordBossJobDetailObservation(fresh, changeLogService, observedAt).changes();
    }

    public record DetailObservation(List<JobChangeItemDto> changes, List<Long> newlyMatchedJobIds, Long jobId) {}

    public DetailObservation recordBossJobDetailObservation(
            BossJobDataEntity fresh, JobChangeLogService changeLogService, LocalDateTime observedAt
    ) {
        if (dataSource == null || fresh == null || fresh.getEncryptId() == null || fresh.getEncryptId().isBlank()) {
            return new DetailObservation(List.of(), List.of(), null);
        }
        LocalDateTime ts = observedAt != null ? observedAt : LocalDateTime.now();
        String isoTs = ts.toString();
        String trimmedRecruit = fresh.getRecruitmentStatus() != null ? fresh.getRecruitmentStatus().trim() : "";
        boolean hasExplicitStatus = !trimmedRecruit.isEmpty();
        boolean nowClosed = isClosedRecruitmentStatus(trimmedRecruit);

        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        return new TransactionTemplate(new DataSourceTransactionManager(dataSource)).execute(status -> {
            jdbc.update("UPDATE boss_data SET id = id WHERE 1 = 0");
            return jdbc.execute((ConnectionCallback<DetailObservation>) conn -> {
                List<JobChangeItemDto> allRecorded = new ArrayList<>();
                List<Long> newlyMatched = new ArrayList<>();
                List<Long> incomingTracks = JobTrackService.parseTrackIds(fresh.getTrackIdsJson());
                List<Long> targetIds = resolveObservationTargetIds(conn, fresh.getEncryptId().trim(),
                        fresh.getEncryptUserId() != null ? fresh.getEncryptUserId().trim() : "");
                if (targetIds.isEmpty()) return new DetailObservation(List.of(), List.of(), null);

                String updateSql = "UPDATE boss_data SET " +
                        "first_seen_at = COALESCE(first_seen_at, created_at, ?), " +
                        "last_seen_at = ?, " +
                        "last_detail_fetched_at = ?, " +
                        "seen_count = COALESCE(seen_count, 0) + 1, " +
                        "observation_status = CASE " +
                        "  WHEN ? = 1 THEN '" + OBS_CLOSED_CONFIRMED + "' " +
                        "  WHEN observation_status = '" + OBS_IGNORED + "' THEN '" + OBS_IGNORED + "' " +
                        "  WHEN ? = 0 AND observation_status = '" + OBS_CLOSED_CONFIRMED + "' THEN '" + OBS_CLOSED_CONFIRMED + "' " +
                        "  ELSE '" + OBS_ACTIVE + "' END, " +
                        "user_archived = CASE " +
                        "  WHEN COALESCE(user_archived, 0) = " + ARCHIVE_STALE_FOLDED + " THEN " + ARCHIVE_NONE + " " +
                        "  ELSE COALESCE(user_archived, 0) END, " +
                        "closed_at = CASE " +
                        "  WHEN ? = 1 THEN COALESCE(closed_at, ?) " +
                        "  WHEN ? = 1 AND observation_status = '" + OBS_CLOSED_CONFIRMED + "' THEN NULL " +
                        "  ELSE closed_at END, " +
                        "hr_status_observed_at = CASE WHEN NULLIF(TRIM(?), '') IS NOT NULL THEN ? ELSE hr_status_observed_at END, " +
                        "hr_active_status = COALESCE(NULLIF(?, ''), hr_active_status), " +
                        "recruitment_status = COALESCE(NULLIF(?, ''), recruitment_status), " +
                        "salary = COALESCE(NULLIF(?, ''), salary), " +
                        "experience = COALESCE(NULLIF(?, ''), experience), " +
                        "degree = COALESCE(NULLIF(?, ''), degree), " +
                        "job_description = COALESCE(NULLIF(?, ''), job_description), " +
                        "job_labels = COALESCE(NULLIF(?, ''), job_labels), " +
                        "longitude = COALESCE(?, longitude), " +
                        "latitude = COALESCE(?, latitude), " +
                        "business_district = COALESCE(NULLIF(business_district, ''), NULLIF(?, '')), " +
                        "geo_source = CASE WHEN ? IS NOT NULL THEN COALESCE(NULLIF(?, ''), 'BOSS_RAW') ELSE geo_source END, " +
                        "search_keywords = COALESCE(?, search_keywords), " +
                        "track_ids_json = COALESCE(?, track_ids_json) " +
                        "WHERE id = ?";

                boolean hasCoord = fresh.getLongitude() != null && fresh.getLatitude() != null;
                boolean explicitlyActiveNow = hasExplicitStatus && !nowClosed;

                for (Long targetId : targetIds) {
                    BossJobDataEntity before = changeLogService != null ? readBossDiffState(jdbc, targetId) : null;
                    String mergedKeywords = null;
                    String mergedTrackIds = null;
                    boolean needKw = fresh.getSearchKeywords() != null && !fresh.getSearchKeywords().isBlank();
                    boolean needTrack = !incomingTracks.isEmpty();
                    boolean newMembership = false;
                    if (needKw || needTrack) {
                        try (java.sql.PreparedStatement qps = conn.prepareStatement("SELECT search_keywords, track_ids_json FROM boss_data WHERE id = ?")) {
                            qps.setLong(1, targetId);
                            try (ResultSet rs = qps.executeQuery()) {
                                boolean hasRow = rs.next();
                                String existingKw = hasRow ? rs.getString(1) : null;
                                String existingTracks = hasRow ? rs.getString(2) : null;
                                if (needKw) {
                                    mergedKeywords = mergeSearchKeywordsJsonList(existingKw, fresh.getSearchKeywords());
                                }
                                if (needTrack) {
                                    mergedTrackIds = JobTrackService.mergeTrackIdsJsonList(existingTracks, fresh.getTrackIdsJson());
                                    newMembership = !JobTrackService.parseTrackIds(existingTracks).containsAll(incomingTracks);
                                }
                            }
                        }
                    }
                    try (java.sql.PreparedStatement ps = conn.prepareStatement(updateSql)) {
                        ps.setString(1, isoTs);
                        ps.setString(2, isoTs);
                        ps.setString(3, isoTs);
                        ps.setInt(4, nowClosed ? 1 : 0);
                        ps.setInt(5, hasExplicitStatus ? 1 : 0);
                        ps.setInt(6, nowClosed ? 1 : 0);
                        ps.setString(7, isoTs);
                        ps.setInt(8, explicitlyActiveNow ? 1 : 0);
                        ps.setString(9, fresh.getHrActiveStatus());
                        ps.setString(10, isoTs);
                        ps.setString(11, fresh.getHrActiveStatus() != null ? fresh.getHrActiveStatus().trim() : "");
                        ps.setString(12, trimmedRecruit);
                        ps.setString(13, fresh.getSalary() != null ? fresh.getSalary().trim() : "");
                        ps.setString(14, fresh.getExperience() != null ? fresh.getExperience().trim() : "");
                        ps.setString(15, fresh.getDegree() != null ? fresh.getDegree().trim() : "");
                        ps.setString(16, fresh.getJobDescription() != null ? fresh.getJobDescription().trim() : "");
                        ps.setString(17, fresh.getJobLabels() != null ? fresh.getJobLabels().trim() : "");
                        if (hasCoord) {
                            ps.setDouble(18, fresh.getLongitude());
                            ps.setDouble(19, fresh.getLatitude());
                            ps.setDouble(21, fresh.getLongitude());
                        } else {
                            ps.setNull(18, java.sql.Types.REAL);
                            ps.setNull(19, java.sql.Types.REAL);
                            ps.setNull(21, java.sql.Types.REAL);
                        }
                        ps.setString(20, fresh.getBusinessDistrict() != null ? fresh.getBusinessDistrict().trim() : "");
                        ps.setString(22, fresh.getGeoSource() != null ? fresh.getGeoSource().trim() : "BOSS_RAW");
                        if (mergedKeywords != null) {
                            ps.setString(23, mergedKeywords);
                        } else {
                            ps.setNull(23, java.sql.Types.VARCHAR);
                        }
                        if (mergedTrackIds != null) {
                            ps.setString(24, mergedTrackIds);
                        } else {
                            ps.setNull(24, java.sql.Types.VARCHAR);
                        }
                        ps.setLong(25, targetId);
                        if (ps.executeUpdate() > 0 && newMembership) newlyMatched.add(targetId);
                    }

                    if (changeLogService != null && before != null) {
                        BossJobDataEntity after = readBossDiffState(jdbc, targetId);
                        if (after != null) {
                            allRecorded.addAll(changeLogService.detectAndRecordBossChanges(before, after, ts));
                        }
                    }
                }
                return new DetailObservation(allRecorded, newlyMatched, targetIds.size() == 1 ? targetIds.getFirst() : null);
            });
        });
    }

    private static BossJobDataEntity readBossDiffState(JdbcTemplate jdbc, Long id) {
        return jdbc.query("""
                SELECT id, encrypt_id, encrypt_user_id, company_name, job_name, salary, experience, degree,
                       job_description, hr_active_status, recruitment_status, observation_status, user_archived
                  FROM boss_data WHERE id = ?
                """, new org.springframework.jdbc.core.BeanPropertyRowMapper<>(BossJobDataEntity.class), id)
                .stream().findFirst().orElse(null);
    }

    private List<Long> resolveObservationTargetIds(Connection conn, String eid, String uid) throws java.sql.SQLException {
        if (!uid.isEmpty()) {
            List<Long> exact = queryIds(conn,
                    "SELECT id FROM boss_data WHERE encrypt_id = ? AND encrypt_user_id = ?", eid, uid);
            if (!exact.isEmpty()) {
                return exact;
            }
            // 兼容历史缺失 encrypt_user_id 的唯一记录，绝不跨招聘者串写
            List<Long> blankUser = queryIds(conn,
                    "SELECT id FROM boss_data WHERE encrypt_id = ? AND (encrypt_user_id IS NULL OR TRIM(encrypt_user_id) = '')", eid);
            return blankUser.size() == 1 ? blankUser : Collections.emptyList();
        }
        // 没有招聘者 ID 时仅接受唯一候选。
        List<Long> allByEid = queryIds(conn, "SELECT id FROM boss_data WHERE encrypt_id = ?", eid);
        return allByEid.size() == 1 ? allByEid : Collections.emptyList();
    }

    private List<Long> queryIds(Connection conn, String sql, String... params) throws java.sql.SQLException {
        List<Long> ids = new ArrayList<>();
        try (java.sql.PreparedStatement ps = conn.prepareStatement(sql)) {
            for (int i = 0; i < params.length; i++) {
                ps.setString(i + 1, params[i]);
            }
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    ids.add(rs.getLong(1));
                }
            }
        }
        return ids;
    }

    /**
     * 按当前 unseenWarnDays 双向刷新观测新鲜度（绝不修改 updated_at、CLOSED_CONFIRMED 或 user_ignored）：
     * - 超过 unseenWarnDays 的 ACTIVE 岗 -> UNSEEN_RECENTLY；
     * - 调长窗口后，落在窗口内的 UNSEEN_RECENTLY 岗 -> 恢复 ACTIVE。
     * 旧历史记录（last_seen_at 为 NULL）不受影响。
     */
    public int refreshObservationStaleness(int unseenWarnDays) {
        return refreshObservationStaleness(unseenWarnDays, LocalDateTime.now());
    }

    public int refreshObservationStaleness(int unseenWarnDays, LocalDateTime now) {
        if (dataSource == null) return 0;
        int days = Math.max(1, unseenWarnDays);
        LocalDateTime ref = now != null ? now : LocalDateTime.now();
        String cutoff = ref.minusDays(days).toString();
        boolean hasVerifiedCol = com.zeqi.application.scoring.platform.SqlPlatformTableHelper
                .hasColumn(dataSource, "boss_data", "last_verified_active_at");
        String effectiveFreshExpr = hasVerifiedCol
                ? "CASE "
                        + "WHEN last_verified_active_at IS NOT NULL AND TRIM(last_verified_active_at) <> '' "
                        + "  AND (last_seen_at IS NULL OR TRIM(last_seen_at) = '' OR last_verified_active_at > last_seen_at) "
                        + "THEN last_verified_active_at ELSE last_seen_at END"
                : "last_seen_at";
        String markUnseenSql = "UPDATE boss_data SET observation_status = '" + OBS_UNSEEN_RECENTLY + "' " +
                "WHERE observation_status = '" + OBS_ACTIVE + "' " +
                "AND COALESCE(user_ignored, 0) = 0 AND COALESCE(user_archived, 0) = 0 " +
                "AND (" + effectiveFreshExpr + ") IS NOT NULL AND TRIM(" + effectiveFreshExpr + ") <> '' " +
                "AND (" + effectiveFreshExpr + ") < ?";
        String restoreActiveSql = "UPDATE boss_data SET observation_status = '" + OBS_ACTIVE + "' " +
                "WHERE observation_status = '" + OBS_UNSEEN_RECENTLY + "' " +
                "AND COALESCE(user_ignored, 0) = 0 AND COALESCE(user_archived, 0) = 0 " +
                "AND (" + effectiveFreshExpr + ") IS NOT NULL AND TRIM(" + effectiveFreshExpr + ") <> '' " +
                "AND (" + effectiveFreshExpr + ") >= ?";
        JdbcTemplate jdbc = new JdbcTemplate(dataSource);
        return jdbc.update(markUnseenSql, cutoff) + jdbc.update(restoreActiveSql, cutoff);
    }

    /**
     * 手动更新单个岗位的观测/忽略状态（绝不修改 updated_at）。
     * 平台已确认关闭的岗位不会因「忽略 -> 恢复」而复活为 ACTIVE。
     */
    public boolean updateObservationStatus(Long id, String status) {
        if (dataSource == null || id == null || status == null) return false;
        if (!OBS_ACTIVE.equals(status) && !OBS_UNSEEN_RECENTLY.equals(status)
                && !OBS_CLOSED_CONFIRMED.equals(status) && !OBS_STALE_ARCHIVED.equals(status)
                && !OBS_IGNORED.equals(status)) {
            return false;
        }
        try (Connection conn = dataSource.getConnection()) {
            String curObs = null;
            String curRecruit = null;
            try (java.sql.PreparedStatement q = conn.prepareStatement(
                    "SELECT observation_status, recruitment_status FROM boss_data WHERE id = ?")) {
                q.setLong(1, id);
                try (ResultSet rs = q.executeQuery()) {
                    if (!rs.next()) return false;
                    curObs = rs.getString(1);
                    curRecruit = rs.getString(2);
                }
            }
            boolean platformClosed = OBS_CLOSED_CONFIRMED.equals(curObs) || isClosedRecruitmentStatus(curRecruit);

            if (OBS_IGNORED.equals(status)) {
                // 仅设置 user_ignored=1，保留平台客观状态（若已关闭仍保持 CLOSED_CONFIRMED）
                try (java.sql.PreparedStatement ps = conn.prepareStatement(
                        "UPDATE boss_data SET user_ignored = 1 WHERE id = ?")) {
                    ps.setLong(1, id);
                    return ps.executeUpdate() > 0;
                }
            }
            if (OBS_ACTIVE.equals(status)) {
                // 恢复推荐：清除 user_ignored；若平台已确认关闭则严格维持 CLOSED_CONFIRMED，拒绝复活
                String nextObs = platformClosed ? OBS_CLOSED_CONFIRMED : OBS_ACTIVE;
                try (java.sql.PreparedStatement ps = conn.prepareStatement(
                        "UPDATE boss_data SET user_ignored = 0, user_archived = 0, observation_status = ? WHERE id = ?")) {
                    ps.setString(1, nextObs);
                    ps.setLong(2, id);
                    return ps.executeUpdate() > 0;
                }
            }
            if (OBS_CLOSED_CONFIRMED.equals(status)) {
                try (java.sql.PreparedStatement ps = conn.prepareStatement(
                        "UPDATE boss_data SET user_archived = 1 WHERE id = ?")) {
                    ps.setLong(1, id);
                    return ps.executeUpdate() > 0;
                }
            }
            if (OBS_STALE_ARCHIVED.equals(status)) {
                if (platformClosed) return false;
                try (java.sql.PreparedStatement ps = conn.prepareStatement(
                        "UPDATE boss_data SET user_archived = 2 WHERE id = ?")) {
                    ps.setLong(1, id);
                    return ps.executeUpdate() > 0;
                }
            }
            try (java.sql.PreparedStatement ps = conn.prepareStatement(
                    "UPDATE boss_data SET observation_status = ? WHERE id = ?")) {
                ps.setString(1, status);
                ps.setLong(2, id);
                return ps.executeUpdate() > 0;
            }
        } catch (Exception e) {
            log.warn("更新岗位观测状态失败 (id={}, status={}): {}", id, status, e.getMessage());
            return false;
        }
    }

    /**
     * 批量更新 Boss 岗位观测/忽略/手动归档状态（单事务执行，绝不修改 updated_at）。
     */
    public List<Long> batchUpdateObservationStatus(List<Long> ids, String status) {
        return com.zeqi.application.scoring.platform.SqlPlatformTableHelper.batchUpdateObservationStatus(
                dataSource, "boss_data", "id", ids, status
        );
    }

    public com.zeqi.application.scoring.platform.SqlPlatformTableHelper.BatchObservationResult
    batchUpdateObservationStatusDetailed(List<Long> ids, String status) {
        return com.zeqi.application.scoring.platform.SqlPlatformTableHelper.batchUpdateObservationStatusDetailed(
                dataSource, "boss_data", "id", ids, status
        );
    }

    public List<Long> restoreObservationStates(
            List<com.zeqi.application.scoring.platform.SqlPlatformTableHelper.PriorObservationState> states
    ) {
        return com.zeqi.application.scoring.platform.SqlPlatformTableHelper.restoreObservationStates(
                dataSource, "boss_data", "id", states
        );
    }

    /**
     * 轻量查询 Boss 平台原生收藏岗位的 jobKey -> 首次发现时间（绝不读取大字段 JD）。
     */
    public Map<String, LocalDateTime> listPlatformFavoriteTimes() {
        if (dataSource == null) return Collections.emptyMap();
        String sql = "SELECT CASE "
                + "WHEN TRIM(COALESCE(encrypt_id, '')) <> '' AND TRIM(COALESCE(encrypt_user_id, '')) <> '' "
                + "  THEN TRIM(encrypt_id) || ':' || TRIM(encrypt_user_id) "
                + "WHEN TRIM(COALESCE(encrypt_id, '')) <> '' THEN TRIM(encrypt_id) "
                + "ELSE 'row:' || id END AS job_key, first_seen_at, created_at "
                + "FROM boss_data "
                + "WHERE is_platform_favorite = 1 OR (is_platform_favorite IS NULL AND source_type = 'PLATFORM_FAVORITE')";
        return com.zeqi.application.scoring.platform.SqlPlatformTableHelper.listPlatformFavoriteTimes(dataSource, sql);
    }

    /**
     * 实测原岗详情页确认「仍在招」后刷新观测时间与最新详情字段（绝不修改 updated_at 与投递状态）。
     */
    public boolean recordVerifiedActiveObservation(
            Long id,
            String salary,
            String experience,
            String degree,
            String hrActiveStatus,
            String jobDescription,
            LocalDateTime observedAt
    ) {
        return com.zeqi.application.scoring.platform.SqlPlatformTableHelper.recordVerifiedActiveObservation(
                dataSource, "boss_data", "id", "salary", "experience", "degree",
                id, salary, experience, degree, hrActiveStatus, jobDescription, observedAt
        );
    }

    /**
     * 查询所有 Boss 岗位记录（供规则预筛重算使用）
     */
    public List<BossJobDataEntity> listAllBossJobs() {
        if (bossJobDataMapper == null) return Collections.emptyList();
        return bossJobDataMapper.selectList(null);
    }

    /**
     * 按主键 ID 查询单条岗位记录
     */
    public BossJobDataEntity getBossJobById(Long id) {
        if (id == null) return null;
        return bossJobDataMapper.selectById(id);
    }

    /**
     * 统计今日已投递（打招呼成功）的岗位数，用于每日自动打招呼上限保护
     */
    public int countTodayDeliveredJobs() {
        if (bossJobDataMapper == null) return 0;
        LocalDateTime startOfDay = java.time.LocalDate.now().atStartOfDay();
        QueryWrapper<BossJobDataEntity> wrapper = new QueryWrapper<>();
        wrapper.eq("delivery_status", "已投递")
                .ge("updated_at", startOfDay);
        Long count = bossJobDataMapper.selectCount(wrapper);
        return count == null ? 0 : count.intValue();
    }

    /**
     * 更新投递状态（WHERE encrypt_id = ? AND encrypt_user_id = ?）
     */
    public void updateDeliveryStatus(String encryptId, String encryptUserId, String status) {
        if (encryptId == null || status == null) return;
        BossJobDataEntity update = new BossJobDataEntity();
        update.setDeliveryStatus(status);
        update.setUpdatedAt(LocalDateTime.now());
        com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<BossJobDataEntity> uw =
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<>();
        uw.eq("encrypt_id", encryptId);
        if (encryptUserId != null) {
            uw.eq("encrypt_user_id", encryptUserId);
        }
        bossJobDataMapper.update(update, uw);
    }

    /**
     * 按数据库主键精确更新 Boss 岗位投递状态，避免缺少 encrypt_user_id 时误改同岗位其他招聘者记录，
     * 或缺少 encrypt_id 时静默跳过。
     */
    public boolean updateDeliveryStatusById(Long rowId, String status) {
        if (rowId == null || status == null || status.isBlank()) return false;
        BossJobDataEntity update = new BossJobDataEntity();
        update.setDeliveryStatus(status);
        update.setUpdatedAt(LocalDateTime.now());
        com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<BossJobDataEntity> uw =
                new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<>();
        uw.eq("id", rowId);
        return bossJobDataMapper.update(update, uw) > 0;
    }

    // ==================== 投递分析（Dashboard）相关方法 ====================

    /**
     * 薪资解析结果
     */
    public static class SalaryInfo {
        public Integer minK;      // 最小K（单位：K/月）
        public Integer maxK;      // 最大K（单位：K/月）
        public Integer months;    // 月数（默认12）
        public Double medianK;    // 中位数K
        public Long annualTotal;  // 年包（单位：元）
        public boolean annualQuoted; // 原挂牌文本是否为年薪口径（如 24万/年、年薪24-36万元）
    }

    /**
     * 解析薪资字符串，支持示例：
     *  - 20-40K
     *  - 35-65K·16薪
     *  - 30K·15薪
     *  - 面议（返回null）
     */
    /**
     * 跨平台统一薪资解析器，兼容 Boss / 智联 / 猎聘 / 51job 常见格式：
     *  - 20-40K、35-65K·16薪、30K·15薪、20k-35k·14薪
     *  - 1.5-2.5万、1.5-2.5万/月、8千-1.2万、8-12千
     *  - 20-35万/年、年薪30万元（按薪数折算月薪 K，默认 12 个月）
     *  - 8000-15000元/月
     *  - 面议 / 按天按小时实习薪资（返回 null，不污染月薪统计）
     */
    public static SalaryInfo parseSalary(String salary) {
        MonthlySalaryRange range = parseMonthlySalaryRange(salary);
        if (range == null) return null;
        int minK = Math.max(1, (int) Math.round(range.minK()));
        int maxK = Math.max(minK, (int) Math.round(range.maxK()));

        SalaryInfo info = new SalaryInfo();
        info.minK = minK;
        info.maxK = maxK;
        info.months = range.months();
        // 整数边界仅供兼容展示，中位数和年包保留原始区间的精度。
        info.medianK = (range.minK() + range.maxK()) / 2.0;
        info.annualTotal = Math.round(info.medianK * 1000 * info.months);
        info.annualQuoted = range.annualQuoted();
        return info;
    }

    public record MonthlySalaryRange(double minK, double maxK, int months, boolean annualQuoted) {
        public MonthlySalaryRange(double minK, double maxK, int months) {
            this(minK, maxK, months, false);
        }
    }

    public record StructuredSalary(
            String currency,
            Double minAmount,
            Double maxAmount,
            Double rmbMonthlyMinK,
            Double rmbMonthlyMaxK,
            int months,
            boolean openEndedMin,
            String rawText
    ) {
        public boolean isForeignCurrency() {
            return currency != null && !"CNY".equalsIgnoreCase(currency);
        }
    }

    private static final Pattern CURRENCY_CODE_PATTERN = Pattern.compile("(?i)(?<![A-Z])[A-Z]{3}(?![A-Z])");
    private static final Set<String> ISO_CURRENCY_CODES = Currency.getAvailableCurrencies().stream()
            .map(Currency::getCurrencyCode)
            .collect(Collectors.toUnmodifiableSet());
    private static final Pattern FX_USD_PATTERN = Pattern.compile("(?i)(?:US\\$|美元|美金)");
    private static final Pattern FX_EUR_PATTERN = Pattern.compile("€|欧元");
    private static final Pattern FX_GBP_PATTERN = Pattern.compile("£|英镑");
    private static final Pattern FX_SGD_PATTERN = Pattern.compile("(?i)(?:(?<![A-Z])S\\$|新币|新加坡元)");
    private static final Pattern FX_HKD_PATTERN = Pattern.compile("(?i)(?:HK\\$|港币|港元)");
    private static final Pattern FX_AUD_PATTERN = Pattern.compile("(?i)(?:(?<![A-Z])A\\$|澳元|澳币)");
    private static final Pattern FX_CAD_PATTERN = Pattern.compile("(?i)(?:(?<![A-Z])C\\$|加元|加币)");
    private static final Pattern FX_OTHER_PATTERN = Pattern.compile(
            "马币|林吉特|泰铢|越南盾|印尼盾|比索|韩元|里亚尔|瑞郎|[₹₩₽฿₫₱]");

    /**
     * 识别明确的外币标记。人民币或未注明币种的薪资返回 null。
     */
    public static String detectForeignCurrency(String salary) {
        if (salary == null || salary.isBlank()) return null;

        Matcher codes = CURRENCY_CODE_PATTERN.matcher(salary);
        while (codes.find()) {
            String code = codes.group().toUpperCase(Locale.ROOT);
            if (!"CNY".equals(code) && !"RMB".equals(code) && ISO_CURRENCY_CODES.contains(code)) return code;
        }
        if (FX_USD_PATTERN.matcher(salary).find()) return "USD";
        if (FX_SGD_PATTERN.matcher(salary).find()) return "SGD";
        if (FX_HKD_PATTERN.matcher(salary).find()) return "HKD";
        if (FX_AUD_PATTERN.matcher(salary).find()) return "AUD";
        if (FX_CAD_PATTERN.matcher(salary).find()) return "CAD";
        if (FX_EUR_PATTERN.matcher(salary).find()) return "EUR";
        if (FX_GBP_PATTERN.matcher(salary).find()) return "GBP";
        if (salary.contains("日元")) return "JPY";
        if (salary.contains("迪拉姆")) return "AED";
        if (FX_OTHER_PATTERN.matcher(salary).find()) return "OTHER_FX";
        return salary.contains("$") ? "USD" : null;
    }

    /**
     * M5：带币种的结构化薪资解析（供海外岗位卡片展示与大盘口径保护使用）。
     * 人民币薪资会填充 rmbMonthlyMinK / rmbMonthlyMaxK；外币仅保留原币种与数值区间，绝不混入人民币分位。
     */
    public static StructuredSalary parseSalaryWithCurrency(String salary) {
        if (salary == null || salary.isBlank()) return null;
        String raw = salary.trim();
        String fx = detectForeignCurrency(raw);
        boolean openEnded = raw.contains("以上") || raw.contains("起") || raw.contains("+");
        if (fx != null) {
            String normalized = raw.replace(",", "")
                    .replace("～", "-").replace("~", "-")
                    .replace("—", "-").replace("–", "-").replace("－", "-")
                    .replace("至", "-");
            Matcher mRange = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*([Kk])?\\s*-\\s*(\\d+(?:\\.\\d+)?)\\s*([Kk])?").matcher(normalized);
            Matcher mSingle = Pattern.compile("(\\d+(?:\\.\\d+)?)\\s*([Kk])?").matcher(normalized);
            Double minAmt = null;
            Double maxAmt = null;
            if (mRange.find()) {
                double v1 = Double.parseDouble(mRange.group(1));
                boolean k1 = mRange.group(2) != null;
                double v2 = Double.parseDouble(mRange.group(3));
                boolean k2 = mRange.group(4) != null;
                if (!k1 && k2 && v1 < 1000) k1 = true;
                minAmt = k1 ? v1 * 1000.0 : v1;
                maxAmt = k2 ? v2 * 1000.0 : v2;
            } else if (mSingle.find()) {
                double v1 = Double.parseDouble(mSingle.group(1));
                boolean k1 = mSingle.group(2) != null;
                minAmt = k1 ? v1 * 1000.0 : v1;
                maxAmt = minAmt;
            }
            return new StructuredSalary(fx, minAmt, maxAmt, null, null, 12, openEnded, raw);
        }
        MonthlySalaryRange rmb = parseMonthlySalaryRange(raw);
        if (rmb == null) {
            return new StructuredSalary("CNY", null, null, null, null, 12, openEnded, raw);
        }
        return new StructuredSalary("CNY", rmb.minK() * 1000.0, rmb.maxK() * 1000.0,
                rmb.minK(), rmb.maxK(), rmb.months(), openEnded, raw);
    }

    /** 保留小数档位边界，供平台采集筛选与国内人民币大盘统计使用（外币薪资严格返回 null，防误算为人民币）。 */
    public static MonthlySalaryRange parseMonthlySalaryRange(String salary) {
        if (salary == null) return null;
        String s = salary.trim();
        if (s.isEmpty()) return null;
        if (s.contains("面议") || s.contains("天") || s.contains("日") || s.contains("时") || s.contains("小时")) {
            return null;
        }
        // M5 防漂移守卫：外币薪资绝不被兜底正则剥掉符号后误算为人民币 K
        if (detectForeignCurrency(s) != null) {
            return null;
        }
        s = s.replace(" ", "").replace(",", "")
                .replaceAll("(?i)人民币|RMB|CNY|￥|¥", "")
                .replace("～", "-").replace("~", "-")
                .replace("—", "-").replace("–", "-").replace("－", "-")
                .replace("至", "-");

        int months = 12;
        // 提取 months=xx（兼容 ·16薪 / 14薪 / 15个月 / ·14月，不误伤 8000元/月 或 每月）
        Matcher mMonths = Pattern.compile("[·\\.\\-×xX*]?([0-9]{1,2})(?:薪|个月|月薪)|[·\\.\\-×xX*]([0-9]{1,2})月(?!薪)").matcher(s);
        if (mMonths.find()) {
            String rawMonths = mMonths.group(1) != null ? mMonths.group(1) : mMonths.group(2);
            try {
                int parsed = Integer.parseInt(rawMonths);
                if (parsed >= 12 && parsed <= 36) {
                    months = parsed;
                }
            } catch (Exception ignore) {}
            s = s.substring(0, mMonths.start());
        }

        boolean isAnnual = s.contains("/年") || s.endsWith("年") || s.startsWith("年薪") || s.startsWith("每年");
        int divisor = isAnnual ? months : 1;
        // 先归并复合中文单位（万元→万、千元→千），保留独立“元”作为显式单位，避免 “950元-1.2千元/月” 丢失元单位后错继承“千”
        s = s.replaceFirst("^(?:年薪|每年)[:：]?", "").replace("/月", "").replace("/年", "")
                .replace("每月", "").replace("每年", "")
                .replace("以上", "").replace("起步", "").replace("起", "").replace("+", "")
                .replace("万元", "万").replace("千元", "千");

        Double minValK = null;
        Double maxValK = null;

        // 1. 通用中文/K/元区间（支持两侧各自带单位，如 950元-1.2千、8500元-1.2万、8千-1.2万、1.5-2.5万、20-40K、8000-15000）
        Matcher mFlexRange = Pattern.compile(
                "^(\\d+(?:\\.\\d+)?)([Kk万千元]?)\\-(\\d+(?:\\.\\d+)?)([Kk万千元]?)$"
        ).matcher(s);
        Matcher mFlexSingle = Pattern.compile(
                "^(\\d+(?:\\.\\d+)?)([Kk万千元]?)$"
        ).matcher(s);

        if (mFlexRange.find()) {
            double v1 = Double.parseDouble(mFlexRange.group(1));
            String u1 = mFlexRange.group(2);
            double v2 = Double.parseDouble(mFlexRange.group(3));
            String u2 = mFlexRange.group(4);
            // 仅当左侧完全无单位且数值 <1000 时继承右侧单位（如 1.5-2.5万、20-40K）；显式带“元”或 >=1000 绝不继承
            if (u1.isEmpty() && !u2.isEmpty() && v1 < 1000) {
                u1 = u2;
            }
            minValK = toMonthlyK(v1, u1, divisor);
            maxValK = toMonthlyK(v2, u2, divisor);
        } else if (mFlexSingle.find()) {
            double v1 = Double.parseDouble(mFlexSingle.group(1));
            String u1 = mFlexSingle.group(2);
            if (!u1.isEmpty() || v1 >= 1000) {
                minValK = toMonthlyK(v1, u1, divisor);
                maxValK = minValK;
            }
        } else {
            // 兜底：保留数字/小数点/K/万/千/元/- 做宽松解析
            String cleaned = s.replaceAll("[^0-9\\.Kk万千元\\-]", "");
            Matcher mFallbackRange = Pattern.compile(
                    "^(\\d+(?:\\.\\d+)?)([Kk万千元]?)\\-(\\d+(?:\\.\\d+)?)([Kk万千元]?)$"
            ).matcher(cleaned);
            Matcher mFallbackSingle = Pattern.compile("^(\\d+(?:\\.\\d+)?)([Kk万千元])$").matcher(cleaned);
            if (mFallbackRange.find()) {
                double v1 = Double.parseDouble(mFallbackRange.group(1));
                String u1 = mFallbackRange.group(2);
                double v2 = Double.parseDouble(mFallbackRange.group(3));
                String u2 = mFallbackRange.group(4);
                if (u1.isEmpty() && !u2.isEmpty() && v1 < 1000) u1 = u2;
                minValK = toMonthlyK(v1, u1, divisor);
                maxValK = toMonthlyK(v2, u2, divisor);
            } else if (mFallbackSingle.find()) {
                minValK = toMonthlyK(Double.parseDouble(mFallbackSingle.group(1)), mFallbackSingle.group(2), divisor);
                maxValK = minValK;
            }
        }

        if (minValK == null || maxValK == null || minValK <= 0 || maxValK <= 0) return null;
        if (minValK > maxValK) {
            double tmp = minValK;
            minValK = maxValK;
            maxValK = tmp;
        }

        return new MonthlySalaryRange(minValK, maxValK, months, isAnnual);
    }

    private static Double toMonthlyK(double value, String unit, int divisor) {
        if (value <= 0) return null;
        double valK;
        if ("万".equals(unit)) {
            valK = value * 10.0;
        } else if ("k".equalsIgnoreCase(unit) || "千".equals(unit)) {
            valK = value;
        } else if ("元".equals(unit)) {
            valK = value / 1000.0;
        } else if (unit == null || unit.isEmpty()) {
            // 无单位纯数字仅在像 8000-15000 这样的元/月场景才视为元，避免误解析“10-15”无单位脏串
            if (value >= 1000) {
                valK = value / 1000.0;
            } else {
                return null;
            }
        } else {
            return null;
        }
        return valK / divisor;
    }

    /** KPI 指标 */
    public static class Kpi {
        public long total;
        public long delivered;
        public long pending;
        public long filtered;
        public long failed;
        public Double avgMonthlyK; // 平均中位数K
    }

    /** 通用 name-value 项 */
    public static class NameValue {
        public String name;
        public long value;
        public NameValue() {}
        public NameValue(String name, long value) { this.name = name; this.value = value; }
    }

    /** 薪资桶 */
    public static class BucketValue {
        public String bucket;
        public long value;
        public BucketValue() {}
        public BucketValue(String bucket, long value) { this.bucket = bucket; this.value = value; }
    }

    /** 图表集合 */
    public static class Charts {
        public List<NameValue> byStatus;
        public List<NameValue> byCity;
        public List<NameValue> byIndustry;
        public List<NameValue> byCompany;
        public List<NameValue> byExperience;
        public List<NameValue> byDegree;
        public List<BucketValue> salaryBuckets;
        public List<NameValue> dailyTrend; // date 作为 name
        public List<NameValue> hrActivity;
    }

    /** 统计响应 */
    public static class StatsResponse {
        public Kpi kpi;
        public Charts charts;
    }

    /** 列表分页响应 */
    public static class PagedResult {
        public List<BossJobDataEntity> items;
        public long total;
        public int page;
        public int size;
    }

    /**
     * 获取投递分析统计与图表数据
     */
    public StatsResponse getBossStats() {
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
        charts.hrActivity = new ArrayList<>();

        try (Connection conn = dataSource.getConnection()) {
            // KPI 基本计数
            resp.kpi.total = scalarCount(conn, "SELECT COUNT(*) FROM boss_data");
            resp.kpi.delivered = scalarCount(conn, "SELECT COUNT(*) FROM boss_data WHERE delivery_status='已投递'");
            resp.kpi.pending = scalarCount(conn, "SELECT COUNT(*) FROM boss_data WHERE delivery_status='未投递'");
            resp.kpi.filtered = scalarCount(conn, "SELECT COUNT(*) FROM boss_data WHERE delivery_status='已过滤'");
            resp.kpi.failed = scalarCount(conn, "SELECT COUNT(*) FROM boss_data WHERE delivery_status='投递失败'");

            // 平均中位数K（忽略面议）
            double sumMedian = 0.0; long countMedian = 0;
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT salary FROM boss_data WHERE salary IS NOT NULL")) {
                while (rs.next()) {
                    String s = rs.getString(1);
                    SalaryInfo info = parseSalary(s);
                    if (info != null && info.medianK != null) {
                        sumMedian += info.medianK;
                        countMedian++;
                    }
                }
            }
            resp.kpi.avgMonthlyK = countMedian > 0 ? Math.round((sumMedian / countMedian) * 100.0) / 100.0 : null;

            // byStatus
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT delivery_status, COUNT(*) AS cnt FROM boss_data GROUP BY delivery_status")) {
                while (rs.next()) charts.byStatus.add(new NameValue(nullSafe(rs.getString(1)), rs.getLong(2)));
            }

            // byCity TOP10（保留）
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT location, COUNT(*) AS cnt FROM boss_data GROUP BY location ORDER BY cnt DESC LIMIT 10")) {
                while (rs.next()) charts.byCity.add(new NameValue(nullSafe(rs.getString(1)), rs.getLong(2)));
            }

            // byIndustry TOP10（新增）
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT industry, COUNT(*) AS cnt FROM boss_data GROUP BY industry ORDER BY cnt DESC LIMIT 10")) {
                while (rs.next()) charts.byIndustry.add(new NameValue(nullSafe(rs.getString(1)), rs.getLong(2)));
            }

            // byCompany TOP10
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT company_name, COUNT(*) AS cnt FROM boss_data GROUP BY company_name ORDER BY cnt DESC LIMIT 10")) {
                while (rs.next()) charts.byCompany.add(new NameValue(nullSafe(rs.getString(1)), rs.getLong(2)));
            }

            // byExperience
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT experience, COUNT(*) AS cnt FROM boss_data GROUP BY experience")) {
                while (rs.next()) charts.byExperience.add(new NameValue(nullSafe(rs.getString(1)), rs.getLong(2)));
            }

            // byDegree
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT degree, COUNT(*) AS cnt FROM boss_data GROUP BY degree")) {
                while (rs.next()) charts.byDegree.add(new NameValue(nullSafe(rs.getString(1)), rs.getLong(2)));
            }

            // dailyTrend（按日期聚合）
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT substr(created_at,1,10) AS d, COUNT(*) AS cnt FROM boss_data GROUP BY d ORDER BY d")) {
                while (rs.next()) charts.dailyTrend.add(new NameValue(nullSafe(rs.getString(1)), rs.getLong(2)));
            }

            // hrActivity（仅统计活跃状态非空的 hr_name 计数）
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT hr_name, COUNT(*) AS cnt FROM boss_data WHERE hr_active_status IS NOT NULL AND TRIM(hr_active_status) <> '' GROUP BY hr_name")) {
                while (rs.next()) charts.hrActivity.add(new NameValue(nullSafe(rs.getString(1)), rs.getLong(2)));
            }

            // salaryBuckets（基于中位数K按档统计，动态上限）
            long b0_10=0,b10_15=0,b15_20=0,b20_top=0,b_ge_top=0;
            double maxMedian = 0.0;
            List<Double> medians = new ArrayList<>();
            try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery("SELECT salary FROM boss_data WHERE salary IS NOT NULL")) {
                while (rs.next()) {
                    SalaryInfo info = parseSalary(rs.getString(1));
                    if (info == null || info.medianK == null) continue;
                    double m = info.medianK;
                    medians.add(m);
                    if (m > maxMedian) maxMedian = m;
                }
            }
            int topEdge = (int) Math.ceil(maxMedian / 5.0) * 5; // 向上取整到5的倍数
            if (topEdge <= 20) topEdge = 25; // 避免区间过窄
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
            log.error("获取Boss统计失败: {}", e.getMessage(), e);
            // 失败时返回空集合，避免前端崩溃
            resp.charts = charts;
            return resp;
        }
    }

    /**
     * 获取投递分析统计与图表数据（按筛选条件）
     */
    public StatsResponse getBossStats(
            List<String> statuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            boolean filterHeadhunter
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
        charts.hrActivity = new ArrayList<>();

        try {
            // 构造与列表相同的筛选条件
            QueryWrapper<BossJobDataEntity> wrapper = new QueryWrapper<>();
            if (statuses != null && !statuses.isEmpty()) {
                wrapper.in("delivery_status", statuses);
            }
            if (StringUtils.isNotBlank(location)) wrapper.eq("location", location);
            if (StringUtils.isNotBlank(experience)) wrapper.eq("experience", experience);
            if (StringUtils.isNotBlank(degree)) wrapper.eq("degree", degree);

            if (StringUtils.isNotBlank(keyword)) {
                wrapper.and(w -> w.like("company_name", keyword)
                        .or().like("job_name", keyword)
                        .or().like("hr_name", keyword));
            }
            if (filterHeadhunter) {
                wrapper.and(w -> w.isNull("hr_position").or().notLike("hr_position", "猎头"));
            }
            wrapper.orderByDesc("created_at");

            List<BossJobDataEntity> all = bossJobDataMapper.selectList(wrapper);

            // 内存进行薪资区间过滤（按中位数K）
            List<BossJobDataEntity> filtered = new ArrayList<>();
            double sumMedian = 0.0; long countMedian = 0;
            for (BossJobDataEntity e : all) {
                SalaryInfo info = parseSalary(e.getSalary());
                boolean passSalary;
                if (minK == null && maxK == null) {
                    passSalary = true;
                } else {
                    if (info == null || info.medianK == null) passSalary = false; // 面议或不可解析
                    else {
                        boolean ok = true;
                        if (minK != null) ok = ok && (info.medianK >= minK);
                        if (maxK != null) ok = ok && (info.medianK <= maxK);
                        passSalary = ok;
                    }
                }
                if (passSalary) {
                    filtered.add(e);
                    if (info != null && info.medianK != null) { sumMedian += info.medianK; countMedian++; }
                }
            }

            // KPI
            resp.kpi.total = filtered.size();
            resp.kpi.delivered = filtered.stream().filter(e -> "已投递".equals(e.getDeliveryStatus())).count();
            resp.kpi.pending = filtered.stream().filter(e -> "未投递".equals(e.getDeliveryStatus())).count();
            resp.kpi.filtered = filtered.stream().filter(e -> "已过滤".equals(e.getDeliveryStatus())).count();
            resp.kpi.failed = filtered.stream().filter(e -> "投递失败".equals(e.getDeliveryStatus())).count();
            resp.kpi.avgMonthlyK = countMedian > 0 ? Math.round((sumMedian / countMedian) * 100.0) / 100.0 : null;

            // Charts - 分组聚合（在内存中统计）
            Map<String, Long> byStatus = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getDeliveryStatus()), Collectors.counting()));
            byStatus.forEach((k, v) -> charts.byStatus.add(new NameValue(k, v)));

            Map<String, Long> byCity = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getLocation()), Collectors.counting()));
            byCity.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(10)
                    .forEach(en -> charts.byCity.add(new NameValue(en.getKey(), en.getValue())));

            // byIndustry TOP10
            Map<String, Long> byIndustry = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getIndustry()), Collectors.counting()));
            byIndustry.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(10)
                    .forEach(en -> charts.byIndustry.add(new NameValue(en.getKey(), en.getValue())));

            Map<String, Long> byCompany = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getCompanyName()), Collectors.counting()));
            byCompany.entrySet().stream()
                    .sorted((a, b) -> Long.compare(b.getValue(), a.getValue()))
                    .limit(10)
                    .forEach(en -> charts.byCompany.add(new NameValue(en.getKey(), en.getValue())));

            Map<String, Long> byExp = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getExperience()), Collectors.counting()));
            byExp.forEach((k, v) -> charts.byExperience.add(new NameValue(k, v)));

            Map<String, Long> byDeg = filtered.stream()
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getDegree()), Collectors.counting()));
            byDeg.forEach((k, v) -> charts.byDegree.add(new NameValue(k, v)));

            // dailyTrend（created_at 到天）
            Map<String, Long> byDay = filtered.stream()
                    .collect(Collectors.groupingBy(e -> {
                        LocalDateTime t = e.getCreatedAt();
                        return t == null ? "未知" : String.format("%04d-%02d-%02d", t.getYear(), t.getMonthValue(), t.getDayOfMonth());
                    }, Collectors.counting()));
            byDay.entrySet().stream()
                    .sorted(Map.Entry.comparingByKey())
                    .forEach(en -> charts.dailyTrend.add(new NameValue(en.getKey(), en.getValue())));

            // hrActivity（活跃状态非空的 hr_name 计数）
            Map<String, Long> hrAct = filtered.stream()
                    .filter(e -> e.getHrActiveStatus() != null && !e.getHrActiveStatus().trim().isEmpty())
                    .collect(Collectors.groupingBy(e -> nullSafe(e.getHrName()), Collectors.counting()));
            hrAct.forEach((k, v) -> charts.hrActivity.add(new NameValue(k, v)));

            // salaryBuckets（动态上限）
            long b0_10=0,b10_15=0,b15_20=0,b20_top=0,b_ge_top=0;
            double maxMedian = 0.0;
            List<Double> medians = new ArrayList<>();
            for (BossJobDataEntity e : filtered) {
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

            resp.charts = charts;
            return resp;
        } catch (Exception e) {
            log.error("获取Boss筛选统计失败: {}", e.getMessage(), e);
            resp.charts = charts;
            return resp;
        }
    }

    private long scalarCount(Connection conn, String sql) throws Exception {
        try (Statement st = conn.createStatement(); ResultSet rs = st.executeQuery(sql)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    private String nullSafe(String s) { return s == null || s.isEmpty() ? "未知" : s; }

    /**
     * 列表查询（分页 + 筛选 + 关键词 + 薪资区间基于中位数K）
     */
    public PagedResult listBossJobs(
            List<String> statuses,
            String location,
            String experience,
            String degree,
            Double minK,
            Double maxK,
            String keyword,
            int page,
            int size,
            boolean filterHeadhunter
    ) {
        if (page <= 0) page = 1;
        if (size <= 0) size = 20;

        QueryWrapper<BossJobDataEntity> wrapper = new QueryWrapper<>();
        if (statuses != null && !statuses.isEmpty()) {
            wrapper.in("delivery_status", statuses);
        }
        if (StringUtils.isNotBlank(location)) wrapper.eq("location", location);
        if (StringUtils.isNotBlank(experience)) wrapper.eq("experience", experience);
        if (StringUtils.isNotBlank(degree)) wrapper.eq("degree", degree);

        if (StringUtils.isNotBlank(keyword)) {
            wrapper.and(w -> w.like("company_name", keyword)
                    .or().like("job_name", keyword)
                    .or().like("hr_name", keyword));
        }

        // 查询阶段过滤猎头：hr_position 不包含“猎头”或为空
        if (filterHeadhunter) {
            wrapper.and(w -> w.isNull("hr_position").or().notLike("hr_position", "猎头"));
        }

        wrapper.orderByDesc("created_at");

        // 取符合条件的记录（猎头已在查询阶段过滤），随后在内存进行薪资区间过滤与分页
        List<BossJobDataEntity> all = bossJobDataMapper.selectList(wrapper);

        List<BossJobDataEntity> filtered = new ArrayList<>();
        for (BossJobDataEntity e : all) {
            if (minK == null && maxK == null) {
                filtered.add(e);
            } else {
                SalaryInfo info = parseSalary(e.getSalary());
                if (info == null || info.medianK == null) continue; // 面议或不可解析
                boolean ok = true;
                if (minK != null) ok = ok && (info.medianK >= minK);
                if (maxK != null) ok = ok && (info.medianK <= maxK);
                if (ok) filtered.add(e);
            }
        }

        int total = filtered.size();
        int from = Math.max(0, (page - 1) * size);
        int to = Math.min(total, from + size);
        List<BossJobDataEntity> pageItems = from >= to ? Collections.emptyList() : filtered.subList(from, to);

        PagedResult result = new PagedResult();
        result.items = pageItems;
        result.total = total;
        result.page = page;
        result.size = size;
        return result;
    }

    /**
     * 刷新数据：执行列顺序检查，并执行 VACUUM 以优化数据库；返回当前总数
     */
    public Map<String, Object> reloadBossData() {
        Map<String, Object> resp = new HashMap<>();
        Connection conn = null;
        try {
            ensureBossDataColumnOrder();
            conn = dataSource.getConnection();
            try (Statement st = conn.createStatement()) {
                try { st.execute("PRAGMA wal_checkpoint(TRUNCATE)"); } catch (Exception ignore) {}
                try { st.execute("VACUUM"); } catch (Exception ignore) {}
            }
            long total = scalarCount(conn, "SELECT COUNT(*) FROM boss_data");
            resp.put("success", true);
            resp.put("message", "刷新完成");
            resp.put("total", total);
        } catch (Exception e) {
            log.warn("刷新boss_data失败: {}", e.getMessage());
            resp.put("success", false);
            resp.put("message", "刷新失败: " + e.getMessage());
        } finally {
            try { if (conn != null) conn.close(); } catch (Exception ignore) {}
        }
        return resp;
    }
    /** 任务中心只更新巡检三项。禁止读出整份平台设置再覆盖同期修改的简历、筛选或自动联系选项。 */
    public void updateMonitorPlan(Integer enabled, Integer minutes, String hours) {
        var existing = getFirstConfig();
        if (existing == null) {
            var first = new BossConfigEntity();
            first.setMonitorEnabled(enabled);
            first.setMonitorIntervalMinutes(minutes);
            first.setMonitorActiveHours(hours);
            saveOrUpdateFirstSelective(first);
            return;
        }
        var patch = new com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper<BossConfigEntity>()
                .eq("id", existing.getId())
                .set(enabled != null, "monitor_enabled", enabled)
                .set(minutes != null, "monitor_interval_minutes", minutes)
                .set(hours != null, "monitor_active_hours", hours);
        if (bossConfigMapper.update(null, patch) != 1) throw new IllegalStateException("巡检计划已变化，请刷新后重试");
    }
}
