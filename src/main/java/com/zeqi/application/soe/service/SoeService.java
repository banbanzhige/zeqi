package com.zeqi.application.soe.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.ConfigService;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.dto.SoeModels.SoeConfigDto;
import com.zeqi.application.soe.entity.SoeConfigEntity;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.mapper.SoeConfigMapper;
import com.zeqi.application.soe.mapper.SoeJobMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;

/**
 * 央国企招聘（soe）配置、入库统计与过期沉降基础服务。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class SoeService {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final long CONFIG_ROW_ID = 1L;
    public static final String CFG_SOE_MONITOR_USER_CONFIGURED = "SOE_MONITOR_USER_CONFIGURED";
    static final String RECRUITMENT_EXPIRED = "已过报名截止";
    private static final List<String> DEFAULT_RECRUITMENT_TYPES = List.of(
            SoeModels.RECRUIT_CAMPUS,
            SoeModels.RECRUIT_SOCIAL,
            SoeModels.RECRUIT_INTERN,
            SoeModels.RECRUIT_GENERAL
    );

    private final SoeConfigMapper soeConfigMapper;
    private final SoeJobMapper soeJobMapper;
    private final DataSource dataSource;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private ConfigService configService;

    private volatile boolean monitorUserConfiguredFallback;

    public SoeConfigDto getConfig() {
        SoeConfigEntity entity = soeConfigMapper != null ? soeConfigMapper.selectById(CONFIG_ROW_ID) : null;
        if (entity == null) {
            return defaultConfigDto();
        }
        return toDto(entity);
    }

    /** 任务中心只修改巡检字段，避免把旧筛选条件、用量或来源选择写回。 */
    public void updateMonitorPlan(Integer enabled, Integer minutes, String hours) {
        if (soeConfigMapper == null) throw new IllegalStateException("平台配置暂不可用");
        var row = new SoeConfigEntity();
        row.setId(CONFIG_ROW_ID);
        row.setMonitorEnabled(enabled);
        row.setMonitorIntervalMinutes(minutes);
        row.setMonitorActiveHours(hours);
        row.setUpdatedAt(LocalDateTime.now());
        if (soeConfigMapper.selectById(CONFIG_ROW_ID) == null) {
            soeConfigMapper.insert(row);
        } else {
            soeConfigMapper.updateById(row);
        }
        markMonitorUserConfigured();
    }

    public SoeConfigDto saveConfig(SoeConfigDto incoming) {
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            SoeConfigDto saved = persistConfigRow(incoming);
            markMonitorUserConfigured();
            return saved;
        });
    }

    /**
     * 首次点击主页面「立即拉取」时：若用户从未在平台配置中显式保存过巡检开关且当前为关闭态，
     * 自动开启每 6 小时免登录低频巡检；若用户之后手动关闭并保存配置，则永久尊重用户选择不再自动重开。
     */
    public boolean autoEnableMonitorOnFirstScanIfUnconfigured() {
        if (soeConfigMapper == null) return false;
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            if (isMonitorUserConfigured()) return false;
            SoeConfigEntity row = soeConfigMapper.selectById(CONFIG_ROW_ID);
            if (row == null) {
                SoeConfigEntity created = new SoeConfigEntity();
                created.setId(CONFIG_ROW_ID);
                created.setMonitorEnabled(1);
                return soeConfigMapper.insert(created) > 0;
            }
            if (Integer.valueOf(1).equals(row.getMonitorEnabled())) return false;
            return soeConfigMapper.update(null, new UpdateWrapper<SoeConfigEntity>()
                    .eq("id", CONFIG_ROW_ID).set("monitor_enabled", 1)) > 0;
        });
    }

    public boolean isMonitorUserConfigured() {
        if (configService != null) {
            return "1".equals(configService.getConfigValue(CFG_SOE_MONITOR_USER_CONFIGURED));
        }
        return monitorUserConfiguredFallback;
    }

    private void markMonitorUserConfigured() {
        if (configService == null) {
            monitorUserConfiguredFallback = true;
        } else if (!configService.updateConfig(CFG_SOE_MONITOR_USER_CONFIGURED, "1")) {
            throw new IllegalStateException("保存央国企巡检开关失败");
        }
    }

    private SoeConfigDto persistConfigRow(SoeConfigDto incoming) {
        SoeConfigDto safe = sanitizeConfig(incoming);
        LocalDateTime now = LocalDateTime.now();
        SoeConfigEntity entity = new SoeConfigEntity();
        entity.setId(CONFIG_ROW_ID);
        entity.setMonitorEnabled(safe.isMonitorEnabled() ? 1 : 0);
        entity.setMonitorIntervalMinutes(safe.getMonitorIntervalMinutes());
        entity.setMonitorActiveHours(safe.getMonitorActiveHours());
        entity.setTargetCitiesJson(toJson(safe.getTargetCities()));
        entity.setIguopinCityWideFetch(safe.isIguopinCityWideFetch() ? 1 : 0);
        entity.setIguopinKeywordFetch(safe.isIguopinKeywordFetch() ? 1 : 0);
        entity.setNcssIncludeUnclassified(safe.isNcssIncludeUnclassified() ? 1 : 0);
        entity.setNcssIncludePrivate(safe.isNcssIncludePrivate() ? 1 : 0);
        entity.setRecruitmentTypesJson(toJson(safe.getRecruitmentTypes()));
        entity.setIguopinMaxScanPerCity(safe.getIguopinMaxScanPerCity());
        entity.setIguopinMaxScanPerKeyword(safe.getIguopinMaxScanPerKeyword());
        entity.setNcssMaxScanPerCity(safe.getNcssMaxScanPerCity());
        entity.setAtsMaxJobsPerSource(safe.getAtsMaxJobsPerSource());
        entity.setDeadlineRemindDays(safe.getDeadlineRemindDays());
        entity.setAutoArchiveExpired(safe.isAutoArchiveExpired() ? 1 : 0);
        entity.setCatalogRemoteUrl(safe.getCatalogRemoteUrl());
        entity.setUpdatedAt(now);

        if (soeConfigMapper != null) {
            int saved = soeConfigMapper.selectById(CONFIG_ROW_ID) == null
                    ? soeConfigMapper.insert(entity) : soeConfigMapper.updateById(entity);
            if (saved == 0) throw new IllegalStateException("保存央国企配置失败");
        }
        safe.setUpdatedAt(now);
        return safe;
    }

    public long countTodayDeliveredJobs() {
        if (soeJobMapper == null) return 0L;
        LocalDateTime startOfDay = LocalDate.now().atStartOfDay();
        return soeJobMapper.selectCount(new QueryWrapper<SoeJobEntity>()
                .eq("delivery_status", "已投递")
                .ge("delivered_at", startOfDay));
    }

    /**
     * 将已过报名截止日期的在招央国企岗位自动沉降为 CLOSED_CONFIRMED，绝不修改 updated_at。
     */
    public int expireOverdueJobs(LocalDateTime now) {
        if (dataSource == null) return 0;
        String cutoff = (now != null ? now : LocalDateTime.now()).toString();
        String sql = "UPDATE soe_data SET observation_status = ?, recruitment_status = '" + RECRUITMENT_EXPIRED + "', " +
                "closed_at = COALESCE(closed_at, deadline_at) " +
                "WHERE COALESCE(observation_status, ?) IN (?, ?) " +
                "AND COALESCE(user_ignored, 0) = 0 AND COALESCE(user_archived, 0) = 0 " +
                "AND deadline_at IS NOT NULL AND TRIM(deadline_at) <> '' AND deadline_at < ?";
        return ScoringWriteLock.executeInWriteTransaction(transactionManager, null, () -> {
            try (Connection conn = dataSource.getConnection();
                 PreparedStatement ps = conn.prepareStatement(sql)) {
                ps.setString(1, BossService.OBS_CLOSED_CONFIRMED);
                ps.setString(2, BossService.OBS_ACTIVE);
                ps.setString(3, BossService.OBS_ACTIVE);
                ps.setString(4, BossService.OBS_UNSEEN_RECENTLY);
                ps.setString(5, cutoff);
                return ps.executeUpdate();
            } catch (Exception e) {
                log.warn("央国企过期岗位沉降失败: {}", e.getMessage());
                return 0;
            }
        });
    }

    public static SoeConfigDto defaultConfigDto() {
        return SoeConfigDto.builder()
                .monitorEnabled(false)
                .monitorIntervalMinutes(360)
                .monitorActiveHours("08:00-22:00")
                .targetCities(new ArrayList<>())
                .iguopinCityWideFetch(true)
                .iguopinKeywordFetch(false)
                .ncssIncludeUnclassified(true)
                .ncssIncludePrivate(false)
                .recruitmentTypes(new ArrayList<>(DEFAULT_RECRUITMENT_TYPES))
                .iguopinMaxScanPerCity(120)
                .iguopinMaxScanPerKeyword(60)
                .ncssMaxScanPerCity(80)
                .atsMaxJobsPerSource(200)
                .deadlineRemindDays(3)
                .autoArchiveExpired(true)
                .catalogRemoteUrl(null)
                .build();
    }

    private static SoeConfigDto toDto(SoeConfigEntity e) {
        List<String> recTypes = parseStringList(e.getRecruitmentTypesJson());
        if (recTypes.isEmpty()) recTypes = new ArrayList<>(DEFAULT_RECRUITMENT_TYPES);
        return SoeConfigDto.builder()
                .monitorEnabled(Integer.valueOf(1).equals(e.getMonitorEnabled()))
                .monitorIntervalMinutes(clamp(e.getMonitorIntervalMinutes(), 60, 1440, 360))
                .monitorActiveHours(nonBlankOr(e.getMonitorActiveHours(), "08:00-22:00"))
                .targetCities(parseStringList(e.getTargetCitiesJson()))
                .iguopinCityWideFetch(e.getIguopinCityWideFetch() == null || e.getIguopinCityWideFetch() == 1)
                .iguopinKeywordFetch(Integer.valueOf(1).equals(e.getIguopinKeywordFetch()))
                .ncssIncludeUnclassified(e.getNcssIncludeUnclassified() == null || e.getNcssIncludeUnclassified() == 1)
                .ncssIncludePrivate(Integer.valueOf(1).equals(e.getNcssIncludePrivate()))
                .recruitmentTypes(recTypes)
                .iguopinMaxScanPerCity(clamp(e.getIguopinMaxScanPerCity(), 20, com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(400), 120))
                .iguopinMaxScanPerKeyword(clamp(e.getIguopinMaxScanPerKeyword(), 20, com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(200), 60))
                .ncssMaxScanPerCity(clamp(e.getNcssMaxScanPerCity(), 20, com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(200), 80))
                .atsMaxJobsPerSource(clamp(e.getAtsMaxJobsPerSource(), 20, com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(500), 200))
                .deadlineRemindDays(clamp(e.getDeadlineRemindDays(), 0, 14, 3))
                .autoArchiveExpired(e.getAutoArchiveExpired() == null || e.getAutoArchiveExpired() == 1)
                .catalogRemoteUrl(e.getCatalogRemoteUrl())
                .updatedAt(e.getUpdatedAt())
                .build();
    }

    private static SoeConfigDto sanitizeConfig(SoeConfigDto raw) {
        SoeConfigDto base = raw != null ? raw : defaultConfigDto();
        LinkedHashSet<String> cities = new LinkedHashSet<>();
        if (base.getTargetCities() != null) {
            for (String c : base.getTargetCities()) {
                if (c != null && !c.trim().isEmpty()) {
                    if (!SoeCityCodes.isNationwide(c) && SoeCityCodes.resolve(c).isEmpty()) {
                        throw new IllegalArgumentException("暂不支持采集城市「" + c.trim() + "」，请选择支持的城市或填写「全国」");
                    }
                    cities.add(SoeCityCodes.isNationwide(c) ? "全国" : c.trim());
                }
            }
        }
        LinkedHashSet<String> types = new LinkedHashSet<>();
        if (base.getRecruitmentTypes() != null) {
            for (String t : base.getRecruitmentTypes()) {
                if (t == null) continue;
                String u = t.trim().toUpperCase();
                if (DEFAULT_RECRUITMENT_TYPES.contains(u)) {
                    types.add(u);
                }
            }
        }
        if (types.isEmpty()) types.addAll(DEFAULT_RECRUITMENT_TYPES);

        String remoteUrl = base.getCatalogRemoteUrl() != null ? base.getCatalogRemoteUrl().trim() : null;
        if (remoteUrl != null && remoteUrl.isEmpty()) remoteUrl = null;
        String activeHours = nonBlankOr(base.getMonitorActiveHours(), "08:00-22:00");
        if (!activeHours.matches("(?:[01]\\d|2[0-3]):[0-5]\\d-(?:[01]\\d|2[0-3]):[0-5]\\d")) {
            throw new IllegalArgumentException("巡检时段请填写 HH:mm-HH:mm，例如 08:00-22:00");
        }

        return SoeConfigDto.builder()
                .monitorEnabled(base.isMonitorEnabled())
                .monitorIntervalMinutes(clamp(base.getMonitorIntervalMinutes(), 60, 1440, 360))
                .monitorActiveHours(activeHours)
                .targetCities(new ArrayList<>(cities))
                .iguopinCityWideFetch(base.isIguopinCityWideFetch())
                .iguopinKeywordFetch(base.isIguopinKeywordFetch())
                .ncssIncludeUnclassified(base.isNcssIncludeUnclassified())
                .ncssIncludePrivate(base.isNcssIncludePrivate())
                .recruitmentTypes(new ArrayList<>(types))
                .iguopinMaxScanPerCity(clamp(base.getIguopinMaxScanPerCity(), 20, com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(400), 120))
                .iguopinMaxScanPerKeyword(clamp(base.getIguopinMaxScanPerKeyword(), 20, com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(200), 60))
                .ncssMaxScanPerCity(clamp(base.getNcssMaxScanPerCity(), 20, com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(200), 80))
                .atsMaxJobsPerSource(clamp(base.getAtsMaxJobsPerSource(), 20, com.zeqi.worker.utils.CollectionLimitPolicy.effectiveMax(500), 200))
                .deadlineRemindDays(clamp(base.getDeadlineRemindDays(), 0, 14, 3))
                .autoArchiveExpired(base.isAutoArchiveExpired())
                .catalogRemoteUrl(remoteUrl)
                .build();
    }

    public static List<String> parseStringList(String json) {
        if (json == null || json.isBlank()) return new ArrayList<>();
        try {
            List<String> list = MAPPER.readValue(json, new TypeReference<>() {});
            return list != null ? new ArrayList<>(list) : new ArrayList<>();
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception e) {
            return "[]";
        }
    }

    private static int clamp(Integer value, int min, int max, int fallback) {
        if (value == null || value == 0 && min > 0) return fallback;
        return Math.max(min, Math.min(max, value));
    }

    private static String nonBlankOr(String v, String fallback) {
        return (v != null && !v.isBlank()) ? v.trim() : fallback;
    }
}
