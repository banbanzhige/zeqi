package com.zeqi.application.scoring.platform;

import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.service.BossService;
import com.zeqi.application.util.JobTextSanitizer;
import com.zeqi.application.soe.entity.SoeJobEntity;
import com.zeqi.application.soe.mapper.SoeJobMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 央国企招聘（soe）第 5 免登录平台适配器。
 * <p>
 * 永久锁定 EXTERNAL_LINK_ONLY（原官方链接直达网申 + 手动标记已网申入漏斗），
 * requiresLogin = false、supportsExpectationsSync = false，严禁进入账号期望/聊天同步链路。
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class SoePlatformJobAdapter implements PlatformJobAdapter {

    private final SoeJobMapper soeJobMapper;
    private final DataSource dataSource;

    @Autowired(required = false)
    private BossService bossService;

    static final PlatformCapabilities CAPABILITIES = PlatformCapabilities.builder()
            .platform(ScoringModels.PLATFORM_SOE)
            .displayName("央国企招聘")
            .shortLabel("央国企")
            .deliveryMode(PlatformCapabilities.DELIVERY_EXTERNAL_LINK_ONLY)
            .hasHrActiveStatus(false)
            .hasNativeGeoCoords(false)
            .supportsDetailFetch(false)
            .supportsImageResume(false)
            .supportsAutoDeliver(false)
            .supportsSingleDeliver(false)
            .supportsMonitor(true)
            .executionTransport(PlatformCapabilities.ExecutionTransport.HTTP)
            .scoringEnabled(true)
            .requiresLogin(false)
            .supportsExpectationsSync(false)
            .build();

    @Override
    public String platform() {
        return ScoringModels.PLATFORM_SOE;
    }

    @Override
    public PlatformCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public List<CanonicalJob> listAllJobs() {
        if (soeJobMapper == null) return Collections.emptyList();
        List<SoeJobEntity> rows = soeJobMapper.selectList(null);
        List<CanonicalJob> out = new ArrayList<>(rows.size());
        for (SoeJobEntity row : rows) {
            out.add(toCanonical(row));
        }
        return out;
    }

    @Override
    public CanonicalJob getJobById(Long id) {
        if (soeJobMapper == null || id == null) return null;
        return toCanonical(soeJobMapper.selectById(id));
    }

    @Override
    public boolean updateObservationStatus(Long id, String status) {
        return SqlPlatformTableHelper.updateObservationStatus(dataSource, "soe_data", "id", id, status);
    }

    @Override
    public List<Long> batchUpdateObservationStatus(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatus(dataSource, "soe_data", "id", ids, status);
    }

    @Override
    public SqlPlatformTableHelper.BatchObservationResult batchUpdateObservationStatusDetailed(List<Long> ids, String status) {
        return SqlPlatformTableHelper.batchUpdateObservationStatusDetailed(dataSource, "soe_data", "id", ids, status);
    }

    @Override
    public List<Long> restoreObservationStates(List<SqlPlatformTableHelper.PriorObservationState> states) {
        return SqlPlatformTableHelper.restoreObservationStates(dataSource, "soe_data", "id", states);
    }

    @Override
    public boolean markObjectivePlatformClosed(Long id) {
        if (dataSource == null || id == null) return false;
        String nowStr = LocalDateTime.now().toString();
        String sql = "UPDATE soe_data SET "
                + "observation_status = '" + BossService.OBS_CLOSED_CONFIRMED + "', "
                + "recruitment_status = '已过报名截止', "
                + "user_archived = CASE WHEN COALESCE(user_archived, 0) = 2 THEN 0 ELSE COALESCE(user_archived, 0) END, "
                + "closed_at = COALESCE(closed_at, deadline_at, ?) "
                + "WHERE id = ?";
        com.zeqi.application.scoring.service.ScoringWriteLock.LOCK.lock();
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, nowStr);
            ps.setLong(2, id);
            int updated = ps.executeUpdate();
            if (updated > 0) com.zeqi.application.scoring.service.ScoringWriteLock.markDataMutated();
            return updated > 0;
        } catch (Exception e) {
            log.warn("写入央国企客观截止状态失败 (id={}): {}", id, e.getMessage());
            return false;
        } finally {
            com.zeqi.application.scoring.service.ScoringWriteLock.LOCK.unlock();
        }
    }

    @Override
    public Map<String, LocalDateTime> listPlatformFavoriteTimes() {
        return Map.of();
    }

    @Override
    public int refreshObservationStaleness(int warnDays) {
        return SqlPlatformTableHelper.refreshObservationStaleness(dataSource, "soe_data", warnDays);
    }

    @Override
    public boolean updateGeoFields(Long id, Double longitude, Double latitude, String businessDistrict, String geoSource) {
        return SqlPlatformTableHelper.updateGeoFields(dataSource, "soe_data", "id", id, longitude, latitude, businessDistrict, geoSource);
    }

    @Override
    public boolean markDelivered(Long id) {
        if (dataSource == null || id == null) return false;
        String now = LocalDateTime.now().toString();
        String sql = "UPDATE soe_data SET delivery_status = '已投递', delivered_at = ?, delivered_at_unknown = 0, updated_at = ? WHERE id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, now);
            ps.setString(2, now);
            ps.setLong(3, id);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("标记央国企岗位已网申失败 (id={}): {}", id, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean unmarkDelivered(Long id) {
        if (dataSource == null || id == null) return false;
        String now = LocalDateTime.now().toString();
        String sql = "UPDATE soe_data SET delivery_status = '未投递', delivered_at = NULL, delivered_at_unknown = 0, updated_at = ? WHERE id = ?";
        try (Connection conn = dataSource.getConnection();
             PreparedStatement ps = conn.prepareStatement(sql)) {
            ps.setString(1, now);
            ps.setLong(2, id);
            return ps.executeUpdate() > 0;
        } catch (Exception e) {
            log.warn("撤销央国企岗位已网申状态失败 (id={}): {}", id, e.getMessage());
            return false;
        }
    }

    @Override
    public boolean attachTrackId(Long id, Long trackId) {
        return SqlPlatformTableHelper.attachTrackId(dataSource, "soe_data", "id", id, trackId);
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

    public static CanonicalJob toCanonical(SoeJobEntity e) {
        if (e == null) return null;
        String jobKey = (e.getJobKey() != null && !e.getJobKey().isBlank())
                ? e.getJobKey()
                : (e.getId() != null ? "soe:" + e.getId() : "");
        return CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_SOE)
                .id(e.getId())
                .jobKey(jobKey)
                .companyName(JobTextSanitizer.decodeHtmlEntities(e.getCompanyName()))
                .jobName(JobTextSanitizer.decodeHtmlEntities(e.getJobName()))
                .salary(JobTextSanitizer.decodeHtmlEntities(e.getSalary()))
                .location(JobTextSanitizer.decodeHtmlEntities(e.getLocation()))
                .experience(JobTextSanitizer.decodeHtmlEntities(e.getExperience()))
                .degree(JobTextSanitizer.decodeHtmlEntities(e.getDegree()))
                .jobDescription(JobTextSanitizer.decodeHtmlEntities(e.getJobDescription()))
                .jobLabels(JobTextSanitizer.decodeHtmlEntities(e.getJobLabels()))
                .jobUrl(e.getJobUrl())
                .recruitmentStatus(e.getRecruitmentStatus())
                .companyAddress(JobTextSanitizer.decodeHtmlEntities(e.getCompanyAddress()))
                .industry(JobTextSanitizer.decodeHtmlEntities(e.getIndustry()))
                .introduce(JobTextSanitizer.decodeHtmlEntities(e.getIntroduce()))
                .financingStage(e.getCompanyNature())
                .companyScale(e.getCompanyScale())
                .deliveryStatus(e.getDeliveryStatus() != null && !e.getDeliveryStatus().isBlank() ? e.getDeliveryStatus() : "未投递")
                .firstSeenAt(e.getFirstSeenAt() != null ? e.getFirstSeenAt() : e.getCreatedAt())
                .lastSeenAt(e.getLastSeenAt())
                .seenCount(e.getSeenCount())
                .observationStatus(e.getObservationStatus())
                .userIgnored(e.getUserIgnored())
                .userArchived(e.getUserArchived())
                .isBaseline(e.getIsBaseline())
                .closedAt(e.getClosedAt())
                .searchKeywords(e.getSearchKeywords())
                .trackIdsJson(e.getTrackIdsJson())
                .sourceType(CanonicalJob.normalizeSourceType(e.getSourceType()))
                .longitude(e.getLongitude())
                .latitude(e.getLatitude())
                .businessDistrict(e.getBusinessDistrict())
                .geoSource(e.getGeoSource())
                .publishedAt(e.getPublishedAt())
                .deadlineAt(e.getDeadlineAt())
                .recruitmentType(e.getRecruitmentType())
                .majorRequirements(JobTextSanitizer.decodeHtmlEntities(e.getMajorRequirements()))
                .sourceSubPlatform(e.getSourceSubPlatform())
                .officialDomain(e.getOfficialDomain())
                .entryType(e.getEntryType() != null && !e.getEntryType().isBlank() ? e.getEntryType() : "JOB")
                .companyNature(e.getCompanyNature())
                .companyTier(e.getCompanyTier())
                .riskFlagsJson(e.getRiskFlagsJson())
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .build();
    }
}
