package com.zeqi.application.scoring.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 投递后求职漏斗追踪实体（平台无关，支持 Boss / 后续多平台统一复用）。
 */
@Data
@TableName("job_application_tracker")
public class JobApplicationTrackerEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("platform")
    private String platform;

    @TableField("job_key")
    private String jobKey;

    @TableField("source_row_id")
    private Long sourceRowId;

    @TableField("company_name")
    private String companyName;

    @TableField("job_name")
    private String jobName;

    @TableField("stage")
    private String stage;

    @TableField("interview_round")
    private String interviewRound;

    @TableField("next_action_at")
    private String nextActionAt;

    @TableField("salary_notes")
    private String salaryNotes;

    @TableField("user_notes")
    private String userNotes;

    @TableField("applied_at")
    private LocalDateTime appliedAt;

    @TableField("stage_updated_at")
    private LocalDateTime stageUpdatedAt;

    @TableField("removed_at")
    private LocalDateTime removedAt;

    @TableField("track_id")
    private Long trackId; // 投递归属的求职岗位轨道 ID（可选）

    @TableField("resume_sent_status")
    private String resumeSentStatus; // NOT_SENT / IMAGE_SENT / RESUME_SENT（可选）

    @TableField("manual_stage_locked")
    private Integer manualStageLocked; // 1 = 用户手动修改过阶段，自动同步不再覆盖

    @TableField("stage_updated_source")
    private String stageUpdatedSource; // DELIVERY / AUTO_SYNC / MANUAL / CLAIM

    @TableField("rejection_review_json")
    private String rejectionReviewJson; // 面试未通过结构化复盘经验 JSON

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
