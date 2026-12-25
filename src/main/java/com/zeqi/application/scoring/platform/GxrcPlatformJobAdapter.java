package com.zeqi.application.scoring.platform;

import com.zeqi.application.gxrc.GxrcJobKey;
import com.zeqi.application.gxrc.entity.GxrcJobEntity;
import com.zeqi.application.gxrc.mapper.GxrcJobMapper;
import com.zeqi.application.gxrc.service.GxrcService;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.service.BossService;
import com.zeqi.application.util.JobTextSanitizer;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.*;

/**
 * 广西人才网（gxrc）第 7 平台适配器。
 * <p>
 * 关键不变量：
 * 1. 首期严格保持 DELIVERY_EXTERNAL_LINK_ONLY、supportsSingleDeliver=false、supportsAutoDeliver=false；
 * 2. markDelivered / unmarkDelivered 自行使用 updated_at（绝不调用写死 update_time 的 SqlPlatformTableHelper）；
 * 3. 完整继承全局 3 类黑名单（公司、岗位、招聘人）；
 * 4. 属于国内人民币平台（overseas=false、optInByDefault=false），支持原生坐标（BD-09 -> GCJ-02）与 HR 在线活跃度。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GxrcPlatformJobAdapter implements PlatformJobAdapter {

    private final GxrcJobMapper gxrcJobMapper;
    private final DataSource dataSource;

    @Autowired(required = false)
    private BossService bossService;

    static final PlatformCapabilities CAPABILITIES = PlatformCapabilities.builder()
            .platform(ScoringModels.PLATFORM_GXRC)
            .displayName("广西人才网")
            .shortLabel("广西人才")
            .deliveryMode(PlatformCapabilities.DELIVERY_EXTERNAL_LINK_ONLY)
            .hasHrActiveStatus(true)
            .hasNativeGeoCoords(true)
            .supportsDetailFetch(true)
            .supportsImageResume(false)
            .supportsAutoDeliver(false)
            .supportsSingleDeliver(false)
            .supportsMonitor(true)
            .supportsInterleavedRead(true)
            .scoringEnabled(true)
            .requiresLogin(true)
            .supportsExpectationsSync(true)
            .overseas(false)
            .optInByDefault(false)
            .build();

    public void setBossServiceForTesting(BossService bossService) {
        this.bossService = bossService;
    }

    @Override
    public String platform() {
        return ScoringModels.PLATFORM_GXRC;
    }

    @Override
    public PlatformCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public List<CanonicalJob> listAllJobs() {
        if (gxrcJobMapper == null) return Collections.emptyList();
        List<GxrcJobEntity> rows = gxrcJobMapper.selectList(null);
        List<CanonicalJob> out = new ArrayList<>(rows.size());
        for (GxrcJobEntity row : rows) {
            CanonicalJob c = toCanonical(row);
            if (c != null) out.add(c);
        }
        return out;
    }

    @Override
    public CanonicalJob getJobById(Long id) {
        if (gxrcJobMapper == null || id == null) return null;
        return toCanonical(gxrcJobMapper.selectById(id));
    }

    @Override
    public boolean updateObservationStatus(Long id, String status) {
        return SqlPlatformTableHelper.updateObservationStatus(dataSource, "gxrc_data", "id", id, status);
    }

    @Override
    public List<Long> batchUpdateObservationStatus(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatus(dataSource, "gxrc_data", "id", ids, status);
    }

    @Override
    public SqlPlatformTableHelper.BatchObservationResult batchUpdateObservationStatusDetailed(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatusDetailed(dataSource, "gxrc_data", "id", ids, status);
    }

    @Override
    public List<Long> restoreObservationStates(List<SqlPlatformTableHelper.PriorObservationState> states) {
        return SqlPlatformTableHelper.restoreObservationStates(dataSource, "gxrc_data", "id", states);
    }

    @Override
    public Map<String, LocalDateTime> listPlatformFavoriteTimes() {
        String sql = "SELECT CASE "
                + "WHEN TRIM(COALESCE(job_key, '')) <> '' THEN TRIM(job_key) "
                + "WHEN TRIM(COALESCE(external_job_id, '')) <> '' THEN 'gxrc:' || LOWER(TRIM(external_job_id)) "
                + "ELSE 'gxrc:' || id END, "
                + "COALESCE(platform_favorited_at, first_seen_at), created_at "
                + "FROM gxrc_data "
                + "WHERE is_platform_favorite = 1 OR (is_platform_favorite IS NULL AND source_type = 'PLATFORM_FAVORITE')";
        return SqlPlatformTableHelper.listPlatformFavoriteTimes(dataSource, sql);
    }

    @Override
    public boolean markObjectivePlatformClosed(Long id) {
        return SqlPlatformTableHelper.markObjectivePlatformClosed(dataSource, "gxrc_data", "id", id);
    }

    @Override
    public boolean recordVerifiedActiveObservation(
            Long id, String salary, String experience, String degree,
            String hrActiveStatus, String jobDescription, LocalDateTime observedAt
    ) {
        String safeHr = GxrcService.sanitizeHrActiveStatus(hrActiveStatus);
        return SqlPlatformTableHelper.recordVerifiedActiveObservation(
                dataSource, "gxrc_data", "id", "salary", "experience", "degree",
                id, salary, experience, degree, safeHr, jobDescription, observedAt
        );
    }

    @Override
    public int refreshObservationStaleness(int warnDays) {
        return SqlPlatformTableHelper.refreshObservationStaleness(dataSource, "gxrc_data", warnDays);
    }

    @Override
    public boolean updateGeoFields(Long id, Double longitude, Double latitude, String businessDistrict, String geoSource) {
        return SqlPlatformTableHelper.updateGeoFields(dataSource, "gxrc_data", "id", id, longitude, latitude, businessDistrict, geoSource);
    }

    /**
     * 自实现 updated_at 版本：gxrc_data 使用 updated_at 列而非 update_time。
     */
    @Override
    public boolean markDelivered(Long id) {
        if (dataSource == null || id == null) return false;
        String now = LocalDateTime.now().toString();
        String sql = "UPDATE gxrc_data SET delivery_status = '已投递', delivered_at = ?, "
                + "delivered_at_precision = 'DATETIME', delivered_at_unknown = 0, updated_at = ? WHERE id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, now);
            ps.setString(2, now);
            ps.setLong(3, id);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("标记广西人才网岗位已投递失败 (id={}): {}", id, e.getMessage());
            return false;
        }
    }

    /**
     * 撤销本地投递标记（不影响官网实际记录），使用 updated_at 列。
     */
    @Override
    public boolean unmarkDelivered(Long id) {
        if (dataSource == null || id == null) return false;
        String now = LocalDateTime.now().toString();
        String sql = "UPDATE gxrc_data SET delivery_status = '未投递', delivered_at = NULL, "
                + "delivered_at_precision = NULL, delivered_at_unknown = 0, updated_at = ? WHERE id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, now);
            ps.setLong(2, id);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("撤销广西人才网岗位已投递状态失败 (id={}): {}", id, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean attachTrackId(Long id, Long trackId) {
        return SqlPlatformTableHelper.attachTrackId(dataSource, "gxrc_data", "id", id, trackId);
    }

    @Override
    public Set<String> getBlackCompanies() {
        return bossService != null ? bossService.getBlackCompanies() : Set.of();
    }

    @Override
    public Set<String> getBlackJobs() {
        return bossService != null ? bossService.getBlackJobs() : Set.of();
    }

    @Override
    public Set<String> getBlackJobContents() {
        return bossService != null ? bossService.getBlackJobContents() : Set.of();
    }

    @Override
    public Set<String> getBlackRecruiters() {
        return bossService != null ? bossService.getBlackRecruiters() : Set.of();
    }

    public static CanonicalJob toCanonical(GxrcJobEntity e) {
        if (e == null) return null;
        String normKey = GxrcJobKey.normalize(e.getJobKey());
        if (normKey == null) normKey = GxrcJobKey.normalize(e.getExternalJobId());
        if (normKey == null && e.getId() != null) normKey = GxrcJobKey.PREFIX + e.getId();

        LinkedHashSet<String> mergedLabels = new LinkedHashSet<>();
        for (String w : GxrcService.parseStringList(e.getWelfareTagsJson())) {
            String decoded = JobTextSanitizer.decodeHtmlEntities(w);
            if (decoded != null && !decoded.isBlank()) mergedLabels.add(decoded.trim());
        }
        for (String l : GxrcService.parseStringList(e.getJobLabels())) {
            String decoded = JobTextSanitizer.decodeHtmlEntities(l);
            if (decoded != null && !decoded.isBlank()) mergedLabels.add(decoded.trim());
        }

        String safeHr = GxrcService.sanitizeHrActiveStatus(e.getHrActiveStatus());
        String jobUrl = e.getSourceUrl() != null && !e.getSourceUrl().isBlank()
                ? e.getSourceUrl().trim()
                : GxrcJobKey.canonicalDetailUrl(normKey);

        return CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_GXRC)
                .id(e.getId())
                .jobKey(normKey)
                .companyName(JobTextSanitizer.decodeHtmlEntities(e.getCompanyName()))
                .jobName(JobTextSanitizer.decodeHtmlEntities(e.getJobName()))
                .salary(JobTextSanitizer.decodeHtmlEntities(e.getSalary()))
                .location(JobTextSanitizer.decodeHtmlEntities(e.getLocation()))
                .experience(JobTextSanitizer.decodeHtmlEntities(e.getExperience()))
                .degree(JobTextSanitizer.decodeHtmlEntities(e.getDegree()))
                .jobDescription(JobTextSanitizer.decodeHtmlEntities(e.getJobDescription()))
                .jobLabels(mergedLabels.isEmpty() ? null : GxrcService.writeJson(new ArrayList<>(mergedLabels)))
                .jobUrl(jobUrl)
                .recruitmentStatus(e.getRecruitmentStatus())
                .companyAddress(JobTextSanitizer.decodeHtmlEntities(e.getCompanyAddress()))
                .industry(JobTextSanitizer.decodeHtmlEntities(e.getIndustry()))
                .introduce(JobTextSanitizer.decodeHtmlEntities(e.getIntroduce()))
                .companyScale(e.getCompanyScale())
                .companyNature(e.getCompanyNature())
                .financingStage(e.getCompanyNature())
                .majorRequirements(JobTextSanitizer.decodeHtmlEntities(e.getMajorRequirements()))
                .recruitmentType(e.getRecruitmentType())
                .hrName(e.getHrName())
                .hrActiveStatus(safeHr)
                .hrStatusObservedAt(e.getHrStatusObservedAt() != null
                        ? e.getHrStatusObservedAt()
                        : (e.getLastDetailFetchedAt() != null ? e.getLastDetailFetchedAt() : e.getLastSeenAt()))
                .longitude(e.getLongitude())
                .latitude(e.getLatitude())
                .businessDistrict(e.getBusinessDistrict())
                .geoSource(e.getGeoSource())
                .deliveryStatus(e.getDeliveryStatus() != null && !e.getDeliveryStatus().isBlank() ? e.getDeliveryStatus() : "未投递")
                .firstSeenAt(e.getFirstSeenAt() != null ? e.getFirstSeenAt() : e.getCreatedAt())
                .lastSeenAt(e.getLastSeenAt())
                .jdComplete(e.getJdComplete() != null
                        ? Boolean.valueOf(Integer.valueOf(1).equals(e.getJdComplete()))
                        : (e.getLastDetailFetchedAt() != null ? Boolean.TRUE : null))
                .lastDetailFetchedAt(e.getLastDetailFetchedAt())
                .lastVerifiedActiveAt(e.getLastVerifiedActiveAt())
                .seenCount(e.getSeenCount())
                .observationStatus(e.getObservationStatus())
                .userIgnored(e.getUserIgnored())
                .userArchived(e.getUserArchived())
                .isBaseline(e.getIsBaseline())
                .closedAt(e.getClosedAt())
                .searchKeywords(e.getSearchKeywords())
                .trackIdsJson(e.getTrackIdsJson())
                .sourceType(CanonicalJob.normalizeSourceType(e.getSourceType()))
                .sourceExpectId(e.getSourceExpectId())
                .sourceExpectLabel(e.getSourceExpectLabel())
                .isPlatformFavorite(e.getIsPlatformFavorite())
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .build();
    }
}
