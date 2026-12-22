package com.zeqi.application.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * Boss黑名单实体类
 */
@Data
@TableName("boss_blacklist")
public class BlacklistEntity {

    /**
     * 主键ID
     */
    @TableId(type = IdType.AUTO)
    private Long id;

    /**
     * 类型：company(公司), job(岗位标题与标签), job_content(岗位正文严查), recruiter(招聘者姓名与职位)
     */
    private String type;

    /**
     * 黑名单值
     */
    private String value;

    /**
     * 创建时间
     */
    private LocalDateTime createdAt;

    /**
     * 更新时间
     */
    private LocalDateTime updatedAt;

    /** M3 可选反馈参数（非数据库列） */
    @TableField(exist = false)
    private String reasonCode;

    @TableField(exist = false)
    private String reasonNote;

    @TableField(exist = false)
    private String platform;

    @TableField(exist = false)
    private Long jobId;

    @TableField(exist = false)
    private Long trackId;
}
