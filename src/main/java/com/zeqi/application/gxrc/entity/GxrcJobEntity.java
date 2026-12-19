package com.zeqi.application.gxrc.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 广西人才网（gxrc）岗位主表实体（个人业务表，严禁加入模板库保留白名单）。
 */
@Data
@TableName("gxrc_data")
public class GxrcJobEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("job_key")
    private String jobKey;

    @TableField("external_job_id")
    private String externalJobId;

    @TableField("numeric_position_id")
    private String numericPositionId;

    @TableField("numeric_enterprise_id")
    private String numericEnterpriseId;

    @TableField("enterprise_guid")
    private String enterpriseGuid;

    @TableField("job_name")
    private String jobName;

    @TableField("company_name")
    private String companyName;

    @TableField("salary")
    private String salary;

    @TableField("city_code")
    private String cityCode;

    @TableField("district_code")
    private String districtCode;

    @TableField("location")
    private String location;

    @TableField("experience")
    private String experience;

    @TableField("degree")
    private String degree;

    @TableField("industry")
    private String industry;

    @TableField("company_scale")
    private String companyScale;

    @TableField("company_nature")
    private String companyNature;

    @TableField("company_address")
    private String companyAddress;

    @TableField("contact_address")
    private String contactAddress;

    @TableField("introduce")
    private String introduce;

    @TableField("job_description")
    private String jobDescription;

    @TableField("job_labels")
    private String jobLabels;

    @TableField("welfare_tags_json")
    private String welfareTagsJson;

    @TableField("major_requirements")
    private String majorRequirements;

    @TableField("recruitment_type")
    private String recruitmentType;

    @TableField("source_url")
    private String sourceUrl;

    @TableField("published_at")
    private String publishedAt;

    @TableField("jd_complete")
    private Integer jdComplete;

    @TableField("recruitment_status")
    private String recruitmentStatus;

    @TableField("hr_name")
    private String hrName;

    @TableField("hr_active_status")
    private String hrActiveStatus;

    @TableField("hr_status_observed_at")
    private LocalDateTime hrStatusObservedAt;

    @TableField("longitude")
    private Double longitude;

    @TableField("latitude")
    private Double latitude;

    @TableField("business_district")
    private String businessDistrict;

    @TableField("geo_source")
    private String geoSource;

    @TableField("is_platform_favorite")
    private Integer isPlatformFavorite;

    @TableField("platform_favorited_at")
    private String platformFavoritedAt;

    @TableField("source_expect_id")
    private String sourceExpectId;

    @TableField("source_expect_label")
    private String sourceExpectLabel;

    @TableField("delivery_status")
    private String deliveryStatus;

    /** 保留平台实际时间精度（yyyy-MM-dd 或 yyyy-MM-ddTHH:mm:ss），不补造零点时间。 */
    @TableField("delivered_at")
    private String deliveredAt;

    /** DATE / DATETIME / UNKNOWN */
    @TableField("delivered_at_precision")
    private String deliveredAtPrecision;

    @TableField("delivered_at_unknown")
    private Integer deliveredAtUnknown;

    @TableField("first_seen_at")
    private LocalDateTime firstSeenAt;

    @TableField("last_seen_at")
    private LocalDateTime lastSeenAt;

    @TableField("seen_count")
    private Integer seenCount;

    @TableField("observation_status")
    private String observationStatus;

    @TableField("user_ignored")
    private Integer userIgnored;

    @TableField("user_archived")
    private Integer userArchived;

    @TableField("is_baseline")
    private Integer isBaseline;

    @TableField("closed_at")
    private LocalDateTime closedAt;

    @TableField("last_detail_fetched_at")
    private LocalDateTime lastDetailFetchedAt;

    @TableField("last_verified_active_at")
    private LocalDateTime lastVerifiedActiveAt;

    @TableField("search_keywords")
    private String searchKeywords;

    @TableField("track_ids_json")
    private String trackIdsJson;

    @TableField("source_type")
    private String sourceType;

    @TableField("created_at")
    private LocalDateTime createdAt;

    /** 监控复扫严禁修改，仅新建和主动投递状态变更时写入。 */
    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
