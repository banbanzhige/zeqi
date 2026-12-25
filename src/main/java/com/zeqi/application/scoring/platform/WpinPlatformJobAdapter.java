package com.zeqi.application.scoring.platform;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.service.BossService;
import com.zeqi.application.util.JobTextSanitizer;
import com.zeqi.application.wpin.entity.WpinJobEntity;
import com.zeqi.application.wpin.mapper.WpinJobMapper;
import com.zeqi.application.wpin.service.WpinService;
import com.zeqi.worker.wpin.WpinCollector;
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
 * M6：外聘网（wpin）第 6 平台适配器（跨境/出海登录后采集，固定 EXTERNAL_LINK_ONLY）。
 * 严禁加入账号期望同步与站内聊天同步，外币薪资与海外地点与国内大盘自动隔离。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class WpinPlatformJobAdapter implements PlatformJobAdapter {

    private final WpinJobMapper wpinJobMapper;
    private final DataSource dataSource;

    @Autowired(required = false)
    private BossService bossService;

    static final PlatformCapabilities CAPABILITIES = PlatformCapabilities.builder()
            .platform(ScoringModels.PLATFORM_WPIN)
            .displayName("外聘网")
            .shortLabel("外聘")
            .deliveryMode(PlatformCapabilities.DELIVERY_ONE_CLICK_APPLY)
            .hasHrActiveStatus(true)
            .hasNativeGeoCoords(false)
            .supportsDetailFetch(true)
            .supportsImageResume(false)
            .supportsAutoDeliver(false)
            .supportsSingleDeliver(true)
            .supportsMonitor(true)
            .supportsInterleavedRead(true)
            .scoringEnabled(true)
            .requiresLogin(true)
            .supportsExpectationsSync(true)
            .overseas(true)
            .optInByDefault(false)
            .build();

    @Override
    public String platform() {
        return ScoringModels.PLATFORM_WPIN;
    }

    @Override
    public PlatformCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public List<CanonicalJob> listAllJobs() {
        if (wpinJobMapper == null) return Collections.emptyList();
        List<WpinJobEntity> rows = wpinJobMapper.selectList(null);
        List<CanonicalJob> out = new ArrayList<>(rows.size());
        for (WpinJobEntity row : rows) {
            out.add(toCanonical(row));
        }
        return out;
    }

    @Override
    public CanonicalJob getJobById(Long id) {
        if (wpinJobMapper == null || id == null) return null;
        return toCanonical(wpinJobMapper.selectById(id));
    }

    @Override
    public boolean updateObservationStatus(Long id, String status) {
        return SqlPlatformTableHelper.updateObservationStatus(dataSource, "wpin_data", "id", id, status);
    }

    @Override
    public List<Long> batchUpdateObservationStatus(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatus(dataSource, "wpin_data", "id", ids, status);
    }

    @Override
    public SqlPlatformTableHelper.BatchObservationResult batchUpdateObservationStatusDetailed(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatusDetailed(dataSource, "wpin_data", "id", ids, status);
    }

    @Override
    public List<Long> restoreObservationStates(List<SqlPlatformTableHelper.PriorObservationState> states) {
        return SqlPlatformTableHelper.restoreObservationStates(dataSource, "wpin_data", "id", states);
    }

    @Override
    public Map<String, LocalDateTime> listPlatformFavoriteTimes() {
        String sql = "SELECT CASE "
                + "WHEN TRIM(COALESCE(job_key, '')) <> '' THEN TRIM(job_key) "
                + "WHEN TRIM(COALESCE(external_job_id, '')) <> '' THEN 'wpin:' || TRIM(external_job_id) "
                + "ELSE 'wpin:' || id END, first_seen_at, created_at FROM wpin_data "
                + "WHERE is_platform_favorite = 1 OR (is_platform_favorite IS NULL AND source_type = 'PLATFORM_FAVORITE')";
        return SqlPlatformTableHelper.listPlatformFavoriteTimes(dataSource, sql);
    }

    @Override
    public boolean markObjectivePlatformClosed(Long id) {
        return SqlPlatformTableHelper.markObjectivePlatformClosed(dataSource, "wpin_data", "id", id);
    }

    @Override
    public boolean recordVerifiedActiveObservation(
            Long id, String salary, String experience, String degree,
            String hrActiveStatus, String jobDescription, java.time.LocalDateTime observedAt
    ) {
        return SqlPlatformTableHelper.recordVerifiedActiveObservation(
                dataSource, "wpin_data", "id", "salary", "experience", "degree",
                id, salary, experience, degree, hrActiveStatus, jobDescription, observedAt
        );
    }

    @Override
    public int refreshObservationStaleness(int warnDays) {
        return SqlPlatformTableHelper.refreshObservationStaleness(dataSource, "wpin_data", warnDays);
    }

    @Override
    public boolean updateGeoFields(Long id, Double longitude, Double latitude, String businessDistrict, String geoSource) {
        // 海外地点不写国内高德经纬度
        return false;
    }

    @Override
    public boolean markDelivered(Long id) {
        if (dataSource == null || id == null) return false;
        String now = LocalDateTime.now().toString();
        String sql = "UPDATE wpin_data SET delivery_status = '已投递', delivered_at = ?, delivered_at_unknown = 0, updated_at = ? WHERE id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, now);
            ps.setString(2, now);
            ps.setLong(3, id);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("标记外聘网岗位已投递失败 (id={}): {}", id, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean unmarkDelivered(Long id) {
        if (dataSource == null || id == null) return false;
        String now = LocalDateTime.now().toString();
        String sql = "UPDATE wpin_data SET delivery_status = '未投递', delivered_at = NULL, delivered_at_unknown = 0, updated_at = ? WHERE id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, now);
            ps.setLong(2, id);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("撤销外聘网岗位已投递状态失败 (id={}): {}", id, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean attachTrackId(Long id, Long trackId) {
        return SqlPlatformTableHelper.attachTrackId(dataSource, "wpin_data", "id", id, trackId);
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
        return Set.of();
    }

    public static CanonicalJob toCanonical(WpinJobEntity e) {
        if (e == null) return null;
        String jobKey = (e.getJobKey() != null && !e.getJobKey().isBlank())
                ? e.getJobKey()
                : (e.getExternalJobId() != null ? "wpin:" + e.getExternalJobId() : "wpin:" + e.getId());
        String sanitizedLoc = WpinCollector.sanitizeLocation(e.getLocation());
        String sanitizedRegion = WpinCollector.sanitizeLocation(e.getCountryRegion());
        String loc = (sanitizedLoc != null && !sanitizedLoc.isBlank())
                ? sanitizedLoc
                : (sanitizedRegion != null ? sanitizedRegion : "");

        // 合并签证/福利/防坑标签到 jobLabels 供卡片和抽屉统一展示
        LinkedHashSet<String> labels = new LinkedHashSet<>();
        if (sanitizedRegion != null && !sanitizedRegion.isBlank()) {
            labels.add("驻外:" + sanitizedRegion);
        }
        if (e.getVisaSupport() != null && !e.getVisaSupport().isBlank()) {
            labels.add(e.getVisaSupport().trim());
        }
        for (String w : WpinService.parseStringList(e.getWelfareTagsJson())) {
            String decoded = JobTextSanitizer.decodeHtmlEntities(w);
            if (decoded != null && !decoded.isBlank()) labels.add(decoded.trim());
        }
        for (String l : WpinService.parseStringList(e.getJobLabels())) {
            String decoded = JobTextSanitizer.decodeHtmlEntities(l);
            if (decoded != null && !decoded.isBlank()) labels.add(decoded.trim());
        }
        for (String risk : WpinService.parseStringList(e.getRiskFlagsJson())) {
            String decoded = JobTextSanitizer.decodeHtmlEntities(risk);
            if (decoded != null && !decoded.isBlank()) labels.add(decoded.trim());
        }

        return CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_WPIN)
                .id(e.getId())
                .jobKey(jobKey)
                .companyName(JobTextSanitizer.decodeHtmlEntities(e.getCompanyName()))
                .jobName(JobTextSanitizer.decodeHtmlEntities(e.getJobName()))
                .salary(JobTextSanitizer.decodeHtmlEntities(e.getSalary()))
                .location(JobTextSanitizer.decodeHtmlEntities(loc))
                .experience(JobTextSanitizer.decodeHtmlEntities(e.getExperience()))
                .degree(JobTextSanitizer.decodeHtmlEntities(e.getDegree()))
                .jobDescription(JobTextSanitizer.decodeHtmlEntities(e.getJobDescription()))
                .jobLabels(labels.isEmpty() ? null : WpinService.writeJson(new ArrayList<>(labels)))
                .jobUrl(e.getSourceUrl())
                .companyAddress(JobTextSanitizer.decodeHtmlEntities(e.getCompanyAddress()))
                .industry(JobTextSanitizer.decodeHtmlEntities(e.getIndustry()))
                .companyScale(e.getCompanyScale())
                .companyNature(e.getCompanyNature())
                .financingStage(e.getCompanyNature())
                .hrActiveStatus(e.getHrActiveStatus())
                .hrStatusObservedAt(e.getHrStatusObservedAt() != null
                        ? e.getHrStatusObservedAt()
                        : (e.getLastDetailFetchedAt() != null ? e.getLastDetailFetchedAt() : e.getLastSeenAt()))
                .recruitmentStatus(e.getRecruitmentStatus())
                .deliveryStatus(e.getDeliveryStatus() != null && !e.getDeliveryStatus().isBlank() ? e.getDeliveryStatus() : "未投递")
                .firstSeenAt(e.getFirstSeenAt() != null ? e.getFirstSeenAt() : e.getCreatedAt())
                .lastSeenAt(e.getLastSeenAt())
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
