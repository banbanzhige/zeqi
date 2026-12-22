package com.zeqi.application.scoring.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * AI 深度后分析任务队列实体（Phase 3 启用，Phase 1A 先行建表保证 schema 稳定）
 */
@Data
@TableName("job_analysis_task")
public class JobAnalysisTaskEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("platform")
    private String platform;

    @TableField("source_row_id")
    private Long sourceRowId;

    @TableField("job_key")
    private String jobKey;

    @TableField("track_id")
    private Long trackId; // 触发分析的求职岗位轨道 ID（默认 1）

    @TableField("company_name")
    private String companyName;

    @TableField("job_name")
    private String jobName;

    @TableField("status")
    private String status;

    @TableField("task_source")
    private String taskSource;

    @TableField("priority")
    private Integer priority;

    @TableField("force_refresh_company")
    private Integer forceRefreshCompany;

    @TableField("error_message")
    private String errorMessage;

    @TableField("retry_count")
    private Integer retryCount;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("started_at")
    private LocalDateTime startedAt;

    @TableField("last_attempt_at")
    private LocalDateTime lastAttemptAt;

    @TableField("finished_at")
    private LocalDateTime finishedAt;
}
