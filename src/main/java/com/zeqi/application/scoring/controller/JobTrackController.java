package com.zeqi.application.scoring.controller;

import com.zeqi.application.scoring.dto.JobTrackModels;
import com.zeqi.application.scoring.dto.JobTrackModels.*;
import com.zeqi.application.scoring.dto.ScoringModels;
import com.zeqi.application.scoring.dto.ScoringModels.PreferenceProfileDto;
import com.zeqi.application.scoring.entity.JobTrackEntity;
import com.zeqi.application.scoring.service.JobTrackService;
import com.zeqi.application.scoring.service.OnboardingTaskService;
import com.zeqi.application.scoring.service.PreScreenScoringService;
import com.zeqi.application.scoring.service.PreferenceProfileService;
import com.zeqi.application.scoring.service.UserResumeService;
import com.zeqi.worker.scheduler.BossMonitorScheduler;
import com.zeqi.worker.scheduler.PlatformMonitorCoordinator;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.util.*;

/**
 * 「求职岗位（Job Track）」中枢 REST 接口。
 * 管理多方向求职岗位、独立偏好与权重保存、共享基线同步、克隆派生与平台挂载查询。
 */
@Slf4j
@RestController
@CrossOrigin(origins = "*")
@RequestMapping("/api/tracks")
@RequiredArgsConstructor
public class JobTrackController {

    private final JobTrackService jobTrackService;
    private final PreferenceProfileService preferenceProfileService;
    private final PreScreenScoringService preScreenScoringService;

    @Autowired(required = false)
    private UserResumeService userResumeService;

    @Autowired(required = false)
    private BossMonitorScheduler bossMonitorScheduler;

    @Autowired(required = false)
    private PlatformMonitorCoordinator monitorCoordinator;

    @Autowired(required = false)
    private OnboardingTaskService onboardingTaskService;

    /**
     * 获取全部求职岗位清单 + 行业/人群快捷预设 + 简历中心母版摘要。
     */
    @GetMapping
    public ResponseEntity<Map<String, Object>> listTracks(
            @RequestParam(value = "platform", required = false) String platform
    ) {
        List<JobTrackDto> tracks = jobTrackService.listTracks(platform);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("tracks", tracks);
        resp.put("defaultTrackId", jobTrackService.resolveTrackIdOrDefault(null));
        resp.put("industryPresets", JobTrackModels.defaultIndustryPresets());
        resp.put("scoringPresets", ScoringModels.defaultPresets());
        if (monitorCoordinator != null) {
            resp.put("coordinator", monitorCoordinator.getCoordinatorSnapshot());
        }
        return ResponseEntity.ok(resp);
    }

    /**
     * 获取指定平台下挂载的全部求职岗位（供 Boss / 猎聘 / 51job / 智联页面配置区与岗位胶囊使用）。
     */
    @GetMapping("/platform/{platform}")
    public ResponseEntity<Map<String, Object>> listPlatformTracks(@PathVariable String platform) {
        String norm = ScoringModels.normalizePlatform(platform);
        List<JobTrackDto> all = jobTrackService.listTracks(norm).stream()
                .filter(t -> !t.isBaselineOnly())
                .toList();
        List<JobTrackDto> bound = all.stream()
                .filter(t -> t.getPlatforms() != null && t.getPlatforms().contains(norm))
                .toList();
        boolean inheritedDefault = false;
        if (ScoringModels.PLATFORM_SOE.equals(norm)
                && bound.isEmpty()
                && jobTrackService.isSoeUsingDefaultInheritedTracks()) {
            // 央国企招聘默认继承已启用的求职方向（保持与其他平台一致的操作惯性；用户手动调整后按显式选择生效）
            bound = all.stream().filter(JobTrackDto::isEnabled).toList();
            inheritedDefault = !bound.isEmpty();
        }
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("platform", norm);
        resp.put("tracks", all);
        resp.put("boundTracks", bound);
        resp.put("inheritedDefault", inheritedDefault);
        resp.put("defaultTrackId", jobTrackService.resolveTrackIdOrDefault(null));
        if (monitorCoordinator != null) {
            resp.put("coordinator", monitorCoordinator.getCoordinatorSnapshot());
        }
        return ResponseEntity.ok(resp);
    }

    /**
     * 批量更新指定平台下勾选参与采集的求职岗位集合（支持全选、多选、单选与全取消）。
     */
    @PutMapping("/platform/{platform}/bindings")
    public ResponseEntity<Map<String, Object>> updatePlatformBindings(
            @PathVariable String platform,
            @RequestBody(required = false) Map<String, Object> body
    ) {
        try {
            String norm = ScoringModels.normalizePlatform(platform);
            List<Long> trackIds = new ArrayList<>();
            if (body != null && body.get("trackIds") instanceof Collection<?> rawIds) {
                for (Object item : rawIds) {
                    if (item instanceof Number num) {
                        trackIds.add(num.longValue());
                    } else if (item != null) {
                        try {
                            trackIds.add(Long.parseLong(item.toString().trim()));
                        } catch (NumberFormatException ignore) {}
                    }
                }
            }
            List<JobTrackDto> all = jobTrackService.updatePlatformBindings(norm, trackIds).stream()
                    .filter(t -> !t.isBaselineOnly())
                    .toList();
            List<JobTrackDto> bound = all.stream()
                    .filter(t -> t.getPlatforms() != null && t.getPlatforms().contains(norm))
                    .toList();
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("platform", norm);
            resp.put("tracks", all);
            resp.put("boundTracks", bound);
            resp.put("defaultTrackId", jobTrackService.resolveTrackIdOrDefault(null));
            resp.put("message", bound.isEmpty()
                    ? "已取消该平台全部岗位挂载"
                    : "已更新该平台参与采集的求职岗位（" + bound.size() + " 个）");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }
    @GetMapping("/{id}")
    public ResponseEntity<Map<String, Object>> getTrackDetail(@PathVariable Long id) {
        try {
            JobTrackDto track = jobTrackService.getTrackDto(id);
            PreferenceProfileDto profile = jobTrackService.getProfileForTrack(id);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("track", track);
            resp.put("profile", profile);
            resp.put("presets", ScoringModels.defaultPresets());
            resp.put("industryPresets", JobTrackModels.defaultIndustryPresets());
            resp.put("dimensions", ScoringModels.DIMENSION_METAS);
            resp.put("options", preferenceProfileService.getGlobalOptionCatalog(profile.getHomeCity()));
            if (userResumeService != null) {
                resp.put("activeResume", userResumeService.getActiveResumeSummary(track.getResumeId() != null ? track.getResumeId() : profile.getActiveResumeId()));
                resp.put("resumes", userResumeService.listResumes());
                resp.put("resumeCount", userResumeService.countResumes());
                resp.put("resumeAiConfigured", userResumeService.isAiConfigured());
            }
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(404).body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    /**
     * 新建求职岗位（支持继承个人基线、套用母版识别草稿、套用行业/应届预设或克隆已有岗位）并异步/即时生成该轨初始规则分。
     */
    @PostMapping
    public ResponseEntity<Map<String, Object>> createTrack(@RequestBody CreateJobTrackRequest req) {
        try {
            JobTrackDto created = jobTrackService.createTrack(req);
            PreferenceProfileDto profile = jobTrackService.getProfileForTrack(created.getId());
            int scored = preScreenScoringService.rescoreAllPlatforms(profile, created.getId());

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("track", jobTrackService.getTrackDto(created.getId()));
            resp.put("profile", profile);
            resp.put("tracks", jobTrackService.listTracks(null));
            resp.put("recalculatedCount", scored);
            resp.put("message", "已创建求职岗位「" + created.getName() + "」");
            return ResponseEntity.ok(resp);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    /**
     * 快速复制现有求职岗位派生新方向（支持换城市自动清商圈、微调关键词/薪资/简历与选择是否沿用采集平台）。
     */
    @PostMapping("/{id}/duplicate")
    public ResponseEntity<Map<String, Object>> duplicateTrack(
            @PathVariable Long id,
            @RequestBody(required = false) DuplicateJobTrackRequest body
    ) {
        try {
            JobTrackDto created = jobTrackService.duplicateTrack(id, body);
            PreferenceProfileDto profile = jobTrackService.getProfileForTrack(created.getId());
            int scored = preScreenScoringService.rescoreAllPlatforms(profile, created.getId());
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("track", created);
            resp.put("profile", profile);
            resp.put("tracks", jobTrackService.listTracks(null));
            resp.put("recalculatedCount", scored);
            boolean hasPlatforms = created.getPlatforms() != null && !created.getPlatforms().isEmpty();
            List<String> disabledKwPlatforms = hasPlatforms
                    ? jobTrackService.findPlatformsWithKeywordSearchDisabled(created.getPlatforms())
                    : List.of();
            resp.put("keywordSearchDisabledPlatforms", disabledKwPlatforms);
            String message;
            if (!hasPlatforms) {
                message = "已快速复制为「" + created.getName() + "」，如需采集请前往左侧对应招聘平台的「平台配置」开启";
            } else if (!disabledKwPlatforms.isEmpty()) {
                String disabledNames = disabledKwPlatforms.stream()
                        .map(ScoringModels::platformLabel)
                        .collect(java.util.stream.Collectors.joining("、"));
                message = "已快速复制为「" + created.getName() + "」（注意：" + disabledNames
                        + " 当前未开启「关键词搜索」，新方向无平台自选期望绑定，请前往对应平台配置开启关键词搜索或在原网站补充期望后再采集）";
            } else {
                message = "已快速复制为「" + created.getName() + "」，已沿用原采集平台（按关键词补搜，不占用原方向平台自选期望）";
            }
            resp.put("message", message);
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(404).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    /**
     * 更新求职岗位元信息（名称、色标、启停、绑定母版简历、投放平台、搜索词、配额权重、专属开场白）。
     */
    @PutMapping("/{id}")
    public ResponseEntity<Map<String, Object>> updateTrack(
            @PathVariable Long id,
            @RequestBody UpdateJobTrackRequest req
    ) {
        try {
            JobTrackDto updated = jobTrackService.updateTrack(id, req);
            PreferenceProfileDto refreshedProfile = jobTrackService.getProfileForTrack(id);
            if (req != null && req.getSearchKeywords() != null) {
                preScreenScoringService.rescoreAllPlatforms(refreshedProfile, id);
            }
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("track", updated);
            resp.put("profile", refreshedProfile);
            resp.put("tracks", jobTrackService.listTracks(null));
            resp.put("message", "已更新求职岗位设置");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(404).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    /**
     * 保存单个求职岗位的偏好与 10 维权重，仅重算该 trackId 的评分（绝不干扰其他求职岗位）；
     * 若勾选 syncBaselineToAllTracks，则将个人共享基线同步至全部岗位并一并重算。
     */
    @PutMapping("/{id}/profile")
    public ResponseEntity<Map<String, Object>> saveTrackProfile(
            @PathVariable Long id,
            @RequestBody SaveTrackProfileRequest body
    ) {
        try {
            JobTrackEntity track = jobTrackService.requireTrackEntity(id);
            PreferenceProfileDto profileReq = body != null ? body.getProfile() : null;
            if (profileReq == null) {
                return ResponseEntity.badRequest().body(Map.of("success", false, "message", "偏好数据不能为空"));
            }
            boolean isDefault = Integer.valueOf(1).equals(track.getIsDefault());
            PreferenceProfileService.SaveProfileOutcome outcome =
                    preferenceProfileService.saveProfileById(track.getProfileId(), profileReq, isDefault);
            PreferenceProfileDto saved = outcome.profile();
            jobTrackService.syncTrackMetadataFromProfile(id, saved);

            if (isDefault && outcome.bossSyncedFields() != null && !outcome.bossSyncedFields().isEmpty() && bossMonitorScheduler != null) {
                bossMonitorScheduler.onConfigUpdated(false);
            }

            int recalculatedCount;
            int staleAiCount = 0;
            String mode;
            if (outcome.weightsOnlyChanged()) {
                recalculatedCount = preScreenScoringService.recalculateWeightsOnly(saved, id);
                if (recalculatedCount == 0) {
                    recalculatedCount = preScreenScoringService.rescoreAllPlatforms(saved, id);
                }
                mode = "WEIGHTS_ONLY";
            } else {
                staleAiCount = preScreenScoringService.markAiDeepReportsStale(saved, id);
                recalculatedCount = preScreenScoringService.rescoreAllPlatforms(saved, id);
                mode = "FULL_RESCORE";
            }

            int baselineSyncedTracks = 0;
            if (body.isSyncBaselineToAllTracks()) {
                List<JobTrackEntity> allTracks = jobTrackService.listTrackEntities();
                Map<Long, Long> profileToTrack = new HashMap<>();
                List<Long> otherProfileIds = new ArrayList<>();
                for (JobTrackEntity other : allTracks) {
                    if (!Objects.equals(other.getId(), id) && other.getProfileId() != null) {
                        otherProfileIds.add(other.getProfileId());
                        profileToTrack.put(other.getProfileId(), other.getId());
                    }
                }
                List<PreferenceProfileDto> syncedProfiles =
                        preferenceProfileService.syncPersonalBaselineToProfiles(saved, otherProfileIds);
                for (PreferenceProfileDto sp : syncedProfiles) {
                    Long otherTrackId = profileToTrack.get(sp.getId());
                    if (otherTrackId != null) {
                        preScreenScoringService.markAiDeepReportsStale(sp, otherTrackId);
                        preScreenScoringService.rescoreAllPlatforms(sp, otherTrackId);
                        baselineSyncedTracks++;
                    }
                }
            }

            String msg = "WEIGHTS_ONLY".equals(mode)
                    ? String.format("已保存「%s」打星权重，重算 %d 条评分快照（0 AI 消耗）", track.getName(), recalculatedCount)
                    : String.format("已保存「%s」求职配置，即时重算 %d 条岗位评分", track.getName(), recalculatedCount);
            if (baselineSyncedTracks > 0) {
                msg += String.format("（并同步个人基线至其余 %d 个岗位）", baselineSyncedTracks);
            }

            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("track", jobTrackService.getTrackDto(id));
            resp.put("tracks", jobTrackService.listTracks(null));
            resp.put("profile", saved);
            resp.put("mode", mode);
            resp.put("recalculatedCount", recalculatedCount);
            resp.put("staleAiReports", staleAiCount);
            resp.put("baselineSyncedTracks", baselineSyncedTracks);
            if (userResumeService != null) {
                resp.put("activeResume", userResumeService.getActiveResumeSummary(saved.getActiveResumeId()));
                resp.put("resumes", userResumeService.listResumes());
            }
            resp.put("message", msg);
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(404).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @PutMapping("/baseline")
    public ResponseEntity<Map<String, Object>> updatePersonalBaseline(
            @RequestBody UpdatePersonalBaselineRequest body,
            @RequestParam(value = "activeTrackId", required = false) Long activeTrackId
    ) {
        if (body == null) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", "个人共享基线参数不能为空"));
        }
        List<JobTrackEntity> allTracks = jobTrackService.listTrackEntities();
        Map<Long, Long> profileToTrack = new LinkedHashMap<>();
        List<Long> allProfileIds = new ArrayList<>();
        for (JobTrackEntity t : allTracks) {
            if (t.getProfileId() != null) {
                allProfileIds.add(t.getProfileId());
                profileToTrack.put(t.getProfileId(), t.getId());
            }
        }
        List<PreferenceProfileDto> updatedProfiles =
                preferenceProfileService.updatePersonalBaselineAcrossProfiles(body, allProfileIds);
        int totalRescored = 0;
        for (PreferenceProfileDto prof : updatedProfiles) {
            Long tid = profileToTrack.get(prof.getId());
            if (tid != null) {
                preScreenScoringService.markAiDeepReportsStale(prof, tid);
                totalRescored += preScreenScoringService.rescoreAllPlatforms(prof, tid);
            }
        }
        long returnTrackId = jobTrackService.resolveTrackIdOrDefault(activeTrackId);
        Map<String, Object> resp = new LinkedHashMap<>();
        resp.put("success", true);
        resp.put("tracks", jobTrackService.listTracks(null));
        resp.put("track", jobTrackService.getTrackDto(returnTrackId));
        resp.put("profile", jobTrackService.getProfileForTrack(returnTrackId));
        resp.put("updatedTrackCount", updatedProfiles.size());
        resp.put("recalculatedCount", totalRescored);
        resp.put("message", String.format("已更新个人共享基线并同步至全部 %d 个求职岗位（重算 %d 条评分）",
                updatedProfiles.size(), totalRescored));
        return ResponseEntity.ok(resp);
    }

    /**
     * 新手向导 / 批量定向智能填充：基于所选母版简历（脱敏后）按方向做 AI 零编造定向提取或 0-Key 本地提取，并即时重算初筛分。
     */
    @PostMapping("/smart-fill-from-resume")
    public ResponseEntity<Map<String, Object>> smartFillTracksFromResume(
            @RequestBody(required = false) SmartFillTracksFromResumeRequest req
    ) {
        SmartFillTracksFromResumeRequest safeReq = req != null ? req : SmartFillTracksFromResumeRequest.builder().build();
        try {
            if (onboardingTaskService != null) {
                if (safeReq.isAsync()) {
                    var launched = onboardingTaskService.startSmartFillAsync(safeReq);
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("success", true);
                    body.put("accepted", launched.accepted());
                    body.put("alreadyRunning", launched.alreadyRunning());
                    body.put("task", launched.task());
                    body.put("snapshot", onboardingTaskService.getSnapshot());
                    body.put("message", launched.message());
                    return ResponseEntity.status(HttpStatus.ACCEPTED).body(body);
                }
                var outcome = onboardingTaskService.runSmartFillBlocking(safeReq);
                if (outcome.alreadyRunning()) {
                    Map<String, Object> body = new LinkedHashMap<>();
                    body.put("success", false);
                    body.put("alreadyRunning", true);
                    body.put("task", outcome.task());
                    body.put("message", outcome.task() != null && outcome.task().message() != null
                            ? outcome.task().message()
                            : "正在分析简历并填充方向，请稍候");
                    return ResponseEntity.status(HttpStatus.CONFLICT).body(body);
                }
                Map<String, Object> body = new LinkedHashMap<>();
                body.put("success", true);
                body.put("result", outcome.result());
                body.put("tracks", jobTrackService.listTracks(null));
                body.put("recalculatedCount", outcome.recalculatedCount());
                body.put("task", outcome.task());
                body.put("message", outcome.result().getMessage());
                return ResponseEntity.ok(body);
            }
            SmartFillTracksFromResumeResponse res = jobTrackService.smartFillTracksFromResume(safeReq);
            int totalRescored = 0;
            for (Long tid : res.getUpdatedTrackIds()) {
                PreferenceProfileDto prof = jobTrackService.getProfileForTrack(tid);
                if (prof != null) {
                    if (res.getResumeBindingChangedTrackIds().contains(tid)) {
                        preScreenScoringService.markAiDeepReportsStaleForTrack(tid);
                    } else {
                        preScreenScoringService.markAiDeepReportsStale(prof, tid);
                    }
                    totalRescored += preScreenScoringService.rescoreAllPlatforms(prof, tid);
                }
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("result", res);
            body.put("tracks", jobTrackService.listTracks(null));
            body.put("recalculatedCount", totalRescored);
            body.put("message", res.getMessage());
            return ResponseEntity.ok(body);
        } catch (IllegalArgumentException | IllegalStateException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("智能分析简历填充求职方向失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "智能填充失败：" + e.getMessage()));
        }
    }

    /**
     * 15 秒偏好问卷批量应用：一次定调 5 选 1 求职倾向、避坑红线与基础城市/学历/底薪，并即时重算全平台初筛分。
     */
    @PostMapping("/onboarding/apply-preferences")
    public ResponseEntity<Map<String, Object>> applyOnboardingPreferences(
            @RequestBody ApplyOnboardingPreferencesRequest req
    ) {
        try {
            ApplyOnboardingPreferencesResponse res = jobTrackService.applyOnboardingPreferences(req);
            int totalRescored = 0;
            for (Long tid : res.getUpdatedTrackIds()) {
                PreferenceProfileDto prof = jobTrackService.getProfileForTrack(tid);
                if (prof != null) {
                    if (res.getWeightsOnlyTrackIds().contains(tid)) {
                        int reweighted = preScreenScoringService.recalculateWeightsOnly(prof, tid);
                        totalRescored += reweighted > 0 ? reweighted : preScreenScoringService.rescoreAllPlatforms(prof, tid);
                    } else {
                        preScreenScoringService.markAiDeepReportsStale(prof, tid);
                        totalRescored += preScreenScoringService.rescoreAllPlatforms(prof, tid);
                    }
                }
            }
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("success", true);
            body.put("result", res);
            body.put("tracks", jobTrackService.listTracks(null));
            body.put("recalculatedCount", totalRescored);
            body.put("message", res.getMessage());
            return ResponseEntity.ok(body);
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        } catch (Exception e) {
            log.error("应用新手偏好问卷失败", e);
            return ResponseEntity.internalServerError().body(Map.of("success", false, "message", "保存偏好问卷失败：" + e.getMessage()));
        }
    }

    @PostMapping("/{id}/default")
    public ResponseEntity<Map<String, Object>> setDefaultTrack(@PathVariable Long id) {
        try {
            JobTrackDto updated = jobTrackService.setDefaultTrack(id);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("track", updated);
            resp.put("tracks", jobTrackService.listTracks(null));
            resp.put("message", "已将「" + updated.getName() + "」设为默认求职岗位");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(404).body(Map.of("success", false, "message", e.getMessage()));
        }
    }

    @DeleteMapping("/{id}")
    public ResponseEntity<Map<String, Object>> deleteTrack(@PathVariable Long id) {
        try {
            jobTrackService.deleteTrack(id);
            Map<String, Object> resp = new LinkedHashMap<>();
            resp.put("success", true);
            resp.put("tracks", jobTrackService.listTracks(null));
            resp.put("defaultTrackId", jobTrackService.resolveTrackIdOrDefault(null));
            resp.put("message", "已删除该求职岗位及其独立评分快照");
            return ResponseEntity.ok(resp);
        } catch (NoSuchElementException e) {
            return ResponseEntity.status(404).body(Map.of("success", false, "message", e.getMessage()));
        } catch (IllegalArgumentException e) {
            return ResponseEntity.badRequest().body(Map.of("success", false, "message", e.getMessage()));
        }
    }
}
