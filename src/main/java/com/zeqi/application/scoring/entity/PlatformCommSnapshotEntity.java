package com.zeqi.application.scoring.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 跨平台只读沟通与投递进展快照实体（T-16）。
 * 按 (platform, external_thread_key) 唯一锚定各平台的会话或投递反馈记录。
 */
@Data
@TableName("platform_comm_snapshot")
public class PlatformCommSnapshotEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("platform")
    private String platform;

    @TableField("external_thread_key")
    private String externalThreadKey;

    @TableField("external_job_key")
    private String externalJobKey;

    @TableField("matched_job_key")
    private String matchedJobKey;

    @TableField("matched_source_row_id")
    private Long matchedSourceRowId;

    @TableField("company_name")
    private String companyName;

    @TableField("job_name")
    private String jobName;

    @TableField("salary_text")
    private String salaryText;

    @TableField("hr_name")
    private String hrName;

    @TableField("hr_title")
    private String hrTitle;

    /** APPLIED / VIEWED / INTERESTED / REPLIED / INTERVIEW_INVITED / REJECTED */
    @TableField("comm_status")
    private String commStatus;

    @TableField("comm_status_label")
    private String commStatusLabel;

    @TableField("unread_count")
    private Integer unreadCount;

    @TableField("last_message_preview")
    private String lastMessagePreview;

    @TableField("last_message_from_hr")
    private Integer lastMessageFromHr;

    @TableField("last_activity_at")
    private LocalDateTime lastActivityAt;

    @TableField("last_activity_label")
    private String lastActivityLabel;

    @TableField("external_url")
    private String externalUrl;

    /** AUTO_LINKED / CLAIMED / PENDING / DISMISSED */
    @TableField("claim_status")
    private String claimStatus;

    /** 当前聚合快照所属投递批次，与沟通线程身份分开。 */
    @TableField("delivery_event_id")
    private String deliveryEventId;

    @TableField("raw_source")
    private String rawSource;

    /** 是否已核实存在真实聊天会话（多来源合并时独立保留，避免被投递凭证来源覆盖聊天入口） */
    @TableField("has_im_chat")
    private Integer hasImChat;

    /** M4：列表级只读卡片类型 EXCHANGE_CONTACT / RESUME_REQUEST / INTERVIEW_CARD / NONE */
    @TableField("card_type")
    private String cardType;

    /** M4：跟进状态 AWAITING_YOU / AWAITING_HR / FOLLOWUP_DUE / NEEDS_HUMAN / DONE / NONE */
    @TableField("followup_state")
    private String followupState;

    /** M4：1=人工标记锁（需本人处理/已收尾），后台同步不得降级，除非出现更新的 HR 新消息 */
    @TableField("manual_followup_locked")
    private Integer manualFollowupLocked;

    /** 原岗在招核验状态：UNKNOWN / ACTIVE / CLOSED_CONFIRMED / LINK_INVALID */
    @TableField("job_availability_status")
    private String jobAvailabilityStatus;

    /** 原岗在招/停招/失效原因说明（脱敏人话提示） */
    @TableField("job_availability_note")
    private String jobAvailabilityNote;

    /** 最近一次原岗可用性核验时间 */
    @TableField("job_availability_checked_at")
    private LocalDateTime jobAvailabilityCheckedAt;

    /** 0=初始态，1=当前这场面试邀请已由用户确认/排期处理，-1=确认后又收到新一轮正式面试邀约需重新提醒 */
    @TableField("invite_acked")
    private Integer inviteAcked;

    /** 面试判定证据来源：STRUCTURED_CARD / OFFICIAL_LABEL / null（历史旧版未知来源） */
    @TableField("interview_evidence")
    private String interviewEvidence;

    /** 独立面试事件指纹（与普通聊天消息解耦，避免智联/Boss 普通回复干扰新一轮面试判定） */
    @TableField("interview_event_key")
    private String interviewEventKey;

    /** 独立面试事件时间戳（仅反映面试卡片/面试列表本身的时间，不随普通聊天推进） */
    @TableField("interview_event_at")
    private LocalDateTime interviewEventAt;

    @TableField("last_synced_at")
    private LocalDateTime lastSyncedAt;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
