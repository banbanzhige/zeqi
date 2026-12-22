package com.zeqi.application.scoring.controller;

import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.scoring.dto.ResumeModels;
import com.zeqi.application.scoring.dto.ScoringModels;
import jakarta.servlet.http.HttpServletRequest;
import com.zeqi.application.scoring.service.OnboardingTaskService;
import com.zeqi.application.scoring.service.ResumeSanitizer;
import com.zeqi.application.scoring.service.ResumeTailorService;
import com.zeqi.application.scoring.service.UserResumeService;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.CrossOrigin;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.ModelAttribute;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.HandlerMapping;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NoSuchElementException;

/**
 * 本地简历档案中心 REST 接口（/api/resumes/*）
 */
@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/resumes")
@RequiredArgsConstructor
public class ResumeController {

    private final UserResumeService userResumeService;

    @Autowired(required = false)
    private ResumeTailorService resumeTailorService;

    @Autowired(required = false)
    private OnboardingTaskService onboardingTaskService;

    /**
     * 上传简历并执行本地提取 + 隐私脱敏 + 双轨结构化识别（绝不自动覆盖用户偏好表单）。
     */
    @PostMapping(value = "/upload", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadResume(
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "title", required = false) String title,
            @RequestParam(value = "useAi", required = false, defaultValue = "true") boolean useAi,
            @RequestParam(value = "forceDuplicate", required = false, defaultValue = "false") boolean forceDuplicate
    ) {
        try {
            UserResumeService.UploadResumeResult result =
                    userResumeService.uploadResume(file, title, useAi, forceDuplicate);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", result.resume());
            resp.put("duplicateOf", result.duplicateOf());
            resp.put("reusedExisting", result.reusedExisting());
            resp.put("aiConfigured", userResumeService.isAiConfigured());
            resp.put("extractionStatus", result.extractionStatus());
            resp.put("parseMode", result.parseMode());
            resp.put("sanitizeSummary", result.sanitizeSummary());
            resp.put("draft", result.draft());
            resp.put("sanitizedText", result.sanitizedText());
            resp.put("warnings", result.warnings());
            resp.put("message", buildUploadSuccessMessage(result));
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("上传并解析简历失败", e);
            return ResponseEntity.internalServerError().body(errorBody("简历处理失败：" + e.getMessage()));
        }
    }

    /**
     * 原地上传新版文件升级已有本地母版（保留原 ID、默认状态、求职方向绑定、打招呼简介及衍生优化稿关联）。
     */
    @PostMapping(value = "/{id}/replace-file", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> replaceMasterFile(
            @PathVariable Long id,
            @RequestParam("file") MultipartFile file,
            @RequestParam(value = "useAi", required = false, defaultValue = "false") boolean useAi
    ) {
        try {
            UserResumeService.ReplaceMasterFileResult replaced =
                    userResumeService.replaceMasterFile(id, file, useAi);
            UserResumeService.UploadResumeResult result = replaced.upload();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", result.resume());
            resp.put("aiConfigured", userResumeService.isAiConfigured());
            resp.put("extractionStatus", result.extractionStatus());
            resp.put("parseMode", result.parseMode());
            resp.put("sanitizeSummary", result.sanitizeSummary());
            resp.put("draft", result.draft());
            resp.put("sanitizedText", result.sanitizedText());
            resp.put("warnings", result.warnings());
            resp.put("imageRefreshed", replaced.imageRefreshed());
            resp.put("staleImageCleared", replaced.staleImageCleared());
            String baseMsg;
            if (replaced.imageRefreshed()) {
                baseMsg = "已原地替换母版原件并自动刷新配套图片简历（保留原求职方向绑定与打招呼简介）";
            } else if (replaced.staleImageCleared()) {
                baseMsg = "已原地替换母版原件（保留原求职方向绑定与打招呼简介），并已自动清除旧版配套图片简历以防错发，如需 Boss 图简请前往「图片与原件」重新生成或上传";
            } else {
                baseMsg = "已原地替换母版原件（保留原求职方向绑定与打招呼简介）";
            }
            resp.put("message", baseMsg + "；如需同步线上，请记得前往对应招聘平台更换「附件简历」。");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("原地替换母版原件失败 (id={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("替换母版原件失败：" + e.getMessage()));
        }
    }

    /**
     * 获取已上传的本地简历档案列表及当前激活项。
     */
    @GetMapping
    public ResponseEntity<Map<String, Object>> listResumes() {
        int syncedFromAdvisor = 0;
        if (resumeTailorService != null) {
            syncedFromAdvisor = resumeTailorService.syncMissingAdvisorTailors();
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("resumes", userResumeService.listResumes());
        resp.put("activeResumeId", userResumeService.getCurrentProfileActiveResumeId());
        resp.put("maxCount", ResumeModels.MAX_RESUME_COUNT);
        resp.put("maxTailoredCount", ResumeModels.MAX_TAILORED_RESUME_COUNT);
        resp.put("masterCount", userResumeService.countMasterResumes());
        resp.put("tailoredCount", userResumeService.countTailoredResumes());
        resp.put("syncedFromAdvisor", syncedFromAdvisor);
        resp.put("aiConfigured", userResumeService.isAiConfigured());
        resp.put("resumeSyncSupportedPlatforms", userResumeService.listResumeSyncSupportedPlatforms());
        return ResponseEntity.ok(resp);
    }

    /**
     * 查询已支持在线简历只读同步的平台能力清单。
     */
    @GetMapping("/platform-sync/capabilities")
    public ResponseEntity<Map<String, Object>> getPlatformResumeSyncCapabilities() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("supportedPlatforms", userResumeService.listResumeSyncSupportedPlatforms());
        resp.put("aiConfigured", userResumeService.isAiConfigured());
        return ResponseEntity.ok(resp);
    }

    /**
     * 从指定招聘平台只读同步在线简历 -> 本地脱敏 -> AI/本地解析 -> 幂等入库为本地母版简历。
     */
    @ModelAttribute
    void requireLocalOnlineResumeSync(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null || !pattern.toString().startsWith("/api/resumes/sync-platform/")) return;
        LocalAccessGuard.requireLocalAccess(request, "在线简历同步仅支持本机或已解锁的访问会话");
    }

    @GetMapping("/sync-platform/{platform}/review")
    public ResponseEntity<Map<String, Object>> pendingReview(@PathVariable String platform) {
        final String normalizedPlatform;
        try {
            normalizedPlatform = ScoringModels.normalizePlatform(platform);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        }
        var result = userResumeService.getPendingResumeReview(normalizedPlatform);
        if (result == null) return ResponseEntity.status(HttpStatus.GONE)
                .body(errorBody("待核对内容已过期，请从对应平台重新同步"));
        var body = buildResumeSyncResponse(result);
        var task = onboardingTaskService == null ? null : onboardingTaskService.getSnapshot().resumeSyncs().get(normalizedPlatform);
        body.put("useAi", task != null && task.useAi());
        return ResponseEntity.ok().cacheControl(org.springframework.http.CacheControl.noStore()).body(body);
    }

    @PostMapping("/sync-platform/{platform}")
    public ResponseEntity<Map<String, Object>> syncPlatformOnlineResume(
            @PathVariable String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        boolean useAi = body != null && Boolean.TRUE.equals(body.get("useAi"));
        boolean async = body != null && Boolean.TRUE.equals(body.get("async"));
        String reviewToken = body != null && body.get("reviewToken") instanceof String token ? token : null;
        List<Long> autoFillTrackIds = parseTrackIdList(body != null ? body.get("autoFillTrackIds") : null);
        try {
            if (onboardingTaskService != null) {
                if (async) {
                    var launched = onboardingTaskService.startResumeSyncAsync(platform, useAi, autoFillTrackIds);
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("success", true);
                    resp.put("accepted", launched.accepted());
                    resp.put("alreadyRunning", launched.alreadyRunning());
                    resp.put("platform", launched.task() != null ? launched.task().platform() : platform);
                    resp.put("task", launched.task());
                    resp.put("snapshot", onboardingTaskService.getSnapshot());
                    resp.put("message", launched.message());
                    return ResponseEntity.status(HttpStatus.ACCEPTED).body(resp);
                }
                var outcome = reviewToken == null
                        ? onboardingTaskService.runResumeSyncBlocking(platform, useAi, autoFillTrackIds)
                        : onboardingTaskService.runResumeSyncBlocking(platform, useAi, autoFillTrackIds, reviewToken);
                if (outcome.alreadyRunning()) {
                    Map<String, Object> resp = new LinkedHashMap<>();
                    resp.put("success", false);
                    resp.put("skipped", true);
                    resp.put("alreadyRunning", true);
                    resp.put("platform", outcome.task() != null ? outcome.task().platform() : platform);
                    resp.put("task", outcome.task());
                    resp.put("message", outcome.task() != null && outcome.task().message() != null
                            ? outcome.task().message()
                            : "正在同步该平台在线简历，请稍候");
                    return ResponseEntity.status(HttpStatus.CONFLICT).body(resp);
                }
                Map<String, Object> resp = buildResumeSyncResponse(outcome.result());
                resp.put("task", outcome.task());
                return ResponseEntity.ok(resp);
            }
            UserResumeService.PlatformResumeSyncResult res = reviewToken == null
                    ? userResumeService.syncPlatformOnlineResume(platform, useAi)
                    : userResumeService.syncPlatformOnlineResume(platform, useAi, null, reviewToken);
            return ResponseEntity.ok(buildResumeSyncResponse(res));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("同步平台 {} 在线简历失败", platform, e);
            return ResponseEntity.internalServerError().body(errorBody("同步平台在线简历失败：" + e.getMessage()));
        }
    }

    /**
     * 为正在进行中的平台在线简历同步任务挂载「完成后自动填充已选方向」；若刚完成且 triggerIfCompleted=true 则立即启动填充。
     */
    @PostMapping("/sync-platform/{platform}/auto-fill")
    public ResponseEntity<Map<String, Object>> attachAutoFillToResumeSync(
            @PathVariable String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        if (onboardingTaskService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(errorBody("后台任务协调器未就绪"));
        }
        try {
            List<Long> trackIds = parseTrackIdList(body != null ? body.get("trackIds") : null);
            boolean useAi = body != null && Boolean.TRUE.equals(body.get("useAi"));
            boolean triggerIfCompleted = body == null || !Boolean.FALSE.equals(body.get("triggerIfCompleted"));
            var outcome = onboardingTaskService.attachAutoFillToResumeSync(platform, trackIds, useAi, triggerIfCompleted);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("attached", outcome.attached());
            resp.put("alreadyCompleted", outcome.alreadyCompleted());
            resp.put("triggeredNow", outcome.triggeredNow());
            resp.put("resumeId", outcome.resumeId());
            resp.put("resumeTask", outcome.resumeTask());
            resp.put("smartFillTask", outcome.smartFillTask());
            resp.put("snapshot", onboardingTaskService.getSnapshot());
            resp.put("message", outcome.message());
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        }
    }

    /**
     * 查询当前新手引导/简历同步与方向智能填充的实时后台状态与最近一次结果（切页或重开向导时恢复展示）。
     */
    @GetMapping("/onboarding-tasks")
    public ResponseEntity<Map<String, Object>> getOnboardingTasks() {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("snapshot", onboardingTaskService != null ? onboardingTaskService.getSnapshot() : null);
        return ResponseEntity.ok(resp);
    }

    /**
     * 清除已结束（非运行中）的简历同步或智能填充提示结果。
     */
    @PostMapping("/onboarding-tasks/dismiss")
    public ResponseEntity<Map<String, Object>> dismissOnboardingTasks(
            @RequestBody(required = false) Map<String, Object> body
    ) {
        String kind = body != null && body.get("kind") != null ? String.valueOf(body.get("kind")) : "all";
        String platform = body != null && body.get("platform") != null ? String.valueOf(body.get("platform")) : null;
        try {
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("snapshot", onboardingTaskService != null
                    ? onboardingTaskService.dismissCompleted(kind, platform) : null);
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        }
    }

    private static Map<String, Object> buildResumeSyncResponse(UserResumeService.PlatformResumeSyncResult res) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", res.success());
        resp.put("platform", res.platform());
        if (res.reviewToken() != null) {
            resp.put("reviewToken", res.reviewToken());
            resp.put("previousText", res.previousText());
        }
        resp.put("status", res.status());
        resp.put("message", res.message());
        resp.put("resume", res.resume());
        resp.put("draft", res.draft());
        resp.put("sanitizedText", res.sanitizedText());
        resp.put("summaryText", res.summaryText());
        resp.put("sanitizeSummary", res.sanitizeSummary());
        resp.put("warnings", res.warnings());
        resp.put("reusedExisting", res.reusedExisting());
        resp.put("detectedAttachments", res.detectedAttachments());
        resp.put("staleAiReportsMarked", res.staleAiReportsMarked());
        return resp;
    }

    private static List<Long> parseTrackIdList(Object raw) {
        if (!(raw instanceof List<?> items) || items.isEmpty()) return List.of();
        List<Long> ids = new ArrayList<>();
        for (Object item : items) {
            if (item instanceof Number n) {
                if (n.longValue() > 0) ids.add(n.longValue());
            } else if (item != null) {
                try {
                    long parsed = Long.parseLong(String.valueOf(item).trim());
                    if (parsed > 0) ids.add(parsed);
                } catch (NumberFormatException ignored) {
                }
            }
        }
        return OnboardingTaskService.sanitizeIds(ids);
    }

    /**
     * 「平台在线简历 vs 本地母版简历」一致性体检与 1 分钟更新清单（0-Key 可用，配模型自动 AI 增强）。
     */
    @PostMapping("/compare-online")
    public ResponseEntity<Map<String, Object>> compareOnlineResumeWithMaster(
            @RequestBody(required = false) ResumeModels.OnlineResumeCompareRequest req
    ) {
        try {
            ResumeModels.OnlineResumeCompareResponse result = userResumeService.compareOnlineResumeWithMaster(req);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("report", result);
            resp.put("message", result.getExecutiveSummary());
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("在线简历一致性体检失败", e);
            return ResponseEntity.internalServerError().body(errorBody("在线简历一致性体检失败：" + e.getMessage()));
        }
    }

    /**
     * HR 第一眼黄金区（150 字「个人优势」）诊断与定向改写（零编造，0-Key 可用，配模型出双版本）。
     */
    @PostMapping("/{id}/optimize-advantage")
    public ResponseEntity<Map<String, Object>> optimizeOnlineAdvantage(
            @PathVariable Long id,
            @RequestBody(required = false) ResumeModels.OptimizeAdvantageRequest req
    ) {
        try {
            ResumeModels.OptimizeAdvantageResponse result = userResumeService.optimizeOnlineAdvantage(id, req);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("result", result);
            resp.put("message", "已生成 HR 首屏「个人优势」优化方案");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException | NoSuchElementException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("优化个人优势失败: id={}", id, e);
            return ResponseEntity.internalServerError().body(errorBody("优化个人优势失败：" + e.getMessage()));
        }
    }

    /**
     * 批量删除多份简历档案（供岗位定制库批量清理已停招/过期版本使用）。
     */
    @PostMapping("/batch-delete")
    public ResponseEntity<Map<String, Object>> batchDeleteResumes(
            @RequestBody(required = false) Map<String, Object> body
    ) {
        try {
            java.util.List<Long> ids = new java.util.ArrayList<>();
            if (body != null && body.get("ids") instanceof java.util.List<?> rawIds) {
                for (Object item : rawIds) {
                    if (item instanceof Number n) {
                        ids.add(n.longValue());
                    } else if (item != null) {
                        try {
                            ids.add(Long.parseLong(String.valueOf(item).trim()));
                        } catch (NumberFormatException ignore) {}
                    }
                }
            }
            if (ids.isEmpty()) {
                return ResponseEntity.badRequest().body(errorBody("请先选择要删除的简历版本"));
            }
            java.util.List<Long> deleted = userResumeService.deleteResumesBatch(ids);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("deletedIds", deleted);
            resp.put("deletedCount", deleted.size());
            resp.put("message", "已批量清理 " + deleted.size() + " 份简历版本");
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("批量删除简历失败", e);
            return ResponseEntity.internalServerError().body(errorBody("批量清理失败：" + e.getMessage()));
        }
    }

    /**
     * 在线新建空白 / 自定义 Markdown 简历母版（无需先准备本地文件）。
     */
    @PostMapping("/blank")
    public ResponseEntity<Map<String, Object>> createBlankResume(
            @RequestBody(required = false) ResumeModels.CreateBlankResumeRequest body
    ) {
        try {
            UserResumeService.ResumeDetailResult detail = userResumeService.createBlankResume(body);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", detail.resume());
            resp.put("draft", detail.draft());
            resp.put("sanitizedText", detail.sanitizedText());
            resp.put("summaryText", detail.summaryText());
            resp.put("sanitizeSummary", detail.sanitizeSummary());
            resp.put("warnings", detail.warnings());
            resp.put("message", "已新建简历模板，可以开始编辑");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("新建空白简历失败", e);
            return ResponseEntity.internalServerError().body(errorBody("新建简历失败：" + e.getMessage()));
        }
    }

    /**
     * 一键复制/派生简历版本（0 Token 消耗，保留画像、项目块、正文与配套图片）。
     */
    @PostMapping("/{id}/duplicate")
    public ResponseEntity<Map<String, Object>> duplicateResume(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, String> body
    ) {
        try {
            String customTitle = body != null ? body.get("title") : null;
            UserResumeService.ResumeDetailResult detail = userResumeService.duplicateResume(id, customTitle);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", detail.resume());
            resp.put("draft", detail.draft());
            resp.put("sanitizedText", detail.sanitizedText());
            resp.put("summaryText", detail.summaryText());
            resp.put("sanitizeSummary", detail.sanitizeSummary());
            resp.put("warnings", detail.warnings());
            resp.put("message", "已复制为新版本");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("复制简历版本失败 (id={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("复制简历失败：" + e.getMessage()));
        }
    }

    /**
     * 全面自由编辑简历内容（标题、打招呼简介、方向标签、结构化画像、项目块、Markdown 正文）。
     */
    @PutMapping("/{id}/content")
    public ResponseEntity<Map<String, Object>> updateResumeContent(
            @PathVariable Long id,
            @RequestBody ResumeModels.UpdateResumeContentRequest body
    ) {
        try {
            UserResumeService.ResumeDetailResult detail = userResumeService.updateResumeContent(id, body);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", detail.resume());
            resp.put("draft", detail.draft());
            resp.put("sanitizedText", detail.sanitizedText());
            resp.put("summaryText", detail.summaryText());
            resp.put("sanitizeSummary", detail.sanitizeSummary());
            resp.put("warnings", detail.warnings());
            resp.put("message", "已保存简历修改");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("保存简历编辑内容失败 (id={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("保存编辑内容失败：" + e.getMessage()));
        }
    }

    /**
     * 将当前简历的 Markdown 正文直接渲染为高清 Boss 图片简历（无需先导出 PDF）。
     * 支持可选传入仅本次渲染在内存中生效的本机抬头联系方式（不落库、不外发 AI）。
     */
    @PostMapping("/{id}/render-markdown-image")
    public ResponseEntity<Map<String, Object>> renderMarkdownToBossImage(
            @PathVariable Long id,
            @RequestBody(required = false) ResumeModels.RenderMarkdownImageRequest body
    ) {
        try {
            ResumeModels.LocalContactHeaderDto contactHeader = body != null ? body.getContactHeader() : null;
            UserResumeService.SyncBossImageResult result = userResumeService.renderMarkdownToBossImage(id, contactHeader);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", result.resume());
            resp.put("resumeImage", result.resumeImage());
            resp.put("width", result.width());
            resp.put("height", result.height());
            resp.put("format", result.format());
            resp.put("sizeBytes", result.sizeBytes());
            boolean hasContact = contactHeader != null && contactHeader.hasAny();
            resp.put("message", String.format(
                    "已根据当前简历正文渲染生成高清图片简历（%d×%d %s%s）",
                    result.width(), result.height(), result.format().toUpperCase(),
                    hasContact ? "，已代入本机抬头资料" : ""
            ));
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("正文渲染图片简历失败 (id={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("正文渲染图片失败：" + e.getMessage()));
        }
    }

    /**
     * 可选：由 AI 将来源母版完整履历与当前优化建议零编造融合为干净、连贯的可投递定制版完整简历。
     */
    @PostMapping("/{id}/compose-tailored-markdown")
    public ResponseEntity<Map<String, Object>> composeTailoredMarkdown(
            @PathVariable Long id,
            @RequestBody(required = false) ResumeModels.ComposeTailoredMarkdownRequest body
    ) {
        if (resumeTailorService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(errorBody("AI 简历融合组件未启用"));
        }
        try {
            UserResumeService.ResumeDetailResult detail = resumeTailorService.composeTailoredMarkdownWithAi(id, body);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", detail.resume());
            resp.put("draft", detail.draft());
            resp.put("sanitizedText", detail.sanitizedText());
            resp.put("summaryText", detail.summaryText());
            resp.put("sanitizeSummary", detail.sanitizeSummary());
            resp.put("warnings", detail.warnings());
            resp.put("tailorReport", detail.tailorReport());
            resp.put("message", "已由 AI 零编造融合为完整定制版简历，可直接预览、存 PDF、导出 .md 或生成图片简历");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (IllegalStateException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("AI 融合定制版完整简历失败 (id={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("AI 融合定制版简历失败：" + e.getMessage()));
        }
    }

    /**
     * 获取供「AI 岗位定制」工作台选择的本地岗位候选清单。
     */
    @GetMapping("/tailor-jobs")
    public ResponseEntity<Map<String, Object>> listTailorJobs(
            @RequestParam(value = "platform", required = false, defaultValue = "all") String platform,
            @RequestParam(value = "q", required = false) String query,
            @RequestParam(value = "limit", required = false, defaultValue = "60") int limit,
            @RequestParam(required = false) String pinPlatform,
            @RequestParam(required = false) Long pinJobId
    ) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("jobs", resumeTailorService != null
                ? resumeTailorService.listTailorJobCandidates(platform, query, limit, pinPlatform, pinJobId)
                : java.util.Collections.emptyList());
        return ResponseEntity.ok(resp);
    }

    /**
     * 基于指定简历母版 + 目标岗位（或粘贴 JD）调用 AI 生成岗位定制优化方案。
     */
    @PostMapping("/{id}/tailor")
    public ResponseEntity<Map<String, Object>> tailorResume(
            @PathVariable Long id,
            @RequestBody ResumeModels.TailorResumeRequest body
    ) {
        if (resumeTailorService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(errorBody("AI 岗位定制服务尚未初始化"));
        }
        try {
            return savedTailorResponse(resumeTailorService.tailorResume(id, body));
        } catch (ResumeTailorService.SuggestionSaveException e) {
            return tailorSaveFailure(e);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("AI 岗位定制简历失败 (resumeId={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("AI 岗位定制失败：" + e.getMessage()));
        }
    }

    @PostMapping("/{id}/tailor/save")
    public ResponseEntity<Map<String, Object>> retryTailorSave(
            @PathVariable Long id, @RequestBody ResumeModels.ResumeTailorWorkbenchDto body
    ) {
        if (resumeTailorService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(errorBody("AI 岗位定制服务尚未初始化"));
        }
        try {
            return savedTailorResponse(resumeTailorService.saveGeneratedSuggestion(id, body));
        } catch (ResumeTailorService.SuggestionSaveException e) {
            return tailorSaveFailure(e);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        }
    }

    private ResponseEntity<Map<String, Object>> savedTailorResponse(ResumeModels.ResumeTailorWorkbenchDto result) {
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("tailor", result);
        resp.put("savedResumeId", result.getSavedResumeId());
        try {
            var detail = userResumeService.getResumeDetail(result.getSavedResumeId());
            resp.put("resume", detail.resume());
            resp.put("detail", Map.of(
                    "resume", detail.resume(),
                    "draft", detail.draft(),
                    "sanitizedText", detail.sanitizedText(),
                    "summaryText", detail.summaryText(),
                    "sanitizeSummary", detail.sanitizeSummary(),
                    "warnings", detail.warnings(),
                    "tailorReport", detail.tailorReport() != null ? detail.tailorReport() : result
            ));
        } catch (Exception e) {
            log.debug("已保存建议，详情暂不可读 (id={})", result.getSavedResumeId(), e);
        }
        resp.put("message", "已保存岗位优化建议");
        return ResponseEntity.ok(resp);
    }

    private static ResponseEntity<Map<String, Object>> tailorSaveFailure(ResumeTailorService.SuggestionSaveException e) {
        Map<String, Object> resp = errorBody(e.getMessage());
        resp.put("code", "SUGGESTION_SAVE_FAILED");
        resp.put("tailor", e.result());
        return ResponseEntity.internalServerError().body(resp);
    }

    /**
     * 将 AI 定制/用户二次精修后的简历落盘为独立「岗位定制版」简历档案（可选同步生成图片简历）。
     */
    @PostMapping({"/{id}/save-tailored", "/save-tailored"})
    public ResponseEntity<Map<String, Object>> saveTailoredResume(
            @PathVariable(value = "id", required = false) Long id,
            @RequestBody ResumeModels.SaveTailoredResumeRequest body
    ) {
        try {
            UserResumeService.ResumeDetailResult detail = userResumeService.saveTailoredResume(id, body);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", detail.resume());
            resp.put("draft", detail.draft());
            resp.put("sanitizedText", detail.sanitizedText());
            resp.put("summaryText", detail.summaryText());
            resp.put("sanitizeSummary", detail.sanitizeSummary());
            resp.put("warnings", detail.warnings());
            resp.put("message", "已保存岗位定制版简历"
                    + (detail.resume().isHasImageResume() ? "，并已生成配套 Boss 图片简历" : ""));
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("保存岗位定制版简历失败 (parentId={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("保存岗位定制版失败：" + e.getMessage()));
        }
    }

    /**
     * 获取单份简历详情（含脱敏正文、脱敏分项统计、识别草稿与提示）。
     */
    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getResumeDetail(@PathVariable Long id) {
        try {
            UserResumeService.ResumeDetailResult detail = userResumeService.getResumeDetail(id);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", detail.resume());
            resp.put("draft", detail.draft());
            resp.put("sanitizedText", detail.sanitizedText());
            resp.put("summaryText", detail.summaryText());
            resp.put("sanitizeSummary", detail.sanitizeSummary());
            resp.put("warnings", detail.warnings());
            resp.put("tailorReport", detail.tailorReport());
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        }
    }

    /**
     * 使用最新 AI 配置或本地规则重新解析已有简历原件（不直接覆盖用户偏好表单）。
     */
    @PostMapping("/{id}/reparse")
    public ResponseEntity<Map<String, Object>> reparseResume(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        try {
            boolean useAi = body == null || !Boolean.FALSE.equals(body.get("useAi"));
            String sanitizedText = body != null && body.get("sanitizedText") instanceof String s ? s : null;
            String expectedUpdatedAt = body != null && body.get("expectedUpdatedAt") instanceof String s ? s : null;
            boolean preserveSummary = body != null && Boolean.TRUE.equals(body.get("preserveSummary"));
            UserResumeService.UploadResumeResult result =
                    userResumeService.reparseResume(id, useAi, sanitizedText, expectedUpdatedAt, preserveSummary);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", result.resume());
            resp.put("extractionStatus", result.extractionStatus());
            resp.put("parseMode", result.parseMode());
            resp.put("sanitizeSummary", result.sanitizeSummary());
            resp.put("draft", result.draft());
            resp.put("sanitizedText", result.sanitizedText());
            resp.put("warnings", result.warnings());
            resp.put("message", buildUploadSuccessMessage(result));
            return ResponseEntity.ok(resp);
        } catch (UserResumeService.ResumePreviewConflictException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(errorBody(e.getMessage()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("重新识别简历失败 (id={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("重新识别简历失败：" + e.getMessage()));
        }
    }

    /**
     * 更新简历档案包元数据（标题、专属打招呼精炼简介、主攻方向标签）。
     */
    @PatchMapping("/{id}")
    @SuppressWarnings("unchecked")
    public ResponseEntity<Map<String, Object>> renameResume(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        try {
            String title = body != null && body.containsKey("title") && body.get("title") != null
                    ? String.valueOf(body.get("title")) : null;
            String summaryText = body != null && body.containsKey("summaryText") && body.get("summaryText") != null
                    ? String.valueOf(body.get("summaryText")) : null;
            java.util.List<String> roleTags = null;
            if (body != null && body.get("roleTags") instanceof java.util.List<?> rawTags) {
                roleTags = rawTags.stream().filter(java.util.Objects::nonNull).map(String::valueOf).toList();
            }
            ResumeModels.ResumeSummaryDto updated = userResumeService.updateResumeMetadata(id, title, summaryText, roleTags);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", updated);
            resp.put("message", "已更新简历档案");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        }
    }

    /**
     * 为指定简历版本单独上传或替换专属图片简历（PNG/JPG/GIF <= 10MB）。
     */
    @PostMapping(value = "/{id}/image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadResumeImage(
            @PathVariable Long id,
            @RequestParam("file") MultipartFile file
    ) {
        try {
            ResumeModels.ResumeSummaryDto updated = userResumeService.uploadResumeImage(id, file);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", updated);
            resp.put("message", "已保存专属图片简历");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("上传简历版本图片失败 (id={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("图片简历保存失败：" + e.getMessage()));
        }
    }

    /**
     * 预览指定简历版本的专属图片简历（禁用缓存）。
     */
    @GetMapping("/{id}/image")
    public ResponseEntity<Resource> getResumeImage(@PathVariable Long id) {
        try {
            UserResumeService.ResumeFileInfo info = userResumeService.resolveReadableImage(id);
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(info.contentType()))
                    .contentLength(info.size())
                    .cacheControl(CacheControl.noStore())
                    .body(new FileSystemResource(info.path()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.error("读取简历版本图片失败 (id={})", id, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 删除指定简历版本的专属图片简历。
     */
    @DeleteMapping("/{id}/image")
    public ResponseEntity<Map<String, Object>> deleteResumeImage(@PathVariable Long id) {
        try {
            ResumeModels.ResumeSummaryDto updated = userResumeService.deleteResumeImage(id);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", updated);
            resp.put("message", "已移除该版本的图片简历");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("删除简历版本图片失败 (id={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("移除图片简历失败：" + e.getMessage()));
        }
    }

    /**
     * R2：切换当前活跃简历版本（返回其解析草稿供前端选择是否一键回填）。
     */
    @PostMapping("/{id}/activate")
    public ResponseEntity<Map<String, Object>> activateResume(@PathVariable Long id) {
        try {
            UserResumeService.ResumeDetailResult detail = userResumeService.activateResume(id);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", detail.resume());
            resp.put("draft", detail.draft());
            resp.put("sanitizedText", detail.sanitizedText());
            resp.put("summaryText", detail.summaryText());
            resp.put("sanitizeSummary", detail.sanitizeSummary());
            resp.put("warnings", detail.warnings());
            resp.put("message", "已设置全局默认简历");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        }
    }

    /**
     * R2：将 PDF 简历一键渲染为高清长图并同步至 Boss 图片简历。
     */
    @PostMapping("/{id}/sync-boss-image")
    public ResponseEntity<Map<String, Object>> syncPdfToBossImage(
            @PathVariable Long id,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        try {
            Integer maxPages = null;
            if (body != null && body.get("maxPages") instanceof Number n) {
                maxPages = n.intValue();
            }
            UserResumeService.SyncBossImageResult result = userResumeService.syncPdfToBossImage(id, maxPages);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("resume", result.resume());
            resp.put("resumeImage", result.resumeImage());
            resp.put("renderedPages", result.renderedPages());
            resp.put("totalPages", result.totalPages());
            resp.put("width", result.width());
            resp.put("height", result.height());
            resp.put("format", result.format());
            resp.put("sizeBytes", result.sizeBytes());
            resp.put("warnings", result.warnings());
            resp.put("message", String.format(
                    "已将前 %d 页 PDF 渲染为高清长图（%d×%d %s）并同步至 Boss 图片简历",
                    result.renderedPages(), result.width(), result.height(), result.format().toUpperCase()
            ));
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(errorBody(e.getMessage()));
        } catch (Exception e) {
            log.error("PDF 渲染同步 Boss 图片简历失败 (id={})", id, e);
            return ResponseEntity.internalServerError().body(errorBody("PDF 转 Boss 图片简历失败：" + e.getMessage()));
        }
    }

    /**
     * 删除简历档案及磁盘原件（不清空用户已保存的偏好文本）。
     */
    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteResume(@PathVariable Long id) {
        try {
            UserResumeService.DeleteResumeResult deleted = userResumeService.deleteResume(id);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("deletedId", deleted.deletedId());
            resp.put("activeResumeId", deleted.activeResumeId());
            resp.put("message", "已删除简历档案与本地原件（已保存的求职意向文本保持完好）");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(HttpStatus.NOT_FOUND).body(errorBody(e.getMessage()));
        }
    }

    /**
     * 预览/下载本地简历原件（禁用缓存，仅本地使用）。
     */
    @GetMapping("/{id}/file")
    public ResponseEntity<Resource> getResumeFile(@PathVariable Long id) {
        try {
            UserResumeService.ResumeFileInfo info = userResumeService.resolveReadableFile(id);
            ContentDisposition disposition = ContentDisposition.inline()
                    .filename(info.fileName(), StandardCharsets.UTF_8)
                    .build();
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(info.contentType()))
                    .contentLength(info.size())
                    .cacheControl(CacheControl.noStore())
                    .header(HttpHeaders.CONTENT_DISPOSITION, disposition.toString())
                    .body(new FileSystemResource(info.path()));
        } catch (NoSuchElementException e) {
            return ResponseEntity.notFound().build();
        } catch (Exception e) {
            log.error("读取本地简历文件失败 (id={})", id, e);
            return ResponseEntity.internalServerError().build();
        }
    }

    /**
     * 实时预览任意文本（含表单尚未保存的草稿）经过本地增强脱敏后的 AI 可见内容与命中统计。
     */
    @PostMapping("/preview-sanitize")
    public ResponseEntity<Map<String, Object>> previewSanitize(@RequestBody(required = false) Map<String, String> body) {
        String raw = body != null && body.get("text") != null ? body.get("text") : "";
        ResumeSanitizer.SanitizeReport report = ResumeSanitizer.sanitizeResumeWithReport(raw);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("hasResume", !raw.isBlank());
        resp.put("rawLength", raw.length());
        resp.put("sanitizedLength", report.sanitizedText().length());
        resp.put("maskedCount", report.summary().getTotalMasked());
        resp.put("sanitizeSummary", report.summary());
        resp.put("sanitizedText", report.sanitizedText());
        return ResponseEntity.ok(resp);
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleMaxUploadSizeExceeded() {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE)
                .body(errorBody("简历文件大小不能超过 10MB"));
    }

    private static String buildUploadSuccessMessage(UserResumeService.UploadResumeResult result) {
        if (result.reusedExisting()) {
            return "检测到相同简历原件，已复用已有识别结果，请核对后选择回填字段";
        }
        if (ResumeModels.EXTRACT_IMAGE_ONLY.equals(result.extractionStatus())) {
            return "已保存纯图片简历，可用于投递。图片没有可供识别的文字";
        }
        if (ResumeModels.EXTRACT_SCANNED_IMAGE_ONLY.equals(result.extractionStatus())) {
            return "已保存原件，但检测到该 PDF 为扫描件/图片版，暂无法直接识别文字";
        }
        if (ResumeModels.PARSE_AI_STRUCTURED.equals(result.parseMode())) {
            return "简历已完成本地脱敏与 AI 结构化识别，请核对后勾选回填";
        }
        if (result.aiFailed()) {
            return "AI 识别失败，已用本地规则提取，请核对后勾选回填";
        }
        if (ResumeModels.PARSE_RAW_ONLY.equals(result.parseMode())) {
            return "已保存简历原件，未提取到可供识别的文字";
        }
        return "简历已完成本地脱敏与规则提取（0 Token），请核对后勾选回填";
    }

    private static Map<String, Object> errorBody(String message) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", false);
        body.put("message", message);
        return body;
    }
}
