package com.zeqi.application.wpin.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * M6：外聘网（wpin）跨境/海外岗位实体（纯个人业务表，不入模板库白名单）。
 */
@Data
@TableName("wpin_data")
public class WpinJobEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("job_key")
    private String jobKey;

    @TableField("external_job_id")
    private String externalJobId;

    @TableField("job_name")
    private String jobName;

    @TableField("company_name")
    private String companyName;

    @TableField("salary")
    private String salary;

    @TableField("location")
    private String location;

    @TableField("country_region")
    private String countryRegion;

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

    @TableField("job_description")
    private String jobDescription;

    @TableField("job_labels")
    private String jobLabels;

    @TableField("visa_support")
    private String visaSupport;

    @TableField("welfare_tags_json")
    private String welfareTagsJson;

    @TableField("risk_flags_json")
    private String riskFlagsJson;

    @TableField("source_url")
    private String sourceUrl;

    @TableField("published_at")
    private String publishedAt;

    @TableField("recruitment_status")
    private String recruitmentStatus;

    @TableField("hr_active_status")
    private String hrActiveStatus;

    @TableField("hr_status_observed_at")
    private LocalDateTime hrStatusObservedAt;

    @TableField("is_platform_favorite")
    private Integer isPlatformFavorite;

    @TableField("source_expect_id")
    private String sourceExpectId;

    @TableField("source_expect_label")
    private String sourceExpectLabel;

    @TableField("delivery_status")
    private String deliveryStatus;

    @TableField("delivered_at")
    private LocalDateTime deliveredAt;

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

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
