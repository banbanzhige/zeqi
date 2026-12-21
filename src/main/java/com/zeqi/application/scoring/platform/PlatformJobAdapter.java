package com.zeqi.application.scoring.platform;

import com.zeqi.application.service.BossService;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 招聘平台数据与操作适配器契约。
 * <p>
 * 所有平台（boss / zhilian / liepin / job51 / soe / wpin）通过实现此接口接入统一的
 * 评分、推荐、市场洞察、AI 深度研判、投后漏斗与地理分析引擎。
 */
public interface PlatformJobAdapter {

    /** 标准化平台标识：boss / zhilian / liepin / job51 / soe / wpin */
    String platform();

    /** 平台能力清单（供前后端自适应渲染与逻辑降级） */
    PlatformCapabilities capabilities();

    /** 读取该平台全部岗位（标准视图） */
    List<CanonicalJob> listAllJobs();

    /** 按主键 ID 查询单条岗位 */
    CanonicalJob getJobById(Long id);

    /** 按稳定业务键 jobKey 查询单条岗位 */
    default CanonicalJob getJobByKey(String jobKey) {
        if (jobKey == null || jobKey.isBlank()) return null;
        for (CanonicalJob job : listAllJobs()) {
            if (jobKey.equals(job.getJobKey())) {
                return job;
            }
        }
        return null;
    }

    /** 更新岗位观测/忽略/手动归档状态 */
    boolean updateObservationStatus(Long id, String status);

    /**
     * 批量更新岗位观测/忽略/手动归档状态，返回本次实际发生状态变更的岗位主键 ID 列表（绝不修改 updated_at）。
     */
    default List<Long> batchUpdateObservationStatus(List<Long> ids, String status) {
        if (ids == null || ids.isEmpty() || status == null) return List.of();
        List<Long> updated = new ArrayList<>();
        Set<Long> seen = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id == null || !seen.add(id)) continue;
            if (updateObservationStatus(id, status)) {
                updated.add(id);
            }
        }
        return updated;
    }

    /**
     * 批量更新岗位观测状态并返回每条更新记录的变更前快照，供「撤销」精确回滚。
     */
    default SqlPlatformTableHelper.BatchObservationResult batchUpdateObservationStatusDetailed(List<Long> ids, String status) {
        List<Long> updated = batchUpdateObservationStatus(ids, status);
        return new SqlPlatformTableHelper.BatchObservationResult(updated, List.of());
    }

    /**
     * 按变更前快照原样恢复岗位观测/忽略/归档状态（绝不修改 updated_at）。
     */
    default List<Long> restoreObservationStates(List<SqlPlatformTableHelper.PriorObservationState> states) {
        if (states == null || states.isEmpty()) return List.of();
        List<Long> restored = new ArrayList<>();
        for (SqlPlatformTableHelper.PriorObservationState st : states) {
            if (st == null || st.id() == null) continue;
            String targetStatus = st.userArchived() == BossService.ARCHIVE_MANUAL_CLOSED
                    ? BossService.OBS_CLOSED_CONFIRMED
                    : (st.userArchived() == BossService.ARCHIVE_STALE_FOLDED
                            ? BossService.OBS_STALE_ARCHIVED
                            : (st.userIgnored() == 1 ? BossService.OBS_IGNORED : BossService.OBS_ACTIVE));
            if (updateObservationStatus(st.id(), targetStatus)) {
                restored.add(st.id());
            }
        }
        return restored;
    }

    /**
     * 轻量读取该平台原生收藏（is_platform_favorite=1 或 source_type=PLATFORM_FAVORITE）的 jobKey -> 首次发现时间，
     * 避免高频页面每次全表加载完整 JD。
     */
    default Map<String, LocalDateTime> listPlatformFavoriteTimes() {
        List<CanonicalJob> jobs = listAllJobs();
        if (jobs == null || jobs.isEmpty()) return Map.of();
        Map<String, LocalDateTime> out = new LinkedHashMap<>();
        for (CanonicalJob job : jobs) {
            if (job == null || job.getJobKey() == null || job.getJobKey().isBlank()) continue;
            if (!CanonicalJob.isPlatformFavorite(job.getIsPlatformFavorite(), job.getSourceType())) continue;
            out.putIfAbsent(job.getJobKey().trim(), job.getFirstSeenAt() != null ? job.getFirstSeenAt() : job.getCreatedAt());
        }
        return out;
    }

    /**
     * 实测原岗详情页确认「已下线/停止招聘」后写入客观停招状态（绝不修改 updated_at / update_time）。
     */
    default boolean markObjectivePlatformClosed(Long id) {
        return false;
    }

    /**
     * 实测原岗详情页确认「仍在招」后刷新观测时间与最新字段（绝不修改 updated_at / update_time）。
     */
    default boolean recordVerifiedActiveObservation(
            Long id,
            String salary,
            String experience,
            String degree,
            String hrActiveStatus,
            String jobDescription,
            LocalDateTime observedAt
    ) {
        return false;
    }

    /** 将超过 warnDays 天未在增量扫描中命中的活跃岗位标记为 UNSEEN_RECENTLY */
    int refreshObservationStaleness(int warnDays);

    /** 回填或更新单条岗位的地理坐标与商圈 */
    boolean updateGeoFields(Long id, Double longitude, Double latitude, String businessDistrict, String geoSource);

    /** 标记岗位为已投递（人工确认原链投递或站内直投成功后调用） */
    boolean markDelivered(Long id);

    /** 撤销已投递/已打招呼标记，恢复为「未投递」（供误触手动标记后回退） */
    default boolean unmarkDelivered(Long id) {
        return false;
    }

    /** 增量附加求职方向归属（仅更新 track_ids_json，严禁改动 updated_at 与投递状态） */
    default boolean attachTrackId(Long id, Long trackId) {
        return false;
    }

    /** 共享黑名单（默认复用全局黑名单表） */
    default Set<String> getBlackCompanies() {
        return Set.of();
    }

    default Set<String> getBlackJobs() {
        return Set.of();
    }

    default Set<String> getBlackJobContents() {
        return Set.of();
    }

    default Set<String> getBlackRecruiters() {
        return Set.of();
    }

    /** 统一四类黑名单快照读取工具（兼容 Mockito 接口 Mock 与全部平台适配器实现） */
    static BossService.BlacklistSnapshot blacklistSnapshotOf(PlatformJobAdapter adapter) {
        if (adapter == null) return BossService.BlacklistSnapshot.EMPTY;
        return new BossService.BlacklistSnapshot(
                adapter.getBlackCompanies(),
                adapter.getBlackJobs(),
                adapter.getBlackJobContents(),
                adapter.getBlackRecruiters(),
                0L
        );
    }

    /**
     * 统计当前平台待处理未投递岗位数（在招未关闭 + 未忽略/未归档 + 未投递 + 未命中黑名单）。
     */
    default int countPendingUndeliveredJobs() {
        return countPendingUndeliveredJobs(Set.of());
    }

    /**
     * 统计当前平台待处理未投递去重岗位数（额外排除已进入活跃投后漏斗的 jobKey）。
     */
    default int countPendingUndeliveredJobs(Set<String> activeTrackedJobKeys) {
        List<CanonicalJob> jobs = listAllJobs();
        if (jobs == null || jobs.isEmpty()) return 0;
        BossService.BlacklistSnapshot blacklist = blacklistSnapshotOf(this);
        Set<String> tracked = activeTrackedJobKeys != null ? activeTrackedJobKeys : Set.of();
        List<CanonicalJob> latest = CanonicalJob.deduplicateByJobKey(jobs, this::pendingJobKey,
                job -> CanonicalJob.latestObservation(job.getLastSeenAt(), job.getFirstSeenAt(), job.getCreatedAt()),
                CanonicalJob::getId);
        int count = 0;
        for (CanonicalJob job : latest) {
            if (Integer.valueOf(1).equals(job.getUserIgnored())
                    || (job.getUserArchived() != null && job.getUserArchived() > BossService.ARCHIVE_NONE)) {
                continue;
            }
            if (CanonicalJob.SOURCE_TARGETED_SEARCH.equals(CanonicalJob.normalizeSourceType(job.getSourceType()))) {
                continue;
            }
            if (BossService.OBS_IGNORED.equals(job.getObservationStatus())
                    || BossService.OBS_CLOSED_CONFIRMED.equals(job.getObservationStatus())
                    || BossService.isClosedRecruitmentStatus(job.getRecruitmentStatus())
                    || isDeliveredStatus(job.getDeliveryStatus())
                    || tracked.contains(pendingJobKey(job))) {
                continue;
            }
            if (com.zeqi.application.scoring.service.BossRecommendationService.liveBlacklistHits(
                    job.toScoringView(), blacklist).isEmpty()) {
                count++;
            }
        }
        return count;
    }

    private String pendingJobKey(CanonicalJob job) {
        if (job.getJobKey() != null && !job.getJobKey().isBlank()) return job.getJobKey().trim();
        return job.getId() != null ? platform() + ":id:" + job.getId() : null;
    }

    static boolean isDeliveredStatus(String rawStatus) {
        if (rawStatus == null || rawStatus.isBlank()) return false;
        String t = rawStatus.trim();
        return t.contains("已投递")
                || t.contains("已打招呼")
                || t.contains("已沟通")
                || "沟通中".equals(t)
                || t.contains("已申请")
                || t.contains("已网申")
                || t.contains("投递成功")
                || "DELIVERED".equalsIgnoreCase(t)
                || "APPLIED".equalsIgnoreCase(t);
    }

    static boolean matchesAnyBlacklist(String value, Set<String> terms) {
        if (value == null || value.isBlank() || terms == null || terms.isEmpty()) return false;
        String lower = value.toLowerCase(Locale.ROOT);
        for (String term : terms) {
            if (term != null && !term.isBlank() && lower.contains(term.trim().toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }
}
