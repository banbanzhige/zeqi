package com.zeqi.application.scoring.platform;

import com.zeqi.application.entity.BossJobDataEntity;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.service.BossService;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;

/**
 * 跨平台标准岗位视图（CanonicalJob）。
 * <p>
 * 各平台原始表（boss_data / zhilian_data / liepin_data / job51_data）通过各自
 * {@link PlatformJobAdapter} 映射为此统一结构，供 9/10 维打分、市场洞察、AI 深度研判、
 * 地理聚类与投后漏斗共享复用；平台确实采集不到的字段诚实留 null。
 */
@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class CanonicalJob {

    public static final String SOURCE_KEYWORD_SEARCH = "KEYWORD_SEARCH";
    public static final String SOURCE_PLATFORM_EXPECT_FEED = "PLATFORM_EXPECT_FEED";
    public static final String SOURCE_PLATFORM_FAVORITE = "PLATFORM_FAVORITE";
    public static final String SOURCE_SUBSCRIPTION = "SOURCE_SUBSCRIPTION";
    public static final String SOURCE_TARGETED_SEARCH = "TARGETED_SEARCH";

    /** 同一岗位键保留最近观测的行，观测时间相同时按行 ID 决定。 */
    public static <T> List<T> deduplicateByJobKey(
            List<T> jobs, Function<T, String> key, Function<T, LocalDateTime> observationTime, Function<T, Long> id
    ) {
        Comparator<T> byObservation = Comparator.comparing(observationTime, Comparator.nullsFirst(Comparator.naturalOrder()));
        Comparator<T> byRow = byObservation.thenComparingLong(job -> {
            Long rowId = id.apply(job);
            return rowId != null ? rowId : 0L;
        });
        Map<String, T> rows = new LinkedHashMap<>();
        for (T job : jobs) {
            if (job == null) continue;
            String jobKey = key.apply(job);
            if (jobKey == null || jobKey.isBlank()) continue;
            rows.merge(jobKey, job, (previous, next) -> byRow.compare(next, previous) > 0 ? next : previous);
        }
        return new ArrayList<>(rows.values());
    }

    public static LocalDateTime latestObservation(LocalDateTime lastSeen, LocalDateTime firstSeen, LocalDateTime created) {
        LocalDateTime latest = lastSeen;
        if (latest == null || (firstSeen != null && firstSeen.isAfter(latest))) latest = firstSeen;
        if (latest == null || (created != null && created.isAfter(latest))) latest = created;
        return latest;
    }

    public static String normalizeSourceType(String raw) {
        if (raw == null || raw.isBlank()) {
            return SOURCE_KEYWORD_SEARCH;
        }
        String upper = raw.trim().toUpperCase(java.util.Locale.ROOT);
        if (SOURCE_PLATFORM_EXPECT_FEED.equals(upper)) return SOURCE_PLATFORM_EXPECT_FEED;
        if (SOURCE_PLATFORM_FAVORITE.equals(upper)) return SOURCE_PLATFORM_FAVORITE;
        if (SOURCE_SUBSCRIPTION.equals(upper)) return SOURCE_SUBSCRIPTION;
        if (SOURCE_TARGETED_SEARCH.equals(upper)) return SOURCE_TARGETED_SEARCH;
        return SOURCE_KEYWORD_SEARCH;
    }

    public static boolean isPlatformFavorite(Integer favorite, String sourceType) {
        return favorite != null ? favorite == 1 : SOURCE_PLATFORM_FAVORITE.equals(normalizeSourceType(sourceType));
    }

    private String platform;
    private Long id;
    private String jobKey;

    // 核心岗位信息
    private String companyName;
    private String jobName;
    private String salary;
    private String location;
    private String experience;
    private String degree;
    private String jobDescription;
    private String jobLabels;
    private String jobUrl;
    private String recruitmentStatus;

    // 公司信息
    private String companyAddress;
    private String industry;
    private String introduce;
    private String financingStage;
    private String companyScale;
    private String companyNumber;

    // 招聘者信息
    private String hrName;
    private String hrPosition;
    private String hrActiveStatus;
    private LocalDateTime hrStatusObservedAt;

    // 投递与观测生命周期
    private String deliveryStatus;
    private LocalDateTime firstSeenAt;
    private LocalDateTime lastSeenAt;
    private Integer seenCount;
    private String observationStatus;
    private Integer userIgnored;
    private Integer userArchived;
    private Integer isBaseline;
    private Boolean jdComplete;
    private LocalDateTime lastDetailFetchedAt;
    private LocalDateTime lastVerifiedActiveAt;
    private LocalDateTime closedAt;
    private String searchKeywords;
    private String trackIdsJson;
    private String sourceType;
    private String sourceExpectId;
    private String sourceExpectLabel;
    private Integer isPlatformFavorite;

    // 地理信息
    private Double longitude;
    private Double latitude;
    private String businessDistrict;
    private String geoSource;

    // 原始系统时间戳
    private LocalDateTime createdAt;
    private LocalDateTime updatedAt;

    // Boss 专属兼容字段（其他平台为空）
    private String encryptId;
    private String encryptUserId;

    // T-23：央国企招聘专属扩展字段（前 4 商业平台为空）
    private LocalDateTime publishedAt;
    private LocalDateTime deadlineAt;
    private String recruitmentType;
    private String majorRequirements;
    private String sourceSubPlatform;
    private String officialDomain;
    private String entryType;
    private String companyNature;
    private String companyTier;
    private String riskFlagsJson;

    public static CanonicalJob fromBossEntity(BossJobDataEntity e) {
        if (e == null) return null;
        return CanonicalJob.builder()
                .platform(ScoringModels.PLATFORM_BOSS)
                .id(e.getId())
                .jobKey(BossService.buildBossJobKey(e))
                .encryptId(e.getEncryptId())
                .encryptUserId(e.getEncryptUserId())
                .companyName(e.getCompanyName())
                .jobName(e.getJobName())
                .salary(e.getSalary())
                .location(e.getLocation())
                .experience(e.getExperience())
                .degree(e.getDegree())
                .hrName(e.getHrName())
                .hrPosition(e.getHrPosition())
                .hrActiveStatus(e.getHrActiveStatus())
                .hrStatusObservedAt(e.getHrStatusObservedAt())
                .deliveryStatus(e.getDeliveryStatus())
                .jobDescription(e.getJobDescription())
                .jobUrl(e.getJobUrl())
                .recruitmentStatus(e.getRecruitmentStatus())
                .companyAddress(e.getCompanyAddress())
                .industry(e.getIndustry())
                .introduce(e.getIntroduce())
                .financingStage(e.getFinancingStage())
                .companyScale(e.getCompanyScale())
                .firstSeenAt(e.getFirstSeenAt())
                .lastSeenAt(e.getLastSeenAt())
                .seenCount(e.getSeenCount())
                .observationStatus(e.getObservationStatus())
                .userIgnored(e.getUserIgnored())
                .userArchived(e.getUserArchived())
                .jobLabels(e.getJobLabels())
                .longitude(e.getLongitude())
                .latitude(e.getLatitude())
                .businessDistrict(e.getBusinessDistrict())
                .geoSource(e.getGeoSource())
                .lastDetailFetchedAt(e.getLastDetailFetchedAt())
                .lastVerifiedActiveAt(e.getLastVerifiedActiveAt())
                .closedAt(e.getClosedAt())
                .isBaseline(e.getIsBaseline())
                .searchKeywords(e.getSearchKeywords())
                .trackIdsJson(e.getTrackIdsJson())
                .sourceType(normalizeSourceType(e.getSourceType()))
                .sourceExpectId(e.getSourceExpectId())
                .sourceExpectLabel(e.getSourceExpectLabel())
                .isPlatformFavorite(e.getIsPlatformFavorite())
                .createdAt(e.getCreatedAt())
                .updatedAt(e.getUpdatedAt())
                .build();
    }

    /**
     * 投影为兼容现有评分/洞察/AI/地理引擎的统一视图实体。
     * 注意：非 Boss 平台将 canonical jobKey 放入 encryptId、encryptUserId 留空，
     * 这样 {@link BossService#buildBossJobKey(BossJobDataEntity)} 会稳定返回完全一致的 canonical jobKey。
     */
    public BossJobDataEntity toScoringView() {
        BossJobDataEntity v = new BossJobDataEntity();
        v.setId(this.id);
        if (ScoringModels.PLATFORM_BOSS.equals(this.platform)) {
            v.setEncryptId(this.encryptId != null ? this.encryptId : this.jobKey);
            v.setEncryptUserId(this.encryptUserId);
        } else {
            v.setEncryptId(this.jobKey);
            v.setEncryptUserId(null);
        }
        v.setCompanyName(this.companyName);
        v.setJobName(this.jobName);
        v.setSalary(this.salary);
        v.setLocation(this.location);
        v.setExperience(this.experience);
        v.setDegree(this.degree);
        v.setHrName(this.hrName);
        v.setHrPosition(this.hrPosition);
        v.setHrActiveStatus(this.hrActiveStatus);
        v.setHrStatusObservedAt(this.hrStatusObservedAt);
        v.setDeliveryStatus(this.deliveryStatus != null && !this.deliveryStatus.isBlank() ? this.deliveryStatus : "未投递");
        v.setJobDescription(this.jobDescription);
        v.setJobUrl(this.jobUrl);
        v.setRecruitmentStatus(this.recruitmentStatus);
        v.setCompanyAddress(this.companyAddress);
        v.setIndustry(this.industry);
        v.setIntroduce(this.introduce);
        v.setFinancingStage(this.financingStage);
        v.setCompanyScale(this.companyScale);
        v.setFirstSeenAt(this.firstSeenAt);
        v.setLastSeenAt(this.lastSeenAt);
        v.setSeenCount(this.seenCount);
        v.setObservationStatus(this.observationStatus);
        v.setUserIgnored(this.userIgnored);
        v.setUserArchived(this.userArchived);
        v.setJobLabels(this.jobLabels);
        v.setLongitude(this.longitude);
        v.setLatitude(this.latitude);
        v.setBusinessDistrict(this.businessDistrict);
        v.setGeoSource(this.geoSource);
        v.setJdComplete(this.jdComplete);
        v.setLastDetailFetchedAt(this.lastDetailFetchedAt);
        v.setLastVerifiedActiveAt(this.lastVerifiedActiveAt);
        v.setClosedAt(this.closedAt);
        v.setIsBaseline(this.isBaseline);
        v.setSearchKeywords(this.searchKeywords);
        v.setTrackIdsJson(this.trackIdsJson);
        v.setSourceType(normalizeSourceType(this.sourceType));
        v.setSourceExpectId(this.sourceExpectId);
        v.setSourceExpectLabel(this.sourceExpectLabel);
        v.setIsPlatformFavorite(this.isPlatformFavorite);
        v.setPublishedAt(this.publishedAt);
        v.setDeadlineAt(this.deadlineAt);
        v.setRecruitmentType(this.recruitmentType);
        v.setMajorRequirements(this.majorRequirements);
        v.setSourceSubPlatform(this.sourceSubPlatform);
        v.setOfficialDomain(this.officialDomain);
        v.setEntryType(this.entryType);
        v.setCompanyNature(this.companyNature);
        v.setCompanyTier(this.companyTier);
        v.setRiskFlagsJson(this.riskFlagsJson);
        v.setPlatformCompanyNumber(this.companyNumber);
        v.setCreatedAt(this.createdAt);
        v.setUpdatedAt(this.updatedAt);
        return v;
    }
}
