package com.zeqi.application.scoring.platform;

import com.zeqi.application.entity.Job51Entity;
import com.zeqi.application.mapper.Job51Mapper;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.service.BossService;
import com.zeqi.application.util.JobTextSanitizer;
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
 * 51job（前程无忧）平台适配器。
 */
@Component
@RequiredArgsConstructor
public class Job51PlatformJobAdapter implements PlatformJobAdapter {

    private final Job51Mapper job51Mapper;
    private final DataSource dataSource;

    @Autowired(required = false)
    private BossService bossService;

    static final PlatformCapabilities CAPABILITIES = PlatformCapabilities.builder()
            .platform(ScoringModels.PLATFORM_JOB51)
            .displayName("51job")
            .shortLabel("51job")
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
        return ScoringModels.PLATFORM_JOB51;
    }

    @Override
    public PlatformCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public List<CanonicalJob> listAllJobs() {
        if (job51Mapper == null) return Collections.emptyList();
        List<Job51Entity> rows = job51Mapper.selectList(null);
        List<CanonicalJob> out = new ArrayList<>(rows.size());
        for (Job51Entity row : rows) {
            out.add(toCanonical(row));
        }
        return out;
    }

    @Override
    public CanonicalJob getJobById(Long id) {
        if (job51Mapper == null || id == null) return null;
        return toCanonical(job51Mapper.selectById(id));
    }

    @Override
    public boolean updateObservationStatus(Long id, String status) {
        return SqlPlatformTableHelper.updateObservationStatus(dataSource, "job51_data", "job_id", id, status);
    }

    @Override
    public List<Long> batchUpdateObservationStatus(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatus(dataSource, "job51_data", "job_id", ids, status);
    }

    @Override
    public SqlPlatformTableHelper.BatchObservationResult batchUpdateObservationStatusDetailed(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatusDetailed(dataSource, "job51_data", "job_id", ids, status);
    }

    @Override
    public List<Long> restoreObservationStates(List<SqlPlatformTableHelper.PriorObservationState> states) {
        return SqlPlatformTableHelper.restoreObservationStates(dataSource, "job51_data", "job_id", states);
    }

    @Override
    public Map<String, LocalDateTime> listPlatformFavoriteTimes() {
        String sql = "SELECT CAST(job_id AS TEXT), first_seen_at, create_time FROM job51_data "
                + "WHERE job_id IS NOT NULL AND (is_platform_favorite = 1 OR (is_platform_favorite IS NULL AND source_type = 'PLATFORM_FAVORITE'))";
        return SqlPlatformTableHelper.listPlatformFavoriteTimes(dataSource, sql);
    }

    @Override
    public boolean markObjectivePlatformClosed(Long id) {
        return SqlPlatformTableHelper.markObjectivePlatformClosed(dataSource, "job51_data", "job_id", id);
    }

    @Override
    public boolean recordVerifiedActiveObservation(
            Long id, String salary, String experience, String degree,
            String hrActiveStatus, String jobDescription, java.time.LocalDateTime observedAt
    ) {
        return SqlPlatformTableHelper.recordVerifiedActiveObservation(
                dataSource, "job51_data", "job_id", "job_salary_text", "job_exp_req", "job_edu_req",
                id, salary, experience, degree, hrActiveStatus, jobDescription, observedAt
        );
    }

    @Override
    public int refreshObservationStaleness(int warnDays) {
        return SqlPlatformTableHelper.refreshObservationStaleness(dataSource, "job51_data", warnDays);
    }

    @Override
    public boolean updateGeoFields(Long id, Double longitude, Double latitude, String businessDistrict, String geoSource) {
        return SqlPlatformTableHelper.updateGeoFields(dataSource, "job51_data", "job_id", id, longitude, latitude, businessDistrict, geoSource);
    }

    @Override
    public boolean markDelivered(Long id) {
        return SqlPlatformTableHelper.markDelivered(dataSource, "job51_data", "job_id", id, true);
    }

    @Override
    public boolean unmarkDelivered(Long id) {
        return SqlPlatformTableHelper.unmarkDelivered(dataSource, "job51_data", "job_id", id, true);
    }

    @Override
    public boolean attachTrackId(Long id, Long trackId) {
        return SqlPlatformTableHelper.attachTrackId(dataSource, "job51_data", "job_id", id, trackId);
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

    public static String buildJob51JobKey(Job51Entity e) {
        if (e == null || e.getJobId() == null) return "";
        return String.valueOf(e.getJobId());
    }

    public static CanonicalJob toCanonical(Job51Entity e) {
        if (e == null) return null;
        LocalDateTime createdAt = SqlPlatformTableHelper.parseFlexibleDateTime(e.getCreateTime());
        LocalDateTime updatedAt = SqlPlatformTableHelper.parseFlexibleDateTime(e.getUpdateTime());
        String rawArea = JobTextSanitizer.decodeHtmlEntities(e.getJobArea());
        String exp = JobTextSanitizer.decodeHtmlEntities(e.getJobExpReq());
        String deg = JobTextSanitizer.decodeHtmlEntities(e.getJobEduReq());
        String district = e.getBusinessDistrict();
        String location = rawArea;
        if (rawArea != null && com.zeqi.worker.job51.Job51.isDirtyJobArea(rawArea)) {
            var parsed = com.zeqi.worker.job51.Job51.parseDetailMsgMeta(rawArea);
            if (parsed.area() != null && !parsed.area().isBlank()) {
                location = parsed.area();
                if (district == null || district.isBlank() || com.zeqi.worker.job51.Job51.isDirtyBusinessDistrict(district)) {
                    district = com.zeqi.worker.job51.Job51.extractDistrictFromArea(parsed.area());
                }
            } else {
                location = null;
            }
            if ((exp == null || exp.isBlank()) && parsed.experience() != null) exp = parsed.experience();
            if ((deg == null || deg.isBlank()) && parsed.degree() != null) deg = parsed.degree();
        }
        if (district != null && com.zeqi.worker.job51.Job51.isDirtyBusinessDistrict(district)) {
            district = (location != null && !location.isBlank())
                    ? com.zeqi.worker.job51.Job51.extractDistrictFromArea(location)
                    : null;
        }
        return CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_JOB51)
                .id(e.getJobId())
                .jobKey(buildJob51JobKey(e))
                .companyName(JobTextSanitizer.decodeHtmlEntities(e.getCompName()))
                .jobName(JobTextSanitizer.decodeHtmlEntities(e.getJobTitle()))
                .salary(JobTextSanitizer.decodeHtmlEntities(e.getJobSalaryText()))
                .location(location)
                .experience(exp)
                .degree(deg)
                .jobUrl(com.zeqi.worker.job51.Job51.normalizeJobLink(e.getJobLink(), e.getJobId()))
                .industry(JobTextSanitizer.decodeHtmlEntities(e.getCompIndustry()))
                .companyScale(e.getCompScale())
                .financingStage(e.getFinancingStage())
                .companyAddress(JobTextSanitizer.decodeHtmlEntities(e.getCompanyAddress()))
                .introduce(JobTextSanitizer.decodeHtmlEntities(e.getIntroduce()))
                .hrName(e.getHrName())
                .hrPosition(e.getHrTitle())
                .hrActiveStatus(e.getHrActiveStatus())
                .hrStatusObservedAt(e.getHrStatusObservedAt())
                .jobDescription(JobTextSanitizer.decodeHtmlEntities(e.getJobDescription()))
                .jobLabels(JobTextSanitizer.decodeHtmlEntities(e.getJobLabels()))
                .recruitmentStatus(e.getRecruitmentStatus())
                .deliveryStatus(SqlPlatformTableHelper.resolveDeliveryStatus(e.getDeliveryStatus(), e.getDelivered()))
                .firstSeenAt(e.getFirstSeenAt() != null ? e.getFirstSeenAt() : createdAt)
                .lastSeenAt(e.getLastSeenAt())
                .seenCount(e.getSeenCount())
                .observationStatus(e.getObservationStatus())
                .userIgnored(e.getUserIgnored())
                .userArchived(e.getUserArchived())
                .isBaseline(e.getIsBaseline())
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
                .businessDistrict(district)
                .geoSource(e.getGeoSource())
                .createdAt(createdAt)
                .updatedAt(updatedAt)
                .build();
    }
}
