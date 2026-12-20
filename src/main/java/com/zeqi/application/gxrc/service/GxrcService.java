package com.zeqi.application.gxrc.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.gxrc.GxrcJobKey;
import com.zeqi.application.gxrc.dto.GxrcModels.GxrcConfigDto;
import com.zeqi.application.gxrc.entity.GxrcConfigEntity;
import com.zeqi.application.gxrc.entity.GxrcJobEntity;
import com.zeqi.application.gxrc.mapper.GxrcConfigMapper;
import com.zeqi.application.gxrc.mapper.GxrcJobMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.GxrcPlatformJobAdapter;
import com.zeqi.application.scoring.service.GeoLocationService;
import com.zeqi.application.scoring.service.JobChangeLogService;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PlatformCommFetcher;
import com.zeqi.application.scoring.service.PlatformSyncSession;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.service.BossService;
import com.zeqi.worker.gxrc.GxrcDictionaries;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 广西人才网（gxrc）配置、岗位存储、当日额度预占与切号守卫服务。
 * <p>
 * 工程红线：
 * 1. 复扫老岗位仅刷新观测字段与按需补齐详情，严禁修改 updated_at；
 * 2. 摘要绝不覆盖已获取的完整 JD（jd_complete = 1）；
 * 3. hr_active_status 严禁写入「不在线」「在线直聊」等误触发 hrHeatRank 高分的文案；
 * 4. 历史投递回填保留平台实际精度且不传当前时间，不污染今日投递计数；
 * 5. 切号守卫仅存不可逆 SHA-256 指纹，不匹配时暂停同步但不清空已有本地数据。
 */
@Slf4j
@Service
@DependsOn("scoringSchemaInitializer")
public class GxrcService {

    public static final long CONFIG_ROW_ID = 1L;
    private static final int MAX_KEYWORDS = 12;
    private static final int MAX_LOCATIONS = 30;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public static final String GEO_CONFLICT = "GXRC_CONFLICT";
    public static final String PRECISION_DATE = "DATE";
    public static final String PRECISION_DATETIME = "DATETIME";
    public static final String PRECISION_UNKNOWN = "UNKNOWN";

    public enum AccountGuardStatus {
        INITIALIZED,
        MATCHED,
        MISMATCH,
        UNKNOWN_IDENTITY
    }

    public record AccountGuardResult(AccountGuardStatus status, String fingerprint, String message) {
        public boolean isAllowed() {
            return status == AccountGuardStatus.INITIALIZED || status == AccountGuardStatus.MATCHED;
        }
    }

    public record UpsertOutcome(GxrcJobEntity entity, boolean insertedNew, boolean metadataChanged) {
        public UpsertOutcome(GxrcJobEntity entity, boolean insertedNew) {
            this(entity, insertedNew, false);
        }
    }

    private final GxrcJobMapper jobMapper;
    private final GxrcConfigMapper configMapper;
    private final JobTrackMapper jobTrackMapper;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired
    public GxrcService(
            @Autowired(required = false) GxrcJobMapper jobMapper,
            @Autowired(required = false) GxrcConfigMapper configMapper,
            @Autowired(required = false) JobTrackMapper jobTrackMapper
    ) {
        this.jobMapper = jobMapper;
        this.configMapper = configMapper;
        this.jobTrackMapper = jobTrackMapper;
    }

    public void setJobChangeLogServiceForTesting(JobChangeLogService jobChangeLogService) {
        this.jobChangeLogService = jobChangeLogService;
    }

    public GxrcConfigDto getConfig() {
        if (configMapper == null) return GxrcConfigDto.builder().build();
        GxrcConfigEntity row = configMapper.selectById(CONFIG_ROW_ID);
        if (row == null) return GxrcConfigDto.builder().build();
        String today = LocalDate.now().toString();
        int dailyUsed = today.equals(row.getDailyDetailDate()) && row.getDailyDetailUsed() != null
                ? Math.max(0, row.getDailyDetailUsed()) : 0;
        int limit = normalizeWaterlineLimit(row.getPendingQueueLimit());
        int resume = limit > 0
                ? CollectionLimitPolicy.clampPendingQueueResumeLimit(row.getPendingQueueResumeLimit(), limit)
                : 0;
        return GxrcConfigDto.builder()
                .monitorEnabled(Integer.valueOf(1).equals(row.getMonitorEnabled()))
                .monitorIntervalMinutes(clampInt(row.getMonitorIntervalMinutes(), 60, 15, 1440))
                .monitorActiveHours(isNonBlank(row.getMonitorActiveHours()) ? row.getMonitorActiveHours().trim() : "08:00-22:00")
                .keywords(cleanList(parseStringList(row.getKeywordsJson()), maxConfiguredKeywords()))
                .targetCities(cleanList(parseStringList(row.getTargetCitiesJson()), maxConfiguredLocations()))
                .targetDistricts(cleanList(parseStringList(row.getTargetDistrictsJson()), maxConfiguredLocations()))
                .orderType(clampInt(row.getOrderType(), GxrcDictionaries.DEFAULT_ORDER_TYPE, 0, 4))
                .workProperty(row.getWorkProperty() != null ? row.getWorkProperty() : 0)
                .salaryCodes(GxrcDictionaries.sanitizeSalaryCodes(parseStringList(row.getSalaryCodesJson())))
                .degreeCode(row.getDegreeCode() != null ? Math.max(0, row.getDegreeCode()) : 0)
                .workAge(GxrcDictionaries.normalizeWorkAge(row.getWorkAge()))
                .firstDay(GxrcDictionaries.normalizeFirstPublishDate(row.getFirstDay()))
                .enterpriseProperties(parseIntList(row.getEnterprisePropertiesJson()))
                .welfares(parseIntList(row.getWelfaresJson()))
                .employeeNumbers(parseIntList(row.getEmployeeNumbersJson()))
                .emergencyOnly(Integer.valueOf(1).equals(row.getEmergencyOnly()) ? 1 : 0)
                .onlyOnlineHr(Integer.valueOf(1).equals(row.getOnlyOnlineHr()) ? 1 : 0)
                .maxJobsPerKeyword(clampInt(row.getMaxJobsPerKeyword(), 60, 10, CollectionLimitPolicy.effectiveMax(200)))
                .detailBudgetPerRun(clampInt(row.getDetailBudgetPerRun(), 30, 0, CollectionLimitPolicy.effectiveMax(100)))
                .dailyDetailBudget(clampInt(row.getDailyDetailBudget(), 150, 0, CollectionLimitPolicy.effectiveMax(300)))
                .dailyDetailUsed(dailyUsed)
                .dailyDetailDate(today)
                .pendingQueueLimit(limit)
                .pendingQueueResumeLimit(resume)
                .enableExpectFeed(Integer.valueOf(1).equals(row.getEnableExpectFeed()))
                .enableKeywordSearch(!Integer.valueOf(0).equals(row.getEnableKeywordSearch()))
                .monitorMaxScan(clampInt(row.getMonitorMaxScan(), 60, 10, CollectionLimitPolicy.effectiveMax(200)))
                .fullMaxScan(clampInt(row.getFullMaxScan(), 120, 10, CollectionLimitPolicy.effectiveMax(300)))
                .build();
    }

    /** 任务中心只修改巡检字段，避免把旧筛选条件、用量或来源选择写回。 */
    public void updateMonitorPlan(Integer enabled, Integer minutes, String hours) {
        if (configMapper == null) throw new IllegalStateException("平台配置暂不可用");
        var row = new GxrcConfigEntity();
        row.setId(CONFIG_ROW_ID);
        row.setMonitorEnabled(enabled);
        row.setMonitorIntervalMinutes(minutes);
        row.setMonitorActiveHours(hours);
        row.setUpdatedAt(LocalDateTime.now());
        if (configMapper.selectById(CONFIG_ROW_ID) == null) {
            configMapper.insert(row);
        } else {
            configMapper.updateById(row);
        }
    }

    public GxrcConfigDto saveConfig(GxrcConfigDto req) {
        GxrcConfigDto in = req != null ? req : GxrcConfigDto.builder().build();
        int interval = clampInt(in.getMonitorIntervalMinutes(), 60, 15, 1440);
        String activeHours = isNonBlank(in.getMonitorActiveHours()) ? in.getMonitorActiveHours().trim() : "08:00-22:00";
        int maxKeywords = maxConfiguredKeywords();
        List<String> keywords = cleanList(in.getKeywords(), maxKeywords);
        int maxLocations = maxConfiguredLocations();
        List<String> targetCities = cleanList(in.getTargetCities(), maxLocations);
        List<String> targetDistricts = cleanList(in.getTargetDistricts(), maxLocations);
        int orderType = clampInt(in.getOrderType(), GxrcDictionaries.DEFAULT_ORDER_TYPE, 0, 4);
        int workProperty = normalizeWorkProperty(in.getWorkProperty());
        List<String> salaryCodes = GxrcDictionaries.sanitizeSalaryCodes(in.getSalaryCodes());
        int degreeCode = Math.max(0, in.getDegreeCode());
        String workAge = GxrcDictionaries.normalizeWorkAge(in.getWorkAge());
        String firstDay = GxrcDictionaries.normalizeFirstPublishDate(in.getFirstDay());
        List<Integer> entProps = cleanIntList(in.getEnterpriseProperties(), 20);
        List<Integer> welfares = cleanIntList(in.getWelfares(), 30);
        List<Integer> empNums = cleanIntList(in.getEmployeeNumbers(), 10);
        int emergencyOnly = in.getEmergencyOnly() != 0 ? 1 : 0;
        int onlyOnlineHr = in.getOnlyOnlineHr() != 0 ? 1 : 0;
        int maxJobs = clampInt(in.getMaxJobsPerKeyword(), 60, 10, CollectionLimitPolicy.effectiveMax(200));
        int perRun = clampInt(in.getDetailBudgetPerRun(), 30, 0, CollectionLimitPolicy.effectiveMax(100));
        int dailyBudget = clampInt(in.getDailyDetailBudget(), 150, 0, CollectionLimitPolicy.effectiveMax(300));
        int limit = normalizeWaterlineLimit(in.getPendingQueueLimit());
        int resume = limit > 0
                ? CollectionLimitPolicy.clampPendingQueueResumeLimit(in.getPendingQueueResumeLimit(), limit)
                : 0;
        int monitorMaxScan = clampInt(in.getMonitorMaxScan(), 60, 10, CollectionLimitPolicy.effectiveMax(200));
        int fullMaxScan = clampInt(in.getFullMaxScan(), 120, 10, CollectionLimitPolicy.effectiveMax(300));

        if (configMapper != null) {
            ScoringWriteLock.LOCK.lock();
            try {
                GxrcConfigEntity existing = configMapper.selectById(CONFIG_ROW_ID);
                GxrcConfigEntity row = existing != null ? existing : new GxrcConfigEntity();
                row.setId(CONFIG_ROW_ID);
                row.setMonitorEnabled(in.isMonitorEnabled() ? 1 : 0);
                row.setMonitorIntervalMinutes(interval);
                row.setMonitorActiveHours(activeHours);
                row.setKeywordsJson(keepInactiveChoices(row.getKeywordsJson(), keywords, maxKeywords));
                row.setTargetCitiesJson(keepInactiveChoices(row.getTargetCitiesJson(), targetCities, maxLocations));
                row.setTargetDistrictsJson(keepInactiveChoices(row.getTargetDistrictsJson(), targetDistricts, maxLocations));
                row.setOrderType(orderType);
                row.setWorkProperty(workProperty);
                row.setSalaryCodesJson(writeJson(salaryCodes));
                row.setDegreeCode(degreeCode);
                row.setWorkAge(workAge);
                row.setFirstDay(firstDay);
                row.setEnterprisePropertiesJson(writeIntJson(entProps));
                row.setWelfaresJson(writeIntJson(welfares));
                row.setEmployeeNumbersJson(writeIntJson(empNums));
                row.setEmergencyOnly(emergencyOnly);
                row.setOnlyOnlineHr(onlyOnlineHr);
                row.setMaxJobsPerKeyword(maxJobs);
                row.setDetailBudgetPerRun(perRun);
                row.setDailyDetailBudget(dailyBudget);
                row.setPendingQueueLimit(limit);
                row.setPendingQueueResumeLimit(resume);
                row.setEnableExpectFeed(in.isEnableExpectFeed() ? 1 : 0);
                row.setEnableKeywordSearch(in.isEnableKeywordSearch() ? 1 : 0);
                row.setMonitorMaxScan(monitorMaxScan);
                row.setFullMaxScan(fullMaxScan);
                row.setUpdatedAt(LocalDateTime.now());
                if (existing == null) {
                    row.setDailyDetailUsed(0);
                    row.setDailyDetailDate(LocalDate.now().toString());
                    configMapper.insert(row);
                } else {
                    configMapper.updateById(row);
                }
            } finally {
                ScoringWriteLock.LOCK.unlock();
            }
        }
        return getConfig();
    }

    /**
     * 每日详情预算预占：请求前原子扣减，跨入口共享，仅按本地日期滚动归零，绝不因停止或重启清零。
     */
    public boolean reserveDetailAttempt(int dailyLimit) {
        return reserveDetailAttempt(LocalDate.now(), dailyLimit);
    }

    public boolean reserveDetailAttempt(LocalDate today, int dailyLimit) {
        if (configMapper == null || dailyLimit <= 0) return false;
        LocalDate date = today != null ? today : LocalDate.now();
        String todayStr = date.toString();
        ScoringWriteLock.LOCK.lock();
        try {
            GxrcConfigEntity row = configMapper.selectById(CONFIG_ROW_ID);
            if (row == null) {
                row = new GxrcConfigEntity();
                row.setId(CONFIG_ROW_ID);
                row.setDailyDetailUsed(1);
                row.setDailyDetailDate(todayStr);
                row.setUpdatedAt(LocalDateTime.now());
                return configMapper.insert(row) > 0;
            }
            int effectiveLimit = Math.min(dailyLimit,
                    clampInt(row.getDailyDetailBudget(), 150, 0, CollectionLimitPolicy.effectiveMax(300)));
            int current = todayStr.equals(row.getDailyDetailDate()) && row.getDailyDetailUsed() != null
                    ? Math.max(0, row.getDailyDetailUsed()) : 0;
            if (current >= effectiveLimit) return false;
            return configMapper.update(null, new UpdateWrapper<GxrcConfigEntity>()
                    .eq("id", CONFIG_ROW_ID)
                    .set("daily_detail_used", current + 1)
                    .set("daily_detail_date", todayStr)
                    .set("updated_at", LocalDateTime.now())) > 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /**
     * 轻量切号守卫（M2.1 / E04）：仅持久化 jobSeekerID 的不可逆 SHA-256 指纹；
     * 若检测到不同账号，返回 MISMATCH 暂停个人数据同步并保留全部已有本地数据。
     */
    public AccountGuardResult verifyOrRecordAccountFingerprint(String rawJobSeekerId) {
        String fingerprint = hashAccountIdentity(rawJobSeekerId);
        if (fingerprint == null) {
            return new AccountGuardResult(AccountGuardStatus.UNKNOWN_IDENTITY, null, "未获取到有效的广西人才网账号身份标识");
        }
        if (configMapper == null) {
            return new AccountGuardResult(AccountGuardStatus.MATCHED, fingerprint, "内存模式跳过切号持久化检查");
        }
        ScoringWriteLock.LOCK.lock();
        try {
            GxrcConfigEntity row = configMapper.selectById(CONFIG_ROW_ID);
            if (row == null) {
                row = new GxrcConfigEntity();
                row.setId(CONFIG_ROW_ID);
                row.setAccountFingerprint(fingerprint);
                row.setDailyDetailUsed(0);
                row.setDailyDetailDate(LocalDate.now().toString());
                row.setUpdatedAt(LocalDateTime.now());
                configMapper.insert(row);
                return new AccountGuardResult(AccountGuardStatus.INITIALIZED, fingerprint, "已登记当前广西人才网账号指纹");
            }
            String stored = row.getAccountFingerprint();
            if (!isNonBlank(stored)) {
                configMapper.update(null, new UpdateWrapper<GxrcConfigEntity>()
                        .eq("id", CONFIG_ROW_ID)
                        .set("account_fingerprint", fingerprint)
                        .set("updated_at", LocalDateTime.now()));
                return new AccountGuardResult(AccountGuardStatus.INITIALIZED, fingerprint, "已登记当前广西人才网账号指纹");
            }
            if (stored.trim().equalsIgnoreCase(fingerprint)) {
                return new AccountGuardResult(AccountGuardStatus.MATCHED, fingerprint, "账号身份校验一致");
            }
            invalidateSession();
            log.warn("检测到广西人才网登录账号发生变化，已暂停个人数据同步（保留已有本地岗位与跟踪记录）");
            return new AccountGuardResult(AccountGuardStatus.MISMATCH, fingerprint,
                    "广西人才网账号已变化，个人同步已暂停。请到广西人才网配置页核对并切换账号，或重新登录原账号");
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public String getStoredAccountFingerprint() {
        if (configMapper == null) return null;
        GxrcConfigEntity row = configMapper.selectById(CONFIG_ROW_ID);
        return row != null && isNonBlank(row.getAccountFingerprint()) ? row.getAccountFingerprint().trim() : null;
    }

    public void invalidateSession() {
        PlatformSyncSession.invalidate(ScoringModels.PLATFORM_GXRC);
    }

    @Autowired(required = false)
    private org.springframework.jdbc.core.JdbcTemplate jdbc;

    /** 本轮新岗同时命中已建基线的方向时，允许在该方向进入候选。 */
    public void promoteNewScanHit(Long id) {
        if (jobMapper == null || id == null) return;
        ScoringWriteLock.LOCK.lock();
        try {
            jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>().eq("id", id)
                    .eq("is_baseline", 1).set("is_baseline", 0));
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public boolean needsScanBaseline(String scope) {
        if (jdbc == null) return true;
        return !Boolean.TRUE.equals(jdbc.queryForObject(
                "SELECT EXISTS(SELECT 1 FROM gxrc_scan_baseline WHERE scope_hash=?)",
                Boolean.class, hashAccountIdentity(scope)));
    }

    public void completeScanBaselines(Set<String> scopes, PlatformSyncSession session) {
        if (jdbc == null || scopes.isEmpty()) return;
        ScoringWriteLock.LOCK.lock();
        try {
            session.check();
            for (String scope : scopes) {
                jdbc.update("INSERT OR IGNORE INTO gxrc_scan_baseline(scope_hash,completed_at) VALUES (?,?)",
                        hashAccountIdentity(scope), LocalDateTime.now().toString());
            }
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /** 同轮跨方向重复命中只追加归属，不增加观测次数，不改投递时间。 */
    public void attachScanTracks(Long id, List<Long> tracks, String keyword) {
        if (id == null || jobMapper == null) return;
        ScoringWriteLock.LOCK.lock();
        try {
            GxrcJobEntity row = jobMapper.selectById(id);
            if (row == null) return;
            String merged = mergeTrackIdJson(row.getTrackIdsJson(), tracks);
            String keywords = mergeKeywords(row.getSearchKeywords(), keyword);
            if (merged == null && keywords == null) return;
            jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>().eq("id", id)
                    .set(merged != null, "track_ids_json", merged)
                    .set(keywords != null, "search_keywords", keywords));
            ScoringWriteLock.markDataMutated();
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public static String hashAccountIdentity(String rawJobSeekerId) {
        if (!isNonBlank(rawJobSeekerId)) return null;
        String clean = rawJobSeekerId.trim();
        if ("0".equals(clean)) return null;
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] digest = md.digest(("gxrc:seeker:" + clean).getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            return null;
        }
    }

    public long countTotalJobs() {
        if (jobMapper == null) return 0;
        Long count = jobMapper.selectCount(null);
        return count != null ? count : 0L;
    }

    public long countTodayDeliveredJobs() {
        if (jobMapper == null) return 0;
        LocalDate today = LocalDate.now();
        Long count = jobMapper.selectCount(new QueryWrapper<GxrcJobEntity>()
                .eq("delivery_status", "已投递")
                .and(q -> q.isNull("delivered_at_unknown").or().eq("delivered_at_unknown", 0))
                .and(q -> q.isNull("delivered_at_precision").or().ne("delivered_at_precision", PRECISION_UNKNOWN))
                .ge("delivered_at", today.toString())
                .lt("delivered_at", today.plusDays(1).toString()));
        return count != null ? count : 0L;
    }

    public GxrcJobEntity findByJobKey(String jobKey) {
        if (jobMapper == null) return null;
        String norm = GxrcJobKey.normalize(jobKey);
        if (norm == null) return null;
        return jobMapper.selectOne(new QueryWrapper<GxrcJobEntity>().eq("job_key", norm).last("LIMIT 1"));
    }

    public GxrcJobEntity findByExternalJobId(String externalJobId) {
        if (jobMapper == null) return null;
        String hex = GxrcJobKey.extractGuidHex(externalJobId);
        if (hex == null) return null;
        GxrcJobEntity byExt = jobMapper.selectOne(new QueryWrapper<GxrcJobEntity>().eq("external_job_id", hex).last("LIMIT 1"));
        return byExt != null ? byExt : findByJobKey(GxrcJobKey.PREFIX + hex);
    }

    public GxrcJobEntity findById(Long id) {
        if (jobMapper == null || id == null || id <= 0) return null;
        return jobMapper.selectById(id);
    }

    public List<GxrcJobEntity> listAllJobs() {
        if (jobMapper == null) return List.of();
        List<GxrcJobEntity> rows = jobMapper.selectList(null);
        return rows != null ? rows : List.of();
    }

    public boolean markDelivered(Long id) {
        if (jobMapper == null || id == null || id <= 0) return false;
        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.LOCK.lock();
        try {
            return jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>()
                    .eq("id", id)
                    .set("delivery_status", "已投递")
                    .set("delivered_at", now.toString())
                    .set("delivered_at_precision", PRECISION_DATETIME)
                    .set("delivered_at_unknown", 0)
                    .set("updated_at", now)) > 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public boolean unmarkDelivered(Long id) {
        if (jobMapper == null || id == null || id <= 0) return false;
        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.LOCK.lock();
        try {
            return jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>()
                    .eq("id", id)
                    .set("delivery_status", "未投递")
                    .set("delivered_at", null)
                    .set("delivered_at_precision", null)
                    .set("delivered_at_unknown", 0)
                    .set("updated_at", now)) > 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /**
     * 历史投递回填专用路径：不修改 updated_at，不补造零点时间，缺失时间标 delivered_at_unknown=1。
     */
    public boolean backfillHistoricalDelivery(Long id, String platformDeliverTime, String precision) {
        return backfillHistoricalDelivery(id, platformDeliverTime, precision, false);
    }

    public boolean backfillHistoricalDelivery(Long id, String platformDeliverTime, String precision, boolean newApplication) {
        if (jobMapper == null || id == null || id <= 0) return false;
        String cleanTime = isNonBlank(platformDeliverTime) ? platformDeliverTime.trim() : null;
        String resolvedPrecision;
        int unknownFlag;
        if (cleanTime == null || PRECISION_UNKNOWN.equalsIgnoreCase(precision)) {
            resolvedPrecision = PRECISION_UNKNOWN;
            unknownFlag = 1;
        } else if (PRECISION_DATETIME.equalsIgnoreCase(precision) || cleanTime.length() > 10) {
            resolvedPrecision = PRECISION_DATETIME;
            unknownFlag = 0;
        } else {
            resolvedPrecision = PRECISION_DATE;
            unknownFlag = 0;
        }
        ScoringWriteLock.LOCK.lock();
        try {
            return jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>()
                    .eq("id", id)
                    .and(!newApplication, q -> {
                        q.isNull("delivery_status").or().ne("delivery_status", "已投递");
                        if (unknownFlag == 0) q.or().eq("delivered_at_unknown", 1);
                    })
                    .set("delivery_status", "已投递")
                    .set("delivered_at", cleanTime)
                    .set("delivered_at_precision", resolvedPrecision)
                    .set("delivered_at_unknown", unknownFlag)) > 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public boolean markJobClosedWithoutTouchingUpdatedAt(Long id) {
        if (jobMapper == null || id == null || id <= 0) return false;
        ScoringWriteLock.LOCK.lock();
        try {
            return jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>()
                    .eq("id", id)
                    .set("observation_status", BossService.OBS_CLOSED_CONFIRMED)
                    .set("recruitment_status", "已下线")
                    .setSql("user_archived = CASE WHEN COALESCE(user_archived, 0) = 2 THEN 0 ELSE COALESCE(user_archived, 0) END")
                    .set("closed_at", LocalDateTime.now())) > 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public boolean reopenJobWithoutTouchingUpdatedAt(Long id) {
        if (jobMapper == null || id == null || id <= 0) return false;
        ScoringWriteLock.LOCK.lock();
        try {
            return jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>()
                    .eq("id", id)
                    .set("observation_status", BossService.OBS_ACTIVE)
                    .set("recruitment_status", "在招")
                    .set("closed_at", null)
                    .set("last_verified_active_at", LocalDateTime.now())) > 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public void markJobFavorite(Long id, boolean favorite) {
        markJobFavorite(id, favorite, null);
    }

    /**
     * 标记或撤销平台收藏状态（绝不触碰 updated_at、本地星标、投递状态或用户笔记）。
     */
    public void markJobFavorite(Long id, boolean favorite, String platformFavoritedAt) {
        if (jobMapper == null || id == null || id <= 0) return;
        ScoringWriteLock.LOCK.lock();
        try {
            UpdateWrapper<GxrcJobEntity> uw = new UpdateWrapper<GxrcJobEntity>()
                    .eq("id", id)
                    .set("is_platform_favorite", favorite ? 1 : 0);
            if (favorite && isNonBlank(platformFavoritedAt)) {
                uw.set("platform_favorited_at", platformFavoritedAt.trim());
            }
            jobMapper.update(null, uw);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public void enableExpectFeedOnly() {
        GxrcConfigDto current = getConfig();
        if (!current.isEnableExpectFeed()) {
            current.setEnableExpectFeed(true);
            saveConfig(current);
        }
    }

    /**
     * 仅在 gxrc_config 尚未配置任何广西城市/区县时，按已同步平台求职意向中的真实广西地区温和回填；
     * 绝不覆盖用户手动勾选的范围，绝不将区外或空地区静默回退为南宁或全广西。
     */
    public boolean backfillEmptyTargetRegionsFromExpectations(List<String> rawRegions) {
        if (configMapper == null || rawRegions == null || rawRegions.isEmpty()) return false;
        GxrcDictionaries.LocationResolution resolved = GxrcDictionaries.resolveSearchLocations(rawRegions, List.of());
        if (!resolved.hasValidTarget()) return false;

        List<String> nextCities = new ArrayList<>();
        if (resolved.explicitAllGuangxi()) {
            nextCities.add(GxrcDictionaries.ALL_GUANGXI_CODE);
        } else {
            for (Integer wp : resolved.workPlaceCodes()) {
                nextCities.add(String.valueOf(wp));
            }
        }
        List<String> nextDistricts = new ArrayList<>(resolved.businessDistinctCodes());
        if (nextCities.isEmpty() && nextDistricts.isEmpty()) return false;

        ScoringWriteLock.LOCK.lock();
        try {
            GxrcConfigDto current = getConfig();
            boolean hasExistingRegion = (current.getTargetCities() != null && !current.getTargetCities().isEmpty())
                    || (current.getTargetDistricts() != null && !current.getTargetDistricts().isEmpty());
            if (hasExistingRegion) return false;
            current.setTargetCities(nextCities);
            current.setTargetDistricts(nextDistricts);
            saveConfig(current);
            return true;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public int reassignExpectationJobsTrack(String expectId, Long oldTrackId, Long newTrackId) {
        if (jobMapper == null || !isNonBlank(expectId) || newTrackId == null) return 0;
        List<GxrcJobEntity> rows = jobMapper.selectList(
                new QueryWrapper<GxrcJobEntity>().eq("source_expect_id", expectId.trim()));
        if (rows == null || rows.isEmpty()) return 0;
        int changed = 0;
        ScoringWriteLock.LOCK.lock();
        try {
            for (GxrcJobEntity row : rows) {
                if (row == null || row.getId() == null) continue;
                LinkedHashSet<Long> ids = new LinkedHashSet<>(JobTrackService.parseTrackIds(row.getTrackIdsJson()));
                if (oldTrackId != null) ids.remove(oldTrackId);
                ids.add(newTrackId);
                String json = MAPPER.writeValueAsString(new ArrayList<>(ids));
                jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>()
                        .eq("id", row.getId())
                        .set("track_ids_json", json));
                changed++;
            }
        } catch (Exception e) {
            log.debug("迁移广西人才网期望岗位方向归属失败: {}", e.getMessage());
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
        return changed;
    }

    public void replaceExpectationSourceId(String derivedId, String platformId) {
        if (jobMapper == null || !isNonBlank(derivedId) || !isNonBlank(platformId)) return;
        ScoringWriteLock.LOCK.lock();
        try {
            jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>()
                    .eq("source_expect_id", derivedId.trim())
                    .set("source_expect_id", platformId.trim()));
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public void touchDetailAttempted(Long id) {
        if (jobMapper == null || id == null || id <= 0) return;
        ScoringWriteLock.LOCK.lock();
        try {
            jobMapper.update(null, new UpdateWrapper<GxrcJobEntity>()
                    .eq("id", id)
                    .set("last_detail_fetched_at", LocalDateTime.now()));
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public void fillMissingFavoriteJobDetail(Long id, PlatformCommFetcher.FetchedJobDetail d) {
        if (jobMapper == null || id == null || d == null) return;
        ScoringWriteLock.LOCK.lock();
        try {
            LocalDateTime now = LocalDateTime.now();
            boolean hasJd = isNonBlank(d.jobDescription());
            String safeHr = sanitizeHrActiveStatus(d.hrActiveStatus());
            UpdateWrapper<GxrcJobEntity> uw = new UpdateWrapper<GxrcJobEntity>()
                    .eq("id", id)
                    .set("last_detail_fetched_at", now)
                    .set(hasJd, "last_verified_active_at", now)
                    .set(hasJd, "jd_complete", 1)
                    .set(hasJd, "job_description", d.jobDescription())
                    .set(isNonBlank(d.salary()), "salary", d.salary())
                    .set(isNonBlank(d.location()), "location", d.location())
                    .set(isNonBlank(d.experience()), "experience", d.experience())
                    .set(isNonBlank(d.degree()), "degree", d.degree())
                    .set(isNonBlank(d.industry()), "industry", d.industry())
                    .set(isNonBlank(d.companyScale()), "company_scale", d.companyScale())
                    .set(isNonBlank(d.financingStage()), "company_nature", d.financingStage())
                    .set(isNonBlank(d.companyAddress()), "company_address", d.companyAddress())
                    .set(isNonBlank(safeHr), "hr_active_status", safeHr)
                    .set(isNonBlank(safeHr), "hr_status_observed_at", now)
                    .set(isNonBlank(d.jobLabels()), "job_labels", d.jobLabels());
            if (hasJd) {
                uw.setSql("observation_status = CASE WHEN observation_status = 'UNSEEN_RECENTLY' THEN 'ACTIVE' ELSE observation_status END");
            }
            jobMapper.update(null, uw);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /**
     * 插入或刷新广西人才网岗位。
     * <p>
     * 严守红线：
     * - 必须提供合法 UUID / 32 位 hex；空值、全零、纯数字均直接拒绝；
     * - 复扫老岗严禁修改 updated_at、delivery_status、delivered_at、人工忽略或手动归档；
     * - 列表摘要绝不覆盖已有的完整 JD（jd_complete = 1）；
     * - 客观已停招岗位仅在显式详情验证确认为在招时才允许重开，并由 JobChangeLogService 记录一次异动。
     */
    public UpsertOutcome upsertJob(
            GxrcJobEntity incoming,
            boolean detailFetched,
            List<Long> trackIds,
            String keyword
    ) {
        return upsertJob(incoming, detailFetched, false, trackIds, keyword);
    }

    public UpsertOutcome upsertJob(
            GxrcJobEntity incoming,
            boolean detailFetched,
            boolean baselineMode,
            List<Long> trackIds,
            String keyword
    ) {
        if (jobMapper == null || incoming == null) {
            return new UpsertOutcome(null, false);
        }
        String rawId = firstNonBlank(incoming.getJobKey(), incoming.getExternalJobId(), incoming.getSourceUrl());
        String guidHex = GxrcJobKey.extractGuidHex(rawId);
        if (guidHex == null && isNonBlank(incoming.getSourceUrl())) {
            guidHex = GxrcJobKey.extractGuidFromDetailUrl(incoming.getSourceUrl());
        }
        if (guidHex == null) {
            return new UpsertOutcome(null, false);
        }
        String jobKey = GxrcJobKey.PREFIX + guidHex;
        String canonicalUrl = GxrcJobKey.canonicalDetailUrl(guidHex);
        String safeHrStatus = sanitizeHrActiveStatus(incoming.getHrActiveStatus());
        String cleanCompanyName = isNonBlank(incoming.getCompanyName()) ? incoming.getCompanyName().trim() : null;
        String cleanDegree = normalizeDegreeText(incoming.getDegree());
        String cleanExperience = normalizeExperienceText(incoming.getExperience());
        String cleanMajor = sanitizeMajorRequirements(incoming.getMajorRequirements());
        GxrcDictionaries.NormalizedLocation normLoc = GxrcDictionaries.normalizeLocation(incoming.getLocation(), null);
        String cleanLocation = isNonBlank(normLoc.displayLocation()) ? normLoc.displayLocation()
                : (isNonBlank(incoming.getLocation()) ? incoming.getLocation().trim() : null);
        String cleanCityCode = isNonBlank(normLoc.cityCode()) ? normLoc.cityCode() : incoming.getCityCode();
        String cleanDistrictCode = isNonBlank(normLoc.displayLocation())
                ? (normLoc.hasDistrict() ? firstNonBlank(normLoc.districtCode(), incoming.getDistrictCode()) : null)
                : incoming.getDistrictCode();
        boolean hasValidCoords = GeoLocationService.isValidChinaCoord(incoming.getLongitude(), incoming.getLatitude())
                && isTrustedGeoSource(incoming.getGeoSource());
        boolean incomingHasJd = isNonBlank(incoming.getJobDescription());
        LocalDateTime now = LocalDateTime.now();

        ScoringWriteLock.LOCK.lock();
        try {
            GxrcJobEntity existing = findByJobKey(jobKey);
            if (existing == null) {
                incoming.setJobKey(jobKey);
                incoming.setExternalJobId(guidHex);
                incoming.setNumericPositionId(normalizeNonZeroNumeric(incoming.getNumericPositionId()));
                incoming.setNumericEnterpriseId(normalizeNonZeroNumeric(incoming.getNumericEnterpriseId()));
                incoming.setEnterpriseGuid(GxrcJobKey.extractGuidHex(incoming.getEnterpriseGuid()));
                if (cleanCompanyName != null) incoming.setCompanyName(cleanCompanyName);
                incoming.setDegree(cleanDegree);
                incoming.setExperience(cleanExperience);
                incoming.setMajorRequirements(cleanMajor);
                incoming.setLocation(cleanLocation);
                incoming.setCityCode(cleanCityCode);
                incoming.setDistrictCode(cleanDistrictCode);
                incoming.setSourceUrl(canonicalUrl);
                incoming.setHrActiveStatus(safeHrStatus);
                if (isNonBlank(safeHrStatus) && incoming.getHrStatusObservedAt() == null) {
                    incoming.setHrStatusObservedAt(now);
                }
                if (!hasValidCoords) {
                    incoming.setLongitude(null);
                    incoming.setLatitude(null);
                    incoming.setGeoSource(null);
                }
                if (!isNonBlank(incoming.getDeliveryStatus())) {
                    incoming.setDeliveryStatus("未投递");
                }
                if (incoming.getDeliveredAtUnknown() == null) {
                    incoming.setDeliveredAtUnknown(0);
                }
                incoming.setFirstSeenAt(now);
                incoming.setLastSeenAt(now);
                incoming.setSeenCount(1);
                if (!isNonBlank(incoming.getObservationStatus())) {
                    incoming.setObservationStatus(BossService.OBS_ACTIVE);
                }
                if (!isNonBlank(incoming.getRecruitmentStatus())) {
                    incoming.setRecruitmentStatus("在招");
                }
                incoming.setJdComplete(detailFetched && incomingHasJd ? 1 : 0);
                incoming.setUserIgnored(0);
                incoming.setUserArchived(0);
                incoming.setIsBaseline(baselineMode ? 1 : 0);
                if (!isNonBlank(incoming.getSourceType())) {
                    incoming.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
                }
                if (incoming.getIsPlatformFavorite() == null) {
                    incoming.setIsPlatformFavorite(0);
                }
                if (detailFetched) {
                    incoming.setLastDetailFetchedAt(now);
                    if (incomingHasJd) {
                        incoming.setLastVerifiedActiveAt(now);
                    }
                }
                if (isNonBlank(keyword)) {
                    incoming.setSearchKeywords(keyword.trim());
                }
                incoming.setTrackIdsJson(mergeTrackIdJson(null, trackIds));
                incoming.setCreatedAt(now);
                incoming.setUpdatedAt(now);
                jobMapper.insert(incoming);
                ScoringWriteLock.markDataMutated();
                return new UpsertOutcome(incoming, true, true);
            }

            // 复扫老岗：严禁修改 updated_at / delivery_status / delivered_at / 人工忽略 / 手动归档！
            BossJobDataEntity beforeView = detailFetched && jobChangeLogService != null
                    ? toScoringViewSafe(existing) : null;

            int nextSeen = (existing.getSeenCount() != null ? existing.getSeenCount() : 1) + 1;
            boolean confirmedApplied = "已投递".equals(incoming.getDeliveryStatus())
                    && !"已投递".equals(existing.getDeliveryStatus());
            boolean clearCoords = GEO_CONFLICT.equals(incoming.getGeoSource());
            String mergedTrackIds = mergeTrackIdJson(existing.getTrackIdsJson(), trackIds);
            String mergedKeywords = mergeKeywords(existing.getSearchKeywords(), keyword);
            String mergedLabels = mergeStringListJson(existing.getJobLabels(), incoming.getJobLabels());
            String bestWelfare = isNonBlank(incoming.getWelfareTagsJson()) && !"[]".equals(incoming.getWelfareTagsJson())
                    ? incoming.getWelfareTagsJson() : existing.getWelfareTagsJson();

            boolean existingCompleteJd = Integer.valueOf(1).equals(existing.getJdComplete())
                    && isNonBlank(existing.getJobDescription());
            boolean shouldWriteJd = detailFetched
                    ? incomingHasJd
                    : (!existingCompleteJd && incomingHasJd);
            int nextJdComplete = (detailFetched && incomingHasJd) || existingCompleteJd ? 1 : 0;

            boolean existingObjectiveClosed = BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(existing.getObservationStatus())
                    || BossService.isClosedRecruitmentStatus(existing.getRecruitmentStatus())
                    || existing.getClosedAt() != null;
            boolean incomingClosed = BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(incoming.getObservationStatus())
                    || BossService.isClosedRecruitmentStatus(incoming.getRecruitmentStatus());
            // M2.7 / E09：停招重开仅接受显式在招详情证据，纯列表命中不擅自复活已客观停招岗位
            boolean reopenFromClosed = existingObjectiveClosed && detailFetched && !incomingClosed && incomingHasJd;
            boolean staleFolded = Integer.valueOf(BossService.ARCHIVE_STALE_FOLDED).equals(existing.getUserArchived());
            String nextObsStatus;
            if (incomingClosed) {
                nextObsStatus = BossService.OBS_CLOSED_CONFIRMED;
            } else if (existingObjectiveClosed && !reopenFromClosed) {
                nextObsStatus = BossService.OBS_CLOSED_CONFIRMED;
            } else {
                nextObsStatus = BossService.OBS_ACTIVE;
            }

            String numPosId = normalizeNonZeroNumeric(incoming.getNumericPositionId());
            String numEntId = normalizeNonZeroNumeric(incoming.getNumericEnterpriseId());
            String entGuid = GxrcJobKey.extractGuidHex(incoming.getEnterpriseGuid());
            String existingEntGuid = GxrcJobKey.extractGuidHex(existing.getEnterpriseGuid());
            String existingNumEntId = normalizeNonZeroNumeric(existing.getNumericEnterpriseId());

            // R5：禁止占位/脱敏企业名覆写可信企业名，并校验企业 GUID / 数字 ID 证据一致性
            boolean existingTrustedCompany = isNonBlank(existing.getCompanyName())
                    && !isPlaceholderCompanyName(existing.getCompanyName());
            boolean incomingTrustedCompany = isNonBlank(cleanCompanyName)
                    && !isPlaceholderCompanyName(cleanCompanyName);
            boolean hasIncomingEntId = isNonBlank(entGuid) || isNonBlank(numEntId);
            boolean existingHasEntId = isNonBlank(existingEntGuid) || isNonBlank(existingNumEntId);
            boolean entIdMatchesExisting = (isNonBlank(existingEntGuid) && existingEntGuid.equals(entGuid))
                    || (isNonBlank(existingNumEntId) && existingNumEntId.equals(numEntId));
            boolean allowCompanyIdentityReplace = incomingTrustedCompany
                    && (!existingTrustedCompany
                    || entIdMatchesExisting
                    || hasIncomingEntId
                    || (!existingHasEntId && detailFetched));
            boolean updateCompanyName = allowCompanyIdentityReplace
                    && !cleanCompanyName.equals(existing.getCompanyName());
            boolean updateEntGuid = isNonBlank(entGuid)
                    && !entGuid.equals(existingEntGuid)
                    && (!existingTrustedCompany || incomingTrustedCompany || !isNonBlank(existingEntGuid));
            boolean updateNumEntId = isNonBlank(numEntId)
                    && (!isNonBlank(existingNumEntId) || (updateEntGuid && !numEntId.equals(existingNumEntId)));

            // R2：地区名称、城市码、区县码作为原子三元组统一决策，杜绝换区复扫时图文与编码割裂或残留旧区县码
            GxrcDictionaries.NormalizedLocation existingNormLoc = GxrcDictionaries.normalizeLocation(existing.getLocation(), null);
            String existingCleanLoc = existingNormLoc.displayLocation();
            boolean sameNormalizedLocation = isNonBlank(cleanLocation) && cleanLocation.equals(existingCleanLoc);
            boolean canUpgradeCityToDistrict = !existingNormLoc.hasDistrict() && normLoc.hasDistrict()
                    && (existingNormLoc.cityCode() == null || Objects.equals(existingNormLoc.cityCode(), normLoc.cityCode()));
            boolean replaceLocationGroup = isNonBlank(cleanLocation)
                    && !cleanLocation.equals(existing.getLocation())
                    && (detailFetched
                    || !isNonBlank(existing.getLocation())
                    || GxrcDictionaries.isDirtyLocationFormat(existing.getLocation())
                    || canUpgradeCityToDistrict);
            boolean updateLocation = replaceLocationGroup;
            boolean updateCityCode = false;
            boolean clearCityCode = false;
            boolean updateDistrictCode = false;
            boolean clearDistrictCode = false;
            String targetCityCode = cleanCityCode;
            String targetDistrictCode = cleanDistrictCode;
            if (replaceLocationGroup) {
                updateCityCode = isNonBlank(targetCityCode) && !Objects.equals(targetCityCode, existing.getCityCode());
                clearCityCode = !isNonBlank(targetCityCode) && isNonBlank(existing.getCityCode());
                updateDistrictCode = isNonBlank(targetDistrictCode) && !Objects.equals(targetDistrictCode, existing.getDistrictCode());
                clearDistrictCode = !isNonBlank(targetDistrictCode) && isNonBlank(existing.getDistrictCode());
            } else if (sameNormalizedLocation) {
                targetCityCode = firstNonBlank(normLoc.cityCode(), cleanCityCode);
                targetDistrictCode = normLoc.hasDistrict() ? firstNonBlank(normLoc.districtCode(), cleanDistrictCode) : null;
                updateCityCode = isNonBlank(targetCityCode) && !Objects.equals(targetCityCode, existing.getCityCode());
                updateDistrictCode = isNonBlank(targetDistrictCode) && !Objects.equals(targetDistrictCode, existing.getDistrictCode());
                clearDistrictCode = !normLoc.hasDistrict() && isNonBlank(existing.getDistrictCode());
            }
            boolean tracksChanged = mergedTrackIds != null && !Objects.equals(mergedTrackIds, existing.getTrackIdsJson());

            boolean updateExp = isNonBlank(cleanExperience)
                    && !cleanExperience.equals(existing.getExperience())
                    && (detailFetched || !isNonBlank(existing.getExperience())
                    || !cleanExperience.equals(normalizeExperienceText(existing.getExperience()))
                    || !Objects.equals(existing.getExperience(), normalizeExperienceText(existing.getExperience())));
            boolean updateDeg = isNonBlank(cleanDegree)
                    && !cleanDegree.equals(existing.getDegree())
                    && (detailFetched || !isNonBlank(existing.getDegree())
                    || !cleanDegree.equals(normalizeDegreeText(existing.getDegree()))
                    || !Objects.equals(existing.getDegree(), normalizeDegreeText(existing.getDegree())));
            boolean clearDirtyMajor = detailFetched && !isNonBlank(cleanMajor)
                    && isDirtyMajorRequirements(existing.getMajorRequirements());
            boolean updateMajor = isNonBlank(cleanMajor)
                    && !cleanMajor.equals(existing.getMajorRequirements());

            UpdateWrapper<GxrcJobEntity> uw = new UpdateWrapper<GxrcJobEntity>()
                    .eq("id", existing.getId())
                    .set("last_seen_at", now)
                    .set("seen_count", nextSeen)
                    .set(confirmedApplied, "delivery_status", "已投递")
                    .set(confirmedApplied, "delivered_at_unknown", 1)
                    .set(confirmedApplied, "delivered_at_precision", PRECISION_UNKNOWN)
                    .set(clearCoords, "longitude", null)
                    .set(clearCoords, "latitude", null)
                    .set(clearCoords, "geo_source", null)
                    .set("observation_status", nextObsStatus)
                    .set(staleFolded && !existingObjectiveClosed, "user_archived", BossService.ARCHIVE_NONE)
                    .set(reopenFromClosed, "recruitment_status", "在招")
                    .set(reopenFromClosed, "closed_at", null)
                    .set(updateCompanyName, "company_name", cleanCompanyName)
                    .set(isNonBlank(numPosId) && !isNonBlank(existing.getNumericPositionId()), "numeric_position_id", numPosId)
                    .set(updateNumEntId, "numeric_enterprise_id", numEntId)
                    .set(updateEntGuid, "enterprise_guid", entGuid)
                    .set("source_url", canonicalUrl)
                    .set("jd_complete", nextJdComplete)
                    .set(shouldWriteJd, "job_description", incoming.getJobDescription())
                    .set(detailFetched && isNonBlank(incoming.getSalary()), "salary", incoming.getSalary())
                    .set(!detailFetched && !isNonBlank(existing.getSalary()) && isNonBlank(incoming.getSalary()), "salary", incoming.getSalary())
                    .set(updateExp, "experience", cleanExperience)
                    .set(updateDeg, "degree", cleanDegree)
                    .set(updateLocation, "location", cleanLocation)
                    .set(updateCityCode, "city_code", targetCityCode)
                    .set(clearCityCode, "city_code", null)
                    .set(updateDistrictCode, "district_code", targetDistrictCode)
                    .set(clearDistrictCode, "district_code", null)
                    .set(isNonBlank(incoming.getIndustry()), "industry", incoming.getIndustry())
                    .set(isNonBlank(incoming.getCompanyScale()), "company_scale", incoming.getCompanyScale())
                    .set(isNonBlank(incoming.getCompanyNature()), "company_nature", incoming.getCompanyNature())
                    .set(isNonBlank(incoming.getCompanyAddress()), "company_address", incoming.getCompanyAddress())
                    .set(isNonBlank(incoming.getContactAddress()), "contact_address", incoming.getContactAddress())
                    .set(isNonBlank(incoming.getIntroduce()), "introduce", incoming.getIntroduce())
                    .set(updateMajor, "major_requirements", cleanMajor)
                    .set(clearDirtyMajor, "major_requirements", null)
                    .set(isNonBlank(incoming.getRecruitmentType()) && !isNonBlank(existing.getRecruitmentType()), "recruitment_type", incoming.getRecruitmentType())
                    .set(isNonBlank(incoming.getPublishedAt()), "published_at", incoming.getPublishedAt())
                    .set(isNonBlank(mergedLabels), "job_labels", mergedLabels)
                    .set(isNonBlank(bestWelfare), "welfare_tags_json", bestWelfare)
                    .set(isNonBlank(incoming.getHrName()), "hr_name", incoming.getHrName())
                    .set(isNonBlank(safeHrStatus), "hr_active_status", safeHrStatus)
                    .set(isNonBlank(safeHrStatus), "hr_status_observed_at", now)
                    .set(hasValidCoords, "longitude", incoming.getLongitude())
                    .set(hasValidCoords, "latitude", incoming.getLatitude())
                    .set(hasValidCoords, "geo_source", incoming.getGeoSource())
                    .set(isNonBlank(incoming.getBusinessDistrict()), "business_district", incoming.getBusinessDistrict())
                    .set(isNonBlank(incoming.getSourceExpectId()) && !isNonBlank(existing.getSourceExpectId()), "source_expect_id", incoming.getSourceExpectId())
                    .set(isNonBlank(incoming.getSourceExpectLabel()) && !isNonBlank(existing.getSourceExpectLabel()), "source_expect_label", incoming.getSourceExpectLabel())
                    .set(Integer.valueOf(1).equals(incoming.getIsPlatformFavorite()), "is_platform_favorite", 1)
                    .set(isNonBlank(incoming.getPlatformFavoritedAt()) && !isNonBlank(existing.getPlatformFavoritedAt()), "platform_favorited_at", incoming.getPlatformFavoritedAt())
                    .set(detailFetched, "last_detail_fetched_at", now)
                    .set(detailFetched && !incomingClosed && incomingHasJd, "last_verified_active_at", now)
                    .set(tracksChanged, "track_ids_json", mergedTrackIds)
                    .set(mergedKeywords != null, "search_keywords", mergedKeywords);
            jobMapper.update(null, uw);

            // 同步内存实体视图（保持 updatedAt 原值不变！）
            existing.setLastSeenAt(now);
            existing.setSeenCount(nextSeen);
            if (confirmedApplied) {
                existing.setDeliveryStatus("已投递");
                existing.setDeliveredAtUnknown(1);
                existing.setDeliveredAtPrecision(PRECISION_UNKNOWN);
            }
            if (clearCoords) {
                existing.setLongitude(null);
                existing.setLatitude(null);
                existing.setGeoSource(null);
            }
            existing.setObservationStatus(nextObsStatus);
            existing.setJdComplete(nextJdComplete);
            if (staleFolded && !existingObjectiveClosed) existing.setUserArchived(BossService.ARCHIVE_NONE);
            if (reopenFromClosed) {
                existing.setRecruitmentStatus("在招");
                existing.setClosedAt(null);
            }
            if (updateCompanyName) existing.setCompanyName(cleanCompanyName);
            if (updateNumEntId) existing.setNumericEnterpriseId(numEntId);
            if (updateEntGuid) existing.setEnterpriseGuid(entGuid);
            if (shouldWriteJd) existing.setJobDescription(incoming.getJobDescription());
            if (detailFetched && isNonBlank(incoming.getSalary())) existing.setSalary(incoming.getSalary());
            if (updateExp) existing.setExperience(cleanExperience);
            if (updateDeg) existing.setDegree(cleanDegree);
            if (updateLocation) existing.setLocation(cleanLocation);
            if (updateCityCode) existing.setCityCode(targetCityCode);
            if (clearCityCode) existing.setCityCode(null);
            if (updateDistrictCode) existing.setDistrictCode(targetDistrictCode);
            if (clearDistrictCode) existing.setDistrictCode(null);
            if (updateMajor) existing.setMajorRequirements(cleanMajor);
            if (clearDirtyMajor) existing.setMajorRequirements(null);
            if (isNonBlank(safeHrStatus)) {
                existing.setHrActiveStatus(safeHrStatus);
                existing.setHrStatusObservedAt(now);
            }
            if (hasValidCoords) {
                existing.setLongitude(incoming.getLongitude());
                existing.setLatitude(incoming.getLatitude());
                existing.setGeoSource(incoming.getGeoSource());
            }
            if (detailFetched) existing.setLastDetailFetchedAt(now);
            if (detailFetched && !incomingClosed && incomingHasJd) existing.setLastVerifiedActiveAt(now);
            if (tracksChanged) existing.setTrackIdsJson(mergedTrackIds);
            if (mergedKeywords != null) existing.setSearchKeywords(mergedKeywords);

            if (detailFetched && jobChangeLogService != null && beforeView != null) {
                try {
                    BossJobDataEntity afterView = toScoringViewSafe(existing);
                    if (afterView != null) {
                        jobChangeLogService.detectAndRecordChanges(ScoringModels.PLATFORM_GXRC, beforeView, afterView, now);
                    }
                } catch (Exception e) {
                    log.debug("记录广西人才网岗位详情异动失败 (id={}): {}", existing.getId(), e.getMessage());
                }
            }
            boolean metadataChanged = updateCompanyName || updateEntGuid || updateLocation
                    || updateCityCode || clearCityCode || updateDistrictCode || clearDistrictCode
                    || updateExp || updateDeg || updateMajor || clearDirtyMajor || tracksChanged;
            ScoringWriteLock.markDataMutated();
            return new UpsertOutcome(existing, false, metadataChanged);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /**
     * 严守调研 4 / 关键不变量 #3：hrActiveStatus 仅允许「在线」或可信带时效活动文案，
     * 严禁写入「不在线」「离线」「在线直聊」「支持直聊」（否则会误命中 hrHeatRank 的 .contains("在线")）。
     */
    public static String sanitizeHrActiveStatus(String raw) {
        if (!isNonBlank(raw)) return null;
        String t = raw.trim();
        if (t.contains("不在线") || t.contains("离线") || t.contains("在线直聊") || t.contains("支持直聊") || t.equals("直聊")) {
            return null;
        }
        return t;
    }

    /** 统一广西人才网学历字段（去「学历」杂前缀，收敛为大专/本科/学历不限等标准文案）。 */
    public static String normalizeDegreeText(String raw) {
        if (!isNonBlank(raw)) return null;
        String t = raw.trim().replaceFirst("^学历[：:\\s]*", "").trim();
        if (t.isEmpty()) return null;
        if ("不限".equals(t) || "不限学历".equals(t) || "学历不限".equals(t)) {
            return "学历不限";
        }
        return t;
    }

    /** 统一广西人才网经验字段（去「经验」「工龄」杂前缀后缀，收敛为经验不限/1年/3年/3-5年等标准文案）。 */
    public static String normalizeExperienceText(String raw) {
        if (!isNonBlank(raw)) return null;
        String t = raw.trim()
                .replaceFirst("^经验[：:\\s]*", "")
                .replaceFirst("工龄$", "")
                .trim();
        if (t.isEmpty()) return null;
        if ("不限".equals(t) || "经验不限".equals(t) || "不限经验".equals(t) || "工龄不限".equals(t)
                || "无经验".equals(t) || "无需经验".equals(t)) {
            return "经验不限";
        }
        return t;
    }

    private static final java.util.regex.Pattern MAJOR_TAIL_LABEL_PATTERN = java.util.regex.Pattern.compile(
            "(?:^|\\s*)(?:语言/程度|职称要求|工作性质|更新时间|发布时间|年龄要求|性别要求|工作地点)\\s*[：:].*$"
    );

    /** 清理详情页附加要求串入的相邻空标签（如历史残留「语言/程度：」）。 */
    public static String sanitizeMajorRequirements(String raw) {
        if (!isNonBlank(raw)) return null;
        String cleaned = MAJOR_TAIL_LABEL_PATTERN.matcher(raw.trim()).replaceAll("").trim();
        cleaned = cleaned.replaceAll("^[，,、;；|｜\\s]+|[，,、;；|｜\\s]+$", "").trim();
        if (cleaned.isEmpty() || "无".equals(cleaned) || "暂无".equals(cleaned) || "不限".equals(cleaned)) {
            return null;
        }
        return cleaned;
    }

    private static final Set<String> PLACEHOLDER_COMPANY_NAMES = Set.of(
            "未知公司", "未知企业", "某公司", "某企业", "保密", "企业保密", "公司保密",
            "匿名公司", "匿名企业", "暂无", "无", "-", "--", "n/a", "招聘企业", "用人单位", "个人招聘", "未知"
    );

    /** 拦截占位名或脱敏企业名，防止低可信数据覆盖真实企业身份。 */
    public static boolean isPlaceholderCompanyName(String raw) {
        if (!isNonBlank(raw)) return true;
        String t = raw.trim();
        if (t.length() < 2) return true;
        if (t.contains("*") || t.contains("＊")) return true;
        String lower = t.toLowerCase(Locale.ROOT);
        if (PLACEHOLDER_COMPANY_NAMES.contains(lower)) return true;
        return t.startsWith("某") && t.length() <= 6 && (t.endsWith("公司") || t.endsWith("企业"));
    }

    public static boolean isDirtyMajorRequirements(String raw) {
        if (!isNonBlank(raw)) return false;
        String cleaned = sanitizeMajorRequirements(raw);
        return cleaned == null || !cleaned.equals(raw.trim());
    }

    public static int normalizeWaterlineLimit(Integer raw) {
        if (raw == null || raw <= 0) return 0;
        return CollectionLimitPolicy.clampPendingQueueLimit(raw);
    }

    public static List<String> parseStringList(String json) {
        if (!isNonBlank(json)) return new ArrayList<>();
        try {
            return MAPPER.readValue(json.trim(), new TypeReference<>() {});
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static List<Integer> parseIntList(String json) {
        if (!isNonBlank(json)) return new ArrayList<>();
        try {
            return MAPPER.readValue(json.trim(), new TypeReference<>() {});
        } catch (Exception e) {
            return new ArrayList<>();
        }
    }

    public static String writeJson(List<String> list) {
        try {
            return MAPPER.writeValueAsString(list != null ? list : List.of());
        } catch (Exception e) {
            return "[]";
        }
    }

    public static String writeIntJson(List<Integer> list) {
        try {
            return MAPPER.writeValueAsString(list != null ? list : List.of());
        } catch (Exception e) {
            return "[]";
        }
    }

    private static BossJobDataEntity toScoringViewSafe(GxrcJobEntity e) {
        CanonicalJob c = GxrcPlatformJobAdapter.toCanonical(e);
        return c != null ? c.toScoringView() : null;
    }

    private static boolean isTrustedGeoSource(String src) {
        return GeoLocationService.SOURCE_GXRC_BD09.equals(src)
                || GeoLocationService.SOURCE_AMAP_GEOCODE.equals(src);
    }

    private static int normalizeWorkProperty(int raw) {
        return switch (raw) {
            case -1, 0, 915, 916, 1009 -> raw;
            default -> 0;
        };
    }

    private static int maxConfiguredKeywords() {
        return CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled() ? 200 : MAX_KEYWORDS;
    }

    private static int maxConfiguredLocations() {
        return CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled() ? 200 : MAX_LOCATIONS;
    }

    private static String keepInactiveChoices(String saved, List<String> effective, int max) {
        return saved != null && effective.equals(cleanList(parseStringList(saved), max)) ? saved : writeJson(effective);
    }

    private static String mergeStringListJson(String existingJson, String incomingJson) {
        if (!isNonBlank(incomingJson)) return null;
        LinkedHashSet<String> merged = new LinkedHashSet<>();
        for (String s : parseStringList(existingJson)) {
            if (isNonBlank(s)) merged.add(s.trim());
        }
        for (String s : parseStringList(incomingJson)) {
            if (isNonBlank(s)) merged.add(s.trim());
        }
        return merged.isEmpty() ? null : writeJson(new ArrayList<>(merged));
    }

    private static String mergeTrackIdJson(String existingJson, List<Long> trackIds) {
        if (trackIds == null || trackIds.isEmpty()) return null;
        LinkedHashSet<Long> set = new LinkedHashSet<>(JobTrackService.parseTrackIds(existingJson));
        for (Long id : trackIds) {
            if (id != null && id > 0) set.add(id);
        }
        if (set.isEmpty()) return null;
        try {
            return MAPPER.writeValueAsString(new ArrayList<>(set));
        } catch (Exception e) {
            return null;
        }
    }

    private static String mergeKeywords(String existing, String incoming) {
        if (!isNonBlank(incoming)) return null;
        LinkedHashSet<String> set = new LinkedHashSet<>();
        if (isNonBlank(existing)) {
            for (String p : existing.split("[,，\\s]+")) {
                if (!p.isBlank()) set.add(p.trim());
            }
        }
        set.add(incoming.trim());
        return String.join(",", set);
    }

    private static List<String> cleanList(List<String> in, int maxItems) {
        if (in == null || in.isEmpty()) return new ArrayList<>();
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String s : in) {
            if (isNonBlank(s)) {
                set.add(s.trim());
                if (set.size() >= maxItems) break;
            }
        }
        return new ArrayList<>(set);
    }

    private static List<Integer> cleanIntList(List<Integer> in, int maxItems) {
        if (in == null || in.isEmpty()) return new ArrayList<>();
        LinkedHashSet<Integer> set = new LinkedHashSet<>();
        for (Integer v : in) {
            if (v != null && v > 0) {
                set.add(v);
                if (set.size() >= maxItems) break;
            }
        }
        return new ArrayList<>(set);
    }

    private static String normalizeNonZeroNumeric(String raw) {
        if (!isNonBlank(raw)) return null;
        String t = raw.trim();
        return (t.matches("\\d+") && !t.matches("0+")) ? t : null;
    }

    private static int clampInt(Integer val, int def, int min, int max) {
        int v = val != null ? val : def;
        return Math.max(min, Math.min(max, v));
    }

    private static String firstNonBlank(String... values) {
        for (String v : values) {
            if (isNonBlank(v)) return v.trim();
        }
        return null;
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }
}
