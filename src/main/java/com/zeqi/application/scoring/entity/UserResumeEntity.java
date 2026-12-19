package com.zeqi.application.scoring.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;

import java.time.LocalDateTime;

/**
 * 本地简历档案表实体（支持多版本简历管理，原件保存在 ZEQI_DATA_DIR/resumes 下，不入库不进 JAR）
 */
@Data
@TableName("user_resume")
public class UserResumeEntity {

    @TableId(type = IdType.AUTO)
    private Long id;

    @TableField("title")
    private String title;

    @TableField("file_name")
    private String fileName;

    @TableField("file_ext")
    private String fileExt; // pdf | docx | md | txt

    @TableField("file_size")
    private Long fileSize;

    @TableField("page_count")
    private Integer pageCount;

    @TableField("file_sha256")
    private String fileSha256;

    @TableField("relative_path")
    private String relativePath; // 相对 resolveResumeDir() 路径，如 "1/source.pdf"

    @TableField("image_relative_path")
    private String imageRelativePath; // 该简历专属图片简历相对路径，如 "1/image.png"

    @TableField("role_tags_json")
    private String roleTagsJson; // 主攻方向标签 JSON 数组，供未来多赛道/多线程路由匹配

    @TableField("resume_kind")
    private String resumeKind; // MASTER | TAILORED

    @TableField("parent_resume_id")
    private Long parentResumeId; // 岗位定制版派生自哪份母版

    @TableField("target_platform")
    private String targetPlatform; // boss | liepin | zhilian | 51job | custom
    private String platformSyncSource; // 来源于在线简历同步时才设置

    @TableField("platform_resume_identity")
    private String platformResumeIdentity; // 线上简历的本地指纹，不保存原始编号

    @TableField("target_job_id")
    private Long targetJobId; // 绑定的本地岗位 ID（外部粘贴 JD 时为空）

    @TableField("target_job_title")
    private String targetJobTitle; // 定制目标岗位名称

    @TableField("target_company_name")
    private String targetCompanyName; // 定制目标公司名称

    @TableField("tailor_report_json")
    private String tailorReportJson; // 持久化保存的 AI 岗位优化建议结构化报告 JSON（关键词对齐 / 改写对照 / 排序 / 精简）

    @TableField("target_track_id")
    private Long targetTrackId; // 生成优化建议时所属的求职岗位轨道 ID（可选）

    @TableField("extraction_status")
    private String extractionStatus; // OK | SCANNED_IMAGE_ONLY | FAILED

    @TableField("parse_mode")
    private String parseMode; // AI_STRUCTURED | LOCAL_RULE | RAW_ONLY

    @TableField("model_used")
    private String modelUsed;

    @TableField("raw_text")
    private String rawText;

    @TableField("sanitized_text")
    private String sanitizedText;

    @TableField("structured_markdown")
    private String structuredMarkdown;

    @TableField("summary_text")
    private String summaryText;

    @TableField("parsed_profile_json")
    private String parsedProfileJson;

    @TableField("masked_count")
    private Integer maskedCount;

    @TableField("is_active")
    private Integer isActive;

    @TableField("created_at")
    private LocalDateTime createdAt;

    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
