package com.zeqi.application.scoring.service;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.conditions.update.UpdateWrapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.entity.LiepinEntity;
import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.scoring.dto.ExploreSearchModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.entity.JobEvaluationEntity;
import com.zeqi.application.scoring.entity.UserStarredJobEntity;
import com.zeqi.application.scoring.mapper.JobEvaluationMapper;
import com.zeqi.application.scoring.mapper.UserStarredJobMapper;
import com.zeqi.application.scoring.platform.CanonicalJob;
import com.zeqi.application.scoring.platform.Job51PlatformJobAdapter;
import com.zeqi.application.scoring.platform.LiepinPlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapter;
import com.zeqi.application.scoring.platform.PlatformJobAdapterRegistry;
import com.zeqi.application.scoring.platform.ZhilianJobKey;
import com.zeqi.application.scoring.platform.ZhilianPlatformJobAdapter;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.Job51Service;
import com.zeqi.application.service.LiepinService;
import com.zeqi.application.service.ZhilianService;
import com.zeqi.application.soe.dto.SoeModels;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.mapper.SoeJobMapper;
import com.zeqi.application.soe.service.SoeRiskTagDetector;
import com.zeqi.application.soe.service.SoeService;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.service.WpinService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.annotation.Lazy;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;

import java.time.LocalDateTime;
import java.util.*;

/**
 * T-46：全站 6 平台星标关注与探索寻岗闭环收录服务。
 * <p>
 * 关键不变量：
 * 1. 星标/关注绝不计入投递次数，也不自动写入 job_application_tracker；
 * 2. 定向寻岗收录的新岗位以 source_type = TARGETED_SEARCH 落入对应平台原生表，不占自动采集配额、不触发水位闸；
 * 3. 若本机已有同 (platform, job_key) 记录，直接复用原记录 ID，绝不覆写历史 updated_at、笔记或投递状态。
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class StarredJobService {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final UserStarredJobMapper starredJobMapper;

    @Autowired(required = false)
    private PlatformJobAdapterRegistry adapterRegistry;

    @Autowired(required = false)
    private BossService bossService;

    public void setBossServiceForTesting(BossService bossService) {
        this.bossService = bossService;
    }

    public void setAdapterRegistryForTesting(PlatformJobAdapterRegistry adapterRegistry) {
        this.adapterRegistry = adapterRegistry;
    }

    public void setEvaluationMapperForTesting(JobEvaluationMapper evaluationMapper) {
        this.evaluationMapper = evaluationMapper;
    }

    public void setJobChangeLogServiceForTesting(JobChangeLogService jobChangeLogService) {
        this.jobChangeLogService = jobChangeLogService;
    }

    @Autowired(required = false)
    private ZhilianService zhilianService;

    @Autowired(required = false)
    private LiepinService liepinService;

    @Autowired(required = false)
    private Job51Service job51Service;

    @Autowired(required = false)
    private WpinService wpinService;

    @Autowired(required = false)
    private com.zeqi.application.gxrc.service.GxrcService gxrcService;

    @Autowired(required = false)
    private SoeJobMapper soeJobMapper;

    @Autowired(required = false)
    private PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private PreferenceProfileService preferenceProfileService;

    @Autowired(required = false)
    private JobEvaluationMapper evaluationMapper;

    @Autowired(required = false)
    private JobChangeLogService jobChangeLogService;

    @Autowired(required = false)
    private PlatformTransactionManager transactionManager;

    @Autowired(required = false)
    private javax.sql.DataSource dataSource;

    @Autowired(required = false)
    @Lazy
    private BossRecommendationService bossRecommendationService;

    public void setDataSourceForTesting(javax.sql.DataSource dataSource) {
        this.dataSource = dataSource;
    }

    private javax.sql.DataSource resolveDataSource() {
        if (dataSource != null) return dataSource;
        if (transactionManager instanceof org.springframework.jdbc.datasource.DataSourceTransactionManager dtm) {
            return dtm.getDataSource();
        }
        return null;
    }

    public record IngestResult(
            String platform,
            String jobKey,
            Long sourceRowId,
            boolean insertedNew,
            boolean starred,
            StarredJobItemDto starItem,
            ScoringModels.RecommendationItemDto recommendation
    ) {}

    /**
     * 供 BossRecommendationService / MarketInsightService 毫秒级回填单平台所有已星标 jobKey -> starredAt
     * （自动融合站内星标与平台原生「我的收藏」，并尊重本地手动取消关注记录）。
     */
    public Map<String, LocalDateTime> loadStarredTimeMap(String platform) {
        String norm = ScoringModels.normalizePlatform(platform);
        Map<String, LocalDateTime> map = new HashMap<>();
        Set<String> dismissed = new HashSet<>();
        if (starredJobMapper != null) {
            List<UserStarredJobEntity> rows = starredJobMapper.selectList(
                    new QueryWrapper<UserStarredJobEntity>()
                            .select("job_key", "origin_type", "created_at")
                            .eq("platform", norm)
            );
            if (rows != null) {
                for (UserStarredJobEntity row : rows) {
                    if (row == null || !isNonBlank(row.getJobKey())) continue;
                    String k = row.getJobKey().trim();
                    if (UserStarredJobEntity.ORIGIN_DISMISSED.equalsIgnoreCase(row.getOriginType())) {
                        dismissed.add(k);
                    } else {
                        map.put(k, row.getCreatedAt());
                    }
                }
            }
        }
        // 轻量融合该平台原生收藏（仅查询 is_platform_favorite=1 或 PLATFORM_FAVORITE 行，绝不加载全表 JD）
        if (adapterRegistry != null) {
            adapterRegistry.find(norm).ifPresent(adapter -> {
                Map<String, LocalDateTime> favTimes = adapter.listPlatformFavoriteTimes();
                if (favTimes == null || favTimes.isEmpty()) return;
                for (Map.Entry<String, LocalDateTime> entry : favTimes.entrySet()) {
                    if (entry.getKey() == null || entry.getKey().isBlank()) continue;
                    String k = entry.getKey().trim();
                    if (!dismissed.contains(k)) {
                        map.putIfAbsent(k, entry.getValue());
                    }
                }
            });
        }
        return map;
    }

    /**
     * 批量加载全站已星标集合，键格式为 "platform|jobKey"（融合站内星标 + 平台原生收藏 - 本地手动取关）。
     */
    public Map<String, UserStarredJobEntity> loadAllStarredByCompositeKey() {
        Map<String, UserStarredJobEntity> map = new HashMap<>();
        Set<String> dismissed = new HashSet<>();
        if (starredJobMapper != null) {
            List<UserStarredJobEntity> rows = starredJobMapper.selectList(null);
            if (rows != null) {
                for (UserStarredJobEntity row : rows) {
                    if (row == null || !isNonBlank(row.getPlatform()) || !isNonBlank(row.getJobKey())) continue;
                    String ck = compositeKey(row.getPlatform(), row.getJobKey());
                    if (UserStarredJobEntity.ORIGIN_DISMISSED.equalsIgnoreCase(row.getOriginType())) {
                        dismissed.add(ck);
                    } else {
                        map.put(ck, row);
                    }
                }
            }
        }
        if (adapterRegistry != null) {
            for (PlatformJobAdapter adapter : adapterRegistry.listAllAdapters()) {
                String p = adapter.platform();
                List<CanonicalJob> jobs = adapter.listAllJobs();
                if (jobs == null) continue;
                for (CanonicalJob job : jobs) {
                    if (job == null || !isNonBlank(job.getJobKey())) continue;
                    if (!CanonicalJob.isPlatformFavorite(job.getIsPlatformFavorite(), job.getSourceType())) continue;
                    String ck = compositeKey(p, job.getJobKey());
                    if (!dismissed.contains(ck) && !map.containsKey(ck)) {
                        map.put(ck, virtualFavoriteStar(p, job));
                    }
                }
            }
        }
        return map;
    }

    public static String compositeKey(String platform, String jobKey) {
        String p = platform == null ? "" : platform.trim().toLowerCase(Locale.ROOT);
        String k = jobKey == null ? "" : jobKey.trim();
        return p + "|" + k;
    }

    public long countStarredJobs() {
        return loadAllStarredByCompositeKey().size();
    }

    /**
     * 现有 6 平台列表与抽屉一键星标 / 取消星标。
     */
    public StarredJobItemDto toggleLocalJobStar(ToggleStarRequest req) {
        if (req == null) throw new IllegalArgumentException("请求参数不能为空");
        String normPlatform = ScoringModels.normalizePlatform(req.getPlatform());
        CanonicalJob job = resolveCanonicalJob(normPlatform, req.getSourceRowId(), req.getJobKey());
        String jobKey = job != null && isNonBlank(job.getJobKey())
                ? job.getJobKey().trim()
                : safeTrim(req.getJobKey());
        if (jobKey.isEmpty()) {
            throw new IllegalArgumentException("未找到对应岗位，无法更新星标关注状态");
        }

        if (!req.isStarred()) {
            unstar(normPlatform, jobKey);
            return null;
        }

        Long requestedTrackId = (req.getTrackId() != null && req.getTrackId() > 0) ? req.getTrackId() : null;
        if (requestedTrackId != null && job != null && job.getId() != null) {
            attachTrackIdToPlatformRow(normPlatform, job.getId(), requestedTrackId);
        }

        UserStarredJobEntity entity = upsertStarRecord(
                normPlatform,
                jobKey,
                job != null ? job.getId() : req.getSourceRowId(),
                job != null ? job.getCompanyName() : null,
                job != null ? job.getJobName() : null,
                job != null ? job.getSalary() : null,
                job != null ? job.getLocation() : null,
                job != null ? job.getJobUrl() : null,
                requestedTrackId,
                UserStarredJobEntity.ORIGIN_PLATFORM_LIST,
                req.getNote()
        );
        return enrichStarItem(entity, job, requestedTrackId);
    }

    /**
     * 更新星标备注（若原为平台原生收藏同步项，写备注时自动落为正式星标记录）。
     */
    public StarredJobItemDto updateNote(String platform, String jobKey, String note) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        String key = safeTrim(jobKey);
        if (key.isEmpty()) throw new IllegalArgumentException("jobKey 不能为空");
        CanonicalJob job = resolveCanonicalJob(normPlatform, null, key);
        UserStarredJobEntity updated = ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::acquireWriteLock,
                () -> {
                    LocalDateTime now = LocalDateTime.now();
                    UserStarredJobEntity existing = findStar(normPlatform, key);
                    if (existing != null) {
                        if (UserStarredJobEntity.ORIGIN_DISMISSED.equalsIgnoreCase(existing.getOriginType())) {
                            existing.setOriginType(UserStarredJobEntity.ORIGIN_PLATFORM_FAVORITE);
                        }
                        existing.setNote(note != null ? note.trim() : null);
                        existing.setUpdatedAt(now);
                        starredJobMapper.updateById(existing);
                        return existing;
                    }
                    if (job != null && CanonicalJob.isPlatformFavorite(job.getIsPlatformFavorite(), job.getSourceType())) {
                        UserStarredJobEntity created = virtualFavoriteStar(normPlatform, job);
                        created.setNote(note != null ? note.trim() : null);
                        created.setCreatedAt(created.getCreatedAt() != null ? created.getCreatedAt() : now);
                        created.setUpdatedAt(now);
                        starredJobMapper.insert(created);
                        return created;
                    }
                    return null;
                }
        );
        if (updated == null) {
            throw new IllegalArgumentException("未找到对应的星标记录");
        }
        return enrichStarItem(updated, job, null);
    }

    /**
     * 取消星标（幂等；若原为平台原生收藏，则在本地记为软隐藏 DISMISSED，不擅自篡改外部招聘网站原收藏）。
     */
    public boolean unstar(String platform, String jobKey) {
        if (starredJobMapper == null) return false;
        String normPlatform = ScoringModels.normalizePlatform(platform);
        String key = safeTrim(jobKey);
        if (key.isEmpty()) return false;
        CanonicalJob localJob = resolveCanonicalJob(normPlatform, null, key);
        boolean isNativeFav = localJob != null
                && CanonicalJob.isPlatformFavorite(localJob.getIsPlatformFavorite(), localJob.getSourceType());
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::acquireWriteLock,
                () -> {
                    if (isNativeFav) {
                        LocalDateTime now = LocalDateTime.now();
                        UserStarredJobEntity existing = findStar(normPlatform, key);
                        if (existing != null) {
                            existing.setOriginType(UserStarredJobEntity.ORIGIN_DISMISSED);
                            existing.setUpdatedAt(now);
                            starredJobMapper.updateById(existing);
                        } else {
                            UserStarredJobEntity dismissedRow = new UserStarredJobEntity();
                            dismissedRow.setPlatform(normPlatform);
                            dismissedRow.setJobKey(key);
                            dismissedRow.setSourceRowId(localJob.getId());
                            dismissedRow.setOriginType(UserStarredJobEntity.ORIGIN_DISMISSED);
                            dismissedRow.setCreatedAt(now);
                            dismissedRow.setUpdatedAt(now);
                            starredJobMapper.insert(dismissedRow);
                        }
                        return true;
                    }
                    return starredJobMapper.delete(new QueryWrapper<UserStarredJobEntity>()
                            .eq("platform", normPlatform)
                            .eq("job_key", key)) > 0;
                }
        );
    }

    /**
     * T-46 核心闭环：将定向寻岗的临时卡片正式落库回对应平台原生表（若本地已有则直接复用），
     * 补算本地 10 维规则分，并按需加入跨平台星标关注。
     */
    public IngestResult ingestCandidate(IngestAndStarRequest req) {
        if (req == null || req.getCandidate() == null) {
            throw new IllegalArgumentException("候选岗位数据不能为空");
        }
        ExploreJobItemDto c = req.getCandidate();
        String normPlatform = ScoringModels.normalizePlatform(c.getPlatform());
        String keyword = safeTrim(req.getSearchKeyword());

        // 1. 先检查本地是否已有同记录（有则绝不覆盖历史 updated_at / 笔记 / 投递态）
        Long requestedTrackId = (req.getTrackId() != null && req.getTrackId() > 0) ? req.getTrackId() : null;
        CanonicalJob existing = resolveCanonicalJob(normPlatform, c.getLocalRowId(), c.getJobKey());
        Long rowId;
        String resolvedJobKey;
        boolean insertedNew = false;

        if (existing != null && existing.getId() != null) {
            rowId = existing.getId();
            resolvedJobKey = isNonBlank(existing.getJobKey()) ? existing.getJobKey().trim() : safeTrim(c.getJobKey());
            if (requestedTrackId != null) {
                attachTrackIdToPlatformRow(normPlatform, rowId, requestedTrackId);
            }
        } else {
            PersistedRef persisted = persistCandidateIntoPlatformTable(normPlatform, c, keyword, requestedTrackId);
            rowId = persisted.rowId();
            resolvedJobKey = persisted.jobKey();
            insertedNew = persisted.insertedNew();
            if (!insertedNew && requestedTrackId != null && rowId != null) {
                attachTrackIdToPlatformRow(normPlatform, rowId, requestedTrackId);
            }
        }

        if (rowId == null) {
            throw new IllegalStateException("收录岗位到本地平台表失败（" + ScoringModels.platformLabel(normPlatform) + "）");
        }

        // 2. 立即补算 0-Key 本地规则分（若新收录或尚未评分）
        if (preScreenScoringService != null && preferenceProfileService != null) {
            try {
                ScoringModels.PreferenceProfileDto activeProfile = preferenceProfileService.getOrCreateActiveProfile();
                preScreenScoringService.rescoreJob(normPlatform, rowId, activeProfile);
            } catch (Exception e) {
                log.warn("收录后补算预筛评分失败 (platform={}, rowId={}): {}", normPlatform, rowId, e.getMessage());
            }
        }

        // 3. 如勾选 star=true，则幂等写入 user_starred_job
        StarredJobItemDto starItem = null;
        if (req.isStar()) {
            CanonicalJob latest = resolveCanonicalJob(normPlatform, rowId, resolvedJobKey);
            UserStarredJobEntity entity = upsertStarRecord(
                    normPlatform,
                    resolvedJobKey,
                    rowId,
                    latest != null ? latest.getCompanyName() : c.getCompanyName(),
                    latest != null ? latest.getJobName() : c.getJobName(),
                    latest != null ? latest.getSalary() : c.getSalary(),
                    latest != null ? latest.getLocation() : c.getLocation(),
                    latest != null ? latest.getJobUrl() : c.getJobUrl(),
                    req.getTrackId(),
                    UserStarredJobEntity.ORIGIN_TARGETED_SEARCH,
                    req.getNote()
            );
            starItem = enrichStarItem(entity, latest, req.getTrackId());
        }

        ScoringModels.RecommendationItemDto rec = null;
        if (bossRecommendationService != null) {
            try {
                rec = bossRecommendationService.getRecommendationById(normPlatform, rowId, req.getTrackId());
            } catch (Exception e) {
                log.debug("收录后读取推荐详情失败 (platform={}, rowId={}): {}", normPlatform, rowId, e.getMessage());
            }
        }

        return new IngestResult(normPlatform, resolvedJobKey, rowId, insertedNew, req.isStar(), starItem, rec);
    }

    /**
     * 跨 6 平台汇总「我关注的岗位」列表（自动融合站内星标与各平台已同步的「我的收藏」）。
     */
    public List<StarredJobItemDto> listStarredJobs(String platformFilter, Long trackId, String keyword, String sortBy) {
        boolean hasPlatformFilter = isNonBlank(platformFilter) && !"all".equalsIgnoreCase(platformFilter.trim());
        String normFilter = hasPlatformFilter ? ScoringModels.normalizePlatform(platformFilter) : null;

        List<UserStarredJobEntity> dbRows = List.of();
        if (starredJobMapper != null) {
            QueryWrapper<UserStarredJobEntity> qw = new QueryWrapper<UserStarredJobEntity>()
                    .orderByDesc("created_at");
            if (normFilter != null) {
                qw.eq("platform", normFilter);
            }
            List<UserStarredJobEntity> loaded = starredJobMapper.selectList(qw);
            if (loaded != null) dbRows = loaded;
        }

        Set<String> dismissedKeys = new HashSet<>();
        Map<String, UserStarredJobEntity> activeRowByCk = new LinkedHashMap<>();
        for (UserStarredJobEntity row : dbRows) {
            if (row == null || !isNonBlank(row.getPlatform()) || !isNonBlank(row.getJobKey())) continue;
            String ck = compositeKey(row.getPlatform(), row.getJobKey());
            if (UserStarredJobEntity.ORIGIN_DISMISSED.equalsIgnoreCase(row.getOriginType())) {
                dismissedKeys.add(ck);
            } else {
                activeRowByCk.putIfAbsent(ck, row);
            }
        }

        List<String> targetPlatforms = normFilter != null ? List.of(normFilter) : ScoringModels.ALL_PLATFORMS;
        Map<String, Map<String, CanonicalJob>> jobsByPlatformKey = new HashMap<>();
        Map<String, Map<Long, CanonicalJob>> jobsByPlatformId = new HashMap<>();
        Set<String> neededPlatforms = new LinkedHashSet<>();

        if (adapterRegistry != null) {
            for (String p : targetPlatforms) {
                adapterRegistry.find(p).ifPresent(adapter -> {
                    List<CanonicalJob> all = adapter.listAllJobs();
                    Map<String, CanonicalJob> byKey = new HashMap<>(all.size() * 2);
                    Map<Long, CanonicalJob> byId = new HashMap<>(all.size() * 2);
                    for (CanonicalJob j : all) {
                        if (j == null) continue;
                        if (isNonBlank(j.getJobKey())) {
                            String k = j.getJobKey().trim();
                            byKey.putIfAbsent(k, j);
                            // 自动将平台原生收藏（is_platform_favorite=1）汇入「我关注的岗位」
                            if (CanonicalJob.isPlatformFavorite(j.getIsPlatformFavorite(), j.getSourceType())) {
                                String ck = compositeKey(p, k);
                                if (!dismissedKeys.contains(ck) && !activeRowByCk.containsKey(ck)) {
                                    activeRowByCk.put(ck, virtualFavoriteStar(p, j));
                                }
                            }
                        }
                        if (j.getId() != null) byId.putIfAbsent(j.getId(), j);
                    }
                    jobsByPlatformKey.put(p, byKey);
                    jobsByPlatformId.put(p, byId);
                    if (!byKey.isEmpty()) neededPlatforms.add(p);
                });
            }
        }
        if (activeRowByCk.isEmpty()) return Collections.emptyList();
        for (UserStarredJobEntity r : activeRowByCk.values()) {
            if (isNonBlank(r.getPlatform())) neededPlatforms.add(r.getPlatform().trim().toLowerCase(Locale.ROOT));
        }
        List<UserStarredJobEntity> rows = new ArrayList<>(activeRowByCk.values());

        // 批量加载最新评分快照（按岗位 + 求职方向分层索引，避免同一卡片混拼不同方向的规则分与 AI 分）
        Long explicitTrackId = (trackId != null && trackId > 0) ? trackId : null;
        Map<String, Map<Long, JobEvaluationEntity>> preScreenByJobTrack = new HashMap<>();
        Map<String, Map<Long, JobEvaluationEntity>> aiDeepByJobTrack = new HashMap<>();
        if (evaluationMapper != null && !neededPlatforms.isEmpty()) {
            QueryWrapper<JobEvaluationEntity> eq = new QueryWrapper<JobEvaluationEntity>()
                    .in("platform", neededPlatforms);
            if (explicitTrackId != null) {
                eq.eq("track_id", explicitTrackId);
            }
            List<JobEvaluationEntity> evals = evaluationMapper.selectList(eq);
            if (evals != null) {
                for (JobEvaluationEntity ev : evals) {
                    if (ev == null || !isNonBlank(ev.getPlatform()) || !isNonBlank(ev.getJobKey())) continue;
                    String ck = compositeKey(ev.getPlatform(), ev.getJobKey());
                    long tid = normalizeEvalTrackId(ev.getTrackId());
                    if (ScoringModels.STAGE_AI_DEEP.equalsIgnoreCase(ev.getEvalStage())) {
                        aiDeepByJobTrack.computeIfAbsent(ck, ignored -> new HashMap<>())
                                .merge(tid, ev, StarredJobService::pickHigherScore);
                    } else if (ScoringModels.STAGE_PRE_SCREEN.equalsIgnoreCase(ev.getEvalStage())) {
                        preScreenByJobTrack.computeIfAbsent(ck, ignored -> new HashMap<>())
                                .merge(tid, ev, StarredJobService::pickHigherScore);
                    }
                }
            }
        }

        // 批量加载近 30 天跨平台复扫异动与原链失效/回退态（按实际命中的平台一次查询，避免 N+1）
        Map<String, Map<String, List<ScoringModels.JobChangeItemDto>>> changesByPlatform = new HashMap<>();
        if (jobChangeLogService != null && !neededPlatforms.isEmpty()) {
            for (String p : neededPlatforms) {
                changesByPlatform.put(p, jobChangeLogService.loadRecentChangesByJobKey(p, 30));
            }
        }
        Map<String, Map<Long, com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView>> linkStatusByPlatform = new HashMap<>();
        javax.sql.DataSource ds = resolveDataSource();
        if (ds != null && !neededPlatforms.isEmpty()) {
            for (String p : neededPlatforms) {
                if (ScoringModels.PLATFORM_SOE.equals(p)) continue;
                linkStatusByPlatform.put(p, com.zeqi.application.scoring.platform.SqlPlatformTableHelper.loadJobLinkStatusMap(ds, p));
            }
        }

        String kw = keyword != null ? keyword.trim().toLowerCase(Locale.ROOT) : "";
        List<StarredJobItemDto> out = new ArrayList<>(rows.size());
        for (UserStarredJobEntity row : rows) {
            if (row == null) continue;
            String p = ScoringModels.normalizePlatform(row.getPlatform());
            CanonicalJob job = null;
            Map<String, CanonicalJob> byKey = jobsByPlatformKey.get(p);
            if (byKey != null && isNonBlank(row.getJobKey())) {
                job = byKey.get(row.getJobKey().trim());
            }
            if (job == null && row.getSourceRowId() != null) {
                Map<Long, CanonicalJob> byId = jobsByPlatformId.get(p);
                if (byId != null) job = byId.get(row.getSourceRowId());
            }
            String ck = compositeKey(p, row.getJobKey());
            ResolvedTrackScores resolved = resolveConsistentTrackScores(
                    row, job, explicitTrackId, preScreenByJobTrack.get(ck), aiDeepByJobTrack.get(ck));
            String resolvedKey = job != null && isNonBlank(job.getJobKey()) ? job.getJobKey().trim() : safeTrim(row.getJobKey());
            List<ScoringModels.JobChangeItemDto> itemChanges = changesByPlatform
                    .getOrDefault(p, Collections.emptyMap())
                    .getOrDefault(resolvedKey, Collections.emptyList());
            Long rowIdForLink = job != null && job.getId() != null ? job.getId() : row.getSourceRowId();
            var linkView = rowIdForLink != null
                    ? linkStatusByPlatform.getOrDefault(p, Map.of()).getOrDefault(
                            rowIdForLink, com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView.NONE)
                    : com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView.NONE;
            StarredJobItemDto dto = buildStarItem(row, job, resolved.preScreen(), resolved.aiDeep(), resolved.trackId(), itemChanges, linkView);
            if (!kw.isEmpty() && !matchesKeyword(dto, kw)) {
                continue;
            }
            out.add(dto);
        }

        if ("changes".equalsIgnoreCase(sortBy)) {
            out.sort(Comparator
                    .comparing((StarredJobItemDto i) -> !i.isHasRecentChanges())
                    .thenComparing(StarredJobService::latestChangeTime, Comparator.nullsLast(Comparator.reverseOrder()))
                    .thenComparing(StarredJobItemDto::getStarredAt, Comparator.nullsLast(Comparator.reverseOrder())));
        } else if ("score".equalsIgnoreCase(sortBy)) {
            out.sort(Comparator
                    .comparing((StarredJobItemDto i) -> i.getScore() != null ? i.getScore() : -1.0).reversed()
                    .thenComparing(StarredJobItemDto::getStarredAt, Comparator.nullsLast(Comparator.reverseOrder())));
        } else if ("salary".equalsIgnoreCase(sortBy)) {
            out.sort(Comparator
                    .comparing((StarredJobItemDto i) -> i.getParsedSalaryMedianK() != null ? i.getParsedSalaryMedianK() : -1.0).reversed()
                    .thenComparing(StarredJobItemDto::getStarredAt, Comparator.nullsLast(Comparator.reverseOrder())));
        } else {
            out.sort(Comparator.comparing(StarredJobItemDto::getStarredAt, Comparator.nullsLast(Comparator.reverseOrder())));
        }
        return out;
    }

    private record PersistedRef(Long rowId, String jobKey, boolean insertedNew) {}

    private PersistedRef persistCandidateIntoPlatformTable(
            String platform,
            ExploreJobItemDto c,
            String searchKeyword,
            Long requestedTrackId
    ) {
        LocalDateTime now = LocalDateTime.now();
        String labelsJson = writeLabelsJson(c.getJobLabels());
        String initialTrackIdsJson = (requestedTrackId != null && requestedTrackId > 0)
                ? JobTrackService.mergeTrackIdsJson(null, requestedTrackId)
                : null;
        switch (platform) {
            case ScoringModels.PLATFORM_BOSS -> {
                if (bossService == null) throw new IllegalStateException("BossService 未就绪");
                String eid = isNonBlank(c.getEncryptId()) ? c.getEncryptId().trim() : extractBossEncryptId(c);
                if (!isNonBlank(eid)) {
                    throw new IllegalArgumentException("Boss 岗位缺少稳定标识（encryptId），无法收录");
                }
                String uid = isNonBlank(c.getEncryptUserId()) ? c.getEncryptUserId().trim() : null;
                BossJobDataEntity existing = findExistingBoss(eid, uid);
                if (existing != null && existing.getId() != null) {
                    return new PersistedRef(existing.getId(), BossService.buildBossJobKey(existing), false);
                }
                BossJobDataEntity entity = new BossJobDataEntity();
                entity.setEncryptId(eid);
                entity.setEncryptUserId(uid);
                entity.setCompanyName(c.getCompanyName());
                entity.setJobName(c.getJobName());
                entity.setSalary(c.getSalary());
                entity.setLocation(c.getLocation());
                entity.setBusinessDistrict(c.getDistrict());
                entity.setExperience(c.getExperience());
                entity.setDegree(resolveSourceDegreeForPersist(c));
                entity.setIndustry(c.getIndustry());
                entity.setCompanyScale(c.getCompanyScale());
                entity.setFinancingStage(c.getFinancingStage());
                entity.setCompanyAddress(c.getCompanyAddress());
                entity.setHrName(c.getHrName());
                entity.setHrPosition(c.getHrPosition());
                entity.setHrActiveStatus(c.getHrActiveStatus());
                entity.setJobDescription(c.getJobDescription());
                entity.setJobLabels(labelsJson);
                entity.setJobUrl(isNonBlank(c.getJobUrl()) ? c.getJobUrl().trim()
                        : ("https://www.zhipin.com/job_detail/" + eid + ".html"));
                entity.setLongitude(c.getLongitude());
                entity.setLatitude(c.getLatitude());
                entity.setDeliveryStatus("未投递");
                entity.setObservationStatus(BossService.OBS_ACTIVE);
                entity.setSourceType(CanonicalJob.SOURCE_TARGETED_SEARCH);
                entity.setSearchKeywords(isNonBlank(searchKeyword) ? searchKeyword : null);
                entity.setTrackIdsJson(initialTrackIdsJson);
                entity.setFirstSeenAt(now);
                entity.setLastSeenAt(now);
                entity.setSeenCount(1);
                boolean ok = bossService.insertBossJob(entity);
                if (ok && entity.getId() != null) {
                    return new PersistedRef(entity.getId(), BossService.buildBossJobKey(entity), true);
                }
                BossJobDataEntity reloaded = findExistingBoss(eid, uid);
                if (reloaded != null && reloaded.getId() != null) {
                    return new PersistedRef(reloaded.getId(), BossService.buildBossJobKey(reloaded), false);
                }
                throw new IllegalStateException("Boss 岗位落库失败");
            }
            case ScoringModels.PLATFORM_ZHILIAN -> {
                if (zhilianService == null) throw new IllegalStateException("ZhilianService 未就绪");
                String jobId = isNonBlank(c.getExternalJobId()) ? c.getExternalJobId().trim() : safeTrim(c.getJobKey());
                if (!isNonBlank(jobId)) throw new IllegalArgumentException("智联岗位缺少编号，无法收录");
                ZhilianJobDataEntity existing = zhilianService.findByJobId(jobId);
                if (existing != null && existing.getId() != null) {
                    return new PersistedRef(existing.getId(), ZhilianPlatformJobAdapter.buildZhilianJobKey(existing), false);
                }
                ZhilianJobDataEntity e = new ZhilianJobDataEntity();
                e.setJobId(jobId);
                e.setJobTitle(c.getJobName());
                e.setCompanyName(c.getCompanyName());
                e.setSalary(c.getSalary());
                e.setLocation(c.getLocation());
                e.setBusinessDistrict(c.getDistrict());
                e.setExperience(c.getExperience());
                e.setDegree(resolveSourceDegreeForPersist(c));
                e.setIndustry(c.getIndustry());
                e.setCompanyScale(c.getCompanyScale());
                e.setFinancingStage(c.getFinancingStage());
                e.setCompanyAddress(c.getCompanyAddress());
                e.setHrName(c.getHrName());
                e.setHrTitle(c.getHrPosition());
                e.setHrActiveStatus(c.getHrActiveStatus());
                e.setJobDescription(c.getJobDescription());
                e.setJdComplete(c.isHasFullJd() ? 1 : 0);
                e.setJobLabels(labelsJson);
                String validZhilianUrl = ZhilianJobKey.extractDetailNumberFromUrl(c.getJobUrl()) != null
                        ? c.getJobUrl().trim() : null;
                e.setJobLink(validZhilianUrl != null ? validZhilianUrl : ZhilianJobKey.canonicalDetailUrl(jobId));
                e.setLongitude(c.getLongitude());
                e.setLatitude(c.getLatitude());
                e.setDeliveryStatus("未投递");
                e.setSourceType(CanonicalJob.SOURCE_TARGETED_SEARCH);
                e.setTrackIdsJson(initialTrackIdsJson);
                ZhilianService.UpsertObservationResult res = zhilianService.upsertObservedJob(e, searchKeyword, false);
                ZhilianJobDataEntity saved = res != null && res.entity() != null ? res.entity() : zhilianService.findByJobId(jobId);
                if (saved != null && saved.getId() != null) {
                    return new PersistedRef(saved.getId(), ZhilianPlatformJobAdapter.buildZhilianJobKey(saved), res != null && res.isNew());
                }
                throw new IllegalStateException("智联岗位落库失败");
            }
            case ScoringModels.PLATFORM_LIEPIN -> {
                if (liepinService == null) throw new IllegalStateException("LiepinService 未就绪");
                Long jobId = parseNumericJobId(c.getExternalJobId(), c.getJobKey());
                if (jobId == null) throw new IllegalArgumentException("猎聘岗位缺少数字编号，无法收录");
                LiepinEntity existing = adapterRegistry != null
                        ? null : null;
                CanonicalJob canon = adapterRegistry != null ? adapterRegistry.getRequired(platform).getJobById(jobId) : null;
                if (canon != null && canon.getId() != null) {
                    return new PersistedRef(canon.getId(), canon.getJobKey(), false);
                }
                LiepinEntity e = new LiepinEntity();
                e.setJobId(jobId);
                e.setJobTitle(c.getJobName());
                e.setCompName(c.getCompanyName());
                e.setJobSalaryText(c.getSalary());
                e.setJobArea(c.getLocation());
                e.setBusinessDistrict(c.getDistrict());
                e.setJobExpReq(c.getExperience());
                e.setJobEduReq(resolveSourceDegreeForPersist(c));
                e.setCompIndustry(c.getIndustry());
                e.setCompScale(c.getCompanyScale());
                e.setFinancingStage(c.getFinancingStage());
                e.setCompanyAddress(c.getCompanyAddress());
                e.setHrName(c.getHrName());
                e.setHrTitle(c.getHrPosition());
                e.setHrActiveStatus(c.getHrActiveStatus());
                e.setJobDescription(c.getJobDescription());
                e.setJobLabels(labelsJson);
                e.setJobLink(c.getJobUrl());
                e.setDelivered(0);
                e.setDeliveryStatus("未投递");
                e.setSourceType(CanonicalJob.SOURCE_TARGETED_SEARCH);
                e.setTrackIdsJson(initialTrackIdsJson);
                LiepinService.UpsertObservationResult res = liepinService.upsertObservedJob(e, searchKeyword, false);
                LiepinEntity saved = res != null && res.entity() != null ? res.entity() : e;
                return new PersistedRef(saved.getJobId(), LiepinPlatformJobAdapter.buildLiepinJobKey(saved), res != null && res.isNew());
            }
            case ScoringModels.PLATFORM_JOB51 -> {
                if (job51Service == null) throw new IllegalStateException("Job51Service 未就绪");
                Long jobId = parseNumericJobId(c.getExternalJobId(), c.getJobKey());
                if (jobId == null) throw new IllegalArgumentException("51job 岗位缺少数字编号，无法收录");
                CanonicalJob canon = adapterRegistry != null ? adapterRegistry.getRequired(platform).getJobById(jobId) : null;
                if (canon != null && canon.getId() != null) {
                    return new PersistedRef(canon.getId(), canon.getJobKey(), false);
                }
                Job51Entity e = new Job51Entity();
                e.setJobId(jobId);
                e.setJobTitle(c.getJobName());
                e.setCompName(c.getCompanyName());
                e.setJobSalaryText(c.getSalary());
                e.setJobArea(c.getLocation());
                e.setBusinessDistrict(c.getDistrict());
                e.setJobExpReq(c.getExperience());
                e.setJobEduReq(resolveSourceDegreeForPersist(c));
                e.setCompIndustry(c.getIndustry());
                e.setCompScale(c.getCompanyScale());
                e.setFinancingStage(c.getFinancingStage());
                e.setCompanyAddress(c.getCompanyAddress());
                e.setHrName(c.getHrName());
                e.setHrTitle(c.getHrPosition());
                e.setHrActiveStatus(c.getHrActiveStatus());
                e.setJobDescription(c.getJobDescription());
                e.setJobLabels(labelsJson);
                e.setJobLink(c.getJobUrl());
                e.setLongitude(c.getLongitude());
                e.setLatitude(c.getLatitude());
                e.setDelivered(0);
                e.setDeliveryStatus("未投递");
                e.setSourceType(CanonicalJob.SOURCE_TARGETED_SEARCH);
                e.setTrackIdsJson(initialTrackIdsJson);
                Job51Service.UpsertObservationResult res = job51Service.upsertObservedJob(e, searchKeyword, false);
                Job51Entity saved = res != null && res.entity() != null ? res.entity() : e;
                return new PersistedRef(saved.getJobId(), Job51PlatformJobAdapter.buildJob51JobKey(saved), res != null && res.isNew());
            }
            case ScoringModels.PLATFORM_WPIN -> {
                if (wpinService == null) throw new IllegalStateException("WpinService 未就绪");
                String extId = isNonBlank(c.getExternalJobId()) ? c.getExternalJobId().trim()
                        : safeTrim(c.getJobKey()).replaceFirst("^wpin:", "");
                if (!isNonBlank(extId)) throw new IllegalArgumentException("外聘网岗位缺少编号，无法收录");
                WpinJobEntity existing = wpinService.findByExternalJobId(extId);
                if (existing != null && existing.getId() != null) {
                    return new PersistedRef(existing.getId(), existing.getJobKey(), false);
                }
                WpinJobEntity e = new WpinJobEntity();
                e.setExternalJobId(extId);
                e.setJobKey("wpin:" + extId);
                e.setJobName(c.getJobName());
                e.setCompanyName(c.getCompanyName());
                e.setSalary(c.getSalary());
                e.setLocation(c.getLocation());
                e.setCountryRegion(c.getLocation());
                e.setExperience(c.getExperience());
                e.setDegree(resolveSourceDegreeForPersist(c));
                e.setIndustry(c.getIndustry());
                e.setCompanyScale(c.getCompanyScale());
                e.setCompanyAddress(c.getCompanyAddress());
                e.setJobDescription(c.getJobDescription());
                e.setJobLabels(labelsJson);
                e.setSourceUrl(c.getJobUrl());
                e.setDeliveryStatus("未投递");
                e.setSourceType(CanonicalJob.SOURCE_TARGETED_SEARCH);
                boolean hasJd = isNonBlank(c.getJobDescription()) && c.getJobDescription().trim().length() >= 40;
                List<Long> wpinTrackIds = (requestedTrackId != null && requestedTrackId > 0)
                        ? List.of(requestedTrackId) : Collections.emptyList();
                WpinService.UpsertOutcome outcome = wpinService.upsertJob(e, hasJd, wpinTrackIds, searchKeyword);
                if (outcome != null && outcome.entity() != null && outcome.entity().getId() != null) {
                    return new PersistedRef(outcome.entity().getId(), outcome.entity().getJobKey(), outcome.insertedNew());
                }
                throw new IllegalStateException("外聘网岗位落库失败");
            }
            case ScoringModels.PLATFORM_GXRC -> {
                if (gxrcService == null) throw new IllegalStateException("GxrcService 未就绪");
                String rawId = isNonBlank(c.getJobKey()) ? c.getJobKey().trim()
                        : (isNonBlank(c.getExternalJobId()) ? c.getExternalJobId().trim() : safeTrim(c.getJobUrl()));
                String guidHex = com.zeqi.application.gxrc.GxrcJobKey.extractGuidHex(rawId);
                if (guidHex == null && isNonBlank(c.getJobUrl())) {
                    guidHex = com.zeqi.application.gxrc.GxrcJobKey.extractGuidFromDetailUrl(c.getJobUrl());
                }
                if (guidHex == null) throw new IllegalArgumentException("广西人才网岗位缺少合法 GUID，无法收录");
                com.zeqi.application.gxrc.entity.GxrcJobEntity existing = gxrcService.findByExternalJobId(guidHex);
                if (existing != null && existing.getId() != null) {
                    return new PersistedRef(existing.getId(), existing.getJobKey(), false);
                }
                com.zeqi.application.gxrc.entity.GxrcJobEntity e = new com.zeqi.application.gxrc.entity.GxrcJobEntity();
                e.setExternalJobId(guidHex);
                e.setJobKey(com.zeqi.application.gxrc.GxrcJobKey.PREFIX + guidHex);
                e.setJobName(c.getJobName());
                e.setCompanyName(c.getCompanyName());
                e.setSalary(c.getSalary());
                e.setLocation(c.getLocation());
                e.setExperience(c.getExperience());
                e.setDegree(resolveSourceDegreeForPersist(c));
                e.setIndustry(c.getIndustry());
                e.setCompanyScale(c.getCompanyScale());
                e.setCompanyAddress(c.getCompanyAddress());
                e.setJobDescription(c.getJobDescription());
                e.setJdComplete(c.isHasFullJd() ? 1 : 0);
                e.setJobLabels(labelsJson);
                e.setSourceUrl(com.zeqi.application.gxrc.GxrcJobKey.canonicalDetailUrl(guidHex));
                e.setDeliveryStatus("未投递");
                e.setSourceType(CanonicalJob.SOURCE_TARGETED_SEARCH);
                boolean hasJd = c.isHasFullJd() && isNonBlank(c.getJobDescription());
                List<Long> gxrcTrackIds = (requestedTrackId != null && requestedTrackId > 0)
                        ? List.of(requestedTrackId) : Collections.emptyList();
                var outcome = gxrcService.upsertJob(e, hasJd, gxrcTrackIds, searchKeyword);
                if (outcome != null && outcome.entity() != null && outcome.entity().getId() != null) {
                    return new PersistedRef(outcome.entity().getId(), outcome.entity().getJobKey(), outcome.insertedNew());
                }
                throw new IllegalStateException("广西人才网岗位落库失败");
            }
            case ScoringModels.PLATFORM_SOE -> {
                if (soeJobMapper == null) throw new IllegalStateException("SoeJobMapper 未就绪");
                String jobKey = isNonBlank(c.getJobKey()) ? c.getJobKey().trim() : safeTrim(c.getExternalJobId());
                if (!isNonBlank(jobKey)) throw new IllegalArgumentException("央国企岗位缺少标识，无法收录");
                SoeJobEntity existing = soeJobMapper.selectOne(new QueryWrapper<SoeJobEntity>()
                        .eq("job_key", jobKey).last("LIMIT 1"));
                if (existing != null && existing.getId() != null) {
                    return new PersistedRef(existing.getId(), existing.getJobKey(), false);
                }
                SoeJobEntity e = new SoeJobEntity();
                e.setJobKey(jobKey);
                e.setSourceId(jobKey.startsWith("ncss:") ? "ncss_24365" : "iguopin_cujiuye");
                e.setSourceEngine(jobKey.startsWith("ncss:") ? "NCSS_24365" : "IGUOPIN");
                e.setSourceSubPlatform(jobKey.startsWith("ncss:") ? "24365 国家大学生就业服务平台" : "国聘网 · 央国企专场");
                String entryType = isNonBlank(c.getEntryType()) ? c.getEntryType().trim() : SoeModels.ENTRY_JOB;
                e.setEntryType(entryType);
                e.setCompanyName(c.getCompanyName());
                e.setJobName(c.getJobName());
                e.setSalary(c.getSalary());
                e.setLocation(c.getLocation());
                e.setExperience(c.getExperience());
                e.setDegree(resolveSourceDegreeForPersist(c));
                e.setIndustry(c.getIndustry());
                e.setCompanyScale(c.getCompanyScale());
                e.setCompanyAddress(c.getCompanyAddress());
                e.setJobDescription(c.getJobDescription());
                e.setJobLabels(labelsJson);
                List<String> riskFlags = SoeRiskTagDetector.detect(
                        c.getJobName(), c.getJobDescription(),
                        c.getJobLabels() != null ? String.join(" ", c.getJobLabels()) : null);
                e.setRiskFlagsJson(!riskFlags.isEmpty() ? SoeService.toJson(riskFlags) : "[]");
                e.setJobUrl(c.getJobUrl());
                e.setPublishedAt(c.getPublishedAt());
                e.setDeadlineAt(c.getDeadlineAt());
                e.setDeliveryStatus("未投递");
                e.setObservationStatus(BossService.OBS_ACTIVE);
                e.setSourceType(CanonicalJob.SOURCE_TARGETED_SEARCH);
                e.setSearchKeywords(isNonBlank(searchKeyword) ? searchKeyword : null);
                e.setTrackIdsJson(initialTrackIdsJson);
                e.setFirstSeenAt(now);
                e.setLastSeenAt(now);
                e.setSeenCount(1);
                e.setUserIgnored(0);
                e.setUserArchived(0);
                e.setIsBaseline(0);
                e.setCreatedAt(now);
                e.setUpdatedAt(now);
                soeJobMapper.insert(e);
                return new PersistedRef(e.getId(), e.getJobKey(), true);
            }
            default -> throw new IllegalArgumentException("暂不支持收录该平台的临时卡片: " + platform);
        }
    }

    private static String effectiveStarredDisplayDegree(CanonicalJob job) {
        if (job == null) return null;
        String jdForDegree = Boolean.FALSE.equals(job.getJdComplete()) ? null : job.getJobDescription();
        String eff = PreScreenScoringService.resolveEffectiveDegree(
                job.getDegree(), job.getJobName(), jdForDegree, job.getEntryType());
        return eff.isBlank() ? null : eff;
    }

    private static String resolveSourceDegreeForPersist(ExploreJobItemDto c) {
        if (c == null) return null;
        if (c.getRawDegree() != null) {
            String raw = c.getRawDegree().trim();
            return raw.isEmpty() ? null : raw;
        }
        return c.getDegree();
    }

    private void attachTrackIdToPlatformRow(String normPlatform, Long rowId, Long trackId) {
        if (rowId == null || trackId == null || trackId <= 0) return;
        try {
            if (adapterRegistry != null) {
                Optional<PlatformJobAdapter> opt = adapterRegistry.find(normPlatform);
                if (opt.isPresent()) {
                    opt.get().attachTrackId(rowId, trackId);
                    return;
                }
            }
            if (ScoringModels.PLATFORM_BOSS.equals(normPlatform) && bossService != null) {
                bossService.attachTrackId(rowId, trackId);
            }
        } catch (Exception e) {
            log.debug("附加岗位方向归属失败 (platform={}, rowId={}, trackId={}): {}", normPlatform, rowId, trackId, e.getMessage());
        }
    }

    BossJobDataEntity findExistingBoss(String encryptId, String encryptUserId) {
        if (bossService == null) return null;
        List<BossJobDataEntity> all = bossService.listAllBossJobs();
        if (all == null) return null;
        BossJobDataEntity fallback = null;
        for (BossJobDataEntity row : all) {
            if (row == null || !encryptId.equals(row.getEncryptId())) continue;
            if (isNonBlank(encryptUserId) && encryptUserId.equals(row.getEncryptUserId())) {
                return row;
            }
            // 仅当新卡片或本地记录任一方缺少招聘者标识时才允许回退匹配；
            // 同岗位不同招聘者（双方 encryptUserId 均非空且不同）绝不误复用。
            if (fallback == null && (!isNonBlank(encryptUserId) || !isNonBlank(row.getEncryptUserId()))) {
                fallback = row;
            }
        }
        return fallback;
    }

    private UserStarredJobEntity upsertStarRecord(
            String platform,
            String jobKey,
            Long sourceRowId,
            String companyName,
            String jobName,
            String salary,
            String location,
            String jobUrl,
            Long trackId,
            String originType,
            String note
    ) {
        return ScoringWriteLock.executeInWriteTransaction(
                transactionManager,
                this::acquireWriteLock,
                () -> {
                    LocalDateTime now = LocalDateTime.now();
                    UserStarredJobEntity existing = findStar(platform, jobKey);
                    if (existing != null) {
                        if (UserStarredJobEntity.ORIGIN_DISMISSED.equalsIgnoreCase(existing.getOriginType())) {
                            existing.setOriginType(isNonBlank(originType) ? originType : UserStarredJobEntity.ORIGIN_PLATFORM_LIST);
                            existing.setCreatedAt(now);
                        }
                        if (sourceRowId != null && existing.getSourceRowId() == null) existing.setSourceRowId(sourceRowId);
                        if (isNonBlank(companyName)) existing.setCompanyName(companyName.trim());
                        if (isNonBlank(jobName)) existing.setJobName(jobName.trim());
                        if (isNonBlank(salary)) existing.setSalary(salary.trim());
                        if (isNonBlank(location)) existing.setLocation(location.trim());
                        if (isNonBlank(jobUrl)) existing.setJobUrl(jobUrl.trim());
                        if (trackId != null && trackId > 0) existing.setTrackId(trackId);
                        if (note != null) existing.setNote(note.trim());
                        existing.setUpdatedAt(now);
                        starredJobMapper.updateById(existing);
                        return existing;
                    }
                    UserStarredJobEntity entity = new UserStarredJobEntity();
                    entity.setPlatform(platform);
                    entity.setJobKey(jobKey);
                    entity.setSourceRowId(sourceRowId);
                    entity.setCompanyName(safeTrimOrNull(companyName));
                    entity.setJobName(safeTrimOrNull(jobName));
                    entity.setSalary(safeTrimOrNull(salary));
                    entity.setLocation(safeTrimOrNull(location));
                    entity.setJobUrl(safeTrimOrNull(jobUrl));
                    entity.setTrackId(trackId != null && trackId > 0 ? trackId : null);
                    entity.setOriginType(isNonBlank(originType) ? originType : UserStarredJobEntity.ORIGIN_PLATFORM_LIST);
                    entity.setNote(safeTrimOrNull(note));
                    entity.setCreatedAt(now);
                    entity.setUpdatedAt(now);
                    starredJobMapper.insert(entity);
                    return entity;
                }
        );
    }

    private static UserStarredJobEntity virtualFavoriteStar(String platform, CanonicalJob job) {
        UserStarredJobEntity e = new UserStarredJobEntity();
        e.setPlatform(platform);
        e.setJobKey(job.getJobKey().trim());
        e.setSourceRowId(job.getId());
        e.setCompanyName(job.getCompanyName());
        e.setJobName(job.getJobName());
        e.setSalary(job.getSalary());
        e.setLocation(job.getLocation());
        e.setJobUrl(job.getJobUrl());
        e.setOriginType(UserStarredJobEntity.ORIGIN_PLATFORM_FAVORITE);
        LocalDateTime ts = job.getFirstSeenAt() != null ? job.getFirstSeenAt()
                : (job.getCreatedAt() != null ? job.getCreatedAt() : job.getLastSeenAt());
        e.setCreatedAt(ts);
        e.setUpdatedAt(ts);
        return e;
    }

    private void acquireWriteLock() {
        starredJobMapper.update(null, new UpdateWrapper<UserStarredJobEntity>().setSql("id = id").apply("1 = 0"));
    }

    private UserStarredJobEntity findStar(String platform, String jobKey) {
        return starredJobMapper.selectOne(new QueryWrapper<UserStarredJobEntity>()
                .eq("platform", platform)
                .eq("job_key", jobKey)
                .last("LIMIT 1"));
    }

    private CanonicalJob resolveCanonicalJob(String platform, Long rowId, String jobKey) {
        if (adapterRegistry == null) return null;
        Optional<PlatformJobAdapter> opt = adapterRegistry.find(platform);
        if (opt.isEmpty()) return null;
        PlatformJobAdapter adapter = opt.get();
        if (rowId != null && rowId > 0) {
            CanonicalJob byId = adapter.getJobById(rowId);
            if (byId != null) return byId;
        }
        if (isNonBlank(jobKey)) {
            return adapter.getJobByKey(jobKey.trim());
        }
        return null;
    }

    private record ResolvedTrackScores(Long trackId, JobEvaluationEntity preScreen, JobEvaluationEntity aiDeep) {}

    private StarredJobItemDto enrichStarItem(UserStarredJobEntity row, CanonicalJob job, Long trackId) {
        Long explicitTrackId = (trackId != null && trackId > 0) ? trackId : null;
        Map<Long, JobEvaluationEntity> preByTrack = new HashMap<>();
        Map<Long, JobEvaluationEntity> aiByTrack = new HashMap<>();
        if (evaluationMapper != null && row != null && isNonBlank(row.getJobKey())) {
            QueryWrapper<JobEvaluationEntity> qw = new QueryWrapper<JobEvaluationEntity>()
                    .eq("platform", row.getPlatform())
                    .eq("job_key", row.getJobKey());
            if (explicitTrackId != null) {
                qw.eq("track_id", explicitTrackId);
            }
            List<JobEvaluationEntity> evals = evaluationMapper.selectList(qw);
            if (evals != null) {
                for (JobEvaluationEntity ev : evals) {
                    if (ev == null) continue;
                    long tid = normalizeEvalTrackId(ev.getTrackId());
                    if (ScoringModels.STAGE_AI_DEEP.equalsIgnoreCase(ev.getEvalStage())) {
                        aiByTrack.merge(tid, ev, StarredJobService::pickHigherScore);
                    } else if (ScoringModels.STAGE_PRE_SCREEN.equalsIgnoreCase(ev.getEvalStage())) {
                        preByTrack.merge(tid, ev, StarredJobService::pickHigherScore);
                    }
                }
            }
        }
        ResolvedTrackScores resolved = resolveConsistentTrackScores(row, job, explicitTrackId, preByTrack, aiByTrack);
        List<ScoringModels.JobChangeItemDto> itemChanges = Collections.emptyList();
        if (jobChangeLogService != null && row != null && isNonBlank(row.getPlatform()) && isNonBlank(row.getJobKey())) {
            itemChanges = jobChangeLogService.loadRecentChangesForJob(
                    ScoringModels.normalizePlatform(row.getPlatform()), row.getJobKey().trim(), 30);
        }
        Long rowIdForLink = job != null && job.getId() != null ? job.getId() : (row != null ? row.getSourceRowId() : null);
        var linkView = (row != null && rowIdForLink != null && !ScoringModels.PLATFORM_SOE.equals(ScoringModels.normalizePlatform(row.getPlatform())))
                ? com.zeqi.application.scoring.platform.SqlPlatformTableHelper.loadJobLinkStatusForJob(
                        resolveDataSource(), row.getPlatform(), rowIdForLink)
                : com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView.NONE;
        return buildStarItem(row, job, resolved.preScreen(), resolved.aiDeep(), resolved.trackId(), itemChanges, linkView);
    }

    private ResolvedTrackScores resolveConsistentTrackScores(
            UserStarredJobEntity row,
            CanonicalJob job,
            Long explicitTrackId,
            Map<Long, JobEvaluationEntity> preByTrack,
            Map<Long, JobEvaluationEntity> aiByTrack
    ) {
        Map<Long, JobEvaluationEntity> preMap = preByTrack != null ? preByTrack : Map.of();
        Map<Long, JobEvaluationEntity> aiMap = aiByTrack != null ? aiByTrack : Map.of();
        List<Long> jobTracks = job != null ? JobTrackService.parseTrackIds(job.getTrackIdsJson()) : List.of();

        Long effectiveTrackId = null;
        if (explicitTrackId != null && explicitTrackId > 0) {
            effectiveTrackId = explicitTrackId;
        } else if (row != null && row.getTrackId() != null && row.getTrackId() > 0) {
            Long starredTrack = row.getTrackId();
            boolean validForJob = jobTracks.isEmpty()
                    || jobTracks.contains(starredTrack)
                    || preMap.containsKey(starredTrack)
                    || aiMap.containsKey(starredTrack);
            effectiveTrackId = validForJob ? starredTrack : pickBestCandidateTrack(jobTracks, preMap, aiMap);
        } else {
            LinkedHashSet<Long> candidates = new LinkedHashSet<>();
            if (!jobTracks.isEmpty()) {
                candidates.addAll(jobTracks);
            } else {
                candidates.addAll(aiMap.keySet());
                candidates.addAll(preMap.keySet());
            }
            effectiveTrackId = pickBestCandidateTrack(candidates, preMap, aiMap);
        }

        if (effectiveTrackId == null) {
            return new ResolvedTrackScores(null, null, null);
        }
        return new ResolvedTrackScores(effectiveTrackId, preMap.get(effectiveTrackId), aiMap.get(effectiveTrackId));
    }

    private static Long pickBestCandidateTrack(
            Collection<Long> candidates,
            Map<Long, JobEvaluationEntity> preMap,
            Map<Long, JobEvaluationEntity> aiMap
    ) {
        if (candidates == null || candidates.isEmpty()) return null;
        Long bestId = null;
        boolean bestHasAi = false;
        double bestPrimaryScore = -1.0;
        double bestSecondaryScore = -1.0;
        for (Long tid : candidates) {
            if (tid == null || tid <= 0) continue;
            JobEvaluationEntity ai = aiMap.get(tid);
            JobEvaluationEntity pre = preMap.get(tid);
            boolean hasAi = ai != null;
            double primary = hasAi
                    ? (ai.getTotalScore() != null ? ai.getTotalScore() : -1.0)
                    : (pre != null && pre.getTotalScore() != null ? pre.getTotalScore() : -1.0);
            double secondary = pre != null && pre.getTotalScore() != null ? pre.getTotalScore() : -1.0;
            if (bestId == null
                    || (hasAi && !bestHasAi)
                    || (hasAi == bestHasAi && primary > bestPrimaryScore)
                    || (hasAi == bestHasAi && primary == bestPrimaryScore && secondary > bestSecondaryScore)
                    || (hasAi == bestHasAi && primary == bestPrimaryScore && secondary == bestSecondaryScore && tid < bestId)) {
                bestId = tid;
                bestHasAi = hasAi;
                bestPrimaryScore = primary;
                bestSecondaryScore = secondary;
            }
        }
        return bestId;
    }

    private static long normalizeEvalTrackId(Long trackId) {
        return (trackId != null && trackId > 0)
                ? trackId
                : com.zeqi.application.scoring.dto.JobTrackModels.DEFAULT_TRACK_ID;
    }

    private static LocalDateTime latestChangeTime(StarredJobItemDto item) {
        if (item == null || item.getRecentChanges() == null || item.getRecentChanges().isEmpty()) return null;
        return item.getRecentChanges().getFirst().getDetectedAt();
    }

    private StarredJobItemDto buildStarItem(
            UserStarredJobEntity row,
            CanonicalJob job,
            JobEvaluationEntity pre,
            JobEvaluationEntity deep,
            Long resolvedTrackId,
            List<ScoringModels.JobChangeItemDto> recentChanges,
            com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView linkView
    ) {
        String p = ScoringModels.normalizePlatform(row.getPlatform());
        String salary = job != null && isNonBlank(job.getSalary()) ? job.getSalary() : row.getSalary();
        BossService.SalaryInfo salaryInfo = BossService.parseSalary(salary);
        boolean userArchived = job != null && job.getUserArchived() != null && job.getUserArchived() > BossService.ARCHIVE_NONE;
        boolean staleArchived = job != null && Integer.valueOf(BossService.ARCHIVE_STALE_FOLDED).equals(job.getUserArchived());
        boolean hardManualClosed = job != null && Integer.valueOf(BossService.ARCHIVE_MANUAL_CLOSED).equals(job.getUserArchived());
        boolean objectiveClosed = job != null && (BossService.OBS_CLOSED_CONFIRMED.equals(job.getObservationStatus())
                || BossService.isClosedRecruitmentStatus(job.getRecruitmentStatus()));
        boolean closed = objectiveClosed || userArchived;
        boolean ignored = job != null && (Integer.valueOf(1).equals(job.getUserIgnored())
                || BossService.OBS_IGNORED.equals(job.getObservationStatus()));
        boolean hasJd = job != null && isNonBlank(job.getJobDescription()) && job.getJobDescription().trim().length() >= 50;
        String resolvedUrl = job != null && isNonBlank(job.getJobUrl()) ? job.getJobUrl() : row.getJobUrl();
        var effectiveLinkView = linkView != null
                ? linkView
                : com.zeqi.application.scoring.platform.SqlPlatformTableHelper.JobLinkStatusView.NONE;
        boolean linkInvalid = !objectiveClosed && effectiveLinkView.linkInvalid();
        String fallbackUrl = com.zeqi.application.scoring.platform.SqlPlatformTableHelper.resolveFallbackExternalUrl(
                p, resolvedUrl, linkInvalid, objectiveClosed, hardManualClosed, effectiveLinkView.zhilianHasImChat());
        int totalRecentChanges = recentChanges == null ? 0 : recentChanges.size();
        List<ScoringModels.JobChangeItemDto> limitedChanges = totalRecentChanges == 0
                ? Collections.emptyList()
                : (totalRecentChanges > 5 ? new ArrayList<>(recentChanges.subList(0, 5)) : recentChanges);

        return StarredJobItemDto.builder()
                .starId(row.getId())
                .platform(p)
                .platformLabel(ScoringModels.platformLabel(p))
                .jobKey(row.getJobKey())
                .sourceRowId(job != null && job.getId() != null ? job.getId() : row.getSourceRowId())
                .companyName(job != null && isNonBlank(job.getCompanyName()) ? job.getCompanyName() : row.getCompanyName())
                .jobName(job != null && isNonBlank(job.getJobName()) ? job.getJobName() : row.getJobName())
                .salary(salary)
                .parsedSalaryMedianK(salaryInfo != null ? salaryInfo.medianK : null)
                .location(job != null && isNonBlank(job.getLocation()) ? job.getLocation() : row.getLocation())
                .experience(job != null ? job.getExperience() : null)
                .degree(job != null ? effectiveStarredDisplayDegree(job) : null)
                .jobUrl(resolvedUrl)
                .deliveryStatus(job != null && isNonBlank(job.getDeliveryStatus()) ? job.getDeliveryStatus() : "未投递")
                .observationStatus(job != null ? job.getObservationStatus() : null)
                .platformClosed(closed)
                .userIgnored(ignored)
                .userArchived(userArchived)
                .staleArchived(staleArchived && !objectiveClosed)
                .linkInvalid(linkInvalid)
                .linkInvalidNote(linkInvalid
                        ? (isNonBlank(effectiveLinkView.note())
                        ? effectiveLinkView.note().trim()
                        : "原平台岗位链接返回 404（页面不存在），未能确认停招，请前往原平台核对")
                        : null)
                .linkFallback(fallbackUrl != null)
                .fallbackExternalUrl(fallbackUrl)
                .hasFullJd(hasJd)
                .hasRecentChanges(totalRecentChanges > 0)
                .recentChangeCount(totalRecentChanges)
                .recentChanges(limitedChanges)
                .score(pre != null ? pre.getTotalScore() : null)
                .grade(pre != null ? pre.getGrade() : null)
                .aiScore(deep != null ? deep.getTotalScore() : null)
                .aiGrade(deep != null ? deep.getGrade() : null)
                .trackId(resolvedTrackId)
                .originType(row.getOriginType())
                .note(row.getNote())
                .localRowExists(job != null && job.getId() != null)
                .starredAt(row.getCreatedAt())
                .firstSeenAt(job != null ? job.getFirstSeenAt() : null)
                .build();
    }

    private static JobEvaluationEntity pickHigherScore(JobEvaluationEntity a, JobEvaluationEntity b) {
        if (a == null) return b;
        if (b == null) return a;
        double sa = a.getTotalScore() != null ? a.getTotalScore() : -1.0;
        double sb = b.getTotalScore() != null ? b.getTotalScore() : -1.0;
        return sb > sa ? b : a;
    }

    private static boolean matchesKeyword(StarredJobItemDto dto, String kw) {
        return containsIgnoreCase(dto.getCompanyName(), kw)
                || containsIgnoreCase(dto.getJobName(), kw)
                || containsIgnoreCase(dto.getLocation(), kw)
                || containsIgnoreCase(dto.getNote(), kw);
    }

    private static boolean containsIgnoreCase(String s, String kw) {
        return s != null && s.toLowerCase(Locale.ROOT).contains(kw);
    }

    private static String extractBossEncryptId(ExploreJobItemDto c) {
        String key = safeTrim(c.getJobKey());
        if (!key.isEmpty()) {
            int sep = key.indexOf(':');
            if (sep > 0) return key.substring(0, sep);
            if (!key.startsWith("row:")) return key;
        }
        String url = safeTrim(c.getJobUrl());
        int idx = url.indexOf("/job_detail/");
        if (idx >= 0) {
            String tail = url.substring(idx + "/job_detail/".length());
            int end = tail.indexOf(".html");
            if (end > 0) return tail.substring(0, end).trim();
        }
        return "";
    }

    private static Long parseNumericJobId(String externalId, String jobKey) {
        for (String raw : new String[]{externalId, jobKey}) {
            if (!isNonBlank(raw)) continue;
            String digits = raw.trim().replaceAll("[^0-9]", "");
            if (!digits.isEmpty() && digits.length() <= 18) {
                try {
                    return Long.parseLong(digits);
                } catch (NumberFormatException ignored) {}
            }
        }
        return null;
    }

    private static String writeLabelsJson(List<String> labels) {
        if (labels == null || labels.isEmpty()) return null;
        try {
            return JSON.writeValueAsString(labels);
        } catch (Exception e) {
            return null;
        }
    }

    private static boolean isNonBlank(String s) {
        return s != null && !s.isBlank();
    }

    private static String safeTrim(String s) {
        return s == null ? "" : s.trim();
    }

    private static String safeTrimOrNull(String s) {
        if (s == null) return null;
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
