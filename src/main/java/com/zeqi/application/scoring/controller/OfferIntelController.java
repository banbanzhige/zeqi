package com.zeqi.application.scoring.controller;

import com.zeqi.application.security.LocalAccessGuard;
import com.zeqi.application.scoring.dto.M3DecisionModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.service.ApplicationTrackerService;
import com.zeqi.application.scoring.service.CommReplyAdvisorService;
import com.zeqi.application.scoring.service.JobAnalysisQueueService;
import com.zeqi.application.scoring.service.JobIntelService;
import com.zeqi.application.scoring.service.OfferDecisionService;
import com.zeqi.application.scoring.service.PlatformCommSyncService;
import com.zeqi.application.util.UserFriendlyErrorTranslator;
import com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler;
import jakarta.servlet.http.HttpServletRequest;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.servlet.HandlerMapping;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * M3（T-10 / T-11）：一手情报回填增量重评、谈薪议价参考卡与「面试与 Offer」决策工作台 REST API。
 */
@Slf4j
@RestController
@RequestMapping("/api/scoring")
public class OfferIntelController {

    private final JobIntelService jobIntelService;
    private final OfferDecisionService offerDecisionService;
    private final JobAnalysisQueueService analysisQueueService;
    private final ApplicationTrackerService applicationTrackerService;
    private final PlatformCommSyncService platformCommSyncService;

    @Autowired(required = false)
    private PlatformCommAutoSyncScheduler commAutoSyncScheduler;

    @Autowired(required = false)
    private CommReplyAdvisorService commReplyAdvisorService;

    @Autowired
    public OfferIntelController(
            JobIntelService jobIntelService,
            OfferDecisionService offerDecisionService,
            JobAnalysisQueueService analysisQueueService,
            ApplicationTrackerService applicationTrackerService,
            @Autowired(required = false) PlatformCommSyncService platformCommSyncService
    ) {
        this.jobIntelService = jobIntelService;
        this.offerDecisionService = offerDecisionService;
        this.analysisQueueService = analysisQueueService;
        this.applicationTrackerService = applicationTrackerService;
        this.platformCommSyncService = platformCommSyncService;
    }

    public OfferIntelController(
            JobIntelService jobIntelService,
            OfferDecisionService offerDecisionService,
            JobAnalysisQueueService analysisQueueService,
            ApplicationTrackerService applicationTrackerService
    ) {
        this(jobIntelService, offerDecisionService, analysisQueueService, applicationTrackerService, null);
    }

    @ModelAttribute
    void requireLocalOfferRequest(HttpServletRequest request) {
        Object pattern = request.getAttribute(HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE);
        if (pattern == null || !pattern.toString().startsWith("/api/scoring/offers/")) return;
        LocalAccessGuard.requireLocalAccess(request, "面试与 Offer 工作台仅支持本机或已解锁的访问会话");
    }

    // ==================== T-10：一手情报与增量重评 ====================

    @GetMapping("/{platform}/jobs/{id}/intel")
    public ResponseEntity<Map<String, Object>> getJobIntelBundle(
            @PathVariable String platform,
            @PathVariable Long id,
            @RequestParam(required = false) Long trackId
    ) {
        try {
            JobIntelBundleDto bundle = jobIntelService.buildIntelBundle(platform, id, trackId);
            return ResponseEntity.ok(Map.of("success", true, "bundle", bundle));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("加载岗位一手情报失败: platform={}, id={}", platform, id, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "加载一手情报失败"));
        }
    }

    @PostMapping("/{platform}/jobs/{id}/intel")
    public ResponseEntity<Map<String, Object>> addJobIntel(
            @PathVariable String platform,
            @PathVariable Long id,
            @RequestBody IntelUpsertRequest req
    ) {
        String normPlatform = ScoringModels.normalizePlatform(platform);
        JobIntelLogDto created;
        try {
            created = jobIntelService.addIntelLog(normPlatform, id, req);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("保存一手情报失败: platform={}, id={}", platform, id, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "保存一手情报失败"));
        }

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("success", true);
        body.put("log", created);
        body.put("message", "已记录一手情报");
        try {
            body.put("bundle", jobIntelService.buildIntelBundle(normPlatform, id, req.getTrackId()));
        } catch (Exception e) {
            log.warn("情报已保存，刷新情报列表失败 (platform={}, id={})", normPlatform, id, e);
            body.put("message", "情报已保存，暂时无法刷新列表，可稍后重试");
        }
        if (Boolean.TRUE.equals(req.getTriggerReeval())) {
            body.put("reevalQueued", false);
            try {
                JobAnalysisQueueService.EnqueueResult enq = analysisQueueService.enqueueJobs(normPlatform, List.of(id), false, req.getTrackId());
                boolean queued = !enq.queuedTasks().isEmpty();
                body.put("reevalQueued", queued);
                body.put("reevalTasks", enq.queuedTasks());
                body.put("message", queued ? "已保存一手情报，并已加入 AI 增量重评队列"
                        : enq.skippedDuplicateCount() > 0 ? "情报已保存。若当前研判尚未读到这条情报，完成后可再点重评"
                        : "情报已保存，但未能加入重评队列（" + enq.message() + "），可稍后单独点重评");
            } catch (IllegalArgumentException | IllegalStateException e) {
                body.put("message", "情报已保存，但重评入队失败（" + e.getMessage() + "），可稍后单独点重评");
            } catch (Exception e) {
                log.warn("情报已保存，重评入队失败 (platform={}, id={})", normPlatform, id, e);
                body.put("message", "情报已保存，但重评入队失败，可稍后单独点重评");
            }
        }
        return ResponseEntity.ok(body);
    }

    @PutMapping("/intel/{intelId}")
    public ResponseEntity<Map<String, Object>> updateIntelLog(
            @PathVariable Long intelId,
            @RequestBody IntelUpsertRequest req
    ) {
        try {
            JobIntelLogDto updated = jobIntelService.updateIntelLog(intelId, req);
            return ResponseEntity.ok(Map.of("success", true, "log", updated, "message", "已更新情报记录"));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("更新一手情报失败: intelId={}", intelId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "更新情报记录失败"));
        }
    }

    @DeleteMapping("/intel/{intelId}")
    public ResponseEntity<Map<String, Object>> deleteIntelLog(@PathVariable Long intelId) {
        try {
            boolean deleted = jobIntelService.deleteIntelLog(intelId);
            if (!deleted) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "情报记录不存在或已删除"));
            }
            return ResponseEntity.ok(Map.of("success", true, "message", "已删除该条情报"));
        } catch (Exception e) {
            log.error("删除一手情报失败: intelId={}", intelId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "删除情报失败"));
        }
    }

    @PostMapping("/intel/images")
    public ResponseEntity<Map<String, Object>> uploadIntelImage(@RequestParam("file") MultipartFile file) {
        try {
            if (file == null || file.isEmpty()) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "请选择要粘贴或上传的图片"));
            }
            IntelImageDto saved = jobIntelService.saveUploadedImage(
                    file.getBytes(), file.getOriginalFilename(), file.getContentType());
            return ResponseEntity.ok(Map.of("success", true, "image", saved));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("上传情报截图失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "上传情报截图失败"));
        }
    }

    @GetMapping("/intel/images/{fileName}")
    public ResponseEntity<Resource> getIntelImage(@PathVariable String fileName) {
        try {
            JobIntelService.LoadedIntelImage loaded = jobIntelService.loadImageFile(fileName);
            if (loaded == null) {
                return ResponseEntity.notFound().build();
            }
            return ResponseEntity.ok()
                    .contentType(MediaType.parseMediaType(loaded.mimeType()))
                    .cacheControl(CacheControl.noStore())
                    .header("X-Content-Type-Options", "nosniff")
                    .body(new FileSystemResource(loaded.path()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().build();
        }
    }

    @DeleteMapping("/intel/images/{fileName}")
    public ResponseEntity<Map<String, Object>> deleteDraftIntelImage(@PathVariable String fileName) {
        boolean deleted = jobIntelService.deleteDraftImage(fileName);
        return ResponseEntity.ok(Map.of("success", true, "deleted", deleted));
    }

    @PostMapping("/intel/extract-images")
    public ResponseEntity<Map<String, Object>> extractIntelFromImages(@RequestBody Map<String, List<String>> req) {
        try {
            List<String> fileNames = req != null ? req.get("fileNames") : null;
            String text = jobIntelService.extractTextFromImages(fileNames);
            return ResponseEntity.ok(Map.of("success", true, "text", text, "message", "已从截图提取关键信息并自动脱敏"));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("AI 识别情报截图失败", e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "识别截图失败")
            ));
        }
    }

    @PostMapping("/{platform}/jobs/{id}/intel/reeval")
    public ResponseEntity<Map<String, Object>> triggerIntelReeval(
            @PathVariable String platform,
            @PathVariable Long id,
            @RequestParam(required = false) Long trackId
    ) {
        try {
            String normPlatform = ScoringModels.normalizePlatform(platform);
            JobAnalysisQueueService.EnqueueResult enq = analysisQueueService.enqueueJobs(
                    normPlatform, List.of(id), false, trackId);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("reevalQueued", !enq.queuedTasks().isEmpty());
            body.put("queuedTasks", enq.queuedTasks());
            body.put("skippedDuplicateCount", enq.skippedDuplicateCount());
            body.put("message", !enq.queuedTasks().isEmpty()
                    ? "已加入 AI 增量重评队列，完成后将自动生成前后分差对比"
                    : enq.skippedDuplicateCount() > 0 ? "当前研判仍在进行。若完成后还有待应用情报，可以再次重评" : enq.message());
            return ResponseEntity.ok(body);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("触发增量重评失败: platform={}, id={}", platform, id, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "触发增量重评失败"));
        }
    }

    // ==================== T-11：谈薪参考卡 & 「面试与 Offer」决策台 ====================

    @GetMapping("/{platform}/jobs/{id}/negotiation")
    public ResponseEntity<Map<String, Object>> getNegotiationCard(
            @PathVariable String platform,
            @PathVariable Long id,
            @RequestParam(required = false) Long trackId
    ) {
        try {
            NegotiationCardDto card = offerDecisionService.buildNegotiationCard(platform, id, trackId);
            return ResponseEntity.ok(Map.of("success", true, "card", card));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("计算谈薪参考卡失败: platform={}, id={}", platform, id, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "计算谈薪参考失败"));
        }
    }

    @PostMapping("/{platform}/jobs/{id}/negotiation/ai-advice")
    public ResponseEntity<Map<String, Object>> generateAiNegotiationAdvice(
            @PathVariable String platform,
            @PathVariable Long id,
            @RequestParam(required = false) Long trackId
    ) {
        try {
            AiNegotiationAdviceDto advice = offerDecisionService.generateAiNegotiationAdvice(platform, id, trackId);
            return ResponseEntity.ok(Map.of("success", true, "advice", advice, "message", "已生成 AI 谈薪策略与话术"));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("生成 AI 谈薪策略失败: platform={}, id={}", platform, id, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "生成 AI 谈薪策略失败，请稍后重试"));
        }
    }

    @GetMapping("/offers/workspace")
    public ResponseEntity<Map<String, Object>> getOfferWorkspace(
            @RequestParam(required = false, defaultValue = "ALL") String stage
    ) {
        try {
            OfferWorkspaceResponse data = offerDecisionService.getOfferWorkspace(stage);
            return ResponseEntity.ok(Map.of("success", true, "workspace", data));
        } catch (Exception e) {
            log.error("加载面试与 Offer 工作台失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "加载工作台失败"));
        }
    }

    @PostMapping("/offers/workspace/{platform}/{id}/join")
    public ResponseEntity<Map<String, Object>> joinOfferWorkspace(@PathVariable String platform, @PathVariable Long id) {
        try {
            return ResponseEntity.ok(Map.of("success", true, "tracker", applicationTrackerService.joinJobTracker(platform, id)));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("加入面试与 Offer 跟进失败: platform={}, id={}", platform, id, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "加入跟进失败"));
        }
    }

    @DeleteMapping("/offers/workspace/{platform}/{id}")
    public ResponseEntity<Map<String, Object>> removeFromOfferWorkspace(
            @PathVariable String platform,
            @PathVariable Long id,
            @RequestParam(required = false, defaultValue = "false") boolean purgeIntel
    ) {
        try {
            Map<String, Object> res = offerDecisionService.removeFromWorkspace(platform, id, purgeIntel);
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.putAll(res);
            return ResponseEntity.ok(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("移出面试与 Offer 跟进失败: platform={}, id={}, purgeIntel={}", platform, id, purgeIntel, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "移出跟进失败"));
        }
    }

    @GetMapping("/offers/candidates")
    public ResponseEntity<Map<String, Object>> searchCandidates(
            @RequestParam(required = false, defaultValue = "") String keyword,
            @RequestParam(required = false, defaultValue = "20") int limit,
            @RequestParam(required = false, defaultValue = "false") boolean onlyRemoved
    ) {
        try {
            OfferDecisionService.CandidateSearchResult res = offerDecisionService.searchCandidateJobsWithMeta(keyword, limit, onlyRemoved);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "items", res.items(),
                    "removedCount", res.removedCount()
            ));
        } catch (Exception e) {
            log.error("检索候选跟进岗位失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "检索候选岗位失败"));
        }
    }

    @PostMapping("/offers/compare")
    public ResponseEntity<Map<String, Object>> compareOffers(@RequestBody OfferCompareRequest req) {
        try {
            OfferCompareResponse resp = offerDecisionService.compareOffers(req);
            return ResponseEntity.ok(Map.of("success", true, "comparison", resp));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("多 Offer 横向对比失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "生成横向对比失败"));
        }
    }

    @PutMapping("/{platform}/jobs/{id}/rejection-review")
    public ResponseEntity<Map<String, Object>> saveJobRejectionReview(
            @PathVariable String platform,
            @PathVariable Long id,
            @RequestBody(required = false) com.zeqi.application.scoring.dto.Phase3Models.RejectionReviewDto review
    ) {
        if (applicationTrackerService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "投后追踪服务未就绪"));
        }
        try {
            var dto = applicationTrackerService.upsertRejectionReviewByJob(platform, id, review);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "tracker", dto,
                    "message", "已保存该岗位的未通过复盘经验"
            ));
        } catch (ApplicationTrackerService.RemovedTrackerException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("保存岗位未通过复盘失败: platform={}, id={}", platform, id, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "保存未通过复盘失败"));
        }
    }

    @PutMapping("/offers/trackers/{trackerId}/rejection-review")
    public ResponseEntity<Map<String, Object>> saveTrackerRejectionReview(
            @PathVariable Long trackerId,
            @RequestBody(required = false) com.zeqi.application.scoring.dto.Phase3Models.RejectionReviewDto review
    ) {
        if (applicationTrackerService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "投后追踪服务未就绪"));
        }
        try {
            var dto = applicationTrackerService.upsertRejectionReviewByTrackerId(trackerId, review);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "tracker", dto,
                    "message", "已保存该岗位的未通过复盘经验"
            ));
        } catch (ApplicationTrackerService.RemovedTrackerException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("按 trackerId 保存未通过复盘失败: trackerId={}", trackerId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "保存未通过复盘失败"));
        }
    }

    @PostMapping("/offers/rejection-summary/ai")
    public ResponseEntity<Map<String, Object>> generateAiRejectionSummary(
            @RequestParam(required = false) Long trackId
    ) {
        try {
            AiRejectionInsightDto insight = offerDecisionService.generateAiRejectionInsight(trackId);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "insight", insight,
                    "message", "已基于 " + insight.getSampleCount() + " 份真实复盘提炼共性短板与改进建议"
            ));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("AI 提炼面试未通过经验总结失败", e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "AI 提炼复盘总结失败")
            ));
        }
    }

    // ==================== T-16：跨平台只读沟通与投递进展同步 ====================

    @GetMapping("/offers/badge-summary")
    public ResponseEntity<Map<String, Object>> getOffersBadgeSummary() {
        if (platformCommSyncService == null) {
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "badge", OffersBadgeSummaryDto.builder()
                            .badgeTone("none")
                            .badgeNumber(0)
                            .tooltipSummary("面试与 Offer")
                            .build()
            ));
        }
        try {
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "badge", platformCommSyncService.getBadgeSummary()
            ));
        } catch (Exception e) {
            log.debug("读取面试与 Offer 气泡汇总失败: {}", e.getMessage());
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "读取提醒统计失败"));
        }
    }

    @GetMapping("/offers/comm/auto-sync/config")
    public ResponseEntity<Map<String, Object>> getCommAutoSyncConfig() {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        return ResponseEntity.ok(Map.of(
                "success", true,
                "config", platformCommSyncService.loadAutoSyncConfig()
        ));
    }

    @PutMapping("/offers/comm/auto-sync/config")
    public ResponseEntity<Map<String, Object>> saveCommAutoSyncConfig(
            @RequestBody(required = false) CommAutoSyncConfigPatch req
    ) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        try {
            CommAutoSyncConfigDto saved = platformCommSyncService.patchAutoSyncConfig(req);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "config", saved,
                    "message", "已保存自动拉取策略"
            ));
        } catch (Exception e) {
            log.error("保存平台动态自动拉取策略失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "保存自动拉取策略失败"));
        }
    }

    @PostMapping("/offers/comm/auto-sync/trigger")
    public ResponseEntity<Map<String, Object>> triggerCommAutoSyncOnPageOpen() {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        var result = commAutoSyncScheduler != null
                ? commAutoSyncScheduler.triggerOnPageOpenAsyncDetailed()
                : new com.zeqi.worker.scheduler.PlatformCommAutoSyncScheduler.PageOpenTriggerResult(
                        false, false, "SCHEDULER_UNAVAILABLE", List.of(), Map.of());
        boolean triggered = result.triggered();
        boolean deferred = !triggered && (result.deferred()
                || (commAutoSyncScheduler != null && commAutoSyncScheduler.hasDeferredPageOpenSync()));
        String deferredHint = commAutoSyncScheduler != null ? commAutoSyncScheduler.getDeferredHint() : null;
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("triggered", triggered);
        resp.put("deferred", deferred);
        resp.put("reason", result.reason());
        resp.put("eligiblePlatforms", result.eligiblePlatforms());
        resp.put("skippedPlatforms", result.skippedPlatforms());
        resp.put("hasDeferredSync", commAutoSyncScheduler != null && commAutoSyncScheduler.hasAnyDeferredSync());
        if (deferredHint != null) resp.put("deferredHint", deferredHint);
        resp.put("syncRunning", platformCommSyncService.isSyncRunning());
        return ResponseEntity.ok(resp);
    }

    @PostMapping("/offers/comm/snapshots/batch-dismiss")
    public ResponseEntity<Map<String, Object>> batchDismissCommSnapshots(
            @RequestBody(required = false) BatchDismissCommRequest req
    ) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        try {
            int dismissed = platformCommSyncService.batchDismissSnapshots(req);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "dismissedCount", dismissed,
                    "message", dismissed > 0 ? ("已批量忽略 " + dismissed + " 条待认领动态（可随时在「已忽略」找回）") : "暂无符合条件的待认领动态"
            ));
        } catch (Exception e) {
            log.error("批量忽略平台沟通动态失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "批量忽略失败"));
        }
    }

    public ResponseEntity<Map<String, Object>> getCommSyncStatus() {
        return getCommSyncStatus(false);
    }

    @GetMapping("/offers/comm/status")
    public ResponseEntity<Map<String, Object>> getCommSyncStatus(
            @RequestParam(defaultValue = "false") boolean runningOnly
    ) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        boolean autoSyncRunning = commAutoSyncScheduler != null && commAutoSyncScheduler.isAutoSyncRunning();
        boolean deferredPageOpen = commAutoSyncScheduler != null && commAutoSyncScheduler.hasDeferredPageOpenSync();
        boolean hasDeferredSync = commAutoSyncScheduler != null && commAutoSyncScheduler.hasAnyDeferredSync();
        String deferredHint = commAutoSyncScheduler != null ? commAutoSyncScheduler.getDeferredHint() : null;
        if (runningOnly) {
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("autoSyncRunning", autoSyncRunning);
            resp.put("deferredPageOpen", deferredPageOpen);
            resp.put("hasDeferredSync", hasDeferredSync);
            if (deferredHint != null) resp.put("deferredHint", deferredHint);
            return ResponseEntity.ok(resp);
        }
        try {
            List<PlatformCommSyncStateDto> states = platformCommSyncService.loadSyncStates();
            List<PlatformCommSnapshotDto> pending = platformCommSyncService.loadPendingInboxItems();
            int unread = states.stream().mapToInt(PlatformCommSyncStateDto::getUnreadTotal).sum();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("syncRunning", platformCommSyncService.isSyncRunning());
            resp.put("platformStates", states);
            resp.put("autoSyncRunning", autoSyncRunning);
            resp.put("deferredPageOpen", deferredPageOpen);
            resp.put("hasDeferredSync", hasDeferredSync);
            if (deferredHint != null) resp.put("deferredHint", deferredHint);
            resp.put("pendingItems", pending);
            resp.put("totalUnreadCount", unread);
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("读取跨平台沟通同步状态失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "读取同步状态失败"));
        }
    }

    @GetMapping("/offers/comm/snapshots")
    public ResponseEntity<Map<String, Object>> listCommSnapshots(
            @RequestParam(required = false, defaultValue = "ALL") String platform,
            @RequestParam(required = false, defaultValue = "PENDING") String claimStatus
    ) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        try {
            List<PlatformCommSyncStateDto> states = platformCommSyncService.loadSyncStates();
            PlatformCommSyncService.SnapshotFeedResult feed = platformCommSyncService.loadSnapshotFeed(platform, claimStatus);
            OffersBadgeSummaryDto badge = platformCommSyncService.getBadgeSummary();
            int urgentCommCount = Math.max(0, badge.getHighPriorityCount() - badge.getUpcomingInterviewCount());
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("syncRunning", platformCommSyncService.isSyncRunning());
            resp.put("autoSyncRunning", commAutoSyncScheduler != null && commAutoSyncScheduler.isAutoSyncRunning());
            resp.put("hasDeferredSync", commAutoSyncScheduler != null && commAutoSyncScheduler.hasAnyDeferredSync());
            String deferredHint = commAutoSyncScheduler != null ? commAutoSyncScheduler.getDeferredHint() : null;
            if (deferredHint != null) resp.put("deferredHint", deferredHint);
            resp.put("platformStates", states);
            resp.put("items", feed.items());
            resp.put("statusCounts", feed.statusCounts());
            resp.put("platformCounts", feed.platformCounts());
            resp.put("totalUnreadCount", badge.getUnreadThreadCount());
            resp.put("urgentCommCount", urgentCommCount);
            resp.put("upcomingInterviewCount", badge.getUpcomingInterviewCount());
            resp.put("badgeTooltip", badge.getTooltipSummary());
            return ResponseEntity.ok(resp);
        } catch (Exception e) {
            log.error("加载平台动态列表失败: platform={}, claimStatus={}", platform, claimStatus, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "加载平台动态失败"));
        }
    }

    @PostMapping("/offers/comm/sync")
    public ResponseEntity<Map<String, Object>> syncPlatformComm(
            @RequestBody(required = false) Map<String, Object> body
    ) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        try {
            List<String> platforms = null;
            if (body != null) {
                Object rawPlats = body.get("platforms");
                if (rawPlats instanceof List<?> list) {
                    platforms = list.stream().filter(Objects::nonNull).map(String::valueOf).toList();
                }
            }
            PlatformCommSyncResultDto result = platformCommSyncService.syncPlatforms(platforms);
            OfferWorkspaceResponse workspace = offerDecisionService != null
                    ? offerDecisionService.getOfferWorkspace("ALL") : null;
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("result", result);
            if (workspace != null) resp.put("workspace", workspace);
            resp.put("message", result.getSummaryMessage());
            return ResponseEntity.ok(resp);
        } catch (PlatformCommSyncService.SyncInProgressException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("同步跨平台沟通进展失败", e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", UserFriendlyErrorTranslator.translate(e, "同步平台进展失败")
            ));
        }
    }

    @PostMapping("/offers/comm/snapshots/{snapshotId}/claim")
    public ResponseEntity<Map<String, Object>> claimCommSnapshot(@PathVariable Long snapshotId) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        try {
            var tracker = platformCommSyncService.claimSnapshot(snapshotId);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "tracker", tracker,
                    "message", "已纳入「面试与 Offer」跟进列表"
            ));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("认领平台沟通动态失败: snapshotId={}", snapshotId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "纳入跟进失败"));
        }
    }

    @PostMapping("/offers/comm/snapshots/{snapshotId}/dismiss")
    public ResponseEntity<Map<String, Object>> dismissCommSnapshot(@PathVariable Long snapshotId) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        try {
            boolean ok = platformCommSyncService.dismissSnapshot(snapshotId);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "dismissed", ok,
                    "message", ok ? "已忽略该条待认领动态" : "记录不存在或已处理"
            ));
        } catch (Exception e) {
            log.error("忽略平台沟通动态失败: snapshotId={}", snapshotId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "忽略操作失败"));
        }
    }

    @PostMapping("/offers/comm/snapshots/{snapshotId}/restore")
    public ResponseEntity<Map<String, Object>> restoreCommSnapshot(@PathVariable Long snapshotId) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        try {
            boolean ok = platformCommSyncService.restoreSnapshot(snapshotId);
            return ResponseEntity.ok(Map.of(
                    "success", ok,
                    "restored", ok,
                    "message", ok ? "已移回待认领列表" : "记录不存在或无需恢复"
            ));
        } catch (Exception e) {
            log.error("恢复平台沟通动态失败: snapshotId={}", snapshotId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "移回待认领失败"));
        }
    }

    @PutMapping("/offers/comm/snapshots/{snapshotId}/followup-state")
    public ResponseEntity<Map<String, Object>> updateCommFollowupState(
            @PathVariable Long snapshotId,
            @RequestBody(required = false) Map<String, String> body
    ) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        try {
            String state = body != null ? body.get("followupState") : null;
            PlatformCommSnapshotDto updated = platformCommSyncService.updateFollowupState(snapshotId, state);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "snapshot", updated,
                    "message", "已更新跟进标记：" + (updated.getFollowupStateLabel() != null && !updated.getFollowupStateLabel().isBlank()
                            ? updated.getFollowupStateLabel() : "自动判断")
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("更新沟通跟进状态失败: snapshotId={}", snapshotId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "更新跟进状态失败"));
        }
    }

    @GetMapping("/offers/comm/snapshots/{snapshotId}/reply-draft")
    public ResponseEntity<Map<String, Object>> getCommReplyDraft(@PathVariable Long snapshotId) {
        if (commReplyAdvisorService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "沟通回复参谋服务未就绪"));
        }
        try {
            CommReplyDraftDto draft = commReplyAdvisorService.getLatestDraft(snapshotId);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("draft", draft);
            resp.put("templates", commReplyAdvisorService.listBuiltInTemplatesForSnapshot(snapshotId));
            resp.put("aiConfigured", commReplyAdvisorService.isAiConfigured());
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("读取沟通回复草稿失败: snapshotId={}", snapshotId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "读取草稿失败"));
        }
    }

    @PostMapping("/offers/comm/snapshots/{snapshotId}/reply-draft/generate")
    public ResponseEntity<Map<String, Object>> generateCommReplyDraft(
            @PathVariable Long snapshotId,
            @RequestBody(required = false) CommReplyGenerateRequest req
    ) {
        if (commReplyAdvisorService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "沟通回复参谋服务未就绪"));
        }
        try {
            CommReplyDraftDto draft = commReplyAdvisorService.generateDraft(snapshotId, req);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "draft", draft,
                    "aiConfigured", commReplyAdvisorService.isAiConfigured(),
                    "message", draft.isRisky()
                            ? "已生成回复草稿（命中敏感话题，请本人核对占位符后人工发送）"
                            : "已生成回复草稿，可复制后在原平台人工发送"
            ));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("生成沟通回复草稿失败: snapshotId={}", snapshotId, e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", UserFriendlyErrorTranslator.translate(e, "生成回复草稿失败")
            ));
        }
    }

    @PutMapping("/offers/comm/snapshots/{snapshotId}/reply-draft")
    public ResponseEntity<Map<String, Object>> saveCommReplyDraft(
            @PathVariable Long snapshotId,
            @RequestBody CommReplySaveRequest req
    ) {
        if (commReplyAdvisorService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "沟通回复参谋服务未就绪"));
        }
        try {
            CommReplyDraftDto draft = commReplyAdvisorService.saveDraft(snapshotId, req);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "draft", draft,
                    "message", "回复草稿已保存到本地"
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("保存沟通回复草稿失败: snapshotId={}", snapshotId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "保存回复草稿失败"));
        }
    }

    @PostMapping("/offers/comm/snapshots/{snapshotId}/fetch-jd")
    public ResponseEntity<Map<String, Object>> fetchCommSnapshotJd(
            @PathVariable Long snapshotId,
            @RequestParam(value = "force", defaultValue = "false") boolean force
    ) {
        if (platformCommSyncService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "跨平台沟通同步服务未就绪"));
        }
        try {
            PlatformCommSyncService.EnrichedSnapshotResult res = platformCommSyncService.enrichSnapshotJobDetail(snapshotId, force);
            Map<String, Object> body = new LinkedHashMap<>();
            if (res.jobClosed() || res.linkInvalid()) {
                body.put("success", false);
                body.put("jobClosed", res.jobClosed());
                body.put("linkInvalid", res.linkInvalid());
                body.put("snapshot", res.snapshot());
                if (res.sourceRowId() != null) body.put("sourceRowId", res.sourceRowId());
                body.put("fetchedFromPlatform", res.fetchedFromPlatform());
                body.put("message", res.statusMessage() != null && !res.statusMessage().isBlank()
                        ? res.statusMessage()
                        : (res.jobClosed() ? "原平台显示该岗位已停招或下线，无法拉取 JD" : "原平台链接已失效或页面不存在（404）"));
                return ResponseEntity.ok(body);
            }
            body.put("success", true);
            body.put("jobClosed", false);
            body.put("linkInvalid", false);
            body.put("snapshot", res.snapshot());
            body.put("sourceRowId", res.sourceRowId());
            if (res.item() != null) body.put("item", res.item());
            body.put("fetchedFromPlatform", res.fetchedFromPlatform());
            body.put("rescoredCount", res.rescoredCount());
            body.put("message", res.fetchedFromPlatform()
                    ? (res.rescoredCount() > 0 ? "已补齐原岗 JD 并更新本地规则评分" : "已补齐原岗 JD，规则评分暂未更新")
                    : "已从本地库加载该岗位完整 JD");
            return ResponseEntity.ok(body);
        } catch (PlatformCommSyncService.SyncInProgressException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("按需拉取平台动态原岗 JD 失败: snapshotId={}", snapshotId, e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", UserFriendlyErrorTranslator.translate(e, "拉取原岗 JD 失败")
            ));
        }
    }

    @PutMapping("/offers/trackers/{trackerId}")
    public ResponseEntity<Map<String, Object>> updateTrackerById(
            @PathVariable Long trackerId,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        if (applicationTrackerService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "投后追踪服务未就绪"));
        }
        try {
            String stage = readBodyString(body, "stage");
            String interviewRound = readBodyString(body, "interviewRound");
            String nextActionAt = readBodyString(body, "nextActionAt");
            String salaryNotes = readBodyString(body, "salaryNotes");
            String userNotes = readBodyString(body, "userNotes");
            String resumeSentStatus = readBodyString(body, "resumeSentStatus");
            boolean unlockStage = readBodyBool(body, "unlockStage");
            var dto = applicationTrackerService.updateTrackerById(
                    trackerId, stage, interviewRound, nextActionAt, salaryNotes, userNotes, resumeSentStatus, unlockStage);
            String stageMsg;
            if (unlockStage && (stage == null || stage.isBlank())) {
                stageMsg = "已解除阶段锁定，后续同步将自动跟进新进展";
            } else if (stage != null && !stage.isBlank() && dto.isManualStageLocked()) {
                stageMsg = "已更新跟进状态为「" + dto.getStageLabel() + "」（已锁定，同步不再覆盖）";
            } else {
                stageMsg = "已更新跟进状态为「" + dto.getStageLabel() + "」";
            }
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "tracker", dto,
                    "message", stageMsg
            ));
        } catch (ApplicationTrackerService.RemovedTrackerException e) {
            return ResponseEntity.status(HttpStatus.CONFLICT).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("按 ID 更新跟进记录失败: trackerId={}", trackerId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "更新跟进状态失败"));
        }
    }

    private static String readBodyString(Map<String, Object> body, String key) {
        if (body == null || !body.containsKey(key)) return null;
        Object val = body.get(key);
        return val == null ? null : String.valueOf(val);
    }

    private static boolean readBodyBool(Map<String, Object> body, String key) {
        if (body == null || !body.containsKey(key)) return false;
        Object val = body.get(key);
        if (val instanceof Boolean b) return b;
        return val != null && "true".equalsIgnoreCase(String.valueOf(val).trim());
    }

    @DeleteMapping("/offers/trackers/{trackerId}")
    public ResponseEntity<Map<String, Object>> removeTrackerById(@PathVariable Long trackerId) {
        if (applicationTrackerService == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE)
                    .body(Map.of("success", false, "message", "投后追踪服务未就绪"));
        }
        try {
            boolean removed = applicationTrackerService.removeTrackerById(trackerId);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "removed", removed,
                    "message", removed ? "已移出「面试与 Offer」跟进列表" : "记录不存在或已移出"
            ));
        } catch (Exception e) {
            log.error("按 ID 移出跟进记录失败: trackerId={}", trackerId, e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "移出跟进失败"));
        }
    }
}
