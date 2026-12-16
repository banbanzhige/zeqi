package com.zeqi.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 51job 岗位快照数据实体
 * 保存从 51job 搜索接口返回的有价值字段
 */
@Data
@TableName("job51_data")
public class Job51Entity {
    // 岗位字段（平台原生 job_id 手动赋值，必须声明 INPUT 防止插入后被 SQLite rowid 覆写）
    @TableId(type = IdType.INPUT)
    private Long jobId;
    private String jobTitle;
    private String jobLink;
    private String jobSalaryText;
    private String jobArea;
    private String jobEduReq;
    private String jobExpReq;
    private String jobPublishTime;

    // 公司/HR字段
    private Long compId;
    private String compName;
    private String compIndustry;
    private String compScale;
    private String hrId;
    private String hrName;
    private String hrTitle;

    // 状态与时间戳
    private Integer delivered; // 0=未投递 1=已投递
    private String deliveryStatus;
    private LocalDateTime deliveredAt;
    private Integer deliveredAtUnknown;

    // P5 扩展观测/详情/地理字段
    private String financingStage;
    private String companyAddress;
    private String introduce;
    private String hrActiveStatus;
    private LocalDateTime hrStatusObservedAt;
    private String jobDescription;
    private String jobLabels;
    private String recruitmentStatus;
    private LocalDateTime firstSeenAt;
    private LocalDateTime lastSeenAt;
    private Integer seenCount;
    private String observationStatus;
    private Integer userIgnored;
    private Integer userArchived;
    private Integer isBaseline;
    private LocalDateTime lastDetailFetchedAt;
    private LocalDateTime lastVerifiedActiveAt;
    private LocalDateTime closedAt;
    private String searchKeywords;
    private String trackIdsJson;
    private String sourceType;
    private String sourceExpectId;
    private String sourceExpectLabel;
    private Integer isPlatformFavorite;
    private Double longitude;
    private Double latitude;
    private String businessDistrict;
    private String geoSource;

    private String createTime;
    private String updateTime;
}