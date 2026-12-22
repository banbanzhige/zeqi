package com.zeqi.application.wpin.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.entity.PlatformExpectationBindingEntity;
import com.zeqi.application.scoring.mapper.JobTrackMapper;
import com.zeqi.application.scoring.mapper.PlatformExpectationBindingMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.OverseasLocationCatalog;
import com.zeqi.application.scoring.service.OverseasRiskTagDetector;
import com.zeqi.application.scoring.service.PlatformCommFetcher;
import com.zeqi.application.scoring.service.ScoringWriteLock;
import com.zeqi.application.service.BossService;
import com.zeqi.application.wpin.dto.WpinModels.WpinConfigDto;
import com.zeqi.application.wpin.entity.WpinConfigEntity;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.mapper.WpinConfigMapper;
import com.zeqi.application.wpin.mapper.WpinJobMapper;
import com.zeqi.worker.utils.CollectionLimitPolicy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.DependsOn;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.*;

/**
 * M6：外聘网（wpin）配置与岗位存储服务。
 * <p>
 * 工程红线：
 * 1. 复扫老岗位仅刷新观测字段与补齐详情，严禁修改 updated_at（防止污染投递计数）；
 * 2. 0-Key 自动运行 OverseasRiskTagDetector 写入驻外防坑标签；
 * 3. 水位闸默认关闭（0），支持按需开启；详情预算默认保守（单轮 15 / 每日 60）以降低阿里云滑块触发概率。
 */
@Slf4j
@Service
@DependsOn("scoringSchemaInitializer")
public class WpinService {

    public static final long CONFIG_ROW_ID = 1L;
    public static final int MAX_TARGET_REGIONS = 30;
    private static final int MAX_KEYWORDS = 12;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final WpinJobMapper jobMapper;
    private final WpinConfigMapper configMapper;
    private final JobTrackMapper jobTrackMapper;

    @Autowired(required = false)
    private PlatformExpectationBindingMapper expectationBindingMapper;

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.JobChangeLogService jobChangeLogService;

    @Autowired
    public WpinService(
            @Autowired(required = false) WpinJobMapper jobMapper,
            @Autowired(required = false) WpinConfigMapper configMapper,
            @Autowired(required = false) JobTrackMapper jobTrackMapper
    ) {
        this.jobMapper = jobMapper;
        this.configMapper = configMapper;
        this.jobTrackMapper = jobTrackMapper;
    }

    public record UpsertOutcome(WpinJobEntity entity, boolean insertedNew) {}

    public WpinConfigDto getConfig() {
        if (configMapper == null) return WpinConfigDto.builder().build();
        WpinConfigEntity row = configMapper.selectById(CONFIG_ROW_ID);
        if (row == null) return WpinConfigDto.builder().build();
        String today = LocalDate.now().toString();
        int dailyUsed = today.equals(row.getDailyDetailDate()) && row.getDailyDetailUsed() != null
                ? Math.max(0, row.getDailyDetailUsed()) : 0;
        int limit = normalizeWpinWaterlineLimit(row.getPendingQueueLimit());
        int resume = limit > 0
                ? CollectionLimitPolicy.clampPendingQueueResumeLimit(row.getPendingQueueResumeLimit(), limit)
                : 0;
        return WpinConfigDto.builder()
                .monitorEnabled(Integer.valueOf(1).equals(row.getMonitorEnabled()))
                .monitorIntervalMinutes(clampInt(row.getMonitorIntervalMinutes(), 120, 30, 1440))
                .monitorActiveHours(isNonBlank(row.getMonitorActiveHours()) ? row.getMonitorActiveHours().trim() : "08:00-23:00")
                .keywords(cleanList(parseStringList(row.getKeywordsJson()), maxConfiguredKeywords()))
                .targetRegions(cleanList(parseStringList(row.getTargetRegionsJson()), maxConfiguredRegions()))
                .maxJobsPerKeyword(clampInt(row.getMaxJobsPerKeyword(), 60, 10, CollectionLimitPolicy.effectiveMax(200)))
                .detailBudgetPerRun(clampInt(row.getDetailBudgetPerRun(), 30, 0, CollectionLimitPolicy.effectiveMax(100)))
                .dailyDetailBudget(clampInt(row.getDailyDetailBudget(), 150, 0, CollectionLimitPolicy.effectiveMax(300)))
                .dailyDetailUsed(dailyUsed)
                .dailyDetailDate(today)
                .pendingQueueLimit(limit)
                .pendingQueueResumeLimit(resume)
                .enableExpectFeed(Integer.valueOf(1).equals(row.getEnableExpectFeed()))
                .enableKeywordSearch(!Integer.valueOf(0).equals(row.getEnableKeywordSearch()))
                .monitorMaxScan(clampInt(row.getMonitorMaxScan(), 40, 10, CollectionLimitPolicy.effectiveMax(200)))
                .fullMaxScan(clampInt(row.getFullMaxScan(), 100, 10, CollectionLimitPolicy.effectiveMax(300)))
                .manualBatchDeliverLimit(CollectionLimitPolicy.clampManualBatchDeliverLimit(row.getManualBatchDeliverLimit()))
                .build();
    }

    /** 任务中心只修改巡检字段，避免把旧筛选条件、用量或来源选择写回。 */
    public void updateMonitorPlan(Integer enabled, Integer minutes, String hours) {
        if (configMapper == null) throw new IllegalStateException("平台配置暂不可用");
        var row = new WpinConfigEntity();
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

    public WpinConfigDto saveConfig(WpinConfigDto req) {
        WpinConfigDto in = req != null ? req : WpinConfigDto.builder().build();
        int interval = clampInt(in.getMonitorIntervalMinutes(), 120, 30, 1440);
        String activeHours = isNonBlank(in.getMonitorActiveHours()) ? in.getMonitorActiveHours().trim() : "08:00-23:00";
        int maxKeywords = maxConfiguredKeywords();
        List<String> keywords = cleanList(in.getKeywords(), maxKeywords);
        int maxRegions = maxConfiguredRegions();
        List<String> regions = cleanList(in.getTargetRegions(), maxRegions + 1);
        int maxJobs = clampInt(in.getMaxJobsPerKeyword(), 60, 10, CollectionLimitPolicy.effectiveMax(200));
        int perRun = clampInt(in.getDetailBudgetPerRun(), 30, 0, CollectionLimitPolicy.effectiveMax(100));
        int dailyBudget = clampInt(in.getDailyDetailBudget(), 150, 0, CollectionLimitPolicy.effectiveMax(300));
        int limit = normalizeWpinWaterlineLimit(in.getPendingQueueLimit());
        int resume = limit > 0
                ? CollectionLimitPolicy.clampPendingQueueResumeLimit(in.getPendingQueueResumeLimit(), limit)
                : 0;
        int monitorMaxScan = clampInt(in.getMonitorMaxScan(), 40, 10, CollectionLimitPolicy.effectiveMax(200));
        int fullMaxScan = clampInt(in.getFullMaxScan(), 100, 10, CollectionLimitPolicy.effectiveMax(300));
        int batchLimit = CollectionLimitPolicy.clampManualBatchDeliverLimit(in.getManualBatchDeliverLimit());

        if (configMapper != null) {
            ScoringWriteLock.LOCK.lock();
            try {
                WpinConfigEntity existing = configMapper.selectById(CONFIG_ROW_ID);
                WpinConfigEntity row = existing != null ? existing : new WpinConfigEntity();
                String previousRegions = row.getTargetRegionsJson();
                if (regions.size() > maxRegions
                        && !regions.equals(cleanList(parseStringList(previousRegions), maxRegions + 1))) {
                    throw new IllegalArgumentException("最多可保存 " + maxRegions + " 项地区，请移除部分选项后重试");
                }
                row.setId(CONFIG_ROW_ID);
                row.setMonitorEnabled(in.isMonitorEnabled() ? 1 : 0);
                row.setMonitorIntervalMinutes(interval);
                row.setMonitorActiveHours(activeHours);
                row.setKeywordsJson(keepInactiveChoices(row.getKeywordsJson(), keywords, maxKeywords));
                row.setTargetRegionsJson(keepInactiveChoices(previousRegions, cleanList(regions, maxRegions), maxRegions));
                row.setMaxJobsPerKeyword(maxJobs);
                row.setDetailBudgetPerRun(perRun);
                row.setDailyDetailBudget(dailyBudget);
                row.setPendingQueueLimit(limit);
                row.setPendingQueueResumeLimit(resume);
                row.setEnableExpectFeed(in.isEnableExpectFeed() ? 1 : 0);
                row.setEnableKeywordSearch(in.isEnableKeywordSearch() ? 1 : 0);
                row.setMonitorMaxScan(monitorMaxScan);
                row.setFullMaxScan(fullMaxScan);
                row.setManualBatchDeliverLimit(batchLimit);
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

    private static int maxConfiguredKeywords() {
        return CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled() ? 200 : MAX_KEYWORDS;
    }

    private static int maxConfiguredRegions() {
        return CollectionLimitPolicy.isUnrestrictedPlatformLimitsEnabled() ? 500 : MAX_TARGET_REGIONS;
    }

    private static String keepInactiveChoices(String saved, List<String> effective, int max) {
        // 仅保存其他设置时保留暂时停用的选项，重新解除限制后可恢复使用。
        return saved != null && effective.equals(cleanList(parseStringList(saved), max)) ? saved : writeJson(effective);
    }

    public void enableExpectFeedOnly() {
        WpinConfigDto current = getConfig();
        if (!current.isEnableExpectFeed()) {
            current.setEnableExpectFeed(true);
            saveConfig(current);
        }
    }

    public boolean reserveDetailAttempt(int dailyLimit) {
        if (configMapper == null || dailyLimit <= 0) return false;
        ScoringWriteLock.LOCK.lock();
        try {
            String today = LocalDate.now().toString();
            WpinConfigEntity row = configMapper.selectById(CONFIG_ROW_ID);
            if (row == null) {
                row = new WpinConfigEntity();
                row.setId(CONFIG_ROW_ID);
                row.setDailyDetailUsed(1);
                row.setDailyDetailDate(today);
                row.setUpdatedAt(LocalDateTime.now());
                return configMapper.insert(row) > 0;
            }
            int limit = Math.min(dailyLimit, clampInt(row.getDailyDetailBudget(), 150, 0, CollectionLimitPolicy.effectiveMax(300)));
            int current = today.equals(row.getDailyDetailDate()) && row.getDailyDetailUsed() != null
                    ? Math.max(0, row.getDailyDetailUsed()) : 0;
            if (current >= limit) return false;
            return configMapper.update(null, new UpdateWrapper<WpinConfigEntity>()
                    .eq("id", CONFIG_ROW_ID)
                    .set("daily_detail_used", current + 1)
                    .set("daily_detail_date", today)
                    .set("updated_at", LocalDateTime.now())) > 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public List<PlatformExpectationBindingEntity> listActiveExpectations(Long explicitTrackId) {
        if (expectationBindingMapper == null) return List.of();
        try {
            QueryWrapper<PlatformExpectationBindingEntity> qw = new QueryWrapper<PlatformExpectationBindingEntity>()
                    .eq("platform", ScoringModels.PLATFORM_WPIN)
                    .eq("enabled", 1)
                    .eq("removed_on_platform", 0);
            if (explicitTrackId != null && explicitTrackId > 0) {
                qw.eq("track_id", explicitTrackId);
            }
            List<PlatformExpectationBindingEntity> list = expectationBindingMapper.selectList(qw);
            return list != null ? list : List.of();
        } catch (Exception e) {
            log.debug("读取外聘网自选求职期望失败: {}", e.getMessage());
            return List.of();
        }
    }

    public long countTodayDeliveredJobs() {
        if (jobMapper == null) return 0;
        // 按本地日期前缀比较，兼容 SQLite 中以 T 或空格分隔的时间文本。
        LocalDate today = LocalDate.now();
        return jobMapper.selectCount(new QueryWrapper<WpinJobEntity>()
                .eq("delivery_status", "已投递")
                .and(q -> q.isNull("delivered_at_unknown").or().eq("delivered_at_unknown", 0))
                .ge("delivered_at", today.toString())
                .lt("delivered_at", today.plusDays(1).toString()));
    }

    public record KeywordTask(String keyword, List<Long> trackIds) {}

    /**
     * 解析本轮要采集的关键词（优先使用绑定了 wpin 的活跃求职方向，加上用户在「平台配置」中自填关键词）。
     */
    public List<KeywordTask> resolveKeywordTasks(Long explicitTrackId) {
        LinkedHashMap<String, KeywordTask> dedup = new LinkedHashMap<>();
        List<Long> boundTrackIds = new ArrayList<>();
        if (jobTrackMapper != null) {
            try {
                List<JobTrackEntity> tracks = jobTrackMapper.selectList(
                        new QueryWrapper<JobTrackEntity>().eq("enabled", 1).orderByAsc("priority", "id"));
                if (tracks != null) {
                    for (JobTrackEntity t : tracks) {
                        if (t == null || t.getId() == null) continue;
                        if (explicitTrackId != null && !explicitTrackId.equals(t.getId())) continue;
                        List<String> plats = JobTrackService.parseStringList(t.getPlatformsJson());
                        if (explicitTrackId == null && !plats.contains(ScoringModels.PLATFORM_WPIN)) continue;
                        boundTrackIds.add(t.getId());
                        for (String kw : JobTrackService.parseStringList(t.getSearchKeywordsJson())) {
                            if (isNonBlank(kw)) {
                                String keyword = kw.trim();
                                dedup.computeIfAbsent(keyword.toLowerCase(Locale.ROOT),
                                        ignored -> new KeywordTask(keyword, new ArrayList<>())).trackIds().add(t.getId());
                            }
                        }
                    }
                }
            } catch (Exception e) {
                log.debug("读取绑定外聘网的求职方向失败: {}", e.getMessage());
            }
        }
        if (explicitTrackId == null) {
            for (String kw : getConfig().getKeywords()) {
                if (isNonBlank(kw)) {
                    dedup.putIfAbsent(kw.trim().toLowerCase(Locale.ROOT), new KeywordTask(kw.trim(), List.of()));
                }
            }
        }
        // 若用户未配置任何关键词，留空关键词代表浏览外聘网最新综合出海岗位列表（受控分页）
        if (explicitTrackId != null && boundTrackIds.isEmpty()) return List.of();
        if (dedup.isEmpty()) {
            dedup.put("", new KeywordTask("", boundTrackIds));
        }
        return dedup.values().stream()
                .map(task -> new KeywordTask(task.keyword(), List.copyOf(new LinkedHashSet<>(task.trackIds()))))
                .toList();
    }

    public WpinJobEntity findByJobKey(String jobKey) {
        if (jobMapper == null || !isNonBlank(jobKey)) return null;
        return jobMapper.selectOne(new QueryWrapper<WpinJobEntity>().eq("job_key", jobKey.trim()));
    }

    public WpinJobEntity findByExternalJobId(String externalJobId) {
        if (jobMapper == null || !isNonBlank(externalJobId)) return null;
        String clean = externalJobId.trim().replaceFirst("^wpin:", "");
        WpinJobEntity byExt = jobMapper.selectOne(new QueryWrapper<WpinJobEntity>().eq("external_job_id", clean).last("LIMIT 1"));
        return byExt != null ? byExt : findByJobKey("wpin:" + clean);
    }

    public WpinJobEntity findById(Long id) {
        if (jobMapper == null || id == null || id <= 0) return null;
        return jobMapper.selectById(id);
    }

    public List<WpinJobEntity> listAllJobs() {
        if (jobMapper == null) return List.of();
        List<WpinJobEntity> rows = jobMapper.selectList(null);
        return rows != null ? rows : List.of();
    }

    public boolean markDelivered(Long id) {
        if (jobMapper == null || id == null || id <= 0) return false;
        LocalDateTime now = LocalDateTime.now();
        ScoringWriteLock.LOCK.lock();
        try {
            return jobMapper.update(null, new UpdateWrapper<WpinJobEntity>()
                    .eq("id", id)
                    .set("delivery_status", "已投递")
                    .set("delivered_at", now)
                    .set("delivered_at_unknown", 0)
                    .set("updated_at", now)) > 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public boolean syncAlreadyDelivered(Long id) {
        if (jobMapper == null || id == null || id <= 0) return false;
        ScoringWriteLock.LOCK.lock();
        try {
            int changed = jobMapper.update(null, new UpdateWrapper<WpinJobEntity>()
                    .eq("id", id)
                    .and(q -> q.isNull("delivery_status").or().ne("delivery_status", "已投递"))
                    .set("delivery_status", "已投递")
                    .set("delivered_at_unknown", 1));
            if (changed > 0) return true;
            WpinJobEntity existing = jobMapper.selectById(id);
            return existing != null && "已投递".equals(existing.getDeliveryStatus());
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public void markJobFavorite(Long id, boolean favorite) {
        if (jobMapper == null || id == null) return;
        ScoringWriteLock.LOCK.lock();
        try {
            jobMapper.update(null, new UpdateWrapper<WpinJobEntity>()
                    .eq("id", id)
                    .set("is_platform_favorite", favorite ? 1 : 0));
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public boolean markJobClosedWithoutTouchingUpdatedAt(Long id) {
        if (jobMapper == null || id == null) return false;
        ScoringWriteLock.LOCK.lock();
        try {
            return jobMapper.update(null, new UpdateWrapper<WpinJobEntity>()
                    .eq("id", id)
                    .set("observation_status", BossService.OBS_CLOSED_CONFIRMED)
                    .set("recruitment_status", "已关闭")
                    .setSql("user_archived = CASE WHEN COALESCE(user_archived, 0) = 2 THEN 0 ELSE COALESCE(user_archived, 0) END")
                    .set("closed_at", LocalDateTime.now())) > 0;
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public void reopenJobWithoutTouchingUpdatedAt(Long id) {
        if (jobMapper == null || id == null) return;
        ScoringWriteLock.LOCK.lock();
        try {
            jobMapper.update(null, new UpdateWrapper<WpinJobEntity>()
                    .eq("id", id)
                    .set("observation_status", BossService.OBS_ACTIVE)
                    .set("recruitment_status", null)
                    .set("closed_at", null));
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public void touchDetailAttempted(Long id) {
        if (jobMapper == null || id == null) return;
        ScoringWriteLock.LOCK.lock();
        try {
            jobMapper.update(null, new UpdateWrapper<WpinJobEntity>()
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
            UpdateWrapper<WpinJobEntity> uw = new UpdateWrapper<WpinJobEntity>()
                    .eq("id", id)
                    .set("last_detail_fetched_at", now)
                    .set(hasJd, "last_verified_active_at", now)
                    .set(isNonBlank(d.jobDescription()), "job_description", d.jobDescription())
                    .set(isNonBlank(d.salary()), "salary", d.salary())
                    .set(isNonBlank(d.location()), "location", d.location())
                    .set(isNonBlank(d.experience()), "experience", d.experience())
                    .set(isNonBlank(d.degree()), "degree", d.degree())
                    .set(isNonBlank(d.industry()), "industry", d.industry())
                    .set(isNonBlank(d.companyScale()), "company_scale", d.companyScale())
                    .set(isNonBlank(d.financingStage()), "company_nature", d.financingStage())
                    .set(isNonBlank(d.companyAddress()), "company_address", d.companyAddress())
                    .set(isNonBlank(d.hrActiveStatus()), "hr_active_status", d.hrActiveStatus())
                    .set(isNonBlank(d.hrActiveStatus()), "hr_status_observed_at", now)
                    .set(isNonBlank(d.jobLabels()), "job_labels", d.jobLabels());
            if (hasJd) {
                uw.setSql("observation_status = CASE WHEN observation_status = 'UNSEEN_RECENTLY' THEN 'ACTIVE' ELSE observation_status END");
            }
            jobMapper.update(null, uw);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public int reassignExpectationJobsTrack(String expectId, Long oldTrackId, Long newTrackId) {
        if (jobMapper == null || !isNonBlank(expectId)) return 0;
        List<WpinJobEntity> rows = jobMapper.selectList(new QueryWrapper<WpinJobEntity>().eq("source_expect_id", expectId.trim()));
        if (rows == null || rows.isEmpty()) return 0;
        int changed = 0;
        ScoringWriteLock.LOCK.lock();
        try {
            for (WpinJobEntity row : rows) {
                LinkedHashSet<Long> ids = new LinkedHashSet<>(JobTrackService.parseTrackIds(row.getTrackIdsJson()));
                if (oldTrackId != null) ids.remove(oldTrackId);
                if (newTrackId != null) ids.add(newTrackId);
                String json = MAPPER.writeValueAsString(new ArrayList<>(ids));
                jobMapper.update(null, new UpdateWrapper<WpinJobEntity>().eq("id", row.getId()).set("track_ids_json", json));
                changed++;
            }
        } catch (Exception e) {
            log.debug("迁移外聘网期望岗位方向归属失败: {}", e.getMessage());
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
        return changed;
    }

    public void replaceExpectationSourceId(String derivedId, String platformId) {
        if (jobMapper == null || !isNonBlank(derivedId) || !isNonBlank(platformId)) return;
        ScoringWriteLock.LOCK.lock();
        try {
            jobMapper.update(null, new UpdateWrapper<WpinJobEntity>()
                    .eq("source_expect_id", derivedId.trim())
                    .set("source_expect_id", platformId.trim()));
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    /**
     * 插入或刷新外聘网岗位。
     * <p>
     * 严守工程红线 #4：老岗位复扫绝对不修改 updated_at（防止污染投递计数口径）。
     */
    public UpsertOutcome upsertJob(WpinJobEntity incoming, boolean detailFetched, List<Long> trackIds, String keyword) {
        if (jobMapper == null || incoming == null || !isNonBlank(incoming.getExternalJobId())) {
            return new UpsertOutcome(null, false);
        }
        String extId = incoming.getExternalJobId().trim();
        String jobKey = isNonBlank(incoming.getJobKey()) ? incoming.getJobKey().trim() : ("wpin:" + extId);
        LocalDateTime now = LocalDateTime.now();

        String region = isNonBlank(incoming.getCountryRegion())
                ? incoming.getCountryRegion().trim()
                : OverseasLocationCatalog.extractRegionLabel(incoming.getLocation(), incoming.getCompanyAddress());
        if (!isNonBlank(region) && isNonBlank(incoming.getLocation())) {
            region = incoming.getLocation().trim();
        }
        List<String> riskLabels = OverseasRiskTagDetector.extractLabels(
                OverseasRiskTagDetector.detect(
                        incoming.getJobName(),
                        incoming.getCompanyName(),
                        incoming.getJobDescription(),
                        incoming.getWelfareTagsJson(),
                        true
                )
        );
        String riskJson = writeJson(riskLabels);

        ScoringWriteLock.LOCK.lock();
        try {
            WpinJobEntity existing = findByJobKey(jobKey);
            if (existing == null) {
                incoming.setJobKey(jobKey);
                incoming.setExternalJobId(extId);
                incoming.setCountryRegion(region);
                incoming.setRiskFlagsJson(riskJson);
                if (!isNonBlank(incoming.getDeliveryStatus())) incoming.setDeliveryStatus("未投递");
                incoming.setFirstSeenAt(now);
                incoming.setLastSeenAt(now);
                incoming.setSeenCount(1);
                if (!isNonBlank(incoming.getObservationStatus())) incoming.setObservationStatus(BossService.OBS_ACTIVE);
                incoming.setUserIgnored(0);
                incoming.setUserArchived(0);
                incoming.setIsBaseline(0);
                if (!isNonBlank(incoming.getSourceType())) {
                    incoming.setSourceType(CanonicalJob.SOURCE_KEYWORD_SEARCH);
                }
                if (incoming.getIsPlatformFavorite() == null) incoming.setIsPlatformFavorite(0);
                if (detailFetched) incoming.setLastDetailFetchedAt(now);
                if (isNonBlank(incoming.getHrActiveStatus()) && incoming.getHrStatusObservedAt() == null) {
                    incoming.setHrStatusObservedAt(now);
                }
                if (isNonBlank(keyword)) incoming.setSearchKeywords(keyword.trim());
                incoming.setTrackIdsJson(mergeTrackIdJson(null, trackIds));
                incoming.setCreatedAt(now);
                incoming.setUpdatedAt(now);
                jobMapper.insert(incoming);
                return new UpsertOutcome(incoming, true);
            }

            // 复扫老岗：仅刷新观测字段与补全详情字段，严禁修改 updated_at！
            int nextSeen = (existing.getSeenCount() != null ? existing.getSeenCount() : 1) + 1;
            String mergedTrackIds = mergeTrackIdJson(existing.getTrackIdsJson(), trackIds);
            String mergedKeywords = mergeKeywords(existing.getSearchKeywords(), keyword);
            String bestDesc = isNonBlank(incoming.getJobDescription())
                    ? incoming.getJobDescription().trim() : existing.getJobDescription();
            String bestWelfare = isNonBlank(incoming.getWelfareTagsJson()) && !"[]".equals(incoming.getWelfareTagsJson())
                    ? incoming.getWelfareTagsJson() : existing.getWelfareTagsJson();
            String mergedJobLabels = mergeStringListJson(existing.getJobLabels(), incoming.getJobLabels());
            List<String> updatedRisks = OverseasRiskTagDetector.extractLabels(
                    OverseasRiskTagDetector.detect(
                            firstNonBlank(incoming.getJobName(), existing.getJobName()),
                            firstNonBlank(incoming.getCompanyName(), existing.getCompanyName()),
                            bestDesc,
                            bestWelfare,
                            true
                    )
            );

            boolean incomingClosed = BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(incoming.getObservationStatus())
                    || BossService.isClosedRecruitmentStatus(incoming.getRecruitmentStatus());
            boolean reopenFromClosed = !incomingClosed && (
                    BossService.OBS_CLOSED_CONFIRMED.equalsIgnoreCase(existing.getObservationStatus())
                            || BossService.isClosedRecruitmentStatus(existing.getRecruitmentStatus())
                            || existing.getClosedAt() != null
            );

            boolean staleFolded = Integer.valueOf(BossService.ARCHIVE_STALE_FOLDED).equals(existing.getUserArchived());
            UpdateWrapper<WpinJobEntity> uw = new UpdateWrapper<WpinJobEntity>()
                    .eq("id", existing.getId())
                    .set("last_seen_at", now)
                    .set("seen_count", nextSeen)
                    .set("observation_status", incomingClosed ? BossService.OBS_CLOSED_CONFIRMED : BossService.OBS_ACTIVE)
                    .set(staleFolded, "user_archived", BossService.ARCHIVE_NONE)
                    .set(reopenFromClosed, "recruitment_status", null)
                    .set(reopenFromClosed, "closed_at", null)
                    .set("risk_flags_json", writeJson(updatedRisks))
                    .set(isNonBlank(incoming.getSalary()), "salary", incoming.getSalary())
                    .set(isNonBlank(incoming.getLocation()), "location", incoming.getLocation())
                    .set(isNonBlank(region), "country_region", region)
                    .set(isNonBlank(incoming.getExperience()), "experience", incoming.getExperience())
                    .set(isNonBlank(incoming.getDegree()), "degree", incoming.getDegree())
                    .set(isNonBlank(incoming.getIndustry()), "industry", incoming.getIndustry())
                    .set(isNonBlank(incoming.getCompanyScale()), "company_scale", incoming.getCompanyScale())
                    .set(isNonBlank(incoming.getCompanyNature()), "company_nature", incoming.getCompanyNature())
                    .set(isNonBlank(incoming.getCompanyAddress()), "company_address", incoming.getCompanyAddress())
                    .set(isNonBlank(incoming.getJobDescription()), "job_description", incoming.getJobDescription())
                    .set(isNonBlank(mergedJobLabels), "job_labels", mergedJobLabels)
                    .set(isNonBlank(incoming.getVisaSupport()), "visa_support", incoming.getVisaSupport())
                    .set(isNonBlank(bestWelfare), "welfare_tags_json", bestWelfare)
                    .set(isNonBlank(incoming.getSourceUrl()), "source_url", incoming.getSourceUrl())
                    .set(isNonBlank(incoming.getPublishedAt()), "published_at", incoming.getPublishedAt())
                    .set(isNonBlank(incoming.getHrActiveStatus()), "hr_active_status", incoming.getHrActiveStatus())
                    .set(isNonBlank(incoming.getHrActiveStatus()), "hr_status_observed_at", now)
                    .set(isNonBlank(incoming.getSourceExpectId()), "source_expect_id", incoming.getSourceExpectId())
                    .set(isNonBlank(incoming.getSourceExpectLabel()), "source_expect_label", incoming.getSourceExpectLabel())
                    .set(isNonBlank(incoming.getSourceType()) && !isNonBlank(existing.getSourceType()), "source_type", incoming.getSourceType())
                    .set(Integer.valueOf(1).equals(incoming.getIsPlatformFavorite()), "is_platform_favorite", 1)
                    .set(detailFetched, "last_detail_fetched_at", now)
                    .set(detailFetched && !incomingClosed, "last_verified_active_at", now)
                    .set(mergedTrackIds != null, "track_ids_json", mergedTrackIds)
                    .set(mergedKeywords != null, "search_keywords", mergedKeywords);
            jobMapper.update(null, uw);

            existing.setLastSeenAt(now);
            existing.setSeenCount(nextSeen);
            existing.setObservationStatus(incomingClosed ? BossService.OBS_CLOSED_CONFIRMED : BossService.OBS_ACTIVE);
            if (staleFolded) {
                existing.setUserArchived(BossService.ARCHIVE_NONE);
            }
            if (reopenFromClosed) {
                existing.setRecruitmentStatus(null);
                existing.setClosedAt(null);
            }
            if (isNonBlank(incoming.getJobDescription())) existing.setJobDescription(incoming.getJobDescription());
            if (detailFetched) existing.setLastDetailFetchedAt(now);
            if (jobChangeLogService != null && !incomingClosed && (staleFolded || reopenFromClosed)) {
                try {
                    var canonical = com.zeqi.application.scoring.platform.WpinPlatformJobAdapter.toCanonical(existing);
                    if (canonical != null) {
                        jobChangeLogService.recordManualLifecycleChange(
                                com.zeqi.application.scoring.dto.ScoringModels.PLATFORM_WPIN,
                                canonical.toScoringView(),
                                com.zeqi.application.scoring.service.JobChangeLogService.TYPE_REOPENED,
                                staleFolded ? BossService.OBS_STALE_ARCHIVED : BossService.OBS_CLOSED_CONFIRMED,
                                BossService.OBS_ACTIVE,
                                staleFolded ? "久未见已收起岗位重新出现并恢复在招" : "停招岗位重新开放招聘"
                        );
                    }
                } catch (Exception ignored) {
                }
            }
            return new UpsertOutcome(existing, false);
        } finally {
            ScoringWriteLock.LOCK.unlock();
        }
    }

    public static int normalizeWpinWaterlineLimit(Integer raw) {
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

    public static String writeJson(List<String> list) {
        try {
            return MAPPER.writeValueAsString(list != null ? list : List.of());
        } catch (Exception e) {
            return "[]";
        }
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
        if (trackIds.isEmpty()) return null;
        LinkedHashSet<Long> set = new LinkedHashSet<>(JobTrackService.parseTrackIds(existingJson));
        set.addAll(trackIds);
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
        if (in == null || in.isEmpty()) return List.of();
        LinkedHashSet<String> set = new LinkedHashSet<>();
        for (String s : in) {
            if (isNonBlank(s)) {
                set.add(s.trim());
                if (set.size() >= maxItems) break;
            }
        }
        return new ArrayList<>(set);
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
