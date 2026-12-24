package com.zeqi.application.scoring.platform;

import com.zeqi.application.entity.ZhilianJobDataEntity;
import com.zeqi.application.mapper.ZhilianJobDataMapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.service.BossService;
import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 智联招聘平台适配器。
 */
@Component
@RequiredArgsConstructor
public class ZhilianPlatformJobAdapter implements PlatformJobAdapter {

    private final ZhilianJobDataMapper zhilianJobDataMapper;
    private final DataSource dataSource;

    @Autowired(required = false)
    private BossService bossService;

    static final PlatformCapabilities CAPABILITIES = PlatformCapabilities.builder()
            .platform(ScoringModels.PLATFORM_ZHILIAN)
            .displayName("智联招聘")
            .shortLabel("智联")
            .deliveryMode(PlatformCapabilities.DELIVERY_ONE_CLICK_APPLY)
            .hasHrActiveStatus(true)
            .hasNativeGeoCoords(true)
            .supportsDetailFetch(true)
            .supportsImageResume(false)
            .supportsAutoDeliver(true)
            .supportsSingleDeliver(true)
            .supportsMonitor(true)
            .supportsInterleavedRead(true)
            .scoringEnabled(true)
            .build();

    @Override
    public String platform() {
        return ScoringModels.PLATFORM_ZHILIAN;
    }

    @Override
    public PlatformCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public List<CanonicalJob> listAllJobs() {
        if (zhilianJobDataMapper == null) return Collections.emptyList();
        List<ZhilianJobDataEntity> rows = zhilianJobDataMapper.selectList(null);
        List<CanonicalJob> out = new ArrayList<>(rows.size());
        for (ZhilianJobDataEntity row : rows) {
            out.add(toCanonical(row));
        }
        return out;
    }

    @Override
    public CanonicalJob getJobById(Long id) {
        if (zhilianJobDataMapper == null || id == null) return null;
        return toCanonical(zhilianJobDataMapper.selectById(id));
    }

    @Override
    public boolean updateObservationStatus(Long id, String status) {
        return SqlPlatformTableHelper.updateObservationStatus(dataSource, "zhilian_data", "id", id, status);
    }

    @Override
    public List<Long> batchUpdateObservationStatus(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatus(dataSource, "zhilian_data", "id", ids, status);
    }

    @Override
    public SqlPlatformTableHelper.BatchObservationResult batchUpdateObservationStatusDetailed(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatusDetailed(dataSource, "zhilian_data", "id", ids, status);
    }

    @Override
    public List<Long> restoreObservationStates(List<SqlPlatformTableHelper.PriorObservationState> states) {
        return SqlPlatformTableHelper.restoreObservationStates(dataSource, "zhilian_data", "id", states);
    }

    @Override
    public Map<String, LocalDateTime> listPlatformFavoriteTimes() {
        String sql = "SELECT CASE WHEN TRIM(COALESCE(job_id, '')) <> '' THEN TRIM(job_id) ELSE 'row:' || id END, "
                + "first_seen_at, create_time FROM zhilian_data "
                + "WHERE is_platform_favorite = 1 OR (is_platform_favorite IS NULL AND source_type = 'PLATFORM_FAVORITE')";
        return SqlPlatformTableHelper.listPlatformFavoriteTimes(dataSource, sql);
    }

    @Override
    public boolean markObjectivePlatformClosed(Long id) {
        return SqlPlatformTableHelper.markObjectivePlatformClosed(dataSource, "zhilian_data", "id", id);
    }

    @Override
    public boolean recordVerifiedActiveObservation(
            Long id, String salary, String experience, String degree,
            String hrActiveStatus, String jobDescription, java.time.LocalDateTime observedAt
    ) {
        return SqlPlatformTableHelper.recordVerifiedActiveObservation(
                dataSource, "zhilian_data", "id", "salary", "experience", "degree",
                id, salary, experience, degree, hrActiveStatus, jobDescription, observedAt
        );
    }

    @Override
    public int refreshObservationStaleness(int warnDays) {
        return SqlPlatformTableHelper.refreshObservationStaleness(dataSource, "zhilian_data", warnDays);
    }

    @Override
    public boolean updateGeoFields(Long id, Double longitude, Double latitude, String businessDistrict, String geoSource) {
        return SqlPlatformTableHelper.updateGeoFields(dataSource, "zhilian_data", "id", id, longitude, latitude, businessDistrict, geoSource);
    }

    @Override
    public boolean markDelivered(Long id) {
        return SqlPlatformTableHelper.markDelivered(dataSource, "zhilian_data", "id", id, false);
    }

    @Override
    public boolean unmarkDelivered(Long id) {
        return SqlPlatformTableHelper.unmarkDelivered(dataSource, "zhilian_data", "id", id, false);
    }

    @Override
    public boolean attachTrackId(Long id, Long trackId) {
        return SqlPlatformTableHelper.attachTrackId(dataSource, "zhilian_data", "id", id, trackId);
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

    public static String buildZhilianJobKey(ZhilianJobDataEntity e) {
        if (e == null) return "";
        if (e.getJobId() != null && !e.getJobId().isBlank()) {
            return e.getJobId().trim();
        }
        return e.getId() != null ? ("row:" + e.getId()) : "";
    }

    public static CanonicalJob toCanonical(ZhilianJobDataEntity e) {
        if (e == null) return null;
        return CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_ZHILIAN)
                .id(e.getId())
                .jobKey(buildZhilianJobKey(e))
                .companyName(e.getCompanyName())
                .companyNumber(e.getCompanyNumber())
                .jobName(e.getJobTitle())
                .salary(e.getSalary())
                .location(e.getLocation())
                .experience(e.getExperience())
                .degree(e.getDegree())
                .jobUrl(e.getJobLink())
                .industry(e.getIndustry())
                .companyScale(e.getCompanyScale())
                .financingStage(e.getFinancingStage())
                .companyAddress(e.getCompanyAddress())
                .introduce(com.zeqi.application.util.JobTextSanitizer.cleanRichText(e.getIntroduce()))
                .hrName(e.getHrName())
                .hrPosition(e.getHrTitle())
                .hrActiveStatus(e.getHrActiveStatus())
                .hrStatusObservedAt(e.getHrStatusObservedAt())
                .jobDescription(com.zeqi.application.util.JobTextSanitizer.cleanRichText(e.getJobDescription()))
                .jobLabels(e.getJobLabels())
                .recruitmentStatus(e.getRecruitmentStatus())
                .deliveryStatus(SqlPlatformTableHelper.resolveDeliveryStatus(e.getDeliveryStatus(), null))
                .firstSeenAt(e.getFirstSeenAt() != null ? e.getFirstSeenAt() : e.getCreateTime())
                .lastSeenAt(e.getLastSeenAt())
                .seenCount(e.getSeenCount())
                .observationStatus(e.getObservationStatus())
                .userIgnored(e.getUserIgnored())
                .userArchived(e.getUserArchived())
                .isBaseline(e.getIsBaseline())
                .jdComplete(e.getJdComplete() != null
                        ? Boolean.valueOf(Integer.valueOf(1).equals(e.getJdComplete()))
                        : (e.getLastDetailFetchedAt() != null ? Boolean.TRUE : null))
                .lastDetailFetchedAt(e.getLastDetailFetchedAt())
                .lastVerifiedActiveAt(e.getLastVerifiedActiveAt())
                .closedAt(e.getClosedAt())
                .searchKeywords(e.getSearchKeywords())
                .trackIdsJson(e.getTrackIdsJson())
                .sourceType(CanonicalJob.normalizeSourceType(e.getSourceType()))
                .sourceExpectId(e.getSourceExpectId())
                .sourceExpectLabel(e.getSourceExpectLabel())
                .isPlatformFavorite(e.getIsPlatformFavorite())
                .longitude(e.getLongitude())
                .latitude(e.getLatitude())
                .businessDistrict(e.getBusinessDistrict())
                .geoSource(e.getGeoSource())
                .createdAt(e.getCreateTime())
                .updatedAt(e.getUpdateTime())
                .build();
    }
}
