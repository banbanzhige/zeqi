package com.zeqi.application.scoring.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 待确认建议（安全增量）：系统只生成建议，用户确认才生效，可撤销。
 * <p>
 * kind=BLACKLIST_COMPANY：HR 回复「不合适」类状态后，建议把该公司加入黑名单；
 * 确认前绝不写入黑名单。kind=AI_SKIP：AI 判定完全不匹配时建议跳过该岗位；
 * 确认只是标记已知悉，不删岗、不阻止手动投递。
 * 纯本地表，绝不入纯净模板库白名单。
 */
@Data
@TableName("pending_suggestion")
public class PendingSuggestionEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    /** BLACKLIST_COMPANY / AI_SKIP */
    @TableField("kind")
    private String kind;

    @TableField("platform")
    private String platform;

    @TableField("company_name")
    private String companyName;

    @TableField("job_key")
    private String jobKey;

    @TableField("job_name")
    private String jobName;

    /** 建议理由（人话，展示给用户确认时看） */
    @TableField("reason")
    private String reason;

    /** PENDING / CONFIRMED / DISMISSED */
    @TableField("status")
    private String status;

    /** 去重键：同类建议只生成一条，dismiss 后也不重复打扰 */
    @TableField("dedupe_key")
    private String dedupeKey;

    /**
     * 黑名单条目是否由本次确认新建（1=是，撤销时可移除；
     * 0=确认前已存在，多为用户手动添加，撤销绝不误删）。
     */
    @TableField("blacklist_created")
    private Integer blacklistCreated;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
