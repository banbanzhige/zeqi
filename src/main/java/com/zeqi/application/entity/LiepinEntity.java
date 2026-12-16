package com.zeqi.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 猎聘岗位快照数据实体
 * 保存从猎聘接口获取的有价值字段
 */
@Data
@TableName("liepin_data")
public class LiepinEntity {
    // ========== 岗位字段 ==========
    // 平台原生 job_id 为手动赋值的主键（SQLite BIGINT PRIMARY KEY 另有隐藏 rowid），必须声明 INPUT 防止插入后被回写为 rowid 导致后续详情更新失配
    @TableId(type = IdType.INPUT)
    private Long jobId;           // job.jobId
    private String jobTitle;      // job.title
    private String jobLink;       // job.link
    private String jobSalaryText; // job.salary
    private String jobArea;       // job.dq
    private String jobEduReq;     // job.requireEduLevel
    private String jobExpReq;     // job.requireWorkYears
    private String jobPublishTime;// job.refreshTime

    // ========== 公司字段 ==========
    private Long compId;          // comp.compId
    private String compName;      // comp.compName
    private String compIndustry;  // comp.compIndustry
    private String compScale;     // comp.compScale

    // ========== HR字段 ==========
    private String hrId;          // recruiter.recruiterId
    private String hrName;        // recruiter.recruiterName
    private String hrTitle;       // recruiter.recruiterTitle
    private String hrImId;        // recruiter.imId

    // ========== 投递状态 ==========
    // 是否已投递：0 未投递（默认），1 已投递
    private Integer delivered;
    private String deliveryStatus;
    private LocalDateTime deliveredAt;
    private Integer deliveredAtUnknown;

    // ========== P5 扩展观测/详情/地理字段 ==========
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

    // ========== 系统字段 ==========
    private LocalDateTime createTime;
    private LocalDateTime updateTime;
}
