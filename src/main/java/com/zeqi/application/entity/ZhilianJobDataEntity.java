package com.zeqi.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * zhilian_data 表实体
 */
@Data
@TableName("zhilian_data")
public class ZhilianJobDataEntity {
    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("job_id")
    private String jobId;

    @TableField("job_title")
    private String jobTitle;

    @TableField("job_link")
    private String jobLink;

    @TableField("salary")
    private String salary;

    @TableField("location")
    private String location;

    @TableField("experience")
    private String experience;

    @TableField("degree")
    private String degree;

    @TableField("company_name")
    private String companyName;

    @TableField("company_number")
    private String companyNumber;

    @TableField("delivery_status")
    private String deliveryStatus; // 未投递 / 已投递 / 已过滤 / 投递失败

    @TableField("delivered_at")
    private LocalDateTime deliveredAt;

    @TableField("delivered_at_unknown")
    private Integer deliveredAtUnknown;

    @TableField("industry")
    private String industry;

    @TableField("company_scale")
    private String companyScale;

    @TableField("financing_stage")
    private String financingStage;

    @TableField("company_address")
    private String companyAddress;

    @TableField("introduce")
    private String introduce;

    @TableField("hr_name")
    private String hrName;

    @TableField("hr_title")
    private String hrTitle;

    @TableField("hr_active_status")
    private String hrActiveStatus;

    @TableField("hr_status_observed_at")
    private LocalDateTime hrStatusObservedAt;

    @TableField("job_description")
    private String jobDescription;

    /**
     * 持久化正文完整性标记：1=已获取完整岗位正文（内嵌完整 JD 或详情页补抓成功），0=仅列表摘要/缺失正文，null=历史旧记录。
     * 与 last_detail_fetched_at（仅记录详情尝试冷却时间）严格分离，避免补抓失败把摘要误判为完整正文。
     */
    @TableField("jd_complete")
    private Integer jdComplete;

    public Boolean getDescriptionSummaryOnly() {
        if (jdComplete == null) return null;
        return jdComplete == 0;
    }

    public void setDescriptionSummaryOnly(Boolean summaryOnly) {
        this.jdComplete = summaryOnly == null ? null : (summaryOnly ? 0 : 1);
    }

    @TableField("job_labels")
    private String jobLabels;

    @TableField("recruitment_status")
    private String recruitmentStatus;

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

    @TableField("last_detail_fetched_at")
    private LocalDateTime lastDetailFetchedAt;

    @TableField("last_verified_active_at")
    private LocalDateTime lastVerifiedActiveAt;

    @TableField("closed_at")
    private LocalDateTime closedAt;

    @TableField("search_keywords")
    private String searchKeywords;

    @TableField("track_ids_json")
    private String trackIdsJson;

    @TableField("source_type")
    private String sourceType;

    @TableField("source_expect_id")
    private String sourceExpectId;

    @TableField("source_expect_label")
    private String sourceExpectLabel;

    @TableField("is_platform_favorite")
    private Integer isPlatformFavorite;

    @TableField("longitude")
    private Double longitude;

    @TableField("latitude")
    private Double latitude;

    @TableField("business_district")
    private String businessDistrict;

    @TableField("geo_source")
    private String geoSource;

    @TableField("create_time")
    private LocalDateTime createTime;

    @TableField("update_time")
    private LocalDateTime updateTime;
}
