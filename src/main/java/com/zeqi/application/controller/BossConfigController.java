package com.zeqi.application.controller;

import com.zeqi.application.entity.BossConfigEntity;
import com.zeqi.application.entity.BossOptionEntity;
import com.zeqi.application.service.BossService;
import com.zeqi.application.service.BossResumeImageService;
import com.zeqi.application.service.BossResumeImageService.ResumeImageInfo;
import com.zeqi.application.entity.BlacklistEntity;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.ResumeResolutionService;
import com.zeqi.application.scoring.service.UserResumeService;
import com.zeqi.worker.scheduler.BossMonitorScheduler;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.multipart.MaxUploadSizeExceededException;
import org.springframework.web.multipart.MultipartFile;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.bind.annotation.CrossOrigin;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.concurrent.CompletableFuture;
import java.util.stream.Collectors;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/boss/config")
public class BossConfigController {

    private final BossService bossService;
    private final BossResumeImageService bossResumeImageService;
    private final BossMonitorScheduler bossMonitorScheduler;

    @Autowired(required = false)
    private ObjectProvider<PreferenceProfileService> preferenceProfileServiceProvider;

    @Autowired(required = false)
    private ObjectProvider<PreScreenScoringService> preScreenScoringServiceProvider;

    @Autowired(required = false)
    private ObjectProvider<JobTrackService> jobTrackServiceProvider;

    @Autowired(required = false)
    private ObjectProvider<UserResumeService> userResumeServiceProvider;

    @Autowired(required = false)
    private ObjectProvider<ResumeResolutionService> resumeResolutionServiceProvider;

    public BossConfigController(
            BossService bossService,
            BossResumeImageService bossResumeImageService,
            BossMonitorScheduler bossMonitorScheduler) {
        this.bossService = bossService;
        this.bossResumeImageService = bossResumeImageService;
        this.bossMonitorScheduler = bossMonitorScheduler;
    }

    /**
     * 获取所有Boss配置信息（包括所有选项和黑名单）
     */
    @GetMapping
    public Map<String, Object> getAllBossConfig() {
        Map<String, Object> result = new HashMap<>();

        // 获取配置
        BossConfigEntity config = bossService.getFirstConfig();
        if (config == null) {
            config = new BossConfigEntity();
        }
        com.zeqi.application.service.BossService.sanitizeBossCollectionLimits(config, null);

        // 获取所有选项并按类型分组
        if (config.getRepeatChatMessages() == null) {
            config.setRepeatChatMessages(com.zeqi.worker.boss.BossConfig.DEFAULT_REPEAT_CHAT_MESSAGES);
        }

        Map<String, List<BossOptionEntity>> options = new HashMap<>();
        options.put("city", bossService.getOptionsByType("city"));
        options.put("industry", bossService.getOptionsByType("industry"));
        options.put("experience", bossService.getOptionsByType("experience"));
        options.put("jobType", bossService.getOptionsByType("jobType"));
        options.put("salary", bossService.getOptionsByType("salary"));
        options.put("degree", bossService.getOptionsByType("degree"));
        options.put("scale", bossService.getOptionsByType("scale"));
        options.put("stage", bossService.getOptionsByType("stage"));

        // 获取黑名单列表
        List<BlacklistEntity> blacklist = bossService.getAllBlacklist();

        result.put("config", config);
        result.put("options", options);
        result.put("blacklist", blacklist);

        Map<String, Object> legacyImgMeta = bossResumeImageService.getMetadata();
        UserResumeService resumeSvc = userResumeServiceProvider != null ? userResumeServiceProvider.getIfAvailable() : null;
        ResumeResolutionService resSvc = resumeResolutionServiceProvider != null ? resumeResolutionServiceProvider.getIfAvailable() : null;
        if (resumeSvc != null) {
            result.put("resumes", resumeSvc.listResumes());
        }
        if (resSvc != null) {
            var snap = resSvc.resolve(ResumeResolutionService.ResumeContext.forPlatform("boss", null, null));
            result.put("resolvedResume", snap.preview());
            if (snap.hasImage() && snap.imageUrl() != null) {
                Map<String, Object> synthesized = new HashMap<>();
                synthesized.put("exists", true);
                synthesized.put("fileName", snap.title() != null ? snap.title() : "resume");
                synthesized.put("previewUrl", snap.imageUrl());
                synthesized.put("updatedAt", System.currentTimeMillis());
                result.put("resumeImage", synthesized);
            } else if (snap.resumeId() != null) {
                // 严格隔离：已解析到具体版本但该版本无图时，不回退泄露历史单图
                Map<String, Object> emptyImg = new HashMap<>();
                emptyImg.put("exists", false);
                result.put("resumeImage", emptyImg);
            } else {
                result.put("resumeImage", legacyImgMeta);
            }
        } else {
            result.put("resumeImage", legacyImgMeta);
        }

        return result;
    }

    @GetMapping("/resume-preview")
    public ResponseEntity<?> previewResume(
            @RequestParam(required = false) Long jobId,
            @RequestParam(required = false) Long resumeId,
            @RequestParam(required = false) Long trackId,
            @RequestParam(required = false) Long defaultResumeId,
            @RequestParam(defaultValue = "false") boolean previewDefault
    ) {
        ResumeResolutionService resolver = resumeResolutionServiceProvider != null
                ? resumeResolutionServiceProvider.getIfAvailable() : null;
        if (resolver == null) {
            return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of("message", "简历预览暂不可用"));
        }
        try {
            String tid = trackId != null && trackId > 0 ? String.valueOf(trackId) : null;
            var snapshot = previewDefault
                    ? resolver.previewPlatformDefault("boss", defaultResumeId)
                    : resolver.resolve(new ResumeResolutionService.ResumeContext(resumeId, "boss", jobId, null, null, tid));
            return ResponseEntity.ok(snapshot.preview());
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("message", e.getMessage()));
        }
    }

    /**
     * 更新Boss配置
     */
  @PutMapping
  public BossConfigEntity updateConfig(@RequestBody BossConfigEntity config) {
        // 关键词标准化：将来自前端的逗号分隔或括号列表统一转换为 JSON 字符串列表
        config.setKeywords(normalizeKeywords(config.getKeywords()));

        // 将前端可能传来的『代码列表』转换并保存成『中文名称列表/值』
        // 城市：保存中文名（单值）
        if (config.getCityCode() != null) {
            String cityName = bossService.normalizeCityToName(config.getCityCode());
            config.setCityCode(cityName);
        }
        // 其它多选：保存为中文名称的括号列表
        if (config.getIndustry() != null) {
            java.util.List<String> names = bossService.toNames("industry", bossService.parseListString(config.getIndustry()));
            config.setIndustry(bossService.toBracketListString(names));
        }
        if (config.getExperience() != null) {
            java.util.List<String> names = bossService.toNames("experience", bossService.parseListString(config.getExperience()));
            config.setExperience(bossService.toBracketListString(names));
        }
        if (config.getDegree() != null) {
            java.util.List<String> names = bossService.toNames("degree", bossService.parseListString(config.getDegree()));
            config.setDegree(bossService.toBracketListString(names));
        }
        if (config.getScale() != null) {
            java.util.List<String> names = bossService.toNames("scale", bossService.parseListString(config.getScale()));
            config.setScale(bossService.toBracketListString(names));
        }
        if (config.getStage() != null) {
            java.util.List<String> names = bossService.toNames("stage", bossService.parseListString(config.getStage()));
            config.setStage(bossService.toBracketListString(names));
        }
        if (config.getSalary() != null) {
            java.util.List<String> names = bossService.toNames("salary", bossService.parseListString(config.getSalary()));
            config.setSalary(bossService.toBracketListString(names));
        }

        // 职位类型：保存为中文名（单值）
        if (config.getJobType() != null) {
            java.util.List<String> list = bossService.parseListString(config.getJobType());
            java.util.List<String> names = bossService.toNames("jobType", list);
            String name = names != null && !names.isEmpty()
                    ? names.get(0)
                    : (bossService.getOptionByTypeAndCode("jobType", config.getJobType()) != null
                        ? bossService.getOptionByTypeAndCode("jobType", config.getJobType()).getName()
                        : config.getJobType());
            config.setJobType(name);
        }

        // 监控与深度采集硬上限标准化（避免 updateById 路径写入越界值）
        com.zeqi.application.service.BossService.sanitizeBossCollectionLimits(config, bossService.getFirstConfig());
        if (config.getMonitorRescanGrades() != null) {
            config.setMonitorRescanGrades(com.zeqi.worker.boss.BossConfig.normalizeRescanGradesForStorage(config.getMonitorRescanGrades()));
        }
        if (config.getMonitorPreferLatestSort() != null) {
            config.setMonitorPreferLatestSort(Integer.valueOf(1).equals(config.getMonitorPreferLatestSort()) ? 1 : 0);
        }

        // 为避免每次新增导致错乱：当ID缺失时也执行“选择性更新第一条”策略
        // 若存在ID，按ID更新；否则更新首条记录（若不存在则插入）
        BossConfigEntity saved = config.getId() != null
                ? bossService.updateConfig(config)
                : bossService.saveOrUpdateFirstSelective(config);
        bossMonitorScheduler.onConfigUpdated();
        return saved;
  }

    /**
     * T-48：快捷保存默认固定打招呼语（仅更新 Boss 全局默认 sayHi 或指定求职方向的专属 sayHiOverride，绝不触碰其他配置字段）。
     */
    @PutMapping("/say-hi")
    public ResponseEntity<Map<String, Object>> saveDefaultSayHi(@RequestBody(required = false) Map<String, Object> body) {
        String rawSayHi = body != null && body.get("sayHi") != null ? String.valueOf(body.get("sayHi")) : "";
        String cleaned = rawSayHi.replaceAll("[\\p{Cntrl}&&[^\\r\\n\\t]]", "").trim();
        if (cleaned.isEmpty()) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "默认打招呼语不能为空"
            ));
        }
        if (cleaned.length() > 500) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "默认打招呼语最多支持 500 字，当前为 " + cleaned.length() + " 字"
            ));
        }

        String scope = body != null && body.get("scope") != null
                ? String.valueOf(body.get("scope")).trim().toLowerCase(java.util.Locale.ROOT)
                : "global";
        Long trackId = null;
        if (body != null && body.get("trackId") != null) {
            try {
                long parsed = Long.parseLong(String.valueOf(body.get("trackId")).trim());
                if (parsed > 0) trackId = parsed;
            } catch (NumberFormatException ignore) {
            }
        }

        if ("track".equals(scope)) {
            if (trackId == null) {
                return ResponseEntity.badRequest().body(Map.of(
                        "success", false,
                        "message", "保存方向专属话术需要指定有效的求职方向"
                ));
            }
            JobTrackService trackSvc = jobTrackServiceProvider != null ? jobTrackServiceProvider.getIfAvailable() : null;
            if (trackSvc == null) {
                return ResponseEntity.status(HttpStatus.SERVICE_UNAVAILABLE).body(Map.of(
                        "success", false,
                        "message", "求职方向服务暂不可用"
                ));
            }
            try {
                var req = com.zeqi.application.scoring.dto.JobTrackModels.UpdateJobTrackRequest.builder()
                        .sayHiOverride(cleaned)
                        .build();
                var updated = trackSvc.updateTrack(trackId, req);
                String trackName = updated != null && updated.getName() != null ? updated.getName() : ("方向 #" + trackId);
                Map<String, Object> resp = new HashMap<>();
                resp.put("success", true);
                resp.put("scope", "track");
                resp.put("trackId", trackId);
                resp.put("trackName", trackName);
                resp.put("sayHi", cleaned);
                resp.put("message", "已设为「" + trackName + "」方向的默认打招呼语，下次弹窗将自动载入");
                return ResponseEntity.ok(resp);
            } catch (java.util.NoSuchElementException e) {
                return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of(
                        "success", false,
                        "message", e.getMessage() != null ? e.getMessage() : "未找到对应的求职方向"
                ));
            } catch (IllegalArgumentException e) {
                return ResponseEntity.badRequest().body(Map.of(
                        "success", false,
                        "message", e.getMessage()
                ));
            }
        }

        BossConfigEntity partial = new BossConfigEntity();
        partial.setSayHi(cleaned);
        bossService.saveOrUpdateFirstSelective(partial);
        bossMonitorScheduler.onConfigUpdated(false);
        Map<String, Object> resp = new HashMap<>();
        resp.put("success", true);
        resp.put("scope", "global");
        resp.put("sayHi", cleaned);
        resp.put("message", "已设为 Boss 全局默认打招呼语，下次弹窗将自动载入");
        return ResponseEntity.ok(resp);
    }

    /**
     * 将关键词字符串标准化为 JSON 字符串列表。
     * 支持输入形式：
     * 1) 逗号分隔："大模型, Python, Golang"
     * 2) 中文逗号："大模型，Python，Golang"
     * 3) 括号列表："[大模型,Python]" 或 "[\"大模型\",\"Python\"]"
     * 4) JSON 数组："["大模型","Python"]"
     */
    private String normalizeKeywords(String raw) {
        if (raw == null) return null;
        String s = raw.trim();
        if (s.isEmpty()) return "[]";

        ObjectMapper mapper = new ObjectMapper();
        // 优先尝试 JSON 解析
        if (s.startsWith("[") && s.endsWith("]")) {
            try {
                JsonNode node = mapper.readTree(s);
                if (node.isArray()) {
                    java.util.List<String> list = new ArrayList<>();
                    node.forEach(it -> list.add(it.asText().trim()));
                    return mapper.writeValueAsString(list);
                }
            } catch (Exception ignore) {
                // 非严格 JSON，继续走分隔解析
            }
            // 去除括号后按逗号拆分
            s = s.substring(1, s.length() - 1);
        }

        java.util.List<String> items = Arrays.stream(s.split("[,，]"))
                .map(String::trim)
                .filter(v -> !v.isEmpty())
                .map(v -> v.replaceAll("^\"|\"$", ""))
                .collect(Collectors.toList());
        try {
            return mapper.writeValueAsString(items);
        } catch (Exception e) {
            return "[]";
        }
    }

    /**
     * 获取指定类型的选项列表
     */
    @GetMapping("/options/{type}")
    public List<BossOptionEntity> getOptionsByType(@PathVariable String type) {
        return bossService.getOptionsByType(type);
    }

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.JobFeedbackService jobFeedbackService;

    /**
     * 获取黑名单列表
     */
    @GetMapping("/blacklist")
    public List<BlacklistEntity> getBlacklist() {
        return bossService.getAllBlacklist();
    }

    private static String sanitizeBlacklistType(String rawType) {
        String normalized = rawType != null ? rawType.trim().toLowerCase(java.util.Locale.ROOT) : "company";
        return switch (normalized) {
            case "company", "job", "job_content", "recruiter" -> normalized;
            default -> "company";
        };
    }

    public record BatchBlacklistItem(String type, String value) {}

    public record BatchBlacklistRequest(List<BatchBlacklistItem> items) {}

    /**
     * 添加黑名单（自动支持多词分隔符拆词并逐词忽略大小写去重，仅触发单次评分刷新）
     */
    @PostMapping("/blacklist")
    public BlacklistEntity addBlacklist(@RequestBody BlacklistEntity blacklist) {
        String rawValue = blacklist.getValue() != null ? blacklist.getValue().trim() : "";
        String type = sanitizeBlacklistType(blacklist.getType());
        blacklist.setType(type);
        List<String> terms = com.zeqi.application.service.BossService.splitBlacklistInput(type, rawValue);
        blacklist.setValue(terms.size() == 1 ? terms.get(0) : rawValue);

        int addedCount = 0;
        for (String term : terms) {
            if (bossService.addBlacklist(type, term)) {
                addedCount++;
            }
        }
        if (addedCount > 0) {
            triggerBlacklistScoringRefresh();
            if (jobFeedbackService != null && "company".equalsIgnoreCase(type) && !terms.isEmpty()
                    && (blacklist.getReasonCode() != null && !blacklist.getReasonCode().isBlank()
                    || blacklist.getJobId() != null)) {
                try {
                    jobFeedbackService.recordFeedback(com.zeqi.application.scoring.service.JobFeedbackService.FeedbackRecordRequest.builder()
                            .platform(blacklist.getPlatform())
                            .jobId(blacklist.getJobId())
                            .trackId(blacklist.getTrackId())
                            .actionType(com.zeqi.application.scoring.service.JobFeedbackService.ACTION_BLACKLIST_COMPANY)
                            .reasonCode(blacklist.getReasonCode() != null ? blacklist.getReasonCode()
                                    : com.zeqi.application.scoring.service.JobFeedbackService.REASON_COMPANY_RISK)
                            .reasonNote(blacklist.getReasonNote())
                            .companyName(terms.get(0))
                            .build());
                } catch (Exception ignore) {}
            }
            blacklist.setId(null); // 重新从数据库获取
            return blacklist;
        } else {
            // 已存在或添加失败
            return blacklist;
        }
    }

    /**
     * 批量增量添加全局黑名单（供新手向导与面板多词输入一次性提交：自动拆词、逐词去重、仅触发单次评分刷新，绝不删除已有条目）。
     */
    @PostMapping("/blacklist/batch")
    public ResponseEntity<Map<String, Object>> addBlacklistBatch(@RequestBody(required = false) BatchBlacklistRequest request) {
        List<BatchBlacklistItem> rawItems = request != null && request.items() != null ? request.items() : List.of();
        if (rawItems.size() > 200) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", "单次最多批量添加 200 条黑名单"
            ));
        }
        List<BatchBlacklistItem> expanded = new java.util.ArrayList<>();
        for (BatchBlacklistItem item : rawItems) {
            if (item == null || item.value() == null) continue;
            String type = sanitizeBlacklistType(item.type());
            for (String part : com.zeqi.application.service.BossService.splitBlacklistInput(type, item.value())) {
                expanded.add(new BatchBlacklistItem(type, part));
                if (expanded.size() > 200) {
                    return ResponseEntity.badRequest().body(Map.of(
                            "success", false,
                            "message", "拆词后单次最多批量添加 200 条黑名单"
                    ));
                }
            }
        }
        int addedCount = 0;
        int skippedCount = 0;
        List<String> addedValues = new java.util.ArrayList<>();
        List<String> skippedValues = new java.util.ArrayList<>();
        java.util.Set<String> seenInBatch = new java.util.HashSet<>();
        for (BatchBlacklistItem item : expanded) {
            String value = item.value();
            String type = item.type();
            String dedupeKey = type + ":" + value.toLowerCase(java.util.Locale.ROOT);
            if (!seenInBatch.add(dedupeKey)) {
                skippedCount++;
                skippedValues.add(value);
                continue;
            }
            if (bossService.addBlacklist(type, value)) {
                addedCount++;
                addedValues.add(value);
            } else {
                skippedCount++;
                skippedValues.add(value);
            }
        }
        if (addedCount > 0) {
            triggerBlacklistScoringRefresh();
        }
        List<BlacklistEntity> latest = bossService.getAllBlacklist();
        Map<String, Object> resp = new java.util.LinkedHashMap<>();
        resp.put("success", true);
        resp.put("addedCount", addedCount);
        resp.put("skippedCount", skippedCount);
        resp.put("addedValues", addedValues);
        resp.put("skippedValues", skippedValues);
        resp.put("totalCount", latest.size());
        resp.put("blacklist", latest);
        return ResponseEntity.ok(resp);
    }

    /**
     * 删除黑名单
     */
    @DeleteMapping("/blacklist/{id}")
    public boolean deleteBlacklist(@PathVariable Long id) {
        // 直接通过ID查找并删除
        List<BlacklistEntity> allBlacklist = bossService.getAllBlacklist();
        BlacklistEntity entity = allBlacklist.stream()
                .filter(e -> e.getId().equals(id))
                .findFirst()
                .orElse(null);
        if (entity != null) {
            boolean removed = bossService.removeBlacklist(entity.getType(), entity.getValue());
            if (removed) {
                triggerBlacklistScoringRefresh();
            }
            return removed;
        }
        return false;
    }

    @Autowired(required = false)
    private com.zeqi.application.scoring.service.PendingQueueCountService pendingQueueCountService;

    private void triggerBlacklistScoringRefresh() {
        if (pendingQueueCountService != null) pendingQueueCountService.invalidateAll();
        var scoring = preScreenScoringServiceProvider != null ? preScreenScoringServiceProvider.getIfAvailable() : null;
        if (scoring == null) return;
        CompletableFuture.runAsync(() -> {
            var tracks = jobTrackServiceProvider != null ? jobTrackServiceProvider.getIfAvailable() : null;
            if (tracks == null) {
                var profiles = preferenceProfileServiceProvider != null ? preferenceProfileServiceProvider.getIfAvailable() : null;
                if (profiles != null) scoring.rescoreAllPlatforms(profiles.getOrCreateActiveProfile());
                return;
            }
            for (var track : tracks.listTrackEntities()) {
                try {
                    scoring.rescoreAllPlatforms(tracks.getProfileForTrack(track.getId()), track.getId());
                } catch (RuntimeException e) {
                    log.warn("刷新全局黑名单评分失败 (trackId={})", track.getId(), e);
                }
            }
        });
    }

    /** 上传或替换 Boss 图片简历。 */
    @PostMapping(value = "/resume-image", consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    public ResponseEntity<Map<String, Object>> uploadResumeImage(@RequestParam("file") MultipartFile file) {
        try {
            bossResumeImageService.save(file);
            return ResponseEntity.ok(Map.of(
                    "success", true,
                    "message", "图片简历上传成功",
                    "resumeImage", bossResumeImageService.getMetadata()
            ));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of(
                    "success", false,
                    "message", e.getMessage()
            ));
        } catch (Exception e) {
            log.error("图片简历保存失败", e);
            return ResponseEntity.internalServerError().body(Map.of(
                    "success", false,
                    "message", com.zeqi.application.util.UserFriendlyErrorTranslator.translate(e, "图片简历保存失败")
            ));
        }
    }

    /** 返回图片内容供管理页面预览。 */
    @GetMapping("/resume-image/content")
    public ResponseEntity<Resource> getResumeImageContent() {
        return bossResumeImageService.getCurrentImage()
                .map(this::resumeImageResponse)
                .orElseGet(() -> ResponseEntity.notFound().build());
    }

    @ExceptionHandler(MaxUploadSizeExceededException.class)
    public ResponseEntity<Map<String, Object>> handleMaxUploadSizeExceeded() {
        return ResponseEntity.status(HttpStatus.PAYLOAD_TOO_LARGE).body(Map.of(
                "success", false,
                "message", "图片大小不能超过 10MB"
        ));
    }

    private ResponseEntity<Resource> resumeImageResponse(ResumeImageInfo info) {
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(info.contentType()))
                .contentLength(info.size())
                .cacheControl(CacheControl.noStore())
                .body(new FileSystemResource(info.path()));
    }
}
