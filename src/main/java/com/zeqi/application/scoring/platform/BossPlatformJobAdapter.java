package com.zeqi.application.scoring.platform;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.service.BossService;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Boss直聘平台适配器。
 */
@Component
@RequiredArgsConstructor
public class BossPlatformJobAdapter implements PlatformJobAdapter {

    private final BossService bossService;

    static final PlatformCapabilities CAPABILITIES = PlatformCapabilities.builder()
            .platform(ScoringModels.PLATFORM_BOSS)
            .displayName("Boss直聘")
            .shortLabel("Boss")
            .deliveryMode(PlatformCapabilities.DELIVERY_CHAT_GREETING)
            .hasHrActiveStatus(true)
            .hasNativeGeoCoords(true)
            .supportsDetailFetch(true)
            .supportsImageResume(true)
            .supportsAutoDeliver(true)
            .supportsSingleDeliver(true)
            .supportsMonitor(true)
            .supportsInterleavedRead(true)
            .scoringEnabled(true)
            .build();

    @Override
    public String platform() {
        return ScoringModels.PLATFORM_BOSS;
    }

    @Override
    public PlatformCapabilities capabilities() {
        return CAPABILITIES;
    }

    @Override
    public List<CanonicalJob> listAllJobs() {
        List<BossJobDataEntity> rows = bossService.listAllBossJobs();
        List<CanonicalJob> result = new ArrayList<>(rows.size());
        for (BossJobDataEntity row : rows) {
            result.add(CanonicalJob.fromBossEntity(row));
        }
        return result;
    }

    @Override
    public CanonicalJob getJobById(Long id) {
        return CanonicalJob.fromBossEntity(bossService.getBossJobById(id));
    }

    @Override
    public boolean updateObservationStatus(Long id, String status) {
        return bossService.updateObservationStatus(id, status);
    }

    @Override
    public List<Long> batchUpdateObservationStatus(List<Long> ids, String status) {
        return bossService.batchUpdateObservationStatus(ids, status);
    }

    @Override
    public SqlPlatformTableHelper.BatchObservationResult batchUpdateObservationStatusDetailed(List<Long> ids, String status) {
        return bossService.batchUpdateObservationStatusDetailed(ids, status);
    }

    @Override
    public List<Long> restoreObservationStates(List<SqlPlatformTableHelper.PriorObservationState> states) {
        return bossService.restoreObservationStates(states);
    }

    @Override
    public Map<String, LocalDateTime> listPlatformFavoriteTimes() {
        return bossService.listPlatformFavoriteTimes();
    }

    @Override
    public boolean markObjectivePlatformClosed(Long id) {
        return bossService.markBossJobClosedWithoutTouchingUpdatedAt(id);
    }

    @Override
    public boolean recordVerifiedActiveObservation(
            Long id, String salary, String experience, String degree,
            String hrActiveStatus, String jobDescription, java.time.LocalDateTime observedAt
    ) {
        return bossService.recordVerifiedActiveObservation(
                id, salary, experience, degree, hrActiveStatus, jobDescription, observedAt
        );
    }

    @Override
    public int refreshObservationStaleness(int warnDays) {
        return bossService.refreshObservationStaleness(warnDays);
    }

    @Override
    public boolean updateGeoFields(Long id, Double longitude, Double latitude, String businessDistrict, String geoSource) {
        BossJobDataEntity row = bossService.getBossJobById(id);
        if (row == null) return false;
        return bossService.updateBossJobGeoById(
                id,
                row.getCompanyAddress(),
                longitude,
                latitude,
                businessDistrict,
                geoSource
        );
    }

    @Override
    public boolean markDelivered(Long id) {
        if (id == null) return false;
        return bossService.updateDeliveryStatusById(id, "已投递");
    }

    @Override
    public boolean unmarkDelivered(Long id) {
        if (id == null) return false;
        return bossService.updateDeliveryStatusById(id, "未投递");
    }

    @Override
    public boolean attachTrackId(Long id, Long trackId) {
        return bossService.attachTrackId(id, trackId);
    }

    @Override
    public Set<String> getBlackCompanies() {
        return bossService.getBlackCompanies();
    }

    @Override
    public Set<String> getBlackJobs() {
        return bossService.getBlackJobs();
    }

    @Override
    public Set<String> getBlackJobContents() {
        return bossService.getBlackJobContents();
    }

    @Override
    public Set<String> getBlackRecruiters() {
        return bossService.getBlackRecruiters();
    }
}
