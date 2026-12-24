package com.zeqi.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * boss_data 表实体
 */
@Data
@TableName("boss_data")
public class BossJobDataEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("encrypt_id")
    private String encryptId;

    @TableField("encrypt_user_id")
    private String encryptUserId;

    @TableField("company_name")
    private String companyName;

    @TableField("job_name")
    private String jobName;

    @TableField("salary")
    private String salary;

    @TableField("location")
    private String location;

    @TableField("experience")
    private String experience;

    @TableField("degree")
    private String degree;

    @TableField("hr_name")
    private String hrName;

    @TableField("hr_position")
    private String hrPosition;

    @TableField("hr_active_status")
    private String hrActiveStatus;

    @TableField("delivery_status")
    private String deliveryStatus; // 默认 未投递 / 已投递 / 已过滤 / 投递失败

    @TableField("job_description")
    private String jobDescription;

    @TableField("job_url")
    private String jobUrl;

    @TableField("recruitment_status")
    private String recruitmentStatus;

    @TableField("company_address")
    private String companyAddress;

    @TableField("industry")
    private String industry;

    @TableField("introduce")
    private String introduce;

    @TableField("financing_stage")
    private String financingStage;

    @TableField("company_scale")
    private String companyScale;

    @TableField("first_seen_at")
    private LocalDateTime firstSeenAt;

    @TableField("last_seen_at")
    private LocalDateTime lastSeenAt;

    @TableField("seen_count")
    private Integer seenCount;

    @TableField("observation_status")
    private String observationStatus; // ACTIVE / UNSEEN_RECENTLY / CLOSED_CONFIRMED / IGNORED

    @TableField("user_ignored")
    private Integer userIgnored; // 0 = 正常, 1 = 用户手动忽略（与平台关闭状态解耦）

    @TableField("job_labels")
    private String jobLabels; // JSON array of job/welfare labels

    @TableField("longitude")
    private Double longitude; // GCJ-02 经度

    @TableField("latitude")
    private Double latitude; // GCJ-02 纬度

    @TableField("business_district")
    private String businessDistrict; // Boss 原生商圈或地理编码补全的商圈名

    @TableField("geo_source")
    private String geoSource; // BOSS_RAW / AMAP_GEOCODE / null

    @TableField("last_detail_fetched_at")
    private LocalDateTime lastDetailFetchedAt; // 最近一次点击详情拉取完整 JD 的时间（用于低风控冷却，含失败尝试）

    @TableField("last_verified_active_at")
    private LocalDateTime lastVerifiedActiveAt; // 最近一次实测原岗详情页明确确认仍在招的时间（不混入失败尝试）

    @TableField("closed_at")
    private LocalDateTime closedAt; // 确认停止招聘/招满的时间（用于计算空置招满周期）

    @TableField("is_baseline")
    private Integer isBaseline; // 1 = 首次建库/新词冷启动基线存量（原发布日未知），0 = 建库后增量新发现

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
    @TableField("user_archived")
    private Integer userArchived;

    @TableField("hr_status_observed_at")
    private LocalDateTime hrStatusObservedAt;

    @TableField("search_keywords")
    private String searchKeywords; // JSON array of search keywords that discovered this job

    @TableField("track_ids_json")
    private String trackIdsJson; // JSON array of job_track IDs that discovered this job

    @TableField("source_type")
    private String sourceType; // KEYWORD_SEARCH / PLATFORM_EXPECT_FEED / PLATFORM_FAVORITE

    @TableField("source_expect_id")
    private String sourceExpectId; // 命中的平台自选期望 ID

    @TableField("source_expect_label")
    private String sourceExpectLabel; // 命中的平台自选期望中文展示名

    @TableField("is_platform_favorite")
    private Integer isPlatformFavorite; // 0 = 否, 1 = 当前在平台收藏/感兴趣列表中

    // T-23：非持久化透传字段（仅由 CanonicalJob.toScoringView() 填充，不动 boss_data 物理表）
    @TableField(exist = false)
    private Boolean jdComplete;

    @TableField(exist = false)
    private LocalDateTime publishedAt;

    @TableField(exist = false)
    private LocalDateTime deadlineAt;

    @TableField(exist = false)
    private String recruitmentType;

    @TableField(exist = false)
    private String majorRequirements;

    @TableField(exist = false)
    private String sourceSubPlatform;

    @TableField(exist = false)
    private String officialDomain;

    @TableField(exist = false)
    private String entryType;

    @TableField(exist = false)
    private String companyNature;

    @TableField(exist = false)
    private String companyTier;

    @TableField(exist = false)
    private String riskFlagsJson;

    @TableField(exist = false)
    private String platformCompanyNumber;
}