package com.zeqi.application.gxrc.entity;

import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 广西人才网（gxrc）单行采集与巡检配置表实体（id = 1；个人业务表，严禁加入模板库保留白名单）。
 */
@Data
@TableName("gxrc_config")
public class GxrcConfigEntity {

    @TableId
    private Long id;

    @TableField("monitor_enabled")
    private Integer monitorEnabled;

    @TableField("monitor_interval_minutes")
    private Integer monitorIntervalMinutes;

    @TableField("monitor_active_hours")
    private String monitorActiveHours;

    @TableField("keywords_json")
    private String keywordsJson;

    @TableField("target_cities_json")
    private String targetCitiesJson;

    @TableField("target_districts_json")
    private String targetDistrictsJson;

    @TableField("order_type")
    private Integer orderType;

    @TableField("work_property")
    private Integer workProperty;

    @TableField("salary_codes_json")
    private String salaryCodesJson;

    @TableField("degree_code")
    private Integer degreeCode;

    @TableField("work_age")
    private String workAge;

    @TableField("first_day")
    private String firstDay;

    @TableField("enterprise_properties_json")
    private String enterprisePropertiesJson;

    @TableField("welfares_json")
    private String welfaresJson;

    @TableField("employee_numbers_json")
    private String employeeNumbersJson;

    @TableField("emergency_only")
    private Integer emergencyOnly;

    @TableField("only_online_hr")
    private Integer onlyOnlineHr;

    @TableField("max_jobs_per_keyword")
    private Integer maxJobsPerKeyword;

    @TableField("detail_budget_per_run")
    private Integer detailBudgetPerRun;

    @TableField("daily_detail_budget")
    private Integer dailyDetailBudget;

    @TableField("daily_detail_used")
    private Integer dailyDetailUsed;

    @TableField("daily_detail_date")
    private String dailyDetailDate;

    @TableField("pending_queue_limit")
    private Integer pendingQueueLimit;

    @TableField("pending_queue_resume_limit")
    private Integer pendingQueueResumeLimit;

    @TableField("enable_expect_feed")
    private Integer enableExpectFeed;

    @TableField("enable_keyword_search")
    private Integer enableKeywordSearch;

    @TableField("monitor_max_scan")
    private Integer monitorMaxScan;

    @TableField("full_max_scan")
    private Integer fullMaxScan;

    /** 本地不可逆账号指纹（SHA-256），仅用于切号守卫，绝不存明文账号标识。 */
    @TableField("account_fingerprint")
    private String accountFingerprint;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
